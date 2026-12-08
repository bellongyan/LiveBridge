package io.livebridge.rtmp;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * RTMP 简单握手（simple handshake）。
 *
 * <pre>
 * 客户端                     服务端
 *   C0 (1B 版本) + C1 (1536B)  ──►
 *                              ◄──  S0 (1B 版本) + S1 (1536B) + S2 (1536B)
 *   C2 (1536B)                ──►   （不校验内容，直接丢弃）
 * </pre>
 *
 * <p>S1 的时间戳字段填 0、其余填随机数；S2 回显 C1（把 time2 填成 C1 的 time）。
 * 握手完成后本 handler 会把自己从 pipeline 移除，后续字节自动交给 chunk 解码器。
 */
public class RtmpHandshakeHandler extends ByteToMessageDecoder {

    private static final int HANDSHAKE_SIZE = 1536;
    private static final int C0C1_SIZE = 1 + HANDSHAKE_SIZE;

    private enum State {
        /** 等待 C0+C1。 */
        WAIT_C0C1,
        /** 等待 C2。 */
        WAIT_C2,
        /** 已完成。 */
        DONE
    }

    private State state = State.WAIT_C0C1;

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        while (true) {
            switch (state) {
                case WAIT_C0C1 -> {
                    if (in.readableBytes() < C0C1_SIZE) {
                        return;
                    }
                    byte[] c0c1 = new byte[C0C1_SIZE];
                    in.readBytes(c0c1);
                    if (c0c1[0] != 0x03) {
                        // 只支持明文 RTMP（1935 端口）；RTMPE/RTMPS 需要 TLS，不在本服务范围内
                        ctx.close();
                        return;
                    }
                    ctx.writeAndFlush(buildS0S1S2(c0c1));
                    state = State.WAIT_C2;
                }
                case WAIT_C2 -> {
                    if (in.readableBytes() < HANDSHAKE_SIZE) {
                        return;
                    }
                    in.skipBytes(HANDSHAKE_SIZE);
                    state = State.DONE;
                    ctx.pipeline().remove(this);
                    return; // 剩余字节由 ByteToMessageDecoder 自动转交给下一个 handler
                }
                default -> {
                    return;
                }
            }
        }
    }

    private ByteBuf buildS0S1S2(byte[] c0c1) {
        ByteBuf buffer = io.netty.buffer.Unpooled.buffer(1 + HANDSHAKE_SIZE * 2);
        buffer.writeByte(0x03); // S0：版本 3

        buffer.writeInt(0);     // S1.time = 0
        buffer.writeInt(0);     // S1.zero
        byte[] random = new byte[HANDSHAKE_SIZE - 8];
        ThreadLocalRandom.current().nextBytes(random);
        buffer.writeBytes(random); // S1.random

        // S2：回显 C1（time 拷贝、time2 填 C1.time、random 拷贝 C1.random）
        buffer.writeBytes(c0c1, 1, 4);           // time = C1.time
        buffer.writeBytes(c0c1, 1, 4);           // time2 = C1.time
        buffer.writeBytes(c0c1, 9, HANDSHAKE_SIZE - 8);
        return buffer;
    }
}
