package io.livebridge.config;

import io.livebridge.api.ws.WebSocketIngestHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.reactive.handler.SimpleUrlHandlerMapping;
import org.springframework.web.reactive.socket.server.support.HandshakeWebSocketService;
import org.springframework.web.reactive.socket.server.support.WebSocketHandlerAdapter;
import org.springframework.web.reactive.socket.server.upgrade.ReactorNettyRequestUpgradeStrategy;

import java.util.Map;

/**
 * WebSocket 推流接入配置。
 *
 * <p>为什么需要它：浏览器扩展<b>无法建立原生 TCP 连接</b>（`chrome.sockets.tcp` 只对已下线的 Chrome App 开放），
 * 因此扩展没法直接说 RTMP。WebSocket 是扩展唯一能用的长连接通道，
 * 服务端在这里把它接进来，复用同一套 FLV / HLS 分发管线。
 *
 * <p>默认的 WebSocket 单帧上限是 64KB，H.264 关键帧很容易超过，这里放宽到 16MB。
 */
@Configuration
public class WebSocketConfig {

    /** 单帧上限：要能装下一个 I 帧，16MB 足够 4K 关键帧。 */
    private static final int MAX_FRAME_PAYLOAD = 16 * 1024 * 1024;

    @Bean
    public WebSocketHandlerAdapter webSocketHandlerAdapter() {
        ReactorNettyRequestUpgradeStrategy upgradeStrategy = new ReactorNettyRequestUpgradeStrategy();
        upgradeStrategy.setMaxFramePayloadLength(MAX_FRAME_PAYLOAD);
        upgradeStrategy.setHandlePing(true);
        return new WebSocketHandlerAdapter(new HandshakeWebSocketService(upgradeStrategy));
    }

    @Bean
    public HandlerMapping webSocketIngestMapping(WebSocketIngestHandler handler) {
        SimpleUrlHandlerMapping mapping = new SimpleUrlHandlerMapping();
        mapping.setUrlMap(Map.of(WebSocketIngestHandler.PATH_PATTERN, handler));
        mapping.setOrder(-1); // 先于 @RequestMapping 匹配
        return mapping;
    }
}
