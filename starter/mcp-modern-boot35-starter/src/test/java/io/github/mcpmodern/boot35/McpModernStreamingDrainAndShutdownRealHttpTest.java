package io.github.mcpmodern.boot35;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class McpModernStreamingDrainAndShutdownRealHttpTest {
    private final String key = UUID.randomUUID().toString();
    private final String canary = UUID.randomUUID().toString();
    private final HttpClient http = HttpClient.newHttpClient();
    private int port;

    @Configuration
    @EnableAutoConfiguration(exclude = {
        org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration.class,
        org.springframework.boot.actuate.autoconfigure.security.servlet.ManagementWebSecurityAutoConfiguration.class
    })
    static class Host {
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger started = new AtomicInteger();

        @Bean
        McpSyncTool stream(McpJsonMapper mapper, McpSyncStreamingGuard guard) {
            return tool("stream", Duration.ofSeconds(30), mapper, guard);
        }

        @Bean
        McpSyncTool shortStream(McpJsonMapper mapper, McpSyncStreamingGuard guard) {
            return tool("short_stream", Duration.ofMillis(150), mapper, guard);
        }

        private McpSyncTool tool(String name, Duration timeout, McpJsonMapper mapper, McpSyncStreamingGuard guard) {
            return McpSyncTool.of(McpSchema.Tool.builder(name, mapper, "{\"type\":\"object\"}").build(),
                (ctx, req) -> McpSyncResponse.streaming(notifier -> guard.runBounded(timeout, () -> {
                    started.incrementAndGet();
                    notifier.progress(0.5, 1.0, "entered");
                    if (!release.await(25, SECONDS)) {
                        throw new IllegalStateException("release timed out");
                    }
                    return McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("finished").build()).isError(false).build();
                })));
        }
    }

    // MCP uses HTTP 200 for tool errors. Exercise the same guard through a host mapping errors to HTTP.
    @RestController
    static class HttpProbe {
        private final McpSyncStreamingGuard guard;

        HttpProbe(McpSyncStreamingGuard guard) {
            this.guard = guard;
        }

        @GetMapping("/probe")
        ResponseEntity<String> probe() {
            var result = (McpSchema.CallToolResult) guard.runBounded(Duration.ofMillis(150), () -> {
                throw new AssertionError("probe must never execute");
            });
            String message = ((McpSchema.TextContent) result.content().get(0)).text();
            int status = switch (message) {
                case McpSyncStreamingGuard.STREAM_TIMEOUT_ERROR -> 408;
                case McpSyncStreamingGuard.STREAM_OVERLOADED_ERROR -> 429;
                case McpSyncStreamingGuard.STREAM_SHUTTING_DOWN_ERROR -> 503;
                default -> 500;
            };
            return ResponseEntity.status(status).body(message);
        }
    }

    private ServletWebServerApplicationContext start() {
        var app = (ServletWebServerApplicationContext) new SpringApplicationBuilder(Host.class, HttpProbe.class)
            .properties("server.port=0", "server.address=127.0.0.1", "server.shutdown=graceful",
                "spring.lifecycle.timeout-per-shutdown-phase=15s", "management.endpoint.health.show-details=always",
                "mcp.modern.server.state.hmac-secret=" + key, "mcp.modern.server.streaming.max-concurrency=2",
                "mcp.modern.server.streaming.max-queue-capacity=2").run();
        port = app.getWebServer().getPort();
        return app;
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(30)).header("Authorization", "Bearer " + canary);
    }

    private CompletableFuture<HttpResponse<String>> call(int id, String name) {
        String body = """
            {"jsonrpc":"2.0","id":%d,"method":"tools/call","params":{"name":"%s","arguments":{},
            "_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28",
            "io.modelcontextprotocol/clientCapabilities":{},"progressToken":"p%d","private":"%s"}}}
            """.formatted(id, name, id, canary);
        return http.sendAsync(request("/mcp").header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream").header("MCP-Protocol-Version", "2026-07-28")
            .header("Mcp-Method", "tools/call").header("Mcp-Name", name)
            .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private void check(HttpResponse<String> response, int status, String expected) {
        assertThat(response.statusCode()).isEqualTo(status);
        String wire = response.headers().map() + response.body();
        assertThat(wire.contains(key) || wire.contains(canary)).isFalse();
        assertThat(response.body()).contains(expected);
    }

    private void stream(CompletableFuture<HttpResponse<String>> call, String expected) throws Exception {
        var response = call.get(5, SECONDS);
        check(response, 200, expected);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).contains("text/event-stream");
        if (expected.equals("finished")) {
            assertThat(response.body()).contains("entered", "\"isError\":false");
        } else {
            assertThat(response.body()).contains("\"isError\":true");
        }
    }

    private void get(String path, int status, String expected) throws Exception {
        check(http.send(request(path).build(), HttpResponse.BodyHandlers.ofString()), status, expected);
    }

    private void counts(McpModernHealthIndicator indicator, Status status, int active, int queued) {
        await().atMost(5, SECONDS).untilAsserted(() -> {
            var health = indicator.health();
            assertThat(health.getStatus()).isEqualTo(status);
            assertThat(health.getDetails()).containsEntry("streamingGuard",
                Map.of("maxConcurrency", 2, "active", active, "queued", queued));
        });
    }

    @Test
    void contextCloseDrainsBothStreamsAndBothQueuedRequestsBeforeTransportStops() throws Exception {
        try (var app = start()) {
            var host = app.getBean(Host.class);
            var guard = app.getBean(McpSyncStreamingGuard.class);
            var health = app.getBean(McpModernHealthIndicator.class);
            var lifecycle = app.getBean("mcpModernTransportLifecycle", SmartLifecycle.class);
            CompletableFuture<Void> closing;
            var first = call(1, "stream");
            var second = call(2, "stream");
            CompletableFuture<HttpResponse<String>> third, fourth;
            try {
                await().atMost(5, SECONDS).until(() -> host.started.get() == 2);
                counts(health, Status.UP, 2, 0);
                third = call(3, "stream");
                fourth = call(4, "stream");
                counts(health, Status.UP, 2, 2);
                closing = CompletableFuture.runAsync(app::close);
                counts(health, Status.OUT_OF_SERVICE, 2, 2);
                assertThat(closing.isDone()).isFalse();
                assertThat(lifecycle.isRunning()).isTrue();
                assertThat(guard.isShutdown()).isFalse();
            } finally {
                host.release.countDown();
            }
            for (var call : java.util.List.of(first, second, third, fourth)) {
                stream(call, "finished");
            }
            closing.get(10, SECONDS);
            assertThat(host.started).hasValue(4);
            assertThat(lifecycle.isRunning()).isFalse();
            assertThat(guard.isTerminated()).isTrue();
            counts(health, Status.OUT_OF_SERVICE, 0, 0);
        }
    }

    @Test
    void timeoutOverloadAndForcedShutdownPreserveAccountingAndNeverEchoSecrets() throws Exception {
        try (var app = start()) {
            var host = app.getBean(Host.class);
            var guard = app.getBean(McpSyncStreamingGuard.class);
            var health = app.getBean(McpModernHealthIndicator.class);
            try {
                get("/actuator/health", 200, "UP");
                var first = call(1, "stream");
                var second = call(2, "stream");
                await().atMost(5, SECONDS).until(() -> host.started.get() == 2);
                var third = call(3, "stream");
                counts(health, Status.UP, 2, 1);
                stream(call(4, "short_stream"), McpSyncStreamingGuard.STREAM_TIMEOUT_ERROR);
                get("/probe", 408, McpSyncStreamingGuard.STREAM_TIMEOUT_ERROR);
                counts(health, Status.UP, 2, 1);
                var fourth = call(5, "stream");
                counts(health, Status.UP, 2, 2);
                stream(call(6, "stream"), McpSyncStreamingGuard.STREAM_OVERLOADED_ERROR);
                get("/probe", 429, McpSyncStreamingGuard.STREAM_OVERLOADED_ERROR);
                counts(health, Status.UP, 2, 2);
                guard.destroy();
                for (var call : java.util.List.of(first, second, third, fourth, call(7, "stream"))) {
                    stream(call, McpSyncStreamingGuard.STREAM_SHUTTING_DOWN_ERROR);
                }
                get("/probe", 503, McpSyncStreamingGuard.STREAM_SHUTTING_DOWN_ERROR);
                get("/actuator/health", 503, "OUT_OF_SERVICE");
                counts(health, Status.OUT_OF_SERVICE, 0, 0);
                assertThat(guard.isTerminated()).isTrue();
                assertThat(host.started).hasValue(2);
            } finally {
                host.release.countDown();
            }
        }
    }
}
