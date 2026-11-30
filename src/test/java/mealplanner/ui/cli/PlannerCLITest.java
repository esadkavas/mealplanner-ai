package mealplanner.ui.cli;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import mealplanner.Fixtures;
import mealplanner.agent.AgentCoordinator;
import mealplanner.agent.ScriptedLLM;
import mealplanner.agent.ToolRegistry;
import mealplanner.facade.PlannerFacade;

/** Drives the CLI with scripted input against the real facade (and a scripted model for AI). */
public class PlannerCLITest {

    private final Fixtures f = new Fixtures();
    private final ScriptedLLM model = new ScriptedLLM();

    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    /** Runs the lines as a script; returns the output and stores the exit code in code[0]. */
    private String script(PlannerFacade facade, int[] code, String... lines) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        code[0] = new PlannerCLI(facade, null).runScript(
                new BufferedReader(new StringReader(String.join("\n", lines))), out, "test script");
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private String run(PlannerFacade facade, String... lines) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        new PlannerCLI(facade, null).run(new BufferedReader(new StringReader(String.join("\n", lines) + "\nquit\n")), out);
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private PlannerFacade facade() {
        return new PlannerFacade(f.seedState(), new Fixtures.MemoryStore(), f.validator, f.recipes, f.plans, f.shopping,
                new AgentCoordinator(model, new ToolRegistry(f.recipes, f.plans, f.validator), Duration.ofSeconds(30)), null);
    }

    @Test
    public void tokenizerKeepsQuotedText() {
        assertEquals(List.of("agent", "recommend", "--request", "Use my lentils, please"),
                PlannerCLI.tokenize("agent recommend --request \"Use my lentils, please\""));
    }

    @Test
    public void stage1ProfileAndPantryCommandsWork() {
        PlannerFacade facade = facade();
        String out = run(facade,
                "profile set --diet vegetarian --servings 2 --max-minutes 30 --exclude peanut",
                "pantry set --ingredient rice --quantity 500",
                "pantry set --ingredient rice --quantity -1",
                "profile set --diet keto");
        assertTrue(out.contains("Preferences saved."));
        assertTrue(out.contains("Pantry: Rice = 500 g."));
        assertTrue(out.contains("quantity: must not be negative."));
        assertTrue(out.contains("diet: 'keto' is not supported"));
        assertEquals(30, facade.snapshot().getProfile().maxMinutes());
    }

    @Test
    public void importPreviewAcceptAndSearch() {
        PlannerFacade facade = facade();
        String out = run(facade,
                "recipe import --file samples/lentil-soup.json",
                "accept",
                "recipe search --text soup --max-minutes 30",
                "recipe import --file samples/invalid-recipe.json",
                "recipe import --file samples/malformed-recipe.json");
        assertTrue(out.contains("PREVIEW (new recipe)"));
        assertTrue(out.contains("Saved recipe R22 'Lentil Spinach Soup'."));
        assertTrue(out.contains("R22  Lentil Spinach Soup"));
        assertTrue(out.contains("'dragon-fruit-powder' is not a known ingredient ID"));
        assertTrue(out.contains("Malformed recipe JSON"));
        assertEquals(22, facade.snapshot().getRecipes().size());
    }

    @Test
    public void scaleThenRejectSavesNothing() {
        PlannerFacade facade = facade();
        String out = run(facade, "recipe scale --id R01 --servings 5", "reject", "accept");
        assertTrue(out.contains("PREVIEW (scaled recipe variant)"));
        assertTrue(out.contains("Preview discarded; nothing was saved."));
        assertTrue(out.contains("There is no preview waiting."));
        assertEquals(21, facade.snapshot().getRecipes().size());
    }

    @Test
    public void agentPlanThenShoppingList() {
        PlannerFacade facade = facade();
        String entries = "[{\"day\":1,\"slot\":\"DINNER\",\"recipeId\":\"R01\"},{\"day\":2,\"slot\":\"DINNER\",\"recipeId\":\"R01\"}]";
        model.tool("searchRecipes", "{\"text\":\"lentil\"}").ready()
             .finalJson("{\"status\":\"OK\",\"message\":\"\",\"explanation\":\"Soup twice.\",\"entries\":" + entries + "}");
        String out = run(facade,
                "agent plan --start 2026-11-09 --days 2 --slots dinner --servings 2",
                "accept",
                "plan list",
                "shopping generate --plan P01");
        assertTrue(out, out.contains("Saved plan P01"));
        assertTrue(out.contains("AI agent steps:"));
        assertTrue(out.contains("Total ingredients required for P01"));
        assertTrue("2 dinners x 2 servings of a 4-serving soup = 250 g lentils", out.contains("Red lentils (lentils)"));
        assertTrue(out.contains("250 g"));
    }

