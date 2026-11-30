package mealplanner.ui;

import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import mealplanner.agent.AgentReport;
import mealplanner.agent.TraceStep;
import mealplanner.domain.AppState;
import mealplanner.domain.IngredientAmount;
import mealplanner.domain.MealEntry;
import mealplanner.domain.MealPlan;
import mealplanner.domain.Quantities;
import mealplanner.domain.Recipe;
import mealplanner.facade.AiOutcome;
import mealplanner.facade.Proposal;
import mealplanner.service.PlanService;
import mealplanner.service.RecipeService;
import mealplanner.service.RecommendationList;
import mealplanner.service.ShoppingList;

/**
 * Machine-readable views of results for the CLI's --json mode, used by scripts and by the
 * behavioural test harness. Recipe and plan IDs are shown as the same short aliases (R01, P01)
 * that users see; quantities are exact decimal strings. Nothing here has side effects.
 */
public final class JsonOutput {

    public static final ObjectMapper MAPPER = new ObjectMapper();

    private JsonOutput() {
    }

    /** The agent's run: outcome, model draft, tokens, and every step with its arguments and returned IDs. */
    public static ObjectNode agent(AgentReport report, AiOutcome outcome, AppState state) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("task", report.task() == null ? null : report.task().name());
        node.put("outcome", outcome == null ? null : outcome.name());
        node.put("draftStatus", report.draftStatus());
        node.put("modelCalls", report.modelCalls());
        node.put("inputTokens", report.usage().inputTokens());
        node.put("outputTokens", report.usage().outputTokens());
        ArrayNode tools = node.putArray("toolsCalled");
        report.toolsCalled().forEach(tools::add);
        ArrayNode steps = node.putArray("steps");
        for (TraceStep step : report.steps()) {
            ObjectNode s = steps.addObject();
            s.put("step", step.step());
            s.put("kind", step.kind().name());
            if (step.tool() != null) {
                s.put("tool", step.tool());
            }
            if (step.arguments() != null) {
                s.set("arguments", step.arguments());
            }
            s.put("success", step.success());
            s.put("summary", step.summary());
            ArrayNode errors = s.putArray("errors");
            step.errors().forEach(errors::add);
            ArrayNode recipes = s.putArray("recipeIds");
            step.recipeIds().stream().map(id -> alias(state, id)).sorted().forEach(recipes::add);
            ArrayNode ingredients = s.putArray("ingredientIds");
            step.ingredientIds().stream().sorted().forEach(ingredients::add);
            s.put("line", step.line());
        }
        node.set("draft", report.draft());
        return node;
    }

    public static ObjectNode recommendations(RecommendationList list, AppState state) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("message", list.message());
        node.put("appliedConstraints", list.appliedConstraints());
        ArrayNode items = node.putArray("items");
        for (RecommendationList.Recommendation item : list.items()) {
            ObjectNode r = recipe(item.recipe(), state);
            r.put("reason", item.reason());
            ArrayNode missing = r.putArray("missing");
            for (RecipeService.Shortage shortage : item.missing()) {
                missing.addObject().put("ingredientId", shortage.ingredientId())
                        .put("quantity", Quantities.display(shortage.missing()));
            }
            items.add(r);
        }
        return node;
    }

    public static ObjectNode proposal(Proposal proposal, AppState state) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("kind", proposal.kind().name());
        node.put("explanation", proposal.explanation());
        ArrayNode warnings = node.putArray("warnings");
        proposal.warnings().forEach(warnings::add);
        if (proposal.recipe() != null) {
            node.set("recipe", recipe(proposal.recipe(), state));
        }
        if (proposal.plan() != null) {
            node.set("plan", plan(proposal.plan(), state));
        }
        ArrayNode changes = node.putArray("changes");
        for (PlanService.SlotChange change : proposal.changes()) {
            changes.addObject().put("day", change.day()).put("slot", change.slot().name())
                    .put("before", change.before()).put("after", change.after());
        }
        return node;
    }

    public static ObjectNode plan(MealPlan plan, AppState state) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("id", state.getPlans().containsKey(plan.getId()) ? state.planAlias(plan.getId()) : null);
        node.put("startDate", plan.getStartDate().toString());
        node.put("days", plan.getDays());
        node.put("noRepeat", plan.isNoRepeat());
        node.put("derivedFrom", plan.getDerivedFrom() == null ? null : state.planAlias(plan.getDerivedFrom()));
        ArrayNode meals = node.putArray("meals");
        for (MealEntry entry : plan.getMeals()) {
            ObjectNode meal = recipe(entry.getRecipeSnapshot(), state);
            meal.put("day", entry.getDay());
            meal.put("date", plan.dateOf(entry.getDay()).toString());
            meal.put("slot", entry.getSlot().name());
            meal.put("mealServings", entry.getServings());
            meals.add(meal);
        }
        return node;
    }

    /** A recipe with its stored alias (null if it is not stored yet), time and ingredient IDs. */
    public static ObjectNode recipe(Recipe recipe, AppState state) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("recipeId", state.getRecipes().containsKey(recipe.getId()) ? state.recipeAlias(recipe.getId()) : null);
        node.put("title", recipe.getTitle());
        node.put("servings", recipe.getServings());
        node.put("minutes", recipe.getMinutes());
        ArrayNode ingredients = node.putArray("ingredients");
        for (IngredientAmount amount : recipe.getIngredients()) {
            ingredients.addObject().put("ingredientId", amount.ingredientId())
                    .put("quantity", Quantities.display(amount.quantity()));
        }
        return node;
    }

    public static ArrayNode shopping(ShoppingList list) {
        ArrayNode lines = MAPPER.createArrayNode();
        for (ShoppingList.Line line : list.lines()) {
            lines.addObject().put("ingredientId", line.ingredientId()).put("unit", line.unit())
                    .put("quantity", Quantities.display(line.total()));
        }
        return lines;
    }

    /** Counts that show whether a command changed saved data. */
    public static ObjectNode state(AppState state, boolean previewPending) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("revision", state.getRevision());
        node.put("recipes", state.getRecipes().size());
        node.put("plans", state.getPlans().size());
        node.put("pantryItems", state.getPantry().size());
        node.put("previewPending", previewPending);
        return node;
    }

    private static String alias(AppState state, UUID id) {
        return state.getRecipes().containsKey(id) ? state.recipeAlias(id) : id.toString();
    }

    /** One compact JSON line. */
    public static String line(JsonNode node) {
        try {
            return MAPPER.writeValueAsString(node);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot write JSON output", e);
        }
    }
}
