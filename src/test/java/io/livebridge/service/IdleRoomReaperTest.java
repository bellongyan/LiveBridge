package io.livebridge.service;

import io.livebridge.config.LiveBridgeProperties;
import io.livebridge.domain.Room;
import io.livebridge.stream.LiveStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M2：自动创建的房间在空闲超时后应被回收，手工房间与正在推流的房间不受影响。
 */
class IdleRoomReaperTest {

    private static final long IDLE_MS = 10_000;

    private static LiveBridgeProperties properties() {
        return new LiveBridgeProperties(
                new LiveBridgeProperties.Rtmp(true, 1935, "live", 1, 0, true, 30_000),
                new LiveBridgeProperties.Http(""),
                new LiveBridgeProperties.Flv(4 * 1024 * 1024, 8 * 1024 * 1024),
                new LiveBridgeProperties.Hls(true, 4000, 6, 12),
                new LiveBridgeProperties.Dlna(true, 3000, "", recovery()),
                new LiveBridgeProperties.Rooms(IDLE_MS, 30_000));
    }

    private static LiveBridgeProperties.Recovery recovery() {
        return new LiveBridgeProperties.Recovery(false, 15_000, 3_000, 5_000, 60_000, 0, 8_000);
    }

    private final LiveBridgeProperties props = properties();
    private final StreamRegistry registry = new StreamRegistry(props);
    private final RoomService roomService = new RoomService(registry);
    private final IdleRoomReaper reaper = new IdleRoomReaper(roomService, registry, props);

    @Test
    void 自动房间在空闲超时后回收且流对象一并移除() {
        Room auto = roomService.ensureRoomForStream("autokey1");
        registry.getOrCreate("autokey1");
        assertTrue(auto.autoCreated());

        long now = auto.createdAt().toEpochMilli();
        assertEquals(0, reaper.sweep(now + IDLE_MS - 1), "未到阈值不应回收");
        assertEquals(1, roomService.size());

        assertEquals(1, reaper.sweep(now + IDLE_MS + 1), "超过阈值应回收");
        assertEquals(0, roomService.size(), "房间索引应清空");
        assertTrue(registry.find("autokey1").isEmpty(), "流对象应一并移除");
    }

    @Test
    void 正在推流的自动房间不会被回收() {
        Room auto = roomService.ensureRoomForStream("livekey1");
        LiveStream stream = registry.getOrCreate("livekey1");
        assertTrue(stream.startPublish(() -> { }));

        assertEquals(0, reaper.sweep(Long.MAX_VALUE), "推流中即使空闲时间极大也不回收");
        assertEquals(1, roomService.size());

        stream.stopPublish();
        assertEquals(1, reaper.sweep(Long.MAX_VALUE), "停流后进入空闲即可回收");
        assertEquals(0, roomService.size());
    }

    @Test
    void 手工创建的房间不回收() {
        Room manual = roomService.create("我的直播间", "manual01");
        assertEquals(0, reaper.sweep(Long.MAX_VALUE));
        assertNotNull(roomService.findById(manual.roomId()).orElse(null));
    }

    @Test
    void 推过流又停掉的房间按停流时间计算空闲() {
        Room auto = roomService.ensureRoomForStream("endkey01");
        long createdAt = auto.createdAt().toEpochMilli();

        LiveStream stream = registry.getOrCreate("endkey01");
        stream.startPublish(() -> { });
        stream.stopPublish();
        long endedAt = stream.publishEndedAt();
        assertTrue(endedAt >= createdAt);

        assertEquals(0, reaper.sweep(endedAt + IDLE_MS - 1), "从停流时间起算，未到阈值不回收");
        assertEquals(1, reaper.sweep(endedAt + IDLE_MS + 1), "从停流时间起算，超过阈值回收");
    }
}