    @Test
    public void unknownCommandsAndMissingOptionsAreExplained() {
        String out = run(facade(), "bake cake", "recipe scale --id R01", "agent recommend");
        assertTrue(out.contains("Unknown command 'bake'"));
        assertTrue(out.contains("--servings is required."));
        assertTrue(out.contains("--request is required."));
        assertFalse(out.contains("Exception"));
    }

    // ---- command files and piped input ----------------------------------------------------------------

    @Test
    public void scriptRunsEachLineSkipsCommentsAndEchoesCommands() {
        PlannerFacade facade = facade();
        int[] code = new int[1];
        String out = script(facade, code,
                "# preferences first",
                "",
                "profile set --diet vegetarian --servings 3 --max-minutes 30 --exclude none",
                "   pantry set --ingredient rice --quantity 500   ",
                "recipe search --ingredient rice");
        assertEquals(out, 0, code[0]);
        assertTrue(out.contains("running commands from test script"));
        assertTrue(out.contains("mealplanner> profile set --diet vegetarian --servings 3"));
        assertTrue(out.contains("mealplanner> pantry set --ingredient rice --quantity 500\n"));
        assertFalse(out.contains("preferences first"));
        assertTrue(out.contains("Script finished: 3 command(s), 0 with errors."));
        assertEquals(3, facade.snapshot().getProfile().householdServings());
    }

    @Test
    public void scriptExitCodeIsOneWhenACommandFails() {
        int[] code = new int[1];
        String out = script(facade(), code, "bake cake", "recipe scale --id R01", "recipe list");
        assertEquals(1, code[0]);
        assertTrue(out.contains("Unknown command 'bake'"));
        assertTrue(out.contains("--servings is required."));
        assertTrue(out.contains("Script finished: 3 command(s), 2 with errors."));
    }

    @Test
    public void scriptStopsAtQuitAndNeverSavesAnUnacceptedPreview() {
        PlannerFacade facade = facade();
        int[] code = new int[1];
        String out = script(facade, code, "recipe scale --id R01 --servings 8", "quit", "recipe list");
        assertEquals(0, code[0]);
        assertTrue(out.contains("PREVIEW (scaled recipe variant)"));
        assertTrue(out.contains("Unsaved preview discarded."));
        assertFalse(out.contains("mealplanner> recipe list"));
        assertTrue(out.contains("Script finished: 2 command(s), 0 with errors."));
        assertEquals(21, facade.snapshot().getRecipes().size());
    }

    @Test
    public void scriptRunsTheAgentAndSavesThePlanOnlyWhenAccepted() {
        PlannerFacade facade = facade();
        String entries = "[{\"day\":1,\"slot\":\"DINNER\",\"recipeId\":\"R01\"}]";
        model.tool("readPantry", "{}").tool("searchRecipes", "{\"text\":\"lentil\"}").ready()
             .finalJson("{\"status\":\"OK\",\"message\":\"\",\"explanation\":\"Soup.\",\"entries\":" + entries + "}");
        int[] code = new int[1];
        String out = script(facade, code,
                "agent plan --start 2026-11-23 --days 1 --slots dinner --servings 2",
                "accept",
                "shopping generate --plan P01");
        assertEquals(out, 0, code[0]);
        assertTrue(out.contains("AI agent steps:"));
        assertTrue(out.contains("readPantry"));
        assertTrue(out.contains("searchRecipes"));
        assertTrue(out.contains("Saved plan P01"));
        assertTrue(out.contains("Total ingredients required for P01"));
        assertEquals(1, facade.snapshot().getPlans().size());
    }

