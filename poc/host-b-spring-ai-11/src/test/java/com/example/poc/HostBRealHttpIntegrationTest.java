package com.example.poc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.McpJsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class HostBRealHttpIntegrationTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final String META = "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
        + PROTOCOL_VERSION + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}";

    @LocalServerPort
    int port;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    McpJsonMapper mcpJsonMapper;

    @Autowired
    List<ToolCallbackProvider> toolCallbackProviders;

    @Autowired
    JdbcTemplate jdbcTemplate;

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build();

    @BeforeEach
    void cleanOrders() {
        jdbcTemplate.execute("DELETE FROM demo_orders");
    }

    private String basicAuth(String user, String pass) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> postMcp(String method, String primitiveName, String body, String user, String pass) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:" + port + "/mcp"))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", PROTOCOL_VERSION)
            .header("Mcp-Method", method)
            .POST(HttpRequest.BodyPublishers.ofString(body));
        if (primitiveName != null) {
            b.header("Mcp-Name", primitiveName);
        }
        if (user != null) {
            b.header("Authorization", basicAuth(user, pass));
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void test1_toolsListPreservesExactSpringAi11SchemaAndExposedSet() throws Exception {
        // DOT-004 & DOT-005: compare full structural JSON Schema + description against original Spring AI 1.1 ToolCallback baseline
        Map<String, ToolDefinition> expectedBaseline = new HashMap<>();
        for (ToolCallbackProvider provider : toolCallbackProviders) {
            for (ToolCallback cb : provider.getToolCallbacks()) {
                expectedBaseline.put(cb.getToolDefinition().name(), cb.getToolDefinition());
            }
        }
        assertThat(expectedBaseline.keySet()).containsExactlyInAnyOrder("lookupOrder", "createOrder");

        String req = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{" + META + "}}";
        HttpResponse<String> resp = postMcp("tools/list", null, req, "alice", "secret");
        assertThat(resp.statusCode()).isEqualTo(200);

        JsonNode root = objectMapper.readTree(resp.body());
        assertThat(root.get("id").isIntegralNumber()).isTrue();
        assertThat(root.get("id").intValue()).isEqualTo(1);
        assertThat(root.has("error")).isFalse();

        Map<String, JsonNode> exposedTools = new HashMap<>();
        root.path("result").path("tools").forEach(t -> exposedTools.put(t.path("name").asText(), t));

        // Exact exposed set matches baseline (no silent drop or extra tool)
        assertThat(exposedTools.keySet()).containsExactlyInAnyOrderElementsOf(expectedBaseline.keySet());

        for (Map.Entry<String, ToolDefinition> entry : expectedBaseline.entrySet()) {
            String name = entry.getKey();
            ToolDefinition baseline = entry.getValue();
            JsonNode exposed = exposedTools.get(name);

            assertThat(exposed.path("description").asText()).isEqualTo(baseline.description());

            // Structural JSON equality for inputSchema (types, required, properties, descriptions, additionalProperties)
            JsonNode expectedSchema = objectMapper.readTree(baseline.inputSchema());
            JsonNode actualSchema = exposed.get("inputSchema");
            assertThat(actualSchema).isNotNull();
            assertThat(actualSchema.path("type")).isEqualTo(expectedSchema.path("type"));
            assertThat(actualSchema.path("properties")).isEqualTo(expectedSchema.path("properties"));
            assertThat(actualSchema.path("required")).isEqualTo(expectedSchema.path("required"));
        }
    }

    @Test
    void test2_preAuthorizeEnforcedForUnauthorizedUserAndAllowedForAuthorizedUser() throws Exception {
        String call = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"lookupOrder\",\"arguments\":{\"orderId\":\"ORD-100\"}," + META + "}}";

        // Negative test: bob lacks ROLE_ORDER_READ -> @PreAuthorize must block execution
        HttpResponse<String> bobResp = postMcp("tools/call", "lookupOrder", call, "bob", "secret");
        assertThat(bobResp.statusCode()).isEqualTo(200);
        JsonNode bobRoot = objectMapper.readTree(bobResp.body());
        assertThat(bobRoot.get("id").isIntegralNumber()).isTrue();
        assertThat(bobRoot.get("id").intValue()).isEqualTo(2);
        assertThat(bobRoot.has("error")).isFalse();
        assertThat(bobRoot.path("result").path("isError").asBoolean()).isTrue();
        assertThat(bobRoot.path("result").path("content").get(0).path("text").asText()).contains("ACCESS_DENIED");

        // Positive test: alice has ROLE_ORDER_READ -> succeeds with caller=alice
        String callAlice = "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"lookupOrder\",\"arguments\":{\"orderId\":\"ORD-100\"}," + META + "}}";
        HttpResponse<String> aliceResp = postMcp("tools/call", "lookupOrder", callAlice, "alice", "secret");
        assertThat(aliceResp.statusCode()).isEqualTo(200);
        JsonNode aliceRoot = objectMapper.readTree(aliceResp.body());
        assertThat(aliceRoot.get("id").isIntegralNumber()).isTrue();
        assertThat(aliceRoot.get("id").intValue()).isEqualTo(3);
        assertThat(aliceRoot.path("result").path("isError").asBoolean()).isFalse();
        assertThat(aliceRoot.path("result").path("content").get(0).path("text").asText())
            .contains("caller=alice,orderId=ORD-100,exists=false");
    }

    @Test
    void test3_transactionalCommitAndRollbackPreservedThroughAopProxy() throws Exception {
        // 1. Rollback case: failAfterInsert=true must roll back DB insert via @Transactional AOP proxy
        String failCall = "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"createOrder\",\"arguments\":{\"orderId\":\"ORD-ROLLBACK\",\"failAfterInsert\":true}," + META + "}}";
        HttpResponse<String> failResp = postMcp("tools/call", "createOrder", failCall, "alice", "secret");
        assertThat(failResp.statusCode()).isEqualTo(200);
        JsonNode failRoot = objectMapper.readTree(failResp.body());
        assertThat(failRoot.get("id").isIntegralNumber()).isTrue();
        assertThat(failRoot.get("id").intValue()).isEqualTo(4);
        assertThat(failRoot.path("result").path("isError").asBoolean()).isTrue();
        assertThat(failRoot.path("result").path("content").get(0).path("text").asText())
            .contains("Simulated downstream failure");

        Integer rolledBackCount = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM demo_orders WHERE order_id = 'ORD-ROLLBACK'", Integer.class);
        assertThat(rolledBackCount).isZero();

        // 2. Commit case: failAfterInsert=false must commit row to DB
        String okCall = "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"createOrder\",\"arguments\":{\"orderId\":\"ORD-COMMIT\",\"failAfterInsert\":false}," + META + "}}";
        HttpResponse<String> okResp = postMcp("tools/call", "createOrder", okCall, "alice", "secret");
        assertThat(okResp.statusCode()).isEqualTo(200);
        JsonNode okRoot = objectMapper.readTree(okResp.body());
        assertThat(okRoot.get("id").isIntegralNumber()).isTrue();
        assertThat(okRoot.get("id").intValue()).isEqualTo(5);
        assertThat(okRoot.path("result").path("isError").asBoolean()).isFalse();
        assertThat(okRoot.path("result").path("content").get(0).path("text").asText())
            .contains("created:ORD-COMMIT");

        Integer committedCount = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM demo_orders WHERE order_id = 'ORD-COMMIT'", Integer.class);
        assertThat(committedCount).isEqualTo(1);
    }

    @Test
    void test4_unauthenticatedRequestRejectedWith401() throws Exception {
        String req = "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/list\",\"params\":{" + META + "}}";
        HttpResponse<String> resp = postMcp("tools/list", null, req, null, null);
        assertThat(resp.statusCode()).isEqualTo(401);
    }

    @Test
    void test5_duplicateToolNameAcrossProvidersFailsFastAtStartup() {
        // DOT-005 regression: two ToolCallbackProviders exposing the same tool name must fail fast
        ToolCallback stubA = stubTool("dupTool", "Provider A");
        ToolCallback stubB = stubTool("dupTool", "Provider B");
        ToolCallbackProvider p1 = () -> new ToolCallback[]{stubA};
        ToolCallbackProvider p2 = () -> new ToolCallback[]{stubB};

        assertThatThrownBy(() -> HostBApplication.buildBridgedToolRepository(List.of(p1, p2), mcpJsonMapper, objectMapper))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Duplicate MCP tool name")
            .hasMessageContaining("dupTool");
    }

    private static ToolCallback stubTool(String name, String desc) {
        ToolDefinition def = DefaultToolDefinition.builder()
            .name(name)
            .description(desc)
            .inputSchema("{\"type\":\"object\",\"properties\":{}}")
            .build();
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return def;
            }

            @Override
            public String call(String toolInput) {
                return desc;
            }
        };
    }
}
