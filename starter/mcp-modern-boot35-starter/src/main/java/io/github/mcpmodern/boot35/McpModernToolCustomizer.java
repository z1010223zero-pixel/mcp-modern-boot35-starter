package io.github.mcpmodern.boot35;

import io.modelcontextprotocol.modern.server.feature.McpSyncTool;

/**
 * Optional SPI for customizing registered {@link McpSyncTool} instances (for example, wrapping tool
 * execution with Micrometer {@code Observation} or cross-cutting telemetry) without coupling core
 * auto-configuration to optional runtime libraries.
 */
@FunctionalInterface
public interface McpModernToolCustomizer {

    /**
     * Customize the given {@link McpSyncTool}. Implementations must preserve the tool's registered name.
     * Customizers run in Spring order at registration, so later wrappers surround earlier ones.
     * The returned handler can run concurrently. Keep invocation state local to each call.
     *
     * @param tool the original tool
     * @return the customized tool (never {@code null})
     */
    McpSyncTool customize(McpSyncTool tool);
}
