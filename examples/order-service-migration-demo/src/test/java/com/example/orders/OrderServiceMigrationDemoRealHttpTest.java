package com.example.orders;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * End-to-end real-HTTP integration tests for the realistic Spring Boot 3.5.16
 * Order Service migration demo (embedded Tomcat 10.1.55 + real JDK HttpClient +
 * official {@code McpClient.sync} / {@code HttpClientMcpTransport}).
 */
@SpringBootTest(
    classes = OrderMigrationDemoApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT
)
class OrderServiceMigrationDemoRealHttpTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build();

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObservationRegistry observationRegistry;

    @Autowired
    private McpJsonMapper mcpJsonMapper;

    @BeforeEach
    void resetDemoOrders() {
        jdbcTemplate.update("DELETE FROM orders WHERE order_id NOT IN ('ORD-1001', 'ORD-1002')");
    }

    @Test
    void existingRestEndpointsCoexistWithModernMcpAndEnforceHostSecurity() throws Exception {
        // Unauthenticated REST and MCP requests are rejected by host SecurityFilterChain
        HttpResponse<String> unauthRest = HTTP.send(
            HttpRequest.newBuilder(URI.create(baseUrl() + "/api/orders/ORD-1001"))
                .GET()
                .timeout(Duration.ofSeconds(5))
                .build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(unauthRest.statusCode()).isEqualTo(401);

        HttpResponse<String> unauthMcp = HTTP.send(
            HttpRequest.newBuilder(URI.create(mcpUrl()))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("Origin", originHeader())
                .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                .header("Mcp-Method", "server/discover")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\",\"params\":{}}"))
                .timeout(Duration.ofSeconds(5))
                .build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(unauthMcp.statusCode()).isEqualTo(401);

        // Authenticated analyst accesses existing REST endpoint cleanly
        HttpResponse<String> restResp = HTTP.send(
            HttpRequest.newBuilder(URI.create(baseUrl() + "/api/orders/ORD-1001"))
                .header("Authorization", basicAuth("analyst", "analyst-demo-pass"))
                .GET()
                .timeout(Duration.ofSeconds(5))
                .build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(restResp.statusCode()).isEqualTo(200);
        JsonNode order = MAPPER.readTree(restResp.body());
        assertStrictTextNode(order.get("orderId"), "ORD-1001", "orderId");
        assertStrictTextNode(order.get("customerCode"), "CUST-ACME", "customerCode");
        assertStrictIntNode(order.get("amountCents"), 12500, "amountCents");
        assertStrictTextNode(order.get("status"), "CONFIRMED", "status");
    }

    @Test
    void officialMcpClientInteropCoversDiscoveryBridgedToolsTransactionsSecurityAndSanitizedErrors() throws Exception {
        McpSyncClient operatorClient = createSyncClient("operator", "operator-demo-pass");
        McpSchema.DiscoverResult discover = operatorClient.discover();
        assertThat(discover.supportedVersions()).contains(PROTOCOL_VERSION);
        assertThat(discover.capabilities()).isNotNull();
        assertThat(discover.capabilities().tools()).isNotNull();

        McpSchema.ListToolsResult listed = operatorClient.listTools().list();
        Set<String> toolNames = listed.tools().stream()
            .map(McpSchema.Tool::name)
            .collect(Collectors.toSet());
        assertThat(toolNames).containsExactlyInAnyOrder(
            "lookup_order", "create_order", "audit_order_summary", "stream_order_export");

        // Bridged read tool
        McpSchema.CallToolResult lookup = operatorClient.tool("lookup_order")
            .arguments(Map.of("orderId", "ORD-1001"))
            .call();
        assertThat(lookup.isError()).isFalse();
        assertThat(extractSingleText(lookup)).contains("ORD-1001").contains("CUST-ACME");

        // Bridged transactional write tool commits and is immediately visible via existing REST API
        McpSchema.CallToolResult created = operatorClient.tool("create_order")
            .arguments(Map.of(
                "orderId", "ORD-2001",
                "customerCode", "CUST-NEW",
                "amountCents", 34500))
            .call();
        assertThat(created.isError()).isFalse();
        assertThat(extractSingleText(created)).contains("ORD-2001").contains("34500");

        HttpResponse<String> restVerify = HTTP.send(
            HttpRequest.newBuilder(URI.create(baseUrl() + "/api/orders/ORD-2001"))
                .header("Authorization", basicAuth("analyst", "analyst-demo-pass"))
                .GET()
                .timeout(Duration.ofSeconds(5))
                .build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(restVerify.statusCode()).isEqualTo(200);
        JsonNode createdRest = MAPPER.readTree(restVerify.body());
        assertStrictTextNode(createdRest.get("orderId"), "ORD-2001", "orderId");
        assertStrictTextNode(createdRest.get("customerCode"), "CUST-NEW", "customerCode");
        assertStrictIntNode(createdRest.get("amountCents"), 34500, "amountCents");

        // Business validation failure rolls back @Transactional insert and returns allowlisted BUSINESS_ERROR
        McpSchema.CallToolResult rollbackResult = operatorClient.tool("create_order")
            .arguments(Map.of(
                "orderId", "ORD-ROLLBACK",
                "customerCode", "CUST-BAD",
                "amountCents", -50))
            .call();
        assertThat(rollbackResult.isError()).isTrue();
        assertThat(extractSingleText(rollbackResult)).isEqualTo("BUSINESS_ERROR: amountCents must be positive");
        Integer rollbackRows = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM orders WHERE order_id = ?", Integer.class, "ORD-ROLLBACK");
        assertThat(rollbackRows).isZero();

        // Read-only analyst can call lookup_order, but is rejected by @PreAuthorize on create_order
        McpSyncClient analystClient = createSyncClient("analyst", "analyst-demo-pass");
        McpSchema.CallToolResult readOk = analystClient.tool("lookup_order")
            .arguments(Map.of("orderId", "ORD-1002"))
            .call();
        assertThat(readOk.isError()).isFalse();
        assertThat(extractSingleText(readOk)).contains("ORD-1002").contains("CUST-GLOBEX");

        McpSchema.CallToolResult denied = analystClient.tool("create_order")
            .arguments(Map.of(
                "orderId", "ORD-DENIED",
                "customerCode", "CUST-DENIED",
                "amountCents", 100))
            .call();
        assertThat(denied.isError()).isTrue();
        assertThat(extractSingleText(denied)).isEqualTo("ACCESS_DENIED");
        Integer deniedRows = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM orders WHERE order_id = ?", Integer.class, "ORD-DENIED");
        assertThat(deniedRows).isZero();
    }

    @Test
    void nativeModernGuardedAsyncAndSseStreamingToolsWorkViaOfficialClient() {
        McpSyncClient operatorClient = createSyncClient("operator", "operator-demo-pass");

        // 1. Guarded async worker propagates SecurityContext for @PreAuthorize("hasRole('ORDER_WRITE')")
        McpSchema.CallToolResult auditOk = operatorClient.tool("audit_order_summary")
            .arguments(Map.of())
            .call();
        assertThat(auditOk.isError()).isFalse();
        assertThat(extractSingleText(auditOk)).isEqualTo("audit_summary:principal=operator,total_orders=2");

        McpSyncClient analystClient = createSyncClient("analyst", "analyst-demo-pass");
        McpSchema.CallToolResult auditDenied = analystClient.tool("audit_order_summary")
            .arguments(Map.of())
            .call();
        assertThat(auditDenied.isError()).isTrue();
        assertThat(extractSingleText(auditDenied)).isEqualTo("ACCESS_DENIED");

        // 2. Native Modern SSE streaming tool emits real-time progress notifications
        List<String> progressMessages = new CopyOnWriteArrayList<>();
        McpSchema.CallToolResult streamed = operatorClient.tool("stream_order_export")
            .arguments(Map.of("batchId", "B-42"))
            .progress(p -> progressMessages.add(p.message()))
            .call();
        assertThat(streamed.isError()).isFalse();
        assertThat(extractSingleText(streamed))
            .isEqualTo("export_done:batch=B-42,principal=operator,total_orders=2");
        assertThat(progressMessages)
            .containsExactly("collected-2-orders:B-42", "export-ready:B-42");
    }

    @Test
    void micrometerObservationsRecordAllowlistedTagsWithoutLeakingSecretsOrArguments() throws Exception {
        List<Observation.Context> completed = new CopyOnWriteArrayList<>();
        ObservationHandler<Observation.Context> recorder = new ObservationHandler<>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                String name = context.getName();
                return name != null && name.startsWith("mcp.modern.server.");
            }

            @Override
            public void onStop(Observation.Context context) {
                completed.add(context);
            }
        };
        observationRegistry.observationConfig().observationHandler(recorder);

        String canaryOrderId = "ORD-CANARY-SECRET-999";
        String body = "{\"jsonrpc\":\"2.0\",\"id\":77,\"method\":\"tools/call\","
            + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"" + PROTOCOL_VERSION
            + "\",\"io.modelcontextprotocol/clientCapabilities\":{}},"
            + "\"name\":\"lookup_order\",\"arguments\":{\"orderId\":\"" + canaryOrderId + "\"}}}";
        HttpResponse<String> resp = HTTP.send(
            HttpRequest.newBuilder(URI.create(mcpUrl()))
                .header("Authorization", basicAuth("operator", "operator-demo-pass"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("Origin", originHeader())
                .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                .header("Mcp-Method", "tools/call")
                .header("Mcp-Name", "lookup_order")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .timeout(Duration.ofSeconds(5))
                .build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(resp.statusCode()).isEqualTo(200);
        JsonNode envelope = MAPPER.readTree(resp.body());
        assertStrictTextNode(envelope.get("jsonrpc"), "2.0", "jsonrpc");
        assertStrictIntNode(envelope.get("id"), 77, "id");
        assertThat(envelope.get("error")).isNull();
        JsonNode result = envelope.get("result");
        assertThat(result).isNotNull();
        assertThat(result.get("isError").isBoolean()).isTrue();
        assertThat(result.get("isError").booleanValue()).isTrue();
        assertStrictTextNode(
            result.get("content").get(0).get("text"),
            "BUSINESS_ERROR: Order not found: " + canaryOrderId,
            "result.content[0].text");

        assertThat(completed)
            .extracting(Observation.Context::getName)
            .contains("mcp.modern.server.request", "mcp.modern.server.tool");

        for (Observation.Context ctx : completed) {
            String serialized = ctx.getName() + "|" + ctx.getContextualName() + "|"
                + ctx.getLowCardinalityKeyValues() + "|" + ctx.getHighCardinalityKeyValues() + "|"
                + (ctx.getError() != null ? ctx.getError().toString() : "");
            assertThat(serialized).doesNotContain(canaryOrderId);
            assertThat(serialized).doesNotContain("operator-demo-pass");
        }
    }

    private McpSyncClient createSyncClient(String username, String password) {
        HttpClientMcpTransport transport = HttpClientMcpTransport.builder(mcpUrl())
            .jsonMapper(mcpJsonMapper)
            .connectTimeout(Duration.ofSeconds(5))
            .requestCustomizer(McpHttpRequestCustomizer.fromSync((req, headers, ctx) -> {
                headers.set("Authorization", basicAuth(username, password));
                headers.set("Origin", originHeader());
            }))
            .build();
        return McpClient.sync(transport)
            .clientInfo(McpSchema.Implementation.builder("order-demo-client", "1.0.0").build())
            .jsonMapper(mcpJsonMapper)
            .roundTimeout(Duration.ofSeconds(5))
            .callTimeout(Duration.ofSeconds(10))
            .build();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    private String mcpUrl() {
        return baseUrl() + "/mcp";
    }

    private String originHeader() {
        return "http://127.0.0.1:" + port;
    }

    private static String basicAuth(String user, String pass) {
        String encoded = Base64.getEncoder()
            .encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
        return "Basic " + encoded;
    }

    private static String extractSingleText(McpSchema.CallToolResult result) {
        assertThat(result.content()).hasSize(1);
        assertThat(result.content().get(0)).isInstanceOf(McpSchema.TextContent.class);
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    private static void assertStrictIntNode(JsonNode node, int expected, String field) {
        assertThat(node).as(field + " must be present").isNotNull();
        assertThat(node.isIntegralNumber()).as(field + " must be integral JSON number").isTrue();
        assertThat(node.canConvertToInt()).as(field + " must fit 32-bit int").isTrue();
        assertThat(node.intValue()).as(field + " exact int value").isEqualTo(expected);
    }

    private static void assertStrictTextNode(JsonNode node, String expected, String field) {
        assertThat(node).as(field + " must be present").isNotNull();
        assertThat(node.isTextual()).as(field + " must be JSON string").isTrue();
        assertThat(node.textValue()).as(field + " exact string value").isEqualTo(expected);
    }
}
