package io.github.mcpmodern.boot35;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Configuration properties for the MCP 2026-07-28 ("Modern") Spring Boot 3.5 starter.
 * Isolated under {@code mcp.modern.server.*} so it never collides with {@code spring.ai.*}.
 */
@ConfigurationProperties(prefix = "mcp.modern.server")
public class McpModernServerProperties {

    private boolean enabled = true;
    private String endpoint = "/mcp";
    private String serverName = "mcp-modern-boot35-server";
    private String serverVersion = "0.1.0";
    private List<String> allowedOrigins = new ArrayList<>();
    private List<String> allowedHosts = new ArrayList<>(List.of("localhost:*", "127.0.0.1:*"));
    private State state = new State();
    private SpringAi springAi = new SpringAi();
    private Streaming streaming = new Streaming();
    private Observation observation = new Observation();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getEndpoint() {
        return endpoint;
    }

    public void setEndpoint(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) {
            throw new IllegalArgumentException("mcp.modern.server.endpoint must not be blank");
        }
        String path = endpoint.strip().replaceAll("/+", "/");
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        this.endpoint = path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    public String getServerName() {
        return serverName;
    }

    public void setServerName(String serverName) {
        this.serverName = serverName;
    }

    public String getServerVersion() {
        return serverVersion;
    }

    public void setServerVersion(String serverVersion) {
        this.serverVersion = serverVersion;
    }

    public List<String> getAllowedOrigins() {
        return allowedOrigins;
    }

    public void setAllowedOrigins(List<String> allowedOrigins) {
        this.allowedOrigins = allowedOrigins != null ? new ArrayList<>(allowedOrigins) : new ArrayList<>();
    }

    public List<String> getAllowedHosts() {
        return allowedHosts;
    }

    public void setAllowedHosts(List<String> allowedHosts) {
        this.allowedHosts = allowedHosts != null ? new ArrayList<>(allowedHosts) : new ArrayList<>();
    }

    public State getState() {
        return state;
    }

    public void setState(State state) {
        this.state = state != null ? state : new State();
    }

    public SpringAi getSpringAi() {
        return springAi;
    }

    public void setSpringAi(SpringAi springAi) {
        this.springAi = springAi != null ? springAi : new SpringAi();
    }

    public Streaming getStreaming() {
        return streaming;
    }

    public void setStreaming(Streaming streaming) {
        this.streaming = streaming != null ? streaming : new Streaming();
    }

    public Observation getObservation() {
        return observation;
    }

    public void setObservation(Observation observation) {
        this.observation = observation != null ? observation : new Observation();
    }

    public static class State {
        /**
         * Shared HMAC secret (at least 32 UTF-8 bytes) for stateless multi-instance requestState signing.
         * Required unless {@link #allowEphemeralKey} is explicitly set to {@code true} for local dev.
         */
        private String hmacSecret;

        /**
         * Optional ordered list of additional HMAC secrets (each at least 32 UTF-8 bytes) accepted for
         * verifying {@code requestState} tokens alongside {@link #hmacSecret}.
         *
         * <p>Use for 3-phase zero-downtime key rotation: (1) pre-stage {@code NEW} here while still sealing
         * with {@code OLD}; (2) switch {@code hmac-secret=NEW} and keep {@code OLD} here during mixed rollout;
         * (3) remove {@code OLD} after {@link #ttl} elapses post-rollout.</p>
         */
        private List<String> verificationHmacSecrets = new ArrayList<>();

        /**
         * Dev-only opt-in to generate an ephemeral random HMAC key at startup when {@code hmacSecret} is blank.
         * Defaults to {@code false} (fail fast in production/non-dev environments).
         */
        private boolean allowEphemeralKey = false;

        /**
         * Validity window for signed requestState tokens.
         */
        private Duration ttl = Duration.ofMinutes(5);

        public String getHmacSecret() {
            return hmacSecret;
        }

        public void setHmacSecret(String hmacSecret) {
            this.hmacSecret = hmacSecret;
        }

        public List<String> getVerificationHmacSecrets() {
            return verificationHmacSecrets;
        }

        public void setVerificationHmacSecrets(List<String> verificationHmacSecrets) {
            this.verificationHmacSecrets = verificationHmacSecrets != null
                ? new ArrayList<>(verificationHmacSecrets)
                : new ArrayList<>();
        }

        public boolean isAllowEphemeralKey() {
            return allowEphemeralKey;
        }

        public void setAllowEphemeralKey(boolean allowEphemeralKey) {
            this.allowEphemeralKey = allowEphemeralKey;
        }

        public Duration getTtl() {
            return ttl;
        }

        public void setTtl(Duration ttl) {
            this.ttl = ttl != null ? ttl : Duration.ofMinutes(5);
        }
    }

    public static class SpringAi {
        /**
         * Explicit opt-in flag to bridge Spring AI 1.1.x {@code ToolCallbackProvider} beans into MCP 2026-07-28.
         * Defaults to {@code false} to enforce explicit tool exposure.
         */
        private boolean bridgeEnabled = false;

        public boolean isBridgeEnabled() {
            return bridgeEnabled;
        }

        public void setBridgeEnabled(boolean bridgeEnabled) {
            this.bridgeEnabled = bridgeEnabled;
        }
    }

    public static class Streaming {
        /**
         * Default upper-bound timeout for {@link McpSyncStreamingGuard} opt-in bounded streaming execution.
         */
        private Duration defaultTimeout = Duration.ofSeconds(30);

        /**
         * Maximum concurrent worker threads in {@link McpSyncStreamingGuard}'s bounded pool (must be >= 1).
         */
        private int maxConcurrency = 16;

        /**
         * Bounded waiting queue capacity in {@link McpSyncStreamingGuard} (0 = immediate fail-fast overload rejection).
         */
        private int maxQueueCapacity = 0;

        /**
         * Maximum time to wait for worker termination during {@link McpSyncStreamingGuard#destroy()}.
         */
        private Duration shutdownGracePeriod = Duration.ofSeconds(5);

        public Duration getDefaultTimeout() {
            return defaultTimeout;
        }

        public void setDefaultTimeout(Duration defaultTimeout) {
            this.defaultTimeout = defaultTimeout != null ? defaultTimeout : Duration.ofSeconds(30);
        }

        public int getMaxConcurrency() {
            return maxConcurrency;
        }

        public void setMaxConcurrency(int maxConcurrency) {
            this.maxConcurrency = maxConcurrency;
        }

        public int getMaxQueueCapacity() {
            return maxQueueCapacity;
        }

        public void setMaxQueueCapacity(int maxQueueCapacity) {
            this.maxQueueCapacity = maxQueueCapacity;
        }

        public Duration getShutdownGracePeriod() {
            return shutdownGracePeriod;
        }

        public void setShutdownGracePeriod(Duration shutdownGracePeriod) {
            this.shutdownGracePeriod = shutdownGracePeriod != null ? shutdownGracePeriod : Duration.ofSeconds(5);
        }
    }

    public static class Observation {
        /**
         * Enables optional Micrometer {@code Observation} instrumentation when an {@code ObservationRegistry}
         * bean is present in the application context. Set to {@code false} to disable MCP observations even
         * when Micrometer is configured.
         */
        private boolean enabled = true;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }
}
