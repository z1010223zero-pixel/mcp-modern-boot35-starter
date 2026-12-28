package io.github.mcpmodern.boot35;

import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real embedded Tomcat 10.1.55 + JDK HttpClient integration tests for optional Micrometer Observation:
 * 1. Sync requests (server/discover, tools/call success/tool_error/input_required/exception) + untrusted
 *    high-cardinality header collapsing + zero argument/secret leakage + parent-child observation linkage.
 * 2. Real async SSE streaming observation lifecycle: both request and tool observations stay open while
 *    in-flight after step-1 and stop exactly once with streaming tags after stream completion.
 * 3. Condition matrix: disabled via property, absent ObservationRegistry, or disabled MCP server.
 */
class McpModernObservationRealHttpTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final String SHARED_HMAC_SECRET =
        "starter-observation-test-hmac-secret-0123456789abcdef";

    record RecordedObservation(
        String name,
        String parentName,
        Map<String, String> lowCardinalityTags,
        Throwable error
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
            stoppedCount.incrementAndGet();
            activeCount.decrementAndGet();
            Map<String, String> tags = new LinkedHashMap<>();
            for (KeyValue kv : context.getLowCardinalityKeyValues()) {
                tags.put(kv.getKey(), kv.getValue());
            }
            String parentName = context.getParentObservation() != null
                ? context.getParentObservation().getContextView().getName()
                : null;
            completed.add(new RecordedObservation(context.getName(), parentName, tags, context.getError()));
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
    }

    @Configuration
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class})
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
                        .addContent(McpSchema.TextContent.builder("BUSINESS_ERROR: denied").build())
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
                McpSchema.Tool.builder("obs_boom", jsonMapper, "{\"type\":\"object\",\"properties\":{}}")
                    .description("Tool throwing uncaught exception").build(),
                (ctx, req) -> {
                    throw new IllegalStateException("obs-boom-internal");
                }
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
                (ctx, req) -> McpSyncResponse.streaming(notifier -> guard.runBounded(Duration.ofSeconds(10), () -> {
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
                }))
            );
        }
    }

    @Configuration
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class})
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
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class})
    static class DisabledServerWithRegistryApp {
        @Bean
        ObservationRegistry observationRegistry() {
            return ObservationRegistry.create();
        }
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
            // Zero argument/PII leakage in any observation tag
            for (RecordedObservation obs : handler.completed) {
                assertThat(obs.lowCardinalityTags().toString()).doesNotContain(secretArg);
            }

            // 3. tools/call obs_tool_error -> mcp.tool.outcome=tool_error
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

            // 5. tools/call obs_boom -> mcp.tool.outcome=exception and non-null error recorded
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
            assertThat(boomObs.error()).isInstanceOf(IllegalStateException.class);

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
            assertThat(badHdrObs.lowCardinalityTags().toString())
                .doesNotContain(evilMethod)
                .doesNotContain(evilVersion);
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

                // Wait briefly for Tomcat AsyncListener.onComplete to fire after socket EOF
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (handler.stoppedCount.get() < 2 && System.nanoTime() < deadline) {
                    Thread.sleep(20L);
                }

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
}
