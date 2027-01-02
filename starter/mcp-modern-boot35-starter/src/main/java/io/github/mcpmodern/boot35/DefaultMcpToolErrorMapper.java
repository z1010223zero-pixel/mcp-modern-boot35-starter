package io.github.mcpmodern.boot35;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * Default cycle-safe cause-chain error mapper for MCP tool execution:
 * <ol>
 *   <li>Any Spring Security {@code AccessDeniedException} in the cause chain -> {@value #PUBLIC_ACCESS_DENIED}</li>
 *   <li>Any explicitly allowlisted business exception (default: {@link McpPublicBusinessException}) -> {@code BUSINESS_ERROR: <message>}</li>
 *   <li>All other exceptions -> sanitized {@value #PUBLIC_INTERNAL_TOOL_ERROR} with zero internal detail leakage</li>
 * </ol>
 */
public class DefaultMcpToolErrorMapper implements McpToolErrorMapper {

    public static final String PUBLIC_ACCESS_DENIED = "ACCESS_DENIED";
    public static final String PUBLIC_INTERNAL_TOOL_ERROR = "TOOL_ERROR: internal execution failure";
    public static final String PUBLIC_BUSINESS_ERROR_PREFIX = "BUSINESS_ERROR: ";

    private static final Class<?> ACCESS_DENIED_EXCEPTION_CLASS = resolveOptionalClass(
        "org.springframework.security.access.AccessDeniedException");

    private final Set<Class<? extends Throwable>> allowlistedBusinessExceptions;

    public DefaultMcpToolErrorMapper() {
        this(Set.of(McpPublicBusinessException.class));
    }

    public DefaultMcpToolErrorMapper(Set<Class<? extends Throwable>> allowlistedBusinessExceptions) {
        this.allowlistedBusinessExceptions = allowlistedBusinessExceptions != null
            ? Set.copyOf(allowlistedBusinessExceptions)
            : Set.of();
    }

    @Override
    public String mapError(Throwable ex) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable businessMatch = null;
        Throwable current = ex;
        while (current != null && visited.add(current)) {
            if (ACCESS_DENIED_EXCEPTION_CLASS != null && ACCESS_DENIED_EXCEPTION_CLASS.isInstance(current)) {
                return PUBLIC_ACCESS_DENIED;
            }
            if (businessMatch == null && isAllowlistedBusinessException(current)) {
                businessMatch = current;
            }
            current = current.getCause();
        }
        if (businessMatch != null) {
            String msg = businessMatch.getMessage();
            if (msg == null || msg.isBlank() || msg.chars().anyMatch(Character::isISOControl)) {
                return PUBLIC_BUSINESS_ERROR_PREFIX + "business rule rejected";
            }
            return PUBLIC_BUSINESS_ERROR_PREFIX + msg;
        }
        return PUBLIC_INTERNAL_TOOL_ERROR;
    }

    private boolean isAllowlistedBusinessException(Throwable candidate) {
        for (Class<? extends Throwable> allowed : allowlistedBusinessExceptions) {
            if (allowed.isInstance(candidate)) {
                return true;
            }
        }
        return false;
    }

    private static Class<?> resolveOptionalClass(String className) {
        try {
            return Class.forName(className, false, DefaultMcpToolErrorMapper.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError ignored) {
            return null;
        }
    }
}
