package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Check replenishment with actual tag bindings before keeping a reduced shortage. */
final class V3TagPreview {
    private V3TagPreview() {}

    static <K> CraftPlan<K> choose(CraftGraph<K> graph, K target, long amount, CraftPlan<K> original,
            CraftPlan<K> reduced, List<K> order, CraftPlannerV3.Budget budget) {
        if (reduced.feasible() || safeBindings(graph, target, amount, reduced.firings(), reduced.missing(), budget))
            return reduced;
        if (original != reduced && safeBindings(graph, target, amount, original.firings(), original.missing(), budget))
            return original;
        return shorten(graph, target, amount, original, order, budget, false);
    }

    // A binding from an unproduced member only adds a source to the material DAG. Include
    // every produced member together, checking possible cycles across different tags too.
    // If too few missing units are available to witness all these arcs, decline the reduction.
    static <K> boolean safeBindings(CraftGraph<K> graph, K target, long amount,
            Map<CraftPattern<K>, Long> counts, Map<K, Long> supplied, CraftPlannerV3.Budget budget) {
        if (supplied.containsKey(target) || !budget.spend(supplied.size())) return false;
        var tags = new HashSet<K>();
        for (K key : supplied.keySet()) {
            PlanningCancellation.check();
            var options = graph.patternsFor(key);
            if (!budget.spend(options.size())) return false;
            for (var route : options) if (route.executionCost() == 0) {
                tags.add(key);
                break;
            }
        }
        if (tags.isEmpty()) return true;
        var made = new HashSet<K>();
        for (var p : counts.keySet()) {
            PlanningCancellation.check();
            if (!budget.spend(1 + p.inputs().size() + p.byproducts().size())) return false;
            made.add(p.output());
            for (var side : p.byproducts()) made.add(side.key());
        }
        var physical = new HashMap<>(supplied);
        var active = new IdentityHashMap<>(counts);
        for (K tag : tags) {
            long left = physical.remove(tag);
            if (left <= 0 || left >= Sat.SAT) return false;
            CraftPattern<K> fallback = null;
            for (var route : graph.patternsFor(tag)) {
                PlanningCancellation.check();
                if (!budget.spend() || route.executionCost() != 0) return false;
                K key = route.inputs().getFirst().key();
                if (key.equals(target)) continue;
                if (tags.contains(key)) return false;
                fallback = route;
                if (made.contains(key) && (--left < 0 || !bind(route, 1, physical, active))) return false;
            }
            if (fallback == null || left > 0 && !bind(fallback, left, physical, active)) return false;
        }
        return CraftPlannerV3.replay(graph.withAdditionalOrdinaryStock(physical), active, target, amount) != null;
    }

    private static <K> boolean bind(CraftPattern<K> route, long n, Map<K, Long> physical,
            Map<CraftPattern<K>, Long> counts) {
        var slot = route.inputs().getFirst();
        return physical.merge(slot.key(), Sat.mul(n, slot.amount()), Sat::add) < Sat.SAT
                && counts.merge(route, n, Sat::add) < Sat.SAT;
    }

