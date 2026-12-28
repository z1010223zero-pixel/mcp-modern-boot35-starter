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

    List<McpSyncTool> getTools();
}
