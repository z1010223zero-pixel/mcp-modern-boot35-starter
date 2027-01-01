package io.github.mcpmodern.boot35;

import io.modelcontextprotocol.modern.server.feature.McpSyncToolRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.SmartLifecycle;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class McpModernHealthMatrixTest {
    private static final String PRIMARY = "test-matrix-primary-0123456789-0123456789";
    private static final String PREVIOUS = "test-matrix-previous-0123456789-0123456789";
    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(McpModernServerAutoConfiguration.class,
            McpModernHealthAutoConfiguration.class))
        .withPropertyValues("mcp.modern.server.state.allow-ephemeral-key=true",
            "mcp.modern.server.streaming.max-concurrency=2");

    @ParameterizedTest
    @CsvSource({"EPHEMERAL_DEV,0", "SINGLE_KEY,1", "ROTATING,2"})
    void reportsOnlySafeDiagnostics(String mode, int keyCount) {
        var configured = runner;
        if (keyCount >= 1) {
            configured = configured.withPropertyValues("mcp.modern.server.state.hmac-secret=" + PRIMARY);
        }
        if (keyCount == 2) {
            configured = configured.withPropertyValues(
                "mcp.modern.server.state.verification-hmac-secrets[0]=" + PREVIOUS);
        }
        configured.run(ctx -> {
            var health = ctx.getBean(McpModernHealthIndicator.class).health();
            assertThat(health.getStatus()).isEqualTo(Status.UP);
            assertThat(health.getDetails()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "protocol", "2026-07-28", "toolCount", 0, "hmacMode", mode,
                "streamingGuard", Map.of("maxConcurrency", 2, "active", 0, "queued", 0)));
        });
    }

    @Test
    void customRepositoryOmitsUnknownCount() {
        var custom = mock(McpSyncToolRepository.class);
        runner.withBean(McpSyncToolRepository.class, () -> custom).run(ctx -> {
            assertThat(ctx.getBean(McpSyncToolRepository.class)).isSameAs(custom);
            assertThat(ctx).doesNotHaveBean("mcpModernSyncToolRepository");
            var health = ctx.getBean(McpModernHealthIndicator.class).health();
            assertThat(health.getStatus()).isEqualTo(Status.UP);
            assertThat(health.getDetails()).doesNotContainKey("toolCount")
                .containsEntry("protocol", "2026-07-28").containsEntry("hmacMode", "EPHEMERAL_DEV");
        });
    }

    @Test
    void optOutLeavesTransportRunning() {
        runner.withPropertyValues("management.health.mcpModern.enabled=false").run(ctx -> {
            assertThat(ctx).doesNotHaveBean(McpModernHealthIndicator.class);
            assertThat(ctx.getBean("mcpModernTransportLifecycle", SmartLifecycle.class).isRunning()).isTrue();
        });
    }

    @Test
    void transportShutdownTakesIndicatorOutOfService() {
        runner.run(ctx -> {
            var indicator = ctx.getBean(McpModernHealthIndicator.class);
            assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
            ctx.getBean("mcpModernTransportLifecycle", SmartLifecycle.class).stop();
            assertThat(ctx.getBean(McpSyncStreamingGuard.class).isShutdown()).isFalse();
            assertThat(indicator.health().getStatus()).isEqualTo(Status.OUT_OF_SERVICE);
        });
    }

    @Test
    void guardShutdownTakesIndicatorOutOfService() {
        runner.run(ctx -> {
            var indicator = ctx.getBean(McpModernHealthIndicator.class);
            assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
            ctx.getBean(McpSyncStreamingGuard.class).destroy();
            assertThat(ctx.getBean("mcpModernTransportLifecycle", SmartLifecycle.class).isRunning()).isTrue();
            assertThat(indicator.health().getStatus()).isEqualTo(Status.OUT_OF_SERVICE);
        });
    }
}
