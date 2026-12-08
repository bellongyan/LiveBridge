package io.livebridge.api.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * 投屏请求：把某个流连线到某台 DLNA 设备。
 *
 * @param udn       目标设备唯一标识
 * @param streamKey 要投送的直播流
 * @param format    投送格式：flv（默认）/ hls
 * @param host      本机局域网地址（页面可选，留空自动探测）
 */
public record CastRequest(
        @NotBlank(message = "udn 不能为空") String udn,
        @NotBlank(message = "streamKey 不能为空") String streamKey,
        String format,
        String host) {
}
