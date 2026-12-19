package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Bounded floating-point search for integer count candidates. Numerical results never authorize
 * a plan or an infeasibility claim. Only the supplied exact material/execution verifier can return
 * a result. Branches retain their parent's dual-feasible basis, avoiding repeated Phase-I solves.
 */
final class V3CandidateBalance<K> {
    static final int MAX_KEYS = 512;
    static final int MAX_PATTERNS = 384;
    private static final int MAX_DEPTH = 64;
    private static final int MAX_NODES = 256;
    private static final int MAX_PIVOTS = 4_096;
    private static final int MAX_REJECTIONS = 8;
    private static final int MAX_TABLE_CELLS = 262_144;
    private static final int MAX_LIVE_CELLS = 4_194_304;
    private static final int CELLS_PER_WORK = 128;
    private static final double EPSILON = 1e-7;
    private static final double MAX_INPUT = 0x1.0p50;
    private static final double MAX_ENTRY = 1e80;

    private final List<CraftPattern<K>> patterns;
    private final CraftPlannerV3.Budget budget;
    private final Function<Map<CraftPattern<K>, Long>, CraftPlan<K>> verifier;
    private final int variables;
    private final int verificationWork;
    private int nodes;
    private int pivots;
    private int rejections;
    private long liveCells;

    private V3CandidateBalance(List<CraftPattern<K>> patterns, int variables, int verificationWork,
            CraftPlannerV3.Budget budget, Function<Map<CraftPattern<K>, Long>, CraftPlan<K>> verifier) {
        this.patterns = patterns;
        this.variables = variables;
        this.verificationWork = verificationWork;
        this.budget = budget;
        this.verifier = verifier;
    }

    /** Each quota limits the sum of the listed orientations to one selected macro. */
    static <K> CraftPlan<K> tryPlan(CraftGraph<K> graph, List<CraftPattern<K>> patterns, K target, long amount,
            List<List<CraftPattern<K>>> quotas, CraftPlannerV3.Budget budget,
            Function<Map<CraftPattern<K>, Long>, CraftPlan<K>> verifier) {
        PlanningCancellation.check();
        if (patterns.isEmpty() || patterns.size() > MAX_PATTERNS || amount <= 0 || amount > MAX_INPUT) return null;
        var keys = new LinkedHashMap<K, Integer>();
        keys.put(target, 0);
        var distinct = Collections.newSetFromMap(new IdentityHashMap<CraftPattern<K>, Boolean>());
        int auxiliaries = 0;
        int slots = 0;
        for (var p : patterns) {
            if (!budget.spend(1 + p.inputs().size() + p.byproducts().size()) || !distinct.add(p)) return null;
            keys.computeIfAbsent(p.output(), ignored -> keys.size());
            if (p.outputAmount() > MAX_INPUT) return null;
            if (p.outputAmount() > 1) auxiliaries++;
            for (var input : p.inputs()) {
                if (input.amount() > MAX_INPUT) return null;
                keys.computeIfAbsent(input.key(), ignored -> keys.size());
            }
            for (var side : p.byproducts()) if (side.amount() > MAX_INPUT) return null;
            slots += p.inputs().size() + p.byproducts().size() + 1;
        }
        int nKeys = keys.size();
        int variables = patterns.size() + auxiliaries;
        int rows = 1 + 2 * nKeys + auxiliaries + quotas.size();
        long cells = (long) rows * (variables + 1);
        if (nKeys > MAX_KEYS || cells > MAX_TABLE_CELLS || !spendCells(budget, cells)) return null;
        var table = new double[rows][variables + 1];
        var basic = new int[rows - 1];
        var nonbasic = new int[variables];
        for (int i = 0; i < basic.length; i++) basic[i] = variables + i;
        for (int i = 0; i < variables; i++) nonbasic[i] = i;
        for (var entry : keys.entrySet()) {
            long stock = graph.ordinaryStock(entry.getKey());
            if (stock > MAX_INPUT) return null;
            int row = entry.getValue() + 1;
            long requested = entry.getKey().equals(target) ? amount : 0;
            table[row][0] = stock - requested;
            table[nKeys + row][0] = requested;
        }
        int auxiliary = patterns.size();
        int lastBatchRow = 1 + 2 * nKeys;
        var columns = new IdentityHashMap<CraftPattern<K>, Integer>();
        for (int i = 0; i < patterns.size(); i++) {
            PlanningCancellation.check();
            var p = patterns.get(i);
            int column = i + 1;
            columns.put(p, column);
            table[0][column] = p.executionCost();
            table[1 + keys.get(p.output())][column] += p.outputAmount();
            table[1 + nKeys + keys.get(p.output())][column] -= 1;
            for (var input : p.inputs()) {
                int row = 1 + keys.get(input.key());
                table[row][column] -= input.amount();
                table[nKeys + row][column] += input.amount();
            }
            for (var side : p.byproducts()) {
                var key = keys.get(side.key());
                if (key != null) table[1 + key][column] += side.amount();
            }
            if (p.outputAmount() > 1) {
                // z >= (q - 1)(x - 1), z >= 0. For integer x, x + z is
                // exactly the least primary demand that justifies the final batch.
                int z = ++auxiliary;
                table[1 + nKeys + keys.get(p.output())][z] = -1;
                table[lastBatchRow][0] = p.outputAmount() - 1;
                table[lastBatchRow][column] = -(p.outputAmount() - 1);
                table[lastBatchRow++][z] = 1;
            }
        }
        for (var quota : quotas) {
            table[lastBatchRow][0] = 1;
            for (var p : quota) {
                var column = columns.get(p);
                if (column != null) table[lastBatchRow][column] = -1;
            }
            lastBatchRow++;
        }
        var run = new V3CandidateBalance<>(patterns, variables, 8 * (slots + nKeys + 1), budget, verifier);
        run.liveCells = cells;
        return run.search(new Table(table, basic, nonbasic), 0);
    }

