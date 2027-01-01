package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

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
