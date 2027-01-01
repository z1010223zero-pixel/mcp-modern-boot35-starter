package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.HmacRequestStateCodec;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.RequestStateCodec;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class McpModernBackpressureAndLatencyBenchmarkTest {
    private static final String VERSION = "2026-07-28";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({ServletWebServerFactoryAutoConfiguration.class, McpModernServerAutoConfiguration.class})
    static class Host {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger executions = new AtomicInteger();
        volatile McpRequestContext context;

        @Bean
        McpSyncTool ping(McpJsonMapper mapper) {
            return McpSyncTool.of(tool("ping", mapper), (ctx, req) -> {
                context = ctx;
                return McpSyncResponse.result(ok());
            });
        }

        @Bean
        McpSyncTool stream(McpJsonMapper mapper, McpSyncStreamingGuard guard) {
            return McpSyncTool.of(tool("stream", mapper), (ctx, req) ->
                guard.execute(ctx.transportContext(), Duration.ofSeconds(60), () -> {
                    executions.incrementAndGet();
                    entered.countDown();
                    if (!release.await(45, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Stream was never released");
                    }
                    return ok();
                }));
        }

        private McpSchema.Tool tool(String name, McpJsonMapper mapper) {
            return McpSchema.Tool.builder(name, mapper, "{\"type\":\"object\",\"properties\":{}}").build();
        }

        private McpSchema.CallToolResult ok() {
            return McpSchema.CallToolResult.builder().isError(false)
                .addContent(McpSchema.TextContent.builder("ok").build()).build();
        }
    }

    @Test
    void loopbackAndKeyRotation() throws Exception {
        try (var app = (ServletWebServerApplicationContext) new SpringApplicationBuilder(Host.class).run(
                "--server.address=127.0.0.1", "--server.port=0",
                "--mcp.modern.server.state.hmac-secret=benchmark-test-only-0123456789abcdef",
                "--mcp.modern.server.streaming.max-concurrency=1",
                "--mcp.modern.server.streaming.max-queue-capacity=0")) {
            assertThat(app.getWebServer()).isInstanceOf(TomcatWebServer.class);
            int port = app.getWebServer().getPort();
            Host host = app.getBean(Host.class);
            measureJson(request(port, "ping", 1));
            checkBackpressure(port, host, app.getBean(McpSyncStreamingGuard.class));
            measureCodec(host.context);
        }
    }

    private HttpRequest request(int port, String name, int id) {
        String body = """
            {"jsonrpc":"2.0","id":%d,"method":"tools/call","params":{"name":"%s","arguments":{},
            "_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{}}}}
            """.formatted(id, name, VERSION);
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
            .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", VERSION).header("Mcp-Method", "tools/call").header("Mcp-Name", name)
            .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private void checkResponse(HttpResponse<String> response, int id, boolean stream, boolean overloaded)
            throws Exception {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow())
            .startsWith(stream ? "text/event-stream" : "application/json");
        String body = response.body();
        if (stream) {
            var frames = body.lines().filter(line -> line.startsWith("data:")).toList();
            assertThat(frames).hasSize(1);
            body = frames.get(0).substring(5);
        }
        var rpc = JSON.readTree(body);
        assertThat(rpc.has("error")).isFalse();
        assertThat(rpc.path("id").intValue()).isEqualTo(id);
        assertThat(rpc.at("/result/isError").booleanValue()).isEqualTo(overloaded);
        assertThat(rpc.at("/result/content/0/text").textValue())
            .isEqualTo(overloaded ? McpSyncStreamingGuard.STREAM_OVERLOADED_ERROR : "ok");
    }

    private void measureJson(HttpRequest request) throws Exception {
        var handler = HttpResponse.BodyHandlers.ofString();
        for (int i = 0; i < 16; i++) {
            checkResponse(http.send(request, handler), 1, false, false);
        }
        long[] samples = new long[100];
        long start = System.nanoTime();
        for (int i = 0; i < samples.length; i++) {
            long before = System.nanoTime();
            var response = http.send(request, handler);
            samples[i] = System.nanoTime() - before;
            checkResponse(response, 1, false, false);
        }
        double rate = perSecond(samples.length, start);
        Arrays.sort(samples);
        // Nearest ranks for exactly 100 samples.
        System.out.printf(Locale.ROOT, "JSON n=100 failures=0 p50=%.3f ms p95=%.3f ms p99=%.3f ms %.2f req/s%n",
            samples[49] / 1e6, samples[94] / 1e6, samples[98] / 1e6, rate);
    }

    private void checkBackpressure(int port, Host host, McpSyncStreamingGuard guard) throws Exception {
        assertThat(guard.getMaxConcurrency()).isOne();
        assertThat(guard.getMaxQueueCapacity()).isZero();
        var handler = HttpResponse.BodyHandlers.ofString();
        var first = http.sendAsync(request(port, "stream", 2), handler);
        try {
            assertThat(host.entered.await(15, TimeUnit.SECONDS)).isTrue();
            assertThat(guard.getActiveCount()).isOne();
            checkResponse(http.send(request(port, "stream", 3), handler), 3, true, true);
            assertThat(host.executions.get()).isOne();
        } finally {
            host.release.countDown();
        }
        checkResponse(first.get(30, TimeUnit.SECONDS), 2, true, false);
        checkResponse(http.send(request(port, "stream", 4), handler), 4, true, false);
        assertThat(host.executions.get()).isEqualTo(2);
        assertThat(guard.getQueueSize()).isZero();
        System.out.println("SSE cap=1 queue=0 STREAM_OVERLOADED=1 completed=2 slot reclaimed");
    }

    private RequestStateCodec key(String label) {
        return HmacRequestStateCodec.builder().key(label.repeat(32).getBytes(StandardCharsets.UTF_8))
            .principalExtractor(ignored -> "bench").ttl(Duration.ofMinutes(5)).build();
    }

    private void measureCodec(McpRequestContext context) {
        var primary = key("a");
        var old = key("b");
        var oldest = key("c");
        var codec = new RotatingRequestStateCodec(primary, List.of(old, oldest));
        String state = "page=42";
        String[] tokens = {codec.seal(context, state), old.seal(context, state), oldest.seal(context, state)};
        for (int i = 0; i < 150; i++) {
            assertThat(primary.open(context, codec.seal(context, state))).isEqualTo(state);
            assertThat(codec.open(context, tokens[i % 3])).isEqualTo(state);
        }
        String[] sealed = new String[1500];
        long start = System.nanoTime();
        for (int i = 0; i < sealed.length; i++) {
            sealed[i] = codec.seal(context, state);
        }
        double seal = perSecond(sealed.length, start);
        String[] opened = new String[sealed.length];
        start = System.nanoTime();
        for (int i = 0; i < opened.length; i++) {
            opened[i] = codec.open(context, tokens[i % 3]);
        }
        double open = perSecond(opened.length, start);
        assertThat(opened).containsOnly(state);
        for (String token : sealed) {
            assertThat(primary.open(context, token)).isEqualTo(state);
        }
        System.out.printf(Locale.ROOT, "Codec n=1500 seal=%.2f ops/s open=%.2f ops/s (500 per key)%n", seal, open);
    }

    private double perSecond(int count, long start) {
        double rate = count * 1e9 / (System.nanoTime() - start);
        assertThat(rate).isFinite().isPositive();
        return rate;
    }
}
