package io.github.mcpmodern.boot35;

import io.modelcontextprotocol.common.McpTransportContext;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * Optional Spring Security integration helper. Loaded only when Spring Security is on the classpath.
 *
 * <p><strong>Snapshot &amp; Isolation Contract:</strong></p>
 * <ul>
 *   <li>At transport entry ({@link #extractTransportContext()}), {@link SecurityContext#getAuthentication()}
 *       is sampled <em>once</em> and that exact {@link Authentication} reference is used both to derive
 *       {@link #PRINCIPAL_KEY} and to populate a fresh, independent {@link SecurityContext} container via
 *       {@link SecurityContextHolder#createEmptyContext()}. Likewise, {@link #captureCurrentSecurityContext()}
 *       and {@link #extractSecurityContextFromTransport(McpTransportContext)} sample
 *       {@link SecurityContext#getAuthentication()} once into an independent container so entry principal
 *       and async worker authentication cannot diverge even if a host context mutates during capture.</li>
 *   <li>Subsequent mutations to the host request thread's {@link SecurityContext} container
 *       (e.g., {@code setAuthentication(null)} or swapping principals during filter cleanup) cannot alter
 *       the snapshot bound to an in-flight async worker.</li>
 *   <li>This is a container-level snapshot preserving the captured {@link Authentication} reference and
 *       granted authorities as of capture time—it is <em>not</em> a deep copy of arbitrary custom
 *       {@link Authentication} object internals, nor does it perform live external token/account revocation
 *       re-checks during execution.</li>
 * </ul>
 */
public final class McpModernSecurityContextSupport {

    public static final String PRINCIPAL_KEY = "principal";
    public static final String SECURITY_CONTEXT_KEY = "spring.security.context";

    private static final boolean SPRING_SECURITY_PRESENT = isClassPresent(
        "org.springframework.security.core.context.SecurityContextHolder");

    private McpModernSecurityContextSupport() {
    }

    public static boolean isSpringSecurityPresent() {
        return SPRING_SECURITY_PRESENT;
    }

    public static McpTransportContext extractTransportContext() {
        if (!SPRING_SECURITY_PRESENT) {
            return McpTransportContext.create(Map.of(PRINCIPAL_KEY, "anonymous"));
        }
        return SecurityDelegate.extract();
    }

    public static Object captureCurrentSecurityContext() {
        if (!SPRING_SECURITY_PRESENT) {
            return null;
        }
        return SecurityDelegate.captureCurrent();
    }

    public static Object extractSecurityContextFromTransport(McpTransportContext transportContext) {
        if (!SPRING_SECURITY_PRESENT || transportContext == null) {
            return null;
        }
        return SecurityDelegate.snapshotFromTransport(transportContext.get(SECURITY_CONTEXT_KEY));
    }

    public static <T> T runWithTransportSecurityContext(McpTransportContext transportContext, Callable<T> action)
            throws Exception {
        if (!SPRING_SECURITY_PRESENT) {
            return action.call();
        }
        Object captured = transportContext == null ? null : transportContext.get(SECURITY_CONTEXT_KEY);
        return SecurityDelegate.runWithContext(captured, action, false);
    }

    /**
     * Executes {@code action} on an async worker thread with {@code capturedSecurityContext} installed
     * and unconditionally clears {@link SecurityContextHolder} in {@code finally} so pooled worker threads
     * never retain a caller's security context across tasks.
     */
    public static <T> T runWithCapturedSecurityContextAndClear(Object capturedSecurityContext, Callable<T> action)
            throws Exception {
        if (!SPRING_SECURITY_PRESENT) {
            return action.call();
        }
        return SecurityDelegate.runWithContext(capturedSecurityContext, action, true);
    }

    private static boolean isClassPresent(String className) {
        try {
            Class.forName(className, false, McpModernSecurityContextSupport.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError ignored) {
            return false;
        }
    }

    private static final class SecurityDelegate {
        private static McpTransportContext extract() {
            SecurityContext sc = SecurityContextHolder.getContext();
            Authentication auth = sc != null ? sc.getAuthentication() : null;
            String principal = (auth != null && auth.isAuthenticated()) ? auth.getName() : "anonymous";
            Map<String, Object> values = new LinkedHashMap<>();
            values.put(PRINCIPAL_KEY, principal);
            SecurityContext snapshot = snapshotAuthentication(auth);
            if (snapshot != null) {
                values.put(SECURITY_CONTEXT_KEY, snapshot);
            }
            return McpTransportContext.create(values);
        }

        private static Object captureCurrent() {
            return snapshotContext(SecurityContextHolder.getContext());
        }

        private static SecurityContext snapshotFromTransport(Object raw) {
            if (raw instanceof SecurityContext sc) {
                return snapshotContext(sc);
            }
            return null;
        }

        private static SecurityContext snapshotContext(SecurityContext sc) {
            if (sc == null) {
                return null;
            }
            return snapshotAuthentication(sc.getAuthentication());
        }

        private static SecurityContext snapshotAuthentication(Authentication auth) {
            if (auth == null) {
                return null;
            }
            SecurityContext copy = SecurityContextHolder.createEmptyContext();
            copy.setAuthentication(auth);
            return copy;
        }

        private static <T> T runWithContext(Object captured, Callable<T> action, boolean clearInFinally)
                throws Exception {
            SecurityContext previous = clearInFinally ? null : SecurityContextHolder.getContext();
            try {
                // Snapshot reads can throw too, so keep them inside the worker cleanup boundary.
                SecurityContext snapshot = snapshotFromTransport(captured);
                if (snapshot != null) {
                    SecurityContextHolder.setContext(snapshot);
                } else {
                    SecurityContextHolder.clearContext();
                }
                return action.call();
            } finally {
                if (clearInFinally) {
                    SecurityContextHolder.clearContext();
                } else {
                    SecurityContextHolder.setContext(previous);
                }
            }
        }
    }
}
