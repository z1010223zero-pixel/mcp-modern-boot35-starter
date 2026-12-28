package com.example.poc;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * End-to-end interoperability test using the official Modern MCP Java SDK client
 * (McpClient.sync + HttpClientMcpTransport) against embedded Tomcat 10.1.55 on Spring Boot 3.5.16.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class HostAModernClientInteropTest {

    @LocalServerPort
    int port;

    @Autowired
    McpJsonMapper mcpJsonMapper;

    @Autowired
    HostAApplication.StreamGateRegistry gates;

    private McpSyncClient createClient() {
        String basic = "Basic " + Base64.getEncoder().encodeToString("alice:secret".getBytes(StandardCharsets.UTF_8));
        HttpClientMcpTransport transport = HttpClientMcpTransport.builder("http://127.0.0.1:" + port + "/mcp")
            .jsonMapper(mcpJsonMapper)
            .connectTimeout(Duration.ofSeconds(5))
            .requestCustomizer(McpHttpRequestCustomizer.fromSync((req, headers, ctx) -> {
                headers.set("Authorization", basic);
                headers.set("Origin", "https://trusted.internal");
            }))
            .build();

        return McpClient.sync(transport)
            .clientInfo(McpSchema.Implementation.builder("official-modern-client-test", "0.0.1").build())
            .jsonMapper(mcpJsonMapper)
            .roundTimeout(Duration.ofSeconds(5))
            .callTimeout(Duration.ofSeconds(10))
            .build();
    }

    @Test
    void officialModernClientEndToEndDiscoverListCallSseAndErrors() throws Exception {
        McpSyncClient client = createClient();

        // 1. server/discover
        McpSchema.DiscoverResult discover = client.discover();
        assertThat(discover.supportedVersions()).contains("2026-07-28");

        // 2. tools/list
        McpSchema.ListToolsResult list = client.listTools().list();
        List<String> names = list.tools().stream().map(McpSchema.Tool::name).toList();
        assertThat(names).containsExactlyInAnyOrder("whoami", "stream_gated", "fail_biz");

        // 3. JSON tools/call
        McpSchema.CallToolResult whoami = client.tool("whoami")
            .arguments(Map.of("echo", "official-client"))
            .call();
        assertThat(whoami.isError()).isFalse();
        assertThat(((McpSchema.TextContent) whoami.content().get(0)).text())
            .isEqualTo("user=alice,echo=official-client");

        // 4. Streaming SSE tools/call with real-time progress callback releasing server gate
        String taskId = "client-sse-" + UUID.randomUUID();
        gates.registerTask(taskId);
        List<String> progressMessages = new CopyOnWriteArrayList<>();
        try {
            McpSchema.CallToolResult streamed = client.tool("stream_gated")
                .arguments(Map.of("taskId", taskId, "maxWaitMs", 3000))
                .progress(p -> {
                    progressMessages.add(p.message());
                    if (("step-1:" + taskId).equals(p.message())) {
                        gates.allowFinish(taskId);
                    }
                })
                .call();

            assertThat(streamed.isError()).isFalse();
            assertThat(((McpSchema.TextContent) streamed.content().get(0)).text())
                .isEqualTo("done:" + taskId);
            assertThat(progressMessages).containsExactly("step-1:" + taskId, "step-2:" + taskId);
            assertThat(gates.awaitCompleted(taskId, 2000)).isTrue();
        } finally {
            gates.clear(taskId);
        }

        // 5. Business error (isError=true)
        McpSchema.CallToolResult bizErr = client.tool("fail_biz").arguments(Map.of()).call();
        assertThat(bizErr.isError()).isTrue();
        assertThat(((McpSchema.TextContent) bizErr.content().get(0)).text())
            .contains("INSUFFICIENT_BALANCE");

        // 6a. Client-side catalog guard rejects unlisted tool by name
        assertThatThrownBy(() -> client.tool("non_existent_tool").arguments(Map.of()).call())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("non_existent_tool");

        // 6b. Wire-level server protocol error when invoking an unlisted tool descriptor directly
        McpSchema.Tool unlistedTool = McpSchema.Tool.builder(
                "non_existent_tool",
                mcpJsonMapper,
                "{\"type\":\"object\",\"properties\":{}}")
            .description("Unlisted tool probe")
            .build();
        assertThatThrownBy(() -> client.tool(unlistedTool).arguments(Map.of()).call())
            .isInstanceOf(McpException.class)
            .hasMessageContaining("Unknown tool: non_existent_tool");
    }
}
