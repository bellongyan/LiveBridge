package io.livebridge.service;

import io.livebridge.api.error.ApiException;
import io.livebridge.config.LiveBridgeProperties;
import io.livebridge.domain.Room;
import io.livebridge.stream.LiveStream;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 自动创建房间的空闲回收。
 *
 * <p>背景：默认 {@code livebridge.rtmp.accept-unknown-stream-keys=true}，任何人用任意 stream_key
 * 推一次流就会自动建房（{@link RoomService#ensureRoomForStream}）并创建一个 {@link LiveStream}，
 * 而这两者只有显式 {@code DELETE /api/rooms} 才会被移除。长期运行下来房间数只增不减。
 *
 * <p>策略：只回收 {@code autoCreated} 的房间，且必须处于「未推流」状态超过
 * {@code livebridge.rooms.auto-remove-idle-ms}。手工创建的房间不动——用户明确建的东西不该被悄悄删掉。
 *
 * <p>调度用单虚拟线程：一个每秒都在等的定时器不值得占用平台线程，也不需要引入额外依赖。
 */
@Component
public class IdleRoomReaper {

    private static final Logger log = LoggerFactory.getLogger(IdleRoomReaper.class);

    private final RoomService roomService;
    private final StreamRegistry streamRegistry;
    private final LiveBridgeProperties.Rooms config;

    private ScheduledExecutorService scheduler;

    public IdleRoomReaper(RoomService roomService, StreamRegistry streamRegistry, LiveBridgeProperties properties) {
        this.roomService = roomService;
        this.streamRegistry = streamRegistry;
        this.config = properties.rooms();
    }

    @PostConstruct
    void start() {
        if (config.autoRemoveIdleMs() <= 0) {
            log.info("【房间】自动回收已关闭（livebridge.rooms.auto-remove-idle-ms<=0）");
            return;
        }
        long interval = Math.max(1000, config.reapIntervalMs());
        scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofVirtual().name("livebridge-room-reaper").factory());
        scheduler.scheduleWithFixedDelay(this::sweepQuietly, interval, interval, TimeUnit.MILLISECONDS);
        log.info("【房间】自动回收已启用 空闲阈值={}ms 扫描间隔={}ms", config.autoRemoveIdleMs(), interval);
    }

    @PreDestroy
    void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    /** 定时任务里任何异常都不能泄漏出去，否则 ScheduledExecutorService 会静默停止后续调度。 */
    private void sweepQuietly() {
        try {
            sweep(System.currentTimeMillis());
        } catch (Throwable t) {
            log.warn("【房间】空闲回收扫描失败", t);
        }
    }

    /**
     * 扫描一轮并删除超时的自动房间。
     *
     * @return 本轮删除的房间数（便于测试断言）
     */
    int sweep(long now) {
        long idleThreshold = config.autoRemoveIdleMs();
        if (idleThreshold <= 0) {
            return 0;
        }
        int removed = 0;
        for (Room room : roomService.list()) {
            if (!room.autoCreated()) {
                continue;
            }
            LiveStream stream = streamRegistry.find(room.streamKey()).orElse(null);
            if (stream != null && stream.isPublishing()) {
                continue;
            }
            // 推流过就按「推流结束时间」算，从未推流成功过则按建房时间算
            long lastActiveAt = stream == null ? 0 : stream.publishEndedAt();
            if (lastActiveAt <= 0) {
                lastActiveAt = room.createdAt().toEpochMilli();
            }
            if (now - lastActiveAt < idleThreshold) {
                continue;
            }
            try {
                roomService.delete(room.roomId());
                removed++;
                log.info("【房间】空闲回收 roomId={} streamKey={} 空闲={}ms",
                        room.roomId(), room.streamKey(), now - lastActiveAt);
            } catch (ApiException ex) {
                // 与 DELETE 接口并发时可能已经被删掉，忽略即可
                log.debug("【房间】回收时房间已不存在 roomId={}", room.roomId());
            } catch (RuntimeException ex) {
                log.warn("【房间】回收失败 roomId={}", room.roomId(), ex);
            }
        }
        return removed;
    }
}
