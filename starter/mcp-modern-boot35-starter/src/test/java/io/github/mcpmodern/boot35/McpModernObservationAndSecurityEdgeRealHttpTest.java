package io.github.mcpmodern.boot35;

import io.github.mcpmodern.boot35.McpModernObservationRealHttpTest.AsyncFaultHarnessApp;
import io.github.mcpmodern.boot35.McpModernObservationRealHttpTest.RecordingObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class McpModernObservationAndSecurityEdgeRealHttpTest {
    private static final String VERSION = "2026-07-28";
    private static final String ACCEPT = "application/json, text/event-stream";
    private static final String JSON = "application/json";
    private static final String REQUEST = McpModernObservationFilter.OBSERVATION_NAME;
    private static final String TOOL = McpModernToolObservationCustomizer.OBSERVATION_NAME;
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private ServletWebServerApplicationContext app;
    private RecordingObservationHandler recorder;
    private Host host;
    private int port;

    @Configuration(proxyBeanMethods = false)
    @Import(AsyncFaultHarnessApp.class)
    static class Host {
        final ConcurrentLinkedQueue<String> leaks = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<Thread> workers = new ConcurrentLinkedQueue<>();
        final CyclicBarrier overlap = new CyclicBarrier(2);
        final CountDownLatch reset = new CountDownLatch(1);
        final CountDownLatch writeFailed = new CountDownLatch(1);

        @Bean
        FilterRegistrationBean<Filter> boundary(ObservationRegistry registry) {
            FilterRegistrationBean<Filter> filter = new FilterRegistrationBean<>((request, response, chain) -> {
                checkScope(registry);
                String user = ((HttpServletRequest) request).getHeader("X-Test-User");
                if (user != null) {
                    SecurityContextHolder.getContext().setAuthentication(user.equals("pending")
                        ? UsernamePasswordAuthenticationToken.unauthenticated(user, null)
                        : UsernamePasswordAuthenticationToken.authenticated(user, null, List.of()));
                }
                try {
                    chain.doFilter(request, response);
                } finally {
                    SecurityContextHolder.clearContext();
                    checkScope(registry);
                }
            });
            filter.setOrder(-100);
            filter.setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ASYNC);
            filter.setAsyncSupported(true);
            return filter;
        }

        private void checkScope(ObservationRegistry registry) {
            if (registry.getCurrentObservation() != null) {
                leaks.add(Thread.currentThread().getName());
            }
        }

        @Bean
        ServletRegistrationBean<HttpServlet> edgeServlet(ObservationRegistry registry, McpJsonMapper mapper) {
            var servlet = new HttpServlet() {
                @Override
                protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
                    if (request.getRequestURI().equals("/outside")) {
                        response.setStatus(204);
                    } else if (request.getRequestURI().endsWith("/disconnect")) {
                        if (request.getDispatcherType() == DispatcherType.REQUEST) {
                            var output = response.getOutputStream();
                            var tool = new McpModernToolObservationCustomizer(registry).customize(McpSyncTool.of(
                                McpSchema.Tool.builder("disconnect", mapper, "{\"type\":\"object\"}")
                                    .description("Reset").build(),
                                (ctx, req) -> McpSyncResponse.streaming(notifier -> {
                                    try {
                                        output.write(new byte[65536]);
                                        output.flush();
                                    } catch (IOException e) {
                                        writeFailed.countDown();
                                        throw new IllegalStateException("private-arg", e);
                                    }
                                    throw new IllegalStateException("unexpected write success");
                                })));
                            request.setAttribute("stream", tool.handler().call(null, null));
                            request.startAsync().dispatch();
                            return;
                        }
                        response.setContentType("text/event-stream");
                        var out = response.getOutputStream();
                        out.write("data: ready\n\n".getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        try {
                            if (!reset.await(5, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("client did not reset");
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException(e);
                        }
                        var stream = (McpSyncResponse.Streaming<?>) request.getAttribute("stream");
                        stream.body().run(null);
                    } else if (request.getDispatcherType() == DispatcherType.REQUEST) {
                        request.startAsync().dispatch();
                    } else {
                        response.setContentType("text/event-stream");
                        response.getWriter().write("data: ready\n\n");
                        response.flushBuffer();
                        request.startAsync().setTimeout(200);
                    }
                }
            };
            var registration = new ServletRegistrationBean<HttpServlet>(servlet, "/outside", "/mcp-fault/restart",
                "/mcp-fault/disconnect");
            registration.setAsyncSupported(true);
            return registration;
        }

        @Bean
        McpSyncTool identity(McpJsonMapper mapper, McpSyncStreamingGuard guard) {
            return McpSyncTool.of(McpSchema.Tool.builder("edge", mapper, """
                {"type":"object","properties":{"value":{"type":"string"}}}
                """).description("Worker identity").build(), (ctx, req) -> McpSyncResponse.streaming(notifier -> {
                try {
                    return McpModernSecurityContextSupport.runWithTransportSecurityContext(ctx.transportContext(),
                        () -> guard.runBounded(Duration.ofSeconds(12), () -> {
                            workers.add(Thread.currentThread());
                            overlap.await(8, TimeUnit.SECONDS);
                            var auth = SecurityContextHolder.getContext().getAuthentication();
                            String identity = ctx.transportContext().get("principal") + "/" +
                                (auth == null ? "none" : auth.getName() + "/" + auth.isAuthenticated());
                            notifier.progress(1.0, 1.0, identity);
                            return McpSchema.CallToolResult.builder()
                                .addContent(McpSchema.TextContent.builder(identity).build()).isError(false).build();
                        }));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }));
        }
    }

    @BeforeAll
    void start() {
        app = (ServletWebServerApplicationContext) new SpringApplicationBuilder(Host.class).run(
            "--server.port=0", "--server.address=127.0.0.1", "--server.tomcat.threads.max=4",
            "--server.tomcat.threads.min-spare=1", "--mcp.modern.server.streaming.max-concurrency=2",
            "--mcp.modern.server.state.hmac-secret=synthetic-edge-secret-0123456789abcdef");
        port = app.getWebServer().getPort();
        recorder = app.getBean(RecordingObservationHandler.class);
        host = app.getBean(Host.class);
    }

    @BeforeEach
    void resetRecorder() {
        recorder.reset();
    }

    @AfterAll
    void stop() {
        app.close();
    }

    private HttpRequest.Builder post(String path, String accept, String type, String body) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(15)).header("Accept", accept).header("Content-Type", type)
            .header("X-Private", "private-header").header("MCP-Protocol-Version", VERSION)
            .header("Mcp-Method", "tools/call").header("Mcp-Name", "edge")
            .POST(HttpRequest.BodyPublishers.ofString(body));
    }

    private void closed(int count) {
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(recorder.stoppedCount.get()).isEqualTo(count);
            assertThat(recorder.activeCount.get()).isZero();
        });
        assertThat(recorder.startedCount.get()).isEqualTo(count);
        assertThat(host.leaks).isEmpty();
        assertThat(recorder.completed).hasSize(count).allSatisfy(o -> {
            if (REQUEST.equals(o.name())) {
                assertThat(o.lowCardinalityTags()).containsOnlyKeys("http.method", "mcp.method",
                    "mcp.protocol.version", "http.status", "outcome");
            } else {
                assertThat(o.name()).isEqualTo(TOOL);
                assertThat(o.lowCardinalityTags()).containsOnlyKeys("mcp.tool.name", "mcp.tool.mode", "mcp.tool.outcome");
            }
            assertThat(o.lowCardinalityTags().toString()).doesNotContain("private-header", "private-arg",
                "alice@example.org", "bob@example.org", "pending", "private-media", "private-token");
            assertThat(o.highCardinalityTags()).isEmpty();
        });
    }

    @Test
    void timeoutAfterRestartAndAsyncErrorCloseCommittedSse() throws Exception {
        for (String path : List.of("committed-error", "restart")) {
            var response = HTTP.send(post("/mcp-fault/" + path, ACCEPT, JSON, "").build(),
                HttpResponse.BodyHandlers.ofInputStream());
            assertThat(response.statusCode()).isEqualTo(200);
            try (var stream = response.body()) {
                assertThat(stream.readNBytes(5)).isEqualTo("data:".getBytes(StandardCharsets.UTF_8));
                closed(1);
            }
            boolean timeout = path.equals("restart");
            var observed = recorder.completed.get(0);
            assertThat(observed.name()).isEqualTo(REQUEST);
            assertThat(observed.lowCardinalityTags()).containsEntry("http.status", "200")
                .containsEntry("outcome", timeout ? "TIMEOUT" : "SERVER_ERROR");
            assertThat(observed.error()).hasMessage(timeout ? "async_timeout" : "async_error").hasNoCause();
            recorder.reset();
        }
    }

    @Test
    void resetDuringStreamingStopsBothObservations() throws Exception {
        try (var socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            socket.setSoLinger(true, 0);
            socket.getOutputStream().write(("POST /mcp-fault/disconnect HTTP/1.1\r\nHost: localhost\r\n"
                + "X-Private: private-header\r\nContent-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            var reader = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream()));
            assertThat(reader.lines().anyMatch("data: ready"::equals)).isTrue();
            assertThat(recorder.activeCount.get()).isEqualTo(2);
        } finally {
            host.reset.countDown();
        }
        assertThat(host.writeFailed.await(5, TimeUnit.SECONDS)).isTrue();
        closed(2);
        assertThat(recorder.completed).extracting(o -> o.name()).containsExactly(TOOL, REQUEST);
        assertThat(recorder.completed.get(0).error()).hasMessage("streaming_tool_exception").hasNoCause();
    }

    private HttpRequest call(String user) {
        var builder = post("/mcp", ACCEPT, JSON, """
            {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"edge","arguments":{"value":"private-arg"},
            "_meta":{"io.modelcontextprotocol/protocolVersion":"%s",
            "io.modelcontextprotocol/clientCapabilities":{},"progressToken":"private-token"}}}
            """.formatted(VERSION));
        if (user != null) {
            builder.header("X-Test-User", user);
        }
        return builder.build();
    }

    @Test
    void authenticatedThenMissingAndUnauthenticatedOnSameTwoWorkers() throws Exception {
        var pool = (ThreadPoolExecutor) ReflectionTestUtils.getField(app.getBean(McpSyncStreamingGuard.class),
            "executor");
        Set<Thread> authenticatedWorkers = Set.of();
        for (int round = 0; round < 2; round++) {
            var first = HTTP.sendAsync(call(round == 0 ? "alice@example.org" : null), HttpResponse.BodyHandlers.ofString());
            var second = HTTP.sendAsync(call(round == 0 ? "bob@example.org" : "pending"), HttpResponse.BodyHandlers.ofString());
            assertIdentity(first.get(18, TimeUnit.SECONDS),
                round == 0 ? "alice@example.org/alice@example.org/true" : "anonymous/none");
            assertIdentity(second.get(18, TimeUnit.SECONDS),
                round == 0 ? "bob@example.org/bob@example.org/true" : "anonymous/pending/false");
            if (round == 0) {
                authenticatedWorkers = Set.copyOf(host.workers);
            } else {
                assertThat(host.workers).containsExactlyInAnyOrderElementsOf(authenticatedWorkers);
            }
            closed(4);
            assertThat(recorder.completed).extracting(o -> o.name()).containsExactlyInAnyOrder(REQUEST, REQUEST, TOOL, TOOL);
            // Direct submissions bypass the guard's snapshot installation.
            Callable<Thread> probe = () -> {
                host.overlap.await(5, TimeUnit.SECONDS);
                assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
                return Thread.currentThread();
            };
            var a = pool.submit(probe);
            var b = pool.submit(probe);
            assertThat(host.workers).containsExactlyInAnyOrder(a.get(8, TimeUnit.SECONDS), b.get(8, TimeUnit.SECONDS));
            host.workers.clear();
            recorder.reset();
        }
    }

    private void assertIdentity(HttpResponse<String> response, String identity) {
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("content-type").orElseThrow()).startsWith("text/event-stream");
        assertThat(response.body()).contains("\"message\":\"" + identity + "\"", "\"text\":\"" + identity + "\"");
    }

    @Test
    void outsideMalformedAndOversizedRequests() throws Exception {
        var outside = HTTP.send(post("/outside", ACCEPT, JSON, "").build(), HttpResponse.BodyHandlers.ofString());
        assertThat(outside.statusCode()).isEqualTo(204);
        assertThat(recorder.startedCount.get()).isZero();
        String bad = "private-media";
        String huge = bad + "x".repeat(10000);
        for (var request : List.of(post("/mcp", bad, JSON, "{}"), post("/mcp", ACCEPT, bad, "{}"),
                post("/mcp", ACCEPT, JSON, "{\"private-arg\":"))) {
            var response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as(response.body()).isBetween(400, 499);
            closed(1);
            assertThat(recorder.completed.get(0).lowCardinalityTags()).containsEntry("outcome", "CLIENT_ERROR");
            recorder.reset();
        }
        for (var request : List.of(post("/mcp", huge, JSON, "{}"), post("/mcp", ACCEPT, huge, "{}"))) {
            var response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(recorder.startedCount.get()).isZero();
        }
    }

    @Test
    void nestedWrappersExposeOnlyPublicBusinessTextAndPrioritizeDenial() {
        var mapper = new DefaultMcpToolErrorMapper();
        var internal = new IllegalStateException("private-internal");
        var business = new McpPublicBusinessException("order closed", internal);
        assertThat(mapper.mapError(wrap(business))).isEqualTo("BUSINESS_ERROR: order closed");
        assertThat(mapper.mapError(wrap(internal))).isEqualTo("TOOL_ERROR: internal execution failure");
        assertThat(mapper.mapError(wrap(new McpPublicBusinessException(" ", internal))))
            .isEqualTo("BUSINESS_ERROR: business rule rejected");
        assertThat(mapper.mapError(wrap(new McpPublicBusinessException("order closed",
            wrap(new AccessDeniedException("private-denial")))))).isEqualTo("ACCESS_DENIED");
    }

    private Throwable wrap(Throwable cause) {
        return new CompletionException("private-outer", new InvocationTargetException(
            new CompletionException(cause), "private-inner"));
    }
}
