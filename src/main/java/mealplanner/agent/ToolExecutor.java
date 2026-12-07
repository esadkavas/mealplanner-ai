package mealplanner.agent;

import java.util.List;

/**
 * What the coordinator needs from the tools: the specs offered for a task and a way to run one
 * call. {@link ToolRegistry} is the real implementation; {@link FaultInjectingTools} is a
 * test-only Decorator that simulates failing or misleading tools. The coordinator depends only on
 * this interface (dependency inversion), so neither change touches the agent loop.
 */
public interface ToolExecutor {

    List<ToolSpec> specsFor(TaskType task);

    /**
     * Runs one call against the request snapshot. Invalid names or arguments give an error
     * result, never an exception. Implementations have no side effects on the scope; the
     * coordinator records the IDs of the result it passes to the model.
     */
    ToolResult execute(ToolCall call, ToolScope scope);

    /** Records a rejected call without executing it. */
    default ToolResult reject(ToolCall call, String reason) {
        return ToolResult.error(call.name(), call.callId(), reason);
    }
}
