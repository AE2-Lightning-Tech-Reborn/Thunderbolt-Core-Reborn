package com.moakiee.thunderbolt.core.crafting.planner;

import com.moakiee.thunderbolt.core.crafting.planner.feedback.UnorderedByproductSafety;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;

/** Exact count-vector certificate for ordinary material DAGs, including every side output. */
final class MaterialDagReplay {
    private enum Mode { DAG, PRIMARY_ONLY, LEAF_MISSING, CONSUMABLES, ALL_ORDERS, FEEDBACK }

    private MaterialDagReplay() {}

    static <K> CraftPlan<K> tryPlan(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts,
            K target, long amount) {
        return tryPlan(graph, counts, target, amount, Mode.DAG);
    }

    /**
     * Require a complete DAG even if every side output is discarded. This mode
     * never spends a returned item, even on a later firing of its own producer.
     * Every stall in the physical plan would therefore also stall this DAG.
     */
    static <K> CraftPlan<K> tryPrimaryPlan(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts,
            K target, long amount) {
        return tryPlan(graph, counts, target, amount, Mode.PRIMARY_ONLY);
    }

    /** A consumed container posts its normalized remainder as a side output.
     * Keep every input edge so even a one-step refill cycle fails the DAG test. */
    static <K> CraftPlan<K> tryConsumablePlan(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts,
            K target, long amount) {
        return tryPlan(graph, counts, target, amount, Mode.CONSUMABLES);
    }

    /** A complete DAG can diagnose shortages only at original leaves with no selected producer. */
    static <K> CraftPlan<K> tryLeafMissingPlan(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts,
            K target, long amount) {
        return tryPlan(graph, counts, target, amount, Mode.LEAF_MISSING);
    }

    /** Small cyclic vectors require proof of every enabled order, not one successful schedule. */
    static <K> CraftPlan<K> trySmallPlan(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts,
            K target, long amount) {
        if (counts.size() > 16) return null;
        long total = 0;
        for (long n : counts.values()) {
            if (n < 0 || n > 64-total) return null;
            total += n;
        }
        return tryPlan(graph, counts, target, amount, Mode.ALL_ORDERS);
    }

    // Only a verified plan may escape this entry. Gross balance and primary
    // justification alone do not establish startup or arbitrary dispatch safety.
    static <K> CraftPlan<K> tryFeedbackPlan(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts,
            K target, long amount, CraftPlannerV3.Budget budget) {
        if (counts.isEmpty() || counts.size() > V3ResidualProof.MAX_RECIPES || amount <= 0 || amount >= Sat.SAT) return null;
        int slots = 0;
        for (var e : counts.entrySet()) {
            var p = e.getKey();
            int size = V3ResidualProof.slots(p);
            slots += size;
            if (e.getValue() <= 0 || e.getValue() >= Sat.SAT || slots > V3ResidualProof.MAX_SLOTS) return null;
            var registered = graph.patternsFor(p.output());
            if (!budget.spend(1 + registered.size() / 8) || !registered.contains(p)) return null;
            if (!budget.spend(size) || !V3StockSupport.ordinary(p)) return null;
        }
        if (!CraftPlannerV3.boundedOutputs(counts)) return null;
        var plan = tryPlan(graph, counts, target, amount, Mode.FEEDBACK);
        if (plan == null) return null;
        for (long demand : plan.grossDemand().values()) if (demand >= Sat.SAT) return null;
        return V3ResidualProof.certify(counts, plan, slots, budget) ? plan : null;
    }

