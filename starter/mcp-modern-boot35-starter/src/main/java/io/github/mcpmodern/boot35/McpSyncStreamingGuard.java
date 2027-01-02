package io.github.mcpmodern.boot35;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import org.springframework.beans.factory.DisposableBean;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Opt-in bounded execution guard for synchronous MCP streaming tool handlers.
 *
 * <p><strong>Scope &amp; Guarantees:</strong></p>
 * <ul>
 *   <li>This helper is opt-in per tool handler; it does not automatically wrap arbitrary unguarded tools.</li>
 *   <li>Runs submitted work on a bounded {@link ThreadPoolExecutor} ({@code maxConcurrency}, {@code maxQueueCapacity});
 *       when saturated, rejects excess calls immediately with a sanitized {@value #STREAM_OVERLOADED_ERROR} result
 *       instead of spawning unbounded threads.</li>
 *   <li>Enforces an explicit waiting deadline, sends cooperative cancellation ({@code Future.cancel(true)}), and
 *       immediately removes cancelled queued tasks from the bounded work queue so expired work never executes and
 *       does not hold queue capacity. Note that cooperative interruption cannot forcibly terminate non-interruptible
 *       running callbacks; an uncooperative running callback continues occupying its bounded worker slot until it exits.</li>
 *   <li>On {@link #destroy()}, explicitly cancels all drained never-started queued tasks so waiting callers unblock
 *       immediately with {@value #STREAM_SHUTTING_DOWN_ERROR} instead of waiting for their full business deadline.</li>
 *   <li>Propagates the caller's Spring {@code SecurityContext} (when Spring Security is on the classpath) onto
 *       the worker thread and unconditionally clears {@code SecurityContextHolder} in {@code finally}.</li>
 * </ul>
 */
public class McpSyncStreamingGuard implements DisposableBean {

    public static final String STREAM_TIMEOUT_ERROR = "STREAM_TIMEOUT: tool execution exceeded configured deadline";
    public static final String STREAM_OVERLOADED_ERROR = "STREAM_OVERLOADED: streaming worker pool capacity exceeded";
    public static final String STREAM_INTERRUPTED_ERROR = "STREAM_INTERRUPTED";
    public static final String STREAM_SHUTTING_DOWN_ERROR = "STREAM_SHUTTING_DOWN: streaming guard is shutting down";

    private static final int DEFAULT_MAX_CONCURRENCY = 16;
    private static final int DEFAULT_MAX_QUEUE_CAPACITY = 0;
    private static final Duration DEFAULT_SHUTDOWN_GRACE_PERIOD = Duration.ofSeconds(5);

    private final Duration defaultTimeout;
    private final int maxConcurrency;
    private final int maxQueueCapacity;
    private final Duration shutdownGracePeriod;
    private final McpToolErrorMapper errorMapper;
    private final ThreadPoolExecutor executor;

    public McpSyncStreamingGuard(Duration defaultTimeout, McpToolErrorMapper errorMapper) {
        this(defaultTimeout, DEFAULT_MAX_CONCURRENCY, DEFAULT_MAX_QUEUE_CAPACITY, DEFAULT_SHUTDOWN_GRACE_PERIOD, errorMapper);
    }

    public McpSyncStreamingGuard(
            Duration defaultTimeout,
            int maxConcurrency,
            int maxQueueCapacity,
            Duration shutdownGracePeriod,
            McpToolErrorMapper errorMapper) {
        this.defaultTimeout = Objects.requireNonNull(defaultTimeout, "defaultTimeout must not be null");
        if (defaultTimeout.isNegative() || defaultTimeout.isZero()) {
            throw new IllegalArgumentException("defaultTimeout must be positive");
        }
        if (maxConcurrency < 1) {
            throw new IllegalArgumentException("mcp.modern.server.streaming.max-concurrency must be >= 1");
        }
        if (maxQueueCapacity < 0) {
            throw new IllegalArgumentException("mcp.modern.server.streaming.max-queue-capacity must be >= 0");
        }
        this.maxConcurrency = maxConcurrency;
        this.maxQueueCapacity = maxQueueCapacity;
        if (shutdownGracePeriod != null && shutdownGracePeriod.isNegative()) {
            throw new IllegalArgumentException("mcp.modern.server.streaming.shutdown-grace-period must be >= 0");
        }
        this.shutdownGracePeriod = Objects.requireNonNullElse(shutdownGracePeriod, DEFAULT_SHUTDOWN_GRACE_PERIOD);
        this.errorMapper = Objects.requireNonNull(errorMapper, "errorMapper must not be null");

        BlockingQueue<Runnable> workQueue = maxQueueCapacity == 0
            ? new SynchronousQueue<>()
            : new ArrayBlockingQueue<>(maxQueueCapacity);
        AtomicInteger counter = new AtomicInteger(1);
        this.executor = new ThreadPoolExecutor(
            maxConcurrency,
            maxConcurrency,
            60L,
            TimeUnit.SECONDS,
            workQueue,
            r -> {
                Thread t = new Thread(r, "mcp-modern-stream-" + counter.getAndIncrement());
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.AbortPolicy()
        );
        this.executor.allowCoreThreadTimeOut(true);
    }

    public McpSyncResponse<McpSchema.CallToolOutcome> execute(
            Callable<? extends McpSchema.CallToolOutcome> work) {
        Objects.requireNonNull(work, "work must not be null");
        return execute(defaultTimeout, work);
    }

    public McpSyncResponse<McpSchema.CallToolOutcome> execute(
            Duration timeout,
            Callable<? extends McpSchema.CallToolOutcome> work) {
        Objects.requireNonNull(work, "work must not be null");
        Object capturedSecurityContext = McpModernSecurityContextSupport.captureCurrentSecurityContext();
        Duration effectiveTimeout = resolveTimeout(timeout);
        return McpSyncResponse.streaming(notifier -> runBoundedWithContext(effectiveTimeout, capturedSecurityContext, work));
    }

    public McpSyncResponse<McpSchema.CallToolOutcome> execute(
            McpTransportContext transportContext,
            Callable<? extends McpSchema.CallToolOutcome> work) {
        Objects.requireNonNull(work, "work must not be null");
        return execute(transportContext, defaultTimeout, work);
    }

    public McpSyncResponse<McpSchema.CallToolOutcome> execute(
            McpTransportContext transportContext,
            Duration timeout,
            Callable<? extends McpSchema.CallToolOutcome> work) {
        Objects.requireNonNull(work, "work must not be null");
        Object capturedSecurityContext = McpModernSecurityContextSupport.extractSecurityContextFromTransport(transportContext);
        if (capturedSecurityContext == null) {
            capturedSecurityContext = McpModernSecurityContextSupport.captureCurrentSecurityContext();
        }
        Duration effectiveTimeout = resolveTimeout(timeout);
        Object finalCaptured = capturedSecurityContext;
        return McpSyncResponse.streaming(notifier -> runBoundedWithContext(effectiveTimeout, finalCaptured, work));
    }

    public McpSchema.CallToolOutcome runBounded(
            Duration timeout,
            Callable<? extends McpSchema.CallToolOutcome> work) {
        Objects.requireNonNull(work, "work must not be null");
        Object capturedSecurityContext = McpModernSecurityContextSupport.captureCurrentSecurityContext();
        return runBoundedWithContext(resolveTimeout(timeout), capturedSecurityContext, work);
    }

    private McpSchema.CallToolOutcome runBoundedWithContext(
            Duration effectiveTimeout,
            Object capturedSecurityContext,
            Callable<? extends McpSchema.CallToolOutcome> work) {
        Future<? extends McpSchema.CallToolOutcome> future;
        try {
            future = executor.submit(() -> {
                // shutdownNow cannot drain work already handed to a worker but not yet started.
                if (executor.isShutdown()) {
                    return errorResult(STREAM_SHUTTING_DOWN_ERROR);
                }
                return McpModernSecurityContextSupport.runWithCapturedSecurityContextAndClear(capturedSecurityContext, work);
            });
        } catch (RejectedExecutionException ex) {
            return errorResult(executor.isShutdown() ? STREAM_SHUTTING_DOWN_ERROR : STREAM_OVERLOADED_ERROR);
        }

        try {
            McpSchema.CallToolOutcome result = future.get(TimeUnit.NANOSECONDS.convert(effectiveTimeout), TimeUnit.NANOSECONDS);
            if (result == null) {
                return errorResult(errorMapper.mapError(new IllegalStateException("streaming tool returned null outcome")));
            }
            return result;
        } catch (TimeoutException ex) {
            future.cancel(true);
            removeQueuedTask(future);
            return errorResult(STREAM_TIMEOUT_ERROR);
        } catch (InterruptedException ex) {
            future.cancel(true);
            removeQueuedTask(future);
            Thread.currentThread().interrupt();
            return errorResult(STREAM_INTERRUPTED_ERROR);
        } catch (CancellationException ex) {
            return errorResult(executor.isShutdown() ? STREAM_SHUTTING_DOWN_ERROR : STREAM_INTERRUPTED_ERROR);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            if (cause instanceof InterruptedException && executor.isShutdown()) {
                return errorResult(STREAM_SHUTTING_DOWN_ERROR);
            }
            return errorResult(errorMapper.mapError(cause));
        }
    }

    private void removeQueuedTask(Future<?> future) {
        if (future instanceof Runnable runnable) {
            executor.remove(runnable);
        }
    }

    private Duration resolveTimeout(Duration timeout) {
        return (timeout != null && !timeout.isNegative() && !timeout.isZero()) ? timeout : defaultTimeout;
    }

    private static McpSchema.CallToolResult errorResult(String message) {
        return McpSchema.CallToolResult.builder()
            .addContent(McpSchema.TextContent.builder(message).build())
            .isError(true)
            .build();
    }

    public int getMaxConcurrency() {
        return maxConcurrency;
    }

    public int getMaxQueueCapacity() {
        return maxQueueCapacity;
    }

    public int getActiveCount() {
        return executor.getActiveCount();
    }

    public int getQueueSize() {
        return executor.getQueue().size();
    }

    public boolean isShutdown() {
        return executor.isShutdown();
    }

    public boolean isTerminated() {
        return executor.isTerminated();
    }

    @Override
    public void destroy() {
        List<Runnable> dropped = executor.shutdownNow();
        for (Runnable task : dropped) {
            if (task instanceof Future<?> future) {
                future.cancel(false);
            }
        }
        try {
            executor.awaitTermination(TimeUnit.NANOSECONDS.convert(shutdownGracePeriod), TimeUnit.NANOSECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
