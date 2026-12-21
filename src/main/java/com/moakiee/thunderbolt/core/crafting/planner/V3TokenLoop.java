package com.moakiee.thunderbolt.core.crafting.planner;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * A productive firing consumes and refunds a seed bundle, either directly
 * or through a chain of unary unit transfers. Only disjoint, single-consumer
 * states can be contracted. The surrounding DAG must fund the first bundle.
 */
record V3TokenLoop<K>(CraftPattern<K> product, long count, K seed, List<CraftPattern<K>> returns) {
    private static final int MAX_STATES = 32;
    private static final int MAX_SEED_ROUTES = 8;

    /**
     * Contract a fully refunded ingredient bundle, including repeated slots.
     * Derive the first payment and any independent feed from the actual bill.
     * A balance alone cannot authorize the cycle. Verify its dispatch on the
     * original recipes with only the stock allocated to this candidate.
     */
    static <K> CraftPlan<K> returnedMember(CraftGraph<K> graph, K target, long amount,
            CraftPlannerV3.Budget budget) {
        if (!graph.hasTagConversions() || !graph.hasByproducts() || !V3LargeFrontier.admits(graph, target, amount))
            return null;
        long drawn = graph.ordinaryStock(target);
        if (drawn >= amount) return null;
        candidate: for (var product : graph.patternsFor(target)) {
            PlanningCancellation.check();
            if (!budget.spend()) return null;
            if (product.inputs().isEmpty() || product.byproducts().isEmpty()) continue;
            int slots = V3ResidualProof.slots(product);
            if (slots > V3ResidualProof.MAX_SLOTS) continue;
            if (!budget.spend(slots - 1)) return null;
            if (!V3StockSupport.ordinary(product)) continue;
            long times = Sat.ceilDiv(amount - drawn, product.outputAmount());
            var bill = V3BatchPresolve.bill(product);
            if (bill.containsKey(target)) continue;
            var returned = new HashMap<K, Long>();
            for (var side : product.byproducts()) returned.merge(side.key(), side.amount(), Sat::add);
            if (returned.containsKey(target)) continue;
            var available = new HashMap<K, Long>();
            if (drawn > 0) available.put(target, drawn);
            var bindings = new HashMap<K, CraftPattern<K>>();
            var counts = new IdentityHashMap<CraftPattern<K>, Long>();
            for (var entry : bill.entrySet()) {
                long need = Sat.mul(entry.getValue(), times);
                K input = entry.getKey();
                if (need >= Sat.SAT) continue candidate;
                if (graph.ordinaryStock(input) >= need) {
                    available.merge(input, need, Sat::add);
                } else {
                    if (returned.containsKey(input) || bindings.size() + 1 >= V3ResidualProof.MAX_RECIPES)
                        continue candidate;
                    if (!bind(graph, input, target, bill, returned, bindings, new HashSet<>(), budget)
                            && (budget.refused || !makeBundle(graph, input, target, times, bill,
                                    returned, counts, available, budget))) {
                        if (budget.refused) return null;
                        continue candidate;
                    }
                }
            }
            if (bindings.isEmpty() && counts.isEmpty()) continue;
            if (counts.put(product, times) != null) continue;
            bindings.forEach((seed, conversion) -> {
                available.merge(seed, returned.get(seed), Sat::add);
                counts.merge(conversion, Sat.mul(times, bill.get(conversion.output())), Sat::add);
            });
            // Two individually fundable bundles can compete with each other
            // or with the bulk feed. Check their combined reservation first.
            for (var entry : available.entrySet())
                if (entry.getValue() > graph.ordinaryStock(entry.getKey())) continue candidate;
            var plan = MaterialDagReplay.tryFeedbackPlan(graph.withStockLimits(available),
                    counts, target, amount, budget);
            if (plan != null || budget.refused) return plan;
        }
        return null;
    }

    private static <K> boolean repaid(CraftPattern<K> conversion, K target, Map<K, Long> bill,
            Map<K, Long> returned) {
        if (conversion.executionCost() != 0 || conversion.inputs().size() != 1
                || !conversion.byproducts().isEmpty() || conversion.outputAmount() != 1
                || !V3StockSupport.ordinary(conversion)) return false;
        var member = conversion.inputs().getFirst();
        K seed = member.key();
        long bundle = Sat.mul(bill.get(conversion.output()), member.amount());
        return !seed.equals(target) && !bill.containsKey(seed) && bundle < Sat.SAT
                && returned.getOrDefault(seed, 0L) == bundle;
    }

