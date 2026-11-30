package mealplanner.ui.cli;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import mealplanner.app.AppContext;
import mealplanner.domain.AppState;
import mealplanner.domain.Ingredient;
import mealplanner.domain.MealPlan;
import mealplanner.domain.MealSlot;
import mealplanner.domain.PlanRequest;
import mealplanner.domain.PreferenceProfile;
import mealplanner.domain.Recipe;
import mealplanner.facade.PlannerFacade;
import mealplanner.facade.Proposal;
import mealplanner.facade.Result;
import mealplanner.llm.LoggingLLMClient;
import mealplanner.service.PantryInput;
import mealplanner.ui.JsonOutput;
import mealplanner.service.ProfileInput;
import mealplanner.service.RecipeDocument;
import mealplanner.service.RecommendationList;
import mealplanner.service.SearchFilter;
import mealplanner.service.ShoppingList;
import mealplanner.ui.TextFormat;

/**
 * Interactive command session. Every command is parsed here and turned into one PlannerFacade
 * call; the CLI has no business rules of its own. A preview stays pending until "accept" saves it
 * or "reject" (or a newer preview) discards it.
 */
public class PlannerCLI {

    private final PlannerFacade facade;
    private final LoggingLLMClient llm;
    private PrintStream out;
    private Proposal pending;
    private int failures;
    private boolean json;
    private String sessionNote;
    /** JSON mode: structured parts of the command being run, and its errors (null outside a command). */
    private ObjectNode record;
    private List<String> commandErrors;

    public PlannerCLI(AppContext context) {
        this(context.facade(), context.llm());
    }

    public PlannerCLI(PlannerFacade facade, LoggingLLMClient llm) {
        this.facade = facade;
        this.llm = llm;
    }

    /**
     * JSON mode: every command prints exactly one JSON object on one line (command, ok, errors,
     * the agent's structured report when AI ran, structured results, saved-data counts and the
     * normal text output). Session start and end are JSON lines too. Used by scripts and tests.
     */
    public PlannerCLI json(boolean enabled) {
        this.json = enabled;
        return this;
    }

    /** A line shown at session start, e.g. that simulated tool faults are active (test mode). */
    public PlannerCLI sessionNote(String note) {
        this.sessionNote = note;
        return this;
    }

    public void run(BufferedReader in, PrintStream out) {
        this.out = out;
        if (json) {
            out.println(JsonOutput.line(sessionStart("interactive")));
        } else {
            out.println("MealPlanner CLI. Type 'help' for commands, 'quit' to exit.");
            out.println(aiLine());
            if (sessionNote != null) {
                out.println(sessionNote);
            }
        }
        while (true) {
            if (!json) {
                out.print("mealplanner> ");
            }
            out.flush();
            String line;
            try {
                line = in.readLine();
            } catch (IOException e) {
                break;
            }
            if (line == null) {
                break;
            }
            if (!execute(line)) {
                break;
            }
        }
        if (json) {
            ObjectNode end = JsonOutput.MAPPER.createObjectNode().put("event", "end")
                    .put("failed", failures).put("discardedPreview", pending != null);
            out.println(JsonOutput.line(end));
            return;
        }
        if (pending != null) {
            out.println("Unsaved preview discarded.");
        }
        out.println("Bye.");
    }

    /**
     * Runs commands read from a file or from piped standard input, one command per line, written
     * exactly as they would be typed in the interactive session. Blank lines and lines starting with
     * '#' are skipped, each command is echoed after the prompt so the output reads as a transcript,
     * and 'quit' ends the script early. A preview that is not accepted by a later 'accept' line is
     * discarded at the end, so a script never saves anything the user did not ask it to save.
     *
     * @return 0 when every command succeeded, 1 when at least one command reported an error
     */
    public int runScript(BufferedReader in, PrintStream out, String source) {
        this.out = out;
        failures = 0;
        int commands = 0;
        if (json) {
            out.println(JsonOutput.line(sessionStart(source)));
        } else {
            out.println("MealPlanner CLI - running commands from " + source);
            out.println(aiLine());
            if (sessionNote != null) {
                out.println(sessionNote);
            }
        }
        try {
            String line;
            while ((line = in.readLine()) != null) {
                String command = line.strip();
                if (command.isEmpty() || command.startsWith("#")) {
                    continue;
                }
                if (!json) {
                    out.println("mealplanner> " + command);
                }
                commands++;
                if (!execute(command)) {
                    break;
                }
            }
        } catch (IOException e) {
            fail("Error: could not read " + source + ": " + e.getMessage());
        }
        boolean discarded = pending != null;
        pending = null;
        if (json) {
            ObjectNode end = JsonOutput.MAPPER.createObjectNode().put("event", "end").put("commands", commands)
                    .put("failed", failures).put("discardedPreview", discarded);
            out.println(JsonOutput.line(end));
        } else {
            if (discarded) {
                out.println("Unsaved preview discarded.");
            }
            out.println("Script finished: " + commands + " command(s), " + failures + " with errors.");
        }
        return failures == 0 ? 0 : 1;
    }

