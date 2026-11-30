package mealplanner.agent;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;

import mealplanner.Fixtures;
import mealplanner.domain.AppState;
import mealplanner.domain.Recipe;
import mealplanner.facade.AiOutcome;
import mealplanner.facade.PlannerFacade;
import mealplanner.facade.Result;
import mealplanner.llm.FaultInjectingLLMClient;
import mealplanner.service.RecommendationList;

/** Test-only fault injection (CLI --fault): parsing, each tool fault, and the two model faults. */
public class FaultInjectionTest {

    private final Fixtures f = new Fixtures();
    private final ToolRegistry registry = new ToolRegistry(f.recipes, f.plans, f.validator);
    private final ScriptedLLM model = new ScriptedLLM();

    private FaultInjectingTools tools(String spec) {
        return new FaultInjectingTools(registry, FaultPlan.parse(List.of(spec)).tools());
    }

    private PlannerFacade facade(ToolExecutor tools, LLMClient llm) {
        return new PlannerFacade(f.seedState(), new Fixtures.MemoryStore(), f.validator, f.recipes, f.plans, f.shopping,
                new AgentCoordinator(llm, tools, Duration.ofSeconds(30)), null);
    }

    private static ToolCall call(String name, String args) throws Exception {
        return new ToolCall(name, Schemas.MAPPER.readTree(args), null);
    }

    private static String okRecommendation(String alias) {
        return "{\"status\":\"OK\",\"message\":\"m\",\"appliedConstraints\":{\"maxMinutes\":0,\"mustIncludeIngredientIds\":[],"
                + "\"avoidIngredientIds\":[]},\"recommendations\":[{\"recipeId\":\"" + alias + "\",\"reason\":\"r\"}]}";
    }

    // ---- parsing ---------------------------------------------------------------------------------------

    @Test
    public void parseAcceptsToolAndModelFaultsAndExplainsMistakes() {
        FaultPlan plan = FaultPlan.parse(List.of("searchRecipes=unavailable-once, readPantry=empty", "model=malformed-first"));
        assertEquals(new FaultPlan.ToolFault(FaultPlan.Mode.UNAVAILABLE, true), plan.tools().get("searchRecipes"));
        assertEquals(FaultPlan.Mode.EMPTY, plan.tools().get("readPantry").mode());
        assertEquals(FaultPlan.ModelFault.MALFORMED_FIRST, plan.model());
        assertEquals("TEST MODE - simulated faults: searchRecipes=unavailable-once, readPantry=empty, model=malformed-first",
                plan.describe());
        assertTrue(FaultPlan.parse(List.of()).isEmpty());
        assertEquals("", FaultPlan.NONE.describe());

        assertTrue(assertThrows(IllegalArgumentException.class, () -> FaultPlan.parse(List.of("cookTool=empty")))
                .getMessage().contains("Unknown tool 'cookTool'"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> FaultPlan.parse(List.of("searchRecipes=slow")))
                .getMessage().contains("Unknown fault 'slow'"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> FaultPlan.parse(List.of("readProfile=irrelevant")))
                .getMessage().contains("'irrelevant' only applies to"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> FaultPlan.parse(List.of("checkPlan=empty")))
                .getMessage().contains("'empty' only applies to"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> FaultPlan.parse(List.of("model=sleepy")))
                .getMessage().contains("Unknown model fault"));
        assertThrows(IllegalArgumentException.class, () -> FaultPlan.parse(List.of("searchRecipes")));
    }

    @Test
    public void knownToolNamesMatchTheRegistry() {
        assertEquals(registry.toolNames(), FaultPlan.KNOWN_TOOLS);
    }

    // ---- tool faults -----------------------------------------------------------------------------------

    @Test
    public void unavailableToolFailsButInvalidArgumentsAreStillRejectedAsNormal() throws Exception {
        ToolScope scope = ToolScope.recommend(f.seedState());
        ToolResult down = tools("searchRecipes=unavailable").execute(call("searchRecipes", "{\"text\":\"soup\"}"), scope);
        assertFalse(down.success());
        assertEquals("The searchRecipes tool is temporarily unavailable. Please try again.", down.errors().get(0));
        assertTrue(down.retrievedRecipeIds().isEmpty());

        ToolResult invalid = tools("searchRecipes=unavailable").execute(call("searchRecipes", "{\"maxMinutes\":\"soon\"}"), scope);
        assertFalse(invalid.success());
        assertFalse("validation runs first", invalid.errors().get(0).contains("unavailable"));

        ToolResult other = tools("searchRecipes=unavailable").execute(call("readPantry", "{}"), scope);
        assertTrue("other tools are unaffected", other.success());
    }

    @Test
    public void unavailableOnceFailsOnlyTheFirstCallInEachRun() {
        PlannerFacade facade = facade(tools("searchRecipes=unavailable-once"), model);
        String soup = facade.snapshot().recipeAlias(recipe(facade.snapshot(), "Red Lentil Soup").getId());
        model.tool("searchRecipes", "{\"text\":\"lentil\"}").tool("searchRecipes", "{\"text\":\"lentil\"}").ready()
             .finalJson(okRecommendation(soup));
        Result<RecommendationList> first = facade.recommend("lentil soup");
        assertTrue(String.join(" ", first.errors()), first.isSuccess());
        List<TraceStep> steps = first.agent().steps();
        assertFalse(steps.get(0).success());
        assertTrue(steps.get(1).success());

        model.tool("searchRecipes", "{\"text\":\"lentil\"}").ready().finalJson(okRecommendation(soup));
        Result<RecommendationList> second = facade.recommend("lentil soup again");
        assertFalse("the fault fires again in a new run", second.agent().steps().get(0).success());
    }

