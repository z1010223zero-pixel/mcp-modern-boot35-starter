package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.HmacRequestStateCodec;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.RequestStateCodec;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class McpModernSpiExtensibilityRealHttpTest {

    private static final String VERSION = "2026-07-28";
    private static final Map<String, Object> META = Map.of(
        "io.modelcontextprotocol/protocolVersion", VERSION,
        "io.modelcontextprotocol/clientCapabilities", Map.of());
    private static final String PRIMARY = "p".repeat(32);
    private static final List<String> FALLBACKS = List.of("a".repeat(32), "b".repeat(32), "c".repeat(32));
    private static final int CLIENTS = 4;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private ServletWebServerApplicationContext app;
    private URI endpoint;

    private static ServletWebServerApplicationContext start(Class<?>... sources) {
        return (ServletWebServerApplicationContext) new SpringApplicationBuilder(sources).run(
            "--server.address=127.0.0.1", "--server.port=0",
            "--mcp.modern.server.spring-ai.bridge-enabled=true",
            "--mcp.modern.server.state.hmac-secret=" + PRIMARY,
            "--mcp.modern.server.state.verification-hmac-secrets=" + String.join(",", FALLBACKS));
    }

    @BeforeAll
    void launch() {
        app = start(Host.class);
        assertThat(app.getWebServer()).isInstanceOf(TomcatWebServer.class);
        endpoint = URI.create("http://127.0.0.1:" + app.getWebServer().getPort() + "/mcp");
    }

    @AfterAll
    void close() {
        if (app != null) {
            app.close();
        }
    }

    @Test
    void cyclicBridgeFailureReturnsOnlyTheCustomPublicError() throws Exception {
        JsonNode response = post("ai_failure", 1);
        assertThat(response.toString()).doesNotContain("private-outer", "private-inner",
            "Exception", "Caused by", ".java:", "stackTrace", getClass().getName());
        assertThat(response).isEqualTo(json.readTree("""
            {"jsonrpc":"2.0","id":1,"result":{
              "isError":true,"content":[{"type":"text","text":"HOST_FAILURE"}],
              "resultType":"complete","_meta":{"io.modelcontextprotocol/serverInfo":{
                "name":"mcp-modern-boot35-server","version":"0.1.0"}}}}
            """));
    }

    @Test
    void hostCustomizerRunsInsideTheStarterToolObservation() throws Exception {
        assertThat(post("source_ping", 2).at("/result/content/0/text").textValue()).isEqualTo("pong");
        assertThat(app.getBean(ToolEvents.class).completed).containsOnlyOnce("source_ping:host:success");
    }

    @Test
    void explicitToolsThenOrderedSourceThenBridgeAcrossRepeatedRequests() throws Exception {
        for (int id = 3; id <= 5; id++) {
            JsonNode tools = post(null, id).at("/result/tools");
            assertThat(tools.isArray()).isTrue();
            assertThat(tools).extracting(tool -> tool.path("name").textValue())
                .containsExactly("z_rotation", "source_ping", "ai_failure");
        }
    }

    @Test
    void duplicateAcrossExplicitToolAndBridgePreventsStartup() {
        assertThatThrownBy(() -> start(Host.class, Collision.class).close())
            .hasRootCauseInstanceOf(IllegalStateException.class)
            .hasRootCauseMessage("Duplicate MCP tool name detected: 'ai_failure'");
    }

    @Test
    void concurrentRequestsSealWithPrimaryAndOpenAllThreeFallbacks() throws Exception {
        var codec = (RotatingRequestStateCodec) app.getBean(RequestStateCodec.class);
        assertThat(codec.getAdditionalVerificationKeyCount()).isEqualTo(3);
        var pool = Executors.newFixedThreadPool(CLIENTS);
        try {
            List<Future<JsonNode>> calls = new ArrayList<>();
            for (int i = 0; i < CLIENTS; i++) {
                int id = 10 + i;
                calls.add(pool.submit(() -> post("z_rotation", id)));
            }
            for (var call : calls) {
                JsonNode result = call.get(20, TimeUnit.SECONDS).path("result");
                assertThat(result.path("isError")).isEqualTo(json.getNodeFactory().booleanNode(false));
                assertThat(result.at("/content/0/text").textValue()).isEqualTo("verified");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private JsonNode post(String name, int id) throws Exception {
        String method = name == null ? "tools/list" : "tools/call";
        var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", VERSION)
            .header("Mcp-Method", method);
        if (name != null) {
            request.header("Mcp-Name", name);
        }
        var params = name == null ? Map.of("_meta", META)
            : Map.of("_meta", META, "name", name, "arguments", Map.of());
        String body = json.writeValueAsString(Map.of(
            "jsonrpc", "2.0", "id", id, "method", method, "params", params));
        var response = http.send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("body=%s", response.body()).isEqualTo(200);
        JsonNode rpc = json.readTree(response.body());
        assertThat(rpc.path("jsonrpc").textValue()).isEqualTo("2.0");
        assertThat(rpc.path("id")).isEqualTo(json.getNodeFactory().numberNode(id));
        assertThat(rpc.has("error")).as("body=%s", response.body()).isFalse();
        return rpc;
    }

    static class FailingTool {
        @Tool(name = "ai_failure", description = "Exercise the host error mapper")
        public String fail() {
            var outer = new IllegalStateException("private-outer");
            outer.initCause(new IllegalArgumentException("private-inner", outer));
            throw outer;
        }
    }

    static class ToolEvents implements ObservationHandler<Observation.Context> {
        final ConcurrentLinkedQueue<String> completed = new ConcurrentLinkedQueue<>();

        @Override
        public boolean supportsContext(Observation.Context context) {
            return "mcp.modern.server.tool".equals(context.getName());
        }

        @Override
        public void onStop(Observation.Context context) {
            completed.add(context.getLowCardinalityKeyValue("mcp.tool.name").getValue() + ":"
                + context.getLowCardinalityKeyValue("customizer").getValue() + ":"
                + context.getLowCardinalityKeyValue("mcp.tool.outcome").getValue());
        }
    }

    private static McpSchema.Tool definition(McpJsonMapper mapper, String name) {
        return McpSchema.Tool.builder(name, mapper, "{\"type\":\"object\",\"properties\":{}}")
            .description(name).build();
    }

    private static McpSyncResponse<McpSchema.CallToolOutcome> success(String text) {
        return McpSyncResponse.result(McpSchema.CallToolResult.builder()
            .addContent(McpSchema.TextContent.builder(text).build()).isError(false).build());
    }

    @Configuration(proxyBeanMethods = false)
    static class Collision {
        @Bean
        McpSyncTool duplicate(McpJsonMapper mapper) {
            return McpSyncTool.of(definition(mapper, "ai_failure"), (ctx, req) -> success("duplicate"));
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Host {
        @Bean
        SecurityFilterChain testSecurity(HttpSecurity http) throws Exception {
            return http.csrf(csrf -> csrf.ignoringRequestMatchers("/mcp"))
                .authorizeHttpRequests(auth -> auth.requestMatchers("/mcp").permitAll().anyRequest().denyAll())
                .build();
        }

        @Bean
        ToolCallbackProvider provider() {
            return MethodToolCallbackProvider.builder().toolObjects(new FailingTool()).build();
        }

        @Bean
        McpToolErrorMapper hostMapper() {
            var defaults = new DefaultMcpToolErrorMapper();
            return ex -> {
                // Spring AI wraps the failure in ToolExecutionException.
                Throwable cause = ex.getCause();
                assertThat(cause).isInstanceOf(IllegalStateException.class).hasMessage("private-outer");
                assertThat(cause.getCause().getCause()).isSameAs(cause);
                String message = defaults.mapError(ex);
                return DefaultMcpToolErrorMapper.PUBLIC_INTERNAL_TOOL_ERROR.equals(message)
                    ? "HOST_FAILURE" : message;
            };
        }

        @Bean
        ToolEvents events() {
            return new ToolEvents();
        }

        @Bean
        @Order(1)
        McpModernToolCustomizer hostCustomizer(ObservationRegistry registry) {
            return tool -> McpSyncTool.of(tool.definition(), (ctx, req) -> {
                registry.getCurrentObservation().lowCardinalityKeyValue("customizer", "host");
                return tool.handler().call(ctx, req);
            });
        }

        @Bean
        @Order(1)
        McpModernToolSource source(McpJsonMapper mapper) {
            return () -> List.of(McpSyncTool.of(definition(mapper, "source_ping"), (ctx, req) -> success("pong")));
        }

        private static RequestStateCodec singleKey(String key) {
            return HmacRequestStateCodec.builder().key(key.getBytes(StandardCharsets.UTF_8))
                .ttl(Duration.ofMinutes(5))
                .principalExtractor(ctx -> (String) ctx.get(McpModernSecurityContextSupport.PRINCIPAL_KEY))
                .build();
        }

        @Bean
        McpSyncTool rotation(McpJsonMapper mapper, RequestStateCodec shared) {
            var primary = singleKey(PRIMARY);
            var previous = FALLBACKS.stream().map(Host::singleKey).toList();
            var retired = singleKey("x".repeat(32));
            var barrier = new CyclicBarrier(CLIENTS);
            return McpSyncTool.of(definition(mapper, "z_rotation"), (ctx, req) -> {
                // Rendezvous on the server so serialized client requests cannot pass.
                int worker;
                try {
                    worker = barrier.await(8, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                } catch (java.util.concurrent.BrokenBarrierException | java.util.concurrent.TimeoutException ex) {
                    throw new IllegalStateException("Expected concurrent Tomcat handlers", ex);
                }
                for (int i = 0; i < 32; i++) {
                    String state = worker + "-" + i;
                    String token = shared.seal(ctx, state);
                    assertThat(primary.open(ctx, token)).isEqualTo(state);
                    assertThat(shared.open(ctx, token)).isEqualTo(state);
                    for (var signer : previous) {
                        assertThat(shared.open(ctx, signer.seal(ctx, state))).isEqualTo(state);
                    }
                    assertThat(shared.open(ctx, retired.seal(ctx, state))).isNull();
                }
                return success("verified");
            });
        }
    }
}