    /**
     * Runs the script in {@code path}, or reads the commands from {@code stdin} when the path is "-".
     *
     * @return the result of {@link #runScript}, or 2 when the file cannot be opened
     */
    public int runScriptFile(String path, InputStream stdin, PrintStream out) {
        if ("-".equals(path)) {
            return runScript(new BufferedReader(new InputStreamReader(stdin, StandardCharsets.UTF_8)), out,
                    "standard input");
        }
        Path file = Path.of(path);
        try (BufferedReader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            return runScript(in, out, file.toString());
        } catch (NoSuchFileException e) {
            out.println("Error: script file not found: " + file.toAbsolutePath());
            return 2;
        } catch (IOException e) {
            out.println("Error: cannot read script file " + file + ": " + e.getMessage());
            return 2;
        }
    }

    private String aiLine() {
        return facade.aiUnavailableReason() == null
                ? "AI: " + facade.aiDescription() : "AI: unavailable - " + facade.aiUnavailableReason();
    }

    private ObjectNode sessionStart(String source) {
        ObjectNode start = JsonOutput.MAPPER.createObjectNode().put("event", "start").put("source", source);
        ObjectNode ai = start.putObject("ai");
        ai.put("available", facade.aiUnavailableReason() == null);
        ai.put("model", facade.aiUnavailableReason() == null ? facade.aiDescription() : null);
        ai.put("reason", facade.aiUnavailableReason());
        start.put("note", sessionNote);
        return start;
    }

    /** Prints a problem with the current command and counts it for the script exit code. */
    private void fail(String text) {
        failures++;
        out.println(text);
        if (commandErrors != null) {
            for (String line : text.split("\\R")) {
                commandErrors.add(line.startsWith("Error: ") ? line.substring(7) : line);
            }
        }
    }

    /** Prints a failed facade result (errors plus any agent steps) and records its exact errors. */
    private void failResult(Result<?> r) {
        failures++;
        out.println(TextFormat.errors(r));
        if (commandErrors != null) {
            commandErrors.addAll(r.errors());
        }
        recordAgent(r);
    }

    private void recordAgent(Result<?> r) {
        if (record != null && r.agent() != null) {
            record.set("agent", JsonOutput.agent(r.agent(), r.outcome(), facade.snapshot()));
        }
    }

    /** Runs one command line. Returns false when the session should end. */
    public boolean execute(String line) {
        if (!json) {
            return executeCommand(line);
        }
        if (line.isBlank()) {
            return true;
        }
        PrintStream terminal = out;
        ByteArrayOutputStream text = new ByteArrayOutputStream();
        out = new PrintStream(text, true, java.nio.charset.StandardCharsets.UTF_8);
        record = JsonOutput.MAPPER.createObjectNode();
        commandErrors = new ArrayList<>();
        int before = failures;
        boolean keepGoing;
        try {
            keepGoing = executeCommand(line);
        } finally {
            out = terminal;
        }
        ObjectNode node = JsonOutput.MAPPER.createObjectNode();
        node.put("command", line.strip());
        node.put("ok", failures == before);
        ArrayNode errors = node.putArray("errors");
        commandErrors.forEach(errors::add);
        node.setAll(record);
        node.set("state", JsonOutput.state(facade.snapshot(), pending != null));
        node.put("text", text.toString(java.nio.charset.StandardCharsets.UTF_8).stripTrailing());
        record = null;
        commandErrors = null;
        out.println(JsonOutput.line(node));
        return keepGoing;
    }

