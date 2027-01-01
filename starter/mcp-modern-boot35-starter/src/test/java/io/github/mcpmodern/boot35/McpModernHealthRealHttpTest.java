package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class McpModernHealthRealHttpTest {
    private static final String PRIMARY = "test-primary-only-0123456789-0123456789";
    private static final String PREVIOUS = "test-previous-only-0123456789-0123456789";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Configuration
    @EnableAutoConfiguration
    static class App {
        @Bean
        McpSyncTool ping(McpJsonMapper mapper) {
            return McpSyncTool.of(McpSchema.Tool.builder("ping", mapper, "{\"type\":\"object\"}").build(),
                (ctx, req) -> McpSyncResponse.result(McpSchema.CallToolResult.builder().build()));
        }
    }

    private ServletWebServerApplicationContext start(String... args) {
        return (ServletWebServerApplicationContext) new SpringApplicationBuilder(App.class)
            .properties("server.port=0", "server.address=127.0.0.1",
                "management.endpoint.health.show-details=always",
                "mcp.modern.server.state.hmac-secret=" + PRIMARY,
                "mcp.modern.server.state.verification-hmac-secrets[0]=" + PREVIOUS,
                "mcp.modern.server.streaming.max-concurrency=3")
            .run(args);
    }

    private JsonNode health(ServletWebServerApplicationContext ctx) throws Exception {
        var uri = URI.create("http://127.0.0.1:" + ctx.getWebServer().getPort() + "/actuator/health");
        var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri).GET().build(),
            HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).doesNotContain(PRIMARY, PREVIOUS, "hmac-secret", "hmacSecret");
        var root = JSON.readTree(response.body());
        assertThat(root.path("status").asText()).isEqualTo("UP");
        return root.required("components");
    }

    static class PausingGuard extends McpSyncStreamingGuard {
        final CountDownLatch readers = new CountDownLatch(2);
        final CountDownLatch resume = new CountDownLatch(1);

        PausingGuard() {
            super(Duration.ofSeconds(5), new DefaultMcpToolErrorMapper());
        }

        @Override
        public int getActiveCount() {
            readers.countDown();
            try {
                if (!resume.await(10, TimeUnit.SECONDS)) {
                    throw new AssertionError("Timed out waiting for shutdown");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError(ex);
            }
            return super.getActiveCount();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void concurrentProbesObserveShutdownDuringCounterRead(boolean stopGuard) throws Exception {
        // Keep Tomcat reachable while stopping just the MCP component under test.
        try (var ctx = (ServletWebServerApplicationContext) new SpringApplicationBuilder(App.class, PausingGuard.class)
                .properties("server.port=0", "server.address=127.0.0.1",
                    "management.endpoint.health.show-details=always",
                    "mcp.modern.server.state.hmac-secret=" + PRIMARY).run()) {
            var guard = ctx.getBean(PausingGuard.class);
            var client = HttpClient.newHttpClient();
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + ctx.getWebServer().getPort()
                + "/actuator/health")).timeout(Duration.ofSeconds(15)).build();
            var first = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            var second = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            try {
                assertThat(guard.readers.await(10, TimeUnit.SECONDS)).isTrue();
                if (stopGuard) {
                    guard.destroy();
                } else {
                    ctx.getBean("mcpModernTransportLifecycle", SmartLifecycle.class).stop();
                }
            } finally {
                guard.resume.countDown();
            }
            for (var probe : List.of(first, second)) {
                var response = probe.get(15, TimeUnit.SECONDS);
                assertThat(response.statusCode()).isEqualTo(503);
                assertThat(response.body()).doesNotContain(PRIMARY);
                var component = JSON.readTree(response.body()).at("/components/mcpModern");
                assertThat(component.path("status").asText()).isEqualTo("OUT_OF_SERVICE");
                assertThat(component.requiredAt("/details/streamingGuard/active")).isEqualTo(JSON.valueToTree(0));
            }
        }
    }

    @Test
    void healthContainsOnlyAllowlistedMcpDetails() throws Exception {
        try (var ctx = start()) {
            assertThat(health(ctx).required("mcpModern")).isEqualTo(JSON.readTree("""
                {"status":"UP","details":{
                    "protocol":"2026-07-28","toolCount":1,"hmacMode":"ROTATING",
                    "streamingGuard":{"maxConcurrency":3,"active":0,"queued":0}
                }}
                """));
        }
    }

    @Test
    void standardOptOutRemovesBeanAndEndpointComponent() throws Exception {
        try (var ctx = start("--management.health.mcpModern.enabled=false")) {
            assertThat(ctx.getBeansOfType(McpModernHealthIndicator.class)).isEmpty();
            assertThat(health(ctx).has("mcpModern")).isFalse();
        }
    }
}
