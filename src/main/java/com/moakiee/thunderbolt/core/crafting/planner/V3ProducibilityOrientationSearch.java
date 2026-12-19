package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * Builds the stock-independent, producibility-ranked DAG view used by V3's own witness passes.
 * The ranking only removes same-cycle routes that point against the selected readiness order.
 * Every resulting count vector is replayed against the original graph before it is returned.
 */
final class V3ProducibilityOrientationSearch {
    static final int MAX_GRAPH_WORK = 65_536;

    record Result<K>(CraftPlan<K> plan, int orientations, int retainedPatterns, boolean cutoff) {}

    private V3ProducibilityOrientationSearch() {}

    /** A necessary O(E) cycle precheck: every directed cycle has an edge to the same/earlier BFS layer. */
    static boolean mayContainCycle(PrimaryInputIndex<?> index) {
        for (int keyId = 0; keyId < index.keys.size(); keyId++) {
            if ((keyId & 255) == 0) PlanningCancellation.check();
            int outputDistance = index.distances[keyId];
            for (int patternId = index.patternStarts[keyId]; patternId < index.patternStarts[keyId + 1]; patternId++) {
                for (int inputAt = index.inputStarts[patternId]; inputAt < index.inputStarts[patternId + 1]; inputAt++) {
                    if (index.distances[index.inputKeys[inputAt]] <= outputDistance) return true;
                }
            }
        }
        return false;
    }

    static <K> Result<K> search(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, CraftPlannerV3.Budget budget) {
        if (amount <= 0 || amount >= Sat.SAT || index == null || index.hasStatefulInputs
                || graph.hasHostFeedbackSeeds() || !graph.seedOnlyKeys().isEmpty())
            return new Result<>(null, 0, 0, false);

        long graphWork = (long) index.keys.size() + index.patternCount + index.inputCount;
        if (graphWork > MAX_GRAPH_WORK) return new Result<>(null, 0, 0, false);
        long rankingWork = graphWork * 3L;
        // SCC analysis and the readiness ranking are non-resumable. Refuse before starting either
        // when their conservative reservation cannot fit the remaining module slice.
        if (rankingWork >= Integer.MAX_VALUE || rankingWork > budget.remaining())
            return new Result<>(null, 0, 0, true);
        var structural = ProducibleRouteOrder.buildStructuralIndex(index);
        if (!structural.hasCycles()) return new Result<>(null, 0, 0, false);

        // rankIndexed visits each pattern and input to build dependencies, fills reverse edges,
        // then settles at most one queue entry per material. Reserve a conservative linear bound
        // before running this non-resumable pass.
        if (!budget.spend((int) rankingWork))
            return new Result<>(null, 0, 0, true);

        var ranked = ProducibleRouteOrder.rankIndexed(graph, structural, index.distancesMap(), false,
                (pattern, input) -> true);
        int[] ordinals = ranked.ordinals();
        int[] components = structural.cycleComponentIds();
        var selected = new HashMap<K, List<CraftPattern<K>>>(Math.max(16, index.keys.size() * 2));
        int retained = 0;
        for (int keyId = 0; keyId < index.keys.size(); keyId++) {
            if ((keyId & 255) == 0) PlanningCancellation.check();
            K output = index.keys.get(keyId);
            int component = components[keyId];
            int ownOrdinal = ordinals[keyId];
            var routes = graph.patternsFor(output);
            var kept = new ArrayList<CraftPattern<K>>(routes.size());
            int patternId = index.patternStarts[keyId];
            for (int routeId = 0; routeId < routes.size(); routeId++, patternId++) {
                if (!budget.spend()) return new Result<>(null, 1, retained, true);
                var pattern = routes.get(routeId);
                boolean followsOrder = true;
                if (component >= 0) {
                    int inputAt = index.inputStarts[patternId];
                    for (var input : pattern.inputs()) {
                        if (!budget.spend()) return new Result<>(null, 1, retained, true);
                        int inputId = index.inputKeys[inputAt++];
                        if (components[inputId] == component
                                && (ownOrdinal < 0 || ordinals[inputId] < 0
                                        || ordinals[inputId] >= ownOrdinal)) {
                            followsOrder = false;
                            break;
                        }
                    }
                }
                if (followsOrder) kept.add(pattern);
            }
            retained += kept.size();
            selected.put(output, kept.isEmpty() ? List.of() : List.copyOf(kept));
        }

        CraftGraph<K> oriented = graph.withPatterns(selected);
        CraftPlan<K> candidate = V3OrientedDagPlanner.tryPlan(oriented, target, amount, budget);
        if (candidate == null || !candidate.feasible() || !candidate.missing().isEmpty())
            return new Result<>(null, 1, retained, budget.refused);
        CraftPlan<K> replayed = CraftPlannerV3.replay(graph, candidate.firings(), target, amount);
        if (replayed == null || !replayed.feasible() || !replayed.missing().isEmpty())
            return new Result<>(null, 1, retained, budget.refused);
        return new Result<>(replayed, 1, retained, budget.refused);
    }
}
