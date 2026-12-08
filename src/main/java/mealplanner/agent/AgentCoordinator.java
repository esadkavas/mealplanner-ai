package mealplanner.agent;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Runs one bounded agent request (sequence diagram SD03).
 *
 * <ol>
 *   <li>Up to {@value #MAX_NEXT_STEPS} nextStep() calls. Each step may request exactly one tool;
 *       ToolRegistry checks the name and arguments, runs it on the read-only snapshot, and the
 *       call and result are appended to the context for the next step.</li>
 *   <li>A ready signal ends the loop early, but only after the model has retrieved the candidates
 *       the task needs (otherwise the coordinator tells it to retrieve first).</li>
 *   <li>One finish() call returns the structured draft (at most 6 model calls in total).</li>
 * </ol>
 * The whole request is limited to the total timeout. Retrieved IDs come from tool results only.
 * Any provider or format failure ends the run with an AgentException; nothing is ever saved here.
 */
public class AgentCoordinator {

    public static final int MAX_NEXT_STEPS = 5;

    private final LLMClient model;
    private final ToolExecutor tools;
    private final Duration totalTimeout;

    public AgentCoordinator(LLMClient model, ToolExecutor tools, Duration totalTimeout) {
        this.model = model;
        this.tools = tools;
        this.totalTimeout = totalTimeout;
    }

    public ToolExecutor tools() {
        return tools;
    }

    public String modelDescription() {
        return model.describe();
    }

    public AgentRun run(TaskType task, String taskPrompt, ToolScope scope, JsonNode outputSchema) throws AgentException {
        Instant deadline = InputDeadline.cap(Instant.now().plus(totalTimeout));
        AgentContext context = new AgentContext(task, AgentPrompts.SYSTEM, taskPrompt, tools.specsFor(task), deadline);
        List<TraceStep> steps = new ArrayList<>();
        TokenUsage usage = TokenUsage.NONE;
        int calls = 0;
        boolean ready = false;
        try {
            for (int step = 1; step <= MAX_NEXT_STEPS && !ready; step++) {
                checkTime(deadline, task, steps, usage, calls);
                AgentStep next = model.nextStep(context);
                calls++;
                usage = usage.plus(next.usage());
                context.add(new AgentContext.ModelTurn(next));
                if (next instanceof AgentStep.ToolStep toolStep) {
                    List<ToolResult> results = new ArrayList<>();
                    if (toolStep.calls().size() != 1) {
                        for (ToolCall call : toolStep.calls()) {
                            results.add(tools.reject(call,
                                    "Only one tool call per step is supported. Call a single tool and wait for its result."));
                        }
                        steps.add(TraceStep.batchRejected(step, toolStep.calls()));
                    } else {
                        ToolCall call = toolStep.calls().get(0);
                        ToolResult result = tools.execute(call, scope);
                        scope.recordRetrieval(result);   // trust exactly what the model is shown
                        results.add(result);
                        steps.add(TraceStep.tool(step, call, result));
                    }
                    context.add(new AgentContext.ToolResults(results));
                } else if (next instanceof AgentStep.FinalReady) {
                    if (scope.hasRequiredRetrieval()) {
                        ready = true;
                        steps.add(TraceStep.ready(step));
                    } else {
                        String needed = task == TaskType.SUBSTITUTE ? "listIngredients" : "searchRecipes";
                        context.add(new AgentContext.Note("You must call " + needed
                                + " to retrieve candidates from the application before finishing."));
                        steps.add(TraceStep.readyRefused(step, needed));
                    }
                } else if (next instanceof AgentStep.Invalid invalid) {
                    context.add(new AgentContext.Note(invalid.problem()
                            + " Call exactly one of the listed tools with valid arguments, or reply READY when finished."));
                    steps.add(TraceStep.invalidOutput(step, invalid.problem()));
                }
            }
            if (!scope.hasRequiredRetrieval()) {
                String message = "The AI used all " + MAX_NEXT_STEPS
                        + " tool steps without retrieving any candidates, so no answer was produced. Try rephrasing the request.";
                steps.add(TraceStep.stopped("NO_RETRIEVAL", message));
                throw new AgentException(message, task, steps, usage, calls);
            }
            if (!ready) {
                steps.add(TraceStep.budgetReached(MAX_NEXT_STEPS));
            }
            checkTime(deadline, task, steps, usage, calls);
            AgentDraft draft = model.finish(context, outputSchema);
            calls++;
            usage = usage.plus(draft.usage());
            steps.add(TraceStep.finalAnswer(calls, usage));
            return new AgentRun(task, draft.json(), scope.retrievedRecipeIds(), scope.retrievedIngredientIds(), steps,
                    usage, calls);
        } catch (LLMException e) {
            steps.add(TraceStep.stopped(e.kind().name(), e.getMessage()));
            throw new AgentException(e.getMessage(), task, steps, usage, calls, e);
        }
    }

    private void checkTime(Instant deadline, TaskType task, List<TraceStep> steps, TokenUsage usage, int calls)
            throws AgentException {
        if (Instant.now().isAfter(deadline)) {
            long seconds = totalTimeout.toSeconds();
            String message = seconds == 0 ? "The AI request took longer than the allotted time and was stopped. Nothing was saved."
                    : "The AI request took longer than " + seconds + " seconds and was stopped. Nothing was saved.";
            steps.add(TraceStep.stopped("TIMEOUT", message));
            throw new AgentException(message, task, steps, usage, calls);
        }
    }
}
