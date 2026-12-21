use crate::config::Config;
use crate::stream::aac::AacConfig;
use crate::stream::avc::AvcConfig;
use crate::stream::consumption::canonical_host;
use crate::stream::flv::{self, TYPE_AUDIO, TYPE_SCRIPT, TYPE_VIDEO};
use crate::stream::hls::HlsStream;
use bytes::Bytes;
use futures_util::Stream;
use std::collections::{HashMap, VecDeque};
use std::future::Future;
use std::pin::Pin;
use std::sync::atomic::{AtomicI64, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::task::{Context, Poll};
use std::time::{SystemTime, UNIX_EPOCH};
use tokio::sync::Notify;
use tokio_util::sync::CancellationToken;
use tracing::{debug, info, warn};

#[derive(Debug, Clone)]
pub struct StreamLimits {
    pub flv_max_pending_bytes: usize,
    pub flv_gop_cache_max_bytes: usize,
    pub hls: crate::config::HlsConfig,
}

impl StreamLimits {
    pub fn from_config(config: &Config) -> Self {
        Self {
            flv_max_pending_bytes: config.livebridge.flv.max_pending_bytes,
            flv_gop_cache_max_bytes: config.livebridge.flv.gop_cache_max_bytes,
            hls: config.livebridge.hls.clone(),
        }
    }
}

impl Default for StreamLimits {
    fn default() -> Self {
        Self::from_config(&Config::default())
    }
}

struct StreamState {
    gop_cache: VecDeque<Bytes>,
    gop_cache_bytes: usize,
    script_tag: Option<Bytes>,
    video_config_tag: Option<Bytes>,
    audio_config_tag: Option<Bytes>,
    publishing: bool,
    publish_started_at: i64,
    publish_ended_at: i64,
    timestamp_base: i64,
    timestamp_base_resolved: bool,
    hls: Option<Arc<HlsStream>>,
    publisher_kick: Option<CancellationToken>,
    subscribers: HashMap<u64, Arc<FlvSubscriber>>,
}

/// 一条直播流在内存中的全部状态，是「推流接入」与「分发」之间的中枢。
pub struct LiveStream {
    stream_key: String,
    limits: StreamLimits,
    state: Mutex<StreamState>,
    video_frames: AtomicU64,
    audio_frames: AtomicU64,
    bytes_in: AtomicU64,
    total_viewers: AtomicU64,
    next_subscriber_id: AtomicU64,
}

impl LiveStream {
    pub fn new(stream_key: impl Into<String>, limits: StreamLimits) -> Self {
        Self {
            stream_key: stream_key.into(),
            limits,
            state: Mutex::new(StreamState {
                gop_cache: VecDeque::new(),
                gop_cache_bytes: 0,
                script_tag: None,
                video_config_tag: None,
                audio_config_tag: None,
                publishing: false,
                publish_started_at: 0,
                publish_ended_at: 0,
                timestamp_base: 0,
                timestamp_base_resolved: false,
                hls: None,
                publisher_kick: None,
                subscribers: HashMap::new(),
            }),
            video_frames: AtomicU64::new(0),
            audio_frames: AtomicU64::new(0),
            bytes_in: AtomicU64::new(0),
            total_viewers: AtomicU64::new(0),
            next_subscriber_id: AtomicU64::new(0),
        }
    }

    // ------------------------------------------------------------------
    // 推流会话
    // ------------------------------------------------------------------

    pub fn start_publish(&self, kick: CancellationToken) -> bool {
        let mut state = self.state.lock().unwrap();
        if state.publishing {
            return false;
        }
        state.publisher_kick = Some(kick);
        state.publishing = true;
        state.publish_started_at = now_millis();
        state.publish_ended_at = 0;
        state.gop_cache.clear();
        state.gop_cache_bytes = 0;
        state.script_tag = None;
        state.video_config_tag = None;
        state.audio_config_tag = None;
        self.video_frames.store(0, Ordering::Relaxed);
        self.audio_frames.store(0, Ordering::Relaxed);
        self.bytes_in.store(0, Ordering::Relaxed);
        state.timestamp_base = 0;
        state.timestamp_base_resolved = false;
        state.hls = if self.limits.hls.enabled {
            Some(Arc::new(HlsStream::new(
                self.stream_key.clone(),
                self.limits.hls.clone(),
            )))
        } else {
            None
        };
        info!("【直播】推流开始 streamKey={}", self.stream_key);
        true
    }

    pub fn stop_publish(&self) {
        let mut state = self.state.lock().unwrap();
        if !state.publishing {
            return;
        }
        state.publishing = false;
        state.publisher_kick = None;
        let duration_ms = if state.publish_started_at > 0 {
            now_millis() - state.publish_started_at
        } else {
            0
        };
        state.publish_started_at = 0;
        state.publish_ended_at = now_millis();
        let current_hls = state.hls.clone();
        if let Some(hls) = current_hls {
            hls.end();
        }
        for subscriber in state.subscribers.values() {
            subscriber.complete();
        }
        state.subscribers.clear();
        state.gop_cache.clear();
        state.gop_cache_bytes = 0;
        state.script_tag = None;
        state.video_config_tag = None;
        state.audio_config_tag = None;
        info!(
            "【直播】推流结束 streamKey={} 时长={}ms 视频帧={} 音频帧={} 接收={}KB",
            self.stream_key,
            duration_ms,
            self.video_frames.load(Ordering::Relaxed),
            self.audio_frames.load(Ordering::Relaxed),
            self.bytes_in.load(Ordering::Relaxed) / 1024
        );
    }

    pub fn kick_publisher(&self) {
        let token = self.state.lock().unwrap().publisher_kick.clone();
        if let Some(token) = token {
            token.cancel();
        }
    }

    pub fn is_publishing(&self) -> bool {
        self.state.lock().unwrap().publishing
    }

    pub fn publish_started_at(&self) -> i64 {
        self.state.lock().unwrap().publish_started_at
    }

    pub fn publish_ended_at(&self) -> i64 {
        self.state.lock().unwrap().publish_ended_at
    }

    pub fn uptime_ms(&self) -> i64 {
        let started = self.publish_started_at();
        if started > 0 {
            now_millis() - started
        } else {
            0
        }
    }

    // ------------------------------------------------------------------
    // 媒体数据处理
    // ------------------------------------------------------------------

    pub fn on_media(&self, tag_type: u8, timestamp_ms: i64, payload: &[u8]) {
        if payload.is_empty() {
            return;
        }
        self.bytes_in
            .fetch_add(payload.len() as u64, Ordering::Relaxed);
        let mut state = self.state.lock().unwrap();
        if !state.publishing {
            return;
        }
        let timestamp = normalize_timestamp(
            &mut state,
            tag_type,
            payload,
            timestamp_ms,
            &self.stream_key,
        );
        match tag_type {
            TYPE_SCRIPT => {
                let tag = flv::tag(TYPE_SCRIPT, timestamp, payload);
                state.script_tag = Some(tag.clone());
                self.push(&mut state, tag, false);
            }
            TYPE_VIDEO => self.on_video(&mut state, timestamp, payload),
            TYPE_AUDIO => self.on_audio(&mut state, timestamp, payload),
            _ => {}
        }
    }

    fn on_video(&self, state: &mut StreamState, timestamp_ms: i64, payload: &[u8]) {
        let frame_type = (payload[0] >> 4) & 0x0F;
        let keyframe = frame_type == 1;
        let codec_id = payload[0] & 0x0F;
        if codec_id != 7 || payload.len() < 5 {
            let tag = flv::tag(TYPE_VIDEO, timestamp_ms, payload);
            self.push(state, tag, keyframe);
            return;
        }
        let avc_packet_type = payload[1];
        match avc_packet_type {
            0 => {
                let tag = flv::tag(TYPE_VIDEO, timestamp_ms, payload);
                state.video_config_tag = Some(tag.clone());
                if let Some(hls) = state.hls.clone() {
                    if let Some(config) = AvcConfig::parse(payload, 5) {
                        info!(
                            "【直播】收到 H.264 序列头 streamKey={} lengthSize={} sps={}B pps={}B",
                            self.stream_key,
                            config.length_size,
                            config.sps.len(),
                            config.pps.len()
                        );
                        hls.set_avc_config(config);
                    }
                }
                self.push(state, tag, false);
            }
            1 => {
                self.video_frames.fetch_add(1, Ordering::Relaxed);
                let tag = flv::tag(TYPE_VIDEO, timestamp_ms, payload);
                self.push(state, tag, keyframe);
                if let Some(hls) = state.hls.clone() {
                    let composition_time = read_signed_24(payload, 2) as i64;
                    hls.write_video(
                        timestamp_ms,
                        timestamp_ms + composition_time,
                        keyframe,
                        payload,
                        5,
                    );
                }
            }
            _ => {}
        }
    }

    fn on_audio(&self, state: &mut StreamState, timestamp_ms: i64, payload: &[u8]) {
        let sound_format = (payload[0] >> 4) & 0x0F;
        if sound_format == 10 && payload.len() > 2 {
            let aac_packet_type = payload[1];
            if aac_packet_type == 0 {
                let tag = flv::tag(TYPE_AUDIO, timestamp_ms, payload);
                state.audio_config_tag = Some(tag.clone());
                if let Some(hls) = state.hls.clone() {
                    if let Some(config) = AacConfig::parse(payload, 2) {
                        info!(
                            "【直播】收到 AAC 序列头 streamKey={} objectType={} sampleRate={}Hz channels={}",
                            self.stream_key,
                            config.object_type,
                            config.sample_rate(),
                            config.channel_config
                        );
                        hls.set_aac_config(config);
                    }
                }
                self.push(state, tag, false);
                return;
            }
            self.audio_frames.fetch_add(1, Ordering::Relaxed);
            let tag = flv::tag(TYPE_AUDIO, timestamp_ms, payload);
            self.push(state, tag, false);
            if let Some(hls) = state.hls.clone() {
                hls.write_audio(timestamp_ms, payload, 2);
            }
            return;
        }
        self.audio_frames.fetch_add(1, Ordering::Relaxed);
        let tag = flv::tag(TYPE_AUDIO, timestamp_ms, payload);
        self.push(state, tag, false);
    }

    fn push(&self, state: &mut StreamState, tag: Bytes, keyframe: bool) {
        if keyframe {
            state.gop_cache.clear();
            state.gop_cache_bytes = 0;
        }
        if keyframe || !state.gop_cache.is_empty() {
            let len = tag.len();
            state.gop_cache.push_back(tag.clone());
            state.gop_cache_bytes += len;
            let max_bytes = self.limits.flv_gop_cache_max_bytes;
            while state.gop_cache_bytes > max_bytes && state.gop_cache.len() > 1 {
                if let Some(removed) = state.gop_cache.pop_front() {
                    state.gop_cache_bytes -= removed.len();
                }
            }
        }
        for subscriber in state.subscribers.values() {
            subscriber.offer(&tag, keyframe);
        }
    }

    // ------------------------------------------------------------------
    // 订阅
    // ------------------------------------------------------------------

    pub fn flv_subscribe(self: &Arc<Self>, remote_address: Option<String>) -> FlvByteStream {
        let subscriber = Arc::new(FlvSubscriber::new(
            self.stream_key.clone(),
            self.limits.flv_max_pending_bytes,
            remote_address,
        ));
        let subscriber_id = self.next_subscriber_id.fetch_add(1, Ordering::Relaxed) + 1;
        {
            let mut state = self.state.lock().unwrap();
            let initial = build_initial_bytes(&state);
            subscriber.start(Bytes::from(initial));
            state.subscribers.insert(subscriber_id, subscriber.clone());
            self.total_viewers.fetch_add(1, Ordering::Relaxed);
            info!(
                "【FLV】新观众接入 streamKey={} 当前观众={}",
                self.stream_key,
                state.subscribers.len()
            );
        }
        FlvByteStream::new(self.clone(), subscriber, subscriber_id)
    }

    pub fn remove_subscriber(&self, subscriber_id: u64) {
        let mut state = self.state.lock().unwrap();
        if state.subscribers.remove(&subscriber_id).is_some() {
            info!(
                "【FLV】观众离开 streamKey={} 当前观众={}",
                self.stream_key,
                state.subscribers.len()
            );
        }
    }

    /// 指定 IP 的观众是否仍在消费数据（订阅者存在且近期真正取出过数据）。
    pub fn has_active_subscriber_from(&self, address: &str, now: i64, idle_ms: i64) -> bool {
        let Some(target) = canonical_host(Some(address)) else {
            return false;
        };
        let state = self.state.lock().unwrap();
        for subscriber in state.subscribers.values() {
            if !subscriber.is_delivering(now, idle_ms) {
                continue;
            }
            if canonical_host(subscriber.remote_address()) == Some(target.clone()) {
                return true;
            }
        }
        false
    }

    // ------------------------------------------------------------------
    // 统计
    // ------------------------------------------------------------------

    pub fn stream_key(&self) -> &str {
        &self.stream_key
    }

    pub fn viewer_count(&self) -> usize {
        self.state.lock().unwrap().subscribers.len()
    }

    pub fn total_viewers(&self) -> u64 {
        self.total_viewers.load(Ordering::Relaxed)
    }

    pub fn video_frames(&self) -> u64 {
        self.video_frames.load(Ordering::Relaxed)
    }

    pub fn audio_frames(&self) -> u64 {
        self.audio_frames.load(Ordering::Relaxed)
    }

    pub fn bytes_in(&self) -> u64 {
        self.bytes_in.load(Ordering::Relaxed)
    }

    pub fn hls(&self) -> Option<Arc<HlsStream>> {
        self.state.lock().unwrap().hls.clone()
    }
}

fn build_initial_bytes(state: &StreamState) -> Vec<u8> {
    let mut has_video = state.video_config_tag.is_some() || !state.gop_cache.is_empty();
    let mut has_audio = state.audio_config_tag.is_some();
    if !has_video && !has_audio {
        has_video = true;
        has_audio = true;
    }
    let mut out = Vec::with_capacity(64 * 1024);
    out.extend_from_slice(&flv::file_header(has_audio, has_video));
    if let Some(tag) = &state.script_tag {
        out.extend_from_slice(tag);
    }
    if let Some(tag) = &state.video_config_tag {
        out.extend_from_slice(tag);
    }
    if let Some(tag) = &state.audio_config_tag {
        out.extend_from_slice(tag);
    }
    for tag in &state.gop_cache {
        out.extend_from_slice(tag);
    }
    out
}

fn normalize_timestamp(
    state: &mut StreamState,
    tag_type: u8,
    payload: &[u8],
    timestamp_ms: i64,
    stream_key: &str,
) -> i64 {
    if !state.timestamp_base_resolved && is_media_frame(tag_type, payload) {
        state.timestamp_base_resolved = true;
        state.timestamp_base = if timestamp_ms > 3_600_000 {
            timestamp_ms
        } else {
            0
        };
        if state.timestamp_base > 0 {
            info!(
                "【直播】时间戳起点异常（{}ms），已归零 streamKey={}",
                state.timestamp_base, stream_key
            );
        }
    }
    (timestamp_ms - state.timestamp_base).max(0)
}

fn is_media_frame(tag_type: u8, payload: &[u8]) -> bool {
    if payload.len() < 2 {
        return false;
    }
    if tag_type == TYPE_VIDEO {
        return payload[1] == 1;
    }
    if tag_type == TYPE_AUDIO {
        let sound_format = (payload[0] >> 4) & 0x0F;
        return sound_format != 10 || payload[1] == 1;
    }
    false
}

fn read_signed_24(data: &[u8], offset: usize) -> i32 {
    let value = ((data[offset] as i32) << 16)
        | ((data[offset + 1] as i32) << 8)
        | (data[offset + 2] as i32);
    if value & 0x80_0000 != 0 {
        value - 0x100_0000
    } else {
        value
    }
}

fn now_millis() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

// ----------------------------------------------------------------------
// FLV 订阅者
// ----------------------------------------------------------------------

struct SubscriberState {
    queue: VecDeque<Bytes>,
    pending_bytes: usize,
    started: bool,
    completed: bool,
    cancelled: bool,
    dropped_frames: u64,
    dropped_bytes: u64,
}

pub struct FlvSubscriber {
    stream_key: String,
    max_pending_bytes: usize,
    remote_address: Option<String>,
    state: Mutex<SubscriberState>,
    notify: Notify,
    last_delivered_at: AtomicI64,
}

impl FlvSubscriber {
    fn new(stream_key: String, max_pending_bytes: usize, remote_address: Option<String>) -> Self {
        Self {
            stream_key,
            max_pending_bytes,
            remote_address,
            state: Mutex::new(SubscriberState {
                queue: VecDeque::new(),
                pending_bytes: 0,
                started: false,
                completed: false,
                cancelled: false,
                dropped_frames: 0,
                dropped_bytes: 0,
            }),
            notify: Notify::new(),
            last_delivered_at: AtomicI64::new(0),
        }
    }

    fn remote_address(&self) -> Option<&str> {
        self.remote_address.as_deref()
    }

    /// 该订阅者是否仍在正常收数据（而不是 TCP 已死、写不出去）。
    fn is_delivering(&self, now: i64, idle_ms: i64) -> bool {
        let delivered_at = self.last_delivered_at.load(Ordering::Relaxed);
        delivered_at > 0 && now - delivered_at <= idle_ms
    }

    fn start(&self, initial_bytes: Bytes) {
        let mut state = self.state.lock().unwrap();
        let len = initial_bytes.len();
        state.queue.push_back(initial_bytes);
        state.pending_bytes = len;
        state.started = true;
    }

    fn offer(&self, tag: &Bytes, keyframe: bool) {
        let mut state = self.state.lock().unwrap();
        if state.cancelled || state.completed || !state.started {
            return;
        }
        if state.pending_bytes + tag.len() > self.max_pending_bytes {
            if !keyframe {
                state.dropped_frames += 1;
                state.dropped_bytes += tag.len() as u64;
                return;
            }
            warn!(
                "【FLV】订阅者消费过慢，丢弃{}帧/{}KB积压 streamKey={}",
                state.dropped_frames,
                (state.dropped_bytes + state.pending_bytes as u64) / 1024,
                self.stream_key
            );
            state.queue.clear();
            state.pending_bytes = 0;
            state.dropped_frames = 0;
            state.dropped_bytes = 0;
        }
        state.queue.push_back(tag.clone());
        state.pending_bytes += tag.len();
        drop(state);
        self.notify.notify_one();
    }

    fn complete(&self) {
        {
            let mut state = self.state.lock().unwrap();
            if state.cancelled || state.completed {
                return;
            }
            state.completed = true;
        }
        self.notify.notify_one();
    }

    fn cancel_local(&self) {
        {
            let mut state = self.state.lock().unwrap();
            if state.cancelled {
                return;
            }
            state.cancelled = true;
            state.queue.clear();
            state.pending_bytes = 0;
        }
        self.notify.notify_one();
    }

    async fn next_chunk(&self) -> Option<Bytes> {
        loop {
            let notified = self.notify.notified();
            {
                let mut state = self.state.lock().unwrap();
                if state.cancelled {
                    return None;
                }
                if let Some(item) = state.queue.pop_front() {
                    state.pending_bytes = state.pending_bytes.saturating_sub(item.len());
                    drop(state);
                    self.last_delivered_at
                        .store(now_millis(), Ordering::Relaxed);
                    return Some(item);
                }
                if state.completed {
                    return None;
                }
            }
            notified.await;
        }
    }

    #[allow(dead_code)]
    fn dropped_frames(&self) -> u64 {
        self.state.lock().unwrap().dropped_frames
    }
}

/// 单个 HTTP-FLV 观众的响应流：从订阅队列拉取数据；
/// 被丢弃（客户端断开）时自动从 LiveStream 移除。
pub struct FlvByteStream {
    stream: Arc<LiveStream>,
    subscriber: Arc<FlvSubscriber>,
    subscriber_id: u64,
    done: bool,
    pending: Option<Pin<Box<dyn Future<Output = Option<Bytes>> + Send>>>,
}

impl FlvByteStream {
    fn new(stream: Arc<LiveStream>, subscriber: Arc<FlvSubscriber>, subscriber_id: u64) -> Self {
        Self {
            stream,
            subscriber,
            subscriber_id,
            done: false,
            pending: None,
        }
    }
}

impl Drop for FlvByteStream {
    fn drop(&mut self) {
        self.subscriber.cancel_local();
        self.stream.remove_subscriber(self.subscriber_id);
    }
}

impl Stream for FlvByteStream {
    type Item = Result<Bytes, std::io::Error>;

    fn poll_next(self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
        let this = self.get_mut();
        if this.done {
            return Poll::Ready(None);
        }
        if this.pending.is_none() {
            let subscriber = this.subscriber.clone();
            this.pending = Some(Box::pin(async move { subscriber.next_chunk().await }));
        }
        match this.pending.as_mut().unwrap().as_mut().poll(cx) {
            Poll::Pending => Poll::Pending,
            Poll::Ready(item) => {
                this.pending = None;
                if item.is_none() {
                    this.done = true;
                    debug!("【FLV】订阅流结束 streamKey={}", this.stream.stream_key());
                }
                Poll::Ready(item.map(Ok))
            }
        }
    }
}
