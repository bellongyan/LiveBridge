package io.livebridge.api;

import io.livebridge.api.error.ApiException;
import io.livebridge.service.StreamRegistry;
import io.livebridge.stream.ConsumptionTracker;
import io.livebridge.stream.HlsStream;
import io.livebridge.stream.LiveStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;

/**
 * 播放分发接口：HTTP-FLV（低延迟主用）+ HLS（兼容性兜底）。
 *
 * <p>HTTP-FLV 响应没有 Content-Length，是一个持续输出的 chunked 长连接；
 * 返回的 {@code Flux<DataBuffer>} 由推送式 Publisher 驱动，音视频数据一到就立即下发给浏览器。
 */
@RestController
public class StreamController {

    private static final Logger log = LoggerFactory.getLogger(StreamController.class);

    private static final MediaType FLV = MediaType.parseMediaType("video/x-flv");
    private static final MediaType HLS_PLAYLIST = MediaType.parseMediaType("application/vnd.apple.mpegurl");
    private static final MediaType MPEG_TS = MediaType.parseMediaType("video/mp2t");

    private final StreamRegistry streamRegistry;
    private final ConsumptionTracker consumptionTracker;
    private final Scheduler virtualThreadScheduler;

    public StreamController(StreamRegistry streamRegistry,
                            ConsumptionTracker consumptionTracker,
                            Scheduler virtualThreadScheduler) {
        this.streamRegistry = streamRegistry;
        this.consumptionTracker = consumptionTracker;
        this.virtualThreadScheduler = virtualThreadScheduler;
    }

    /**
     * HTTP-FLV 拉流：{@code http://localhost:8080/live/{stream_key}.flv}
     *
     * <p>延迟通常 1~3 秒（仅取决于推流端 GOP 与网络），浏览器端用 flv.js 直接播放。
     */
    @GetMapping("/live/{streamKey}.flv")
    public Flux<DataBuffer> flv(@PathVariable String streamKey,
                                ServerHttpRequest request,
                                ServerHttpResponse response) {
        LiveStream stream = streamRegistry.find(streamKey)
                .filter(LiveStream::isPublishing)
                .orElseThrow(() -> ApiException.notFound("STREAM_OFFLINE",
                        "直播流不在线：" + streamKey + "（请确认推流端已开始推流）"));

        HttpHeaders headers = response.getHeaders();
        headers.setContentType(FLV);
        headers.setCacheControl(CacheControl.noStore());
        headers.setPragma("no-cache");
        // 关闭中间层缓冲，保证首帧尽快到达（本地直连时无实际作用，便于放在 Nginx 后面时复用）
        headers.set("X-Accel-Buffering", "no");

        String client = remoteHost(request);
        log.info("【FLV】观众开始拉流 streamKey={} client={} 当前观众={}",
                streamKey, client, stream.viewerCount() + 1);
        // 初始数据组装（GOP 缓存拷贝）放到虚拟线程，避免阻塞 Netty 事件循环
        return Mono.fromCallable(() -> stream.flvPublisher(client))
                .subscribeOn(virtualThreadScheduler)
                .flatMapMany(Flux::from);
    }

    /**
     * HLS 播放列表：{@code http://localhost:8080/hls/{stream_key}.m3u8}
     *
     * <p>跨域头统一由 {@code WebConfig} 的 {@link org.springframework.web.cors.reactive.CorsWebFilter} 加，
     * 这里再手动设一次会让响应出现两组 {@code Access-Control-*}（带 Origin 时部分浏览器判为非法）。
     */
    @GetMapping("/hls/{streamKey}.m3u8")
    public ResponseEntity<String> playlist(@PathVariable String streamKey, ServerHttpRequest request) {
        HlsStream hls = requireHls(streamKey);
        consumptionTracker.recordHlsAccess(streamKey, remoteHost(request));
        return ResponseEntity.ok()
                .contentType(HLS_PLAYLIST)
                .cacheControl(CacheControl.noCache())
                .body(hls.playlist());
    }

    /**
     * HLS 切片：{@code http://localhost:8080/hls/{stream_key}/{seq}.ts}
     */
    @GetMapping("/hls/{streamKey}/{file}")
    public ResponseEntity<byte[]> segment(@PathVariable String streamKey,
                                          @PathVariable String file,
                                          ServerHttpRequest request) {
        if (!file.endsWith(".ts")) {
            throw ApiException.notFound("SEGMENT_NOT_FOUND", "切片不存在：" + file);
        }
        long sequence;
        try {
            sequence = Long.parseLong(file.substring(0, file.length() - 3));
        } catch (NumberFormatException ex) {
            throw ApiException.badRequest("INVALID_SEGMENT", "切片序号非法：" + file);
        }
        HlsStream hls = requireHlsByKey(streamKey);
        byte[] data = hls.segment(sequence);
        if (data == null) {
            throw ApiException.notFound("SEGMENT_NOT_FOUND", "切片不存在或已过期：" + file);
        }
        consumptionTracker.recordHlsAccess(streamKey, remoteHost(request));
        return ResponseEntity.ok()
                .contentType(MPEG_TS)
                .cacheControl(CacheControl.maxAge(30, TimeUnit.SECONDS).cachePublic())
                .body(data);
    }

    /** 取请求方地址，供消费检测按设备 IP 归属使用。 */
    private static String remoteHost(ServerHttpRequest request) {
        InetSocketAddress address = request.getRemoteAddress();
        if (address == null) {
            return null;
        }
        return address.getAddress() != null ? address.getAddress().getHostAddress() : address.getHostString();
    }

    private HlsStream requireHls(String streamKey) {
        HlsStream hls = requireHlsByKey(streamKey);
        if (hls.ended() && hls.segmentCount() == 0) {
            throw ApiException.notFound("HLS_NOT_READY", "HLS 切片尚未就绪：" + streamKey);
        }
        return hls;
    }

    private HlsStream requireHlsByKey(String streamKey) {
        return streamRegistry.find(streamKey)
                .map(LiveStream::hls)
                .orElseThrow(() -> ApiException.notFound("HLS_NOT_FOUND",
                        "HLS 不可用：" + streamKey + "（直播未开始或已关闭 HLS）"));
    }
}
