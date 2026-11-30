package mealplanner.agent;

import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * What one agent run did, for display and testing: the structured trace, the model's final draft
 * exactly as received (before Java validation; null if the run stopped before an answer), the
 * number of model calls and the token usage.
 */
public record AgentReport(TaskType task, List<TraceStep> steps, JsonNode draft, int modelCalls, TokenUsage usage) {

    public AgentReport {
        steps = List.copyOf(steps);
        usage = usage == null ? TokenUsage.NONE : usage;
    }

    /** The readable trace lines shown in the GUI and the CLI. */
    public List<String> lines() {
        return steps.stream().map(TraceStep::line).toList();
    }

    /** The status the model gave in its draft (OK, NO_MATCH, NEEDS_CLARIFICATION, UNSUPPORTED), or null. */
    public String draftStatus() {
        return draft == null || !draft.hasNonNull("status") ? null : draft.get("status").asText();
    }

    /** The names of the tools that were actually executed, in order. */
    public List<String> toolsCalled() {
        return steps.stream().filter(s -> s.kind() == TraceStep.Kind.TOOL).map(TraceStep::tool).toList();
    }
}
