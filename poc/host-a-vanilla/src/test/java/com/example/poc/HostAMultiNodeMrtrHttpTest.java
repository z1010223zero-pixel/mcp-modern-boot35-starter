package com.example.poc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.HmacRequestStateCodec;
import io.modelcontextprotocol.modern.server.InputResponses;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.RequestStateCodec;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.feature.McpSyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import io.modelcontextprotocol.modern.server.feature.ToolsPage;
import io.modelcontextprotocol.modern.server.transport.HttpServletMcpTransport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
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
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real two-node HTTP Multi-Round-Trip Request (MRTR) continuation verification on
 * Spring Boot 3.5.16 + Tomcat 10.1.55 + MCP SDK 2.2.1.
 *
 * Boots two independent embedded Tomcat instances sharing an explicit HmacRequestStateCodec key
 * and proves cross-node stateless continuation plus principal-binding and tamper rejection over HTTP.
 */
class HostAMultiNodeMrtrHttpTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final byte[] SHARED_HMAC_KEY =
        "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);

    @Configuration
    @EnableAutoConfiguration
    static class MrtrNodeApp {

        @Bean
        SecurityFilterChain mrtrSecurityFilterChain(HttpSecurity http) throws Exception {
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
        UserDetailsService mrtrUserDetailsService() {
            return new InMemoryUserDetailsManager(
                User.withUsername("alice").password("{noop}secret").roles("USER").build(),
                User.withUsername("bob").password("{noop}secret").roles("USER").build()
            );
        }

        @Bean
        McpJsonMapper mrtrJsonMapper(ObjectMapper objectMapper) {
            return new JacksonMcpJsonMapper(objectMapper);
        }

        @Bean
        RequestStateCodec sharedRequestStateCodec() {
            return HmacRequestStateCodec.builder()
                .key(SHARED_HMAC_KEY)
                .ttl(Duration.ofSeconds(30))
                .principalExtractor(ctx -> {
                    Object p = ctx.get("principal");
                    return p != null ? String.valueOf(p) : null;
                })
                .build();
        }

        @Bean
        McpSyncToolRepository mrtrToolRepository(
                McpJsonMapper jsonMapper,
                @Value("${poc.node-id}") String nodeId) {
            McpSyncTool confirmTool = McpSyncTool.of(
                McpSchema.Tool.builder("mrtr_confirm", jsonMapper, """
                    {"type":"object","properties":{"orderId":{"type":"string"}},"required":["orderId"]}
                    """).description("Two-round stateless MRTR confirmation tool").build(),
                (ctx, req) -> {
                    String principal = String.valueOf(ctx.transportContext().get("principal"));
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

            return new McpSyncToolRepository() {
                @Override
                public ToolsPage list(McpRequestContext ctx, String cursor) {
                    return ToolsPage.of(List.of(confirmTool.definition()));
                }

                @Override
                public McpSyncTool find(McpRequestContext ctx, String name) {
                    return "mrtr_confirm".equals(name) ? confirmTool : null;
                }
            };
        }

        @Bean
        McpServer mrtrMcpServer(
                McpJsonMapper jsonMapper,
                McpSyncToolRepository repo,
                RequestStateCodec codec) {
            return McpServer.builder()
                .serverInfo(McpSchema.Implementation.builder("host-a-mrtr-node", "0.0.1").build())
                .jsonMapper(jsonMapper)
                .requestStateCodec(codec)
                .feature(ToolsFeature.ofSync(repo))
                .build();
        }

        @Bean
        HttpServletMcpTransport mrtrTransport(McpServer server, McpJsonMapper jsonMapper) {
            return HttpServletMcpTransport.builder(server)
                .endpoint("/mcp")
                .jsonMapper(jsonMapper)
                .contextExtractor(req -> {
                    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
                    String principal = (auth != null && auth.isAuthenticated()) ? auth.getName() : "anonymous";
                    return McpTransportContext.create(Map.of("principal", principal));
                })
                .build();
        }

        @Bean
        ServletRegistrationBean<HttpServletMcpTransport> mrtrServletRegistration(HttpServletMcpTransport transport) {
            ServletRegistrationBean<HttpServletMcpTransport> reg = new ServletRegistrationBean<>(transport, "/mcp");
            reg.setName("mcpMrtrServlet");
            reg.setAsyncSupported(true);
            reg.setLoadOnStartup(1);
            return reg;
        }
    }

    private static ConfigurableApplicationContext startNode(String nodeId) {
        return new SpringApplicationBuilder(MrtrNodeApp.class)
            .run("--server.port=0", "--poc.node-id=" + nodeId, "--spring.application.name=" + nodeId);
    }

    private static HttpResponse<String> postMcp(
            HttpClient http, int port, String userPass, String body) throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString(userPass.getBytes(StandardCharsets.UTF_8));
        HttpRequest req = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:" + port + "/mcp"))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", PROTOCOL_VERSION)
            .header("Mcp-Method", "tools/call")
            .header("Mcp-Name", "mrtr_confirm")
            .header("Authorization", basic)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void testTwoNodeHttpMrtrContinuationAndPrincipalTamperRejection() throws Exception {
        ConfigurableApplicationContext node1 = startNode("node-1");
        ConfigurableApplicationContext node2 = startNode("node-2");
        try {
            int port1 = ((ServletWebServerApplicationContext) node1).getWebServer().getPort();
            int port2 = ((ServletWebServerApplicationContext) node2).getWebServer().getPort();
            assertThat(port1).isNotEqualTo(port2);

            ObjectMapper om = node1.getBean(ObjectMapper.class);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

            // 1. Round 1 on Node 1 as alice -> receives InputRequiredResult + sealed requestState
            String round1Req = """
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"mrtr_confirm","arguments":{"orderId":"ORD-9001"},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{"elicitation":{"form":{}}}}}}
                """.formatted(PROTOCOL_VERSION);
            HttpResponse<String> r1Resp = postMcp(http, port1, "alice:secret", round1Req);
            assertThat(r1Resp.statusCode()).isEqualTo(200);
            JsonNode r1Root = om.readTree(r1Resp.body());
            assertThat(r1Root.has("error")).isFalse();
            assertThat(r1Root.path("result").path("inputRequests").has("confirm")).isTrue();
            String sealedState = r1Root.path("result").path("requestState").asText();
            assertThat(sealedState).isNotBlank();
            assertThat(sealedState).doesNotContain("order=ORD-9001;origin=node-1");

            // 2. Round 2 on Node 2 (different embedded Tomcat!) as alice -> succeeds with unsealed state
            String round2Req = """
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"mrtr_confirm","arguments":{"orderId":"ORD-9001"},"requestState":%s,"inputResponses":{"confirm":{"action":"accept","content":{"approved":true}}},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{"elicitation":{"form":{}}}}}}
                """.formatted(om.writeValueAsString(sealedState), PROTOCOL_VERSION);
            HttpResponse<String> r2Resp = postMcp(http, port2, "alice:secret", round2Req);
            assertThat(r2Resp.statusCode()).isEqualTo(200);
            JsonNode r2Root = om.readTree(r2Resp.body());
            assertThat(r2Root.has("error")).isFalse();
            assertThat(r2Root.path("result").path("isError").asBoolean()).isFalse();
            assertThat(r2Root.path("result").path("content").get(0).path("text").asText())
                .isEqualTo("resumedBy=node-2,principal=alice,state=order=ORD-9001;origin=node-1,action=ACCEPT,approved=true");

            // 3. Cross-principal hijack: bob tries to resume alice's sealedState on Node 2 -> HTTP 400 + -32602
            HttpResponse<String> bobResp = postMcp(http, port2, "bob:secret", round2Req);
            JsonNode bobRoot = om.readTree(bobResp.body());
            assertThat(bobResp.statusCode()).isEqualTo(400);
            assertThat(bobRoot.has("error")).isTrue();
            assertThat(bobRoot.has("result")).isFalse();
            assertThat(bobRoot.path("error").get("code").isIntegralNumber()).isTrue();
            assertThat(bobRoot.path("error").get("code").intValue()).isEqualTo(-32602);
            assertThat(bobRoot.path("error").path("message").asText()).contains("Invalid or expired requestState");

            // 4. Tampered requestState: flip a mid-token character (avoids Base64URL trailing padding bits) -> HTTP 400 + -32602
            int mid = sealedState.length() / 2;
            char orig = sealedState.charAt(mid);
            char flipped = (orig == 'A') ? 'B' : 'A';
            String tampered = sealedState.substring(0, mid) + flipped + sealedState.substring(mid + 1);
            String tamperedReq = """
                {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"mrtr_confirm","arguments":{"orderId":"ORD-9001"},"requestState":%s,"inputResponses":{"confirm":{"action":"accept","content":{"approved":true}}},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{"elicitation":{"form":{}}}}}}
                """.formatted(om.writeValueAsString(tampered), PROTOCOL_VERSION);
            HttpResponse<String> tamperResp = postMcp(http, port2, "alice:secret", tamperedReq);
            JsonNode tamperRoot = om.readTree(tamperResp.body());
            assertThat(tamperResp.statusCode()).isEqualTo(400);
            assertThat(tamperRoot.has("error")).isTrue();
            assertThat(tamperRoot.has("result")).isFalse();
            assertThat(tamperRoot.path("error").get("code").isIntegralNumber()).isTrue();
            assertThat(tamperRoot.path("error").get("code").intValue()).isEqualTo(-32602);
            assertThat(tamperRoot.path("error").path("message").asText()).contains("Invalid or expired requestState");
        } finally {
            node2.close();
            node1.close();
        }
    }
}
