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
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Starter-level end-to-end integration tests over real embedded Tomcat 10.1.55 + JDK HttpClient:
 * 1. Two independent Starter auto-configured nodes sharing mcp.modern.server.state.hmac-secret
 *    perform cross-node stateless MRTR continuation while rejecting unauthenticated, cross-principal
 *    hijack, and tampered requestState attempts with exact protocol contracts and zero resume side effects.
 * 2. Real Spring Boot container graceful shutdown (server.shutdown=graceful) completes an active
 *    in-flight SSE stream cleanly after Tomcat stops accepting new requests (503/ConnectException barrier)
 *    and terminates McpSyncStreamingGuard cleanly.
 */
class McpModernStarterMultiNodeAndShutdownRealHttpTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final int JSONRPC_INVALID_PARAMS = -32602;
    private static final int JSONRPC_INTERNAL_ERROR = -32603;
    private static final String EXPECTED_INVALID_STATE_MESSAGE = "Invalid or expired requestState";
    private static final String SHARED_HMAC_SECRET =
        "starter-multi-node-shared-hmac-secret-0123456789abcdef";
    private static final String ROTATION_HMAC_SECRET_V1 =
        "starter-rotation-hmac-secret-v1-0123456789abcdef0123";
    private static final String ROTATION_HMAC_SECRET_V2 =
        "starter-rotation-hmac-secret-v2-fedcba9876543210fedc";

    static final class MrtrInvocationAudit {
        final AtomicInteger round1Invocations = new AtomicInteger();
        final AtomicInteger resumeInvocations = new AtomicInteger();
        final CopyOnWriteArrayList<String> resumedRecords = new CopyOnWriteArrayList<>();
    }

    @Configuration
    @EnableAutoConfiguration
    static class StarterMrtrNodeApp {

        @Bean
        MrtrInvocationAudit mrtrInvocationAudit() {
            return new MrtrInvocationAudit();
        }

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
                MrtrInvocationAudit audit,
                @Value("${test.node-id}") String nodeId) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("mrtr_confirm", jsonMapper, """
                    {"type":"object","properties":{"orderId":{"type":"string"}},"required":["orderId"]}
                    """).description("Two-round stateless MRTR confirmation tool via Starter").build(),
                (ctx, req) -> {
                    String principal = String.valueOf(
                        ctx.transportContext().get(McpModernSecurityContextSupport.PRINCIPAL_KEY));
                    if (req.requestState() == null) {
                        audit.round1Invocations.incrementAndGet();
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

                    audit.resumeInvocations.incrementAndGet();
                    audit.resumedRecords.add(principal + ":" + req.requestState());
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

        @Bean
        McpSyncTool controlledErrorTool(McpJsonMapper jsonMapper) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("controlled_internal_error", jsonMapper, "{\"type\":\"object\",\"properties\":{}}")
                    .description("Controlled failure tool for distinguishing generic server errors from requestState rejection")
                    .build(),
                (ctx, req) -> {
                    throw new IllegalStateException("controlled-internal-boom");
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
        org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration.class,
        org.springframework.boot.actuate.autoconfigure.security.servlet.ManagementWebSecurityAutoConfiguration.class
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
        return startMrtrNode(nodeId, SHARED_HMAC_SECRET, List.of(), "30s");
    }

    private static ConfigurableApplicationContext startMrtrNode(
            String nodeId, String hmacSecret, List<String> verificationSecrets) {
        return startMrtrNode(nodeId, hmacSecret, verificationSecrets, "30s");
    }

    private static ConfigurableApplicationContext startMrtrNode(
            String nodeId, String hmacSecret, List<String> verificationSecrets, String ttl) {
        List<String> args = new ArrayList<>();
        args.add("--server.port=0");
        args.add("--test.node-id=" + nodeId);
        args.add("--spring.application.name=" + nodeId);
        args.add("--mcp.modern.server.state.hmac-secret=" + hmacSecret);
        args.add("--mcp.modern.server.state.ttl=" + ttl);
        for (int i = 0; i < verificationSecrets.size(); i++) {
            args.add("--mcp.modern.server.state.verification-hmac-secrets[" + i + "]=" + verificationSecrets.get(i));
        }
        return new SpringApplicationBuilder(StarterMrtrNodeApp.class)
            .run(args.toArray(String[]::new));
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

    /**
     * Exact protocol rejection contract for invalid/hijacked/tampered requestState in MCP Modern
     * (McpServer.open(...) == null -> JSON-RPC 2.0 error -32602 "Invalid or expired requestState"
     * mapped by HttpServletMcpTransport to HTTP 400 application/json, correlated to the exact
     * integer request id, with no result field).
     */
    private static void assertInvalidRequestStateRejection(
            ObjectMapper om, int statusCode, String contentType, String body, int expectedId) throws Exception {
        assertThat(statusCode)
            .as("Invalid requestState must return HTTP 400 (mapped from JSON-RPC -32602), not generic 5xx/other status")
            .isEqualTo(400);
        assertThat(contentType)
            .as("Rejection response must carry application/json content type")
            .contains("application/json");
        JsonNode root = om.readTree(body);
        assertThat(root.path("jsonrpc").asText()).isEqualTo("2.0");
        assertThat(root.path("id").isIntegralNumber()).isTrue();
        assertThat(root.path("id").asInt()).isEqualTo(expectedId);
        assertThat(root.has("result")).isFalse();
        assertThat(root.has("error")).isTrue();
        assertThat(root.path("error").path("code").isIntegralNumber()).isTrue();
        assertThat(root.path("error").path("code").asInt()).isEqualTo(JSONRPC_INVALID_PARAMS);
        assertThat(root.path("error").path("message").asText()).isEqualTo(EXPECTED_INVALID_STATE_MESSAGE);
    }

    @Test
    void twoStarterNodesContinueMrtrStatelesslyAndRejectHijackAndTampering() throws Exception {
        ConfigurableApplicationContext node1 = startMrtrNode("starter-node-1");
        ConfigurableApplicationContext node2 = startMrtrNode("starter-node-2");
        try {
            int port1 = ((ServletWebServerApplicationContext) node1).getWebServer().getPort();
            int port2 = ((ServletWebServerApplicationContext) node2).getWebServer().getPort();
            assertThat(port1).isNotEqualTo(port2);

            MrtrInvocationAudit audit1 = node1.getBean(MrtrInvocationAudit.class);
            MrtrInvocationAudit audit2 = node2.getBean(MrtrInvocationAudit.class);
            ObjectMapper om = node1.getBean(ObjectMapper.class);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

            // 1. Round 1 on Node 1 as alice -> receives InputRequiredResult + sealed requestState
            String round1Req = """
                {"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"mrtr_confirm","arguments":{"orderId":"ORD-7701"},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{"elicitation":{"form":{}}}}}}
                """.formatted(PROTOCOL_VERSION);
            HttpResponse<String> r1Resp = postMcp(http, port1, "alice:secret", "tools/call", "mrtr_confirm", round1Req);
            assertThat(r1Resp.statusCode()).isEqualTo(200);
            assertThat(r1Resp.headers().firstValue("Content-Type").orElse("")).contains("application/json");
            JsonNode r1Root = om.readTree(r1Resp.body());
            assertThat(r1Root.path("jsonrpc").asText()).isEqualTo("2.0");
            assertThat(r1Root.has("error")).isFalse();
            assertThat(r1Root.path("id").isIntegralNumber()).isTrue();
            assertThat(r1Root.path("id").asInt()).isEqualTo(10);
            assertThat(r1Root.path("result").path("inputRequests").has("confirm")).isTrue();
            String sealedState = r1Root.path("result").path("requestState").asText();
            assertThat(sealedState).isNotBlank();
            assertThat(sealedState).doesNotContain("order=ORD-7701;origin=starter-node-1");
            assertThat(audit1.round1Invocations.get()).isEqualTo(1);
            assertThat(audit1.resumeInvocations.get()).isZero();
            assertThat(audit2.round1Invocations.get()).isZero();
            assertThat(audit2.resumeInvocations.get()).isZero();

            String resumeTemplate = """
                {"jsonrpc":"2.0","id":%d,"method":"tools/call","params":{"name":"mrtr_confirm","arguments":{"orderId":"ORD-7701"},"requestState":"%s","inputResponses":{"confirm":{"action":"accept","content":{"approved":true}}},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{"elicitation":{"form":{}}}}}}
                """;

            // 2a. Unauthenticated resume attempt on Node 2 -> HTTP 401 by host Spring Security, zero tool invocation
            HttpResponse<String> unauthResp = postMcp(
                http, port2, null, "tools/call", "mrtr_confirm",
                resumeTemplate.formatted(9, sealedState, PROTOCOL_VERSION));
            assertThat(unauthResp.statusCode()).isEqualTo(401);
            assertThat(audit2.round1Invocations.get()).isZero();
            assertThat(audit2.resumeInvocations.get()).isZero();
            assertThat(audit2.resumedRecords).isEmpty();

            // 2b. Cross-principal hijack on Node 2 as bob -> exact HTTP 400 / -32602 rejection correlated to id=11 & zero side effects
            HttpResponse<String> hijackResp = postMcp(
                http, port2, "bob:secret", "tools/call", "mrtr_confirm",
                resumeTemplate.formatted(11, sealedState, PROTOCOL_VERSION));
            assertInvalidRequestStateRejection(
                om,
                hijackResp.statusCode(),
                hijackResp.headers().firstValue("Content-Type").orElse(""),
                hijackResp.body(),
                11);
            assertThat(hijackResp.body()).doesNotContain("resumedBy=starter-node-2");
            assertThat(audit2.round1Invocations.get()).isZero();
            assertThat(audit2.resumeInvocations.get()).isZero();
            assertThat(audit2.resumedRecords).isEmpty();

            // 3. Tampered requestState on Node 2 as alice -> exact HTTP 400 / -32602 rejection correlated to id=12 & zero side effects
            String tamperedState = sealedState.substring(0, sealedState.length() - 2)
                + (sealedState.endsWith("AA") ? "BB" : "AA");
            HttpResponse<String> tamperResp = postMcp(
                http, port2, "alice:secret", "tools/call", "mrtr_confirm",
                resumeTemplate.formatted(12, tamperedState, PROTOCOL_VERSION));
            assertInvalidRequestStateRejection(
                om,
                tamperResp.statusCode(),
                tamperResp.headers().firstValue("Content-Type").orElse(""),
                tamperResp.body(),
                12);
            assertThat(tamperResp.body()).doesNotContain("resumedBy=starter-node-2");
            assertThat(audit2.round1Invocations.get()).isZero();
            assertThat(audit2.resumeInvocations.get()).isZero();
            assertThat(audit2.resumedRecords).isEmpty();

            // 4. Controlled live server-error comparison on Node 2 (id=14): a real unhandled tool exception
            //    returns HTTP 200 + JSON-RPC -32603 ("Internal error"), NOT HTTP 400 + -32602
            //    ("Invalid or expired requestState"), and our rejection contract MUST fail on it.
            String controlledErrReq = """
                {"jsonrpc":"2.0","id":14,"method":"tools/call","params":{"name":"controlled_internal_error","arguments":{},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{}}}}
                """.formatted(PROTOCOL_VERSION);
            HttpResponse<String> errResp = postMcp(
                http, port2, "alice:secret", "tools/call", "controlled_internal_error", controlledErrReq);
            assertThat(errResp.statusCode()).isEqualTo(200);
            JsonNode errRoot = om.readTree(errResp.body());
            assertThat(errRoot.path("id").isIntegralNumber()).isTrue();
            assertThat(errRoot.path("id").asInt()).isEqualTo(14);
            assertThat(errRoot.path("error").path("code").isIntegralNumber()).isTrue();
            assertThat(errRoot.path("error").path("code").asInt()).isEqualTo(JSONRPC_INTERNAL_ERROR);
            assertThat(errRoot.path("error").path("message").asText()).isEqualTo("Internal error");
            assertThatThrownBy(() -> assertInvalidRequestStateRejection(
                om,
                errResp.statusCode(),
                errResp.headers().firstValue("Content-Type").orElse(""),
                errResp.body(),
                14))
                .isInstanceOf(AssertionError.class);
            assertThat(audit2.resumeInvocations.get()).isZero();

            // 5. Legitimate Round 2 on Node 2 as alice -> resumes cleanly across nodes with exactly 1 resume invocation
            HttpResponse<String> r2Resp = postMcp(
                http, port2, "alice:secret", "tools/call", "mrtr_confirm",
                resumeTemplate.formatted(13, sealedState, PROTOCOL_VERSION));
            assertThat(r2Resp.statusCode()).isEqualTo(200);
            assertThat(r2Resp.headers().firstValue("Content-Type").orElse("")).contains("application/json");
            JsonNode r2Root = om.readTree(r2Resp.body());
            assertThat(r2Root.path("jsonrpc").asText()).isEqualTo("2.0");
            assertThat(r2Root.has("error")).isFalse();
            assertThat(r2Root.path("id").isIntegralNumber()).isTrue();
            assertThat(r2Root.path("id").asInt()).isEqualTo(13);
            assertThat(r2Root.path("result").path("isError").asBoolean(true)).isFalse();
            String text = r2Root.path("result").path("content").get(0).path("text").asText();
            assertThat(text).isEqualTo(
                "resumedBy=starter-node-2,principal=alice,state=order=ORD-7701;origin=starter-node-1,action=ACCEPT,approved=true");
            assertThat(audit2.round1Invocations.get()).isZero();
            assertThat(audit2.resumeInvocations.get()).isEqualTo(1);
            assertThat(audit2.resumedRecords).containsExactly("alice:order=ORD-7701;origin=starter-node-1");
            assertThat(audit1.round1Invocations.get()).isEqualTo(1);
            assertThat(audit1.resumeInvocations.get()).isZero();
        } finally {
            node1.close();
            node2.close();
        }
    }

    @Test
    void threePhaseZeroDowntimeHmacRotationSupportsBidirectionalMixedClusterAndEnforcesSecurityAndRetirement()
            throws Exception {
        ConfigurableApplicationContext nodeOldOnly = startMrtrNode(
            "starter-node-old-only", ROTATION_HMAC_SECRET_V1, List.of());
        ConfigurableApplicationContext nodePhase1 = startMrtrNode(
            "starter-node-phase1", ROTATION_HMAC_SECRET_V1, List.of(ROTATION_HMAC_SECRET_V2));
        ConfigurableApplicationContext nodePhase2 = startMrtrNode(
            "starter-node-phase2", ROTATION_HMAC_SECRET_V2, List.of(ROTATION_HMAC_SECRET_V1));
        ConfigurableApplicationContext nodePhase3 = startMrtrNode(
            "starter-node-phase3", ROTATION_HMAC_SECRET_V2, List.of());
        try {
            int portOldOnly = ((ServletWebServerApplicationContext) nodeOldOnly).getWebServer().getPort();
            int portPhase1 = ((ServletWebServerApplicationContext) nodePhase1).getWebServer().getPort();
            int portPhase2 = ((ServletWebServerApplicationContext) nodePhase2).getWebServer().getPort();
            int portPhase3 = ((ServletWebServerApplicationContext) nodePhase3).getWebServer().getPort();

            MrtrInvocationAudit auditOldOnly = nodeOldOnly.getBean(MrtrInvocationAudit.class);
            MrtrInvocationAudit auditPhase1 = nodePhase1.getBean(MrtrInvocationAudit.class);
            MrtrInvocationAudit auditPhase2 = nodePhase2.getBean(MrtrInvocationAudit.class);
            MrtrInvocationAudit auditPhase3 = nodePhase3.getBean(MrtrInvocationAudit.class);
            ObjectMapper om = nodeOldOnly.getBean(ObjectMapper.class);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

            String round1ReqTemplate = """
                {"jsonrpc":"2.0","id":%d,"method":"tools/call","params":{"name":"mrtr_confirm","arguments":{"orderId":"%s"},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{"elicitation":{"form":{}}}}}}
                """;
            String resumeTemplate = """
                {"jsonrpc":"2.0","id":%d,"method":"tools/call","params":{"name":"mrtr_confirm","arguments":{"orderId":"%s"},"requestState":"%s","inputResponses":{"confirm":{"action":"accept","content":{"approved":true}}},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{"elicitation":{"form":{}}}}}}
                """;

            // Direction A (Mixed Phase 2): Phase1 [seal V1, verify V2] -> Phase2 [seal V2, verify V1]
            HttpResponse<String> r1Phase1 = postMcp(
                http, portPhase1, "alice:secret", "tools/call", "mrtr_confirm",
                round1ReqTemplate.formatted(20, "ORD-ROT-A", PROTOCOL_VERSION));
            assertThat(r1Phase1.statusCode()).isEqualTo(200);
            String stateFromPhase1 = om.readTree(r1Phase1.body()).path("result").path("requestState").asText();
            assertThat(stateFromPhase1).isNotBlank();
            assertThat(auditPhase1.round1Invocations.get()).isEqualTo(1);

            HttpResponse<String> hijackA = postMcp(
                http, portPhase2, "bob:secret", "tools/call", "mrtr_confirm",
                resumeTemplate.formatted(21, "ORD-ROT-A", stateFromPhase1, PROTOCOL_VERSION));
            assertInvalidRequestStateRejection(
                om, hijackA.statusCode(), hijackA.headers().firstValue("Content-Type").orElse(""), hijackA.body(), 21);
            assertThat(auditPhase2.resumeInvocations.get()).isZero();

            String tamperedA = stateFromPhase1.substring(0, stateFromPhase1.length() - 2)
                + (stateFromPhase1.endsWith("AA") ? "BB" : "AA");
            HttpResponse<String> tamperA = postMcp(
                http, portPhase2, "alice:secret", "tools/call", "mrtr_confirm",
                resumeTemplate.formatted(22, "ORD-ROT-A", tamperedA, PROTOCOL_VERSION));
            assertInvalidRequestStateRejection(
                om, tamperA.statusCode(), tamperA.headers().firstValue("Content-Type").orElse(""), tamperA.body(), 22);
            assertThat(auditPhase2.resumeInvocations.get()).isZero();

            HttpResponse<String> resumedA = postMcp(
                http, portPhase2, "alice:secret", "tools/call", "mrtr_confirm",
                resumeTemplate.formatted(23, "ORD-ROT-A", stateFromPhase1, PROTOCOL_VERSION));
            assertThat(resumedA.statusCode()).isEqualTo(200);
            JsonNode resumedARoot = om.readTree(resumedA.body());
            assertThat(resumedARoot.path("result").path("isError").asBoolean(true)).isFalse();
            assertThat(resumedARoot.path("result").path("content").get(0).path("text").asText())
                .isEqualTo("resumedBy=starter-node-phase2,principal=alice,state=order=ORD-ROT-A;origin=starter-node-phase1,action=ACCEPT,approved=true");
            assertThat(auditPhase2.resumeInvocations.get()).isEqualTo(1);

            // Direction B (Mixed Phase 2): Phase2 [seal V2, verify V1] -> Phase1 [seal V1, verify V2]
            HttpResponse<String> r1Phase2 = postMcp(
                http, portPhase2, "alice:secret", "tools/call", "mrtr_confirm",
                round1ReqTemplate.formatted(24, "ORD-ROT-B", PROTOCOL_VERSION));
            assertThat(r1Phase2.statusCode()).isEqualTo(200);
            String stateFromPhase2 = om.readTree(r1Phase2.body()).path("result").path("requestState").asText();
            assertThat(stateFromPhase2).isNotBlank();
            assertThat(auditPhase2.round1Invocations.get()).isEqualTo(1);

            HttpResponse<String> hijackB = postMcp(
                http, portPhase1, "bob:secret", "tools/call", "mrtr_confirm",
                resumeTemplate.formatted(25, "ORD-ROT-B", stateFromPhase2, PROTOCOL_VERSION));
            assertInvalidRequestStateRejection(
                om, hijackB.statusCode(), hijackB.headers().firstValue("Content-Type").orElse(""), hijackB.body(), 25);
            assertThat(auditPhase1.resumeInvocations.get()).isZero();

            String tamperedB = stateFromPhase2.substring(0, stateFromPhase2.length() - 2)
                + (stateFromPhase2.endsWith("AA") ? "BB" : "AA");
            HttpResponse<String> tamperB = postMcp(
                http, portPhase1, "alice:secret", "tools/call", "mrtr_confirm",
                resumeTemplate.formatted(26, "ORD-ROT-B", tamperedB, PROTOCOL_VERSION));
            assertInvalidRequestStateRejection(
                om, tamperB.statusCode(), tamperB.headers().firstValue("Content-Type").orElse(""), tamperB.body(), 26);
            assertThat(auditPhase1.resumeInvocations.get()).isZero();

            HttpResponse<String> resumedB = postMcp(
                http, portPhase1, "alice:secret", "tools/call", "mrtr_confirm",
                resumeTemplate.formatted(27, "ORD-ROT-B", stateFromPhase2, PROTOCOL_VERSION));
            assertThat(resumedB.statusCode()).isEqualTo(200);
            JsonNode resumedBRoot = om.readTree(resumedB.body());
            assertThat(resumedBRoot.path("result").path("isError").asBoolean(true)).isFalse();
            assertThat(resumedBRoot.path("result").path("content").get(0).path("text").asText())
                .isEqualTo("resumedBy=starter-node-phase1,principal=alice,state=order=ORD-ROT-B;origin=starter-node-phase2,action=ACCEPT,approved=true");
            assertThat(auditPhase1.resumeInvocations.get()).isEqualTo(1);

            // Negative skip-Phase-1 boundary: un-prestaged OLD-only node rejects V2-sealed token
            HttpResponse<String> skippedPhase1Resp = postMcp(
                http, portOldOnly, "alice:secret", "tools/call", "mrtr_confirm",
                resumeTemplate.formatted(28, "ORD-ROT-B", stateFromPhase2, PROTOCOL_VERSION));
            assertInvalidRequestStateRejection(
                om,
                skippedPhase1Resp.statusCode(),
                skippedPhase1Resp.headers().firstValue("Content-Type").orElse(""),
                skippedPhase1Resp.body(),
                28);
            assertThat(auditOldOnly.resumeInvocations.get()).isZero();

            // Phase 3 retirement: V2-only node rejects V1 token and accepts V2 token
            HttpResponse<String> retiredV1Resp = postMcp(
                http, portPhase3, "alice:secret", "tools/call", "mrtr_confirm",
                resumeTemplate.formatted(29, "ORD-ROT-A", stateFromPhase1, PROTOCOL_VERSION));
            assertInvalidRequestStateRejection(
                om,
                retiredV1Resp.statusCode(),
                retiredV1Resp.headers().firstValue("Content-Type").orElse(""),
                retiredV1Resp.body(),
                29);
            assertThat(auditPhase3.resumeInvocations.get()).isZero();

            HttpResponse<String> phase3V2Resp = postMcp(
                http, portPhase3, "alice:secret", "tools/call", "mrtr_confirm",
                resumeTemplate.formatted(30, "ORD-ROT-B", stateFromPhase2, PROTOCOL_VERSION));
            assertThat(phase3V2Resp.statusCode()).isEqualTo(200);
            JsonNode phase3V2Root = om.readTree(phase3V2Resp.body());
            assertThat(phase3V2Root.path("result").path("isError").asBoolean(true)).isFalse();
            assertThat(phase3V2Root.path("result").path("content").get(0).path("text").asText())
                .isEqualTo("resumedBy=starter-node-phase3,principal=alice,state=order=ORD-ROT-B;origin=starter-node-phase2,action=ACCEPT,approved=true");
            assertThat(auditPhase3.resumeInvocations.get()).isEqualTo(1);
        } finally {
            nodeOldOnly.close();
            nodePhase1.close();
            nodePhase2.close();
            nodePhase3.close();
        }
    }

    @Test
    void verificationHmacSecretStillEnforcesRequestStateTtlExpiration() throws Exception {
        ConfigurableApplicationContext nodePhase1ShortTtl = startMrtrNode(
            "starter-node-ttl-1", ROTATION_HMAC_SECRET_V1, List.of(ROTATION_HMAC_SECRET_V2), "1s");
        ConfigurableApplicationContext nodePhase2ShortTtl = startMrtrNode(
            "starter-node-ttl-2", ROTATION_HMAC_SECRET_V2, List.of(ROTATION_HMAC_SECRET_V1), "1s");
        try {
            int port1 = ((ServletWebServerApplicationContext) nodePhase1ShortTtl).getWebServer().getPort();
            int port2 = ((ServletWebServerApplicationContext) nodePhase2ShortTtl).getWebServer().getPort();
            MrtrInvocationAudit audit2 = nodePhase2ShortTtl.getBean(MrtrInvocationAudit.class);
            ObjectMapper om = nodePhase1ShortTtl.getBean(ObjectMapper.class);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

            String round1Req = """
                {"jsonrpc":"2.0","id":30,"method":"tools/call","params":{"name":"mrtr_confirm","arguments":{"orderId":"ORD-TTL-1"},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{"elicitation":{"form":{}}}}}}
                """.formatted(PROTOCOL_VERSION);
            HttpResponse<String> r1 = postMcp(http, port1, "alice:secret", "tools/call", "mrtr_confirm", round1Req);
            assertThat(r1.statusCode()).isEqualTo(200);
            String shortState = om.readTree(r1.body()).path("result").path("requestState").asText();
            assertThat(shortState).isNotBlank();

            Thread.sleep(1_300L);

            String expiredReq = """
                {"jsonrpc":"2.0","id":31,"method":"tools/call","params":{"name":"mrtr_confirm","arguments":{"orderId":"ORD-TTL-1"},"requestState":"%s","inputResponses":{"confirm":{"action":"accept","content":{"approved":true}}},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{"elicitation":{"form":{}}}}}}
                """.formatted(shortState, PROTOCOL_VERSION);
            HttpResponse<String> expiredResp = postMcp(
                http, port2, "alice:secret", "tools/call", "mrtr_confirm", expiredReq);
            assertInvalidRequestStateRejection(
                om,
                expiredResp.statusCode(),
                expiredResp.headers().firstValue("Content-Type").orElse(""),
                expiredResp.body(),
                31);
            assertThat(audit2.resumeInvocations.get()).isZero();
        } finally {
            nodePhase1ShortTtl.close();
            nodePhase2ShortTtl.close();
        }
    }

    @Test
    void invalidRequestStateRejectionContractRejectsServerErrorsAndMismatchedIds() {
        ObjectMapper om = new ObjectMapper();

        // Generic HTTP 500 must fail the security-rejection contract
        assertThatThrownBy(() -> assertInvalidRequestStateRejection(
            om, 500, "application/json",
            "{\"jsonrpc\":\"2.0\",\"id\":11,\"error\":{\"code\":-32603,\"message\":\"Internal error\"}}", 11))
            .isInstanceOf(AssertionError.class);

        // Wrong HTTP status (200) must fail even with -32602 body
        assertThatThrownBy(() -> assertInvalidRequestStateRejection(
            om, 200, "application/json",
            "{\"jsonrpc\":\"2.0\",\"id\":11,\"error\":{\"code\":-32602,\"message\":\"Invalid or expired requestState\"}}", 11))
            .isInstanceOf(AssertionError.class);

        // HTTP 400 with JSON-RPC -32603 Internal error must fail
        assertThatThrownBy(() -> assertInvalidRequestStateRejection(
            om, 400, "application/json",
            "{\"jsonrpc\":\"2.0\",\"id\":11,\"error\":{\"code\":-32603,\"message\":\"Internal error\"}}", 11))
            .isInstanceOf(AssertionError.class);

        // Mismatched correlation id must fail
        assertThatThrownBy(() -> assertInvalidRequestStateRejection(
            om, 400, "application/json",
            "{\"jsonrpc\":\"2.0\",\"id\":99,\"error\":{\"code\":-32602,\"message\":\"Invalid or expired requestState\"}}", 11))
            .isInstanceOf(AssertionError.class);

        // Unrelated -32602 message must fail
        assertThatThrownBy(() -> assertInvalidRequestStateRejection(
            om, 400, "application/json",
            "{\"jsonrpc\":\"2.0\",\"id\":11,\"error\":{\"code\":-32602,\"message\":\"Missing required parameter\"}}", 11))
            .isInstanceOf(AssertionError.class);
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
