package com.moakiee.thunderbolt.core.crafting.planner;

import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Budget;
import com.moakiee.thunderbolt.core.crafting.planner.V3IntegerDictionary.Mode;
import com.moakiee.thunderbolt.core.crafting.planner.V3IntegerDictionary.Solution;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Branch and bound on an admitted material graph. Each pattern is a nonnegative integer
 * variable. At every key, stock plus production covers demand plus all consumption.
 * Minimize the sum of weighted firings, allowing surplus even on tight inventories.
 */
final class V3BulkMix {
    private static final int MAX_KEYS = 24;
    static final int MAX_PATTERNS = 40;
    // Admission floors shared by callers and the model itself. A smaller
    // slice cannot enter that model, even if the first pivot would fit.
    static final int MIN_ASSEMBLY_WORK = 1_024;
    static final int MIN_MODEL_WORK = 4_096;
    // Partitioned DAGs may have many keys but few co-product constraints. Bound
    // their actual dictionary before allocating it, including every auxiliary row.
    private static final int MAX_ASSEMBLY_KEYS = 64;
    private static final int MAX_ASSEMBLY_PATTERNS = 80;
    private static final int MAX_ASSEMBLY_CELLS = 8_192;
    private static final int MAX_ASSEMBLY_QUANTITY_WORK = 1_048_576;
    private static final int MAX_TAG_KEYS = 40;
    private static final int MAX_TAG_PATTERNS = 128;

    record JointResult<K>(CraftPlan<K> plan, boolean optimal) {}
    // amount == 0 denotes a bound without a witness. Only positive amounts have a plan.
    record Quantity<K>(long amount, CraftPlan<K> plan, boolean optimal, long upper) {}

    private final int variables;
    private final int width;
    private final int idColumn;

    private V3BulkMix(int variables) {
        this.variables = variables;
        this.width = variables + 2;
        this.idColumn = width - 1;
    }

    static boolean admitsOrdinary(int keys, int patterns) {
        // Wide single-material terminal groups have a cheaper exact residue solver.
        return keys <= MAX_KEYS && patterns >= 2 && patterns <= MAX_PATTERNS
                && (keys != 2 || patterns <= V3MaterialSearch.MAX_COST_PATTERNS);
    }

    /** A bounded search may also yield a replayable incumbent without a proof of optimality. */
    static <K> Solution solve(PrimaryInputIndex<K> index, List<CraftPattern<K>> patterns,
            long[] stock, long amount, Budget budget) {
        var model = ordinaryModel(index, patterns, stock, amount, budget);
        return model == null ? null : V3IntegerDictionary.minimize(model.root(), model.width(), patterns.size(),
                budget, Mode.COST, budget.remaining() / 2);
    }

    record OrdinaryModel(long[] root, int width) {}

    static <K> OrdinaryModel ordinaryModel(PrimaryInputIndex<K> index, List<CraftPattern<K>> patterns,
            long[] stock, long amount, Budget budget) {
        if (!admitsOrdinary(stock.length, patterns.size()) || budget.remaining() < MIN_MODEL_WORK) return null;
        var run = new V3BulkMix(patterns.size());
        if (!budget.spend(index.inputCount + patterns.size() + stock.length)) return null;
        try {
            return new OrdinaryModel(run.ordinaryRows(index, patterns, stock, amount), run.width);
        } catch (ArithmeticException overflow) {
            return null;
        }
    }

    // Free bindings can be overproduced at the same objective. In a pure tag group the
    // material row is bindings minus demand from every consuming slot. Bound that surplus
    // by zero as well, independent of initial stock. Paid batch groups may have a remainder.
    private <K> long[] ordinaryRows(PrimaryInputIndex<K> index, List<CraftPattern<K>> patterns,
            long[] stock, long amount) {
        int tags = 0;
        for (int key = 0; key < stock.length; key++) {
            int first = index.patternStarts[key], end = index.patternStarts[key + 1];
            if (first == end) continue;
            int p = first;
            while (p < end && patterns.get(p).executionCost() == 0) p++;
            if (p == end) tags |= 1 << key;
        }
        var table = root(index, patterns, stock, amount, Integer.bitCount(tags));
        int extra = (stock.length + 2) * width;
        for (; tags != 0; tags &= tags - 1) {
            int key = Integer.numberOfTrailingZeros(tags);
            int row = (key + 2) * width;
            table[extra] = key == 0 ? amount : 0;
            for (int col = 1; col <= variables; col++) table[extra + col] = Math.negateExact(table[row + col]);
            extra += width;
        }
        return table;
    }

