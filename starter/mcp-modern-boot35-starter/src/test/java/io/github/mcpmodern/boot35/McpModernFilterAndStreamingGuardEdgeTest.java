package io.github.mcpmodern.boot35;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.modern.McpSchema;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class McpModernFilterAndStreamingGuardEdgeTest {

    @Test
    void observationFilterCompletesCleanlyWhenAsyncCompletesBeforeListenerRegistration() throws Exception {
        AtomicReference<Observation.Context> stoppedContext = new AtomicReference<>();
        AtomicBoolean errorSeen = new AtomicBoolean(false);
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(new ObservationHandler<Observation.Context>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return McpModernObservationFilter.OBSERVATION_NAME.equals(context.getName());
            }

            @Override
            public void onError(Observation.Context context) {
                errorSeen.set(true);
            }

            @Override
            public void onStop(Observation.Context context) {
                stoppedContext.set(context);
            }
        });

        HttpServletRequest req = (HttpServletRequest) Proxy.newProxyInstance(
                HttpServletRequest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getMethod" -> "POST";
                    case "getHeader" -> "Mcp-Method".equals(args[0]) ? "tools/call"
                            : "MCP-Protocol-Version".equals(args[0]) ? "2026-07-28" : null;
                    case "isAsyncStarted" -> true;
                    case "getAsyncContext" -> throw new IllegalStateException("Async already completed");
                    default -> null;
                }
        );

        HttpServletResponse res = (HttpServletResponse) Proxy.newProxyInstance(
                HttpServletResponse.class.getClassLoader(),
                new Class<?>[]{HttpServletResponse.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getStatus" -> 200;
                    case "isCommitted" -> true;
                    default -> null;
                }
        );

        AtomicBoolean cleanupRan = new AtomicBoolean(false);
        FilterChain chain = (r, s) -> assertTrue(
                McpModernObservationFilter.registerUnfinishedStreamCleanup(() -> cleanupRan.set(true)));

        new McpModernObservationFilter(registry).doFilter(req, res, chain);

        assertTrue(cleanupRan.get(), "registered unfinished-stream cleanup must run");
        assertFalse(errorSeen.get(), "completed async race must not record SERVER_ERROR");
        Observation.Context ctx = stoppedContext.get();
        assertNotNull(ctx, "observation must be stopped cleanly");
        assertEquals("200", ctx.getLowCardinalityKeyValue("http.status").getValue());
        assertEquals("SUCCESS", ctx.getLowCardinalityKeyValue("outcome").getValue());
    }

    @Test
    void streamingGuardRejectsNullWorkAndSanitizesNullOutcomeAndShutdown() {
        McpSyncStreamingGuard guard = new McpSyncStreamingGuard(
                Duration.ofMillis(200), 1, 0, Duration.ofMillis(200), new DefaultMcpToolErrorMapper());
        try {
            assertThrows(NullPointerException.class, () -> guard.execute(null));
            assertThrows(NullPointerException.class, () -> guard.execute(Duration.ofMillis(50), null));
            assertThrows(NullPointerException.class, () -> guard.execute(McpTransportContext.create(Map.of()), null));
            assertThrows(NullPointerException.class,
                    () -> guard.execute(McpTransportContext.create(Map.of()), Duration.ofMillis(50), null));
            assertThrows(NullPointerException.class, () -> guard.runBounded(Duration.ofMillis(50), null));

            McpSchema.CallToolOutcome nullOutcome = guard.runBounded(Duration.ofMillis(0), () -> null);
            assertInstanceOf(McpSchema.CallToolResult.class, nullOutcome);
            McpSchema.CallToolResult res = (McpSchema.CallToolResult) nullOutcome;
            assertTrue(Boolean.TRUE.equals(res.isError()));
            assertEquals(DefaultMcpToolErrorMapper.PUBLIC_INTERNAL_TOOL_ERROR,
                    ((McpSchema.TextContent) res.content().get(0)).text());
        } finally {
            guard.destroy();
        }

        McpSchema.CallToolOutcome afterShutdown = guard.runBounded(
                Duration.ofMillis(50),
                () -> McpSchema.CallToolResult.builder().addContent(McpSchema.TextContent.builder("ok").build()).build());
        assertEquals(McpSyncStreamingGuard.STREAM_SHUTTING_DOWN_ERROR,
                ((McpSchema.TextContent) ((McpSchema.CallToolResult) afterShutdown).content().get(0)).text());
    }
}
