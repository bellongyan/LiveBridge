package io.livebridge.rtmp.amf;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 极简 AMF0 编解码器，只覆盖 RTMP 命令交互需要的子集。
 *
 * <p>支持的类型：Number / Boolean / String / Object / Null / Undefined / ECMA Array / Strict Array / Long String。
 * 不支持引用（Reference）与自定义 class，遇到时按 Null 处理——推流端（OBS / ffmpeg）不会用到。
 */
public final class Amf0 {

    public static final byte TYPE_NUMBER = 0x00;
    public static final byte TYPE_BOOLEAN = 0x01;
    public static final byte TYPE_STRING = 0x02;
    public static final byte TYPE_OBJECT = 0x03;
    public static final byte TYPE_NULL = 0x05;
    public static final byte TYPE_UNDEFINED = 0x06;
    public static final byte TYPE_REFERENCE = 0x07;
    public static final byte TYPE_ECMA_ARRAY = 0x08;
    public static final byte TYPE_OBJECT_END = 0x09;
    public static final byte TYPE_STRICT_ARRAY = 0x0A;
    public static final byte TYPE_DATE = 0x0B;
    public static final byte TYPE_LONG_STRING = 0x0C;

    /**
     * Strict Array 元素个数上限。
     *
     * <p>RTMP 命令交互（connect / createStream / publish / play）里不存在大数组，报文中的 count
     * 完全由对端控制，不能直接当作集合初始容量——否则一个 {@code 0x0A + 0x7FFFFFFF} 报文就能
     * 触发巨量预分配，抛出的是 {@link OutOfMemoryError}，而调用方只 catch Exception，等于远程 DoS。
     */
    private static final int MAX_STRICT_ARRAY = 1024;

    private Amf0() {
    }

    // ------------------------------------------------------------------
    // 解码
    // ------------------------------------------------------------------

    /** 解码一段连续的 AMF0 值（RTMP 命令消息体就是若干个连续编码的值）。 */
    public static List<Object> decode(byte[] data) {
        return decode(data, 0, data.length);
    }

    public static List<Object> decode(byte[] data, int offset, int length) {
        Reader reader = new Reader(data, offset, offset + length);
        List<Object> values = new ArrayList<>(4);
        while (reader.hasRemaining()) {
            values.add(reader.readValue());
        }
        return values;
    }

    private static final class Reader {
        private final byte[] data;
        private int pos;
        private final int limit;

        Reader(byte[] data, int offset, int limit) {
            this.data = data;
            this.pos = offset;
            this.limit = limit;
        }

        boolean hasRemaining() {
            return pos < limit;
        }

        Object readValue() {
            int marker = readUnsignedByte();
            return switch (marker) {
                case TYPE_NUMBER -> readNumber();
                case TYPE_BOOLEAN -> readUnsignedByte() != 0;
                case TYPE_STRING -> readUtf8(readUnsignedShort());
                case TYPE_LONG_STRING -> readUtf8(readInt());
                case TYPE_OBJECT -> readProperties(new LinkedHashMap<>());
                case TYPE_ECMA_ARRAY -> {
                    readInt(); // 数组长度不可靠，按对象方式解析直到 end marker
                    yield readProperties(new LinkedHashMap<>());
                }
                case TYPE_STRICT_ARRAY -> {
                    int count = readInt();
                    if (count < 0 || count > MAX_STRICT_ARRAY) {
                        throw new IllegalStateException("AMF0 Strict Array 长度非法: " + count);
                    }
                    // 容量按剩余可读字节数封顶，避免 count 与实际数据量不匹配时的浪费
                    int capacity = Math.min(count, Math.max(0, limit - pos) / 2);
                    List<Object> list = new ArrayList<>(capacity);
                    for (int i = 0; i < count && hasRemaining(); i++) {
                        list.add(readValue());
                    }
                    yield list;
                }
                case TYPE_DATE -> {
                    double millis = readNumber();
                    pos += 2; // 时区，忽略
                    yield millis;
                }
                case TYPE_REFERENCE -> {
                    pos += 2;
                    yield null;
                }
                case TYPE_NULL, TYPE_UNDEFINED -> null;
                default -> throw new IllegalStateException("不支持的 AMF0 类型: 0x" + Integer.toHexString(marker));
            };
        }

