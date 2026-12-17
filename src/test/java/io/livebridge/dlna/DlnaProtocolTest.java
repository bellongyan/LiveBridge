package io.livebridge.dlna;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DLNA 协议层测试：设备描述解析、DIDL-Lite 生成、SOAP 调用。
 *
 * <p>SOAP 部分用 JDK 内置 HttpServer 起一个假设备，真实发出 HTTP 请求并断言报文内容，
 * 不依赖局域网里真的有电视。
 */
class DlnaProtocolTest {

    private static final String DEVICE_XML = """
            <?xml version="1.0" encoding="utf-8"?>
            <root xmlns="urn:schemas-upnp-org:device-1-0">
              <specVersion><major>1</major><minor>0</minor></specVersion>
              <device>
                <deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType>
                <friendlyName>NAS</friendlyName>
                <UDN>uuid:server-1</UDN>
                <deviceList>
                  <device>
                    <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
                    <friendlyName>客厅电视</friendlyName>
                    <manufacturer>Samsung</manufacturer>
                    <modelName>Q80</modelName>
                    <UDN>uuid:renderer-1</UDN>
                    <serviceList>
                      <service>
                        <serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>
                        <controlURL>/upnp/control/cm</controlURL>
                      </service>
                      <service>
                        <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                        <controlURL>/upnp/control/AVTransport1</controlURL>
                      </service>
                    </serviceList>
                  </device>
                </deviceList>
              </device>
            </root>
            """;

    private HttpServer server;
    private final List<String> requestBodies = new CopyOnWriteArrayList<>();
    private final List<String> soapActions = new CopyOnWriteArrayList<>();
    private String baseUrl;

