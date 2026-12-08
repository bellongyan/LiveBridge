package io.livebridge.dlna;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 本机局域网地址探测。
 *
 * <p>为什么需要这一步：DLNA 设备（电视/音箱）在另一台机器上，用 {@code localhost} 给它推流
 * 它一定播不了。必须把「本机在局域网里的 IP」拼进媒体地址。
 *
 * <p>现实问题：开发机常装有 VMware / VirtualBox / WSL / VPN 等虚拟网卡，
 * 直接取第一个非回环地址很容易取到 `192.168.56.1` 这种宿主机专用网段。
 * 这里按"更像真实局域网"的顺序排序，并过滤掉明显的虚拟网卡名。
 */
public final class NetworkAddresses {

    /** 虚拟网卡/隧道网卡名关键字（小写匹配）。 */
    private static final List<String> VIRTUAL_HINTS = List.of(
            "vmware", "virtualbox", "vbox", "hyper-v", "vethernet", "wsl",
            "docker", "br-", "veth", "tap", "tun", "tailscale", "zerotier",
            "radmin", "npcap", "loopback", "bluetooth", "vmnet");

    private NetworkAddresses() {
    }

    /** 按可用性排序的局域网 IPv4 地址列表（首选在前）。 */
    public static List<String> lanIpv4() {
        List<Candidate> candidates = new ArrayList<>();
        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nic.isUp() || nic.isLoopback()) {
                    continue;
                }
                String name = nic.getName() == null ? "" : nic.getName().toLowerCase(Locale.ROOT);
                String display = nic.getDisplayName() == null ? "" : nic.getDisplayName().toLowerCase(Locale.ROOT);
                boolean virtual = VIRTUAL_HINTS.stream().anyMatch(hint -> name.contains(hint) || display.contains(hint));
                for (InetAddress address : Collections.list(nic.getInetAddresses())) {
                    if (address instanceof Inet4Address && !address.isLoopbackAddress()
                            && !address.isLinkLocalAddress()) {
                        candidates.add(new Candidate(address.getHostAddress(), virtual, score(address.getHostAddress())));
                    }
                }
            }
        } catch (IOException ex) {
            return List.of();
        }
        return candidates.stream()
                .sorted(Comparator.comparing(Candidate::virtual).thenComparingInt(Candidate::score))
                .map(Candidate::address)
                .distinct()
                .toList();
    }

    /** 首选局域网地址，没有则返回 {@code null}。 */
    public static String preferred() {
        List<String> addresses = lanIpv4();
        return addresses.isEmpty() ? null : addresses.get(0);
    }

    /** 是否为回环地址（不能作为 DLNA 推送地址）。 */
    public static boolean isLoopback(String host) {
        if (host == null || host.isBlank()) {
            return true;
        }
        String normalized = host.toLowerCase(Locale.ROOT);
        return normalized.equals("localhost") || normalized.equals("127.0.0.1")
                || normalized.equals("0.0.0.0") || normalized.equals("::1") || normalized.equals("[::1]");
    }

    private record Candidate(String address, boolean virtual, int score) {
    }

    /** 私有网段排序：192.168 > 10 > 172.16-31 > 其它。 */
    private static int score(String address) {
        if (address.startsWith("192.168.")) {
            return 0;
        }
        if (address.startsWith("10.")) {
            return 1;
        }
        if (address.startsWith("172.")) {
            return 2;
        }
        return 3;
    }
}
