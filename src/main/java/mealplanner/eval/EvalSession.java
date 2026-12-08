package mealplanner.eval;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.opentelemetry.context.Scope;

import mealplanner.agent.InputDeadline;
import mealplanner.agent.LLMClient;
import mealplanner.agent.LLMException;
import mealplanner.domain.AppState;
import mealplanner.domain.MealPlan;
import mealplanner.domain.MealSlot;
import mealplanner.domain.PlanRequest;
import mealplanner.domain.PreferenceProfile;
import mealplanner.domain.Recipe;
import mealplanner.facade.AiOutcome;
import mealplanner.facade.PlannerFacade;
import mealplanner.facade.Proposal;
import mealplanner.facade.Result;
import mealplanner.service.PantryInput;
import mealplanner.service.ProfileInput;
import mealplanner.service.SearchFilter;
import mealplanner.ui.TextFormat;

final class EvalSession {
    // Leave time for local processing and the template's OTLP flush and shutdown.
    private static final Duration INPUT_MODEL_BUDGET = Duration.ofSeconds(85);
    private static final Duration MIN_TIME_FOR_REPAIR = Duration.ofSeconds(10);
    private static final Pattern PLAN_DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CAPABILITIES = "I can recommend recipes, create or revise meal plans, suggest ingredient "
            + "substitutions, view or update preferences and pantry, list or search recipes, and make a shopping list.";
    private static final String NO_SAVED_PLAN = "There is no saved plan yet. Would you like to create one?";
    private static final Pattern MISSING_PLAN = Pattern.compile("\\bno (?:active )?saved plans?\\b");
    private static final Pattern ASK_WHICH_PLAN = Pattern.compile("\\bwhich (?:saved )?plan\\b");
    private static final String CONFIRMATION = "Reply 'yes' to save it or 'no' to discard it.";
    private static final String REVISION_PENDING = "The plan is still an unsaved preview. Ask to retry the revision or reply 'no' to discard it.";
    private static final Pattern CONFIRM = Pattern.compile("(?:yes(?: please| save(?: it)?)?|save it|confirm)");
    private static final Pattern DECLINE = Pattern.compile("(?:no(?: thanks| discard(?: it)?)?|discard it|cancel)");
    private static final int HISTORY_TURNS = 4;
    private static final int HISTORY_ANSWER_LIMIT = 3500;

    private final PlannerFacade facade;
    private final EvalRouter router;
    private final Clock clock;
    private final Duration routingTimeout;
    private final Deque<Turn> history = new ArrayDeque<>();
    private Pending pending;

    EvalSession(PlannerFacade facade, LLMClient model, Clock clock, Duration routingTimeout) {
        this.facade = facade;
        this.router = new EvalRouter(model);
        this.clock = clock;
        this.routingTimeout = routingTimeout;
    }

    Reply answer(String message) {
        Instant started = Instant.now();
        Instant deadline = started.plus(INPUT_MODEL_BUDGET);
        Instant routingDeadline = started.plus(routingTimeout);
        AppState state = facade.snapshot();
        Reply reply;
        try (Scope ignored = InputDeadline.open(deadline)) {
            reply = handleMessage(message, state, routingDeadline);
        } catch (LLMException e) {
            reply = new Reply(e.kind() == LLMException.Kind.FORMAT
                    ? "I couldn't interpret that request. Please rephrase it."
                    : TextFormat.errors(Result.failure(e.getMessage())), true);
        } catch (DateTimeParseException e) {
            reply = Reply.ok("Please specify the plan start date in YYYY-MM-DD format.");
        } catch (InvalidRoute e) {
            reply = Reply.ok("I couldn't use the routing result. Please clarify " + e.getMessage() + ".");
        } catch (RuntimeException e) {
            System.err.println("MealPlanner could not complete an evaluation input (" + e.getClass().getName() + ").");
            reply = new Reply("MealPlanner could not complete this request.", true);
        }

        String response = reply.text();
        if (facade.snapshot().getRevision() != state.getRevision()) {
            response += "\n\nChanges saved.";
        } else {
            response += "\n\nNothing was saved.";
        }
        if (pending != null) {
            response += "\n" + (pending.saveBlocked() ? REVISION_PENDING : CONFIRMATION);
        }
        history.addLast(new Turn(shorten(message, PlannerFacade.MAX_REQUEST_CHARS), shorten(response, HISTORY_ANSWER_LIMIT)));
        if (history.size() > HISTORY_TURNS) {
            history.removeFirst();
        }
        return new Reply(response, reply.failed());
    }

