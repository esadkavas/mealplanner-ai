package mealplanner.agent;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;

/**
 * One entry in the trace of an agent run, kept as data (not only as text) so that tests, the
 * CLI's JSON output and the behavioural test harness can check exactly which tool was called,
 * with which arguments, and what it returned. {@link #line()} gives the readable form shown in
 * the GUI and the CLI.
 *
 * @param step         the nextStep() number (1-5); 0 for entries that are not a step (budget, final, stop)
 * @param tool         the tool name for {@link Kind#TOOL}; otherwise null
 * @param arguments    the arguments the model sent (for a rejected batch: every requested call)
 * @param success      for a tool call, whether the tool succeeded
 * @param summary      short description of the result (for non-tool entries: the readable text)
 * @param errors       tool errors, or the problem that caused a retry or stop
 * @param recipeIds    recipe IDs the tool returned (these become trusted retrieved IDs)
 * @param ingredientIds catalogue ingredient IDs the tool returned
 */
public record TraceStep(int step, Kind kind, String tool, JsonNode arguments, boolean success, String summary,
                        List<String> errors, Set<UUID> recipeIds, Set<String> ingredientIds) {

    /** What happened in this entry. */
    public enum Kind {
        /** The model called one tool and the application ran it. */
        TOOL,
        /** The model asked for several tools at once; all were rejected. */
        BATCH_REJECTED,
        /** The model said it was ready and the required retrieval had happened. */
        READY,
        /** The model tried to finish before retrieving candidates and was told to retrieve first. */
        READY_REFUSED,
        /** The provider returned something unusable; the model was asked to retry. */
        INVALID_OUTPUT,
        /** All tool steps were used; the final answer was requested anyway. */
        BUDGET_REACHED,
        /** The final structured answer was received. */
        FINAL,
        /** The run stopped early (provider error or time limit). */
        STOPPED
    }

    public TraceStep {
        errors = errors == null ? List.of() : List.copyOf(errors);
        recipeIds = recipeIds == null ? Set.of() : Set.copyOf(recipeIds);
        ingredientIds = ingredientIds == null ? Set.of() : Set.copyOf(ingredientIds);
        summary = summary == null ? "" : summary;
    }

    static TraceStep tool(int step, ToolCall call, ToolResult result) {
        return new TraceStep(step, Kind.TOOL, call.name(), call.arguments(), result.success(), result.summary(),
                result.errors(), result.retrievedRecipeIds(), result.retrievedIngredientIds());
    }

    static TraceStep batchRejected(int step, List<ToolCall> calls) {
        ArrayNode requested = Schemas.MAPPER.createArrayNode();
        for (ToolCall call : calls) {
            requested.addObject().put("name", call.name()).set("arguments", call.arguments());
        }
        return new TraceStep(step, Kind.BATCH_REJECTED, null, requested, false,
                "model requested " + calls.size() + " tools at once -> rejected (one tool per step)",
                List.of("Only one tool call per step is supported."), null, null);
    }

    static TraceStep ready(int step) {
        return new TraceStep(step, Kind.READY, null, null, true, "model is ready to answer", null, null, null);
    }

    static TraceStep readyRefused(int step, String neededTool) {
        return new TraceStep(step, Kind.READY_REFUSED, null, null, false,
                "model tried to finish without retrieving data -> told to call " + neededTool, null, null, null);
    }

    static TraceStep invalidOutput(int step, String problem) {
        return new TraceStep(step, Kind.INVALID_OUTPUT, null, null, false, "unusable model output -> asked to retry",
                List.of(problem), null, null);
    }

    static TraceStep budgetReached(int maxSteps) {
        return new TraceStep(0, Kind.BUDGET_REACHED, null, null, true,
                "Tool-step budget (" + maxSteps + ") reached -> asking for the final answer", null, null, null);
    }

    static TraceStep finalAnswer(int calls, TokenUsage usage) {
        return new TraceStep(0, Kind.FINAL, null, null, true, "Final: structured answer received (" + calls
                + " model calls, " + usage.inputTokens() + " input + " + usage.outputTokens() + " output tokens)",
                null, null, null);
    }

    static TraceStep stopped(String reason, String message) {
        return new TraceStep(0, Kind.STOPPED, null, null, false, "Stopped: " + reason, List.of(message), null, null);
    }

    /** The readable form used in the GUI and the CLI. */
    public String line() {
        if (kind == Kind.TOOL) {
            return "Step " + step + ": " + tool + describeArgs(arguments) + " -> "
                    + (success ? summary : "error: " + String.join(" ", errors));
        }
        return step > 0 ? "Step " + step + ": " + summary : summary;
    }

    private static String describeArgs(JsonNode args) {
        if (args == null || args.isNull() || args.isMissingNode() || args.size() == 0) {
            return "";
        }
        String text = args.toString();
        return " " + (text.length() > 160 ? text.substring(0, 160) + "...}" : text);
    }
}
