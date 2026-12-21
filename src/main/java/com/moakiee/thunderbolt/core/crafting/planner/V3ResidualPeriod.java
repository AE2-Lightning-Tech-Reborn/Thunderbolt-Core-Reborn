package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.Arrays;

import com.moakiee.thunderbolt.core.crafting.planner.V3ResidualProof.Row;

/**
 * Cut the residual system at a recipe whose absence already excludes a stall.
 * With r outstanding firings of this recipe, enclose each upstream quantity by
 * affine functions of r. When batch division loses information, split r into
 * residue classes using the actual slope and divisor of the conversion.
 */
final class V3ResidualPeriod {
    private final V3ResidualProof proof;
    private final Row pool;
    private final int start;
    private final long[] upper;
    private final Range[] counts;
    private long refine;

    private V3ResidualPeriod(V3ResidualProof proof, long[] upper, int start) {
        this.proof = proof;
        this.pool = proof.items[proof.inputs[start][0].id()];
        this.upper = upper;
        this.start = start;
        counts = new Range[upper.length];
    }

    static boolean prove(V3ResidualProof proof, long[] upper, int width) {
        // Try shared inputs first: one material bound may eliminate many
        // competing withdrawals without branching on their individual counts.
        int selected = -1;
        int most = 0;
        for (int j = 0; j < upper.length; j++) {
            if (upper[j] <= 0 || proof.inputs[j].length != 1) continue;
            int draws = proof.items[proof.inputs[j][0].id()].consumed.size();
            if (draws > most || draws == most && upper[j] > upper[selected]) {
                selected = j;
                most = draws;
            }
        }
        if (selected < 0) return false;
        var none = upper.clone();
        none[selected] = 0;
        if (!proof.exclude(none, width)) return false;
        try {
            return new V3ResidualPeriod(proof, upper, selected).cover();
        } catch (ArithmeticException overflow) {
            return false;
        }
    }

    private boolean cover() {
        long period = 1;
        while (true) {
            long classes = Math.min(period, upper[start]);
            if (classes > proof.budget.remaining() / proof.passWork) return false;
            long base = 1;
            while (base <= classes && exclude(base, period)) base++;
            if (base > classes) return true;
            if (refine == Long.MAX_VALUE || proof.budget.refused || period >= upper[start]) return false;
            period = Math.multiplyExact(period, refine);
        }
    }

    // A line is represented by its two endpoint values for integer q in [0, steps].
    // Interpolation is mathematical only. All calculations on the endpoints are exact.
    private record Line(long first, long last) {
        private static final Line ZERO = new Line(0, 0);

        Line add(Line other, long units) {
            return new Line(Math.addExact(first, Math.multiplyExact(units, other.first)),
                    Math.addExact(last, Math.multiplyExact(units, other.last)));
        }

        Line upper(Line b) {
            return new Line(Math.max(first, b.first), Math.max(last, b.last));
        }

        // The chord of a maximum is an upper bound. A lower bound must instead
        // pick one entire line, never the pointwise maximum of its endpoints.
        Line lower(Line b) {
            return first <= b.first && last <= b.last ? b : this;
        }

        Line divide(long units, long steps, boolean high) {
            if (units == 1) return this;
            long delta = Math.subtractExact(last, first);
            if (steps == 0 || delta % steps == 0 && delta / steps % units == 0)
                return new Line(Java17Compat.ceilDiv(first, units), Java17Compat.ceilDiv(last, units));
            // The true numerator is an integer. Its ceiling after division is at
            // most (numerator + units - 1) / units, and at least numerator / units.
            if (!high) return new Line(Math.floorDiv(first, units), Math.floorDiv(last, units));
            return new Line(Java17Compat.ceilDiv(Math.addExact(first, units - 1), units),
                    Java17Compat.ceilDiv(Math.addExact(last, units - 1), units));
        }
    }

    private record Range(Line low, Line high) {}

