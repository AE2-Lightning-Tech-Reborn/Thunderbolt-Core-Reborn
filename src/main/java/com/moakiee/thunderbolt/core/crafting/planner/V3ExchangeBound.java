package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * A plan-dependent inventory bound for non-growing feedback. A fixed price
 * cannot pay for both directions of a profitable conversion. A legal plan can
 * use either direction, and may discard individual byproducts. Allow prices
 * below a fixed anchor to fall with the set of outputs actually credited.
 */
final class V3ExchangeBound {
    private record Transfer(int from, Map<Integer, Long> row) {}
    private record Required(int output, long cost, long amount) {}

    private final CraftPlannerV3.Budget budget;
    private final Map<Long, Double> edges = new HashMap<>();
    private final List<Transfer> deferred = new ArrayList<>();
    private final Map<Integer, List<Map<Integer, Long>>> consumers = new HashMap<>();
    private final List<Map<Integer, Long>> other = new ArrayList<>();
    private final ArrayDeque<Integer> pending = new ArrayDeque<>();
    private final Map<Integer, Long> seeds = new HashMap<>();
    private final Map<Integer, Required> required = new HashMap<>();
    private int next;
    private long demand;
    private int[] anchor;

    V3ExchangeBound(CraftPlannerV3.Budget budget, long amount) {
        this.budget = budget;
        demand = amount;
    }

    boolean needs(int output) {
        return next == output;
    }

    // Follow the forced part of a single-input supply chain. A stock
    // payment, another producer or a side supply ends the implication.
    void require(int input, long cost, long amount, long available) {
        // Stop at the first repeated material. Closing the loop must not
        // overwrite the earlier obligation pointing towards the goal.
        if (demand <= available || input == 0 || required.containsKey(input)) return;
        required.put(input, new Required(next, cost, amount));
        next = input;
        demand = Math.multiplyExact(cost, Java17Compat.ceilDiv(demand - available, amount));
    }

    void reserveSeed(int id, long seed) {
        seeds.put(id, seed);
    }

    private static long edge(int from, int to) {
        return ((long) from << 32) | to;
    }

    // Only genuine one-input conversions can be paid by the SCC inequality.
    // An extra input, even if unpriced or returned, can fund internal growth.
    boolean defer(int from, Map<Integer, Long> row) {
        if (from < 0) {
            other.add(row);
            return false;
        }
        if (!budget.spend(row.size())) return false;
        consumers.computeIfAbsent(from, k -> new ArrayList<>()).add(row);
        boolean reverse = false;
        int slots = 0;
        for (int to : row.keySet()) {
            if ((++slots & 255) == 0) PlanningCancellation.check();
            if (to == from) continue;
            // Keep reversible packing and unpacking in the same basis.
            // A profitable pair or a joint credit can require a discount.
            double ratio = (double) -row.get(to) / row.get(from);
            edges.merge(edge(from, to), ratio, Math::max);
            Double inverse = edges.get(edge(to, from));
            reverse |= inverse != null && (row.size() > 2 || ratio * inverse > 1.0);
        }
        // Which rows to defer is only a proposal heuristic. All retained
        // inequalities are verified by the caller, all deferred ones below.
        // A required input can also return through multiple intermediates.
        // Keep the forced chain itself in the original price system.
        var step = required.get(from);
        if (from != 0 && row.containsKey(0)) return false;
        if (step == null ? !reverse : row.containsKey(step.output)) return false;
        deferred.add(new Transfer(from, row));
        return true;
    }

    boolean verify(long[] weights) {
        if (!budget.spend(weights.length)) return false;
        anchor = new int[weights.length];
        Arrays.fill(anchor, -1);
        for (var move : deferred) {
            PlanningCancellation.check();
            if (!budget.spend(1 + move.row.size())) return false;
            if (paid(move.row, weights, false)) continue;
            int root = move.from;
            if (adjustable(root)) return false;
            anchor[root] = root;
            if (!follow(move.row, root, weights)) return false;
        }
        while (!pending.isEmpty()) {
            int key = pending.removeFirst();
            for (var move : consumers.getOrDefault(key, List.of())) {
                PlanningCancellation.check();
                if (!follow(move, anchor[key], weights)) return false;
            }
        }
        // Only a single-input withdrawal that can be forced before the
        // refill may spend the initial seed stock. Ignore its other uses.
        for (var entry : seeds.entrySet()) {
            int key = entry.getKey();
            if (weights[key] == 0) continue;
            for (var row : consumers.getOrDefault(key, List.of())) {
                PlanningCancellation.check();
                if (!budget.spend(row.size())) return false;
                if (row.get(key) > entry.getValue() && !paid(row, weights, true)) return false;
            }
        }
        for (var row : other) {
            PlanningCancellation.check();
            if (!budget.spend(1 + row.size())) return false;
            if (!paid(row, weights, true) && !closedDiscount(row, weights)) return false;
        }
        return true;
    }

