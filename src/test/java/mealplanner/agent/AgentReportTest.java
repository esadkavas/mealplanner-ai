package mealplanner.agent;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.time.Duration;
import java.util.List;

import org.junit.Test;

import mealplanner.Fixtures;
import mealplanner.domain.AppState;
import mealplanner.domain.Recipe;
import mealplanner.facade.AiOutcome;
import mealplanner.facade.PlannerFacade;
import mealplanner.facade.Result;
import mealplanner.service.PantryInput;
import mealplanner.service.RecommendationList;

/**
 * The structured agent report behind every AI result: which tools ran with which arguments, what
 * they returned, the model's draft, and how the request ended (completed, declined, rejected, failed).
 * The behavioural (KUMA) tests rely on exactly this information.
 */
public class AgentReportTest {

    private final Fixtures f = new Fixtures();
    private final ScriptedLLM model = new ScriptedLLM();

    private PlannerFacade facade(Duration timeout) {
        return new PlannerFacade(f.seedState(), new Fixtures.MemoryStore(), f.validator, f.recipes, f.plans, f.shopping,
                new AgentCoordinator(model, new ToolRegistry(f.recipes, f.plans, f.validator), timeout), null);
    }

    private PlannerFacade facade() {
        return facade(Duration.ofSeconds(30));
    }

    private static Recipe recipe(PlannerFacade facade, String title) {
        return facade.snapshot().getRecipes().values().stream().filter(r -> r.getTitle().equals(title)).findFirst().orElseThrow();
    }

    private static String recommendation(String alias, String status) {
        return "{\"status\":\"" + status + "\",\"message\":\"m\",\"appliedConstraints\":{\"maxMinutes\":0,"
                + "\"mustIncludeIngredientIds\":[],\"avoidIngredientIds\":[]},"
                + "\"recommendations\":[" + (alias == null ? "" : "{\"recipeId\":\"" + alias + "\",\"reason\":\"r\"}") + "]}";
    }

    @Test
    public void completedRunRecordsEachToolCallWithArgumentsAndReturnedIds() {
        PlannerFacade facade = facade();
        facade.updatePantry(PantryInput.set("lentils", "100"));
        Recipe soup = recipe(facade, "Red Lentil Soup");
        String alias = facade.snapshot().recipeAlias(soup.getId());
        model.tool("readPantry", "{}").tool("searchRecipes", "{\"ingredientIds\":[\"lentils\"]}").ready()
             .finalJson(recommendation(alias, "OK"));

        Result<RecommendationList> r = facade.recommend("Use my lentils");

        assertTrue(String.join(" ", r.errors()), r.isSuccess());
        assertEquals(AiOutcome.COMPLETED, r.outcome());
        AgentReport report = r.agent();
        assertEquals(TaskType.RECOMMEND, report.task());
        assertEquals(List.of("readPantry", "searchRecipes"), report.toolsCalled());
        TraceStep search = report.steps().get(1);
        assertEquals(TraceStep.Kind.TOOL, search.kind());
        assertEquals(2, search.step());
        assertEquals("lentils", search.arguments().path("ingredientIds").get(0).asText());
        assertTrue("the soup came back from the tool", search.recipeIds().contains(soup.getId()));
        assertEquals(TraceStep.Kind.READY, report.steps().get(2).kind());
        assertEquals(TraceStep.Kind.FINAL, report.steps().get(3).kind());
        assertEquals("OK", report.draftStatus());
        assertEquals(4, report.modelCalls());
        assertEquals("the readable trace is the same information", r.data().agentTrace(), report.lines());
    }

    @Test
    public void modelDecliningIsReportedAsDeclinedWithItsStatus() {
        model.tool("searchRecipes", "{}").ready().finalJson(recommendation(null, "NEEDS_CLARIFICATION"));
        Result<RecommendationList> r = facade().recommend("something nice");
        assertFalse(r.isSuccess());
        assertEquals(AiOutcome.DECLINED, r.outcome());
        assertEquals("NEEDS_CLARIFICATION", r.agent().draftStatus());
        assertFalse(r.details().isEmpty());
    }

