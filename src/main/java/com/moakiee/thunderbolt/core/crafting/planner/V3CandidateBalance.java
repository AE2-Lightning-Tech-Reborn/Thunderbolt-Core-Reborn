package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.common.collect.Maps;

import com.moakiee.thunderbolt.core.crafting.planner.V3BatchPresolve.Funding;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.ToLongFunction;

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
    private static final double MIN_TOLERANCE = 1e-7;
    private static final double MAX_TOLERANCE = 1e-4;
    static final long MAX_INPUT = 1L << 50;
    private static final double MAX_ENTRY = 1e80;

    private final List<CraftPattern<K>> patterns;
    private final CraftPlannerV3.Budget budget;
    private final Function<Map<CraftPattern<K>, Long>, CraftPlan<K>> verifier;
    private final int variables;
    private final int verificationWork;
    private final int[] pivotColumns;
    private final double tolerance;
    private Map<CraftPattern<K>, Long> fixed = Map.of();
    private enum Branching { FRACTIONAL, REDISTRIBUTE, BATCH_FIRST, MIXED_BATCHES }

    private final Branching branching;
    private int nodes;
    private int pivots;
    private int rejections;
    private long liveCells;
    private double[][] copiedRows;
    private int copiedCount;
    private final Demand<K> delivery;

    private V3CandidateBalance(List<CraftPattern<K>> patterns, int variables, int verificationWork,
            CraftPlannerV3.Budget budget, Function<Map<CraftPattern<K>, Long>, CraftPlan<K>> verifier,
            double scale, Branching branching, Demand<K> delivery) {
        this.patterns = patterns;
        this.variables = variables;
        this.pivotColumns = new int[variables + 1];
        this.verificationWork = verificationWork;
        this.budget = budget;
        this.verifier = verifier;
        this.delivery = delivery;
        // Subtracting two large material balances can leave several ulps of the
        // original RHS even if the new RHS is near zero. These tolerances affect
        // proposals only. Every rounded vector still needs exact verification.
        tolerance = Math.max(MIN_TOLERANCE, Math.min(MAX_TOLERANCE, 8 * Math.ulp(scale)));
        // In mixed allocations a small alternative often determines whether the
        // bulk route can consume the rest of a large stockpile.
        this.branching = branching == Branching.REDISTRIBUTE && tolerance < MAX_TOLERANCE
                ? Branching.FRACTIONAL : branching;
    }

    /** Each quota limits the sum of the listed orientations to one selected macro. */
    static <K> CraftPlan<K> tryPlan(CraftGraph<K> graph, List<CraftPattern<K>> patterns, K target, long amount,
            List<List<CraftPattern<K>>> quotas, CraftPlannerV3.Budget budget,
            Function<Map<CraftPattern<K>, Long>, CraftPlan<K>> verifier) {
        return search(graph::ordinaryStock, patterns, target, amount, quotas, budget, verifier, Branching.FRACTIONAL);
    }

    static <K> CraftPlan<K> redistribute(CraftGraph<K> graph, List<CraftPattern<K>> patterns,
            K target, long amount, CraftPlannerV3.Budget budget) {
        return search(graph::ordinaryStock, patterns, target, amount, List.of(), budget,
                counts -> CraftPlannerV3.replay(graph, counts, target, amount), Branching.REDISTRIBUTE);
    }

    static <K> CraftPlan<K> allocateBatches(CraftGraph<K> graph, List<CraftPattern<K>> patterns,
            K target, long amount, CraftPlannerV3.Budget budget, boolean mixed) {
        // When many members share an input, repeatedly rounding large batches
        // can just move one unit back and forth. Split across all variables.
        return search(graph::ordinaryStock, patterns, target, amount, List.of(), budget,
                counts -> CraftPlannerV3.replay(graph, counts, target, amount),
                mixed ? Branching.MIXED_BATCHES : Branching.BATCH_FIRST);
    }

    // The last tableau column tracks the response to reducing demand by one.
    // It is a parameter, never a recipe or a candidate entering variable.
    private static final class Demand<K> {
        final Funding<K> funding;
        long amount;
        long best;
        CraftPlan<K> witness;

        CraftPlan<K> remember(CraftPlan<K> plan) {
            if (plan != null && amount > best) {
                best = amount;
                witness = plan;
            }
            return plan;
        }

        Demand(long amount, Funding<K> funding) {
            this.amount = amount;
            this.funding = funding;
        }
    }

    static <K> V3QuantitySearch.Batch<K> partialSupply(ToLongFunction<K> available, List<CraftPattern<K>> patterns,
            K target, long amount, CraftPlannerV3.Budget budget,
            BiFunction<Map<CraftPattern<K>, Long>, Long, CraftPlan<K>> verifier) {
        return partialSupply(available, patterns, target, amount, List.of(), null, budget, verifier);
    }

    static <K> V3QuantitySearch.Batch<K> partialSupply(ToLongFunction<K> available, List<CraftPattern<K>> patterns,
            K target, long amount, List<V3BatchPresolve.Band<K>> bands, Funding<K> funding, CraftPlannerV3.Budget budget,
            BiFunction<Map<CraftPattern<K>, Long>, Long, CraftPlan<K>> verifier) {
        var demand = new Demand<>(amount, funding);
        search(available, patterns, target, amount, List.of(), budget,
                counts -> demand.remember(verifier.apply(counts, demand.amount)), Branching.BATCH_FIRST, 0, bands, demand);
        // A restricted projection can only establish an attainable amount.
        return demand.witness == null ? null : new V3QuantitySearch.Batch<>(demand.best, demand.witness);
    }

    // Inventory aggregates are bounds for this model only. The verifier must expand
    // them into the individual original recipes and replay the unmodified snapshot.
    static <K> CraftPlan<K> allocateSupply(ToLongFunction<K> available, List<CraftPattern<K>> patterns,
            K target, long amount, CraftPlannerV3.Budget budget,
            Function<Map<CraftPattern<K>, Long>, CraftPlan<K>> verifier) {
        return search(available, patterns, target, amount, List.of(), budget, verifier, Branching.BATCH_FIRST);
    }

    /** Solve on the selected feedback support, letting independent suppliers remain optional. */
    static <K> CraftPlan<K> joined(CraftGraph<K> graph, List<CraftPattern<K>> patterns, int support,
            K target, long amount, List<V3BatchPresolve.Band<K>> bands, CraftPlannerV3.Budget budget) {
        if (support <= 0 || support > patterns.size() || patterns.size() > V3ResidualProof.MAX_RECIPES) return null;
        return search(graph::ordinaryStock, patterns, target, amount, List.of(), budget, counts -> {
            var ordered = new LinkedHashMap<CraftPattern<K>, Long>();
            for (var p : patterns) if (counts.containsKey(p)) ordered.put(p, counts.get(p));
            return MaterialDagReplay.tryFeedbackPlan(graph, ordered, target, amount, budget);
        }, Branching.MIXED_BATCHES, support, bands, null);
    }

    private static <K> CraftPlan<K> search(ToLongFunction<K> available,
            List<CraftPattern<K>> patterns, K target, long amount,
            List<List<CraftPattern<K>>> quotas, CraftPlannerV3.Budget budget,
            Function<Map<CraftPattern<K>, Long>, CraftPlan<K>> verifier, Branching branching) {
        return search(available, patterns, target, amount, quotas, budget, verifier, branching, 0, List.of(), null);
    }

    private static <K> CraftPlan<K> search(ToLongFunction<K> available,
            List<CraftPattern<K>> patterns, K target, long amount,
            List<List<CraftPattern<K>>> quotas, CraftPlannerV3.Budget budget,
            Function<Map<CraftPattern<K>, Long>, CraftPlan<K>> verifier, Branching branching, int required,
            List<V3BatchPresolve.Band<K>> bands, Demand<K> delivery) {
        PlanningCancellation.check();
        if (patterns.isEmpty() || patterns.size() > MAX_PATTERNS || amount <= 0 || amount > MAX_INPUT) return null;
        int patSize = patterns.size();
        var keys = Maps.<K, Integer>newLinkedHashMapWithExpectedSize(Math.min(MAX_KEYS, patSize * 2 + 2));
        keys.put(target, 0);
        var distinct = Collections.newSetFromMap(new IdentityHashMap<CraftPattern<K>, Boolean>(patSize));
        // In the batch projection a raw input only needs a stock row. Other
        // searches retain their original relaxation and deterministic pivot order.
        boolean compact = branching == Branching.BATCH_FIRST || branching == Branching.MIXED_BATCHES;
        var anchors = compact ? Maps.<K, Integer>newLinkedHashMapWithExpectedSize(patSize) : keys;
        var producers = compact ? new int[patSize] : null;
        int slots = 0;
        for (int pi = 0; pi < patSize; pi++) {
            var p = patterns.get(pi);
            var inputs = p.inputs();
            var byproducts = p.byproducts();
            int inLen = inputs.size();
            int byLen = byproducts.size();
            if (!budget.spend(1 + inLen + byLen) || !distinct.add(p)) return null;
            K outKey = p.output();
            if (!keys.containsKey(outKey)) keys.put(outKey, keys.size());
            if (p.outputAmount() > MAX_INPUT) return null;
            if (compact) {
                Integer aId = anchors.get(outKey);
                if (aId == null) {
                    aId = anchors.size();
                    anchors.put(outKey, aId);
                }
                producers[aId]++;
            }
            for (int si = 0; si < inLen; si++) {
                var input = inputs.get(si);
                if (input.amount() > MAX_INPUT) return null;
                K inKey = input.key();
                if (!keys.containsKey(inKey)) keys.put(inKey, keys.size());
            }
            for (int bi = 0; bi < byLen; bi++) if (byproducts.get(bi).amount() > MAX_INPUT) return null;
            slots += inLen + byLen + 1;
        }
        int auxiliaries = 0;
        for (int pi = 0; pi < patSize; pi++) {
            var p = patterns.get(pi);
            if (p.outputAmount() > 1 && (!compact || producers[anchors.get(p.output())] > 1)) auxiliaries++;
        }
        int nKeys = keys.size();
        int variables = patterns.size() + auxiliaries + (delivery == null ? 0 : 1);
        int rows = 1 + nKeys + anchors.size() + auxiliaries + quotas.size() + required + bands.size() * 2;
        var funding = delivery == null ? null : delivery.funding;
        if (funding != null) rows += funding.rows();
        long cells = (long) rows * (variables + 1);
        if (nKeys > MAX_KEYS || cells > MAX_TABLE_CELLS || !spendCells(budget, cells)) return null;
        var table = new double[rows][variables + 1];
        var basic = new int[rows - 1];
        var nonbasic = new int[variables];
        for (int i = 0; i < basic.length; i++) basic[i] = variables + i;
        for (int i = 0; i < variables; i++) nonbasic[i] = i;
        double scale = amount;
        for (var entry : keys.entrySet()) {
            long stock = available.applyAsLong(entry.getKey());
            if (stock > MAX_INPUT) return null;
            int row = entry.getValue() + 1;
            long requested = entry.getKey().equals(target) ? amount : 0;
            table[row][0] = stock - requested;
            var anchor = anchors.get(entry.getKey());
            if (anchor != null) table[1 + nKeys + anchor][0] = requested;
            scale = Math.max(scale, table[row][0]);
        }
        int auxiliary = patterns.size();
        int lastBatchRow = 1 + nKeys + anchors.size();
        var columns = new IdentityHashMap<CraftPattern<K>, Integer>(patSize);
        for (int i = 0; i < patSize; i++) {
            PlanningCancellation.check();
            var p = patterns.get(i);
            int column = i + 1;
            columns.put(p, column);
            table[0][column] = p.executionCost();
            table[1 + keys.get(p.output())][column] += p.outputAmount();
            int anchor = anchors.get(p.output());
            var demand = table[1 + nKeys + anchor];
            demand[column] -= 1;
            var inputs = p.inputs();
            for (int si = 0, sLen = inputs.size(); si < sLen; si++) {
                var input = inputs.get(si);
                int row = 1 + keys.get(input.key());
                table[row][column] -= input.amount();
                var consumed = anchors.get(input.key());
                if (consumed != null) table[1 + nKeys + consumed][column] += input.amount();
            }
            var byproducts = p.byproducts();
            for (int bi = 0, bLen = byproducts.size(); bi < bLen; bi++) {
                var side = byproducts.get(bi);
                var key = keys.get(side.key());
                if (key != null) table[1 + key][column] += side.amount();
            }
            if (p.outputAmount() > 1) {
                scale = Math.max(scale, p.outputAmount() - 1);
                // A sole producer needs no auxiliary. For integral x >= 0 and
                // demand D >= 0, x + max(0, (q-1)(x-1)) <= D iff q*x <= D+q-1.
                if (compact && producers[anchor] == 1) {
                    demand[0] += p.outputAmount() - 1;
                    demand[column] -= p.outputAmount() - 1;
                    continue;
                }
                // z >= (q - 1)(x - 1), z >= 0. For integer x, x + z is
                // exactly the least primary demand that justifies the final batch.
                int z = ++auxiliary;
                demand[z] = -1;
                table[lastBatchRow][0] = p.outputAmount() - 1;
                table[lastBatchRow][column] = -(p.outputAmount() - 1);
                table[lastBatchRow++][z] = 1;
            }
        }
        for (int i = 0; i < required; i++) {
            table[lastBatchRow][0] = -1;
            table[lastBatchRow++][i + 1] = 1;
        }
        for (var band : bands) {
            if (!band.write(table[lastBatchRow], table[lastBatchRow + 1], columns)) return null;
            lastBatchRow += 2;
        }
        if (funding != null) {
            if (!funding.write(table, lastBatchRow, columns, budget)) return null;
            lastBatchRow += funding.rows();
        }
        for (var quota : quotas) {
            table[lastBatchRow][0] = 1;
            for (var p : quota) {
                var column = columns.get(p);
                if (column != null) table[lastBatchRow][column] = -1;
            }
            lastBatchRow++;
        }
        var run = new V3CandidateBalance<>(patterns, variables, 8 * (slots + nKeys + 1), budget, verifier,
                scale, branching, delivery);
        // Fixing variables for the original demand can exclude a smaller order.
        if (delivery == null && !bands.isEmpty()) {
            run.fixed = new IdentityHashMap<>();
            if (!V3BatchPresolve.reduce(table, patterns, run.fixed, budget)) return null;
        }
        if (delivery != null) {
            // A smaller order frees target inventory but also reduces the
            // primary demand justifying a last batch. Update both constraints.
            table[1][variables] = 1;
            var anchor = anchors.get(target);
            if (anchor != null) table[1 + nKeys + anchor][variables] = -1;
        }
        run.liveCells = cells + 2L * rows + variables;
        return run.search(new Table(table, basic, nonbasic, null), 0);
    }

    private record Table(double[][] values, int[] basic, int[] nonbasic, double[][] parentRows) {
    }

    // DFS leaves the parent frozen. Charge a shared row only once, before
    // its first write. Refused branches must never dirty a sibling's basis.
    private double[] writable(Table table, int row) {
        var values = table.values;
        if (table.parentRows != null && row < table.parentRows.length && values[row] == table.parentRows[row]) {
            int width = values[row].length;
            if (liveCells + width > MAX_LIVE_CELLS || !spendCells(budget, width)) return null;
            values[row] = copyRow(values[row]);
            liveCells += width;
        }
        return values[row];
    }

    // All rows in one search have the same width. A sibling may overwrite
    // discarded rows, never a row owned by a live ancestor.
    private double[] borrowRow(int width) {
        if (copiedRows == null) copiedRows = new double[32][];
        if (copiedCount == copiedRows.length) copiedRows = Arrays.copyOf(copiedRows, copiedCount << 1);
        int index = copiedCount++;
        double[] dest = copiedRows[index];
        if (dest == null) {
            dest = new double[width];
            copiedRows[index] = dest;
        }
        return dest;
    }

    private double[] copyRow(double[] source) {
        double[] dest = borrowRow(source.length);
        System.arraycopy(source, 0, dest, 0, source.length);
        return dest;
    }

    private static boolean spendCells(CraftPlannerV3.Budget budget, long cells) {
        PlanningCancellation.check();
        long charge = Math.max(1, Java17Compat.ceilDiv(cells, CELLS_PER_WORK));
        return charge <= Integer.MAX_VALUE && budget.spend((int) charge);
    }

    private CraftPlan<K> search(Table table, int depth) {
        PlanningCancellation.check();
        if (++nodes > MAX_NODES || !budget.spend() || !relax(table)) return null;
        int split = -1;
        double bestScore = Double.NEGATIVE_INFINITY;
        var a = table.values;
        for (int row = 1; row < a.length; row++) {
            if (table.basic[row - 1] >= patterns.size()) continue;
            double value = a[row][0];
            if (!Double.isFinite(value) || value < -tolerance || value > MAX_INPUT) return null;
            double fraction = value - Math.floor(value);
            double distance = Math.min(fraction, 1 - fraction);
            if (distance <= Math.max(tolerance, Math.min(MAX_TOLERANCE, 8 * Math.ulp(value)))) continue;
            // On long production chains settle batch rounding before splitting
            // unit transfers. A rounded batch changes many upstream demands.
            double score = switch (branching) {
                case FRACTIONAL, MIXED_BATCHES -> distance;
                case REDISTRIBUTE -> -value;
                case BATCH_FIRST -> {
                    var pattern = patterns.get(table.basic[row - 1]);
                    // Settle the refundable payments before rounding transfers.
                    if (delivery != null && delivery.funding != null)
                        yield delivery.funding.priority(pattern) + distance;
                    yield pattern.outputAmount() > 1 ? 1 + distance : distance;
                }
            };
            if (score > bestScore) {
                bestScore = score;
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
            fixed.forEach((route, count) -> {
                if (count > 0) counts.put(route, count);
            });
            var verified = verifier.apply(counts);
            if (verified != null || depth == MAX_DEPTH || ++rejections > MAX_REJECTIONS) return verified;
            // A material-feasible integer point can still have an unfunded cycle or
            // an unsupported primary anchor. Search count vectors which differ in at
            // least one original variable. This remains bounded candidate generation.
            for (int direction = 0; direction < 2; direction++) {
                for (int id = 0; id < patterns.size(); id++) {
                    if (fixed.containsKey(patterns.get(id))) continue;
                    long n = counts.getOrDefault(patterns.get(id), 0L);
                    if (direction == 0 && n == 0 || direction == 1 && n >= MAX_INPUT) continue;
                    int parentCopies = copiedCount;
                    var child = child(table, id, direction == 0 ? n - 1 : n + 1, direction == 1);
                    var result = branch(child, depth, parentCopies);
                    if (result != null || budget.refused || nodes >= MAX_NODES || rejections > MAX_REJECTIONS)
                        return result;
                }
            }
            return null;
        }
        if (depth == MAX_DEPTH) return null;
        // In a mixed bill the fine lot covers the remainder. Rounding
        // it up first can displace a more productive bulk lot.
        int variable = table.basic[split - 1];
        boolean fill = delivery != null && delivery.funding != null
                && patterns.get(variable) == delivery.funding.remainder();
        for (int direction = 0; direction < 2; direction++) {
            boolean up = fill ? direction == 1 : direction == 0;
            int parentCopies = copiedCount;
            var child = child(table, variable,
                    up ? Math.ceil(a[split][0]) : Math.floor(a[split][0]), up);
            if (child == null) {
                copiedCount = parentCopies;
                return null;
            }
            var result = branch(child, depth, parentCopies);
            if (result != null || budget.refused || nodes >= MAX_NODES) return result;
        }
        return null;
    }

    private CraftPlan<K> branch(Table child, int depth, int parentCopies) {
        if (child == null) {
            copiedCount = parentCopies;
            return null;
        }
        long parentCells = liveCells;
        liveCells += branchCells(child.values.length);
        long starting = delivery == null ? 0 : delivery.amount;
        try {
            var result = search(child, depth + 1);
            // A witness for a reduced quantity cannot exclude a better
            // solution on the sibling. Only a matching amount closes the node.
            if (delivery != null && delivery.best < starting) return null;
            return result;
        } finally {
            // The sibling inherits the frozen parent, including its demand.
            if (delivery != null) delivery.amount = starting;
            liveCells = parentCells;
            copiedCount = parentCopies;
        }
    }

    // Row references, both basis arrays and the new inequality. Shared
    // coefficients are counted in the parent until writable() copies them.
    private long branchCells(int rows) {
        return 2L * (rows + variables);
    }

    private Table child(Table parent, int variable, double bound, boolean up) {
        int rows = parent.values.length;
        long cells = (long) (rows + 1) * (variables + 1);
        long added = branchCells(rows + 1);
        if (cells > MAX_TABLE_CELLS || liveCells + added > MAX_LIVE_CELLS
                || !spendCells(budget, added)) return null;
        var values = Arrays.copyOf(parent.values, rows + 1);
        double[] cut = borrowRow(variables + 1);
        values[rows] = cut;
        int row = -1;
        for (int i = 0; i < parent.basic.length; i++) if (parent.basic[i] == variable) { row = i + 1; break; }
        if (row >= 0) {
            double[] src = parent.values[row];
            double value = src[0];
            cut[0] = up ? value - bound : bound - value;
            if (up) System.arraycopy(src, 1, cut, 1, variables);
            else for (int column = 1; column <= variables; column++) cut[column] = -src[column];
        } else {
            Arrays.fill(cut, 0.0);
            cut[0] = up ? -bound : bound;
            for (int column = 1; column <= variables; column++)
                if (parent.nonbasic[column - 1] == variable) cut[column] = up ? 1 : -1;
        }
        var basic = Arrays.copyOf(parent.basic, rows);
        basic[rows - 1] = variables + rows - 1;
        return new Table(values, basic, parent.nonbasic.clone(), parent.values);
    }

    // No entering column can fund this row at the current quantity. Use
    // its sensitivity to move straight to the first smaller integer quantity
    // that can clear the deficit, keeping the basis and all branch constraints.
    private boolean reduceDemand(Table table, int leaving) {
        if (delivery == null) return false;
        var row = table.values[leaving];
        double slope = row[variables];
        if (slope <= 1e-9) return false;
        long loss = Math.max(1L, (long) Math.ceil((-row[0] - tolerance) / slope));
        if (loss >= delivery.amount - delivery.best || !spendCells(budget, 2L * table.values.length)) return false;
        for (int i = 0; i < table.values.length; i++) {
            if (table.values[i][variables] == 0) continue;
            var line = writable(table, i);
            if (line == null) return false;
            line[0] += line[variables] * loss;
            if (!finite(line[0])) return false;
        }
        delivery.amount -= loss;
        return true;
    }

    private boolean relax(Table table) {
        var a = table.values;
        while (true) {
            if (!spendCells(budget, a.length + variables)) return false;
            int leaving = -1;
            for (int row = 1; row < a.length; row++) {
                if (a[row][0] < -tolerance && (leaving < 0 || a[row][0] < a[leaving][0]
                        || a[row][0] == a[leaving][0] && table.basic[row - 1] < table.basic[leaving - 1]))
                    leaving = row;
            }
            if (leaving < 0) return true;
            int entering = 0;
            double best = Double.POSITIVE_INFINITY;
            int choices = delivery == null ? variables : variables - 1;
            for (int column = 1; column <= choices; column++) {
                if (a[leaving][column] <= 1e-9) continue;
                double ratio = Math.max(0, a[0][column]) / a[leaving][column];
                if (ratio < best - 1e-10 || Math.abs(ratio - best) <= 1e-10
                        && (entering == 0 || table.nonbasic[column - 1] < table.nonbasic[entering - 1])) {
                    best = ratio;
                    entering = column;
                }
            }
            if (entering == 0) {
                if (!reduceDemand(table, leaving)) return false;
                continue;
            }
            // A recipe usually touches just a few materials. Normalize the pivot once,
            // then visit only the nonzero columns of rows affected by this substitution.
            // Pay for both scans and every changed row before mutating it. No tolerance
            // is applied to the sparsity test, even tiny coefficients stay in the basis.
            if (++pivots > MAX_PIVOTS
                    || !spendCells(budget, a.length + variables + 1L)) return false;
            var source = writable(table, leaving);
            if (source == null) return false;
            double pivot = source[entering];
            int count = 0;
            for (int column = 0; column <= variables; column++) {
                double value = column == entering ? 1 / pivot : -source[column] / pivot;
                if (!finite(value)) return false;
                source[column] = value;
                if (value != 0) pivotColumns[count++] = column;
            }
            for (int row = 0; row < a.length; row++) {
                if ((row & 15) == 0) PlanningCancellation.check();
                if (row == leaving) continue;
                double factor = a[row][entering];
                if (factor == 0) continue;
                if (!spendCells(budget, count)) return false;
                var destination = writable(table, row);
                if (destination == null) return false;
                destination[entering] = 0;
                for (int j = 0; j < count; j++) {
                    int column = pivotColumns[j];
                    double value = destination[column] + factor * source[column];
                    if (!finite(value)) return false;
                    destination[column] = value;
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