    static boolean admitsJoint(PrimaryInputIndex<?> index) {
        return fitsQuantity(false, index.keys.size(), index.patternCount);
    }

    static boolean fitsQuantity(boolean tags, int keys, int patterns) {
        return tags ? keys <= MAX_TAG_KEYS && patterns <= MAX_TAG_PATTERNS
                : keys <= MAX_KEYS && patterns <= MAX_PATTERNS;
    }

    static boolean compactJointQuantity(CraftGraph<?> graph, PrimaryInputIndex<?> index) {
        return graph.hasByproducts() && !graph.hasTagConversions() && !index.hasStatefulInputs && admitsJoint(index);
    }

    static <K> CraftPlan<K> tryJoint(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, Budget budget) {
        var result = tryJointResult(graph, target, amount, index, budget);
        return result == null ? null : result.plan();
    }

    /** A joint balance is only a candidate. Reject every vector that fails original-graph replay. */
    static <K> JointResult<K> tryJointResult(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, Budget budget) {
        if (!graph.hasByproducts()) return null;
        var result = balance(graph, target, amount, index, budget, Mode.COST, false);
        return result == null ? null : new JointResult<>(result.plan(), result.optimal());
    }

    /** Only after partitioning a primary DAG. A wide tag or ordinary request retains its own limits. */
    static <K> JointResult<K> tryAssembly(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, Budget budget) {
        if (index == null || !graph.hasByproducts() || index.keys.size() > MAX_ASSEMBLY_KEYS
                || index.patternCount > MAX_ASSEMBLY_PATTERNS) return null;
        var result = balance(graph, target, amount, index, budget, Mode.COST, true);
        return result == null ? null : new JointResult<>(result.plan(), result.optimal());
    }

    /** Minimize the number of unfilled units without assuming downward-closed feasibility. */
    static <K> Quantity<K> largest(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, Budget budget) {
        return balance(graph, target, amount, index, budget, Mode.QUANTITY, false);
    }

    /** Joint quantity model for a partitioned DAG that exceeds the compact dictionary limits. */
    static <K> Quantity<K> largestAssembly(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, Budget budget) {
        if (index == null || !graph.hasByproducts() || index.keys.size() > MAX_ASSEMBLY_KEYS
                || index.patternCount > MAX_ASSEMBLY_PATTERNS) return null;
        return balance(graph, target, amount, index, budget, Mode.QUANTITY, true);
    }

    /** A fixed retry accepts only a complete replay. Bounds and partial vectors cannot fill it. */
    static <K> Quantity<K> exact(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, Budget budget) {
        var result = balance(graph, target, amount, index, budget, Mode.EXACT, false);
        return result != null && result.amount() == amount ? result : null;
    }

