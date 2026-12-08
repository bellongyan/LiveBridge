package io.livebridge.rtmp;

import io.livebridge.config.LiveBridgeProperties;
import io.livebridge.service.RoomService;
import io.livebridge.service.StreamRegistry;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.timeout.IdleStateHandler;

import java.util.concurrent.TimeUnit;

/**
 * RTMP 连接 pipeline 装配。
 *
 * <pre>
 * SocketChannel
 *   └─ idle        : 读空闲检测（推流端异常掉线时兜底断开）
 *   └─ handshake   : C0/C1/S0/S1/S2/C2 简单握手，完成后自移除
 *   └─ chunk       : chunk 流 -> 完整 RtmpMessage
 *   └─ session     : 命令交互 + 媒体数据上抛
 * </pre>
 */
public class RtmpChannelInitializer extends ChannelInitializer<SocketChannel> {

    private final RoomService roomService;
    private final StreamRegistry streamRegistry;
    private final LiveBridgeProperties properties;

    public RtmpChannelInitializer(RoomService roomService, StreamRegistry streamRegistry,
                                  LiveBridgeProperties properties) {
        this.roomService = roomService;
        this.streamRegistry = streamRegistry;
        this.properties = properties;
    }

    @Override
    protected void initChannel(SocketChannel channel) {
        long idleTimeoutMs = properties.rtmp().publishIdleTimeoutMs();
        if (idleTimeoutMs > 0) {
            channel.pipeline().addLast("idle",
                    new IdleStateHandler(0, 0, idleTimeoutMs, TimeUnit.MILLISECONDS));
        }
        channel.pipeline().addLast("handshake", new RtmpHandshakeHandler());
        channel.pipeline().addLast("chunk", new RtmpChunkDecoder());
        channel.pipeline().addLast("session", new RtmpSessionHandler(roomService, streamRegistry, properties.rtmp()));
    }
}
