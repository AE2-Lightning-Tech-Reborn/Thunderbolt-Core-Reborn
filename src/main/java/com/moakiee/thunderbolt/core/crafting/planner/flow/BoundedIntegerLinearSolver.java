package com.moakiee.thunderbolt.core.crafting.planner.flow;

import com.moakiee.thunderbolt.core.crafting.planner.PlanningCancellation;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;

/**
 * Exact, node- and pivot-budgeted feasibility for
 * {@code A*x >= b, 0 <= x <= maxValue, x integral}.
 *
 * <p>The LP relaxation uses the same arbitrary-precision rational Phase-I simplex machinery as the
 * public positive-integer helper, but does not scale fractional coordinates: scaling would change a
 * fixed crafting request. Fractional coordinates are resolved with ordinary branch-and-bound. The
 * node and simplex-pivot budgets are independent of coefficient magnitude, so a {@code long}
 * request never becomes a loop over individual crafts. Production callers additionally supply a
 * tableau-shape, rational-cell-work, and elapsed-time budget because one BigInteger pivot can hide
 * far more work than one graph visit. Exhausting any budget returns a cutoff; it is never reported
 * as an infeasibility proof.
 */
public final class BoundedIntegerLinearSolver {

    private static final int MIN_SIMPLEX_PIVOT_BUDGET = 64;
    private static final int SMALL_TABLEAU_PIVOT_BUDGET = 128;
    private static final int MAX_SIMPLEX_PIVOT_BUDGET = 1_024;

    public enum Status {
        SOLVED,
        INFEASIBLE,
        BUDGET_EXHAUSTED,
        COEFFICIENT_OVERFLOW,
        INVALID_INPUT,
        INTERNAL_ERROR
    }

    public static final class Constraint {
        private final int variableCount;
        private final int[] columns;
        private final long[] values;
        private final long minimum;

        public Constraint(long[] coefficients, long minimum) {
            this(Objects.requireNonNull(coefficients, "coefficients").length, null, coefficients, minimum);
        }

        private Constraint(int variableCount, int[] columns, long[] values, long minimum) {
            this.variableCount = variableCount;
            this.columns = columns == null ? null : columns.clone();
            this.values = values.clone();
            this.minimum = minimum;
        }

        public static Constraint sparse(int variableCount, int[] columns, long[] values, long minimum) {
            if (columns.length != values.length) throw new IllegalArgumentException("mismatched terms");
            int previous = -1;
            for (int term = 0; term < columns.length; term++) {
                int column = columns[term];
                if (column <= previous || column >= variableCount || values[term] == 0)
                    throw new IllegalArgumentException("sparse columns must be ordered and nonzero");
                previous = column;
            }
            return new Constraint(variableCount, columns, values, minimum);
        }

        int variableCount() { return variableCount; }
        int termCount() { return values.length; }
        int column(int term) { return columns == null ? term : columns[term]; }
        long value(int term) { return values[term]; }
        public long minimum() { return minimum; }

        public long[] coefficients() {
            if (columns == null) return values.clone();
            long[] dense = new long[variableCount];
            for (int term = 0; term < columns.length; term++) dense[columns[term]] = values[term];
            return dense;
        }
    }

    public record Result(Status status, long[] values, int visitedNodes) {
        public Result {
            Objects.requireNonNull(status, "status");
            values = values == null ? new long[0] : values.clone();
            if (status == Status.SOLVED && values.length == 0) {
                throw new IllegalArgumentException("a solved result requires values");
            }
        }

        @Override
        public long[] values() {
            return values.clone();
        }

        public boolean solved() {
            return status == Status.SOLVED;
        }
    }

    private BoundedIntegerLinearSolver() {
    }

    public static Result solve(
            int variableCount,
            List<Constraint> constraints,
            long maxValue,
            int nodeBudget) {
        return solve(
                variableCount,
                constraints,
                maxValue,
                nodeBudget,
                WorkBudget.unlimited());
    }

    public static Result solve(
            int variableCount,
            List<Constraint> constraints,
            long maxValue,
            int nodeBudget,
            WorkBudget workBudget) {
        return solve(variableCount, constraints, maxValue, nodeBudget, workBudget, false);
    }

    /** Exact domain propagation only; null means a search is still needed, never infeasibility. */
    public static Result tryPropagate(int variableCount, List<Constraint> constraints, long maxValue,
            int nodeBudget, WorkBudget workBudget) {
        return solve(variableCount, constraints, maxValue, nodeBudget, workBudget, true);
    }

