package mealplanner.eval;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;

import mealplanner.app.AppConfig;
import mealplanner.app.AppContext;
import mealplanner.persistence.StorageException;

public final class EvalMain {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    // Reserve time in the runner's 120-second window for routing, the exporter and local work.
    private static final Duration AGENT_BUDGET = Duration.ofSeconds(80);

    private EvalMain() {}

    public static int run() {
        Path workingDir = Path.of("").toAbsolutePath();
        AppConfig configured = AppConfig.load(workingDir, System.getenv());
        if (configured.aiProblem() != null) {
            System.err.println(configured.aiProblem());
            return 1;
        }
        try {
            Path caseRoot = Files.createDirectories(workingDir.resolve("eval-data"));
            Path caseDir = Files.createTempDirectory(caseRoot, "case-");
            AppConfig config = new AppConfig(configured.geminiApiKey(), configured.geminiModel(),
                    configured.geminiBaseUrl(), configured.callTimeout(),
                    shorter(configured.totalTimeout(), AGENT_BUDGET), caseDir);

            try (AppContext app = AppContext.start(config)) {
                EvalSession session = new EvalSession(app.facade(), app.llm(), Clock.systemDefaultZone(),
                        shorter(config.callTimeout(), shorter(config.totalTimeout(), EvalSession.ROUTING_BUDGET)));
                BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
                PrintWriter out = new PrintWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8));
                serve(in, out, session);
                return 0;
            }
        } catch (StorageException | IOException | RuntimeException e) {
            // Exception text can originate in input or provider content. Keep it out of diagnostics.
            System.err.println("MealPlanner evaluation failed. Check the input, agent configuration and data directory.");
            return 1;
        }
    }

    static void serve(BufferedReader in, PrintWriter out, EvalSession session) throws IOException {
        String line;
        while ((line = in.readLine()) != null) {
            JsonNode request = JSON.readTree(line);
            if (request == null || !request.isObject() || !request.path("id").isTextual()
                    || !request.path("input").isTextual() || !request.path("otlp").isObject()) {
                throw new IOException("Expected an Input object with id, input and otlp.");
            }

            EvalSession.Reply reply;
            boolean exported;
            try (EvalTrace trace = new EvalTrace(request.path("otlp"))) {
                Span invocation = trace.startInvocation();
                try {
                    reply = session.answer(request.path("input").textValue());
                    invocation.setStatus(reply.failed() ? StatusCode.ERROR : StatusCode.OK);
                } finally {
                    invocation.end();
                }
                exported = trace.delivered();
            }
            out.println(JSON.createObjectNode().put("id", request.path("id").textValue())
                    .put("output", reply.text()).put("telemetry_export_ok", exported));
            if (out.checkError()) { // PrintWriter.checkError also flushes the line.
                throw new IOException("Reply pipe closed.");
            }
        }
    }

    private static Duration shorter(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }
}
