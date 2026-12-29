package com.example.conformance;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers the standard tool fixtures expected by {@code @modelcontextprotocol/conformance}
 * for MCP {@code 2026-07-28} server conformance testing on top of {@code mcp-modern-boot35-starter}.
 */
@Configuration
public class ConformanceFixtureToolsConfig {

    private static final String EMPTY_SCHEMA = "{\"type\":\"object\",\"properties\":{}}";

    // Minimal valid 1x1 red PNG
    private static final String MINIMAL_PNG_BASE64 =
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFBQIAX8jx0gAAAABJRU5ErkJggg==";

    // Minimal valid 44-byte silent WAV header + 2 bytes PCM silence
    private static final String MINIMAL_WAV_BASE64 =
        "UklGRiYAAABXQVZFZm10IBAAAAABAAEAQB8AAAB9AAACABAAZGF0YQIAAAAAAA==";

    @Bean
    McpSyncTool testSimpleTextTool(McpJsonMapper jsonMapper) {
        McpSchema.Tool def = McpSchema.Tool.builder("test_simple_text", jsonMapper, EMPTY_SCHEMA)
            .description("Returns simple text content for conformance testing")
            .build();
        return McpSyncTool.of(def, (ctx, req) -> McpSyncResponse.result(
            McpSchema.CallToolResult.builder()
                .addContent(McpSchema.TextContent.builder("This is a simple text response for testing.").build())
                .isError(false)
                .build()));
    }

    @Bean
    McpSyncTool testImageContentTool(McpJsonMapper jsonMapper) {
        McpSchema.Tool def = McpSchema.Tool.builder("test_image_content", jsonMapper, EMPTY_SCHEMA)
            .description("Returns minimal PNG image content for conformance testing")
            .build();
        return McpSyncTool.of(def, (ctx, req) -> McpSyncResponse.result(
            McpSchema.CallToolResult.builder()
                .addContent(new McpSchema.ImageContent(null, MINIMAL_PNG_BASE64, "image/png", null))
                .isError(false)
                .build()));
    }

    @Bean
    McpSyncTool testAudioContentTool(McpJsonMapper jsonMapper) {
        McpSchema.Tool def = McpSchema.Tool.builder("test_audio_content", jsonMapper, EMPTY_SCHEMA)
            .description("Returns minimal WAV audio content for conformance testing")
            .build();
        return McpSyncTool.of(def, (ctx, req) -> McpSyncResponse.result(
            McpSchema.CallToolResult.builder()
                .addContent(new McpSchema.AudioContent(null, MINIMAL_WAV_BASE64, "audio/wav", null))
                .isError(false)
                .build()));
    }

    @Bean
    McpSyncTool testEmbeddedResourceTool(McpJsonMapper jsonMapper) {
        McpSchema.Tool def = McpSchema.Tool.builder("test_embedded_resource", jsonMapper, EMPTY_SCHEMA)
            .description("Returns embedded text resource content for conformance testing")
            .build();
        return McpSyncTool.of(def, (ctx, req) -> McpSyncResponse.result(
            McpSchema.CallToolResult.builder()
                .addContent(new McpSchema.EmbeddedResource(
                    null,
                    new McpSchema.TextResourceContents(
                        "test://embedded-resource",
                        "text/plain",
                        "This is an embedded resource content.",
                        null),
                    null))
                .isError(false)
                .build()));
    }

    @Bean
    McpSyncTool testMultipleContentTypesTool(McpJsonMapper jsonMapper) {
        McpSchema.Tool def = McpSchema.Tool.builder("test_multiple_content_types", jsonMapper, EMPTY_SCHEMA)
            .description("Returns mixed text, image, and embedded resource content")
            .build();
        return McpSyncTool.of(def, (ctx, req) -> McpSyncResponse.result(
            McpSchema.CallToolResult.builder()
                .addContent(McpSchema.TextContent.builder("Multiple content types test:").build())
                .addContent(new McpSchema.ImageContent(null, MINIMAL_PNG_BASE64, "image/png", null))
                .addContent(new McpSchema.EmbeddedResource(
                    null,
                    new McpSchema.TextResourceContents(
                        "test://mixed-content-resource",
                        "application/json",
                        "{\"test\":\"data\",\"value\":123}",
                        null),
                    null))
                .isError(false)
                .build()));
    }

    @Bean
    McpSyncTool testErrorHandlingTool(McpJsonMapper jsonMapper) {
        McpSchema.Tool def = McpSchema.Tool.builder("test_error_handling", jsonMapper, EMPTY_SCHEMA)
            .description("Intentionally returns isError=true for conformance testing")
            .build();
        return McpSyncTool.of(def, (ctx, req) -> McpSyncResponse.result(
            McpSchema.CallToolResult.builder()
                .addContent(McpSchema.TextContent.builder(
                    "This tool intentionally returns an error for testing").build())
                .isError(true)
                .build()));
    }