    private static Result solve(int variableCount, List<Constraint> constraints, long maxValue,
            int nodeBudget, WorkBudget workBudget, boolean propagationOnly) {
        if (variableCount <= 0 || constraints == null || maxValue < 0 || nodeBudget <= 0) {
            return result(Status.INVALID_INPUT, 0);
        }
        if (workBudget == null) {
            return result(Status.INVALID_INPUT, 0);
        }

        for (Constraint constraint : constraints) {
            PlanningCancellation.check();
            if (constraint == null || constraint.variableCount() != variableCount) {
                return result(Status.INVALID_INPUT, 0);
            }
        }
        SparseIntegerBounds.Result reduced = SparseIntegerBounds.reduce(
                variableCount, constraints, maxValue, workBudget);
        if (reduced.status() == SparseIntegerBounds.Status.INFEASIBLE) {
            return result(Status.INFEASIBLE, 1);
        }
        if (reduced.status() == SparseIntegerBounds.Status.BUDGET_EXHAUSTED) {
            return result(Status.BUDGET_EXHAUSTED, 0);
        }
        int originalVariableCount = variableCount;
        int[] reducedIndex = new int[variableCount];
        Arrays.fill(reducedIndex, -1);
        int activeCount = 0;
        for (int variable = 0; variable < variableCount; variable++) {
            if (reduced.lower()[variable] != reduced.upper()[variable]) {
                reducedIndex[variable] = activeCount++;
            }
        }
        List<ExactConstraint> base = new ArrayList<>(constraints.size() + activeCount);
        List<ExactConstraint> compactBase = new ArrayList<>(constraints.size() + activeCount);
        long[] upperWidths = new long[activeCount];
        boolean[] impliedUpper = new boolean[activeCount];
        for (int original = 0; original < originalVariableCount; original++) {
            int variable = reducedIndex[original];
            if (variable >= 0) upperWidths[variable] = reduced.upper()[original] - reduced.lower()[original];
        }
        boolean lowerFeasible = true;
        for (SparseIntegerBounds.Row row : reduced.rows()) {
            if (!workBudget.tryConsume(row.variables().length)) {
                return result(Status.BUDGET_EXHAUSTED, 0);
            }
            BigInteger offset = BigInteger.ZERO;
            BigInteger minimumActivity = BigInteger.ZERO;
            boolean nonpositive = true, hasActiveNegative = false;
            for (int term = 0; term < row.variables().length; term++) {
                int variable = row.variables()[term];
                BigInteger coefficient = row.coefficients()[term];
                if (reducedIndex[variable] >= 0) {
                    nonpositive &= coefficient.signum() <= 0;
                    hasActiveNegative |= coefficient.signum() < 0;
                }
                offset = offset.add(coefficient.multiply(BigInteger.valueOf(reduced.lower()[variable])));
                minimumActivity = minimumActivity.add(coefficient.multiply(BigInteger.valueOf(
                        coefficient.signum() > 0 ? reduced.lower()[variable] : reduced.upper()[variable])));
            }
            lowerFeasible &= offset.compareTo(row.minimum()) >= 0;
            BigInteger right = row.minimum().subtract(offset);
            boolean resourceBound = nonpositive && hasActiveNegative && right.signum() <= 0;
            // Retain a physical consumption row even if the propagated box made it redundant.
            // It may replace many individual upper-bound rows; dropping both would be unsound.
            if (minimumActivity.compareTo(row.minimum()) >= 0 && !resourceBound) continue;
            BigInteger[] exact = zeros(activeCount);
            for (int term = 0; term < row.variables().length; term++) {
                int variable = reducedIndex[row.variables()[term]];
                if (variable >= 0) {
                    exact[variable] = row.coefficients()[term];
                    // Every remaining variable is nonnegative. In an all-nonpositive row,
                    // -a*x - ... >= -b implies x <= floor(b/a) by itself. Remove only a
                    // bound no stronger than that retained row, including the original domain.
                    if (resourceBound && exact[variable].signum() < 0
                            && right.divide(exact[variable]).compareTo(BigInteger.valueOf(upperWidths[variable])) <= 0)
                        impliedUpper[variable] = true;
                }
            }
            var retained = new ExactConstraint(exact, right);
            compactBase.add(retained);
            if (minimumActivity.compareTo(row.minimum()) < 0) base.add(retained);
        }
        if (lowerFeasible) {
            return new Result(Status.SOLVED, reduced.lower(), 1);
        }
        if (activeCount == 0) return result(Status.INFEASIBLE, 1);
        if (propagationOnly) return null;
        variableCount = activeCount;
        int positiveMinimums = 0;
        for (ExactConstraint row : base) if (row.minimum.signum() > 0) positiveMinimums++;
        long originalRows = base.size() + (long) variableCount;
        long originalColumns = variableCount + originalRows + positiveMinimums + 1L;
        if (workBudget.admitsTableau(originalRows, originalColumns)) {
            // Preserve the established pivot path for models already within the allocation cap.
            // Compact only a model that would otherwise be rejected before its first LP node.
            Arrays.fill(impliedUpper, false);
        } else {
            base = compactBase;
            positiveMinimums = 0;
            for (ExactConstraint row : base) if (row.minimum.signum() > 0) positiveMinimums++;
        }
        int explicitBounds = 0;
        for (boolean implied : impliedUpper) if (!implied) explicitBounds++;
        long rootRows = base.size() + (long) explicitBounds;
        long rootColumns = variableCount + rootRows + positiveMinimums + 1L;
        if (!workBudget.admitsTableau(rootRows, rootColumns)) {
            return result(Status.BUDGET_EXHAUSTED, 0);
        }
        // The reduced coordinates are x - provenLower. Give the relaxation their proven individual
        // upper bounds instead of a single huge domain for every recipe and activation variable.
        for (int original = 0; original < originalVariableCount; original++) {
            int variable = reducedIndex[original];
            if (variable < 0 || impliedUpper[variable]) continue;
            BigInteger[] upper = zeros(variableCount);
            upper[variable] = BigInteger.ONE.negate();
            base.add(new ExactConstraint(upper, BigInteger.valueOf(
                    reduced.upper()[original] - reduced.lower()[original]).negate()));
        }

        Deque<List<ExactConstraint>> frontier = new ArrayDeque<>();
        frontier.push(List.of());
        int visited = 0;
        long proposedPivotLimit = 4L * (variableCount + (long) base.size());
        // The branch nodes share this allowance. Very small shared-input models can need
        // several cheap relaxations. All tableau, cell-work, node and time bounds still apply.
        boolean small = variableCount <= 4 && rootRows <= 1_024L / rootColumns;
        int pivotLimit = (int) Math.max(
                small ? SMALL_TABLEAU_PIVOT_BUDGET : MIN_SIMPLEX_PIVOT_BUDGET,
                Math.min(MAX_SIMPLEX_PIVOT_BUDGET, proposedPivotLimit));
        PivotBudget pivotBudget = new PivotBudget(pivotLimit);
        try {
            while (!frontier.isEmpty() && visited < nodeBudget) {
                List<ExactConstraint> branches = frontier.pop();
                visited++;
                List<ExactConstraint> rows = new ArrayList<>(base.size() + branches.size());
                rows.addAll(base);
                rows.addAll(branches);
                Relaxation relaxation = relax(
                        variableCount, rows, pivotBudget, workBudget);
                if (relaxation.status == RelaxationStatus.INFEASIBLE) {
                    continue;
                }
                if (relaxation.status == RelaxationStatus.BUDGET_EXHAUSTED) {
                    return result(Status.BUDGET_EXHAUSTED, visited);
                }
                if (relaxation.status != RelaxationStatus.FEASIBLE) {
                    return result(Status.INTERNAL_ERROR, visited);
                }

                int fractional = firstFractional(relaxation.values);
                if (fractional < 0) {
                    BigInteger[] integer = new BigInteger[variableCount];
                    for (int i = 0; i < variableCount; i++) {
                        integer[i] = relaxation.values[i].toBigIntegerExact();
                    }
                    if (!minimizeCoordinates(integer, rows, workBudget)) {
                        return result(Status.BUDGET_EXHAUSTED, visited);
                    }
                    if (!isFeasible(integer, rows)) {
                        return result(Status.INTERNAL_ERROR, visited);
                    }
                    long[] values = new long[variableCount];
                    BigInteger max = BigInteger.valueOf(maxValue);
                    for (int i = 0; i < variableCount; i++) {
                        if (integer[i].signum() < 0 || integer[i].compareTo(max) > 0) {
                            return result(Status.COEFFICIENT_OVERFLOW, visited);
                        }
                        values[i] = integer[i].longValueExact();
                    }
                    long[] expanded = reduced.lower().clone();
                    for (int original = 0; original < originalVariableCount; original++) {
                        int variable = reducedIndex[original];
                        if (variable >= 0) expanded[original] = Math.addExact(expanded[original], values[variable]);
                    }
                    return new Result(Status.SOLVED, expanded, visited);
                }

                Rational value = relaxation.values[fractional];
                BigInteger floor = value.floor();
                BigInteger ceil = floor.add(BigInteger.ONE);
                BigInteger max = BigInteger.valueOf(maxValue);

                // Stack is LIFO: push the upper half first so the lower-firing half is tried first.
                if (ceil.compareTo(max) <= 0) {
                    frontier.push(withBranch(
                            branches,
                            bound(variableCount, fractional, BigInteger.ONE, ceil)));
                }
                if (floor.signum() >= 0) {
                    frontier.push(withBranch(
                            branches,
                            bound(variableCount, fractional, BigInteger.ONE.negate(), floor.negate())));
                }
            }
            return frontier.isEmpty()
                    ? result(Status.INFEASIBLE, visited)
                    : result(Status.BUDGET_EXHAUSTED, visited);
        } catch (ArithmeticException ignored) {
            return result(Status.COEFFICIENT_OVERFLOW, visited);
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException ignored) {
            // Planner helpers fail closed: unsupported arithmetic must not take down the server.
            return result(Status.INTERNAL_ERROR, visited);
        }
    }

