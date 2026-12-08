package io.livebridge.tools;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.CompletionStage;

/**
 * WebSocket 推流通道（对应服务端 {@code /ws/publish/{stream_key}}）。
 *
 * <p>帧格式：{@code [type:1][timestamp:8][FLV tag body]}，大端。
 * 这条通道的意义在于：浏览器扩展打不开原生 TCP，但能开 WebSocket。
 */
public final class WsTagSink implements TagSink, AutoCloseable {

    private final WebSocket webSocket;

    private WsTagSink(WebSocket webSocket) {
        this.webSocket = webSocket;
    }

    public static WsTagSink connect(String url) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        WebSocket socket = client.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .buildAsync(URI.create(url), new WebSocket.Listener() {
                    @Override
                    public void onOpen(WebSocket ws) {
                        ws.request(1);
                    }

                    @Override
                    public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                        System.out.println("[WS] 服务端: " + data);
                        ws.request(1);
                        return null;
                    }

                    @Override
                    public void onError(WebSocket ws, Throwable error) {
                        System.err.println("[WS] 连接错误: " + error);
                    }

                    @Override
                    public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
                        System.out.println("[WS] 连接关闭: " + statusCode + " " + reason);
                        return null;
                    }
                })
                .join();
        return new WsTagSink(socket);
    }

    @Override
    public void send(int tagType, long timestampMs, byte[] flvTagBody) {
        ByteBuffer buffer = ByteBuffer.allocate(9 + flvTagBody.length);
        buffer.put((byte) tagType);
        buffer.putLong(timestampMs);
        buffer.put(flvTagBody);
        buffer.flip();
        webSocket.sendBinary(buffer, true).join();
    }

    @Override
    public void close() {
        try {
            webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "bye").join();
        } catch (RuntimeException ignored) {
            // 连接可能已断开
        }
    }
}
