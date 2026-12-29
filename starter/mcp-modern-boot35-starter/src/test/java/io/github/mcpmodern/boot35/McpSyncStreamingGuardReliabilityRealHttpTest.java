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
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import io.modelcontextprotocol.common.McpTransportContext;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real embedded Tomcat HTTP integration test verifying McpSyncStreamingGuard reliability (DOT-009):
 * 1. Bounded worker pool capacity (max-concurrency=1, max-queue-capacity=0) and explicit STREAM_OVERLOADED rejection.
 * 2. Cooperative timeout vs. uncooperative delayed exit distinction (no post-interrupt side effect on cooperative
 *    worker; bounded slot remains held until uncooperative worker exits, then cleanly reclaimed).
 * 3. Async guarded worker SecurityContext propagation (@PreAuthorize) and unconditional context cleanup.
 * 4. Clean executor termination on destroy().
 */
@SpringBootTest(
    classes = McpSyncStreamingGuardReliabilityRealHttpTest.ReliabilityHostApp.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "mcp.modern.server.state.hmac-secret=0123456789abcdef0123456789abcdef",
        "mcp.modern.server.streaming.default-timeout=150ms",
        "mcp.modern.server.streaming.max-concurrency=1",
        "mcp.modern.server.streaming.max-queue-capacity=0",
        "mcp.modern.server.streaming.shutdown-grace-period=2s"
    }
)
public class McpSyncStreamingGuardReliabilityRealHttpTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final Map<String, Object> META = Map.of(
        "io.modelcontextprotocol/protocolVersion", PROTOCOL_VERSION,
        "io.modelcontextprotocol/clientCapabilities", Map.of()
    );
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @LocalServerPort
    private int port;

    @Autowired
    private GuardTestProbes probes;

    @Autowired
    private McpSyncStreamingGuard streamingGuard;

    @Autowired
    private ProtectedStreamingService protectedService;

    @Service
    public static class ProtectedStreamingService {
        @PreAuthorize("hasRole('ORDER_WRITE')")
        public String readProtectedPrincipal() {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            return auth != null ? auth.getName() : "none";
        }
    }

    static final class GuardTestProbes {
        volatile CountDownLatch enteredLatch = new CountDownLatch(1);
        volatile CountDownLatch releaseLatch = new CountDownLatch(1);
        final AtomicInteger cooperativeSideEffects = new AtomicInteger(0);
        volatile CountDownLatch cooperativeInterruptedLatch = new CountDownLatch(1);
        final AtomicInteger uncooperativeLateExits = new AtomicInteger(0);
        volatile CountDownLatch uncooperativeExitLatch = new CountDownLatch(1);

        void resetLatches() {
            enteredLatch = new CountDownLatch(1);
            releaseLatch = new CountDownLatch(1);
        }
    }

    @Configuration
    @EnableAutoConfiguration
    @EnableMethodSecurity
    static class ReliabilityHostApp {

        @Bean
        GuardTestProbes guardTestProbes() {
            return new GuardTestProbes();
        }

        @Bean
        ProtectedStreamingService protectedStreamingService() {
            return new ProtectedStreamingService();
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
                User.withUsername("alice").password("{noop}secret").roles("USER", "ORDER_WRITE").build(),
                User.withUsername("bob").password("{noop}secret").roles("USER").build()
            );
        }

        @Bean
        McpSyncTool latchedGuardedTool(
                McpJsonMapper jsonMapper,
                McpSyncStreamingGuard guard,
                GuardTestProbes probes) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("latched_guarded", jsonMapper, "{\"type\":\"object\",\"properties\":{}}").build(),
                (ctx, req) -> guard.execute(ctx.transportContext(), Duration.ofSeconds(5), () -> {
                    probes.enteredLatch.countDown();
                    probes.releaseLatch.await(5, TimeUnit.SECONDS);
                    return McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("latched-done").build())
                        .isError(false)
                        .build();
                })
            );
        }

        @Bean
        McpSyncTool fastGuardedTool(McpJsonMapper jsonMapper, McpSyncStreamingGuard guard) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("fast_guarded", jsonMapper, "{\"type\":\"object\",\"properties\":{}}").build(),
                (ctx, req) -> guard.execute(ctx.transportContext(), () -> McpSchema.CallToolResult.builder()
                    .addContent(McpSchema.TextContent.builder("fast-ok").build())
                    .isError(false)
                    .build())
            );
        }

        @Bean
        McpSyncTool cooperativeTimeoutTool(
                McpJsonMapper jsonMapper,
                McpSyncStreamingGuard guard,
                GuardTestProbes probes) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("cooperative_timeout", jsonMapper, "{\"type\":\"object\",\"properties\":{}}").build(),
                (ctx, req) -> guard.execute(ctx.transportContext(), () -> {
                    try {
                        Thread.sleep(5_000L);
                        // Must never be reached once interrupted
                        probes.cooperativeSideEffects.incrementAndGet();
                        return McpSchema.CallToolResult.builder()
                            .addContent(McpSchema.TextContent.builder("unexpected").build())
                            .isError(false)
                            .build();
                    } catch (InterruptedException e) {
                        probes.cooperativeInterruptedLatch.countDown();
                        Thread.currentThread().interrupt();
                        return McpSchema.CallToolResult.builder()
                            .addContent(McpSchema.TextContent.builder("interrupted").build())
                            .isError(true)
                            .build();
                    }
                })
            );
        }

        @Bean
        McpSyncTool uncooperativeTimeoutTool(
                McpJsonMapper jsonMapper,
                McpSyncStreamingGuard guard,
                GuardTestProbes probes) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("uncooperative_timeout", jsonMapper, "{\"type\":\"object\",\"properties\":{}}").build(),
                (ctx, req) -> guard.execute(ctx.transportContext(), () -> {
                    long releaseAtNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(450L);
                    while (System.nanoTime() < releaseAtNs) {
                        try {
                            Thread.sleep(30L);
                        } catch (InterruptedException ignored) {
                            // Intentionally ignore interrupt to model an uncooperative blocking callback
                        }
                    }
                    probes.uncooperativeLateExits.incrementAndGet();
                    probes.uncooperativeExitLatch.countDown();
                    return McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("late-finish").build())
                        .isError(false)
                        .build();
                })
            );
        }

        @Bean
        McpSyncTool securedGuardedTool(
                McpJsonMapper jsonMapper,
                McpSyncStreamingGuard guard,
                ProtectedStreamingService protectedService) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("secured_guarded", jsonMapper, "{\"type\":\"object\",\"properties\":{}}").build(),
                (ctx, req) -> guard.execute(ctx.transportContext(), () -> {
                    String principal = protectedService.readProtectedPrincipal();
                    return McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("secured:" + principal).build())
                        .isError(false)
                        .build();
                })
            );
        }
    }

    private String basicAuth(String user, String pass) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
    }

    private String callToolRaw(String user, int id, String toolName) throws Exception {
        Map<String, Object> body = Map.of(
            "jsonrpc", "2.0",
            "id", id,
            "method", "tools/call",
            "params", Map.of("_meta", META, "name", toolName, "arguments", Map.of())
        );
        HttpResponse<String> res = HTTP.send(
            HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp"))
                .header("Authorization", basicAuth(user, "secret"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                .header("Mcp-Method", "tools/call")
                .header("Mcp-Name", toolName)
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                .build(),
            HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).as("body=%s", res.body()).isEqualTo(200);
        return res.body();
    }

    @Test
    void boundedPoolRejectsOverloadDeterministicallyAndReclaimsCapacity() throws Exception {
        probes.resetLatches();
        CompletableFuture<String> firstCall = CompletableFuture.supplyAsync(() -> {
            try {
                return callToolRaw("alice", 101, "latched_guarded");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        assertThat(probes.enteredLatch.await(3, TimeUnit.SECONDS)).isTrue();

        // Pool maxConcurrency=1, maxQueueCapacity=0 -> 2nd concurrent call must fail fast with STREAM_OVERLOADED
        String overloadedBody = callToolRaw("alice", 102, "fast_guarded");
        assertThat(overloadedBody).contains(McpSyncStreamingGuard.STREAM_OVERLOADED_ERROR);

        probes.releaseLatch.countDown();
        String firstBody = firstCall.get(5, TimeUnit.SECONDS);
        assertThat(firstBody).contains("latched-done");

        // Slot must be reclaimed after first call exits
        String afterBody = callToolRaw("alice", 103, "fast_guarded");
        assertThat(afterBody).contains("fast-ok");
    }

    @Test
    void distinguishesCooperativeCancelFromUncooperativeDelayedExitUnderBoundedCapacity() throws Exception {
        // 1. Cooperative worker: times out -> interrupted cleanly with zero post-interrupt side effects
        String coopBody = callToolRaw("alice", 201, "cooperative_timeout");
        assertThat(coopBody).contains(McpSyncStreamingGuard.STREAM_TIMEOUT_ERROR);
        assertThat(probes.cooperativeInterruptedLatch.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(probes.cooperativeSideEffects.get()).isZero();

        // 2. Uncooperative worker: returns STREAM_TIMEOUT at deadline BEFORE worker actually exits,
        //    still occupies bounded slot until it exits (triggering STREAM_OVERLOADED), then reclaims slot.
        long startNs = System.nanoTime();
        String uncoopBody = callToolRaw("alice", 202, "uncooperative_timeout");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
        assertThat(uncoopBody).contains(McpSyncStreamingGuard.STREAM_TIMEOUT_ERROR);
        assertThat(elapsedMs).isLessThan(1_000L);

        // Immediately while uncooperative worker is still running its 450ms tail, pool must reject overflow
        String duringTailBody = callToolRaw("alice", 203, "fast_guarded");
        assertThat(duringTailBody).contains(McpSyncStreamingGuard.STREAM_OVERLOADED_ERROR);

        // Wait for the uncooperative worker to actually exit and verify slot reclamation
        assertThat(probes.uncooperativeExitLatch.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(probes.uncooperativeLateExits.get()).isEqualTo(1);
        // Brief poll for thread pool slot return after latch countdown
        String recoveredBody = null;
        for (int i = 0; i < 10; i++) {
            recoveredBody = callToolRaw("alice", 204 + i, "fast_guarded");
            if (recoveredBody.contains("fast-ok")) {
                break;
            }
            Thread.sleep(25L);
        }
        assertThat(recoveredBody).contains("fast-ok");
    }

    @Test
    void asyncGuardedWorkerPropagatesSecurityContextAndClearsItAfterExecution() throws Exception {
        // 1. Authorized principal (alice with ORDER_WRITE) succeeds inside async guarded worker
        String aliceBody = callToolRaw("alice", 301, "secured_guarded");
        assertThat(aliceBody).contains("secured:alice");

        // 2. Unauthorized principal (bob without ORDER_WRITE) receives ACCESS_DENIED via McpToolErrorMapper
        String bobBody = callToolRaw("bob", 302, "secured_guarded");
        assertThat(bobBody).contains(DefaultMcpToolErrorMapper.PUBLIC_ACCESS_DENIED);

        // 3. Reusing the single pooled worker thread with NO caller SecurityContext must observe null Authentication
        SecurityContextHolder.clearContext();
        McpSchema.CallToolOutcome outcome = streamingGuard.runBounded(Duration.ofSeconds(2), () -> {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            String state = auth == null ? "clean:null" : "leaked:" + auth.getName();
            return McpSchema.CallToolResult.builder()
                .addContent(McpSchema.TextContent.builder(state).build())
                .isError(false)
                .build();
        });
        assertThat(outcome).isInstanceOf(McpSchema.CallToolResult.class);
        McpSchema.CallToolResult result = (McpSchema.CallToolResult) outcome;
        assertThat(((McpSchema.TextContent) result.content().get(0)).text()).isEqualTo("clean:null");
    }

    @Test
    void destroyShutsDownAndTerminatesBoundedExecutorCleanly() throws Exception {
        McpSyncStreamingGuard standalone = new McpSyncStreamingGuard(
            Duration.ofSeconds(2), 1, 0, Duration.ofSeconds(2), new DefaultMcpToolErrorMapper());
        CountDownLatch started = new CountDownLatch(1);
        CompletableFuture<McpSchema.CallToolOutcome> running = CompletableFuture.supplyAsync(() ->
            standalone.runBounded(Duration.ofSeconds(5), () -> {
                started.countDown();
                Thread.sleep(5_000L);
                return McpSchema.CallToolResult.builder()
                    .addContent(McpSchema.TextContent.builder("never").build())
                    .isError(false)
                    .build();
            }));
        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();

        standalone.destroy();
        assertThat(standalone.isShutdown()).isTrue();
        assertThat(standalone.isTerminated()).isTrue();
        running.get(2, TimeUnit.SECONDS);
    }

    @Test
    void mutableHostSecurityContextIsIsolatedFromTransportEntryToAsyncExecutionAndSubsequentRequests() throws Exception {
        Authentication synthAlice = new UsernamePasswordAuthenticationToken(
            "synth-alice", "N/A", java.util.List.of(new SimpleGrantedAuthority("ROLE_ORDER_WRITE")));
        Authentication synthBob = new UsernamePasswordAuthenticationToken(
            "synth-bob", "N/A", java.util.List.of(new SimpleGrantedAuthority("ROLE_USER")));

        SecurityContext hostMutableContext = SecurityContextHolder.createEmptyContext();
        hostMutableContext.setAuthentication(synthAlice);
        SecurityContextHolder.setContext(hostMutableContext);
        McpTransportContext capturedAtEntry;
        try {
            capturedAtEntry = McpModernSecurityContextSupport.extractTransportContext();
        } finally {
            // Simulate a host filter mutating its own SecurityContext container to another user & clearing ThreadLocal
            // BEFORE the async streaming body runs
            hostMutableContext.setAuthentication(synthBob);
            SecurityContextHolder.clearContext();
        }

        assertThat(capturedAtEntry.get(McpModernSecurityContextSupport.PRINCIPAL_KEY)).isEqualTo("synth-alice");
        Object extractedContainer = McpModernSecurityContextSupport.extractSecurityContextFromTransport(capturedAtEntry);
        assertThat(extractedContainer).isInstanceOf(SecurityContext.class);
        assertThat(extractedContainer).isNotSameAs(hostMutableContext);

        // Execute async guarded work using transportContext captured at entry -> must still observe synth-alice
        // (same Authentication reference & ROLE_ORDER_WRITE authority), unaffected by hostMutableContext mutation
        McpSyncResponse<McpSchema.CallToolOutcome> response = streamingGuard.execute(capturedAtEntry, () -> {
            Authentication workerAuth = SecurityContextHolder.getContext().getAuthentication();
            assertThat(workerAuth).isSameAs(synthAlice);
            String principal = protectedService.readProtectedPrincipal();
            return McpSchema.CallToolResult.builder()
                .addContent(McpSchema.TextContent.builder("isolated:" + principal).build())
                .isError(false)
                .build();
        });
        assertThat(response).isInstanceOf(McpSyncResponse.Streaming.class);
        McpSchema.CallToolOutcome outcome =
            ((McpSyncResponse.Streaming<McpSchema.CallToolOutcome>) response).body().run(null);
        assertThat(outcome).isInstanceOf(McpSchema.CallToolResult.class);
        assertThat(((McpSchema.TextContent) ((McpSchema.CallToolResult) outcome).content().get(0)).text())
            .isEqualTo("isolated:synth-alice");

        // Also verify mutating hostMutableContext to null after capture does not affect a second guarded execution.
        // With max-concurrency=1 and max-queue-capacity=0 (SynchronousQueue), Future.get() unblocks before the
        // worker thread finishes its finally block and returns to idle; retry briefly if the single slot is still
        // being reclaimed so this assertion is deterministic.
        hostMutableContext.setAuthentication(null);
        McpSchema.CallToolOutcome outcomeAfterNull = null;
        long deadlineNanos = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        while (System.nanoTime() < deadlineNanos) {
            McpSyncResponse<McpSchema.CallToolOutcome> responseAfterNull = streamingGuard.execute(capturedAtEntry, () -> {
                String principal = protectedService.readProtectedPrincipal();
                return McpSchema.CallToolResult.builder()
                    .addContent(McpSchema.TextContent.builder("after-null:" + principal).build())
                    .isError(false)
                    .build();
            });
            outcomeAfterNull = ((McpSyncResponse.Streaming<McpSchema.CallToolOutcome>) responseAfterNull).body().run(null);
            if (outcomeAfterNull instanceof McpSchema.CallToolResult result
                    && result.isError()
                    && !result.content().isEmpty()
                    && result.content().get(0) instanceof McpSchema.TextContent tc
                    && tc.text().contains("STREAM_OVERLOADED")) {
                Thread.sleep(5);
                continue;
            }
            break;
        }
        assertThat(outcomeAfterNull).isInstanceOf(McpSchema.CallToolResult.class);
        assertThat(((McpSchema.TextContent) ((McpSchema.CallToolResult) outcomeAfterNull).content().get(0)).text())
            .isEqualTo("after-null:synth-alice");

        // Subsequent real HTTP requests & unauthenticated worker reuse have zero cross-request contamination
        assertThat(callToolRaw("bob", 351, "secured_guarded"))
            .contains(DefaultMcpToolErrorMapper.PUBLIC_ACCESS_DENIED);
        assertThat(callToolRaw("alice", 352, "secured_guarded"))
            .contains("secured:alice");
        SecurityContextHolder.clearContext();
        McpSchema.CallToolOutcome cleanOutcome = streamingGuard.runBounded(Duration.ofSeconds(2), () -> {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            return McpSchema.CallToolResult.builder()
                .addContent(McpSchema.TextContent.builder(auth == null ? "clean:null" : "leaked:" + auth.getName()).build())
                .isError(false)
                .build();
        });
        assertThat(((McpSchema.TextContent) ((McpSchema.CallToolResult) cleanOutcome).content().get(0)).text())
            .isEqualTo("clean:null");
    }

    @Test
    void singleSampleCapturePreventsPrincipalAndWorkerAuthenticationDivergenceWhenHostContextMutatesMidCapture()
            throws Exception {
        Authentication synthAlice = new UsernamePasswordAuthenticationToken(
            "synth-alice", "N/A", java.util.List.of(new SimpleGrantedAuthority("ROLE_ORDER_WRITE")));
        Authentication synthBob = new UsernamePasswordAuthenticationToken(
            "synth-bob", "N/A", java.util.List.of(new SimpleGrantedAuthority("ROLE_USER")));

        AtomicInteger extractReadCount = new AtomicInteger();
        SecurityContext mutatingOnRead = new SecurityContext() {
            @Override
            public Authentication getAuthentication() {
                int call = extractReadCount.incrementAndGet();
                return call == 1 ? synthAlice : synthBob;
            }

            @Override
            public void setAuthentication(Authentication authentication) {
                // no-op synthetic host context
            }
        };

        SecurityContextHolder.setContext(mutatingOnRead);
        McpTransportContext capturedAtEntry;
        try {
            capturedAtEntry = McpModernSecurityContextSupport.extractTransportContext();
        } finally {
            SecurityContextHolder.clearContext();
        }

        // extractTransportContext must sample getAuthentication() exactly once so principal and container snapshot
        // cannot diverge even if the host SecurityContext mutates mid-capture
        assertThat(extractReadCount.get()).isEqualTo(1);
        assertThat(capturedAtEntry.get(McpModernSecurityContextSupport.PRINCIPAL_KEY)).isEqualTo("synth-alice");
        Object extractedContainer = McpModernSecurityContextSupport.extractSecurityContextFromTransport(capturedAtEntry);
        assertThat(extractedContainer).isInstanceOf(SecurityContext.class);
        assertThat(((SecurityContext) extractedContainer).getAuthentication()).isSameAs(synthAlice);

        McpSyncResponse<McpSchema.CallToolOutcome> response = streamingGuard.execute(capturedAtEntry, () -> {
            Authentication workerAuth = SecurityContextHolder.getContext().getAuthentication();
            assertThat(workerAuth).isSameAs(synthAlice);
            String principal = protectedService.readProtectedPrincipal();
            return McpSchema.CallToolResult.builder()
                .addContent(McpSchema.TextContent.builder("single-sample:" + principal).build())
                .isError(false)
                .build();
        });
        McpSchema.CallToolOutcome outcome =
            ((McpSyncResponse.Streaming<McpSchema.CallToolOutcome>) response).body().run(null);
        assertThat(((McpSchema.TextContent) ((McpSchema.CallToolResult) outcome).content().get(0)).text())
            .isEqualTo("single-sample:synth-alice");

        // Also verify captureCurrentSecurityContext() samples getAuthentication() once (never double-reading
        // between null-check and container copy when a host context clears to null on read 2)
        AtomicInteger captureReadCount = new AtomicInteger();
        SecurityContext mutatingToNullOnSecondRead = new SecurityContext() {
            @Override
            public Authentication getAuthentication() {
                int call = captureReadCount.incrementAndGet();
                return call == 1 ? synthAlice : null;
            }

            @Override
            public void setAuthentication(Authentication authentication) {
                // no-op synthetic host context
            }
        };
        SecurityContextHolder.setContext(mutatingToNullOnSecondRead);
        Object directSnapshot;
        try {
            directSnapshot = McpModernSecurityContextSupport.captureCurrentSecurityContext();
        } finally {
            SecurityContextHolder.clearContext();
        }
        assertThat(captureReadCount.get()).isEqualTo(1);
        assertThat(directSnapshot).isInstanceOf(SecurityContext.class);
        assertThat(((SecurityContext) directSnapshot).getAuthentication()).isSameAs(synthAlice);

        // Subsequent real HTTP requests remain clean
        assertThat(callToolRaw("bob", 353, "secured_guarded"))
            .contains(DefaultMcpToolErrorMapper.PUBLIC_ACCESS_DENIED);
        assertThat(callToolRaw("alice", 354, "secured_guarded"))
            .contains("secured:alice");
    }
}
