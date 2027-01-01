package io.github.mcpmodern.boot35;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.transport.HttpServletMcpTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;

import static io.github.mcpmodern.boot35.McpSyncStreamingGuard.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

class McpSyncStreamingGuardConcurrencyEdgeTest {
    private static final Duration DEADLINE = Duration.ofSeconds(30);
    private static final McpSchema.CallToolResult OK = McpSchema.CallToolResult.builder()
        .addContent(McpSchema.TextContent.builder("done").build()).isError(false).build();
    private final ExecutorService callers = Executors.newCachedThreadPool();
    private McpSyncStreamingGuard guard;

    @AfterEach
    void close() throws InterruptedException {
        if (guard != null) {
            guard.destroy();
        }
        callers.shutdownNow();
        assertThat(callers.awaitTermination(5, SECONDS)).isTrue();
    }

    private static McpSyncStreamingGuard create(Duration timeout, int workers, int queue, Duration grace) {
        return new McpSyncStreamingGuard(timeout, workers, queue, grace, new DefaultMcpToolErrorMapper());
    }

    private static String error(McpSchema.CallToolOutcome outcome) {
        var result = (McpSchema.CallToolResult) outcome;
        assertThat(result.isError()).isTrue();
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    private Future<McpSchema.CallToolOutcome> block(CountDownLatch release) throws Exception {
        var entered = new CountDownLatch(1);
        var call = callers.submit(() -> guard.runBounded(DEADLINE, () -> {
            entered.countDown();
            release.await();
            return OK;
        }));
        assertThat(entered.await(5, SECONDS)).isTrue();
        return call;
    }

    private void awaitCounts(int active, int queued) {
        await().atMost(5, SECONDS).until(() ->
            guard.getActiveCount() == active && guard.getQueueSize() == queued);
    }

    @Test
    void interruptEvictsQueuedWorkBeforeEitherWorkerExits() throws Exception {
        guard = create(DEADLINE, 2, 1, Duration.ofSeconds(5));
        var release = new CountDownLatch(1);
        var first = block(release);
        var second = block(release);
        var executions = new AtomicInteger();
        Callable<McpSchema.CallToolOutcome> neverRun = () -> {
            executions.incrementAndGet();
            return OK;
        };
        var interrupted = new FutureTask<>(() -> {
            var outcome = guard.runBounded(DEADLINE, neverRun);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            return outcome;
        });
        Thread caller = new Thread(interrupted);
        caller.start();
        awaitCounts(2, 1);
        assertThat(error(guard.runBounded(DEADLINE, neverRun))).isEqualTo(STREAM_OVERLOADED_ERROR);
        caller.interrupt();
        assertThat(error(interrupted.get(5, SECONDS))).isEqualTo(STREAM_INTERRUPTED_ERROR);
        assertThat(guard.getQueueSize()).isZero();
        var replacement = callers.submit(() -> guard.runBounded(DEADLINE, () -> OK));
        awaitCounts(2, 1);
        release.countDown();
        for (var call : List.of(first, second, replacement)) {
            assertThat(call.get(5, SECONDS)).isSameAs(OK);
        }
        awaitCounts(0, 0);
        assertThat(executions).hasValue(0);
    }

    @Test
    void cancellingActiveCallerInterruptsWorkerAndRestoresExactlyOneSlotOnExit() throws Exception {
        guard = create(DEADLINE, 1, 1, Duration.ofSeconds(5));
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var exit = new CountDownLatch(1);
        var active = callers.submit(() -> guard.runBounded(DEADLINE, () -> {
            entered.countDown();
            try {
                exit.await();
            } catch (InterruptedException expected) {
                interrupted.countDown();
                exit.await();
            }
            return OK;
        }));
        assertThat(entered.await(5, SECONDS)).isTrue();
        assertThat(active.cancel(true)).isTrue();
        assertThat(interrupted.await(5, SECONDS)).isTrue();
        var release = new CountDownLatch(1);
        var next = callers.submit(() -> guard.runBounded(DEADLINE, () -> {
            release.await();
            return OK;
        }));
        awaitCounts(1, 1);
        assertThat(error(guard.runBounded(DEADLINE, () -> OK))).isEqualTo(STREAM_OVERLOADED_ERROR);
        exit.countDown();
        awaitCounts(1, 0);
        var last = callers.submit(() -> guard.runBounded(DEADLINE, () -> OK));
        awaitCounts(1, 1);
        assertThat(error(guard.runBounded(DEADLINE, () -> OK))).isEqualTo(STREAM_OVERLOADED_ERROR);
        release.countDown();
        assertThat(next.get(5, SECONDS)).isSameAs(OK);
        assertThat(last.get(5, SECONDS)).isSameAs(OK);
        awaitCounts(0, 0);
    }

    @Test
    void shutdownRacingBurstDrainsWaitersAndRejectsLateArrivals() throws Exception {
        guard = create(DEADLINE, 1, 4, Duration.ofSeconds(5));
        var active = block(new CountDownLatch(1));
        var ran = new AtomicInteger();
        Callable<McpSchema.CallToolOutcome> work = () -> {
            ran.incrementAndGet();
            return OK;
        };
        var queued = new ArrayList<Future<McpSchema.CallToolOutcome>>();
        for (int i = 0; i < 4; i++) {
            queued.add(callers.submit(() -> guard.runBounded(DEADLINE, work)));
        }
        awaitCounts(1, 4);
        var ready = new CountDownLatch(16);
        var start = new CountDownLatch(1);
        var burst = new ArrayList<Future<McpSchema.CallToolOutcome>>();
        for (int i = 0; i < 16; i++) {
            burst.add(callers.submit(() -> {
                ready.countDown();
                start.await();
                return guard.runBounded(DEADLINE, work);
            }));
        }
        assertThat(ready.await(5, SECONDS)).isTrue();
        start.countDown();
        guard.destroy();
        active.get(5, SECONDS);
        for (var call : queued) {
            assertThat(error(call.get(5, SECONDS))).isEqualTo(STREAM_SHUTTING_DOWN_ERROR);
        }
        for (var call : burst) {
            assertThat(error(call.get(5, SECONDS))).isIn(STREAM_OVERLOADED_ERROR, STREAM_SHUTTING_DOWN_ERROR);
        }
        assertThat(error(guard.runBounded(DEADLINE, work))).isEqualTo(STREAM_SHUTTING_DOWN_ERROR);
        assertThat(ran).hasValue(0);
        assertThat(guard.isTerminated()).isTrue();
        awaitCounts(0, 0);
    }

    @Test
    void rejectsInvalidBoundsButAllowsDirectHandoffAndZeroGrace() throws Exception {
        assertThatNullPointerException().isThrownBy(() -> create(null, 1, 0, DEADLINE));
        for (int n : List.of(-1, 0)) {
            assertThatIllegalArgumentException().isThrownBy(() -> create(Duration.ofSeconds(n), 1, 0, DEADLINE))
                .withMessageContaining("defaultTimeout");
            assertThatIllegalArgumentException().isThrownBy(() -> create(DEADLINE, n, 0, DEADLINE))
                .withMessageContaining("max-concurrency");
        }
        assertThatIllegalArgumentException().isThrownBy(() -> create(DEADLINE, 1, -1, DEADLINE))
            .withMessageContaining("max-queue-capacity");
        assertThatIllegalArgumentException().isThrownBy(() -> create(DEADLINE, 1, 0, Duration.ofSeconds(-1)))
            .withMessageContaining("shutdown-grace-period");
        guard = create(DEADLINE, 1, 0, Duration.ZERO);
        var release = new CountDownLatch(1);
        var active = block(release);
        assertThat(error(guard.runBounded(DEADLINE, () -> OK))).isEqualTo(STREAM_OVERLOADED_ERROR);
        release.countDown();
        assertThat(active.get(5, SECONDS)).isSameAs(OK);
    }

    @Test
    void largePositiveDeadlineDoesNotOverflowAfterSubmission() {
        guard = create(DEADLINE, 1, 1, Duration.ofSeconds(5));
        assertThat(guard.runBounded(Duration.ofSeconds(Long.MAX_VALUE), () -> OK)).isSameAs(OK);
        assertThat(guard.runBounded(Duration.ZERO, () -> OK)).isSameAs(OK);
        assertThat(guard.runBounded(Duration.ofSeconds(-1), () -> OK)).isSameAs(OK);
    }

    private static WebApplicationContextRunner server() {
        return new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(McpModernServerAutoConfiguration.class,
                McpModernSpringAiBridgeAutoConfiguration.class))
            .withPropertyValues("mcp.modern.server.state.allow-ephemeral-key=true");
    }

