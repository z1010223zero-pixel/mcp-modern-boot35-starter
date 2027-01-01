package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.mcpmodern.boot35.McpModernObservationRealHttpTest.RecordingObservationHandler;
import io.micrometer.core.instrument.observation.DefaultMeterObservationHandler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class McpModernSecurityAndMetricsRealHttpTest {
    private static final String VERSION = "2026-07-28";
    private static final String PASSWORD = "synthetic-password-T10";
    private static final String SECRET = "synthetic-hmac-key-for-t10-0123456789";
    private static final String INTERNAL = "synthetic-internal-detail-T10";
    private static final String TOOL = McpModernToolObservationCustomizer.OBSERVATION_NAME;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    public static class Operations {
        private final AtomicInteger writes = new AtomicInteger();

        @PreAuthorize("hasAuthority('WRITE')")
        public String nativeWrite() {
            writes.incrementAndGet();
            return "native-ok";
        }

        @Tool(name = "ai_write", description = "Write through Spring AI")
        @PreAuthorize("hasAuthority('WRITE')")
        public String aiWrite() {
            writes.incrementAndGet();
            return "ai-ok";
        }

        public int count() {
            return writes.get();
        }
    }

    static class Streams {
        final CyclicBarrier overlap = new CyclicBarrier(2);
        final Set<Thread> workers = ConcurrentHashMap.newKeySet();

        String identity() {
            var auth = SecurityContextHolder.getContext().getAuthentication();
            return auth.getName() + "/" + auth.getAuthorities();
        }
    }

    @Configuration
    // The fixture registers its own meter handler. Avoid recording each observation twice.
    @EnableAutoConfiguration(exclude = ObservationAutoConfiguration.class)
    @EnableMethodSecurity
    static class Host {
        @Bean
        SecurityFilterChain security(HttpSecurity http) throws Exception {
            return http.csrf(c -> c.ignoringRequestMatchers("/mcp"))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a.anyRequest().authenticated())
                .httpBasic(Customizer.withDefaults()).build();
        }

        @Bean
        UserDetailsService users() {
            return new InMemoryUserDetailsManager(
                User.withUsername("alice").password("{noop}" + PASSWORD).authorities("WRITE").build(),
                User.withUsername("bob").password("{noop}" + PASSWORD).authorities("READ").build());
        }

        @Bean Operations operations() { return new Operations(); }
        @Bean Streams streams() { return new Streams(); }
        @Bean SimpleMeterRegistry meters() { return new SimpleMeterRegistry(); }
        @Bean RecordingObservationHandler recorder() { return new RecordingObservationHandler(); }

        @Bean
        ObservationRegistry observations(SimpleMeterRegistry meters, RecordingObservationHandler recorder) {
            var registry = ObservationRegistry.create();
            registry.observationConfig().observationHandler(recorder)
                .observationHandler(new DefaultMeterObservationHandler(meters))
                // Host counter: mapped denials are tool_error. Only stackless markers carry a category.
                .observationHandler(new ObservationHandler<Observation.Context>() {
                    public boolean supportsContext(Observation.Context context) {
                        return TOOL.equals(context.getName());
                    }

                    public void onStop(Observation.Context context) {
                        String outcome = context.getLowCardinalityKeyValue("mcp.tool.outcome").getValue();
                        String category = context.getError() instanceof McpModernObservationException safe
                            ? safe.getMessage() : outcome;
                        meters.counter("test.tool.calls", "category", category).increment();
                    }
                });
            return registry;
        }

        @Bean
        ToolCallbackProvider provider(Operations operations) {
            return MethodToolCallbackProvider.builder().toolObjects(operations).build();
        }

        private McpSchema.Tool definition(String name, McpJsonMapper mapper) {
            return McpSchema.Tool.builder(name, mapper, "{\"type\":\"object\",\"properties\":{}}")
                .description(name).build();
        }

        @Bean
        McpSyncTool nativeWrite(McpJsonMapper mapper, Operations operations, McpToolErrorMapper errors) {
            return McpSyncTool.of(definition("native_write", mapper), (ctx, req) -> {
                try {
                    return McpSyncResponse.result(result(operations.nativeWrite(), false));
                } catch (AccessDeniedException denied) {
                    return McpSyncResponse.result(result(errors.mapError(denied), true));
                }
            });
        }

        @Bean
        McpSyncTool failure(McpJsonMapper mapper) {
            return McpSyncTool.of(definition("failure", mapper), (ctx, req) -> {
                throw new IllegalStateException(INTERNAL, new IllegalArgumentException(PASSWORD));
            });
        }

        @Bean
        McpSyncTool stream(McpJsonMapper mapper, McpSyncStreamingGuard guard, Streams streams) {
            return McpSyncTool.of(definition("identity", mapper), (ctx, req) ->
                McpSyncResponse.streaming(notifier -> {
                    try {
                        return McpModernSecurityContextSupport.runWithTransportSecurityContext(
                            ctx.transportContext(), () -> guard.runBounded(Duration.ofSeconds(15), () -> {
                                streams.workers.add(Thread.currentThread());
                                notifier.progress(1.0, 2.0, streams.identity());
                                streams.overlap.await(10, TimeUnit.SECONDS);
                                notifier.progress(2.0, 2.0, streams.identity());
                                return result(streams.identity(), false);
                            }));
                    } catch (Exception ex) {
                        throw new IllegalStateException(ex);
                    }
                }));
        }

        private McpSchema.CallToolResult result(String text, boolean error) {
            return McpSchema.CallToolResult.builder().addContent(McpSchema.TextContent.builder(text).build())
                .isError(error).build();
        }
    }

    private ServletWebServerApplicationContext start() {
        return (ServletWebServerApplicationContext) new SpringApplicationBuilder(Host.class).run(
            "--server.port=0", "--server.address=127.0.0.1",
            "--mcp.modern.server.spring-ai.bridge-enabled=true",
            "--mcp.modern.server.streaming.max-concurrency=2",
            "--mcp.modern.server.streaming.max-queue-capacity=2",
            "--mcp.modern.server.state.hmac-secret=" + SECRET);
    }

    private String credentials(String user) {
        return Base64.getEncoder().encodeToString((user + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
    }

    private HttpRequest request(int port, String user, String name) {
        String body = """
            {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"%s","arguments":{},
            "_meta":{"io.modelcontextprotocol/protocolVersion":"%s",
            "io.modelcontextprotocol/clientCapabilities":{},"progressToken":"token-%s"}}}
            """.formatted(name, VERSION, user);
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
            .timeout(Duration.ofSeconds(20)).header("Authorization", "Basic " + credentials(user))
            .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", VERSION).header("Mcp-Method", "tools/call").header("Mcp-Name", name)
            .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    @Test
    void nativeAndBridgedMethodSecurityAndBoundedMetrics() throws Exception {
        try (var app = start()) {
            int port = app.getWebServer().getPort();
            var operations = app.getBean(Operations.class);
            var meters = app.getBean(SimpleMeterRegistry.class);
            var recorder = app.getBean(RecordingObservationHandler.class);
            int writes = 0;
            for (String name : new String[]{"native_write", "ai_write"}) {
                assertResult(port, "bob", name, true, "ACCESS_DENIED");
                assertThat(operations.count()).isEqualTo(writes);
                assertResult(port, "alice", name, false, name.equals("ai_write") ? "\"ai-ok\"" : "native-ok");
                assertThat(operations.count()).isEqualTo(++writes);
                assertTimer(meters, name, "tool_error", "none");
                assertTimer(meters, name, "success", "none");
            }
            var failure = HTTP.send(request(port, "alice", "failure"), HttpResponse.BodyHandlers.ofString());
            assertThat(failure.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(failure.body()).has("error")).isTrue();
            assertTimer(meters, "failure", "exception", "McpModernObservationException");
            assertThat(meters.get(TOOL).timers()).hasSize(5);
            assertThat(meters.get("test.tool.calls").counters()).hasSize(3);
            assertThat(meters.get("test.tool.calls").tag("category", "success").counter().count()).isEqualTo(2);
            assertThat(meters.get("test.tool.calls").tag("category", "tool_error").counter().count()).isEqualTo(2);
            assertThat(meters.get("test.tool.calls").tag("category", "tool_execution_exception")
                .counter().count()).isEqualTo(1);
            var mcp = recorder.completed.stream().filter(o -> o.name().startsWith("mcp.modern.")).toList();
            assertThat(mcp).hasSize(10).allSatisfy(o -> assertThat(o.highCardinalityTags()).isEmpty());
            assertThat(meters.get(McpModernObservationFilter.OBSERVATION_NAME)
                .tags("http.status", "200", "outcome", "SUCCESS").timer().count()).isEqualTo(5);
            assertThat(recorder.completed).filteredOn(o -> TOOL.equals(o.name()) && o.error() != null)
                .singleElement().satisfies(o -> assertThat(o.error()).isInstanceOf(McpModernObservationException.class)
                    .hasMessage("tool_execution_exception").hasNoCause());
            assertThat(mcp.toString() + meters.getMeters().stream().map(m -> m.getId()).toList())
                .doesNotContain(INTERNAL, PASSWORD, SECRET, credentials("alice"), credentials("bob"),
                    "alice", "bob", "Access Denied", "IllegalStateException", "IllegalArgumentException");
        }
    }

    private void assertTimer(SimpleMeterRegistry meters, String name, String outcome, String error) {
        var timer = meters.get(TOOL).tags("mcp.tool.name", name, "mcp.tool.mode", "sync",
            "mcp.tool.outcome", outcome, "error", error).timer();
        assertThat(timer.getId().getTags()).hasSize(4);
        assertThat(timer.count()).isEqualTo(1);
    }

    private void assertResult(int port, String user, String name, boolean denied, String expected) throws Exception {
        var response = HTTP.send(request(port, user, name), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).doesNotContain(PASSWORD, credentials(user), "AccessDeniedException");
        var rpc = JSON.readTree(response.body());
        assertThat(rpc.has("error")).isFalse();
        assertThat(rpc.at("/result/isError").isBoolean()).isTrue();
        assertThat(rpc.at("/result/isError").booleanValue()).isEqualTo(denied);
        assertThat(rpc.at("/result/content/0/text").textValue()).isEqualTo(expected);
    }

    @Test
    void overlappingSseStreamsKeepDistinctAuthoritiesAndClearBothWorkers() throws Exception {
        try (var app = start()) {
            int port = app.getWebServer().getPort();
            var alice = HTTP.sendAsync(request(port, "alice", "identity"), HttpResponse.BodyHandlers.ofString());
            var bob = HTTP.sendAsync(request(port, "bob", "identity"), HttpResponse.BodyHandlers.ofString());
            assertStream(alice.get(25, TimeUnit.SECONDS), "alice", "WRITE", "bob", "READ");
            assertStream(bob.get(25, TimeUnit.SECONDS), "bob", "READ", "alice", "WRITE");

            // Bypass guard submission so installing a fresh snapshot cannot hide a leaked context.
            var pool = (ThreadPoolExecutor) ReflectionTestUtils.getField(app.getBean(McpSyncStreamingGuard.class),
                "executor");
            var both = new CyclicBarrier(2);
            Callable<Thread> probe = () -> {
                both.await(5, TimeUnit.SECONDS);
                assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
                return Thread.currentThread();
            };
            var first = pool.submit(probe);
            var second = pool.submit(probe);
            assertThat(app.getBean(Streams.class).workers).containsExactlyInAnyOrder(
                first.get(8, TimeUnit.SECONDS), second.get(8, TimeUnit.SECONDS));
        }
    }

    private void assertStream(HttpResponse<String> response, String user, String authority,
                              String other, String forbidden) throws Exception {
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("content-type").orElseThrow()).startsWith("text/event-stream");
        assertThat(response.body()).doesNotContain(other, forbidden, PASSWORD, credentials(user), credentials(other));
        var data = response.body().lines().filter(line -> line.startsWith("data:")).toList();
        assertThat(data).hasSize(3);
        String identity = user + "/[" + authority + "]";
        for (int i = 0; i < 2; i++) {
            JsonNode frame = JSON.readTree(data.get(i).substring(5));
            assertThat(frame.path("method").textValue()).isEqualTo("notifications/progress");
            assertThat(frame.at("/params/progressToken").textValue()).isEqualTo("token-" + user);
            assertThat(frame.at("/params/message").textValue()).isEqualTo(identity);
        }
        assertThat(JSON.readTree(data.get(2).substring(5)).at("/result/content/0/text").textValue())
            .isEqualTo(identity);
    }
}