    private Reply handleMessage(String message, AppState state, Instant routingDeadline) throws LLMException {
        String confirmation = message.strip().toLowerCase(Locale.ROOT)
                .replaceAll("[,.!?]+", " ").replaceAll("\\s+", " ").strip();
        if (pending != null && CONFIRM.matcher(confirmation).matches()) {
            return resolvePending(true);
        }
        if (pending != null && DECLINE.matcher(confirmation).matches()) {
            return resolvePending(false);
        }
        if (message.isBlank() || message.length() > PlannerFacade.MAX_REQUEST_CHARS) {
            return Reply.ok("Please send a request of 1 to " + PlannerFacade.MAX_REQUEST_CHARS + " characters.");
        }
        return dispatch(resolveRoute(routingContext(state, message), routingDeadline), state);
    }

    private Routing resolveRoute(ObjectNode context, Instant deadline) throws LLMException {
        try {
            return Routing.parse(router.route(context, deadline));
        } catch (LLMException | InvalidRoute | DateTimeParseException original) {
            if (original instanceof LLMException providerFailure && providerFailure.kind() != LLMException.Kind.FORMAT) {
                throw providerFailure;
            }
            if (Duration.between(Instant.now(), InputDeadline.cap(deadline)).compareTo(MIN_TIME_FOR_REPAIR) >= 0) {
                String rule = original instanceof DateTimeParseException || "startDate".equals(original.getMessage())
                        ? "startDate must be a real YYYY-MM-DD date if the user named a start date; otherwise omit it."
                        : "Return a JSON object with a supported operation and a parameters object.";
                try {
                    return Routing.parse(router.repair(context, deadline, rule));
                } catch (LLMException | InvalidRoute | DateTimeParseException ignored) {
                    // Keep the original clarification or format error if the repair fails.
                }
            }
            throw original;
        }
    }

    private ObjectNode routingContext(AppState state, String message) {
        ObjectNode context = JSON.createObjectNode().put("today", LocalDate.now(clock).toString());
        context.put("preferences", TextFormat.profile(state.getProfile()));
        context.put("pantry", TextFormat.pantry(state.getPantry(), facade.catalogue()));
        context.put("pendingPreview", pending != null);
        ArrayNode plans = context.putArray("savedPlans");
        state.getPlans().values().forEach(plan -> addMeals(plans.addObject().put("id", state.planAlias(plan.getId()))
                .put("summary", TextFormat.planLine(state, plan)), plan));
        Proposal planPreview = pendingPlan();
        if (planPreview != null) {
            addMeals(context.putObject("pendingPlan").put("startDate", planPreview.plan().getStartDate().toString()),
                    planPreview.plan());
        }
        ArrayNode recipes = context.putArray("recipes");
        state.getRecipes().values().forEach(recipe -> {
            ObjectNode item = recipes.addObject().put("id", state.recipeAlias(recipe.getId()))
                    .put("title", recipe.getTitle());
            ArrayNode ingredients = item.putArray("ingredients");
            recipe.getIngredients().forEach(amount -> ingredients.add(amount.ingredientId()));
        });
        ArrayNode ingredients = context.putArray("catalogue");
        facade.catalogue().all().forEach(item ->
                ingredients.add(item.id() + " (" + item.name() + ", " + facade.catalogue().unitLabel(item.id()) + ")"));
        ArrayNode turns = context.putArray("recentTurns");
        history.forEach(turn -> turns.addObject().put("user", turn.user()).put("assistant", turn.assistant()));
        return context.put("currentMessage", message);
    }

    private static void addMeals(ObjectNode context, MealPlan plan) {
        ArrayNode meals = context.putArray("meals");
        plan.getMeals().forEach(meal -> meals.add(plan.dateOf(meal.getDay()) + " " + meal.getSlot().label()
                + " " + meal.getRecipeSnapshot().getTitle()));
    }