    @Test
    void endpointKeepsRootAndPathCaseButRejectsBlankMappings() {
        var properties = new McpModernServerProperties();
        properties.setEndpoint(" /Api//Tools/// ");
        assertThat(properties.getEndpoint()).isEqualTo("/Api/Tools");
        properties.setEndpoint("/");
        assertThat(properties.getEndpoint()).isEqualTo("/");
        assertThatIllegalArgumentException().isThrownBy(() -> properties.setEndpoint("  "))
            .withMessageContaining("endpoint");
    }

    @Test
    void servletMappingAndTransportUseSameNormalizedPathAndAllowlist() {
        server().withPropertyValues("mcp.modern.server.endpoint=Api/mcp/",
            "mcp.modern.server.allowed-origins[0]=HTTPS://Console.Example/",
            "mcp.modern.server.allowed-hosts[0]=LocalHost:*/",
            "mcp.modern.server.allowed-hosts[1]=[::1]:*")
            .run(ctx -> {
                var registration = ctx.getBean("mcpModernServletRegistration", ServletRegistrationBean.class);
                assertThat(registration.getUrlMappings()).containsExactly("/Api/mcp");
                var transport = ctx.getBean(HttpServletMcpTransport.class);
                // Missing Content-Type reaches the media check only after Host and Origin pass.
                assertThat(post(transport, "LOCALHOST:8080", "https://console.example")).isEqualTo(415);
                assertThat(post(transport, "[::1]:8080", "https://CONSOLE.example")).isEqualTo(415);
                assertThat(post(transport, "[::2]:8080", "https://console.example")).isEqualTo(421);
                assertThat(post(transport, "localhost", "https://console.example.evil")).isEqualTo(403);
            });
    }

