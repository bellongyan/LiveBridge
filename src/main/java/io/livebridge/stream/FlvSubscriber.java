package io.livebridge.stream;

import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;

import java.util.ArrayDeque;

/**
 * 单个 HTTP-FLV 观看者：既是 {@link Publisher}（交给 WebFlux 写响应），也是 {@link Subscription}。
 *
 * <p>设计要点：
 * <ul>
 *   <li><b>推送式</b>：数据由推流线程主动 {@code offer}，不轮询、不阻塞，延迟只有一个网络往返；</li>
 *   <li><b>有界队列</b>：堆积字节超过上限时丢弃非关键帧，保证慢客户端不会把服务端内存吃穿；</li>
 *   <li><b>关键帧对齐</b>：若某个关键帧都塞不进去，说明消费严重落后，直接清空积压，
 *       从当前关键帧重新开始——FLV 序列在关键帧处是可重新同步的，不会产生花屏扩散；</li>
 *   <li><b>线程安全</b>：队列操作在 {@code this} 锁内，遵循 Reactive Streams 的 request/drain 模型。</li>
 * </ul>
 */
final class FlvSubscriber implements Publisher<DataBuffer>, Subscription {

    private static final Logger log = LoggerFactory.getLogger(FlvSubscriber.class);
    private static final DataBufferFactory BUFFER_FACTORY = DefaultDataBufferFactory.sharedInstance;

    private final LiveStream stream;
    private final String streamKey;
    private final int maxPendingBytes;
    private final String remoteAddress;
    private final ArrayDeque<byte[]> queue = new ArrayDeque<>();

    /** 最近一次真正把数据写给下游的时间；对端掉线时 WebFlux 不再请求，这个值会停住。 */
    private volatile long lastDeliveredAt;

    private Subscriber<? super DataBuffer> downstream;
    private long requested;
    private int pendingBytes;
    private boolean started;
    private boolean completed;
    private boolean completedSignalled;
    private boolean errorSignalled;
    private boolean cancelled;
    private long droppedFrames;
    private long droppedBytes;

    FlvSubscriber(LiveStream stream, String streamKey, int maxPendingBytes, String remoteAddress) {
        this.stream = stream;
        this.streamKey = streamKey;
        this.maxPendingBytes = maxPendingBytes;
        this.remoteAddress = remoteAddress;
    }

    String remoteAddress() {
        return remoteAddress;
    }

    /** 该订阅者是否仍在正常收数据（而不是 TCP 已死、写不出去）。 */
    boolean isDelivering(long now, long idleMs) {
        long deliveredAt = lastDeliveredAt;
        return deliveredAt > 0 && now - deliveredAt <= idleMs;
    }

    /** 用于拒绝重复订阅的空实现。 */
    private static final Subscription EMPTY_SUBSCRIPTION = new Subscription() {
        @Override
        public void request(long n) {
        }

        @Override
        public void cancel() {
        }
    };

    @Override
    public void subscribe(Subscriber<? super DataBuffer> subscriber) {
        if (this.downstream != null) {
            subscriber.onSubscribe(EMPTY_SUBSCRIPTION);
            subscriber.onError(new IllegalStateException("该 Publisher 只允许单次订阅"));
            return;
        }
        this.downstream = subscriber;
        // 注册到 LiveStream：由推流线程在流锁内把「FLV 头 + 元数据 + 序列头 + GOP 缓存」灌进来，
        // 保证初始数据与后续实时帧的顺序绝对正确
        stream.registerSubscriber(this);
        subscriber.onSubscribe(this);
        drain();
    }

    /** 由 {@link LiveStream} 在持有流锁的情况下调用，写入初始数据（FLV 头、序列头、GOP 缓存）。 */
    void start(byte[] initialBytes) {
        synchronized (this) {
            queue.addLast(initialBytes);
            pendingBytes = initialBytes.length;
            started = true;
        }
    }

    /**
     * 推流线程投递一个 FLV tag。
     *
     * @param tag      已封装好的完整 FLV tag
     * @param keyframe 是否为关键帧
     */
    void offer(byte[] tag, boolean keyframe) {
        synchronized (this) {
            if (cancelled || completed || !started) {
                return;
            }
            if (pendingBytes + tag.length > maxPendingBytes) {
                if (!keyframe) {
                    droppedFrames++;
                    droppedBytes += tag.length;
                    return;
                }
                // 关键帧都放不进去：丢弃全部积压，从当前关键帧重新对齐
                log.warn("【FLV】订阅者消费过慢，丢弃{}帧/{}KB积压 streamKey={}",
                        droppedFrames, (droppedBytes + pendingBytes) / 1024, streamKey);
                queue.clear();
                pendingBytes = 0;
                droppedFrames = 0;
                droppedBytes = 0;
            }
            queue.addLast(tag);
            pendingBytes += tag.length;
        }
        drain();
    }