    private static List<ExactConstraint> withBranch(
            List<ExactConstraint> branches, ExactConstraint branch) {
        List<ExactConstraint> result = new ArrayList<>(branches.size() + 1);
        result.addAll(branches);
        result.add(branch);
        return List.copyOf(result);
    }

    private static ExactConstraint bound(
            int variables, int variable, BigInteger coefficient, BigInteger minimum) {
        BigInteger[] row = zeros(variables);
        row[variable] = coefficient;
        return new ExactConstraint(row, minimum);
    }

    private static BigInteger[] zeros(int size) {
        BigInteger[] values = new BigInteger[size];
        Arrays.fill(values, BigInteger.ZERO);
        return values;
    }

    private static int firstFractional(Rational[] values) {
        for (int i = 0; i < values.length; i++) {
            if (!values[i].isInteger()) {
                return i;
            }
        }
        return -1;
    }

    private static Relaxation relax(
            int variableCount,
            List<ExactConstraint> constraints,
            PivotBudget pivotBudget,
            WorkBudget workBudget) {
        int rowCount = constraints.size();
        int artificialCount = 0;
        for (ExactConstraint constraint : constraints) {
            if (constraint.minimum.signum() > 0) {
                artificialCount++;
            }
        }

        int auxiliaryOffset = variableCount;
        int artificialOffset = variableCount + rowCount;
        int totalVariables = artificialOffset + artificialCount;
        if (!workBudget.tryStartTableau(rowCount, (long) totalVariables + 1L)) {
            return new Relaxation(RelaxationStatus.BUDGET_EXHAUSTED, new Rational[0]);
        }
        Rational[][] tableau = new Rational[rowCount][totalVariables + 1];
        for (Rational[] row : tableau) {
            Arrays.fill(row, Rational.ZERO);
        }
        int[] basis = new int[rowCount];
        Rational[] costs = new Rational[totalVariables];
        Arrays.fill(costs, Rational.ZERO);

        int nextArtificial = artificialOffset;
        for (int row = 0; row < rowCount; row++) {
            ExactConstraint constraint = constraints.get(row);
            boolean needsArtificial = constraint.minimum.signum() > 0;
            for (int column = 0; column < variableCount; column++) {
                BigInteger value = constraint.coefficients[column];
                if (value.signum() != 0)
                    tableau[row][column] = Rational.of(needsArtificial ? value : value.negate());
            }
            tableau[row][auxiliaryOffset + row] = needsArtificial
                    ? Rational.NEGATIVE_ONE : Rational.ONE;
            tableau[row][totalVariables] = Rational.of(constraint.minimum.abs());
            if (needsArtificial) {
                tableau[row][nextArtificial] = Rational.ONE;
                basis[row] = nextArtificial;
                costs[nextArtificial] = Rational.NEGATIVE_ONE;
                nextArtificial++;
            } else {
                basis[row] = auxiliaryOffset + row;
            }
        }

        SimplexStatus simplex = maximize(
                tableau, basis, costs, totalVariables, pivotBudget, workBudget);
        if (simplex == SimplexStatus.BUDGET_EXHAUSTED) {
            return new Relaxation(RelaxationStatus.BUDGET_EXHAUSTED, new Rational[0]);
        }
        if (simplex != SimplexStatus.OPTIMAL) {
            return new Relaxation(RelaxationStatus.ERROR, new Rational[0]);
        }
        Rational objective = Rational.ZERO;
        for (int row = 0; row < rowCount; row++) {
            objective = objective.add(costs[basis[row]].multiply(tableau[row][totalVariables]));
        }
        if (objective.signum() < 0) {
            return new Relaxation(RelaxationStatus.INFEASIBLE, new Rational[0]);
        }
        if (objective.signum() > 0) {
            return new Relaxation(RelaxationStatus.ERROR, new Rational[0]);
        }

        Rational[] values = new Rational[variableCount];
        Arrays.fill(values, Rational.ZERO);
        for (int row = 0; row < rowCount; row++) {
            int basic = basis[row];
            if (basic < variableCount) {
                values[basic] = tableau[row][totalVariables];
            }
        }
        return new Relaxation(RelaxationStatus.FEASIBLE, values);
    }

