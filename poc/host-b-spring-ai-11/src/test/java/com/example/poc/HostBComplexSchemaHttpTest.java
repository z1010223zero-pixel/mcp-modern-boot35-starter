package com.example.poc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real HTTP verification of complex Spring AI 1.1.8 @ToolParam JSON Schema parity
 * (nested Java record, enum, List<String>, and optional required=false parameter)
 * plus end-to-end deserialization via MCP 2026-07-28 tools/call.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(HostBComplexSchemaHttpTest.ComplexSchemaToolsConfig.class)
class HostBComplexSchemaHttpTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final String META = "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
        + PROTOCOL_VERSION + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}";

    public enum Priority {
        STANDARD, EXPRESS
    }

    public record ShippingAddress(String city, String postalCode) {}

    public static class ComplexShipmentTools {
        @Tool(name = "quoteShipment", description = "Quote shipment with nested address, enum priority, tags, and optional note")
        public String quoteShipment(
                @ToolParam(description = "Destination address") ShippingAddress address,
                @ToolParam(description = "Delivery priority") Priority priority,
                @ToolParam(description = "Handling tags") List<String> tags,
                @ToolParam(description = "Optional delivery note", required = false) String note) {
            return "city=" + address.city()
                + ",postal=" + address.postalCode()
                + ",priority=" + priority.name()
                + ",tags=" + String.join("|", tags)
                + ",note=" + (note != null ? note : "none");
        }
    }

    @TestConfiguration
    static class ComplexSchemaToolsConfig {
        @Bean
        ToolCallbackProvider complexShipmentToolProvider() {
            return MethodToolCallbackProvider.builder()
                .toolObjects(new ComplexShipmentTools())
                .build();
        }
    }

    @LocalServerPort
    int port;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    List<ToolCallbackProvider> toolCallbackProviders;

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build();

    private HttpResponse<String> postMcp(String method, String primitiveName, String body) throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString("alice:secret".getBytes(StandardCharsets.UTF_8));
        HttpRequest.Builder b = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:" + port + "/mcp"))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", PROTOCOL_VERSION)
            .header("Mcp-Method", method)
            .header("Authorization", basic)
            .POST(HttpRequest.BodyPublishers.ofString(body));
        if (primitiveName != null) {
            b.header("Mcp-Name", primitiveName);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void testComplexNestedEnumListOptionalSchemaParityAndRealHttpCall() throws Exception {
        ToolDefinition baseline = toolCallbackProviders.stream()
            .flatMap(p -> List.of(p.getToolCallbacks()).stream())
            .map(ToolCallback::getToolDefinition)
            .filter(d -> "quoteShipment".equals(d.name()))
            .findFirst()
            .orElseThrow();

        JsonNode expectedSchema = objectMapper.readTree(baseline.inputSchema());
        // Verify Spring AI 1.1.8 actually produced nested object, enum, array, and optional required list
        assertThat(expectedSchema.path("properties").path("address").path("type").asText()).isEqualTo("object");
        assertThat(expectedSchema.path("properties").path("address").path("properties").has("city")).isTrue();
        assertThat(expectedSchema.path("properties").path("priority").path("enum")).hasSize(2);
        assertThat(expectedSchema.path("properties").path("tags").path("type").asText()).isEqualTo("array");
        assertThat(expectedSchema.path("required")).isNotEmpty();
        assertThat(expectedSchema.path("required").toString()).doesNotContain("\"note\"");

        // 1. tools/list over real HTTP must preserve full JsonNode tree equality
        String listReq = "{\"jsonrpc\":\"2.0\",\"id\":20,\"method\":\"tools/list\",\"params\":{" + META + "}}";
        HttpResponse<String> listResp = postMcp("tools/list", null, listReq);
        assertThat(listResp.statusCode()).isEqualTo(200);
        JsonNode listRoot = objectMapper.readTree(listResp.body());
        JsonNode exposedQuote = null;
        for (JsonNode tool : listRoot.path("result").path("tools")) {
            if ("quoteShipment".equals(tool.path("name").asText())) {
                exposedQuote = tool;
                break;
            }
        }
        assertThat(exposedQuote).isNotNull();
        assertThat(exposedQuote.get("inputSchema")).isEqualTo(expectedSchema);

        // 2. tools/call over real HTTP with nested record + enum + list and omitted optional parameter
        String callReq = """
            {"jsonrpc":"2.0","id":21,"method":"tools/call","params":{"name":"quoteShipment","arguments":{"address":{"city":"SyntheticCity","postalCode":"100001"},"priority":"EXPRESS","tags":["fragile","cold"]},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{}}}}
            """.formatted(PROTOCOL_VERSION);
        HttpResponse<String> callResp = postMcp("tools/call", "quoteShipment", callReq);
        assertThat(callResp.statusCode()).isEqualTo(200);
        JsonNode callRoot = objectMapper.readTree(callResp.body());
        assertThat(callRoot.get("id").isIntegralNumber()).isTrue();
        assertThat(callRoot.get("id").intValue()).isEqualTo(21);
        assertThat(callRoot.has("error")).isFalse();
        assertThat(callRoot.path("result").path("isError").asBoolean()).isFalse();
        // Spring AI DefaultToolCallResultConverter JSON-encodes String return values
        String rawText = callRoot.path("result").path("content").get(0).path("text").asText();
        assertThat(objectMapper.readValue(rawText, String.class))
            .isEqualTo("city=SyntheticCity,postal=100001,priority=EXPRESS,tags=fragile|cold,note=none");
    }
}
