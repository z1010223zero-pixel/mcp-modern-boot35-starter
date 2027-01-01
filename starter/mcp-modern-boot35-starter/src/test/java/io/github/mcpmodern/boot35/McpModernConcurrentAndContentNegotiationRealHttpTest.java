package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.mcpmodern.boot35.McpModernConcurrentMultiSseRealHttpTest.MultiSseGateController;
import io.github.mcpmodern.boot35.McpModernConcurrentMultiSseRealHttpTest.MultiSseHostApp;
import io.github.mcpmodern.boot35.McpModernStarterMultiNodeAndShutdownRealHttpTest.MrtrInvocationAudit;
import io.github.mcpmodern.boot35.McpModernStarterMultiNodeAndShutdownRealHttpTest.StarterMrtrNodeApp;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.github.mcpmodern.boot35.McpModernStarterMultiNodeAndShutdownRealHttpTest.assertInvalidRequestStateRejection;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(classes = McpModernConcurrentAndContentNegotiationRealHttpTest.Host.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "mcp.modern.server.state.hmac-secret=0123456789abcdef0123456789abcdef",
        "mcp.modern.server.streaming.max-concurrency=4"
    })
class McpModernConcurrentAndContentNegotiationRealHttpTest {
    private static final String VERSION = "2026-07-28";
    private static final String WEIGHTED = "text/event-stream, application/json;q=0.9";
    private static final String JSON = "application/json";
    private static final String NORTH = "north/alice";
    private static final String SOUTH = "south/alice";
    private static final String BOB = "north/bob";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @Configuration
    static class Host extends MultiSseHostApp {
        @Bean
        @Override
        UserDetailsService userDetailsService() {
            var users = new InMemoryUserDetailsManager();
            for (String name : List.of(NORTH, SOUTH, BOB)) {
                users.createUser(User.withUsername(name).password("{noop}secret").roles("USER").build());
            }
            return users;
        }

        @Bean
        MrtrInvocationAudit audit() {
            return new MrtrInvocationAudit();
        }

        @Bean
        McpSyncTool confirm(McpJsonMapper mapper, MrtrInvocationAudit audit) {
            return new StarterMrtrNodeApp().mrtrConfirmTool(mapper, audit, "matrix");
        }
    }

    @LocalServerPort int port;
    @Autowired MultiSseGateController gates;
    @Autowired McpSyncStreamingGuard guard;
    @Autowired MrtrInvocationAudit audit;

    private HttpRequest.Builder request(String user, String tool, String accept, String type) {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
            .timeout(Duration.ofSeconds(20))
            .header("Authorization", "Basic " + Base64.getEncoder().encodeToString((user + ":secret").getBytes(UTF_8)))
            .header("Accept", accept).header("Content-Type", type).header("MCP-Protocol-Version", VERSION)
            .header("Mcp-Method", tool == null ? "tools/list" : "tools/call");
        return tool == null ? builder : builder.header("Mcp-Name", tool);
    }

    private static ObjectNode rpc(int id, String tool) {
        var root = MAPPER.createObjectNode().put("jsonrpc", "2.0").put("id", id)
            .put("method", tool == null ? "tools/list" : "tools/call");
        var params = root.putObject("params");
        if (tool != null) params.put("name", tool);
        params.putObject("_meta").put("io.modelcontextprotocol/protocolVersion", VERSION)
            .putObject("io.modelcontextprotocol/clientCapabilities").putObject("elicitation").putObject("form");
        return root;
    }

    private static JsonNode result(HttpResponse<String> response, int id) throws Exception {
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith(JSON);
        var root = MAPPER.readTree(response.body());
        assertThat(root.path("jsonrpc").textValue()).isEqualTo("2.0");
        assertThat(root.path("id")).isEqualTo(MAPPER.getNodeFactory().numberNode(id));
        assertThat(root.has("error")).isFalse();
        return root.required("result");
    }

