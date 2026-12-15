package com.moakiee.thunderbolt.core.crafting.planner;

import com.moakiee.thunderbolt.core.crafting.planner.flow.BoundedIntegerLinearSolver;
import com.moakiee.thunderbolt.core.crafting.planner.flow.UnitMaterialFlow;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;

/** Tries exact unit batches before recursive allocation on an ordinary material DAG. */
final class UnitBatchDagRecovery<K> {
    static final int MAX_GRAPH_WORK = 24_576;

    private final Map<K, Long> demand = new HashMap<>();
    private final Map<CraftPattern<K>, Long> counts = new IdentityHashMap<>();
    private final Map<K, Long> terminalDemand = new LinkedHashMap<>();
    private final LinkedHashSet<CraftPattern<K>> conversions = new LinkedHashSet<>();
    private final CraftGraph<K> graph;
    private final IntPredicate charge;

    private UnitBatchDagRecovery(CraftGraph<K> graph, IntPredicate charge) {
        this.graph = graph;
        this.charge = charge;
    }

    static <K> boolean admits(CraftGraph<K> graph, K target, long amount, int reachableWork) {
        if (reachableWork > MAX_GRAPH_WORK || amount <= 0L || amount >= Sat.SAT || graph.hasByproducts()
                || graph.hasHostFeedbackSeeds()) return false;
        var assembly = graph.patternsFor(target);
        if (assembly.size() != 1) return false;
        var inputs = assembly.getFirst().inputs();
        if (inputs.size() < 2 || inputs.size() > 128) return false;
        for (var input : inputs) {
            var routes = graph.patternsFor(input.key());
            if (routes.size() > 1 && selectBatch(routes) != null) return true;
        }
        return false;
    }

    static <K> CraftPlan<K> tryPlan(CraftGraph<K> graph, List<K> order, K target, long amount,
            IntPredicate charge, BoundedIntegerLinearSolver.WorkBudget exactBudget) {
        var attempt = new UnitBatchDagRecovery<>(graph, charge);
        if (!attempt.collectBatches(order, target, amount) || !attempt.assignTags(exactBudget)
                || !charge.test(attempt.counts.size())) return null;
        return MaterialDagReplay.tryPlan(graph, attempt.counts, target, amount);
    }

    private boolean collectBatches(List<K> order, K target, long amount) {
        if (!charge.test(order.size())) return false;
        demand.put(target, amount);
        // The planning order puts consumers before suppliers. Aggregate demand before rounding a batch.
        for (int i = 0, size = order.size(); i < size; i++) {
            PlanningCancellation.check();
            K key = order.get(i);
            long needed = demand.getOrDefault(key, 0L);
            if (needed == 0L) continue;
            if (!supply(key, needed)) return false;
        }
        return true;
    }

    private boolean supply(K key, long needed) {
        var routes = graph.patternsFor(key);
        long deficit = Math.max(0L, needed - graph.stock(key));
        if (routes.isEmpty()) {
            if (deficit != 0L) return false;
            if (graph.hasTagConversions()) terminalDemand.put(key, needed);
            return true;
        }
        if (deficit == 0L) return true;
        if (!charge.test(routes.size())) return false;
        if (routes.getFirst().executionCost() == 0) return collectConversions(key, needed, routes);
        var pattern = routes.size() == 1 ? routes.getFirst() : selectBatch(routes);
        if (pattern == null || pattern.hasStatefulInputs() || pattern.executionCost() == 0
                || pattern.outputAmount() >= Sat.SAT) return false;
        return addBatch(pattern, Sat.ceilDiv(deficit, pattern.outputAmount()));
    }

    /** A mixed portfolio can supply its deficit exactly with one identified unit recipe. */
    private static <K> CraftPattern<K> selectBatch(List<CraftPattern<K>> routes) {
        CraftPattern<K> unit = null;
        boolean hasLargerBatch = false;
        for (var pattern : routes) {
            if (pattern.executionCost() == 0) return null;
            if (pattern.outputAmount() == 1L) {
                if (unit != null && unit != pattern) return null;
                unit = pattern;
            } else hasLargerBatch = true;
        }
        return hasLargerBatch ? unit : null;
    }

    private boolean addBatch(CraftPattern<K> pattern, long firings) {
        if (!charge.test(pattern.inputs().size() + 1)) return false;
        for (var input : pattern.inputs()) {
            long total = Sat.add(demand.getOrDefault(input.key(), 0L), Sat.mul(input.amount(), firings));
            if (Sat.isSaturated(total)) return false;
            demand.put(input.key(), total);
        }
        counts.put(pattern, firings);
        return true;
    }

    private boolean collectConversions(K tag, long needed, List<CraftPattern<K>> routes) {
        terminalDemand.put(tag, needed);
        for (var edge : routes) {
            if (edge.executionCost() != 0 || edge.outputAmount() != 1L || edge.inputs().size() != 1
                    || edge.hasStatefulInputs()) return false;
            var input = edge.inputs().getFirst();
            if (input.amount() != 1L || !graph.patternsFor(input.key()).isEmpty()) return false;
            terminalDemand.putIfAbsent(input.key(), 0L);
            conversions.add(edge);
        }
        return true;
    }

    private boolean assignTags(BoundedIntegerLinearSolver.WorkBudget exactBudget) {
        if (conversions.isEmpty()) return true;
        // Direct leaf demand is already in the balance rows. Only surplus stock can feed tags.
        var flow = UnitMaterialFlow.trySolve(graph, new ArrayList<>(terminalDemand.keySet()),
                new ArrayList<>(conversions), terminalDemand, Map.of(), exactBudget);
        if (flow == null || flow.firings() == null) return false;
        counts.putAll(flow.firings());
        return true;
    }
}
