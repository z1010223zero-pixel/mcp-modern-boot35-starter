package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Deterministic latch-based real HTTP & lifecycle tests for positive-capacity waiting queues
 * in {@link McpSyncStreamingGuard} (DOT-010):
 * 1. Timed-out queued work never executes and immediately releases its queue slot so a subsequent
 *    request can enter the queue while the running worker is still busy (while overflow still rejects).
 * 2. {@link McpSyncStreamingGuard#destroy()} explicitly terminates waiting callers for drained
 *    never-started queued tasks with {@link McpSyncStreamingGuard#STREAM_SHUTTING_DOWN_ERROR}
 *    well before their full business deadline, without executing them, and terminates in bounded time.
 */
@SpringBootTest(
    classes = McpSyncStreamingGuardQueuedLifecycleRealHttpTest.QueuedHostApp.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "mcp.modern.server.state.hmac-secret=starter-queued-lifecycle-secret-key-0123456789abcdef",
        "mcp.modern.server.streaming.default-timeout=200ms",
        "mcp.modern.server.streaming.max-concurrency=1",
        "mcp.modern.server.streaming.max-queue-capacity=1",
        "mcp.modern.server.streaming.shutdown-grace-period=2s"
    }
)
public class McpSyncStreamingGuardQueuedLifecycleRealHttpTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final Map<String, Object> META = Map.of(
        "io.modelcontextprotocol/protocolVersion", PROTOCOL_VERSION,
        "io.modelcontextprotocol/clientCapabilities", Map.of()
    );
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @LocalServerPort
    private int port;

    @Autowired
    private QueueProbes probes;

    @Autowired
    private McpSyncStreamingGuard guard;

    static final class QueueProbes {
        volatile CountDownLatch workerEntered = new CountDownLatch(1);
        volatile CountDownLatch workerRelease = new CountDownLatch(1);
        final AtomicInteger expiredQueuedExecutions = new AtomicInteger(0);
        final AtomicInteger replacementQueuedExecutions = new AtomicInteger(0);

        void reset() {
            workerEntered = new CountDownLatch(1);
            workerRelease = new CountDownLatch(1);
            expiredQueuedExecutions.set(0);
            replacementQueuedExecutions.set(0);
        }
    }

    @Configuration
    @EnableAutoConfiguration(exclude = {
        org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration.class,
        org.springframework.boot.actuate.autoconfigure.security.servlet.ManagementWebSecurityAutoConfiguration.class
    })
    static class QueuedHostApp {

        @Bean
        QueueProbes queueProbes() {
            return new QueueProbes();
        }

        @Bean
        McpSyncTool latchedWorkerTool(McpJsonMapper jsonMapper, McpSyncStreamingGuard guard, QueueProbes probes) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("latched_worker", jsonMapper, "{\"type\":\"object\",\"properties\":{}}").build(),
                (ctx, req) -> guard.execute(ctx.transportContext(), Duration.ofSeconds(5), () -> {
                    probes.workerEntered.countDown();
                    probes.workerRelease.await(5, TimeUnit.SECONDS);
                    return McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("worker-done").build())
                        .isError(false)
                        .build();
                })
            );
        }

        @Bean
        McpSyncTool shortTimeoutQueuedTool(McpJsonMapper jsonMapper, McpSyncStreamingGuard guard, QueueProbes probes) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("short_timeout_queued", jsonMapper, "{\"type\":\"object\",\"properties\":{}}").build(),
                (ctx, req) -> guard.execute(ctx.transportContext(), Duration.ofMillis(120), () -> {
                    probes.expiredQueuedExecutions.incrementAndGet();
                    return McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("expired-should-not-run").build())
                        .isError(false)
                        .build();
                })
            );
        }

        @Bean
        McpSyncTool replacementQueuedTool(McpJsonMapper jsonMapper, McpSyncStreamingGuard guard, QueueProbes probes) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("replacement_queued", jsonMapper, "{\"type\":\"object\",\"properties\":{}}").build(),
                (ctx, req) -> guard.execute(ctx.transportContext(), Duration.ofSeconds(5), () -> {
                    probes.replacementQueuedExecutions.incrementAndGet();
                    return McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("replacement-ok").build())
                        .isError(false)
                        .build();
                })
            );
        }
    }

    private String callToolRaw(int id, String toolName) throws Exception {
        Map<String, Object> body = Map.of(
            "jsonrpc", "2.0",
            "id", id,
            "method", "tools/call",
            "params", Map.of("_meta", META, "name", toolName, "arguments", Map.of())
        );
        HttpResponse<String> res = HTTP.send(
            HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                .header("Mcp-Method", "tools/call")
                .header("Mcp-Name", toolName)
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                .build(),
            HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).as("body=%s", res.body()).isEqualTo(200);
        return res.body();
    }

    private static void awaitQueueSize(McpSyncStreamingGuard targetGuard, int expectedSize) throws InterruptedException {
        long deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadlineNs) {
            if (targetGuard.getQueueSize() == expectedSize) {
                return;
            }
            Thread.sleep(10L);
        }
        assertThat(targetGuard.getQueueSize()).isEqualTo(expectedSize);
    }

    @Test
    void timedOutQueuedRequestFreesQueueCapacityImmediatelyAndNeverExecutesOverRealHttp() throws Exception {
        probes.reset();
        assertThat(guard.getMaxConcurrency()).isEqualTo(1);
        assertThat(guard.getMaxQueueCapacity()).isEqualTo(1);

        // 1. Occupy the sole worker thread deterministically via latch
        CompletableFuture<String> runningWorker = CompletableFuture.supplyAsync(() -> {
            try {
                return callToolRaw(401, "latched_worker");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        assertThat(probes.workerEntered.await(3, TimeUnit.SECONDS)).isTrue();

        // 2. Submit a queued request with 120ms deadline -> must time out in queue and free queue slot immediately
        String expiredBody = callToolRaw(402, "short_timeout_queued");
        assertThat(expiredBody).contains(McpSyncStreamingGuard.STREAM_TIMEOUT_ERROR);
        assertThat(guard.getQueueSize()).isZero();
        assertThat(probes.expiredQueuedExecutions.get()).isZero();

        // 3. While the worker is STILL blocked, a replacement request must be accepted into the reclaimed queue slot
        CompletableFuture<String> replacementQueued = CompletableFuture.supplyAsync(() -> {
            try {
                return callToolRaw(403, "replacement_queued");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        awaitQueueSize(guard, 1);

        // 4. With worker=1 + queue=1 both full again, an overflow request must still reject immediately
        String overflowBody = callToolRaw(404, "replacement_queued");
        assertThat(overflowBody).contains(McpSyncStreamingGuard.STREAM_OVERLOADED_ERROR);

        // 5. Release worker -> worker finishes, replacement runs & finishes, expired task STILL has 0 executions
        probes.workerRelease.countDown();
        assertThat(runningWorker.get(5, TimeUnit.SECONDS)).contains("worker-done");
        assertThat(replacementQueued.get(5, TimeUnit.SECONDS)).contains("replacement-ok");
        assertThat(probes.replacementQueuedExecutions.get()).isEqualTo(1);
        assertThat(probes.expiredQueuedExecutions.get()).isZero();
        assertThat(guard.getQueueSize()).isZero();
    }

    @Test
    void destroyCancelsQueuedNotYetStartedWorkExplicitlyBeforeBusinessDeadline() throws Exception {
        McpSyncStreamingGuard disposableGuard = new McpSyncStreamingGuard(
            Duration.ofSeconds(10), 1, 1, Duration.ofSeconds(2), new DefaultMcpToolErrorMapper());

        CountDownLatch workerEntered = new CountDownLatch(1);
        CountDownLatch workerInterrupted = new CountDownLatch(1);
        AtomicInteger queuedTaskExecutions = new AtomicInteger(0);

        // 1. Occupy sole worker with a cooperative task
        CompletableFuture<McpSchema.CallToolOutcome> runningCall = CompletableFuture.supplyAsync(() ->
            disposableGuard.runBounded(Duration.ofSeconds(10), () -> {
                workerEntered.countDown();
                try {
                    Thread.sleep(10_000L);
                    return McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("unexpected-finish").build())
                        .isError(false)
                        .build();
                } catch (InterruptedException ex) {
                    workerInterrupted.countDown();
                    Thread.currentThread().interrupt();
                    return McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("worker-interrupted").build())
                        .isError(true)
                        .build();
                }
            }));
        assertThat(workerEntered.await(3, TimeUnit.SECONDS)).isTrue();

        // 2. Enqueue a second task with a long 10s business deadline
        CompletableFuture<McpSchema.CallToolOutcome> queuedCall = CompletableFuture.supplyAsync(() ->
            disposableGuard.runBounded(Duration.ofSeconds(10), () -> {
                queuedTaskExecutions.incrementAndGet();
                return McpSchema.CallToolResult.builder()
                    .addContent(McpSchema.TextContent.builder("queued-should-never-run").build())
                    .isError(false)
                    .build();
            }));
        awaitQueueSize(disposableGuard, 1);

        // 3. Trigger destroy() and measure bounded completion time (must be << 10s business deadline)
        long shutdownStartNs = System.nanoTime();
        disposableGuard.destroy();

        McpSchema.CallToolOutcome queuedOutcome = queuedCall.get(2, TimeUnit.SECONDS);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - shutdownStartNs);
        assertThat(elapsedMs).isLessThan(1_500L);
        assertThat(queuedOutcome).isInstanceOf(McpSchema.CallToolResult.class);
        McpSchema.CallToolResult queuedResult = (McpSchema.CallToolResult) queuedOutcome;
        assertThat(queuedResult.isError()).isTrue();
        assertThat(((McpSchema.TextContent) queuedResult.content().get(0)).text())
            .isEqualTo(McpSyncStreamingGuard.STREAM_SHUTTING_DOWN_ERROR);

        // 4. Queued task never ran; running worker was interrupted; pool terminated cleanly
        assertThat(queuedTaskExecutions.get()).isZero();
        assertThat(workerInterrupted.await(2, TimeUnit.SECONDS)).isTrue();
        runningCall.get(2, TimeUnit.SECONDS);
        assertThat(disposableGuard.isShutdown()).isTrue();
        assertThat(disposableGuard.isTerminated()).isTrue();
        assertThat(disposableGuard.getQueueSize()).isZero();

        // 5. Post-shutdown submissions also return explicit STREAM_SHUTTING_DOWN_ERROR
        McpSchema.CallToolOutcome afterShutdown = disposableGuard.runBounded(Duration.ofSeconds(1), () -> {
            queuedTaskExecutions.incrementAndGet();
            return McpSchema.CallToolResult.builder()
                .addContent(McpSchema.TextContent.builder("post-shutdown-should-not-run").build())
                .isError(false)
                .build();
        });
        McpSchema.CallToolResult afterResult = (McpSchema.CallToolResult) afterShutdown;
        assertThat(afterResult.isError()).isTrue();
        assertThat(((McpSchema.TextContent) afterResult.content().get(0)).text())
            .isEqualTo(McpSyncStreamingGuard.STREAM_SHUTTING_DOWN_ERROR);
        assertThat(queuedTaskExecutions.get()).isZero();
    }
}
