package mealplanner.agent;

import java.util.List;

/**
 * The agent could not produce a usable draft. Nothing is saved. Carries the steps taken so far,
 * the number of model calls and the tokens they used, so failures can be reported and tested.
 */
public class AgentException extends Exception {

    private final TaskType task;
    private final List<TraceStep> steps;
    private final TokenUsage usage;
    private final int modelCalls;

    public AgentException(String message, TaskType task, List<TraceStep> steps, TokenUsage usage, int modelCalls) {
        this(message, task, steps, usage, modelCalls, null);
    }

    public AgentException(String message, TaskType task, List<TraceStep> steps, TokenUsage usage, int modelCalls,
                          Throwable cause) {
        super(message, cause);
        this.task = task;
        this.steps = List.copyOf(steps);
        this.usage = usage == null ? TokenUsage.NONE : usage;
        this.modelCalls = modelCalls;
    }

    /** The readable trace lines. */
    public List<String> trace() {
        return steps.stream().map(TraceStep::line).toList();
    }

    /** The steps taken before the failure; the report has no draft. */
    public AgentReport report() {
        return new AgentReport(task, steps, null, modelCalls, usage);
    }
}
