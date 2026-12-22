package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.PriorityQueue;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;

/**
 * Connect a missing primary route to an already priced supply boundary.
 * Only open unpriced ingredients, once each. A recipe becomes eligible when
 * its last unknown input is settled. Insertions therefore form a DAG, even
 * when the full graph has cycles. The caller still has to pay every batch.
 */
final class V3PriceClosure {
    private V3PriceClosure() {}

    private record Lot(int key, int origin, double units) {}

    /**
     * After a policy restricted inventory, decide whether a fresh price
     * for the finite piles is worthwhile. Skip inputs already reachable
     * without those piles. Settle the largest available lot first so a cycle cannot
     * amplify it repeatedly. Take the best conversion per limiting stockpile
     * and sum independent offers at the target. A second shared input, a
     * late conversion or a route outside this projection can invalidate the
     * estimate in either direction. It never changes the quantity bounds.
     */
    static <K> boolean covers(ConsumptionIndex<K> index, long[] stock, K target, long amount,
            boolean[] supplied, CraftPlannerV3.Budget budget) {
        int root = index.keyId(target);
        if (supplied == null || supplied[root]) return true;
        var keys = new ArrayList<Integer>();
        var consumers = new HashMap<Integer, ArrayList<Integer>>();
        var waiting = new HashMap<Integer, Integer>();
        var queue = new PriorityQueue<>(Comparator.comparingDouble(Lot::units).reversed()
                .thenComparingInt(Lot::key).thenComparingInt(Lot::origin));
        keys.add(root);
        consumers.put(root, new ArrayList<>());
        for (int at = 0; at < keys.size(); at++) {
            int k = keys.get(at);
            if (stock[k] > 0 && k != root) queue.add(new Lot(k, k, stock[k]));
            int first = index.producerStart[k], last = index.producerStart[k + 1];
            if (!budget.spend(1 + last - first)) return false;
            for (int i = first; i < last; i++) {
                int p = index.producer[i], needs = 0;
                int slots = index.useStart[p + 1] - index.useStart[p];
                if (slots > 0 && !budget.spend(slots)) return false;
                for (int j = index.useStart[p]; j < index.useStart[p + 1]; j++) {
                    int input = index.useKey[j];
                    if (supplied[input]) continue;
                    consumers.computeIfAbsent(input, key -> {
                        keys.add(key);
                        return new ArrayList<>();
                    }).add(p);
                    needs++;
                }
                if (needs == 0) return true;
                waiting.put(p, needs);
            }
        }
        var prices = new HashMap<Integer, Lot>();
        var best = new HashMap<Integer, Double>();
        double covered = stock[root];
        while (!queue.isEmpty()) {
            PlanningCancellation.check();
            var offer = queue.remove();
            if (prices.putIfAbsent(offer.key, offer) != null) continue;
            int visits = 0;
            for (int p : consumers.get(offer.key)) {
                if ((++visits & 255) == 0) PlanningCancellation.check();
                int out = index.out[p];
                if (prices.containsKey(out) || waiting.merge(p, -1, Integer::sum) > 0) continue;
                int origin = offer.origin;
                double batches = Double.POSITIVE_INFINITY;
                for (int j = index.useStart[p]; j < index.useStart[p + 1]; j++) {
                    if ((++visits & 255) == 0) PlanningCancellation.check();
                    var input = prices.get(index.useKey[j]);
                    if (input == null) continue;
                    double capacity = Math.floor(input.units / index.useAmount[j]);
                    if (capacity < batches) {
                        origin = input.origin;
                        batches = capacity;
                    }
                }
                if (batches <= 0) continue;
                double units = batches * index.outAmount[p];
                if (out == root) {
                    double old = best.getOrDefault(origin, 0.0);
                    if (units <= old) continue;
                    best.put(origin, units);
                    covered += units - old;
                    if (covered >= amount) return true;
                } else queue.add(new Lot(out, origin, stock[out] + units));
            }
        }
        return false;
    }

