package io.livebridge.rtmp;

import io.livebridge.api.error.ApiException;
import io.livebridge.config.LiveBridgeProperties;
import io.livebridge.domain.Room;
import io.livebridge.rtmp.amf.Amf0;
import io.livebridge.service.RoomService;
import io.livebridge.service.StreamRegistry;
import io.livebridge.stream.LiveStream;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.timeout.IdleStateEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RTMP 会话处理器：处理命令交互与媒体数据。
 *
 * <p>推流握手流程（OBS / ffmpeg 一致）：
 * <pre>
 * C: connect(app=live)          S: Window Ack Size + Set Peer Bandwidth + _result(NetConnection.Connect.Success)
 * C: releaseStream / FCPublish  S: _result
 * C: createStream               S: _result(streamId=1)
 * C: publish(streamKey, live)   S: Stream Begin + onStatus(NetStream.Publish.Start)
 * C: audio/video/data ...       S: （转成 FLV 广播给观众 / 复用为 TS 切片）
 * </pre>
 */
public class RtmpSessionHandler extends SimpleChannelInboundHandler<RtmpMessage> {

    private static final Logger log = LoggerFactory.getLogger(RtmpSessionHandler.class);

    /** OBS / ffmpeg 使用消息流 1 推流。 */
    private static final int PUBLISH_STREAM_ID = 1;

    private final RoomService roomService;
    private final StreamRegistry streamRegistry;
    private final LiveBridgeProperties.Rtmp config;

    private String remote = "-";
    private String appName;
    private String streamKey;
    private LiveStream liveStream;
    private boolean connected;
    private boolean publishing;
    private long mediaPackets;

    public RtmpSessionHandler(RoomService roomService, StreamRegistry streamRegistry,
                              LiveBridgeProperties.Rtmp config) {
        this.roomService = roomService;
        this.streamRegistry = streamRegistry;
        this.config = config;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        remote = String.valueOf(ctx.channel().remoteAddress());
        log.info("【RTMP】连接建立 remote={}", remote);
        super.channelActive(ctx);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, RtmpMessage message) {
        try {
            switch (message.type()) {
                case RtmpMessageType.COMMAND_AMF0 -> handleCommand(ctx, message.payload());
                case RtmpMessageType.COMMAND_AMF3 -> {
                    // AMF3 命令消息体首字节为 0x00，之后是标准 AMF0 编码
                    byte[] payload = message.payload();
                    if (payload.length > 1) {
                        byte[] stripped = new byte[payload.length - 1];
                        System.arraycopy(payload, 1, stripped, 0, stripped.length);
                        handleCommand(ctx, stripped);
                    }
                }
                case RtmpMessageType.AUDIO, RtmpMessageType.VIDEO, RtmpMessageType.DATA_AMF0 -> handleMedia(message);
                default -> {
                    // Set Chunk Size 已在解码器处理；ACK / Window Ack 等本服务无需响应
                }
            }
        } catch (Exception ex) {
            log.error("【RTMP】处理消息失败 remote={} streamKey={} type={}", remote, streamKey, message.type(), ex);
            ctx.close();
        }
    }

    // ------------------------------------------------------------------
    // 命令处理
    // ------------------------------------------------------------------

    private void handleCommand(ChannelHandlerContext ctx, byte[] payload) {
        List<Object> values = Amf0.decode(payload);
        if (values.isEmpty() || !(values.get(0) instanceof String command)) {
            return;
        }
        double transactionId = values.size() > 1 && values.get(1) instanceof Double txn ? txn : 0.0;
        switch (command) {
            case "connect" -> onConnect(ctx, transactionId, values);
            // 显式传 (Object) null，表示 _result 的第三个参数就是 null；
            // 直接写 null 会变成空数组，语义不同
            case "releaseStream", "FCPublish", "_checkbw" -> RtmpWriter.sendResult(ctx, transactionId, (Object) null);
            case "createStream" -> RtmpWriter.sendResult(ctx, transactionId, (double) PUBLISH_STREAM_ID);
            case "publish" -> onPublish(ctx, values);
            case "play", "play2" -> {
                // 本服务的播放走 HTTP-FLV / HLS，不支持 RTMP 播放
                RtmpWriter.sendOnStatus(ctx, PUBLISH_STREAM_ID, "error", "NetStream.Play.Failed",
                        "请使用 HTTP-FLV 或 HLS 地址播放");
                ctx.close();
            }
            case "deleteStream", "closeStream", "FCUnpublish" -> stopPublishing("客户端主动断流");
            case "getStreamLength" -> RtmpWriter.sendResult(ctx, transactionId, 0.0);
            default -> log.debug("【RTMP】忽略命令 command={} remote={}", command, remote);
        }
    }

