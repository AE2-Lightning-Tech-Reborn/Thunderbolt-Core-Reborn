package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.Arrays;
import java.util.List;

import com.moakiee.thunderbolt.core.crafting.planner.V3ResidualProof.Row;
import com.moakiee.thunderbolt.core.crafting.planner.V3ResidualProof.Term;

/**
 * Propagate bounds on the unfinished counts under inventory and blocking
 * inequalities. A nonnegative combination of material rows can remove an
 * intermediate conversion. If only one recipe reduces the combined stock, its
 * last firing gives a further necessary inequality. All branches must be safe.
 */
final class V3ResidualBounds {
    private final V3ResidualProof proof;
    private final int width;
    private final int source;
    private final int process;
    private final long gain;
    private final long loss;
    private final long margin;

    private V3ResidualBounds(V3ResidualProof proof, int width, int source, int process, long gain,
            long loss, long margin) {
        this.proof = proof;
        this.width = width;
        this.source = source;
        this.process = process;
        this.gain = gain;
        this.loss = loss;
        this.margin = margin;
    }

    static boolean prove(V3ResidualProof proof, long[] upper, int width) {
        long[] delta = new long[upper.length];
        long[] credit = new long[upper.length];
        for (int i = 0; i < width; i++) {
            for (var make : proof.items[i].produced) {
                if (upper[make.id()] == 0) continue;
                for (var use : proof.inputs[make.id()]) {
                    if (use.id() == i || proof.items[use.id()].produced.isEmpty()) continue;
                    var cut = project(proof, width, i, make.id(), use, upper, delta, credit);
                    if (cut != null && cut.exclude(new long[upper.length], upper.clone())) return true;
                    if (proof.budget.refused) return false;
                }
            }
        }
        return false;
    }

    // A conversion taking a units to b units disappears from the weighted
    // sum a*out + b*in. Repeat while a unique supplier can be eliminated.
    // Preserve gross credits as well as net deltas to bound the last refund.
    private static V3ResidualBounds project(V3ResidualProof proof, int width, int item, int supplier,
            Term input, long[] upper, long[] delta, long[] credit) {
        if (!proof.budget.spend(proof.passWork)) return null;
        Arrays.fill(delta, 0);
        Arrays.fill(credit, 0);
        var included = new boolean[width];
        included[item] = true;
        try {
            long end = add(proof.items[item], 1, delta, credit);
            while (delta[supplier] > 0 && !included[input.id()]) {
                PlanningCancellation.check();
                included[input.id()] = true;
                long divisor = V3BatchPresolve.gcd(delta[supplier], input.amount());
                long factor = input.amount() / divisor;
                long weight = delta[supplier] / divisor;
                if (factor != 1) {
                    for (int j = 0; j < delta.length; j++) {
                        delta[j] = Math.multiplyExact(delta[j], factor);
                        credit[j] = Math.multiplyExact(credit[j], factor);
                    }
                }
                end = Math.addExact(Math.multiplyExact(end, factor),
                        add(proof.items[input.id()], weight, delta, credit));
                int source = -1, process = -1;
                for (int j = 0; j < delta.length; j++) {
                    if (delta[j] < 0) {
                        if (process >= 0) return null;
                        process = j;
                    } else if (delta[j] > 0 && upper[j] != 0) {
                        if (source >= 0) return null;
                        source = j;
                    }
                }
                if (source < 0 || process < 0) return null;
                long refund = credit[process];
                if (refund > 0 && end >= refund && Math.multiplyExact(delta[source], upper[source]) > end - refund)
                    return new V3ResidualBounds(proof, width, source, process, delta[source],
                            Math.negateExact(delta[process]), end - refund);
                if (proof.inputs[source].length != 1 || !proof.budget.spend(proof.passWork)) return null;
                supplier = source;
                input = proof.inputs[source][0];
            }
        } catch (ArithmeticException overflow) {
            // An unrepresentable linear combination says nothing about the plan.
        }
        return null;
    }

    private static long add(Row row, long weight, long[] delta, long[] credit) {
        for (var t : row.produced) {
            long amount = Math.multiplyExact(t.amount(), weight);
            delta[t.id()] = Math.addExact(delta[t.id()], amount);
            credit[t.id()] = Math.addExact(credit[t.id()], amount);
        }
        for (var t : row.consumed)
            delta[t.id()] = Math.subtractExact(delta[t.id()], Math.multiplyExact(t.amount(), weight));
        return Math.multiplyExact(row.end, weight);
    }

    private boolean exclude(long[] low, long[] high) {
        var previousLow = new long[low.length];
        var previousHigh = new long[high.length];
        int limit = V3ResidualProof.propagationLimit(low, high);
        for (int i = 0; i < limit; i++) {
            PlanningCancellation.check();
            if (!proof.budget.spend(2 * proof.passWork)) return false;
            System.arraycopy(low, 0, previousLow, 0, low.length);
            System.arraycopy(high, 0, previousHigh, 0, high.length);
            for (int k = 0; k < width; k++) {
                var item = proof.items[k];
                if (!tighten(item.consumed, item.produced, item.end, low, high)) return true;
            }
            // If the process fired, immediately after its last firing the weighted
            // pool held at least its refund. Every subsequent step is non-decreasing.
            // If it never fired all original process batches are still outstanding.
            long need = gain * low[source] - margin;
            if (need > 0) {
                long required = Math.min(proof.total[process], 1 + (need - 1) / loss);
                low[process] = Math.max(low[process], required);
                if (low[process] > high[process]) return true;
            }
            boolean complete = true;
            for (int j = 0; j < high.length; j++) {
                if (high[j] == 0) continue;
                int blockers = 0;
                long bound = 0;
                Term last = null;
                for (var slot : proof.inputs[j]) {
                    var item = proof.items[slot.id()];
                    long gap = slot.amount() - 1 - item.end;
                    for (var t : item.produced) gap += t.amount() * high[t.id()];
                    for (var t : item.consumed) gap -= t.amount() * low[t.id()];
                    if (gap < 0 || low[j] == 0 && gap < slot.amount()) continue;
                    blockers++;
                    last = slot;
                    bound = Math.max(bound, low[j] + gap / slot.amount());
                }
                high[j] = Math.min(high[j], bound);
                if (low[j] > high[j]) return true;
                if (high[j] > 0) complete = false;
                if (blockers == 1 && low[j] > 0) {
                    var item = proof.items[last.id()];
                    if (!tighten(item.produced, item.consumed, last.amount() - 1 - item.end, low, high))
                        return true;
                }
            }
            if (complete) return true;
            if (Arrays.equals(previousLow, low) && Arrays.equals(previousHigh, high)) break;
        }
        long lo = low[source], hi = high[source];
        if (lo >= hi) return false;
        long mid = lo == 0 ? 0 : lo + (hi - lo) / 2;
        var left = high.clone();
        left[source] = mid;
        if (!exclude(low.clone(), left)) return false;
        low[source] = mid + 1;
        return exclude(low, high);
    }

    /** Necessary inequality: offset + plus*r - minus*r >= 0. */
    private static boolean tighten(List<Term> plus, List<Term> minus, long offset, long[] low, long[] high) {
        long slack = offset;
        for (var t : plus) slack += t.amount() * high[t.id()];
        for (var t : minus) slack -= t.amount() * low[t.id()];
        if (slack < 0) return false;
        for (var t : plus) low[t.id()] = Math.max(low[t.id()], high[t.id()] - slack / t.amount());
        for (var t : minus) high[t.id()] = Math.min(high[t.id()], low[t.id()] + slack / t.amount());
        return true;
    }
}