    @BeforeEach
    void startFakeDevice() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/control", exchange -> {
            requestBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            soapActions.add(String.valueOf(exchange.getRequestHeaders().getFirst("SOAPACTION")));
            byte[] body = ("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\">"
                    + "<s:Body><u:PlayResponse xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"/>"
                    + "</s:Body></s:Envelope>").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/xml; charset=\"utf-8\"");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/reject", exchange -> {
            byte[] body = ("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body>"
                    + "<s:Fault><faultcode>s:Client</faultcode><detail><UPnPError>"
                    + "<errorCode>701</errorCode><errorDescription>Transition not available</errorDescription>"
                    + "</UPnPError></detail></s:Fault></s:Body></s:Envelope>").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/xml; charset=\"utf-8\"");
            exchange.sendResponseHeaders(500, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/state", exchange -> {
            byte[] body = ("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body>"
                    + "<u:GetTransportInfoResponse xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">"
                    + "<CurrentTransportState>STOPPED</CurrentTransportState>"
                    + "<CurrentTransportStatus>OK</CurrentTransportStatus>"
                    + "</u:GetTransportInfoResponse></s:Body></s:Envelope>").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/xml; charset=\"utf-8\"");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopFakeDevice() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void 应能从嵌套设备里解析出渲染器并解析出绝对控制地址() {
        URI location = URI.create("http://192.168.1.20:9197/dmr.xml");
        Optional<DeviceDescription> parsed = DeviceDescription.parse(DEVICE_XML, location);

        assertTrue(parsed.isPresent(), "应解析出 MediaRenderer");
        DeviceDescription device = parsed.get();
        assertEquals("uuid:renderer-1", device.udn());
        assertEquals("客厅电视", device.friendlyName());
        assertEquals("Samsung", device.manufacturer());
        assertEquals("Q80", device.modelName());
        assertTrue(device.isMediaRenderer());
        // 相对 path 要按描述 URL 解析成绝对地址，并且必须是 AVTransport 而不是 ConnectionManager
        assertEquals("http://192.168.1.20:9197/upnp/control/AVTransport1", device.controlUrl().toString());
    }

    @Test
    void 相对路径应基于描述文件所在目录解析() {
        String xml = DEVICE_XML.replace("/upnp/control/AVTransport1", "control/avt");
        URI location = URI.create("http://192.168.1.20:9197/desc/dmr.xml");

        DeviceDescription device = DeviceDescription.parse(xml, location).orElseThrow();
        assertEquals("http://192.168.1.20:9197/desc/control/avt", device.controlUrl().toString());
    }

    @Test
    void 非渲染器设备应被忽略() {
        String xml = DEVICE_XML.replace("urn:schemas-upnp-org:device:MediaRenderer:1",
                "urn:schemas-upnp-org:device:MediaServer:1");
        assertTrue(DeviceDescription.parse(xml, URI.create("http://192.168.1.20/dmr.xml")).isEmpty());
    }

    @Test
    void 带DOCTYPE的文档应被拒绝以防XXE() {
        String xml = "<?xml version=\"1.0\"?><!DOCTYPE root [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>"
                + "<root><device><deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>"
                + "<UDN>&xxe;</UDN></device></root>";
        assertTrue(DeviceDescription.parse(xml, URI.create("http://192.168.1.20/dmr.xml")).isEmpty());
    }

    @Test
    void DIDL应正确转义并携带protocolInfo() {
        String didl = DidlLite.videoItem("客厅 & 厨房", "http://192.168.1.5:8080/hls/a?x=1&y=2",
                "application/vnd.apple.mpegurl");

        assertTrue(didl.contains("<dc:title>客厅 &amp; 厨房</dc:title>"));
        assertTrue(didl.contains("protocolInfo=\"http-get:*:application/vnd.apple.mpegurl:*\""));
        assertTrue(didl.contains("x=1&amp;y=2"), "URL 中的 & 必须转义，否则设备解析会失败");
        assertTrue(didl.contains("object.item.videoItem"));
    }

    @Test
    void 投屏应发出SetAVTransportURI与Play两个SOAP请求() throws Exception {
        SoapClient client = new SoapClient(HttpClient.newHttpClient());
        URI controlUrl = URI.create(baseUrl + "/control");
        String mediaUrl = "http://192.168.1.5:8080/hls/testkey01.m3u8";

        client.setAvTransportUri(controlUrl, mediaUrl, DidlLite.videoItem("测试", mediaUrl,
                "application/vnd.apple.mpegurl"));
        client.play(controlUrl);
        client.stop(controlUrl);

        assertEquals(3, requestBodies.size(), "应依次发送 SetAVTransportURI / Play / Stop");
        assertTrue(soapActions.get(0).contains("#SetAVTransportURI"));
        assertTrue(soapActions.get(1).contains("#Play"));
        assertTrue(soapActions.get(2).contains("#Stop"));

        String setUriBody = requestBodies.get(0);
        assertTrue(setUriBody.contains("<InstanceID>0</InstanceID>"));
        assertTrue(setUriBody.contains("<CurrentURI>" + mediaUrl + "</CurrentURI>"));
        assertTrue(setUriBody.contains("&lt;DIDL-Lite"), "DIDL 元数据必须作为转义后的字符串放在元素里");
        assertTrue(setUriBody.contains("urn:schemas-upnp-org:service:AVTransport:1"));
    }

    @Test
    void 查询传输状态应解析当前播放状态() throws Exception {
        SoapClient client = new SoapClient(HttpClient.newHttpClient());
        assertEquals("STOPPED", client.getTransportState(URI.create(baseUrl + "/state")));
    }

    @Test
    void 设备未返回传输状态时应返回null() throws Exception {
        SoapClient client = new SoapClient(HttpClient.newHttpClient());
        assertNull(client.getTransportState(URI.create(baseUrl + "/control")),
                "只有 PlayResponse 没有 CurrentTransportState，应返回 null");
    }

    @Test
    void 设备返回UPnP错误时应抛出带错误码的异常() {
        SoapClient client = new SoapClient(HttpClient.newHttpClient());
        SoapClient.DlnaException error = assertThrows(SoapClient.DlnaException.class,
                () -> client.play(URI.create(baseUrl + "/reject")));
        assertTrue(error.getMessage().contains("701"), "错误信息应包含 UPnP 错误码：" + error.getMessage());
        assertTrue(error.getMessage().contains("Transition not available"));
    }

    @Test
    void SSDP响应应能解析出LOCATION() {
        String response = "HTTP/1.1 200 OK\r\n"
                + "CACHE-CONTROL: max-age=1800\r\n"
                + "LOCATION: http://192.168.1.20:9197/dmr.xml\r\n"
                + "SERVER: Linux/4.4 UPnP/1.0 Samsung/1.0\r\n"
                + "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n"
                + "USN: uuid:renderer-1::urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n";

        SsdpDiscovery.Response parsed = SsdpDiscovery.parse(response);
        assertEquals("http://192.168.1.20:9197/dmr.xml", parsed.location());
        assertEquals("uuid:renderer-1::urn:schemas-upnp-org:device:MediaRenderer:1", parsed.usn());
    }
}
