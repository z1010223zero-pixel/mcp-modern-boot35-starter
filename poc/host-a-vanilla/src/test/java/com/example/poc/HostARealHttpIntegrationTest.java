package com.example.poc;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class HostARealHttpIntegrationTest {

    private static final String META = "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\",\"io.modelcontextprotocol/clientCapabilities\":{}}";

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build();

    private String basicAuth() {
        return "Basic " + Base64.getEncoder().encodeToString("alice:secret".getBytes(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> postMcp(String method, String primitiveName, String body, boolean auth, String origin) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:" + port + "/mcp"))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", "2026-07-28")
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
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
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
    void test3_serverDiscoverAndWhoamiJson() throws Exception {
        String discover = "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"server/discover\",\"params\":{" + META + "}}";
        HttpResponse<String> dResp = postMcp("server/discover", null, discover, true, "https://trusted.internal");
        assertThat(dResp.statusCode()).isEqualTo(200);
        assertThat(dResp.body()).contains("host-a-vanilla");

        String call = "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"whoami\",\"arguments\":{\"echo\":\"boot35\"}," + META + "}}";
        HttpResponse<String> cResp = postMcp("tools/call", "whoami", call, true, null);
        assertThat(cResp.statusCode()).isEqualTo(200);
        assertThat(cResp.body()).contains("user=alice,echo=boot35");
    }

    @Test
    void test4_sseProgressStreamingOnTomcat101() throws Exception {
        String call = """
            {"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"stream_progress","arguments":{"steps":3},"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{},"progressToken":"tok-1"}}}
            """;
        HttpResponse<String> resp = postMcp("tools/call", "stream_progress", call, true, null);
        String ct = resp.headers().firstValue("Content-Type").orElse("");
        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(ct).contains("text/event-stream");
        assertThat(resp.body()).contains("step-1").contains("step-3").contains("done-3");
    }

    @Test
    void test5_businessErrorVsJsonRpcProtocolError() throws Exception {
        String bizErr = "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\",\"params\":{\"name\":\"fail_biz\",\"arguments\":{}," + META + "}}";
        HttpResponse<String> bResp = postMcp("tools/call", "fail_biz", bizErr, true, null);
        assertThat(bResp.statusCode()).isEqualTo(200);
        assertThat(bResp.body()).contains("\"isError\":true").contains("INSUFFICIENT_BALANCE");

        String protoErr = "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"non_existent_tool\",\"arguments\":{}," + META + "}}";
        HttpResponse<String> pResp = postMcp("tools/call", "non_existent_tool", protoErr, true, null);
        assertThat(pResp.body()).contains("\"error\"");
    }

    @Test
    void test6_clientCancelDuringSseDoesNotHangServer() throws Exception {
        String slow = """
            {"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"stream_progress","arguments":{"steps":30},"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{},"progressToken":"tok-cancel"}}}
            """;
        HttpRequest req = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:" + port + "/mcp"))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", "2026-07-28")
            .header("Mcp-Method", "tools/call")
            .header("Mcp-Name", "stream_progress")
            .header("Authorization", basicAuth())
            .POST(HttpRequest.BodyPublishers.ofString(slow))
            .build();
        CompletableFuture<HttpResponse<String>> fut = http.sendAsync(req, HttpResponse.BodyHandlers.ofString());
        Thread.sleep(200);
        boolean cancelled = fut.cancel(true);
        assertThat(cancelled).isTrue();

        String ping = "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"whoami\",\"arguments\":{\"echo\":\"after-cancel\"}," + META + "}}";
        HttpResponse<String> afterResp = postMcp("tools/call", "whoami", ping, true, null);
        assertThat(afterResp.statusCode()).isEqualTo(200);
        assertThat(afterResp.body()).contains("after-cancel");
    }
}
