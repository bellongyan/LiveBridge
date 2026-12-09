package io.livebridge.service;

import io.livebridge.api.error.ApiException;
import io.livebridge.domain.Room;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M5：create / update / delete / ensureRoomForStream 共用一把锁，
 * 并发下两张索引（roomId→Room、streamKey→Room）必须始终一致。
 */
class RoomServiceConcurrencyTest {

    private final RoomService service = new RoomService(new StreamRegistry(null));

    @Test
    void 并发用同一密钥建房只有一个成功() throws Exception {
        int threads = 8;
        String key = "samekey01";
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger created = new AtomicInteger();
        AtomicInteger conflicted = new AtomicInteger();
        List<Throwable> unexpected = new ArrayList<>();

        List<Thread> workers = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            Thread worker = Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                    service.create("并发房", key);
                    created.incrementAndGet();
                } catch (ApiException ex) {
                    if ("STREAM_KEY_EXISTS".equals(ex.code())) {
                        conflicted.incrementAndGet();
                    } else {
                        synchronized (unexpected) {
                            unexpected.add(ex);
                        }
                    }
                } catch (Throwable t) {
                    synchronized (unexpected) {
                        unexpected.add(t);
                    }
                }
            });
            workers.add(worker);
        }
        start.countDown();
        for (Thread worker : workers) {
            worker.join();
        }

        assertTrue(unexpected.isEmpty(), "不应出现意外异常：" + unexpected);
        assertEquals(1, created.get(), "同一 stream_key 只允许创建一个房间");
        assertEquals(threads - 1, conflicted.get(), "其余请求应以 STREAM_KEY_EXISTS 失败");
        assertEquals(1, service.size(), "roomsById 里只能有一个房间");
        assertEquals(1, service.list().size());
    }

    @Test
    void update与delete并发不会留下幽灵房间() throws Exception {
        int rounds = 300;
        for (int i = 0; i < rounds; i++) {
            String key = "race" + i + "k";
            Room room = service.create("待删房", key);

            CountDownLatch start = new CountDownLatch(1);
            Thread updater = Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                    service.update(room.roomId(), "改名了", null);
                } catch (ApiException ex) {
                    // 房间已被删掉时报 404，属于预期
                    assertTrue("ROOM_NOT_FOUND".equals(ex.code()), "意外错误：" + ex.code());
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            });
            Thread deleter = Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                    service.delete(room.roomId());
                } catch (ApiException ex) {
                    assertTrue("ROOM_NOT_FOUND".equals(ex.code()), "意外错误：" + ex.code());
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            });
            start.countDown();
            updater.join();
            deleter.join();

            // 无论谁先执行，最终状态都必须是"房间彻底不存在"，两张索引一起消失
            assertTrue(service.findById(room.roomId()).isEmpty(),
                    "第 " + i + " 轮：房间被删除后不应再出现在 roomsById 里");
            assertTrue(service.findByStreamKey(key).isEmpty(),
                    "第 " + i + " 轮：streamKey 索引不应残留");
            assertEquals(0, service.size(), "第 " + i + " 轮：房间总数应回到 0");
        }
    }

    @Test
    void 自动建房与手工建房并发也只产生一个房间() throws Exception {
        String key = "mixedkey1";
        CountDownLatch start = new CountDownLatch(1);

        Thread manual = Thread.ofVirtual().start(() -> {
            try {
                start.await();
                service.create("手工房", key);
            } catch (ApiException ignored) {
                // 自动建房先占了 key，冲突属预期
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        Thread auto = Thread.ofVirtual().start(() -> {
            try {
                start.await();
                service.ensureRoomForStream(key);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        start.countDown();
        manual.join();
        auto.join();

        assertEquals(1, service.size(), "两张索引都应只指向一个房间");
        Room byKey = service.findByStreamKey(key).orElseThrow();
        assertEquals(byKey.roomId(), service.findById(byKey.roomId()).orElseThrow().roomId(),
                "按 key 与按 id 查到的必须是同一个房间");
    }
}