    @SuppressWarnings("deprecation")
    private static <K> Quantity<K> balance(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, Budget budget, Mode mode, boolean assembly) {
        boolean partial = mode != Mode.COST;
        if (index == null || index.patternCount == 0 || index.hasStatefulInputs && (assembly || !partial)
                || graph.hasHostFeedbackSeeds() || !graph.seedOnlyKeys().isEmpty()
                || amount <= 0 || amount >= Sat.SAT || !target.equals(index.keys.get(0))) return null;
        // A 4,096-work session can never grant all of it to a single quantity
        // model. Small co-product mixes can still fit in the assembly allowance.
        boolean small = assembly || mode == Mode.QUANTITY && compactJointQuantity(graph, index);
        if (budget.remaining() < (small ? MIN_ASSEMBLY_WORK : MIN_MODEL_WORK)) return null;
        // Wider tag models fit only without auxiliary rows. Never expand a cyclic or
        // co-product closure to this limit. Unreachable recipes do not classify the model.
        boolean wideTag = !assembly && !admitsJoint(index);
        if (wideTag && (!partial || !fitsQuantity(graph.hasTagConversions(), index.keys.size(), index.patternCount)))
            return null;
        int scan = index.keys.size() + index.patternCount + index.inputCount;
        int limit = Math.min(V3MaterialSearch.MAX_GRAPH_WORK, budget.remaining() / 4);
        if (scan > limit || !budget.spend(scan)) return null;

        var patterns = new ArrayList<CraftPattern<K>>(index.patternCount);
        var stock = new long[index.keys.size()];
        int sides = 0;
        boolean[] joint = new boolean[stock.length];
        boolean relevant = false, tags = false;
        for (int key = 0; key < stock.length; key++) {
            PlanningCancellation.check();
            K item = index.keys.get(key);
            stock[key] = graph.ordinaryStock(item);
            if (stock[key] >= Sat.SAT) return null;
            for (var pattern : graph.patternsFor(item)) {
                if (!pattern.executionSlots().isEmpty() || pattern.outputAmount() >= Sat.SAT) return null;
                for (var input : pattern.inputs()) {
                    // A consumed container has a fixed normalized side output. Reusable
                    // tools and private seeds cannot be described by a stock balance.
                    if (input.returned() || input.reusableStockSource() != null
                            || !CraftPlannerV3.bounded(input.exactAmount(), input.amount())) return null;
                }
                tags |= pattern.executionCost() == 0;
                int count = pattern.byproducts().size();
                if (count > limit - scan - sides || (count > 0 && !budget.spend(count))) return null;
                sides += count;
                for (var side : pattern.byproducts()) {
                    if (!CraftPlannerV3.bounded(side.exactAmount(), side.amount())) return null;
                    if (index.keyId(side.key()) >= 0) joint[key] = relevant = true;
                }
                patterns.add(pattern);
            }
        }
        if (!partial && !relevant) return null;

        // On a partitioned DAG, omit primary constraints only on branches
        // without useful co-products upstream. The relaxed minimum is a lower
        // bound. The replayed plan must still have exactly that cost.
        var demand = new V3DemandRows(index, patterns, joint, partial || assembly);
        if (wideTag && (!tags || demand.size > 0)) return null;
        int n = patterns.size();
        int gap = partial ? 1 : 0;
        var run = new V3BulkMix(n + demand.auxiliaries + gap);
        boolean canRetry = wideTag && sides == 0;
        boolean fixed = mode == Mode.EXACT;
        long costAmount = amount;
        class ValidatedCandidate {
            CraftPlan<K> plan;

            boolean accept(long[] vector, long cost) {
                var candidate = replayBalance(graph, target, costAmount, index, patterns, stock, demand, vector);
                if (candidate == null || !candidate.executionCount().equals(BigInteger.valueOf(cost))) return false;
                plan = candidate;
                return true;
            }
        }
        var validated = V3SearchScheduler.enabled() && mode == Mode.COST ? new ValidatedCandidate() : null;
        Solution result;
        try {
            int extra = demand.size + demand.auxiliaries + gap;
            if (assembly) {
                int cells = (stock.length + 2 + extra) * run.width;
                if (cells > MAX_ASSEMBLY_CELLS || !budget.spend(Java17Compat.ceilDiv(cells, 16))) return null;
            }
            for (int pass = 0; ; pass++) {
                var table = run.root(index, patterns, stock, amount, extra);
                if (demand.size > 0) demand.write(table, run.width, index, patterns, amount);
                run.removeDuplicateColumns(table, patterns);
                if (partial) {
                    run.quantityObjective(table, demand.size == 0 ? 0 : stock.length, amount);
                    if (!run.reduceQuantity(table, index, budget, demand)) return null;
                    if (demand.size == 0 && tags) mode = pass == 0 ? Mode.TAG_QUANTITY : Mode.TAG_RETRY;
                    else if (mode == Mode.QUANTITY && demand.size > 0) mode = Mode.JOINT_QUANTITY;
                }
                // The final assembly search and retries own the remaining slice
                // except for replay. The dictionary still caps its own work.
                int limitWork = mode == Mode.EXACT || pass > 0 || assembly
                        ? budget.remaining() - scan - sides : budget.remaining() / 2;
                result = validated != null
                        ? V3IntegerDictionary.minimizeValidated(table, run.width, n, budget, limitWork,
                                validated::accept, scan + sides)
                        : assembly && mode == Mode.JOINT_QUANTITY
                        ? V3IntegerDictionary.minimize(table, run.width, n, budget, mode, limitWork,
                                MAX_ASSEMBLY_QUANTITY_WORK)
                        : V3IntegerDictionary.minimize(table, run.width, n, budget, mode, limitWork);
                if (pass > 0 && result == null) return new Quantity<>(0, null, false, amount);
                if (!canRetry || pass > 0 || result != null && result.hasVector() || !budget.spend(scan)) break;

                // A wide tag model may run out of pivots before its first integer vector.
                // Tighten the same objective once, preserving every successful first choice.
                long upper = tagLimit(index, patterns, stock, amount);
                if (result != null) upper = Math.min(upper, amount - result.lowerBound());
                // An exact retry must keep the requested quantity. If the certified
                // upper bound is already lower, no further pivot can fill the order.
                if (upper <= 0 || (fixed ? upper < amount : upper >= amount) || !budget.spend(scan)) break;
                amount = upper;
            }
        } catch (ArithmeticException overflow) {
            return null;
        }
        if (result == null) return null;
        if (validated != null)
            return validated.plan == null ? null : new Quantity<>(amount, validated.plan, result.optimal(), amount);
        if (!result.hasVector()) {
            long upper = amount - result.lowerBound();
            return partial && upper > 0 ? new Quantity<>(0, null, false, upper) : null;
        }
        if (!budget.spend(scan + sides)) return null;
        long filled = partial ? amount - result.cost() : amount;
        if (filled <= 0 || filled > amount) return null;
        var plan = replayBalance(graph, target, filled, index, patterns, stock, demand, result.counts());
        if (plan == null || !partial && !plan.executionCount().equals(BigInteger.valueOf(result.cost())))
            return null;
        return new Quantity<>(filled, plan, result.optimal(), partial ? amount - result.lowerBound() : amount);
    }

