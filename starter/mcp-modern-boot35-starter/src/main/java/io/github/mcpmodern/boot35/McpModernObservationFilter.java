package io.github.mcpmodern.boot35;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Optional Servlet {@link Filter} that wraps MCP endpoint HTTP requests in a Micrometer
 * {@link Observation} ({@value #OBSERVATION_NAME}).
 *
 * <p>Guarantees:</p>
 * <ul>
 *   <li>Strictly bounded low-cardinality tags (allowlisted HTTP method, MCP method, and protocol version;
 *       untrusted header values collapse to {@code unknown}/{@code other} to prevent metric cardinality bombs).</li>
 *   <li>Zero PII, secrets, principals, raw exception messages, or request/response payload values are recorded
 *       anywhere in the {@link Observation.Context}.</li>
 *   <li>Servlet async-safe (SSE streaming): closes the {@link Observation.Scope} on the Tomcat container
 *       thread immediately in {@code finally}, keeps the {@link Observation} open until async completion,
 *       records the actual HTTP status sent to the client separately from async termination outcome
 *       ({@code SUCCESS}/{@code CLIENT_ERROR}/{@code SERVER_ERROR}/{@code TIMEOUT}), and runs registered
 *       unfinished-stream cleanups so unstarted streaming tool observations never leak.</li>
 * </ul>
 */
public class McpModernObservationFilter implements Filter {

    public static final String OBSERVATION_NAME = "mcp.modern.server.request";
    private static final String FILTERING = McpModernObservationFilter.class.getName() + ".filtering";

    private static final ThreadLocal<ConcurrentLinkedQueue<Runnable>> ACTIVE_CLEANUPS = new ThreadLocal<>();

    private static final Set<String> ALLOWED_HTTP_METHODS = Set.of(
        "POST", "GET", "DELETE", "OPTIONS", "HEAD"
    );

    private static final Set<String> ALLOWED_MCP_METHODS = Set.of(
        "server/discover",
        "tools/list",
        "tools/call",
        "resources/list",
        "resources/read",
        "prompts/list",
        "prompts/get",
        "ping"
    );

    private static final Set<String> ALLOWED_PROTOCOL_VERSIONS = Set.of(
        "2026-07-28"
    );

    private final ObservationRegistry observationRegistry;

    public McpModernObservationFilter(ObservationRegistry observationRegistry) {
        this.observationRegistry = observationRegistry;
    }

    /**
     * Registers a cleanup callback tied to the current HTTP request's observation lifecycle so that
     * any streaming child observation whose body never executes is stopped cleanly when the request ends.
     */
    static boolean registerUnfinishedStreamCleanup(Runnable cleanup) {
        ConcurrentLinkedQueue<Runnable> cleanups = ACTIVE_CLEANUPS.get();
        if (cleanups != null && cleanup != null) {
            cleanups.add(cleanup);
            return true;
        }
        return false;
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!(request instanceof HttpServletRequest httpReq) || !(response instanceof HttpServletResponse httpRes)
                || request.getDispatcherType() == DispatcherType.ASYNC
                || request.getDispatcherType() == DispatcherType.ERROR
                || request.getAttribute(FILTERING) != null) {
            chain.doFilter(request, response);
            return;
        }

        request.setAttribute(FILTERING, Boolean.TRUE);
        try {
            observe(httpReq, httpRes, chain);
        } finally {
            request.removeAttribute(FILTERING);
        }
    }

    private void observe(HttpServletRequest httpReq, HttpServletResponse httpRes, FilterChain chain)
            throws IOException, ServletException {
        Observation observation = Observation.createNotStarted(OBSERVATION_NAME, observationRegistry)
            .lowCardinalityKeyValue("http.method", sanitizeHttpMethod(httpReq.getMethod()))
            .lowCardinalityKeyValue("mcp.method", sanitizeMcpMethod(httpReq.getHeader("Mcp-Method")))
            .lowCardinalityKeyValue("mcp.protocol.version",
                sanitizeProtocolVersion(httpReq.getHeader("MCP-Protocol-Version")))
            .start();

        ConcurrentLinkedQueue<Runnable> cleanups = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Runnable> previousCleanups = ACTIVE_CLEANUPS.get();
        ACTIVE_CLEANUPS.set(cleanups);

        Throwable thrown = null;
        boolean asyncAttached = false;
        try (Observation.Scope ignored = observation.openScope()) {
            chain.doFilter(httpReq, httpRes);
            if (httpReq.isAsyncStarted()) {
                try {
                    attachAsyncListener(httpReq, httpRes, observation, cleanups);
                    asyncAttached = true;
                } catch (IllegalStateException asyncCompleted) {
                    // Async completed before listener registration; finishSync closes the observation cleanly.
                }
            }
        } catch (Throwable ex) {
            thrown = ex;
            throw ex;
        } finally {
            if (previousCleanups != null) {
                ACTIVE_CLEANUPS.set(previousCleanups);
            } else {
                ACTIVE_CLEANUPS.remove();
            }
            if (!asyncAttached) {
                finishSync(observation, httpRes, thrown, cleanups);
            }
        }
    }

    private static void attachAsyncListener(
            HttpServletRequest httpReq,
            HttpServletResponse httpRes,
            Observation observation,
            ConcurrentLinkedQueue<Runnable> cleanups) {
        AtomicBoolean stopped = new AtomicBoolean(false);
        AtomicReference<String> errorCategory = new AtomicReference<>(null);
        AtomicInteger committedStatus = new AtomicInteger(0);
        captureCommittedStatus(httpRes, committedStatus);

        httpReq.getAsyncContext().addListener(new AsyncListener() {
            @Override
            public void onComplete(AsyncEvent event) {
                if (stopped.compareAndSet(false, true)) {
                    runCleanups(cleanups);
                    String category = errorCategory.get();
                    if (category != null) {
                        observation.error(McpModernObservationException.of(category));
                    }
                    int status = resolveFinalAsyncStatus(httpRes, category, committedStatus);
                    String outcome = category == null ? classifyOutcome(status, null)
                        : McpModernObservationException.CATEGORY_ASYNC_TIMEOUT.equals(category)
                            ? "TIMEOUT" : "SERVER_ERROR";
                    observation.lowCardinalityKeyValue("http.status", String.valueOf(status));
                    observation.lowCardinalityKeyValue("outcome", outcome);
                    observation.stop();
                }
            }

            @Override
            public void onTimeout(AsyncEvent event) {
                captureCommittedStatus(httpRes, committedStatus);
                errorCategory.compareAndSet(null, McpModernObservationException.CATEGORY_ASYNC_TIMEOUT);
            }

            @Override
            public void onError(AsyncEvent event) {
                captureCommittedStatus(httpRes, committedStatus);
                errorCategory.compareAndSet(null, McpModernObservationException.CATEGORY_ASYNC_ERROR);
            }

            @Override
            public void onStartAsync(AsyncEvent event) {
                // Servlet listeners are scoped to one async cycle, even on the same request.
                try {
                    event.getAsyncContext().addListener(this);
                } catch (IllegalStateException alreadyCompleted) {
                    onComplete(event);
                }
            }
        });
    }

    private static void captureCommittedStatus(HttpServletResponse httpRes, AtomicInteger committedStatus) {
        if (httpRes.isCommitted()) {
            int status = httpRes.getStatus();
            committedStatus.compareAndSet(0, status > 0 ? status : 200);
        }
    }

    private static void finishSync(
            Observation observation,
            HttpServletResponse httpRes,
            Throwable thrown,
            ConcurrentLinkedQueue<Runnable> cleanups) {
        runCleanups(cleanups);
        if (thrown != null) {
            observation.error(McpModernObservationException.of(
                McpModernObservationException.CATEGORY_REQUEST_PROCESSING));
        }
        int status = resolveSyncStatus(httpRes, thrown);
        observation.lowCardinalityKeyValue("http.status", String.valueOf(status));
        observation.lowCardinalityKeyValue("outcome", classifyOutcome(status, thrown));
        observation.stop();
    }

    private static void runCleanups(ConcurrentLinkedQueue<Runnable> cleanups) {
        Runnable task;
        while ((task = cleanups.poll()) != null) {
            try {
                task.run();
            } catch (Throwable ignored) {
                // Cleanup must never prevent the parent observation from stopping
            }
        }
    }

    private static int resolveSyncStatus(HttpServletResponse httpRes, Throwable thrown) {
        int status = httpRes.getStatus();
        if (httpRes.isCommitted()) {
            return status > 0 ? status : 200;
        }
        if (thrown != null && status < 400) {
            return 500;
        }
        return status > 0 ? status : 200;
    }

    private static int resolveFinalAsyncStatus(
            HttpServletResponse httpRes,
            String errorCategory,
            AtomicInteger committedStatus) {
        int captured = committedStatus.get();
        if (captured > 0) {
            return captured;
        }
        int status = httpRes.getStatus();
        if (httpRes.isCommitted()) {
            return status > 0 ? status : 200;
        }
        if (errorCategory != null && status < 400) {
            return 500;
        }
        return status > 0 ? status : 200;
    }

    private static String classifyOutcome(int status, Throwable thrown) {
        if (thrown != null || status >= 500) {
            return "SERVER_ERROR";
        }
        if (status >= 400) {
            return "CLIENT_ERROR";
        }
        return "SUCCESS";
    }

    static String sanitizeHttpMethod(String method) {
        if (method == null || method.isBlank()) {
            return "unknown";
        }
        String upper = method.trim().toUpperCase(Locale.ROOT);
        return ALLOWED_HTTP_METHODS.contains(upper) ? upper : "other";
    }

    static String sanitizeMcpMethod(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            return "none";
        }
        String trimmed = headerValue.trim();
        return ALLOWED_MCP_METHODS.contains(trimmed) ? trimmed : "unknown";
    }

    static String sanitizeProtocolVersion(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            return "none";
        }
        String trimmed = headerValue.trim();
        return ALLOWED_PROTOCOL_VERSIONS.contains(trimmed) ? trimmed : "other";
    }
}
