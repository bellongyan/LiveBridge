package io.livebridge.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 并发基础设施：Java 25 虚拟线程。
 *
 * <p>为什么这里需要虚拟线程：新观众接入 HTTP-FLV 时，服务端要在流锁内拷贝
 * 「FLV 头 + 序列头 + GOP 缓存」（最大 8MB），这是一次纯内存的大块拷贝。
 * 如果直接在 Reactor Netty 的事件循环线程上做，会同时拖慢该线程上其它连接的读写。
 * 交给虚拟线程执行：每个连接一个虚拟线程，创建/销毁几乎零成本、不占用平台线程池，
 * 事件循环只负责收发字节。
 */
@Configuration
public class ConcurrencyConfig {

    /**
     * 每个任务一个虚拟线程的执行器，随容器关闭。
     */
    @Bean(destroyMethod = "close")
    public ExecutorService virtualThreadExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }

    /** 把虚拟线程执行器适配成 Reactor 调度器，供 {@code subscribeOn} 使用。 */
    @Bean
    public Scheduler virtualThreadScheduler(ExecutorService virtualThreadExecutor) {
        return Schedulers.fromExecutor(virtualThreadExecutor);
    }
}
