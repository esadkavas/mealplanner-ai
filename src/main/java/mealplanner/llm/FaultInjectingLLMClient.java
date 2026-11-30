package mealplanner.llm;

import com.fasterxml.jackson.databind.JsonNode;

import mealplanner.agent.AgentContext;
import mealplanner.agent.AgentDraft;
import mealplanner.agent.AgentStep;
import mealplanner.agent.FaultPlan;
import mealplanner.agent.LLMClient;
import mealplanner.agent.LLMException;
import mealplanner.agent.TokenUsage;

/**
 * Test-only Decorator that makes the model misbehave (see {@link FaultPlan}):
 * {@code MALFORMED_FIRST} replaces the first step of each agent run with the same unusable result
 * Gemini gives for a malformed function call (no content, so nothing is replayed), and
 * {@code UNAVAILABLE} fails every call as an unavailable service would. Other calls pass through.
 */
public final class FaultInjectingLLMClient implements LLMClient {

    private final LLMClient inner;
    private final FaultPlan.ModelFault fault;
    private AgentContext currentRun;

    public FaultInjectingLLMClient(LLMClient inner, FaultPlan.ModelFault fault) {
        this.inner = inner;
        this.fault = fault;
    }

    @Override
    public AgentStep nextStep(AgentContext context) throws LLMException {
        if (fault == FaultPlan.ModelFault.UNAVAILABLE) {
            throw unavailable();
        }
        if (fault == FaultPlan.ModelFault.MALFORMED_FIRST && context != currentRun) {
            currentRun = context;
            return new AgentStep.Invalid("The model produced a malformed tool call (MALFORMED_FUNCTION_CALL).", "{}",
                    TokenUsage.NONE);
        }
        return inner.nextStep(context);
    }

    @Override
    public AgentDraft finish(AgentContext context, JsonNode schema) throws LLMException {
        if (fault == FaultPlan.ModelFault.UNAVAILABLE) {
            throw unavailable();
        }
        return inner.finish(context, schema);
    }

    private static LLMException unavailable() {
        return new LLMException(LLMException.Kind.UNAVAILABLE,
                "The Gemini service is temporarily unavailable (HTTP 503). Nothing was saved; try again later.");
    }

    @Override
    public String describe() {
        return inner.describe();
    }
}