    // A refunded member need only be acquired once. Restrict the first
    // purchase to eligible bindings, then repeat just the conversions.
    // Merging the other purchases and replaying against the original stock
    // catches competition for feed and startup that depends on the loop.
    private static <K> boolean makeBundle(CraftGraph<K> graph, K tag, K target, long times,
            Map<K, Long> bill, Map<K, Long> returned, Map<CraftPattern<K>, Long> counts,
            Map<K, Long> available, CraftPlannerV3.Budget budget) {
        var options = new ArrayList<CraftPattern<K>>();
        for (var p : graph.patternsFor(tag)) {
            PlanningCancellation.check();
            if (!budget.spend()) return false;
            if (repaid(p, target, bill, returned)
                    && !graph.patternsFor(p.inputs().getFirst().key()).isEmpty()) options.add(p);
        }
        if (options.isEmpty()) return false;
        var startup = graph.withSinglePatternOverride(tag, options, graph.hasByproducts(), false, true);
        var plan = V3SupplyProjection.solve(startup, tag, bill.get(tag), budget, V3SupplyProjection.Scope.LOCAL);
        if (plan == null || plan.usedStock().containsKey(tag)) return false;
        for (var entry : plan.firings().entrySet()) {
            var p = entry.getKey();
            long n = entry.getValue();
            if (tag.equals(p.output())) n = Sat.mul(n, times);
            if (counts.merge(p, n, Sat::add) >= Sat.SAT) return false;
        }
        plan.usedStock().forEach((k, n) -> available.merge(k, n, Sat::add));
        return true;
    }

    // Match unpaid tags to distinct, fully refunded bundles. Reassign an
    // earlier binding along an augmenting path when two tags share a member.
    private static <K> boolean bind(CraftGraph<K> graph, K tag, K target, Map<K, Long> bill,
            Map<K, Long> returned, Map<K, CraftPattern<K>> bindings, HashSet<K> seen,
            CraftPlannerV3.Budget budget) {
        for (var conversion : graph.patternsFor(tag)) {
            PlanningCancellation.check();
            if (!budget.spend()) return false;
            if (!repaid(conversion, target, bill, returned)) continue;
            K seed = conversion.inputs().getFirst().key();
            if (graph.ordinaryStock(seed) < returned.get(seed) || !seen.add(seed)) continue;
            var previous = bindings.get(seed);
            if (previous == null || bind(graph, previous.output(), target, bill, returned, bindings, seen, budget)) {
                bindings.put(seed, conversion);
                return true;
            }
            if (budget.refused) return false;
        }
        return false;
    }

    static <K> V3TokenLoop<K> find(CraftGraph<K> graph, CraftPattern<K> product, long count,
            CraftPlannerV3.Budget budget) {
        if (product.byproducts().size() != 1) return null;
        var side = product.byproducts().getFirst();
        if (side.amount() != 1 || side.key().equals(product.output())) return null;
        for (var input : product.inputs()) {
            if (!budget.spend()) return null;
            K seed = input.key();
            if (input.amount() != 1 || seed.equals(product.output())) continue;
            if (seed.equals(side.key())) return new V3TokenLoop<>(product, count, seed, List.of());
            if (graph.patternsFor(seed).size() > MAX_SEED_ROUTES) continue;
            var chain = path(graph, side.key(), seed, budget);
            if (chain != null) return new V3TokenLoop<>(product, count, seed, chain);
        }
        return null;
    }

    /** Search backwards from the desired seed, following only exact, ordinary unit transfers. */
    @SuppressWarnings("deprecation")
    private static <K> List<CraftPattern<K>> path(CraftGraph<K> graph, K side, K seed,
            CraftPlannerV3.Budget budget) {
        var next = new HashMap<K, CraftPattern<K>>();
        var queue = new ArrayDeque<K>();
        queue.add(seed);
        while (!queue.isEmpty()) {
            K to = queue.removeFirst();
            for (var p : graph.patternsFor(to)) {
                if (!budget.spend()) return null;
                if (!p.output().equals(to) || p.executionCost() == 0 || p.hasStatefulInputs()
                        || !p.byproducts().isEmpty() || !p.executionSlots().isEmpty()
                        || p.outputAmount() != 1 || p.inputs().size() != 1) continue;
                var input = p.inputs().getFirst();
                K from = input.key();
                if (input.amount() != 1 || !BigInteger.ONE.equals(input.exactAmount())
                        || from.equals(seed) || next.putIfAbsent(from, p) != null) continue;
                if (from.equals(side)) {
                    var chain = new ArrayList<CraftPattern<K>>();
                    for (K k = side; !k.equals(seed); k = next.get(k).output()) chain.add(next.get(k));
                    return List.copyOf(chain);
                }
                if (next.size() >= MAX_STATES) return null;
                queue.addLast(from);
            }
        }
        return null;
    }

