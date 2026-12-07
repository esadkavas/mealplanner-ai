package mealplanner.eval;

import java.util.ArrayList;
import java.util.List;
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

        List<Message> entries = new ArrayList<>();
        redacted.forEach(value -> entries.add(new Message(value)));
        String clipped = null;
        int low = 0;
        int high = LIMIT;
        // Lower the same ceiling for each entry. Short messages stay intact while the longest
        // ones share the reduction. Measure the serialized JSON so escaping counts too.
        while (low <= high) {
            int ceiling = (low + high) >>> 1;
            String candidate = pack(entries, ceiling);
            if (candidate.length() <= LIMIT) {
                clipped = candidate;
                low = ceiling + 1;
            } else {
                high = ceiling - 1;
            }
        }
        // A malformed provider batch can exceed the cap even with the smallest message records.
        if (clipped == null) {
            clipped = JSON.createArrayNode().add(JSON.createObjectNode().put("role", "assistant")
                    .put("content", "[... " + entries.size() + " messages exceed the trace size limit ...]")).toString();
        }
        span.setAttribute(name, clipped);
        span.setAttribute(name + ".truncated", true);
    }

    private static String pack(List<Message> entries, int ceiling) {
        StringBuilder packed = new StringBuilder("[");
        for (Message entry : entries) {
            if (packed.length() > 1) {
                packed.append(',');
            }
            packed.append(entry.fit(ceiling));
        }
        return packed.append(']').toString();
    }

    private static final class Message {
        private final String encoded;
        private final ObjectNode original;
        private final ObjectNode compact;
        private final String content;
        private final String serializedPayload;

        Message(JsonNode value) {
            encoded = value.toString();
            original = ((ObjectNode) value).deepCopy();
            compact = JSON.createObjectNode().put("role", value.path("role").asText());
            content = value.path("content").asText("");
            serializedPayload = value.size() == 2 && value.has("content") ? content : encoded;
        }

        String fit(int ceiling) {
            if (encoded.length() <= ceiling) {
                return encoded;
            }
            if (!content.isEmpty()) {
                String clipped = fitMiddle(content, ceiling, text -> original.put("content", text).toString());
                if (clipped != null) {
                    return clipped.length() < encoded.length() ? clipped : encoded;
                }
            }
            String clipped = fitMiddle(serializedPayload, ceiling, text -> compact.put("content", text).toString());
            if (clipped == null) {
                clipped = compact.put("content", middle(serializedPayload,
                        serializedPayload.codePointCount(0, serializedPayload.length()), 2)).toString();
            }
            return clipped.length() < encoded.length() ? clipped : encoded;
        }
    }

    private static String fitMiddle(String text, int ceiling, Function<String, String> encode) {
        int size = text.codePointCount(0, text.length());
        int low = 2;
        int high = Math.min(size - 1, ceiling);
        String best = null;
        while (low <= high) {
            int retained = (low + high) >>> 1;
            String candidate = encode.apply(middle(text, size, retained));
            if (candidate.length() <= ceiling) {
                best = candidate;
                low = retained + 1;
            } else {
                high = retained - 1;
            }
        }
        return best;
    }

    private static String middle(String text, int size, int retained) {
        if (size <= retained) {
            return text;
        }
        int head = text.offsetByCodePoints(0, retained / 2);
        int tail = text.offsetByCodePoints(text.length(), -(retained - retained / 2));
        return text.substring(0, head) + "[... " + (size - retained) + " characters omitted ...]" + text.substring(tail);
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
