package mealplanner.eval;

import static mealplanner.eval.TraceAttributes.JSON;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;

import mealplanner.agent.AgentContext;
import mealplanner.agent.AgentDraft;
import mealplanner.agent.AgentStep;
import mealplanner.agent.LLMClient;
import mealplanner.agent.LLMException;
import mealplanner.llm.GeminiCallObserver;

/** Captures Gemini's observed messages for both evaluation routing and agent calls. */
final class TracingLLMClient implements LLMClient {
    private final LLMClient delegate;
    private final TraceAttributes attributes;

    TracingLLMClient(LLMClient delegate, TraceAttributes attributes) {
        this.delegate = delegate;
        this.attributes = attributes;
    }

    @Override
    public AgentStep nextStep(AgentContext context) throws LLMException {
        return trace(() -> delegate.nextStep(context));
    }

    @Override
    public AgentDraft finish(AgentContext context, JsonNode schema) throws LLMException {
        return trace(() -> delegate.finish(context, schema));
    }

    @Override
    public String describe() {
        return delegate.describe();
    }

    private <T> T trace(ModelCall<T> call) throws LLMException {
        Tracer tracer = EvalTrace.currentTracer();
        if (tracer == null) {
            return call.run();
        }

        ObservedCall observation = new ObservedCall(tracer);
        try (Scope ignored = observation.makeCurrent()) {
            T answer = call.run();
            observation.end(answer instanceof AgentStep.Invalid ? StatusCode.ERROR : StatusCode.OK);
            return answer;
        } catch (LLMException | RuntimeException failure) {
            observation.end(StatusCode.ERROR);
            throw failure;
        }
    }

    private final class ObservedCall implements GeminiCallObserver {
        private final Tracer tracer;
        private Span span;

        ObservedCall(Tracer tracer) {
            this.tracer = tracer;
        }

        @Override
        public void request(String model, JsonNode systemInstruction, JsonNode contents) {
            String safeModel = attributes.safeText(model);
            span = tracer.spanBuilder("chat " + safeModel).setSpanKind(SpanKind.CLIENT)
                    .setAttribute("gen_ai.operation.name", "chat")
                    .setAttribute("gen_ai.provider.name", "gcp.gemini")
                    .setAttribute("gen_ai.request.model", safeModel)
                    .startSpan();
            ArrayNode messages = JSON.createArrayNode();
            addMessages(messages, systemInstruction, "system");
            for (JsonNode content : contents) {
                addMessages(messages, content, "model".equals(content.path("role").asText()) ? "assistant" : "user");
            }
            attributes.messages(span, "gen_ai.input.messages", messages);
        }

        @Override
        public void response(JsonNode content, JsonNode usage, String modelVersion) {
            if (!modelVersion.isBlank()) {
                span.setAttribute("gen_ai.response.model", attributes.safeText(modelVersion));
            }
            if (usage.has("promptTokenCount")) {
                span.setAttribute("gen_ai.usage.input_tokens", usage.path("promptTokenCount").asLong());
            }
            if (usage.has("candidatesTokenCount") || usage.has("thoughtsTokenCount")) {
                span.setAttribute("gen_ai.usage.output_tokens",
                        usage.path("candidatesTokenCount").asLong() + usage.path("thoughtsTokenCount").asLong());
            }
            ArrayNode messages = JSON.createArrayNode();
            addMessages(messages, content, "assistant");
            if (!messages.isEmpty()) {
                attributes.messages(span, "gen_ai.output.messages", messages);
            }
        }

        @Override
        public void httpFailure() {
            // A retry starts a new span for the next actual HTTP attempt.
            end(StatusCode.ERROR);
        }

        void end(StatusCode status) {
            if (span != null) {
                span.setStatus(status);
                span.end();
                span = null;
            }
        }
    }

    private static void addMessages(ArrayNode messages, JsonNode content, String role) {
        ObjectNode message = JSON.createObjectNode().put("role", role);
        StringBuilder text = new StringBuilder();
        ArrayNode calls = JSON.createArrayNode();
        for (JsonNode part : content.path("parts")) {
            if (part.path("thought").asBoolean()) {
                continue;
            }
            if (part.has("text")) {
                text.append(part.path("text").asText());
            } else if (part.has("functionCall")) {
                JsonNode function = part.path("functionCall");
                ObjectNode call = calls.addObject().put("type", "function");
                if (function.hasNonNull("id")) {
                    call.put("id", function.path("id").asText());
                }
                call.putObject("function").put("name", function.path("name").asText())
                        .put("arguments", function.path("args").isMissingNode() ? "{}" : function.path("args").toString());
            } else if (part.has("functionResponse")) {
                JsonNode response = part.path("functionResponse");
                ObjectNode result = messages.addObject().put("role", "tool")
                        .put("content", response.path("response").toString());
                if (response.hasNonNull("id")) {
                    result.put("tool_call_id", response.path("id").asText());
                }
            }
        }
        if (!text.isEmpty()) {
            message.put("content", text.toString());
        }
        if (!calls.isEmpty()) {
            message.set("tool_calls", calls);
        }
        if (message.size() > 1) {
            messages.add(message);
        }
    }

    @FunctionalInterface
    private interface ModelCall<T> {
        T run() throws LLMException;
    }
}
