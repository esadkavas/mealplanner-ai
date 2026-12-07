package mealplanner.app;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

import mealplanner.agent.AgentCoordinator;
import mealplanner.agent.FaultInjectingTools;
import mealplanner.agent.FaultPlan;
import mealplanner.agent.LLMClient;
import mealplanner.agent.ToolExecutor;
import mealplanner.agent.ToolRegistry;
import mealplanner.domain.AppState;
import mealplanner.domain.Catalogue;
import mealplanner.domain.MealEntry;
import mealplanner.domain.MealPlan;
import mealplanner.domain.Recipe;
import mealplanner.facade.PlannerFacade;
import mealplanner.llm.FaultInjectingLLMClient;
import mealplanner.llm.GeminiAdapter;
import mealplanner.llm.LoggingLLMClient;
import mealplanner.persistence.DataDirectoryLock;
import mealplanner.persistence.JsonStateStore;
import mealplanner.persistence.StorageException;
import mealplanner.service.ConstraintValidator;
import mealplanner.service.PlanService;
import mealplanner.service.RecipeService;
import mealplanner.service.ShoppingService;
import mealplanner.service.ValidationResult;

/**
 * Application startup: builds and injects every dependency, takes the data-directory lock,
 * loads (or seeds) the saved state, and wires the LLM chain
 * LoggingLLMClient -> GeminiAdapter when an API key is configured.
 */
public final class AppContext implements AutoCloseable {

    private final AppConfig config;
    private final DataDirectoryLock lock;
    private final PlannerFacade facade;
    private final LoggingLLMClient llm;
    private final LLMClient model;

    private AppContext(AppConfig config, DataDirectoryLock lock, PlannerFacade facade, LoggingLLMClient llm, LLMClient model) {
        this.config = config;
        this.lock = lock;
        this.facade = facade;
        this.llm = llm;
        this.model = model;
    }

    public static AppContext start(AppConfig config) throws StorageException {
        return start(config, FaultPlan.NONE);
    }

    /**
     * Starts the application. {@code faults} is for behavioural testing only (CLI --fault): it
     * wraps the tools and/or the model in fault-injecting Decorators; normal use passes NONE.
     */
    public static AppContext start(AppConfig config, FaultPlan faults) throws StorageException {
        return start(config, faults, UnaryOperator.identity(), UnaryOperator.identity());
    }

    /** Starts a headless session with optional decorators for its model and tools. */
    public static AppContext start(AppConfig config, UnaryOperator<LLMClient> decorateModel,
                                   UnaryOperator<ToolExecutor> decorateTools) throws StorageException {
        return start(config, FaultPlan.NONE, decorateModel, decorateTools);
    }

    private static AppContext start(AppConfig config, FaultPlan faults, UnaryOperator<LLMClient> decorateModel,
                                    UnaryOperator<ToolExecutor> decorateTools) throws StorageException {
        Catalogue catalogue = SeedData.loadCatalogue();
        ConstraintValidator validator = new ConstraintValidator(catalogue);
        RecipeService recipes = new RecipeService(validator);
        PlanService plans = new PlanService(validator);
        ShoppingService shopping = new ShoppingService(catalogue);

        DataDirectoryLock lock = DataDirectoryLock.acquire(config.dataDir());
        try {
            JsonStateStore store = new JsonStateStore(config.dataDir().resolve("state.json"));
            AppState state = store.load().orElse(null);
            if (state == null) {
                state = SeedData.initialState(validator, recipes);
                store.save(state);
            } else {
                checkIntegrity(state, validator);
            }
            LoggingLLMClient llm = null;
            AgentCoordinator agent = null;
            LLMClient model = null;
            String aiProblem = config.aiProblem();
            if (aiProblem == null) {
                llm = new LoggingLLMClient(new GeminiAdapter(config.geminiApiKey(), config.geminiModel(),
                        config.geminiBaseUrl(), config.callTimeout()), config.dataDir().resolve("logs").resolve("agent.log"));
                model = faults.model() == null ? llm : new FaultInjectingLLMClient(llm, faults.model());
                ToolExecutor tools = new ToolRegistry(recipes, plans, validator);
                if (!faults.tools().isEmpty()) {
                    tools = new FaultInjectingTools(tools, faults.tools());
                }
                model = decorateModel.apply(model);
                agent = new AgentCoordinator(model, decorateTools.apply(tools), config.totalTimeout());
            }
            PlannerFacade facade = new PlannerFacade(state, store, validator, recipes, plans, shopping, agent, aiProblem);
            return new AppContext(config, lock, facade, llm, model);
        } catch (StorageException | RuntimeException e) {
            lock.close();
            throw e;
        }
    }

    /** Invalid stored data is reported, never silently replaced. */
    private static void checkIntegrity(AppState state, ConstraintValidator validator) throws StorageException {
        List<String> problems = new ArrayList<>();
        problems.addAll(validator.profile(state.getProfile()).structuralErrors());
        for (Recipe recipe : state.getRecipes().values()) {
            ValidationResult check = validator.recipe(recipe, null);
            check.structuralErrors().forEach(e -> problems.add("Recipe " + state.recipeAlias(recipe.getId()) + ": " + e));
        }
        for (MealPlan plan : state.getPlans().values()) {
            for (MealEntry entry : plan.getMeals()) {
                ValidationResult check = validator.recipe(entry.getRecipeSnapshot(), null);
                check.structuralErrors().forEach(e -> problems.add("Plan " + state.planAlias(plan.getId()) + ": " + e));
            }
        }
        if (!problems.isEmpty()) {
            throw new StorageException("Saved data is invalid and was not changed: "
                    + String.join("; ", problems.subList(0, Math.min(5, problems.size()))));
        }
    }

    public PlannerFacade facade() {
        return facade;
    }

    public AppConfig config() {
        return config;
    }

    /** The logging LLM client, or null when AI is not configured. */
    public LoggingLLMClient llm() {
        return llm;
    }

    public LLMClient model() {
        return model;
    }

    public Path dataDir() {
        return config.dataDir();
    }

    @Override
    public void close() {
        lock.close();
    }
}
