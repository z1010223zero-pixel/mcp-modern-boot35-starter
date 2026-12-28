package com.example.poc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.access.AccessDeniedException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real HTTP verification of the stabilized public error contract for Spring AI tool bridging (Issue #1).
 * Uses synthetic, non-secret error markers to prove:
 * - direct and multi-layer wrapped AccessDeniedException map to stable ACCESS_DENIED without leaking markers,
 * - direct and multi-layer wrapped allowlisted PublicBusinessException map to BUSINESS_ERROR: <message>,
 * - direct and multi-layer wrapped internal exceptions map to sanitized TOOL_ERROR without leaking markers,
 * - normal calls return isError=false.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(HostBErrorContractHttpTest.SyntheticErrorToolsConfig.class)
class HostBErrorContractHttpTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final String META = "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
        + PROTOCOL_VERSION + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}";

    private static final String INTERNAL_AUTH_MARKER = "SYNTHETIC_INTERNAL_AUTH_MARKER_4019";
    private static final String INTERNAL_DB_MARKER = "SYNTHETIC_INTERNAL_DB_MARKER_8821";
    private static final String PUBLIC_BIZ_MESSAGE = "SYNTHETIC_ORDER_QUOTA_EXCEEDED";

    @LocalServerPort
    int port;

    @Autowired
    ObjectMapper objectMapper;

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build();

    @TestConfiguration
    static class SyntheticErrorToolsConfig {
        @Bean
        ToolCallbackProvider syntheticErrorToolProvider() {
            return () -> new ToolCallback[]{
                syntheticTool("synth_ok", () -> "ok:synthetic"),
                syntheticTool("synth_auth_direct", () -> {
                    throw new AccessDeniedException(INTERNAL_AUTH_MARKER);
                }),
                syntheticTool("synth_auth_wrapped_3x", () -> {
                    Throwable root = new AccessDeniedException(INTERNAL_AUTH_MARKER);
                    Throwable mid = new IllegalStateException("middle-layer-" + INTERNAL_AUTH_MARKER, root);
                    throw new RuntimeException("outer-layer-" + INTERNAL_AUTH_MARKER, mid);
                }),
                syntheticTool("synth_biz_direct", () -> {
                    throw new HostBApplication.PublicBusinessException(PUBLIC_BIZ_MESSAGE);
                }),
                syntheticTool("synth_biz_wrapped_3x", () -> {
                    Throwable root = new HostBApplication.PublicBusinessException(PUBLIC_BIZ_MESSAGE);
                    Throwable mid = new IllegalStateException("middle-biz-wrapper", root);
                    throw new RuntimeException("outer-biz-wrapper", mid);
                }),
                syntheticTool("synth_internal_direct", () -> {
                    throw new IllegalStateException(INTERNAL_DB_MARKER);
                }),
                syntheticTool("synth_internal_wrapped_3x", () -> {
                    Throwable root = new IllegalArgumentException(INTERNAL_DB_MARKER);
                    Throwable mid = new IllegalStateException("mid-" + INTERNAL_DB_MARKER, root);
                    throw new RuntimeException("outer-" + INTERNAL_DB_MARKER, mid);
                })
            };
        }

        private static ToolCallback syntheticTool(String name, Supplier<String> action) {
            ToolDefinition def = DefaultToolDefinition.builder()
                .name(name)
                .description("Synthetic error contract test tool: " + name)
                .inputSchema("{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}")
                .build();
            return new ToolCallback() {
                @Override
                public ToolDefinition getToolDefinition() {
                    return def;
                }

                @Override
                public String call(String toolInput) {
                    return action.get();
                }
            };
        }
    }

    private JsonNode callTool(int id, String name) throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString("alice:secret".getBytes(StandardCharsets.UTF_8));
        String body = "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\",\"params\":{\"name\":\""
            + name + "\",\"arguments\":{}," + META + "}}";
        HttpRequest req = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:" + port + "/mcp"))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", PROTOCOL_VERSION)
            .header("Mcp-Method", "tools/call")
            .header("Mcp-Name", name)
            .header("Authorization", basic)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).isEqualTo(200);
        JsonNode root = objectMapper.readTree(resp.body());
        assertThat(root.get("id").isIntegralNumber()).isTrue();
        assertThat(root.get("id").intValue()).isEqualTo(id);
        assertThat(root.has("error")).isFalse();
        return root.path("result");
    }

    @Test
    void testDirectAndMultiLayerWrappedErrorsFollowStablePublicContractOverRealHttp() throws Exception {
        // 1. Normal call -> isError=false
        JsonNode ok = callTool(10, "synth_ok");
        assertThat(ok.path("isError").asBoolean()).isFalse();
        assertThat(ok.path("content").get(0).path("text").asText()).isEqualTo("ok:synthetic");

        // 2. Direct & 3-layer wrapped AccessDeniedException -> ACCESS_DENIED, no internal marker leaked
        for (String tool : new String[]{"synth_auth_direct", "synth_auth_wrapped_3x"}) {
            JsonNode res = callTool(11, tool);
            assertThat(res.path("isError").asBoolean()).isTrue();
            String text = res.path("content").get(0).path("text").asText();
            assertThat(text).isEqualTo(HostBApplication.PUBLIC_ACCESS_DENIED);
            assertThat(text).doesNotContain(INTERNAL_AUTH_MARKER);
        }

        // 3. Direct & 3-layer wrapped allowlisted business error -> BUSINESS_ERROR: <public message>
        for (String tool : new String[]{"synth_biz_direct", "synth_biz_wrapped_3x"}) {
            JsonNode res = callTool(12, tool);
            assertThat(res.path("isError").asBoolean()).isTrue();
            String text = res.path("content").get(0).path("text").asText();
            assertThat(text).isEqualTo(HostBApplication.PUBLIC_BUSINESS_ERROR_PREFIX + PUBLIC_BIZ_MESSAGE);
        }

        // 4. Direct & 3-layer wrapped non-allowlisted internal error -> sanitized TOOL_ERROR, no internal marker leaked
        for (String tool : new String[]{"synth_internal_direct", "synth_internal_wrapped_3x"}) {
            JsonNode res = callTool(13, tool);
            assertThat(res.path("isError").asBoolean()).isTrue();
            String text = res.path("content").get(0).path("text").asText();
            assertThat(text).isEqualTo(HostBApplication.PUBLIC_INTERNAL_TOOL_ERROR);
            assertThat(text).doesNotContain(INTERNAL_DB_MARKER);
            assertThat(text).doesNotContain("outer-");
            assertThat(text).doesNotContain("mid-");
        }
    }
}
