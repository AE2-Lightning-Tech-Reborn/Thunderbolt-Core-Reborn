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
        if (reduced.feasible()) return reduced;
        if (safeBindings(graph, target, amount, reduced.firings(), reduced.missing(), budget))
            return useSpareMembers(graph, target, amount, reduced, order, budget);
        if (original != reduced && safeBindings(graph, target, amount, original.firings(), original.missing(), budget))
            return original;
        return shorten(graph, target, amount, original, order, budget, false);
    }

    // A full rebind may fail on an unrelated shortage. Swap only the missing part of
    // a conversion for spare whole bundles, preserving direct draws and all paid batches.
    private static <K> CraftPlan<K> useSpareMembers(CraftGraph<K> graph, K target, long amount,
            CraftPlan<K> plan, List<K> order, CraftPlannerV3.Budget budget) {
        if (plan.missing().isEmpty() || !plan.usedReusableStock().isEmpty()
                || !budget.spend(plan.firings().size())) return plan;
        var tags = new HashSet<K>();
        int visits = 0;
        for (var p : plan.firings().keySet()) {
            if ((++visits & 255) == 0) PlanningCancellation.check();
            if (p.executionCost() == 0 && plan.missing().containsKey(p.inputs().getFirst().key()))
                tags.add(p.output());
        }
        if (tags.isEmpty() || !budget.spend(plan.missing().size() + plan.firings().size())) return plan;
        var counts = new IdentityHashMap<>(plan.firings());
        var supplied = new HashMap<>(plan.missing());
        var extra = new HashMap<K, Long>();
        // Iterate in graph order so competing tags always see the same residual stock.
        for (K tag : order) {
            if ((++visits & 255) == 0) PlanningCancellation.check();
            if (!budget.spend()) return plan;
            if (!tags.remove(tag)) continue;
            var routes = graph.patternsFor(tag);
            for (var old : routes) {
                PlanningCancellation.check();
                if (!budget.spend()) return plan;
                if (old.executionCost() != 0 || !counts.containsKey(old)) continue;
                var slot = old.inputs().getFirst();
                long missing = supplied.getOrDefault(slot.key(), 0L);
                if (missing < slot.amount() || missing >= Sat.SAT) continue;
                long left = counts.get(old);
                for (var alt : routes) {
                    if ((++visits & 255) == 0) PlanningCancellation.check();
                    if (!budget.spend()) return plan;
                    if (alt.executionCost() != 0) continue;
                    var other = alt.inputs().getFirst();
                    K key = other.key();
                    if (plan.missing().containsKey(key) || key.equals(target)) continue;
                    long free = graph.ordinaryStock(key) - plan.usedStock().getOrDefault(key, 0L)
                            - extra.getOrDefault(key, 0L);
                    long n = Math.min(Math.min(left, missing / slot.amount()), free / other.amount());
                    if (n <= 0) continue;
                    extra.merge(key, n * other.amount(), Sat::add);
                    if (counts.merge(alt, n, Sat::add) >= Sat.SAT) return plan;
                    left -= n;
                    missing -= n * slot.amount();
                    if (left == 0 || missing < slot.amount()) break;
                }
                if (left == 0) counts.remove(old);
                else counts.put(old, left);
                if (missing == 0) supplied.remove(slot.key());
                else supplied.put(slot.key(), missing);
            }
            if (tags.isEmpty()) break;
        }
        if (extra.isEmpty() || !budget.spend(counts.size() + supplied.size())
                || !safeBindings(graph, target, amount, counts, supplied, budget)) return plan;
        var ready = CraftPlannerV3.replay(graph.withAdditionalOrdinaryStock(supplied), counts, target, amount);
        return ready == null ? plan : MissingRefinement.suppliedPlan(graph, plan, supplied, ready);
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
        var ambiguous = new HashSet<K>();
        var bindings = new HashMap<K, CraftPattern<K>>();
        var paid = new HashMap<K, CraftPattern<K>>();
        var credits = new HashMap<>(plan.grossDemand());
        int before = budget.used;
        for (var entry : plan.firings().entrySet()) {
            PlanningCancellation.check();
            var p = entry.getKey();
            if (!budget.spend(1 + p.inputs().size() + p.byproducts().size()) || p.hasStatefulInputs()
                    || !p.executionSlots().isEmpty()) return plan;
            if (p.executionCost() == 0) {
                K key = p.inputs().getFirst().key();
                if (bindings.put(key, p) != null) ambiguous.add(key);
            } else if (paid.put(p.output(), p) != null) ambiguous.add(p.output());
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
                if (head == null || ambiguous.contains(member) || head.outputAmount() != 1
                        || plan.firings().get(head) < n) continue;
                // On a split conversion chain, the member itself can feed a later tag.
                // Move the shortage there and keep the other branch's source intact.
                var downstream = bindings.get(member);
                if (downstream != null && (!compact || plan.firings().get(downstream) < n)) continue;
                int choices = downstream == null ? head.inputs().size() : 1;
                if (!budget.spend(choices)) return plan;
                for (int i = 0; i < choices; i++) {
                    if (downstream == null && head.inputs().get(i).amount() != 1) continue;
                    K tag = downstream == null ? head.inputs().get(i).key() : downstream.output();
                    if (plan.missing().containsKey(tag)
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
                    if (downstream != null) {
                        // All demand for old was missing. Trimming in registration order
                        // could otherwise discard the only producer that needs no old tag.
                        if (!budget.spend(units)) return plan;
                        proposed = new IdentityHashMap<>(proposed);
                        proposed.keySet().removeIf(p -> p.inputs().stream().anyMatch(s -> s.key().equals(old)));
                    }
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