    @Bean
    McpSyncTool testToolWithProgress(McpJsonMapper jsonMapper) {
        McpSchema.Tool def = McpSchema.Tool.builder("test_tool_with_progress", jsonMapper, EMPTY_SCHEMA)
            .description("Emits 0/100, 50/100, 100/100 SSE progress notifications")
            .build();
        return McpSyncTool.of(def, (ctx, req) -> McpSyncResponse.streaming(notifier -> {
            try {
                notifier.progress(0.0, 100.0, "starting");
                Thread.sleep(50);
                notifier.progress(50.0, 100.0, "halfway");
                Thread.sleep(50);
                notifier.progress(100.0, 100.0, "done");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return McpSchema.CallToolResult.builder()
                .addContent(McpSchema.TextContent.builder("Completed tool execution with progress.").build())
                .isError(false)
                .build();
        }));
    }

    @Bean
    McpSyncTool testMissingCapabilityTool(McpJsonMapper jsonMapper) {
        McpSchema.Tool def = McpSchema.Tool.builder("test_missing_capability", jsonMapper, EMPTY_SCHEMA)
            .description("Requires declared client sampling capability")
            .build();
        return McpSyncTool.of(def, (ctx, req) -> {
            if (ctx.clientCapabilities() == null || !ctx.clientCapabilities().supportsSampling()) {
                throw McpException.missingClientCapability(
                    McpSchema.ClientCapabilities.builder().sampling().build());
            }
            return McpSyncResponse.result(
                McpSchema.CallToolResult.builder()
                    .addContent(McpSchema.TextContent.builder("Sampling capability verified").build())
                    .isError(false)
                    .build());
        });
    }

    @Bean
    McpSyncTool testStreamingElicitationTool(McpJsonMapper jsonMapper) {
        McpSchema.Tool def = McpSchema.Tool.builder("test_streaming_elicitation", jsonMapper, EMPTY_SCHEMA)
            .description("Streams progress then returns InputRequiredResult for stateless elicitation")
            .build();
        return McpSyncTool.of(def, (ctx, req) -> {
            if (ctx.clientCapabilities() == null || !ctx.clientCapabilities().supportsElicitationForm()) {
                throw McpException.missingClientCapability(
                    McpSchema.ClientCapabilities.builder()
                        .elicitation(new McpSchema.ClientCapabilities.Elicitation(
                            new McpSchema.ClientCapabilities.Elicitation.Form(), null))
                        .build());
            }
            if (req.requestState() == null) {
                McpSchema.ElicitFormRequest elicitReq = McpSchema.ElicitFormRequest.builder(
                    "Provide confirmation input",
                    Map.of(
                        "type", "object",
                        "properties", Map.of("confirm", Map.of("type", "boolean")),
                        "required", List.of("confirm")))
                    .build();
                return McpSyncResponse.streaming(notifier -> {
                    notifier.progress(1.0, 2.0, "requesting-input");
                    return McpSchema.InputRequiredResult.builder()
                        .elicit("confirm", elicitReq)
                        .requestState("step=streaming_elicitation")
                        .build();
                });
            }
            return McpSyncResponse.result(
                McpSchema.CallToolResult.builder()
                    .addContent(McpSchema.TextContent.builder("Elicitation completed").build())
                    .isError(false)
                    .build());
        });
    }

    @Bean
    McpSyncTool testLoggingTool(McpJsonMapper jsonMapper) {
        McpSchema.Tool def = McpSchema.Tool.builder("test_logging_tool", jsonMapper, EMPTY_SCHEMA)
            .description("Emits log notifications only when _meta['io.modelcontextprotocol/logLevel'] is requested")
            .build();
        return McpSyncTool.of(def, (ctx, req) -> {
            Object logLevel = ctx.meta() != null ? ctx.meta().get("io.modelcontextprotocol/logLevel") : null;
            if (logLevel != null) {
                return McpSyncResponse.streaming(notifier -> {
                    notifier.notify("notifications/message", Map.of(
                        "level", String.valueOf(logLevel),
                        "logger", "conformance-fixture",
                        "data", "diagnostic log message"));
                    return McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("Logged message at level " + logLevel).build())
                        .isError(false)
                        .build();
                });
            }
            return McpSyncResponse.result(
                McpSchema.CallToolResult.builder()
                    .addContent(McpSchema.TextContent.builder("Executed without log notifications").build())
                    .isError(false)
                    .build());
        });
    }
}
