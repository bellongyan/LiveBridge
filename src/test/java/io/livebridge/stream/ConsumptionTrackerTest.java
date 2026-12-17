package io.livebridge.stream;

import io.livebridge.config.LiveBridgeProperties;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import org.springframework.core.io.buffer.DataBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「设备是否还在消费数据」的判定：HLS 按请求时间、FLV 按订阅者近期是否真的收到过数据。
 */
class ConsumptionTrackerTest {

    private static LiveBridgeProperties properties() {
        return new LiveBridgeProperties(
                new LiveBridgeProperties.Rtmp(true, 1935, "live", 1, 0, true, 30_000),
                new LiveBridgeProperties.Http(""),
                new LiveBridgeProperties.Flv(4 * 1024 * 1024, 8 * 1024 * 1024),
                new LiveBridgeProperties.Hls(true, 4000, 6, 12),
                new LiveBridgeProperties.Dlna(true, 3000, "",
                        new LiveBridgeProperties.Recovery(false, 15_000, 3_000, 5_000, 60_000, 0, 8_000)),
                new LiveBridgeProperties.Rooms(600_000, 30_000));
    }

    @Test
    void HLS访问记录决定设备是否在消费() {
        ConsumptionTracker tracker = new ConsumptionTracker();
        long now = System.currentTimeMillis();

        tracker.recordHlsAccess("key1", "192.168.1.20");

        assertTrue(tracker.isActivelyConsumed("key1", "192.168.1.20", now, 15_000));
        assertFalse(tracker.isActivelyConsumed("key1", "192.168.1.20", now + 20_000, 15_000),
                "超过窗口没有请求应判定为不再消费");
        assertFalse(tracker.isActivelyConsumed("key1", "192.168.1.21", now, 15_000),
                "另一台设备不能替它证明在消费");
    }

    @Test
    void 同一设备的不同IPv4表示应能匹配上() {
        ConsumptionTracker tracker = new ConsumptionTracker();
        long now = System.currentTimeMillis();

        tracker.recordHlsAccess("key1", "::ffff:192.168.1.20");

        assertTrue(tracker.isActivelyConsumed("key1", "192.168.1.20", now, 15_000));
    }

    @Test
    void 地址规范化应处理方括号与zone后缀() {
        assertEquals("192.168.1.20", ConsumptionTracker.canonicalHost("::ffff:192.168.1.20"));
        assertEquals("192.168.1.20", ConsumptionTracker.canonicalHost("[192.168.1.20]"));
        assertEquals("fe80:0:0:0:0:0:0:1", ConsumptionTracker.canonicalHost("fe80::1%en0"));
        assertNull(ConsumptionTracker.canonicalHost(" "));
    }

    @Test
    void FLV按设备IP和近期写出数据判定消费() {
        LiveStream stream = new LiveStream("consume-key", properties());
        assertTrue(stream.startPublish(() -> { }));

        stream.flvPublisher("192.168.1.20").subscribe(requestAll());

        long now = System.currentTimeMillis();
        assertTrue(stream.hasActiveSubscriberFrom("192.168.1.20", now, 8_000));
        assertTrue(stream.hasActiveSubscriberFrom("::ffff:192.168.1.20", now, 8_000),
                "IPv4-mapped 形式也应匹配");
        assertFalse(stream.hasActiveSubscriberFrom("192.168.1.21", now, 8_000),
                "不是投屏设备的连接不能算消费");
        assertFalse(stream.hasActiveSubscriberFrom("192.168.1.20", now + 30_000, 8_000),
                "长时间没有写出数据说明对端已经不在了");
    }

    @Test
    void 没有媒体帧时不应把已断开的FLV连接算作消费() {
        LiveStream stream = new LiveStream("lazy-key", properties());
        assertTrue(stream.startPublish(() -> { }));

        // 订阅后一帧都不请求：初始数据也没发出去，lastDeliveredAt 永远为 0
        stream.flvPublisher("192.168.1.20").subscribe(new Subscriber<>() {
            @Override
            public void onSubscribe(Subscription s) {
            }

            @Override
            public void onNext(DataBuffer buffer) {
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        });

        assertFalse(stream.hasActiveSubscriberFrom("192.168.1.20", System.currentTimeMillis(), 8_000));
    }

    private static Subscriber<DataBuffer> requestAll() {
        return new Subscriber<>() {
            @Override
            public void onSubscribe(Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(DataBuffer buffer) {
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        };
    }
}