    private static <K> CraftPlan<K> tryPlan(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts,
            K target, long amount, Mode mode) {
        boolean proveEveryOrder = mode == Mode.ALL_ORDERS || mode == Mode.FEEDBACK;
        var demand = new HashMap<K, BigInteger>();
        var produced = new HashMap<K, BigInteger>();
        var minimumPrimaryDemand = new HashMap<K, BigInteger>();
        var reusableDemand = new HashMap<ReusableStockRouteKey<K>, BigInteger>();
        var materials = new HashMap<K, Material>();
        var ready = new ArrayDeque<Node>();
        var active = new IdentityHashMap<CraftPattern<K>, Long>();
        add(demand, target, BigInteger.valueOf(amount));
        int slotIndex = 0;
        for (var entry : counts.entrySet()) {
            PlanningCancellation.check();
            long firings = entry.getValue();
            if (firings <= 0) continue;
            var pattern = entry.getKey();
            var node = new Node();
            active.put(pattern, firings);
            var times = BigInteger.valueOf(firings);
            var outputAmount = pattern.exactOutputAmount();
            add(produced, pattern.output(), outputAmount.multiply(times));
            // Each selected recipe must have enough primary demand to justify its final batch.
            // Surplus within that final batch is allowed; extra byproduct-only batches are not.
            add(minimumPrimaryDemand, pattern.output(),
                    outputAmount.multiply(times.subtract(BigInteger.ONE)).add(BigInteger.ONE));
            materials.computeIfAbsent(pattern.output(), k -> new Material()).producedBy(node);
            for (var input : pattern.inputs()) {
                if ((++slotIndex & 255) == 0) PlanningCancellation.check();
                if (input.reusableStockSource() != null) {
                    if (proveEveryOrder) return null;
                    var route = new ReusableStockRouteKey<>(
                            input.reusableStockSource(), input.key());
                    reusableDemand.merge(route, requiredUnits(input, times), BigInteger::add);
                    materials.computeIfAbsent(input.key(), k -> new Material()).consumedBy(node);
                    continue;
                }
                if ((proveEveryOrder && input.returned())
                        || (mode == Mode.FEEDBACK && input.remainder() != null)) {
                    return null;
                }
                // Consumed container remainders are already normalized into byproducts. A normal
                // catalyst still needs one physical seed; only host-private catalysts bypass the
                // ordinary stock map above.
                add(demand, input.key(), requiredUnits(input, times));
                materials.computeIfAbsent(input.key(), k -> new Material()).consumedBy(node);
            }
            if (node.indegree == 0) ready.addLast(node);
            if (mode == Mode.PRIMARY_ONLY) continue;
            for (var output : pattern.byproducts()) {
                if ((++slotIndex & 255) == 0) PlanningCancellation.check();
                add(produced, output.key(), output.exactAmount().multiply(times));
                materials.computeIfAbsent(output.key(), k -> new Material()).producedBy(node);
            }
        }
        for (var entry : minimumPrimaryDemand.entrySet()) {
            if (entry.getValue().compareTo(demand.getOrDefault(entry.getKey(), BigInteger.ZERO)) > 0)
                return null;
        }
        // Use a bipartite graph so a recipe with many inputs and outputs still costs O(V+E).
        // The original input arcs remain present: a self-returning seed is not a material DAG.
        int topologyIndex = 0;
        for (var item : materials.values()) {
            if ((++topologyIndex & 255) == 0) PlanningCancellation.check();
            if (item.indegree == 0) ready.addLast(item);
        }
        long remaining = (long) materials.size() + active.size();
        while (!ready.isEmpty()) {
            PlanningCancellation.check();
            ready.removeFirst().releaseSuccessors(ready);
            remaining--;
        }
        boolean cyclic = remaining != 0;
        if (!proveEveryOrder && cyclic) return null;
        var reusableLongDemand = new HashMap<ReusableStockRouteKey<K>, Long>();
        for (var entry : reusableDemand.entrySet()) {
            if (entry.getValue().signum() < 0
                    || entry.getValue().compareTo(BigInteger.valueOf(Sat.SAT)) >= 0) return null;
            reusableLongDemand.put(entry.getKey(), entry.getValue().longValueExact());
        }
        Map<ReusableStockAllocationKey<K>, Long> reusableAssignments = Map.of();
        if (!reusableLongDemand.isEmpty()) {
            var reusableAllocation = ReusableStockMatcher.allocate(
                    graph.reusableStock(), reusableLongDemand,
                    route -> graph.reusableStockCandidates(route.source(), route.plannedKey()));
            if (!reusableAllocation.feasible()) return null;
            reusableAssignments = reusableAllocation.allocation();
        }
        if (cyclic && (!proveEveryOrder || !primaryConnected(active.keySet(), target)))
            return null;
        var used = new HashMap<K, Long>();
        var usedReusable = new HashMap<ReusableStockUsageKey<K>, Long>();
        for (var entry : reusableAssignments.entrySet()) {
            var route = entry.getKey().route();
            var source = route.source();
            var usage = new ReusableStockUsageKey<>(
                    source.storageScope(), source.poolScope(), source.routingScope(),
                    route.plannedKey(), entry.getKey().actualKey());
            usedReusable.merge(usage, entry.getValue(), Sat::add);
        }
        var missing = new HashMap<K, Long>();
        var gross = new HashMap<K, Long>();
        for (var entry : demand.entrySet()) {
            PlanningCancellation.check();
            K key = entry.getKey();
            BigInteger needed = entry.getValue().subtract(produced.getOrDefault(key, BigInteger.ZERO));
            BigInteger stock = BigInteger.valueOf(graph.ordinaryStock(key));
            if (needed.compareTo(stock) > 0) {
                BigInteger deficit = needed.subtract(stock);
                if (mode != Mode.LEAF_MISSING || key.equals(target) || !graph.patternsFor(key).isEmpty()
                        || produced.containsKey(key) || deficit.compareTo(BigInteger.valueOf(Sat.SAT)) > 0)
                    return null;
                missing.put(key, deficit.longValueExact());
                needed = stock;
            }
            // A cyclic vector may need startup stock even when its net balance is zero. Draw only
            // available stock, bounded by the selected recipes' gross consumption. No missing or
            // invented stock is permitted, and all-order execution below must certify this draw.
            if (cyclic || mode == Mode.FEEDBACK) needed = entry.getValue().min(stock);
            if (needed.signum() > 0) used.put(key, needed.longValueExact());
            gross.put(key, entry.getValue().min(BigInteger.valueOf(Sat.SAT)).longValueExact());
        }
        // In a material DAG, complete net balance is also an all-enabled-orders certificate:
        // the earliest unfinished producer has no unfinished supplier and therefore has its inputs.
        // These completed tables are privately owned; freezing need not rehash large inventories.
        var plan = new CraftPlan<>(true, missing.isEmpty(), Map.copyOf(active),
                Collections.unmodifiableMap(used), Map.copyOf(usedReusable), Map.copyOf(missing),
                Collections.unmodifiableMap(gross), demand.size(), false);
        return (!cyclic || mode != Mode.ALL_ORDERS || UnorderedByproductSafety.allOrdersFinishSmall(plan, target, amount))
                ? plan : null;
    }