    static <K> LinkedHashMap<K, CraftPattern<K>> connect(CraftGraph<K> graph, K target,
            ToDoubleFunction<K> boundary, CraftPlannerV3.Budget budget) {
        var seen = new HashSet<K>();
        var pending = new ArrayDeque<K>();
        var ready = new ArrayDeque<K>();
        var active = new LinkedHashMap<K, CraftPattern<K>>();
        var prices = new HashMap<K, Double>();
        var consumers = new HashMap<K, ArrayList<CraftPattern<K>>>();
        seen.add(target);
        pending.add(target);
        while (!pending.isEmpty() || !ready.isEmpty()) {
            PlanningCancellation.check();
            boolean waking = !ready.isEmpty();
            K key = waking ? ready.remove() : pending.remove();
            if (!waking && !key.equals(target)) {
                if (active.containsKey(key)) continue;
                // Late offers can pay for a parent while its siblings are still
                // queued. Do not explore an input if every caller has settled.
                boolean needed = false;
                for (var caller : consumers.get(key)) {
                    if (!budget.spend()) return null;
                    if (!active.containsKey(caller.output())) {
                        needed = true;
                        break;
                    }
                }
                if (!needed) {
                    consumers.remove(key);
                    seen.remove(key);
                    continue;
                }
            }
            var routes = waking ? consumers.remove(key) : graph.patternsFor(key);
            if (routes == null) continue;
            if (!budget.spend(1 + routes.size())) return null;
            var candidates = new LinkedHashMap<K, CraftPattern<K>>();
            int visited = 0;
            for (var p : routes) {
                if ((++visited & 255) == 0) PlanningCancellation.check();
                K out = p.output();
                if (active.containsKey(out) || !waking && !key.equals(out)) continue;
                if (p.inputs().size() + (long) p.byproducts().size() >= budget.remaining()) continue;
                if (!budget.spend(1 + p.inputs().size() + p.byproducts().size())) return null;
                if (!V3StockSupport.ordinary(p)) continue;
                double quote = p.executionCost();
                for (var slot : p.inputs()) {
                    K input = slot.key();
                    if (active.containsKey(input)) quote += prices.get(input) * slot.amount();
                    else {
                        double price = boundary.applyAsDouble(input);
                        quote += price * slot.amount();
                        if (!waking && !Double.isFinite(price)) {
                            consumers.computeIfAbsent(input, ignored -> new ArrayList<>()).add(p);
                            if (seen.add(input)) pending.addLast(input);
                        }
                    }
                }
                quote /= p.outputAmount();
                if (quote < prices.getOrDefault(out, Double.POSITIVE_INFINITY)) {
                    candidates.put(out, p);
                    prices.put(out, quote);
                }
            }
            active.putAll(candidates);
            if (active.containsKey(target)) break;
            ready.addAll(candidates.keySet());
        }
        return active;
    }

    record Allocation<K>(long amount, IdentityHashMap<CraftPattern<K>, Long> counts) {}

    /**
     * Price closure has partitioned the inputs. Keep all competing purchases,
     * including tag edges, but omit independently producible inputs from the
     * quantity model. The caller must buy them when expanding the original bill.
     * Only the counts are portable. Even an optimal bound here is local.
     */
    static <K> Allocation<K> distribute(CraftGraph<K> graph, K target, long amount,
            Predicate<K> supplied, CraftPlannerV3.Budget budget) {
        var routes = new HashMap<K, List<CraftPattern<K>>>();
        var physical = new IdentityHashMap<CraftPattern<K>, CraftPattern<K>>();
        var pending = new ArrayDeque<K>();
        pending.add(target);
        while (!pending.isEmpty()) {
            PlanningCancellation.check();
            K key = pending.remove();
            if (routes.containsKey(key)) continue;
            if (!V3BulkMix.fitsQuantity(graph.hasTagConversions(), routes.size() + 1, physical.size())) return null;
            var options = new ArrayList<CraftPattern<K>>();
            routes.put(key, options);
            next: for (var p : graph.patternsFor(key)) {
                if (!budget.spend(1 + p.inputs().size() + p.byproducts().size())) return null;
                if (!p.output().equals(key) || !V3StockSupport.ordinary(p)) continue;
                var inputs = new ArrayList<CraftInput<K>>();
                for (var slot : p.inputs()) {
                    if (slot.key().equals(key) || slot.key().equals(target)) continue next;
                    if (!supplied.test(slot.key())) inputs.add(slot);
                }
                // A complete supply route belongs to the price closure. An
                // eligible tag must keep its one physical input unchanged.
                if (inputs.isEmpty() || p.executionCost() == 0 && inputs.size() != p.inputs().size()) continue;
                var projected = p.projectMaterials(inputs, List.of());
                if (physical.put(projected, p) != null) continue;
                if (!V3BulkMix.fitsQuantity(graph.hasTagConversions(), routes.size(), physical.size())) return null;
                options.add(projected);
                for (var slot : inputs) pending.add(slot.key());
            }
        }
        var reduced = graph.withPatterns(routes);
        var index = PrimaryInputIndex.build(reduced, target);
        var quantity = V3BulkMix.largest(reduced, target, amount, index, budget);
        if (quantity == null || quantity.plan() == null || quantity.amount() <= graph.ordinaryStock(target)) return null;
        var counts = new IdentityHashMap<CraftPattern<K>, Long>();
        for (var entry : quantity.plan().firings().entrySet()) {
            var p = physical.get(entry.getKey());
            if (p == null || counts.put(p, entry.getValue()) != null) return null;
        }
        return new Allocation<>(quantity.amount(), counts);
    }
}
