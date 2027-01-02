package com.example.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "spring.datasource.url=jdbc:h2:mem:ordersedge")
class OrderDemoSecurityAndValidationEdgeRealHttpTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final String VERSION = "2026-07-28";
    private static final String OPERATOR = "operator:operator-demo-pass";
    private static final String ANALYST = "analyst:analyst-demo-pass";
    private static final String INTERNAL = "TOOL_ERROR: internal execution failure";

    @LocalServerPort
    int port;

    private HttpRequest.Builder request(String path, String credentials) {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(15));
        if (credentials != null) {
            builder.header("Authorization", "Basic " + Base64.getEncoder()
                .encodeToString(credentials.getBytes(StandardCharsets.UTF_8)));
        }
        return builder;
    }

    private HttpResponse<String> send(HttpRequest.Builder builder) throws Exception {
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode call(String credentials, String name, Map<String, Object> args) throws Exception {
        var meta = Map.of("io.modelcontextprotocol/protocolVersion", VERSION,
            "io.modelcontextprotocol/clientCapabilities", Map.of());
        var params = Map.of("_meta", meta, "name", name, "arguments", args);
        var body = JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 1,
            "method", "tools/call", "params", params));
        var response = send(request("/mcp", credentials)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("Origin", "http://127.0.0.1:" + port)
            .header("MCP-Protocol-Version", VERSION)
            .header("Mcp-Method", "tools/call").header("Mcp-Name", name)
            .POST(HttpRequest.BodyPublishers.ofString(body)));
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).doesNotContain("PRIVATE-CANARY", "Exception", "stackTrace",
            "org.springframework", "INSERT INTO", "jdbc:", OPERATOR, ANALYST);
        return JSON.readTree(response.body()).required("result");
    }

    private JsonNode create(String id, String customer, long amount) throws Exception {
        return call(OPERATOR, "create_order",
            Map.of("orderId", id, "customerCode", customer, "amountCents", amount));
    }

    private void error(JsonNode result, String expected) {
        assertThat(result.required("isError").booleanValue()).isTrue();
        assertThat(result.required("content").size()).isEqualTo(1);
        assertThat(result.at("/content/0/text").textValue()).isEqualTo(expected);
    }

    private JsonNode orders() throws Exception {
        var response = send(request("/api/orders", ANALYST));
        assertThat(response.statusCode()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    @Test
    void invalidIdentifiersNeverReachStorageOrExport() throws Exception {
        var before = orders();
        for (String value : List.of("", "  ", "X\nY", "X\u007f", "X\u0085", "X".repeat(65))) {
            String reason = value.isBlank() ? " must not be blank" : " must be at most 64 characters without controls";
            error(call(ANALYST, "lookup_order", Map.of("orderId", value)), "BUSINESS_ERROR: orderId" + reason);
            error(create(value, "CUST", 1), "BUSINESS_ERROR: orderId" + reason);
            error(create("ORD-BAD", value, 1), "BUSINESS_ERROR: customerCode" + reason);
            if (!value.isBlank()) {
                error(call(ANALYST, "stream_order_export", Map.of("batchId", value)),
                    "BUSINESS_ERROR: batchId" + reason);
            }
        }
        assertThat(orders()).isEqualTo(before);
    }

    @Test
    void restLookupEnforcesTheSameLengthBoundary() throws Exception {
        String id = "A".repeat(64);
        assertThat(create(id, id, 1).required("isError").booleanValue()).isFalse();
        var found = send(request("/api/orders/" + id, ANALYST));
        assertThat(found.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(found.body()).required("customerCode").textValue()).isEqualTo(id);
        var invalid = send(request("/api/orders/" + id + "X", ANALYST));
        assertThat(invalid.statusCode()).isEqualTo(400);
        assertThat(JSON.readTree(invalid.body())).isEqualTo(JSON.valueToTree(Map.of(
            "error", "orderId must be at most 64 characters without controls")));
    }

    @Test
    void rollbackAndDuplicateKeyHaveDistinctPublicErrors() throws Exception {
        var before = orders();
        for (long amount : List.of(0L, -1L, Long.MIN_VALUE)) {
            error(create("ORD-ROLL", "PRIVATE-CANARY", amount), "BUSINESS_ERROR: amountCents must be positive");
        }
        error(create("ORD-1001", "PRIVATE-CANARY", 99), INTERNAL);
        assertThat(orders()).isEqualTo(before);
    }

    @Test
    void concurrentCreatesCommitOncePerKey() throws Exception {
        int before = orders().size();
        var start = new CyclicBarrier(8);
        var pool = Executors.newFixedThreadPool(8);
        try {
            var futures = IntStream.range(0, 8).mapToObj(i -> pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return create("ORD-RACE-" + (i % 4), "CUST", 42);
            })).toList();
            int successes = 0;
            for (var future : futures) {
                var result = future.get(20, TimeUnit.SECONDS);
                if (result.required("isError").booleanValue()) {
                    error(result, INTERNAL);
                } else {
                    successes++;
                }
            }
            assertThat(successes).isEqualTo(4);
        } finally {
            pool.shutdownNow();
        }
        assertThat(orders().size()).isEqualTo(before + 4);
        for (int i = 0; i < 4; i++) {
            String id = "ORD-RACE-" + i;
            var response = send(request("/api/orders/" + id, ANALYST));
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(JSON.readValue(response.body(), OrderRecord.class))
                .isEqualTo(new OrderRecord(id, "CUST", 42, "PENDING"));
        }
    }

    @Test
    void credentialsAreRequestScopedAndAuthorizationPrecedesValidation() throws Exception {
        var before = orders();
        for (String credentials : new String[] {null, "operator:invalid"}) {
            assertThat(send(request("/api/orders", credentials)).statusCode()).isEqualTo(401);
            assertThat(send(request("/mcp", credentials).POST(HttpRequest.BodyPublishers.noBody()))
                .statusCode()).isEqualTo(401);
        }
        for (String id : List.of("ORD-DENIED", "bad\nid")) {
            error(call(ANALYST, "create_order", Map.of("orderId", id, "customerCode", "X", "amountCents", 1)),
                "ACCESS_DENIED");
        }
        assertThat(orders()).isEqualTo(before);
    }

    @Test
    void wildcardAndExternalAddressesRequireBothDevelopmentFlagsOff() throws Exception {
        for (String host : new String[] {null, "::", "192.0.2.1", "2001:db8::1"}) {
            InetAddress address = host == null ? null : InetAddress.getByName(host);
            OrderDemoStartupGuard.validateBindAndCredentialBoundary(address, false, false);
            assertThatThrownBy(() -> OrderDemoStartupGuard.validateBindAndCredentialBoundary(address, true, false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("in-memory demo accounts");
            assertThatThrownBy(() -> OrderDemoStartupGuard.validateBindAndCredentialBoundary(address, false, true))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("allow-ephemeral-key=true");
        }
    }
}