    static <K> CraftPlan<K> replay(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts, K target, long amount,
            Map<CraftPattern<K>, V3TokenLoop<K>> loops) {
        return replay(graph, counts, target, amount, loops, false);
    }

    static <K> CraftPlan<K> replay(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts, K target, long amount,
            Map<CraftPattern<K>, V3TokenLoop<K>> loops, boolean allowLeafMissing) {
        if (loops.isEmpty()) return CraftPlannerV3.replay(graph, counts, target, amount, allowLeafMissing);
        var contracted = new IdentityHashMap<CraftPattern<K>, V3TokenLoop<K>>();
        for (var shape : loops.values()) {
            PlanningCancellation.check();
            long times = counts.get(shape.product);
            if (times < 2 && !shape.returns.isEmpty()) continue;
            var loop = new V3TokenLoop<>(shape.product, times, shape.seed, shape.returns);
            var batch = loop.contract();
            if (batch == null) return null;
            contracted.put(batch, loop);
            counts.remove(shape.product);
            counts.put(batch, 1L);
        }
        return expand(CraftPlannerV3.replay(graph, counts, target, amount, allowLeafMissing), contracted);
    }

    private CraftPattern<K> contract() {
        if (Sat.mul(count, product.outputAmount()) >= Sat.SAT || product.byproducts().size() != 1) return null;
        var refund = product.byproducts().getFirst();
        if (returns.isEmpty() && !refund.key().equals(seed) || !returns.isEmpty() && refund.amount() != 1)
            return null;
        long draw = 0;
        var inputs = new ArrayList<CraftInput<K>>();
        for (var slot : product.inputs()) {
            boolean bundled = slot.key().equals(seed);
            long units = bundled ? slot.amount() : Sat.mul(count, slot.amount());
            if (bundled) draw = Sat.add(draw, units);
            if (units >= Sat.SAT) return null;
            inputs.add(CraftInput.of(slot.key(), units));
        }
        if (draw != refund.amount()) return null;
        return new CraftPattern<>(product.output(), count * product.outputAmount(), inputs, null);
    }

    /**
     * Expand only after the contracted DAG passed replay. At a stall take its earliest unfinished
     * node. All external feed and the initial seed have arrived. After j < count productive
     * firings, the first return edge can have fired fewer than j times only if still enabled.
     * Inductively, at a stall every return edge fired at least j times (extra side supplies
     * can only help). Thus a seed is available. Once production finishes, the same argument
     * drains count - 1 returns. No outside consumer or overlapping loop may take any state.
     */
    private static <K> CraftPlan<K> expand(CraftPlan<K> plan, Map<CraftPattern<K>, V3TokenLoop<K>> loops) {
        if (plan == null || loops.isEmpty()) return plan;
        var counts = new IdentityHashMap<>(plan.firings());
        var gross = new HashMap<>(plan.grossDemand());
        var states = new HashSet<K>();
        for (var entry : loops.entrySet()) {
            PlanningCancellation.check();
            var loop = entry.getValue();
            K seed = loop.seed;
            long times = loop.count;
            var refund = loop.product.byproducts().getFirst();
            long bundle = refund.amount();
            long total = Sat.mul(times, bundle);
            if (total >= Sat.SAT || !states.add(seed) || gross.getOrDefault(seed, 0L) != bundle
                    || gross.getOrDefault(loop.product.output(), 0L) <= (times - 1) * loop.product.outputAmount()
                    || counts.remove(entry.getKey()) != 1L || counts.put(loop.product, times) != null) return null;
            gross.put(seed, total);
            for (var p : loop.returns) {
                K from = p.inputs().getFirst().key();
                if (!states.add(from) || gross.putIfAbsent(from, times - 1) != null
                        || counts.put(p, times - 1) != null) return null;
            }
        }
        if (!CraftPlannerV3.boundedOutputs(counts)) return null;
        return new CraftPlan<>(true, plan.feasible(), Map.copyOf(counts), plan.usedStock(), Map.of(), plan.missing(),
                Map.copyOf(gross), gross.size(), false);
    }
}