    private boolean executeCommand(String line) {
        List<String> tokens;
        try {
            tokens = tokenize(line);
        } catch (IllegalArgumentException e) {
            fail("Error: " + e.getMessage());
            return true;
        }
        if (tokens.isEmpty()) {
            return true;
        }
        String command = tokens.get(0).toLowerCase(Locale.ROOT);
        String sub = tokens.size() > 1 ? tokens.get(1).toLowerCase(Locale.ROOT) : "";
        try {
            Options o = Options.parse(tokens.subList(Math.min(2, tokens.size()), tokens.size()));
            switch (command) {
                case "quit", "exit" -> {
                    return false;
                }
                case "help" -> out.println(HELP);
                case "profile" -> profile(sub, o);
                case "pantry" -> pantry(sub, o);
                case "ingredients" -> ingredients(Options.parse(tokens.subList(1, tokens.size())));
                case "recipe" -> recipe(sub, o);
                case "agent" -> agent(sub, o);
                case "plan" -> plan(sub, o);
                case "shopping" -> shopping(sub, o);
                case "accept" -> accept();
                case "reject" -> reject();
                case "status", "usage" -> status();
                default -> fail("Unknown command '" + command + "'. Type 'help'.");
            }
        } catch (IllegalArgumentException e) {
            fail("Error: " + e.getMessage());
        }
        return true;
    }

    // ---- F01 ---------------------------------------------------------------------------------------

    private void profile(String sub, Options o) {
        PreferenceProfile current = facade.snapshot().getProfile();
        switch (sub) {
            case "show", "" -> {
                out.println(TextFormat.profile(current));
                recordProfile(current);
            }
            case "set" -> {
                List<String> excluded = o.has("exclude") ? o.list("exclude") : new ArrayList<>(current.excludedIds());
                if (excluded.size() == 1 && excluded.get(0).equalsIgnoreCase("none")) {
                    excluded = List.of();
                }
                Result<PreferenceProfile> r = facade.updateProfile(new ProfileInput(
                        o.get("diet", current.diet().label()), excluded,
                        o.get("servings", String.valueOf(current.householdServings())),
                        o.get("max-minutes", String.valueOf(current.maxMinutes()))));
                if (show(r)) {
                    out.println(TextFormat.profile(r.data()));
                    recordProfile(r.data());
                }
            }
            default -> fail("Use: profile show | profile set [--diet D] [--servings N] [--max-minutes M] [--exclude id,id|none]");
        }
    }

    private void recordProfile(PreferenceProfile profile) {
        if (record != null) {
            ObjectNode node = record.putObject("profile");
            node.put("diet", profile.diet().label());
            ArrayNode excluded = node.putArray("excludedIngredientIds");
            profile.excludedIds().stream().sorted().forEach(excluded::add);
            node.put("householdServings", profile.householdServings());
            node.put("maxMinutes", profile.maxMinutes());
        }
    }

    // ---- F02 ---------------------------------------------------------------------------------------

    private void pantry(String sub, Options o) {
        switch (sub) {
            case "show", "" -> {
                out.println(TextFormat.pantry(facade.snapshot().getPantry(), facade.catalogue()));
                if (record != null) {
                    ObjectNode pantry = record.putObject("pantry");
                    facade.snapshot().getPantry().forEach((id, qty) -> pantry.put(id, qty.toPlainString()));
                }
            }
            case "set" -> {
                Result<Map<String, BigDecimal>> r = facade.updatePantry(PantryInput.set(o.required("ingredient"), o.required("quantity")));
                show(r);
            }
            case "remove" -> show(facade.updatePantry(PantryInput.remove(o.required("ingredient"))));
            default -> fail("Use: pantry show | pantry set --ingredient ID --quantity Q | pantry remove --ingredient ID");
        }
    }

    private void ingredients(Options o) {
        String query = o.get("query", "").toLowerCase(Locale.ROOT);
        for (Ingredient i : facade.catalogue().all()) {
            if (query.isEmpty() || i.id().contains(query) || i.name().toLowerCase(Locale.ROOT).contains(query)) {
                List<String> diets = new ArrayList<>();
                i.dietTags().forEach(d -> diets.add(d.label()));
                out.printf(Locale.ROOT, "%-16s %-22s %-5s %s%n", i.id(), i.name(), i.unit().label(), String.join("/", diets));
            }
        }
    }

