use crate::config::HlsConfig;
use crate::stream::aac::AacConfig;
use crate::stream::avc::AvcConfig;
use crate::stream::ts::TsMuxer;
use bytes::Bytes;
use std::collections::VecDeque;
use std::sync::Mutex;
use tracing::info;

/// 时间基准：让 PTS 从 1 秒开始，避免时间戳为 0 引起部分播放器异常。
const TIME_BASE_90K: i64 = 90_000;
/// 切片最短时长：低于这个值不单独成片。
const MIN_SEGMENT_MS: i64 = 500;

#[derive(Debug, Clone)]
pub struct Segment {
    pub sequence: i64,
    pub duration: f64,
    pub data: Bytes,
}

struct HlsInner {
    muxer: TsMuxer,
    segments: VecDeque<Segment>,
    avc_config: Option<AvcConfig>,
    aac_config: Option<AacConfig>,
    next_sequence: i64,
    first_sequence: i64,
    segment_start_dts: i64,
    last_dts: i64,
    segment_open: bool,
    ended: bool,
    total_bytes: u64,
}

/// 单条直播流的 HLS 切片器（内存实现，不落盘）。
pub struct HlsStream {
    stream_key: String,
    config: HlsConfig,
    inner: Mutex<HlsInner>,
}

impl HlsStream {
    pub fn new(stream_key: impl Into<String>, config: HlsConfig) -> Self {
        Self {
            stream_key: stream_key.into(),
            config,
            inner: Mutex::new(HlsInner {
                muxer: TsMuxer::new(),
                segments: VecDeque::new(),
                avc_config: None,
                aac_config: None,
                next_sequence: 0,
                first_sequence: 0,
                segment_start_dts: -1,
                last_dts: -1,
                segment_open: false,
                ended: false,
                total_bytes: 0,
            }),
        }
    }

    pub fn set_avc_config(&self, config: AvcConfig) {
        self.inner.lock().unwrap().avc_config = Some(config);
    }

    pub fn set_aac_config(&self, config: AacConfig) {
        self.inner.lock().unwrap().aac_config = Some(config);
    }

    pub fn aac_config(&self) -> Option<AacConfig> {
        self.inner.lock().unwrap().aac_config.clone()
    }

    pub fn avc_config(&self) -> Option<AvcConfig> {
        self.inner.lock().unwrap().avc_config.clone()
    }

    pub fn write_video(
        &self,
        dts_ms: i64,
        pts_ms: i64,
        keyframe: bool,
        payload: &[u8],
        offset: usize,
    ) {
        let mut inner = self.inner.lock().unwrap();
        let Some(avc) = inner.avc_config.clone() else {
            return;
        };
        if inner.ended {
            return;
        }
        if keyframe && inner.segment_open {
            let span = dts_ms - inner.segment_start_dts;
            if span >= self.config.target_duration_ms && span >= self.min_segment_ms() {
                Self::close_segment(&self.config, &self.stream_key, &mut inner, dts_ms);
            }
        }
        if !inner.segment_open {
            Self::open_segment(&mut inner, dts_ms);
        }
        let dts90k = to_90k(dts_ms);
        let pts90k = to_90k(pts_ms).max(dts90k);
        let annex_b = to_annex_b(&avc, payload, offset, keyframe);
        if annex_b.is_empty() {
            return;
        }
        inner.muxer.write_video(pts90k, dts90k, keyframe, &annex_b);
        inner.last_dts = dts_ms;
    }

    pub fn write_audio(&self, pts_ms: i64, payload: &[u8], offset: usize) {
        let mut inner = self.inner.lock().unwrap();
        let Some(aac) = inner.aac_config.clone() else {
            return;
        };
        if inner.ended || payload.len() <= offset {
            return;
        }
        if !inner.segment_open {
            Self::open_segment(&mut inner, pts_ms);
        }
        let frame = with_adts_header(&aac, payload, offset);
        inner.muxer.write_audio(to_90k(pts_ms), &frame);
        if inner.last_dts < 0 || pts_ms > inner.last_dts {
            inner.last_dts = pts_ms;
        }
    }

    pub fn playlist(&self) -> String {
        let inner = self.inner.lock().unwrap();
        let mut sb = String::with_capacity(512);
        sb.push_str("#EXTM3U\n");
        sb.push_str("#EXT-X-VERSION:3\n");
        sb.push_str(&format!(
            "#EXT-X-TARGETDURATION:{}\n",
            target_duration_seconds(&inner.segments)
        ));
        sb.push_str(&format!("#EXT-X-MEDIA-SEQUENCE:{}\n", inner.first_sequence));
        sb.push_str("#EXT-X-INDEPENDENT-SEGMENTS\n");
        for segment in &inner.segments {
            sb.push_str(&format!(
                "#EXTINF:{:.3},\n{}.ts\n",
                segment.duration, segment.sequence
            ));
        }
        if inner.ended {
            sb.push_str("#EXT-X-ENDLIST\n");
        }
        sb
    }

