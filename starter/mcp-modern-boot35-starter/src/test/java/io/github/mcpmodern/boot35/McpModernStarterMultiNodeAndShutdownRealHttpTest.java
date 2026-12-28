package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.InputResponses;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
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

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Starter-level end-to-end integration tests over real embedded Tomcat 10.1.55 + JDK HttpClient:
 * 1. Two independent Starter auto-configured nodes sharing mcp.modern.server.state.hmac-secret
 *    perform cross-node stateless MRTR continuation while rejecting cross-principal hijack and tampering.
 * 2. Real Spring Boot container graceful shutdown (server.shutdown=graceful) completes an active
 *    in-flight SSE stream cleanly after Tomcat stops accepting new requests (503/ConnectException barrier)
 *    and terminates McpSyncStreamingGuard cleanly.
 */
class McpModernStarterMultiNodeAndShutdownRealHttpTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final String SHARED_HMAC_SECRET =
        "starter-multi-node-shared-hmac-secret-0123456789abcdef";

    @Configuration
    @EnableAutoConfiguration
    static class StarterMrtrNodeApp {

        @Bean
        SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
            return http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                    .requestMatchers("/mcp").authenticated()
                    .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults())
                .build();
        }

        @Bean
        UserDetailsService userDetailsService() {
            return new InMemoryUserDetailsManager(
                User.withUsername("alice").password("{noop}secret").roles("USER").build(),
                User.withUsername("bob").password("{noop}secret").roles("USER").build()
            );
        }

        @Bean
        McpSyncTool mrtrConfirmTool(
                McpJsonMapper jsonMapper,
                @Value("${test.node-id}") String nodeId) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("mrtr_confirm", jsonMapper, """
                    {"type":"object","properties":{"orderId":{"type":"string"}},"required":["orderId"]}
                    """).description("Two-round stateless MRTR confirmation tool via Starter").build(),
                (ctx, req) -> {
                    String principal = String.valueOf(
                        ctx.transportContext().get(McpModernSecurityContextSupport.PRINCIPAL_KEY));
                    if (req.requestState() == null) {
                        String orderId = String.valueOf(req.arguments().get("orderId"));
                        McpSchema.ElicitFormRequest elicitReq = McpSchema.ElicitFormRequest.builder(
                            "Confirm order " + orderId,
                            Map.of(
                                "type", "object",
                                "properties", Map.of("approved", Map.of("type", "boolean")),
                                "required", List.of("approved")
                            )
                        ).build();
                        return McpSyncResponse.result(
                            McpSchema.InputRequiredResult.builder()
                                .elicit("confirm", elicitReq)
                                .requestState("order=" + orderId + ";origin=" + nodeId)
                                .build()
                        );
                    }

                    McpSchema.ElicitResult elicit = InputResponses.get(
                        req.inputResponses(), "confirm", McpSchema.ElicitResult.class, jsonMapper);
                    Object approved = elicit != null && elicit.content() != null
                        ? elicit.content().get("approved") : null;
                    String action = elicit != null && elicit.action() != null
                        ? elicit.action().name() : "NONE";
                    return McpSyncResponse.result(
                        McpSchema.CallToolResult.builder()
                            .addContent(McpSchema.TextContent.builder(
                                "resumedBy=" + nodeId
                                    + ",principal=" + principal
                                    + ",state=" + req.requestState()
                                    + ",action=" + action
                                    + ",approved=" + approved
                            ).build())
                            .isError(false)
                            .build()
                    );
                }
            );
        }
    }

    static final class GracefulStreamGate {
        final CountDownLatch step1Sent = new CountDownLatch(1);
        final CountDownLatch allowStep2 = new CountDownLatch(1);
    }

    @Configuration
    @EnableAutoConfiguration(exclude = {
        org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration.class
    })
    static class StarterGracefulShutdownApp {

        @Bean
        GracefulStreamGate gracefulStreamGate() {
            return new GracefulStreamGate();
        }

        @Bean
        McpSyncTool gracefulStreamTool(
                McpJsonMapper jsonMapper,
                McpSyncStreamingGuard guard,
                GracefulStreamGate gate) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("graceful_stream", jsonMapper, "{\"type\":\"object\",\"properties\":{}}")
                    .description("Guarded SSE stream for real container graceful shutdown verification")
                    .build(),
                (ctx, req) -> McpSyncResponse.streaming(notifier -> guard.runBounded(Duration.ofSeconds(10), () -> {
                    notifier.progress(0.5, 1.0, "step-1");
                    gate.step1Sent.countDown();
                    boolean released = gate.allowStep2.await(8, TimeUnit.SECONDS);
                    if (!released) {
                        throw new IllegalStateException("Gate not released in time");
                    }
                    notifier.progress(1.0, 1.0, "step-2");
                    return McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("graceful-complete").build())
                        .isError(false)
                        .build();
                }))
            );
        }
    }

    private static ConfigurableApplicationContext startMrtrNode(String nodeId) {
        return new SpringApplicationBuilder(StarterMrtrNodeApp.class)
            .run(
                "--server.port=0",
                "--test.node-id=" + nodeId,
                "--spring.application.name=" + nodeId,
                "--mcp.modern.server.state.hmac-secret=" + SHARED_HMAC_SECRET,
                "--mcp.modern.server.state.ttl=30s"
            );
    }

    private static HttpResponse<String> postMcp(
            HttpClient http, int port, String userPass, String method, String toolName, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:" + port + "/mcp"))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", PROTOCOL_VERSION)
            .header("Mcp-Method", method)
            .POST(HttpRequest.BodyPublishers.ofString(body));
        if (toolName != null) {
            builder.header("Mcp-Name", toolName);
        }
        if (userPass != null) {
            String basic = "Basic " + Base64.getEncoder().encodeToString(userPass.getBytes(StandardCharsets.UTF_8));
            builder.header("Authorization", basic);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void twoStarterNodesContinueMrtrStatelesslyAndRejectHijackAndTampering() throws Exception {
        ConfigurableApplicationContext node1 = startMrtrNode("starter-node-1");
        ConfigurableApplicationContext node2 = startMrtrNode("starter-node-2");
        try {
            int port1 = ((ServletWebServerApplicationContext) node1).getWebServer().getPort();
            int port2 = ((ServletWebServerApplicationContext) node2).getWebServer().getPort();
            assertThat(port1).isNotEqualTo(port2);

            ObjectMapper om = node1.getBean(ObjectMapper.class);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

            // 1. Round 1 on Node 1 as alice -> receives InputRequiredResult + sealed requestState
            String round1Req = """
                {"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"mrtr_confirm","arguments":{"orderId":"ORD-7701"},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{"elicitation":{"form":{}}}}}}
                """.formatted(PROTOCOL_VERSION);
            HttpResponse<String> r1Resp = postMcp(http, port1, "alice:secret", "tools/call", "mrtr_confirm", round1Req);
            assertThat(r1Resp.statusCode()).isEqualTo(200);
            JsonNode r1Root = om.readTree(r1Resp.body());
            assertThat(r1Root.has("error")).isFalse();
            assertThat(r1Root.path("id").isIntegralNumber()).isTrue();
            assertThat(r1Root.path("id").asInt()).isEqualTo(10);
            assertThat(r1Root.path("result").path("inputRequests").has("confirm")).isTrue();
            String sealedState = r1Root.path("result").path("requestState").asText();
            assertThat(sealedState).isNotBlank();
            assertThat(sealedState).doesNotContain("order=ORD-7701;origin=starter-node-1");

            // 2. Cross-principal hijack on Node 2 as bob -> must be rejected (no resumption)
            String resumeTemplate = """
                {"jsonrpc":"2.0","id":%d,"method":"tools/call","params":{"name":"mrtr_confirm","arguments":{"orderId":"ORD-7701"},"requestState":"%s","inputResponses":{"confirm":{"action":"accept","content":{"approved":true}}},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{"elicitation":{"form":{}}}}}}
                """;
            HttpResponse<String> hijackResp = postMcp(
                http, port2, "bob:secret", "tools/call", "mrtr_confirm",
                resumeTemplate.formatted(11, sealedState, PROTOCOL_VERSION));
            assertThat(hijackResp.body()).doesNotContain("resumedBy=starter-node-2");
            if (hijackResp.statusCode() == 200) {
                JsonNode hijackRoot = om.readTree(hijackResp.body());
                assertThat(hijackRoot.has("error")).isTrue();
                assertThat(hijackRoot.path("error").path("code").isIntegralNumber()).isTrue();
            }

            // 3. Tampered requestState on Node 2 as alice -> must be rejected
            String tamperedState = sealedState.substring(0, sealedState.length() - 2)
                + (sealedState.endsWith("AA") ? "BB" : "AA");
            HttpResponse<String> tamperResp = postMcp(
                http, port2, "alice:secret", "tools/call", "mrtr_confirm",
                resumeTemplate.formatted(12, tamperedState, PROTOCOL_VERSION));
            assertThat(tamperResp.body()).doesNotContain("resumedBy=starter-node-2");
            if (tamperResp.statusCode() == 200) {
                JsonNode tamperRoot = om.readTree(tamperResp.body());
                assertThat(tamperRoot.has("error")).isTrue();
                assertThat(tamperRoot.path("error").path("code").isIntegralNumber()).isTrue();
            }

            // 4. Legitimate Round 2 on Node 2 as alice -> resumes cleanly across nodes
            HttpResponse<String> r2Resp = postMcp(
                http, port2, "alice:secret", "tools/call", "mrtr_confirm",
                resumeTemplate.formatted(13, sealedState, PROTOCOL_VERSION));
            assertThat(r2Resp.statusCode()).isEqualTo(200);
            JsonNode r2Root = om.readTree(r2Resp.body());
            assertThat(r2Root.has("error")).isFalse();
            assertThat(r2Root.path("id").isIntegralNumber()).isTrue();
            assertThat(r2Root.path("id").asInt()).isEqualTo(13);
            assertThat(r2Root.path("result").path("isError").asBoolean(true)).isFalse();
            String text = r2Root.path("result").path("content").get(0).path("text").asText();
            assertThat(text).isEqualTo(
                "resumedBy=starter-node-2,principal=alice,state=order=ORD-7701;origin=starter-node-1,action=ACCEPT,approved=true");
        } finally {
            node1.close();
            node2.close();
        }
    }

    @Test
    void starterContainerGracefulShutdownCompletesInFlightSseAndDrainsNewRequests() throws Exception {
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(StarterGracefulShutdownApp.class)
            .run(
                "--server.port=0",
                "--server.shutdown=graceful",
                "--spring.lifecycle.timeout-per-shutdown-phase=5s",
                "--mcp.modern.server.state.hmac-secret=" + SHARED_HMAC_SECRET,
                "--mcp.modern.server.streaming.default-timeout=10s",
                "--mcp.modern.server.streaming.shutdown-grace-period=3s"
            );

        ExecutorService readerPool = Executors.newSingleThreadExecutor();
        try {
            int port = ((ServletWebServerApplicationContext) ctx).getWebServer().getPort();
            GracefulStreamGate gate = ctx.getBean(GracefulStreamGate.class);
            McpSyncStreamingGuard guard = ctx.getBean(McpSyncStreamingGuard.class);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

            String discoverReq = """
                {"jsonrpc":"2.0","id":20,"method":"server/discover","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{}}}}
                """.formatted(PROTOCOL_VERSION);

            // 1. Positive pre-shutdown probe proves endpoint accepts requests before close()
            HttpResponse<String> preProbe = postMcp(http, port, null, "server/discover", null, discoverReq);
            assertThat(preProbe.statusCode()).isEqualTo(200);

            // 2. Open real SSE stream and wait for step-1 frame over the wire
            String streamReq = """
                {"jsonrpc":"2.0","id":21,"method":"tools/call","params":{"name":"graceful_stream","arguments":{},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{},"progressToken":"grace-tok-1"}}}
                """.formatted(PROTOCOL_VERSION);
            HttpRequest sseRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/mcp"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream, application/json")
                .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                .header("Mcp-Method", "tools/call")
                .header("Mcp-Name", "graceful_stream")
                .POST(HttpRequest.BodyPublishers.ofString(streamReq))
                .build();

            HttpResponse<InputStream> sseResp = http.send(sseRequest, HttpResponse.BodyHandlers.ofInputStream());
            assertThat(sseResp.statusCode()).isEqualTo(200);
            assertThat(sseResp.headers().firstValue("Content-Type").orElse("")).contains("text/event-stream");

            BufferedReader reader = new BufferedReader(new InputStreamReader(sseResp.body(), StandardCharsets.UTF_8));
            StringBuilder received = new StringBuilder();
            Future<Boolean> sawStep1 = readerPool.submit(() -> {
                String line;
                while ((line = reader.readLine()) != null) {
                    received.append(line).append('\n');
                    if (line.contains("step-1")) {
                        return true;
                    }
                }
                return false;
            });
            assertThat(gate.step1Sent.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(sawStep1.get(3, TimeUnit.SECONDS)).isTrue();

            // 3. Initiate real Spring Boot container graceful shutdown while SSE is actively in-flight
            long closeStartNs = System.nanoTime();
            CompletableFuture<Void> closeFuture = CompletableFuture.runAsync(ctx::close);

            // 4. Wait for strict Tomcat drain barrier (new request rejected with 503 or ConnectException)
            boolean drainBarrierObserved = false;
            long drainDeadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (System.nanoTime() < drainDeadlineNs) {
                try {
                    HttpResponse<String> probe = postMcp(http, port, null, "server/discover", null, discoverReq);
                    if (probe.statusCode() == 503) {
                        drainBarrierObserved = true;
                        break;
                    }
                } catch (ConnectException ex) {
                    drainBarrierObserved = true;
                    break;
                } catch (Exception ex) {
                    if (ex.getCause() instanceof ConnectException) {
                        drainBarrierObserved = true;
                        break;
                    }
                }
                Thread.sleep(25L);
            }
            assertThat(drainBarrierObserved)
                .as("Tomcat graceful drain barrier (503 or ConnectException) must activate before releasing SSE gate")
                .isTrue();

            // 5. Release gate -> in-flight SSE stream must deliver step-2 and final graceful-complete result
            gate.allowStep2.countDown();
            Future<String> remainingBody = readerPool.submit(() -> {
                String line;
                while ((line = reader.readLine()) != null) {
                    received.append(line).append('\n');
                }
                return received.toString();
            });
            String fullSsePayload = remainingBody.get(5, TimeUnit.SECONDS);
            assertThat(fullSsePayload).contains("step-1");
            assertThat(fullSsePayload).contains("step-2");
            assertThat(fullSsePayload).contains("graceful-complete");

            // 6. Container shutdown completes cleanly within bounded time and guard pool terminates
            closeFuture.get(5, TimeUnit.SECONDS);
            long closeElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStartNs);
            assertThat(closeElapsedMs).isLessThan(5_000L);
            assertThat(guard.isShutdown()).isTrue();
            assertThat(guard.isTerminated()).isTrue();
        } finally {
            readerPool.shutdownNow();
            if (ctx.isActive()) {
                ctx.close();
            }
        }
    }
}