    // ---- F03 F04 F09 ---------------------------------------------------------------------------------

    private void recipe(String sub, Options o) {
        AppState state = facade.snapshot();
        switch (sub) {
            case "list" -> {
                for (Recipe r : state.getRecipes().values()) {
                    out.println(TextFormat.recipeLine(state, r, facade.isEligible(r)));
                }
            }
            case "show" -> {
                Recipe r = state.findRecipe(o.required("id")).orElseThrow(() -> new IllegalArgumentException("No such recipe."));
                out.println(TextFormat.recipe(state, r, facade.catalogue(), facade.isEligible(r)));
                if (record != null) {
                    record.set("recipe", JsonOutput.recipe(r, state).put("eligible", facade.isEligible(r)));
                }
            }
            case "search" -> {
                Integer max = o.has("max-minutes") ? o.integer("max-minutes") : null;
                Result<List<Recipe>> r = facade.search(new SearchFilter(o.get("text", ""), o.list("ingredient"), max, o.flag("pantry-only")));
                if (show(r)) {
                    r.data().forEach(recipe -> out.println(TextFormat.recipeLine(state, recipe, true)));
                    if (record != null) {
                        ArrayNode found = record.putArray("recipes");
                        r.data().forEach(recipe -> found.add(JsonOutput.recipe(recipe, state)));
                    }
                }
            }
            case "import" -> preview(facade.previewRecipeFile(Path.of(o.required("file"))));
            case "create" -> {
                List<RecipeDocument.Line> lines = new ArrayList<>();
                for (String item : o.all("ingredient")) {
                    int eq = item.indexOf('=');
                    if (eq <= 0) {
                        throw new IllegalArgumentException("--ingredient must look like id=quantity, e.g. rice=200");
                    }
                    BigDecimal qty;
                    try {
                        qty = new BigDecimal(item.substring(eq + 1).trim());
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException("'" + item.substring(eq + 1) + "' is not a number.");
                    }
                    lines.add(new RecipeDocument.Line(item.substring(0, eq).trim(), qty));
                }
                preview(facade.previewRecipe(new RecipeDocument(o.get("title", null),
                        o.has("servings") ? o.integer("servings") : null, o.has("minutes") ? o.integer("minutes") : null,
                        lines, o.all("step"))));
            }
            case "scale" -> preview(facade.scale(o.required("id"), o.integer("servings")));
            default -> fail("Use: recipe list | show --id R01 | search [...] | import --file F | create [...] | scale --id R01 --servings N");
        }
    }

    // ---- F05-F08 ---------------------------------------------------------------------------------------

    private void agent(String sub, Options o) {
        switch (sub) {
            case "recommend" -> {
                working();
                Result<RecommendationList> r = facade.recommend(o.required("request"));
                if (r.isSuccess()) {
                    out.println(r.message());
                    out.println(TextFormat.recommendations(r.data(), facade.catalogue()));
                    recordAgent(r);
                    if (record != null) {
                        record.set("recommendations", JsonOutput.recommendations(r.data(), facade.snapshot()));
                    }
                } else {
                    failResult(r);
                }
            }
            case "plan" -> {
                LocalDate start;
                try {
                    start = o.has("start") ? LocalDate.parse(o.get("start", "")) : LocalDate.now().plusDays(1);
                } catch (DateTimeParseException e) {
                    throw new IllegalArgumentException("--start must be a date like 2026-11-09.");
                }
                Set<MealSlot> slots = EnumSet.noneOf(MealSlot.class);
                for (String s : o.has("slots") ? o.list("slots") : List.of("dinner")) {
                    MealSlot slot = MealSlot.parse(s);
                    if (slot == null) {
                        throw new IllegalArgumentException("Unknown slot '" + s + "' (use breakfast, lunch, dinner).");
                    }
                    slots.add(slot);
                }
                int servings = o.has("servings") ? o.integer("servings") : facade.snapshot().getProfile().householdServings();
                PlanRequest request = new PlanRequest(start, o.has("days") ? o.integer("days") : 7, slots, servings, o.flag("no-repeat"));
                out.printf(Locale.ROOT, "Plan request: start %s, %d day(s), slots %s, %d serving(s), repeats %s%n",
                        request.startDate(), request.days(), request.slots(), request.servings(),
                        request.noRepeat() ? "forbidden" : "allowed");
                working();
                preview(facade.createPlan(request, o.get("request", "")));
            }
            case "revise" -> {
                working();
                preview(facade.revisePlan(o.required("plan"), o.required("request")));
            }
            case "substitute" -> {
                working();
                preview(facade.substitute(o.required("recipe"), o.required("ingredient"), o.required("request")));
            }
            default -> fail("Use: agent recommend | plan | revise | substitute  (see 'help')");
        }
    }

