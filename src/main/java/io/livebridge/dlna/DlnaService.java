package io.livebridge.dlna;

import io.livebridge.api.error.ApiException;
import io.livebridge.config.LiveBridgeProperties;
import io.livebridge.domain.Room;
import io.livebridge.service.RoomService;
import io.livebridge.service.StreamRegistry;
import io.livebridge.stream.ConsumptionTracker;
import io.livebridge.stream.LiveStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * DLNA 投屏服务：发现设备、把直播流推给指定设备、记录投屏关系。
 *
 * <p>三个动作对应页面上的三种交互：
 * <pre>
 * 扫描设备  → SSDP 组播搜索 + 并发拉取每台设备的描述 XML
 * 连线      → SetAVTransportURI + Play（把某个流投到某台设备）
 * 断线      → Stop
 * </pre>
 *
 * <p>设备列表带 30 秒缓存：页面轮询 {@code /api/dlna/devices} 时若缓存过期，
 * 会在后台异步刷新，不阻塞请求也不让用户看到空列表。
 */
@Service
public class DlnaService {

    private static final Logger log = LoggerFactory.getLogger(DlnaService.class);

    /** 设备缓存有效期：超过后下次查询触发后台刷新。 */
    private static final long CACHE_TTL_MS = 30_000;
    /** 两次自动扫描的最小间隔，避免页面频繁轮询把组播打爆。 */
    private static final long SCAN_GUARD_MS = 5_000;
    /** 设备连续缺席多少次扫描后判定为离线（避免单次丢包导致列表闪烁）。 */
    private static final int OFFLINE_THRESHOLD = 2;
    /** 离线设备保留时长，超过后从列表移除。 */
    private static final long DEVICE_EXPIRE_MS = 300_000;
    /** 投屏中断期间重新扫描局域网的最小间隔：电视重连 WiFi 后通常换了 IP，要尽快拿到新地址。 */
    private static final long RECOVERY_SCAN_INTERVAL_MS = 5_000;
    /** 设备声称 PLAYING 但没有任何消费时，再等一倍宽限时间，避免把慢启动误判成中断。 */
    private static final int PLAYING_CONFIRM_FACTOR = 2;

    private final LiveBridgeProperties properties;
    private final LiveBridgeProperties.Recovery recovery;
    private final RoomService roomService;
    private final StreamRegistry streamRegistry;
    private final ConsumptionTracker consumptionTracker;
    private final ExecutorService virtualExecutor;
    private final SoapClient soapClient;
    private final HttpClient httpClient;
    private final int httpPort;

    private final ConcurrentMap<String, DeviceEntry> devices = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, CastSession> sessions = new ConcurrentHashMap<>();
    /** 扫描串行化：避免页面"自动刷新"与用户手点"扫描"同时发组播，也保证并发调用能拿到真实结果。 */
    private final Object scanLock = new Object();
    private volatile long lastScanAt;
    private volatile long lastScanAttemptAt;

    public DlnaService(LiveBridgeProperties properties,
                       RoomService roomService,
                       StreamRegistry streamRegistry,
                       ConsumptionTracker consumptionTracker,
                       ExecutorService virtualThreadExecutor,
                       @Value("${server.port:8080}") int httpPort) {
        this.properties = properties;
        this.recovery = properties.dlna().recovery();
        this.roomService = roomService;
        this.streamRegistry = streamRegistry;
        this.consumptionTracker = consumptionTracker;
        this.virtualExecutor = virtualThreadExecutor;
        this.httpPort = httpPort;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        this.soapClient = new SoapClient(httpClient);
    }

    // ------------------------------------------------------------------
    // 设备
    // ------------------------------------------------------------------

    /** 当前设备列表（含投屏状态）。缓存过期时在后台异步刷新。 */
    public List<DeviceView> devices() {
        if (!properties.dlna().enabled()) {
            return List.of();
        }
        triggerRefreshIfStale();
        return snapshot();
    }

    /** 主动扫描（阻塞，调用方应放在虚拟线程上执行）。 */
    public ScanResult scan() {
        requireEnabled();
        long started = System.currentTimeMillis();
        synchronized (scanLock) {
            // 1 秒内刚扫过就直接复用结果，避免连点造成无谓的组播
            if (System.currentTimeMillis() - lastScanAt >= 1_000) {
                scanInternal();
            }
        }
        return new ScanResult(true, devices.size(), System.currentTimeMillis() - started, summarize());
    }