    pub fn segment(&self, sequence: i64) -> Option<Bytes> {
        let inner = self.inner.lock().unwrap();
        inner
            .segments
            .iter()
            .find(|segment| segment.sequence == sequence)
            .map(|segment| segment.data.clone())
    }

    pub fn end(&self) {
        let mut inner = self.inner.lock().unwrap();
        if inner.ended {
            return;
        }
        if inner.segment_open {
            let end_dts = inner.last_dts.max(inner.segment_start_dts);
            Self::close_segment(&self.config, &self.stream_key, &mut inner, end_dts);
        }
        inner.ended = true;
        info!(
            "【HLS】切片结束 streamKey={} 共{}个切片 累计{}KB",
            self.stream_key,
            inner.next_sequence - inner.first_sequence,
            inner.total_bytes / 1024
        );
    }

    pub fn ended(&self) -> bool {
        self.inner.lock().unwrap().ended
    }

    pub fn segment_count(&self) -> i64 {
        let inner = self.inner.lock().unwrap();
        inner.next_sequence - inner.first_sequence
    }

    pub fn segment_durations(&self) -> Vec<f64> {
        self.inner
            .lock()
            .unwrap()
            .segments
            .iter()
            .map(|s| s.duration)
            .collect()
    }

    fn min_segment_ms(&self) -> i64 {
        MIN_SEGMENT_MS.min(self.config.target_duration_ms)
    }

    fn open_segment(inner: &mut HlsInner, start_dts: i64) {
        inner.muxer.start_segment();
        inner.segment_start_dts = start_dts;
        inner.segment_open = true;
    }

    fn close_segment(config: &HlsConfig, stream_key: &str, inner: &mut HlsInner, end_dts: i64) {
        let data = inner.muxer.take();
        inner.segment_open = false;
        if data.is_empty() {
            return;
        }
        let duration = ((end_dts - inner.segment_start_dts) as f64 / 1000.0).max(0.001);
        let sequence = inner.next_sequence;
        inner.next_sequence += 1;
        let data_len = data.len() as u64;
        inner.segments.push_back(Segment {
            sequence,
            duration,
            data: Bytes::from(data),
        });
        inner.total_bytes += data_len;
        let retention = config.playlist_size.max(config.segment_max_count);
        while inner.segments.len() > retention {
            inner.segments.pop_front();
            inner.first_sequence += 1;
        }
        let _ = stream_key;
    }
}

fn to_90k(ms: i64) -> i64 {
    TIME_BASE_90K + ms * 90
}

fn target_duration_seconds(segments: &VecDeque<Segment>) -> i64 {
    let mut max = 0.0f64;
    for segment in segments {
        max = max.max(segment.duration);
    }
    (max.ceil() as i64).max(1)
}

fn to_annex_b(config: &AvcConfig, payload: &[u8], offset: usize, keyframe: bool) -> Vec<u8> {
    let mut out = Vec::with_capacity(payload.len() + 64);
    if keyframe {
        write_start_code(&mut out);
        out.extend_from_slice(&config.sps);
        write_start_code(&mut out);
        out.extend_from_slice(&config.pps);
    }
    let length_size = config.length_size;
    let mut p = offset;
    while p + length_size <= payload.len() {
        let mut nal_length = 0usize;
        for i in 0..length_size {
            nal_length = (nal_length << 8) | payload[p + i] as usize;
        }
        p += length_size;
        if nal_length == 0 || p + nal_length > payload.len() {
            break;
        }
        write_start_code(&mut out);
        out.extend_from_slice(&payload[p..p + nal_length]);
        p += nal_length;
    }
    out
}

fn write_start_code(out: &mut Vec<u8>) {
    out.extend_from_slice(&[0x00, 0x00, 0x00, 0x01]);
}

/// 为裸 AAC 帧补 7 字节 ADTS 头（无 CRC）。
fn with_adts_header(config: &AacConfig, payload: &[u8], offset: usize) -> Vec<u8> {
    let raw_length = payload.len() - offset;
    let frame_length = (raw_length + 7) as i32;
    let mut frame = Vec::with_capacity(frame_length as usize);
    frame.push(0xFF);
    frame.push(0xF1);
    frame.push(
        (((config.object_type - 1) << 6)
            | (config.sample_rate_index << 2)
            | ((config.channel_config >> 2) & 0x01)) as u8,
    );
    frame.push((((config.channel_config & 0x03) << 6) | ((frame_length >> 11) & 0x03)) as u8);
    frame.push(((frame_length >> 3) & 0xFF) as u8);
    frame.push((((frame_length & 0x07) << 5) | 0x1F) as u8);
    frame.push(0xFC);
    frame.extend_from_slice(&payload[offset..]);
    frame
}
