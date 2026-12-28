package com.example.poc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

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
    void test1_toolsListPreservesSpringAi11Schema() throws Exception {
        String req = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{" + META + "}}";
        HttpResponse<String> resp = postMcp("tools/list", null, req, "alice", "secret");
        assertThat(resp.statusCode()).isEqualTo(200);

        JsonNode root = objectMapper.readTree(resp.body());
        assertThat(root.path("id").asInt()).isEqualTo(1);
        assertThat(root.has("error")).isFalse();

        Map<String, JsonNode> toolsByName = new HashMap<>();
        root.path("result").path("tools").forEach(t -> toolsByName.put(t.path("name").asText(), t));

        assertThat(toolsByName).containsKeys("lookupOrder", "createOrder");
        assertThat(toolsByName.get("lookupOrder").path("inputSchema").path("properties").has("orderId")).isTrue();
        assertThat(toolsByName.get("createOrder").path("inputSchema").path("properties").has("orderId")).isTrue();
        assertThat(toolsByName.get("createOrder").path("inputSchema").path("properties").has("failAfterInsert")).isTrue();
    }

    @Test
    void test2_preAuthorizeEnforcedForUnauthorizedUserAndAllowedForAuthorizedUser() throws Exception {
        String call = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"lookupOrder\",\"arguments\":{\"orderId\":\"ORD-100\"}," + META + "}}";

        // Negative test: bob lacks ROLE_ORDER_READ -> @PreAuthorize must block execution
        HttpResponse<String> bobResp = postMcp("tools/call", "lookupOrder", call, "bob", "secret");
        assertThat(bobResp.statusCode()).isEqualTo(200);
        JsonNode bobRoot = objectMapper.readTree(bobResp.body());
        assertThat(bobRoot.path("id").asInt()).isEqualTo(2);
        assertThat(bobRoot.has("error")).isFalse();
        assertThat(bobRoot.path("result").path("isError").asBoolean()).isTrue();
        assertThat(bobRoot.path("result").path("content").get(0).path("text").asText()).contains("ACCESS_DENIED");

        // Positive test: alice has ROLE_ORDER_READ -> succeeds with caller=alice
        String callAlice = "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"lookupOrder\",\"arguments\":{\"orderId\":\"ORD-100\"}," + META + "}}";
        HttpResponse<String> aliceResp = postMcp("tools/call", "lookupOrder", callAlice, "alice", "secret");
        assertThat(aliceResp.statusCode()).isEqualTo(200);
        JsonNode aliceRoot = objectMapper.readTree(aliceResp.body());
        assertThat(aliceRoot.path("id").asInt()).isEqualTo(3);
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
        assertThat(failRoot.path("id").asInt()).isEqualTo(4);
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
        assertThat(okRoot.path("id").asInt()).isEqualTo(5);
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
}
