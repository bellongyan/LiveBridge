package io.livebridge.rtmp;

import io.livebridge.rtmp.amf.Amf0;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * RTMP 出站消息编码：把一条消息按 128 字节 chunk 切开写出。
 *
 * <p>服务端不发送音视频，只发控制消息与命令响应，所以固定使用默认 chunk size（128）即可，
 * 无需与推流端协商 Set Chunk Size，兼容性最好。
 */
final class RtmpWriter {

    /** 首包用 fmt=0 携带完整消息头，后续 chunk 用 fmt=3 复用。 */
    private static final int OUT_CHUNK_SIZE = 128;
    private static final int CSID = 3;

    private RtmpWriter() {
    }

    /** 发送一条 RTMP 消息。 */
    static void send(ChannelHandlerContext ctx, int type, long streamId, byte[] payload) {
        int total = payload.length;
        ByteBuf buffer = ctx.alloc().buffer(total + 32);
        int offset = 0;
        boolean first = true;
        do {
            if (first) {
                buffer.writeByte(CSID);           // fmt=0, chunk stream id = 3
                buffer.writeMedium(0);            // timestamp
                buffer.writeMedium(total);        // message length
                buffer.writeByte(type);           // message type id
                buffer.writeIntLE((int) streamId); // message stream id（小端）
                first = false;
            } else {
                buffer.writeByte(0xC0 | CSID);    // fmt=3 续包
            }
            int length = Math.min(OUT_CHUNK_SIZE, total - offset);
            buffer.writeBytes(payload, offset, length);
            offset += length;
        } while (offset < total);
        ctx.writeAndFlush(buffer);
    }

    /** 发送 Window Acknowledgement Size（客户端据此决定何时回 ACK）。 */
    static void sendWindowAckSize(ChannelHandlerContext ctx, int size) {
        send(ctx, RtmpMessageType.WINDOW_ACK_SIZE, 0, intToBytes(size));
    }

    /** 发送 Set Peer Bandwidth。 */
    static void sendPeerBandwidth(ChannelHandlerContext ctx, int size, int limitType) {
        byte[] payload = new byte[5];
        payload[0] = (byte) (size >>> 24);
        payload[1] = (byte) (size >>> 16);
        payload[2] = (byte) (size >>> 8);
        payload[3] = (byte) size;
        payload[4] = (byte) limitType;
        send(ctx, RtmpMessageType.SET_PEER_BANDWIDTH, 0, payload);
    }

    /** Stream Begin 用户控制消息，告诉客户端消息流已就绪。 */
    static void sendStreamBegin(ChannelHandlerContext ctx, int streamId) {
        byte[] payload = new byte[6];
        payload[0] = 0x00; // event type = Stream Begin
        payload[1] = 0x00;
        payload[2] = (byte) (streamId >>> 24);
        payload[3] = (byte) (streamId >>> 16);
        payload[4] = (byte) (streamId >>> 8);
        payload[5] = (byte) streamId;
        send(ctx, RtmpMessageType.USER_CONTROL, 0, payload);
    }

    /** 发送 _result 响应。 */
    static void sendResult(ChannelHandlerContext ctx, double transactionId, Object... values) {
        // 注意：调用方传单个 null 时，Java 会把它当成"整个数组为 null"，
        // 这里必须兜住，否则 OBS 的 releaseStream / FCPublish 会直接把连接打挂
        Object[] args = values == null ? new Object[0] : values;
        Object[] all = new Object[args.length + 2];
        all[0] = "_result";
        all[1] = transactionId;
        System.arraycopy(args, 0, all, 2, args.length);
        send(ctx, RtmpMessageType.COMMAND_AMF0, 0, Amf0.encode(all));
    }

    /** 发送 _error 响应。 */
    static void sendError(ChannelHandlerContext ctx, double transactionId, String code, String description) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("level", "error");
        info.put("code", code);
        info.put("description", description);
        send(ctx, RtmpMessageType.COMMAND_AMF0, 0, Amf0.encode("_error", transactionId, null, info));
    }

    /** 发送 onStatus 通知。 */
    static void sendOnStatus(ChannelHandlerContext ctx, double transactionId, String level,
                             String code, String description) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("level", level);
        info.put("code", code);
        info.put("description", description);
        info.put("clientid", "livebridge");
        send(ctx, RtmpMessageType.COMMAND_AMF0, 0, Amf0.encode("onStatus", transactionId, null, info));
    }

    private static byte[] intToBytes(int value) {
        return new byte[]{
                (byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value
        };
    }
}