        private Map<String, Object> readProperties(Map<String, Object> target) {
            while (hasRemaining()) {
                int nameLength = readUnsignedShort();
                if (nameLength == 0) {
                    // 对象结束标记：0x00 0x00 0x09
                    int marker = readUnsignedByte();
                    if (marker == TYPE_OBJECT_END) {
                        return target;
                    }
                    // 理论上是名为空字符串的成员，继续按值读取
                    target.put("", readValue());
                    continue;
                }
                String name = readUtf8(nameLength);
                target.put(name, readValue());
            }
            return target;
        }

        private double readNumber() {
            long bits = 0;
            for (int i = 0; i < 8; i++) {
                bits = (bits << 8) | readUnsignedByte();
            }
            return Double.longBitsToDouble(bits);
        }

        private int readUnsignedByte() {
            if (pos >= limit) {
                throw new IllegalStateException("AMF0 数据越界");
            }
            return data[pos++] & 0xFF;
        }

        private int readUnsignedShort() {
            return (readUnsignedByte() << 8) | readUnsignedByte();
        }

        private int readInt() {
            return (readUnsignedByte() << 24) | (readUnsignedByte() << 16)
                    | (readUnsignedByte() << 8) | readUnsignedByte();
        }

        private String readUtf8(int length) {
            // 用 limit - pos 比较，避免 pos + length 在 length 接近 Integer.MAX_VALUE 时溢出
            if (length < 0 || length > limit - pos) {
                throw new IllegalStateException("AMF0 字符串长度非法: " + length);
            }
            String value = new String(data, pos, length, StandardCharsets.UTF_8);
            pos += length;
            return value;
        }
    }

    // ------------------------------------------------------------------
    // 编码
    // ------------------------------------------------------------------

    /** 依次编码多个 AMF0 值（用于组装命令消息体）。 */
    public static byte[] encode(Object... values) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        for (Object value : values) {
            writeValue(out, value);
        }
        return out.toByteArray();
    }

    @SuppressWarnings("unchecked")
    public static void writeValue(ByteArrayOutputStream out, Object value) {
        switch (value) {
            case null -> out.write(TYPE_NULL);
            case String text -> writeString(out, text);
            case Boolean flag -> {
                out.write(TYPE_BOOLEAN);
                out.write(flag ? 1 : 0);
            }
            case Integer intValue -> writeNumber(out, intValue.doubleValue());
            case Long longValue -> writeNumber(out, longValue.doubleValue());
            case Double doubleValue -> writeNumber(out, doubleValue);
            case Float floatValue -> writeNumber(out, floatValue.doubleValue());
            case Map<?, ?> map -> {
                out.write(TYPE_OBJECT);
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    writeStringBody(out, String.valueOf(entry.getKey()));
                    writeValue(out, entry.getValue());
                }
                out.write(0x00);
                out.write(0x00);
                out.write(TYPE_OBJECT_END);
            }
            case List<?> list -> {
                out.write(TYPE_STRICT_ARRAY);
                writeInt(out, list.size());
                for (Object item : list) {
                    writeValue(out, item);
                }
            }
            default -> throw new IllegalArgumentException("不支持的 AMF0 编码类型: " + value.getClass());
        }
    }

    private static void writeNumber(ByteArrayOutputStream out, double value) {
        out.write(TYPE_NUMBER);
        long bits = Double.doubleToLongBits(value);
        for (int i = 7; i >= 0; i--) {
            out.write((int) (bits >>> (i * 8)) & 0xFF);
        }
    }

    private static void writeString(ByteArrayOutputStream out, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= 0xFFFF) {
            out.write(TYPE_STRING);
            out.write((bytes.length >>> 8) & 0xFF);
            out.write(bytes.length & 0xFF);
        } else {
            out.write(TYPE_LONG_STRING);
            writeInt(out, bytes.length);
        }
        out.writeBytes(bytes);
    }

    /** 写对象成员的属性名：固定 2 字节长度前缀，不带类型标记。 */
    private static void writeStringBody(ByteArrayOutputStream out, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        int length = Math.min(bytes.length, 0xFFFF);
        out.write((length >>> 8) & 0xFF);
        out.write(length & 0xFF);
        out.write(bytes, 0, length);
    }

    private static void writeInt(ByteArrayOutputStream out, int value) {
        out.write((value >>> 24) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }
}
