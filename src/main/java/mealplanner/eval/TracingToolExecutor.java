package mealplanner.eval;

import static mealplanner.eval.TraceAttributes.JSON;

import java.util.List;
import java.util.function.Supplier;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;

import mealplanner.agent.TaskType;
import mealplanner.agent.ToolCall;
import mealplanner.agent.ToolExecutor;
import mealplanner.agent.ToolResult;
import mealplanner.agent.ToolScope;
import mealplanner.agent.ToolSpec;

final class TracingToolExecutor implements ToolExecutor {
    private final ToolExecutor delegate;
    private final TraceAttributes attributes;

    TracingToolExecutor(ToolExecutor delegate, TraceAttributes attributes) {
        this.delegate = delegate;
        this.attributes = attributes;
    }

    @Override
    public List<ToolSpec> specsFor(TaskType task) {
        return delegate.specsFor(task);
    }

    @Override
    public ToolResult execute(ToolCall call, ToolScope scope) {
        return trace(call, () -> delegate.execute(call, scope));
    }

    @Override
    public ToolResult reject(ToolCall call, String reason) {
        return trace(call, () -> delegate.reject(call, reason));
    }

    private ToolResult trace(ToolCall call, Supplier<ToolResult> run) {
        Tracer tracer = EvalTrace.currentTracer();
        if (tracer == null) {
            return run.get();
        }
        String name = attributes.safeText(call.name());
        Span span = tracer.spanBuilder("execute_tool " + name)
                .setAttribute("gen_ai.operation.name", "execute_tool")
                .setAttribute("gen_ai.tool.name", name)
                .startSpan();
        try {
            attributes.json(span, "gen_ai.tool.call.arguments",
                    call.arguments() == null || call.arguments().isMissingNode() ? JSON.createObjectNode() : call.arguments());
            ToolResult result = run.get();
            var payload = JSON.createObjectNode().put("ok", result.success());
            if (result.success()) {
                payload.set("data", result.data());
            } else {
                var errors = payload.putArray("errors");
                result.errors().forEach(errors::add);
            }
            attributes.json(span, "gen_ai.tool.call.result", payload);
            span.setStatus(result.success() ? StatusCode.OK : StatusCode.ERROR);
            return result;
        } catch (RuntimeException error) {
            span.setStatus(StatusCode.ERROR);
            attributes.json(span, "gen_ai.tool.call.result",
                    JSON.createObjectNode().put("ok", false).put("error", error.getClass().getName()));
            throw error;
        } finally {
            span.end();
        }
    }
}
