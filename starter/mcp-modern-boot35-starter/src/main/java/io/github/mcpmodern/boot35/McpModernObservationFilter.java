package io.github.mcpmodern.boot35;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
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
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Optional Servlet {@link Filter} that wraps MCP endpoint HTTP requests in a Micrometer
 * {@link Observation} ({@value #OBSERVATION_NAME}).
 *
 * <p>Guarantees:</p>
 * <ul>
 *   <li>Strictly bounded low-cardinality tags (allowlisted HTTP method, MCP method, and protocol version;
 *       untrusted header values collapse to {@code unknown}/{@code other} to prevent metric cardinality bombs).</li>
 *   <li>Zero PII, secrets, principals, or request/response payload values are recorded as tags.</li>
 *   <li>Servlet async-safe (SSE streaming): closes the {@link Observation.Scope} on the Tomcat container
 *       thread immediately in {@code finally}, while keeping the {@link Observation} open until
 *       {@link AsyncListener} fires {@code onComplete}/{@code onTimeout}/{@code onError} (stopping exactly once).</li>
 * </ul>
 */
public class McpModernObservationFilter implements Filter {

    public static final String OBSERVATION_NAME = "mcp.modern.server.request";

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

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!(request instanceof HttpServletRequest httpReq) || !(response instanceof HttpServletResponse httpRes)) {
            chain.doFilter(request, response);
            return;
        }

        Observation observation = Observation.createNotStarted(OBSERVATION_NAME, observationRegistry)
            .lowCardinalityKeyValue("http.method", sanitizeHttpMethod(httpReq.getMethod()))
            .lowCardinalityKeyValue("mcp.method", sanitizeMcpMethod(httpReq.getHeader("Mcp-Method")))
            .lowCardinalityKeyValue("mcp.protocol.version",
                sanitizeProtocolVersion(httpReq.getHeader("MCP-Protocol-Version")))
            .start();

        Throwable thrown = null;
        boolean asyncAttached = false;
        try (Observation.Scope ignored = observation.openScope()) {
            chain.doFilter(request, response);
            if (httpReq.isAsyncStarted()) {
                attachAsyncListener(httpReq, httpRes, observation);
                asyncAttached = true;
            }
        } catch (Throwable ex) {
            thrown = ex;
            throw ex;
        } finally {
            if (!asyncAttached) {
                finishSync(observation, httpRes, thrown);
            }
        }
    }

    private static void attachAsyncListener(
            HttpServletRequest httpReq,
            HttpServletResponse httpRes,
            Observation observation) {
        AtomicBoolean stopped = new AtomicBoolean(false);
        httpReq.getAsyncContext().addListener(new AsyncListener() {
            @Override
            public void onComplete(AsyncEvent event) {
                if (stopped.compareAndSet(false, true)) {
                    int status = resolveStatus(httpRes, null);
                    observation.lowCardinalityKeyValue("http.status", String.valueOf(status));
                    observation.lowCardinalityKeyValue("outcome", classifyOutcome(status, null));
                    observation.stop();
                }
            }

            @Override
            public void onTimeout(AsyncEvent event) {
                if (stopped.compareAndSet(false, true)) {
                    if (event.getThrowable() != null) {
                        observation.error(event.getThrowable());
                    }
                    observation.lowCardinalityKeyValue("http.status", "503");
                    observation.lowCardinalityKeyValue("outcome", "TIMEOUT");
                    observation.stop();
                }
            }

            @Override
            public void onError(AsyncEvent event) {
                if (stopped.compareAndSet(false, true)) {
                    Throwable t = event.getThrowable();
                    if (t != null) {
                        observation.error(t);
                    }
                    int status = resolveStatus(httpRes, t);
                    observation.lowCardinalityKeyValue("http.status", String.valueOf(status));
                    observation.lowCardinalityKeyValue("outcome", "SERVER_ERROR");
                    observation.stop();
                }
            }

            @Override
            public void onStartAsync(AsyncEvent event) {
                // Re-attach not needed; single MCP SSE async lifecycle
            }
        });
    }

    private static void finishSync(Observation observation, HttpServletResponse httpRes, Throwable thrown) {
        if (thrown != null) {
            observation.error(thrown);
        }
        int status = resolveStatus(httpRes, thrown);
        observation.lowCardinalityKeyValue("http.status", String.valueOf(status));
        observation.lowCardinalityKeyValue("outcome", classifyOutcome(status, thrown));
        observation.stop();
    }

    private static int resolveStatus(HttpServletResponse httpRes, Throwable thrown) {
        int status = httpRes.getStatus();
        if (thrown != null && status < 400) {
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
