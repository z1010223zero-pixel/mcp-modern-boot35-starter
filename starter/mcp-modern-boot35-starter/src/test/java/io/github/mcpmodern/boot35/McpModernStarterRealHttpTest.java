package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real embedded Tomcat HTTP integration test verifying M1 Starter auto-configuration
 * (zero manual McpServer / HttpServletMcpTransport / ServletRegistrationBean wiring).
 */
@SpringBootTest(
    classes = McpModernStarterRealHttpTest.StarterHostApp.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "mcp.modern.server.endpoint=/custom-mcp",
        "mcp.modern.server.server-name=starter-demo-host",
        "mcp.modern.server.server-version=1.2.3",
        "mcp.modern.server.allowed-origins[0]=https://trusted.example",
        "mcp.modern.server.state.hmac-secret=0123456789abcdef0123456789abcdef",
        "mcp.modern.server.streaming.default-timeout=150ms"
    }
)
class McpModernStarterRealHttpTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final String META = "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
        + PROTOCOL_VERSION + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}";
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @LocalServerPort
    private int port;

    @Autowired
    private StreamInterruptProbe interruptProbe;

    @Configuration
    @EnableAutoConfiguration
    static class StarterHostApp {

        @Bean
        StreamInterruptProbe streamInterruptProbe() {
            return new StreamInterruptProbe();
        }

        @Bean
        SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
            return http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                    .requestMatchers("/custom-mcp").authenticated()
                    .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults())
                .build();
        }

        @Bean
        UserDetailsService userDetailsService() {
            return new InMemoryUserDetailsManager(
                User.withUsername("alice").password("{noop}secret").roles("USER").build()
            );
        }

        @Bean
        McpSyncTool whoamiTool(McpJsonMapper jsonMapper) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("whoami", jsonMapper, """
                    {"type":"object","properties":{"echo":{"type":"string"}}}
                    """).description("Echo authenticated principal").build(),
                (ctx, req) -> {
                    String principal = String.valueOf(ctx.transportContext().get("principal"));
                    Object echo = req.arguments() != null ? req.arguments().get("echo") : "";
                    return McpSyncResponse.result(McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("principal=" + principal + ",echo=" + echo).build())
                        .isError(false)
                        .build());
                }
            );
        }

        @Bean
        McpSyncTool slowGuardedTool(
                McpJsonMapper jsonMapper,
                McpSyncStreamingGuard streamingGuard,
                StreamInterruptProbe probe) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("slow_guarded", jsonMapper, """
                    {"type":"object","properties":{}}
                    """).description("Runs under McpSyncStreamingGuard to verify timeout and cancellation").build(),
                (ctx, req) -> streamingGuard.execute(() -> {
                    try {
                        Thread.sleep(5_000L);
                        return McpSchema.CallToolResult.builder()
                            .addContent(McpSchema.TextContent.builder("should-not-finish").build())
                            .isError(false)
                            .build();
                    } catch (InterruptedException e) {
                        probe.markInterrupted();
                        Thread.currentThread().interrupt();
                        return McpSchema.CallToolResult.builder()
                            .addContent(McpSchema.TextContent.builder("interrupted").build())
                            .isError(true)
                            .build();
                    }
                })
            );
        }
    }

    static final class StreamInterruptProbe {
        private final AtomicBoolean interrupted = new AtomicBoolean(false);
        private final CountDownLatch latch = new CountDownLatch(1);

        void markInterrupted() {
            interrupted.set(true);
            latch.countDown();
        }

        boolean awaitInterrupted(long timeoutMs) throws InterruptedException {
            return latch.await(timeoutMs, TimeUnit.MILLISECONDS) && interrupted.get();
        }
    }

    private URI endpoint() {
        return URI.create("http://localhost:" + port + "/custom-mcp");
    }

    private String basicAuth(String user, String pass) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void autoConfiguredEndpointEnforcesSecurityOriginAndServesExplicitToolsOverRealHttp() throws Exception {
        // 1. Unauthenticated -> 401
        HttpResponse<String> unauth = HTTP.send(
            HttpRequest.newBuilder(endpoint())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                .header("Mcp-Method", "server/discover")
                .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\",\"params\":{" + META + "}}"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
        assertThat(unauth.statusCode()).isEqualTo(401);

        // 2. Untrusted Origin -> 403
        HttpResponse<String> badOrigin = HTTP.send(
            HttpRequest.newBuilder(endpoint())
                .header("Authorization", basicAuth("alice", "secret"))
                .header("Origin", "https://evil.example")
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                .header("Mcp-Method", "server/discover")
                .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"server/discover\",\"params\":{" + META + "}}"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
        assertThat(badOrigin.statusCode()).isEqualTo(403);

        // 3. Trusted Origin server/discover -> 200 with configured serverInfo
        HttpResponse<String> discover = HTTP.send(
            HttpRequest.newBuilder(endpoint())
                .header("Authorization", basicAuth("alice", "secret"))
                .header("Origin", "https://trusted.example")
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                .header("Mcp-Method", "server/discover")
                .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"server/discover\",\"params\":{" + META + "}}"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
        assertThat(discover.statusCode()).as("body=%s", discover.body()).isEqualTo(200);
        JsonNode discoverJson = MAPPER.readTree(discover.body());
        assertThat(discoverJson.path("result").path("_meta").path("io.modelcontextprotocol/serverInfo").path("name").asText()).isEqualTo("starter-demo-host");
        assertThat(discoverJson.path("result").path("_meta").path("io.modelcontextprotocol/serverInfo").path("version").asText()).isEqualTo("1.2.3");

        // 4. tools/call whoami -> principal propagated
        HttpResponse<String> call = HTTP.send(
            HttpRequest.newBuilder(endpoint())
                .header("Authorization", basicAuth("alice", "secret"))
                .header("Origin", "https://trusted.example")
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                .header("Mcp-Method", "tools/call")
                .header("Mcp-Name", "whoami")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"whoami\",\"arguments\":{\"echo\":\"hello-m1\"}," + META + "}}"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
        assertThat(call.statusCode()).as("body=%s", call.body()).isEqualTo(200);
        JsonNode callJson = MAPPER.readTree(call.body());
        assertThat(callJson.path("result").path("isError").asBoolean()).isFalse();
        assertThat(callJson.path("result").path("content").get(0).path("text").asText())
            .isEqualTo("principal=alice,echo=hello-m1");
    }

    @Test
    void streamingGuardEnforcesBoundedTimeoutAndCancelsWorkerThread() throws Exception {
        long startNs = System.nanoTime();
        HttpResponse<String> res = HTTP.send(
            HttpRequest.newBuilder(endpoint())
                .header("Authorization", basicAuth("alice", "secret"))
                .header("Origin", "https://trusted.example")
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                .header("Mcp-Method", "tools/call")
                .header("Mcp-Name", "slow_guarded")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"slow_guarded\",\"arguments\":{},"+ META + "}}"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);

        assertThat(res.statusCode()).as("body=%s", res.body()).isEqualTo(200);
        assertThat(res.body()).contains(McpSyncStreamingGuard.STREAM_TIMEOUT_ERROR);
        assertThat(elapsedMs).isLessThan(3_000L);
        assertThat(interruptProbe.awaitInterrupted(2_000L))
            .as("McpSyncStreamingGuard must cancel/interrupt the runaway worker thread on timeout")
            .isTrue();
    }
}
