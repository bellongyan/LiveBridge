package io.livebridge.dlna;

import io.livebridge.config.LiveBridgeProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 投屏健康巡检。
 *
 * <p>电视掉 WiFi 再重连时，DLNA 控制通道会静默失效：服务端还记着投屏关系，
 * 但设备已经不再拉流。这里定期检查每台设备是否还在消费数据，发现中断就
 * 重新下发投屏指令，省掉人工"断开再连一次"。
 *
 * <p>调度用单虚拟线程，和 {@code IdleRoomReaper} 同一套路。
 */
@Component
public class CastWatchdog {

    private static final Logger log = LoggerFactory.getLogger(CastWatchdog.class);

    private final DlnaService dlnaService;
    private final LiveBridgeProperties.Recovery config;

    private ScheduledExecutorService scheduler;

    public CastWatchdog(DlnaService dlnaService, LiveBridgeProperties properties) {
        this.dlnaService = dlnaService;
        this.config = properties.dlna().recovery();
    }

    @PostConstruct
    void start() {
        if (!config.enabled()) {
            log.info("【DLNA】投屏中断自动恢复已关闭（livebridge.dlna.recovery.enabled=false）");
            return;
        }
        long interval = Math.max(1_000, config.checkIntervalMs());
        scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofVirtual().name("livebridge-cast-watchdog").factory());
        scheduler.scheduleWithFixedDelay(this::tickQuietly, interval, interval, TimeUnit.MILLISECONDS);
        log.info("【DLNA】投屏中断自动恢复已启用 无消费阈值={}ms 巡检间隔={}ms",
                config.consumeTimeoutMs(), interval);
    }

    @PreDestroy
    void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    /** 定时任务里任何异常都不能泄漏，否则后续调度会被静默取消。 */
    private void tickQuietly() {
        try {
            dlnaService.recoverStalledCasts();
        } catch (Throwable t) {
            log.warn("【DLNA】投屏巡检失败", t);
        }
    }
}