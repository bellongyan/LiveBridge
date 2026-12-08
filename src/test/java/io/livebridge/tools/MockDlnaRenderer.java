package io.livebridge.tools;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.livebridge.dlna.NetworkAddresses;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.StandardSocketOptions;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

/**
 * 模拟 DLNA 渲染设备（仅测试用，位于 test 源码目录）。
 *
 * <p>局域网里没有电视时，用它验证"发现 → 连线 → 推送"整条链路：
 * <ol>
 *   <li>监听 SSDP 组播 {@code 239.255.255.250:1900}，对 M-SEARCH 回一个响应；</li>
 *   <li>提供设备描述 XML（{@code /dmr.xml}）与 AVTransport 控制端点（{@code /control}）；</li>
 *   <li>把收到的 SOAP 报文打印到控制台——能看到 CurrentURI 就说明投屏指令真的发出去了。</li>
 * </ol>
 *
 * <p>运行：
 * <pre>
 * mvn -q test-compile dependency:build-classpath -Dmdep.outputFile=cp.txt
 * java -cp "target/classes;target/test-classes;$(cat cp.txt)" io.livebridge.tools.MockDlnaRenderer
 * </pre>
 */
public final class MockDlnaRenderer {

    private static final String DEVICE_TYPE = "urn:schemas-upnp-org:device:MediaRenderer:1";
    private static final String AVT = "urn:schemas-upnp-org:service:AVTransport:1";

    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/dmr.xml", MockDlnaRenderer::handleDescription);
        server.createContext("/control", MockDlnaRenderer::handleControl);
        server.start();

        int httpPort = server.getAddress().getPort();
        String host = NetworkAddresses.preferred();
        if (host == null) {
            host = "127.0.0.1";
        }
        String location = "http://" + host + ":" + httpPort + "/dmr.xml";
        System.out.printf("模拟设备已启动%n  描述地址: %s%n  控制端点: http://%s:%d/control%n",
                location, host, httpPort);
        System.out.println("等待 LiveBridge 扫描…（Ctrl+C 退出）");

        startSsdpResponder(location);
    }

    /** 响应 M-SEARCH：告诉客户端设备描述在哪里。 */
    private static void startSsdpResponder(String location) throws IOException {
        MulticastSocket socket = new MulticastSocket(1900);
        socket.setReuseAddress(true);
        socket.setOption(StandardSocketOptions.IP_MULTICAST_LOOP, true);
        InetAddress group = InetAddress.getByName("239.255.255.250");
        InetSocketAddress groupAddress = new InetSocketAddress(group, 1900);
        for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            try {
                if (nic.isUp() && nic.supportsMulticast()) {
                    socket.joinGroup(groupAddress, nic);
                }
            } catch (IOException ignored) {
                // 部分虚拟网卡不支持加入组播
            }
        }

        byte[] buffer = new byte[2048];
        while (true) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            socket.receive(packet);
            String request = new String(packet.getData(), packet.getOffset(), packet.getLength(),
                    StandardCharsets.UTF_8);
            if (!request.startsWith("M-SEARCH")) {
                continue;
            }
            String searchTarget = extractHeader(request, "ST");
            if (searchTarget != null && !searchTarget.contains("MediaRenderer") && !searchTarget.contains("ssdp:all")) {
                continue;
            }
            String response = "HTTP/1.1 200 OK\r\n"
                    + "CACHE-CONTROL: max-age=1800\r\n"
                    + "EXT:\r\n"
                    + "LOCATION: " + location + "\r\n"
                    + "SERVER: MockRenderer/1.0 UPnP/1.0 LiveBridge/1.0\r\n"
                    + "ST: " + DEVICE_TYPE + "\r\n"
                    + "USN: uuid:mock-renderer-0001::" + DEVICE_TYPE + "\r\n"
                    + "\r\n";
            byte[] payload = response.getBytes(StandardCharsets.UTF_8);
            socket.send(new DatagramPacket(payload, payload.length, packet.getAddress(), packet.getPort()));
            System.out.printf("[SSDP] 已响应 M-SEARCH from %s:%d (ST=%s)%n",
                    packet.getAddress().getHostAddress(), packet.getPort(), searchTarget);
        }
    }

    private static String extractHeader(String message, String name) {
        for (String line : message.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase(name)) {
                return line.substring(colon + 1).trim();
            }
        }
        return null;
    }

    private static void handleDescription(HttpExchange exchange) throws IOException {
        String xml = """
                <?xml version="1.0" encoding="utf-8"?>
                <root xmlns="urn:schemas-upnp-org:device-1-0">
                  <specVersion><major>1</major><minor>0</minor></specVersion>
                  <device>
                    <deviceType>%s</deviceType>
                    <friendlyName>模拟电视 (Mock Renderer)</friendlyName>
                    <manufacturer>LiveBridge</manufacturer>
                    <modelName>MockRenderer-1</modelName>
                    <UDN>uuid:mock-renderer-0001</UDN>
                    <serviceList>
                      <service>
                        <serviceType>%s</serviceType>
                        <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
                        <controlURL>/control</controlURL>
                        <eventSubURL>/event</eventSubURL>
                        <SCPDURL>/AVTransport.xml</SCPDURL>
                      </service>
                    </serviceList>
                  </device>
                </root>
                """.formatted(DEVICE_TYPE, AVT);
        respond(exchange, 200, "text/xml; charset=\"utf-8\"", xml);
        System.out.println("[HTTP] 已下发设备描述");
    }

    private static void handleControl(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String action = String.valueOf(exchange.getRequestHeaders().getFirst("SOAPACTION"));
        System.out.printf("%n[SOAP] %s%n%s%n", action, body);

        String currentUri = between(body, "<CurrentURI>", "</CurrentURI>");
        if (currentUri != null) {
            System.out.println(">>> 收到投屏地址: " + currentUri);
        }
        if (action.contains("#Play")) {
            System.out.println(">>> 设备开始播放");
        }
        if (action.contains("#Stop")) {
            System.out.println(">>> 设备已停止");
        }
        respond(exchange, 200, "text/xml; charset=\"utf-8\"",
                "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\">"
                        + "<s:Body><u:Response xmlns:u=\"" + AVT + "\"/></s:Body></s:Envelope>");
    }

    private static String between(String text, String start, String end) {
        int from = text.indexOf(start);
        if (from < 0) {
            return null;
        }
        int to = text.indexOf(end, from + start.length());
        return to < 0 ? null : text.substring(from + start.length(), to);
    }

    private static void respond(HttpExchange exchange, int status, String contentType, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