    // ---- plans and F10 --------------------------------------------------------------------------------

    private void plan(String sub, Options o) {
        AppState state = facade.snapshot();
        switch (sub) {
            case "list", "" -> {
                if (state.getPlans().isEmpty()) {
                    out.println("No saved plans yet. Create one with 'agent plan'.");
                }
                state.getPlans().values().forEach(p -> out.println(TextFormat.planLine(state, p)));
            }
            case "show" -> {
                String ref = o.has("plan") ? o.get("plan", "") : o.required("id");
                MealPlan plan = state.findPlan(ref).orElseThrow(() -> new IllegalArgumentException("No such plan."));
                out.println(TextFormat.plan(state, plan));
                if (record != null) {
                    record.set("plan", JsonOutput.plan(plan, state));
                }
            }
            default -> fail("Use: plan list | plan show --plan P01");
        }
    }

    private void shopping(String sub, Options o) {
        if (!sub.equals("generate")) {
            fail("Use: shopping generate --plan P01");
            return;
        }
        Result<ShoppingList> r = facade.shopping(o.required("plan"));
        if (r.isSuccess()) {
            out.println(TextFormat.shopping(facade.snapshot(), r.data()));
            if (record != null) {
                record.set("shopping", JsonOutput.shopping(r.data()));
            }
        } else {
            failResult(r);
        }
    }

    // ---- previews ---------------------------------------------------------------------------------------

    private void preview(Result<Proposal> r) {
        if (!r.isSuccess()) {
            failResult(r);
            return;
        }
        recordAgent(r);
        if (record != null) {
            record.set("proposal", JsonOutput.proposal(r.data(), facade.snapshot()));
        }
        if (pending != null) {
            facade.reject(pending);
            out.println("(The previous unsaved preview was discarded.)");
        }
        pending = r.data();
        out.println(TextFormat.proposal(facade.snapshot(), pending, facade.catalogue()));
        out.println("\nType 'accept' to save or 'reject' to discard.");
    }

    private void accept() {
        if (pending == null) {
            fail("There is no preview waiting.");
            return;
        }
        Result<String> r = facade.accept(pending);
        pending = null;
        if (r.isSuccess()) {
            out.println(r.data());
            if (record != null) {
                record.put("saved", r.data());
            }
        } else {
            failResult(r);
        }
    }

    private void reject() {
        if (pending == null) {
            fail("There is no preview waiting.");
            return;
        }
        out.println(facade.reject(pending).message());
        pending = null;
    }

    private void status() {
        AppState state = facade.snapshot();
        out.println("Recipes: " + state.getRecipes().size() + ", plans: " + state.getPlans().size()
                + ", pantry items: " + state.getPantry().size() + ", revision: " + state.getRevision());
        if (facade.aiUnavailableReason() != null) {
            out.println("AI: unavailable - " + facade.aiUnavailableReason());
        } else if (llm != null) {
            LoggingLLMClient.UsageSummary u = llm.usage();
            out.println("AI: " + facade.aiDescription() + " - this session: " + u.calls() + " model call(s), "
                    + u.failures() + " failed, " + u.inputTokens() + " input + " + u.outputTokens() + " output tokens");
        }
    }

    private void working() {
        if (facade.aiUnavailableReason() == null) {
            out.println("Working with the AI agent (up to 90 seconds)...");
            out.flush();
        }
    }