    private static int post(HttpServletMcpTransport transport, String host, String origin) throws Exception {
        var request = new MockHttpServletRequest("POST", "/Api/mcp");
        request.addHeader("Host", host);
        request.addHeader("Origin", origin);
        var response = new MockHttpServletResponse();
        transport.service(request, response);
        return response.getStatus();
    }

    @ParameterizedTest
    @ValueSource(strings = {"allowed-origins[0]=*", "allowed-origins[0]=https://*.example",
        "allowed-hosts[0]=*", "allowed-hosts[0]=*:*"})
    void refusesWildcardAuthorities(String setting) {
        server().withPropertyValues("mcp.modern.server." + setting).run(ctx ->
            assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class)
                .rootCause().hasMessageContaining(setting.substring(0, setting.indexOf('['))));
    }

    static class Explicit {
        @Bean
        McpSyncTool explicit(McpJsonMapper mapper) {
            return collision(mapper);
        }
    }

    static class Source {
        @Bean
        McpModernToolSource source(McpJsonMapper mapper) {
            return () -> List.of(collision(mapper));
        }
    }

    private static McpSyncTool collision(McpJsonMapper mapper) {
        return McpSyncTool.of(McpSchema.Tool.builder("collision", mapper, "{\"type\":\"object\"}").build(),
            (ctx, req) -> McpSyncResponse.result(OK));
    }

    static class Bridge {
        @Tool(name = "collision", description = "Duplicate")
        public String duplicate() {
            return "done";
        }

        @Bean
        MethodToolCallbackProvider callbacks() {
            return MethodToolCallbackProvider.builder().toolObjects(this).build();
        }
    }

    @Test
    void duplicateDiagnosticNamesToolForEveryPairOfContributors() {
        for (var pair : List.of(List.of(Explicit.class, Source.class), List.of(Explicit.class, Bridge.class),
                List.of(Source.class, Bridge.class))) {
            server().withPropertyValues("mcp.modern.server.spring-ai.bridge-enabled=true")
                .withUserConfiguration(pair.get(0), pair.get(1))
                .run(ctx -> assertThat(ctx.getStartupFailure()).as("contributors %s", pair)
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage("Duplicate MCP tool name detected: 'collision'"));
        }
    }
}
