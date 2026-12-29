package com.example.conformance;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.InputResponses;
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

    @Bean
    McpSyncTool testInputRequiredResultElicitation(McpJsonMapper jsonMapper) {
        McpSchema.Tool def = McpSchema.Tool.builder("test_input_required_result_elicitation", jsonMapper, EMPTY_SCHEMA)
            .description("Returns InputRequiredResult with elicitation inputRequest and completes with user name")
            .build();
        return McpSyncTool.of(def, (ctx, req) -> {
            Map<String, Object> responses = req.inputResponses();
            if (responses == null || !responses.containsKey("user_name")) {
                return McpSyncResponse.result(elicitStringField(
                    "user_name",
                    "What is your name?",
                    "name",
                    null));
            }
            Object raw = responses.get("user_name");
            if (!(raw instanceof Map<?, ?>)) {
                throw McpException.invalidParams("Invalid inputResponses entry for 'user_name': expected object");
            }
            McpSchema.ElicitResult elicit = parseInputResponse(
                responses, "user_name", McpSchema.ElicitResult.class, jsonMapper);
            if (elicit == null || elicit.action() == null) {
                throw McpException.invalidParams("Invalid elicitation response for 'user_name'");
            }
            if (elicit.action() == McpSchema.ElicitResult.Action.ACCEPT) {
                Object nameObj = elicit.content() != null ? elicit.content().get("name") : null;
                if (!(nameObj instanceof String name) || name.isBlank()) {
                    throw McpException.invalidParams("Missing required 'name' string in elicitation response");
                }
                return textResult("Hello, " + name + "!");
            }
            return textResult("Elicitation " + elicit.action().name().toLowerCase() + ".");
        });
    }

    @Bean
    McpSyncTool testInputRequiredResultSampling(McpJsonMapper jsonMapper) {
        McpSchema.Tool def = McpSchema.Tool.builder("test_input_required_result_sampling", jsonMapper, EMPTY_SCHEMA)
            .description("Returns InputRequiredResult with sampling/createMessage inputRequest")
            .build();
        return McpSyncTool.of(def, (ctx, req) -> {
            Map<String, Object> responses = req.inputResponses();
            if (responses == null || !responses.containsKey("capital_question")) {
                McpSchema.CreateMessageRequest samplingReq = McpSchema.CreateMessageRequest.builder(
                    List.of(new McpSchema.SamplingMessage(
                        McpSchema.Role.USER,
                        McpSchema.TextContent.builder("What is the capital of France?").build())),
                    100)
                    .build();
                return McpSyncResponse.result(
                    McpSchema.InputRequiredResult.builder()
                        .createMessage("capital_question", samplingReq)
                        .build());
            }
            McpSchema.CreateMessageResult sampled = parseInputResponse(
                responses, "capital_question", McpSchema.CreateMessageResult.class, jsonMapper);
            String answer = (sampled != null && sampled.content() instanceof McpSchema.TextContent tc)
                ? tc.text()
                : "";
            return textResult("Sampling response: " + answer);
        });
    }

    @Bean
    McpSyncTool testInputRequiredResultListRoots(McpJsonMapper jsonMapper) {
        McpSchema.Tool def = McpSchema.Tool.builder("test_input_required_result_list_roots", jsonMapper, EMPTY_SCHEMA)
            .description("Returns InputRequiredResult with roots/list inputRequest")
            .build();
        return McpSyncTool.of(def, (ctx, req) -> {
            Map<String, Object> responses = req.inputResponses();
            if (responses == null || !responses.containsKey("client_roots")) {
                return McpSyncResponse.result(
                    McpSchema.InputRequiredResult.builder()
                        .listRoots("client_roots")
                        .build());
            }
            McpSchema.ListRootsResult rootsResult = parseInputResponse(
                responses, "client_roots", McpSchema.ListRootsResult.class, jsonMapper);
            List<McpSchema.Root> roots = rootsResult != null && rootsResult.roots() != null
                ? rootsResult.roots()
                : List.of();
            List<String> uris = roots.stream().map(McpSchema.Root::uri).toList();
            return textResult("Received " + roots.size() + " root(s): " + String.join(", ", uris));
        });
    }

    @Bean
    McpSyncTool testInputRequiredResultRequestState(McpJsonMapper jsonMapper) {
        final String expectedState = "conformance-request-state-v1";
        McpSchema.Tool def = McpSchema.Tool.builder("test_input_required_result_request_state", jsonMapper, EMPTY_SCHEMA)
            .description("Returns InputRequiredResult with HMAC-signed requestState round-tripped on retry")
            .build();
        return McpSyncTool.of(def, (ctx, req) -> {
            if (req.requestState() == null) {
                return McpSyncResponse.result(elicitBooleanField(
                    "confirm",
                    "Please confirm",
                    "ok",
                    expectedState));
            }
            if (!expectedState.equals(req.requestState())) {
                throw McpException.invalidParams("Unexpected requestState");
            }
            McpSchema.ElicitResult confirm = parseInputResponse(
                req.inputResponses(), "confirm", McpSchema.ElicitResult.class, jsonMapper);
            if (confirm == null || confirm.action() == null) {
                throw McpException.invalidParams("Missing confirmation elicitation response");
            }
            return textResult("Confirmed: state-ok (" + confirm.action().name() + ")");
        });
    }

    @Bean
    McpSyncTool testInputRequiredResultMultipleInputs(McpJsonMapper jsonMapper) {
        final String expectedState = "conformance-multiple-inputs-v1";
        McpSchema.Tool def = McpSchema.Tool.builder("test_input_required_result_multiple_inputs", jsonMapper, EMPTY_SCHEMA)
            .description("Returns InputRequiredResult requesting elicitation, sampling, and roots/list together")
            .build();
        return McpSyncTool.of(def, (ctx, req) -> {
            if (req.requestState() == null) {
                McpSchema.ElicitFormRequest elicitReq = McpSchema.ElicitFormRequest.builder(
                    "What is your name?",
                    Map.of(
                        "type", "object",
                        "properties", Map.of("name", Map.of("type", "string")),
                        "required", List.of("name")))
                    .build();
                McpSchema.CreateMessageRequest samplingReq = McpSchema.CreateMessageRequest.builder(
                    List.of(new McpSchema.SamplingMessage(
                        McpSchema.Role.USER,
                        McpSchema.TextContent.builder("Generate a greeting").build())),
                    50)
                    .build();
                return McpSyncResponse.result(
                    McpSchema.InputRequiredResult.builder()
                        .elicit("user_name", elicitReq)
                        .createMessage("greeting", samplingReq)
                        .listRoots("client_roots")
                        .requestState(expectedState)
                        .build());
            }
            if (!expectedState.equals(req.requestState())) {
                throw McpException.invalidParams("Unexpected requestState");
            }
            Map<String, Object> responses = req.inputResponses();
            if (responses == null
                    || !responses.containsKey("user_name")
                    || !responses.containsKey("greeting")
                    || !responses.containsKey("client_roots")) {
                throw McpException.invalidParams("Missing one or more required inputResponses keys");
            }
            McpSchema.ElicitResult nameRes = parseInputResponse(
                responses, "user_name", McpSchema.ElicitResult.class, jsonMapper);
            McpSchema.CreateMessageResult greetingRes = parseInputResponse(
                responses, "greeting", McpSchema.CreateMessageResult.class, jsonMapper);
            McpSchema.ListRootsResult rootsRes = parseInputResponse(
                responses, "client_roots", McpSchema.ListRootsResult.class, jsonMapper);
            String name = nameRes != null && nameRes.content() != null
                ? String.valueOf(nameRes.content().get("name"))
                : "";
            String greeting = (greetingRes != null && greetingRes.content() instanceof McpSchema.TextContent tc)
                ? tc.text()
                : "";
            int rootCount = rootsRes != null && rootsRes.roots() != null ? rootsRes.roots().size() : 0;
            return textResult("name=" + name + ",greeting=" + greeting + ",roots=" + rootCount);
        });
    }

    @Bean
    McpSyncTool testInputRequiredResultMultiRound(McpJsonMapper jsonMapper) {
        McpSchema.Tool def = McpSchema.Tool.builder("test_input_required_result_multi_round", jsonMapper, EMPTY_SCHEMA)
            .description("Three-round stateless InputRequiredResult flow with evolving HMAC-signed requestState")
            .build();
        return McpSyncTool.of(def, (ctx, req) -> {
            String state = req.requestState();
            if (state == null) {
                return McpSyncResponse.result(elicitStringField(
                    "step1",
                    "Step 1: What is your name?",
                    "name",
                    "mrtr-round=1"));
            }
            if ("mrtr-round=1".equals(state)) {
                McpSchema.ElicitResult step1 = parseInputResponse(
                    req.inputResponses(), "step1", McpSchema.ElicitResult.class, jsonMapper);
                Object nameObj = step1 != null && step1.content() != null ? step1.content().get("name") : null;
                if (!(nameObj instanceof String name) || name.isBlank()) {
                    throw McpException.invalidParams("Missing required 'name' in step1 response");
                }
                return McpSyncResponse.result(elicitStringField(
                    "step2",
                    "Step 2: What is your favorite color?",
                    "color",
                    "mrtr-round=2;name=" + name));
            }
            if (state.startsWith("mrtr-round=2;")) {
                McpSchema.ElicitResult step2 = parseInputResponse(
                    req.inputResponses(), "step2", McpSchema.ElicitResult.class, jsonMapper);
                Object colorObj = step2 != null && step2.content() != null ? step2.content().get("color") : null;
                if (!(colorObj instanceof String color) || color.isBlank()) {
                    throw McpException.invalidParams("Missing required 'color' in step2 response");
                }
                return textResult("Completed multi-round (" + state + ",color=" + color + ")");
            }
            throw McpException.invalidParams("Invalid multi-round requestState");
        });
    }

    @Bean
    McpSyncTool testInputRequiredResultTamperedState(McpJsonMapper jsonMapper) {
        final String expectedState = "tamper-protected-v1";
        McpSchema.Tool def = McpSchema.Tool.builder("test_input_required_result_tampered_state", jsonMapper, EMPTY_SCHEMA)
            .description("Returns HMAC-protected requestState so tampered tokens are rejected with -32602")
            .build();
        return McpSyncTool.of(def, (ctx, req) -> {
            if (req.requestState() == null) {
                return McpSyncResponse.result(elicitBooleanField(
                    "confirm",
                    "Confirm state integrity",
                    "ok",
                    expectedState));
            }
            if (!expectedState.equals(req.requestState())) {
                throw McpException.invalidParams("Invalid requestState");
            }
            return textResult("Integrity-verified state accepted.");
        });
    }

    @Bean
    McpSyncTool testInputRequiredResultCapabilities(McpJsonMapper jsonMapper) {
        McpSchema.Tool def = McpSchema.Tool.builder("test_input_required_result_capabilities", jsonMapper, EMPTY_SCHEMA)
            .description("Returns InputRequiredResult containing only inputRequests matching declared clientCapabilities")
            .build();
        return McpSyncTool.of(def, (ctx, req) -> {
            if (req.inputResponses() != null && !req.inputResponses().isEmpty()) {
                return textResult("Capability-scoped inputs received.");
            }
            McpSchema.ClientCapabilities caps = ctx.clientCapabilities();
            McpSchema.InputRequiredResult.Builder builder = McpSchema.InputRequiredResult.builder();
            boolean added = false;
            if (caps != null && caps.supportsSampling()) {
                McpSchema.CreateMessageRequest samplingReq = McpSchema.CreateMessageRequest.builder(
                    List.of(new McpSchema.SamplingMessage(
                        McpSchema.Role.USER,
                        McpSchema.TextContent.builder("Capability test prompt").build())),
                    50)
                    .build();
                builder.createMessage("sampling_request", samplingReq);
                added = true;
            }
            if (caps != null && caps.supportsElicitationForm()) {
                McpSchema.ElicitFormRequest elicitReq = McpSchema.ElicitFormRequest.builder(
                    "Capability test elicitation",
                    Map.of(
                        "type", "object",
                        "properties", Map.of("value", Map.of("type", "string")),
                        "required", List.of("value")))
                    .build();
                builder.elicit("elicit_request", elicitReq);
                added = true;
            }
            if (caps != null && caps.supportsRoots()) {
                builder.listRoots("roots_request");
                added = true;
            }
            if (!added) {
                return textResult("No interactive client capabilities declared.");
            }
            return McpSyncResponse.result(builder.build());
        });
    }

    private static McpSchema.InputRequiredResult elicitStringField(
            String key, String message, String fieldName, String requestState) {
        McpSchema.ElicitFormRequest elicitReq = McpSchema.ElicitFormRequest.builder(
            message,
            Map.of(
                "type", "object",
                "properties", Map.of(fieldName, Map.of("type", "string")),
                "required", List.of(fieldName)))
            .build();
        McpSchema.InputRequiredResult.Builder builder = McpSchema.InputRequiredResult.builder()
            .elicit(key, elicitReq);
        if (requestState != null) {
            builder.requestState(requestState);
        }
        return builder.build();
    }

    private static McpSchema.InputRequiredResult elicitBooleanField(
            String key, String message, String fieldName, String requestState) {
        McpSchema.ElicitFormRequest elicitReq = McpSchema.ElicitFormRequest.builder(
            message,
            Map.of(
                "type", "object",
                "properties", Map.of(fieldName, Map.of("type", "boolean")),
                "required", List.of(fieldName)))
            .build();
        McpSchema.InputRequiredResult.Builder builder = McpSchema.InputRequiredResult.builder()
            .elicit(key, elicitReq);
        if (requestState != null) {
            builder.requestState(requestState);
        }
        return builder.build();
    }

    private static <T> T parseInputResponse(
            Map<String, Object> responses, String key, Class<T> type, McpJsonMapper jsonMapper) {
        try {
            return InputResponses.get(responses, key, type, jsonMapper);
        } catch (RuntimeException ex) {
            throw McpException.invalidParams("Invalid inputResponses entry for '" + key + "'");
        }
    }

    private static McpSyncResponse<McpSchema.CallToolOutcome> textResult(String text) {
        return McpSyncResponse.result(
            McpSchema.CallToolResult.builder()
                .addContent(McpSchema.TextContent.builder(text).build())
                .isError(false)
                .build());
    }
}
