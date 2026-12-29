package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real embedded Tomcat 10.1.55 + real concurrent JDK HttpClient SSE integration test.
 * Verifies multiple simultaneous active SSE streams with gate-latched incremental delivery,
 * concurrent SecurityContext principal isolation, zero cross-stream frame/progressToken leakage,
 * and sibling stream resilience when one client disconnects abruptly mid-stream.
 */
@SpringBootTest(
    classes = McpModernConcurrentMultiSseRealHttpTest.MultiSseHostApp.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "mcp.modern.server.endpoint=/mcp",
        "mcp.modern.server.server-name=multi-sse-host",
        "mcp.modern.server.allowed-origins[0]=https://trusted.example",
        "mcp.modern.server.state.hmac-secret=0123456789abcdef0123456789abcdef",
        "mcp.modern.server.streaming.max-concurrency=4",
        "mcp.modern.server.streaming.max-queue-capacity=0",
        "mcp.modern.server.streaming.default-timeout=5s"
    }
)
class McpModernConcurrentMultiSseRealHttpTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build();

    @LocalServerPort
    private int port;

    @Autowired
    private MultiSseGateController gateController;

    @Test
    void threeConcurrentSseStreamsDeliverIncrementalFramesSimultaneouslyWithStrictPrincipalAndTokenIsolation()
            throws Exception {
        String batch = "batch-iso";
        gateController.resetBatch(batch);

        List<StreamSpec> specs = List.of(
            new StreamSpec("alice", "pw-alice", 101, "s-alice", "tok-alice"),
            new StreamSpec("bob", "pw-bob", 102, "s-bob", "tok-bob"),
            new StreamSpec("carol", "pw-carol", 103, "s-carol", "tok-carol")
        );

        CountDownLatch allStep1Received = new CountDownLatch(specs.size());
        ExecutorService clientPool = Executors.newFixedThreadPool(specs.size());
        try {
            List<Future<StreamTranscript>> futures = new ArrayList<>();
            for (StreamSpec spec : specs) {
                futures.add(clientPool.submit(() -> runFullSseStream(batch, spec, allStep1Received)));
            }

            // All 3 streams MUST deliver step-1 in real time while the server gate is still closed.
            assertThat(allStep1Received.await(5, TimeUnit.SECONDS))
                .as("All 3 concurrent SSE streams should deliver step-1 before step-2 gate opens")
                .isTrue();
            assertThat(gateController.maxObservedConcurrency(batch))
                .as("All 3 SSE streams must be concurrently active on embedded Tomcat")
                .isEqualTo(3);

            // Release all 3 gated streams to emit step-2 and final JSON-RPC results.
            gateController.releaseBatch(batch);

            for (int i = 0; i < specs.size(); i++) {
                StreamSpec spec = specs.get(i);
                StreamTranscript transcript = futures.get(i).get(5, TimeUnit.SECONDS);

                assertThat(transcript.statusCode).isEqualTo(200);
                assertThat(transcript.contentType).contains("text/event-stream");
                assertThat(transcript.step1Message).isEqualTo("step-1:" + spec.streamId + ":" + spec.user);
                assertThat(transcript.step1Token).isEqualTo(spec.progressToken);
                assertThat(transcript.step2Message).isEqualTo("step-2:" + spec.streamId + ":" + spec.user);
                assertThat(transcript.step2Token).isEqualTo(spec.progressToken);

                JsonNode finalMsg = transcript.finalEnvelope;
                assertThat(finalMsg).isNotNull();
                assertThat(finalMsg.path("jsonrpc").asText()).isEqualTo("2.0");
                assertThat(finalMsg.path("id").isIntegralNumber()).isTrue();
                assertThat(finalMsg.path("id").canConvertToInt()).isTrue();
                assertThat(finalMsg.path("id").intValue()).isEqualTo(spec.jsonRpcId);
                assertThat(finalMsg.has("error")).isFalse();
                assertThat(finalMsg.path("result").path("isError").isBoolean()).isTrue();
                assertThat(finalMsg.path("result").path("isError").booleanValue()).isFalse();
                assertThat(finalMsg.path("result").path("content").get(0).path("text").asText())
                    .isEqualTo("done:" + spec.streamId + ":" + spec.user);

                // Strict zero cross-stream leakage check across raw SSE payloads.
                String joinedRaw = String.join("\n", transcript.rawPayloads);
                for (StreamSpec other : specs) {
                    if (!other.user.equals(spec.user)) {
                        assertThat(joinedRaw)
                            .as("Stream %s must never leak sibling %s data", spec.streamId, other.streamId)
                            .doesNotContain(other.streamId)
                            .doesNotContain(other.progressToken)
                            .doesNotContain(other.user);
                    }
                }
            }
        } finally {
            gateController.releaseBatch(batch);
            clientPool.shutdownNow();
        }

        // Verify all guarded worker slots were cleanly reclaimed.
        assertThat(gateController.activeCount(batch)).isZero();
    }

    @Test
    void midStreamClientDisconnectOnOneStreamDoesNotDisruptSiblingConcurrentSseStreams() throws Exception {
        String batch = "batch-disc";
        gateController.resetBatch(batch);

        StreamSpec disconnectingSpec = new StreamSpec("alice", "pw-alice", 201, "s-drop", "tok-drop");
        StreamSpec survivorSpec = new StreamSpec("bob", "pw-bob", 202, "s-keep", "tok-keep");

        CountDownLatch bothStep1Received = new CountDownLatch(2);
        CountDownLatch dropClosed = new CountDownLatch(1);
        ExecutorService clientPool = Executors.newFixedThreadPool(2);
        try {
            Future<Void> dropFuture = clientPool.submit(() -> {
                HttpResponse<InputStream> resp = sendSseRequest(batch, disconnectingSpec);
                assertThat(resp.statusCode()).isEqualTo(200);
                try (InputStream body = resp.body();
                     BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
                    JsonNode first = readNextSseJson(reader, 4_000L);
                    assertThat(first.path("method").asText()).isEqualTo("notifications/progress");
                    assertThat(first.path("params").path("progressToken").asText()).isEqualTo(disconnectingSpec.progressToken);
                    assertThat(first.path("params").path("message").asText()).isEqualTo("step-1:s-drop:alice");
                    bothStep1Received.countDown();
                } finally {
                    // Closing InputStream abruptly aborts alice's SSE stream mid-flight.
                    dropClosed.countDown();
                }
                return null;
            });

            Future<StreamTranscript> survivorFuture = clientPool.submit(
                () -> runFullSseStream(batch, survivorSpec, bothStep1Received));

            assertThat(bothStep1Received.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(dropClosed.await(5, TimeUnit.SECONDS)).isTrue();
            dropFuture.get(5, TimeUnit.SECONDS);

            // Release gate after alice disconnected; bob's sibling stream MUST still complete cleanly.
            gateController.releaseBatch(batch);

            StreamTranscript survivor = survivorFuture.get(5, TimeUnit.SECONDS);
            assertThat(survivor.statusCode).isEqualTo(200);
            assertThat(survivor.contentType).contains("text/event-stream");
            assertThat(survivor.step1Message).isEqualTo("step-1:s-keep:bob");
            assertThat(survivor.step2Message).isEqualTo("step-2:s-keep:bob");
            assertThat(survivor.finalEnvelope.path("id").intValue()).isEqualTo(202);
            assertThat(survivor.finalEnvelope.path("result").path("isError").booleanValue()).isFalse();
            assertThat(survivor.finalEnvelope.path("result").path("content").get(0).path("text").asText())
                .isEqualTo("done:s-keep:bob");

            String survivorRaw = String.join("\n", survivor.rawPayloads);
            assertThat(survivorRaw)
                .doesNotContain("s-drop")
                .doesNotContain("tok-drop")
                .doesNotContain("alice");
        } finally {
            gateController.releaseBatch(batch);
            clientPool.shutdownNow();
        }
    }

    private StreamTranscript runFullSseStream(
            String batch, StreamSpec spec, CountDownLatch step1Delivered) throws Exception {
        HttpResponse<InputStream> resp = sendSseRequest(batch, spec);
        String contentType = resp.headers().firstValue("Content-Type").orElse("");
        List<String> rawPayloads = new ArrayList<>();
        String step1Msg = null;
        String step1Tok = null;
        String step2Msg = null;
        String step2Tok = null;
        JsonNode finalEnvelope = null;

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
            JsonNode msg1 = readNextSseJson(reader, 4_000L);
            rawPayloads.add(msg1.toString());
            assertThat(msg1.path("method").asText()).isEqualTo("notifications/progress");
            step1Tok = msg1.path("params").path("progressToken").asText();
            step1Msg = msg1.path("params").path("message").asText();
            step1Delivered.countDown();

            JsonNode msg2 = readNextSseJson(reader, 4_000L);
            rawPayloads.add(msg2.toString());
            assertThat(msg2.path("method").asText()).isEqualTo("notifications/progress");
            step2Tok = msg2.path("params").path("progressToken").asText();
            step2Msg = msg2.path("params").path("message").asText();

            finalEnvelope = readNextSseJson(reader, 4_000L);
            rawPayloads.add(finalEnvelope.toString());
        }

        return new StreamTranscript(
            resp.statusCode(), contentType, step1Msg, step1Tok, step2Msg, step2Tok, finalEnvelope, rawPayloads);
    }

    private HttpResponse<InputStream> sendSseRequest(String batch, StreamSpec spec) throws Exception {
        String payload = """
            {
              "jsonrpc": "2.0",
              "id": %d,
              "method": "tools/call",
              "params": {
                "name": "concurrent_stream",
                "arguments": {"batch": "%s", "streamId": "%s"},
                "_meta": {
                  "io.modelcontextprotocol/protocolVersion": "%s",
                  "io.modelcontextprotocol/clientCapabilities": {},
                  "progressToken": "%s"
                }
              }
            }
            """.formatted(spec.jsonRpcId, batch, spec.streamId, PROTOCOL_VERSION, spec.progressToken);

        String basic = Base64.getEncoder()
            .encodeToString((spec.user + ":" + spec.password).getBytes(StandardCharsets.UTF_8));
        HttpRequest req = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:" + port + "/mcp"))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Basic " + basic)
            .header("Origin", "https://trusted.example")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", PROTOCOL_VERSION)
            .header("Mcp-Method", "tools/call")
            .header("Mcp-Name", "concurrent_stream")
            .POST(HttpRequest.BodyPublishers.ofString(payload))
            .build();
        return HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
    }

    private static JsonNode readNextSseJson(BufferedReader reader, long timeoutMs) throws Exception {
        ExecutorService single = Executors.newSingleThreadExecutor();
        try {
            Future<JsonNode> f = single.submit(() -> {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("data:")) {
                        String data = line.substring("data:".length()).trim();
                        if (!data.isEmpty()) {
                            return MAPPER.readTree(data);
                        }
                    }
                }
                return null;
            });
            JsonNode node = f.get(timeoutMs, TimeUnit.MILLISECONDS);
            if (node == null) {
                throw new IllegalStateException("SSE stream closed before expected JSON frame");
            }
            return node;
        } catch (TimeoutException e) {
            throw new TimeoutException("Timed out waiting for next SSE data frame after " + timeoutMs + "ms");
        } finally {
            single.shutdownNow();
        }
    }

    private record StreamSpec(String user, String password, int jsonRpcId, String streamId, String progressToken) {}

    private record StreamTranscript(
        int statusCode,
        String contentType,
        String step1Message,
        String step1Token,
        String step2Message,
        String step2Token,
        JsonNode finalEnvelope,
        List<String> rawPayloads
    ) {}

    @Configuration
    @EnableAutoConfiguration
    static class MultiSseHostApp {

        @Bean
        MultiSseGateController multiSseGateController() {
            return new MultiSseGateController();
        }

        @Bean
        SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
            return http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                    .requestMatchers("/mcp").authenticated()
                    .anyRequest().permitAll())
                .httpBasic(Customizer.withDefaults())
                .build();
        }

        @Bean
        UserDetailsService userDetailsService() {
            return new InMemoryUserDetailsManager(
                User.withUsername("alice").password("{noop}pw-alice").roles("USER").build(),
                User.withUsername("bob").password("{noop}pw-bob").roles("USER").build(),
                User.withUsername("carol").password("{noop}pw-carol").roles("USER").build()
            );
        }

        @Bean
        McpSyncTool concurrentStreamTool(
                McpJsonMapper jsonMapper,
                MultiSseGateController gates) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("concurrent_stream", jsonMapper, """
                    {
                      "type": "object",
                      "properties": {
                        "batch": {"type": "string"},
                        "streamId": {"type": "string"}
                      },
                      "required": ["batch", "streamId"]
                    }
                    """).description("Gated concurrent SSE streaming tool").build(),
                (ctx, req) -> {
                    String batch = String.valueOf(req.arguments().get("batch"));
                    String streamId = String.valueOf(req.arguments().get("streamId"));
                    String principal = String.valueOf(ctx.transportContext().get("principal"));
                    return McpSyncResponse.streaming(notifier -> {
                        gates.enter(batch);
                        try {
                            notifier.progress(1.0, 2.0, "step-1:" + streamId + ":" + principal);
                            boolean released = gates.awaitRelease(batch, 4_000L);
                            if (!released) {
                                return McpSchema.CallToolResult.builder()
                                    .addContent(McpSchema.TextContent.builder("gate-timeout:" + streamId).build())
                                    .isError(true)
                                    .build();
                            }
                            notifier.progress(2.0, 2.0, "step-2:" + streamId + ":" + principal);
                            return McpSchema.CallToolResult.builder()
                                .addContent(McpSchema.TextContent.builder("done:" + streamId + ":" + principal).build())
                                .isError(false)
                                .build();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return McpSchema.CallToolResult.builder()
                                .addContent(McpSchema.TextContent.builder("interrupted:" + streamId).build())
                                .isError(true)
                                .build();
                        } finally {
                            gates.leave(batch);
                        }
                    });
                }
            );
        }
    }

    static final class MultiSseGateController {
        private final Map<String, CountDownLatch> gates = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> active = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> maxConcurrency = new ConcurrentHashMap<>();

        void resetBatch(String batch) {
            gates.put(batch, new CountDownLatch(1));
            active.put(batch, new AtomicInteger(0));
            maxConcurrency.put(batch, new AtomicInteger(0));
        }

        void enter(String batch) {
            int current = active.computeIfAbsent(batch, k -> new AtomicInteger(0)).incrementAndGet();
            maxConcurrency.computeIfAbsent(batch, k -> new AtomicInteger(0))
                .accumulateAndGet(current, Math::max);
        }

        void leave(String batch) {
            AtomicInteger c = active.get(batch);
            if (c != null) {
                c.decrementAndGet();
            }
        }

        boolean awaitRelease(String batch, long timeoutMs) throws InterruptedException {
            CountDownLatch latch = gates.computeIfAbsent(batch, k -> new CountDownLatch(1));
            return latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        }

        void releaseBatch(String batch) {
            CountDownLatch latch = gates.get(batch);
            if (latch != null) {
                latch.countDown();
            }
        }

        int maxObservedConcurrency(String batch) {
            AtomicInteger m = maxConcurrency.get(batch);
            return m != null ? m.get() : 0;
        }

        int activeCount(String batch) {
            AtomicInteger c = active.get(batch);
            return c != null ? c.get() : 0;
        }
    }
}
