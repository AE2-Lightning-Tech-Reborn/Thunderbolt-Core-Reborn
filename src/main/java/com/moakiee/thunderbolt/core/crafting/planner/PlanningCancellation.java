package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.concurrent.CancellationException;

import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot;
import com.moakiee.thunderbolt.api.crafting.PlanningExitException;

/** Cooperative cancellation checkpoint shared by adapter and pure planner hot loops. */
public final class PlanningCancellation {
    // Hot loops check both limits together. Bindings are thread-local and the two scopes
    // can nest independently, including optional work outside a candidate.
    private static final ThreadLocal<Limits> CURRENT = new ThreadLocal<>();

    private static final class Limits {
        PlanningAttemptContext context;
        Long optionalDeadline;
    }

    private static Limits limits() {
        var limits = CURRENT.get();
        if (limits == null) {
            limits = new Limits();
            CURRENT.set(limits);
        }
        return limits;
    }

    private static void removeIfEmpty(Limits limits) {
        if (limits.context == null && limits.optionalDeadline == null) CURRENT.remove();
    }

    private PlanningCancellation() {
    }

    public static void check() {
        var limits = CURRENT.get();
        var context = limits == null ? null : limits.context;
        if (context != null) {
            context.checkpoint();
        } else if (Thread.currentThread().isInterrupted()) {
            throw new CancellationException("crafting calculation interrupted");
        }
        Long optional = limits == null ? null : limits.optionalDeadline;
        if (optional != null && System.nanoTime() - optional >= 0L) throw new OptionalWorkLimit();
    }

    /** Runs the bound planning checkpoint and reports whether this is candidate work. */
    public static boolean checkpointIfBound() {
        var limits = CURRENT.get();
        var context = limits == null ? null : limits.context;
        if (context == null) {
            return false;
        }
        context.checkpoint();
        return true;
    }

    public static void report(PlanningDiagnosticSnapshot snapshot) {
        var limits = CURRENT.get();
        var context = limits == null ? null : limits.context;
        if (context != null) {
            context.report(snapshot);
        }
    }

    /** Remaining candidate time, capped for a bounded native solver call. */
    public static long remainingNanos(long capNanos) {
        check();
        long boundedCap = Math.max(0L, capNanos);
        var limits = CURRENT.get();
        if (limits == null) return boundedCap;
        Long optional = limits.optionalDeadline;
        if (optional != null) boundedCap = Math.min(boundedCap, Math.max(0L, optional - System.nanoTime()));
        if (limits.context == null) return boundedCap;
        long remaining = limits.context.deadlineNanos() - System.nanoTime();
        return Math.max(0L, Math.min(boundedCap, remaining));
    }

    /** A nested optional stage may stop itself without swallowing user cancellation or router exits. */
    static Scope limitOptionalWork(long nanos) {
        long duration = remainingNanos(nanos);
        var limits = limits();
        Long previous = limits.optionalDeadline;
        long deadline = System.nanoTime() + duration;
        limits.optionalDeadline = previous != null && deadline - previous > 0L ? previous : deadline;
        return () -> {
            var current = limits();
            current.optionalDeadline = previous;
            removeIfEmpty(current);
        };
    }

    /** Install an absolute stage cutoff without adding elapsed installation time to it. */
    static Scope limitOptionalWorkUntil(long deadline) {
        Scope scope = limitOptionalWork(Math.max(0L, deadline - System.nanoTime()));
        var limits = limits();
        Long installed = limits.optionalDeadline;
        if (installed != null && installed - deadline > 0L) limits.optionalDeadline = deadline;
        return scope;
    }

    static final class OptionalWorkLimit extends RuntimeException {
        private OptionalWorkLimit() { super(null, null, false, false); }
    }

    public static Scope bind(PlanningAttemptContext context) {
        var limits = limits();
        var previous = limits.context;
        limits.context = context;
        return () -> {
            var current = limits();
            current.context = previous;
            removeIfEmpty(current);
        };
    }

    /** A monitor may allow a completed plan to be returned during its cooperative timeout grace. */
    public interface CooperativeBudget extends PlanningAttemptContext {
        boolean canReturnAfter(PlanningExitException exit);
    }

    @FunctionalInterface
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
