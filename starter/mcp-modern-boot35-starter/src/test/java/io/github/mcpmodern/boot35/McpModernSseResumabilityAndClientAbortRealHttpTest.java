package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.mcpmodern.boot35.McpModernObservationRealHttpTest.ObservedStarterApp;
import io.github.mcpmodern.boot35.McpModernObservationRealHttpTest.RecordingObservationHandler;
import io.github.mcpmodern.boot35.McpModernObservationRealHttpTest.StreamObservationGate;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.RequestStateCodec;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(classes = {ObservedStarterApp.class, McpModernSseResumabilityAndClientAbortRealHttpTest.ResumeConfig.class},
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "mcp.modern.server.endpoint=/mcp", "mcp.modern.server.state.ttl=5m",
        "mcp.modern.server.streaming.max-concurrency=1", "mcp.modern.server.streaming.max-queue-capacity=0"
    })
class McpModernSseResumabilityAndClientAbortRealHttpTest {

    private static final String VERSION = "2026-07-28";
    private static final String STATE = UUID.randomUUID().toString();
    private static final List<String> KEYS = List.of(UUID.randomUUID().toString(),
        UUID.randomUUID().toString(), UUID.randomUUID().toString());
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final String CALL = """
        {"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"%s","arguments":{},%s
        "_meta":{"io.modelcontextprotocol/protocolVersion":"%s",
        "io.modelcontextprotocol/clientCapabilities":{"elicitation":{"form":{}}},"progressToken":7}}}
        """;

    @DynamicPropertySource
    static void keys(DynamicPropertyRegistry registry) {
        registry.add("mcp.modern.server.state.hmac-secret", () -> KEYS.get(0));
        registry.add("mcp.modern.server.state.verification-hmac-secrets[0]", () -> KEYS.get(1));
        registry.add("mcp.modern.server.state.verification-hmac-secrets[1]", () -> KEYS.get(2));
    }

    @Configuration(proxyBeanMethods = false)
    static class ResumeConfig {
        final AtomicInteger calls = new AtomicInteger();

