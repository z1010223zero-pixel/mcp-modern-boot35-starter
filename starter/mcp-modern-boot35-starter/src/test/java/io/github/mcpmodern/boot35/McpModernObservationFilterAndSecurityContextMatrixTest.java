package io.github.mcpmodern.boot35;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockAsyncContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.github.mcpmodern.boot35.McpModernSecurityContextSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class McpModernObservationFilterAndSecurityContextMatrixTest {
    private final ObservationRegistry registry = ObservationRegistry.create();
    private final McpModernObservationFilter filter = new McpModernObservationFilter(registry);
    private final MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final List<Observation.Context> stopped = new ArrayList<>();
    private final AtomicInteger cleaned = new AtomicInteger();

    McpModernObservationFilterAndSecurityContextMatrixTest() {
        registry.observationConfig().observationHandler(new ObservationHandler<Observation.Context>() {
            public boolean supportsContext(Observation.Context context) {
                return true;
            }

            public void onStop(Observation.Context context) {
                stopped.add(context);
            }
        });
    }

    @AfterEach
    void checkIsolation() {
        SecurityContextHolder.clearContext();
        assertNull(registry.getCurrentObservation());
        assertFalse(McpModernObservationFilter.registerUnfinishedStreamCleanup(cleaned::incrementAndGet));
    }

    @Test
    void reentrySharesScopeAndCleanupsButIndependentRequestsRestoreOuterScope() throws Exception {
        filter.doFilter(request, response, (req, res) -> {
            var outer = registry.getCurrentObservation();
            assertNotNull(outer);
            filter.doFilter(req, res, (r, s) -> {
                assertSame(outer, registry.getCurrentObservation());
                assertTrue(McpModernObservationFilter.registerUnfinishedStreamCleanup(cleaned::incrementAndGet));
            });
            assertTrue(stopped.isEmpty());
            filter.doFilter(new MockHttpServletRequest(), new MockHttpServletResponse(), (r, s) -> {
                assertNotSame(outer, registry.getCurrentObservation());
                McpModernObservationFilter.registerUnfinishedStreamCleanup(cleaned::incrementAndGet);
            });
            assertEquals(1, cleaned.get());
            assertSame(outer, registry.getCurrentObservation());
            assertTrue(McpModernObservationFilter.registerUnfinishedStreamCleanup(cleaned::incrementAndGet));
        });
        assertEquals(3, cleaned.get());
        assertEquals(2, stopped.size());
    }

    @Test
    void registrationAndFilterLeaveRedispatchToTheOriginalRequest() throws Exception {
        var registration = new McpModernObservationAutoConfiguration()
            .mcpModernObservationFilterRegistration(new McpModernServerProperties(), registry);
        assertTrue(registration.isAsyncSupported());
        assertEquals(java.util.Set.of(DispatcherType.REQUEST), registration.determineDispatcherTypes());
        for (var type : List.of(DispatcherType.ASYNC, DispatcherType.ERROR)) {
            request.setDispatcherType(type);
            registration.getFilter().doFilter(request, response, (r, s) -> {
                assertNull(registry.getCurrentObservation());
                cleaned.incrementAndGet();
            });
        }
        assertEquals(2, cleaned.get());
        assertTrue(stopped.isEmpty());
    }

    @Test
    void committedFailurePreservesOriginalThrowableOnlyForCaller() {
        var root = new IOException("private diagnostic");
        var failure = new ServletException("private wrapper", root);
        response.setStatus(202);
        response.setCommitted(true);
        assertSame(failure, assertThrows(ServletException.class, () ->
            filter.doFilter(request, response, (r, s) -> {
                McpModernObservationFilter.registerUnfinishedStreamCleanup(() -> { throw new RuntimeException(); });
                McpModernObservationFilter.registerUnfinishedStreamCleanup(cleaned::incrementAndGet);
                throw failure;
            })));
        assertSame(root, failure.getCause());
        assertFailure("202", "SERVER_ERROR", "request_processing_exception");
    }

    private void assertFailure(String status, String outcome, String category) {
        assertEquals(1, cleaned.get());
        assertEquals(1, stopped.size());
        var context = stopped.get(0);
        assertEquals(status, context.getLowCardinalityKeyValue("http.status").getValue());
        assertEquals(outcome, context.getLowCardinalityKeyValue("outcome").getValue());
        var marker = assertInstanceOf(McpModernObservationException.class, context.getError());
        assertEquals(category, marker.getMessage());
        assertNull(marker.getCause());
        assertEquals(0, marker.getStackTrace().length);
        assertEquals(0, marker.getSuppressed().length);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void restartedAsyncKeepsFirstFailureAndStopsOnce(boolean timeoutFirst) throws Exception {
        request.setAsyncSupported(true);
        filter.doFilter(request, response, (r, s) -> {
            McpModernObservationFilter.registerUnfinishedStreamCleanup(cleaned::incrementAndGet);
            r.startAsync(r, s);
        });
        assertNull(registry.getCurrentObservation());
        assertTrue(stopped.isEmpty());
        var first = (MockAsyncContext) request.getAsyncContext();
        var next = new MockAsyncContext(request, response);
        first.getListeners().get(0).onStartAsync(new AsyncEvent(next));
        var listener = next.getListeners().get(0);
        var event = new AsyncEvent(next, new IOException("private diagnostic"));
        if (timeoutFirst) {
            listener.onTimeout(event);
        }
        listener.onError(event);
        listener.onTimeout(event);
        assertTrue(stopped.isEmpty());
        var completed = new MockAsyncContext(request, response) {
            @Override
            public void addListener(AsyncListener ignored) {
                throw new IllegalStateException();
            }
        };
        listener.onStartAsync(new AsyncEvent(completed));
        assertEquals(1, stopped.size());
        listener.onComplete(event);
        assertFailure("500", timeoutFirst ? "TIMEOUT" : "SERVER_ERROR",
            timeoutFirst ? "async_timeout" : "async_error");
    }

    @Test
    void uniqueInputsProduceOnlyFiveBoundedTags() throws Exception {
        var expected = Map.of("http.method", "other", "mcp.method", "unknown",
            "mcp.protocol.version", "other", "http.status", "200", "outcome", "SUCCESS");
        for (int i = 0; i < 256; i++) {
            var req = new MockHttpServletRequest("CUSTOM" + i, "/mcp/" + i);
            req.addHeader("Mcp-Method", "tools/call/" + i);
            req.addHeader("MCP-Protocol-Version", "preview-" + i);
            req.addHeader("Authorization", "synthetic-" + i);
            req.addHeader("X-Unknown-" + i, "value-" + i);
            filter.doFilter(req, response, (r, s) -> {});
            var context = stopped.get(i);
            assertEquals(McpModernObservationFilter.OBSERVATION_NAME, context.getName());
            assertFalse(context.getHighCardinalityKeyValues().iterator().hasNext());
            assertEquals(expected, context.getLowCardinalityKeyValues().stream()
                .collect(java.util.stream.Collectors.toMap(k -> k.getKey(), k -> k.getValue())));
        }
    }

    @Test
    void concurrentWorkersIsolatePrincipalsAndClearCredentialsEvenOnFailure() throws Exception {
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var tasks = List.of("alice", "bob").stream().map(name -> {
                var auth = UsernamePasswordAuthenticationToken.authenticated(name, new Object(), List.of());
                SecurityContextHolder.getContext().setAuthentication(auth);
                var transport = extractTransportContext();
                var snapshot = extractSecurityContextFromTransport(transport);
                SecurityContextHolder.clearContext();
                return pool.submit(() -> {
                    try {
                        runWithCapturedSecurityContextAndClear(snapshot, () -> {
                            barrier.await(5, TimeUnit.SECONDS);
                            var worker = SecurityContextHolder.getContext();
                            assertEquals(name, transport.get(PRINCIPAL_KEY));
                            assertSame(auth, worker.getAuthentication());
                            runWithTransportSecurityContext(null, () -> {
                                assertNull(SecurityContextHolder.getContext().getAuthentication());
                                return null;
                            });
                            assertSame(worker, SecurityContextHolder.getContext());
                            if ("bob".equals(name)) {
                                throw new IOException();
                            }
                            return null;
                        });
                        assertEquals("alice", name);
                    } catch (IOException expected) {
                        assertEquals("bob", name);
                    } finally {
                        assertNull(SecurityContextHolder.getContext().getAuthentication());
                        assertNotNull(auth.getCredentials());
                    }
                    return name;
                });
            }).toList();
            for (var task : tasks) {
                task.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
