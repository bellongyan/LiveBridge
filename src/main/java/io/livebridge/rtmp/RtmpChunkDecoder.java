package io.livebridge.rtmp;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.TooLongFrameException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * RTMP Chunk 流解码器：把 chunk 流重组成完整的 {@link RtmpMessage}。
 *
 * <p>关键概念：
 * <ul>
 *   <li><b>Chunk Basic Header</b>：1~3 字节，包含 fmt（消息头格式）与 chunk stream id（csid）；</li>
 *   <li><b>Message Header</b>：fmt=0 为 11 字节绝对时间戳 + 长度 + 类型 + 消息流 ID；
 *       fmt=1 为 7 字节（时间戳差值）；fmt=2 为 3 字节；fmt=3 无消息头（续包或沿用上一条）；</li>
 *   <li><b>Chunk Size</b>：默认 128 字节，推流端会用 Set Chunk Size(1) 调大，解码器必须跟随；</li>
 *   <li><b>Extended Timestamp</b>：3 字节时间戳为 0xFFFFFF 时，额外追加 4 字节。</li>
 * </ul>
 *
 * <p>解码采用"先试探、后提交"：只有整块 payload 都在缓冲区里才修改状态并消费字节，
 * 否则回滚读指针等待更多数据，避免半包导致时间戳被重复累加。
 */
public class RtmpChunkDecoder extends ByteToMessageDecoder {

    private static final Logger log = LoggerFactory.getLogger(RtmpChunkDecoder.class);

    private static final int DEFAULT_CHUNK_SIZE = 128;
    /** 单条消息长度上限，防止恶意/异常推流打爆内存。 */
    private static final long MAX_MESSAGE_SIZE = 16L * 1024 * 1024;

    private int chunkSize = DEFAULT_CHUNK_SIZE;
    private final Map<Integer, ChunkStream> chunkStreams = new HashMap<>();

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        while (true) {
            in.markReaderIndex();
            if (!decodeChunk(in, out)) {
                in.resetReaderIndex();
                return;
            }
        }
    }

    /**
     * 尝试解出一个 chunk。
     *
     * @return true 表示已消费字节（可能产出一个完整消息）；false 表示数据不足，需要回滚
     */
    private boolean decodeChunk(ByteBuf in, List<Object> out) {
        if (in.readableBytes() < 1) {
            return false;
        }
        int first = in.readUnsignedByte();
        int fmt = (first >>> 6) & 0x03;
        int csid = first & 0x3F;
        if (csid == 0) {
            if (in.readableBytes() < 1) {
                return false;
            }
            csid = 64 + in.readUnsignedByte();
        } else if (csid == 1) {
            if (in.readableBytes() < 2) {
                return false;
            }
            int low = in.readUnsignedByte();
            int high = in.readUnsignedByte();
            csid = 64 + low + (high << 8);
        }

        ChunkStream cs = chunkStreams.computeIfAbsent(csid, key -> new ChunkStream());
        if (fmt == 0) {
            // 新消息开始：丢弃同 csid 上可能残留的半包
            cs.payload = null;
            cs.payloadSize = 0;
        }

        int headerSize = switch (fmt) {
            case 0 -> 11;
            case 1 -> 7;
            case 2 -> 3;
            default -> 0;
        };
        if (in.readableBytes() < headerSize) {
            return false;
        }

        long timestamp = cs.timestamp;
        long timestampDelta = cs.timestampDelta;
        long messageLength = cs.messageLength;
        int messageType = cs.messageType;
        long messageStreamId = cs.messageStreamId;
        boolean extended = cs.extendedTimestamp;

        switch (fmt) {
            case 0 -> {
                timestamp = readUInt24(in);
                messageLength = readUInt24(in);
                messageType = in.readUnsignedByte();
                messageStreamId = in.readUnsignedIntLE();
                timestampDelta = 0;
                if (timestamp == 0xFFFFFF) {
                    if (in.readableBytes() < 4) {
                        return false;
                    }
                    timestamp = in.readUnsignedInt();
                    extended = true;
                } else {
                    extended = false;
                }
            }
            case 1 -> {
                timestampDelta = readUInt24(in);
                messageLength = readUInt24(in);
                messageType = in.readUnsignedByte();
                if (timestampDelta == 0xFFFFFF) {
                    if (in.readableBytes() < 4) {
                        return false;
                    }
                    timestampDelta = in.readUnsignedInt();
                    extended = true;
                } else {
                    extended = false;
                }
                timestamp = cs.timestamp + timestampDelta;
            }
            case 2 -> {
                timestampDelta = readUInt24(in);
                if (timestampDelta == 0xFFFFFF) {
                    if (in.readableBytes() < 4) {
                        return false;
                    }
                    timestampDelta = in.readUnsignedInt();
                    extended = true;
                } else {
                    extended = false;
                }
                timestamp = cs.timestamp + timestampDelta;
            }
            default -> {
                // fmt=3：续包沿用上一条消息头；若这是新消息（无半包），按上一个 delta 推进时间戳
                if (extended) {
                    if (in.readableBytes() < 4) {
                        return false;
                    }
                    in.skipBytes(4);
                }
                if (cs.payload == null) {
                    timestamp = cs.timestamp + cs.timestampDelta;
                    timestampDelta = cs.timestampDelta;
                }
            }
        }

        if (messageLength < 0 || messageLength > MAX_MESSAGE_SIZE) {
            throw new TooLongFrameException("RTMP 消息长度非法: " + messageLength);
        }

        int alreadyRead = cs.payload == null ? 0 : cs.payloadSize;
        long remaining = messageLength - alreadyRead;
        int toRead = (int) Math.min(chunkSize, remaining);
        if (in.readableBytes() < toRead) {
            return false;
        }

        // —— 数据齐备，提交状态 ——
        cs.timestamp = timestamp;
        cs.timestampDelta = timestampDelta;
        cs.messageLength = messageLength;
        cs.messageType = messageType;
        cs.messageStreamId = messageStreamId;
        cs.extendedTimestamp = extended;
        if (cs.payload == null) {
            cs.payload = new byte[(int) messageLength];
            cs.payloadSize = 0;
        }
        in.readBytes(cs.payload, cs.payloadSize, toRead);
        cs.payloadSize += toRead;

        if (cs.payloadSize >= messageLength) {
            byte[] fullPayload = cs.payload;
            cs.payload = null;
            cs.payloadSize = 0;
            if (messageType == RtmpMessageType.SET_CHUNK_SIZE) {
                if (fullPayload.length >= 4) {
                    int newSize = ((fullPayload[0] & 0x7F) << 24)
                            | ((fullPayload[1] & 0xFF) << 16)
                            | ((fullPayload[2] & 0xFF) << 8)
                            | (fullPayload[3] & 0xFF);
                    if (newSize > 0) {
                        chunkSize = newSize;
                        log.debug("RTMP Set Chunk Size -> {}", newSize);
                    }
                }
            } else {
                out.add(new RtmpMessage(messageType, (int) messageStreamId, timestamp, fullPayload));
            }
        }
        return true;
    }

    private static long readUInt24(ByteBuf in) {
        return in.readUnsignedMedium();
    }

    /** 单个 chunk stream 的解码状态。 */
    private static final class ChunkStream {
        long timestamp;
        long timestampDelta;
        long messageLength;
        int messageType;
        long messageStreamId;
        boolean extendedTimestamp;
        byte[] payload;
        int payloadSize;
    }
}