    private static SimplexStatus maximize(
            Rational[][] tableau,
            int[] basis,
            Rational[] costs,
            int variableCount,
            PivotBudget pivotBudget,
            WorkBudget workBudget) {
        int rowCount = tableau.length;
        int[] activeCostRows = new int[rowCount];
        int[] nonZeroCols = new int[variableCount + 1];
        while (true) {
            int activeCount = 0;
            for (int row = 0; row < rowCount; row++) {
                if (costs[basis[row]].signum() != 0) {
                    activeCostRows[activeCount++] = row;
                }
            }
            int entering = -1;
            for (int column = 0; column < variableCount; column++) {
                if (!workBudget.tryConsume(rowCount)) {
                    return SimplexStatus.BUDGET_EXHAUSTED;
                }
                Rational reduced = costs[column];
                for (int i = 0; i < activeCount; i++) {
                    int row = activeCostRows[i];
                    Rational cell = tableau[row][column];
                    if (cell.signum() == 0) continue;
                    Rational basisCost = costs[basis[row]];
                    if (basisCost == Rational.NEGATIVE_ONE) {
                        reduced = reduced.add(cell);
                    } else {
                        reduced = reduced.subtract(basisCost.multiply(cell));
                    }
                }
                if (reduced.signum() > 0) {
                    entering = column; // Bland's rule.
                    break;
                }
            }
            if (entering < 0) {
                return SimplexStatus.OPTIMAL;
            }

            int leaving = -1;
            Rational bestRatio = null;
            if (!workBudget.tryConsume(rowCount)) {
                return SimplexStatus.BUDGET_EXHAUSTED;
            }
            for (int row = 0; row < rowCount; row++) {
                Rational direction = tableau[row][entering];
                if (direction.signum() <= 0) {
                    continue;
                }
                Rational ratio = tableau[row][variableCount].divide(direction);
                if (leaving < 0 || ratio.compareTo(bestRatio) < 0
                        || (ratio.equals(bestRatio) && basis[row] < basis[leaving])) {
                    leaving = row;
                    bestRatio = ratio;
                }
            }
            if (leaving < 0) {
                return SimplexStatus.UNBOUNDED;
            }
            if (!pivotBudget.tryConsume()) {
                return SimplexStatus.BUDGET_EXHAUSTED;
            }
            if (!pivot(tableau, basis, leaving, entering, variableCount, nonZeroCols, workBudget)) {
                return SimplexStatus.BUDGET_EXHAUSTED;
            }
        }
    }

