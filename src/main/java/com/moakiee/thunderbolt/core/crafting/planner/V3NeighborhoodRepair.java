package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Redistribute a failed allocation around its bottlenecks. Keep the selected recipes as
 * variables, never their counts or stock withdrawals. A deeper replacement can split one
 * input between an existing stack and a second producer. Only an original-graph DAG replay
 * can accept a candidate. Failure of this local model is not a proof about the whole order.
 */
final class V3NeighborhoodRepair<K> {
    private final CraftGraph<K> graph;
    private final CraftPlan<K> preview;
    private final CraftPlannerV3.Budget budget;
    private final List<CraftPattern<K>> columns = new ArrayList<>();
    private final Set<CraftPattern<K>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<K, Integer> expanded = new HashMap<>();
    private final Set<K> supported = new HashSet<>();
    private final Set<K> visiting = new HashSet<>();

    private V3NeighborhoodRepair(CraftGraph<K> graph, CraftPlan<K> preview, CraftPlannerV3.Budget budget) {
        this.graph = graph;
        this.preview = preview;
        this.budget = budget;
    }

    static <K> CraftPlan<K> tryPlan(CraftGraph<K> graph, K target, long amount, CraftPlan<K> preview,
            CraftPlan<K> allocation, CraftPlannerV3.Budget budget) {
        if (preview.firings().isEmpty() || preview.firings().size() >= V3CandidateBalance.MAX_PATTERNS
                || preview.missing().isEmpty() || preview.usedStock().isEmpty()
                || !preview.usedReusableStock().isEmpty()) return null;
        // A lone deficit usually only needs another source for the same material.
        // A mixed shortage can also need the rejected allocation's different suppliers.
        if (preview.missing().size() == 1) allocation = null;
        var shortSearch = budget.slice(budget.remaining() - budget.remaining() / 4);
        var local = new V3NeighborhoodRepair<>(graph, preview, shortSearch);
        var result = local.solve(target, amount, allocation, 2);
        if (result != null) return result;
        var wider = new V3NeighborhoodRepair<>(graph, preview, budget).solve(target, amount, null, 4);
        if (wider == null && shortSearch.refused) budget.refused = true;
        return wider;
    }

