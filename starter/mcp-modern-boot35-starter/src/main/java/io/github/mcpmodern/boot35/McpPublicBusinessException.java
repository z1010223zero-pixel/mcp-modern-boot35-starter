package io.github.mcpmodern.boot35;

/**
 * Explicitly allowlisted business exception whose message is safe to return to MCP callers
 * as {@code BUSINESS_ERROR: <message>} through {@link DefaultMcpToolErrorMapper}.
 */
public class McpPublicBusinessException extends RuntimeException {

    public McpPublicBusinessException(String publicMessage) {
        super(publicMessage);
    }

    public McpPublicBusinessException(String publicMessage, Throwable cause) {
        super(publicMessage, cause);
    }
}
