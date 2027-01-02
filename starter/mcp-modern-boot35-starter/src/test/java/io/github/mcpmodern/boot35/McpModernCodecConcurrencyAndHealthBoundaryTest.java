package io.github.mcpmodern.boot35;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.RequestStateCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntConsumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class McpModernCodecConcurrencyAndHealthBoundaryTest {
    private static final String OLD = "a".repeat(32);
    private static final String NEW = "b".repeat(32);
    private static final Duration TTL = Duration.ofMinutes(5);
    private static final Instant ISSUED = Instant.parse("2026-07-28T00:00:00Z");

    private static RequestStateCodec codec(Instant now, String primary, String... verification) {
        var properties = new McpModernServerProperties();
        properties.getState().setHmacSecret(primary);
        properties.getState().setVerificationHmacSecrets(Arrays.asList(verification));
        properties.getState().setTtl(TTL);
        return McpModernServerAutoConfiguration.requestStateCodec(properties, Clock.fixed(now, ZoneOffset.UTC));
    }

    private static McpRequestContext context() {
        var context = mock(McpRequestContext.class);
        when(context.transportContext()).thenReturn(McpTransportContext.EMPTY);
        when(context.method()).thenReturn("tools/call");
        when(context.primitiveName()).thenReturn("lookup");
        return context;
    }

    private static void concurrently(int count, IntConsumer action) throws Exception {
        var start = new CyclicBarrier(count);
        var workers = Executors.newFixedThreadPool(count);
        try {
            var results = new ArrayList<Future<Void>>();
            for (int i = 0; i < count; i++) {
                int index = i;
                results.add(workers.submit(() -> {
                    start.await(10, SECONDS);
                    action.accept(index);
                    return null;
                }));
            }
            for (var result : results) {
                result.get(30, SECONDS);
            }
        } finally {
            workers.shutdownNow();
            assertThat(workers.awaitTermination(5, SECONDS)).isTrue();
        }
    }

    @Test
    void sharedReplicasSignOnlyWithTheirPrimaryDuringMixedRollout() throws Exception {
        var staged = codec(ISSUED, OLD, NEW);
        var switched = codec(ISSUED, NEW, OLD);
        var retired = codec(ISSUED, NEW);
        concurrently(24, worker -> {
            var ctx = context();
            for (int i = 0; i < 64; i++) {
                String state = worker + "/" + i;
                String oldToken = staged.seal(ctx, state);
                String newToken = switched.seal(ctx, state);
                assertThat(switched.open(ctx, oldToken)).isEqualTo(state);
                assertThat(staged.open(ctx, newToken)).isEqualTo(state);
                assertThat(retired.open(ctx, oldToken)).isNull();
                assertThat(retired.open(ctx, newToken)).isEqualTo(state);
            }
        });
    }

    @Test
    void bothKeysRespectInclusiveIssueAndExpiryMilliseconds() {
        var ctx = context();
        for (var signer : new RequestStateCodec[] {codec(ISSUED, NEW), codec(ISSUED, OLD)}) {
            String token = signer.seal(ctx, "state");
            assertThat(codec(ISSUED.minusMillis(1), NEW, OLD).open(ctx, token)).isNull();
            assertThat(codec(ISSUED, NEW, OLD).open(ctx, token)).isEqualTo("state");
            assertThat(codec(ISSUED.plus(TTL), NEW, OLD).open(ctx, token)).isEqualTo("state");
            assertThat(codec(ISSUED.plus(TTL).plusMillis(1), NEW, OLD).open(ctx, token)).isNull();
        }
    }

    @Test
    void emptyUnicodeAndLargeStatesSurviveRotationWithoutTruncation() {
        var ctx = context();
        var staged = codec(ISSUED, OLD, NEW);
        var switched = codec(ISSUED, NEW, OLD);
        for (String state : new String[] {"", "订单/🚀/e\u0301", "界".repeat(400_000)}) {
            assertThat(switched.open(ctx, staged.seal(ctx, state))).isEqualTo(state);
            assertThat(staged.open(ctx, switched.seal(ctx, state))).isEqualTo(state);
        }
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t", "\u2003"})
    void missingKeyMaterialAndMalformedInputsFailClosed(String missing) {
        // SDK tokens have no key ID. Rotation uses ordered verification keys.
        assertThatIllegalStateException().isThrownBy(() -> codec(ISSUED, missing, OLD))
            .withMessageContaining("state.hmac-secret");
        assertThatIllegalStateException().isThrownBy(() -> codec(ISSUED, NEW, OLD, missing))
            .withMessageContaining("verification-hmac-secrets[1]");
        assertThat(codec(ISSUED, NEW, OLD).open(context(), missing)).isNull();
    }

    @Test
    void rejectsChangedSignatureBytesAndNonCanonicalSignatureEncoding() {
        var ctx = context();
        var verifier = codec(ISSUED, NEW, OLD);
        for (var signer : new RequestStateCodec[] {codec(ISSUED, NEW), codec(ISSUED, OLD)}) {
            String token = signer.seal(ctx, "state");
            int split = token.indexOf('.') + 1;
            byte[] signature = Base64.getUrlDecoder().decode(token.substring(split));
            signature[0] ^= 1;
            String changed = Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
            assertThat(verifier.open(ctx, token.substring(0, split) + changed)).isNull();
            assertThat(verifier.open(ctx, token + "=")).isNull();
            // SHA-256's final Base64URL character has two unused low bits.
            String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
            int last = token.length() - 1;
            char alternate = alphabet.charAt(alphabet.indexOf(token.charAt(last)) ^ 1);
            assertThat(verifier.open(ctx, token.substring(0, last) + alternate)).isNull();
            assertThat(verifier.open(ctx, token)).isEqualTo("state");
        }
    }

    @Test
    void concurrentHealthReadsTrackSaturationRecoveryAndShutdown() {
        new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(McpModernServerAutoConfiguration.class,
                McpModernHealthAutoConfiguration.class))
            .withPropertyValues("mcp.modern.server.state.allow-ephemeral-key=true",
                "mcp.modern.server.streaming.max-concurrency=1",
                "mcp.modern.server.streaming.max-queue-capacity=1")
            .run(ctx -> {
                assertThat(ctx).hasSingleBean(McpModernHealthIndicator.class);
                var indicator = ctx.getBean(McpModernHealthIndicator.class);
                var guard = ctx.getBean(McpSyncStreamingGuard.class);
                var ok = McpSchema.CallToolResult.builder().isError(false).build();
                var entered = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                var callers = Executors.newFixedThreadPool(2);
                try {
                    var running = callers.submit(() -> guard.runBounded(Duration.ofSeconds(30), () -> {
                        entered.countDown();
                        release.await();
                        return ok;
                    }));
                    assertThat(entered.await(5, SECONDS)).isTrue();
                    var queued = callers.submit(() -> guard.runBounded(Duration.ofSeconds(30), () -> ok));
                    await().atMost(5, SECONDS).until(() -> guard.getQueueSize() == 1);
                    concurrently(12, ignored -> {
                        var rejected = (McpSchema.CallToolResult) guard.runBounded(null, () -> ok);
                        assertThat(((McpSchema.TextContent) rejected.content().get(0)).text())
                            .isEqualTo(McpSyncStreamingGuard.STREAM_OVERLOADED_ERROR);
                        checkHealth(indicator, Status.UP, 1, 1);
                    });
                    release.countDown();
                    assertThat(running.get(5, SECONDS)).isSameAs(ok);
                    assertThat(queued.get(5, SECONDS)).isSameAs(ok);
                    await().atMost(5, SECONDS).until(() -> guard.getActiveCount() == 0);
                    concurrently(12, ignored -> checkHealth(indicator, Status.UP, 0, 0));
                    concurrently(12, worker -> {
                        if (worker == 0) {
                            guard.destroy();
                        }
                        if (guard.isShutdown()) {
                            checkHealth(indicator, Status.OUT_OF_SERVICE, 0, 0);
                        } else {
                            assertThat(indicator.health().getStatus()).isIn(Status.UP, Status.OUT_OF_SERVICE);
                        }
                    });
                    assertThat(guard.isTerminated()).isTrue();
                    concurrently(12, ignored -> checkHealth(indicator, Status.OUT_OF_SERVICE, 0, 0));
                } finally {
                    release.countDown();
                    callers.shutdownNow();
                    assertThat(callers.awaitTermination(5, SECONDS)).isTrue();
                }
            });
    }

    private static void checkHealth(McpModernHealthIndicator indicator, Status status, int active, int queued) {
        var health = indicator.health();
        assertThat(health.getStatus()).isEqualTo(status);
        assertThat(health.getDetails()).containsEntry("streamingGuard",
            java.util.Map.of("maxConcurrency", 1, "active", active, "queued", queued));
    }
}
