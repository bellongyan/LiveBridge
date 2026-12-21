use crate::config::Config;
use crate::dlna::description::DeviceDescription;
use crate::dlna::didl;
use crate::dlna::network;
use crate::dlna::session::{CastSession, CastStatus};
use crate::dlna::soap::{DlnaError, SoapClient};
use crate::dlna::ssdp;
use crate::error::{iso_from_millis, now_millis, ApiError};
use crate::service::{RoomService, StreamRegistry};
use crate::stream::ConsumptionTracker;
use axum::http::StatusCode;
use futures_util::future::join_all;
use serde::Serialize;
use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, RwLock};
use std::time::Duration;
use tracing::{debug, info, warn};
use url::Url;

/// 设备缓存有效期：超过后下次查询触发后台刷新。
const CACHE_TTL_MS: i64 = 30_000;
/// 两次自动扫描的最小间隔，避免页面频繁轮询把组播打爆。
const SCAN_GUARD_MS: i64 = 5_000;
/// 设备连续缺席多少次扫描后判定为离线（避免单次丢包导致列表闪烁）。
const OFFLINE_THRESHOLD: i32 = 2;
/// 离线设备保留时长，超过后从列表移除。
const DEVICE_EXPIRE_MS: i64 = 300_000;
/// 投屏中断期间重新扫描局域网的最小间隔。
const RECOVERY_SCAN_INTERVAL_MS: i64 = 5_000;
/// 设备声称 PLAYING 但没有任何消费时，再等一倍宽限时间。
const PLAYING_CONFIRM_FACTOR: i64 = 2;

