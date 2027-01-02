package com.example.orders;

import io.github.mcpmodern.boot35.DefaultMcpToolErrorMapper;
import io.github.mcpmodern.boot35.McpPublicBusinessException;
import io.github.mcpmodern.boot35.McpSyncStreamingGuard;
import io.github.mcpmodern.boot35.McpToolErrorMapper;
import io.micrometer.observation.ObservationRegistry;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import java.util.Set;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Migration wiring for {@code mcp-modern-boot35-starter}:
 * <ul>
 *   <li>Keeps existing {@link MethodToolCallbackProvider} beans untouched (bridged via {@code mcp.modern.server.spring-ai.bridge-enabled=true}).</li>
 *   <li>Allowlists {@link OrderValidationException} in {@link McpToolErrorMapper} while sanitizing unexpected exceptions.</li>
 *   <li>Adds a native Modern guarded async tool ({@code audit_order_summary}) via {@link McpSyncStreamingGuard} with {@code SecurityContext} propagation.</li>
 *   <li>Adds a native Modern real-time SSE progress streaming tool ({@code stream_order_export}).</li>
 *   <li>Registers an {@link ObservationRegistry} so {@code McpModernObservationAutoConfiguration} activates automatically.</li>
 * </ul>
 */
@Configuration
public class OrderMcpConfig {

    @Bean
    ObservationRegistry observationRegistry() {
        return ObservationRegistry.create();
    }

    @Bean
    ToolCallbackProvider orderToolCallbackProvider(OrderService orderService) {
        return MethodToolCallbackProvider.builder()
            .toolObjects(orderService)
            .build();
    }

    @Bean
    McpToolErrorMapper orderMcpToolErrorMapper() {
        return new DefaultMcpToolErrorMapper(
            Set.of(McpPublicBusinessException.class, OrderValidationException.class));
    }

    @Bean
    McpSyncTool auditOrderSummaryTool(
            McpJsonMapper jsonMapper,
            OrderService orderService,
            McpSyncStreamingGuard streamingGuard,
            McpToolErrorMapper errorMapper) {
        McpSchema.Tool tool = McpSchema.Tool.builder(
                "audit_order_summary",
                jsonMapper,
                "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}")
            .description("Compute an order audit summary inside a bounded guarded worker (requires ROLE_ORDER_WRITE).")
            .build();

        return McpSyncTool.of(tool, (ctx, req) -> streamingGuard.execute(ctx.transportContext(), () -> {
            try {
                int totalOrders = orderService.countOrdersForAudit();
                Authentication auth = SecurityContextHolder.getContext().getAuthentication();
                String principal = auth != null ? auth.getName() : "anonymous";
                return McpSchema.CallToolResult.builder()
                    .addContent(McpSchema.TextContent.builder(
                        "audit_summary:principal=" + principal + ",total_orders=" + totalOrders).build())
                    .isError(false)
                    .build();
            } catch (Throwable ex) {
                return McpSchema.CallToolResult.builder()
                    .addContent(McpSchema.TextContent.builder(errorMapper.mapError(ex)).build())
                    .isError(true)
                    .build();
            }
        }));
    }

    @Bean
    McpSyncTool streamOrderExportTool(
            McpJsonMapper jsonMapper,
            OrderService orderService,
            McpToolErrorMapper errorMapper) {
        McpSchema.Tool tool = McpSchema.Tool.builder(
                "stream_order_export",
                jsonMapper,
                """
                {"type":"object","properties":{"batchId":{"type":"string","pattern":"\\\\S"}},"required":["batchId"]}
                """)
            .description("Stream multi-step order export progress notifications over SSE.")
            .build();

        return McpSyncTool.of(tool, (ctx, req) -> {
            String batchId = (String) req.arguments().get("batchId");
            String principal = String.valueOf(ctx.transportContext().get("principal"));
            int totalOrders;
            try {
                OrderService.validateIdentifier("batchId", batchId);
                totalOrders = orderService.listAllOrders().size();
            } catch (Throwable ex) {
                return McpSyncResponse.result(McpSchema.CallToolResult.builder()
                    .addContent(McpSchema.TextContent.builder(errorMapper.mapError(ex)).build())
                    .isError(true)
                    .build());
            }
            return McpSyncResponse.streaming(notifier -> {
                notifier.progress(1.0, 2.0, "collected-" + totalOrders + "-orders:" + batchId);
                notifier.progress(2.0, 2.0, "export-ready:" + batchId);
                return McpSchema.CallToolResult.builder()
                    .addContent(McpSchema.TextContent.builder(
                        "export_done:batch=" + batchId + ",principal=" + principal + ",total_orders=" + totalOrders)
                        .build())
                    .isError(false)
                    .build();
            });
        });
    }
}
