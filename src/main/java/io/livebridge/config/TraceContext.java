package io.livebridge.config;

import java.util.concurrent.Callable;

/**
 * 请求级追踪上下文，基于 Java 25 正式版 API {@link ScopedValue}。
 *
 * <p>{@code ScopedValue} 相比 {@code ThreadLocal}：不可变、作用域显式、随调用栈自动回收，
 * 且与虚拟线程天然兼容（不会像 ThreadLocal 那样在大量虚拟线程下产生内存泄漏风险）。
 * 这里用它把一次 REST 请求的 traceId 绑定在调用链上，结构化日志里可直接串起同一次请求的所有记录。
 */
public final class TraceContext {

    private static final ScopedValue<String> TRACE_ID = ScopedValue.newInstance();

    private TraceContext() {
    }

    /** 当前作用域内的 traceId，未绑定时返回 "-"。 */
    public static String traceId() {
        return TRACE_ID.orElse("-");
    }

    /** 在绑定了 traceId 的作用域内执行。 */
    public static <T> T callWithTrace(String traceId, Callable<T> body) {
        try {
            return ScopedValue.where(TRACE_ID, traceId).call(body::call);
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
