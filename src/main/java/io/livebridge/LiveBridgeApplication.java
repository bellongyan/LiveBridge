package io.livebridge;

import io.livebridge.config.LiveBridgeProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * LiveBridge 启动入口。
 *
 * <p>整体分三层：
 * <ul>
 *   <li><b>接入层</b> {@code io.livebridge.rtmp}：Netty 实现的 RTMP 服务端，负责握手、Chunk 拆包、AMF0 命令交互；</li>
 *   <li><b>业务层</b> {@code io.livebridge.service} / {@code io.livebridge.api}：内存房间管理、REST 接口、健康检查；</li>
 *   <li><b>流媒体处理层</b> {@code io.livebridge.stream}：FLV 封装、GOP 缓存、MPEG-TS 复用与 HLS 切片。</li>
 * </ul>
 *
 * <p>HTTP 侧使用 Spring WebFlux（底层 Reactor Netty），HTTP-FLV 长连接以推送式 {@code Publisher} 实现，
 * 音视频数据不落盘、不经过任何外部组件。
 */
@SpringBootApplication
@ConfigurationPropertiesScan(basePackageClasses = LiveBridgeProperties.class)
public class LiveBridgeApplication {

    public static void main(String[] args) {
        SpringApplication.run(LiveBridgeApplication.class, args);
    }
}
