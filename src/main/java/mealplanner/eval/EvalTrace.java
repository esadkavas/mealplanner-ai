package mealplanner.eval;

import java.time.Duration;
import java.util.Collection;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;

/** Template-style per-Input exporter with checked delivery, adapted to Jackson. */
final class EvalTrace implements AutoCloseable {
    private static final String AUTH_PREFIX = "Authorization=";
    private static final ContextKey<Tracer> ACTIVE_TRACER = ContextKey.named("mealplanner.eval.tracer");
    private static final Duration EXPORT_TIMEOUT = Duration.ofSeconds(3);

    private final SdkTracerProvider provider;
    private final CheckedExporter exporter;

    EvalTrace(JsonNode settings) {
        this(configure(settings));
    }

    EvalTrace(SpanExporter delegate) {
        exporter = delegate == null ? null : new CheckedExporter(delegate);
        var builder = SdkTracerProvider.builder();
        if (exporter != null) {
            builder.addSpanProcessor(BatchSpanProcessor.builder(exporter)
                    .setScheduleDelay(Duration.ofHours(1))
                    .setExporterTimeout(EXPORT_TIMEOUT)
                    .build());
        }
        provider = builder.build();
    }

    private static SpanExporter configure(JsonNode settings) {
        if (settings.isEmpty()) {
            return null;
        }
        String endpoint = settings.path("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT").asText();
        String protocol = settings.path("OTEL_EXPORTER_OTLP_TRACES_PROTOCOL").asText();
        String headers = settings.path("OTEL_EXPORTER_OTLP_TRACES_HEADERS").asText();
        if (!protocol.equals("http/protobuf") || !headers.startsWith(AUTH_PREFIX + "Bearer ")) {
            System.err.println("Trace settings are incomplete or unsupported.");
            return null;
        }
        try {
            return OtlpHttpSpanExporter.builder()
                    .setEndpoint(endpoint)
                    .addHeader("Authorization", headers.substring(AUTH_PREFIX.length()))
                    .setTimeout(EXPORT_TIMEOUT)
                    .build();
        } catch (IllegalArgumentException e) {
            System.err.println("Trace exporter configuration is invalid.");
            return null;
        }
    }

    static Tracer currentTracer() {
        return Context.current().get(ACTIVE_TRACER);
    }

    EvalSession.Reply invoke(Supplier<EvalSession.Reply> answer) {
        Tracer tracer = provider.get("mealplanner.eval");
        Span invocation = tracer.spanBuilder("invoke_agent mealplanner").setNoParent()
                .setAttribute("gen_ai.operation.name", "invoke_agent")
                .startSpan();
        try (Scope ignored = Context.root().with(ACTIVE_TRACER, tracer).with(invocation).makeCurrent()) {
            EvalSession.Reply reply = answer.get();
            invocation.setStatus(reply.failed() ? StatusCode.ERROR : StatusCode.OK);
            return reply;
        } catch (RuntimeException error) {
            invocation.setStatus(StatusCode.ERROR);
            throw error;
        } finally {
            invocation.end();
        }
    }

    boolean delivered() {
        if (exporter == null || !provider.forceFlush().join(EXPORT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).isSuccess()) {
            return false;
        }
        return !exporter.deliveries.isEmpty()
                && exporter.deliveries.stream().allMatch(CompletableResultCode::isSuccess);
    }

    @Override
    public void close() {
        provider.close();
    }

    private static final class CheckedExporter implements SpanExporter {
        private final SpanExporter delegate;
        private final Collection<CompletableResultCode> deliveries = new ConcurrentLinkedQueue<>();

        CheckedExporter(SpanExporter delegate) {
            this.delegate = delegate;
        }

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            CompletableResultCode delivery = delegate.export(spans);
            deliveries.add(delivery);
            return delivery;
        }

        @Override
        public CompletableResultCode flush() {
            return delegate.flush();
        }

        @Override
        public CompletableResultCode shutdown() {
            return delegate.shutdown();
        }
    }
}