    private static boolean pivot(
            Rational[][] tableau,
            int[] basis,
            int pivotRow,
            int pivotColumn,
            int variableCount,
            int[] nonZeroCols,
            WorkBudget workBudget) {
        int colCount = variableCount + 1;
        if (!workBudget.tryConsume(colCount)) {
            return false;
        }
        Rational[] pivotValues = tableau[pivotRow];
        Rational pivot = pivotValues[pivotColumn];
        boolean unitPivot = pivot.equals(Rational.ONE);
        int nzCount = 0;
        for (int column = 0; column < colCount; column++) {
            Rational val = pivotValues[column];
            if (val.signum() != 0) {
                if (!unitPivot) {
                    val = val.divide(pivot);
                    pivotValues[column] = val;
                }
                nonZeroCols[nzCount++] = column;
            }
        }
        for (int row = 0; row < tableau.length; row++) {
            if (row == pivotRow) {
                continue;
            }
            Rational[] rowValues = tableau[row];
            Rational factor = rowValues[pivotColumn];
            if (factor.signum() == 0) {
                continue;
            }
            if (!workBudget.tryConsume(colCount)) {
                return false;
            }
            boolean unitFactor = factor.equals(Rational.ONE);
            boolean negUnitFactor = factor.equals(Rational.NEGATIVE_ONE);
            for (int i = 0; i < nzCount; i++) {
                int column = nonZeroCols[i];
                Rational pv = pivotValues[column];
                if (unitFactor) {
                    rowValues[column] = rowValues[column].subtract(pv);
                } else if (negUnitFactor) {
                    rowValues[column] = rowValues[column].add(pv);
                } else {
                    rowValues[column] = rowValues[column].subtract(factor.multiply(pv));
                }
            }
        }
        basis[pivotRow] = pivotColumn;
        return true;
    }

    /** One deterministic reduction pass removes unnecessary firings without another search. */
    private static boolean minimizeCoordinates(
            BigInteger[] values,
            List<ExactConstraint> constraints,
            WorkBudget workBudget) {
        BigInteger[] activities = new BigInteger[constraints.size()];
        for (int row = 0; row < constraints.size(); row++) {
            if (!workBudget.tryConsume(values.length)) return false;
            activities[row] = dot(constraints.get(row).coefficients, values);
        }
        for (int variable = 0; variable < values.length; variable++) {
            BigInteger lower = BigInteger.ZERO;
            for (int row = 0; row < constraints.size(); row++) {
                if (!workBudget.tryConsume(1L)) {
                    return false;
                }
                ExactConstraint constraint = constraints.get(row);
                BigInteger coefficient = constraint.coefficients[variable];
                if (coefficient.signum() <= 0) {
                    continue;
                }
                BigInteger other = activities[row]
                        .subtract(coefficient.multiply(values[variable]));
                BigInteger needed = ceilDivide(
                        constraint.minimum.subtract(other), coefficient);
                if (needed.compareTo(lower) > 0) {
                    lower = needed;
                }
            }
            if (lower.compareTo(values[variable]) < 0) {
                BigInteger next = lower.max(BigInteger.ZERO);
                BigInteger delta = next.subtract(values[variable]);
                values[variable] = next;
                for (int row = 0; row < constraints.size(); row++) {
                    if (!workBudget.tryConsume(1L)) return false;
                    BigInteger coefficient = constraints.get(row).coefficients[variable];
                    if (coefficient.signum() != 0) {
                        activities[row] = activities[row].add(coefficient.multiply(delta));
                    }
                }
            }
        }
        return true;
    }