    // In any legal plan follow the credited unary edges of each underpaid
    // transfer. Reachable keys with no return to the root can be priced zero.
    // For the rest, scale the plan's non-growing SCC weights to the root price
    // and take their minimum with the proposed prices. Each conversion now
    // pays all its credited outputs: use the inequality for whichever of the
    // two prices the input took. The goal price stays fixed and inventory cannot gain value.
    private boolean follow(Map<Integer, Long> row, int root, long[] weights) {
        if (!budget.spend(1 + row.size())) return false;
        int slots = 0;
        for (var entry : row.entrySet()) {
            if ((++slots & 255) == 0) PlanningCancellation.check();
            int k = entry.getKey();
            if (entry.getValue() >= 0 || weights[k] == 0 || anchor[k] == root) continue;
            // If this path is used, the mandatory k -> root step closes
            // a cycle. Its positive SCC prices force k to be worth at least
            // amount / cost times the root. No discount need cross k if
            // the proposed price is already at or below that lower bound.
            var step = required.get(k);
            if (step != null && step.output == root
                    && Math.multiplyExact(step.cost, weights[k]) <= Math.multiplyExact(step.amount, weights[root]))
                continue;
            if (k == 0 || anchor[k] >= 0) return false;
            anchor[k] = root;
            pending.addLast(k);
        }
        return true;
    }

    // If one adjustable input covers the credits, scale the entire downstream
    // conversion region by that input's price ratio. Each unary transfer was
    // paid before scaling. It stays paid if all its outputs take the same or
    // a smaller ratio. Overlapping regions take the minimum. A path to any
    // other fixed anchor or an unexamined mixed use invalidates the proposal.
    private boolean closedDiscount(Map<Integer, Long> row, long[] weights) {
        if (!budget.spend(row.size())) return false;
        long credit = 0, best = 0;
        int payer = -1;
        var region = new HashSet<Integer>();
        int slots = 0;
        for (var entry : row.entrySet()) {
            if ((++slots & 255) == 0) PlanningCancellation.check();
            int k = entry.getKey();
            long value = Math.multiplyExact(entry.getValue(), weights[k]);
            if (value < 0) {
                credit = Math.subtractExact(credit, value);
                if (region.add(k)) pending.addLast(k);
            } else if (value > best && adjustable(k) && !seeds.containsKey(k)) {
                payer = k;
                best = value;
            }
        }
        if (payer < 0 || best < credit) return false;
        while (!pending.isEmpty()) {
            PlanningCancellation.check();
            int key = pending.removeFirst();
            if (key == 0 || anchor[key] >= 0 || seeds.containsKey(key)) return false;
            for (var transfer : consumers.getOrDefault(key, List.of())) {
                if (!budget.spend(1 + transfer.size()) || !paid(transfer, weights, false)) return false;
                for (int out : transfer.keySet()) {
                    if ((++slots & 255) == 0) PlanningCancellation.check();
                    if (out != key && out != payer && weights[out] > 0 && region.add(out)) pending.addLast(out);
                }
            }
            for (var mixed : other) {
                PlanningCancellation.check();
                if (!budget.spend() || mixed.getOrDefault(key, 0L) > 0) return false;
            }
        }
        return true;
    }

    private boolean adjustable(int key) {
        return anchor[key] >= 0 && anchor[key] != key;
    }

    // A mixed input must stay funded even at the lowest possible prices.
    private boolean paid(Map<Integer, Long> row, long[] weights, boolean fixedOnly) {
        long value = 0;
        int slots = 0;
        for (var entry : row.entrySet()) {
            if ((++slots & 255) == 0) PlanningCancellation.check();
            int k = entry.getKey();
            long net = entry.getValue();
            if (fixedOnly && net > 0 && (adjustable(k) || seeds.containsKey(k))) continue;
            value = Math.addExact(value, Math.multiplyExact(net, weights[k]));
        }
        return value >= 0;
    }
}