    // On a DAG, positive primary demand already traces back to the target. A cycle can
    // justify its own primary batches while feeding only a side output to the order.
    // Follow only selected producers, never unused alternatives or side-output edges.
    private static <K> boolean primaryConnected(Set<CraftPattern<K>> active, K target) {
        var pending = new ArrayList<>(active);
        var needed = new HashSet<K>();
        needed.add(target);
        int slots = 0;
        while (!pending.isEmpty()) {
            int before = pending.size();
            for (int i = before - 1; i >= 0; i--) {
                var pattern = pending.get(i);
                if (!needed.contains(pattern.output())) continue;
                pending.remove(i);
                for (var input : pattern.inputs()) {
                    if ((++slots & 255) == 0) PlanningCancellation.check();
                    needed.add(input.key());
                }
            }
            if (pending.size() == before) return false;
        }
        return true;
    }

    private static <K> void add(Map<K, BigInteger> map, K key, BigInteger amount) {
        map.merge(key, amount, BigInteger::add);
    }

    private static <K> BigInteger requiredUnits(CraftInput<K> input, BigInteger firings) {
        if (!input.returned()) return input.exactAmount().multiply(firings);
        BigInteger uses = BigInteger.valueOf(input.uses());
        return input.exactAmount().multiply(firings.add(uses).subtract(BigInteger.ONE).divide(uses));
    }

    private record Edge(Node to, Edge next) {}

    private static class Node {
        int indegree;
        Edge outgoing;

        void link(Node to) {
            outgoing = new Edge(to, outgoing);
            to.indegree++;
        }

        void releaseSuccessors(ArrayDeque<Node> ready) {
            int visited = 0;
            for (var edge = outgoing; edge != null; edge = edge.next) {
                if ((++visited & 127) == 0) PlanningCancellation.check();
                if (--edge.to.indegree == 0) ready.addLast(edge.to);
            }
        }
    }

    // We process all slots of one recipe together. Remembering that recipe in
    // each direction deduplicates topology edges without losing self-returns.
    private static final class Material extends Node {
        private Node producer;
        private Node consumer;

        void producedBy(Node recipe) {
            if (producer != recipe) recipe.link(this);
            producer = recipe;
        }

        void consumedBy(Node recipe) {
            if (consumer != recipe) link(recipe);
            consumer = recipe;
        }
    }
}
