package io.github.mcpmodern.boot35;

import io.modelcontextprotocol.modern.server.feature.McpSyncTool;

import java.util.List;

/**
 * Contributor of {@link McpSyncTool} instances registered into the unified
 * {@link io.modelcontextprotocol.modern.server.feature.McpSyncToolRepository}
 * with fail-fast duplicate-name validation.
 */
@FunctionalInterface
public interface McpModernToolSource {

    /**
     * Supply tools for registration. The server applies the same customizers as for native tool
     * beans and may invoke each registered handler concurrently across requests.
     */
    List<McpSyncTool> getTools();
}