    @ParameterizedTest
    @ValueSource(strings = {WEIGHTED, "*/*"})
    void negotiatesJsonForChunkedUtf8(String accept) throws Exception {
        // Put the first byte of a valid multibyte character at the end of a 4 KiB validation buffer.
        var root = rpc(1, null);
        root.withObject("/params/_meta").put("label", "#");
        String payload = root.toString();
        byte[] bytes = payload.replace("#", "x".repeat(4095 - payload.indexOf('#')) + "猫").getBytes(UTF_8);
        var body = BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(bytes));
        assertThat(body.contentLength()).isEqualTo(-1);
        var req = request(NORTH, null, accept, JSON + "; charset=UTF-8").POST(body).build();
        assertThat(result(HTTP.send(req, BodyHandlers.ofString()), 1).path("tools").size()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid-charset", "ISO-8859-1"})
    void rejectsInvalidJsonCharset(String charset) throws Exception {
        var req = request(NORTH, null, WEIGHTED, JSON + "; charset=" + charset)
            .POST(BodyPublishers.ofString(rpc(1, null).toString())).build();
        assertThat(HTTP.send(req, BodyHandlers.ofString()).statusCode()).isEqualTo(415);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PUT", "PATCH", "HEAD", "OPTIONS"})
    void rejectsUnsupportedMethods(String method) throws Exception {
        var req = request(NORTH, null, WEIGHTED, JSON).method(method, BodyPublishers.noBody()).build();
        var response = HTTP.send(req, BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(405);
        assertThat(response.headers().firstValue("Allow")).contains("POST");
        if (method.equals("HEAD")) assertThat(response.body()).isEmpty();
    }

    @Test
    void rejectsEmptyBody() throws Exception {
        var req = request(NORTH, null, WEIGHTED, JSON).POST(BodyPublishers.noBody()).build();
        assertThat(HTTP.send(req, BodyHandlers.ofString()).statusCode()).isEqualTo(400);
    }

    @Test
    void rejectsInvalidUtf8InsideOtherwiseValidStringBeforeDispatch() throws Exception {
        var root = confirm(2, null);
        root.withObject("/params/arguments").put("orderId", "#");
        String payload = root.toString();
        byte[] bytes = payload.getBytes(UTF_8);
        bytes[payload.indexOf('#')] = (byte) 0xff;
        int before = audit.round1Invocations.get();
        var req = request(NORTH, "mrtr_confirm", WEIGHTED, JSON).POST(BodyPublishers.ofByteArray(bytes)).build();
        assertThat(HTTP.send(req, BodyHandlers.ofString()).statusCode()).isEqualTo(400);
        assertThat(audit.round1Invocations.get()).isEqualTo(before);
    }

    @Test
    void rejectsOversizedContentLengthBeforeUpload() throws Exception {
        // Send headers only so a large upload cannot race Tomcat closing the connection after 413.
        try (var socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            String auth = Base64.getEncoder().encodeToString((NORTH + ":secret").getBytes(UTF_8));
            String headers = "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nAuthorization: Basic " + auth
                + "\r\nContent-Type: application/json\r\nAccept: */*\r\nMcp-Method: tools/list\r\nMCP-Protocol-Version: "
                + VERSION + "\r\nContent-Length: " + (16 * 1024 * 1024 + 1) + "\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(headers.getBytes(UTF_8));
            var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), UTF_8));
            assertThat(reader.readLine()).startsWith("HTTP/1.1 413 ");
        }
    }

    private static ObjectNode confirm(int id, String token) {
        var root = rpc(id, "mrtr_confirm");
        var params = root.withObject("/params");
        params.putObject("arguments").put("orderId", "order-" + id);
        if (token != null) {
            params.put("requestState", token).putObject("inputResponses").putObject("confirm")
                .put("action", "accept").putObject("content").put("approved", true);
        }
        return root;
    }

    private CompletableFuture<HttpResponse<String>> call(String user, int id, String token) {
        var req = request(user, "mrtr_confirm", WEIGHTED, JSON)
            .POST(BodyPublishers.ofString(confirm(id, token).toString())).build();
        return HTTP.sendAsync(req, BodyHandlers.ofString());
    }

    private static String suspended(CompletableFuture<HttpResponse<String>> call, int id) throws Exception {
        var pending = result(call.get(5, TimeUnit.SECONDS), id);
        assertThat(pending.path("inputRequests").has("confirm")).isTrue();
        String token = pending.path("requestState").textValue();
        assertThat(token).isNotBlank();
        return token;
    }

    private static void rejected(CompletableFuture<HttpResponse<String>> call, int id) throws Exception {
        var response = call.get(5, TimeUnit.SECONDS);
        assertInvalidRequestStateRejection(MAPPER, response.statusCode(),
            response.headers().firstValue("Content-Type").orElse(""), response.body(), id);
    }

