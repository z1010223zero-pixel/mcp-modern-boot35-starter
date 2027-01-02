package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.transport.HttpServletMcpTransport;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Optional Spring AI 1.1.x {@link ToolCallbackProvider} bridge auto-configuration.
 *
 * <p>Activated only when the MCP server auto-configuration is active (Servlet web application with
 * {@code mcp.modern.server.enabled=true}), Spring AI's {@code ToolCallbackProvider} is on the classpath,
 * AND {@code mcp.modern.server.spring-ai.bridge-enabled=true} is explicitly configured (opt-in).</p>
 */
@AutoConfiguration(after = McpModernServerAutoConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass({
    McpServer.class,
    HttpServletMcpTransport.class,
    JacksonMcpJsonMapper.class,
    ToolCallbackProvider.class,
    ToolCallback.class,
    McpSyncTool.class
})
@ConditionalOnBean(McpModernServerAutoConfiguration.class)
@ConditionalOnProperty(
    prefix = "mcp.modern.server.spring-ai",
    name = "bridge-enabled",
    havingValue = "true",
    matchIfMissing = false
)
public class McpModernSpringAiBridgeAutoConfiguration {

    @Bean
    public McpModernToolSource mcpModernSpringAiToolSource(
            List<ToolCallbackProvider> providers,
            McpJsonMapper jsonMapper,
            ObjectProvider<ObjectMapper> objectMapperProvider,
            McpToolErrorMapper errorMapper) {
        ObjectMapper objectMapper = objectMapperProvider.getIfAvailable(ObjectMapper::new);
        return () -> bridgeProviders(providers, jsonMapper, objectMapper, errorMapper);
    }

    static List<McpSyncTool> bridgeProviders(
            List<ToolCallbackProvider> providers,
            McpJsonMapper jsonMapper,
            ObjectMapper objectMapper,
            McpToolErrorMapper errorMapper) {
        // Share a fixed serialization configuration across calls, never request data.
        var argumentWriter = objectMapper.writer();
        List<McpSyncTool> bridgedTools = new ArrayList<>();
        for (ToolCallbackProvider provider : providers) {
            for (ToolCallback callback : provider.getToolCallbacks()) {
                var def = callback.getToolDefinition();
                McpSchema.Tool mcpDef = McpSchema.Tool.builder(def.name(), jsonMapper, def.inputSchema())
                    .description(def.description())
                    .build();

                McpSyncTool bridged = McpSyncTool.of(mcpDef, (ctx, req) -> {
                    try {
                        String result = McpModernSecurityContextSupport.runWithTransportSecurityContext(
                            ctx.transportContext(),
                            () -> {
                                String argsJson = argumentWriter.writeValueAsString(
                                    req.arguments() != null ? req.arguments() : Map.of());
                                return callback.call(argsJson);
                            });
                        return McpSyncResponse.result(McpSchema.CallToolResult.builder()
                            .addContent(McpSchema.TextContent.builder(result != null ? result : "").build())
                            .isError(false)
                            .build());
                    } catch (Exception ex) {
                        String publicMessage = errorMapper.mapError(ex);
                        return McpSyncResponse.result(McpSchema.CallToolResult.builder()
                            .addContent(McpSchema.TextContent.builder(publicMessage).build())
                            .isError(true)
                            .build());
                    }
                });
                bridgedTools.add(bridged);
            }
        }
        return bridgedTools;
    }
}
