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

    public static <T> T runWithTransportSecurityContext(McpTransportContext transportContext, Callable<T> action)
            throws Exception {
        if (!SPRING_SECURITY_PRESENT || transportContext == null) {
            return action.call();
        }
        return SecurityDelegate.runWithContext(transportContext, action);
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

        private static <T> T runWithContext(McpTransportContext transportContext, Callable<T> action) throws Exception {
            SecurityContext previous = SecurityContextHolder.getContext();
            Object captured = transportContext.get(SECURITY_CONTEXT_KEY);
            try {
                if (captured instanceof SecurityContext sc) {
                    SecurityContextHolder.setContext(sc);
                } else {
                    SecurityContextHolder.clearContext();
                }
                return action.call();
            } finally {
                SecurityContextHolder.setContext(previous);
            }
        }
    }
}
