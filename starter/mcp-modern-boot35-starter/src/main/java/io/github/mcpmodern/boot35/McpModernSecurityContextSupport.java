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
        return transportContext.get(SECURITY_CONTEXT_KEY);
    }

    public static <T> T runWithTransportSecurityContext(McpTransportContext transportContext, Callable<T> action)
            throws Exception {
        if (!SPRING_SECURITY_PRESENT || transportContext == null) {
            return action.call();
        }
        return SecurityDelegate.runWithContext(transportContext.get(SECURITY_CONTEXT_KEY), action, false);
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
            if (sc != null) {
                values.put(SECURITY_CONTEXT_KEY, sc);
            }
            return McpTransportContext.create(values);
        }

        private static Object captureCurrent() {
            SecurityContext sc = SecurityContextHolder.getContext();
            if (sc == null || sc.getAuthentication() == null) {
                return null;
            }
            SecurityContext copy = SecurityContextHolder.createEmptyContext();
            copy.setAuthentication(sc.getAuthentication());
            return copy;
        }

        private static <T> T runWithContext(Object captured, Callable<T> action, boolean clearInFinally)
                throws Exception {
            SecurityContext previous = SecurityContextHolder.getContext();
            try {
                if (captured instanceof SecurityContext sc) {
                    SecurityContextHolder.setContext(sc);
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
