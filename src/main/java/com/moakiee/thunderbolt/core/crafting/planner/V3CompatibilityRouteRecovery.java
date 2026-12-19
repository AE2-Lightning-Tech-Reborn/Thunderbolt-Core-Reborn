package com.moakiee.thunderbolt.core.crafting.planner;

/**
 * A bounded compatibility bridge for a route family that V3's independent cycle
 * orientations do not always retain. It is deliberately admitted only after the
 * V3-specific attempts have failed. The returned vector is replayed by V3 on the
 * original graph before it can be accepted.
 */
final class V3CompatibilityRouteRecovery {
    static final int MAX_WORK = 65_536;
    static final int RESERVE = 4_096;

    private V3CompatibilityRouteRecovery() {}

    static <K> boolean admits(CraftGraph<K> graph, PrimaryInputIndex<K> index,
            int reachableWork, long amount, int sessionLimit) {
        if (sessionLimit <= RESERVE || reachableWork > MAX_WORK || amount <= 0 || amount >= Sat.SAT
                || !graph.hasByproducts() || index == null || index.hasStatefulInputs
                || graph.hasHostFeedbackSeeds() || !graph.seedOnlyKeys().isEmpty()) return false;
        int[] components = index.cyclicComponentIds();
        for (int keyId = 0; keyId < components.length; keyId++) {
            if (components[keyId] >= 0 && graph.ordinaryStock(index.keys.get(keyId)) > 0)
                return true;
        }
        return false;
    }

    static <K> CraftPlan<K> tryPlan(CraftGraph<K> graph, K target, long amount,
            int reachableWork, CraftPlannerV3.Budget budget) {
        int allowance = Math.min(RESERVE, budget.remaining());
        if (allowance <= 0) return null;

        var result = CraftPlannerV2.planDetailed(
                graph, target, amount, CraftPlannerV2.DEFAULT_VISIT_CAP, allowance);
        int spent = Math.max(0, result.diagnostics().consumedSearchBudget());
        if (spent > 0 && !budget.spend(spent))
            throw new IllegalStateException("compatibility recovery budget accounting");

        CraftPlan<K> candidate = result.plan();
        if (candidate == null || !candidate.supported() || !candidate.feasible()
                || !candidate.missing().isEmpty()) return null;
        CraftPlan<K> replayed = CraftPlannerV3.replay(graph, candidate.firings(), target, amount);
        return replayed != null && replayed.supported() && replayed.feasible()
                && replayed.missing().isEmpty() ? replayed : null;
    }
}