    private void onConnect(ChannelHandlerContext ctx, double transactionId, List<Object> values) {
        String app = "";
        if (values.size() > 2 && values.get(2) instanceof Map<?, ?> commandObject) {
            Object value = commandObject.get("app");
            if (value instanceof String text) {
                app = text;
            }
        }
        // app 可能带查询串，如 live?token=xxx
        int queryIndex = app.indexOf('?');
        if (queryIndex >= 0) {
            app = app.substring(0, queryIndex);
        }
        if (!app.isBlank() && !app.equals(config.appName())) {
            log.warn("【RTMP】应用名不匹配 remote={} app={} 期望={}", remote, app, config.appName());
            RtmpWriter.sendError(ctx, transactionId, "NetConnection.Connect.Rejected",
                    "推流地址应为 rtmp://host:" + config.port() + "/" + config.appName() + "/{stream_key}");
            ctx.close();
            return;
        }
        appName = app.isBlank() ? config.appName() : app;
        connected = true;

        Map<String, Object> serverInfo = new LinkedHashMap<>();
        serverInfo.put("fmsVer", "FMS/3,5,7,7009");
        serverInfo.put("capabilities", 31.0);
        serverInfo.put("mode", 1.0);

        Map<String, Object> status = new LinkedHashMap<>();
        status.put("level", "status");
        status.put("code", "NetConnection.Connect.Success");
        status.put("description", "LiveBridge 连接成功");
        status.put("objectEncoding", 0.0);

        RtmpWriter.sendWindowAckSize(ctx, 2_500_000);
        RtmpWriter.sendPeerBandwidth(ctx, 2_500_000, 2);
        RtmpWriter.sendResult(ctx, transactionId, serverInfo, status);
        log.info("【RTMP】connect remote={} app={}", remote, appName);
    }

    private void onPublish(ChannelHandlerContext ctx, List<Object> values) {
        if (!connected) {
            RtmpWriter.sendError(ctx, 0, "NetConnection.Connect.Rejected", "请先发送 connect 命令");
            ctx.close();
            return;
        }
        String name = values.size() > 3 ? String.valueOf(values.get(3)) : "";
        int queryIndex = name.indexOf('?');
        if (queryIndex >= 0) {
            name = name.substring(0, queryIndex);
        }
        if (name.isBlank()) {
            RtmpWriter.sendOnStatus(ctx, PUBLISH_STREAM_ID, "error", "NetStream.Publish.BadName", "stream_key 为空");
            ctx.close();
            return;
        }

        Room room = roomService.findByStreamKey(name).orElse(null);
        if (room == null) {
            if (!config.acceptUnknownStreamKeys()) {
                log.warn("【RTMP】拒绝未注册的推流密钥 streamKey={} remote={}", name, remote);
                RtmpWriter.sendOnStatus(ctx, PUBLISH_STREAM_ID, "error", "NetStream.Publish.BadName",
                        "stream_key 未注册，请先调用 POST /api/rooms 创建直播间");
                ctx.close();
                return;
            }
            try {
                room = roomService.ensureRoomForStream(name);
            } catch (ApiException ex) {
                // 非法 key（长度/字符集越界）：不能让它进 URL、房间名和日志
                log.warn("【RTMP】拒绝非法推流密钥 streamKey={} remote={} reason={}",
                        name, remote, ex.getMessage());
                RtmpWriter.sendOnStatus(ctx, PUBLISH_STREAM_ID, "error", "NetStream.Publish.BadName",
                        ex.getMessage());
                ctx.close();
                return;
            }
        }

        LiveStream stream = streamRegistry.getOrCreate(name);
        boolean started = stream.startPublish(() -> ctx.channel().close());
        if (!started) {
            log.warn("【RTMP】重复推流被拒绝 streamKey={} remote={}", name, remote);
            RtmpWriter.sendOnStatus(ctx, PUBLISH_STREAM_ID, "error", "NetStream.Publish.BadName",
                    "该 stream_key 正在推流中，请先断开原推流端");
            ctx.close();
            return;
        }

        this.liveStream = stream;
        this.streamKey = name;
        this.publishing = true;
        this.mediaPackets = 0;

        RtmpWriter.sendStreamBegin(ctx, PUBLISH_STREAM_ID);
        RtmpWriter.sendOnStatus(ctx, PUBLISH_STREAM_ID, "status", "NetStream.Publish.Start", "开始推流");
        log.info("【RTMP】publish 成功 streamKey={} roomId={} remote={}", name, room.roomId(), remote);
    }

    private void handleMedia(RtmpMessage message) {
        if (!publishing || liveStream == null) {
            return;
        }
        if (mediaPackets++ == 0) {
            log.info("【RTMP】收到首个媒体包 streamKey={} type={} ts={} size={}",
                    streamKey, message.type(), message.timestamp(), message.payload().length);
        }
        liveStream.onMedia(message.type(), message.timestamp(), message.payload());
    }

    private void stopPublishing(String reason) {
        if (!publishing) {
            return;
        }
        publishing = false;
        if (liveStream != null) {
            liveStream.stopPublish();
        }
        log.info("【RTMP】推流结束 streamKey={} reason={} 媒体包={}", streamKey, reason, mediaPackets);
    }

    // ------------------------------------------------------------------
    // 连接生命周期
    // ------------------------------------------------------------------

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        stopPublishing("连接断开");
        log.info("【RTMP】连接关闭 remote={} streamKey={}", remote, streamKey);
        super.channelInactive(ctx);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof IdleStateEvent) {
            log.warn("【RTMP】读空闲超时，主动断开 remote={} streamKey={}", remote, streamKey);
            stopPublishing("读空闲超时");
            ctx.close();
            return;
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.warn("【RTMP】连接异常 remote={} streamKey={} error={}", remote, streamKey, cause.toString());
        stopPublishing("连接异常");
        ctx.close();
    }
}
