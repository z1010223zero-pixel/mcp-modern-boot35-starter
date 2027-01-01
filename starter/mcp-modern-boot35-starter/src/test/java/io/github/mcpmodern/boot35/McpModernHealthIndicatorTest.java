package io.github.mcpmodern.boot35;

import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;
import org.springframework.context.Lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class McpModernHealthIndicatorTest {
    private final Lifecycle transport = mock(Lifecycle.class);
    private final McpModernServerProperties properties = new McpModernServerProperties();

    private McpModernHealthIndicator indicator(McpSyncStreamingGuard guard) {
        var codec = new McpModernServerAutoConfiguration().mcpModernRequestStateCodec(properties);
        return new McpModernHealthIndicator(transport, 0, codec, properties.getState(), guard);
    }

    @Test
    void ephemeralModeWithoutGuardTracksTransportLifecycle() {
        properties.getState().setAllowEphemeralKey(true);
        var indicator = indicator(null);
        assertThat(indicator.health().getStatus()).isEqualTo(Status.OUT_OF_SERVICE);
        when(transport.isRunning()).thenReturn(true);
        var health = indicator.health();
        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).containsEntry("hmacMode", "EPHEMERAL_DEV")
            .containsEntry("toolCount", 0).doesNotContainKey("streamingGuard");
        when(transport.isRunning()).thenReturn(false);
        assertThat(indicator.health().getStatus()).isEqualTo(Status.OUT_OF_SERVICE);
    }

    @Test
    void explicitPrimaryTakesPrecedenceAndGuardShutdownChangesStatus() {
        properties.getState().setAllowEphemeralKey(true);
        properties.getState().setHmacSecret("explicit-test-primary-value-123456789");
        when(transport.isRunning()).thenReturn(true);
        var guard = mock(McpSyncStreamingGuard.class);
        var indicator = indicator(guard);
        assertThat(indicator.health().getDetails()).containsEntry("hmacMode", "SINGLE_KEY");
        when(guard.isShutdown()).thenReturn(true);
        assertThat(indicator.health().getStatus()).isEqualTo(Status.OUT_OF_SERVICE);
    }
}
