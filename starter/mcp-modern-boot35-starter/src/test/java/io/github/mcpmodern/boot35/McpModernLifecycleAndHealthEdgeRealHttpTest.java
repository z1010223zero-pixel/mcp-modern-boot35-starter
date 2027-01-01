package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.RequestStateCodec;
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
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class McpModernLifecycleAndHealthEdgeRealHttpTest {
    private static final String PRIMARY = "primary-test-only-0123456789abcdef";
    private static final String OLD = "previous-test-only-0123456789abcdef";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Configuration
    @EnableAutoConfiguration
    static class App {
        @Bean
        SecurityFilterChain security(HttpSecurity http) throws Exception {
            return http.csrf(csrf -> csrf.ignoringRequestMatchers("/mcp"))
                .authorizeHttpRequests(auth -> auth.dispatcherTypeMatchers(jakarta.servlet.DispatcherType.ERROR).permitAll()
                    .requestMatchers("/mcp", "/actuator/health").permitAll()
                    .anyRequest().denyAll()).build();
        }
    }

    private static ServletWebServerApplicationContext start(String mode, Class<?>... extra) {
        var args = new ArrayList<>(List.of("--server.port=0", "--server.address=127.0.0.1",
            "--management.endpoint.health.show-details=always", "--mcp.modern.server.streaming.max-concurrency=2"));
        if (mode.equals("EPHEMERAL_DEV")) {
            args.add("--mcp.modern.server.state.allow-ephemeral-key=true");
        } else {
            args.add("--mcp.modern.server.state.hmac-secret=" + PRIMARY);
            if (mode.equals("ROTATING")) {
                args.add("--mcp.modern.server.state.verification-hmac-secrets[0]=" + OLD);
            }
        }
        return (ServletWebServerApplicationContext) new SpringApplicationBuilder(App.class)
            .sources(extra).run(args.toArray(String[]::new));
    }

    private static URI uri(ServletWebServerApplicationContext app, String path) {
        return URI.create("http://127.0.0.1:" + app.getWebServer().getPort() + path);
    }

    private static void health(ServletWebServerApplicationContext app, String mode, int count,
            String status, String... sensitive) throws Exception {
        var response = HTTP.send(HttpRequest.newBuilder(uri(app, "/actuator/health"))
            .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(status.equals("UP") ? 200 : 503);
        for (String key : List.of(PRIMARY, OLD)) {
            byte[] bytes = key.getBytes(StandardCharsets.UTF_8);
            assertThat(response.body()).doesNotContain(key, HexFormat.of().formatHex(bytes),
                Base64.getEncoder().withoutPadding().encodeToString(bytes), "hmac-secret", "hmacSecret");
        }
        for (String value : sensitive) {
            assertThat(response.body()).doesNotContain(value);
        }
        var root = JSON.readTree(response.body());
        assertThat(root.required("status").textValue()).isEqualTo(status);
        assertThat(root.requiredAt("/components/mcpModern")).isEqualTo(JSON.readTree("""
            {"status":"%s","details":{"protocol":"2026-07-28","toolCount":%d,"hmacMode":"%s",
              "streamingGuard":{"maxConcurrency":2,"active":0,"queued":0}}}
            """.formatted(status, count, mode)));
    }

    private static HttpResponse<String> list(ServletWebServerApplicationContext app) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(uri(app, "/mcp")).timeout(Duration.ofSeconds(5))
            .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", "2026-07-28").header("Mcp-Method", "tools/list")
            .POST(HttpRequest.BodyPublishers.ofString("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"_meta":{
                  "io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}
                """)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ROTATING", "EPHEMERAL_DEV"})
    void emptyRegistryAndTerminalTransportStop(String mode) throws Exception {
        try (var app = start(mode)) {
            var lifecycle = app.getBean("mcpModernTransportLifecycle", SmartLifecycle.class);
            assertThat(lifecycle.isRunning()).isTrue();
            lifecycle.start();
            var response = list(app);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(response.body()).requiredAt("/result/tools")).isEqualTo(JSON.createArrayNode());
            health(app, mode, 0, "UP");

            var callbacks = new AtomicInteger();
            lifecycle.stop(callbacks::incrementAndGet);
            lifecycle.stop();
            lifecycle.stop(callbacks::incrementAndGet);
            assertThat(callbacks.get()).isEqualTo(2);
            assertThat(lifecycle.isRunning()).isFalse();
            health(app, mode, 0, "OUT_OF_SERVICE");

            // The SDK servlet has no reopen operation. Restart attempts must not advertise readiness.
            lifecycle.start();
            lifecycle.start();
            assertThat(list(app).statusCode()).isEqualTo(503);
            assertThat(lifecycle.isRunning()).isFalse();
            health(app, mode, 0, "OUT_OF_SERVICE");
        }
    }

    @Test
    void expiredRequestStateDoesNotDegradeHealthButGuardShutdownDoes() throws Exception {
        try (var app = start("SINGLE_KEY")) {
            var request = mock(McpRequestContext.class);
            when(request.transportContext()).thenReturn(McpTransportContext.EMPTY);
            when(request.method()).thenReturn("tools/call");
            when(request.primitiveName()).thenReturn("lookup");
            var past = McpModernServerAutoConfiguration.requestStateCodec(app.getBean(McpModernServerProperties.class),
                Clock.offset(Clock.systemUTC(), Duration.ofHours(-1)));
            String token = past.seal(request, "private-state");
            assertThat(past.open(request, token)).isEqualTo("private-state");
            assertThat(app.getBean(RequestStateCodec.class).open(request, token)).isNull();
            health(app, "SINGLE_KEY", 0, "UP", token, "private-state");
            app.getBean(McpSyncStreamingGuard.class).destroy();
            assertThat(app.getBean("mcpModernTransportLifecycle", SmartLifecycle.class).isRunning()).isTrue();
            health(app, "SINGLE_KEY", 0, "OUT_OF_SERVICE", token, "private-state");
        }
    }

    @Configuration
    static class Tools {
        @Bean
        McpToolErrorMapper mapper() {
            return ex -> ex instanceof IllegalArgumentException ? "SAFE_ERROR" : "UNEXPECTED";
        }

        @Bean
        McpSyncTool fail(McpJsonMapper mapper, McpSyncStreamingGuard guard) {
            return McpSyncTool.of(McpSchema.Tool.builder("fail", mapper, "{\"type\":\"object\"}").build(),
                (ctx, req) -> guard.execute(ctx.transportContext(), () -> {
                    throw new IllegalArgumentException("private-exception");
                }));
        }

        final List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Bean
        @Order(2)
        McpModernToolCustomizer outer() {
            return trace("outer");
        }

        @Bean
        @Order(1)
        McpModernToolCustomizer inner() {
            return trace("inner");
        }

        private McpModernToolCustomizer trace(String name) {
            return tool -> McpSyncTool.of(tool.definition(), (ctx, req) -> {
                calls.add(name);
                return tool.handler().call(ctx, req);
            });
        }
    }

    @Test
    void orderedCustomizersWrapGuardedToolWithHostErrorMapper() throws Exception {
        try (var app = start("ROTATING", Tools.class)) {
            var mapper = app.getBean(McpJsonMapper.class);
            var transport = HttpClientMcpTransport.builder(uri(app, "/mcp").toString()).jsonMapper(mapper).build();
            McpSyncClient client = McpClient.sync(transport).jsonMapper(mapper)
                .clientInfo(McpSchema.Implementation.builder("edge", "1").build())
                .callTimeout(Duration.ofSeconds(10)).build();
            var result = client.tool("fail").arguments(Map.of()).call();
            assertThat(result.isError()).isTrue();
            assertThat(result.content()).containsExactly(McpSchema.TextContent.builder("SAFE_ERROR").build());
            assertThat(result.toString()).doesNotContain("private-exception");
            assertThat(app.getBean(Tools.class).calls).containsExactly("outer", "inner");
            health(app, "ROTATING", 1, "UP", "private-exception");
        }
    }
}
