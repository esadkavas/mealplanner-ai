package mealplanner.agent;

import java.time.Instant;

import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;

/** Shares one evaluation input deadline across routing and all subsequent agent calls. */
public final class InputDeadline {
    private static final ContextKey<Instant> DEADLINE = ContextKey.named("mealplanner.input-deadline");

    private InputDeadline() {}

    public static Scope open(Instant deadline) {
        return Context.current().with(DEADLINE, cap(deadline)).makeCurrent();
    }

    public static Instant cap(Instant deadline) {
        Instant inputDeadline = Context.current().get(DEADLINE);
        return inputDeadline != null && inputDeadline.isBefore(deadline) ? inputDeadline : deadline;
    }

    public static boolean active() {
        return Context.current().get(DEADLINE) != null;
    }
}
