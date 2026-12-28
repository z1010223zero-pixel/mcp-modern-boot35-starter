package io.github.mcpmodern.boot35;

import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import org.springframework.beans.factory.DisposableBean;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounded execution guard for synchronous MCP streaming tool handlers.
 *
 * <p>Because {@code mcp-core:2.2.1} does not automatically interrupt synchronous streaming threads
 * on abrupt client disconnect, this helper runs streaming work with an explicit upper-bound timeout
 * and actively cancels ({@code Future.cancel(true)}) any runaway handler so servlet threads cannot
 * leak indefinitely.</p>
 */
public class McpSyncStreamingGuard implements DisposableBean {

    public static final String STREAM_TIMEOUT_ERROR = "STREAM_TIMEOUT: tool execution exceeded configured deadline";

    private final Duration defaultTimeout;
    private final McpToolErrorMapper errorMapper;
    private final ExecutorService executor;

    public McpSyncStreamingGuard(Duration defaultTimeout, McpToolErrorMapper errorMapper) {
        this.defaultTimeout = Objects.requireNonNull(defaultTimeout, "defaultTimeout must not be null");
        this.errorMapper = Objects.requireNonNull(errorMapper, "errorMapper must not be null");
        AtomicInteger counter = new AtomicInteger(1);
        this.executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "mcp-modern-stream-" + counter.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
    }

    public McpSyncResponse<McpSchema.CallToolOutcome> execute(
            Callable<? extends McpSchema.CallToolOutcome> work) {
        return execute(defaultTimeout, work);
    }

    public McpSyncResponse<McpSchema.CallToolOutcome> execute(
            Duration timeout,
            Callable<? extends McpSchema.CallToolOutcome> work) {
        Duration effectiveTimeout = (timeout != null && !timeout.isNegative() && !timeout.isZero())
            ? timeout
            : defaultTimeout;
        return McpSyncResponse.streaming(notifier -> runBounded(effectiveTimeout, work));
    }

    public McpSchema.CallToolOutcome runBounded(
            Duration timeout,
            Callable<? extends McpSchema.CallToolOutcome> work) {
        Duration effectiveTimeout = (timeout != null && !timeout.isNegative() && !timeout.isZero())
            ? timeout
            : defaultTimeout;
        Future<? extends McpSchema.CallToolOutcome> future = executor.submit(work);
        try {
            return future.get(effectiveTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            future.cancel(true);
            return McpSchema.CallToolResult.builder()
                .addContent(McpSchema.TextContent.builder(STREAM_TIMEOUT_ERROR).build())
                .isError(true)
                .build();
        } catch (InterruptedException ex) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return McpSchema.CallToolResult.builder()
                .addContent(McpSchema.TextContent.builder("STREAM_INTERRUPTED").build())
                .isError(true)
                .build();
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            return McpSchema.CallToolResult.builder()
                .addContent(McpSchema.TextContent.builder(errorMapper.mapError(cause)).build())
                .isError(true)
                .build();
        }
    }

    @Override
    public void destroy() {
        executor.shutdownNow();
    }
}
