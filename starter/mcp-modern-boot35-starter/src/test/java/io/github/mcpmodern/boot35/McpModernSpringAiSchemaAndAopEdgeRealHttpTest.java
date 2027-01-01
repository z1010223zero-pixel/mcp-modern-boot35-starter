package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.method.MethodToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.ai.tool.support.ToolDefinitions;
import org.springframework.aop.support.AopUtils;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;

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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class McpModernSpringAiSchemaAndAopEdgeRealHttpTest {
    private static final String VERSION = "2026-07-28";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private ServletWebServerApplicationContext app;

    enum Mode { AIR, ROAD }
    record Line(String sku, int quantity) {}
    record Shipment(Mode mode, List<Line> lines) {}

    public static class ShippingTools {
        @Tool(description = "")
        public String quote(Shipment shipment, @Nullable String note) {
            int total = shipment.lines().stream().mapToInt(Line::quantity).sum();
            return shipment.mode() + ":" + total + ":" + note;
        }
    }

    public interface OrderWriter {
        @Tool(name = "jdk_order", description = "Create an order through the writer interface")
        String write(String orderId, boolean failBiz);
    }

    public static class JdbcWriter implements OrderWriter {
        private final JdbcTemplate jdbc;

        JdbcWriter(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        @Override
        @Transactional
        @PreAuthorize("hasRole('ORDER_WRITE')")
        public String write(String orderId, boolean failBiz) {
            jdbc.update("INSERT INTO starter_orders(order_id) VALUES (?)", orderId);
            if (failBiz) {
                throw new McpPublicBusinessException("ORDER_QUOTA_EXCEEDED");
            }
            return "created:" + orderId;
        }
    }

    @Configuration
    @Import(McpModernSpringAiBridgeRealHttpTest.SpringAiHostApp.class)
    static class Host {
        @Bean
        ToolCallbackProvider shippingProvider() {
            return MethodToolCallbackProvider.builder().toolObjects(new ShippingTools()).build();
        }

        @Bean
        OrderWriter writer(JdbcTemplate jdbc) {
            return new JdbcWriter(jdbc);
        }

        @Bean
        ToolCallbackProvider writerProvider(OrderWriter writer) throws NoSuchMethodException {
            // A JDK proxy exposes the interface method, not the implementation Method.
            var method = OrderWriter.class.getMethod("write", String.class, boolean.class);
            return ToolCallbackProvider.from(MethodToolCallback.builder()
                .toolDefinition(ToolDefinitions.from(method)).toolMethod(method).toolObject(writer).build());
        }
    }

    @Configuration
    static class Collision {
        @Bean
        ToolCallbackProvider otherShippingProvider() {
            return MethodToolCallbackProvider.builder().toolObjects(new ShippingTools()).build();
        }
    }

    private static ServletWebServerApplicationContext start(Class<?>... sources) {
        return (ServletWebServerApplicationContext) new SpringApplicationBuilder(sources).run(
            "--server.port=0", "--server.address=127.0.0.1", "--spring.aop.proxy-target-class=false",
            "--mcp.modern.server.spring-ai.bridge-enabled=true",
            "--mcp.modern.server.state.hmac-secret=0123456789abcdef0123456789abcdef");
    }

    @BeforeAll
    void open() {
        app = start(Host.class);
    }

    @AfterAll
    void close() {
        if (app != null) {
            app.close();
        }
    }

    @Test
    void duplicateAcrossTwoSpringAiProvidersFailsAtStartup() {
        assertThatThrownBy(() -> start(Host.class, Collision.class).close())
            .hasRootCauseInstanceOf(IllegalStateException.class)
            .hasRootCauseMessage("Duplicate MCP tool name detected: 'quote'");
    }

    @Test
    void listsNestedSchemaAndSpringAiFallbackForEmptyDescription() throws Exception {
        JsonNode tools = post("alice", null, Map.of()).required("tools");
        var def = app.getBean("shippingProvider", ToolCallbackProvider.class)
            .getToolCallbacks()[0].getToolDefinition();
        JsonNode quote = tools.findParents("name").stream()
            .filter(tool -> "quote".equals(tool.path("name").asText())).findFirst().orElseThrow();
        assertThat(quote.required("description").textValue()).isNotBlank().isEqualTo(def.description());
        JsonNode schema = quote.required("inputSchema");
        assertThat(schema).isEqualTo(JSON.readTree(def.inputSchema()));
        assertThat(schema.required("required")).isEqualTo(JSON.readTree("[\"shipment\"]"));
        assertThat(schema.at("/properties/note/type").asText()).isEqualTo("string");
        JsonNode fields = schema.at("/properties/shipment/properties");
        assertThat(fields.at("/mode/enum")).isEqualTo(JSON.readTree("[\"AIR\",\"ROAD\"]"));
        assertThat(fields.at("/lines/type").asText()).isEqualTo("array");
        assertThat(fields.at("/lines/items/properties/quantity/type").asText()).isEqualTo("integer");
    }

    @Test
    void bindsRecordsAndOmittedOrPresentNote() throws Exception {
        var shipment = new Shipment(Mode.AIR, List.of(new Line("A", 2), new Line("B", 3)));
        check(post("alice", "quote", Map.of("shipment", shipment)), false, "\"AIR:5:null\"");
        check(post("alice", "quote", Map.of("shipment", shipment, "note", "rush")), false, "\"AIR:5:rush\"");
    }

    @Test
    void rejectsCoercionMissingFieldsAndExplicitNulls() throws Exception {
        var line = JSON.createObjectNode().put("sku", "A").put("quantity", "2");
        var shipment = JSON.createObjectNode().put("mode", "ROAD");
        shipment.putArray("lines").add(line);
        var args = JSON.createObjectNode().set("shipment", shipment);
        invalid(args, "/shipment/lines/0/quantity");
        line.remove("quantity");
        invalid(args, "quantity");
        line.put("quantity", 2);
        shipment.put("mode", "SEA");
        invalid(args, "/shipment/mode");
        shipment.put("mode", "ROAD");
        invalid(JSON.createObjectNode().putNull("note").set("shipment", shipment), "/note");
        invalid(JSON.createObjectNode().putNull("shipment"), "/shipment");
        invalid(JSON.createObjectNode(), "shipment");
    }

    private void invalid(JsonNode args, String field) throws Exception {
        var result = post("alice", "quote", args);
        assertThat(result.required("isError").booleanValue()).as("%s", result).isTrue();
        assertThat(result.at("/content/0/text").asText()).contains("Invalid arguments", field);
    }

    @Test
    void sanitizesIntegerOverflowDuringRecordBinding() throws Exception {
        // Valid JSON Schema integer, outside the range of Line.quantity.
        var line = Map.of("sku", "A", "quantity", 2147483648L);
        var shipment = Map.of("mode", "ROAD", "lines", List.of(line));
        check(post("alice", "quote", Map.of("shipment", shipment)), true, "TOOL_ERROR: internal execution failure");
    }

    @ParameterizedTest
    @ValueSource(strings = {"create_order", "jdk_order"})
    void proxiesEnforceAuthorizationCommitAndRollback(String name) throws Exception {
        boolean jdk = name.equals("jdk_order");
        if (jdk) {
            assertThat(AopUtils.isJdkDynamicProxy(app.getBean(OrderWriter.class))).isTrue();
        } else {
            assertThat(AopUtils.isCglibProxy(app.getBean("demoOrderService"))).isTrue();
        }
        checkOrder(name, "bob", "deny", false, "ACCESS_DENIED");
        checkOrder(name, "alice", "rollback", true, "BUSINESS_ERROR: ORDER_QUOTA_EXCEEDED");
        checkOrder(name, "alice", "commit", false, null);
    }

    private void checkOrder(String name, String user, String suffix, boolean fail, String error) throws Exception {
        String id = name + "-" + suffix;
        var args = JSON.createObjectNode().put("orderId", id).put("failBiz", fail);
        if (name.equals("create_order")) {
            args.put("failInternal", false);
        }
        check(post(user, name, args), error != null, error != null ? error : "\"created:" + id + "\"");
        var jdbc = app.getBean(JdbcTemplate.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM starter_orders WHERE order_id = ?",
            Integer.class, id)).isEqualTo(error == null ? 1 : 0);
    }

    private void check(JsonNode result, boolean error, String text) {
        assertThat(result.required("isError")).as("%s", result).isEqualTo(JSON.getNodeFactory().booleanNode(error));
        assertThat(result.at("/content/0/text").textValue()).isEqualTo(text);
    }

    private JsonNode post(String user, String name, Object args) throws Exception {
        String method = name == null ? "tools/list" : "tools/call";
        String auth = Base64.getEncoder().encodeToString((user + ":secret").getBytes(StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.getWebServer().getPort() + "/mcp"))
            .timeout(Duration.ofSeconds(20))
            .header("Authorization", "Basic " + auth).header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", VERSION).header("Mcp-Method", method);
        var params = JSON.createObjectNode();
        var meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion", VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        if (name != null) {
            request.header("Mcp-Name", name);
            params.put("name", name).set("arguments", JSON.valueToTree(args));
        }
        String body = JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params));
        var response = http.send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s", response.body()).isEqualTo(200);
        JsonNode envelope = JSON.readTree(response.body());
        assertThat(envelope.has("error")).as("%s", envelope).isFalse();
        assertThat(envelope.required("id").intValue()).isEqualTo(1);
        return envelope.required("result");
    }
}
