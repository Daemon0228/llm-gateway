package dev.daemon.gateway.metrics;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.net.http.HttpRequest;
import java.util.function.Supplier;

@Component
public class GatewayTracing {
    private final Tracer tracer;
    private final Propagator propagator;

    public GatewayTracing(ObjectProvider<Tracer> tracerProvider, ObjectProvider<Propagator> propagatorProvider) {
        this.tracer = tracerProvider.getIfAvailable(() -> Tracer.NOOP);
        this.propagator = propagatorProvider.getIfAvailable(() -> Propagator.NOOP);
    }

    public Span currentSpan() {
        return tracer.currentSpan();
    }

    public String currentTraceId() {
        return traceIdOf(tracer.currentSpan());
    }

    public String traceIdOf(Span span) {
        if (span == null || span.context() == null) { return null; }
        String id = span.context().traceId();
        return id != null && id.matches("[0-9a-f]{32}") ? id : null;
    }

    public Span startChild(String name, Span parent) {
        Span span = parent != null ? tracer.nextSpan(parent) : tracer.nextSpan();
        return span.name(name).start();
    }

    public Span startClientChild(String name, Span parent) {
        var builder = tracer.spanBuilder().kind(Span.Kind.CLIENT).name(name);
        if (parent != null && parent.context() != null) {
            builder.setParent(parent.context());
        }
        return builder.start();
    }

    public Tracer.SpanInScope withSpan(Span span) {
        return tracer.withSpan(span);
    }

    public void inject(Span span, HttpRequest.Builder request) {
        if (span == null || span.context() == null) { return; }
        propagator.inject(span.context(), request, HttpRequest.Builder::header);
    }

    public <T> T inChildSpan(String name, Span parent, Supplier<T> action) {
        Span span = startChild(name, parent);
        try (var ignored = tracer.withSpan(span)) {
            return action.get();
        } catch (RuntimeException error) {
            span.error(error);
            throw error;
        } finally {
            span.end();
        }
    }
}