    private static <K> CraftPlan<K> replayBalance(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, List<CraftPattern<K>> patterns, long[] stock,
            V3DemandRows demand, long[] vector) {
        if (!demand.trim(index, patterns, stock, amount, vector)) return null;
        var fired = new IdentityHashMap<CraftPattern<K>, Long>();
        for (int p = 0; p < patterns.size(); p++) {
            long count = vector[p];
            if (count > 0 && fired.merge(patterns.get(p), count, Sat::add) >= Sat.SAT) return null;
        }
        return index.hasStatefulInputs
                ? CraftPlannerV3.replayConsumables(graph, fired, target, amount)
                : CraftPlannerV3.replaySmall(graph, fired, target, amount);
    }

    // A binding spends at least its cheapest whole bundle. Value each raw key once,
    // including keys also consumed directly. The resulting limit only narrows the
    // quantity objective. The integer model and replay still choose every binding.
    private static <K> long tagLimit(PrimaryInputIndex<K> index, List<CraftPattern<K>> patterns,
            long[] stock, long amount) {
        if (index.patternStarts[1] != 1) return amount;
        long[] prices = new long[stock.length];
        long available = 0;
        for (int key = 1; key < stock.length; key++) {
            int first = index.patternStarts[key], end = index.patternStarts[key + 1];
            long price = first == end ? 1 : Sat.SAT;
            for (int p = first; p < end; p++) {
                var route = patterns.get(p);
                if (route.executionCost() != 0) return amount;
                int member = index.inputKeys[index.inputStarts[p]];
                if (index.patternStarts[member] != index.patternStarts[member + 1]) return amount;
                price = Math.min(price, route.inputs().get(0).amount());
            }
            prices[key] = price;
            available = Sat.add(available, Sat.mul(price, stock[key]));
        }
        if (available >= Sat.SAT) return amount;
        var root = patterns.get(0);
        long batch = 0;
        int i = 0;
        for (var slot : root.inputs()) {
            if ((i & 255) == 255) PlanningCancellation.check();
            batch = Sat.add(batch, Sat.mul(slot.amount(), prices[index.inputKeys[i++]]));
        }
        if (batch == 0) return amount;
        long bound = Sat.add(stock[0], Sat.mul(available / batch, root.outputAmount()));
        return Math.min(amount, bound);
    }