    private boolean show(Result<?> r) {
        if (r.isSuccess()) {
            if (!r.message().isBlank()) {
                out.println(r.message());
            }
            return true;
        }
        failResult(r);
        return false;
    }

    // ---- parsing ---------------------------------------------------------------------------------------

    /** Splits a command line on spaces, keeping "quoted text" together. */
    static List<String> tokenize(String line) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean inToken = false;
        for (char c : line.toCharArray()) {
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else {
                    current.append(c);
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
                inToken = true;
            } else if (Character.isWhitespace(c)) {
                if (inToken) {
                    tokens.add(current.toString());
                    current.setLength(0);
                    inToken = false;
                }
            } else {
                current.append(c);
                inToken = true;
            }
        }
        if (quote != 0) {
            throw new IllegalArgumentException("Missing closing quote.");
        }
        if (inToken) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    /** "--name value" options; repeated names collect values; "--flag" alone is boolean. */
    static final class Options {
        private final Map<String, List<String>> values = new HashMap<>();

        static Options parse(List<String> tokens) {
            Options o = new Options();
            for (int i = 0; i < tokens.size(); i++) {
                String token = tokens.get(i);
                if (!token.startsWith("--") || token.length() == 2) {
                    throw new IllegalArgumentException("Unexpected '" + token + "'. Options look like --name value.");
                }
                String name = token.substring(2).toLowerCase(Locale.ROOT);
                String value = i + 1 < tokens.size() && !tokens.get(i + 1).startsWith("--") ? tokens.get(++i) : "true";
                o.values.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
            }
            return o;
        }

        boolean has(String name) {
            return values.containsKey(name);
        }

        String get(String name, String fallback) {
            List<String> list = values.get(name);
            return list == null ? fallback : list.get(list.size() - 1);
        }

        String required(String name) {
            String value = get(name, null);
            if (value == null || value.isBlank() || value.equals("true")) {
                throw new IllegalArgumentException("--" + name + " is required.");
            }
            return value;
        }

        int integer(String name) {
            String value = required(name);
            try {
                return Integer.parseInt(value.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("--" + name + " must be a whole number (was '" + value + "').");
            }
        }

        boolean flag(String name) {
            return "true".equalsIgnoreCase(get(name, "false"));
        }

        /** Every value given for a repeated option, without comma splitting. */
        List<String> all(String name) {
            return values.getOrDefault(name, List.of());
        }

        /** Values for a repeatable option; each value may also be a comma-separated list. */
        List<String> list(String name) {
            List<String> result = new ArrayList<>();
            for (String value : values.getOrDefault(name, List.of())) {
                for (String part : value.split(",")) {
                    if (!part.isBlank()) {
                        result.add(part.trim());
                    }
                }
            }
            return result;
        }
    }

    static final String HELP = """
            Preferences (F01)
              profile show
              profile set --diet vegetarian --servings 2 --max-minutes 30 --exclude peanut   (--exclude none clears)
            Pantry (F02)
              pantry show | pantry set --ingredient rice --quantity 500 | pantry remove --ingredient rice
              ingredients [--query milk]                      list catalogue IDs and units
            Recipes (F03, F04, F09)
              recipe list | recipe show --id R01
              recipe import --file samples/lentil-soup.json
              recipe create --title "Garlic Rice" --servings 2 --minutes 15 --ingredient rice=200 --ingredient garlic=2 \\
                            --step "Cook the rice." --step "Fry the garlic and mix."
              recipe search [--text soup] [--ingredient lentils] [--max-minutes 30] [--pantry-only]
              recipe scale --id R01 --servings 5
            AI agent (F05-F08)
              agent recommend --request "Use my lentils and keep meals under 30 minutes"
              agent plan --start 2026-11-09 --days 7 --slots dinner --servings 2 --no-repeat [--request "..."]
              agent revise --plan P01 --request "Replace Tuesday dinner with a lentil dish"
              agent substitute --recipe R03 --ingredient milk --request "Use a vegan alternative"
            Plans and shopping (F10)
              plan list | plan show --plan P01
              shopping generate --plan P01
            Previews:  accept | reject        Other:  status | help | quit
            Scripts:   java -jar build/libs/mealplanner.jar cli --script samples/cli-basic.txt
                       runs one command per line from a file ('#' = comment, '-' = standard input)""";
}
