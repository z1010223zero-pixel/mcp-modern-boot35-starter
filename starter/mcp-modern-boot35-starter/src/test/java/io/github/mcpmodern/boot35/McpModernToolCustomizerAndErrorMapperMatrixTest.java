package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.observation.ObservationRegistry;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.security.access.AccessDeniedException;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpModernToolCustomizerAndErrorMapperMatrixTest {
    private final DefaultMcpToolErrorMapper mapper = new DefaultMcpToolErrorMapper();
    private final McpModernServerAutoConfiguration config = new McpModernServerAutoConfiguration();

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t", "\r\n", "closed\r\nprivate detail", "closed\nextra", "closed\rmore"})
    void unsafeOrMissingPublicMessageFallsBack(String message) {
        var cause = new IllegalStateException("private detail");
        var business = new McpPublicBusinessException(message, cause);
        assertThat(business.getCause()).isSameAs(cause);
        assertThat(business.getMessage()).isEqualTo(message);
        assertThat(mapper.mapError(business)).isEqualTo("BUSINESS_ERROR: business rule rejected");
        assertThat(new DefaultMcpToolErrorMapper(Set.of(IllegalArgumentException.class))
            .mapError(new IllegalArgumentException(message))).isEqualTo("BUSINESS_ERROR: business rule rejected");
    }

    @Test
    void suppressedExceptionsCannotMakePrivateDetailsPublic() {
        var failure = new RuntimeException("private\r\ninternal");
        failure.addSuppressed(new McpPublicBusinessException("suppressed"));
        assertThat(mapper.mapError(null)).isEqualTo(DefaultMcpToolErrorMapper.PUBLIC_INTERNAL_TOOL_ERROR);
        assertThat(mapper.mapError(failure)).isEqualTo(DefaultMcpToolErrorMapper.PUBLIC_INTERNAL_TOOL_ERROR);
        var business = new McpPublicBusinessException("closed", failure);
        business.addSuppressed(new IllegalStateException("hidden"));
        assertThat(mapper.mapError(business)).isEqualTo("BUSINESS_ERROR: closed");
    }

    @Test
    void denialWinsEvenBelowAnAllowlistedException() {
        var denied = new AccessDeniedException("private");
        denied.addSuppressed(new McpPublicBusinessException("ignored"));
        assertThat(mapper.mapError(new McpPublicBusinessException("closed", denied))).isEqualTo("ACCESS_DENIED");
    }

    private static McpSyncTool tool(String name, McpSyncTool.Handler handler) {
        var json = new JacksonMcpJsonMapper(new ObjectMapper());
        return McpSyncTool.of(McpSchema.Tool.builder(name, json, "{\"type\":\"object\"}").build(), handler);
    }

    private record Wrapper(int order, List<String> calls) implements McpModernToolCustomizer, Ordered {
        @Override public int getOrder() { return order; }

        @Override
        public McpSyncTool customize(McpSyncTool input) {
            return McpSyncTool.of(input.definition(), (ctx, req) -> {
                calls.add(order + "-" + input.definition().name());
                return input.handler().call(ctx, req);
            });
        }
    }

    @Test
    void orderedCustomizersWrapBothExplicitAndContributedTools() throws Exception {
        var calls = new ArrayList<String>();
        McpSyncTool.Handler handler = (ctx, req) -> {
            calls.add("delegate");
            return McpSyncResponse.result(McpSchema.CallToolResult.builder().isError(false).build());
        };
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean("late", Wrapper.class, () -> new Wrapper(2, calls));
            context.registerBean("early", Wrapper.class, () -> new Wrapper(1, calls));
            context.refresh();
            var repo = config.mcpModernSyncToolRepository(List.of(tool("direct", handler)),
                List.of(List::of, () -> List.of(tool("source", handler))),
                context.getBeanProvider(McpModernToolCustomizer.class));
            for (String name : List.of("direct", "source")) {
                repo.find(null, name).handler().call(null, null);
            }
            assertThat(calls).containsExactly("2-direct", "1-direct", "delegate", "2-source", "1-source", "delegate");
        }
    }

    @Test
    void duplicateNamesAcrossSourcesFailRegistration() {
        var input = tool("duplicate", (ctx, req) -> null);
        McpModernToolSource source = () -> List.of(input);
        try (var context = new AnnotationConfigApplicationContext()) {
            context.refresh();
            assertThatThrownBy(() -> config.mcpModernSyncToolRepository(List.of(), List.of(source, source),
                context.getBeanProvider(McpModernToolCustomizer.class)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Duplicate MCP tool name");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void observationSanitizesSyncAndDetachedStreamFailures(boolean stream) {
        var registry = ObservationRegistry.create();
        var recorder = new McpModernObservationRealHttpTest.RecordingObservationHandler();
        registry.observationConfig().observationHandler(recorder);
        var failure = new IllegalStateException("private\r\ninternal");
        failure.addSuppressed(new RuntimeException("hidden"));
        var input = tool("probe", (ctx, req) -> {
            if (stream) {
                return McpSyncResponse.streaming(notifier -> { throw failure; });
            }
            throw failure;
        });
        var observed = new McpModernToolObservationCustomizer(registry).customize(input);
        assertThat(observed.definition()).isSameAs(input.definition());
        assertThatThrownBy(() -> {
            var response = observed.handler().call(null, null);
            if (response instanceof McpSyncResponse.Streaming<?> body) {
                body.body().run(null);
            }
        }).isSameAs(failure);
        assertThat(registry.getCurrentObservation()).isNull();
        assertThat(recorder.activeCount.get()).isZero();
        assertThat(recorder.completed).hasSize(stream ? 2 : 1);
        var event = recorder.completed.get(recorder.completed.size() - 1);
        assertThat(event.lowCardinalityTags()).containsEntry("mcp.tool.outcome", "exception")
            .containsEntry("mcp.tool.mode", stream ? "streaming" : "sync");
        assertThat(event.error()).isInstanceOf(McpModernObservationException.class).hasNoCause()
            .hasMessage(stream ? "streaming_tool_exception" : "tool_execution_exception");
        assertThat(event.error().getSuppressed()).isEmpty();
        assertThat(event.fullContextSnapshot()).doesNotContain("private", "internal", "hidden");
    }
}