    private String summarize() {
        return devices.isEmpty() ? "未发现支持 DLNA 渲染的设备" : "发现 " + devices.size() + " 台设备";
    }

    /** 扫描结果。 */
    public record ScanResult(boolean success, int deviceCount, long elapsedMs, String message) {
    }

    private List<DeviceView> snapshot() {
        return devices.values().stream()
                .map(entry -> {
                    CastSession session = sessions.get(entry.description.udn());
                    boolean streamOnline = session != null && streamRegistry.find(session.streamKey())
                            .map(LiveStream::isPublishing)
                            .orElse(false);
                    return DeviceView.of(entry.description, entry.online, session, streamOnline);
                })
                .sorted(Comparator.comparing(DeviceView::name, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    private void triggerRefreshIfStale() {
        long now = System.currentTimeMillis();
        if (now - lastScanAt < CACHE_TTL_MS || now - lastScanAttemptAt < SCAN_GUARD_MS) {
            return;
        }
        lastScanAttemptAt = now;
        virtualExecutor.submit(() -> {
            synchronized (scanLock) {
                // 排队期间可能已被别的线程扫过
                if (System.currentTimeMillis() - lastScanAt < CACHE_TTL_MS) {
                    return;
                }
                try {
                    scanInternal();
                } catch (RuntimeException ex) {
                    log.warn("【DLNA】后台扫描失败: {}", ex.toString());
                }
            }
        });
    }

    /** 真正执行一次扫描：SSDP 搜索 + 并发拉取设备描述。调用方必须持有 {@link #scanLock}。 */
    private void scanInternal() {
        long started = System.currentTimeMillis();
        List<SsdpDiscovery.Response> responses = SsdpDiscovery.discover((int) properties.dlna().scanTimeoutMs());
        log.info("【DLNA】SSDP 扫描收到 {} 条响应，开始解析设备描述", responses.size());
        responses.forEach(response ->
                log.debug("【DLNA】SSDP 响应 location={} st={} server={}",
                        response.location(), response.st(), response.server()));

        Set<String> seen = ConcurrentHashMap.newKeySet();
        List<Future<?>> tasks = new ArrayList<>();
        for (SsdpDiscovery.Response response : responses) {
            // 每台设备一个虚拟线程并行拉取描述：串行的话 10 台设备会叠加 10 个超时
            tasks.add(virtualExecutor.submit(() -> fetchDescription(response.location())
                    .ifPresent(description -> {
                        DeviceEntry entry = devices.computeIfAbsent(description.udn(),
                                key -> new DeviceEntry(description));
                        entry.description = description;
                        entry.lastSeen = System.currentTimeMillis();
                        entry.online = true;
                        entry.misses = 0;
                        seen.add(description.udn());
                    })));
        }
        // 总等待时间封顶，避免个别设备卡住整轮扫描
        long deadline = System.currentTimeMillis() + 5_000;
        for (Future<?> task : tasks) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            try {
                task.get(remaining, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                // 单台设备解析失败不影响其它设备
            }
        }

        long now = System.currentTimeMillis();
        devices.values().forEach(entry -> {
            if (seen.contains(entry.description.udn())) {
                return;
            }
            entry.misses++;
            if (entry.misses >= OFFLINE_THRESHOLD) {
                entry.online = false;
            }
        });
        devices.entrySet().removeIf(entry -> !entry.getValue().online
                && now - entry.getValue().lastSeen > DEVICE_EXPIRE_MS);
        // 设备消失了，对应的投屏关系也一并清理
        sessions.keySet().removeIf(udn -> !devices.containsKey(udn));

        lastScanAt = now;
        log.info("【DLNA】扫描完成：可用渲染设备 {} 台，耗时 {}ms", devices.size(), now - started);
    }

    private Optional<DeviceDescription> fetchDescription(String location) {
        try {
            URI uri = URI.create(location);
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(4))
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                return Optional.empty();
            }
            return DeviceDescription.parse(response.body(), uri);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception ex) {
            log.debug("【DLNA】拉取设备描述失败 location={} error={}", location, ex.toString());
            return Optional.empty();
        }
    }

    // ------------------------------------------------------------------
    // 投屏
    // ------------------------------------------------------------------

    /**
     * 把某个流推送到指定设备。
     *
     * @param udn           设备唯一标识
     * @param streamKey     直播流
     * @param format        flv（默认）/ hls
     * @param requestedHost 页面选定的本机局域网地址，为空则自动探测
     */
    public DeviceView cast(String udn, String streamKey, String format, String requestedHost) {
        requireEnabled();
        DeviceEntry entry = devices.get(udn);
        if (entry == null) {
            throw ApiException.notFound("DEVICE_NOT_FOUND", "未发现该 DLNA 设备，请先扫描局域网");
        }
        if (!entry.online) {
            throw ApiException.conflict("DEVICE_OFFLINE", "设备已离线：" + entry.description.friendlyName());
        }
        Room room = roomService.findByStreamKey(streamKey)
                .orElseThrow(() -> ApiException.notFound("ROOM_NOT_FOUND", "直播流不存在：" + streamKey));
        LiveStream stream = streamRegistry.find(streamKey).orElse(null);
        if (stream == null || !stream.isPublishing()) {
            throw ApiException.conflict("STREAM_OFFLINE", "该流当前没有推流，请先在 OBS/ffmpeg 里开始推流");
        }

        String normalizedFormat = normalizeFormat(format);
        String base = mediaBase(requestedHost);
        String mediaUrl = normalizedFormat.equals("flv")
                ? base + "/live/" + streamKey + ".flv"
                : base + "/hls/" + streamKey + ".m3u8";

        CastSession session = new CastSession(udn, streamKey, room.roomId(), room.name(),
                normalizedFormat, mediaUrl, Instant.now());
        try {
            pushToDevice(entry.description, session);
        } catch (SoapClient.DlnaException ex) {
            log.warn("【DLNA】投屏失败 device={} url={} error={}", entry.description.friendlyName(), mediaUrl, ex.getMessage());
            throw new ApiException(HttpStatus.BAD_GATEWAY, "DLNA_DEVICE_ERROR", ex.getMessage());
        }

        sessions.put(udn, session);
        log.info("【DLNA】投屏成功 device={} streamKey={} format={} url={}",
                entry.description.friendlyName(), streamKey, normalizedFormat, mediaUrl);
        return DeviceView.of(entry.description, entry.online, session, true);
    }

    /** 向设备下发播放地址并开始播放。 */
    private void pushToDevice(DeviceDescription device, CastSession session) throws SoapClient.DlnaException {
        String mimeType = "hls".equals(session.format())
                ? "application/vnd.apple.mpegurl"
                : "video/x-flv";
        soapClient.setAvTransportUri(device.controlUrl(), session.mediaUrl(),
                DidlLite.videoItem(session.roomName(), session.mediaUrl(), mimeType));
        soapClient.play(device.controlUrl());
    }

    /** 断开某台设备的投屏。 */
    public void stop(String udn) {
        if (udn == null || udn.isBlank()) {
            return;
        }
        CastSession session = sessions.remove(udn);
        DeviceEntry entry = devices.get(udn);
        if (entry != null && entry.online) {
            try {
                soapClient.stop(entry.description.controlUrl());
            } catch (SoapClient.DlnaException ex) {
                // 设备可能已经停止或拒绝，本地状态仍然清掉
                log.warn("【DLNA】停止投屏失败 device={} error={}", entry.description.friendlyName(), ex.getMessage());
            }
        }
        if (session != null) {
            log.info("【DLNA】已断开投屏 device={} streamKey={}", udn, session.streamKey());
        }
    }

    // ------------------------------------------------------------------
    // 投屏中断自动恢复
    // ------------------------------------------------------------------

    /**
     * 巡检一轮所有投屏会话，供 {@link CastWatchdog} 定时调用。
     *
     * <p>判定"中断"的依据是设备是否真的在消费数据，而不是 SOAP 指令有没有返回成功：
     * 电视掉 WiFi 时 AVTransport 状态可能仍停在 PLAYING，但永远不会再来拉流。
     */
    void recoverStalledCasts() {
        if (!recovery.enabled() || sessions.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        for (CastSession session : sessions.values()) {
            try {
                checkSession(session, now);
            } catch (RuntimeException ex) {
                log.warn("【DLNA】投屏巡检异常 device={} streamKey={}", session.udn(), session.streamKey(), ex);
            }
        }
    }

    private void checkSession(CastSession session, long now) {
        // 巡检期间用户可能已经断开或重新投屏，旧会话不再处理
        if (sessions.get(session.udn()) != session) {
            return;
        }
        LiveStream stream = streamRegistry.find(session.streamKey()).orElse(null);
        if (stream == null || !stream.isPublishing()) {
            // 推流端都断了，重连没有意义；页面会显示「流已断开」
            return;
        }
        DeviceEntry entry = devices.get(session.udn());
        if (entry == null) {
            return;
        }

        if (isConsumed(session, stream, entry, now)) {
            if (session.status() != CastSession.Status.PLAYING) {
                log.info("【DLNA】设备恢复消费数据 device={} streamKey={} 状态={}",
                        entry.description.friendlyName(), session.streamKey(), session.status());
            }
            session.onConsumed(now);
            return;
        }

        session.onNotConsumed(now);
        long stalledFor = now - session.stalledSince();
        if (stalledFor < recovery.consumeTimeoutMs()) {
            return;
        }
        session.onGraceExpired();
        if (now < session.nextAttemptAt()) {
            return;
        }
        if (recovery.retryMaxAttempts() > 0 && session.attempts() >= recovery.retryMaxAttempts()) {
            if (session.status() != CastSession.Status.FAILED) {
                log.warn("【DLNA】自动重连达到上限，停止尝试 device={} streamKey={} 次数={}",
                        entry.description.friendlyName(), session.streamKey(), session.attempts());
                session.gaveUp(session.lastError());
            }
            return;
        }

        String transport;
        try {
            transport = soapClient.getTransportState(entry.description.controlUrl());
        } catch (SoapClient.DlnaException ex) {
            // 设备不可达：大概率是电视正在重连 WiFi，等它回来再恢复
            log.debug("【DLNA】设备不可达 device={} error={}", entry.description.friendlyName(), ex.getMessage());
            session.waitingDevice(ex.getMessage(), now + retryBackoff(1));
            requestDeviceRefresh();
            return;
        }

        boolean claimsPlaying = "PLAYING".equalsIgnoreCase(transport)
                || "TRANSITIONING".equalsIgnoreCase(transport);
        if (claimsPlaying && stalledFor < recovery.consumeTimeoutMs() * PLAYING_CONFIRM_FACTOR) {
            // 设备说自己还在播，可能只是慢启动/缓冲，再给一个宽限期
            session.defer(now + Math.max(1_000, recovery.retryBackoffMs()));
            return;
        }

        if (session.status() != CastSession.Status.RECOVERING
                && session.status() != CastSession.Status.WAITING_DEVICE) {
            log.info("【DLNA】检测到投屏中断 device={} streamKey={} 状态={} 无消费={}ms",
                    entry.description.friendlyName(), session.streamKey(), transport, stalledFor);
        }
        attemptRecovery(session, entry, now);
    }

    /** 设备是否还在真实消费这条流：FLV 看设备 IP 对应的连接有没有收到数据，HLS 看最近有没有拉切片。 */
    private boolean isConsumed(CastSession session, LiveStream stream, DeviceEntry entry, long now) {
        String deviceIp = entry.description.controlUrl().getHost();
        if (deviceIp == null || deviceIp.isBlank()) {
            return false;
        }
        if ("hls".equals(session.format())) {
            return consumptionTracker.isActivelyConsumed(session.streamKey(), deviceIp, now,
                    recovery.consumeTimeoutMs());
        }
        return stream.hasActiveSubscriberFrom(deviceIp, now, recovery.flvActiveWindowMs());
    }

    /** 重新下发投屏指令。失败按次数退避，成功后回到 CONNECTING 等待设备重新拉流。 */
    private void attemptRecovery(CastSession session, DeviceEntry entry, long now) {
        if (sessions.get(session.udn()) != session) {
            return;
        }
        long retryAt = now + retryBackoff(session.attempts() + 1);
        session.beginRecovery(retryAt);
        try {
            // 先 Stop 一次，清掉设备上可能卡住的旧播放状态；设备拒绝也无所谓
            try {
                soapClient.stop(entry.description.controlUrl());
            } catch (SoapClient.DlnaException ignored) {
                // 没有正在播放的会话时部分设备会返回 701
            }
            pushToDevice(entry.description, session);
            session.recovered();
            log.info("【DLNA】自动重连成功 device={} streamKey={} 第{}次",
                    entry.description.friendlyName(), session.streamKey(), session.attempts());
        } catch (SoapClient.DlnaException ex) {
            session.recoveryFailed(ex.getMessage(), retryAt);
            log.warn("【DLNA】自动重连失败 device={} streamKey={} 第{}次 error={}",
                    entry.description.friendlyName(), session.streamKey(), session.attempts(), ex.getMessage());
        }
    }

    /** 投屏中断期间主动刷新设备列表：电视重连 WiFi 后可能换了 IP。 */
    private void requestDeviceRefresh() {
        long now = System.currentTimeMillis();
        if (now - lastScanAttemptAt < RECOVERY_SCAN_INTERVAL_MS) {
            return;
        }
        lastScanAttemptAt = now;
        virtualExecutor.submit(() -> {
            synchronized (scanLock) {
                try {
                    scanInternal();
                } catch (RuntimeException ex) {
                    log.warn("【DLNA】重连期间扫描失败: {}", ex.toString());
                }
            }
        });
    }

    private long retryBackoff(int attempt) {
        long base = Math.max(1_000, recovery.retryBackoffMs());
        long max = Math.max(base, recovery.retryMaxBackoffMs());
        int shift = Math.min(Math.max(attempt - 1, 0), 10);
        return Math.min(base << shift, max);
    }

    private static String normalizeFormat(String format) {
        return format != null && format.equalsIgnoreCase("hls") ? "hls" : "flv";
    }

    /** 拼出设备能访问到的媒体地址前缀（必须用局域网 IP，不能用 localhost）。 */
    private String mediaBase(String requestedHost) {
        String configured = properties.dlna().publicBaseUrl();
        if (configured != null && !configured.isBlank()) {
            String trimmed = configured.trim();
            return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
        }
        String host = requestedHost == null ? "" : requestedHost.trim();
        if (NetworkAddresses.isLoopback(host)) {
            host = NetworkAddresses.preferred();
        }
        if (host == null || host.isBlank()) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "NO_LAN_ADDRESS",
                    "未找到本机局域网 IPv4 地址，请在配置中指定 livebridge.dlna.public-base-url");
        }
        if (host.startsWith("http://") || host.startsWith("https://")) {
            return host.endsWith("/") ? host.substring(0, host.length() - 1) : host;
        }
        return "http://" + host + (host.contains(":") ? "" : ":" + httpPort);
    }