    /**
     * Adding stock can change the capacity ranking and strand a previously viable
     * combination. Withhold scarce inputs for one sweep of the already compiled
     * orientation. This selects alternatives only: the original inventory funds
     * both the exact replay and the joint integer model.
     */
    static <K> CraftPlan<K> reroute(CraftGraph<K> graph, K target, long amount, CraftPlan<K> preview,
            PreparedGraph<K> prepared, CraftPlannerV3.Budget budget) {
        if (prepared == null || prepared.graph != graph || !prepared.canRebindStock()
                || !preview.usedReusableStock().isEmpty() || preview.missing().isEmpty()
                || preview.firings().isEmpty() || preview.firings().size() >= V3CandidateBalance.MAX_PATTERNS)
            return null;
        // Missing inputs that never drew any stock cannot change the ranking this way.
        if (Collections.disjoint(preview.usedStock().keySet(), preview.missing().keySet())) return null;
        if (!budget.spend(prepared.order.size() + prepared.patternCount + prepared.inputCount)) return null;
        // When a long chain is stranded, keep partial intermediate stock.
        // Masking all shortages together can remove every route into that chain.
        boolean unstocked = preview.missing().keySet().stream().anyMatch(k -> graph.ordinaryStock(k) == 0);
        boolean keepIntermediates = unstocked && preview.missing().size() > 8;
        var limits = new HashMap<K, Long>();
        for (K key : prepared.order) {
            PlanningCancellation.check();
            long stock = graph.ordinaryStock(key);
            if (stock <= 0 || !keepIntermediates && preview.missing().containsKey(key)) continue;
            if (stock == preview.usedStock().getOrDefault(key, 0L) && graph.patternsFor(key).isEmpty()) continue;
            limits.put(key, stock);
        }
        var alternate = prepared.rebindStock(graph.withStockLimits(limits), limits);
        var pass = new LinearPass<>(alternate, new HashMap<>(), new CapacityRouteOrder<>());
        var order = alternate.byproductSchedule.order();
        var proposal = pass.plan(order, target, amount);
        if (proposal.firings().isEmpty() || proposal.firings().size() > V3CandidateBalance.MAX_PATTERNS) return null;
        for (var pattern : proposal.firings().keySet()) if (!V3StockSupport.ordinary(pattern)) return null;
        if (proposal.missing().entrySet().stream().allMatch(e -> e.getValue() <= graph.ordinaryStock(e.getKey()))
                && budget.spend(proposal.grossDemand().size() + proposal.firings().size())) {
            var verified = CraftPlannerV3.replay(graph, proposal.firings(), target, amount);
            if (verified != null) return verified;
        }
        // Collect both models in one pass through the admitted orientation, in
        // stable recipe order. Optional columns must never crowd out the two seeds.
        boolean shareStock = !unstocked && preview.missing().size() > 1;
        var selected = new ArrayList<CraftPattern<K>>();
        var narrow = new ArrayList<CraftPattern<K>>();
        var wide = new ArrayList<CraftPattern<K>>();
        int max = V3CandidateBalance.MAX_PATTERNS;
        for (K key : order) {
            PlanningCancellation.check();
            if (!proposal.grossDemand().containsKey(key) && !preview.grossDemand().containsKey(key)) continue;
            for (var route : prepared.patternsByOutput.getOrDefault(key, List.of())) {
                boolean required = proposal.firings().containsKey(route) || preview.firings().containsKey(route);
                boolean include = required;
                if (required) {
                    if (selected.size() == max || !V3StockSupport.ordinary(route)) return null;
                    selected.add(route);
                } else {
                    if (route.inputs().size() != 1 || !V3StockSupport.ordinary(route)) continue;
                    var input = route.inputs().getFirst();
                    if (graph.ordinaryStock(input.key()) < input.amount()) continue;
                    // Bind funded tag members immediately. Try paid alternatives
                    // drawing unrelated stock only if the smaller model fails.
                    include = route.executionCost() == 0 || shareStock
                            && (preview.usedStock().containsKey(input.key()) || proposal.usedStock().containsKey(input.key()));
                }
                if (include && narrow.size() <= max) narrow.add(route);
                if (wide.size() <= max) wide.add(route);
            }
        }
        var options = narrow.size() <= max ? narrow : selected;
        // Round whole production batches first. Deciding a unit transfer before
        // its downstream batch size is fixed can repeatedly undo the same split.
        var mixed = V3CandidateBalance.allocateBatches(graph, options, target, amount, budget, false);
        if (mixed != null || budget.refused || wide.size() > max || wide.size() == options.size()) return mixed;
        return V3CandidateBalance.redistribute(graph, wide, target, amount, budget);
    }

