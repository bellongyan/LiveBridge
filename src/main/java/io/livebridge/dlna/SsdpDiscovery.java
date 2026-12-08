package io.livebridge.dlna;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * SSDP 设备搜索（DLNA 发现阶段）。
 *
 * <p>DLNA 基于 UPnP，发现流程是向组播地址 {@code 239.255.255.250:1900} 发一个 M-SEARCH 请求，
 * 局域网内的设备会以 <b>单播</b> 方式回到源端口，响应里带 {@code LOCATION} 头指向设备描述 XML。
 *
 * <p>实现要点：
 * <ul>
 *   <li>M-SEARCH 是 UDP，会丢包，所以同一个 ST 连发多轮；</li>
 *   <li>多网卡机器（VMware / WSL / VPN 虚拟网卡）必须逐网卡设置出口，否则可能只有一块网卡发得出去；</li>
 *   <li>同时搜 {@code MediaRenderer} 与 {@code ssdp:all}：部分设备只对 {@code ssdp:all} 有反应，
 *       后面再用设备描述里的 deviceType 过滤。</li>
 * </ul>
 */
public final class SsdpDiscovery {

    private static final String SSDP_ADDRESS = "239.255.255.250";
    private static final int SSDP_PORT = 1900;
    private static final int MX_SECONDS = 2;

    /** 一条 SSDP 响应。 */
    public record Response(String location, String usn, String st, String server) {
    }

    private SsdpDiscovery() {
    }

    /**
     * 搜索局域网内的 UPnP 设备。
     *
     * @param timeoutMs 收集响应的时间窗口（建议 2000~4000ms）
     * @return 按 LOCATION 去重后的响应列表
     */
    public static List<Response> discover(int timeoutMs) {
        Map<String, Response> received = new LinkedHashMap<>();
        List<NetworkInterface> interfaces = candidateInterfaces();
        List<String> searchTargets = List.of(
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "ssdp:all");

        try (MulticastSocket socket = new MulticastSocket()) {
            socket.setSoTimeout(300);
            socket.setTimeToLive(4);
            InetAddress group = InetAddress.getByName(SSDP_ADDRESS);

            // 连发 2 轮，降低 UDP 丢包影响
            for (int round = 0; round < 2; round++) {
                for (String target : searchTargets) {
                    byte[] payload = buildSearchRequest(target).getBytes(StandardCharsets.UTF_8);
                    DatagramPacket packet = new DatagramPacket(payload, payload.length, group, SSDP_PORT);
                    for (NetworkInterface nic : interfaces) {
                        try {
                            socket.setNetworkInterface(nic);
                            socket.send(packet);
                        } catch (IOException ex) {
                            // 某些虚拟网卡不支持组播发送，跳过即可
                        }
                    }
                }
            }

            long deadline = System.currentTimeMillis() + Math.max(500, timeoutMs);
            byte[] buffer = new byte[4096];
            while (System.currentTimeMillis() < deadline) {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (SocketTimeoutException ex) {
                    continue;
                }
                String text = new String(packet.getData(), packet.getOffset(), packet.getLength(),
                        StandardCharsets.UTF_8);
                Response response = parse(text);
                if (response != null && response.location() != null) {
                    received.putIfAbsent(response.location(), response);
                }
            }
        } catch (IOException ex) {
            // 端口不可用 / 无网络等，返回已收集到的即可
            return List.copyOf(received.values());
        }
        return List.copyOf(received.values());
    }

    private static String buildSearchRequest(String searchTarget) {
        return "M-SEARCH * HTTP/1.1\r\n"
                + "HOST: " + SSDP_ADDRESS + ":" + SSDP_PORT + "\r\n"
                + "MAN: \"ssdp:discover\"\r\n"
                + "MX: " + MX_SECONDS + "\r\n"
                + "ST: " + searchTarget + "\r\n"
                + "USER-AGENT: LiveBridge/1.0 UPnP/1.1\r\n"
                + "\r\n";
    }

    /** 解析 SSDP 响应文本（HTTP 风格头）。 */
    static Response parse(String text) {
        String location = null;
        String usn = null;
        String st = null;
        String server = null;
        for (String rawLine : text.split("\r\n")) {
            int colon = rawLine.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String name = rawLine.substring(0, colon).trim().toUpperCase(Locale.ROOT);
            String value = rawLine.substring(colon + 1).trim();
            switch (name) {
                case "LOCATION" -> location = value;
                case "USN" -> usn = value;
                case "ST" -> st = value;
                case "SERVER" -> server = value;
                default -> {
                }
            }
        }
        if (location == null) {
            return null;
        }
        return new Response(location, usn, st, server);
    }

    /** 参与组播的网卡：已启用、支持组播、非回环。 */
    private static List<NetworkInterface> candidateInterfaces() {
        List<NetworkInterface> result = new ArrayList<>();
        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nic.isUp() || nic.isLoopback() || !nic.supportsMulticast()) {
                    continue;
                }
                if (nic.getInetAddresses().hasMoreElements()) {
                    result.add(nic);
                }
            }
        } catch (IOException ex) {
            // 忽略，返回空列表后由默认网卡发送
        }
        return result;
    }

    /** 供调试：本机可用于组播的网卡名。 */
    public static List<String> interfaceNames() {
        return candidateInterfaces().stream().map(NetworkInterface::getName).toList();
    }

    static InetSocketAddress groupAddress() {
        try {
            return new InetSocketAddress(InetAddress.getByName(SSDP_ADDRESS), SSDP_PORT);
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
