package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Solves the acyclic view selected by producibility ranking with V3's material and joint-product
 * searches, retaining a bounded linear witness fallback when those models decline. The orientation
 * is only a search restriction. The caller replays every witness against the uncut graph.
 */
final class V3OrientedDagPlanner {
    private V3OrientedDagPlanner() {}

    static <K> CraftPlan<K> tryPlan(CraftGraph<K> graph, K target, long amount,
            CraftPlannerV3.Budget budget) {
        if (amount <= 0 || amount >= Sat.SAT || graph.hasHostFeedbackSeeds()
                || !graph.seedOnlyKeys().isEmpty()) return null;

        var scan = PrimaryInputIndex.scanReachable(graph, target, V3CycleOrientationSearch.MAX_GRAPH_WORK);
        if (scan.work() > V3CycleOrientationSearch.MAX_GRAPH_WORK || !budget.spend(scan.work())) return null;
        var index = scan.index();
        // Small multi-route DAGs intentionally skip the full index in scanReachable. This module
        // needs the indexed topological order, so materialize it explicitly and charge the second
        // traversal to the same local budget. Without this, the useful ranked orientation is
        // silently discarded exactly when cutting its last cycle makes the scan lightweight.
        if (index == null) {
            if (!budget.spend(scan.work())) return null;
            index = PrimaryInputIndex.build(graph, target);
        }
        if (index.hasStatefulInputs) return null;
        int indexWork = index.keys.size() + index.patternCount + index.inputCount;
        if (!budget.spend(indexWork)) return null;
        int[] topological = V3MaterialSearch.topologicalOrder(index);
        if (topological == null) return null;

        // For ordinary DAGs without relevant side outputs, let V3's integer material solver
        // optimize the oriented graph first. Keep half the module allowance for the linear
        // witness fallback, which also handles internal byproduct scheduling that this model
        // deliberately does not admit. A failed or unresolved reduced solve is never a proof
        // about the original graph.
        if (!graph.hasByproducts() && budget.remaining() >= 2) {
            var materialBudget = budget.slice(budget.remaining() / 2);
            if (materialBudget.spend(indexWork)) {
                var material = V3MaterialSearch.compileAdmitted(graph, target, index);
                if (material != null) {
                    var outcome = material.solve(amount, materialBudget);
                    var candidate = outcome.plan();
                    if (candidate != null && candidate.feasible() && candidate.missing().isEmpty()) return candidate;
                }
            }
        } else if (graph.hasByproducts() && V3BulkMix.admitsJoint(index) && budget.remaining() >= 8_192) {
            var jointBudget = budget.slice(budget.remaining() / 2);
            var candidate = V3BulkMix.tryJoint(graph, target, amount, index, jointBudget);
            if (candidate != null && candidate.feasible() && candidate.missing().isEmpty()) return candidate;
        }

        int n = index.keys.size();
        var order = new ArrayList<K>(n);
        var patternsByOutput = new HashMap<K, List<CraftPattern<K>>>(Math.max(16, n * 2));
        @SuppressWarnings("unchecked")
        List<CraftPattern<K>>[] patternsByOrder = (List<CraftPattern<K>>[]) new List<?>[n];
        for (int i = 0; i < n; i++) {
            if (!budget.spend()) return null;
            K key = index.keys.get(topological[i]);
            List<CraftPattern<K>> patterns = graph.patternsFor(key);
            order.add(key);
            patternsByOutput.put(key, patterns);
            patternsByOrder[i] = patterns;
        }

        // A conservative primary-input capacity is enough to order competing routes. It never
        // certifies a plan, and byproducts are accounted for by the scheduled linear sweep below.
        var capacity = new HashMap<K, Long>(Math.max(16, n * 2));
        for (int i = n - 1; i >= 0; i--) {
            PlanningCancellation.check();
            K key = order.get(i);
            long best = 0L;
            for (CraftPattern<K> pattern : patternsByOrder[i]) {
                if (!budget.spend()) return null;
                long firings = Sat.SAT;
                for (CraftInput<K> input : pattern.inputs()) {
                    if (!budget.spend()) return null;
                    long available = capacity.getOrDefault(input.key(), graph.ordinaryStock(input.key()));
                    firings = Math.min(firings, input.firingsFrom(available));
                    if (firings == 0) break;
                }
                best = Math.max(best, Sat.mul(firings, pattern.outputAmount()));
            }
            capacity.put(key, Sat.add(graph.ordinaryStock(key), best));
        }

        List<K> replayOrder = order;
        if (graph.hasByproducts()) {
            int estimatedWork = 0;
            for (K key : order) {
                for (CraftPattern<K> pattern : patternsByOutput.getOrDefault(key, List.of())) {
                    estimatedWork += 1 + pattern.inputs().size() + pattern.byproducts().size();
                    if (estimatedWork > budget.remaining()) return null;
                }
            }
            if (!budget.spend(estimatedWork)) return null;
            Object[] orderItems = order.toArray();
            var orderItemToId = new HashMap<K, Integer>(Math.max(16, n * 2));
            for (int i = 0; i < n; i++) orderItemToId.put(order.get(i), i);
            var schedule = ByproductSchedule.build(graph, order, patternsByOutput, orderItems,
                    orderItemToId, false, patternsByOrder, Map.of(), estimatedWork);
            replayOrder = schedule.order();
        }

        return new LinearPass<>(graph, patternsByOutput, capacity).plan(replayOrder, target, amount);
    }
}
