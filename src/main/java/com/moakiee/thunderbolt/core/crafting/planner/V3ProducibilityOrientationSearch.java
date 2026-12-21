package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * Builds producibility-ranked DAG views with and without ordinary inventory as a starting point.
 * The ranking only removes same-cycle routes that point against the selected readiness order.
 * Every resulting count vector is replayed against the original graph before it is returned.
 */
final class V3ProducibilityOrientationSearch {
    static final int MAX_GRAPH_WORK = 65_536;

    record Result<K>(CraftPlan<K> plan, int orientations, int retainedPatterns, boolean cutoff) {}

    private V3ProducibilityOrientationSearch() {}

    /** A necessary O(E) cycle precheck: every directed cycle has an edge to the same/earlier BFS layer. */
    static boolean mayContainCycle(PrimaryInputIndex<?> index) {
        return mayContainCycle(index, null);
    }

    static boolean mayContainCycle(PrimaryInputIndex<?> index, CraftPlannerV3.Budget budget) {
        if (index.hasKnownCycle()) return true;
        for (int key = 0; key < index.keys.size(); key++) {
            if ((key & 255) == 0) PlanningCancellation.check();
            if (budget != null && !budget.spend()) return false;
            int end = index.inputStarts[index.patternStarts[key + 1]];
            for (int at = index.inputStarts[index.patternStarts[key]]; at < end; at++) {
                if ((at & 255) == 0) PlanningCancellation.check();
                if (budget != null && !budget.spend()) return false;
                int input = index.inputKeys[at];
                // A shared leaf may be nearer to the root but has no edge back.
                if (index.distances[input] <= index.distances[key]
                        && index.patternStarts[input] != index.patternStarts[input + 1]) return true;
            }
        }
        return false;
    }

    static <K> Result<K> search(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, CraftPlannerV3.Budget budget) {
        return search(graph, target, amount, index, budget, true);
    }

    static <K> Result<K> searchRegion(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, CraftPlannerV3.Budget budget) {
        return search(graph, target, amount, index, budget, false);
    }

    private static <K> Result<K> search(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, CraftPlannerV3.Budget budget, boolean allowSeeded) {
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

        if (!budget.spend((int) rankingWork)) return new Result<>(null, 0, 0, true);
        var dependencies = new ProducibleRouteOrder.PrimaryDependencies<>(index);
        var first = tryOrientation(graph, target, amount, structural, budget,
                dependencies.rank(graph, false).ordinals(), 1);
        if (!allowSeeded || first.plan() != null || first.cutoff()
                || !hasStockedCycleMember(graph, index, structural)) return first;

        // SCCs and reverse slots are already built. One more settlement visits each
        // material, producer and reverse slot once. Route filtering is charged separately.
        if (!budget.spend((int) graphWork)) return new Result<>(null, 1, first.retainedPatterns(), true);
        var second = tryOrientation(graph, target, amount, structural, budget,
                dependencies.rank(graph, true).ordinals(), 2);
        return new Result<>(second.plan(), 2, first.retainedPatterns() + second.retainedPatterns(), second.cutoff());
    }

    private static <K> Result<K> tryOrientation(CraftGraph<K> graph, K target, long amount,
            ProducibleRouteOrder.StructuralIndex<K> structural, CraftPlannerV3.Budget budget,
            int[] ordinals, int orientation) {
        var index = structural.index();
        int[] components = structural.cycleComponentIds();
        // Follow only retained primary edges from the target. In a large SCC a handful of
        // cuts can disconnect most keys. Do not copy or schedule those unreachable routes.
        var selected = new HashMap<K, List<CraftPattern<K>>>();
        int[] pending = new int[index.keys.size()];
        var seen = new boolean[pending.length];
        seen[0] = true;
        int retained = 0, tail = 1;
        for (int head = 0; head < tail; head++) {
            if ((head & 255) == 0) PlanningCancellation.check();
            int keyId = pending[head];
            K output = index.keys.get(keyId);
            var routes = graph.patternsFor(output);
            if (routes.isEmpty()) continue;
            int component = components[keyId];
            var kept = component < 0 ? null : new ArrayList<CraftPattern<K>>(routes.size());
            int start = index.patternStarts[keyId];
            route: for (int p = start; p < index.patternStarts[keyId + 1]; p++) {
                int from = index.inputStarts[p], to = index.inputStarts[p + 1];
                if (!budget.spend(1 + to - from)) return new Result<>(null, orientation, retained, true);
                if (component >= 0) {
                    for (int slot = from; slot < to; slot++) {
                        int id = index.inputKeys[slot];
                        if (components[id] == component && (ordinals[id] < 0 || ordinals[id] >= ordinals[keyId]))
                            continue route;
                    }
                    kept.add(routes.get(p - start));
                }
                retained++;
                for (int slot = from; slot < to; slot++) {
                    int id = index.inputKeys[slot];
                    if (!seen[id]) {
                        pending[tail++] = id;
                        seen[id] = true;
                    }
                }
            }
            if (kept == null || kept.size() == routes.size()) selected.put(output, routes);
            else if (!kept.isEmpty()) selected.put(output, kept);
        }

        CraftGraph<K> oriented = graph.withPatterns(selected);
        CraftPlan<K> candidate = V3OrientedDagPlanner.tryPlan(oriented, target, amount, budget);
        if (candidate == null || !candidate.feasible() || !candidate.missing().isEmpty())
            return new Result<>(null, orientation, retained, budget.refused);
        CraftPlan<K> replayed = CraftPlannerV3.replay(graph, candidate.firings(), target, amount);
        if (replayed == null || !replayed.feasible() || !replayed.missing().isEmpty())
            return new Result<>(null, orientation, retained, budget.refused);
        return new Result<>(replayed, orientation, retained, budget.refused);
    }

    private static <K> boolean hasStockedCycleMember(CraftGraph<K> graph, PrimaryInputIndex<K> index,
            ProducibleRouteOrder.StructuralIndex<K> structural) {
        int[] components = structural.cycleComponentIds();
        for (int keyId = 0; keyId < components.length; keyId++) {
            if (components[keyId] >= 0 && graph.ordinaryStock(index.keys.get(keyId)) > 0) return true;
        }
        return false;
    }
}
