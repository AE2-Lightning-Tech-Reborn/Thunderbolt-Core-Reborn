package com.moakiee.thunderbolt.core.crafting.planner;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class V3SearchSchedulerTest {
    @Test
    void experimentalDefaultQuantumUsesTheValidatedShortBudgetSlice() {
        String previous = System.getProperty("thunderbolt.plannerV3.searchQuantum");
        System.clearProperty("thunderbolt.plannerV3.searchQuantum");
        try {
            var budget = new CraftPlannerV3.Budget(2_048);
            var observed = new int[]{0};
            var scheduler = new V3SearchScheduler(budget::remaining, () -> observed[0] > 0);
            scheduler.add(new V3SearchScheduler.Task() {
                public int minimumWork() { return 1; }
                public V3SearchScheduler.Step advance(int quantum) {
                    observed[0] = quantum;
                    assertTrue(budget.spend(1));
                    return new V3SearchScheduler.Step(1, true, false);
                }
            });
            scheduler.run();
            assertEquals(1_024, observed[0]);
        } finally {
            if (previous == null) System.clearProperty("thunderbolt.plannerV3.searchQuantum");
            else System.setProperty("thunderbolt.plannerV3.searchQuantum", previous);
        }
    }

    @Test
    void temporarilyDisabledTasksKeepTheirStateForTheNextSlice() {
        var budget = new CraftPlannerV3.Budget(100);
        var enabled = new boolean[]{false};
        var task = new CountingTask(budget, 20, 1, 1);
        var scheduler = new V3SearchScheduler(budget::remaining, () -> false, 3);
        scheduler.add(new V3SearchScheduler.Task() {
            public boolean enabled() { return enabled[0]; }
            public int minimumWork() { return task.minimumWork(); }
            public V3SearchScheduler.Step advance(int quantum) { return task.advance(quantum); }
        });
        scheduler.run();
        assertEquals(0, task.calls);
        enabled[0] = true;
        scheduler.run();
        assertEquals(20, task.work);
        assertEquals(20, budget.used);
    }

    @Test
    void continuationsShareTheCounterAndRetainTheirPositions() {
        var budget = new CraftPlannerV3.Budget(1_000);
        var first = new CountingTask(budget, 150, 1, 1);
        var second = new CountingTask(budget, 250, 1, 1);
        var scheduler = new V3SearchScheduler(budget::remaining, () -> false, 3);
        scheduler.add(first);
        scheduler.add(second);
        scheduler.run();
        assertEquals(150, first.work);
        assertEquals(250, second.work);
        assertEquals(400, budget.used);
        assertFalse(budget.refused);
        assertTrue(first.calls > 1 && second.calls > 1);
    }

    @Test
    void weightedServicePreservesExplorationOnLongPlateaus() {
        var budget = new CraftPlannerV3.Budget(20_000);
        var favored = new CountingTask(budget, Integer.MAX_VALUE, 4, 1);
        var explorer = new CountingTask(budget, Integer.MAX_VALUE, 0.25, 1);
        var scheduler = new V3SearchScheduler(budget::remaining, () -> false, 32);
        scheduler.add(favored);
        scheduler.add(explorer);
        scheduler.run();
        assertEquals(20_000, budget.used);
        assertTrue(favored.work > 15 * explorer.work);
        assertTrue(explorer.work > 1_000);
        assertFalse(budget.refused);
    }

    @Test
    void learnedPriorsChangeDictionaryOrderWithoutChangingItsTotalBudgetShare() {
        var budget = new CraftPlannerV3.Budget(30_000);
        var favored = new GroupedCountingTask(budget, 4);
        var explored = new GroupedCountingTask(budget, 1);
        var material = new CountingTask(budget, Integer.MAX_VALUE, 1, 1);
        var scheduler = new V3SearchScheduler(budget::remaining, () -> false, 32);
        scheduler.add(favored);
        scheduler.add(explored);
        scheduler.add(material);
        scheduler.run();
        assertEquals(30_000, budget.used);
        assertTrue(favored.work > explored.work * 2, favored.work + "/" + explored.work + "/" + material.work);
        assertTrue(favored.work + explored.work < 21_500, favored.work + "/" + explored.work + "/" + material.work);
        assertTrue(favored.work + explored.work > 18_500, favored.work + "/" + explored.work + "/" + material.work);
        assertEquals(2.0 / 3.0, (double) (favored.work + explored.work) / budget.used, 0.05);
    }

    @Test
    void indivisibleScansCanExceedAQuantumAndNeverExceedTheBudget() {
        var budget = new CraftPlannerV3.Budget(100);
        var task = new CountingTask(budget, Integer.MAX_VALUE, 1, 33);
        var scheduler = new V3SearchScheduler(budget::remaining, () -> false, 1);
        scheduler.add(task);
        scheduler.run();
        assertEquals(99, budget.used);
        assertEquals(3, task.calls);
        assertFalse(budget.refused);
    }

    @Test
    void verifiedCompletionStopsOtherTasksBeforeTheyAreInitialized() {
        var budget = new CraftPlannerV3.Budget(100);
        var first = new CountingTask(budget, 1, 1, 1);
        var second = new CountingTask(budget, 100, 1, 1);
        var scheduler = new V3SearchScheduler(budget::remaining, () -> first.work == 1, 1);
        scheduler.add(first);
        scheduler.add(second);
        scheduler.run();
        assertEquals(1, budget.used);
        assertEquals(0, second.calls);
    }

    @Test
    void zeroWorkMayOnlyFinishOrExposeAnUnaffordableNextOperation() {
        var budget = new CraftPlannerV3.Budget(100);
        var scheduler = new V3SearchScheduler(budget::remaining, () -> false);
        scheduler.add(new V3SearchScheduler.Task() {
            public int minimumWork() { return 1; }
            public V3SearchScheduler.Step advance(int quantum) { return new V3SearchScheduler.Step(0, false, false); }
        });
        assertThrows(IllegalStateException.class, scheduler::run);
    }

    @Test
    void cancellationPropagatesWithoutBeingConvertedToAResult() {
        var budget = new CraftPlannerV3.Budget(100);
        var scheduler = new V3SearchScheduler(budget::remaining, () -> false);
        scheduler.add(new CountingTask(budget, 100, 1, 1));
        Thread.currentThread().interrupt();
        try { assertThrows(CancellationException.class, scheduler::run); }
        finally { Thread.interrupted(); }
        assertEquals(0, budget.used);
    }

    private static final class CountingTask implements V3SearchScheduler.Task {
        final CraftPlannerV3.Budget budget;
        final int limit, atomic;
        final double weight;
        int work, calls;

        CountingTask(CraftPlannerV3.Budget budget, int limit, double weight, int atomic) {
            this.budget = budget;
            this.limit = limit;
            this.weight = weight;
            this.atomic = atomic;
        }
        public int minimumWork() { return atomic; }
        public double prior(int spent) { return weight; }
        public V3SearchScheduler.Step advance(int quantum) {
            calls++;
            int charge = Math.min(limit - work, Math.min(budget.remaining(), Math.max(atomic, quantum)));
            charge -= charge % atomic;
            assertTrue(budget.spend(charge));
            work += charge;
            return new V3SearchScheduler.Step(charge, work == limit, false);
        }
    }

    private static final class GroupedCountingTask implements V3SearchScheduler.Task {
        final CraftPlannerV3.Budget budget;
        final double weight;
        int work;

        GroupedCountingTask(CraftPlannerV3.Budget budget, double weight) {
            this.budget = budget;
            this.weight = weight;
        }
        public int minimumWork() { return 1; }
        public int weightGroup() { return 1; }
        public double prior(int spent) { return weight; }
        public V3SearchScheduler.Step advance(int quantum) {
            int charge = Math.min(budget.remaining(), quantum);
            assertTrue(budget.spend(charge));
            work += charge;
            return new V3SearchScheduler.Step(charge, false, false);
        }
    }
}
