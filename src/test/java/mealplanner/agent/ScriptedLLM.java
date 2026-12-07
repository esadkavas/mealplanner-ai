package mealplanner.agent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Test-only LLMClient that replays a script, so agent behaviour can be checked without a network.
 * It is never used by the application itself.
 */
public final class ScriptedLLM implements LLMClient {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final Deque<AgentStep> steps = new ArrayDeque<>();
    private final Deque<String> finals = new ArrayDeque<>();
    public final List<AgentContext> seenContexts = new ArrayList<>();
    public final List<AgentContext> seenFinishContexts = new ArrayList<>();
    public int nextStepCalls;
    public int finishCalls;
    public long delayMillis;
    private int failOnCall = -1;
    private LLMException.Kind failKind;
    private String failMessage;
    private int failOnFinish = -1;
    private LLMException finishFailure;

    public ScriptedLLM tool(String name, String argsJson) {
        try {
            steps.add(new AgentStep.ToolStep(List.of(new ToolCall(name, MAPPER.readTree(argsJson), null)), "{}", new TokenUsage(10, 2)));
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
        return this;
    }

    public ScriptedLLM batch(String name1, String name2) {
        steps.add(new AgentStep.ToolStep(List.of(new ToolCall(name1, MAPPER.createObjectNode(), null),
                new ToolCall(name2, MAPPER.createObjectNode(), null)), "{}", TokenUsage.NONE));
        return this;
    }

    public ScriptedLLM ready() {
        steps.add(new AgentStep.FinalReady("READY", "{}", new TokenUsage(10, 1)));
        return this;
    }

    /** A malformed provider response (e.g. Gemini's MALFORMED_FUNCTION_CALL) for one step. */
    public ScriptedLLM invalid(String problem) {
        steps.add(new AgentStep.Invalid(problem, "{}", new TokenUsage(5, 0)));
        return this;
    }

    /** After the steps scripted so far, the next nextStep() call throws this provider error. */
    public ScriptedLLM providerError(LLMException.Kind kind, String message) {
        failOnCall = steps.size() + 1;
        failKind = kind;
        failMessage = message;
        return this;
    }

    public ScriptedLLM finalJson(String json) {
        finals.add(json);
        return this;
    }

    /** After the scripted drafts so far, the next finish() call throws this provider error. */
    public ScriptedLLM finishError(LLMException.Kind kind, String message) {
        failOnFinish = finishCalls + finals.size() + 1;
        finishFailure = new LLMException(kind, message);
        return this;
    }

    @Override
    public AgentStep nextStep(AgentContext context) throws LLMException {
        nextStepCalls++;
        seenContexts.add(context);
        sleep();
        if (nextStepCalls == failOnCall) {
            throw new LLMException(failKind, failMessage);
        }
        AgentStep step = steps.pollFirst();
        if (step == null) {
            return new AgentStep.FinalReady("READY", "{}", TokenUsage.NONE);
        }
        return step;
    }

    @Override
    public AgentDraft finish(AgentContext context, JsonNode schema) throws LLMException {
        finishCalls++;
        seenFinishContexts.add(context);
        sleep();
        if (finishCalls == failOnFinish) {
            throw finishFailure;
        }
        String json = finals.pollFirst();
        if (json == null) {
            throw new LLMException(LLMException.Kind.FORMAT, "No scripted final answer.");
        }
        try {
            return new AgentDraft(MAPPER.readTree(json), new TokenUsage(50, 20));
        } catch (Exception e) {
            throw new LLMException(LLMException.Kind.FORMAT, "bad script json", e);
        }
    }

    private void sleep() {
        if (delayMillis > 0) {
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public String describe() {
        return "Scripted test model";
    }
}
