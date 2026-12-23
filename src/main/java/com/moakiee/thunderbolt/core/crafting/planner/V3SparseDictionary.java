package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.Arrays;
import java.util.BitSet;
import java.util.Map;

/**
 * A dual simplex dictionary for large, sparse material balances. Each basic variable
 * equals rhs + sum(coefficient * nonbasic). Initially all slack variables are basic.
 * Only rows using the entering variable change. Failed pivots, exclusions and
 * floating point tolerances have no authority to certify either outcome.
 */
final class V3SparseDictionary {
    private static final double EPS = 1e-9;
    private static final double TOLERANCE = 1e-7;
    private static final int MAX_PIVOTS = 2_048;
    private static final int MAX_CELLS = 2_097_152;
    private static final int CELLS_PER_WORK = 128;
    private final CraftPlannerV3.Budget budget;
    private Row[] rows;
    private BitSet[] users;
    private int[] columnSizes;
    private int[] basicRow;
    private int[] positions;
    private double[] costs;
    private final int variables, rowLimit;
    private final BitSet basicRecipes = new BitSet();
    private int activeRows;
    private int cells;
    private int initialCells;
    private int pivots;

    private static final class Row {
        int basic, size;
        double rhs;
        int[] ids = new int[4];
        double[] values = new double[4];

        Row(int basic) { this.basic = basic; }

        void append(int id, double value) {
            if (size == ids.length) {
                ids = Arrays.copyOf(ids, size * 2);
                values = Arrays.copyOf(values, size * 2);
            }
            ids[size] = id;
            values[size++] = value;
        }

        void remove(int p) {
            ids[p] = ids[--size];
            values[p] = values[size];
        }
    }

    V3SparseDictionary(int variables, int constraints, CraftPlannerV3.Budget budget) {
        this(variables, constraints, constraints, budget);
    }

    // One initial normalization row, followed by constraints discovered
    // from the nonzero variables of successive bases.
    static V3SparseDictionary incremental(int variables, int capacity, CraftPlannerV3.Budget budget) {
        return new V3SparseDictionary(variables, capacity, 1, budget);
    }

    private V3SparseDictionary(int variables, int constraints, int initial, CraftPlannerV3.Budget budget) {
        this.variables = variables;
        this.activeRows = initial;
        this.budget = budget;
        rowLimit = constraints;
        rows = new Row[Math.min(constraints, Math.max(initial, 64))];
        int size = variables + rows.length;
        users = new BitSet[size];
        columnSizes = new int[size];
        basicRow = new int[size];
        Arrays.fill(basicRow, -1);
        positions = new int[size];
        costs = new double[size];
        for (int i = 0; i < activeRows; i++) {
            rows[i] = new Row(variables + i);
            basicRow[variables + i] = i;
        }
    }

    void cost(int variable, double value) { costs[variable] = value; }

    void supply(int row, long units) { rows[row].rhs = units; }

    /** Call once per nonzero material/column pair after combining duplicate slots. */
    void add(int row, int variable, long units) {
        rows[row].append(variable, units);
        register(row, variable);
    }

    private void register(int row, int id) {
        if (users[id] == null) users[id] = new BitSet();
        users[id].set(row);
        columnSizes[id]++;
        cells++;
    }

    // Nonbasic recipes have zero quantity. Record membership at each pivot
    // so cycle checks visit the current basis in stable column order.
    int nextRecipe(int from) {
        return basicRecipes.nextSetBit(from);
    }

    double value(int variable) {
        int row = basicRow[variable];
        return row < 0 ? 0 : Math.max(0, rows[row].rhs);
    }

    /** Tighten an inventory bound without rebuilding or discarding the current basis. */
    boolean tighten(int constraint, long units) {
        int slack = variables + constraint;
        if (basicRow[slack] >= 0) {
            rows[basicRow[slack]].rhs -= units;
            return true;
        }
        var affected = users[slack];
        if (affected == null || affected.isEmpty()) return false;
        for (int r = affected.nextSetBit(0); r >= 0; r = affected.nextSetBit(r + 1)) {
            PlanningCancellation.check();
            var row = rows[r];
            if (!budget.spend(1 + row.size / CELLS_PER_WORK)) return false;
            for (int i = 0; i < row.size; i++) {
                if (row.ids[i] == slack) row.rhs += units * row.values[i];
            }
        }
        return true;
    }

