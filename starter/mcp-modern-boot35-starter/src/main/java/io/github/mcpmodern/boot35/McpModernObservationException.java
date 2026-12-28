package io.github.mcpmodern.boot35;

/**
 * Sanitized, stackless marker exception passed to Micrometer {@code Observation.error(Throwable)}
 * so telemetry handlers receive a safe bounded failure category without ever exposing raw exception
 * messages, cause chains, stack traces, tool arguments, principals, or secrets.
 */
public final class McpModernObservationException extends RuntimeException {

    public static final String CATEGORY_TOOL_EXECUTION = "tool_execution_exception";
    public static final String CATEGORY_STREAMING_TOOL = "streaming_tool_exception";
    public static final String CATEGORY_REQUEST_PROCESSING = "request_processing_exception";
    public static final String CATEGORY_ASYNC_TIMEOUT = "async_timeout";
    public static final String CATEGORY_ASYNC_ERROR = "async_error";

    private McpModernObservationException(String category) {
        super(category, null, false, false);
    }

    public static McpModernObservationException of(String category) {
        return new McpModernObservationException(category);
    }
}
