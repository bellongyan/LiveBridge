use livebridge::config::HlsConfig;
use livebridge::stream::ts::PACKET_SIZE;
use livebridge::stream::{AacConfig, AvcConfig, HlsStream};

const SPS: [u8; 8] = [0x67, 0x42, 0xC0, 0x1F, 0xDA, 0x01, 0xE0, 0x08];
const PPS: [u8; 4] = [0x68, 0xCE, 0x3C, 0x80];

fn video_payload(keyframe: bool) -> Vec<u8> {
    let nalu_size = if keyframe { 2000usize } else { 300usize };
    let mut out = vec![if keyframe { 0x17 } else { 0x27 }, 0x01, 0x00, 0x00, 0x00];
    out.extend_from_slice(&(nalu_size as u32).to_be_bytes());
    out.push(if keyframe { 0x65 } else { 0x41 });
    for i in 1..nalu_size {
        out.push(i as u8);
    }
    out
}

fn audio_payload() -> Vec<u8> {
    let mut payload = vec![0xAF, 0x01];
    for i in 2..322 {
        payload.push((i * 7) as u8);
    }
    payload
}

fn hls(target_ms: i64, playlist_size: usize, segment_max_count: usize) -> HlsStream {
    HlsStream::new(
        "test-key",
        HlsConfig {
            enabled: true,
            target_duration_ms: target_ms,
            playlist_size,
            segment_max_count,
        },
    )
}

#[test]
fn segments_are_valid_ts_and_playlist_is_parseable() {
    let hls = hls(1000, 6, 12);
    hls.set_avc_config(AvcConfig::new(4, SPS.to_vec(), PPS.to_vec()));
    hls.set_aac_config(AacConfig::new(2, 4, 2));

    for i in 0..30usize {
        let keyframe = i % 5 == 0;
        hls.write_video(
            i as i64 * 100,
            i as i64 * 100,
            keyframe,
            &video_payload(keyframe),
            5,
        );
        hls.write_audio(i as i64 * 100, &audio_payload(), 2);
    }
    hls.end();

    let playlist = hls.playlist();
    assert!(playlist.starts_with("#EXTM3U"));
    assert!(
        playlist.contains("#EXT-X-TARGETDURATION:1"),
        "目标时长应为 1 秒: {}",
        playlist
    );
    assert!(playlist.contains("#EXTINF:"));
    assert!(playlist.contains(".ts"));
    assert!(playlist.ends_with("#EXT-X-ENDLIST\n"));
    assert!(
        hls.segment_count() >= 2,
        "3 秒素材应至少切出 2 个切片，实际 {}",
        hls.segment_count()
    );

    for seq in 0..hls.segment_count() {
        let ts = hls.segment(seq).expect("切片不应为空");
        assert_eq!(ts.len() % PACKET_SIZE, 0, "TS 数据必须是 188 字节的整数倍");
        for offset in (0..ts.len()).step_by(PACKET_SIZE) {
            assert_eq!(ts[offset], 0x47, "每个 TS 包都应以 0x47 同步字节开始");
        }
    }
}

#[test]
fn media_sequence_increases_after_segment_eviction() {
    let hls = hls(100, 2, 2);
    hls.set_avc_config(AvcConfig::new(4, SPS.to_vec(), PPS.to_vec()));

    for i in 0..40usize {
        let keyframe = i % 2 == 0;
        hls.write_video(
            i as i64 * 100,
            i as i64 * 100,
            keyframe,
            &video_payload(keyframe),
            5,
        );
    }
    hls.end();

    assert_eq!(hls.segment_count(), 2, "保留策略应只留 2 个切片");
    let playlist = hls.playlist();
    assert!(
        playlist.contains("#EXT-X-MEDIA-SEQUENCE:18"),
        "首切片序号应为 18，实际: {}",
        playlist
    );
}

#[test]
fn video_packets_declare_adaptation_and_payload_with_pes_start_code() {
    let hls = hls(1000, 6, 12);
    hls.set_avc_config(AvcConfig::new(4, SPS.to_vec(), PPS.to_vec()));

    for i in 0..12usize {
        let keyframe = i % 6 == 0;
        hls.write_video(
            i as i64 * 100,
            i as i64 * 100,
            keyframe,
            &video_payload(keyframe),
            5,
        );
    }
    hls.end();

    let ts = hls.segment(0).expect("应产生切片");
    let mut video_packets = 0;
    let mut pes_starts = 0;
    for offset in (0..ts.len()).step_by(PACKET_SIZE) {
        let pid = ((ts[offset + 1] as usize & 0x1F) << 8) | ts[offset + 2] as usize;
        if pid != 0x0100 {
            continue;
        }
        video_packets += 1;
        let afc = (ts[offset + 3] >> 4) & 0x3;
        assert!(
            afc == 0x1 || afc == 0x3,
            "视频包 adaptation_field_control 必须是 0x1 或 0x3，实际 {}",
            afc
        );
        let mut payload = offset + 4;
        if afc == 0x3 {
            payload += 1 + ts[payload] as usize;
        }
        let pusi = (ts[offset + 1] & 0x40) != 0;
        if pusi {
            pes_starts += 1;
            assert_eq!(
                &ts[payload..payload + 4],
                &[0x00, 0x00, 0x01, 0xE0],
                "PES 起始包在负载起始处必须是 00 00 01 E0"
            );
        }
    }
    assert!(video_packets > 0, "切片中应包含视频包");
    assert_eq!(
        pes_starts, 12,
        "每帧视频对应一个 PES 起始，实际 {}",
        pes_starts
    );
}

#[test]
fn no_config_means_no_segments() {
    let hls = hls(1000, 6, 12);
    hls.write_video(0, 0, true, &video_payload(true), 5);
    hls.end();
    assert_eq!(hls.segment_count(), 0);
}
