package io.github.mcpmodern.boot35;

import io.modelcontextprotocol.modern.server.HmacRequestStateCodec;
import io.modelcontextprotocol.modern.server.RequestStateCodec;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.actuate.health.Status;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.Lifecycle;

import java.util.Map;

/** Reports transport readiness and bounded, non-secret MCP diagnostics. */
public final class McpModernHealthIndicator implements HealthIndicator, ApplicationContextAware {
    private ConfigurableApplicationContext context;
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
        } else if (codec instanceof HmacRequestStateCodec
                || codec instanceof McpModernServerAutoConfiguration.TimeBoundHmacCodec) {
            String primary = state.getHmacSecret();
            this.hmacMode = state.isAllowEphemeralKey() && (primary == null || primary.isBlank())
                ? "EPHEMERAL_DEV" : "SINGLE_KEY";
        } else {
            this.hmacMode = null;
        }
    }

    @Override
    public void setApplicationContext(ApplicationContext applicationContext) {
        if (applicationContext instanceof ConfigurableApplicationContext configurable) {
            this.context = configurable;
        }
    }

    @Override
    public Health health() {
        Health.Builder health = Health.up();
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
        // Tomcat drains accepted requests before the transport and guard stop.
        if (!lifecycle.isRunning() || (guard != null && guard.isShutdown())
                || (context != null && context.isClosed())) {
            health.status(Status.OUT_OF_SERVICE);
        }
        return health.build();
    }
}
