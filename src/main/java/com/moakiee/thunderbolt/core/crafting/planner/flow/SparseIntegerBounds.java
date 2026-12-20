package com.moakiee.thunderbolt.core.crafting.planner.flow;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Exact integer-domain presolve. Only nonzero incidences take part in propagation. */
final class SparseIntegerBounds {
    enum Status { REDUCED, INFEASIBLE, BUDGET_EXHAUSTED }

    record Row(int[] variables, BigInteger[] coefficients, BigInteger minimum) { }
    record Result(Status status, List<Row> rows, long[] lower, long[] upper, long work) { }
    private record Incidence(int row, BigInteger coefficient) { }

    private SparseIntegerBounds() { }

    static Result reduce(int variables, List<BoundedIntegerLinearSolver.Constraint> constraints,
            long maximum, BoundedIntegerLinearSolver.WorkBudget budget) {
        long[] lower = new long[variables];
        long[] upper = new long[variables];
        Arrays.fill(upper, maximum);
        var rows = new ArrayList<Row>(constraints.size());
        var incident = new ArrayList<List<Incidence>>(variables);
        for (int variable = 0; variable < variables; variable++) incident.add(new ArrayList<>());
        long nonzeros = 0;
        for (var constraint : constraints) {
            // Keep the same logical presolve charge for either row representation.
            if (!budget.tryConsume(constraint.variableCount()))
                return new Result(Status.BUDGET_EXHAUSTED, rows, lower, upper, 0);
            int count = 0;
            BigInteger gcd = BigInteger.ZERO;
            for (int term = 0; term < constraint.termCount(); term++) {
                long coefficient = constraint.value(term);
                if (coefficient != 0) {
                    count++;
                    if (!BigInteger.ONE.equals(gcd))
                        gcd = gcd.signum() == 0 ? BigInteger.valueOf(coefficient).abs()
                                : gcd.gcd(BigInteger.valueOf(coefficient));
                }
            }
            if (count == 0) {
                if (constraint.minimum() > 0)
                    return new Result(Status.INFEASIBLE, rows, lower, upper, 0);
                continue;
            }
            int[] indices = new int[count];
            BigInteger[] values = new BigInteger[count];
            int next = 0;
            for (int term = 0; term < constraint.termCount(); term++) {
                long coefficient = constraint.value(term);
                if (coefficient == 0) continue;
                int variable = constraint.column(term);
                indices[next] = variable;
                BigInteger value = BigInteger.valueOf(coefficient);
                values[next] = BigInteger.ONE.equals(gcd) ? value : value.divide(gcd);
                incident.get(variable).add(new Incidence(rows.size(), values[next]));
                next++;
            }
            rows.add(new Row(indices, values, ceilDivide(BigInteger.valueOf(constraint.minimum()), gcd)));
            nonzeros += count;
        }

        BigInteger ceiling = BigInteger.valueOf(maximum);
        var slack = new Slacks(rows.size());
        var pending = new ArrayDeque<Integer>();
        boolean[] queued = new boolean[rows.size()];
        for (int index = 0; index < rows.size(); index++) {
            Row row = rows.get(index);
            if (!budget.tryConsume(row.variables.length))
                return new Result(Status.BUDGET_EXHAUSTED, rows, lower, upper, 0);
            BigInteger value = BigInteger.ZERO;
            for (int term = 0; term < row.variables.length; term++) {
                if (row.coefficients[term].signum() > 0)
                    value = value.add(scale(ceiling, row.coefficients[term]));
            }
            slack.set(index, value.subtract(row.minimum));
            pending.addLast(index);
            queued[index] = true;
        }

        // Bounds in a cycle can improve one unit at a time. A structural work cap prevents that
        // optional presolve from becoming pseudo-polynomial; partial reductions are still valid.
        long limit = Math.max(256L, Math.min(65_536L, 16L * nonzeros));
        long work = 0;
        propagation:
        while (!pending.isEmpty()) {
            int index = pending.removeFirst();
            queued[index] = false;
            Row row = rows.get(index);
            if (!budget.tryConsume(row.variables.length))
                return new Result(Status.BUDGET_EXHAUSTED, rows, lower, upper, work);
            if ((work += row.variables.length) > limit) break;
            if (slack.negative(index))
                return new Result(Status.INFEASIBLE, rows, lower, upper, work);
            for (int term = 0; term < row.variables.length; term++) {
                int variable = row.variables[term];
                BigInteger coefficient = row.coefficients[term];
                long width = upper[variable] - lower[variable];
                if (width == 0) continue;
                long distance = slack.tightening(index, coefficient, width);
                if (distance == 0) continue;
                List<Incidence> affected = incident.get(variable);
                if (work + affected.size() > limit) break propagation;
                if (!budget.tryConsume(affected.size()))
                    return new Result(Status.BUDGET_EXHAUSTED, rows, lower, upper, work);
                work += affected.size();
                boolean raiseLower = coefficient.signum() > 0;
                if (raiseLower) lower[variable] += distance;
                else upper[variable] -= distance;
                for (Incidence arc : affected) {
                    // Raising a lower bound changes a row's maximum only for a negative term;
                    // lowering an upper bound changes it only for a positive term.
                    if ((arc.coefficient.signum() < 0) != raiseLower) continue;
                    slack.decrease(arc.row, distance, arc.coefficient);
                    if (!queued[arc.row]) {
                        pending.addLast(arc.row);
                        queued[arc.row] = true;
                    }
                }
            }
        }
        return new Result(Status.REDUCED, List.copyOf(rows), lower, upper, work);
    }