#[derive(Debug, Clone)]
struct DeviceEntry {
    description: DeviceDescription,
    online: bool,
    last_seen: i64,
    misses: i32,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DeviceView {
    pub udn: String,
    pub name: String,
    pub model: String,
    pub manufacturer: String,
    pub online: bool,
    pub stream_key: Option<String>,
    pub room_id: Option<String>,
    pub room_name: Option<String>,
    pub format: Option<String>,
    pub media_url: Option<String>,
    pub stream_online: bool,
    pub casted_at: Option<String>,
    pub cast_status: Option<String>,
    pub reconnect_attempts: i32,
    pub last_consumed_at: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ScanResult {
    pub success: bool,
    pub device_count: usize,
    pub elapsed_ms: i64,
    pub message: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DlnaInfo {
    pub enabled: bool,
    pub hosts: Vec<String>,
    pub preferred_host: Option<String>,
    pub http_port: u16,
    pub scan_timeout_ms: i64,
}

/// DLNA 投屏服务：发现设备、把直播流推给指定设备、记录投屏关系。
pub struct DlnaService {
    config: Arc<Config>,
    http_port: u16,
    room_service: Arc<RoomService>,
    stream_registry: Arc<StreamRegistry>,
    consumption_tracker: Arc<ConsumptionTracker>,
    http_client: reqwest::Client,
    soap_client: SoapClient,
    devices: RwLock<HashMap<String, DeviceEntry>>,
    sessions: RwLock<HashMap<String, Arc<CastSession>>>,
    scan_lock: tokio::sync::Mutex<()>,
    last_scan_at: AtomicI64,
    last_scan_attempt_at: AtomicI64,
}

impl DlnaService {
    pub fn new(
        config: Arc<Config>,
        room_service: Arc<RoomService>,
        stream_registry: Arc<StreamRegistry>,
        consumption_tracker: Arc<ConsumptionTracker>,
    ) -> Self {
        let http_client = reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(3))
            .redirect(reqwest::redirect::Policy::limited(10))
            .build()
            .unwrap_or_else(|_| reqwest::Client::new());
        let soap_client = SoapClient::new(http_client.clone());
        let http_port = config.server.port;
        Self {
            config,
            http_port,
            room_service,
            stream_registry,
            consumption_tracker,
            http_client,
            soap_client,
            devices: RwLock::new(HashMap::new()),
            sessions: RwLock::new(HashMap::new()),
            scan_lock: tokio::sync::Mutex::new(()),
            last_scan_at: AtomicI64::new(0),
            last_scan_attempt_at: AtomicI64::new(0),
        }
    }

    // ------------------------------------------------------------------
    // 设备
    // ------------------------------------------------------------------

    /// 当前设备列表（含投屏状态）。缓存过期时在后台异步刷新。
    pub fn devices(self: &Arc<Self>) -> Vec<DeviceView> {
        if !self.config.livebridge.dlna.enabled {
            return Vec::new();
        }
        self.trigger_refresh_if_stale();
        self.snapshot()
    }

    /// 主动扫描（阻塞约 3 秒）。
    pub async fn scan(&self) -> Result<ScanResult, ApiError> {
        self.require_enabled()?;
        let started = now_millis();
        {
            let _guard = self.scan_lock.lock().await;
            if now_millis() - self.last_scan_at.load(Ordering::Relaxed) >= 1_000 {
                if let Err(err) = self.scan_internal().await {
                    warn!("【DLNA】扫描失败: {}", err);
                }
            }
        }
        let device_count = self.devices.read().unwrap().len();
        let message = if device_count == 0 {
            "未发现支持 DLNA 渲染的设备".to_string()
        } else {
            format!("发现 {} 台设备", device_count)
        };
        Ok(ScanResult {
            success: true,
            device_count,
            elapsed_ms: now_millis() - started,
            message,
        })
    }

    fn snapshot(&self) -> Vec<DeviceView> {
        let entries: Vec<DeviceEntry> = self.devices.read().unwrap().values().cloned().collect();
        let sessions = self.sessions.read().unwrap();
        let mut views: Vec<DeviceView> = entries
            .into_iter()
            .map(|entry| {
                let session = sessions.get(&entry.description.udn).cloned();
                let stream_online = session
                    .as_ref()
                    .map(|session| {
                        self.stream_registry
                            .find(&session.stream_key)
                            .map(|stream| stream.is_publishing())
                            .unwrap_or(false)
                    })
                    .unwrap_or(false);
                build_device_view(
                    &entry.description,
                    entry.online,
                    session.as_deref(),
                    stream_online,
                )
            })
            .collect();
        views.sort_by_key(|view| view.name.to_lowercase());
        views
    }

    fn trigger_refresh_if_stale(self: &Arc<Self>) {
        let now = now_millis();
        if now - self.last_scan_at.load(Ordering::Relaxed) < CACHE_TTL_MS
            || now - self.last_scan_attempt_at.load(Ordering::Relaxed) < SCAN_GUARD_MS
        {
            return;
        }
        self.last_scan_attempt_at.store(now, Ordering::Relaxed);
        let me = self.clone();
        tokio::spawn(async move {
            let _guard = me.scan_lock.lock().await;
            if now_millis() - me.last_scan_at.load(Ordering::Relaxed) < CACHE_TTL_MS {
                return;
            }
            if let Err(err) = me.scan_internal().await {
                warn!("【DLNA】后台扫描失败: {}", err);
            }
        });
    }

    async fn scan_internal(&self) -> Result<(), String> {
        let started = now_millis();
        let timeout_ms = self.config.livebridge.dlna.scan_timeout_ms;
        let responses = tokio::task::spawn_blocking(move || ssdp::discover(timeout_ms))
            .await
            .map_err(|err| err.to_string())?;
        info!(
            "【DLNA】SSDP 扫描收到 {} 条响应，开始解析设备描述",
            responses.len()
        );
        for response in &responses {
            debug!(
                "【DLNA】SSDP 响应 location={} st={} server={}",
                response.location.as_deref().unwrap_or(""),
                response.st.as_deref().unwrap_or(""),
                response.server.as_deref().unwrap_or("")
            );
        }

        let fetches = responses.into_iter().map(|response| {
            let client = self.http_client.clone();
            async move {
                let location = response.location?;
                tokio::time::timeout(
                    Duration::from_secs(5),
                    fetch_description(&client, &location),
                )
                .await
                .unwrap_or_default()
            }
        });
        let fetched = join_all(fetches).await;

        let now = now_millis();
        let mut seen: HashSet<String> = HashSet::new();
        let known_udns: HashSet<String> = {
            let mut devices = self.devices.write().unwrap();
            for description in fetched.into_iter().flatten() {
                let udn = description.udn.clone();
                let entry = devices.entry(udn.clone()).or_insert_with(|| DeviceEntry {
                    description: description.clone(),
                    online: true,
                    last_seen: now,
                    misses: 0,
                });
                entry.description = description;
                entry.last_seen = now;
                entry.online = true;
                entry.misses = 0;
                seen.insert(udn);
            }
            for (udn, entry) in devices.iter_mut() {
                if seen.contains(udn) {
                    continue;
                }
                entry.misses += 1;
                if entry.misses >= OFFLINE_THRESHOLD {
                    entry.online = false;
                }
            }
            devices.retain(|_, entry| entry.online || now - entry.last_seen <= DEVICE_EXPIRE_MS);
            devices.keys().cloned().collect()
        };
        // 设备消失了，对应的投屏关系也一并清理
        {
            let mut sessions = self.sessions.write().unwrap();
            sessions.retain(|udn, _| known_udns.contains(udn));
        }

        self.last_scan_at.store(now, Ordering::Relaxed);
        let device_count = self.devices.read().unwrap().len();
        info!(
            "【DLNA】扫描完成：可用渲染设备 {} 台，耗时 {}ms",
            device_count,
            now - started
        );
        Ok(())
    }

    // ------------------------------------------------------------------
    // 投屏
    // ------------------------------------------------------------------

    /// 把某个流推送到指定设备。
    pub async fn cast(
        &self,
        udn: &str,
        stream_key: &str,
        format: Option<&str>,
        requested_host: Option<&str>,
    ) -> Result<DeviceView, ApiError> {
        self.require_enabled()?;
        let entry = self
            .devices
            .read()
            .unwrap()
            .get(udn)
            .cloned()
            .ok_or_else(|| {
                ApiError::not_found("DEVICE_NOT_FOUND", "未发现该 DLNA 设备，请先扫描局域网")
            })?;
        if !entry.online {
            return Err(ApiError::conflict(
                "DEVICE_OFFLINE",
                format!("设备已离线：{}", entry.description.friendly_name),
            ));
        }
        let room = self
            .room_service
            .find_by_stream_key(stream_key)
            .ok_or_else(|| {
                ApiError::not_found("ROOM_NOT_FOUND", format!("直播流不存在：{}", stream_key))
            })?;
        let stream = self
            .stream_registry
            .find(stream_key)
            .filter(|stream| stream.is_publishing());
        if stream.is_none() {
            return Err(ApiError::conflict(
                "STREAM_OFFLINE",
                "该流当前没有推流，请先在 OBS/ffmpeg 里开始推流",
            ));
        }

        let normalized_format = normalize_format(format);
        let base = self.media_base(requested_host)?;
        let media_url = if normalized_format == "flv" {
            format!("{}/live/{}.flv", base, stream_key)
        } else {
            format!("{}/hls/{}.m3u8", base, stream_key)
        };

        let session = Arc::new(CastSession::new(
            udn.to_string(),
            stream_key.to_string(),
            room.room_id.clone(),
            room.name.clone(),
            normalized_format.to_string(),
            media_url.clone(),
            now_millis(),
        ));
        if let Err(err) = self.push_to_device(&entry.description, &session).await {
            warn!(
                "【DLNA】投屏失败 device={} url={} error={}",
                entry.description.friendly_name, media_url, err.message
            );
            return Err(ApiError::new(
                StatusCode::BAD_GATEWAY,
                "DLNA_DEVICE_ERROR",
                err.message,
            ));
        }

        self.sessions
            .write()
            .unwrap()
            .insert(udn.to_string(), session.clone());
        info!(
            "【DLNA】投屏成功 device={} streamKey={} format={} url={}",
            entry.description.friendly_name, stream_key, normalized_format, media_url
        );
        Ok(build_device_view(
            &entry.description,
            entry.online,
            Some(&session),
            true,
        ))
    }

    async fn push_to_device(
        &self,
        device: &DeviceDescription,
        session: &CastSession,
    ) -> Result<(), DlnaError> {
        let mime_type = if session.format == "hls" {
            "application/vnd.apple.mpegurl"
        } else {
            "video/x-flv"
        };
        let metadata = didl::video_item(&session.room_name, &session.media_url, mime_type);
        self.soap_client
            .set_av_transport_uri(device.control_url.as_str(), &session.media_url, &metadata)
            .await?;
        self.soap_client.play(device.control_url.as_str()).await?;
        Ok(())
    }

    /// 断开某台设备的投屏。
    pub async fn stop(&self, udn: &str) {
        if udn.trim().is_empty() {
            return;
        }
        let session = self.sessions.write().unwrap().remove(udn);
        let entry = self.devices.read().unwrap().get(udn).cloned();
        if let Some(entry) = entry {
            if entry.online {
                if let Err(err) = self
                    .soap_client
                    .stop(entry.description.control_url.as_str())
                    .await
                {
                    // 设备可能已经停止或拒绝，本地状态仍然清掉
                    warn!(
                        "【DLNA】停止投屏失败 device={} error={}",
                        entry.description.friendly_name, err.message
                    );
                }
            }
        }
        if let Some(session) = session {
            info!(
                "【DLNA】已断开投屏 device={} streamKey={}",
                udn, session.stream_key
            );
        }
    }

    // ------------------------------------------------------------------
    // 投屏中断自动恢复
    // ------------------------------------------------------------------

    /// 巡检一轮所有投屏会话。
    pub async fn recover_stalled_casts(self: &Arc<Self>) {
        let recovery = &self.config.livebridge.dlna.recovery;
        if !recovery.enabled {
            return;
        }
        let sessions: Vec<Arc<CastSession>> =
            self.sessions.read().unwrap().values().cloned().collect();
        if sessions.is_empty() {
            return;
        }
        let now = now_millis();
        for session in sessions {
            self.check_session(session, now).await;
        }
    }

    async fn check_session(self: &Arc<Self>, session: Arc<CastSession>, now: i64) {
        if !self.is_current_session(&session) {
            return;
        }
        let recovery = self.config.livebridge.dlna.recovery.clone();
        let stream = match self.stream_registry.find(&session.stream_key) {
            Some(stream) if stream.is_publishing() => stream,
            _ => return,
        };
        let entry = match self.devices.read().unwrap().get(&session.udn).cloned() {
            Some(entry) => entry,
            None => return,
        };

        if self.is_consumed(&session, &stream, &entry.description, now) {
            if session.status() != CastStatus::Playing {
                info!(
                    "【DLNA】设备恢复消费数据 device={} streamKey={} 状态={}",
                    entry.description.friendly_name,
                    session.stream_key,
                    session.status().as_str()
                );
            }
            session.on_consumed(now);
            return;
        }

        session.on_not_consumed(now);
        let stalled_for = now - session.stalled_since();
        if stalled_for < recovery.consume_timeout_ms {
            return;
        }
        session.on_grace_expired();
        if now < session.next_attempt_at() {
            return;
        }
        if recovery.retry_max_attempts > 0 && session.attempts() >= recovery.retry_max_attempts {
            if session.status() != CastStatus::Failed {
                warn!(
                    "【DLNA】自动重连达到上限，停止尝试 device={} streamKey={} 次数={}",
                    entry.description.friendly_name,
                    session.stream_key,
                    session.attempts()
                );
                session.gave_up(session.last_error());
            }
            return;
        }

        let transport = match self
            .soap_client
            .get_transport_state(entry.description.control_url.as_str())
            .await
        {
            Ok(transport) => transport,
            Err(err) => {
                // 设备不可达：大概率是电视正在重连 WiFi，等它回来再恢复
                debug!(
                    "【DLNA】设备不可达 device={} error={}",
                    entry.description.friendly_name, err.message
                );
                session.waiting_device(err.message, now + self.retry_backoff(1));
                self.request_device_refresh();
                return;
            }
        };

        let claims_playing = matches!(
            transport
                .as_deref()
                .map(|value| value.to_ascii_uppercase())
                .as_deref(),
            Some("PLAYING") | Some("TRANSITIONING")
        );
        if claims_playing && stalled_for < recovery.consume_timeout_ms * PLAYING_CONFIRM_FACTOR {
            session.defer(now + recovery.retry_backoff_ms.max(1_000));
            return;
        }

        let status = session.status();
        if status != CastStatus::Recovering && status != CastStatus::WaitingDevice {
            info!(
                "【DLNA】检测到投屏中断 device={} streamKey={} 状态={} 无消费={}ms",
                entry.description.friendly_name,
                session.stream_key,
                transport.as_deref().unwrap_or("-"),
                stalled_for
            );
        }
        self.attempt_recovery(&session, &entry, now).await;
    }

    fn is_consumed(
        &self,
        session: &CastSession,
        stream: &crate::stream::LiveStream,
        device: &DeviceDescription,
        now: i64,
    ) -> bool {
        let Some(device_ip) = device.control_url.host_str() else {
            return false;
        };
        if device_ip.trim().is_empty() {
            return false;
        }
        let recovery = &self.config.livebridge.dlna.recovery;
        if session.format == "hls" {
            self.consumption_tracker.is_actively_consumed(
                &session.stream_key,
                device_ip,
                now,
                recovery.consume_timeout_ms,
            )
        } else {
            stream.has_active_subscriber_from(device_ip, now, recovery.flv_active_window_ms)
        }
    }

    async fn attempt_recovery(&self, session: &CastSession, entry: &DeviceEntry, now: i64) {
        if !self.is_current_session(session) {
            return;
        }
        let retry_at = now + self.retry_backoff(session.attempts() + 1);
        session.begin_recovery(retry_at);
        // 先 Stop 一次，清掉设备上可能卡住的旧播放状态；设备拒绝也无所谓
        let _ = self
            .soap_client
            .stop(entry.description.control_url.as_str())
            .await;
        match self.push_to_device(&entry.description, session).await {
            Ok(()) => {
                session.recovered();
                info!(
                    "【DLNA】自动重连成功 device={} streamKey={} 第{}次",
                    entry.description.friendly_name,
                    session.stream_key,
                    session.attempts()
                );
            }
            Err(err) => {
                session.recovery_failed(err.message.clone(), retry_at);
                warn!(
                    "【DLNA】自动重连失败 device={} streamKey={} 第{}次 error={}",
                    entry.description.friendly_name,
                    session.stream_key,
                    session.attempts(),
                    err.message
                );
            }
        }
    }

    fn is_current_session(&self, session: &CastSession) -> bool {
        self.sessions
            .read()
            .unwrap()
            .get(&session.udn)
            .map(|current| std::ptr::eq(Arc::as_ptr(current), session as *const CastSession))
            .unwrap_or(false)
    }

    /// 投屏中断期间主动刷新设备列表：电视重连 WiFi 后可能换了 IP。
    fn request_device_refresh(self: &Arc<Self>) {
        let now = now_millis();
        if now - self.last_scan_attempt_at.load(Ordering::Relaxed) < RECOVERY_SCAN_INTERVAL_MS {
            return;
        }
        self.last_scan_attempt_at.store(now, Ordering::Relaxed);
        let me = self.clone();
        tokio::spawn(async move {
            let _guard = me.scan_lock.lock().await;
            if let Err(err) = me.scan_internal().await {
                warn!("【DLNA】重连期间扫描失败: {}", err);
            }
        });
    }

    fn retry_backoff(&self, attempt: i32) -> i64 {
        let recovery = &self.config.livebridge.dlna.recovery;
        let base = recovery.retry_backoff_ms.max(1_000);
        let max = recovery.retry_max_backoff_ms.max(base);
        let shift = (attempt - 1).clamp(0, 10) as u32;
        (base << shift).min(max)
    }

    /// 拼出设备能访问到的媒体地址前缀（必须用局域网 IP，不能用 localhost）。
    fn media_base(&self, requested_host: Option<&str>) -> Result<String, ApiError> {
        let configured = self.config.livebridge.dlna.public_base_url.trim();
        if !configured.is_empty() {
            return Ok(configured.trim_end_matches('/').to_string());
        }
        let mut host = requested_host.unwrap_or("").trim().to_string();
        if network::is_loopback(&host) {
            host = network::preferred().unwrap_or_default();
        }
        if host.trim().is_empty() {
            return Err(ApiError::new(
                StatusCode::INTERNAL_SERVER_ERROR,
                "NO_LAN_ADDRESS",
                "未找到本机局域网 IPv4 地址，请在配置中指定 livebridge.dlna.public-base-url",
            ));
        }
        if host.starts_with("http://") || host.starts_with("https://") {
            return Ok(host.trim_end_matches('/').to_string());
        }
        if host.contains(':') {
            Ok(format!("http://{}", host))
        } else {
            Ok(format!("http://{}:{}", host, self.http_port))
        }
    }

    fn require_enabled(&self) -> Result<(), ApiError> {
        if !self.config.livebridge.dlna.enabled {
            return Err(ApiError::bad_request(
                "DLNA_DISABLED",
                "DLNA 功能已关闭（livebridge.dlna.enabled=false）",
            ));
        }
        Ok(())
    }

    pub fn info(&self) -> DlnaInfo {
        let hosts = network::lan_ipv4();
        let preferred_host = hosts.first().cloned();
        DlnaInfo {
            enabled: self.config.livebridge.dlna.enabled,
            hosts,
            preferred_host,
            http_port: self.http_port,
            scan_timeout_ms: self.config.livebridge.dlna.scan_timeout_ms,
        }
    }

    pub fn cached_device_count(&self) -> usize {
        self.devices.read().unwrap().len()
    }

    pub fn casting_count(&self) -> usize {
        self.sessions.read().unwrap().len()
    }
}

fn normalize_format(format: Option<&str>) -> &'static str {
    if let Some(value) = format {
        if value.eq_ignore_ascii_case("hls") {
            return "hls";
        }
    }
    "flv"
}

async fn fetch_description(client: &reqwest::Client, location: &str) -> Option<DeviceDescription> {
    let uri = match Url::parse(location) {
        Ok(uri) => uri,
        Err(_) => return None,
    };
    match client
        .get(uri.clone())
        .timeout(Duration::from_secs(4))
        .send()
        .await
    {
        Ok(response) if response.status() == 200 => match response.text().await {
            Ok(body) => DeviceDescription::parse(&body, &uri),
            Err(err) => {
                debug!(
                    "【DLNA】读取设备描述失败 location={} error={}",
                    location, err
                );
                None
            }
        },
        Ok(response) => {
            debug!(
                "【DLNA】拉取设备描述返回非 200 location={} status={}",
                location,
                response.status()
            );
            None
        }
        Err(err) => {
            debug!(
                "【DLNA】拉取设备描述失败 location={} error={}",
                location, err
            );
            None
        }
    }
}

fn build_device_view(
    description: &DeviceDescription,
    online: bool,
    session: Option<&CastSession>,
    stream_online: bool,
) -> DeviceView {
    match session {
        None => DeviceView {
            udn: description.udn.clone(),
            name: description.friendly_name.clone(),
            model: description.model_name.clone(),
            manufacturer: description.manufacturer.clone(),
            online,
            stream_key: None,
            room_id: None,
            room_name: None,
            format: None,
            media_url: None,
            stream_online: false,
            casted_at: None,
            cast_status: None,
            reconnect_attempts: 0,
            last_consumed_at: None,
        },
        Some(session) => DeviceView {
            udn: description.udn.clone(),
            name: description.friendly_name.clone(),
            model: description.model_name.clone(),
            manufacturer: description.manufacturer.clone(),
            online,
            stream_key: Some(session.stream_key.clone()),
            room_id: Some(session.room_id.clone()),
            room_name: Some(session.room_name.clone()),
            format: Some(session.format.clone()),
            media_url: Some(session.media_url.clone()),
            stream_online,
            casted_at: Some(iso_from_millis(session.casted_at_ms)),
            cast_status: Some(session.status().as_str().to_string()),
            reconnect_attempts: session.attempts(),
            last_consumed_at: {
                let ms = session.last_consumed_at_ms();
                if ms > 0 {
                    Some(iso_from_millis(ms))
                } else {
                    None
                }
            },
        },
    }
}