    @Test
    public void scriptFileStandardInputAndMissingFile() throws Exception {
        File file = temp.newFile("commands.txt");
        Files.writeString(file.toPath(), "# comment\nprofile show\npantry show\n", StandardCharsets.UTF_8);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        PlannerCLI cli = new PlannerCLI(facade(), null);

        assertEquals(0, cli.runScriptFile(file.getPath(), System.in, out));
        assertEquals(0, cli.runScriptFile("-",
                new ByteArrayInputStream("recipe list\n".getBytes(StandardCharsets.UTF_8)), out));
        assertEquals(2, cli.runScriptFile(new File(temp.getRoot(), "missing.txt").getPath(), System.in, out));

        String text = bytes.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("running commands from " + file.getPath()));
        assertTrue(text.contains("Script finished: 2 command(s), 0 with errors."));
        assertTrue(text.contains("running commands from standard input"));
        assertTrue(text.contains("mealplanner> recipe list"));
        assertTrue(text.contains("Error: script file not found:"));
    }

    @Test
    public void shippedBasicCommandFileRunsWithoutErrors() throws Exception {
        PlannerFacade facade = facade();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        int code = new PlannerCLI(facade, null).runScriptFile("samples/cli-basic.txt", System.in, out);
        String text = bytes.toString(StandardCharsets.UTF_8);
        assertEquals(text, 0, code);
        assertTrue(text.contains("Saved recipe R22 'Lentil Spinach Soup'."));
        assertEquals("21 seed recipes + imported soup + scaled variant", 23, facade.snapshot().getRecipes().size());
    }

    // ---- JSON output (--json) -------------------------------------------------------------------------

    private List<JsonNode> jsonScript(PlannerFacade facade, int[] code, String... lines) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        code[0] = new PlannerCLI(facade, null).json(true).runScript(
                new BufferedReader(new StringReader(String.join("\n", lines))), out, "test");
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> records = new java.util.ArrayList<>();
        for (String line : bytes.toString(StandardCharsets.UTF_8).split("\n")) {
            records.add(mapper.readTree(line));   // every output line must be one JSON object
        }
        return records;
    }

    @Test
    public void jsonModePrintsOneObjectPerCommandWithTheAgentsSteps() throws Exception {
        PlannerFacade facade = facade();
        String entries = "[{\"day\":1,\"slot\":\"DINNER\",\"recipeId\":\"R01\"}]";
        model.tool("searchRecipes", "{\"text\":\"lentil\"}").tool("checkPlan", "{\"entries\":" + entries + "}").ready()
             .finalJson("{\"status\":\"OK\",\"message\":\"\",\"explanation\":\"Soup.\",\"entries\":" + entries + "}");
        int[] code = new int[1];
        List<JsonNode> out = jsonScript(facade, code,
                "agent plan --start 2026-11-23 --days 1 --slots dinner --servings 2",
                "accept",
                "shopping generate --plan P01");

        assertEquals(0, code[0]);
        assertEquals(5, out.size());
        assertEquals("start", out.get(0).path("event").asText());
        JsonNode plan = out.get(1);
        assertTrue(plan.path("ok").asBoolean());
        assertEquals("COMPLETED", plan.at("/agent/outcome").asText());
        assertEquals("PLAN", plan.at("/agent/task").asText());
        assertEquals("searchRecipes", plan.at("/agent/toolsCalled/0").asText());
        assertEquals("lentil", plan.at("/agent/steps/0/arguments/text").asText());
        assertEquals("R01", plan.at("/agent/steps/0/recipeIds/0").asText());
        assertEquals("valid", plan.at("/agent/steps/1/summary").asText());
        assertEquals("OK", plan.at("/agent/draftStatus").asText());
        assertEquals("R01", plan.at("/proposal/plan/meals/0/recipeId").asText());
        assertEquals("DINNER", plan.at("/proposal/plan/meals/0/slot").asText());
        assertTrue("preview is pending, nothing saved yet", plan.at("/state/previewPending").asBoolean());
        assertEquals(0, plan.at("/state/plans").asInt());
        assertTrue(plan.path("text").asText().contains("AI agent steps:"));
        assertTrue(out.get(2).path("saved").asText().startsWith("Saved plan P01"));
        assertEquals(1, out.get(2).at("/state/plans").asInt());
        assertTrue(out.get(3).path("shopping").size() > 0);
        assertEquals("end", out.get(4).path("event").asText());
        assertEquals(3, out.get(4).path("commands").asInt());
        assertEquals(0, out.get(4).path("failed").asInt());
    }

    @Test
    public void jsonModeRecordsExactErrorsAndHowTheAgentEnded() throws Exception {
        model.tool("searchRecipes", "{}").ready().finalJson("{\"status\":\"NEEDS_CLARIFICATION\",\"message\":\"Which meal?\","
                + "\"appliedConstraints\":{\"maxMinutes\":0,\"mustIncludeIngredientIds\":[],\"avoidIngredientIds\":[]},"
                + "\"recommendations\":[]}");
        int[] code = new int[1];
        List<JsonNode> out = jsonScript(facade(), code,
                "agent recommend --request \"something\"",
                "bake cake",
                "recipe scale --id R01 --servings 8");

        assertEquals(1, code[0]);
        JsonNode declined = out.get(1);
        assertFalse(declined.path("ok").asBoolean());
        assertTrue(declined.at("/errors/0").asText().contains("Which meal?"));
        assertEquals("DECLINED", declined.at("/agent/outcome").asText());
        assertEquals("NEEDS_CLARIFICATION", declined.at("/agent/draftStatus").asText());
        assertEquals("Unknown command 'bake'. Type 'help'.", out.get(2).at("/errors/0").asText());
        JsonNode scaled = out.get(3);
        assertTrue(scaled.path("ok").asBoolean());
        assertTrue("no AI was involved", scaled.path("agent").isMissingNode());
        assertEquals("SCALE_RECIPE", scaled.at("/proposal/kind").asText());
        assertTrue(out.get(4).path("discardedPreview").asBoolean());
        assertEquals(2, out.get(4).path("failed").asInt());
    }
}
