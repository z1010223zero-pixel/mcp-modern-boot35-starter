package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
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

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Starter-level MCP 2026-07-28 ("Modern") protocol integration & official Java client interoperability
 * verification against embedded Tomcat 10.1.55 on Spring Boot 3.5.16.
 *
 * <p>Executes real HTTP requests (JDK {@link HttpClient}, raw TCP {@link Socket} for Host-header
 * DNS-rebinding checks, and the official {@link McpClient#sync} + {@link HttpClientMcpTransport})
 * directly against the Starter-auto-configured {@code /mcp} endpoint without MockMvc.
 * Note: HTTP 401 authentication is provided by the test host's {@link SecurityFilterChain}, and
 * this internal suite does not substitute for the external official MCP Conformance Runner.</p>
 */
@SpringBootTest(
    classes = McpModernProtocolConformanceRealHttpTest.ConformanceHostApp.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "mcp.modern.server.endpoint=/mcp",
        "mcp.modern.server.server-name=starter-conformance-host",
        "mcp.modern.server.server-version=2.0.0",
        "mcp.modern.server.allowed-origins[0]=https://trusted.conformance.example",
        "mcp.modern.server.allowed-hosts[0]=127.0.0.1:*",
        "mcp.modern.server.allowed-hosts[1]=localhost:*",
        "mcp.modern.server.state.hmac-secret=starter-conformance-test-hmac-secret-32-bytes-minimum"
    }
)
class McpModernProtocolConformanceRealHttpTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final String META = "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
        + PROTOCOL_VERSION + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}";
    private static final String LIST = "{\"jsonrpc\":\"2.0\",\"id\":301,\"method\":\"tools/list\",\"params\":{" + META + "}}";
    private static final String ACCEPT = "application/json, text/event-stream";

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    // Independent literal JSON-RPC 2.0 & MCP 2026-07-28 protocol error codes (decoupled from SDK constants)
    private static final int LITERAL_PARSE_ERROR = -32700;
    private static final int LITERAL_METHOD_NOT_FOUND = -32601;
    private static final int LITERAL_INVALID_PARAMS = -32602;
    private static final int LITERAL_HEADER_MISMATCH = -32020;
    private static final int LITERAL_UNSUPPORTED_PROTOCOL_VERSION = -32022;

    @LocalServerPort
    private int port;

    @Autowired
    private McpJsonMapper mcpJsonMapper;

    @Autowired
    private ConformanceGateRegistry gates;

    @Configuration
    @EnableAutoConfiguration
    static class ConformanceHostApp {

        @Bean
        ConformanceGateRegistry conformanceGateRegistry() {
            return new ConformanceGateRegistry();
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
                        .addContent(McpSchema.TextContent.builder("user=" + principal + ",echo=" + echo).build())
                        .isError(false)
                        .build());
                }
            );
        }

        @Bean
        McpSyncTool streamProgressTool(McpJsonMapper jsonMapper, ConformanceGateRegistry gates) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("stream_progress", jsonMapper, """
                    {"type":"object","properties":{"taskId":{"type":"string"}},"required":["taskId"]}
                    """).description("Gated real-time SSE progress streaming tool").build(),
                (ctx, req) -> {
                    String taskId = String.valueOf(req.arguments().get("taskId"));
                    return McpSyncResponse.streaming(notifier -> {
                        notifier.progress(1.0, 2.0, "step-1:" + taskId);
                        boolean released = gates.awaitRelease(taskId, 3000);
                        if (!released) {
                            return McpSchema.CallToolResult.builder()
                                .addContent(McpSchema.TextContent.builder("gate-timeout:" + taskId).build())
                                .isError(true)
                                .build();
                        }
                        notifier.progress(2.0, 2.0, "step-2:" + taskId);
                        return McpSchema.CallToolResult.builder()
                            .addContent(McpSchema.TextContent.builder("done:" + taskId).build())
                            .isError(false)
                            .build();
                    });
                }
            );
        }

        @Bean
        McpSyncTool failBizTool(McpJsonMapper jsonMapper) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("fail_biz", jsonMapper, """
                    {"type":"object","properties":{}}
                    """).description("Returns a domain-level tool error").build(),
                (ctx, req) -> McpSyncResponse.result(McpSchema.CallToolResult.builder()
                    .addContent(McpSchema.TextContent.builder("INSUFFICIENT_QUOTA").build())
                    .isError(true)
                    .build())
            );
        }
    }

    static final class ConformanceGateRegistry {
        private final Map<String, CountDownLatch> releaseLatches = new ConcurrentHashMap<>();

        void register(String taskId) {
            releaseLatches.put(taskId, new CountDownLatch(1));
        }

        void release(String taskId) {
            CountDownLatch latch = releaseLatches.get(taskId);
            if (latch != null) {
                latch.countDown();
            }
        }

        boolean awaitRelease(String taskId, long timeoutMs) {
            CountDownLatch latch = releaseLatches.get(taskId);
            if (latch == null) {
                return true;
            }
            try {
                return latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        void clear(String taskId) {
            releaseLatches.remove(taskId);
        }
    }

    private static void assertStrictIntNode(JsonNode node, String fieldName, int expected) {
        assertThat(node).as("JSON field %s must be present", fieldName).isNotNull();
        assertThat(node.isIntegralNumber())
            .as("JSON field %s must be an integral number, got %s (%s)", fieldName, node.getNodeType(), node)
            .isTrue();
        assertThat(node.canConvertToInt())
            .as("JSON field %s must fit in 32-bit int range, got %s", fieldName, node)
            .isTrue();
        assertThat(node.intValue()).as("JSON field %s", fieldName).isEqualTo(expected);
    }

    private static void assertStrictTextNode(JsonNode node, String fieldName, String expected) {
        assertThat(node).as("JSON field %s must be present", fieldName).isNotNull();
        assertThat(node.isTextual())
            .as("JSON field %s must be a JSON string, got %s (%s)", fieldName, node.getNodeType(), node)
            .isTrue();
        assertThat(node.textValue()).as("JSON field %s", fieldName).isEqualTo(expected);
    }

    static void assertStrictJsonRpcErrorEnvelope(
            JsonNode root, Integer expectedId, int expectedCode, String expectedMessageSubstring) {
        assertThat(root).isNotNull();
        assertThat(root.isObject()).as("JSON-RPC response must be a JSON object").isTrue();
        assertStrictTextNode(root.get("jsonrpc"), "jsonrpc", "2.0");
        assertThat(root.has("result")).as("JSON-RPC error envelope must not contain 'result'").isFalse();
        if (expectedId != null) {
            assertStrictIntNode(root.get("id"), "id", expectedId);
        }
        JsonNode error = root.get("error");
        assertThat(error).as("JSON-RPC error object must be present").isNotNull();
        assertThat(error.isObject()).as("JSON-RPC error must be an object").isTrue();
        assertStrictIntNode(error.get("code"), "error.code", expectedCode);
        JsonNode message = error.get("message");
        assertThat(message).as("error.message must be present").isNotNull();
        assertThat(message.isTextual())
            .as("error.message must be a JSON string, got %s", message.getNodeType())
            .isTrue();
        if (expectedMessageSubstring != null) {
            assertThat(message.textValue()).contains(expectedMessageSubstring);
        }
    }

    static void assertStrictJsonRpcToolResultEnvelope(
            JsonNode root, int expectedId, boolean expectedIsError, String expectedText) {
        assertThat(root).isNotNull();
        assertThat(root.isObject()).as("JSON-RPC response must be a JSON object").isTrue();
        assertStrictTextNode(root.get("jsonrpc"), "jsonrpc", "2.0");
        assertThat(root.has("error")).as("JSON-RPC result envelope must not contain 'error'").isFalse();
        assertStrictIntNode(root.get("id"), "id", expectedId);
        JsonNode result = root.get("result");
        assertThat(result).as("JSON-RPC result object must be present").isNotNull();
        assertThat(result.isObject()).as("JSON-RPC result must be an object").isTrue();
        JsonNode isError = result.get("isError");
        assertThat(isError).as("result.isError must be present").isNotNull();
        assertThat(isError.isBoolean())
            .as("result.isError must be a JSON boolean, got %s (%s)", isError.getNodeType(), isError)
            .isTrue();
        assertThat(isError.booleanValue()).as("result.isError").isEqualTo(expectedIsError);
        JsonNode content = result.get("content");
        assertThat(content).as("result.content must be present").isNotNull();
        assertThat(content.isArray()).as("result.content must be a JSON array").isTrue();
        assertThat(content.size()).isGreaterThanOrEqualTo(1);
        assertStrictTextNode(content.get(0).get("text"), "result.content[0].text", expectedText);
    }

    private String basicAuth() {
        return "Basic " + Base64.getEncoder().encodeToString("alice:secret".getBytes(StandardCharsets.UTF_8));
    }

    private McpSyncClient createOfficialClient() {
        HttpClientMcpTransport transport = HttpClientMcpTransport.builder("http://127.0.0.1:" + port + "/mcp")
            .jsonMapper(mcpJsonMapper)
            .connectTimeout(Duration.ofSeconds(5))
            .requestCustomizer(McpHttpRequestCustomizer.fromSync((req, headers, ctx) -> {
                headers.set("Authorization", basicAuth());
                headers.set("Origin", "https://trusted.conformance.example");
            }))
            .build();

        return McpClient.sync(transport)
            .clientInfo(McpSchema.Implementation.builder("starter-conformance-client", "1.0.0").build())
            .jsonMapper(mcpJsonMapper)
            .roundTimeout(Duration.ofSeconds(5))
            .callTimeout(Duration.ofSeconds(10))
            .build();
    }

    private HttpResponse<String> postMcp(
            String body, String origin, String accept, String protocolVersionHeader, boolean withAuth) throws Exception {
        return postMcp(body, "application/json", origin, accept, protocolVersionHeader, null, null, withAuth);
    }

    private HttpResponse<String> postMcp(
            String body,
            String origin,
            String accept,
            String protocolVersionHeader,
            String mcpMethodHeader,
            String mcpNameHeader,
            boolean withAuth) throws Exception {
        return postMcp(body, "application/json", origin, accept, protocolVersionHeader, mcpMethodHeader, mcpNameHeader, withAuth);
    }

    private HttpResponse<String> postMcp(
            String body,
            String contentType,
            String origin,
            String accept,
            String protocolVersionHeader,
            String mcpMethodHeader,
            String mcpNameHeader,
            boolean withAuth) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:" + port + "/mcp"))
            .timeout(Duration.ofSeconds(5))
            .POST(HttpRequest.BodyPublishers.ofString(body));
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        if (accept != null) {
            builder.header("Accept", accept);
        }
        if (origin != null) {
            builder.header("Origin", origin);
        }
        if (protocolVersionHeader != null) {
            builder.header("MCP-Protocol-Version", protocolVersionHeader);
        }
        if (mcpMethodHeader != null) {
            builder.header("Mcp-Method", mcpMethodHeader);
        }
        if (mcpNameHeader != null) {
            builder.header("Mcp-Name", mcpNameHeader);
        }
        if (withAuth) {
            builder.header("Authorization", basicAuth());
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void officialModernClientEndToEndConformanceAgainstStarter() {
        McpSyncClient client = createOfficialClient();

        // 1. server/discover
        McpSchema.DiscoverResult discover = client.discover();
        assertThat(discover.supportedVersions()).contains(PROTOCOL_VERSION);
        assertThat(discover.capabilities()).isNotNull();
        assertThat(discover.capabilities().tools()).isNotNull();

        // 2. tools/list
        McpSchema.ListToolsResult list = client.listTools().list();
        assertThat(list.tools().stream().map(McpSchema.Tool::name).toList())
            .containsExactlyInAnyOrder("whoami", "stream_progress", "fail_biz");

        // 3. JSON tools/call
        McpSchema.CallToolResult whoami = client.tool("whoami")
            .arguments(Map.of("echo", "starter-conformance"))
            .call();
        assertThat(whoami.isError()).isFalse();
        assertThat(((McpSchema.TextContent) whoami.content().get(0)).text())
            .isEqualTo("user=alice,echo=starter-conformance");

        // 4. Real-time SSE progress streaming (client callback releases server gate on step-1)
        String taskId = "conf-" + UUID.randomUUID();
        gates.register(taskId);
        List<String> progressMessages = new CopyOnWriteArrayList<>();
        try {
            McpSchema.CallToolResult streamed = client.tool("stream_progress")
                .arguments(Map.of("taskId", taskId))
                .progress(p -> {
                    progressMessages.add(p.message());
                    if (("step-1:" + taskId).equals(p.message())) {
                        gates.release(taskId);
                    }
                })
                .call();
            assertThat(streamed.isError()).isFalse();
            assertThat(((McpSchema.TextContent) streamed.content().get(0)).text())
                .isEqualTo("done:" + taskId);
            assertThat(progressMessages).containsExactly("step-1:" + taskId, "step-2:" + taskId);
        } finally {
            gates.clear(taskId);
        }

        // 5. Business error (isError=true)
        McpSchema.CallToolResult bizErr = client.tool("fail_biz").arguments(Map.of()).call();
        assertThat(bizErr.isError()).isTrue();
        assertThat(((McpSchema.TextContent) bizErr.content().get(0)).text()).isEqualTo("INSUFFICIENT_QUOTA");

        // 6. Wire-level protocol error for unlisted tool
        McpSchema.Tool unlisted = McpSchema.Tool.builder(
                "unlisted_conformance_tool",
                mcpJsonMapper,
                "{\"type\":\"object\",\"properties\":{}}")
            .description("Unlisted probe")
            .build();
        assertThatThrownBy(() -> client.tool(unlisted).arguments(Map.of()).call())
            .isInstanceOf(McpException.class)
            .hasMessageContaining("Unknown tool: unlisted_conformance_tool");
    }

    @Test
    void httpTransportSecurityHostOriginMethodAndMediaTypeConformance() throws Exception {
        String discoverBody = "{\"jsonrpc\":\"2.0\",\"id\":101,\"method\":\"server/discover\",\"params\":{" + META + "}}";

        // 1. Unauthenticated POST -> 401 (enforced by test host SecurityFilterChain)
        HttpResponse<String> unauth = postMcp(
            discoverBody, "https://trusted.conformance.example", "application/json, text/event-stream",
            PROTOCOL_VERSION, "server/discover", null, false);
        assertThat(unauth.statusCode()).isEqualTo(401);

        // 2. Untrusted Origin -> 403
        HttpResponse<String> badOrigin = postMcp(
            discoverBody, "https://evil.attacker.example", "application/json, text/event-stream",
            PROTOCOL_VERSION, "server/discover", null, true);
        assertThat(badOrigin.statusCode()).isEqualTo(403);

        // 3. Untrusted Host header (DNS rebinding protection) via raw TCP HTTP/1.1 -> 421 Misdirected Request
        byte[] payload = discoverBody.getBytes(StandardCharsets.UTF_8);
        String rawHttp = "POST /mcp HTTP/1.1\r\n"
            + "Host: evil.attacker.example:" + port + "\r\n"
            + "Authorization: " + basicAuth() + "\r\n"
            + "Origin: https://trusted.conformance.example\r\n"
            + "Content-Type: application/json\r\n"
            + "Accept: application/json, text/event-stream\r\n"
            + "MCP-Protocol-Version: " + PROTOCOL_VERSION + "\r\n"
            + "Mcp-Method: server/discover\r\n"
            + "Content-Length: " + payload.length + "\r\n"
            + "Connection: close\r\n\r\n";
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write(rawHttp.getBytes(StandardCharsets.ISO_8859_1));
            out.write(payload);
            out.flush();
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
            String statusLine = reader.readLine();
            assertThat(statusLine).as("Untrusted Host header must be rejected with HTTP 421 Misdirected Request").contains(" 421 ");
        }

        // 4. Unsupported HTTP methods (GET / DELETE) in stateless Modern mode -> 405
        HttpResponse<String> getResp = HTTP.send(
            HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/mcp"))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", basicAuth())
                .header("Origin", "https://trusted.conformance.example")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
        assertThat(getResp.statusCode()).isEqualTo(405);

        HttpResponse<String> deleteResp = HTTP.send(
            HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/mcp"))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", basicAuth())
                .header("Origin", "https://trusted.conformance.example")
                .DELETE()
                .build(),
            HttpResponse.BodyHandlers.ofString());
        assertThat(deleteResp.statusCode()).isEqualTo(405);

        // 5a. Positive same-request control with Content-Type: application/json -> HTTP 200 with valid JSON-RPC result
        HttpResponse<String> validMediaType = postMcp(
            discoverBody, "application/json", "https://trusted.conformance.example",
            "application/json, text/event-stream", PROTOCOL_VERSION, "server/discover", null, true);
        assertThat(validMediaType.statusCode()).isEqualTo(200);
        JsonNode validJson = MAPPER.readTree(validMediaType.body());
        assertStrictTextNode(validJson.get("jsonrpc"), "jsonrpc", "2.0");
        assertStrictIntNode(validJson.get("id"), "id", 101);
        assertThat(validJson.has("error")).isFalse();
        assertThat(validJson.get("result")).isNotNull();
        assertThat(validJson.get("result").isObject()).isTrue();

        // 5b. Exact same request with non-JSON Content-Type: text/plain -> HTTP 415 Unsupported Media Type
        HttpResponse<String> badMediaType = postMcp(
            discoverBody, "text/plain", "https://trusted.conformance.example",
            "application/json, text/event-stream", PROTOCOL_VERSION, "server/discover", null, true);
        assertThat(badMediaType.statusCode()).isEqualTo(415);
    }

    private HttpResponse<String> list(String body, String type, String accept, String version) throws Exception {
        return postMcp(body, type, "https://trusted.conformance.example", accept, version, "tools/list", null, true);
    }

    @Test
    void rejectsMalformedMediaHeadersBeforeDispatch() throws Exception {
        for (String type : new String[] {null, "not-json", "application/json; charset=invalid-charset"}) {
            assertThat(list(LIST, type, ACCEPT, PROTOCOL_VERSION).statusCode()).as("type %s", type).isEqualTo(415);
        }
        for (String accept : List.of("bad-type", ACCEPT + ";q=bad")) {
            assertThat(list(LIST, "application/json", accept, PROTOCOL_VERSION).statusCode()).as(accept).isEqualTo(400);
        }
        assertThat(list(LIST, "application/json; charset=UTF-8", "*/*", PROTOCOL_VERSION).statusCode()).isEqualTo(200);
    }

    @Test
    void malformedVersionGetsBoundedMismatchError() throws Exception {
        String version = "invalid-private-version";
        var response = list(LIST, "application/json", ACCEPT, version);
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).doesNotContain(version);
        assertStrictJsonRpcErrorEnvelope(MAPPER.readTree(response.body()), 301, LITERAL_HEADER_MISMATCH, "MCP-Protocol-Version");
    }

    @Test
    void rejectsDeepNestingAndTrailingJsonWithoutPoisoningNextRequest(@Autowired ObjectMapper hostMapper) throws Exception {
        assertThat(hostMapper.isEnabled(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)).isFalse();
        String deep = LIST.replace(META, META + ",\"nested\":" + "[".repeat(1500) + "]".repeat(1500));
        for (String body : List.of(deep, LIST + " {}")) {
            var response = list(body, "application/json", ACCEPT, PROTOCOL_VERSION);
            assertThat(response.statusCode()).isEqualTo(400);
            assertStrictJsonRpcErrorEnvelope(MAPPER.readTree(response.body()), null, LITERAL_PARSE_ERROR, null);
        }
        assertThat(list(LIST, "application/json", ACCEPT, PROTOCOL_VERSION).statusCode()).isEqualTo(200);
    }

    @Test
    void chunkedBodyOneByteOverSdkLimitIsRejected() throws Exception {
        // Unknown length exercises the streaming limit even without a Content-Length header.
        byte[] bytes = new byte[16 * 1024 * 1024 + 1];
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
            .timeout(Duration.ofSeconds(20))
            .header("Authorization", basicAuth()).header("Content-Type", "application/json")
            .header("Accept", ACCEPT).header("Mcp-Method", "tools/list").header("MCP-Protocol-Version", PROTOCOL_VERSION)
            .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(bytes))).build();
        assertThat(HTTP.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(413);
    }

    @Test
    void jsonRpcErrorEnvelopesAndProtocolVersionRejectionConformance() throws Exception {
        String accept = "application/json, text/event-stream";
        String origin = "https://trusted.conformance.example";

        // 1. Malformed JSON -> HTTP 400 + JSON-RPC -32700 (PARSE_ERROR), no result field
        HttpResponse<String> parseErr = postMcp("{not-valid-json", origin, accept, PROTOCOL_VERSION, true);
        assertThat(parseErr.statusCode()).isEqualTo(400);
        assertStrictJsonRpcErrorEnvelope(MAPPER.readTree(parseErr.body()), null, LITERAL_PARSE_ERROR, null);

        // 2a. Missing Mcp-Method HTTP header -> HTTP 400 + -32020 (HEADER_MISMATCH)
        String toolsListBody = "{\"jsonrpc\":\"2.0\",\"id\":200,\"method\":\"tools/list\",\"params\":{" + META + "}}";
        HttpResponse<String> missingMethodHeader = postMcp(toolsListBody, origin, accept, PROTOCOL_VERSION, null, null, true);
        assertThat(missingMethodHeader.statusCode()).isEqualTo(400);
        assertStrictJsonRpcErrorEnvelope(MAPPER.readTree(missingMethodHeader.body()), 200, LITERAL_HEADER_MISMATCH, "Mcp-Method");

        // 2b. Valid Mcp-Method but missing MCP-Protocol-Version header -> HTTP 400 + -32020 (HEADER_MISMATCH)
        String toolsListBody2 = "{\"jsonrpc\":\"2.0\",\"id\":201,\"method\":\"tools/list\",\"params\":{" + META + "}}";
        HttpResponse<String> headerMismatch = postMcp(toolsListBody2, origin, accept, null, "tools/list", null, true);
        assertThat(headerMismatch.statusCode()).isEqualTo(400);
        assertStrictJsonRpcErrorEnvelope(
            MAPPER.readTree(headerMismatch.body()), 201, LITERAL_HEADER_MISMATCH, "MCP-Protocol-Version");

        // 2c. Missing Mcp-Name HTTP header on tools/call -> HTTP 400 + -32020 (HEADER_MISMATCH)
        String callMissingNameBody = "{\"jsonrpc\":\"2.0\",\"id\":206,\"method\":\"tools/call\","
            + "\"params\":{\"name\":\"fail_biz\",\"arguments\":{}, " + META + "}}";
        HttpResponse<String> missingNameResp = postMcp(
            callMissingNameBody, origin, accept, PROTOCOL_VERSION, "tools/call", null, true);
        assertThat(missingNameResp.statusCode()).isEqualTo(400);
        assertStrictJsonRpcErrorEnvelope(MAPPER.readTree(missingNameResp.body()), 206, LITERAL_HEADER_MISMATCH, "Mcp-Name");

        // 3. Unknown JSON-RPC method with matching Mcp-Method + protocol header -> HTTP 404 + -32601 (METHOD_NOT_FOUND)
        String unknownMethodBody = "{\"jsonrpc\":\"2.0\",\"id\":202,\"method\":\"nonexistent/method\",\"params\":{" + META + "}}";
        HttpResponse<String> methodErr = postMcp(unknownMethodBody, origin, accept, PROTOCOL_VERSION, "nonexistent/method", null, true);
        assertThat(methodErr.statusCode()).isEqualTo(404);
        assertStrictJsonRpcErrorEnvelope(MAPPER.readTree(methodErr.body()), 202, LITERAL_METHOD_NOT_FOUND, null);

        // 4. Unknown tool -> HTTP 400 + -32602 (INVALID_PARAMS), exact integral id
        String unknownToolBody = "{\"jsonrpc\":\"2.0\",\"id\":203,\"method\":\"tools/call\","
            + "\"params\":{\"name\":\"does_not_exist\",\"arguments\":{}, " + META + "}}";
        HttpResponse<String> toolErr = postMcp(unknownToolBody, origin, accept, PROTOCOL_VERSION, "tools/call", "does_not_exist", true);
        assertThat(toolErr.statusCode()).isEqualTo(400);
        assertStrictJsonRpcErrorEnvelope(MAPPER.readTree(toolErr.body()), 203, LITERAL_INVALID_PARAMS, null);

        // 5. Unsupported protocolVersion (header + _meta match but version unsupported) -> HTTP 400 + -32022
        String badVersionBody = "{\"jsonrpc\":\"2.0\",\"id\":204,\"method\":\"tools/list\","
            + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"1999-01-01\","
            + "\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
        HttpResponse<String> badVersionResp = postMcp(badVersionBody, origin, accept, "1999-01-01", "tools/list", null, true);
        assertThat(badVersionResp.statusCode()).isEqualTo(400);
        assertStrictJsonRpcErrorEnvelope(
            MAPPER.readTree(badVersionResp.body()), 204, LITERAL_UNSUPPORTED_PROTOCOL_VERSION, null);

        // 6. Business error tool -> HTTP 200 + strict boolean result.isError=true, no error field
        String bizErrBody = "{\"jsonrpc\":\"2.0\",\"id\":205,\"method\":\"tools/call\","
            + "\"params\":{\"name\":\"fail_biz\",\"arguments\":{}, " + META + "}}";
        HttpResponse<String> bizResp = postMcp(bizErrBody, origin, accept, PROTOCOL_VERSION, "tools/call", "fail_biz", true);
        assertThat(bizResp.statusCode()).isEqualTo(200);
        assertStrictJsonRpcToolResultEnvelope(MAPPER.readTree(bizResp.body()), 205, true, "INSUFFICIENT_QUOTA");
    }

    @Test
    void strictEnvelopeVerifierRejectsCoercedTypesOverflowNumbersWrongIdAndStringifiedBoolean() throws Exception {
        // Negative control 1: stringified id ("200") must be rejected (no string->int coercion)
        JsonNode stringId = MAPPER.readTree(
            "{\"jsonrpc\":\"2.0\",\"id\":\"200\",\"error\":{\"code\":-32020,\"message\":\"Mcp-Method\"}}");
        assertThatThrownBy(() -> assertStrictJsonRpcErrorEnvelope(stringId, 200, LITERAL_HEADER_MISMATCH, "Mcp-Method"))
            .isInstanceOf(AssertionError.class);

        // Negative control 2: stringified error.code ("-32020") must be rejected
        JsonNode stringCode = MAPPER.readTree(
            "{\"jsonrpc\":\"2.0\",\"id\":200,\"error\":{\"code\":\"-32020\",\"message\":\"Mcp-Method\"}}");
        assertThatThrownBy(() -> assertStrictJsonRpcErrorEnvelope(stringCode, 200, LITERAL_HEADER_MISMATCH, "Mcp-Method"))
            .isInstanceOf(AssertionError.class);

        // Negative control 3: 64-bit integer overflow ((1L << 32) + 200 wraps to 200 on intValue()) must be rejected
        long overflowId = (1L << 32) + 200L;
        JsonNode overflowIdNode = MAPPER.readTree(
            "{\"jsonrpc\":\"2.0\",\"id\":" + overflowId + ",\"error\":{\"code\":-32020,\"message\":\"Mcp-Method\"}}");
        assertThatThrownBy(() -> assertStrictJsonRpcErrorEnvelope(overflowIdNode, 200, LITERAL_HEADER_MISMATCH, "Mcp-Method"))
            .isInstanceOf(AssertionError.class);

        // Negative control 4: 64-bit integer overflow on error.code ((1L << 32) - 32020 wraps to -32020) must be rejected
        long overflowCode = (1L << 32) - 32020L;
        JsonNode overflowCodeNode = MAPPER.readTree(
            "{\"jsonrpc\":\"2.0\",\"id\":200,\"error\":{\"code\":" + overflowCode + ",\"message\":\"Mcp-Method\"}}");
        assertThatThrownBy(() -> assertStrictJsonRpcErrorEnvelope(overflowCodeNode, 200, LITERAL_HEADER_MISMATCH, "Mcp-Method"))
            .isInstanceOf(AssertionError.class);

        // Negative control 5: wrong id must be rejected
        JsonNode wrongId = MAPPER.readTree(
            "{\"jsonrpc\":\"2.0\",\"id\":999,\"error\":{\"code\":-32020,\"message\":\"Mcp-Method\"}}");
        assertThatThrownBy(() -> assertStrictJsonRpcErrorEnvelope(wrongId, 200, LITERAL_HEADER_MISMATCH, "Mcp-Method"))
            .isInstanceOf(AssertionError.class);

        // Negative control 6: stringified boolean "true" for result.isError must be rejected (no string->boolean coercion)
        JsonNode stringBool = MAPPER.readTree(
            "{\"jsonrpc\":\"2.0\",\"id\":205,\"result\":{\"isError\":\"true\",\"content\":[{\"type\":\"text\",\"text\":\"INSUFFICIENT_QUOTA\"}]}}");
        assertThatThrownBy(() -> assertStrictJsonRpcToolResultEnvelope(stringBool, 205, true, "INSUFFICIENT_QUOTA"))
            .isInstanceOf(AssertionError.class);
    }
}