        @Bean
        McpSyncTool resumeTool(McpJsonMapper mapper) {
            return McpSyncTool.of(McpSchema.Tool.builder("resume", mapper, """
                {"type":"object","properties":{}}
                """).build(), (ctx, req) -> {
                    calls.incrementAndGet();
                    String result = STATE.equals(req.requestState()) ? "resumed" : "missing";
                    return McpSyncResponse.result(McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder(result).build()).build());
                });
        }
    }

    @LocalServerPort int port;
    @Autowired McpSyncStreamingGuard guard;
    @Autowired McpModernHealthIndicator health;
    @Autowired RecordingObservationHandler observations;
    @Autowired StreamObservationGate gate;
    @Autowired RequestStateCodec codec;
    @Autowired ResumeConfig resume;

    @BeforeEach
    void reset() {
        observations.reset();
    }

    private HttpRequest.Builder request(String name, String body, String version) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
            .timeout(Duration.ofSeconds(6))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", version)
            .header("Mcp-Method", "tools/call").header("Mcp-Name", name)
            .POST(HttpRequest.BodyPublishers.ofString(body));
    }

    private HttpRequest.Builder call(String name) {
        return request(name, CALL.formatted(name, "", VERSION), VERSION);
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void assertDrained(int requests) {
        await().atMost(Duration.ofSeconds(4)).untilAsserted(() -> {
            assertThat(guard.getActiveCount()).isZero();
            assertThat(guard.getQueueSize()).isZero();
            assertThat(observations.activeCount.get()).isZero();
            assertThat(observations.stoppedCount.get()).isEqualTo(observations.startedCount.get());
            assertThat(observations.completed.stream()
                .filter(o -> McpModernObservationFilter.OBSERVATION_NAME.equals(o.name()))
                .filter(o -> o.lowCardinalityTags().containsKey("outcome")).count()).isEqualTo(requests);
        });
        assertThat(health.health().getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void abortAfterFirstEventReleasesOnlySlotAndFinishesObservations() throws Exception {
        var response = HTTP.send(call("obs_stream").build(), HttpResponse.BodyHandlers.ofInputStream());
        try (var reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(reader.lines().filter(line -> line.startsWith("data:")).findFirst().orElseThrow())
                .contains("notifications/progress", "obs-step-1");
            assertThat(guard.getActiveCount()).isOne();
            var sync = send(call("obs_ok"));
            assertThat(sync.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(sync.body()).at("/result/content/0/text").asText()).isEqualTo("ok");
            var refused = send(call("obs_stream"));
            assertThat(refused.statusCode()).isEqualTo(200);
            assertThat(refused.body()).contains(McpSyncStreamingGuard.STREAM_OVERLOADED_ERROR);
            assertThat(guard.getActiveCount()).isOne();
            // The original HTTP and tool observations must still be open after the rejection.
            await().atMost(Duration.ofSeconds(2)).until(() -> observations.activeCount.get() == 2);
            assertThat(gate.allowStep2.getCount()).isOne();
        } finally {
            // Close the client before allowing the worker to write its next frame.
            gate.allowStep2.countDown();
        }
        assertDrained(3);
        assertThat(send(call("obs_stream")).body()).contains("obs-step-2", "obs-stream-done");
        assertDrained(4);
    }

    @Test
    void everyRotationKeyEnforcesBothTimeBoundsAndIntegrity() throws Exception {
        assertThat(codec).isInstanceOf(RotatingRequestStateCodec.class);
        McpRequestContext context = mock(McpRequestContext.class);
        when(context.transportContext()).thenReturn(McpTransportContext.create(
            Map.of(McpModernSecurityContextSupport.PRINCIPAL_KEY, "anonymous")));
        when(context.method()).thenReturn("tools/call");
        when(context.primitiveName()).thenReturn("resume");
        Instant now = Instant.now();
        for (String key : KEYS) {
            String valid = seal(context, key, now);
            checkResume(valid, true);
            checkResume(seal(context, key, now.minusSeconds(360)), false);
            checkResume(seal(context, key, now.plusSeconds(60)), false);
            int pos = valid.lastIndexOf('.') + 1;
            checkResume(valid.substring(0, pos) + (valid.charAt(pos) == 'A' ? 'B' : 'A')
                + valid.substring(pos + 1), false);
        }
    }

    private String seal(McpRequestContext context, String key, Instant issued) {
        var properties = new McpModernServerProperties();
        properties.getState().setHmacSecret(key);
        properties.getState().setTtl(Duration.ofMinutes(5));
        return McpModernServerAutoConfiguration.requestStateCodec(properties, Clock.fixed(issued, ZoneOffset.UTC))
            .seal(context, STATE);
    }

    private void checkResume(String token, boolean valid) throws Exception {
        observations.reset();
        int before = resume.calls.get();
        String continuation = """
            "requestState":"%s","inputResponses":{"confirm":{"action":"accept","content":{"ok":true}}},
            """.formatted(token);
        var response = send(request("resume", CALL.formatted("resume", continuation, VERSION), VERSION));
        assertDrained(1);
        var surfaces = new StringWriter();
        surfaces.append(response.headers().toString()).append(response.body());
        for (var observation : observations.completed) {
            surfaces.append(observation.toString());
            if (observation.error() != null) {
                observation.error().printStackTrace(new PrintWriter(surfaces));
            }
        }
        String captured = surfaces.toString();
        assertThat(KEYS.stream().anyMatch(captured::contains) || captured.contains(STATE)
            || captured.contains(token)).as("sensitive continuation data exposed").isFalse();
        assertThat(response.statusCode()).isEqualTo(valid ? 200 : 400);
        JsonNode rpc = JSON.readTree(response.body());
        assertThat(rpc.path("jsonrpc").asText()).isEqualTo("2.0");
        assertThat(rpc.path("id").asInt()).isEqualTo(7);
        assertThat(resume.calls.get()).isEqualTo(before + (valid ? 1 : 0));
        if (valid) {
            assertThat(rpc.at("/result/content/0/text").asText()).isEqualTo("resumed");
        } else {
            assertThat(rpc.has("result")).isFalse();
            assertThat(rpc.at("/error/code").asInt()).isEqualTo(-32602);
            assertThat(rpc.at("/error/message").asText()).isEqualTo("Invalid or expired requestState");
        }
    }

    @Test
    void malformedLastEventIdDoesNotReplayStatelessPost() throws Exception {
        var response = send(call("obs_ok").header("Last-Event-ID", "bad::id?!"));
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).doesNotContain("bad::id?!");
        assertThat(JSON.readTree(response.body()).at("/result/content/0/text").asText()).isEqualTo("ok");
        assertDrained(1);
    }

    @Test
    void emptyBodyIsRejected() throws Exception {
        var response = send(request("obs_ok", "", VERSION));
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(JSON.readTree(response.body()).at("/error/code").asInt()).isEqualTo(-32700);
        assertDrained(1);
    }

    @Test
    void unsupportedVersionIsRejected() throws Exception {
        String version = "1999-01-01";
        var response = send(request("obs_ok", CALL.formatted("obs_ok", "", version), version));
        assertThat(response.statusCode()).isEqualTo(400);
        JsonNode rpc = JSON.readTree(response.body());
        assertThat(rpc.path("id").asInt()).isEqualTo(7);
        assertThat(rpc.at("/error/code").asInt()).isEqualTo(-32022);
        assertDrained(1);
    }
}
