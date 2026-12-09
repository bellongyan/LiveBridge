package io.livebridge.api.ws;

import io.livebridge.api.error.ApiException;
import io.livebridge.config.LiveBridgeProperties;
import io.livebridge.domain.Room;
import io.livebridge.service.RoomService;
import io.livebridge.service.StreamRegistry;
import io.livebridge.stream.LiveStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import reactor.core.publisher.Mono;

import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * WebSocket 推流接入：给浏览器扩展用的实时上行通道。
 *
 * <p>地址：{@code ws://host:8080/ws/publish/{stream_key}}
 *
 * <p>二进制帧格式（大端）：
 * <pre>
 * ┌───────┬──────────────┬─────────────────────────────┐
 * │ type  │ timestampMs  │ payload                     │
 * │ 1 字节 │ 8 字节        │ 变长（FLV tag body）         │
 * └───────┴──────────────┴─────────────────────────────┘
 * type: 9 = 视频, 8 = 音频, 18 = 脚本(onMetaData)
 * </pre>
 *
 * <p>payload 就是 FLV tag 的 body，与 RTMP 媒体消息体完全一致，所以服务端不需要解封装、不需要转码，
 * 直接复用 {@link LiveStream#onMedia}，HTTP-FLV 与 HLS 立刻就能播。
 *
 * <p>文本帧被当作控制消息：含 {@code "ping"} 时回 {@code {"type":"pong"}}。
 */
@Component
public class WebSocketIngestHandler implements WebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(WebSocketIngestHandler.class);

    /** 路由模式（同时也是解析路径用的前缀）。 */
    public static final String PATH_PATTERN = "/ws/publish/{streamKey}";
    private static final String PATH_PREFIX = "/ws/publish/";

    /** 帧头长度：type(1) + timestamp(8)。 */
    private static final int HEADER_BYTES = 9;
    /** 单帧 body 上限，防止异常客户端打爆内存。 */
    private static final int MAX_BODY_BYTES = 16 * 1024 * 1024;

    private final RoomService roomService;
    private final StreamRegistry streamRegistry;
    private final LiveBridgeProperties properties;

    public WebSocketIngestHandler(RoomService roomService, StreamRegistry streamRegistry,
                                  LiveBridgeProperties properties) {
        this.roomService = roomService;
        this.streamRegistry = streamRegistry;
        this.properties = properties;
    }

    @Override
    public Mono<Void> handle(WebSocketSession session) {
        String streamKey = resolveStreamKey(session);
        if (streamKey == null) {
            log.warn("【WS】非法推流路径 uri={}", session.getHandshakeInfo().getUri());
            return session.close(CloseStatus.BAD_DATA.withReason("路径必须为 /ws/publish/{stream_key}"));
        }

        Room room = roomService.findByStreamKey(streamKey).orElse(null);
        if (room == null) {
            if (!properties.rtmp().acceptUnknownStreamKeys()) {
                log.warn("【WS】未注册的 stream_key streamKey={}", streamKey);
                return session.close(CloseStatus.POLICY_VIOLATION.withReason("stream_key 未注册"));
            }
            try {
                room = roomService.ensureRoomForStream(streamKey);
            } catch (ApiException ex) {
                // 非法 key（长度/字符集越界）直接拒绝，避免它进 URL、房间名和日志
                log.warn("【WS】拒绝非法 stream_key streamKey={} reason={}", streamKey, ex.getMessage());
                return session.close(CloseStatus.POLICY_VIOLATION.withReason("stream_key 非法"));
            }
        }

        LiveStream stream = streamRegistry.getOrCreate(streamKey);
        boolean started = stream.startPublish(() -> session.close().subscribe());
        if (!started) {
            log.warn("【WS】重复推流被拒绝 streamKey={}", streamKey);
            return session.close(CloseStatus.POLICY_VIOLATION.withReason("该 stream_key 正在推流中"));
        }

        log.info("【WS】推流连接建立 streamKey={} roomId={} remote={}",
                streamKey, room.roomId(), session.getHandshakeInfo().getRemoteAddress());

        String ack = "{\"status\":\"ready\",\"streamKey\":\"" + streamKey
                + "\",\"roomId\":\"" + room.roomId() + "\"}";
        Mono<Void> sendAck = session.send(Mono.just(session.textMessage(ack)));

        // 与 RTMP 一致的空闲超时：超过设定时长没有任何数据就判定掉线，避免扩展崩溃后留下僵尸流
        reactor.core.publisher.Flux<WebSocketMessage> incoming = session.receive();
        long idleTimeoutMs = properties.rtmp().publishIdleTimeoutMs();
        if (idleTimeoutMs > 0) {
            incoming = incoming.timeout(java.time.Duration.ofMillis(idleTimeoutMs));
        }

        Mono<Void> receive = incoming
                .doOnNext(message -> dispatch(session, stream, message))
                .onErrorResume(ex -> {
                    log.warn("【WS】接收异常 streamKey={} error={}", streamKey, ex.toString());
                    return Mono.empty();
                })
                .then();

        return Mono.when(sendAck, receive)
                .doFinally(signal -> {
                    stream.stopPublish();
                    log.info("【WS】推流结束 streamKey={} 原因={}", streamKey, signal);
                });
    }

    /** 从握手 URI 里取 stream_key（不依赖框架注入的属性，行为确定）。 */
    private String resolveStreamKey(WebSocketSession session) {
        String path = session.getHandshakeInfo().getUri().getPath();
        if (path == null || !path.startsWith(PATH_PREFIX)) {
            return null;
        }
        String key = path.substring(PATH_PREFIX.length());
        if (key.isBlank() || key.indexOf('/') >= 0) {
            return null;
        }
        return URLDecoder.decode(key, StandardCharsets.UTF_8);
    }

    private void dispatch(WebSocketSession session, LiveStream stream, WebSocketMessage message) {
        if (message.getType() == WebSocketMessage.Type.TEXT) {
            String text = message.getPayloadAsText();
            if (text.contains("\"ping\"")) {
                session.send(Mono.just(session.textMessage("{\"type\":\"pong\"}"))).subscribe();
            } else {
                log.debug("【WS】忽略控制消息 {}", text);
            }
            return;
        }
        if (message.getType() != WebSocketMessage.Type.BINARY) {
            return;
        }

        DataBuffer payload = message.getPayload();
        // 注意：WebSocket 帧缓冲由会话持有并在消息处理完成后统一释放，
        // 这里只读取内容，绝不能再 release —— 否则会二次释放触发 IllegalReferenceCountException
        int size = payload.readableByteCount();
        if (size <= HEADER_BYTES || size > MAX_BODY_BYTES) {
            return;
        }
        byte[] bytes = new byte[size];
        payload.read(bytes);

        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        int type = buffer.get() & 0xFF;
        long timestamp = buffer.getLong();
        if (type != 8 && type != 9 && type != 18) {
            log.debug("【WS】忽略未知 tag 类型 {}", type);
            return;
        }
        byte[] body = new byte[buffer.remaining()];
        buffer.get(body);
        stream.onMedia(type, timestamp, body);
    }
}
