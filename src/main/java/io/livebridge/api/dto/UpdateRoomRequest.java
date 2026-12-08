package io.livebridge.api.dto;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 修改直播间请求体（字段均可选，只改传了的）。
 *
 * @param name      新的房间名称
 * @param streamKey 新的推流密钥；正在直播的房间不允许修改
 */
public record UpdateRoomRequest(
        @Size(max = 64, message = "房间名称最长 64 个字符") String name,
        @Pattern(regexp = "^[A-Za-z0-9_-]{4,64}$", message = "stream_key 只能包含字母、数字、下划线和连字符，长度 4~64")
        String streamKey) {
}
