package io.livebridge.stream;

import io.livebridge.config.LiveBridgeProperties;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HLS 切片与 MPEG-TS 复用器的结构校验：不依赖任何外部工具，纯字节级断言。
 */
class HlsStreamTest {

    private static final byte[] SPS = {(byte) 0x67, 0x42, (byte) 0xC0, 0x1F, (byte) 0xDA, 0x01, (byte) 0xE0, 0x08};
    private static final byte[] PPS = {(byte) 0x68, (byte) 0xCE, 0x3C, (byte) 0x80};

    @Test
    void 切片应为合法TS包并且播放列表可解析() {
        LiveBridgeProperties.Hls config = new LiveBridgeProperties.Hls(true, 1000, 6, 12);
        HlsStream hls = new HlsStream("test-key", config);
        hls.setAvcConfig(new AvcConfig(4, SPS, PPS));
        hls.setAacConfig(new AacConfig(2, 4, 2));

        // 每 100ms 一帧、每 5 帧一个关键帧，共 3 秒 -> 按 1s 目标时长应产生多个切片
        for (int i = 0; i < 30; i++) {
            boolean keyframe = i % 5 == 0;
            hls.writeVideo(i * 100L, i * 100L, keyframe, videoPayload(keyframe), 5);
            hls.writeAudio(i * 100L, audioPayload(), 2);
        }
        hls.end();

        String playlist = hls.playlist();
        assertTrue(playlist.startsWith("#EXTM3U"), "播放列表应以 #EXTM3U 开头");
        assertTrue(playlist.contains("#EXT-X-TARGETDURATION:1"), "目标时长应为 1 秒: " + playlist);
        assertTrue(playlist.contains("#EXTINF:"), "应包含切片时长");
        assertTrue(playlist.contains(".ts"), "应包含切片地址");
        assertTrue(playlist.endsWith("#EXT-X-ENDLIST\n"), "结束后应追加 ENDLIST");

        assertTrue(hls.segmentCount() >= 2, "3 秒素材应至少切出 2 个切片，实际 " + hls.segmentCount());

        for (long seq = 0; seq < hls.segmentCount(); seq++) {
            byte[] ts = hls.segment(seq);
            assertNotNull(ts, "切片 " + seq + " 不应为空");
            assertEquals(0, ts.length % TsMuxer.PACKET_SIZE, "TS 数据必须是 188 字节的整数倍");
            for (int offset = 0; offset < ts.length; offset += TsMuxer.PACKET_SIZE) {
                assertEquals(0x47, ts[offset] & 0xFF, "每个 TS 包都应以 0x47 同步字节开始");
            }
        }
    }

    @Test
    void 播放列表序号应在切片淘汰后保持递增() {
        LiveBridgeProperties.Hls config = new LiveBridgeProperties.Hls(true, 100, 2, 2);
        HlsStream hls = new HlsStream("test-key", config);
        hls.setAvcConfig(new AvcConfig(4, SPS, PPS));

        for (int i = 0; i < 40; i++) {
            boolean keyframe = i % 2 == 0;
            hls.writeVideo(i * 100L, i * 100L, keyframe, videoPayload(keyframe), 5);
        }
        hls.end();

        assertEquals(2, hls.segmentCount(), "保留策略应只留 2 个切片");
        String playlist = hls.playlist();
        assertTrue(playlist.contains("#EXT-X-MEDIA-SEQUENCE:18"), "首切片序号应为 18，实际: " + playlist);
    }

    @Test
    void 视频包必须同时声明适配域与负载并携带PES起始码() {
        LiveBridgeProperties.Hls config = new LiveBridgeProperties.Hls(true, 1000, 6, 12);
        HlsStream hls = new HlsStream("test-key", config);
        hls.setAvcConfig(new AvcConfig(4, SPS, PPS));

        for (int i = 0; i < 12; i++) {
            boolean keyframe = i % 6 == 0;
            hls.writeVideo(i * 100L, i * 100L, keyframe, videoPayload(keyframe), 5);
        }
        hls.end();

        byte[] ts = hls.segment(0);
        assertNotNull(ts, "应产生切片");

        int videoPackets = 0;
        int pesStarts = 0;
        for (int offset = 0; offset < ts.length; offset += TsMuxer.PACKET_SIZE) {
            int pid = ((ts[offset + 1] & 0x1F) << 8) | (ts[offset + 2] & 0xFF);
            if (pid != 0x0100) {
                continue;
            }
            videoPackets++;
            int afc = (ts[offset + 3] >> 4) & 0x3;
            // 0x2 = 只有适配域（没有负载），出现这个值说明负载会被解复用器整体丢弃
            assertTrue(afc == 0x1 || afc == 0x3,
                    "视频包 adaptation_field_control 必须是 0x1 或 0x3，实际 " + afc);

            int payload = offset + 4;
            if (afc == 0x3) {
                payload += 1 + (ts[payload] & 0xFF);
            }
            boolean pusi = (ts[offset + 1] & 0x40) != 0;
            if (pusi) {
                pesStarts++;
                assertTrue(ts[payload] == 0 && ts[payload + 1] == 0 && ts[payload + 2] == 1
                                && (ts[payload + 3] & 0xFF) == 0xE0,
                        "PES 起始包在负载起始处必须是 00 00 01 E0");
            }
        }
        assertTrue(videoPackets > 0, "切片中应包含视频包");
        assertEquals(12, pesStarts, "每帧视频对应一个 PES 起始，实际 " + pesStarts);
    }

    @Test
    void 无序列头时不产生切片() {
        HlsStream hls = new HlsStream("test-key", new LiveBridgeProperties.Hls(true, 1000, 6, 12));
        hls.writeVideo(0, 0, true, videoPayload(true), 5);
        hls.end();
        assertEquals(0, hls.segmentCount());
    }

    /** 构造一个 AVCC 格式的视频消息体（5 字节 FLV 头 + 长度前缀 NALU）。 */
    private static byte[] videoPayload(boolean keyframe) {
        int naluSize = keyframe ? 2000 : 300;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(keyframe ? 0x17 : 0x27);
        out.write(0x01);
        out.write(0x00);
        out.write(0x00);
        out.write(0x00);
        out.write(naluSize >>> 24);
        out.write((naluSize >>> 16) & 0xFF);
        out.write((naluSize >>> 8) & 0xFF);
        out.write(naluSize & 0xFF);
        out.write(keyframe ? 0x65 : 0x41);
        for (int i = 1; i < naluSize; i++) {
            out.write(i & 0xFF);
        }
        return out.toByteArray();
    }

    private static byte[] audioPayload() {
        byte[] payload = new byte[322];
        payload[0] = (byte) 0xAF;
        payload[1] = 0x01;
        for (int i = 2; i < payload.length; i++) {
            payload[i] = (byte) (i * 7);
        }
        return payload;
    }
}