    private boolean exclude(long base, long period) {
        refine = Long.MAX_VALUE;
        long steps = (upper[start] - base) / period;
        Arrays.fill(counts, null);
        var inlet = new Line(base, base + period * steps);
        counts[start] = new Range(inlet, inlet);
        for (var t : pool.consumed) {
            if (t.id() == start) continue;
            counts[t.id()] = new Range(Line.ZERO, new Line(upper[t.id()], upper[t.id()]));
        }
        // After cutting the competing draws, only the acyclic part is propagated.
        // A dependency that cannot be bounded leaves the order unresolved.
        for (int pass = 0; pass < counts.length; pass++) {
            PlanningCancellation.check();
            if (!proof.budget.spend(2 * proof.passWork)) return false;
            boolean changed = false;
            for (int j = 0; j < counts.length; j++) {
                if (counts[j] != null) continue;
                counts[j] = bounds(j, steps);
                changed |= counts[j] != null;
            }
            if (!changed) break;
        }
        var supply = pending(pool);
        if (supply == null || !supply.low.equals(supply.high)) return false;
        long delta = Math.subtractExact(supply.low.last, supply.low.first);
        if (steps > 0 && delta % steps != 0) return false;
        // Current stock = draws - (pending production - final stock).
        // An outstanding input of a units must see stock in [0,a). Prove that
        // this interval contains no attainable residue, even allowing all draws.
        long units = proof.inputs[start][0].amount();
        long origin = Math.subtractExact(Math.multiplyExact(base, units), supply.low.first);
        long stride = steps == 0 ? 0 : Math.subtractExact(Math.multiplyExact(period, units), delta / steps);
        if (stride == Long.MIN_VALUE) return false;
        long divisor = Math.abs(stride);
        if (divisor == 0) {
            if (origin >= units) return true;
            for (var t : pool.consumed) if (t.id() != start && upper[t.id()] > 0)
                divisor = V3BatchPresolve.gcd(divisor, t.amount());
        }
        while (divisor > units) {
            if (!proof.budget.spend(1 + pool.consumed.size() / 8)) return false;
            long residue = Math.floorMod(origin, divisor);
            if (residue < units) return false;
            long available = divisor - 1 - residue;
            long next = divisor;
            for (var t : pool.consumed) {
                if (t.id() == start || upper[t.id()] == 0) continue;
                long extra = Math.multiplyExact(upper[t.id()], t.amount() % divisor);
                if (extra > available) {
                    // This draw can wrap the interval. Coarsen the modulus
                    // until the draw is invisible, then check all draws again.
                    next = V3BatchPresolve.gcd(divisor, t.amount());
                    break;
                }
                available -= extra;
            }
            if (next == divisor) return true;
            divisor = next;
        }
        return false;
    }

    private Line divide(Line line, long units, long steps, boolean high) {
        if (steps > 0 && units > 1) {
            long delta = Math.subtractExact(line.last, line.first);
            if (delta % steps == 0) {
                long slope = Math.floorMod(delta / steps, units);
                if (slope != 0) refine = Math.min(refine, units / V3BatchPresolve.gcd(slope, units));
            }
        }
        return line.divide(units, steps, high);
    }

    private Range bounds(int j, long steps) {
        var low = Line.ZERO;
        var high = Line.ZERO;
        for (var slot : proof.inputs[j]) {
            var item = proof.items[slot.id()];
            var rest = pending(item);
            if (rest == null) return null;
            high = high.upper(divide(rest.high, slot.amount(), steps, true));
            // Nonnegative current stock gives the opposite inequality only
            // when there are no other consumers to share the pending supply.
            if (item.consumed.size() == 1)
                low = low.lower(divide(rest.low, slot.amount(), steps, false));
        }
        return new Range(low, high);
    }

    private Range pending(Row item) {
        var low = new Line(-item.end, -item.end);
        var high = low;
        for (var t : item.produced) {
            var r = counts[t.id()];
            if (r == null) return null;
            low = low.add(r.low, t.amount());
            high = high.add(r.high, t.amount());
        }
        return new Range(low, high);
    }
}