    private CraftPlan<K> solve(K target, long amount, CraftPlan<K> allocation, int depth) {
        // Walk the selected paths in graph order. A shortage may occur several steps
        // upstream of the consumer whose supplier should change.
        var pending = new ArrayDeque<K>();
        var visited = new LinkedHashSet<K>();
        var consumers = new HashMap<K, List<K>>();
        pending.add(target);
        visited.add(target);
        while (!pending.isEmpty()) {
            PlanningCancellation.check();
            K key = pending.removeFirst();
            for (var route : graph.patternsFor(key)) {
                if (!budget.spend()) return null;
                if (!preview.firings().containsKey(route)
                        && (allocation == null || !allocation.firings().containsKey(route))) continue;
                if (!budget.spend(1 + route.inputs().size() + route.byproducts().size())
                        || !V3StockSupport.ordinary(route) || !add(route)) return null;
                for (var slot : route.inputs()) {
                    consumers.computeIfAbsent(slot.key(), k -> new ArrayList<>()).add(key);
                    if (visited.add(slot.key())) pending.addLast(slot.key());
                }
            }
        }
        var affected = new LinkedHashSet<K>();
        for (K key : visited) if (preview.missing().containsKey(key)) {
            affected.add(key);
            pending.addLast(key);
        }
        // A substitution can start at any downstream consumer. The visited
        // set bounds this walk even when the rejected routes contain cycles.
        while (!pending.isEmpty()) {
            PlanningCancellation.check();
            var next = consumers.getOrDefault(pending.removeFirst(), List.of());
            if (!budget.spend(1 + next.size())) return null;
            for (K output : next) if (affected.add(output)) pending.addLast(output);
        }
        // A stocked sibling can also be a bottleneck once more batches move to its route.
        for (var route : columns) if (affected.contains(route.output())) {
            if (!budget.spend(1 + route.inputs().size())) return null;
            for (var slot : route.inputs()) if (graph.ordinaryStock(slot.key()) > 0) affected.add(slot.key());
        }
        if (depth > 2) {
            // A producer may be limited by a second input which the old allocation never
            // had to manufacture. Add one layer of such inputs before widening the search.
            var siblings = new LinkedHashSet<K>();
            for (var route : columns) if (affected.contains(route.output())) {
                if (!budget.spend(1 + route.inputs().size())) return null;
                for (var slot : route.inputs()) siblings.add(slot.key());
            }
            affected.addAll(siblings);
        }
        for (K key : affected) {
            offer(key, depth);
            if (budget.refused || columns.size() > V3CandidateBalance.MAX_PATTERNS) return null;
        }
        // Moving demand between branches can exhaust any previous withdrawal.
        // Consider one choice for those withdrawals, following any forced
        // conversions regardless of their distance from the deficit.
        for (K key : visited) {
            if (!preview.usedStock().containsKey(key) || expanded.containsKey(key)) continue;
            offer(key, 1);
            if (budget.refused || columns.size() > V3CandidateBalance.MAX_PATTERNS) return null;
        }
        if (columns.size() <= preview.firings().size()) return null;
        return V3CandidateBalance.tryPlan(graph, columns, target, amount, List.of(), budget,
                counts -> CraftPlannerV3.replay(graph, counts, target, amount));
    }

    // Cheap reachability hints keep entire unused subtrees out of the integer model.
    // Both depth and the shared work counter bound the traversal of cyclic alternatives.
    private boolean offer(K key, int depth) {
        if (depth <= 0 || visiting.contains(key) || visiting.size() >= V3CandidateBalance.MAX_PATTERNS
                || !budget.spend()) return false;
        if (expanded.getOrDefault(key, 0) >= depth) return supported.contains(key);
        visiting.add(key);
        next: for (var route : graph.patternsFor(key)) {
            PlanningCancellation.check();
            if (!budget.spend(1 + route.inputs().size() + route.byproducts().size())) return false;
            if (preview.firings().containsKey(route) || !V3StockSupport.ordinary(route)) continue;
            for (var slot : route.inputs()) {
                boolean stocked = graph.ordinaryStock(slot.key()) >= slot.amount();
                if (route.executionCost() == 0) {
                    if (!stocked) continue next;
                } else {
                    // Check alternatives even for a stocked input: one batch may fit,
                    // while the integer quantities needed by all its consumers do not.
                    // Only a real decision consumes a level. A mandatory
                    // conversion still pays for every visit from the work budget.
                    int remainingChoices = !stocked && graph.patternsFor(slot.key()).size() == 1 ? depth : depth - 1;
                    boolean supplied = offer(slot.key(), remainingChoices);
                    if (budget.refused || columns.size() > V3CandidateBalance.MAX_PATTERNS) return false;
                    if (!supplied && !stocked) continue next;
                }
            }
            if (!add(route)) return false;
            supported.add(key);
        }
        visiting.remove(key);
        expanded.put(key, depth);
        return supported.contains(key);
    }

    private boolean add(CraftPattern<K> route) {
        if (seen.add(route)) columns.add(route);
        return columns.size() <= V3CandidateBalance.MAX_PATTERNS;
    }
}