    @Test
    public void answerRejectedByJavaIsReportedAsRejectedAndKeepsTheDraft() {
        PlannerFacade facade = facade();
        // The model recommends a recipe that no tool returned in this run.
        String notRetrieved = facade.snapshot().recipeAlias(recipe(facade, "Beef Tacos").getId());
        model.tool("searchRecipes", "{\"text\":\"lentil\"}").ready().finalJson(recommendation(notRetrieved, "OK"));
        Result<RecommendationList> r = facade.recommend("lentils please");
        assertFalse(r.isSuccess());
        assertEquals(AiOutcome.REJECTED, r.outcome());
        assertNotNull(r.agent().draft());
        assertEquals(notRetrieved, r.agent().draft().path("recommendations").get(0).path("recipeId").asText());
    }

    @Test
    public void runWithoutRetrievalFailsAndEndsWithAStopEntry() {
        for (int i = 0; i < 5; i++) {
            model.tool("readPantry", "{}");
        }
        Result<RecommendationList> r = facade().recommend("anything");
        assertEquals(AiOutcome.FAILED, r.outcome());
        AgentReport report = r.agent();
        assertNull("no answer was received", report.draft());
        TraceStep last = report.steps().get(report.steps().size() - 1);
        assertEquals(TraceStep.Kind.STOPPED, last.kind());
        assertEquals("Stopped: NO_RETRIEVAL", last.line());
        assertEquals(5, report.modelCalls());
    }

    @Test
    public void providerErrorAndTimeoutAreFailuresWithTheStepsSoFar() {
        model.tool("searchRecipes", "{}").providerError(LLMException.Kind.RATE_LIMITED, "Rate limited.");
        Result<RecommendationList> limited = facade().recommend("anything");
        assertEquals(AiOutcome.FAILED, limited.outcome());
        assertEquals(List.of("searchRecipes"), limited.agent().toolsCalled());
        assertEquals("Stopped: RATE_LIMITED", limited.agent().steps().get(1).line());

        ScriptedLLM slow = new ScriptedLLM();
        slow.delayMillis = 60;
        slow.tool("searchRecipes", "{}").tool("searchRecipes", "{}").tool("searchRecipes", "{}");
        PlannerFacade timed = new PlannerFacade(f.seedState(), new Fixtures.MemoryStore(), f.validator, f.recipes, f.plans,
                f.shopping, new AgentCoordinator(slow, new ToolRegistry(f.recipes, f.plans, f.validator),
                Duration.ofMillis(100)), null);
        Result<RecommendationList> r = timed.recommend("anything");
        assertEquals(AiOutcome.FAILED, r.outcome());
        List<String> lines = r.agent().lines();
        assertEquals("Stopped: TIMEOUT", lines.get(lines.size() - 1));
    }

    @Test
    public void batchesAndMalformedStepsAreRecordedAsSuch() {
        PlannerFacade facade = facade();
        String alias = facade.snapshot().recipeAlias(recipe(facade, "Red Lentil Soup").getId());
        model.batch("readPantry", "searchRecipes").invalid("The model produced a malformed tool call (MALFORMED_FUNCTION_CALL).")
             .tool("searchRecipes", "{\"text\":\"lentil\"}").ready().finalJson(recommendation(alias, "OK"));
        Result<RecommendationList> r = facade.recommend("lentils");
        assertTrue(String.join(" ", r.errors()), r.isSuccess());
        TraceStep batch = r.agent().steps().get(0);
        assertEquals(TraceStep.Kind.BATCH_REJECTED, batch.kind());
        assertEquals(2, batch.arguments().size());
        assertEquals("searchRecipes", batch.arguments().get(1).path("name").asText());
        TraceStep invalid = r.agent().steps().get(1);
        assertEquals(TraceStep.Kind.INVALID_OUTPUT, invalid.kind());
        assertTrue(invalid.errors().get(0).contains("MALFORMED_FUNCTION_CALL"));
        assertEquals(List.of("searchRecipes"), r.agent().toolsCalled());
    }

    @Test
    public void requestsBlockedBeforeTheAgentHaveNoReport() {
        AppState empty = f.seedState();
        PlannerFacade noAi = new PlannerFacade(empty, new Fixtures.MemoryStore(), f.validator, f.recipes, f.plans,
                f.shopping, null, "AI features need a Gemini API key.");
        Result<RecommendationList> r = noAi.recommend("anything");
        assertNull(r.outcome());
        assertNull(r.agent());
        assertEquals(0, model.nextStepCalls);
        Result<RecommendationList> blank = facade().recommend("   ");
        assertNull(blank.agent());
        assertEquals("Please describe what you want.", blank.errors().get(0));
    }
}