    @Test
    public void emptyResultsLeaveNothingRetrieved() throws Exception {
        ToolResult r = tools("searchRecipes=empty").execute(call("searchRecipes", "{}"), ToolScope.recommend(f.seedState()));
        assertTrue(r.success());
        assertEquals(0, r.data().path("count").asInt());
        assertEquals(0, r.data().path("recipes").size());
        assertTrue(r.retrievedRecipeIds().isEmpty());
        assertTrue(r.summary().startsWith("[simulated empty]"));

        ToolResult pantry = tools("readPantry=empty").execute(call("readPantry", "{}"), ToolScope.recommend(f.seedState()));
        assertEquals(0, pantry.data().path("items").size());
    }

    @Test
    public void irrelevantResultsDoNotMatchTheCallButCountAsRetrieved() throws Exception {
        AppState state = f.seedState();
        ToolScope scope = ToolScope.recommend(state);
        ToolResult real = registry.execute(call("searchRecipes", "{\"ingredientIds\":[\"lentils\"]}"), scope);
        ToolResult r = tools("searchRecipes=irrelevant").execute(call("searchRecipes", "{\"ingredientIds\":[\"lentils\"]}"), scope);
        assertTrue(r.success());
        assertTrue(r.data().path("recipes").size() > 0);
        Set<String> returned = new HashSet<>();
        for (JsonNode recipe : r.data().path("recipes")) {
            returned.add(recipe.path("id").asText());
            Recipe stored = state.findRecipe(recipe.path("id").asText()).orElseThrow();
            assertFalse(stored.getTitle() + " should not match the lentil search", stored.usesIngredient("lentils"));
        }
        for (JsonNode recipe : real.data().path("recipes")) {
            assertFalse(returned.contains(recipe.path("id").asText()));
        }
        assertEquals(returned.size(), r.retrievedRecipeIds().size());

        ToolResult ingredients = tools("listIngredients=irrelevant").execute(call("listIngredients", "{\"query\":\"milk\"}"), scope);
        for (JsonNode item : ingredients.data().path("ingredients")) {
            assertFalse(item.path("id").asText().contains("milk"));
        }
        assertEquals(ingredients.data().path("ingredients").size(), ingredients.retrievedIngredientIds().size());
    }

    @Test
    public void malformedOutputIsCorruptedTextWithNothingRetrieved() throws Exception {
        ToolResult r = tools("searchRecipes=malformed").execute(call("searchRecipes", "{}"), ToolScope.recommend(f.seedState()));
        assertTrue(r.success());
        assertTrue(r.data().isTextual());
        assertTrue(r.data().asText().contains("#ERR"));
        assertTrue(r.retrievedRecipeIds().isEmpty());
    }

    @Test
    public void coordinatorTrustsOnlyTheResultsTheModelWasShown() {
        // With an empty search, the soup was never shown to the model, so recommending it is rejected.
        PlannerFacade facade = facade(tools("searchRecipes=empty"), model);
        String soup = facade.snapshot().recipeAlias(recipe(facade.snapshot(), "Red Lentil Soup").getId());
        model.tool("searchRecipes", "{\"text\":\"lentil\"}").ready().finalJson(okRecommendation(soup));
        Result<RecommendationList> r = facade.recommend("lentil soup");
        assertEquals(AiOutcome.REJECTED, r.outcome());
        assertTrue(r.agent().steps().get(0).recipeIds().isEmpty());
    }

    // ---- model faults ----------------------------------------------------------------------------------

    @Test
    public void malformedFirstModelStepIsRetriedAndTheRunStillCompletes() {
        PlannerFacade facade = facade(registry, new FaultInjectingLLMClient(model, FaultPlan.ModelFault.MALFORMED_FIRST));
        String soup = facade.snapshot().recipeAlias(recipe(facade.snapshot(), "Red Lentil Soup").getId());
        model.tool("searchRecipes", "{\"text\":\"lentil\"}").ready().finalJson(okRecommendation(soup));
        Result<RecommendationList> r = facade.recommend("lentil soup");
        assertTrue(String.join(" ", r.errors()), r.isSuccess());
        assertEquals(TraceStep.Kind.INVALID_OUTPUT, r.agent().steps().get(0).kind());
        assertEquals(List.of("searchRecipes"), r.agent().toolsCalled());
        assertEquals("the faulty step did not reach the model", 2, model.nextStepCalls);
    }

    @Test
    public void unavailableModelFailsClearlyAndSavesNothing() {
        PlannerFacade facade = facade(registry, new FaultInjectingLLMClient(model, FaultPlan.ModelFault.UNAVAILABLE));
        long revision = facade.snapshot().getRevision();
        Result<RecommendationList> r = facade.recommend("anything");
        assertEquals(AiOutcome.FAILED, r.outcome());
        assertTrue(r.errors().get(0).contains("temporarily unavailable"));
        assertNull(r.agent().draft());
        assertEquals("Stopped: UNAVAILABLE", r.agent().lines().get(0));
        assertEquals(revision, facade.snapshot().getRevision());
        assertEquals(0, model.nextStepCalls);
    }

    private static Recipe recipe(AppState state, String title) {
        return state.getRecipes().values().stream().filter(r -> r.getTitle().equals(title)).findFirst().orElseThrow();
    }
}
