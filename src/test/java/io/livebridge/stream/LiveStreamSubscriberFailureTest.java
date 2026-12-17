package io.livebridge.stream;

import io.livebridge.config.LiveBridgeProperties;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import org.springframework.core.io.buffer.DataBuffer;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 M1：某个 FLV 观众的写入异常不能波及推流侧，也不能影响其它观众。
 */
class LiveStreamSubscriberFailureTest {

    private static LiveBridgeProperties properties() {
        return new LiveBridgeProperties(
                new LiveBridgeProperties.Rtmp(true, 1935, "live", 1, 0, true, 30_000),
                new LiveBridgeProperties.Http(""),
                new LiveBridgeProperties.Flv(4 * 1024 * 1024, 8 * 1024 * 1024),
                // 关掉 HLS，避免与本用例关注点无关的切片逻辑
                new LiveBridgeProperties.Hls(false, 4000, 6, 12),
                new LiveBridgeProperties.Dlna(true, 3000, "", recovery()),
                new LiveBridgeProperties.Rooms(600_000, 30_000));
    }

    private static LiveBridgeProperties.Recovery recovery() {
        return new LiveBridgeProperties.Recovery(false, 15_000, 3_000, 5_000, 60_000, 0, 8_000);
    }

    @Test
    void 下游写入异常时推流侧不抛异常且订阅被移除() {
        LiveStream stream = new LiveStream("failure-key", properties());
        assertTrue(stream.startPublish(() -> { }));

        List<DataBuffer> healthyReceived = new CopyOnWriteArrayList<>();
        // 正常的观众
        stream.flvPublisher("127.0.0.1").subscribe(collectingSubscriber(healthyReceived));

        // 第一个 DataBuffer 是接入时的初始数据包，之后每写一次就抛异常
        AtomicInteger badWrites = new AtomicInteger();
        stream.flvPublisher("127.0.0.1").subscribe(new Subscriber<>() {
            @Override
            public void onSubscribe(Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(DataBuffer buffer) {
                if (badWrites.incrementAndGet() > 1) {
                    throw new RuntimeException("模拟下游写失败");
                }
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        });

        assertEquals(2, stream.viewerCount(), "两个观众都应已注册");

        // 关键断言：推流侧调用不应把下游异常抛出来
        assertDoesNotThrow(() -> stream.onMedia(FlvTag.TYPE_VIDEO, 0, keyframePayload()));
        assertDoesNotThrow(() -> stream.onMedia(FlvTag.TYPE_VIDEO, 40, interFramePayload()));

        assertEquals(1, stream.viewerCount(), "写失败的订阅应被移除，正常观众保留");
        assertTrue(healthyReceived.size() >= 3, "正常观众应收到初始数据 + 两帧，实际 " + healthyReceived.size());
    }

    /**
     * m1：Reactive Streams 规范 3.9 —— {@code request(n<=0)} 必须通过 {@code onError} 通知下游，
     * 而不是静默取消；且 onError 只能触发一次。
     */
    @Test
    void 非正数请求通过onError上报且只上报一次() {
        LiveStream stream = new LiveStream("request-key", properties());
        assertTrue(stream.startPublish(() -> { }));

        AtomicInteger errors = new AtomicInteger();
        AtomicReference<Throwable> lastError = new AtomicReference<>();
        AtomicReference<Subscription> subscription = new AtomicReference<>();

        stream.flvPublisher("127.0.0.1").subscribe(new Subscriber<>() {
            @Override
            public void onSubscribe(Subscription s) {
                subscription.set(s); // 先不请求，避免初始数据立刻写出
            }

            @Override
            public void onNext(DataBuffer buffer) {
            }

            @Override
            public void onError(Throwable t) {
                errors.incrementAndGet();
                lastError.set(t);
            }

            @Override
            public void onComplete() {
            }
        });

        assertNotNull(subscription.get());
        assertDoesNotThrow(() -> subscription.get().request(0));
        assertInstanceOf(IllegalArgumentException.class, lastError.get());
        assertEquals(1, errors.get());
        assertEquals(0, stream.viewerCount(), "报错后订阅应从流上移除");

        // 再次用非正数请求：已终止的订阅不应重复 onError
        subscription.get().request(-1);
        assertEquals(1, errors.get(), "onError 只允许触发一次");
    }

    private static Subscriber<DataBuffer> collectingSubscriber(List<DataBuffer> sink) {        return new Subscriber<>() {
            @Override
            public void onSubscribe(Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(DataBuffer buffer) {
                sink.add(buffer);
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        };
    }

    /** FLV 视频关键帧：0x17 = keyframe + AVC，0x01 = NALU。 */
    private static byte[] keyframePayload() {
        return videoPayload(true);
    }

    private static byte[] interFramePayload() {
        return videoPayload(false);
    }

    private static byte[] videoPayload(boolean keyframe) {
        int naluSize = 128;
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
}