    private Reply dispatch(Routing routing, AppState state) {
        Route route = routing.parameters();
        return switch (routing.operation()) {
            case "recommend" -> {
                var result = facade.recommend(route.withWishes("request", true));
                yield result.isSuccess()
                        ? Reply.ok(result.message() + "\n\n" + TextFormat.recommendations(result.data(), facade.catalogue()))
                        : resultReply(result);
            }
            case EvalRouter.CREATE_PLAN -> createPlan(route.withoutNullPlanFields(), state, routing.startDate());
            case "revise_plan" -> revisePlan(route, state);
            case "substitute" -> preview(facade.substitute(route.reference("recipeId", "R"), route.text("ingredientId"),
                    route.withWishes("request", true)), state);
            case "show_preferences" -> Reply.ok(TextFormat.profile(state.getProfile()));
            case "update_preferences" -> Reply.ok(preferencesPreview(route, state.getProfile()));
            case "show_pantry" -> Reply.ok(TextFormat.pantry(state.getPantry(), facade.catalogue()));
            case "update_pantry" -> Reply.ok(pantryPreview(route));
            case "list_recipes" -> Reply.ok(recipeList(state, List.copyOf(state.getRecipes().values())));
            case "search_recipes" -> {
                var result = facade.search(new SearchFilter(route.withWishes("text", false),
                        route.strings("ingredientIds", List.of()), route.optionalInteger("maxMinutes", null),
                        route.optionalFlag("pantryOnly", false)));
                yield result.isSuccess()
                        ? Reply.ok(result.message() + "\n" + recipeList(state, result.data())) : resultReply(result);
            }
            case "show_plan" -> state.getPlans().isEmpty() ? noSavedPlan()
                    : Reply.ok(state.findPlan(route.reference("planId", "P")).map(plan -> TextFormat.plan(state, plan))
                            .orElse("No saved plan matches that ID."));
            case "shopping_list" -> {
                if (state.getPlans().isEmpty()) {
                    yield noSavedPlan();
                }
                var result = facade.shopping(route.reference("planId", "P"));
                yield result.isSuccess() ? Reply.ok(TextFormat.shopping(state, result.data())) : resultReply(result);
            }
            case "confirm_pending" -> resolvePending(true);
            case "discard_pending" -> resolvePending(false);
            case "clarify" -> clarify(route.text("message"), state);
            case "unsupported" -> unsupported(route, state);
            default -> throw new InvalidRoute("which MealPlanner operation you want");
        };
    }

    private Reply clarify(String message, AppState state) {
        String reason = message.toLowerCase(Locale.ROOT);
        if (state.getPlans().isEmpty()
                && (MISSING_PLAN.matcher(reason).find() || ASK_WHICH_PLAN.matcher(reason).find())) {
            return noSavedPlan();
        }
        return Reply.ok(message);
    }

    private Reply unsupported(Route route, AppState state) {
        String reason = route.optionalText("message", "That request is outside MealPlanner's supported operations.");
        if (MISSING_PLAN.matcher(reason.toLowerCase(Locale.ROOT)).find()) {
            return state.getPlans().isEmpty() ? noSavedPlan() : Reply.ok("Which saved plan should I use?");
        }
        return Reply.ok(reason + "\n\n" + CAPABILITIES);
    }

    private Reply revisePlan(Route route, AppState state) {
        Proposal source = pendingPlan();
        if (source != null && route.omittedOptionalText("planId")) {
            // A later confirmation cannot save the old plan if this revision is unsuccessful.
            pending = pending.blockSave();
            Result<Proposal> revision = facade.revisePlanPreview(source, route.withWishes("request", true));
            return preview(revision, state);
        }
        if (state.getPlans().isEmpty()) {
            return noSavedPlan();
        }
        return preview(facade.revisePlan(route.reference("planId", "P"), route.withWishes("request", true)), state);
    }

    private Proposal pendingPlan() {
        Proposal proposal = pending == null ? null : pending.proposal();
        return proposal != null && proposal.plan() != null ? proposal : null;
    }

    private Reply noSavedPlan() {
        if (pending == null) {
            return Reply.ok(NO_SAVED_PLAN);
        }
        if (pendingPlan() == null) {
            return Reply.ok("The current preview is for another change. You can confirm or discard it, then ask to create a plan.");
        }
        return Reply.ok(pending.saveBlocked() ? "The requested revision has not been applied."
                : "The plan is still an unsaved preview. Ask to revise it, or save it to use it as a saved plan.");
    }

