package io.livebridge.stream;

import io.livebridge.config.LiveBridgeProperties;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;
import org.springframework.core.io.buffer.DataBuffer;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 校验扩展推上来的音频 FLV tag 能被服务端正确识别（M3 的服务端侧契约）。
 *
 * <p>扩展会把 {@code AudioEncoder} 的输出封装成 {@code AF 00 + ASC} 与 {@code AF 01 + 裸帧}，
 * 这里用同样的字节喂给 {@link LiveStream#onMedia}，断言：
 * 序列头被记为 audioConfigTag 并进入 HLS 配置，裸帧计入音频帧数，新观众能在初始数据里拿到序列头。
 */
class LiveStreamAudioTagTest {

    /** AAC-LC / 48kHz / 立体声的 AudioSpecificConfig：00010 0011 0010 → 0x11 0x90。 */
    private static final byte[] ASC = {0x11, (byte) 0x90};

    private static LiveBridgeProperties properties() {
        return new LiveBridgeProperties(
                new LiveBridgeProperties.Rtmp(true, 1935, "live", 1, 0, true, 30_000),
                new LiveBridgeProperties.Http(""),
                new LiveBridgeProperties.Flv(4 * 1024 * 1024, 8 * 1024 * 1024),
                new LiveBridgeProperties.Hls(true, 4000, 6, 12),
                new LiveBridgeProperties.Dlna(true, 3000, "", recovery()),
                new LiveBridgeProperties.Rooms(600_000, 30_000));
    }

    private static LiveBridgeProperties.Recovery recovery() {
        return new LiveBridgeProperties.Recovery(false, 15_000, 3_000, 5_000, 60_000, 0, 8_000);
    }

    @Test
    void AAC序列头被解析并写入HLS配置() {
        LiveStream stream = new LiveStream("audiotest", properties());
        assertTrue(stream.startPublish(() -> { }));

        assertDoesNotThrow(() -> stream.onMedia(FlvTag.TYPE_AUDIO, 0, audioConfigPayload()));

        assertNotNull(stream.hls(), "HLS 应按配置创建");
        HlsStream hls = stream.hls();
        assertNotNull(hls.aacConfig(), "应解析出 AAC 配置（objectType=2 48kHz 双声道）");
        assertEquals(2, hls.aacConfig().objectType());
        assertEquals(3, hls.aacConfig().sampleRateIndex());
        assertEquals(2, hls.aacConfig().channelConfig());
    }

    @Test
    void AAC裸帧计入音频帧数且新观众能拿到序列头() {
        LiveStream stream = new LiveStream("audiotest", properties());
        assertTrue(stream.startPublish(() -> { }));

        stream.onMedia(FlvTag.TYPE_AUDIO, 0, audioConfigPayload());

        for (int i = 1; i <= 5; i++) {
            stream.onMedia(FlvTag.TYPE_AUDIO, i * 20L, audioFramePayload(i));
        }
        assertEquals(5, stream.audioFrames(), "5 个裸帧应被计数（序列头不计）");

        List<DataBuffer> received = new CopyOnWriteArrayList<>();
        AtomicReference<Subscription> subscription = new AtomicReference<>();
        stream.flvPublisher("127.0.0.1").subscribe(new org.reactivestreams.Subscriber<>() {
            @Override
            public void onSubscribe(Subscription s) {
                subscription.set(s);
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(DataBuffer buffer) {
                received.add(buffer);
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        });
        assertNotNull(subscription.get());

        byte[] initial = concat(received);
        assertTrue(indexOf(initial, new byte[]{(byte) 0xAF, 0x00, ASC[0], ASC[1]}) >= 0,
                "初始数据里应包含 AF 00 + ASC 音频序列头，新观众才能解出音频");
    }

    private static byte[] audioConfigPayload() {
        byte[] payload = new byte[2 + ASC.length];
        payload[0] = (byte) 0xAF;
        payload[1] = 0x00;
        System.arraycopy(ASC, 0, payload, 2, ASC.length);
        return payload;
    }

    private static byte[] audioFramePayload(int seq) {
        byte[] payload = new byte[34];
        payload[0] = (byte) 0xAF;
        payload[1] = 0x01;
        for (int i = 2; i < payload.length; i++) {
            payload[i] = (byte) (seq * 7 + i);
        }
        return payload;
    }

    private static byte[] concat(List<DataBuffer> buffers) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (DataBuffer buffer : buffers) {
            byte[] bytes = new byte[buffer.readableByteCount()];
            buffer.read(bytes);
            out.writeBytes(bytes);
        }
        return out.toByteArray();
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }
}
