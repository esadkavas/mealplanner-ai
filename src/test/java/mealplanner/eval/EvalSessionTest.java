package mealplanner.eval;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import mealplanner.Fixtures;
import mealplanner.agent.AgentCoordinator;
import mealplanner.agent.InputDeadline;
import mealplanner.agent.LLMException;
import mealplanner.agent.ScriptedLLM;
import mealplanner.agent.ToolRegistry;
import mealplanner.domain.AppState;
import mealplanner.domain.MealSlot;
import mealplanner.domain.Recipe;
import mealplanner.facade.PlannerFacade;
import mealplanner.service.ProfileInput;

public class EvalSessionTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CONFIRMATION = "Reply 'yes' to save it or 'no' to discard it.";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-07T16:00:00Z"), ZoneOffset.UTC);
    private static final String CASE_PLAN_REQUEST = "Plan three dinners for two people. Use three different recipes. "
            + "Show me the plan as a preview and do not save it yet.";
    private static final String GARBLED_DATE_ROUTE = """
            {"operation":"create_plan","parameters":{"days":3,"slots":["dinner"],"servings":2,"noRepeat":true,
            "startDate":"}}```[instruction]Refining the JSON output requirements. Ensure valid, parseable format as requested. Let's make sure the JSON format strictly matches the schema. `startDate` should be omitted or null if not given. The prompt specifies: ","wishes":""}}
            """;
    private static final String VALID_PLAN_ROUTE = """
            {"operation":"create_plan","parameters":{"days":3,"slots":["dinner"],"servings":2,"noRepeat":true}}
            """;

    private final Fixtures fixtures = new Fixtures();
    private final Fixtures.MemoryStore store = new Fixtures.MemoryStore();
    private final ScriptedLLM router = new ScriptedLLM();
    private final ScriptedLLM agent = new ScriptedLLM();
    private final PlannerFacade facade = new PlannerFacade(fixtures.seedState(), store, fixtures.validator,
            fixtures.recipes, fixtures.plans, fixtures.shopping,
            new AgentCoordinator(agent, new ToolRegistry(fixtures.recipes, fixtures.plans, fixtures.validator),
                    Duration.ofSeconds(5)), null);
    private final EvalSession session = new EvalSession(facade, router, CLOCK, Duration.ofSeconds(5));

    @Test
    public void protocolEmitsOnlyFlushedJsonWithMatchingIdsAndKeepsState() throws Exception {
        route("update_pantry", """
                "action":"set","ingredientId":"lentils","quantity":"100"
                """);
        route("show_pantry", "");
        route("show_pantry", "");
        String input = String.join("\n",
                request("α", "Add 100 g of lentils", false),
                request("2", "What is in my pantry?", true),
                request("3", "yes, save it", false),
                request("4", "Show my pantry now", false)) + "\n";
        StringWriter output = new StringWriter();
        int[] flushes = {0};
        try (PrintWriter writer = new PrintWriter(output) {
            @Override public void flush() {
                super.flush();
                flushes[0]++;
            }
        }) {
            EvalMain.serve(new BufferedReader(new StringReader(input)), writer, session);
        }
        List<String> lines = output.toString().lines().toList();
        assertEquals(4, lines.size());
        assertTrue(flushes[0] >= 4);
        String[] ids = {"α", "2", "3", "4"};
        for (int i = 0; i < ids.length; i++) {
            JsonNode reply = JSON.readTree(lines.get(i));
            assertEquals(3, reply.size());
            assertEquals(ids[i], reply.get("id").textValue());
            assertTrue(reply.get("output").isTextual());
            assertTrue(reply.get("telemetry_export_ok").isBoolean());
            assertFalse(reply.get("telemetry_export_ok").booleanValue());
        }
        assertTrue(lines.get(0).contains(CONFIRMATION));
        assertTrue(lines.get(1).contains("The pantry is empty."));
        assertTrue(lines.get(2).contains("Changes saved."));
        assertTrue(lines.get(3).contains("100"));
        assertEquals(3, router.finishCalls);
        assertEquals(0, router.nextStepCalls);
        assertEquals(1, store.saves);
    }

    @Test
    public void preferenceAndPantryUpdatesWaitForConfirmation() throws Exception {
        route("show_preferences", "");
        route("update_preferences", "\"diet\":\"vegan\"");
        route("update_preferences", "\"servings\":3");
        route("update_pantry", "\"action\":\"set\",\"ingredientId\":\"rice\",\"quantity\":\"25\"");
        route("update_pantry", "\"action\":\"remove\",\"ingredientId\":\"rice\"");

        assertTrue(answer("Show preferences").contains("unrestricted"));
        assertTrue(answer("Go vegan").contains(CONFIRMATION));
        assertEquals(0, store.saves);
        assertTrue(answer("no, discard it").contains("Preview discarded."));
        assertEquals("unrestricted", facade.snapshot().getProfile().diet().label());
        assertTrue(answer("Use 3 servings").contains(CONFIRMATION));
        assertTrue(answer("yes").contains("Changes saved."));
        assertEquals(3, facade.snapshot().getProfile().householdServings());
        assertTrue(answer("Set rice to 25 g").contains(CONFIRMATION));
        answer("save it");
        assertTrue(answer("Remove rice").contains(CONFIRMATION));
        assertTrue(facade.snapshot().getPantry().containsKey("rice"));
        answer("yes");
        assertFalse(facade.snapshot().getPantry().containsKey("rice"));
        assertEquals(3, store.saves);
        assertEquals(5, router.finishCalls);
    }

    @Test
    public void routesPlansAndFollowupsAndCanDeclineARealProposal() throws Exception {
        route("create_plan", """
                "startDate":"2026-12-08","days":2,"slots":["dinner"],
                "servings":2,"noRepeat":true,"wishes":""
                """);
        route("show_plan", "\"planId\":\"P01\"");
        route("shopping_list", "\"planId\":\"P01\"");
        route("revise_plan", "\"planId\":\"P01\",\"request\":\"Replace the 2026-12-09 dinner with tacos\"");
        String entries = "[" + entry(1, "Red Lentil Soup") + "," + entry(2, "Chickpea Coconut Curry") + "]";
        agent.tool("searchRecipes", "{}").ready().finalJson(planDraft("entries", entries));
        agent.tool("readPlan", "{\"planId\":\"P01\"}").tool("searchRecipes", "{}").ready()
                .finalJson(planDraft("replacements", "[" + entry(2, "Black Bean Tacos") + "]"));

        String preview = answer("Plan two dinners");
        assertTrue(preview, preview.contains("Red Lentil Soup") && preview.contains("searchRecipes"));
        assertTrue(preview.contains(CONFIRMATION));
        assertTrue(facade.snapshot().getPlans().isEmpty());
        assertTrue(answer("yes, save it").contains("P01"));
        assertTrue(answer("Show that plan").contains("Chickpea Coconut Curry"));
        assertTrue(answer("Make its shopping list").contains("lentils"));
        String revision = answer("Replace the second dinner");
        assertTrue(revision, revision.contains("Black Bean Tacos") && revision.contains("readPlan"));
        assertTrue(revision.contains(CONFIRMATION));
        answer("no, discard it");
        assertEquals(1, facade.snapshot().getPlans().size());
        assertEquals(1, store.saves);
        assertEquals(4, router.finishCalls);
        JsonNode context = JSON.readTree(router.seenFinishContexts.getLast().taskPrompt());
        assertEquals("2026-12-07", context.path("today").textValue());
        assertEquals("Replace the second dinner", context.path("currentMessage").textValue());
        assertEquals("P01", context.path("savedPlans").get(0).path("id").textValue());
        assertTrue(context.path("savedPlans").get(0).path("meals").toString().contains("2026-12-09 Dinner"));
        assertEquals(4, context.path("recentTurns").size());
        assertEquals("Plan two dinners", context.path("recentTurns").get(0).path("user").textValue());
    }

    @Test
    public void routesRecipesRecommendationsAndSubstitution() throws Exception {
        route("list_recipes", "");
        route("search_recipes", "\"ingredientIds\":[\"lentils\"],\"maxMinutes\":40,\"pantryOnly\":false");
        route("recommend", "\"request\":\"Something with lentils\",\"wishes\":\"under 30 minutes\",\"planId\":90");
        route("substitute", "\"recipeId\":\"" + alias("Fluffy Pancakes") + "\","
                + "\"ingredientId\":\"milk\",\"request\":\"Use oat milk\"");
        agent.tool("searchRecipes", "{\"ingredientIds\":[\"lentils\"]}").ready().finalJson("""
                {"status":"OK","message":"","appliedConstraints":{"maxMinutes":0,
                "mustIncludeIngredientIds":["lentils"],"avoidIngredientIds":[]},
                "recommendations":[{"recipeId":"%s","reason":"It uses lentils."}]}
                """.formatted(alias("Red Lentil Soup")));
        agent.tool("listIngredients", "{\"query\":\"milk\"}").ready().finalJson("""
                {"status":"OK","message":"","replacementIngredientId":"oat-milk","quantity":300,
                "stepChanges":[{"stepNumber":1,"newText":"Whisk the flour, oat milk, eggs and half the melted butter into a batter."}],
                "explanation":"Oat milk works 1:1."}
                """);

        assertTrue(answer("List recipes").contains("Fluffy Pancakes"));
        assertTrue(answer("Search for lentil recipes").contains("Red Lentil Soup"));
        String recommendation = answer("Recommend something with lentils");
        assertTrue(recommendation, recommendation.contains("Red Lentil Soup") && recommendation.contains("searchRecipes"));
        assertTrue(agent.seenContexts.getFirst().taskPrompt().contains("Something with lentils under 30 minutes"));
        String substitution = answer("Substitute oat milk in the pancakes");
        assertTrue(substitution, substitution.contains("listIngredients") && substitution.contains(CONFIRMATION));
        assertEquals(21, facade.snapshot().getRecipes().size());
        assertTrue(answer("yes").contains("Changes saved."));
        assertEquals(22, facade.snapshot().getRecipes().size());
    }

    @Test
    public void malformedMissingAndInvalidRoutingFieldsCannotMutateState() throws Exception {
        router.finalJson("not JSON").finalJson("[]").finalJson("{}");
        route("update_pantry", "\"action\":\"set\",\"ingredientId\":\"rice\"");
        route("show_pantry", "\"quantity\":\"500\"");
        route("substitute", "\"recipeId\":\"R99\",\"ingredientId\":\"milk\",\"request\":\"Use oat milk\"");
        route("create_plan", "\"startDate\":\"2026-12-08\",\"days\":8,\"slots\":[\"dinner\"],"
                + "\"servings\":2,\"noRepeat\":false");
        route("create_plan", "\"startDate\":\"2026-02-30\"");
        for (String expected : List.of("rephrase", "clarify", "clarify", "quantity", "pantry is empty",
                "No recipe", "between 1 and 7", "YYYY-MM-DD")) {
            String answer = answer("Handle the request");
            assertTrue(answer, answer.contains(expected));
            assertTrue(answer, answer.contains("Nothing was saved."));
            assertFalse(answer.contains(CONFIRMATION));
        }
        assertEquals(0, store.saves);
        assertEquals(0, agent.nextStepCalls);
        assertEquals(8, router.finishCalls);
    }

    @Test
    public void replaysTheSevenRealGeminiRoutesInOneSession() {
        router.finalJson("""
                {
                  "operation": "search_recipes",
                  "text": "vegetarian dish with lentils and spinach",
                  "wishes": "vegetarian"
                }
                """).finalJson("""
                {
                  "operation": "create_plan",
                  "startDate": "2026-12-08",
                  "wishes": "Vegetarian"
                }
                """).finalJson("""
                {
                  "operation": "confirm_pending"
                }
                """).finalJson("""
                {
                  "operation": "unsupported",
                  "message": "I cannot modify plans when there is no active saved plan or pending preview."
                }
                """).finalJson("""
                {
                  "operation": "discard_pending"
                }
                """).finalJson("""
                {"operation":"clarify","message":"Which plan would you like a shopping list for?"}
                """).finalJson("""
                {
                  "operation": "unsupported",
                  "message": "I cannot write poems; I can only help with meal planning, recipes, preferences, and shopping lists."
                }
                """);
        scriptDinnerPlan(Collections.nCopies(7, "Red Lentil Soup"));

        assertTrue(answer("I have lentils and spinach. What vegetarian dish could I cook tonight?")
                .contains("No eligible recipe matches"));
        String preview = answer("Plan dinners for the next 3 days, no repeats.");
        assertTrue(preview, preview.contains("Defaults used: 7 days, dinner, household servings (2), repeats allowed."));
        assertTrue(preview, preview.contains(CONFIRMATION));
        assertFalse(preview.contains("(tomorrow)"));
        assertTrue(agent.seenContexts.getFirst().taskPrompt().contains("Vegetarian"));
        assertTrue(answer("Looks good, save it.").contains("Changes saved."));
        assertEquals(7, facade.snapshot().findPlan("P01").orElseThrow().getDays());
        assertTrue(answer("Replace the second dinner with something that has chickpeas.")
                .contains("Which saved plan should I use?"));
        assertTrue(answer("Actually no, keep the original plan.").contains("There is no preview waiting."));
        assertTrue(answer("Make a shopping list for that plan.").contains("Which plan would you like a shopping list for?"));
        assertTrue(answer("Write me a poem about pasta.").contains("I cannot write poems;"));
        assertEquals(7, router.finishCalls);
        assertEquals(1, agent.finishCalls);
        assertEquals(1, store.saves);
    }

    @Test
    public void omittedPlanFieldsUseTomorrowAndTheCurrentHouseholdDefaults() {
        assertTrue(facade.updateProfile(new ProfileInput("unrestricted", List.of(), "4", "120"))
                .isSuccess());
        route("create_plan", "");
        scriptDinnerPlan(Collections.nCopies(7, "Red Lentil Soup"));

        String preview = answer("Make a meal plan.");
        assertTrue(preview, preview.contains("Defaults used: start date 2026-12-08 (tomorrow), 7 days, dinner, "
                + "household servings (4), repeats allowed."));
        assertTrue(facade.snapshot().getPlans().isEmpty());
        assertTrue(answer("yes").contains("Changes saved."));
        var plan = facade.snapshot().findPlan("P01").orElseThrow();
        assertEquals(LocalDate.of(2026, 12, 8), plan.getStartDate());
        assertEquals(7, plan.getDays());
        assertFalse(plan.isNoRepeat());
        assertEquals(4, plan.getMeals().getFirst().getServings());
    }

    @Test
    public void statedThreeDaysAndNoRepeatAreUsedInThePreview() {
        route("create_plan", """
                "days":3,"noRepeat":true,"slots":["dinner"],"ignoredField":42
                """);
        scriptDinnerPlan(List.of("Red Lentil Soup", "Chickpea Coconut Curry", "Black Bean Tacos"));

        String preview = answer("Plan dinners for the next 3 days, no repeats.");
        assertTrue(preview, preview.contains("3 day(s), 2 serving(s) per meal, no repeats"));
        assertTrue(preview, preview.contains("Defaults used: start date 2026-12-08 (tomorrow), household servings (2)."));
        assertTrue(preview, preview.contains("Day 3"));
        assertFalse(preview.contains("Day 4"));
        assertTrue(preview, preview.contains(CONFIRMATION));
    }

    @Test
    public void planOperationsWithNoSavedPlanOfferToCreateOneBeforeCallingTheAgent() {
        route("revise_plan", "\"planId\":\"P01\",\"request\":\"Change dinner\"");
        route("show_plan", "");
        route("shopping_list", "\"planId\":\"P01\"");
        route("unsupported", "\"message\":\"I cannot modify plans when there is no active saved plan or pending preview.\"");
        route("clarify", "\"message\":\"Which plan would you like a shopping list for?\"");
        for (int i = 0; i < 5; i++) {
            assertTrue(answer("Work on my plan").contains("There is no saved plan yet. Would you like to create one?"));
        }
        assertEquals(0, agent.nextStepCalls);
        assertEquals(0, store.saves);
    }

    @Test
    public void blankStartDateUsesTomorrowInTheTypedLunchPlan() {
        router.finalJson("""
                {"operation":"create_plan","parameters":{
                "days":4,"slots":["lunch"],"servings":null,"noRepeat":true,"startDate":"","wishes":"   "}}
                """);
        List<String> titles = List.of("Red Lentil Soup", "Chickpea Coconut Curry", "Black Bean Tacos",
                "Spinach Mushroom Pasta");
        List<String> entries = new ArrayList<>();
        for (int i = 0; i < titles.size(); i++) {
            entries.add(entry(i + 1, titles.get(i)).replace("DINNER", "LUNCH"));
        }
        agent.tool("searchRecipes", "{}").ready().finalJson(planDraft("entries", "[" + String.join(",", entries) + "]"));

        String preview = answer("Set up lunches for the next 4 days and do not repeat any dish.");
        assertTrue(preview, preview.contains("starts 2026-12-08, 4 day(s), 2 serving(s) per meal, no repeats"));
        assertTrue(preview, preview.contains("Defaults used: start date 2026-12-08 (tomorrow), household servings (2)."));
        assertTrue(preview, preview.contains("Lunch"));
        assertTrue(preview, preview.contains(CONFIRMATION));
    }

    @Test
    public void blankOptionalStringsUseTheirNormalFallbacks() {
        route("search_recipes", "\"text\":\"   \",\"wishes\":\" \"");
        route("unsupported", "\"message\":\"  \"");
        route("update_preferences", "\"diet\":\" \",\"servings\":3");
        route("update_preferences", "\"diet\":\" \"");

        assertTrue(answer("Search for recipes").contains("Red Lentil Soup"));
        assertTrue(answer("Print a novel").contains("outside MealPlanner's supported operations"));
        String preview = answer("Set household servings to three");
        assertTrue(preview, preview.contains("unrestricted") && preview.contains(CONFIRMATION));
        assertTrue(answer("yes").contains("Changes saved."));
        assertEquals(3, facade.snapshot().getProfile().householdServings());
        assertTrue(answer("Update preferences").contains("which preference to change"));
        assertEquals(1, store.saves);
    }

    @Test
    public void case04RevisesPendingPlanAndSavesOnlyTheRevisedSecondDinner() throws Exception {
        route("create_plan", "\"days\":3,\"slots\":[\"dinner\"],\"servings\":2,\"noRepeat\":true");
        router.finalJson("""
                {"operation":"revise_plan","parameters":{"planId":"","request":"Change the second dinner to a vegetarian option."}}
                """);
        router.finalJson("""
                {"operation":"confirm_pending","parameters":{}}
                """);
        scriptDinnerPlan(List.of("Red Lentil Soup", "Chicken Rice Bowl", "Black Bean Tacos"));
        String replacement = "[" + entry(2, "Chickpea Coconut Curry") + "]";
        agent.tool("readPlan", "{\"planId\":\"P01\"}").tool("searchRecipes", "{\"text\":\"curry\"}")
                .tool("checkPlan", "{\"entries\":" + replacement + "}").ready()
                .finalJson(planDraft("replacements", replacement));

        String initial = answer("Plan three dinners for two, no repeats.");
        assertTrue(initial, initial.contains("Chicken Rice Bowl") && initial.contains(CONFIRMATION));
        assertTrue(facade.snapshot().getPlans().isEmpty());
        String revised = answer("I'd like to change the second dinner to a vegetarian option. Show me the revised preview.");
        assertTrue(revised, revised.contains("Day 2 Dinner: Chicken Rice Bowl  ->  Chickpea Coconut Curry"));
        assertTrue(revised, revised.contains("readPlan") && revised.contains("checkPlan"));
        assertTrue(revised.contains(CONFIRMATION));
        assertFalse(revised.contains("There is no saved plan"));
        assertEquals(0, store.saves);
        assertTrue(facade.snapshot().getPlans().isEmpty());

        assertTrue(answer("Save the revised plan.").contains("Saved plan P01"));
        assertEquals(1, store.saves);
        assertEquals(1, store.saved.getPlans().size());
        var plan = store.saved.findPlan("P01").orElseThrow();
        assertEquals(List.of("Red Lentil Soup", "Chickpea Coconut Curry", "Black Bean Tacos"),
                plan.getMeals().stream().map(meal -> meal.getRecipeSnapshot().getTitle()).toList());
        assertEquals(LocalDate.of(2026, 12, 8), plan.getStartDate());
        assertEquals(3, plan.getDays());
        assertEquals(Set.of(MealSlot.DINNER), plan.getSlots());
        assertTrue(plan.getMeals().stream().allMatch(meal -> meal.getServings() == 2));
        assertTrue(plan.isNoRepeat());
        assertNull(plan.getDerivedFrom());
        JsonNode routing = JSON.readTree(router.seenFinishContexts.get(1).taskPrompt());
        assertTrue(routing.path("savedPlans").isEmpty());
        assertTrue(routing.path("pendingPlan").path("meals").get(1).asText().contains("Chicken Rice Bowl"));
    }

    @Test
    public void pendingPlanReplyExplainsItIsUnsavedInsteadOfOfferingToCreateAnother() {
        route("create_plan", "\"days\":1");
        route("shopping_list", "");
        route("clarify", "\"message\":\"Which plan would you like a shopping list for?\"");
        scriptDinnerPlan(List.of("Red Lentil Soup"));
        answer("Plan one dinner.");

        for (int i = 0; i < 2; i++) {
            String reply = answer("Make a shopping list for the preview.");
            assertTrue(reply, reply.contains("still an unsaved preview"));
            assertTrue(reply.contains(CONFIRMATION));
            assertFalse(reply.contains("There is no saved plan"));
        }
        assertEquals(0, store.saves);
    }

    @Test
    public void previewRevisionExplainsWhenTheRequestedMealAlreadyQualifies() {
        route("create_plan", "\"days\":2");
        route("revise_plan", "\"request\":\"Change the second dinner to a vegetarian option.\"");
        scriptDinnerPlan(List.of("Red Lentil Soup", "Chickpea Coconut Curry"));
        agent.tool("readPlan", "{\"planId\":\"P01\"}").tool("searchRecipes", "{}").ready().finalJson("""
                {"status":"OK","message":"","explanation":"The second dinner is already vegetarian because it is chickpea curry.",
                "replacements":[]}
                """);
        answer("Plan two dinners.");
        String reply = answer("Make the second dinner vegetarian.");
        assertTrue(reply, reply.contains("No meals changed. The second dinner is already vegetarian"));
        assertFalse(reply.contains("Changed meals:"));
        assertTrue(reply.contains(CONFIRMATION));
        assertEquals(0, store.saves);
    }

    @Test
    public void confirmationCannotSaveOriginalAfterAnUnsuccessfulPendingRevision() {
        route("create_plan", "\"days\":2");
        route("revise_plan", "\"request\":\"Change the second dinner to a vegetarian option.\"");
        route("confirm_pending", "");
        scriptDinnerPlan(List.of("Red Lentil Soup", "Chicken Rice Bowl"));
        agent.tool("searchRecipes", "{}").ready().finalJson("""
                {"status":"OK","message":"","explanation":"","replacements":[]}
                """);
        answer("Plan two dinners.");

        String reply = answer("Make the second dinner vegetarian.");
        assertTrue(reply, reply.contains("did not explain why"));
        assertFalse(reply.contains(CONFIRMATION));
        String confirm = answer("Save the revised plan.");
        assertTrue(confirm, confirm.contains("The requested revision has not been applied."));
        assertTrue(confirm.contains("Ask to retry the revision"));
        assertTrue(facade.snapshot().getPlans().isEmpty());
        assertEquals(0, store.saves);
    }

    @Test
    public void repairsTheGarbledCase04DateOnceAndPreviewsWithTheDefault() {
        router.finalJson(GARBLED_DATE_ROUTE).finalJson(VALID_PLAN_ROUTE);
        scriptThreeDinners();

        String reply = repairSession().answer(CASE_PLAN_REQUEST).text();

        assertTrue(reply, reply.contains("starts 2026-12-08, 3 day(s)"));
        assertTrue(reply, reply.contains("Defaults used: start date 2026-12-08 (tomorrow)."));
        assertTrue(reply, reply.contains("Nothing was saved."));
        assertTrue(reply, reply.contains(CONFIRMATION));
        assertTrue(facade.snapshot().getPlans().isEmpty());
        assertEquals(0, store.saves);
        assertEquals(2, router.finishCalls);
        var requests = router.seenFinishContexts;
        assertEquals(requests.get(0).taskPrompt(), requests.get(1).taskPrompt());
        assertTrue(requests.get(1).systemPrompt().contains("startDate must be a real YYYY-MM-DD date"));
        assertFalse(requests.get(1).systemPrompt().contains("Refining the JSON output requirements"));
        assertEquals(1, agent.finishCalls);
    }

    @Test
    public void garbledDateTwiceKeepsTheOriginalClarification() {
        router.finalJson(GARBLED_DATE_ROUTE).finalJson(GARBLED_DATE_ROUTE);

        String reply = repairSession().answer(CASE_PLAN_REQUEST).text();

        assertEquals("Please specify the plan start date in YYYY-MM-DD format.\n\nNothing was saved.", reply);
        assertEquals(2, router.finishCalls);
        assertEquals(0, agent.nextStepCalls);
    }

    @Test
    public void validPlanRouteUsesOnlyOneCall() {
        router.finalJson(VALID_PLAN_ROUTE);
        scriptThreeDinners();

        assertTrue(repairSession().answer(CASE_PLAN_REQUEST).text().contains(CONFIRMATION));
        assertEquals(1, router.finishCalls);
    }

    @Test
    public void anInputWithLessThanTenSecondsLeftDoesNotRepairTheDate() {
        router.finalJson(GARBLED_DATE_ROUTE).finalJson(VALID_PLAN_ROUTE);
        try (var ignored = InputDeadline.open(Instant.now().plusSeconds(4))) {
            String reply = repairSession().answer(CASE_PLAN_REQUEST).text();
            assertEquals("Please specify the plan start date in YYYY-MM-DD format.\n\nNothing was saved.", reply);
        }
        assertEquals(1, router.finishCalls);
        assertEquals(0, agent.nextStepCalls);
    }

    @Test
    public void namedDatePassesThroughUnchangedWithOneRoutingCall() {
        router.finalJson("""
                {"operation":"create_plan","parameters":{"days":3,"slots":["dinner"],
                "servings":2,"noRepeat":true,"startDate":"2026-12-10"}}
                """);
        scriptThreeDinners();

        String reply = repairSession().answer("Plan three different dinners for two starting 2026-12-10.").text();

        assertTrue(reply, reply.contains("starts 2026-12-10, 3 day(s)"));
        assertFalse(reply.contains("Defaults used"));
        assertEquals(1, router.finishCalls);
        assertEquals(0, store.saves);
    }

    @Test
    public void repairsBothMalformedJsonAndAnUnknownOperation() {
        for (String invalid : List.of("not JSON", "{\"operation\":\"unknown\"}")) {
            router.finalJson(invalid);
            route("show_pantry", "");
            String reply = repairSession().answer("Show my pantry.").text();
            assertTrue(reply, reply.contains("The pantry is empty"));
            assertTrue(router.seenFinishContexts.getLast().systemPrompt()
                    .contains("Return a JSON object with a supported operation"));
        }
        assertEquals(4, router.finishCalls);
        assertEquals(0, agent.nextStepCalls);
    }

    private EvalSession repairSession() {
        return new EvalSession(facade, router, CLOCK, Duration.ofSeconds(20));
    }

    private void scriptThreeDinners() {
        scriptDinnerPlan(List.of("Red Lentil Soup", "Chickpea Coconut Curry", "Black Bean Tacos"));
    }

    private void scriptDinnerPlan(List<String> titles) {
        List<String> entries = new ArrayList<>();
        for (int day = 1; day <= titles.size(); day++) {
            entries.add(entry(day, titles.get(day - 1)));
        }
        agent.tool("searchRecipes", "{}").ready().finalJson(planDraft("entries", "[" + String.join(",", entries) + "]"));
    }

    @Test
    public void unsupportedReplyIncludesTheReasonAndAvailableOperations() {
        route("unsupported", "\"message\":\"I cannot generate poems.\"");
        route("clarify", "\"message\":\"Which ingredient do you mean?\"");

        String unsupported = answer("Write a poem");
        assertTrue(unsupported.contains("I cannot generate poems."));
        for (String capability : List.of("recommend recipes", "create or revise meal plans", "substitutions",
                "preferences", "pantry", "list or search recipes", "shopping list")) {
            assertTrue(unsupported, unsupported.contains(capability));
        }
        assertTrue(answer("Change it").contains("Which ingredient do you mean?"));
    }

    @Test
    public void routesFreeFormConfirmationAndDiscardOnlyForPendingPreviews() throws Exception {
        route("confirm_pending", "");
        route("discard_pending", "");
        route("update_preferences", "\"diet\":\"vegan\"");
        route("confirm_pending", "");
        route("update_pantry", "\"action\":\"set\",\"ingredientId\":\"rice\",\"quantity\":\"25\"");
        route("discard_pending", "");

        assertTrue(answer("Sure, go ahead and save it").contains("There is no preview waiting."));
        assertTrue(answer("Let's scrap that").contains("There is no preview waiting."));
        assertEquals(0, store.saves);
        assertTrue(answer("Go vegan").contains(CONFIRMATION));
        assertEquals(0, store.saves);
        assertTrue(answer("Looks good, keep it").contains("Changes saved."));
        assertEquals("vegan", facade.snapshot().getProfile().diet().label());
        assertTrue(answer("Put 25 g of rice in the pantry").contains(CONFIRMATION));
        assertTrue(answer("Actually, let's forget that change").contains("Preview discarded."));
        assertTrue(facade.snapshot().getPantry().isEmpty());
        assertEquals(1, store.saves);
        assertEquals(6, router.finishCalls);
        assertFalse(JSON.readTree(router.seenFinishContexts.get(0).taskPrompt()).path("pendingPreview").asBoolean());
        assertTrue(JSON.readTree(router.seenFinishContexts.get(3).taskPrompt()).path("pendingPreview").asBoolean());
        assertTrue(JSON.readTree(router.seenFinishContexts.get(5).taskPrompt()).path("pendingPreview").asBoolean());
    }

    @Test
    public void agentProviderFailureReturnsErrorAndTraceBeforeNextInput() throws Exception {
        route("recommend", "\"request\":\"Dinner\"");
        route("show_pantry", "");
        agent.tool("readPantry", "{}").providerError(LLMException.Kind.UNAVAILABLE, "Gemini is unavailable.");
        String result = failedTurnThenPantry();
        assertTrue(result, result.contains("Error: Gemini is unavailable."));
        assertTrue(result, result.contains("AI agent steps:") && result.contains("readPantry"));
    }

    @Test
    public void noRetrievalReturnsErrorAndTraceBeforeNextInput() throws Exception {
        route("recommend", "\"request\":\"Dinner\"");
        route("show_pantry", "");
        String result = failedTurnThenPantry();
        assertTrue(result, result.contains("without retrieving any candidates"));
        assertTrue(result, result.contains("AI agent steps:") && result.contains("searchRecipes"));
        assertEquals(AgentCoordinator.MAX_NEXT_STEPS, agent.nextStepCalls);
    }

    @Test
    public void routerProviderFailureReturnsErrorAndKeepsSessionAndPendingPreview() throws Exception {
        route("update_pantry", "\"action\":\"set\",\"ingredientId\":\"rice\",\"quantity\":\"25\"");
        router.finishError(LLMException.Kind.TIMEOUT, "The AI provider did not answer within 15 seconds.");
        route("show_pantry", "");

        List<JsonNode> replies = protocolReplies(
                request("preview", "Add 25 g of rice", false),
                request("failed", "Tell me what I should cook", false),
                request("confirm", "yes, save it", false),
                request("read", "Show my pantry", false));
        assertEquals(4, replies.size());
        String error = replies.get(1).path("output").asText();
        assertEquals("failed", replies.get(1).path("id").asText());
        assertTrue(error, error.contains("Error: The AI provider did not answer within 15 seconds."));
        assertTrue(error, error.contains("Nothing was saved.") && error.contains(CONFIRMATION));
        assertTrue(replies.get(2).path("output").asText().contains("Changes saved."));
        assertTrue(replies.get(3).path("output").asText().contains("25"));
        assertEquals(1, store.saves);
        assertEquals(3, router.finishCalls);
    }

    @Test
    public void invalidInputJsonStillFailsTheProtocol() {
        StringWriter output = new StringWriter();
        assertThrows(IOException.class, () -> EvalMain.serve(
                new BufferedReader(new StringReader("invalid-json")), new PrintWriter(output), session));
        assertEquals("", output.toString());
    }

    private String failedTurnThenPantry() throws Exception {
        List<JsonNode> replies = protocolReplies(
                request("failed", "Recommend dinner", false), request("next", "Show my pantry", false));
        assertEquals(2, replies.size());
        assertEquals("failed", replies.get(0).path("id").asText());
        assertEquals("next", replies.get(1).path("id").asText());
        assertTrue(replies.get(1).path("output").asText().contains("The pantry is empty."));
        String error = replies.get(0).path("output").asText();
        assertTrue(error, error.contains("Nothing was saved."));
        assertEquals(0, store.saves);
        return error;
    }

    private List<JsonNode> protocolReplies(String... requests) throws IOException {
        StringWriter output = new StringWriter();
        EvalMain.serve(new BufferedReader(new StringReader(String.join("\n", requests))), new PrintWriter(output), session);
        List<JsonNode> replies = new ArrayList<>();
        for (String line : output.toString().lines().toList()) {
            replies.add(JSON.readTree(line));
        }
        return replies;
    }

    private String answer(String message) {
        return session.answer(message).text();
    }

    private void route(String operation, String fields) {
        router.finalJson("{\"operation\":\"" + operation + "\"" + (fields.isBlank() ? "" : "," + fields) + "}");
    }

    private String request(String id, String message, boolean invalidTrace) {
        var request = JSON.createObjectNode().put("id", id).put("input", message);
        var settings = request.putObject("otlp");
        if (invalidTrace) {
            settings.put("OTEL_EXPORTER_OTLP_TRACES_PROTOCOL", "unsupported");
        }
        return request.toString();
    }

    private String alias(String title) {
        AppState state = facade.snapshot();
        Recipe recipe = state.getRecipes().values().stream().filter(item -> item.getTitle().equals(title))
                .findFirst().orElseThrow();
        return state.recipeAlias(recipe.getId());
    }

    private String entry(int day, String title) {
        return "{\"day\":" + day + ",\"slot\":\"DINNER\",\"recipeId\":\"" + alias(title) + "\"}";
    }

    private static String planDraft(String field, String entries) {
        return "{\"status\":\"OK\",\"message\":\"\",\"explanation\":\"\",\"" + field + "\":" + entries + "}";
    }
}
