package io.livebridge.api.dto;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 创建直播间请求体（可选字段，允许空 body）。
 *
 * @param name      房间名称，缺省自动生成
 * @param streamKey 自定义推流密钥，缺省随机生成 16 位
 */
public record CreateRoomRequest(
        @Size(max = 64, message = "房间名称最长 64 个字符") String name,
        @Pattern(regexp = "^[A-Za-z0-9_-]{4,64}$", message = "stream_key 只能包含字母、数字、下划线和连字符，长度 4~64")
        String streamKey) {
}
