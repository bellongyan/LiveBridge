use bytes::Bytes;
use futures_util::StreamExt;
use livebridge::config::HlsConfig;
use livebridge::error::now_millis;
use livebridge::stream::consumption::canonical_host;
use livebridge::stream::flv::{TYPE_AUDIO, TYPE_VIDEO};
use livebridge::stream::{ConsumptionTracker, LiveStream, StreamLimits};
use std::sync::Arc;
use std::time::Duration;
use tokio_util::sync::CancellationToken;

fn limits(hls_enabled: bool) -> StreamLimits {
    StreamLimits {
        flv_max_pending_bytes: 4 * 1024 * 1024,
        flv_gop_cache_max_bytes: 8 * 1024 * 1024,
        hls: HlsConfig {
            enabled: hls_enabled,
            ..HlsConfig::default()
        },
    }
}

fn new_stream(stream_key: &str, hls_enabled: bool) -> Arc<LiveStream> {
    Arc::new(LiveStream::new(stream_key, limits(hls_enabled)))
}

// ----------------------------------------------------------------------
// 消费状态
// ----------------------------------------------------------------------

#[test]
fn hls_access_record_determines_consumption() {
    let tracker = ConsumptionTracker::new();
    let now = now_millis();
    tracker.record_hls_access(Some("key1"), Some("192.168.1.20"));

    assert!(tracker.is_actively_consumed("key1", "192.168.1.20", now, 15_000));
    assert!(!tracker.is_actively_consumed("key1", "192.168.1.20", now + 20_000, 15_000));
    assert!(!tracker.is_actively_consumed("key1", "192.168.1.21", now, 15_000));
}

#[test]
fn equivalent_ipv4_forms_match() {
    let tracker = ConsumptionTracker::new();
    let now = now_millis();
    tracker.record_hls_access(Some("key1"), Some("::ffff:192.168.1.20"));
    assert!(tracker.is_actively_consumed("key1", "192.168.1.20", now, 15_000));
}

#[test]
fn canonical_host_normalizes_brackets_and_zone() {
    assert_eq!(
        canonical_host(Some("::ffff:192.168.1.20")),
        Some("192.168.1.20".to_string())
    );
    assert_eq!(
        canonical_host(Some("[192.168.1.20]")),
        Some("192.168.1.20".to_string())
    );
    assert_eq!(
        canonical_host(Some("fe80::1%en0")),
        Some("fe80:0:0:0:0:0:0:1".to_string())
    );
    assert_eq!(canonical_host(Some(" ")), None);
}

#[tokio::test]
async fn flv_consumption_uses_device_ip_and_recent_delivery() {
    let stream = new_stream("consume-key", false);
    assert!(stream.start_publish(CancellationToken::new()));

    let mut body = stream.flv_subscribe(Some("192.168.1.20".to_string()));
    let first = body.next().await;
    assert!(first.is_some(), "应能取出初始数据");

    let now = now_millis();
    assert!(stream.has_active_subscriber_from("192.168.1.20", now, 8_000));
    assert!(stream.has_active_subscriber_from("::ffff:192.168.1.20", now, 8_000));
    assert!(!stream.has_active_subscriber_from("192.168.1.21", now, 8_000));
    assert!(!stream.has_active_subscriber_from("192.168.1.20", now + 30_000, 8_000));
}

#[tokio::test]
async fn disconnected_flv_connection_without_frames_is_not_consuming() {
    let stream = new_stream("lazy-key", false);
    assert!(stream.start_publish(CancellationToken::new()));

    let _body = stream.flv_subscribe(Some("192.168.1.20".to_string()));
    assert!(!stream.has_active_subscriber_from("192.168.1.20", now_millis(), 8_000));
}

// ----------------------------------------------------------------------
// 音频序列头 / 裸帧
// ----------------------------------------------------------------------

const ASC: [u8; 2] = [0x11, 0x90];

fn audio_config_payload() -> Vec<u8> {
    let mut payload = vec![0xAF, 0x00];
    payload.extend_from_slice(&ASC);
    payload
}

fn audio_frame_payload(seq: u8) -> Vec<u8> {
    let mut payload = vec![0xAF, 0x01];
    for i in 2..34u8 {
        payload.push(seq.wrapping_mul(7).wrapping_add(i));
    }
    payload
}

fn concat(chunks: &[Bytes]) -> Vec<u8> {
    let mut out = Vec::new();
    for chunk in chunks {
        out.extend_from_slice(chunk);
    }
    out
}

fn contains(haystack: &[u8], needle: &[u8]) -> bool {
    haystack
        .windows(needle.len())
        .any(|window| window == needle)
}

#[test]
fn aac_sequence_header_is_parsed_into_hls_config() {
    let stream = new_stream("audiotest", true);
    assert!(stream.start_publish(CancellationToken::new()));

    stream.on_media(TYPE_AUDIO, 0, &audio_config_payload());

    let hls = stream.hls().expect("HLS 应按配置创建");
    let config = hls.aac_config().expect("应解析出 AAC 配置");
    assert_eq!(config.object_type, 2);
    assert_eq!(config.sample_rate_index, 3);
    assert_eq!(config.channel_config, 2);
}