    private static boolean isFeasible(
            BigInteger[] values, List<ExactConstraint> constraints) {
        for (BigInteger value : values) {
            if (value.signum() < 0) {
                return false;
            }
        }
        for (ExactConstraint constraint : constraints) {
            if (dot(constraint.coefficients, values).compareTo(constraint.minimum) < 0) {
                return false;
            }
        }
        return true;
    }

    private static BigInteger dot(BigInteger[] coefficients, BigInteger[] values) {
        BigInteger result = BigInteger.ZERO;
        for (int i = 0; i < coefficients.length; i++) {
            if (coefficients[i].signum() != 0 && values[i].signum() != 0) {
                result = result.add(coefficients[i].multiply(values[i]));
            }
        }
        return result;
    }

    private static BigInteger ceilDivide(BigInteger numerator, BigInteger positiveDenominator) {
        BigInteger[] divided = numerator.divideAndRemainder(positiveDenominator);
        if (divided[1].signum() != 0 && numerator.signum() > 0) {
            return divided[0].add(BigInteger.ONE);
        }
        return divided[0];
    }

    private static Result result(Status status, int visitedNodes) {
        return new Result(status, new long[0], visitedNodes);
    }

    private record ExactConstraint(BigInteger[] coefficients, BigInteger minimum) {
    }

    private record Relaxation(RelaxationStatus status, Rational[] values) {
    }

    private enum RelaxationStatus {
        FEASIBLE,
        INFEASIBLE,
        BUDGET_EXHAUSTED,
        ERROR
    }

    private enum SimplexStatus {
        OPTIMAL,
        UNBOUNDED,
        BUDGET_EXHAUSTED
    }

    private static final class PivotBudget {
        private int remaining;

        private PivotBudget(int limit) {
            remaining = limit;
        }

        private boolean tryConsume() {
            if (remaining <= 0) {
                return false;
            }
            remaining--;
            return true;
        }
    }

    /**
     * Plan-shareable guard for the actual cost hidden behind a simplex-pivot count.
     *
     * <p>A pivot touches a rational tableau whose dimensions and BigInteger operands may be much
     * larger than the original conflict graph. The single-tableau cap rejects a locally dense
     * relaxation before allocation, the cell-work budget limits all admitted relaxations together,
     * and the monotonic deadline catches coefficient growth that a cell count cannot predict. A
     * rejected or exhausted solve is only a cutoff; the planner retains its ordinary fallback.
     */
    public static final class WorkBudget {
        private static final long TIME_CHECK_INTERVAL = 256L;
        private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();

        private final boolean unlimited;
        private final boolean wallClock;
        private final long maxTableauCells;
        private long remainingCellWork;
        private long startedNanos = Long.MIN_VALUE;
        private final long maxNanos;
        private long workUntilTimeCheck = TIME_CHECK_INTERVAL;
        private boolean exhausted;

        private WorkBudget(
                boolean unlimited,
                boolean wallClock,
                long maxTableauCells,
                long cellWork,
                long maxNanos) {
            this.unlimited = unlimited;
            this.wallClock = wallClock;
            this.maxTableauCells = maxTableauCells;
            this.remainingCellWork = cellWork;
            this.maxNanos = maxNanos;
        }

        public static WorkBudget unlimited() {
            return new WorkBudget(
                    true, false, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE);
        }

        public static WorkBudget bounded(
                long maxTableauCells,
                long cellWork,
                long maxNanos) {
            return new WorkBudget(
                    false,
                    false,
                    Math.max(1L, maxTableauCells),
                    Math.max(1L, cellWork),
                    Math.max(1L, maxNanos));
        }

        /** Wall-clock variant for a user-visible local latency envelope. */
        public static WorkBudget wallClockBounded(
                long maxTableauCells,
                long cellWork,
                long maxNanos) {
            return new WorkBudget(
                    false,
                    true,
                    Math.max(1L, maxTableauCells),
                    Math.max(1L, cellWork),
                    Math.max(1L, maxNanos));
        }

        private boolean admitsTableau(long rows, long columns) {
            if (!canContinue()) {
                return false;
            }
            return saturatedMultiply(rows, columns) <= maxTableauCells;
        }

        private boolean tryStartTableau(long rows, long columns) {
            long cells = saturatedMultiply(rows, columns);
            return cells <= maxTableauCells && tryConsume(cells);
        }

        public boolean tryConsume(long cellWork) {
            PlanningCancellation.check();
            if (unlimited) {
                return true;
            }
            if (exhausted) {
                return false;
            }
            long requested = Math.max(1L, cellWork);
            if (requested > remainingCellWork) {
                exhausted = true;
                return false;
            }
            remainingCellWork -= requested;
            workUntilTimeCheck -= Math.min(workUntilTimeCheck, requested);
            if (workUntilTimeCheck == 0L) {
                workUntilTimeCheck = TIME_CHECK_INTERVAL;
                if (deadlineReached()) {
                    exhausted = true;
                    return false;
                }
            }
            return true;
        }

