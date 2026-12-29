package com.example.orders;

import io.github.mcpmodern.boot35.McpModernServerProperties;
import java.net.InetAddress;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.stereotype.Component;

/**
 * Runtime safety guard for the synthetic migration demo:
 * refuses to start if the HTTP server is bound to a wildcard or non-loopback address
 * while demo in-memory accounts or an ephemeral request-state HMAC key are enabled.
 * Protocol-level {@code Host}/{@code Origin} checks are not a substitute for network
 * listener isolation and production credential management.
 */
@Component
public class OrderDemoStartupGuard implements InitializingBean {

    private final ServerProperties serverProperties;
    private final McpModernServerProperties mcpProperties;
    private final boolean allowInMemoryUsers;

    public OrderDemoStartupGuard(
            ServerProperties serverProperties,
            McpModernServerProperties mcpProperties,
            @Value("${demo.security.allow-in-memory-users:false}") boolean allowInMemoryUsers) {
        this.serverProperties = serverProperties;
        this.mcpProperties = mcpProperties;
        this.allowInMemoryUsers = allowInMemoryUsers;
    }

    @Override
    public void afterPropertiesSet() {
        validateBindAndCredentialBoundary(
            serverProperties.getAddress(),
            allowInMemoryUsers,
            mcpProperties.getState().isAllowEphemeralKey());
    }

    static void validateBindAndCredentialBoundary(
            InetAddress bindAddress,
            boolean allowInMemoryUsers,
            boolean allowEphemeralKey) {
        boolean loopbackOnly = bindAddress != null && bindAddress.isLoopbackAddress();
        if (!loopbackOnly && allowInMemoryUsers) {
            throw new IllegalStateException(
                "Refusing to start demo with in-memory demo accounts on a non-loopback address ("
                    + (bindAddress != null ? bindAddress.getHostAddress() : "0.0.0.0/wildcard")
                    + "). Bind server.address to 127.0.0.1/::1 for local demos, or disable "
                    + "demo.security.allow-in-memory-users and configure production authentication.");
        }
        if (!loopbackOnly && allowEphemeralKey) {
            throw new IllegalStateException(
                "Refusing to start demo with mcp.modern.server.state.allow-ephemeral-key=true on a "
                    + "non-loopback address ("
                    + (bindAddress != null ? bindAddress.getHostAddress() : "0.0.0.0/wildcard")
                    + "). Configure an explicit >=32-byte mcp.modern.server.state.hmac-secret and set "
                    + "allow-ephemeral-key=false for external or multi-node deployments.");
        }
    }
}
