package io.github.mcpmodern.boot35;

/**
 * Extensible SPI for mapping exceptions thrown during MCP tool execution into
 * sanitized, wire-safe public error messages returned with {@code isError=true}.
 */
@FunctionalInterface
public interface McpToolErrorMapper {

    String mapError(Throwable ex);
}
