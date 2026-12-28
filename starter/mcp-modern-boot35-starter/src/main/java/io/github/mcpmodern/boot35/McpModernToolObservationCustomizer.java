package io.github.mcpmodern.boot35;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link McpModernToolCustomizer} that instruments every registered {@link McpSyncTool} invocation
 * with a Micrometer {@link Observation} ({@value #OBSERVATION_NAME}).
 *
 * <p>Records strictly bounded low-cardinality tags ({@code mcp.tool.name}, {@code mcp.tool.mode},
 * {@code mcp.tool.outcome}) and sanitized error categories without ever capturing tool arguments,
 * principals, {@code requestState}, raw exception messages, or response payloads. For
 * {@link McpSyncResponse.Streaming} tools, keeps the observation open across the asynchronous
 * streaming callback, stops it exactly once on completion or error, and registers an unfinished-stream
 * cleanup hook with {@link McpModernObservationFilter} so early cancellation before the streaming body
 * executes never leaks an active observation.</p>
 */
public class McpModernToolObservationCustomizer implements McpModernToolCustomizer {

    public static final String OBSERVATION_NAME = "mcp.modern.server.tool";

    private final ObservationRegistry observationRegistry;

    public McpModernToolObservationCustomizer(ObservationRegistry observationRegistry) {
        this.observationRegistry = observationRegistry;
    }

    @Override
    public McpSyncTool customize(McpSyncTool tool) {
        String toolName = tool.definition().name();
        McpSyncTool.Handler delegate = tool.handler();

        McpSyncTool.Handler observedHandler = (ctx, req) -> {
            Observation observation = Observation.createNotStarted(OBSERVATION_NAME, observationRegistry)
                .lowCardinalityKeyValue("mcp.tool.name", toolName)
                .start();

            boolean handedOffToStream = false;
            try (Observation.Scope ignored = observation.openScope()) {
                McpSyncResponse<McpSchema.CallToolOutcome> response = delegate.call(ctx, req);
                if (response instanceof McpSyncResponse.Streaming<McpSchema.CallToolOutcome> streaming) {
                    McpSyncResponse.Body<McpSchema.CallToolOutcome> delegateBody = streaming.body();
                    AtomicBoolean stopped = new AtomicBoolean(false);
                    McpModernObservationFilter.registerUnfinishedStreamCleanup(() -> {
                        if (stopped.compareAndSet(false, true)) {
                            observation.lowCardinalityKeyValue("mcp.tool.mode", "streaming");
                            observation.lowCardinalityKeyValue("mcp.tool.outcome", "cancelled");
                            observation.stop();
                        }
                    });
                    handedOffToStream = true;
                    return McpSyncResponse.streaming(notifier -> {
                        try (Observation.Scope streamScope = observation.openScope()) {
                            McpSchema.CallToolOutcome outcome = delegateBody.run(notifier);
                            if (stopped.compareAndSet(false, true)) {
                                observation.lowCardinalityKeyValue("mcp.tool.mode", "streaming");
                                observation.lowCardinalityKeyValue("mcp.tool.outcome", classifyOutcome(outcome));
                                observation.stop();
                            }
                            return outcome;
                        } catch (Throwable ex) {
                            if (stopped.compareAndSet(false, true)) {
                                observation.lowCardinalityKeyValue("mcp.tool.mode", "streaming");
                                observation.lowCardinalityKeyValue("mcp.tool.outcome", "exception");
                                observation.error(McpModernObservationException.of(
                                    McpModernObservationException.CATEGORY_STREAMING_TOOL));
                                observation.stop();
                            }
                            throw ex;
                        }
                    });
                }

                McpSchema.CallToolOutcome outcome =
                    (response instanceof McpSyncResponse.Result<McpSchema.CallToolOutcome> result)
                        ? result.result()
                        : null;
                observation.lowCardinalityKeyValue("mcp.tool.mode", "sync");
                observation.lowCardinalityKeyValue("mcp.tool.outcome", classifyOutcome(outcome));
                return response;
            } catch (Throwable ex) {
                observation.lowCardinalityKeyValue("mcp.tool.mode", "sync");
                observation.lowCardinalityKeyValue("mcp.tool.outcome", "exception");
                observation.error(McpModernObservationException.of(
                    McpModernObservationException.CATEGORY_TOOL_EXECUTION));
                throw ex;
            } finally {
                if (!handedOffToStream) {
                    observation.stop();
                }
            }
        };

        if (tool.requiredCapabilities() != null) {
            return McpSyncTool.of(tool.definition(), tool.requiredCapabilities(), observedHandler);
        }
        return McpSyncTool.of(tool.definition(), observedHandler);
    }

    static String classifyOutcome(McpSchema.CallToolOutcome outcome) {
        if (outcome instanceof McpSchema.CallToolResult callResult) {
            return Boolean.TRUE.equals(callResult.isError()) ? "tool_error" : "success";
        }
        if (outcome instanceof McpSchema.InputRequiredResult) {
            return "input_required";
        }
        return "unknown";
    }
}
