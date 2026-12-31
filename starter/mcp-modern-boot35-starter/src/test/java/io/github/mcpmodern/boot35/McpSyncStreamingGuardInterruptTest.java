package io.github.mcpmodern.boot35;

import io.modelcontextprotocol.modern.McpSchema;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class McpSyncStreamingGuardInterruptTest {

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void interruptionReclaimsCapacityAndNeverRunsRejectedOrCancelledWork(int queueCapacity) throws Exception {
        var guard = new McpSyncStreamingGuard(Duration.ofSeconds(30), 1, queueCapacity,
            Duration.ofSeconds(5), new DefaultMcpToolErrorMapper());
        var started = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var unexpectedRuns = new AtomicInteger();
        var caller = new FutureTask<>(() -> {
            var outcome = guard.runBounded(null, () -> {
                started.countDown();
                try {
                    release.await();
                } catch (InterruptedException ex) {
                    interrupted.countDown();
                    throw ex;
                }
                return null;
            });
            assertError(outcome, "STREAM_INTERRUPTED");
            return Thread.currentThread().isInterrupted();
        });
        var thread = new Thread(caller, "guard-test-caller");
        try {
            thread.start();
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 10; i++) {
                // With a queue, interrupt before Future.get so cancellation always precedes worker pickup.
                if (queueCapacity > 0) {
                    Thread.currentThread().interrupt();
                }
                McpSchema.CallToolOutcome result;
                boolean restored;
                try {
                    result = guard.runBounded(null, () -> {
                        unexpectedRuns.incrementAndGet();
                        return null;
                    });
                } finally {
                    restored = Thread.interrupted();
                }
                assertThat(restored).isEqualTo(queueCapacity > 0);
                assertError(result, queueCapacity == 0
                    ? "STREAM_OVERLOADED: streaming worker pool capacity exceeded" : "STREAM_INTERRUPTED");
                assertThat(guard.getQueueSize()).isZero();
            }
            thread.interrupt();
            assertThat(caller.get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
            if (queueCapacity > 0) {
                var success = McpSchema.CallToolResult.builder().isError(false).build();
                assertThat(guard.runBounded(null, () -> success)).isSameAs(success);
            }
        } finally {
            release.countDown();
            guard.destroy();
            thread.join(5000);
        }
        assertThat(guard.isTerminated()).isTrue();
        assertThat(guard.getActiveCount()).isZero();
        assertThat(unexpectedRuns.get()).isZero();
    }

    private static void assertError(McpSchema.CallToolOutcome outcome, String expected) {
        assertThat(outcome).isInstanceOf(McpSchema.CallToolResult.class);
        var result = (McpSchema.CallToolResult) outcome;
        assertThat(result.isError()).isTrue();
        assertThat(result.content()).containsExactly(McpSchema.TextContent.builder(expected).build());
    }
}
