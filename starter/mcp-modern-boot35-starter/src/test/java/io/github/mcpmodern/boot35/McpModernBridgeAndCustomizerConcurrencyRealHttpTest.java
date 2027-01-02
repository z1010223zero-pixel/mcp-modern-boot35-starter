package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.Order;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class McpModernBridgeAndCustomizerConcurrencyRealHttpTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String VERSION = "2026-07-28";
    private static final String SCHEMA = """
        {"type":"object","properties":{"value":{"type":"string"}},"required":["value"]}
        """;

    @Configuration
    @Import(McpModernObservationRealHttpTest.ObservedStarterApp.class)
    static class Host {
        final Map<String, List<String>> traces = new ConcurrentHashMap<>();
        final CyclicBarrier overlap = new CyclicBarrier(8);

        @Bean
        @Order(20)
        McpModernToolCustomizer outer() {
            return wrapper("outer");
        }

        @Bean
        @Order(10)
        McpModernToolCustomizer inner() {
            return wrapper("inner");
        }

        private McpModernToolCustomizer wrapper(String label) {
            return tool -> McpSyncTool.of(tool.definition(), (ctx, req) -> {
                var trace = traces.computeIfAbsent(tool.definition().name() + req.arguments().get("value"),
                    key -> new CopyOnWriteArrayList<>());
                trace.add("+" + label);
                try {
                    return tool.handler().call(ctx, req);
                } finally {
                    trace.add("-" + label);
                }
            });
        }

        private String execute(String name, String value) {
            traces.get(name + value).add("call");
            try {
                overlap.await(10, TimeUnit.SECONDS);
            } catch (Exception ex) {
                throw new AssertionError("Tool calls did not overlap", ex);
            }
            if (value.startsWith("reject")) {
                throw new McpPublicBusinessException(value);
            }
            if (value.equals("fail")) {
                throw new IllegalStateException("private-detail");
            }
            return name + value;
        }

        @Bean
        ToolCallbackProvider callbacks() {
            return ToolCallbackProvider.from(new ToolCallback() {
                public ToolDefinition getToolDefinition() {
                    return ToolDefinition.builder().name("bridge").description("Echo").inputSchema(SCHEMA).build();
                }

                public String call(String input) {
                    try {
                        return execute("bridge", JSON.readTree(input).required("value").textValue());
                    } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
                        throw new IllegalArgumentException(ex);
                    }
                }
            });
        }

        @Bean
        McpModernToolSource nativeSource(McpJsonMapper json, McpToolErrorMapper mapper) {
            var definition = McpSchema.Tool.builder("native", json, SCHEMA).description("Echo").build();
            return () -> List.of(McpSyncTool.of(definition, (ctx, req) -> {
                var result = McpSchema.CallToolResult.builder();
                try {
                    result.addContent(McpSchema.TextContent.builder(execute("native", (String) req.arguments().get("value"))).build()).isError(false);
                } catch (Exception ex) {
                    result.addContent(McpSchema.TextContent.builder(mapper.mapError(ex)).build()).isError(true);
                }
                return McpSyncResponse.result(result.build());
            }));
        }
    }

    @Test
    void overlappingCallsKeepArgumentsWrapperOrderErrorsAndObservationsIsolated() throws Exception {
        try (var app = (ServletWebServerApplicationContext) new SpringApplicationBuilder(Host.class).run(
                "--server.port=0", "--server.address=127.0.0.1", "--mcp.modern.server.state.allow-ephemeral-key=true",
                "--mcp.modern.server.spring-ai.bridge-enabled=true")) {
            var endpoint = URI.create("http://127.0.0.1:" + app.getWebServer().getPort() + "/mcp");
            var http = HttpClient.newHttpClient();
            var host = app.getBean(Host.class);
            var recorder = app.getBean(McpModernObservationRealHttpTest.RecordingObservationHandler.class);
            var values = List.of("echo\t\r\n\0\"\\雪", "reject-safe", "reject\033private-detail", "fail");
            var calls = new ArrayList<CompletableFuture<HttpResponse<String>>>();
            var names = List.of("bridge", "native");
            for (String name : names) {
                for (String value : values) {
                    calls.add(post(http, endpoint, name, calls.size(), JSON.writeValueAsString(Map.of("value", value))));
                }
                calls.add(post(http, endpoint, name, calls.size(), "{\"value\":}"));
            }

            int id = 0;
            for (String name : names) {
                for (String value : values) {
                    var response = calls.get(id).get(20, TimeUnit.SECONDS);
                    assertThat(response.statusCode()).isEqualTo(200);
                    var body = JSON.readTree(response.body());
                    assertThat(body.required("id").intValue()).isEqualTo(id++);
                    var result = body.required("result");
                    assertThat(result.path("isError").asBoolean()).isEqualTo(!value.startsWith("echo"));
                    assertThat(result.at("/content/0/text").textValue()).isEqualTo(switch (value) {
                        case "reject-safe" -> "BUSINESS_ERROR: reject-safe";
                        case "fail" -> DefaultMcpToolErrorMapper.PUBLIC_INTERNAL_TOOL_ERROR;
                        default -> value.startsWith("reject") ? "BUSINESS_ERROR: business rule rejected" : name + value;
                    });
                    assertThat(host.traces.get(name + value)).containsExactly("+outer", "+inner", "call", "-inner", "-outer");
                }
                var malformed = calls.get(id++).get(20, TimeUnit.SECONDS);
                assertThat(malformed.statusCode()).isEqualTo(400);
                assertThat(JSON.readTree(malformed.body()).at("/error/code").intValue()).isEqualTo(-32700);
                var observations = recorder.completed.stream()
                    .filter(o -> name.equals(o.lowCardinalityTags().get("mcp.tool.name"))).toList();
                assertThat(observations).extracting(o -> o.lowCardinalityTags().get("mcp.tool.outcome"))
                    .containsExactlyInAnyOrder("success", "tool_error", "tool_error", "tool_error");
                assertThat(observations).allSatisfy(o -> {
                    assertThat(o.parentName()).isEqualTo(McpModernObservationFilter.OBSERVATION_NAME);
                    assertThat(o.lowCardinalityTags()).hasSize(3).containsEntry("mcp.tool.mode", "sync");
                    assertThat(o.highCardinalityTags()).isEmpty();
                    assertThat(o.error()).isNull();
                    assertThat(o.fullContextSnapshot()).doesNotContain("private-detail", "reject-safe", "雪");
                });
            }
            assertThat(host.traces).hasSize(8);
        }
    }

    private static CompletableFuture<HttpResponse<String>> post(HttpClient http, URI uri, String name,
            int id, String args) {
        String body = """
            {"jsonrpc":"2.0","id":%d,"method":"tools/call","params":{"name":"%s","arguments":%s,
            "_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{}}}}
            """.formatted(id, name, args, VERSION);
        return http.sendAsync(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", VERSION).header("Mcp-Method", "tools/call").header("Mcp-Name", name)
            .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
