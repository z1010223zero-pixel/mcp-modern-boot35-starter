package io.github.mcpmodern.boot35;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@link McpModernToolCustomizer} that instruments every registered {@link McpSyncTool} invocation
 * with a Micrometer {@link Observation} ({@value #OBSERVATION_NAME}).
 *
 * <p>Records strictly bounded low-cardinality tags ({@code mcp.tool.name}, {@code mcp.tool.mode},
 * {@code mcp.tool.outcome}) and sanitized error categories without ever capturing tool arguments,
 * principals, {@code requestState}, raw exception messages, or response payloads.</p>
 *
 * <p><strong>Streaming Lifecycle &amp; Host Filter Extension Contract:</strong></p>
 * <ul>
 *   <li>When {@link McpModernObservationFilter} is active on the current request,
 *       {@link McpModernObservationFilter#registerUnfinishedStreamCleanup(Runnable)} returns {@code true}
 *       and an atomic 3-state machine keeps the single tool observation open across handoff: if the request
 *       ends before the streaming body starts, the filter cleanup hook stops it once with
 *       {@code mcp.tool.outcome=cancelled}; once the body starts, the body owns stopping it in {@code finally}.</li>
 *   <li>If a host replaces or bypasses {@link McpModernObservationFilter}, no request-scoped cleanup
 *       association is present ({@code registerUnfinishedStreamCleanup} returns {@code false}). To guarantee
 *       a deterministic stop event even if the streaming body is abandoned, the handoff-phase observation
 *       is stopped immediately in {@code finally} with {@code mcp.tool.outcome=detached}, and if the streaming
 *       body later executes, it runs inside its own self-contained {@code try/finally} observation.</li>
 * </ul>
 */
public class McpModernToolObservationCustomizer implements McpModernToolCustomizer {

    public static final String OBSERVATION_NAME = "mcp.modern.server.tool";

    private static final int STREAM_HANDED_OFF = 0;
    private static final int STREAM_BODY_STARTED = 1;
    private static final int STREAM_CANCELLED_UNSTARTED = 2;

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
                    AtomicInteger streamState = new AtomicInteger(STREAM_HANDED_OFF);
                    boolean cleanupRegistered = McpModernObservationFilter.registerUnfinishedStreamCleanup(() -> {
                        if (streamState.compareAndSet(STREAM_HANDED_OFF, STREAM_CANCELLED_UNSTARTED)) {
                            observation.lowCardinalityKeyValue("mcp.tool.mode", "streaming");
                            observation.lowCardinalityKeyValue("mcp.tool.outcome", "cancelled");
                            observation.stop();
                        }
                    });
                    if (!cleanupRegistered) {
                        // Host replaced/bypassed McpModernObservationFilter: close handoff observation
                        // deterministically in finally so an abandoned stream body never leaves an active leak,
                        // and instrument the body independently if it later executes.
                        observation.lowCardinalityKeyValue("mcp.tool.mode", "streaming");
                        observation.lowCardinalityKeyValue("mcp.tool.outcome", "detached");
                        return McpSyncResponse.streaming(notifier -> {
                            Observation bodyObs = Observation.createNotStarted(OBSERVATION_NAME, observationRegistry)
                                .lowCardinalityKeyValue("mcp.tool.name", toolName)
                                .start();
                            try (Observation.Scope streamScope = bodyObs.openScope()) {
                                McpSchema.CallToolOutcome outcome = delegateBody.run(notifier);
                                bodyObs.lowCardinalityKeyValue("mcp.tool.mode", "streaming");
                                bodyObs.lowCardinalityKeyValue("mcp.tool.outcome", classifyOutcome(outcome));
                                return outcome;
                            } catch (Throwable ex) {
                                bodyObs.lowCardinalityKeyValue("mcp.tool.mode", "streaming");
                                bodyObs.lowCardinalityKeyValue("mcp.tool.outcome", "exception");
                                bodyObs.error(McpModernObservationException.of(
                                    McpModernObservationException.CATEGORY_STREAMING_TOOL));
                                throw ex;
                            } finally {
                                bodyObs.stop();
                            }
                        });
                    }
                    handedOffToStream = true;
                    return McpSyncResponse.streaming(notifier -> {
                        boolean ownsObservation = streamState.compareAndSet(STREAM_HANDED_OFF, STREAM_BODY_STARTED);
                        if (!ownsObservation) {
                            return delegateBody.run(notifier);
                        }
                        try (Observation.Scope streamScope = observation.openScope()) {
                            McpSchema.CallToolOutcome outcome = delegateBody.run(notifier);
                            observation.lowCardinalityKeyValue("mcp.tool.mode", "streaming");
                            observation.lowCardinalityKeyValue("mcp.tool.outcome", classifyOutcome(outcome));
                            return outcome;
                        } catch (Throwable ex) {
                            observation.lowCardinalityKeyValue("mcp.tool.mode", "streaming");
                            observation.lowCardinalityKeyValue("mcp.tool.outcome", "exception");
                            observation.error(McpModernObservationException.of(
                                McpModernObservationException.CATEGORY_STREAMING_TOOL));
                            throw ex;
                        } finally {
                            observation.stop();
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
