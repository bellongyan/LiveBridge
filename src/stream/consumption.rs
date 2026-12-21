use std::collections::HashMap;
use std::net::IpAddr;
use std::str::FromStr;
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

/// 记录 HLS 观众（按远端 IP）最近一次拉取切片的时间。
/// FLV 是一条长连接，订阅者本身就能代表消费状态；HLS 是短连接轮询，
/// 只能靠「最近有没有请求」判断设备是否还在播放。
const ENTRY_TTL_MS: i64 = 10 * 60_000;
const PRUNE_INTERVAL_MS: i64 = 60_000;

struct TrackerInner {
    hls_access: HashMap<String, HashMap<String, i64>>,
    last_prune_at: i64,
}

pub struct ConsumptionTracker {
    inner: Mutex<TrackerInner>,
}

impl Default for ConsumptionTracker {
    fn default() -> Self {
        Self::new()
    }
}

impl ConsumptionTracker {
    pub fn new() -> Self {
        Self {
            inner: Mutex::new(TrackerInner {
                hls_access: HashMap::new(),
                last_prune_at: SystemTime::now()
                    .duration_since(UNIX_EPOCH)
                    .map(|d| d.as_millis() as i64)
                    .unwrap_or(0),
            }),
        }
    }

    /// 记录一次成功的 HLS 播放列表/切片请求。
    pub fn record_hls_access(&self, stream_key: Option<&str>, remote_address: Option<&str>) {
        let address = canonical_host(remote_address);
        let (Some(stream_key), Some(address)) = (stream_key, address) else {
            return;
        };
        let now = now_millis();
        let mut inner = self.inner.lock().unwrap();
        inner
            .hls_access
            .entry(stream_key.to_string())
            .or_default()
            .insert(address, now);
        if now - inner.last_prune_at < PRUNE_INTERVAL_MS {
            return;
        }
        inner.last_prune_at = now;
        inner.hls_access.retain(|_, by_address| {
            by_address.retain(|_, last| now - *last <= ENTRY_TTL_MS);
            !by_address.is_empty()
        });
    }

    /// 该 IP 是否在 `idle_ms` 内拉取过 HLS 数据。
    pub fn is_actively_consumed(
        &self,
        stream_key: &str,
        address: &str,
        now: i64,
        idle_ms: i64,
    ) -> bool {
        let Some(target) = canonical_host(Some(address)) else {
            return false;
        };
        let inner = self.inner.lock().unwrap();
        let Some(by_address) = inner.hls_access.get(stream_key) else {
            return false;
        };
        let Some(last_access_at) = by_address.get(&target) else {
            return false;
        };
        now - *last_access_at <= idle_ms
    }
}

/// 统一地址写法，保证同一台设备在不同的 IPv4/IPv6 表示下也能匹配上。
pub fn canonical_host(host: Option<&str>) -> Option<String> {
    let host = host?;
    let mut value = host.trim();
    if value.is_empty() {
        return None;
    }
    if value.starts_with('[') && value.ends_with(']') {
        value = &value[1..value.len() - 1];
    }
    if let Some(zone) = value.find('%') {
        if zone > 0 {
            value = &value[..zone];
        }
    }
    if value.len() >= 7 && value[..7].eq_ignore_ascii_case("::ffff:") {
        value = &value[7..];
    }
    if value.contains(':') || is_ipv4_literal(value) {
        if let Ok(ip) = IpAddr::from_str(value) {
            return Some(format_ip(ip));
        }
    }
    Some(value.to_ascii_lowercase())
}

fn is_ipv4_literal(value: &str) -> bool {
    !value.is_empty() && value.bytes().all(|b| b.is_ascii_digit() || b == b'.')
}

fn format_ip(ip: IpAddr) -> String {
    match ip {
        IpAddr::V4(v4) => v4.to_string(),
        IpAddr::V6(v6) => v6
            .segments()
            .iter()
            .map(|segment| format!("{:x}", segment))
            .collect::<Vec<_>>()
            .join(":"),
    }
}

fn now_millis() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}