    private Reply createPlan(Route route, AppState state, LocalDate startDate) {
        List<String> defaults = new ArrayList<>();
        LocalDate start = startDate == null ? LocalDate.now(clock).plusDays(1) : startDate;
        int days = route.optionalInteger("days", 7);
        int servings = route.optionalInteger("servings", state.getProfile().householdServings());
        boolean noRepeat = route.optionalFlag("noRepeat", false);
        EnumSet<MealSlot> slots = EnumSet.noneOf(MealSlot.class);
        for (String label : route.strings("slots", List.of("dinner"))) {
            MealSlot slot = MealSlot.parse(label);
            if (slot == null || !slots.add(slot)) {
                throw new InvalidRoute("the distinct meal slots (breakfast, lunch or dinner)");
            }
        }
        var result = facade.createPlan(new PlanRequest(start, days, slots, servings, noRepeat),
                route.optionalText("wishes", ""));
        Reply reply = preview(result, state);
        if (!result.isSuccess()) {
            return reply;
        }
        if (startDate == null) {
            defaults.add("start date " + start + " (tomorrow)");
        }
        route.addDefault(defaults, "days", days + " days");
        route.addDefault(defaults, "slots", "dinner");
        route.addDefault(defaults, "servings", "household servings (" + servings + ")");
        route.addDefault(defaults, "noRepeat", "repeats allowed");
        return defaults.isEmpty() ? reply : Reply.ok(reply.text() + "\n\nDefaults used: " + String.join(", ", defaults) + ".");
    }

    private String preferencesPreview(Route route, PreferenceProfile profile) {
        if (route.omittedOptionalText("diet")
                && List.of("excludedIds", "servings", "maxMinutes").stream().noneMatch(route.node()::has)) {
            throw new InvalidRoute("which preference to change");
        }
        ProfileInput update = new ProfileInput(route.optionalText("diet", profile.diet().label()),
                route.strings("excludedIds", List.copyOf(profile.excludedIds())),
                route.optionalInteger("servings", profile.householdServings()).toString(),
                route.optionalInteger("maxMinutes", profile.maxMinutes()).toString());
        var check = facade.validator().profile(update);
        if (!check.isStructurallyValid()) {
            return String.join("\n", check.structuralErrors());
        }
        setPending(new Pending(() -> facade.updateProfile(update), () -> {}));
        return "Preferences preview\n" + TextFormat.profile(facade.validator().toProfile(update));
    }

    private String pantryPreview(Route route) {
        String id = route.text("ingredientId").toLowerCase(Locale.ROOT);
        String action = route.text("action");
        PantryInput update = switch (action) {
            case "set" -> PantryInput.set(id, route.text("quantity"));
            case "remove" -> PantryInput.remove(id);
            default -> throw new InvalidRoute("whether to set or remove the pantry entry");
        };
        var check = facade.validator().pantry(update);
        if (!check.isStructurallyValid()) {
            return String.join("\n", check.structuralErrors());
        }
        if (update.action() == PantryInput.Action.REMOVE && !facade.snapshot().getPantry().containsKey(id)) {
            return facade.catalogue().nameOf(id) + " is not in the pantry.";
        }
        setPending(new Pending(() -> facade.updatePantry(update), () -> {}));
        return update.action() == PantryInput.Action.SET
                ? "Pantry preview: set " + facade.catalogue().nameOf(id) + " to " + update.quantity()
                        + " " + facade.catalogue().unitLabel(id) + "."
                : "Pantry preview: remove " + facade.catalogue().nameOf(id) + ".";
    }

    private Reply preview(Result<Proposal> result, AppState state) {
        if (!result.isSuccess()) {
            return resultReply(result);
        }
        Proposal proposal = result.data();
        setPending(new Pending(() -> facade.accept(proposal), () -> facade.reject(proposal), proposal, false));
        return Reply.ok(TextFormat.proposal(state, proposal, facade.catalogue()));
    }

    private Reply resolvePending(boolean confirm) {
        if (pending == null) {
            return Reply.ok("There is no preview waiting.");
        }
        if (confirm) {
            if (pending.saveBlocked()) {
                return Reply.ok("The requested revision has not been applied.");
            }
            Pending current = pending;
            pending = null;
            return resultReply(current.save().get());
        }
        discardPending();
        return Reply.ok("Preview discarded.");
    }

    private void setPending(Pending next) {
        discardPending();
        pending = next;
    }

    private void discardPending() {
        if (pending != null) {
            pending.discard().run();
            pending = null;
        }
    }

    private String recipeList(AppState state, List<Recipe> recipes) {
        if (recipes.isEmpty()) {
            return "No recipes to show.";
        }
        return String.join("\n", recipes.stream()
                .map(recipe -> TextFormat.recipeLine(state, recipe, facade.isEligible(recipe))).toList());
    }

    private static Reply resultReply(Result<?> result) {
        return new Reply(result.isSuccess() ? result.message() : TextFormat.errors(result),
                result.outcome() == AiOutcome.FAILED);
    }

    record Reply(String text, boolean failed) {
        static Reply ok(String text) {
            return new Reply(text, false);
        }
    }

    private static String shorten(String text, int limit) {
        return text.length() <= limit ? text : text.substring(0, limit) + "…";
    }