        private boolean canContinue() {
            PlanningCancellation.check();
            if (unlimited) {
                return true;
            }
            if (exhausted || remainingCellWork <= 0L || deadlineReached()) {
                exhausted = true;
                return false;
            }
            return true;
        }

        private boolean deadlineReached() {
            long now = workClockNanos();
            if (startedNanos == Long.MIN_VALUE) {
                startedNanos = now;
                return false;
            }
            return now - startedNanos >= maxNanos;
        }

        /** CPU time is the default; latency-sensitive callers may explicitly select wall time. */
        private long workClockNanos() {
            if (!wallClock && THREADS.isCurrentThreadCpuTimeSupported()) {
                long cpu = THREADS.getCurrentThreadCpuTime();
                if (cpu >= 0L) {
                    return cpu;
                }
            }
            return System.nanoTime();
        }

        private static long saturatedMultiply(long left, long right) {
            if (left <= 0L || right <= 0L) {
                return 0L;
            }
            return left > Long.MAX_VALUE / right ? Long.MAX_VALUE : left * right;
        }
    }

    private static final class Rational implements Comparable<Rational> {
        private static final Rational ZERO = new Rational(0L, 1L);
        private static final Rational ONE = new Rational(1L, 1L);
        private static final Rational NEGATIVE_ONE = new Rational(-1L, 1L);

        private final long num;
        private final long den;
        private final BigInteger bigNum;
        private final BigInteger bigDen;

        private Rational(long num, long den) {
            this.num = num;
            this.den = den;
            this.bigNum = null;
            this.bigDen = null;
        }

        private Rational(BigInteger numerator, BigInteger denominator) {
            if (denominator.signum() == 0) {
                throw new ArithmeticException("zero denominator");
            }
            if (numerator.signum() == 0) {
                this.num = 0L;
                this.den = 1L;
                this.bigNum = null;
                this.bigDen = null;
                return;
            }
            if (denominator.signum() < 0) {
                numerator = numerator.negate();
                denominator = denominator.negate();
            }
            if (!denominator.equals(BigInteger.ONE)) {
                BigInteger g = numerator.gcd(denominator);
                if (!g.equals(BigInteger.ONE)) {
                    numerator = numerator.divide(g);
                    denominator = denominator.divide(g);
                }
            }
            if (numerator.bitLength() <= 63 && denominator.bitLength() <= 63) {
                this.num = numerator.longValue();
                this.den = denominator.longValue();
                this.bigNum = null;
                this.bigDen = null;
            } else {
                this.num = 0L;
                this.den = 0L;
                this.bigNum = numerator;
                this.bigDen = denominator;
            }
        }

        private static Rational fromLongs(long n, long d) {
            if (d == 0L) throw new ArithmeticException("zero denominator");
            if (n == 0L) return ZERO;
            if (d < 0L) {
                if (n == Long.MIN_VALUE || d == Long.MIN_VALUE) {
                    return new Rational(BigInteger.valueOf(n), BigInteger.valueOf(d));
                }
                n = -n;
                d = -d;
            }
            if (d == 1L) {
                if (n == 1L) return ONE;
                if (n == -1L) return NEGATIVE_ONE;
                return new Rational(n, 1L);
            }
            long g = gcdLong(n < 0L ? (n == Long.MIN_VALUE ? 0L : -n) : n, d);
            if (g == 0L) return new Rational(BigInteger.valueOf(n), BigInteger.valueOf(d));
            if (g > 1L) {
                n /= g;
                d /= g;
            }
            if (d == 1L) {
                if (n == 1L) return ONE;
                if (n == -1L) return NEGATIVE_ONE;
            }
            return new Rational(n, d);
        }

        private static long gcdLong(long a, long b) {
            if (a == 0L) return 0L;
            while (b != 0L) {
                long t = a % b;
                a = b;
                b = t;
            }
            return a;
        }

        /** The high half of a signed product must be the sign extension of the low half. */
        private static boolean productFits(long a, long b) {
            return Math.multiplyHigh(a, b) == ((a * b) >> 63);
        }

        private BigInteger numeratorBig() {
            return bigNum != null ? bigNum : BigInteger.valueOf(num);
        }

        private BigInteger denominatorBig() {
            return bigDen != null ? bigDen : BigInteger.valueOf(den);
        }

        static Rational of(BigInteger value) {
            int sig = value.signum();
            if (sig == 0) return ZERO;
            if (value.bitLength() <= 63) {
                long v = value.longValue();
                if (v == 1L) return ONE;
                if (v == -1L) return NEGATIVE_ONE;
                return new Rational(v, 1L);
            }
            return new Rational(value, BigInteger.ONE);
        }

