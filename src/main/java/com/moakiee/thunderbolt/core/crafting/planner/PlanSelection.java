package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.PlannerGraphHelpers.compareGraded;

import java.math.BigInteger;
import java.util.Map;

/** Selection happens after bounded recovery. A cutoff must not invalidate a verified witness. */
final class PlanSelection {
    private PlanSelection() {}

    static <K> CraftPlan<K> markBudgetExhausted(CraftPlan<K> plan) {
        return new CraftPlan<>(
                plan.supported(),
                plan.feasible(),
                plan.firings(),
                plan.usedStock(),
                plan.usedReusableStock(),
                plan.missing(),
                plan.grossDemand(),
                plan.itemsProcessed(),
                true);
    }

    static <K> PlanningResult<K> finish(PlanningResult<K> result, CraftPlan<K> incumbent) {
        var plan = result.plan();
        // A repriced policy may have discarded useful partial stock.
        if (incumbent != null && FeasibleConsumptionOptimizer.improves(plan, incumbent)) plan = incumbent;
        // Keep an incomplete route useful for preview, but retain the exact solver's cutoff
        // even when the ordinary fallback completed with a concrete shortage.
        if (plan.supported() && !plan.feasible() && !plan.budgetExhausted()
                && result.diagnostics().lowWidthCutoffs() > 0) {
            plan = markBudgetExhausted(plan);
        }
        return plan == result.plan() ? result : new PlanningResult<>(plan, result.diagnostics());
    }

    /**
     * Exact planner preference: missing first, then stock use, then recipe executions. Missing and
     * stock are compared as vectors indexed by shortest dependency distance from the requested
     * root. Missing is minimized near-to-far, while stock use is minimized far-to-near: the latter
     * prefers consuming an already-made near-root item over consuming deeper ingredients to remake
     * it, without rewarding a recipe merely for consuming more units. This avoids overflow-prone
     * scalar weights and makes the priority independent of request magnitude.
     */
    static <K> CraftPlan<K> betterPlan(
            CraftPlan<K> current,
            CraftPlan<K> candidate,
            Map<K, Integer> distances) {
        int comparison = compareGraded(
                gradedAmounts(candidate.missing(), Map.of(), distances),
                gradedAmounts(current.missing(), Map.of(), distances),
                false);
        if (comparison < 0) return candidate;
        if (comparison > 0) return current;

        comparison = compareGraded(
                gradedAmounts(candidate.usedStock(), candidate.usedReusableStock(), distances),
                gradedAmounts(current.usedStock(), current.usedReusableStock(), distances),
                true);
        if (comparison < 0) return candidate;
        if (comparison > 0) return current;

        BigInteger candidateExecutions = executionTotal(candidate);
        BigInteger currentExecutions = executionTotal(current);
        return candidateExecutions.compareTo(currentExecutions) < 0 ? candidate : current;
    }

    private static <K> java.util.NavigableMap<Integer, Long> gradedAmounts(
            Map<K, Long> ordinary,
            Map<ReusableStockUsageKey<K>, Long> reusable,
            Map<K, Integer> distances) {
        java.util.NavigableMap<Integer, Long> tiers = new java.util.TreeMap<>();
        for (Map.Entry<K, Long> entry : ordinary.entrySet()) {
            int distance = distances.getOrDefault(entry.getKey(), Integer.MAX_VALUE);
            tiers.merge(distance, entry.getValue(), Sat::add);
        }
        for (Map.Entry<ReusableStockUsageKey<K>, Long> entry : reusable.entrySet()) {
            int distance = distances.getOrDefault(entry.getKey().key(), Integer.MAX_VALUE);
            tiers.merge(distance, entry.getValue(), Sat::add);
        }
        return tiers;
    }

    private static BigInteger executionTotal(CraftPlan<?> plan) {
        return plan.executionCount();
    }
}