    // Repeated unit conversions can end in a member of the very tag reported missing.
    // Ask for the last conversion's direct tag input. Preserve tested supplies on wider
    // graphs where reducing the inventory again can change the next allocation policy.
    static <K> CraftPlan<K> shorten(CraftGraph<K> graph, K target, long amount, CraftPlan<K> plan,
            List<K> order, CraftPlannerV3.Budget budget, boolean compact) {
        if (plan.firings().isEmpty() || plan.missing().isEmpty() || plan.missing().containsKey(target)
                || !plan.usedReusableStock().isEmpty() || !budget.spend(plan.grossDemand().size())) return plan;
        var bound = new HashSet<K>();
        var paid = new HashMap<K, CraftPattern<K>>();
        var credits = new HashMap<>(plan.grossDemand());
        int before = budget.used;
        for (var entry : plan.firings().entrySet()) {
            PlanningCancellation.check();
            var p = entry.getKey();
            if (!budget.spend(1 + p.inputs().size() + p.byproducts().size()) || p.hasStatefulInputs()
                    || !p.executionSlots().isEmpty()) return plan;
            if (p.executionCost() == 0) bound.add(p.inputs().getFirst().key());
            else if (paid.put(p.output(), p) != null) bound.add(p.output());
            // Only credit the portion of demand covered outside primary production. One
            // co-product may also be a primary in a second projection of the same recipe.
            long primary = Sat.mul(p.outputAmount(), entry.getValue());
            if (primary >= Sat.SAT) return plan;
            credits.computeIfPresent(p.output(), (k, n) -> Math.max(0, n - primary));
        }
        int units = budget.used - before;
        for (K old : order) {
            if (!budget.spend()) return plan;
            long n = plan.missing().getOrDefault(old, 0L);
            if (n <= 0 || n >= Sat.SAT || plan.grossDemand().getOrDefault(old, 0L) != n
                    || !unitTag(graph, old, budget)) continue;
            for (var binding : graph.patternsFor(old)) {
                PlanningCancellation.check();
                if (!budget.spend()) return plan;
                K member = binding.inputs().getFirst().key();
                var head = paid.get(member);
                if (head == null || bound.contains(member) || head.outputAmount() != 1
                        || plan.firings().get(head) < n) continue;
                if (!budget.spend(head.inputs().size())) return plan;
                for (var slot : head.inputs()) {
                    K tag = slot.key();
                    if (slot.amount() != 1 || plan.missing().containsKey(tag)
                            || plan.grossDemand().getOrDefault(tag, 0L) < n
                            || !unitTag(graph, tag, budget)) continue;
                    if (!budget.spend(2 * units + plan.missing().size())) return plan;
                    var supplied = new HashMap<>(plan.missing());
                    supplied.remove(old);
                    supplied.put(tag, n);
                    var caps = new HashMap<>(credits);
                    if (caps.merge(tag, n, Sat::add) >= Sat.SAT) continue;
                    caps.remove(old);
                    long remainder = plan.grossDemand().get(tag) - caps.get(tag);
                    var proposed = directMembers(graph.patternsFor(tag), plan, remainder, budget);
                    if (budget.refused) return plan;
                    var counts = OrdinaryBatchOptimizer.trim(proposed, caps, target, amount, graph);
                    if (counts == null || counts.size() >= plan.firings().size()) continue;
                    if (compact && supplied.size() > 1) {
                        // A removed conversion can be the only consumer of its dye. Drop
                        // that supply before checking both logical and physical replays.
                        if (!budget.spend(units)) return plan;
                        var consumed = new HashSet<K>();
                        for (var p : counts.keySet()) for (var input : p.inputs()) consumed.add(input.key());
                        supplied.keySet().retainAll(consumed);
                    }
                    var ready = CraftPlannerV3.replay(graph.withAdditionalOrdinaryStock(supplied), counts, target, amount);
                    if (ready == null || ready.usedStock().getOrDefault(tag, 0L) - graph.ordinaryStock(tag) != n
                            || !safeBindings(graph, target, amount, counts, supplied, budget)) continue;
                    return MissingRefinement.suppliedPlan(graph, plan, supplied, ready);
                }
            }
        }
        return plan;
    }

    // Some batches already have a physical member. Bind it directly at the last tag
    // before trimming the older conversions. The full replay checks competing withdrawals.
    private static <K> Map<CraftPattern<K>, Long> directMembers(List<CraftPattern<K>> options,
            CraftPlan<K> plan, long needed, CraftPlannerV3.Budget budget) {
        if (needed <= 0 || !budget.spend(2 * options.size() + plan.firings().size())) return plan.firings();
        var direct = new IdentityHashMap<>(plan.firings());
        for (var route : options) direct.remove(route);
        var used = new HashSet<K>();
        for (var route : options) {
            PlanningCancellation.check();
            K key = route.inputs().getFirst().key();
            if (!used.add(key)) continue;
            long n = Math.min(needed, plan.usedStock().getOrDefault(key, 0L));
            if (n > 0) direct.put(route, n);
            needed -= n;
            if (needed == 0) return direct;
        }
        return plan.firings();
    }

    private static <K> boolean unitTag(CraftGraph<K> graph, K tag, CraftPlannerV3.Budget budget) {
        var options = graph.patternsFor(tag);
        if (options.isEmpty() || !budget.spend(options.size())) return false;
        for (var p : options) if (p.executionCost() != 0 || p.inputs().getFirst().amount() != 1) return false;
        return true;
    }
}
