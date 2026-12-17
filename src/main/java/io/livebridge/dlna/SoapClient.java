package io.livebridge.dlna;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * UPnP AVTransport 的 SOAP 客户端。
 *
 * <p>控制一个 DLNA 渲染器播放我们的直播流，只需要三步：
 * <pre>
 * SetAVTransportURI(InstanceID=0, CurrentURI=流地址, CurrentURIMetaData=DIDL-Lite)
 * Play(InstanceID=0, Speed=1)
 * —— 停止时 Stop(InstanceID=0)
 * </pre>
 *
 * <p>请求是标准的 SOAP 1.1：POST 到设备的 controlURL，{@code SOAPACTION} 头指明要调的动作，
 * Body 里是信封包裹的动作参数。设备出错时返回 HTTP 500 + {@code UPnPError/errorCode}。
 */
public final class SoapClient {

    private static final String AV_TRANSPORT_TYPE = "urn:schemas-upnp-org:service:AVTransport:1";
    private static final Pattern ERROR_CODE = Pattern.compile("<errorCode>(\\d+)</errorCode>");
    private static final Pattern ERROR_DESCRIPTION = Pattern.compile("<errorDescription>([^<]*)</errorDescription>");
    private static final Pattern TRANSPORT_STATE = Pattern.compile("<CurrentTransportState>([^<]*)</CurrentTransportState>");

    private final HttpClient http;

    public SoapClient(HttpClient http) {
        this.http = http;
    }

    /** 设置播放地址（此时设备只是"准备好"，并不会真的播）。 */
    public void setAvTransportUri(URI controlUrl, String mediaUrl, String metadata) throws DlnaException {
        Map<String, String> args = new LinkedHashMap<>();
        args.put("InstanceID", "0");
        args.put("CurrentURI", mediaUrl);
        args.put("CurrentURIMetaData", metadata);
        invoke(controlUrl, "SetAVTransportURI", args);
    }

    /** 开始播放。 */
    public void play(URI controlUrl) throws DlnaException {
        Map<String, String> args = new LinkedHashMap<>();
        args.put("InstanceID", "0");
        args.put("Speed", "1");
        invoke(controlUrl, "Play", args);
    }

    /** 停止播放。 */
    public void stop(URI controlUrl) throws DlnaException {
        Map<String, String> args = new LinkedHashMap<>();
        args.put("InstanceID", "0");
        invoke(controlUrl, "Stop", args);
    }

    /**
     * 查询当前传输状态：PLAYING / PAUSED_PLAYBACK / STOPPED / NO_MEDIA_PRESENT ...
     *
     * <p>投屏自动恢复用它区分「设备可达但播放已经停了」与「设备掉线连不上」。
     * 设备没有返回该字段时返回 {@code null}。
     */
    public String getTransportState(URI controlUrl) throws DlnaException {
        Map<String, String> args = new LinkedHashMap<>();
        args.put("InstanceID", "0");
        String body = invoke(controlUrl, "GetTransportInfo", args);
        Matcher matcher = TRANSPORT_STATE.matcher(body == null ? "" : body);
        return matcher.find() ? matcher.group(1).trim() : null;
    }

    private String invoke(URI controlUrl, String action, Map<String, String> arguments) throws DlnaException {
        String body = buildEnvelope(action, arguments);
        HttpRequest request = HttpRequest.newBuilder(controlUrl)
                .timeout(Duration.ofSeconds(6))
                .header("Content-Type", "text/xml; charset=\"utf-8\"")
                .header("SOAPACTION", "\"" + AV_TRANSPORT_TYPE + "#" + action + "\"")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return response.body();
            }
            String errorText = response.body() == null ? "" : response.body();
            Matcher codeMatcher = ERROR_CODE.matcher(errorText);
            Matcher descMatcher = ERROR_DESCRIPTION.matcher(errorText);
            String code = codeMatcher.find() ? codeMatcher.group(1) : String.valueOf(response.statusCode());
            String description = descMatcher.find() ? descMatcher.group(1) : "设备拒绝执行 " + action;
            throw new DlnaException("UPnP 错误 " + code + "：" + description + "（" + action + "）");
        } catch (IOException ex) {
            throw new DlnaException("无法连接设备控制地址 " + controlUrl + "：" + ex.getMessage());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new DlnaException("调用设备超时被中断");
        }
    }

    /** 组装 SOAP 1.1 信封。 */
    static String buildEnvelope(String action, Map<String, String> arguments) {
        StringBuilder body = new StringBuilder(512);
        body.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
                .append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"")
                .append(" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">")
                .append("<s:Body>")
                .append("<u:").append(action).append(" xmlns:u=\"").append(AV_TRANSPORT_TYPE).append("\">");
        arguments.forEach((name, value) ->
                body.append('<').append(name).append('>')
                        .append(XmlText.escape(value))
                        .append("</").append(name).append('>'));
        body.append("</u:").append(action).append('>')
                .append("</s:Body></s:Envelope>");
        return body.toString();
    }

    /** DLNA 操作失败。 */
    public static class DlnaException extends Exception {
        public DlnaException(String message) {
            super(message);
        }
    }
}