    // For quantity alone a whole batch can be replaced by a batch of the same output
    // that produces at least as much and consumes no more of any material. This does
    // not apply to the cost objective, or to production needed for side outputs.
    private boolean reduceQuantity(long[] table, PrimaryInputIndex<?> index, Budget budget, V3DemandRows demand) {
        int end = table.length - width; // exclude the gap bound
        for (int key = 0; key < index.keys.size(); key++) {
            if (!demand.canTrim(key)) continue;
            int first = index.patternStarts[key] + 1, limit = index.patternStarts[key + 1] + 1;
            if (limit - first < 2) continue;
            int row = (key + 2) * width;
            for (int a = first; a < limit; a++) {
                if (table[row + a] <= 0) continue;
                if (!budget.spend(Java17Compat.ceilDiv((limit - first) * index.keys.size(), 16))) return false;
                for (int b = first; b < limit; b++) {
                    if (a == b || table[row + b] < table[row + a] || !dominates(table, a, b, end)) continue;
                    for (int r = 2 * width; r < end; r += width) table[r + a] = 0;
                    break;
                }
            }
        }
        // All variables are integers. Divide a row by its coefficient gcd, rounding
        // the constant toward minus infinity even when the target has a deficit.
        if (!budget.spend(Java17Compat.ceilDiv(table.length, 16))) return false;
        for (int r = 2 * width; r < end; r += width) {
            long divisor = 0;
            for (int col = 1; col <= variables && divisor != 1; col++) {
                long next = Math.absExact(table[r + col]);
                while (next != 0) {
                    long residue = divisor % next;
                    divisor = next;
                    next = residue;
                }
            }
            if (divisor <= 1) continue;
            table[r] = Math.floorDiv(table[r], divisor);
            for (int col = 1; col <= variables; col++) table[r + col] /= divisor;
        }
        return true;
    }

    private boolean dominates(long[] table, int a, int b, int end) {
        boolean better = b < a; // break exact ties in registration order
        for (int r = 2 * width; r < end; r += width) {
            if (table[r + b] < table[r + a]) return false;
            if (table[r + b] > table[r + a]) better = true;
        }
        return better;
    }

    // The missing quantity g replaces the demand Q by Q - g in BOTH rows. Crediting
    // the output without reducing primary demand could unlock an extra side-output batch.
    // Minimize g directly, so weighting it by execution costs can never overflow.
    private void quantityObjective(long[] table, int keys, long amount) {
        int gap = variables;
        table[gap] = gap;
        Arrays.fill(table, width, width + idColumn, 0);
        table[width + gap] = 1;
        table[2 * width + gap] = 1;
        if (keys != 0) table[(keys + 2) * width + gap] = -1;
        int bound = table.length - width;
        table[bound] = amount - 1;
        table[bound + gap] = -1;
    }

    // The final-batch allowance belongs to a pattern object, not each of its registrations.
    // Keep stable input offsets. An all-zero column can never enter the basis. Distinct
    // expansions with the same recipe source remain independent.
    private void removeDuplicateColumns(long[] table, List<? extends CraftPattern<?>> patterns) {
        for (int p = 1; p < patterns.size(); p++) {
            for (int i = 0; i < p; i++) {
                if (patterns.get(p) != patterns.get(i)) continue;
                for (int row = width; row < table.length; row += width) table[row + p + 1] = 0;
                break;
            }
        }
    }

    private <K> long[] root(PrimaryInputIndex<K> index, List<CraftPattern<K>> patterns, long[] stock,
            long amount, int extraRows) {
        long[] table = new long[(stock.length + 2 + extraRows) * width];
        for (int key = 0; key < stock.length; key++) {
            int row = (key + 2) * width;
            table[row + idColumn] = variables + key + 1;
            table[row] = key == 0 ? stock[key] - amount : stock[key];
            for (int p = index.patternStarts[key]; p < index.patternStarts[key + 1]; p++) {
                var pattern = patterns.get(p);
                int col = p + 1;
                table[col] = col;
                table[width + col] = pattern.executionCost();
                table[row + col] = pattern.outputAmount();
                int start = index.inputStarts[p];
                for (int i = 0; i < pattern.inputs().size(); i++) {
                    if ((i & 255) == 255) PlanningCancellation.check();
                    int cell = (index.inputKeys[start + i] + 2) * width + col;
                    table[cell] = Math.subtractExact(table[cell], pattern.inputs().get(i).amount());
                }
            }
        }
        for (int i = 0; i < extraRows; i++) {
            int row = (stock.length + 2 + i) * width;
            table[row + idColumn] = variables + stock.length + i + 1;
        }
        return table;
    }
}
