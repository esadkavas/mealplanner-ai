package mealplanner.agent;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The result of one bounded agent run: the untrusted JSON draft, the recipe and ingredient IDs
 * that tools actually returned (trusted), the structured trace of the steps, and token usage.
 */
public record AgentRun(TaskType task, JsonNode draft, Set<UUID> retrievedRecipeIds, Set<String> retrievedIngredientIds,
                       List<TraceStep> steps, TokenUsage usage, int modelCalls) {

    public AgentRun {
        retrievedRecipeIds = Set.copyOf(retrievedRecipeIds);
        retrievedIngredientIds = Set.copyOf(retrievedIngredientIds);
        steps = List.copyOf(steps);
    }

    /** The readable trace lines. */
    public List<String> trace() {
        return steps.stream().map(TraceStep::line).toList();
    }

    public AgentReport report() {
        return new AgentReport(task, steps, draft, modelCalls, usage);
    }
}
