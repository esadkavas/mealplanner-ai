package mealplanner.eval;

import java.util.function.Function;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.opentelemetry.api.trace.Span;

/** Keeps evidence JSON parseable and excludes the configured provider credential. */
final class TraceAttributes {
    static final ObjectMapper JSON = new ObjectMapper();
    private static final int LIMIT = 16_000;
    private final String apiKey;

    TraceAttributes(String apiKey) {
        this.apiKey = apiKey.strip();
    }

    String safeText(String text) {
        return apiKey.isEmpty() ? text : text.replace(apiKey, "[redacted]");
    }

    void messages(Span span, String name, ArrayNode messages) {
        JsonNode redacted = redact(messages);
        String encoded = redacted.toString();
        if (encoded.length() <= LIMIT) {
            span.setAttribute(name, encoded);
            return;
        }

        ArrayNode prefix = JSON.createArrayNode();
        for (JsonNode message : redacted) {
            prefix.add(message);
            if (prefix.toString().length() <= LIMIT) {
                continue;
            }
            int index = prefix.size() - 1;
            String preview = message.has("content") ? message.path("content").asText() : message.toString();
            String clipped = fit(preview, text -> {
                ObjectNode shortened = JSON.createObjectNode().put("role", message.path("role").asText())
                        .put("content", text + " [truncated]");
                prefix.set(index, shortened);
                return prefix.toString();
            });
            if (clipped == null) {
                prefix.remove(index);
                clipped = prefix.toString();
            }
            span.setAttribute(name, clipped);
            span.setAttribute(name + ".truncated", true);
            return;
        }
    }

    void json(Span span, String name, JsonNode value) {
        String encoded = redact(value).toString();
        if (encoded.length() <= LIMIT) {
            span.setAttribute(name, encoded);
            return;
        }
        span.setAttribute(name, fit(encoded, preview -> JSON.createObjectNode()
                .put("truncated", true).put("preview", preview).toString()));
        span.setAttribute(name + ".truncated", true);
    }

    private JsonNode redact(JsonNode value) {
        if (apiKey.isEmpty()) {
            return value;
        }
        if (value.isTextual()) {
            return JSON.getNodeFactory().textNode(safeText(value.textValue()));
        }
        if (value.isObject()) {
            ObjectNode copy = JSON.createObjectNode();
            value.fields().forEachRemaining(field -> copy.set(safeText(field.getKey()), redact(field.getValue())));
            return copy;
        }
        if (value.isArray()) {
            ArrayNode copy = JSON.createArrayNode();
            value.forEach(item -> copy.add(redact(item)));
            return copy;
        }
        return value;
    }

    private static String fit(String text, Function<String, String> encodePrefix) {
        String best = encodePrefix.apply("");
        if (best.length() > LIMIT) {
            return null;
        }
        int low = 1;
        int high = Math.min(text.length(), LIMIT);
        while (low <= high) {
            int length = (low + high) >>> 1;
            int end = Character.isHighSurrogate(text.charAt(length - 1)) ? length - 1 : length;
            String candidate = encodePrefix.apply(text.substring(0, end));
            if (candidate.length() <= LIMIT) {
                best = candidate;
                low = length + 1;
            } else {
                high = length - 1;
            }
        }
        return best;
    }
}
