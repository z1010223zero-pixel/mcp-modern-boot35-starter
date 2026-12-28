package com.example.poc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.HmacRequestStateCodec;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextClosedEvent;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.reflect.Constructor;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M0 Day 3 verification suite:
 * 1. Explicit shared-key HmacRequestStateCodec boundaries (cross-instance resume, wrong key,
 *    tampering, TTL expiry, principal+tenant binding, and honest non-confidentiality check).
 *    Note: HmacRequestStateCodec.open(...) returns null on verification failure.
 * 2. Real graceful shutdown of embedded Tomcat 10.1 while an SSE request is actively in-flight,
 *    using bounded per-frame deadlines and an observable Tomcat drain barrier (no blind sleep).
 * 3. Negative self-check proving bounded SSE reader fails fast with TimeoutException on stalled stream.
 */
class HostADay3VerificationTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant start) {
            this.current = new AtomicReference<>(start);
        }

        void advance(Duration d) {
            current.updateAndGet(i -> i.plus(d));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    private static McpRequestContext newRequestContext(String method, String primitiveName, String principal, String tenant) throws Exception {
        McpTransportContext transportCtx = McpTransportContext.create(Map.of(
            "principal", principal,
            "tenant", tenant
        ));
        Constructor<McpRequestContext> ctor = McpRequestContext.class.getDeclaredConstructor(
            Object.class,
            String.class,
            String.class,
            McpSchema.ClientCapabilities.class,
            McpSchema.Implementation.class,
            Object.class,
            String.class,
            Map.class,
            McpTransportContext.class,
            boolean.class,
            boolean.class
        );
        ctor.setAccessible(true);
        return ctor.newInstance(
            "req-1",
            method,
            PROTOCOL_VERSION,
            McpSchema.ClientCapabilities.NONE,
            null,
            null,
            primitiveName,
            Map.of(),
            transportCtx,
            false,
            false
        );
    }

    private static HmacRequestStateCodec buildCodec(byte[] key, Duration ttl, Clock clock, McpJsonMapper jsonMapper) {
        return HmacRequestStateCodec.builder()
            .key(key)
            .ttl(ttl)
            .clock(clock)
            .jsonMapper(jsonMapper)
            .principalExtractor(ctx -> {
                Object tenant = ctx.get("tenant");
                Object principal = ctx.get("principal");
                return (tenant != null ? tenant : "none") + "|" + (principal != null ? principal : "anonymous");
            })
            .build();
    }

    @Test
    void test1_sharedHmacCodecCrossInstanceResumeAndSecurityBoundaries() throws Exception {
        byte[] sharedKey = new byte[32];
        byte[] otherKey = new byte[32];
        SecureRandom rng = new SecureRandom();
        rng.nextBytes(sharedKey);
        rng.nextBytes(otherKey);

        MutableClock clock = new MutableClock(Instant.parse("2026-12-28T00:00:00Z"));
        McpJsonMapper jsonMapper = new JacksonMcpJsonMapper(new ObjectMapper());

        HmacRequestStateCodec replicaA = buildCodec(sharedKey, Duration.ofMinutes(5), clock, jsonMapper);
        HmacRequestStateCodec replicaB = buildCodec(sharedKey, Duration.ofMinutes(5), clock, jsonMapper);
        HmacRequestStateCodec wrongKeyReplica = buildCodec(otherKey, Duration.ofMinutes(5), clock, jsonMapper);

        McpRequestContext aliceTenantA = newRequestContext("tools/call", "order_wizard", "alice", "tenant-a");
        McpRequestContext bobTenantA = newRequestContext("tools/call", "order_wizard", "bob", "tenant-a");
        McpRequestContext aliceTenantB = newRequestContext("tools/call", "order_wizard", "alice", "tenant-b");

        String state = "{\"step\":2,\"draftOrderId\":\"ORD-42\"}";
        String sealed = replicaA.seal(aliceTenantA, state);
        assertThat(sealed).isNotBlank();

        // 1. Honest security fact: HMAC signs (integrity/authenticity), does NOT encrypt.
        String payloadPart = sealed.split("\\.")[0];
        String decodedPayload = new String(Base64.getUrlDecoder().decode(payloadPart), StandardCharsets.UTF_8);
        assertThat(decodedPayload).contains("ORD-42");

        // 2. Cross-instance resume succeeds with matching shared key + principal + tenant within TTL.
        assertThat(replicaB.open(aliceTenantA, sealed)).isEqualTo(state);

        // 3. Wrong key rejected (open returns null).
        assertThat(wrongKeyReplica.open(aliceTenantA, sealed)).isNull();

        // 4. Tampered token rejected (open returns null).
        char flip = sealed.charAt(0) == 'A' ? 'B' : 'A';
        String tampered = flip + sealed.substring(1);
        assertThat(replicaB.open(aliceTenantA, tampered)).isNull();

        // 5. Principal mismatch rejected (open returns null).
        assertThat(replicaB.open(bobTenantA, sealed)).isNull();

        // 6. Tenant mismatch rejected (open returns null).
        assertThat(replicaB.open(aliceTenantB, sealed)).isNull();

        // 7. TTL expiration rejected (open returns null).
        clock.advance(Duration.ofMinutes(5).plusSeconds(1));
        assertThat(replicaB.open(aliceTenantA, sealed)).isNull();
    }

    @Test
    void test2_gracefulShutdownWithActiveInFlightSseStream() throws Exception {
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(HostAApplication.class)
            .properties(
                "server.port=0",
                "server.shutdown=graceful",
                "spring.lifecycle.timeout-per-shutdown-phase=5s"
            )
            .run();

        CountDownLatch contextClosedPublished = new CountDownLatch(1);
        ctx.addApplicationListener((ApplicationListener<ContextClosedEvent>) event -> contextClosedPublished.countDown());

        ExecutorService shutdownExec = Executors.newSingleThreadExecutor();
        ExecutorService readerExec = Executors.newSingleThreadExecutor();
        String taskId = "shutdown-" + UUID.randomUUID();
        HostAApplication.StreamGateRegistry gates = ctx.getBean(HostAApplication.StreamGateRegistry.class);
        ObjectMapper objectMapper = ctx.getBean(ObjectMapper.class);
        gates.registerTask(taskId);

        try {
            int port = ((ServletWebServerApplicationContext) ctx).getWebServer().getPort();
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            String basic = "Basic " + Base64.getEncoder().encodeToString("alice:secret".getBytes(StandardCharsets.UTF_8));
            String body = """
                {"jsonrpc":"2.0","id":99,"method":"tools/call","params":{"name":"stream_gated","arguments":{"taskId":"%s","maxWaitMs":4000},"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{},"progressToken":"tok-%s"}}}
                """.formatted(taskId, PROTOCOL_VERSION, taskId);

            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/mcp"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                .header("Mcp-Method", "tools/call")
                .header("Mcp-Name", "stream_gated")
                .header("Authorization", basic)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

            HttpResponse<InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
            assertThat(resp.statusCode()).isEqualTo(200);
            assertThat(resp.headers().firstValue("Content-Type").orElse("")).contains("text/event-stream");

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                // 1. Bounded read confirms step-1 frame arrived and server task is actively blocked in-flight
                String firstData = readNextDataLineBounded(readerExec, reader, 3000);
                assertThat(firstData).isNotNull();
                JsonNode p1 = objectMapper.readTree(firstData);
                assertThat(p1.path("method").asText()).isEqualTo("notifications/progress");
                assertThat(p1.path("params").path("progressToken").asText()).isEqualTo("tok-" + taskId);
                assertThat(p1.path("params").path("message").asText()).isEqualTo("step-1:" + taskId);
                assertThat(gates.awaitCompleted(taskId, 50)).isFalse();

                // 2. Initiate graceful shutdown asynchronously while SSE stream is open and blocked
                Future<?> shutdownFuture = shutdownExec.submit(ctx::close);

                // 3. Deterministic drain barrier (DOT-006): wait for ContextClosedEvent AND verify Tomcat
                // has entered graceful drain (new requests rejected with 503 / IOException)
                assertThat(contextClosedPublished.await(3, TimeUnit.SECONDS)).isTrue();
                boolean newRequestsRejected = awaitDrainBarrierRejectsNewRequests(port, basic, 3000);
                assertThat(newRequestsRejected)
                    .as("Tomcat graceful shutdown must reject new HTTP requests while draining active SSE")
                    .isTrue();

                // Deterministic proof: shutdown is STILL waiting on our active SSE stream (not completed prematurely)
                assertThat(shutdownFuture.isDone()).isFalse();
                assertThat(gates.awaitCompleted(taskId, 50)).isFalse();

                // 4. Release the in-flight task so it can finish cleanly during graceful drain
                gates.allowFinish(taskId);

                // 5. Bounded per-frame reads verify step-2 and strict final JSON-RPC result before close
                String secondData = readNextDataLineBounded(readerExec, reader, 3000);
                assertThat(secondData).isNotNull();
                JsonNode p2 = objectMapper.readTree(secondData);
                assertThat(p2.path("method").asText()).isEqualTo("notifications/progress");
                assertThat(p2.path("params").path("progressToken").asText()).isEqualTo("tok-" + taskId);
                assertThat(p2.path("params").path("message").asText()).isEqualTo("step-2:" + taskId);

                String finalData = readNextDataLineBounded(readerExec, reader, 3000);
                assertThat(finalData).isNotNull();
                JsonNode finalNode = objectMapper.readTree(finalData);
                assertThat(finalNode.get("id").isIntegralNumber()).isTrue();
                assertThat(finalNode.get("id").intValue()).isEqualTo(99);
                assertThat(finalNode.has("error")).isFalse();
                assertThat(finalNode.path("result").path("isError").asBoolean()).isFalse();
                assertThat(finalNode.path("result").path("content").get(0).path("text").asText())
                    .isEqualTo("done:" + taskId);

                // 6. Context close must finish cleanly once the active SSE stream drains
                shutdownFuture.get(8, TimeUnit.SECONDS);
                assertThat(gates.awaitCompleted(taskId, 2000)).isTrue();
            }
        } finally {
            gates.clear(taskId);
            if (ctx.isActive()) {
                ctx.close();
            }
            shutdownExec.shutdownNow();
            readerExec.shutdownNow();
        }
    }

    @Test
    void test3_boundedSseReaderFailsFastOnStalledStream() throws Exception {
        // DOT-006 negative self-check: a stalled SSE stream with no data frame must fail with TimeoutException
        ExecutorService readerExec = Executors.newSingleThreadExecutor();
        try (PipedOutputStream out = new PipedOutputStream();
             PipedInputStream in = new PipedInputStream(out);
             BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            out.write(": keep-alive comment without data frame\n".getBytes(StandardCharsets.UTF_8));
            out.flush();

            assertThatThrownBy(() -> readNextDataLineBounded(readerExec, reader, 150))
                .isInstanceOf(TimeoutException.class);
        } finally {
            readerExec.shutdownNow();
        }
    }

    private static boolean awaitDrainBarrierRejectsNewRequests(int port, String basicAuth, long maxWaitMs) throws InterruptedException {
        HttpClient probeClient = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(300)).build();
        String probeBody = """
            {"jsonrpc":"2.0","id":777,"method":"server/discover","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{}}}}
            """.formatted(PROTOCOL_VERSION);
        HttpRequest probeReq = HttpRequest.newBuilder()
            .uri(URI.create("http://127.0.0.1:" + port + "/mcp"))
            .timeout(Duration.ofMillis(500))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("MCP-Protocol-Version", PROTOCOL_VERSION)
            .header("Mcp-Method", "server/discover")
            .header("Authorization", basicAuth)
            .POST(HttpRequest.BodyPublishers.ofString(probeBody))
            .build();

        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxWaitMs);
        while (System.nanoTime() < deadline) {
            try {
                HttpResponse<String> probeResp = probeClient.send(probeReq, HttpResponse.BodyHandlers.ofString());
                if (probeResp.statusCode() == 503) {
                    return true;
                }
            } catch (IOException e) {
                // Connector paused / refusing new connections during graceful drain
                return true;
            }
            TimeUnit.MILLISECONDS.sleep(25);
        }
        return false;
    }

    private static String readNextDataLineBounded(ExecutorService readerExec, BufferedReader reader, long timeoutMs) throws Exception {
        Future<String> f = readerExec.submit(() -> readNextDataLine(reader));
        try {
            return f.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            throw e;
        }
    }

    private static String readNextDataLine(BufferedReader reader) throws Exception {
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.startsWith("data:")) {
                return line.substring("data:".length()).trim();
            }
        }
        return null;
    }
}
