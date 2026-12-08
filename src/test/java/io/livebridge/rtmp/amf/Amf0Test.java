package io.livebridge.rtmp.amf;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** AMF0 编解码往返测试。 */
class Amf0Test {

    @Test
    void 命令往返编解码() {
        Map<String, Object> commandObject = new LinkedHashMap<>();
        commandObject.put("app", "live");
        commandObject.put("tcUrl", "rtmp://localhost:1935/live");
        commandObject.put("fpad", false);

        byte[] encoded = Amf0.encode("connect", 1.0, commandObject);
        List<Object> values = Amf0.decode(encoded);

        assertEquals(3, values.size());
        assertEquals("connect", values.get(0));
        assertEquals(1.0, values.get(1));

        Map<?, ?> decoded = assertInstanceOf(Map.class, values.get(2));
        assertEquals("live", decoded.get("app"));
        assertEquals(Boolean.FALSE, decoded.get("fpad"));
    }

    @Test
    void 嵌套数组与null往返() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("width", 1280.0);
        metadata.put("stereo", true);
        metadata.put("codes", List.of("h264", "aac"));

        byte[] encoded = Amf0.encode("onMetaData", metadata, null);
        List<Object> values = Amf0.decode(encoded);

        Map<?, ?> map = assertInstanceOf(Map.class, values.get(1));
        assertEquals(1280.0, map.get("width"));
        assertEquals(Boolean.TRUE, map.get("stereo"));
        assertEquals(List.of("h264", "aac"), map.get("codes"));
        assertNull(values.get(2));
    }

    @Test
    void 长字符串使用LongString类型() {
        String longText = "x".repeat(70_000);
        byte[] encoded = Amf0.encode(longText);
        assertEquals(Amf0.TYPE_LONG_STRING, encoded[0]);
        List<Object> decoded = Amf0.decode(encoded);
        assertEquals(longText, decoded.get(0));
    }

    @Test
    void 空对象编码可被解析() {
        byte[] encoded = Amf0.encode(new LinkedHashMap<String, Object>());
        assertTrue(Amf0.decode(encoded).isEmpty() || Amf0.decode(encoded).get(0) instanceof Map<?, ?>);
    }
}
