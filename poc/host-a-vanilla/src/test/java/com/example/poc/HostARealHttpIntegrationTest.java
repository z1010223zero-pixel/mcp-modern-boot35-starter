package com.example.poc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class HostARealHttpIntegrationTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final String META = "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
        + PROTOCOL_VERSION + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}";

    @LocalServerPort
    int port;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    HostAApplication.StreamGateRegistry gates;

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build();

    private String basicAuth() {
        return "Basic " + Base64.getEncoder().encodeToString("alice:secret".getBytes(StandardCharsets.UTF_8));
    }

    private HttpRequest buildMcpRequest(String method, String primitiveName, String body, boolean auth, String origin) {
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
        if (auth) {
            b.header("Authorization", basicAuth());
        }
        if (origin != null) {
            b.header("Origin", origin);
        }
        return b.build();
    }

    private HttpResponse<String> postMcp(String method, String primitiveName, String body, boolean auth, String origin) throws Exception {
        return http.send(buildMcpRequest(method, primitiveName, body, auth, origin), HttpResponse.BodyHandlers.ofString());
    }

    private void assertJsonRpcSuccessEnvelope(JsonNode root, int expectedId) {
        assertThat(root.path("jsonrpc").asText()).isEqualTo("2.0");
        assertThat(root.path("id").asInt()).isEqualTo(expectedId);
        assertThat(root.has("result")).isTrue();
        assertThat(root.has("error")).isFalse();
    }

    private void assertJsonRpcErrorEnvelope(JsonNode root, int expectedId, int expectedCode) {
        assertThat(root.path("jsonrpc").asText()).isEqualTo("2.0");
        assertThat(root.path("id").asInt()).isEqualTo(expectedId);
        assertThat(root.has("error")).isTrue();
        assertThat(root.has("result")).isFalse();
        assertThat(root.path("error").path("code").asInt()).isEqualTo(expectedCode);
    }

    private record SseFrame(String event, String data) {}

    private SseFrame readNextSseFrame(BufferedReader reader) throws Exception {
        String event = null;
        StringBuilder data = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isEmpty()) {
                if (event != null || data.length() > 0) {
                    return new SseFrame(event, data.toString());
                }
                continue;
            }
            if (line.startsWith("event:")) {
                event = line.substring("event:".length()).trim();
            } else if (line.startsWith("data:")) {
                if (data.length() > 0) {
                    data.append('\n');
                }
                data.append(line.substring("data:".length()).trim());
            }
        }
        if (event != null || data.length() > 0) {
            return new SseFrame(event, data.toString());
        }
        return null;
    }

    @Test
    void test1_securityBlocksUnauthenticated() throws Exception {
        String req = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\",\"params\":{" + META + "}}";
        HttpResponse<String> resp = postMcp("server/discover", null, req, false, null);
        assertThat(resp.statusCode()).isEqualTo(401);
    }

    @Test
    void test2_originValidatorBlocksUntrustedOrigin() throws Exception {
        String req = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"server/discover\",\"params\":{" + META + "}}";
        HttpResponse<String> resp = postMcp("server/discover", null, req, true, "https://evil.example");
        assertThat(resp.statusCode()).isEqualTo(403);
    }

    @Test
    void test3_serverDiscoverAndWhoamiJsonStrictProtocolAssertions() throws Exception {
        // DOT-001: parse JSON, assert supportedVersions contains 2026-07-28, id match, result/error exclusivity
        String discover = "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"server/discover\",\"params\":{" + META + "}}";
        HttpResponse<String> dResp = postMcp("server/discover", null, discover, true, "https://trusted.internal");
        assertThat(dResp.statusCode()).isEqualTo(200);
        assertThat(dResp.headers().firstValue("Content-Type").orElse("")).contains("application/json");

        JsonNode dRoot = objectMapper.readTree(dResp.body());
        assertJsonRpcSuccessEnvelope(dRoot, 3);
        List<String> versions = new ArrayList<>();
        dRoot.path("result").path("supportedVersions").forEach(n -> versions.add(n.asText()));
        assertThat(versions).contains(PROTOCOL_VERSION);
        assertThat(dRoot.path("result").path("_meta").path("io.modelcontextprotocol/serverInfo").path("name").asText())
            .isEqualTo("host-a-vanilla");

        String call = "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"whoami\",\"arguments\":{\"echo\":\"boot35\"}," + META + "}}";
        HttpResponse<String> cResp = postMcp("tools/call", "whoami", call, true, null);
        assertThat(cResp.statusCode()).isEqualTo(200);

        JsonNode cRoot = objectMapper.readTree(cResp.body());
        assertJsonRpcSuccessEnvelope(cRoot, 4);
        assertThat(cRoot.path("result").path("isError").asBoolean()).isFalse();
        assertThat(cRoot.path("result").path("content").get(0).path("text").asText())
            .isEqualTo("user=alice,echo=boot35");
    }

    @Test
    void test4_realTimeIncrementalSseStreamingProvenWithGateLatch() throws Exception {
        // DOT-002: prove first SSE progress frame arrives BEFORE server task is permitted to finish.
        // A buffered implementation would deadlock/timeout here because allowFinish is only triggered
        // AFTER the client reads and validates frame #1 from the live InputStream.
        String taskId = "sse-" + UUID.randomUUID();
        String progressToken = "tok-" + taskId;
        gates.registerTask(taskId);

        String call = """
            {"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"stream_gated","arguments":{"taskId":"%s","maxWaitMs":3000},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{},"progressToken":"%s"}}}
            """.formatted(taskId, PROTOCOL_VERSION, progressToken);

        ExecutorService readerExec = Executors.newSingleThreadExecutor();
        try {
            HttpResponse<InputStream> resp = http.send(
                buildMcpRequest("tools/call", "stream_gated", call, true, null),
                HttpResponse.BodyHandlers.ofInputStream()
            );
            assertThat(resp.statusCode()).isEqualTo(200);
            assertThat(resp.headers().firstValue("Content-Type").orElse("")).contains("text/event-stream");

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                // 1. Read frame 1 with strict deadline WHILE server is still blocked on allowFinish latch
                Future<SseFrame> f1Future = readerExec.submit(() -> readNextSseFrame(reader));
                SseFrame frame1 = f1Future.get(2, TimeUnit.SECONDS);
                assertThat(frame1).isNotNull();
                assertThat(frame1.event()).isEqualTo("message");

                JsonNode p1 = objectMapper.readTree(frame1.data());
                assertThat(p1.path("jsonrpc").asText()).isEqualTo("2.0");
                assertThat(p1.path("method").asText()).isEqualTo("notifications/progress");
                assertThat(p1.path("params").path("progressToken").asText()).isEqualTo(progressToken);
                assertThat(p1.path("params").path("progress").asDouble()).isEqualTo(1.0);
                assertThat(p1.path("params").path("total").asDouble()).isEqualTo(2.0);
                assertThat(p1.path("params").path("message").asText()).isEqualTo("step-1:" + taskId);

                // Verify server task has NOT completed yet (proves real-time streaming, not post-completion dump)
                assertThat(gates.awaitCompleted(taskId, 50)).isFalse();

                // 2. Release gate so server emits step-2 and final JSON-RPC result
                gates.allowFinish(taskId);

                SseFrame frame2 = readerExec.submit(() -> readNextSseFrame(reader)).get(2, TimeUnit.SECONDS);
                assertThat(frame2).isNotNull();
                JsonNode p2 = objectMapper.readTree(frame2.data());
                assertThat(p2.path("method").asText()).isEqualTo("notifications/progress");
                assertThat(p2.path("params").path("progressToken").asText()).isEqualTo(progressToken);
                assertThat(p2.path("params").path("progress").asDouble()).isEqualTo(2.0);
                assertThat(p2.path("params").path("message").asText()).isEqualTo("step-2:" + taskId);

                SseFrame finalFrame = readerExec.submit(() -> readNextSseFrame(reader)).get(2, TimeUnit.SECONDS);
                assertThat(finalFrame).isNotNull();
                JsonNode finalNode = objectMapper.readTree(finalFrame.data());
                assertJsonRpcSuccessEnvelope(finalNode, 5);
                assertThat(finalNode.path("result").path("isError").asBoolean()).isFalse();
                assertThat(finalNode.path("result").path("content").get(0).path("text").asText())
                    .isEqualTo("done:" + taskId);
            }
            assertThat(gates.awaitCompleted(taskId, 2000)).isTrue();
        } finally {
            gates.clear(taskId);
            readerExec.shutdownNow();
        }
    }

    @Test
    void test5_businessErrorVsJsonRpcProtocolErrorStrictCodeCheck() throws Exception {
        // DOT-001: business error returns HTTP 200 + result.isError=true (no JSON-RPC error object)
        String bizErr = "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\",\"params\":{\"name\":\"fail_biz\",\"arguments\":{}," + META + "}}";
        HttpResponse<String> bResp = postMcp("tools/call", "fail_biz", bizErr, true, null);
        assertThat(bResp.statusCode()).isEqualTo(200);
        JsonNode bRoot = objectMapper.readTree(bResp.body());
        assertJsonRpcSuccessEnvelope(bRoot, 6);
        assertThat(bRoot.path("result").path("isError").asBoolean()).isTrue();
        assertThat(bRoot.path("result").path("content").get(0).path("text").asText())
            .contains("INSUFFICIENT_BALANCE");

        // Unknown tool returns JSON-RPC protocol error with exact code -32602 and matching id
        String protoErr = "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"non_existent_tool\",\"arguments\":{}," + META + "}}";
        HttpResponse<String> pResp = postMcp("tools/call", "non_existent_tool", protoErr, true, null);
        assertThat(pResp.statusCode()).isEqualTo(400);
        JsonNode pRoot = objectMapper.readTree(pResp.body());
        assertJsonRpcErrorEnvelope(pRoot, 7, -32602);
        assertThat(pRoot.path("error").path("message").asText()).contains("non_existent_tool");
    }

    @Test
    void test6_clientDisconnectPreservesServerAvailabilityAndBoundedTaskCleanup() throws Exception {
        // DOT-003: separate client disconnect + subsequent availability + bounded server task completion/cleanup.
        // Does NOT claim automatic thread interruption on disconnect; verifies bounded completion via server latch.
        String taskId = "cancel-" + UUID.randomUUID();
        gates.registerTask(taskId);
        try {
            String slow = """
                {"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"stream_gated","arguments":{"taskId":"%s","maxWaitMs":400},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{},"progressToken":"tok-%s"}}}
                """.formatted(taskId, PROTOCOL_VERSION, taskId);

            CompletableFuture<HttpResponse<InputStream>> fut = http.sendAsync(
                buildMcpRequest("tools/call", "stream_gated", slow, true, null),
                HttpResponse.BodyHandlers.ofInputStream()
            );
            HttpResponse<InputStream> resp = fut.get(2, TimeUnit.SECONDS);
            // Close client stream immediately after first line arrives to simulate abrupt client disconnect
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                SseFrame first = readNextSseFrame(reader);
                assertThat(first).isNotNull();
            }

            // 1. Server stays immediately responsive for subsequent requests
            String ping = "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"whoami\",\"arguments\":{\"echo\":\"after-disconnect\"}," + META + "}}";
            HttpResponse<String> afterResp = postMcp("tools/call", "whoami", ping, true, null);
            assertThat(afterResp.statusCode()).isEqualTo(200);
            JsonNode afterRoot = objectMapper.readTree(afterResp.body());
            assertJsonRpcSuccessEnvelope(afterRoot, 9);
            assertThat(afterRoot.path("result").path("content").get(0).path("text").asText())
                .isEqualTo("user=alice,echo=after-disconnect");

            // 2. Disconnected task exits cleanly within its bounded timeout (no leaked/hung worker)
            assertThat(gates.awaitCompleted(taskId, 2000)).isTrue();
        } finally {
            gates.clear(taskId);
        }
    }
}