        Rational add(Rational other) {
            if (other.signum() == 0) return this;
            if (signum() == 0) return other;
            if (bigNum == null && other.bigNum == null) {
                if (den == other.den) {
                    long sum = num + other.num;
                    if (((num ^ sum) & (other.num ^ sum)) >= 0L) {
                        return fromLongs(sum, den);
                    }
                } else if (productFits(num, other.den) && productFits(other.num, den) && productFits(den, other.den)) {
                    long left = num * other.den;
                    long right = other.num * den;
                    long result = left + right;
                    if (((left ^ result) & (right ^ result)) >= 0L) return fromLongs(result, den * other.den);
                }
            }
            BigInteger bd = denominatorBig(), od = other.denominatorBig();
            if (bd.equals(od)) {
                return new Rational(numeratorBig().add(other.numeratorBig()), bd);
            }
            return new Rational(
                    numeratorBig().multiply(od).add(other.numeratorBig().multiply(bd)),
                    bd.multiply(od));
        }

        Rational subtract(Rational other) {
            if (other.signum() == 0) return this;
            if (this == other) return ZERO;
            if (bigNum == null && other.bigNum == null) {
                if (den == other.den) {
                    if (num == other.num) return ZERO;
                    long diff = num - other.num;
                    if (((num ^ other.num) & (num ^ diff)) >= 0L) {
                        return fromLongs(diff, den);
                    }
                } else if (productFits(num, other.den) && productFits(other.num, den) && productFits(den, other.den)) {
                    long left = num * other.den;
                    long right = other.num * den;
                    long result = left - right;
                    if (((left ^ right) & (left ^ result)) >= 0L) return fromLongs(result, den * other.den);
                }
            }
            if (equals(other)) return ZERO;
            BigInteger bd = denominatorBig(), od = other.denominatorBig();
            if (bd.equals(od)) {
                return new Rational(numeratorBig().subtract(other.numeratorBig()), bd);
            }
            return new Rational(
                    numeratorBig().multiply(od).subtract(other.numeratorBig().multiply(bd)),
                    bd.multiply(od));
        }

        Rational multiply(Rational other) {
            if (signum() == 0 || other.signum() == 0) return ZERO;
            if (this == ONE) return other;
            if (other == ONE) return this;
            if (bigNum == null && other.bigNum == null) {
                if (other == NEGATIVE_ONE && num != Long.MIN_VALUE) return fromLongs(-num, den);
                if (this == NEGATIVE_ONE && other.num != Long.MIN_VALUE) return fromLongs(-other.num, other.den);
                if (productFits(num, other.num) && productFits(den, other.den)) {
                    return fromLongs(num * other.num, den * other.den);
                }
            }
            return new Rational(
                    numeratorBig().multiply(other.numeratorBig()),
                    denominatorBig().multiply(other.denominatorBig()));
        }

        Rational divide(Rational other) {
            if (other.signum() == 0) throw new ArithmeticException("zero denominator");
            if (signum() == 0) return ZERO;
            if (other == ONE) return this;
            if (this == other) return ONE;
            if (bigNum == null && other.bigNum == null) {
                if (num == other.num && den == other.den) return ONE;
                if (other == NEGATIVE_ONE && num != Long.MIN_VALUE) return fromLongs(-num, den);
                if (productFits(num, other.den) && productFits(den, other.num)) {
                    return fromLongs(num * other.den, den * other.num);
                }
            }
            if (equals(other)) return ONE;
            return new Rational(
                    numeratorBig().multiply(other.denominatorBig()),
                    denominatorBig().multiply(other.numeratorBig()));
        }

        int signum() {
            return bigNum != null ? bigNum.signum() : Long.signum(num);
        }

        boolean isInteger() {
            return bigNum != null ? bigDen.equals(BigInteger.ONE) : den == 1L;
        }

        BigInteger toBigIntegerExact() {
            if (!isInteger()) {
                throw new ArithmeticException("fractional value");
            }
            return numeratorBig();
        }

        BigInteger floor() {
            if (isInteger()) return numeratorBig();
            if (bigNum == null) {
                long q = num / den;
                if (num < 0L && (num % den) != 0L) q--;
                return BigInteger.valueOf(q);
            }
            BigInteger[] divided = bigNum.divideAndRemainder(bigDen);
            if (bigNum.signum() < 0 && divided[1].signum() != 0) {
                return divided[0].subtract(BigInteger.ONE);
            }
            return divided[0];
        }

        @Override
        public int compareTo(Rational other) {
            if (this == other) return 0;
            if (bigNum == null && other.bigNum == null) {
                if (den == other.den) return Long.compare(num, other.num);
                if (productFits(num, other.den) && productFits(den, other.num)) {
                    return Long.compare(num * other.den, other.num * den);
                }
            }
            BigInteger bd = denominatorBig(), od = other.denominatorBig();
            if (bd.equals(od)) return numeratorBig().compareTo(other.numeratorBig());
            return numeratorBig().multiply(od).compareTo(other.numeratorBig().multiply(bd));
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Rational rational)) return false;
            if (bigNum == null && rational.bigNum == null) {
                return num == rational.num && den == rational.den;
            }
            return numeratorBig().equals(rational.numeratorBig())
                    && denominatorBig().equals(rational.denominatorBig());
        }

        @Override
        public int hashCode() {
            return 31 * numeratorBig().hashCode() + denominatorBig().hashCode();
        }
    }
}