    private record Table(double[][] values, int[] basic, int[] nonbasic) {
        long cells() { return (long) values.length * values[0].length; }
    }

    private static boolean spendCells(CraftPlannerV3.Budget budget, long cells) {
        PlanningCancellation.check();
        long charge = Math.max(1, Math.ceilDiv(cells, CELLS_PER_WORK));
        return charge <= Integer.MAX_VALUE && budget.spend((int) charge);
    }

    private CraftPlan<K> search(Table table, int depth) {
        PlanningCancellation.check();
        if (++nodes > MAX_NODES || !budget.spend() || !relax(table)) return null;
        int split = -1;
        double fractionScore = -1;
        var a = table.values;
        for (int row = 1; row < a.length; row++) {
            if (table.basic[row - 1] >= patterns.size()) continue;
            double value = a[row][0];
            if (!Double.isFinite(value) || value < -EPSILON || value > MAX_INPUT) return null;
            double fraction = value - Math.floor(value);
            double distance = Math.min(fraction, 1 - fraction);
            double tolerance = Math.max(EPSILON, Math.min(1e-4, 8 * Math.ulp(value)));
            if (distance <= tolerance) continue;
            if (distance > fractionScore) {
                fractionScore = distance;
                split = row;
            }
        }
        if (split < 0) {
            if (!budget.spend(verificationWork)) return null;
            var counts = new IdentityHashMap<CraftPattern<K>, Long>();
            for (int row = 1; row < a.length; row++) {
                int id = table.basic[row - 1];
                if (id < patterns.size()) {
                    long n = Math.round(a[row][0]);
                    if (n > 0) counts.put(patterns.get(id), n);
                }
            }
            var verified = verifier.apply(counts);
            if (verified != null || depth == MAX_DEPTH || ++rejections > MAX_REJECTIONS) return verified;
            // A material-feasible integer point can still have an unfunded cycle or
            // an unsupported primary anchor. Search count vectors which differ in at
            // least one original variable. This remains bounded candidate generation.
            for (int direction = 0; direction < 2; direction++) {
                for (int id = 0; id < patterns.size(); id++) {
                    long n = counts.getOrDefault(patterns.get(id), 0L);
                    if (direction == 0 && n == 0 || direction == 1 && n >= MAX_INPUT) continue;
                    var child = child(table, id, direction == 0 ? n - 1 : n + 1, direction == 1);
                    var result = branch(child, depth);
                    if (result != null || budget.refused || nodes >= MAX_NODES || rejections > MAX_REJECTIONS)
                        return result;
                }
            }
            return null;
        }
        if (depth == MAX_DEPTH) return null;
        for (int direction = 0; direction < 2; direction++) {
            boolean up = direction == 0;
            var child = child(table, table.basic[split - 1],
                    up ? Math.ceil(a[split][0]) : Math.floor(a[split][0]), up);
            if (child == null) return null;
            var result = branch(child, depth);
            if (result != null || budget.refused) return result;
        }
        return null;
    }

