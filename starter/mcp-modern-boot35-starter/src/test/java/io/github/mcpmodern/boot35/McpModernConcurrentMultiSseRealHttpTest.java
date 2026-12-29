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
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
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
 * Verifies multiple simultaneous active SSE streams through {@link McpSyncStreamingGuard} with:
 * <ul>
 *   <li>Per-stream independent gate release (one stream finishes to natural EOF while siblings remain live).</li>
 *   <li>Async worker {@link SecurityContextHolder} propagation &amp; strict principal/{@code progressToken} isolation.</li>
 *   <li>Full read-to-EOF event cardinality checks (exact 3 frames: step-1, step-2, final result; zero duplicates/leakage).</li>
 *   <li>Confirmed dual step-1 barrier before sibling mid-stream disconnect + real guard active-slot reclamation.</li>
 * </ul>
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
        "mcp.modern.server.streaming.default-timeout=8s"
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

    @Autowired
    private McpSyncStreamingGuard streamingGuard;

    @Test
    void threeConcurrentSseStreamsDeliverIncrementalFramesIndependentlyWithGuardAndAsyncSecurityIsolation()
            throws Exception {
        String batch = "batch-iso";
        gateController.resetBatch(batch);

        StreamSpec alice = new StreamSpec("alice", "pw-alice", 101, "s-alice", "tok-alice");
        StreamSpec bob = new StreamSpec("bob", "pw-bob", 102, "s-bob", "tok-bob");
        StreamSpec carol = new StreamSpec("carol", "pw-carol", 103, "s-carol", "tok-carol");
        List<StreamSpec> specs = List.of(alice, bob, carol);

        CountDownLatch allStep1Received = new CountDownLatch(specs.size());
        ExecutorService clientPool = Executors.newFixedThreadPool(specs.size());
        try {
            Future<StreamTranscript> aliceFuture = clientPool.submit(
                () -> runFullSseStreamToEof(batch, alice, allStep1Received));
            Future<StreamTranscript> bobFuture = clientPool.submit(
                () -> runFullSseStreamToEof(batch, bob, allStep1Received));
            Future<StreamTranscript> carolFuture = clientPool.submit(
                () -> runFullSseStreamToEof(batch, carol, allStep1Received));

            // All 3 streams MUST deliver step-1 while every per-stream gate is still closed.
            assertThat(allStep1Received.await(5, TimeUnit.SECONDS))
                .as("All 3 concurrent SSE streams should deliver step-1 before any gate opens")
                .isTrue();
            assertThat(gateController.maxObservedConcurrency(batch)).isEqualTo(3);
            assertThat(streamingGuard.getActiveCount())
                .as("All 3 guarded worker threads must be active concurrently in McpSyncStreamingGuard")
                .isEqualTo(3);

            // Release ONLY bob first; bob must complete cleanly to natural EOF while alice and carol remain active.
            gateController.releaseStream(batch, bob.streamId);
            StreamTranscript bobTranscript = bobFuture.get(6, TimeUnit.SECONDS);
            assertFullStreamTranscript(bobTranscript, bob, specs);

            assertThat(aliceFuture.isDone())
                .as("alice stream must remain open while only bob's gate was released")
                .isFalse();
            assertThat(carolFuture.isDone())
                .as("carol stream must remain open while only bob's gate was released")
                .isFalse();
            assertThat(awaitGuardActiveCount(2, 2_000L))
                .as("McpSyncStreamingGuard must reclaim bob's worker slot immediately while alice & carol run")
                .isTrue();

            // Release alice and carol; both must complete cleanly to natural EOF with zero cross-stream leakage.
            gateController.releaseStream(batch, alice.streamId);
            gateController.releaseStream(batch, carol.streamId);

            assertFullStreamTranscript(aliceFuture.get(6, TimeUnit.SECONDS), alice, specs);
            assertFullStreamTranscript(carolFuture.get(6, TimeUnit.SECONDS), carol, specs);
        } finally {
            gateController.releaseAll(batch);
            clientPool.shutdownNow();
        }

        assertThat(awaitGuardActiveCount(0, 3_000L))
            .as("All McpSyncStreamingGuard worker slots must be reclaimed after all SSE streams reach EOF")
            .isTrue();
        assertThat(gateController.activeCount(batch)).isZero();
    }

    @Test
    void midStreamClientDisconnectAfterBothStreamsStartDoesNotDisruptSiblingAndReclaimsGuardSlots()
            throws Exception {
        String batch = "batch-disc";
        gateController.resetBatch(batch);

        StreamSpec dropper = new StreamSpec("alice", "pw-alice", 201, "s-drop", "tok-drop");
        StreamSpec survivor = new StreamSpec("bob", "pw-bob", 202, "s-keep", "tok-keep");

        CountDownLatch bothStep1Confirmed = new CountDownLatch(2);
        CountDownLatch dropClosed = new CountDownLatch(1);
        ExecutorService clientPool = Executors.newFixedThreadPool(2);
        try {
            Future<Void> dropFuture = clientPool.submit(() -> {
                HttpResponse<InputStream> resp = sendSseRequest(batch, dropper);
                assertThat(resp.statusCode()).isEqualTo(200);
                try (InputStream body = resp.body();
                     BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
                    JsonNode first = readNextSseJson(reader, 4_000L);
                    assertThat(first.path("method").asText()).isEqualTo("notifications/progress");
                    assertThat(first.path("params").path("progressToken").asText()).isEqualTo(dropper.progressToken);
                    assertThat(first.path("params").path("message").asText()).isEqualTo("step-1:s-drop:alice");
                    bothStep1Confirmed.countDown();
                    // Wait until bob's sibling reader has ALSO confirmed step-1 before aborting alice's stream.
                    assertThat(bothStep1Confirmed.await(5, TimeUnit.SECONDS))
                        .as("Both alice and bob must confirm step-1 before alice disconnects")
                        .isTrue();
                } finally {
                    dropClosed.countDown();
                }
                return null;
            });

            Future<StreamTranscript> survivorFuture = clientPool.submit(
                () -> runFullSseStreamToEof(batch, survivor, bothStep1Confirmed));

            assertThat(bothStep1Confirmed.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(dropClosed.await(5, TimeUnit.SECONDS)).isTrue();
            dropFuture.get(5, TimeUnit.SECONDS);

            assertThat(survivorFuture.isDone())
                .as("bob's sibling stream must still be alive right after alice disconnects")
                .isFalse();

            // Release bob's gate after alice disconnected; bob MUST finish cleanly to natural EOF.
            gateController.releaseStream(batch, survivor.streamId);
            StreamTranscript survivorTranscript = survivorFuture.get(6, TimeUnit.SECONDS);
            assertFullStreamTranscript(survivorTranscript, survivor, List.of(dropper, survivor));

            // Release dropper's gate so its cooperative worker finishes and returns its guard slot.
            gateController.releaseStream(batch, dropper.streamId);
        } finally {
            gateController.releaseAll(batch);
            clientPool.shutdownNow();
        }

        assertThat(awaitGuardActiveCount(0, 3_000L))
            .as("All McpSyncStreamingGuard worker slots must be reclaimed after sibling disconnect and completion")
            .isTrue();
        assertThat(gateController.activeCount(batch)).isZero();
    }

    private boolean awaitGuardActiveCount(int expected, long timeoutMs) throws InterruptedException {
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadlineNs) {
            if (streamingGuard.getActiveCount() == expected) {
                return true;
            }
            Thread.sleep(20L);
        }
        return streamingGuard.getActiveCount() == expected;
    }

    private static void assertFullStreamTranscript(
            StreamTranscript transcript, StreamSpec spec, List<StreamSpec> allSpecs) {
        assertThat(transcript.statusCode).isEqualTo(200);
        assertThat(transcript.contentType).contains("text/event-stream");
        assertThat(transcript.allEvents)
            .as("Stream %s must emit exact 3 SSE JSON events (step-1, step-2, final result) before natural EOF",
                spec.streamId)
            .hasSize(3);

        JsonNode msg1 = transcript.allEvents.get(0);
        assertThat(msg1.path("method").asText()).isEqualTo("notifications/progress");
        assertThat(msg1.path("params").path("progressToken").asText()).isEqualTo(spec.progressToken);
        assertThat(msg1.path("params").path("message").asText())
            .isEqualTo("step-1:" + spec.streamId + ":" + spec.user);

        JsonNode msg2 = transcript.allEvents.get(1);
        assertThat(msg2.path("method").asText()).isEqualTo("notifications/progress");
        assertThat(msg2.path("params").path("progressToken").asText()).isEqualTo(spec.progressToken);
        assertThat(msg2.path("params").path("message").asText())
            .isEqualTo("step-2:" + spec.streamId + ":" + spec.user);

        JsonNode finalMsg = transcript.allEvents.get(2);
        assertThat(finalMsg.path("jsonrpc").asText()).isEqualTo("2.0");
        assertThat(finalMsg.path("id").isIntegralNumber()).isTrue();
        assertThat(finalMsg.path("id").canConvertToInt()).isTrue();
        assertThat(finalMsg.path("id").intValue()).isEqualTo(spec.jsonRpcId);
        assertThat(finalMsg.has("error")).isFalse();
        assertThat(finalMsg.path("result").path("isError").isBoolean()).isTrue();
        assertThat(finalMsg.path("result").path("isError").booleanValue()).isFalse();
        assertThat(finalMsg.path("result").path("content").get(0).path("text").asText())
            .isEqualTo("done:" + spec.streamId + ":" + spec.user);

        String joinedRaw = String.join("\n", transcript.rawPayloads);
        for (StreamSpec other : allSpecs) {
            if (!other.user.equals(spec.user)) {
                assertThat(joinedRaw)
                    .as("Stream %s must never leak sibling %s data", spec.streamId, other.streamId)
                    .doesNotContain(other.streamId)
                    .doesNotContain(other.progressToken)
                    .doesNotContain(other.user);
            }
        }
    }

    private StreamTranscript runFullSseStreamToEof(
            String batch, StreamSpec spec, CountDownLatch step1Delivered) throws Exception {
        HttpResponse<InputStream> resp = sendSseRequest(batch, spec);
        String contentType = resp.headers().firstValue("Content-Type").orElse("");
        List<JsonNode> allEvents = new ArrayList<>();
        List<String> rawPayloads = new ArrayList<>();

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
            JsonNode msg1 = readNextSseJson(reader, 4_000L);
            if (msg1 == null) {
                throw new IllegalStateException("SSE stream " + spec.streamId + " closed before step-1");
            }
            allEvents.add(msg1);
            rawPayloads.add(msg1.toString());
            step1Delivered.countDown();

            long eofDeadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
            while (true) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(eofDeadlineNs - System.nanoTime());
                if (remainingMs <= 0) {
                    throw new TimeoutException(
                        "SSE stream " + spec.streamId + " did not reach natural EOF within 6s");
                }
                JsonNode next = readNextSseJson(reader, remainingMs);
                if (next == null) {
                    break; // Natural EOF confirmed.
                }
                allEvents.add(next);
                rawPayloads.add(next.toString());
            }
        }

        return new StreamTranscript(resp.statusCode(), contentType, allEvents, rawPayloads);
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
            .timeout(Duration.ofSeconds(12))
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
            return f.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new TimeoutException("Timed out waiting for next SSE data frame/EOF after " + timeoutMs + "ms");
        } finally {
            single.shutdownNow();
        }
    }

    private record StreamSpec(String user, String password, int jsonRpcId, String streamId, String progressToken) {}

    private record StreamTranscript(
        int statusCode,
        String contentType,
        List<JsonNode> allEvents,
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
                McpSyncStreamingGuard guard,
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
                    """).description("Gated concurrent SSE streaming tool guarded by McpSyncStreamingGuard").build(),
                (ctx, req) -> {
                    String batch = String.valueOf(req.arguments().get("batch"));
                    String streamId = String.valueOf(req.arguments().get("streamId"));
                    return McpSyncResponse.streaming(notifier -> {
                        try {
                            return McpModernSecurityContextSupport.runWithTransportSecurityContext(
                                ctx.transportContext(),
                                () -> guard.runBounded(Duration.ofSeconds(8), () -> {
                                    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
                                    String workerPrincipal = (auth != null && auth.isAuthenticated())
                                        ? auth.getName() : "MISSING";
                                    gates.enter(batch);
                                    try {
                                        notifier.progress(1.0, 2.0, "step-1:" + streamId + ":" + workerPrincipal);
                                        boolean released = gates.awaitStreamRelease(batch, streamId, 6_000L);
                                        if (!released) {
                                            return McpSchema.CallToolResult.builder()
                                                .addContent(McpSchema.TextContent.builder("gate-timeout:" + streamId).build())
                                                .isError(true)
                                                .build();
                                        }
                                        Authentication authAfter = SecurityContextHolder.getContext().getAuthentication();
                                        String workerPrincipalAfter = (authAfter != null && authAfter.isAuthenticated())
                                            ? authAfter.getName() : "MISSING";
                                        notifier.progress(2.0, 2.0, "step-2:" + streamId + ":" + workerPrincipalAfter);
                                        return McpSchema.CallToolResult.builder()
                                            .addContent(McpSchema.TextContent.builder(
                                                "done:" + streamId + ":" + workerPrincipalAfter).build())
                                            .isError(false)
                                            .build();
                                    } finally {
                                        gates.leave(batch);
                                    }
                                }));
                        } catch (Exception e) {
                            return McpSchema.CallToolResult.builder()
                                .addContent(McpSchema.TextContent.builder("unexpected-error:" + streamId).build())
                                .isError(true)
                                .build();
                        }
                    });
                }
            );
        }
    }

    static final class MultiSseGateController {
        private final Map<String, Map<String, CountDownLatch>> streamGates = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> active = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> maxConcurrency = new ConcurrentHashMap<>();

        void resetBatch(String batch) {
            streamGates.put(batch, new ConcurrentHashMap<>());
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

        boolean awaitStreamRelease(String batch, String streamId, long timeoutMs) throws InterruptedException {
            CountDownLatch latch = streamGates
                .computeIfAbsent(batch, k -> new ConcurrentHashMap<>())
                .computeIfAbsent(streamId, k -> new CountDownLatch(1));
            return latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        }

        void releaseStream(String batch, String streamId) {
            streamGates
                .computeIfAbsent(batch, k -> new ConcurrentHashMap<>())
                .computeIfAbsent(streamId, k -> new CountDownLatch(1))
                .countDown();
        }

        void releaseAll(String batch) {
            Map<String, CountDownLatch> map = streamGates.get(batch);
            if (map != null) {
                map.values().forEach(CountDownLatch::countDown);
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
