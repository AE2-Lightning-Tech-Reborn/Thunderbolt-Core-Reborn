package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.moakiee.thunderbolt.core.crafting.planner.V3ResidualProof.Row;
import com.moakiee.thunderbolt.core.crafting.planner.V3ResidualProof.Term;

/**
 * Propagate bounds on the unfinished counts under inventory and blocking
 * inequalities. A nonnegative combination of material rows can remove an
 * intermediate conversion. The last recipe to reduce the combined stock
 * leaves at least the smallest refund. All branches must be safe.
 */
final class V3ResidualBounds {
    private final V3ResidualProof proof;
    private final int width;
    private final int source;
    private final long gain;
    private final List<Term> losses;
    private final long totalLoss;
    private final long margin;
    private final OutputFloor floor;

    private V3ResidualBounds(V3ResidualProof proof, int width, int source, long gain,
            List<Term> losses, long totalLoss, long margin) {
        this.proof = proof;
        this.width = width;
        this.source = source;
        this.gain = gain;
        this.losses = losses;
        this.totalLoss = totalLoss;
        this.margin = margin;
        this.floor = losses.size() < 2 ? null : OutputFloor.find(proof, width, losses);
    }

    // Several remaining payments can cover a deficit together even when
    // no individual one is mandatory. If they produce the same material,
    // its consumers must account for at least the cheapest fractional mix.
    private record Debit(int id, long loss, long output) {}

    private record OutputFloor(Row item, List<Debit> order) {
        static OutputFloor find(V3ResidualProof proof, int width, List<Term> losses) {
            if (!proof.budget.spend(proof.passWork)) return null;
            var rates = new long[proof.total.length];
            for (var t : losses) rates[t.id()] = t.amount();
            for (int k = 0; k < width; k++) {
                var item = proof.items[k];
                if (item.produced.size() != losses.size()) continue;
                var order = new ArrayList<Debit>(losses.size());
                for (var t : item.produced) {
                    if (rates[t.id()] == 0) break;
                    order.add(new Debit(t.id(), rates[t.id()], t.amount()));
                }
                if (order.size() != losses.size()) continue;
                // Products have been combined by material and firing.
                // An unrepresentable comparison abandons this projection.
                order.sort((a, b) -> Long.compare(Math.multiplyExact(a.output, b.loss),
                        Math.multiplyExact(b.output, a.loss)));
                return new OutputFloor(item, order);
            }
            return null;
        }

        boolean tighten(long need, long[] low, long[] high) {
            long output = 0;
            for (var debit : order) {
                long capacity = high[debit.id] * debit.loss;
                if (capacity >= need) {
                    // Earlier lots are whole. Only the last one can be
                    // fractional, and the actual output is an integer.
                    try {
                        output += Java17Compat.ceilDiv(Math.multiplyExact(need, debit.output), debit.loss);
                    } catch (ArithmeticException overflow) {
                        return true;
                    }
                    return V3ResidualBounds.tighten(item.consumed, List.of(), item.end - output, low, high);
                }
                need -= capacity;
                output += high[debit.id] * debit.output;
            }
            return false;
        }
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
                int source = -1;
                long refund = Long.MAX_VALUE;
                var losses = new ArrayList<Term>();
                for (int j = 0; j < delta.length; j++) {
                    if (delta[j] < 0) {
                        long loss = Math.negateExact(delta[j]);
                        refund = Math.min(refund, credit[j]);
                        losses.add(new Term(j, loss));
                    } else if (delta[j] > 0 && upper[j] != 0) {
                        if (source >= 0) return null;
                        source = j;
                    }
                }
                if (source < 0 || losses.isEmpty()) return null;
                if (refund > 0 && end >= refund && Math.multiplyExact(delta[source], upper[source]) > end - refund) {
                    // One debit can be bounded by division even if the
                    // total weighted withdrawal would overflow.
                    long totalLoss = 0;
                    if (losses.size() > 1) {
                        for (var t : losses)
                            totalLoss = Math.addExact(totalLoss, Math.multiplyExact(t.amount(), proof.total[t.id()]));
                    }
                    return new V3ResidualBounds(proof, width, source, delta[source], losses, totalLoss, end - refund);
                }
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
            // After the last debit the pool cannot decrease. With r batches
            // left it holds end - gain*r[source] + sum(loss[j]*r[j]).
            // If no debit has fired, the entire original loss is pending.
            long need = gain * low[source] - margin;
            if (need > 0 && losses.size() == 1) {
                var debit = losses.get(0);
                int j = debit.id();
                long required = Math.min(proof.total[j], Java17Compat.ceilDiv(need, debit.amount()));
                low[j] = Math.max(low[j], required);
                if (low[j] > high[j]) return true;
            } else if (need > 0) {
                long slack = -Math.min(need, totalLoss);
                for (var t : losses) slack += t.amount() * high[t.id()];
                if (slack < 0) return true;
                for (var t : losses) {
                    int j = t.id();
                    low[j] = Math.max(low[j], high[j] - slack / t.amount());
                    if (low[j] > high[j]) return true;
                }
                if (floor != null) {
                    if (!proof.budget.spend(Java17Compat.ceilDiv(losses.size() + floor.item.consumed.size(), 8))) return false;
                    if (!floor.tighten(Math.min(need, totalLoss), low, high)) return true;
                }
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
        if (lo >= hi) {
            // A pending debit must be blocked, a completed one need not be.
            // Separate these cases after fixing the upstream supply. A
            // false result in either branch leaves the proof inconclusive.
            if (losses.size() == 1) return false;
            for (var t : losses) {
                int j = t.id();
                if (low[j] != 0 || high[j] == 0) continue;
                var complete = high.clone();
                complete[j] = 0;
                if (!exclude(low.clone(), complete)) return false;
                low[j] = 1;
                return exclude(low, high);
            }
            return false;
        }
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