    private static void resumed(CompletableFuture<HttpResponse<String>> call, int id, String user, int order)
            throws Exception {
        var completed = result(call.get(5, TimeUnit.SECONDS), id);
        assertThat(completed.path("isError").booleanValue()).isFalse();
        assertThat(completed.at("/content/0/text").textValue()).isEqualTo(
            "resumedBy=matrix,principal=" + user + ",state=order=order-" + order
                + ";origin=matrix,action=ACCEPT,approved=true");
    }

    private CompletableFuture<HttpResponse<String>> stream(String user, int id, String accept) {
        var root = rpc(id, "concurrent_stream");
        root.withObject("/params/arguments").put("batch", "matrix").put("streamId", "s" + id);
        root.withObject("/params/_meta").put("progressToken", "token-" + id);
        var req = request(user, "concurrent_stream", accept, JSON)
            .POST(BodyPublishers.ofString(root.toString())).build();
        return HTTP.sendAsync(req, BodyHandlers.ofString());
    }

    private static void transcript(CompletableFuture<HttpResponse<String>> stream, int id, String user)
            throws Exception {
        var response = stream.get(5, TimeUnit.SECONDS);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
        var frames = response.body().lines().filter(line -> line.startsWith("data:"))
            .map(line -> line.substring(5).trim()).toList();
        assertThat(frames).hasSize(3);
        for (int step = 1; step <= 2; step++) {
            var progress = MAPPER.readTree(frames.get(step - 1));
            assertThat(progress.path("method").textValue()).isEqualTo("notifications/progress");
            assertThat(progress.at("/params/progressToken").textValue()).isEqualTo("token-" + id);
            assertThat(progress.at("/params/message").textValue()).isEqualTo("step-" + step + ":s" + id + ":" + user);
        }
        var done = MAPPER.readTree(frames.get(2));
        assertThat(done.path("id").intValue()).isEqualTo(id);
        assertThat(done.at("/result/content/0/text").textValue()).isEqualTo("done:s" + id + ":" + user);
    }

    @Test
    void interleavesSuspendsResumesAndPrincipalSwapsWhileTwoStreamsAreGated() throws Exception {
        gates.resetBatch("matrix");
        var northStream = stream(NORTH, 10, WEIGHTED);
        var southStream = stream(SOUTH, 11, "*/*");
        try {
            await().atMost(Duration.ofSeconds(5)).until(() -> gates.maxObservedConcurrency("matrix") == 2);
            var north = call(NORTH, 20, null);
            var south = call(SOUTH, 21, null);
            String northToken = suspended(north, 20);
            String southToken = suspended(south, 21);

            // Resume one order while suspending another and trying the same state under two wrong identities.
            var bob = call(BOB, 22, null);
            var wrongTenant = call(SOUTH, 23, northToken);
            var wrongPrincipal = call(BOB, 24, northToken);
            var southResume = call(SOUTH, 25, southToken);
            String bobToken = suspended(bob, 22);
            assertThat(List.of(northToken, southToken, bobToken)).doesNotHaveDuplicates();
            rejected(wrongTenant, 23);
            rejected(wrongPrincipal, 24);
            resumed(southResume, 25, SOUTH, 21);
            assertThat(guard.getActiveCount()).isEqualTo(2);

            gates.releaseStream("matrix", "s11");
            transcript(southStream, 11, SOUTH);
            var bobResume = call(BOB, 26, bobToken);
            var northResume = call(NORTH, 27, northToken);
            resumed(northResume, 27, NORTH, 20);
            resumed(bobResume, 26, BOB, 22);
            assertThat(audit.round1Invocations.get()).isEqualTo(3);
            assertThat(audit.resumeInvocations.get()).isEqualTo(3);
            assertThat(audit.resumedRecords).containsExactlyInAnyOrder(
                NORTH + ":order=order-20;origin=matrix", SOUTH + ":order=order-21;origin=matrix",
                BOB + ":order=order-22;origin=matrix");
            assertThat(guard.getActiveCount()).isOne();
            gates.releaseStream("matrix", "s10");
            transcript(northStream, 10, NORTH);
            await().atMost(Duration.ofSeconds(3)).until(() -> guard.getActiveCount() == 0);
        } finally {
            gates.releaseAll("matrix");
        }
    }
}
