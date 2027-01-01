package io.github.mcpmodern.boot35;

import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.feature.McpSyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.ToolsPage;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.observation.web.servlet.WebMvcObservationAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.security.servlet.ManagementWebSecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real embedded Tomcat 10.1.55 + JDK HttpClient integration tests for optional Micrometer Observation:
 * 1. Sync requests (server/discover, tools/call success/tool_error/input_required/exception) + untrusted
 *    high-cardinality header collapsing + parent-child observation linkage.
 * 2. Real async SSE streaming observation lifecycle: both request and tool observations stay open while
 *    in-flight after step-1 and stop exactly once with streaming tags after stream completion.
 * 3. Condition matrix: disabled via property, absent ObservationRegistry, or disabled MCP server.
 * 4. Telemetry data minimization (DOT-012): full Observation.Context inspection on sync & streaming failures
 *    verifying sanitized error categories, zero PII/secret leakage, and unchanged public protocol/business
 *    error semantics with observation enabled vs disabled.
 * 5. Async fault & early-cancellation accuracy (DOT-013): committed vs uncommitted async timeout & error
 *    distinguish client-received HTTP status from termination outcome, and early abort before streaming body
 *    execution stops the tool observation cleanly with zero active leaks.
 */
class McpModernObservationRealHttpTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final String SHARED_HMAC_SECRET =
        "starter-observation-test-hmac-secret-0123456789abcdef";

    private static final String SYNTH_SYNC_EX_SECRET = "SYNTH_SYNC_EX_SECRET_8822";
    private static final String SYNTH_SYNC_CAUSE_SECRET = "SYNTH_SYNC_CAUSE_SECRET_8823";
    private static final String SYNTH_STREAM_EX_SECRET = "SYNTH_STREAM_EX_SECRET_9933";
    private static final String SYNTH_STREAM_CAUSE_SECRET = "SYNTH_STREAM_CAUSE_SECRET_9934";
    private static final String SYNTH_BIZ_ERR_MARKER = "SYNTH_BIZ_ERR_4455";
    private static final String SYNTH_ASYNC_ERR_SECRET = "SYNTH_ASYNC_ERR_SECRET_5566";

    private static final Set<String> SAFE_ERROR_CATEGORIES = Set.of(
        McpModernObservationException.CATEGORY_TOOL_EXECUTION,
        McpModernObservationException.CATEGORY_STREAMING_TOOL,
        McpModernObservationException.CATEGORY_REQUEST_PROCESSING,
        McpModernObservationException.CATEGORY_ASYNC_TIMEOUT,
        McpModernObservationException.CATEGORY_ASYNC_ERROR
    );

    record RecordedObservation(
        String name,
        String contextualName,
        String parentName,
        Map<String, String> lowCardinalityTags,
        Map<String, String> highCardinalityTags,
        Map<String, String> allKeyValues,
        Throwable error,
        String fullContextSnapshot
    ) {}

    static final class RecordingObservationHandler implements ObservationHandler<Observation.Context> {
        final AtomicInteger startedCount = new AtomicInteger();
        final AtomicInteger stoppedCount = new AtomicInteger();
        final AtomicInteger activeCount = new AtomicInteger();
        final CopyOnWriteArrayList<RecordedObservation> completed = new CopyOnWriteArrayList<>();

        @Override
        public boolean supportsContext(Observation.Context context) {
            return true;
        }

        @Override
        public void onStart(Observation.Context context) {
            startedCount.incrementAndGet();
            activeCount.incrementAndGet();
        }

        @Override
        public void onStop(Observation.Context context) {
            Map<String, String> lowTags = new LinkedHashMap<>();
            for (KeyValue kv : context.getLowCardinalityKeyValues()) {
                lowTags.put(kv.getKey(), kv.getValue());
            }
            Map<String, String> highTags = new LinkedHashMap<>();
            for (KeyValue kv : context.getHighCardinalityKeyValues()) {
                highTags.put(kv.getKey(), kv.getValue());
            }
            Map<String, String> allTags = new LinkedHashMap<>();
            for (KeyValue kv : context.getAllKeyValues()) {
                allTags.put(kv.getKey(), kv.getValue());
            }
            String parentName = context.getParentObservation() != null
                ? context.getParentObservation().getContextView().getName()
                : null;
            Throwable err = context.getError();
            StringBuilder snapshot = new StringBuilder();
            snapshot.append("context=").append(context);
            if (err != null) {
                snapshot.append(" | errClass=").append(err.getClass().getName())
                    .append(" | errMsg=").append(err.getMessage())
                    .append(" | errStr=").append(err)
                    .append(" | errCause=").append(err.getCause())
                    .append(" | errSuppressed=").append(Arrays.toString(err.getSuppressed()))
                    .append(" | errStack=").append(Arrays.toString(err.getStackTrace()));
            }
            completed.add(new RecordedObservation(
                context.getName(),
                context.getContextualName(),
                parentName,
                lowTags,
                highTags,
                allTags,
                err,
                snapshot.toString()
            ));
            activeCount.decrementAndGet();
            stoppedCount.incrementAndGet();
        }

        void reset() {
            startedCount.set(0);
            stoppedCount.set(0);
            activeCount.set(0);
            completed.clear();
        }
    }

    static final class StreamObservationGate {
        final CountDownLatch step1Sent = new CountDownLatch(1);
        final CountDownLatch allowStep2 = new CountDownLatch(1);
        final AtomicBoolean bodyFinished = new AtomicBoolean(false);
    }

    // These fixtures control the registry and assert exact observation counts, including no registry.
    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, ManagementWebSecurityAutoConfiguration.class,
        ObservationAutoConfiguration.class, WebMvcObservationAutoConfiguration.class})
    private @interface EnableTestAutoConfiguration {}

    @Configuration
    @EnableTestAutoConfiguration
    static class ObservedStarterApp {

        @Bean
        RecordingObservationHandler recordingHandler() {
            return new RecordingObservationHandler();
        }

        @Bean
        ObservationRegistry observationRegistry(RecordingObservationHandler handler) {
            ObservationRegistry registry = ObservationRegistry.create();
            registry.observationConfig().observationHandler(handler);
            return registry;
        }

        @Bean
        StreamObservationGate streamObservationGate() {
            return new StreamObservationGate();
        }

        @Bean
        McpSyncTool okTool(McpJsonMapper jsonMapper) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("obs_ok", jsonMapper, """
                    {"type":"object","properties":{"secretInput":{"type":"string"}}}
                    """).description("Successful sync tool").build(),
                (ctx, req) -> McpSyncResponse.result(
                    McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("ok").build())
                        .isError(false)
                        .build())
            );
        }

        @Bean
        McpSyncTool businessErrorTool(McpJsonMapper jsonMapper) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("obs_tool_error", jsonMapper, "{\"type\":\"object\",\"properties\":{}}")
                    .description("Tool returning isError=true").build(),
                (ctx, req) -> McpSyncResponse.result(
                    McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("BUSINESS_ERROR: " + SYNTH_BIZ_ERR_MARKER).build())
                        .isError(true)
                        .build())
            );
        }

        @Bean
        McpSyncTool inputRequiredTool(McpJsonMapper jsonMapper) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("obs_elicit", jsonMapper, "{\"type\":\"object\",\"properties\":{}}")
                    .description("Tool returning InputRequiredResult").build(),
                (ctx, req) -> {
                    McpSchema.ElicitFormRequest elicitReq = McpSchema.ElicitFormRequest.builder(
                        "Confirm",
                        Map.of("type", "object", "properties", Map.of("ok", Map.of("type", "boolean")))
                    ).build();
                    return McpSyncResponse.result(
                        McpSchema.InputRequiredResult.builder()
                            .elicit("confirm", elicitReq)
                            .requestState("step=1")
                            .build());
                }
            );
        }

        @Bean
        McpSyncTool throwingTool(McpJsonMapper jsonMapper) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("obs_boom", jsonMapper, """
                    {"type":"object","properties":{"secretInput":{"type":"string"}}}
                    """).description("Tool throwing uncaught exception with synthetic secret").build(),
                (ctx, req) -> {
                    RuntimeException root = new IllegalArgumentException(SYNTH_SYNC_CAUSE_SECRET);
                    throw new IllegalStateException("obs-boom " + SYNTH_SYNC_EX_SECRET, root);
                }
            );
        }

        @Bean
        McpSyncTool streamingThrowingTool(McpJsonMapper jsonMapper) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("obs_stream_boom", jsonMapper, """
                    {"type":"object","properties":{"secretInput":{"type":"string"}}}
                    """).description("Streaming tool throwing uncaught exception with synthetic secret").build(),
                (ctx, req) -> McpSyncResponse.streaming(notifier -> {
                    notifier.progress(0.5, 1.0, "stream-boom-step-1");
                    RuntimeException root = new IllegalArgumentException(SYNTH_STREAM_CAUSE_SECRET);
                    throw new IllegalStateException("stream-boom " + SYNTH_STREAM_EX_SECRET, root);
                })
            );
        }

        @Bean
        McpSyncTool streamingTool(
                McpJsonMapper jsonMapper,
                McpSyncStreamingGuard guard,
                StreamObservationGate gate) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("obs_stream", jsonMapper, "{\"type\":\"object\",\"properties\":{}}")
                    .description("Streaming SSE tool for async observation lifecycle verification").build(),
                (ctx, req) -> McpSyncResponse.streaming(notifier -> {
                    try {
                        return guard.runBounded(Duration.ofSeconds(10), () -> {
                            notifier.progress(0.5, 1.0, "obs-step-1");
                            gate.step1Sent.countDown();
                            boolean released = gate.allowStep2.await(8, TimeUnit.SECONDS);
                            if (!released) {
                                throw new IllegalStateException("Stream gate timed out");
                            }
                            notifier.progress(1.0, 1.0, "obs-step-2");
                            return McpSchema.CallToolResult.builder()
                                .addContent(McpSchema.TextContent.builder("obs-stream-done").build())
                                .isError(false)
                                .build();
                        });
                    } finally {
                        gate.bodyFinished.set(true);
                    }
                })
            );
        }
    }

    @Configuration
    @EnableTestAutoConfiguration
    static class NoRegistryStarterApp {
        @Bean
        McpSyncTool minimalTool(McpJsonMapper jsonMapper) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("minimal_ping", jsonMapper, "{\"type\":\"object\",\"properties\":{}}")
                    .description("Minimal tool without ObservationRegistry").build(),
                (ctx, req) -> McpSyncResponse.result(
                    McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("pong").build())
                        .isError(false)
                        .build())
            );
        }
    }

    @Configuration
    @EnableTestAutoConfiguration
    static class DisabledServerWithRegistryApp {
        @Bean
        ObservationRegistry observationRegistry() {
            return ObservationRegistry.create();
        }
    }

    @Configuration
    @EnableTestAutoConfiguration
    static class CustomToolRepositoryApp {
        @Bean
        RecordingObservationHandler recordingHandler() {
            return new RecordingObservationHandler();
        }

        @Bean
        ObservationRegistry observationRegistry(RecordingObservationHandler handler) {
            ObservationRegistry registry = ObservationRegistry.create();
            registry.observationConfig().observationHandler(handler);
            return registry;
        }

        @Bean
        McpSyncToolRepository customToolRepository(McpJsonMapper jsonMapper) {
            McpSyncTool tool = McpSyncTool.of(
                McpSchema.Tool.builder("custom_repo_ping", jsonMapper, "{\"type\":\"object\",\"properties\":{}}")
                    .description("Tool served from host-replaced McpSyncToolRepository").build(),
                (ctx, req) -> McpSyncResponse.result(
                    McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("custom-repo-pong").build())
                        .isError(false)
                        .build())
            );
            return new McpSyncToolRepository() {
                @Override
                public ToolsPage list(McpRequestContext ctx, String cursor) {
                    return ToolsPage.of(java.util.List.of(tool.definition()));
                }

                @Override
                public McpSyncTool find(McpRequestContext ctx, String name) {
                    return "custom_repo_ping".equals(name) ? tool : null;
                }
            };
        }
    }

    /**
     * Real embedded Tomcat app mounting McpModernObservationFilter over controlled async-fault and
     * early-cancel-before-stream-body Servlet endpoints for deterministic DOT-013 verification.
     */
    @Configuration
    @EnableTestAutoConfiguration
    static class AsyncFaultHarnessApp {

        @Bean
        RecordingObservationHandler recordingHandler() {
            return new RecordingObservationHandler();
        }

        @Bean
        ObservationRegistry observationRegistry(RecordingObservationHandler handler) {
            ObservationRegistry registry = ObservationRegistry.create();
            registry.observationConfig().observationHandler(handler);
            return registry;
        }

        @Bean
        AtomicBoolean unstartedStreamBodyExecuted() {
            return new AtomicBoolean(false);
        }

        @Bean
        FilterRegistrationBean<McpModernObservationFilter> faultObservationFilter(ObservationRegistry registry) {
            FilterRegistrationBean<McpModernObservationFilter> reg =
                new FilterRegistrationBean<>(new McpModernObservationFilter(registry));
            reg.setName("faultObservationFilter");
            reg.addUrlPatterns("/mcp-fault/*");
            reg.setAsyncSupported(true);
            reg.setDispatcherTypes(EnumSet.of(DispatcherType.REQUEST));
            return reg;
        }

        @Bean
        ServletRegistrationBean<HttpServlet> faultHarnessServlet(
                ObservationRegistry registry,
                McpJsonMapper jsonMapper,
                AtomicBoolean unstartedStreamBodyExecuted) {
            McpModernToolObservationCustomizer customizer = new McpModernToolObservationCustomizer(registry);
            McpSyncTool wrappedStreamTool = customizer.customize(McpSyncTool.of(
                McpSchema.Tool.builder("early_cancel_stream", jsonMapper, "{\"type\":\"object\",\"properties\":{}}")
                    .description("Streaming tool whose body is never executed on early abort").build(),
                (ctx, req) -> McpSyncResponse.streaming(notifier -> {
                    unstartedStreamBodyExecuted.set(true);
                    return McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("should-not-run").build())
                        .isError(false)
                        .build();
                })
            ));

            HttpServlet servlet = new HttpServlet() {
                @Override
                protected void doPost(HttpServletRequest req, HttpServletResponse resp)
                        throws ServletException, IOException {
                    String path = req.getPathInfo();
                    if ("/uncommitted-timeout".equals(path)) {
                        AsyncContext ac = req.startAsync();
                        ac.setTimeout(150L);
                    } else if ("/committed-timeout".equals(path)) {
                        resp.setStatus(HttpServletResponse.SC_OK);
                        resp.setContentType("text/event-stream;charset=UTF-8");
                        PrintWriter w = resp.getWriter();
                        w.write("data: committed-timeout-frame-1\n\n");
                        w.flush();
                        resp.flushBuffer();
                        AsyncContext ac = req.startAsync();
                        ac.setTimeout(200L);
                    } else if ("/uncommitted-error".equals(path)) {
                        AsyncContext ac = req.startAsync();
                        ac.setTimeout(5000L);
                        ac.dispatch("/mcp-fault/throw-async-error");
                    } else if ("/committed-error".equals(path)) {
                        resp.setStatus(HttpServletResponse.SC_OK);
                        resp.setContentType("text/event-stream;charset=UTF-8");
                        PrintWriter w = resp.getWriter();
                        w.write("data: committed-error-frame-1\n\n");
                        w.flush();
                        resp.flushBuffer();
                        AsyncContext ac = req.startAsync();
                        ac.setTimeout(5000L);
                        ac.dispatch("/mcp-fault/throw-async-error");
                    } else if ("/throw-async-error".equals(path)) {
                        throw new ServletException("async-boom " + SYNTH_ASYNC_ERR_SECRET);
                    } else if ("/early-cancel-stream".equals(path)) {
                        // Tool handler returns McpSyncResponse.Streaming (starting child tool observation),
                        // but the transport aborts with 406 BEFORE ever invoking streaming.body().run(...)
                        McpSyncResponse<McpSchema.CallToolOutcome> response =
                            wrappedStreamTool.handler().call(null, null);
                        assertThat(response).isInstanceOf(McpSyncResponse.Streaming.class);
                        resp.setStatus(HttpServletResponse.SC_NOT_ACCEPTABLE);
                        resp.setContentType("application/json");
                        resp.getWriter().write("{\"error\":\"stream_not_accepted\"}");
                    } else {
                        resp.setStatus(HttpServletResponse.SC_NOT_FOUND);
                    }
                }
            };
            ServletRegistrationBean<HttpServlet> reg = new ServletRegistrationBean<>(servlet, "/mcp-fault/*");
            reg.setName("faultHarnessServlet");
            reg.setAsyncSupported(true);
            return reg;
        }
    }

    /**
     * Real embedded Tomcat app where the host replaces mcpModernObservationFilterRegistration with a
     * custom pass-through Filter (bypassing McpModernObservationFilter's request cleanup association),
     * verifying DOT-016 deterministic start/stop for both abandoned and executed streaming tool bodies.
     */
    @Configuration
    @EnableTestAutoConfiguration
    static class HostReplacedFilterApp {

        @Bean
        RecordingObservationHandler recordingHandler() {
            return new RecordingObservationHandler();
        }

        @Bean
        ObservationRegistry observationRegistry(RecordingObservationHandler handler) {
            ObservationRegistry registry = ObservationRegistry.create();
            registry.observationConfig().observationHandler(handler);
            return registry;
        }

        @Bean
        AtomicBoolean detachedAbandonedBodyExecuted() {
            return new AtomicBoolean(false);
        }

        @Bean(name = "mcpModernObservationFilterRegistration")
        FilterRegistrationBean<jakarta.servlet.Filter> customHostFilter() {
            FilterRegistrationBean<jakarta.servlet.Filter> reg = new FilterRegistrationBean<>(
                (request, response, chain) -> chain.doFilter(request, response));
            reg.setName("customHostObservationFilter");
            reg.addUrlPatterns("/mcp", "/mcp-detached/*");
            reg.setAsyncSupported(true);
            return reg;
        }

        @Bean
        McpSyncTool detachedRunningStreamTool(McpJsonMapper jsonMapper) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("detached_stream_ok", jsonMapper, "{\"type\":\"object\",\"properties\":{}}")
                    .description("Streaming tool running under host-replaced filter").build(),
                (ctx, req) -> McpSyncResponse.streaming(notifier -> {
                    notifier.progress(1.0, 1.0, "detached-step-1");
                    return McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("detached-stream-done").build())
                        .isError(false)
                        .build();
                })
            );
        }

        @Bean
        ServletRegistrationBean<HttpServlet> detachedAbandonServlet(
                McpModernToolCustomizer customizer,
                McpJsonMapper jsonMapper,
                AtomicBoolean detachedAbandonedBodyExecuted) {
            McpSyncTool wrappedTool = customizer.customize(McpSyncTool.of(
                McpSchema.Tool.builder("detached_abandon_stream", jsonMapper, "{\"type\":\"object\",\"properties\":{}}")
                    .description("Streaming tool whose body is abandoned without McpModernObservationFilter").build(),
                (ctx, req) -> McpSyncResponse.streaming(notifier -> {
                    detachedAbandonedBodyExecuted.set(true);
                    return McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("never-runs").build())
                        .isError(false)
                        .build();
                })
            ));
            HttpServlet servlet = new HttpServlet() {
                @Override
                protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
                    McpSyncResponse<McpSchema.CallToolOutcome> response =
                        wrappedTool.handler().call(null, null);
                    assertThat(response).isInstanceOf(McpSyncResponse.Streaming.class);
                    // Abandon streaming body without ever invoking streaming.body().run(...)
                    resp.setStatus(HttpServletResponse.SC_NOT_ACCEPTABLE);
                    resp.setContentType("application/json");
                    resp.getWriter().write("{\"error\":\"detached_abandoned\"}");
                }
            };
            ServletRegistrationBean<HttpServlet> reg = new ServletRegistrationBean<>(servlet, "/mcp-detached/*");
            reg.setName("detachedAbandonServlet");
            return reg;
        }
    }

    private static void assertZeroSensitiveDataLeakage(RecordedObservation obs, String... syntheticMarkers) {
        if (McpModernObservationFilter.OBSERVATION_NAME.equals(obs.name())) {
            assertThat(obs.lowCardinalityTags()).containsOnlyKeys(
                "http.method", "mcp.method", "mcp.protocol.version", "http.status", "outcome");
        } else {
            assertThat(obs.name()).isEqualTo(McpModernToolObservationCustomizer.OBSERVATION_NAME);
            assertThat(obs.lowCardinalityTags()).containsOnlyKeys(
                "mcp.tool.name", "mcp.tool.mode", "mcp.tool.outcome");
        }
        assertThat(obs.highCardinalityTags()).isEmpty();
        assertThat(obs.contextualName()).isNull();
        if (obs.error() != null) {
            assertThat(obs.error()).isInstanceOf(McpModernObservationException.class);
            assertThat(obs.error().getCause()).isNull();
            assertThat(obs.error().getSuppressed()).isEmpty();
            assertThat(obs.error().getStackTrace()).isEmpty();
            assertThat(SAFE_ERROR_CATEGORIES).contains(obs.error().getMessage());
        }
        for (String marker : syntheticMarkers) {
            assertThat(obs.name()).doesNotContain(marker);
            assertThat(obs.lowCardinalityTags().toString()).doesNotContain(marker);
            assertThat(obs.allKeyValues().toString()).doesNotContain(marker);
            assertThat(obs.fullContextSnapshot()).doesNotContain(marker);
        }
    }

    @Test
    void requestFailuresCollapseDistinctCredentialsAndExceptionDetailsToOneTagSet() {
        var handler = new RecordingObservationHandler();
        var registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(handler);
        var filter = new McpModernObservationAutoConfiguration()
            .mcpModernObservationFilterRegistration(new McpModernServerProperties(), registry).getFilter();
        for (int i = 0; i < 16; i++) {
            String token = "synthetic-token-" + i;
            String password = "synthetic-password-" + i;
            var request = new MockHttpServletRequest("CUSTOM" + i, "/mcp");
            request.addHeader("Authorization", "Bearer " + token);
            request.addHeader("Mcp-Method", "unknown/" + token);
            request.addHeader("MCP-Protocol-Version", "version-" + i);
            var failure = new ServletException("authentication failed for " + token,
                new IllegalArgumentException("password=" + password));
            assertThatThrownBy(() -> filter.doFilter(request, new MockHttpServletResponse(),
                (req, res) -> { throw failure; })).isSameAs(failure);
            assertThat(handler.completed).hasSize(i + 1);
            var obs = handler.completed.get(i);
            assertZeroSensitiveDataLeakage(obs, token, password, "authentication failed", "Bearer ");
            assertThat(obs.error()).hasMessage("request_processing_exception");
            assertThat(obs.lowCardinalityTags()).isEqualTo(Map.of(
                "http.method", "other", "mcp.method", "unknown", "mcp.protocol.version", "other",
                "http.status", "500", "outcome", "SERVER_ERROR"));
        }
        assertThat(handler.activeCount.get()).isZero();
    }

    private static HttpResponse<String> postMcp(
            HttpClient http, int port, String protocolVersion, String mcpMethod, String mcpName, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:" + port + "/mcp"))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(body));
        if (protocolVersion != null) {
            builder.header("MCP-Protocol-Version", protocolVersion);
        }
        if (mcpMethod != null) {
            builder.header("Mcp-Method", mcpMethod);
        }
        if (mcpName != null) {
            builder.header("Mcp-Name", mcpName);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void awaitStopped(RecordingObservationHandler handler, int expectedStopped) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (handler.stoppedCount.get() < expectedStopped && System.nanoTime() < deadline) {
            Thread.sleep(20L);
        }
    }

    @Test
    void syncRequestsAndToolsRecordBoundedObservationsWithParentLinkageAndZeroPiiLeakage() throws Exception {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(ObservedStarterApp.class)
            .run(
                "--server.port=0",
                "--mcp.modern.server.state.hmac-secret=" + SHARED_HMAC_SECRET
            )) {
            int port = ((ServletWebServerApplicationContext) ctx).getWebServer().getPort();
            RecordingObservationHandler handler = ctx.getBean(RecordingObservationHandler.class);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

            // 1. server/discover -> request observation only
            handler.reset();
            String discoverReq = """
                {"jsonrpc":"2.0","id":1,"method":"server/discover","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{}}}}
                """.formatted(PROTOCOL_VERSION);
            HttpResponse<String> discResp = postMcp(http, port, PROTOCOL_VERSION, "server/discover", null, discoverReq);
            assertThat(discResp.statusCode()).isEqualTo(200);
            assertThat(handler.activeCount.get()).isZero();
            assertThat(handler.completed).hasSize(1);
            RecordedObservation discObs = handler.completed.get(0);
            assertThat(discObs.name()).isEqualTo(McpModernObservationFilter.OBSERVATION_NAME);
            assertThat(discObs.lowCardinalityTags())
                .containsEntry("http.method", "POST")
                .containsEntry("mcp.method", "server/discover")
                .containsEntry("mcp.protocol.version", PROTOCOL_VERSION)
                .containsEntry("http.status", "200")
                .containsEntry("outcome", "SUCCESS");

            // 2. tools/call obs_ok with sensitive-looking argument -> tool child parented by request, zero arg leakage
            handler.reset();
            String secretArg = "SENSITIVE_TOKEN_SHOULD_NEVER_APPEAR_IN_TAGS";
            String okReq = """
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"obs_ok","arguments":{"secretInput":"%s"},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{}}}}
                """.formatted(secretArg, PROTOCOL_VERSION);
            HttpResponse<String> okResp = postMcp(http, port, PROTOCOL_VERSION, "tools/call", "obs_ok", okReq);
            assertThat(okResp.statusCode()).isEqualTo(200);
            assertThat(handler.activeCount.get()).isZero();
            assertThat(handler.completed).hasSize(2);

            RecordedObservation toolObs = handler.completed.stream()
                .filter(o -> McpModernToolObservationCustomizer.OBSERVATION_NAME.equals(o.name()))
                .findFirst().orElseThrow();
            assertThat(toolObs.parentName()).isEqualTo(McpModernObservationFilter.OBSERVATION_NAME);
            assertThat(toolObs.lowCardinalityTags())
                .containsEntry("mcp.tool.name", "obs_ok")
                .containsEntry("mcp.tool.mode", "sync")
                .containsEntry("mcp.tool.outcome", "success");
            assertThat(toolObs.error()).isNull();
            for (RecordedObservation obs : handler.completed) {
                assertZeroSensitiveDataLeakage(obs, secretArg);
            }

            // 3. tools/call obs_tool_error -> mcp.tool.outcome=tool_error, zero business message leakage
            handler.reset();
            String errToolReq = """
                {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"obs_tool_error","arguments":{},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{}}}}
                """.formatted(PROTOCOL_VERSION);
            assertThat(postMcp(http, port, PROTOCOL_VERSION, "tools/call", "obs_tool_error", errToolReq).statusCode())
                .isEqualTo(200);
            RecordedObservation bizErrObs = handler.completed.stream()
                .filter(o -> McpModernToolObservationCustomizer.OBSERVATION_NAME.equals(o.name()))
                .findFirst().orElseThrow();
            assertThat(bizErrObs.lowCardinalityTags())
                .containsEntry("mcp.tool.name", "obs_tool_error")
                .containsEntry("mcp.tool.mode", "sync")
                .containsEntry("mcp.tool.outcome", "tool_error");
            for (RecordedObservation obs : handler.completed) {
                assertZeroSensitiveDataLeakage(obs, SYNTH_BIZ_ERR_MARKER);
            }

            // 4. tools/call obs_elicit -> mcp.tool.outcome=input_required
            handler.reset();
            String elicitReq = """
                {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"obs_elicit","arguments":{},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{"elicitation":{"form":{}}}}}}
                """.formatted(PROTOCOL_VERSION);
            assertThat(postMcp(http, port, PROTOCOL_VERSION, "tools/call", "obs_elicit", elicitReq).statusCode())
                .isEqualTo(200);
            RecordedObservation elicitObs = handler.completed.stream()
                .filter(o -> McpModernToolObservationCustomizer.OBSERVATION_NAME.equals(o.name()))
                .findFirst().orElseThrow();
            assertThat(elicitObs.lowCardinalityTags())
                .containsEntry("mcp.tool.name", "obs_elicit")
                .containsEntry("mcp.tool.mode", "sync")
                .containsEntry("mcp.tool.outcome", "input_required");

            // 5. tools/call obs_boom -> sanitized error category, zero raw exception message leakage
            handler.reset();
            String boomReq = """
                {"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"obs_boom","arguments":{},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{}}}}
                """.formatted(PROTOCOL_VERSION);
            assertThat(postMcp(http, port, PROTOCOL_VERSION, "tools/call", "obs_boom", boomReq).statusCode())
                .isEqualTo(200);
            assertThat(handler.activeCount.get()).isZero();
            RecordedObservation boomObs = handler.completed.stream()
                .filter(o -> McpModernToolObservationCustomizer.OBSERVATION_NAME.equals(o.name()))
                .findFirst().orElseThrow();
            assertThat(boomObs.lowCardinalityTags())
                .containsEntry("mcp.tool.name", "obs_boom")
                .containsEntry("mcp.tool.mode", "sync")
                .containsEntry("mcp.tool.outcome", "exception");
            assertThat(boomObs.error()).isInstanceOf(McpModernObservationException.class);
            assertThat(boomObs.error().getMessage()).isEqualTo(McpModernObservationException.CATEGORY_TOOL_EXECUTION);
            for (RecordedObservation obs : handler.completed) {
                assertZeroSensitiveDataLeakage(obs, SYNTH_SYNC_EX_SECRET, SYNTH_SYNC_CAUSE_SECRET);
            }

            // 6. Untrusted high-cardinality headers collapse to unknown/other (cardinality bomb protection)
            handler.reset();
            String evilMethod = "evil-random-method-uuid-99999";
            String evilVersion = "9999-99-99-untrusted";
            HttpResponse<String> badHdrResp = postMcp(http, port, evilVersion, evilMethod, null, discoverReq);
            assertThat(badHdrResp.statusCode()).isGreaterThanOrEqualTo(200);
            assertThat(handler.activeCount.get()).isZero();
            RecordedObservation badHdrObs = handler.completed.stream()
                .filter(o -> McpModernObservationFilter.OBSERVATION_NAME.equals(o.name()))
                .findFirst().orElseThrow();
            assertThat(badHdrObs.lowCardinalityTags())
                .containsEntry("mcp.method", "unknown")
                .containsEntry("mcp.protocol.version", "other");
            assertZeroSensitiveDataLeakage(badHdrObs, evilMethod, evilVersion);
        }
    }

    @Test
    void telemetryDataMinimizationOnSyncAndStreamingFailuresPreservesPublicContract() throws Exception {
        String synthArg = "SYNTH_ARG_PII_7711";
        String bizErrReq = """
            {"jsonrpc":"2.0","id":101,"method":"tools/call","params":{"name":"obs_tool_error","arguments":{},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{}}}}
            """.formatted(PROTOCOL_VERSION);
        String syncBoomReq = """
            {"jsonrpc":"2.0","id":102,"method":"tools/call","params":{"name":"obs_boom","arguments":{"secretInput":"%s"},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{}}}}
            """.formatted(synthArg, PROTOCOL_VERSION);
        String streamBoomReq = """
            {"jsonrpc":"2.0","id":103,"method":"tools/call","params":{"name":"obs_stream_boom","arguments":{"secretInput":"%s"},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{},"progressToken":"tok-boom"}}}
            """.formatted(synthArg, PROTOCOL_VERSION);

        HttpResponse<String> enabledBizResp;
        HttpResponse<String> enabledSyncBoomResp;
        HttpResponse<String> enabledStreamBoomResp;

        // Run with observation ENABLED
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(ObservedStarterApp.class)
            .run(
                "--server.port=0",
                "--mcp.modern.server.state.hmac-secret=" + SHARED_HMAC_SECRET,
                "--mcp.modern.server.observation.enabled=true"
            )) {
            int port = ((ServletWebServerApplicationContext) ctx).getWebServer().getPort();
            RecordingObservationHandler handler = ctx.getBean(RecordingObservationHandler.class);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

            handler.reset();
            enabledBizResp = postMcp(http, port, PROTOCOL_VERSION, "tools/call", "obs_tool_error", bizErrReq);
            assertThat(handler.activeCount.get()).isZero();
            for (RecordedObservation obs : handler.completed) {
                assertZeroSensitiveDataLeakage(obs, SYNTH_BIZ_ERR_MARKER, synthArg);
            }

            handler.reset();
            enabledSyncBoomResp = postMcp(http, port, PROTOCOL_VERSION, "tools/call", "obs_boom", syncBoomReq);
            assertThat(handler.activeCount.get()).isZero();
            RecordedObservation syncToolObs = handler.completed.stream()
                .filter(o -> McpModernToolObservationCustomizer.OBSERVATION_NAME.equals(o.name()))
                .findFirst().orElseThrow();
            assertThat(syncToolObs.lowCardinalityTags())
                .containsEntry("mcp.tool.mode", "sync")
                .containsEntry("mcp.tool.outcome", "exception");
            assertThat(syncToolObs.error().getMessage())
                .isEqualTo(McpModernObservationException.CATEGORY_TOOL_EXECUTION);
            for (RecordedObservation obs : handler.completed) {
                assertZeroSensitiveDataLeakage(obs, synthArg, SYNTH_SYNC_EX_SECRET, SYNTH_SYNC_CAUSE_SECRET);
            }

            handler.reset();
            enabledStreamBoomResp = postMcp(http, port, PROTOCOL_VERSION, "tools/call", "obs_stream_boom", streamBoomReq);
            awaitStopped(handler, 2);
            assertThat(handler.activeCount.get()).isZero();
            assertThat(handler.startedCount.get()).isEqualTo(2);
            assertThat(handler.stoppedCount.get()).isEqualTo(2);
            RecordedObservation streamToolObs = handler.completed.stream()
                .filter(o -> McpModernToolObservationCustomizer.OBSERVATION_NAME.equals(o.name()))
                .findFirst().orElseThrow();
            assertThat(streamToolObs.lowCardinalityTags())
                .containsEntry("mcp.tool.name", "obs_stream_boom")
                .containsEntry("mcp.tool.mode", "streaming")
                .containsEntry("mcp.tool.outcome", "exception");
            assertThat(streamToolObs.error().getMessage())
                .isEqualTo(McpModernObservationException.CATEGORY_STREAMING_TOOL);
            for (RecordedObservation obs : handler.completed) {
                assertZeroSensitiveDataLeakage(obs, synthArg, SYNTH_STREAM_EX_SECRET, SYNTH_STREAM_CAUSE_SECRET);
            }
        }

        // Run with observation DISABLED and verify exact public protocol & business error parity
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(ObservedStarterApp.class)
            .run(
                "--server.port=0",
                "--mcp.modern.server.state.hmac-secret=" + SHARED_HMAC_SECRET,
                "--mcp.modern.server.observation.enabled=false"
            )) {
            int port = ((ServletWebServerApplicationContext) ctx).getWebServer().getPort();
            RecordingObservationHandler handler = ctx.getBean(RecordingObservationHandler.class);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

            HttpResponse<String> disabledBizResp =
                postMcp(http, port, PROTOCOL_VERSION, "tools/call", "obs_tool_error", bizErrReq);
            HttpResponse<String> disabledSyncBoomResp =
                postMcp(http, port, PROTOCOL_VERSION, "tools/call", "obs_boom", syncBoomReq);
            HttpResponse<String> disabledStreamBoomResp =
                postMcp(http, port, PROTOCOL_VERSION, "tools/call", "obs_stream_boom", streamBoomReq);

            assertThat(handler.completed).isEmpty();
            assertThat(enabledBizResp.statusCode()).isEqualTo(disabledBizResp.statusCode());
            assertThat(enabledBizResp.body()).isEqualTo(disabledBizResp.body());
            assertThat(enabledSyncBoomResp.statusCode()).isEqualTo(disabledSyncBoomResp.statusCode());
            assertThat(enabledSyncBoomResp.body()).isEqualTo(disabledSyncBoomResp.body());
            assertThat(enabledStreamBoomResp.statusCode()).isEqualTo(disabledStreamBoomResp.statusCode());
            assertThat(enabledStreamBoomResp.body()).isEqualTo(disabledStreamBoomResp.body());
        }
    }

    @Test
    void asyncSseStreamingKeepsObservationsOpenUntilCompletionAndStopsExactlyOnce() throws Exception {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(ObservedStarterApp.class)
            .run(
                "--server.port=0",
                "--mcp.modern.server.state.hmac-secret=" + SHARED_HMAC_SECRET
            )) {
            int port = ((ServletWebServerApplicationContext) ctx).getWebServer().getPort();
            RecordingObservationHandler handler = ctx.getBean(RecordingObservationHandler.class);
            StreamObservationGate gate = ctx.getBean(StreamObservationGate.class);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            ExecutorService readerPool = Executors.newSingleThreadExecutor();
            try {
                handler.reset();
                String streamReq = """
                    {"jsonrpc":"2.0","id":30,"method":"tools/call","params":{"name":"obs_stream","arguments":{},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{},"progressToken":"obs-tok-1"}}}
                    """.formatted(PROTOCOL_VERSION);
                HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port + "/mcp"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream, application/json")
                    .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                    .header("Mcp-Method", "tools/call")
                    .header("Mcp-Name", "obs_stream")
                    .POST(HttpRequest.BodyPublishers.ofString(streamReq))
                    .build();

                HttpResponse<InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
                assertThat(resp.statusCode()).isEqualTo(200);
                assertThat(resp.headers().firstValue("Content-Type").orElse("")).contains("text/event-stream");

                BufferedReader reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8));
                StringBuilder payload = new StringBuilder();
                Future<Boolean> sawStep1 = readerPool.submit(() -> {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        payload.append(line).append('\n');
                        if (line.contains("obs-step-1")) {
                            return true;
                        }
                    }
                    return false;
                });
                assertThat(gate.step1Sent.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(sawStep1.get(3, TimeUnit.SECONDS)).isTrue();

                // While SSE is mid-stream, BOTH request and tool observations must be started and STILL OPEN
                assertThat(handler.startedCount.get()).isEqualTo(2);
                assertThat(handler.stoppedCount.get()).isZero();
                assertThat(handler.activeCount.get()).isEqualTo(2);

                // Release gate and drain remaining SSE stream
                gate.allowStep2.countDown();
                Future<String> rest = readerPool.submit(() -> {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        payload.append(line).append('\n');
                    }
                    return payload.toString();
                });
                String fullPayload = rest.get(5, TimeUnit.SECONDS);
                assertThat(fullPayload).contains("obs-step-1").contains("obs-step-2").contains("obs-stream-done");

                awaitStopped(handler, 2);

                assertThat(handler.startedCount.get()).isEqualTo(2);
                assertThat(handler.stoppedCount.get()).isEqualTo(2);
                assertThat(handler.activeCount.get()).isZero();
                assertThat(handler.completed).hasSize(2);

                RecordedObservation toolObs = handler.completed.stream()
                    .filter(o -> McpModernToolObservationCustomizer.OBSERVATION_NAME.equals(o.name()))
                    .findFirst().orElseThrow();
                assertThat(toolObs.parentName()).isEqualTo(McpModernObservationFilter.OBSERVATION_NAME);
                assertThat(toolObs.lowCardinalityTags())
                    .containsEntry("mcp.tool.name", "obs_stream")
                    .containsEntry("mcp.tool.mode", "streaming")
                    .containsEntry("mcp.tool.outcome", "success");

                RecordedObservation reqObs = handler.completed.stream()
                    .filter(o -> McpModernObservationFilter.OBSERVATION_NAME.equals(o.name()))
                    .findFirst().orElseThrow();
                assertThat(reqObs.lowCardinalityTags())
                    .containsEntry("mcp.method", "tools/call")
                    .containsEntry("http.status", "200")
                    .containsEntry("outcome", "SUCCESS");
            } finally {
                readerPool.shutdownNow();
            }
        }
    }

    @Test
    void asyncFaultsDistinguishCommittedHttpStatusFromTerminationAndPreventUnstartedStreamLeaks() throws Exception {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(AsyncFaultHarnessApp.class)
            .run(
                "--server.port=0",
                "--mcp.modern.server.state.hmac-secret=" + SHARED_HMAC_SECRET
            )) {
            int port = ((ServletWebServerApplicationContext) ctx).getWebServer().getPort();
            RecordingObservationHandler handler = ctx.getBean(RecordingObservationHandler.class);
            AtomicBoolean unstartedStreamBodyExecuted = ctx.getBean(AtomicBoolean.class);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

            // 1. Uncommitted async timeout -> client receives 500, observation records http.status=500 & outcome=TIMEOUT
            handler.reset();
            HttpResponse<String> uncommittedTimeoutResp = http.send(
                HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port + "/mcp-fault/uncommitted-timeout"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Mcp-Method", "tools/call")
                    .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            awaitStopped(handler, 1);
            assertThat(uncommittedTimeoutResp.statusCode()).isEqualTo(500);
            assertThat(handler.startedCount.get()).isEqualTo(1);
            assertThat(handler.stoppedCount.get()).isEqualTo(1);
            assertThat(handler.activeCount.get()).isZero();
            RecordedObservation uncTimeoutObs = handler.completed.get(0);
            assertThat(uncTimeoutObs.lowCardinalityTags())
                .containsEntry("http.status", String.valueOf(uncommittedTimeoutResp.statusCode()))
                .containsEntry("outcome", "TIMEOUT");
            assertThat(uncTimeoutObs.error().getMessage())
                .isEqualTo(McpModernObservationException.CATEGORY_ASYNC_TIMEOUT);
            assertZeroSensitiveDataLeakage(uncTimeoutObs, SYNTH_ASYNC_ERR_SECRET);

            // 2. Committed async timeout -> client already received 200 + SSE frame-1; http.status MUST stay 200 while outcome=TIMEOUT
            handler.reset();
            HttpResponse<InputStream> committedTimeoutResp = http.send(
                HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port + "/mcp-fault/committed-timeout"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Mcp-Method", "tools/call")
                    .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build(),
                HttpResponse.BodyHandlers.ofInputStream()
            );
            assertThat(committedTimeoutResp.statusCode()).isEqualTo(200);
            StringBuilder committedTimeoutBody = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(committedTimeoutResp.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    committedTimeoutBody.append(line).append('\n');
                }
            } catch (IOException expectedAbruptChunkEnd) {
                // Committed chunked SSE stream aborted by container timeout after sending 200 + frame-1
            }
            awaitStopped(handler, 1);
            assertThat(committedTimeoutBody.toString()).contains("committed-timeout-frame-1");
            assertThat(handler.startedCount.get()).isEqualTo(1);
            assertThat(handler.stoppedCount.get()).isEqualTo(1);
            assertThat(handler.activeCount.get()).isZero();
            RecordedObservation comTimeoutObs = handler.completed.get(0);
            assertThat(comTimeoutObs.lowCardinalityTags())
                .containsEntry("http.status", "200")
                .containsEntry("outcome", "TIMEOUT");
            assertThat(comTimeoutObs.error().getMessage())
                .isEqualTo(McpModernObservationException.CATEGORY_ASYNC_TIMEOUT);
            assertZeroSensitiveDataLeakage(comTimeoutObs, SYNTH_ASYNC_ERR_SECRET);

            // 3. Uncommitted async error -> client receives 500, http.status=500, outcome=SERVER_ERROR, sanitized error
            handler.reset();
            HttpResponse<String> uncommittedErrResp = http.send(
                HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port + "/mcp-fault/uncommitted-error"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Mcp-Method", "tools/call")
                    .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            awaitStopped(handler, 1);
            assertThat(uncommittedErrResp.statusCode()).isEqualTo(500);
            assertThat(handler.startedCount.get()).isEqualTo(1);
            assertThat(handler.stoppedCount.get()).isEqualTo(1);
            assertThat(handler.activeCount.get()).isZero();
            RecordedObservation uncErrObs = handler.completed.get(0);
            assertThat(uncErrObs.lowCardinalityTags())
                .containsEntry("http.status", String.valueOf(uncommittedErrResp.statusCode()))
                .containsEntry("outcome", "SERVER_ERROR");
            assertThat(uncErrObs.error().getMessage())
                .isEqualTo(McpModernObservationException.CATEGORY_ASYNC_ERROR);
            assertZeroSensitiveDataLeakage(uncErrObs, SYNTH_ASYNC_ERR_SECRET);

            // 4. Committed async error -> client already received 200 + SSE frame-1; http.status MUST stay 200 while outcome=SERVER_ERROR
            handler.reset();
            HttpResponse<InputStream> committedErrResp = http.send(
                HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port + "/mcp-fault/committed-error"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Mcp-Method", "tools/call")
                    .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build(),
                HttpResponse.BodyHandlers.ofInputStream()
            );
            assertThat(committedErrResp.statusCode()).isEqualTo(200);
            StringBuilder committedErrBody = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(committedErrResp.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    committedErrBody.append(line).append('\n');
                }
            } catch (IOException expectedAbruptChunkEnd) {
                // Committed chunked SSE stream aborted by container error after sending 200 + frame-1
            }
            awaitStopped(handler, 1);
            assertThat(committedErrBody.toString()).contains("committed-error-frame-1");
            assertThat(handler.startedCount.get()).isEqualTo(1);
            assertThat(handler.stoppedCount.get()).isEqualTo(1);
            assertThat(handler.activeCount.get()).isZero();
            RecordedObservation comErrObs = handler.completed.get(0);
            assertThat(comErrObs.lowCardinalityTags())
                .containsEntry("http.status", "200")
                .containsEntry("outcome", "SERVER_ERROR");
            assertThat(comErrObs.error().getMessage())
                .isEqualTo(McpModernObservationException.CATEGORY_ASYNC_ERROR);
            assertZeroSensitiveDataLeakage(comErrObs, SYNTH_ASYNC_ERR_SECRET);

            // 5. Early cancellation before streaming body ever executes -> tool observation cleaned up with outcome=cancelled, zero active leaks
            handler.reset();
            unstartedStreamBodyExecuted.set(false);
            HttpResponse<String> earlyCancelResp = http.send(
                HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port + "/mcp-fault/early-cancel-stream"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Mcp-Method", "tools/call")
                    .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertThat(earlyCancelResp.statusCode()).isEqualTo(406);
            assertThat(unstartedStreamBodyExecuted.get()).isFalse();
            assertThat(handler.startedCount.get()).isEqualTo(2);
            assertThat(handler.stoppedCount.get()).isEqualTo(2);
            assertThat(handler.activeCount.get()).isZero();
            RecordedObservation cancelledToolObs = handler.completed.stream()
                .filter(o -> McpModernToolObservationCustomizer.OBSERVATION_NAME.equals(o.name()))
                .findFirst().orElseThrow();
            assertThat(cancelledToolObs.lowCardinalityTags())
                .containsEntry("mcp.tool.name", "early_cancel_stream")
                .containsEntry("mcp.tool.mode", "streaming")
                .containsEntry("mcp.tool.outcome", "cancelled");
            RecordedObservation cancelReqObs = handler.completed.stream()
                .filter(o -> McpModernObservationFilter.OBSERVATION_NAME.equals(o.name()))
                .findFirst().orElseThrow();
            assertThat(cancelReqObs.lowCardinalityTags())
                .containsEntry("http.status", "406")
                .containsEntry("outcome", "CLIENT_ERROR");
        }
    }

    @Test
    void observationAutoConfigurationRespectsDisabledPropertyAbsentRegistryAndDisabledServer() throws Exception {
        // 1. Explicitly disabled via mcp.modern.server.observation.enabled=false
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(ObservedStarterApp.class)
            .run(
                "--server.port=0",
                "--mcp.modern.server.state.hmac-secret=" + SHARED_HMAC_SECRET,
                "--mcp.modern.server.observation.enabled=false"
            )) {
            assertThat(ctx.containsBean("mcpModernObservationFilterRegistration")).isFalse();
            assertThat(ctx.containsBean("mcpModernObservationToolCustomizer")).isFalse();

            int port = ((ServletWebServerApplicationContext) ctx).getWebServer().getPort();
            RecordingObservationHandler handler = ctx.getBean(RecordingObservationHandler.class);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            String discoverReq = """
                {"jsonrpc":"2.0","id":40,"method":"server/discover","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{}}}}
                """.formatted(PROTOCOL_VERSION);
            assertThat(postMcp(http, port, PROTOCOL_VERSION, "server/discover", null, discoverReq).statusCode())
                .isEqualTo(200);
            assertThat(handler.completed).isEmpty();
        }

        // 2. Absent ObservationRegistry bean -> clean boot, zero observation beans
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(NoRegistryStarterApp.class)
            .run(
                "--server.port=0",
                "--mcp.modern.server.state.hmac-secret=" + SHARED_HMAC_SECRET
            )) {
            assertThat(ctx.getBeansOfType(ObservationRegistry.class)).isEmpty();
            assertThat(ctx.containsBean("mcpModernObservationFilterRegistration")).isFalse();
            assertThat(ctx.containsBean("mcpModernObservationToolCustomizer")).isFalse();
        }

        // 3. Global MCP server disabled (mcp.modern.server.enabled=false) -> zero observation beans
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(DisabledServerWithRegistryApp.class)
            .run(
                "--server.port=0",
                "--mcp.modern.server.enabled=false"
            )) {
            assertThat(ctx.containsBean("mcpModernObservationFilterRegistration")).isFalse();
            assertThat(ctx.containsBean("mcpModernObservationToolCustomizer")).isFalse();
        }
    }

    @Test
    void realMcpRoutePreToolRejectionMidStreamDisconnectAndSubsequentRequestIsolation() throws Exception {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(ObservedStarterApp.class)
            .run(
                "--server.port=0",
                "--mcp.modern.server.state.hmac-secret=" + SHARED_HMAC_SECRET
            )) {
            int port = ((ServletWebServerApplicationContext) ctx).getWebServer().getPort();
            RecordingObservationHandler handler = ctx.getBean(RecordingObservationHandler.class);
            StreamObservationGate gate = ctx.getBean(StreamObservationGate.class);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            ExecutorService readerPool = Executors.newSingleThreadExecutor();
            try {
                // 1. Pre-tool rejection on real /mcp (unknown tool -> 400): request observation stops, zero tool observation started
                handler.reset();
                String unknownToolReq = """
                    {"jsonrpc":"2.0","id":201,"method":"tools/call","params":{"name":"does_not_exist","arguments":{},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{}}}}
                    """.formatted(PROTOCOL_VERSION);
                HttpResponse<String> unknownResp = postMcp(http, port, PROTOCOL_VERSION, "tools/call", "does_not_exist", unknownToolReq);
                assertThat(unknownResp.statusCode()).isEqualTo(400);
                assertThat(handler.activeCount.get()).isZero();
                assertThat(handler.startedCount.get()).isEqualTo(1);
                assertThat(handler.stoppedCount.get()).isEqualTo(1);
                assertThat(handler.completed).hasSize(1);
                assertThat(handler.completed.get(0).name()).isEqualTo(McpModernObservationFilter.OBSERVATION_NAME);
                assertThat(handler.completed.get(0).lowCardinalityTags())
                    .containsEntry("http.status", "400")
                    .containsEntry("outcome", "CLIENT_ERROR");

                // 2. Real /mcp SSE mid-stream client disconnect while streaming tool is actively running behind latch
                handler.reset();
                String streamReq = """
                    {"jsonrpc":"2.0","id":202,"method":"tools/call","params":{"name":"obs_stream","arguments":{},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{},"progressToken":"disc-tok-1"}}}
                    """.formatted(PROTOCOL_VERSION);
                HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port + "/mcp"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream, application/json")
                    .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                    .header("Mcp-Method", "tools/call")
                    .header("Mcp-Name", "obs_stream")
                    .POST(HttpRequest.BodyPublishers.ofString(streamReq))
                    .build();

                HttpResponse<InputStream> streamResp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
                assertThat(streamResp.statusCode()).isEqualTo(200);
                BufferedReader reader = new BufferedReader(new InputStreamReader(streamResp.body(), StandardCharsets.UTF_8));
                Future<Boolean> sawStep1 = readerPool.submit(() -> {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.contains("obs-step-1")) {
                            return true;
                        }
                    }
                    return false;
                });
                assertThat(gate.step1Sent.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(sawStep1.get(3, TimeUnit.SECONDS)).isTrue();

                // Both observations are active while streaming tool is blocked
                assertThat(handler.startedCount.get()).isEqualTo(2);
                assertThat(handler.activeCount.get()).isEqualTo(2);
                assertThat(gate.bodyFinished.get()).isFalse();

                // Abruptly drop client connection mid-stream, then release server gate so tool body exits
                streamResp.body().close();
                gate.allowStep2.countDown();

                awaitStopped(handler, 2);
                assertThat(gate.bodyFinished.get()).isTrue();
                assertThat(handler.startedCount.get()).isEqualTo(2);
                assertThat(handler.stoppedCount.get()).isEqualTo(2);
                assertThat(handler.activeCount.get()).isZero();
                RecordedObservation disconnectedToolObs = handler.completed.stream()
                    .filter(o -> McpModernToolObservationCustomizer.OBSERVATION_NAME.equals(o.name()))
                    .findFirst().orElseThrow();
                assertThat(disconnectedToolObs.lowCardinalityTags())
                    .containsEntry("mcp.tool.name", "obs_stream")
                    .containsEntry("mcp.tool.mode", "streaming")
                    .containsEntry("mcp.tool.outcome", "success");

                // 3. Subsequent /mcp request is completely isolated with fresh parent-child linkage and zero leaks
                handler.reset();
                String followUpReq = """
                    {"jsonrpc":"2.0","id":203,"method":"tools/call","params":{"name":"obs_ok","arguments":{},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{}}}}
                    """.formatted(PROTOCOL_VERSION);
                HttpResponse<String> followUpResp = postMcp(http, port, PROTOCOL_VERSION, "tools/call", "obs_ok", followUpReq);
                assertThat(followUpResp.statusCode()).isEqualTo(200);
                assertThat(handler.startedCount.get()).isEqualTo(2);
                assertThat(handler.stoppedCount.get()).isEqualTo(2);
                assertThat(handler.activeCount.get()).isZero();
                RecordedObservation followUpToolObs = handler.completed.stream()
                    .filter(o -> McpModernToolObservationCustomizer.OBSERVATION_NAME.equals(o.name()))
                    .findFirst().orElseThrow();
                assertThat(followUpToolObs.parentName()).isEqualTo(McpModernObservationFilter.OBSERVATION_NAME);
                assertThat(followUpToolObs.lowCardinalityTags())
                    .containsEntry("mcp.tool.name", "obs_ok")
                    .containsEntry("mcp.tool.outcome", "success");
            } finally {
                gate.allowStep2.countDown();
                readerPool.shutdownNow();
            }
        }
    }

    @Test
    void hostReplacedToolRepositoryPreservesRequestObservationWithoutStartupFailure() throws Exception {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(CustomToolRepositoryApp.class)
            .run(
                "--server.port=0",
                "--mcp.modern.server.state.hmac-secret=" + SHARED_HMAC_SECRET
            )) {
            int port = ((ServletWebServerApplicationContext) ctx).getWebServer().getPort();
            RecordingObservationHandler handler = ctx.getBean(RecordingObservationHandler.class);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

            handler.reset();
            String req = """
                {"jsonrpc":"2.0","id":301,"method":"tools/call","params":{"name":"custom_repo_ping","arguments":{},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{}}}}
                """.formatted(PROTOCOL_VERSION);
            HttpResponse<String> resp = postMcp(http, port, PROTOCOL_VERSION, "tools/call", "custom_repo_ping", req);
            assertThat(resp.statusCode()).isEqualTo(200);
            assertThat(resp.body()).contains("custom-repo-pong");
            assertThat(handler.activeCount.get()).isZero();
            assertThat(handler.completed).hasSize(1);
            assertThat(handler.completed.get(0).name()).isEqualTo(McpModernObservationFilter.OBSERVATION_NAME);
            assertThat(handler.completed.get(0).lowCardinalityTags())
                .containsEntry("http.status", "200")
                .containsEntry("outcome", "SUCCESS");
        }
    }

    @Test
    void hostReplacedFilterDeterministicallyClosesAbandonedStreamObservationAndPreservesRunningStream() throws Exception {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(HostReplacedFilterApp.class)
            .run(
                "--server.port=0",
                "--mcp.modern.server.state.hmac-secret=" + SHARED_HMAC_SECRET
            )) {
            int port = ((ServletWebServerApplicationContext) ctx).getWebServer().getPort();
            RecordingObservationHandler handler = ctx.getBean(RecordingObservationHandler.class);
            AtomicBoolean bodyExecuted = ctx.getBean(AtomicBoolean.class);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

            // 1. Host replaced McpModernObservationFilter + streaming body abandoned -> exact 1 start / 1 stop, 0 active
            handler.reset();
            bodyExecuted.set(false);
            HttpResponse<String> abandonResp = http.send(
                HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port + "/mcp-detached/abandon-stream"))
                    .timeout(Duration.ofSeconds(5))
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertThat(abandonResp.statusCode()).isEqualTo(406);
            assertThat(bodyExecuted.get()).isFalse();
            assertThat(handler.startedCount.get()).isEqualTo(1);
            assertThat(handler.stoppedCount.get()).isEqualTo(1);
            assertThat(handler.activeCount.get()).isZero();
            assertThat(handler.completed).hasSize(1);
            RecordedObservation detachedObs = handler.completed.get(0);
            assertThat(detachedObs.name()).isEqualTo(McpModernToolObservationCustomizer.OBSERVATION_NAME);
            assertThat(detachedObs.lowCardinalityTags())
                .containsEntry("mcp.tool.name", "detached_abandon_stream")
                .containsEntry("mcp.tool.mode", "streaming")
                .containsEntry("mcp.tool.outcome", "detached");

            // 2. Same host-replaced-filter app + normal real /mcp streaming tool execution -> balanced start/stop, 0 active
            handler.reset();
            String streamReq = """
                {"jsonrpc":"2.0","id":401,"method":"tools/call","params":{"name":"detached_stream_ok","arguments":{},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{},"progressToken":"det-tok-1"}}}
                """.formatted(PROTOCOL_VERSION);
            HttpResponse<String> streamResp = postMcp(http, port, PROTOCOL_VERSION, "tools/call", "detached_stream_ok", streamReq);
            assertThat(streamResp.statusCode()).isEqualTo(200);
            assertThat(streamResp.body()).contains("detached-stream-done");
            awaitStopped(handler, 2);
            assertThat(handler.activeCount.get()).isZero();
            assertThat(handler.startedCount.get()).isEqualTo(handler.stoppedCount.get());
            assertThat(handler.completed)
                .anySatisfy(obs -> {
                    assertThat(obs.name()).isEqualTo(McpModernToolObservationCustomizer.OBSERVATION_NAME);
                    assertThat(obs.lowCardinalityTags())
                        .containsEntry("mcp.tool.name", "detached_stream_ok")
                        .containsEntry("mcp.tool.mode", "streaming")
                        .containsEntry("mcp.tool.outcome", "success");
                });
        }
    }
}