    private record Pending(Supplier<Result<?>> save, Runnable discard, Proposal proposal, boolean saveBlocked) {
        Pending(Supplier<Result<?>> save, Runnable discard) {
            this(save, discard, null, false);
        }

        Pending blockSave() {
            return new Pending(save, discard, proposal, true);
        }
    }
    private record Turn(String user, String assistant) {}

    private static final class InvalidRoute extends RuntimeException {
        InvalidRoute(String field) {
            super(field);
        }
    }

    private record Routing(String operation, Route parameters, LocalDate startDate) {
        static Routing parse(JsonNode node) {
            Route envelope = new Route(node);
            String operation = envelope.text("operation");
            Route parameters = node.has("parameters") ? new Route(node.get("parameters")) : envelope;
            if (!EvalRouter.supports(operation)) {
                throw new InvalidRoute("which MealPlanner operation you want");
            }
            LocalDate startDate = null;
            if (EvalRouter.CREATE_PLAN.equals(operation)) {
                String value = parameters.optionalText("startDate", "");
                if (!value.isEmpty()) {
                    if (!PLAN_DATE.matcher(value).matches()) {
                        throw new DateTimeParseException("Invalid plan date format", value, 0);
                    }
                    startDate = LocalDate.parse(value);
                }
            }
            return new Routing(operation, parameters, startDate);
        }
    }

    private record Route(JsonNode node) {
        Route {
            if (node == null || !node.isObject()) {
                throw new InvalidRoute("what you want MealPlanner to do");
            }
        }

        Route withoutNullPlanFields() {
            ObjectNode copy = ((ObjectNode) node).deepCopy();
            for (String field : List.of("days", "slots", "servings", "noRepeat")) {
                if (copy.path(field).isNull()) {
                    copy.remove(field);
                }
            }
            return new Route(copy);
        }

        void addDefault(List<String> defaults, String field, String description) {
            if (!node.has(field)) {
                defaults.add(description);
            }
        }

        String withWishes(String field, boolean required) {
            String text = required ? text(field) : optionalText(field, "");
            JsonNode wishes = node.path("wishes");
            if (wishes.isTextual() && !wishes.textValue().isBlank()) {
                String constraint = wishes.textValue().strip();
                text = text.isEmpty() ? constraint : text + " " + constraint;
            }
            if (text.length() > PlannerFacade.MAX_REQUEST_CHARS) {
                throw new InvalidRoute(field);
            }
            return text;
        }

        String text(String field) {
            JsonNode value = node.path(field);
            if (!value.isTextual() || value.textValue().isBlank() || value.textValue().length() > PlannerFacade.MAX_REQUEST_CHARS) {
                throw new InvalidRoute(field);
            }
            return value.textValue().strip();
        }

        String optionalText(String field, String fallback) {
            return omittedOptionalText(field) ? fallback : text(field);
        }

        boolean omittedOptionalText(String field) {
            JsonNode value = node.path(field);
            return value.isMissingNode() || (value.isTextual() && value.textValue().isBlank());
        }

        int integer(String field) {
            JsonNode value = node.path(field);
            if (!value.isIntegralNumber() || !value.canConvertToInt()) {
                throw new InvalidRoute(field);
            }
            return value.intValue();
        }

        Integer optionalInteger(String field, Integer fallback) {
            return node.has(field) ? Integer.valueOf(integer(field)) : fallback;
        }

        String reference(String field, String prefix) {
            String reference = text(field);
            if (!reference.matches("(?i)(?:" + prefix + "[0-9]{1,9}|[a-f0-9-]{4,36})")) {
                throw new InvalidRoute(field);
            }
            return reference;
        }

        boolean optionalFlag(String field, boolean fallback) {
            return node.has(field) ? flag(field) : fallback;
        }

        boolean flag(String field) {
            JsonNode value = node.path(field);
            if (!value.isBoolean()) {
                throw new InvalidRoute(field);
            }
            return value.booleanValue();
        }

        List<String> strings(String field, List<String> fallback) {
            if (!node.has(field) && fallback != null) {
                return fallback;
            }
            JsonNode value = node.path(field);
            if (!value.isArray() || value.size() > 100) {
                throw new InvalidRoute(field);
            }
            List<String> strings = new ArrayList<>();
            for (JsonNode entry : value) {
                if (!entry.isTextual() || entry.textValue().isBlank() || entry.textValue().length() > 120) {
                    throw new InvalidRoute(field);
                }
                strings.add(entry.textValue().strip());
            }
            return strings;
        }
    }
}