    private static BigInteger scale(BigInteger value, BigInteger magnitude) {
        return BigInteger.ONE.equals(magnitude) ? value : value.multiply(magnitude);
    }

    /**
     * Maximum row activity minus the mandatory minimum only decreases. Keep
     * nonnegative values in a long once they fit. A negative row stays infeasible,
     * but report it in the original queue order to preserve the work budget.
     */
    private static final class Slacks {
        private final long[] small;
        private BigInteger[] large;

        Slacks(int rows) {
            small = new long[rows];
        }

        void set(int row, BigInteger value) {
            if (value.bitLength() <= 63 || value.signum() < 0) {
                small[row] = value.signum() < 0 ? -1 : value.longValue();
                if (large != null) large[row] = null;
            } else {
                if (large == null) large = new BigInteger[small.length];
                large[row] = value;
            }
        }

        boolean negative(int row) {
            return small[row] < 0;
        }

        void decrease(int row, long distance, BigInteger coefficient) {
            if (large != null && large[row] != null) {
                set(row, large[row].subtract(scale(BigInteger.valueOf(distance), coefficient.abs())));
                return;
            }
            if (small[row] < 0) return;
            // Every normalized coefficient is a signed long. For MIN_VALUE
            // even a unit step exceeds every nonnegative signed-long slack.
            long magnitude = Math.abs(coefficient.longValue());
            long delta = distance * magnitude;
            small[row] = magnitude < 0 || delta < 0 || Math.multiplyHigh(distance, magnitude) != 0
                    ? -1 : small[row] - delta;
        }

        long tightening(int row, BigInteger coefficient, long width) {
            if (large == null || large[row] == null) {
                long magnitude = Math.abs(coefficient.longValue());
                return magnitude < 0 ? width : Math.max(0L, width - small[row] / magnitude);
            }
            var slack = large[row];
            var magnitude = coefficient.abs();
            if (slack.bitLength() > Long.SIZE - Long.numberOfLeadingZeros(width) + magnitude.bitLength()) return 0;
            BigInteger movement = slack.divide(magnitude);
            return movement.bitLength() > 63 ? 0 : Math.max(0L, width - movement.longValue());
        }
    }

    private static BigInteger ceilDivide(BigInteger value, BigInteger positive) {
        if (BigInteger.ONE.equals(positive)) return value;
        BigInteger[] division = value.divideAndRemainder(positive);
        return division[1].signum() > 0 ? division[0].add(BigInteger.ONE) : division[0];
    }
}