    /** 推流结束，通知下游完成。 */
    void complete() {
        synchronized (this) {
            if (cancelled || completed) {
                return;
            }
            completed = true;
        }
        drain();
    }

    @Override
    public void request(long n) {
        if (n <= 0) {
            // Reactive Streams 规范 3.9：request(n<=0) 必须通过 onError(IllegalArgumentException)
            // 通知下游。静默 cancel 会把上游（或框架）的 bug 掩盖掉。
            signalError(new IllegalArgumentException("请求数量必须为正: " + n));
            return;
        }
        synchronized (this) {
            long total = requested + n;
            requested = total < 0 ? Long.MAX_VALUE : total;
        }
        drain();
    }

    /**
     * 只向下游发一次终止信号，随后清理订阅。
     *
     * <p>与 {@code completedSignalled} 同理：{@code onError} 只能触发一次，
     * 已经终止（完成 / 取消 / 报错过）的订阅直接忽略。
     */
    private void signalError(Throwable error) {
        synchronized (this) {
            if (cancelled || errorSignalled || completedSignalled) {
                return;
            }
            errorSignalled = true;
        }
        try {
            downstream.onError(error);
        } catch (Throwable t) {
            log.debug("【FLV】下游 onError 抛出异常 streamKey={}", streamKey, t);
        }
        cancel();
    }

    @Override
    public void cancel() {
        synchronized (this) {
            if (cancelled) {
                return;
            }
            cancelled = true;
            queue.clear();
            pendingBytes = 0;
        }
        stream.removeSubscriber(this);
    }

    /** 无锁重入保护的 drain：只有抢到 wip 的线程真正发数据。 */
    private void drain() {
        if (!wipAcquire()) {
            return;
        }
        int missed = 1;
        for (; ; ) {
            boolean signalComplete = false;
            for (; ; ) {
                byte[] item;
                synchronized (this) {
                    if (cancelled || requested <= 0) {
                        item = null;
                    } else {
                        item = queue.poll();
                        if (item != null) {
                            requested--;
                            pendingBytes -= item.length;
                        }
                    }
                    if (item == null && completed && !cancelled) {
                        signalComplete = true;
                    }
                }
                if (item == null) {
                    break;
                }
                try {
                    downstream.onNext(BUFFER_FACTORY.wrap(item));
                    lastDeliveredAt = System.currentTimeMillis();
                } catch (Throwable t) {
                    // 下游写失败（对端断网、连接已关闭等）：只废弃这一个订阅，
                    // 绝不能让异常顺着 push 冒泡回推流线程，否则一个观众写失败会把推流端踢下线，
                    // 而且 wip 不释放、subscriber 残留在集合里造成泄漏。
                    log.warn("【FLV】下游写入异常，断开该订阅 streamKey={}", streamKey, t);
                    cancel();
                    return;
                }
            }
            if (signalComplete) {
                synchronized (this) {
                    if (cancelled || completedSignalled) {
                        return;
                    }
                    completedSignalled = true;
                }
                log.debug("【FLV】推流结束，关闭订阅 streamKey={}", streamKey);
                try {
                    downstream.onComplete();
                } catch (Throwable t) {
                    // 同样不能把下游异常带回到 stopPublish 的调用方（推流线程）
                    log.warn("【FLV】下游 onComplete 异常 streamKey={}", streamKey, t);
                }
                return;
            }
            missed = wipRelease(missed);
            if (missed == 0) {
                return;
            }
        }
    }

    // 极简 WIP 计数：保证同一时刻只有一个线程在 drain
    private final java.util.concurrent.atomic.AtomicInteger wip = new java.util.concurrent.atomic.AtomicInteger();

    private boolean wipAcquire() {
        return wip.getAndIncrement() == 0;
    }

    private int wipRelease(int missed) {
        return wip.addAndGet(-missed);
    }

    long droppedFrames() {
        return droppedFrames;
    }
}
