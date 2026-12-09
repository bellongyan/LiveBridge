package io.livebridge.api;

import io.livebridge.config.LiveBridgeProperties;
import io.livebridge.dlna.DlnaService;
import io.livebridge.rtmp.RtmpServer;
import io.livebridge.service.RoomService;
import io.livebridge.service.StreamRegistry;
import io.livebridge.stream.LiveStream;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 健康检查：返回服务与各子组件的运行状态。
 *
 * <p>HTTP 200 表示 RTMP 接入与 HTTP 分发均正常；RTMP 未监听时返回 503 并标记 DEGRADED。
 */
@RestController
public class HealthController {

    private final RtmpServer rtmpServer;
    private final RoomService roomService;
    private final StreamRegistry streamRegistry;
    private final LiveBridgeProperties properties;
    private final DlnaService dlnaService;

    public HealthController(RtmpServer rtmpServer, RoomService roomService,
                            StreamRegistry streamRegistry, LiveBridgeProperties properties,
                            DlnaService dlnaService) {
        this.rtmpServer = rtmpServer;
        this.roomService = roomService;
        this.streamRegistry = streamRegistry;
        this.properties = properties;
        this.dlnaService = dlnaService;
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        boolean rtmpUp = rtmpServer.isListening();

        Map<String, Object> rtmp = new LinkedHashMap<>();
        rtmp.put("status", rtmpUp ? "UP" : "DOWN");
        rtmp.put("port", properties.rtmp().port());
        rtmp.put("app", properties.rtmp().appName());

        // 只取一次快照：每调用一次 all() 都会 List.copyOf 一份全量集合，
        // 健康检查会被频繁轮询，没必要为四个指标各拷一遍
        List<LiveStream> all = List.copyOf(streamRegistry.all());
        Map<String, Object> streams = new LinkedHashMap<>();
        streams.put("publishing", streamRegistry.publishingCount());
        streams.put("tracked", all.size());
        streams.put("flvViewers", all.stream().mapToInt(LiveStream::viewerCount).sum());
        streams.put("videoFrames", all.stream().mapToLong(LiveStream::videoFrames).sum());
        streams.put("audioFrames", all.stream().mapToLong(LiveStream::audioFrames).sum());
        streams.put("bytesIn", all.stream().mapToLong(LiveStream::bytesIn).sum());

        Map<String, Object> components = new LinkedHashMap<>();
        components.put("rtmp", rtmp);
        components.put("hls", Map.of("enabled", properties.hls().enabled(),
                "targetDurationMs", properties.hls().targetDurationMs()));
        components.put("dlna", Map.of("enabled", properties.dlna().enabled(),
                "devices", dlnaService.cachedDeviceCount(),
                "casting", dlnaService.castingCount()));
        components.put("rooms", Map.of("count", roomService.size()));
        components.put("streams", streams);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", rtmpUp ? "UP" : "DEGRADED");
        body.put("service", "livebridge");
        body.put("version", "1.0.0");
        body.put("timestamp", Instant.now().toString());
        body.put("uptimeSeconds", ManagementFactory.getRuntimeMXBean().getUptime() / 1000);
        body.put("components", components);

        return ResponseEntity.status(rtmpUp ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE).body(body);
    }
}
