package io.livebridge.service;

import io.livebridge.api.error.ApiException;
import io.livebridge.domain.Room;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 房间修改逻辑的单测：改名、换密钥、冲突与非法输入。
 *
 * <p>StreamRegistry 只用到 {@code find} / {@code remove}，两者都不读配置，
 * 所以这里传 null 配置即可，无需启动 Spring 上下文。
 */
class RoomServiceUpdateTest {

    private final RoomService service = new RoomService(new StreamRegistry(null));

    @Test
    void 改名不影响密钥与创建时间() {
        Room created = service.create("旧名字", "renamekey");
        Room updated = service.update(created.roomId(), "新名字", null);

        assertEquals("新名字", updated.name());
        assertEquals("renamekey", updated.streamKey(), "改名不应影响 stream_key");
        assertEquals(created.createdAt(), updated.createdAt(), "创建时间应保持不变");
        assertSame(updated, service.findById(created.roomId()).orElseThrow());
    }

    @Test
    void 改密钥后两张索引都应指向新房间() {
        Room created = service.create("房间", "oldkey01");
        Room updated = service.update(created.roomId(), null, "newkey01");

        assertEquals("newkey01", updated.streamKey());
        assertTrue(service.findByStreamKey("oldkey01").isEmpty(), "旧 key 索引应被移除");
        assertNotNull(service.findByStreamKey("newkey01").orElse(null), "新 key 索引应存在");
        assertEquals(created.roomId(), service.findByStreamKey("newkey01").orElseThrow().roomId());
    }

    @Test
    void 密钥被占用时应冲突() {
        service.create("甲", "taken001");
        Room second = service.create("乙", "other001");

        ApiException error = assertThrows(ApiException.class,
                () -> service.update(second.roomId(), null, "taken001"));
        assertEquals("STREAM_KEY_EXISTS", error.code());
        assertEquals("other001", service.findById(second.roomId()).orElseThrow().streamKey(),
                "冲突失败后不应改动原密钥");
    }

    @Test
    void 非法密钥应拒绝() {
        Room room = service.create("房间", "valid001");
        ApiException error = assertThrows(ApiException.class,
                () -> service.update(room.roomId(), null, "a b!"));
        assertEquals("INVALID_STREAM_KEY", error.code());
    }

    @Test
    void 不存在的房间应报404() {
        ApiException error = assertThrows(ApiException.class,
                () -> service.update("nosuchid", "名字", null));
        assertEquals("ROOM_NOT_FOUND", error.code());
        assertEquals(404, error.status().value());
    }

    @Test
    void 空参数等于不改动() {
        Room created = service.create("原样", "samekey01");
        Room same = service.update(created.roomId(), "   ", "  ");
        assertSame(created, same, "没有任何实际改动时应直接返回原对象");
    }

    @Test
    void 超长名称应截断到64字符() {
        Room created = service.create("短", "longname01");
        String longName = "长".repeat(80);
        Room updated = service.update(created.roomId(), longName, null);
        assertEquals(64, updated.name().length());
    }

    // ------------------------------------------------------------------
    // m5：自动建房也要校验 stream_key
    // ------------------------------------------------------------------

    @Test
    void 自动建房拒绝过短的密钥() {
        ApiException error = assertThrows(ApiException.class, () -> service.ensureRoomForStream("ab"));
        assertEquals("INVALID_STREAM_KEY", error.code());
        assertEquals(0, service.size(), "非法 key 不应建出房间");
    }

    @Test
    void 自动建房拒绝非法字符与超长密钥() {
        assertEquals("INVALID_STREAM_KEY",
                assertThrows(ApiException.class, () -> service.ensureRoomForStream("a b!")).code());
        assertEquals("INVALID_STREAM_KEY",
                assertThrows(ApiException.class, () -> service.ensureRoomForStream("a".repeat(65))).code());
        assertEquals("INVALID_STREAM_KEY",
                assertThrows(ApiException.class, () -> service.ensureRoomForStream(null)).code());
        assertEquals(0, service.size());
    }

    @Test
    void 自动建房房间名截断到64字符且合法密钥可复用() {
        String key = "k".repeat(64);
        Room auto = service.ensureRoomForStream(key);
        assertEquals(64, auto.name().length(), "auto- 前缀 + 64 字符 key 必须截断");
        assertTrue(auto.autoCreated());
        assertSame(auto, service.ensureRoomForStream(key), "同一 key 再次推流应返回同一个房间");
        assertEquals(1, service.size());
    }
}