#[tokio::test]
async fn aac_raw_frames_are_counted_and_new_viewer_gets_sequence_header() {
    let stream = new_stream("audiotest", true);
    assert!(stream.start_publish(CancellationToken::new()));

    stream.on_media(TYPE_AUDIO, 0, &audio_config_payload());
    for i in 1..=5u8 {
        stream.on_media(TYPE_AUDIO, i as i64 * 20, &audio_frame_payload(i));
    }
    assert_eq!(stream.audio_frames(), 5);

    let mut body = stream.flv_subscribe(Some("127.0.0.1".to_string()));
    let mut received = Vec::new();
    while let Ok(Some(Ok(chunk))) =
        tokio::time::timeout(Duration::from_millis(200), body.next()).await
    {
        received.push(chunk);
    }
    let initial = concat(&received);
    assert!(
        contains(&initial, &[0xAF, 0x00, ASC[0], ASC[1]]),
        "初始数据里应包含 AF 00 + ASC 音频序列头"
    );
}

// ----------------------------------------------------------------------
// 订阅者隔离与清理
// ----------------------------------------------------------------------

fn video_payload(keyframe: bool) -> Vec<u8> {
    let nalu_size = 128usize;
    let mut out = vec![if keyframe { 0x17 } else { 0x27 }, 0x01, 0x00, 0x00, 0x00];
    out.extend_from_slice(&(nalu_size as u32).to_be_bytes());
    out.push(if keyframe { 0x65 } else { 0x41 });
    for i in 1..nalu_size {
        out.push(i as u8);
    }
    out
}

#[tokio::test]
async fn one_subscriber_dropping_does_not_affect_publisher_or_others() {
    let stream = new_stream("failure-key", false);
    assert!(stream.start_publish(CancellationToken::new()));

    let mut healthy = stream.flv_subscribe(Some("127.0.0.1".to_string()));
    let bad = stream.flv_subscribe(Some("127.0.0.1".to_string()));
    assert_eq!(stream.viewer_count(), 2);

    // 模拟下游断开
    drop(bad);
    assert_eq!(stream.viewer_count(), 1);

    stream.on_media(TYPE_VIDEO, 0, &video_payload(true));
    stream.on_media(TYPE_VIDEO, 40, &video_payload(false));

    assert_eq!(stream.viewer_count(), 1);
    let mut received = Vec::new();
    for _ in 0..3 {
        let chunk = tokio::time::timeout(Duration::from_millis(200), healthy.next())
            .await
            .expect("超时")
            .expect("流应未结束")
            .expect("无错误");
        received.push(chunk);
    }
    assert!(received.len() >= 3, "正常观众应收到初始数据 + 两帧");
    let total = concat(&received);
    assert!(contains(&total, &[0x17, 0x01]), "应包含关键帧 tag");
}

#[tokio::test]
async fn dropping_subscription_removes_viewer() {
    let stream = new_stream("drop-key", false);
    assert!(stream.start_publish(CancellationToken::new()));
    {
        let _body = stream.flv_subscribe(Some("127.0.0.1".to_string()));
        assert_eq!(stream.viewer_count(), 1);
    }
    assert_eq!(stream.viewer_count(), 0);
}

#[tokio::test]
async fn stop_publish_completes_subscribers() {
    let stream = new_stream("stop-key", false);
    assert!(stream.start_publish(CancellationToken::new()));
    let mut body = stream.flv_subscribe(Some("127.0.0.1".to_string()));
    let _initial = body.next().await.expect("应有初始数据");
    stream.stop_publish();
    let next = tokio::time::timeout(Duration::from_millis(200), body.next())
        .await
        .expect("超时");
    assert!(next.is_none(), "推流结束后订阅应结束");
    assert_eq!(stream.viewer_count(), 0);
}

#[tokio::test]
async fn timestamp_base_is_normalized_for_far_future_streams() {
    let stream = new_stream("ts-key", false);
    assert!(stream.start_publish(CancellationToken::new()));
    let base = 9 * 24 * 3600 * 1000i64;
    stream.on_media(TYPE_VIDEO, base, &video_payload(true));
    let mut body = stream.flv_subscribe(Some("127.0.0.1".to_string()));
    let initial = body.next().await.unwrap().unwrap();
    let data = &initial[13..]; // skip FLV header
                               // 第 1 个 tag 是 video config 吗？这里只发了关键帧，gop 缓存里有一个 tag。
    assert_eq!(data[0], TYPE_VIDEO);
    let ts = ((data[4] as u32) << 16)
        | ((data[5] as u32) << 8)
        | (data[6] as u32)
        | ((data[7] as u32) << 24);
    assert_eq!(ts, 0, "异常起点应归零");
}
