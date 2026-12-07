package mealplanner.eval;

import java.time.Duration;
import java.util.Collection;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;

/** Template-style per-Input exporter with checked delivery, adapted to Jackson. */
final class EvalTrace implements AutoCloseable {
    private static final String AUTH_PREFIX = "Authorization=";
    private static final Duration EXPORT_TIMEOUT = Duration.ofSeconds(3);

    private final SdkTracerProvider provider;
    private final CheckedExporter exporter;

    EvalTrace(JsonNode settings) {
        exporter = configure(settings);
        var builder = SdkTracerProvider.builder();
        if (exporter != null) {
            builder.addSpanProcessor(SimpleSpanProcessor.create(exporter));
        }
        provider = builder.build();
    }

    private static CheckedExporter configure(JsonNode settings) {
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
            return new CheckedExporter(OtlpHttpSpanExporter.builder()
                    .setEndpoint(endpoint)
                    .addHeader("Authorization", headers.substring(AUTH_PREFIX.length()))
                    .setTimeout(EXPORT_TIMEOUT)
                    .build());
        } catch (IllegalArgumentException e) {
            System.err.println("Trace exporter configuration is invalid.");
            return null;
        }
    }

    Span startInvocation() {
        return provider.get("mealplanner.eval").spanBuilder("invoke_agent mealplanner")
                .setAttribute("gen_ai.operation.name", "invoke_agent")
                .startSpan();
    }

    boolean delivered() {
        if (exporter == null || exporter.delivery == null) {
            return false;
        }
        return exporter.delivery.join(EXPORT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).isSuccess()
                && provider.forceFlush().join(EXPORT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).isSuccess();
    }

    @Override
    public void close() {
        provider.close();
    }

    private static final class CheckedExporter implements SpanExporter {
        private final SpanExporter delegate;
        private volatile CompletableResultCode delivery;

        CheckedExporter(SpanExporter delegate) {
            this.delegate = delegate;
        }

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            delivery = delegate.export(spans);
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
