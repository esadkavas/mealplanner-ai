package mealplanner.agent;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

/**
 * Test-only Decorator around the real tools (see {@link FaultPlan}). The real tool always runs
 * first, so invalid names and arguments are still rejected exactly as normal; only a valid call
 * to a faulty tool has its result replaced. The model receives a realistic result; the trace
 * summary (never sent to the model) is marked "[simulated ...]" so test output shows the fault.
 */
public final class FaultInjectingTools implements ToolExecutor {

    private static final int MAX_IRRELEVANT = 8;

    private final ToolExecutor inner;
    private final Map<String, FaultPlan.ToolFault> faults;
    private ToolScope currentRun;
    private final Set<String> firedThisRun = new HashSet<>();

    public FaultInjectingTools(ToolExecutor inner, Map<String, FaultPlan.ToolFault> faults) {
        this.inner = inner;
        this.faults = Map.copyOf(faults);
    }

    @Override
    public List<ToolSpec> specsFor(TaskType task) {
        return inner.specsFor(task);
    }

    @Override
    public ToolResult execute(ToolCall call, ToolScope scope) {
        ToolResult real = inner.execute(call, scope);
        FaultPlan.ToolFault fault = faults.get(call.name());
        if (fault == null || !real.success()) {
            return real;
        }
        if (scope != currentRun) {           // a new agent run: "-once" faults fire again
            currentRun = scope;
            firedThisRun.clear();
        }
        boolean firstTime = firedThisRun.add(call.name());
        if (fault.once() && !firstTime) {
            return real;
        }
        return switch (fault.mode()) {
            case UNAVAILABLE -> new ToolResult(call.name(), call.callId(), false, null,
                    List.of("The " + call.name() + " tool is temporarily unavailable. Please try again."),
                    null, null, "[simulated unavailable]");
            case EMPTY -> empty(call, real);
            case IRRELEVANT -> irrelevant(call, scope, real);
            case MALFORMED -> new ToolResult(call.name(), call.callId(), true, TextNode.valueOf(garble(real.data())),
                    List.of(), null, null, "[simulated malformed output]");
        };
    }

    /** Same shape, but every list is empty and nothing counts as retrieved. */
    private static ToolResult empty(ToolCall call, ToolResult real) {
        ObjectNode data = real.data().isObject() ? ((ObjectNode) real.data()).deepCopy() : Schemas.MAPPER.createObjectNode();
        for (String name : List.of("recipes", "ingredients", "items")) {
            if (data.has(name)) {
                data.putArray(name);
            }
        }
        if (data.has("count")) {
            data.put("count", 0);
        }
        data.put("note", "No results.");
        return new ToolResult(call.name(), call.callId(), true, data, List.of(), null, null, "[simulated empty] 0 results");
    }

    /**
     * Results that do not match the call: for searchRecipes, stored eligible recipes that the real
     * search did not return; for listIngredients, catalogue ingredients the query did not match.
     * They really were returned to the model, so they count as retrieved (Java may still reject them).
     */
    private ToolResult irrelevant(ToolCall call, ToolScope scope, ToolResult real) {
        ToolResult everything = inner.execute(new ToolCall(call.name(), Schemas.MAPPER.createObjectNode(), call.callId()), scope);
        ObjectNode data = Schemas.MAPPER.createObjectNode();
        Set<UUID> recipeIds = new HashSet<>();
        Set<String> ingredientIds = new HashSet<>();
        String listName = call.name().equals("searchRecipes") ? "recipes" : "ingredients";
        ArrayNode list = data.putArray(listName);
        Set<String> realIds = new HashSet<>();
        real.data().path(listName).forEach(item -> realIds.add(item.path("id").asText()));
        for (JsonNode item : everything.data().path(listName)) {
            String id = item.path("id").asText();
            if (realIds.contains(id) || list.size() >= MAX_IRRELEVANT) {
                continue;
            }
            list.add(item.deepCopy());
            if (listName.equals("recipes")) {
                scope.snapshot().findRecipe(id).ifPresent(recipe -> recipeIds.add(recipe.getId()));
            } else {
                ingredientIds.add(id);
            }
        }
        if (listName.equals("recipes")) {
            data.put("count", list.size());
        }
        return new ToolResult(call.name(), call.callId(), true, data, List.of(), recipeIds, ingredientIds,
                "[simulated irrelevant] " + list.size() + " unrelated result(s)");
    }

    /** The real data, cut off part-way and corrupted, as one string. */
    private static String garble(JsonNode data) {
        String text = data.toString();
        int cut = Math.max(12, text.length() * 2 / 5);
        return (cut < text.length() ? text.substring(0, cut) : text) + "��#ERR-0x1F stream reset";
    }
}