    // Slack ids follow the fixed variable range. Growing the row tail
    // never moves a variable or invalidates a basis or a reverse index.
    private void grow() {
        int capacity = Math.min(rowLimit, Math.max(variables, rows.length * 2));
        rows = Arrays.copyOf(rows, capacity);
        int size = variables + capacity;
        users = Arrays.copyOf(users, size);
        columnSizes = Arrays.copyOf(columnSizes, size);
        positions = Arrays.copyOf(positions, size);
        costs = Arrays.copyOf(costs, size);
        int start = basicRow.length;
        basicRow = Arrays.copyOf(basicRow, size);
        Arrays.fill(basicRow, start, size, -1);
    }

    /** Add a nonnegative slack in the current basis without replaying earlier pivots. */
    boolean append(Map<Integer, Long> coefficients) {
        if (activeRows == rowLimit || coefficients.size() > MAX_CELLS - cells) return false;
        if (activeRows == rows.length) grow();
        int r = activeRows++;
        var row = new Row(variables + r);
        rows[r] = row;
        basicRow[row.basic] = r;
        for (var e : coefficients.entrySet()) add(r, e.getKey(), e.getValue());
        // A basic row contains only nonbasic variables. Substituting one
        // cannot cancel any of the other basic variables waiting here.
        for (int id : coefficients.keySet()) {
            int basis = basicRow[id];
            if (basis < 0) continue;
            var pivot = rows[basis];
            if (!budget.spend(1 + (row.size + pivot.size) / CELLS_PER_WORK)) return false;
            users[id].clear(r);
            columnSizes[id]--;
            if (!substitute(r, row, id, pivot)) return false;
        }
        return true;
    }

    boolean solve() {
        // Only a fixed matrix has a meaningful original density. Appending
        // rows in the incremental dual is growth of the model itself.
        if (pivots == 0 && activeRows == rowLimit) initialCells = cells;
        while (true) {
            PlanningCancellation.check();
            if (!budget.spend(1 + activeRows / CELLS_PER_WORK)) return false;
            int leave = -1;
            double low = -TOLERANCE;
            for (int i = 0; i < activeRows; i++) {
                double value = rows[i].rhs;
                if (!Double.isFinite(value)) return false;
                if (value < low) {
                    leave = i;
                    low = value;
                }
            }
            if (leave < 0) return true;
            int slot = entering(rows[leave], 1);
            if (slot < 0) {
                // A sub-unit residual may be cancellation error in a large basis.
                // Pass it to integer rounding, which checks every actual balance.
                return !budget.refused && low > -1;
            }
            if (!pivot(leave, slot, false)) return false;
        }
    }

    /** Cost estimate for dropping a recipe on a selected cycle. */
    double exclusionCost(int variable) {
        if (basicRow[variable] < 0) return Double.POSITIVE_INFINITY;
        var row = rows[basicRow[variable]];
        int p = entering(row, -1);
        return p < 0 ? Double.POSITIVE_INFINITY : -row.rhs * costs[row.ids[p]] / row.values[p];
    }

    /** Pivot a positive recipe down to zero and remove its column from this candidate search. */
    boolean exclude(int variable) {
        int leave = basicRow[variable];
        if (leave < 0) return false;
        int slot = entering(rows[leave], -1);
        return slot >= 0 && pivot(leave, slot, true);
    }

