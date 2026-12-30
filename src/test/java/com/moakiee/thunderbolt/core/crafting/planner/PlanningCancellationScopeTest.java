package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CancellationException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot;
import org.junit.jupiter.api.Test;

class PlanningCancellationScopeTest {
    private static final class Context implements PlanningAttemptContext {
        int checks;
        int reports;

        @Override public long deadlineNanos() { return System.nanoTime() + TimeUnit.MINUTES.toNanos(2); }
        @Override public void checkpoint() { checks++; }
        @Override public void report(PlanningDiagnosticSnapshot snapshot) { reports++; }
    }

    @Test
    void nestedContextsAndDeadlinesRestoreIndependently() {
        var parent = new Context();
        var child = new Context();
        assertFalse(PlanningCancellation.checkpointIfBound());
        try (var candidate = PlanningCancellation.bind(parent);
             var budget = PlanningCancellation.limitOptionalWork(TimeUnit.MINUTES.toNanos(1))) {
            assertEquals(1, parent.checks);
            try (var inner = PlanningCancellation.bind(child);
                 var expired = PlanningCancellation.limitOptionalWork(0)) {
                PlanningCancellation.report(null);
                assertThrows(PlanningCancellation.OptionalWorkLimit.class, PlanningCancellation::check);
                assertTrue(PlanningCancellation.checkpointIfBound());
                assertEquals(3, child.checks);
                assertEquals(1, child.reports);
            }
            PlanningCancellation.report(null);
            assertEquals(1, parent.reports);
            long remaining = PlanningCancellation.remainingNanos(TimeUnit.MINUTES.toNanos(3));
            assertTrue(remaining > 0 && remaining <= TimeUnit.MINUTES.toNanos(1));
        }
        assertFalse(PlanningCancellation.checkpointIfBound());
        assertEquals(42L, PlanningCancellation.remainingNanos(42L));
    }

    @Test
    void optionalWorkWithoutCandidateCannotLeakIntoAnotherThreadOrOutliveItsScope() throws Exception {
        try (var outer = PlanningCancellation.limitOptionalWork(0)) {
            assertFalse(PlanningCancellation.checkpointIfBound());
            var other = new FutureTask<>(() -> PlanningCancellation.remainingNanos(17L));
            Thread.ofPlatform().start(other);
            assertEquals(17L, other.get(5, TimeUnit.SECONDS));
            try (var bound = PlanningCancellation.bind(new Context())) {
                assertThrows(PlanningCancellation.OptionalWorkLimit.class, PlanningCancellation::check);
            }
            assertThrows(PlanningCancellation.OptionalWorkLimit.class, PlanningCancellation::check);
        }
        assertDoesNotThrow(PlanningCancellation::check);
    }

    @Test
    void candidateCancellationStillWinsOverAnExpiredOptionalDeadline() {
        var cancelled = new PlanningAttemptContext() {
            @Override public long deadlineNanos() { return System.nanoTime(); }
            @Override public void checkpoint() { throw new CancellationException("cancelled"); }
            @Override public void report(PlanningDiagnosticSnapshot snapshot) {}
        };
        try (var optional = PlanningCancellation.limitOptionalWork(0);
             var ignored = PlanningCancellation.bind(cancelled)) {
            assertThrows(CancellationException.class, PlanningCancellation::check);
        }
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, PlanningCancellation::check);
        } finally {
            Thread.interrupted();
        }
    }
}
