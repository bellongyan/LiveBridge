package io.livebridge.api;

import io.livebridge.api.dto.CreateRoomRequest;
import io.livebridge.api.dto.UpdateRoomRequest;
import io.livebridge.config.LiveBridgeProperties;
import io.livebridge.config.TraceContext;
import io.livebridge.domain.Room;
import io.livebridge.service.RoomService;
import io.livebridge.service.StreamRegistry;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 直播间管理接口。
 *
 * <p>房间数据全部在内存中，服务重启即清空；不涉及任何持久化与外部依赖。
 */
@RestController
@RequestMapping("/api/rooms")
public class RoomController {

    private static final Logger log = LoggerFactory.getLogger(RoomController.class);

    private final RoomService roomService;
    private final StreamRegistry streamRegistry;
    private final LiveBridgeProperties properties;

    public RoomController(RoomService roomService, StreamRegistry streamRegistry,
                          LiveBridgeProperties properties) {
        this.roomService = roomService;
        this.streamRegistry = streamRegistry;
        this.properties = properties;
    }

    /** 创建直播间，返回 room_id 与 stream_key。 */
    @PostMapping
    public ResponseEntity<RoomView> create(@Valid @RequestBody(required = false) CreateRoomRequest request,
                                           ServerWebExchange exchange) {
        String traceId = UUID.randomUUID().toString().substring(0, 8);
        return TraceContext.callWithTrace(traceId, () -> {
            Room room = roomService.create(
                    request == null ? null : request.name(),
                    request == null ? null : request.streamKey());
            log.info("创建直播间 traceId={} roomId={} streamKey={}", traceId, room.roomId(), room.streamKey());
            return ResponseEntity.status(HttpStatus.CREATED)
                    .header("X-Trace-Id", traceId)
                    .header(HttpHeaders.LOCATION, "/api/rooms/" + room.roomId())
                    .body(view(room, exchange));
        });
    }

    /** 查询单个直播间状态。 */
    @GetMapping("/{roomId}")
    public RoomView get(@PathVariable String roomId, ServerWebExchange exchange) {
        Room room = roomService.findById(roomId).orElseThrow(
                () -> io.livebridge.api.error.ApiException.notFound("ROOM_NOT_FOUND", "房间不存在：" + roomId));
        return view(room, exchange);
    }

    /** 获取全部直播间。 */
    @GetMapping
    public Map<String, Object> list(ServerWebExchange exchange) {
        List<RoomView> items = roomService.list().stream().map(room -> view(room, exchange)).toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("total", items.size());
        body.put("rooms", items);
        return body;
    }

    /** 修改直播间（改名 / 换 stream_key）。 */
    @PutMapping("/{roomId}")
    public RoomView update(@PathVariable String roomId,
                           @Valid @RequestBody(required = false) UpdateRoomRequest request,
                           ServerWebExchange exchange) {
        Room room = roomService.update(roomId,
                request == null ? null : request.name(),
                request == null ? null : request.streamKey());
        return view(room, exchange);
    }

    /** 关闭直播间（同时踢掉推流、释放流资源）。 */
    @DeleteMapping("/{roomId}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String roomId) {
        roomService.delete(roomId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("deleted", true);
        body.put("roomId", roomId);
        return ResponseEntity.ok(body);
    }

    private RoomView view(Room room, ServerWebExchange exchange) {
        return RoomView.of(room, streamRegistry.find(room.streamKey()).orElse(null),
                httpBase(exchange), rtmpBase(exchange));
    }

    /** 对外 HTTP 基地址：优先使用配置，其次依据请求 Host 推断。 */
    private String httpBase(ServerWebExchange exchange) {
        String configured = properties.http().publicBaseUrl();
        if (configured != null && !configured.isBlank()) {
            return configured.endsWith("/") ? configured.substring(0, configured.length() - 1) : configured;
        }
        URI uri = exchange.getRequest().getURI();
        String scheme = uri.getScheme() == null ? "http" : uri.getScheme();
        return scheme + "://" + hostWithPort(exchange);
    }

    /** RTMP 推流基地址：主机沿用请求 Host，端口固定为 RTMP 配置端口。 */
    private String rtmpBase(ServerWebExchange exchange) {
        String host = hostWithPort(exchange);
        int colon = host.lastIndexOf(':');
        if (colon > 0 && host.indexOf(']') < colon) {
            host = host.substring(0, colon);
        }
        return "rtmp://" + host + ":" + properties.rtmp().port() + "/" + properties.rtmp().appName();
    }

    private String hostWithPort(ServerWebExchange exchange) {
        String host = exchange.getRequest().getHeaders().getFirst(HttpHeaders.HOST);
        if (host == null || host.isBlank()) {
            URI uri = exchange.getRequest().getURI();
            host = uri.getHost() == null ? "localhost" : uri.getHost();
            if (uri.getPort() > 0) {
                host = host + ":" + uri.getPort();
            }
        }
        return host;
    }
}