    private CraftPlan<K> branch(Table child, int depth) {
        if (child == null) return null;
        liveCells += child.cells();
        try {
            return search(child, depth + 1);
        } finally {
            liveCells -= child.cells();
        }
    }

    private Table child(Table parent, int variable, double bound, boolean up) {
        int rows = parent.values.length;
        long cells = (long) (rows + 1) * (variables + 1);
        if (cells > MAX_TABLE_CELLS || cells + liveCells > MAX_LIVE_CELLS || !spendCells(budget, cells)) return null;
        var values = new double[rows + 1][];
        for (int i = 0; i < rows; i++) values[i] = parent.values[i].clone();
        values[rows] = new double[variables + 1];
        int row = -1;
        for (int i = 0; i < parent.basic.length; i++) if (parent.basic[i] == variable) { row = i + 1; break; }
        if (row >= 0) {
            double value = parent.values[row][0];
            values[rows][0] = up ? value - bound : bound - value;
            for (int column = 1; column <= variables; column++)
                values[rows][column] = up ? parent.values[row][column] : -parent.values[row][column];
        } else {
            values[rows][0] = up ? -bound : bound;
            for (int column = 1; column <= variables; column++)
                if (parent.nonbasic[column - 1] == variable) values[rows][column] = up ? 1 : -1;
        }
        var basic = Arrays.copyOf(parent.basic, rows);
        basic[rows - 1] = variables + rows - 1;
        return new Table(values, basic, parent.nonbasic.clone());
    }

    private boolean relax(Table table) {
        var a = table.values;
        while (true) {
            if (!spendCells(budget, a.length + variables)) return false;
            int leaving = -1;
            for (int row = 1; row < a.length; row++) {
                if (a[row][0] < -EPSILON && (leaving < 0 || a[row][0] < a[leaving][0]
                        || a[row][0] == a[leaving][0] && table.basic[row - 1] < table.basic[leaving - 1]))
                    leaving = row;
            }
            if (leaving < 0) return true;
            int entering = 0;
            double best = Double.POSITIVE_INFINITY;
            for (int column = 1; column <= variables; column++) {
                if (a[leaving][column] <= 1e-9) continue;
                double ratio = Math.max(0, a[0][column]) / a[leaving][column];
                if (ratio < best - 1e-10 || Math.abs(ratio - best) <= 1e-10
                        && (entering == 0 || table.nonbasic[column - 1] < table.nonbasic[entering - 1])) {
                    best = ratio;
                    entering = column;
                }
            }
            if (entering == 0 || ++pivots > MAX_PIVOTS || !spendCells(budget, table.cells())) return false;
            double pivot = a[leaving][entering];
            for (int column = 0; column <= variables; column++) {
                double value = -a[leaving][column] / pivot;
                if (!finite(value)) return false;
                a[leaving][column] = value;
            }
            a[leaving][entering] = 1 / pivot;
            for (int row = 0; row < a.length; row++) {
                if ((row & 15) == 0) PlanningCancellation.check();
                if (row == leaving) continue;
                double factor = a[row][entering];
                if (factor == 0) continue;
                a[row][entering] = 0;
                for (int column = 0; column <= variables; column++) {
                    double value = a[row][column] + factor * a[leaving][column];
                    if (!finite(value)) return false;
                    a[row][column] = value;
                }
            }
            int id = table.nonbasic[entering - 1];
            table.nonbasic[entering - 1] = table.basic[leaving - 1];
            table.basic[leaving - 1] = id;
        }
    }

    private static boolean finite(double value) {
        return Double.isFinite(value) && Math.abs(value) <= MAX_ENTRY;
    }
}
