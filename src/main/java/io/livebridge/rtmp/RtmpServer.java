package io.livebridge.rtmp;

import io.livebridge.config.LiveBridgeProperties;
import io.livebridge.service.RoomService;
import io.livebridge.service.StreamRegistry;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.util.concurrent.DefaultThreadFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * RTMP 推流服务端（独立端口，默认 1935）。
 *
 * <p>独立于 Spring WebFlux 的 Reactor Netty，使用裸 Netty 启动，
 * 这样可以直接控制 pipeline、chunk 解码与协议层错误处理。
 * 实现 {@link SmartLifecycle} 以跟随 Spring 容器一起启停。
 */
@Component
public class RtmpServer implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(RtmpServer.class);

    private final LiveBridgeProperties properties;
    private final RtmpChannelInitializer channelInitializer;

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;
    private volatile boolean running;
    private volatile int boundPort = -1;

    public RtmpServer(LiveBridgeProperties properties, RoomService roomService, StreamRegistry streamRegistry) {
        this.properties = properties;
        this.channelInitializer = new RtmpChannelInitializer(roomService, streamRegistry, properties);
    }

    @Override
    public void start() {
        LiveBridgeProperties.Rtmp config = properties.rtmp();
        if (!config.enabled()) {
            log.warn("RTMP 推流服务已被配置关闭（livebridge.rtmp.enabled=false）");
            return;
        }
        int bossThreads = Math.max(1, config.bossThreads());
        bossGroup = new NioEventLoopGroup(bossThreads, new DefaultThreadFactory("rtmp-boss", true));
        workerGroup = new NioEventLoopGroup(Math.max(0, config.workerThreads()),
                new DefaultThreadFactory("rtmp-io", true));

        ServerBootstrap bootstrap = new ServerBootstrap();
        bootstrap.group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .option(ChannelOption.SO_BACKLOG, 256)
                .option(ChannelOption.SO_REUSEADDR, true)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childOption(ChannelOption.SO_KEEPALIVE, true)
                .childHandler(channelInitializer);

        try {
            serverChannel = bootstrap.bind(config.port()).sync().channel();
            boundPort = config.port();
            running = true;
            log.info("【RTMP】服务已启动 0.0.0.0:{} 推流地址 rtmp://localhost:{}/{}/{streamKey}",
                    boundPort, boundPort, config.appName());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            shutdownGroups();
            throw new IllegalStateException("RTMP 服务启动被中断", ex);
        } catch (RuntimeException ex) {
            shutdownGroups();
            throw new IllegalStateException("RTMP 服务启动失败，端口 " + config.port()
                    + " 可能已被占用：" + ex.getMessage(), ex);
        }
    }

    @Override
    public void stop() {
        running = false;
        Channel channel = serverChannel;
        if (channel != null) {
            channel.close();
            serverChannel = null;
        }
        shutdownGroups();
        log.info("【RTMP】服务已停止");
    }

    private void shutdownGroups() {
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS);
            workerGroup = null;
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS);
            bossGroup = null;
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    public boolean isListening() {
        return running && serverChannel != null && serverChannel.isActive();
    }

    public int boundPort() {
        return boundPort;
    }
}
