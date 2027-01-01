package io.github.mcpmodern.boot35;

import io.modelcontextprotocol.modern.server.HmacRequestStateCodec;
import io.modelcontextprotocol.modern.server.RequestStateCodec;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.context.Lifecycle;

import java.util.Map;

/** Reports transport readiness and bounded, non-secret MCP diagnostics. */
public final class McpModernHealthIndicator implements HealthIndicator {
    private final Lifecycle lifecycle;
    private final Integer toolCount;
    private final String hmacMode;
    private final McpSyncStreamingGuard guard;

    McpModernHealthIndicator(Lifecycle lifecycle, Integer toolCount, RequestStateCodec codec,
            McpModernServerProperties.State state, McpSyncStreamingGuard guard) {
        this.lifecycle = lifecycle;
        this.toolCount = toolCount;
        this.guard = guard;
        if (codec instanceof RotatingRequestStateCodec) {
            this.hmacMode = "ROTATING";
        } else if (codec instanceof HmacRequestStateCodec) {
            String primary = state.getHmacSecret();
            this.hmacMode = state.isAllowEphemeralKey() && (primary == null || primary.isBlank())
                ? "EPHEMERAL_DEV" : "SINGLE_KEY";
        } else {
            this.hmacMode = null;
        }
    }

    @Override
    public Health health() {
        Health.Builder health = lifecycle.isRunning() && (guard == null || !guard.isShutdown())
            ? Health.up() : Health.outOfService();
        health.withDetail("protocol", "2026-07-28");
        if (toolCount != null) {
            health.withDetail("toolCount", toolCount);
        }
        if (hmacMode != null) {
            health.withDetail("hmacMode", hmacMode);
        }
        if (guard != null) {
            health.withDetail("streamingGuard", Map.of(
                "maxConcurrency", guard.getMaxConcurrency(),
                "active", guard.getActiveCount(),
                "queued", guard.getQueueSize()));
        }
        return health.build();
    }
}
