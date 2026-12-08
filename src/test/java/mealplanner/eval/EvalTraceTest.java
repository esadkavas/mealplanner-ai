package mealplanner.eval;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.nio.charset.StandardCharsets;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import mealplanner.app.AppConfig;
import mealplanner.app.AppContext;
import mealplanner.domain.AppState;

public class EvalTraceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MODEL = "model-fixture";
    private static final String KEY = "fake-api-key-evidence-test";

    @Rule
    public TemporaryFolder data = new TemporaryFolder();

    @Test
    public void planExportsActualModelAndToolMessagesInOneTrace() throws Exception {
        try (GeminiFixture gemini = new GeminiFixture(); AppContext app = start(gemini)) {
            String entries = entries(app);
            scriptPlan(gemini, entries);
            List<SpanData> spans = run(app, "Plan one dinner for two.", false);
            assertEquals(List.of("chat " + MODEL, "chat " + MODEL, "execute_tool searchRecipes",
                    "chat " + MODEL, "execute_tool checkPlan", "chat " + MODEL, "chat " + MODEL,
                    "invoke_agent mealplanner"), spans.stream().map(SpanData::getName).toList());
            assertHierarchy(spans, StatusCode.OK);

            SpanData route = spans.getFirst();
            assertEquals("chat", attr(route, "gen_ai.operation.name"));
            assertEquals(MODEL, attr(route, "gen_ai.request.model"));
            assertEquals(MODEL + "-version", attr(route, "gen_ai.response.model"));
            assertEquals(Long.valueOf(31), route.getAttributes().get(AttributeKey.longKey("gen_ai.usage.input_tokens")));
            assertEquals(Long.valueOf(9), route.getAttributes().get(AttributeKey.longKey("gen_ai.usage.output_tokens")));
            JsonNode input = JSON.readTree(attr(route, "gen_ai.input.messages"));
            assertEquals("system", input.get(0).path("role").asText());
            assertTrue(input.get(1).path("content").asText().contains("Plan one dinner for two."));
            JsonNode routed = JSON.readTree(attr(route, "gen_ai.output.messages")).get(0);
            assertEquals("assistant", routed.path("role").asText());
            assertTrue(routed.path("content").asText().contains("create_plan"));

            SpanData search = spans.get(2);
            assertEquals(StatusCode.OK, search.getStatus().getStatusCode());
            assertEquals("searchRecipes", attr(search, "gen_ai.tool.name"));
            assertEquals("lentil", JSON.readTree(attr(search, "gen_ai.tool.call.arguments")).path("text").asText());
            assertTrue(JSON.readTree(attr(search, "gen_ai.tool.call.result")).path("ok").asBoolean());
            assertTrue(attr(spans.get(1), "gen_ai.output.messages").contains("tool_calls"));
            assertTrue(attr(spans.get(3), "gen_ai.input.messages").contains("\"role\":\"tool\""));
            assertTrue(attr(spans.get(6), "gen_ai.input.messages").contains("Tool calls and results"));
            assertTrue(attr(spans.get(6), "gen_ai.output.messages").contains("A simple dinner."));
            assertTrue(gemini.replies.isEmpty());
        }
    }

    @Test
    public void agentProviderFailureExportsErrorForModelAndInvocation() throws Exception {
        try (GeminiFixture gemini = new GeminiFixture(); AppContext app = start(gemini)) {
            gemini.text("{\"operation\":\"recommend\",\"request\":\"Dinner\"}");
            gemini.replies.add(new Response(503, "{\"error\":{\"message\":\"" + KEY + "\"}}"));
            gemini.replies.add(new Response(503, "{\"error\":{\"message\":\"" + KEY + "\"}}"));
            List<SpanData> spans = run(app, "Recommend a dinner.", true);
            assertEquals(4, spans.size());
            assertHierarchy(spans, StatusCode.ERROR);
            for (SpanData attempt : spans.subList(1, 3)) {
                assertEquals("chat " + MODEL, attempt.getName());
                assertEquals(StatusCode.ERROR, attempt.getStatus().getStatusCode());
            }
            assertFalse(spans.toString().contains(KEY));
            assertFalse(spans.toString().contains(gemini.baseUrl()));
        }
    }

    @Test
    public void rejectedAndInvalidCallsEachExportErrorWithoutExecutingRejectedBatch() throws Exception {
        try (GeminiFixture gemini = new GeminiFixture(); AppContext app = start(gemini)) {
            String alias = recipeAlias(app);
            gemini.text("{\"operation\":\"recommend\",\"request\":\"Dinner\"}");
            gemini.calls(call("readProfile", "{}"), call("readPantry", "{}"));
            gemini.calls(call("unknownTool", "{}"));
            gemini.calls(call("searchRecipes", "{}"));
            gemini.text("READY");
            gemini.text("""
                    {"status":"OK","message":"","appliedConstraints":{"maxMinutes":0,
                    "mustIncludeIngredientIds":[],"avoidIngredientIds":[]},
                    "recommendations":[{"recipeId":"%s","reason":"A simple dinner."}]}
                    """.formatted(alias));
            List<SpanData> spans = run(app, "Recommend a dinner.", false);
            assertHierarchy(spans, StatusCode.OK);
            List<SpanData> tools = spans.stream().filter(span -> span.getName().startsWith("execute_tool ")).toList();
            assertEquals(List.of("execute_tool readProfile", "execute_tool readPantry", "execute_tool unknownTool",
                    "execute_tool searchRecipes"), tools.stream().map(SpanData::getName).toList());
            for (SpanData rejected : tools.subList(0, 2)) {
                assertEquals(StatusCode.ERROR, rejected.getStatus().getStatusCode());
                assertTrue(attr(rejected, "gen_ai.tool.call.result").contains("Only one tool call per step"));
                assertFalse(JSON.readTree(attr(rejected, "gen_ai.tool.call.result")).path("ok").asBoolean());
            }
            assertEquals(StatusCode.ERROR, tools.get(2).getStatus().getStatusCode());
            assertTrue(attr(tools.get(2), "gen_ai.tool.call.result").contains("Unknown or unavailable tool"));
            assertEquals(StatusCode.OK, tools.get(3).getStatus().getStatusCode());
        }
    }

    @Test
    public void oversizedMessagesStayValidJsonAndOmitTheCredential() throws Exception {
        try (GeminiFixture gemini = new GeminiFixture(); AppContext app = start(gemini)) {
            String large = KEY + " \"é🙂".repeat(9_000);
            gemini.text(JSON.createObjectNode().put("operation", "unsupported").put("message", large).toString());
            List<SpanData> spans = run(app, "A request containing " + KEY, false);
            SpanData model = spans.getFirst();
            String input = attr(model, "gen_ai.input.messages");
            String output = attr(model, "gen_ai.output.messages");
            assertTrue(input.contains("[redacted]"));
            assertFalse(input.contains(KEY));
            assertFalse(output.contains(KEY));
            assertTrue(output.length() <= 16_000);
            assertTrue(JSON.readTree(output).isArray());
            assertTrue(output.contains("characters omitted ...]"));
            assertEquals(Boolean.TRUE, model.getAttributes().get(AttributeKey.booleanKey("gen_ai.output.messages.truncated")));
        }
    }

    @Test
    public void longRoutingContextKeepsTheCurrentMessageAndTheStartOfTheContext() throws Exception {
        try (GeminiFixture gemini = new GeminiFixture(); AppContext app = start(gemini)) {
            EvalSession session = new EvalSession(app.facade(), app.model(), Clock.systemUTC(), Duration.ofSeconds(4));
            for (int i = 0; i < 4; i++) {
                gemini.text(JSON.createObjectNode().put("operation", "unsupported")
                        .put("message", "Earlier answer. ".repeat(120)).toString());
                session.answer("Earlier request. ".repeat(110));
            }
            gemini.text("{\"operation\":\"show_pantry\"}");
            String currentMessage = "What is in my pantry right now?";
            var exporter = InMemorySpanExporter.create();
            try (EvalTrace trace = new EvalTrace(exporter)) {
                trace.invoke(() -> session.answer(currentMessage));
                assertTrue(trace.delivered());
                SpanData model = exporter.getFinishedSpanItems().getFirst();
                String input = attr(model, "gen_ai.input.messages");
                JsonNode messages = JSON.readTree(input);
                assertEquals(2, messages.size());
                assertEquals("system", messages.get(0).path("role").asText());
                assertEquals("user", messages.get(1).path("role").asText());
                String context = messages.get(1).path("content").asText();
                assertTrue(context.startsWith("{\"today\":"));
                assertTrue(context.contains("characters omitted ...]"));
                assertTrue(context.endsWith("\"currentMessage\":\"" + currentMessage + "\"}"));
                assertTrue(input.length() <= 16_000);
                assertEquals(Boolean.TRUE, model.getAttributes().get(
                        AttributeKey.booleanKey("gen_ai.input.messages.truncated")));
            }
        }
    }

    @Test
    public void truncationShortensTheLongestBodiesAndKeepsAllToolMessages() throws Exception {
        ArrayNode messages = JSON.createArrayNode();
        messages.addObject().put("role", "user").put("content", "original request");
        messages.addObject().put("role", "tool").put("tool_call_id", "first-tool")
                .put("content", "first start " + "🙂".repeat(12_000) + " first end");
        messages.addObject().put("role", "tool").put("tool_call_id", "second-tool")
                .put("content", "second start " + "\"".repeat(12_000) + " second end");
        messages.addObject().put("role", "tool").put("tool_call_id", "latest-tool")
                .put("content", "newest tool result");
        var exporter = InMemorySpanExporter.create();
        try (EvalTrace trace = new EvalTrace(exporter)) {
            trace.invoke(() -> {
                new TraceAttributes("").messages(Span.current(), "gen_ai.input.messages", messages);
                return EvalSession.Reply.ok("");
            });
            assertTrue(trace.delivered());
            String input = attr(exporter.getFinishedSpanItems().getFirst(), "gen_ai.input.messages");
            assertTrue(input.length() <= 16_000);
            JsonNode captured = JSON.readTree(input);
            assertEquals(4, captured.size());
            assertEquals(messages.get(0), captured.get(0));
            assertEquals(messages.get(3), captured.get(3));
            for (int i = 1; i <= 2; i++) {
                String label = i == 1 ? "first" : "second";
                assertEquals(label + "-tool", captured.get(i).path("tool_call_id").asText());
                String body = captured.get(i).path("content").asText();
                assertTrue(body.startsWith(label + " start "));
                assertTrue(body.endsWith(" " + label + " end"));
                assertTrue(body.contains("characters omitted ...]"));
            }
        }
    }

    @Test
    public void routingRequestSendsOrderedTypedPlanSchemaAndUsesTomorrowForUnstatedDate() throws Exception {
        try (GeminiFixture gemini = new GeminiFixture(); AppContext app = start(gemini)) {
            gemini.text("""
                    {"operation":"create_plan","parameters":{"days":3,"slots":["dinner"],"servings":null,"noRepeat":true}}
                    """);
            String alias = recipeAlias(app);
            AppState state = app.facade().snapshot();
            String curry = state.getRecipes().values().stream()
                    .filter(recipe -> recipe.getTitle().equals("Chickpea Coconut Curry"))
                    .map(recipe -> state.recipeAlias(recipe.getId())).findFirst().orElseThrow();
            String tacos = state.getRecipes().values().stream()
                    .filter(recipe -> recipe.getTitle().equals("Black Bean Tacos"))
                    .map(recipe -> state.recipeAlias(recipe.getId())).findFirst().orElseThrow();
            gemini.calls(call("searchRecipes", "{}"));
            gemini.text("READY");
            gemini.text("""
                    {"status":"OK","message":"","explanation":"Three distinct dinners.","entries":[
                    {"day":1,"slot":"DINNER","recipeId":"%s"},{"day":2,"slot":"DINNER","recipeId":"%s"},
                    {"day":3,"slot":"DINNER","recipeId":"%s"}]}
                    """.formatted(alias, curry, tacos));
            Clock clock = Clock.fixed(Instant.parse("2026-12-07T12:00:00Z"), ZoneOffset.UTC);
            EvalSession session = new EvalSession(app.facade(), app.model(), clock, Duration.ofSeconds(4));
            String answer = session.answer("Plan dinners for the next 3 days, no repeats.").text();
            assertTrue(answer, answer.contains("starts 2026-12-08, 3 day(s), 2 serving(s) per meal, no repeats"));
            assertTrue(answer, answer.contains("Defaults used: start date 2026-12-08 (tomorrow), household servings (2)."));

            JsonNode body = JSON.readTree(gemini.requests.getFirst());
            JsonNode schema = body.at("/generationConfig/responseSchema");
            JsonNode plan = schema.at("/anyOf/0");
            JsonNode fields = plan.at("/properties/parameters/properties");
            assertEquals("OBJECT", plan.path("type").asText());
            assertEquals(JSON.readTree("[\"operation\",\"parameters\"]"), plan.path("propertyOrdering"));
            assertEquals("create_plan", plan.at("/properties/operation/enum/0").asText());
            assertEquals(JSON.readTree("[\"days\",\"slots\",\"servings\",\"noRepeat\"]"),
                    plan.at("/properties/parameters/required"));
            assertEquals("INTEGER", fields.at("/days/type").asText());
            assertEquals("ARRAY", fields.at("/slots/type").asText());
            assertEquals("STRING", fields.at("/slots/items/type").asText());
            assertEquals("INTEGER", fields.at("/servings/type").asText());
            assertEquals("BOOLEAN", fields.at("/noRepeat/type").asText());
            for (String field : List.of("days", "slots", "servings", "noRepeat")) {
                assertTrue(fields.path(field).path("nullable").asBoolean());
            }
            assertTrue(fields.path("startDate").path("description").asText().contains("otherwise omit"));
            assertEquals(0, body.at("/generationConfig/temperature").intValue());
            assertEquals("OBJECT", schema.at("/anyOf/1/properties/parameters/type").asText());
            assertFalse(schema.at("/anyOf/1/properties/operation/enum").toString().contains("create_plan"));
            assertTrue(JSON.readTree(gemini.requests.getLast()).at("/generationConfig/temperature").isMissingNode());
        }
    }

    private AppContext start(GeminiFixture gemini) throws Exception {
        TraceAttributes attributes = new TraceAttributes(KEY);
        AppConfig config = new AppConfig(KEY, MODEL, gemini.baseUrl(), Duration.ofSeconds(4),
                Duration.ofSeconds(12), data.newFolder().toPath());
        return AppContext.start(config, model -> new TracingLLMClient(model, attributes),
                tools -> new TracingToolExecutor(tools, attributes));
    }

    private static List<SpanData> run(AppContext app, String input, boolean failed) {
        var exporter = InMemorySpanExporter.create();
        try (EvalTrace trace = new EvalTrace(exporter)) {
            EvalSession session = new EvalSession(app.facade(), app.model(), Clock.systemUTC(), Duration.ofSeconds(4));
            EvalSession.Reply reply = trace.invoke(() -> session.answer(input));
            assertEquals(reply.text(), failed, reply.failed());
            assertTrue(trace.delivered());
            return exporter.getFinishedSpanItems();
        }
    }

    private static void assertHierarchy(List<SpanData> spans, StatusCode status) {
        SpanData invocation = spans.getLast();
        assertEquals("invoke_agent mealplanner", invocation.getName());
        assertEquals("invoke_agent", attr(invocation, "gen_ai.operation.name"));
        assertFalse(invocation.getParentSpanContext().isValid());
        assertEquals(status, invocation.getStatus().getStatusCode());
        for (SpanData child : spans.subList(0, spans.size() - 1)) {
            assertEquals(invocation.getTraceId(), child.getTraceId());
            assertEquals(invocation.getSpanId(), child.getParentSpanId());
        }
    }

    private static String attr(SpanData span, String name) {
        return span.getAttributes().get(AttributeKey.stringKey(name));
    }

    private static String recipeAlias(AppContext app) {
        AppState state = app.facade().snapshot();
        return state.getRecipes().values().stream().filter(recipe -> recipe.getTitle().equals("Red Lentil Soup"))
                .map(recipe -> state.recipeAlias(recipe.getId())).findFirst().orElseThrow();
    }

    private static String entries(AppContext app) {
        return "[{\"day\":1,\"slot\":\"DINNER\",\"recipeId\":\"" + recipeAlias(app) + "\"}]";
    }

    private static void scriptPlan(GeminiFixture gemini, String entries) throws Exception {
        gemini.text("""
                {"operation":"create_plan","startDate":"2026-12-08","days":1,
                "slots":["dinner"],"servings":2,"noRepeat":false}
                """);
        gemini.calls(call("searchRecipes", "{\"text\":\"lentil\"}"));
        gemini.calls(call("checkPlan", "{\"entries\":" + entries + "}"));
        gemini.text("READY");
        gemini.text("""
                {"status":"OK","message":"","explanation":"A simple dinner.","entries":%s}
                """.formatted(entries));
    }

    private static ObjectNode call(String name, String arguments) throws Exception {
        ObjectNode part = JSON.createObjectNode();
        part.putObject("functionCall").put("name", name).put("id", name + "-id")
                .set("args", JSON.readTree(arguments));
        return part;
    }

    private record Response(int status, String text) {}

    private static final class GeminiFixture implements AutoCloseable {
        private final HttpServer server;
        private final Deque<Response> replies = new ConcurrentLinkedDeque<>();
        private final Deque<String> requests = new ConcurrentLinkedDeque<>();

        GeminiFixture() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::respond);
            server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1beta";
        }

        void text(String text) {
            calls(JSON.createObjectNode().put("text", text));
        }

        void calls(ObjectNode... parts) {
            ObjectNode body = JSON.createObjectNode().put("modelVersion", MODEL + "-version");
            body.putObject("usageMetadata").put("promptTokenCount", 31).put("candidatesTokenCount", 7)
                    .put("thoughtsTokenCount", 2);
            ArrayNode responseParts = body.putArray("candidates").addObject().put("finishReason", "STOP")
                    .putObject("content").put("role", "model").putArray("parts");
            for (ObjectNode part : parts) {
                responseParts.add(part);
            }
            replies.add(new Response(200, body.toString()));
        }

        private void respond(HttpExchange exchange) throws IOException {
            try (exchange) {
                requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                Response reply = replies.poll();
                if (reply == null) {
                    reply = new Response(500, "{}");
                }
                byte[] bytes = reply.text().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(reply.status(), bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
