package mealplanner.llm;

import com.fasterxml.jackson.databind.JsonNode;

import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;

/** An opt-in, call-scoped observer of Gemini messages. Transport headers and URLs stay in the adapter. */
public interface GeminiCallObserver {
    ContextKey<GeminiCallObserver> KEY = ContextKey.named("mealplanner.gemini.call-observer");

    default Scope makeCurrent() {
        return Context.current().with(KEY, this).makeCurrent();
    }

    static GeminiCallObserver current() {
        return Context.current().get(KEY);
    }

    void request(String model, JsonNode systemInstruction, JsonNode messages);

    void response(JsonNode content, JsonNode usage, String modelVersion);

    void httpFailure();
}
