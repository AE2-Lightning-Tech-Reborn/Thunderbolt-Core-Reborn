package com.moakiee.thunderbolt.core.crafting.big;

import com.moakiee.thunderbolt.core.crafting.planner.*;
import com.moakiee.thunderbolt.core.storage.big.BigAmounts;

import java.math.BigInteger;
import java.util.*;
import java.util.function.IntPredicate;

/**
 * Recount the primary routes of a one-unit template from the target back to its ingredients.
 * Keep original pattern identities, including selected member-to-tag transfers. A byproduct
 * can cover a shortage at certification but can never trigger an extra primary batch.
 */
final class V3BigRecount {
    private V3BigRecount() {}

    static <K> Optional<BigCraftingPlanner.Result<K>> tryPlan(
            CraftGraph<K> graph, K target, BigInteger amount, Map<K, BigInteger> stock,
            CraftPlan<K> template, IntPredicate spend) {
        var producers = new HashMap<K, List<CraftPattern<K>>>();
        var pending = new HashMap<K, Integer>();
        for (var route : template.firings().keySet()) {
            PlanningCancellation.check();
            if (route.hasStatefulInputs() || !spend.test(1 + route.inputs().size() + route.byproducts().size()))
                return Optional.empty();
            producers.computeIfAbsent(route.output(), k -> new ArrayList<>()).add(route);
            for (var input : route.inputs()) pending.merge(input.key(), 1, Integer::sum);
        }

        var need = new HashMap<K, BigInteger>();
        need.put(target, amount);
        var ready = new ArrayDeque<K>();
        for (K key : producers.keySet()) if (!pending.containsKey(key)) ready.add(key);
        var counts = new LinkedHashMap<CraftPattern<K>, BigInteger>();
        int processed = 0;
        while (!ready.isEmpty()) {
            PlanningCancellation.check();
            K key = ready.removeFirst();
            processed++;
            var left = need.getOrDefault(key, BigInteger.ZERO);
            if (!key.equals(target)) left = left.subtract(stock.getOrDefault(key, BigInteger.ZERO));
            var routes = producers.get(key);
            if (routes.size() > 1) {
                // Preserve catalog order on ties, preferring the unit's main supplier to its
                // remainder routes. Bound scans of unrelated alternatives by the same budget.
                var all = graph.patternsFor(key);
                if (!spend.test(all.size())) return Optional.empty();
                routes.clear();
                for (var route : all) if (template.firings().containsKey(route)) routes.add(route);
                routes.sort(Comparator.<CraftPattern<K>>comparingLong(template.firings()::get).reversed());
            }
            for (var route : routes) {
                PlanningCancellation.check();
                var runs = BigInteger.ZERO;
                if (left.signum() > 0) {
                    // Split this key's single aggregate demand. A template supplier may only
                    // repeat its original allocation up to the requested number of units.
                    var batch = route.exactOutputAmount();
                    var cap = amount.multiply(BigInteger.valueOf(template.firings().get(route)));
                    runs = left.subtract(BigInteger.ONE).divide(batch).add(BigInteger.ONE).min(cap);
                    if (runs.bitLength() > BigAmounts.MAX_BITS) return Optional.empty();
                    counts.put(route, runs);
                    left = left.subtract(runs.multiply(batch));
                }
                // Release even unused routes so all consumers are accounted for before rounding.
                for (var input : route.inputs()) {
                    K raw = input.key();
                    if (runs.signum() > 0) need.merge(raw, runs.multiply(input.exactAmount()), BigInteger::add);
                    if (pending.merge(raw, -1, Integer::sum) == 0 && producers.containsKey(raw))
                        ready.addLast(raw);
                }
            }
        }
        if (processed != producers.size()) return Optional.empty();
        return BigExecutionRecovery.fromWholeCounts(graph, target, amount, stock, counts, spend);
    }
}