    private void requireEnabled() {
        if (!properties.dlna().enabled()) {
            throw ApiException.badRequest("DLNA_DISABLED", "DLNA 功能已关闭（livebridge.dlna.enabled=false）");
        }
    }

    /** DLNA 相关的基础信息，供页面选择推送地址。 */
    public Info info() {
        List<String> hosts = NetworkAddresses.lanIpv4();
        return new Info(properties.dlna().enabled(), hosts, hosts.isEmpty() ? null : hosts.get(0),
                httpPort, properties.dlna().scanTimeoutMs());
    }

    public record Info(boolean enabled, List<String> hosts, String preferredHost, int httpPort, long scanTimeoutMs) {
    }

    /** 缓存中的设备数量（不会触发扫描，供健康检查使用）。 */
    public int cachedDeviceCount() {
        return devices.size();
    }

    /** 当前投屏会话数量。 */
    public int castingCount() {
        return sessions.size();
    }

    /** 设备缓存条目。 */
    private static final class DeviceEntry {
        DeviceDescription description;
        volatile boolean online = true;
        volatile long lastSeen = System.currentTimeMillis();
        volatile int misses;

        DeviceEntry(DeviceDescription description) {
            this.description = description;
        }
    }

    /** 调试用：把设备列表当前状态输出成一行。 */
    public String describeDevices() {
        return devices.values().stream()
                .map(entry -> String.format(Locale.ROOT, "%s(%s,%s)", entry.description.friendlyName(),
                        entry.description.modelName(), entry.online ? "online" : "offline"))
                .toList().toString();
    }
}
