package io.livebridge.stream;

import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 记录 HLS 观众（按远端 IP）最近一次拉取切片的时间。
 *
 * <p>FLV 是一条长连接，订阅者本身就能代表消费状态；HLS 是短连接轮询，
 * 只能靠「最近有没有请求」判断设备是否还在播放。投屏自动恢复用它来识别
 * 「电视掉 WiFi 后不再拉流」这一情况。
 */
@Component
public class ConsumptionTracker {

    /** 访问记录保留时长：足够覆盖一次投屏中断，又不会让内存只增不减。 */
    private static final long ENTRY_TTL_MS = 10 * 60_000;
    private static final long PRUNE_INTERVAL_MS = 60_000;

    private final ConcurrentMap<String, ConcurrentMap<String, Long>> hlsAccess = new ConcurrentHashMap<>();
    private volatile long lastPruneAt = System.currentTimeMillis();

    /** 记录一次成功的 HLS 播放列表/切片请求。 */
    public void recordHlsAccess(String streamKey, String remoteAddress) {
        String address = canonicalHost(remoteAddress);
        if (streamKey == null || address == null) {
            return;
        }
        hlsAccess.computeIfAbsent(streamKey, key -> new ConcurrentHashMap<>())
                .put(address, System.currentTimeMillis());
        pruneIfNeeded();
    }

    /** 该 IP 是否在 {@code idleMs} 内拉取过 HLS 数据。 */
    public boolean isActivelyConsumed(String streamKey, String address, long now, long idleMs) {
        String target = canonicalHost(address);
        if (streamKey == null || target == null) {
            return false;
        }
        Map<String, Long> byAddress = hlsAccess.get(streamKey);
        if (byAddress == null) {
            return false;
        }
        Long lastAccessAt = byAddress.get(target);
        return lastAccessAt != null && now - lastAccessAt <= idleMs;
    }

    private void pruneIfNeeded() {
        long now = System.currentTimeMillis();
        if (now - lastPruneAt < PRUNE_INTERVAL_MS) {
            return;
        }
        lastPruneAt = now;
        hlsAccess.entrySet().removeIf(entry -> {
            entry.getValue().entrySet().removeIf(item -> now - item.getValue() > ENTRY_TTL_MS);
            return entry.getValue().isEmpty();
        });
    }

    /**
     * 统一地址写法，保证同一台设备在不同的 IPv4/IPv6 表示下也能匹配上。
     *
     * <p>例如 {@code ::ffff:192.168.1.20}、{@code 192.168.1.20} 会被规范成同一个值；
     * {@code fe80::1%en0} 会去掉 zone 后缀再比较。
     */
    public static String canonicalHost(String host) {
        if (host == null) {
            return null;
        }
        String value = host.trim();
        if (value.isEmpty()) {
            return null;
        }
        if (value.startsWith("[") && value.endsWith("]")) {
            value = value.substring(1, value.length() - 1);
        }
        int zone = value.indexOf('%');
        if (zone > 0) {
            value = value.substring(0, zone);
        }
        if (value.regionMatches(true, 0, "::ffff:", 0, 7)) {
            value = value.substring(7);
        }
        // 只对数字地址做 InetAddress 规范化：压缩/展开形式的 IPv6 才能比较，
        // 主机名交给 InetAddress 会触发 DNS 查询，可能卡住巡检线程。
        if (value.indexOf(':') >= 0 || isIpv4Literal(value)) {
            try {
                return InetAddress.getByName(value).getHostAddress();
            } catch (Exception ignored) {
                // 解析失败就退回字符串比较
            }
        }
        return value.toLowerCase(Locale.ROOT);
    }

    private static boolean isIpv4Literal(String value) {
        if (value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!Character.isDigit(c) && c != '.') {
                return false;
            }
        }
        return true;
    }
}