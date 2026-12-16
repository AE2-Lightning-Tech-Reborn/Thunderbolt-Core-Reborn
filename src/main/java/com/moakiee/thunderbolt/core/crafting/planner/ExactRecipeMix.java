package com.moakiee.thunderbolt.core.crafting.planner;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Reduce missing raw inputs before the diagnostic sweep accounts for stock. */
final class ExactRecipeMix {
    private static final int MAX_PAIR_WORK = 16_384;

    private ExactRecipeMix() {}

    static <K> void reduceShortage(CraftGraph<K> graph, List<CraftPattern<K>> routes, Set<K> emitted,
            Map<CraftPattern<K>, BigInteger> fired, Map<K, BigInteger> need) {
        // Only direct consumption is linear in the firing count. Leave seed, surplus and
        // intermediate production to the normal planner and execution recovery.
        for (var route : routes) {
            if (route.hasStatefulInputs() || !route.byproducts().isEmpty()) return;
            for (var input : route.inputs()) {
                PlanningCancellation.check();
                if (!graph.patternsFor(input.key()).isEmpty() || emitted.contains(input.key())
                        || graph.seedOnlyStock(input.key()) != 0) return;
            }
        }

        int budget = MAX_PAIR_WORK;
        for (var from : routes) {
            if (!fired.containsKey(from)) continue;
            for (var to : routes) {
                if (from == to) continue;
                PlanningCancellation.check();
                long slots = 1L + from.inputs().size() + to.inputs().size();
                // Each changed key contributes at most two breakpoints, scored across all keys.
                if (slots > budget / slots) return;
                budget -= (int) (slots * slots);
                exchange(graph, from, to, fired, need);
                if (!fired.containsKey(from)) break;
            }
        }
    }

    private static <K> void exchange(CraftGraph<K> graph, CraftPattern<K> from, CraftPattern<K> to,
            Map<CraftPattern<K>, BigInteger> fired, Map<K, BigInteger> need) {
        // Exchange whole blocks of identical output so the requested amount and surplus stay fixed.
        var gcd = from.exactOutputAmount().gcd(to.exactOutputAmount());
        var remove = to.exactOutputAmount().divide(gcd);
        var add = from.exactOutputAmount().divide(gcd);
        var limit = fired.get(from).divide(remove);
        if (limit.signum() == 0) return;

        var delta = new HashMap<K, BigInteger>();
        for (var input : from.inputs())
            delta.merge(input.key(), input.exactAmount().multiply(remove).negate(), BigInteger::add);
        for (var input : to.inputs())
            delta.merge(input.key(), input.exactAmount().multiply(add), BigInteger::add);
        delta.values().removeIf(n -> n.signum() == 0);

        // Total shortage is a sum of max(0, demand + k * delta - stock). Its integer
        // minimum lies at an endpoint or next to a stock crossing, even for huge orders.
        var candidates = new TreeSet<BigInteger>();
        candidates.add(limit);
        var balances = new ArrayList<Balance>(delta.size());
        BigInteger best = ZERO;
        for (var entry : delta.entrySet()) {
            K key = entry.getKey();
            var balance = need.getOrDefault(key, ZERO).subtract(graph.exactStock(key));
            balances.add(new Balance(balance, entry.getValue()));
            best = best.add(balance.max(ZERO));
            if (balance.signum() == entry.getValue().signum()) continue;
            var crossing = balance.negate().divide(entry.getValue());
            if (crossing.compareTo(limit) < 0) {
                if (crossing.signum() > 0) candidates.add(crossing);
                candidates.add(crossing.add(ONE));
            }
        }
        BigInteger move = ZERO;
        for (var count : candidates) {
            if (best.signum() == 0) break;
            PlanningCancellation.check();
            BigInteger missing = ZERO;
            for (var balance : balances) {
                var excess = balance.initial.add(count.multiply(balance.change));
                if (excess.signum() > 0) missing = missing.add(excess);
                if (missing.compareTo(best) >= 0) break;
            }
            if (missing.compareTo(best) < 0) {
                best = missing;
                move = count;
            }
        }
        if (move.signum() == 0) return;
        var left = fired.get(from).subtract(move.multiply(remove));
        if (left.signum() == 0) fired.remove(from);
        else fired.put(from, left);
        fired.merge(to, move.multiply(add), BigInteger::add);
        for (var entry : delta.entrySet()) {
            K key = entry.getKey();
            var updated = need.getOrDefault(key, ZERO).add(move.multiply(entry.getValue()));
            if (updated.signum() == 0) need.remove(key);
            else need.put(key, ExactDiagnosticPlanner.checked(updated));
        }
    }

    private record Balance(BigInteger initial, BigInteger change) {}
}
