package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.method.MethodToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;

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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class McpModernSpringAiBridgeEdgeRealHttpTest {
    private static final String VERSION = "2026-07-28";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private ServletWebServerApplicationContext app;
    private URI endpoint;

    enum Priority { LOW, HIGH }
    record Item(String sku, Priority priority) {}
    record Batch(Map<String, List<Item>> groups) {}

    public static class EdgeTools {
        private final JdbcTemplate jdbc;
        private final CyclicBarrier inserted = new CyclicBarrier(2);

        EdgeTools(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Tool(name = "   ", description = "   ")
        public String inspectBatch(Batch batch, @Nullable String note,
                @ToolParam(required = false) Integer limit) {
            Item item = batch.groups().get("west").get(0);
            return item.sku() + ":" + item.priority().name() + ":" + note + ":" + limit;
        }

        @Tool(name = "json_writer")
        @PreAuthorize("hasRole('ORDER_WRITE')")
        public String jsonWriter() {
            return SecurityContextHolder.getContext().getAuthentication().getName();
        }

        @Tool(name = "sse_writer")
        @PreAuthorize("hasRole('ORDER_WRITE')")
        public String sseWriter() {
            return SecurityContextHolder.getContext().getAuthentication().getName();
        }

        @Tool
        @Transactional
        public String reserve(String sku, boolean fail) throws Exception {
            jdbc.update("INSERT INTO reservations VALUES (?)", sku);
            inserted.await(10, TimeUnit.SECONDS);
            if (fail) {
                throw new McpPublicBusinessException("OUT_OF_STOCK");
            }
            return sku;
        }
    }

    @Configuration
    @Import(McpModernSpringAiBridgeRealHttpTest.SpringAiHostApp.class)
    static class Host {
        @Bean("unrelatedBeanName")
        EdgeTools edgeTools(JdbcTemplate jdbc) {
            return new EdgeTools(jdbc);
        }

        @Bean
        ToolCallbackProvider edgeProvider(EdgeTools tools) {
            return MethodToolCallbackProvider.builder().toolObjects(tools).build();
        }

        // Optional properties in the generated schema allow omission, not JSON null.
        // Expose the same method with explicit null unions to test both contracts.
        @Bean
        ToolCallbackProvider nullableProvider(EdgeTools tools) throws Exception {
            var method = EdgeTools.class.getMethod("inspectBatch", Batch.class, String.class, Integer.class);
            var schema = JSON.readTree(JsonSchemaGenerator.generateForMethodInput(method));
            for (String field : List.of("note", "limit")) {
                var property = (ObjectNode) schema.required("properties").required(field);
                String type = property.required("type").asText();
                property.putArray("type").add(type).add("null");
            }
            var definition = ToolDefinition.builder().name("nullable_batch").description("Allow explicit nulls")
                .inputSchema(schema.toString()).build();
            return ToolCallbackProvider.from(MethodToolCallback.builder().toolDefinition(definition)
                .toolObject(tools).toolMethod(method).build());
        }

        // The bridge is synchronous. Stream one of its handlers on a reused worker
        // with no ambient authentication, so only the transport snapshot can authorize it.
        @Bean
        McpModernToolCustomizer streamWriter(McpSyncStreamingGuard guard) {
            CyclicBarrier overlap = new CyclicBarrier(2);
            return tool -> switch (tool.definition().name()) {
                case "json_writer" -> McpSyncTool.of(tool.definition(), (ctx, req) -> {
                    awaitPair(overlap);
                    return tool.handler().call(ctx, req);
                });
                case "sse_writer" -> McpSyncTool.of(tool.definition(), (ctx, req) ->
                    McpSyncResponse.streaming(notifier -> guard.runBounded(Duration.ofSeconds(15), () -> {
                        SecurityContextHolder.clearContext();
                        notifier.progress(1.0, 1.0, "ready");
                        awaitPair(overlap);
                        var response = tool.handler().call(ctx, req);
                        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
                        return ((McpSyncResponse.Result<McpSchema.CallToolOutcome>) response).result();
                    })));
                default -> tool;
            };
        }

        private static void awaitPair(CyclicBarrier barrier) {
            try {
                barrier.await(10, TimeUnit.SECONDS);
            } catch (Exception ex) {
                throw new IllegalStateException("Writer requests did not overlap", ex);
            }
        }
    }

    @BeforeAll
    void start() {
        app = (ServletWebServerApplicationContext) new SpringApplicationBuilder(Host.class).run(
            "--server.port=0", "--server.address=127.0.0.1",
            "--mcp.modern.server.spring-ai.bridge-enabled=true",
            "--mcp.modern.server.streaming.max-concurrency=1",
            "--mcp.modern.server.state.hmac-secret=0123456789abcdef0123456789abcdef");
        endpoint = URI.create("http://127.0.0.1:" + app.getWebServer().getPort() + "/mcp");
    }

    @AfterAll
    void stop() {
        if (app != null) {
            app.close();
        }
    }

    @Test
    void schemaAndFallbackNamesMatchSpringAi() throws Exception {
        JsonNode tools = result(post(1, "alice", null, Map.of()), 1).path("tools");
        Map<String, JsonNode> listed = new HashMap<>();
        for (JsonNode tool : tools) {
            listed.put(tool.required("name").asText(), tool);
        }
        assertThat(tools).hasSize(6);
        assertThat(listed.keySet()).containsExactlyInAnyOrder(
            "create_order", "inspectBatch", "nullable_batch", "json_writer", "sse_writer", "reserve");
        for (var provider : app.getBeansOfType(ToolCallbackProvider.class).values()) {
            for (var callback : provider.getToolCallbacks()) {
                var def = callback.getToolDefinition();
                JsonNode tool = listed.get(def.name());
                assertThat(tool.required("description").asText()).isNotBlank().isEqualTo(def.description());
                assertThat(tool.required("inputSchema")).isEqualTo(JSON.readTree(def.inputSchema()));
            }
        }
        JsonNode schema = listed.get("inspectBatch").required("inputSchema");
        assertThat(schema.required("required")).isEqualTo(JSON.readTree("[\"batch\"]"));
        assertThat(schema.required("properties").has("note")).isTrue();
        assertThat(schema.required("properties").has("limit")).isTrue();
    }

    @Test
    void bindsNestedGenericsWithOmittedNullAndPopulatedOptions() throws Exception {
        Map<String, Object> args = new HashMap<>();
        args.put("batch", Map.of("groups", Map.of("west", List.of(Map.of("sku", "A", "priority", "HIGH")))));
        check(post(2, "alice", "inspectBatch", args), 2, false, "\"A:HIGH:null:null\"");
        args.put("note", null);
        args.put("limit", null);
        JsonNode invalid = result(post(3, "alice", "inspectBatch", args), 3);
        assertThat(invalid.required("isError").booleanValue()).isTrue();
        assertThat(invalid.at("/content/0/text").asText()).contains("Invalid arguments", "/note", "/limit");
        check(post(5, "alice", "nullable_batch", args), 5, false, "\"A:HIGH:null:null\"");
        args.put("note", "rush");
        args.put("limit", 5);
        check(post(4, "alice", "inspectBatch", args), 4, false, "\"A:HIGH:rush:5\"");
    }

    @Test
    void writerRoleAlternatesAcrossOverlappingJsonAndSseRequests() throws Exception {
        for (int id = 10; id < 18; id += 2) {
            boolean jsonAllowed = id % 4 == 2;
            var json = post(id, jsonAllowed ? "alice" : "bob", "json_writer", Map.of());
            var sse = post(id + 1, jsonAllowed ? "bob" : "alice", "sse_writer", Map.of());
            check(json, id, !jsonAllowed, jsonAllowed ? "\"alice\"" : "ACCESS_DENIED");
            check(sse, id + 1, jsonAllowed, jsonAllowed ? "ACCESS_DENIED" : "\"alice\"");
        }
    }

    @Test
    void concurrentRollbackLeavesOnlySiblingCommit() throws Exception {
        JdbcTemplate jdbc = app.getBean(JdbcTemplate.class);
        jdbc.execute("CREATE TABLE reservations (sku VARCHAR(32) PRIMARY KEY)");
        var commit = post(20, "alice", "reserve", Map.of("sku", "keep", "fail", false));
        var rollback = post(21, "alice", "reserve", Map.of("sku", "drop", "fail", true));
        check(commit, 20, false, "\"keep\"");
        check(rollback, 21, true, "BUSINESS_ERROR: OUT_OF_STOCK");
        assertThat(jdbc.queryForList("SELECT sku FROM reservations", String.class)).containsExactly("keep");
    }

    private CompletableFuture<HttpResponse<String>> post(int id, String user, String name, Map<String, ?> args)
            throws Exception {
        String method = name == null ? "tools/list" : "tools/call";
        String auth = Base64.getEncoder().encodeToString((user + ":secret").getBytes(StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(20))
            .header("Authorization", "Basic " + auth).header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", VERSION).header("Mcp-Method", method);
        Map<String, Object> meta = new HashMap<>();
        meta.put("io.modelcontextprotocol/protocolVersion", VERSION);
        meta.put("io.modelcontextprotocol/clientCapabilities", Map.of());
        if ("sse_writer".equals(name)) {
            meta.put("progressToken", "token-" + id);
        }
        Map<String, Object> params = new HashMap<>();
        params.put("_meta", meta);
        if (name != null) {
            request.header("Mcp-Name", name);
            params.put("name", name);
            params.put("arguments", args);
        }
        String body = JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params));
        return http.sendAsync(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private void check(CompletableFuture<HttpResponse<String>> call, int id, boolean error, String text)
            throws Exception {
        JsonNode result = result(call, id);
        assertThat(result.required("isError")).as("%s", result).isEqualTo(JSON.getNodeFactory().booleanNode(error));
        assertThat(result.at("/content/0/text").textValue()).isEqualTo(text);
    }

    private JsonNode result(CompletableFuture<HttpResponse<String>> call, int id) throws Exception {
        var response = call.get(25, TimeUnit.SECONDS);
        boolean sse = response.request().headers().firstValue("Mcp-Name").orElse("").equals("sse_writer");
        String body = response.body();
        assertThat(response.statusCode()).as("%s", body).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow())
            .startsWith(sse ? "text/event-stream" : "application/json");
        if (sse) {
            var events = body.lines().filter(line -> line.startsWith("data:")).map(line -> line.substring(5)).toList();
            assertThat(events).hasSize(2);
            JsonNode progress = JSON.readTree(events.get(0));
            assertThat(progress.path("method").asText()).isEqualTo("notifications/progress");
            assertThat(progress.at("/params/progressToken").asText()).isEqualTo("token-" + id);
            body = events.get(1);
        }
        JsonNode envelope = JSON.readTree(body);
        assertThat(envelope.has("error")).as("%s", body).isFalse();
        assertThat(envelope.required("id").intValue()).isEqualTo(id);
        return envelope.required("result");
    }
}