    private int entering(Row row, int sign) {
        if (!budget.spend(1 + row.size / CELLS_PER_WORK)) return -1;
        int selected = -1;
        double best = Double.POSITIVE_INFINITY;
        for (int i = 0; i < row.size; i++) {
            double value = sign * row.values[i];
            if (value <= EPS) continue;
            int k = row.ids[i];
            double ratio = costs[k] / value;
            if (ratio < best || selected >= 0 && ratio == best && k < row.ids[selected]) {
                best = ratio;
                selected = i;
            }
        }
        // Once fill-in exceeds the original nonzeros, a pivot may touch
        // more cells than the entire basis width. Break a numerical tie
        // only if the column is sparser and the pivot is at least as strong.
        // Hold the minimum ratio fixed so near-ties cannot accumulate.
        // A paid exclusion also sets the price used to compare entire
        // cycle cuts. Keep that quote exact even on a dense basis.
        if (selected < 0 || initialCells == 0 || cells <= 2L * initialCells || sign < 0 && best > EPS)
            return selected;
        int fewest = columnSizes[row.ids[selected]];
        if ((long) row.size * fewest < activeRows + variables) return selected;
        if (!budget.spend(1 + row.size / CELLS_PER_WORK)) return -1;
        for (int i = 0; i < row.size; i++) {
            if ((i & 255) == 0) PlanningCancellation.check();
            double value = sign * row.values[i];
            int k = row.ids[i];
            if (value < sign * row.values[selected] || costs[k] / value > best + EPS) continue;
            int affected = columnSizes[k];
            if (affected < fewest) {
                fewest = affected;
                selected = i;
            }
        }
        return selected;
    }

    private boolean pivot(int leave, int slot, boolean exclude) {
        if (++pivots > MAX_PIVOTS) return false;
        Row pivot = rows[leave];
        int enter = pivot.ids[slot];
        int old = pivot.basic;
        var affected = users[enter];
        double scale = -1 / pivot.values[slot];
        pivot.rhs *= scale;
        if (!Double.isFinite(pivot.rhs)) return false;
        for (int i = 0; i < pivot.size; i++) pivot.values[i] *= scale;
        if (old < variables) basicRecipes.clear(old);
        if (enter < variables) basicRecipes.set(enter);
        basicRow[old] = -1;
        basicRow[enter] = leave;
        pivot.basic = enter;
        if (exclude) pivot.remove(slot);
        else {
            pivot.ids[slot] = old;
            pivot.values[slot] = -scale;
            register(leave, old);
        }
        double price = costs[enter];
        costs[old] = 0;
        for (int i = 0; i < pivot.size; i++) {
            int k = pivot.ids[i];
            double cost = costs[k] + price * pivot.values[i];
            if (!Double.isFinite(cost)) return false;
            costs[k] = Math.max(0, cost);
        }
        affected.clear(leave);
        cells--;
        for (int r = affected.nextSetBit(0); r >= 0; r = affected.nextSetBit(r + 1)) {
            PlanningCancellation.check();
            Row row = rows[r];
            if (!budget.spend(1 + (row.size + pivot.size) / CELLS_PER_WORK)) return false;
            if (!substitute(r, row, enter, pivot)) return false;
        }
        affected.clear();
        columnSizes[enter] = 0;
        return true;
    }

    private boolean substitute(int r, Row row, int enter, Row pivot) {
        for (int i = 0; i < row.size; i++) positions[row.ids[i]] = i;
        int pos = positions[enter];
        double factor = row.values[pos];
        row.remove(pos);
        if (pos < row.size) positions[row.ids[pos]] = pos;
        cells--;
        row.rhs += factor * pivot.rhs;
        if (!Double.isFinite(row.rhs)) return false;
        for (int i = 0; i < pivot.size; i++) {
            int k = pivot.ids[i];
            int j = positions[k];
            boolean present = j < row.size && row.ids[j] == k;
            double v = (present ? row.values[j] : 0) + factor * pivot.values[i];
            if (!Double.isFinite(v)) return false;
            if (Math.abs(v) < 1e-11) {
                if (present) {
                    users[k].clear(r);
                    columnSizes[k]--;
                    row.remove(j);
                    if (j < row.size) positions[row.ids[j]] = j;
                    cells--;
                }
            } else if (present) row.values[j] = v;
            else {
                if (cells >= MAX_CELLS) return false;
                row.append(k, v);
                register(r, k);
            }
        }
        return true;
    }
}
