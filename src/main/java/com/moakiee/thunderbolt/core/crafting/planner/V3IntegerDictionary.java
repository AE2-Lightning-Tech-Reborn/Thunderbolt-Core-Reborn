package com.moakiee.thunderbolt.core.crafting.planner;

import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Budget;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.EnumMap;

/**
 * Integer minimization on a small, dual-feasible dictionary. Every pivot is exact.
 *
 * <p>Each node holds a dual-feasible dictionary. Except for the header and id columns,
 * all entries share one positive denominator. Row 0 names the nonbasic variables, row 1
 * is the cost, and each subsequent row is a basic variable expressed as a constant
 * (column 0) plus a linear combination of the nonbasic variables. The final column
 * names the basic variable. Pattern ids come first, then any auxiliary and slack variables.
 */
final class V3IntegerDictionary {
    enum Mode { COST, QUANTITY, EXACT, TAG_QUANTITY, TAG_RETRY, JOINT_QUANTITY }

    @FunctionalInterface
    interface CandidateValidator {
        boolean accept(long[] vector, long cost);
    }

    // Exact retries work on a flat objective. Separate cut generation, branching and
    // tie-breaking explicitly from the cost and maximum-quantity passes.
    enum Pass {
        PRIMARY, RETRY, CUTS, REVERSE, FRACTIONAL, DEMAND;

        boolean cut(int depth) {
            return switch (this) {
                case CUTS -> true;
                case REVERSE, DEMAND -> (depth + 1) % 2 == 0;
                case FRACTIONAL -> (depth + 1) % 4 == 0;
                default -> false;
            };
        }

        boolean demandFirst() {
            return this == CUTS || this == DEMAND;
        }
    }

    private static final int MAX_DEPTH = 48;
    private static final int MAX_THRESHOLDS = 6;
    private static final int BASE_WORK = 65_536;

    // Exact feasibility can also run the alternative tight-price basis.
    static int workLimit(Mode mode) {
        return workLimit(mode, BASE_WORK);
    }

    private static int workLimit(Mode mode, int limit) {
        return mode == Mode.EXACT ? limit + Math.min(limit / 2, Integer.MAX_VALUE - limit) : limit;
    }

    static int tableWork(long cells) {
        return (int) Math.min(Integer.MAX_VALUE, Java17Compat.ceilDiv(cells, 16));
    }

    private final Mode mode;
    private final int variables;
    private final int width;
    private final int idColumn;
    private Budget budget;
    private final long[][] tables = new long[MAX_DEPTH][];
    private final long[] counts;
    private long ceiling = Long.MAX_VALUE;
    private int retryReserve;
    private int remaining;
    private int allocation;
    private Pass pass = Pass.PRIMARY;
    private long lowerBound;
    private long threshold = Long.MAX_VALUE;
    private long deferred;
    private boolean adaptiveOptimal;
    private V3SolverProfile.Features features;
    private List<Search> searches;
    private EnumMap<Pass, RootBasis> rootBases;
    private CandidateValidator validator;
    private int validationWork;

    private V3IntegerDictionary(int width, int patterns, Budget budget, Mode mode, int workLimit) {
        this(width, patterns, budget, mode, workLimit, BASE_WORK);
    }

    private V3IntegerDictionary(int width, int patterns, Budget budget, Mode mode, int workLimit,
            int solverWorkLimit) {
        this.width = width;
        this.variables = width - 2;
        this.idColumn = width - 1;
        this.budget = budget;
        this.mode = mode;
        this.remaining = Math.min(workLimit(mode, solverWorkLimit), workLimit);
        this.counts = new long[patterns];
        this.allocation = remaining;
    }

    record Solution(long[] counts, long cost, long lowerBound, boolean optimal) {
        boolean hasVector() { return counts != null; }
    }

    static Solution minimize(long[] root, int width, int patterns, Budget budget, Mode mode, int workLimit) {
        return minimize(root, width, patterns, budget, mode, workLimit, BASE_WORK);
    }

    static Solution minimize(long[] root, int width, int patterns, Budget budget, Mode mode,
            int workLimit, int solverWorkLimit) {
        return minimize(root, width, patterns, budget, mode, workLimit, solverWorkLimit, null, 0);
    }

    static Solution minimizeValidated(long[] root, int width, int patterns, Budget budget,
            int workLimit, CandidateValidator validator, int validationWork) {
        return minimize(root, width, patterns, budget, Mode.COST, workLimit, BASE_WORK, validator, validationWork);
    }

    private static Solution minimize(long[] root, int width, int patterns, Budget budget, Mode mode,
            int workLimit, int solverWorkLimit, CandidateValidator validator, int validationWork) {
        var run = new V3IntegerDictionary(width, patterns, budget, mode, workLimit, solverWorkLimit);
        run.validator = validator;
        run.validationWork = Math.max(0, validationWork);
        V3SolverStatistics.model(root, width, patterns, mode, run.allocation);
        boolean optimal;
        try {
            // Quantity searches retain their threshold and reduced-cost algorithms.
            // Independent probes can still measure any individual resumable pass.
            boolean independentPass = !System.getProperty("thunderbolt.plannerV3.dictionaryPass", "").isEmpty();
            optimal = V3SearchScheduler.enabled() && (mode == Mode.COST || independentPass)
                    ? run.optimizeAdaptive(root) : run.optimize(root);
        } catch (ArithmeticException overflow) {
            // A large minor invalidates the proof but cannot affect a saved vector.
            optimal = false;
        }
        run.reportSearches();
        return run.solution(optimal);
    }

    private Solution solution(boolean optimal) {
        // A dual bound survives a cutoff even when no branch yielded an integer
        // vector. It can guide a fixed-quantity retry but cannot authorize output.
        if (ceiling == Long.MAX_VALUE)
            return !optimal && mode != Mode.COST && lowerBound > 0
                    ? new Solution(null, Long.MAX_VALUE, lowerBound, false) : null;
        return new Solution(counts, ceiling, optimal ? ceiling : lowerBound, optimal || lowerBound == ceiling);
    }

    /** All passes keep their own basis and stack, and share only valid bounds on this model. */
    private boolean optimizeAdaptive(long[] root) {
        var scheduler = new V3SearchScheduler(() -> Math.min(remaining, budget.remaining()),
                () -> adaptiveOptimal || ceiling != Long.MAX_VALUE && ceiling == lowerBound);
        addSearches(root, scheduler);
        scheduler.run();
        return adaptiveOptimal;
    }

    private void addSearches(long[] root, V3SearchScheduler scheduler) {
        searches = new ArrayList<>();
        rootBases = new EnumMap<>(Pass.class);
        features = V3SolverProfile.features(root, width, counts.length, mode);
        String only = System.getProperty("thunderbolt.plannerV3.dictionaryPass", "");
        if (!only.isEmpty() && !only.equals("MATERIAL")) Pass.valueOf(only);
        for (var strategy : Pass.values()) {
            if (only.isEmpty() || strategy.name().equals(only)) {
                var search = new Search(root, strategy);
                searches.add(search);
                scheduler.add(search);
            }
        }
    }

    private void reportSearches() {
        if (searches == null) return;
        for (var search : searches)
            V3SolverStatistics.report(new V3SolverStatistics.Observation(features, search.strategy.name(),
                    allocation, search.work, search.firstVectorWork, search.exhausted,
                    search.incomplete, search.bestCost, search.bound));
    }

    /** An admitted ordinary model can participate in a larger portfolio using the same counter. */
    static final class Cooperative {
        private final V3IntegerDictionary run;
        private final long[] root;

        Cooperative(long[] root, int width, int patterns, Budget budget,
                CandidateValidator validator, int validationWork) {
            this.root = root;
            int limit = budget.remaining();
            run = new V3IntegerDictionary(width, patterns, budget, Mode.COST, limit, limit);
            run.validator = validator;
            run.validationWork = Math.max(0, validationWork);
            V3SolverStatistics.model(root, width, patterns, Mode.COST, limit);
        }

        void addTo(V3SearchScheduler scheduler) { run.addSearches(root, scheduler); }
        void resume(Budget budget) {
            if (run.budget == budget) return;
            int work = run.searches == null ? 0 : run.searches.stream().mapToInt(search -> search.work).sum();
            run.budget = budget;
            run.remaining = budget.remaining();
            run.allocation = work + run.remaining;
        }
        Solution solution() { return run.solution(run.adaptiveOptimal); }
        long lowerBound() { return run.lowerBound; }
        boolean provenInfeasible() { return run.adaptiveOptimal && run.ceiling == Long.MAX_VALUE; }
        void incumbent(long[] vector, long cost) {
            if (cost >= run.ceiling) return;
            System.arraycopy(vector, 0, run.counts, 0, run.counts.length);
            run.ceiling = cost;
        }
        void report() { run.reportSearches(); }
    }

    private boolean spend(int work) {
        if (work > remaining || !budget.spend(work)) return false;
        remaining -= work;
        return true;
    }

    private boolean optimize(long[] root) {
        if (mode == Mode.TAG_QUANTITY || mode == Mode.TAG_RETRY) {
            // A different leaving row avoids repeating a long chain of tied bindings.
            if (mode == Mode.TAG_RETRY) pass = Pass.CUTS;
            return search(root, 1, 0);
        }
        if (mode == Mode.EXACT) return findExact(root);
        if (mode != Mode.COST) return minimizeGap(root);
        // Free bindings can hold the objective flat for many pivots. In wider cost
        // models reserve a fresh cost cut until we have a first integer solution.
        if (counts.length <= V3MaterialSearch.MAX_COST_PATTERNS) return search(root, 1, 0);
        if (!spend(tableWork(root.length))) return false;
        retryReserve = remaining / 4;
        if (search(root.clone(), 1, 0)) return true;
        if (ceiling != Long.MAX_VALUE || retryReserve == 0) return false;
        retryReserve = 0;
        return search(root, 1, 0);
    }

    // A fixed target needs only a zero-gap vector. Unused work carries forward.
    // First cut on demand, branch on reduced costs, then split the most fractional
    // batch. On a difficult order, reserve work for a priced level and the same
    // upward-first split used for maximum quantity. No altered target is needed.
    private boolean findExact(long[] root) {
        int retry = Math.max(0, remaining - BASE_WORK);
        remaining -= retry;
        int reserve = remaining * 2 / 3;
        remaining -= reserve;
        if (tryFixed(root, Pass.CUTS)) return true;
        int last = reserve / 4;
        remaining += reserve - last;
        if (tryFixed(root, Pass.REVERSE)) return true;
        remaining += last;
        if (retry == 0) {
            pass = Pass.FRACTIONAL;
        } else {
            if (tryFixed(root, Pass.FRACTIONAL)) return true;
            remaining += retry / 3;
            if (tryFixed(root, Pass.DEMAND)) return true;
            remaining += retry - retry / 3;
            if (tryPrices(root, remaining - retry / 4)) return true;
            pass = Pass.PRIMARY;
        }
        return search(root, 1, 0);
    }

    private boolean tryFixed(long[] root, Pass order) {
        if (!spend(tableWork(root.length))) return false;
        pass = order;
        try {
            return search(root.clone(), 1, 0) || ceiling == 0;
        } catch (ArithmeticException largeMinor) {
            // A different basis may fit in the same arithmetic and work budget.
            return ceiling == 0;
        }
    }

    // First try the smallest integral gap allowed by the relaxation. A branch
    // above that threshold contributes its own lower bound to the next pass.
    // Only a fully exhausted pass can prove that no smaller gap was possible.
    private boolean minimizeGap(long[] root) {
        int reserve = mode == Mode.JOINT_QUANTITY ? remaining / 2 : remaining / 3;
        remaining -= reserve;
        for (int pass = 0; pass < MAX_THRESHOLDS; pass++) {
            if (!spend(tableWork(root.length))) break;
            deferred = Long.MAX_VALUE;
            if (!search(root.clone(), 1, 0)) break;
            if (deferred >= ceiling) return true;
            lowerBound = threshold = deferred;
        }
        // Narrow objective levels may be expensive or infeasible. Use the rest
        // of the same budget for an unrestricted search with a different order.
        remaining += reserve;
        threshold = Long.MAX_VALUE;
        pass = Pass.RETRY;
        return search(root, 1, 0);
    }

    // Every pivot preserves nonnegative reduced costs. Its constant term remains a valid
    // lower bound even while a basic variable is negative. All pivot orders are bounded.
    private boolean search(long[] table, long scale, int depth) {
        // Charge by blocks of dictionary cells on each scan, including terminal nodes.
        int charge = tableWork(table.length);
        while (true) {
            if (ceiling == Long.MAX_VALUE && remaining - charge < retryReserve) return false;
            if (!spend(charge)) return false;
            long bound = Java17Compat.ceilDiv(table[width], scale);
            if (depth == 0) lowerBound = Math.max(lowerBound, bound);
            // A positive lower bound on the missing quantity excludes a complete order.
            if (bound >= ceiling || mode == Mode.EXACT && bound > 0) return true;
            if (bound > threshold) {
                deferred = Math.min(deferred, bound);
                return true;
            }
            int row = leavingRow(table);
            if (row < 0) break;
            int col = enteringColumn(table, row);
            if (col == 0) return true; // No increase of a nonbasic variable can remove this deficit.
            scale = pivot(table, row, col, scale);
        }

        if (depth == 0 && pass == Pass.PRIMARY && (mode == Mode.QUANTITY || mode == Mode.JOINT_QUANTITY))
            threshold = lowerBound;
        if (depth == 0 && pass == Pass.RETRY && mode == Mode.QUANTITY && lowerBound > 0
                && ceiling == Long.MAX_VALUE) {
            var levels = levels(table, scale, remaining / 2);
            while (lowerBound < Long.MAX_VALUE) {
                var result = levels.at(lowerBound);
                if (result == V3ReducedCostSearch.Result.UNKNOWN) break;
                if (result == V3ReducedCostSearch.Result.FOUND) {
                    ceiling = lowerBound;
                    return true;
                }
                lowerBound++;
            }
        }
        int split = retryReserve == 0 && table[width] % scale != 0 ? width : chooseSplit(table, scale);
        if (split == 0 && table[width] % scale != 0) split = width;
        if (split == 0) {
            Arrays.fill(counts, 0);
            for (int row = 2 * width; row < table.length; row += width) {
                int id = (int) table[row + idColumn];
                if (id <= counts.length) counts[id - 1] = table[row] / scale;
            }
            ceiling = table[width] / scale;
            return true;
        }
        if (depth == MAX_DEPTH) return false;
        int row = Math.abs(split);
        long fraction = table[row] % scale;
        // Every basic variable and the cost are integral in a whole-batch plan.
        // After a round of branches, cut a fractional batch row so ties cannot
        // move one batch at a time indefinitely. A fixed quantity has no objective
        // headroom, so cut earlier on the ordinary feasibility pass.
        // With auxiliary variables for primary demand, branch-only search
        // repeatedly shifts the same fractional batch between co-producers.
        if (useCut(depth, row)) {
            long[] child = child(table, depth);
            writeCut(table, child, row, scale, fraction);
            return search(child, scale, depth + 1);
        }
        for (int branch = 0; branch < 2; branch++) {
            if (table[width] / scale >= ceiling) return true;
            boolean up = (split > 0) == (branch == 0);
            long[] child = child(table, depth);
            writeBranch(table, child, row, scale, fraction, up);
            if (!search(child, scale, depth + 1)) return false;
        }
        return true;
    }

    private boolean useCut(int depth, int row) {
        boolean jointCost = mode == Mode.COST && variables > counts.length;
        return row == width || mode == Mode.TAG_QUANTITY || pass.cut(depth)
                || jointCost && (depth & 1) != 0 || depth > 0 && depth % variables == 0;
    }

    private void writeCut(long[] table, long[] child, int row, long scale, long fraction) {
        // Gomory cut. Every basic variable and the objective is integral. Negating
        // residues avoids overflow even when a signed coefficient is Long.MIN_VALUE.
        int extra = table.length;
        boolean reverse = mode == Mode.EXACT && variables > counts.length + 1 && fraction >= scale - fraction;
        child[extra] = reverse ? -fraction : fraction - scale;
        for (int j = 1; j <= variables; j++) {
            long residue = Math.floorMod(table[row + j], scale);
            child[extra + j] = reverse && residue != 0 ? scale - residue : residue;
        }
    }

    private void writeBranch(long[] table, long[] child, int row, long scale, long fraction, boolean up) {
        // Add either x - ceil(x*) >= 0 or floor(x*) - x >= 0 at the current basis.
        int extra = table.length;
        child[extra] = up ? fraction - scale : -fraction;
        for (int j = 1; j <= variables; j++)
            child[extra + j] = up ? table[row + j] : Math.negateExact(table[row + j]);
    }

    /** A paused scan owns all live dictionaries. It never restarts the root on a new quantum. */
    private final class Search implements V3SearchScheduler.Task {
        private final long[] root;
        private final Pass strategy;
        private final long[][] storage = new long[MAX_DEPTH][];
        private final Frame[] stack = new Frame[MAX_DEPTH + 1];
        private int depth;
        private boolean started;
        private boolean done;
        private boolean incomplete;
        private boolean exhausted;
        private int work;
        private int firstVectorWork = -1;
        private long bestCost = Long.MAX_VALUE;
        private long bound;

        Search(long[] root, Pass strategy) {
            this.root = root;
            this.strategy = strategy;
        }

        @Override public int minimumWork() {
            if (done || adaptiveOptimal || ceiling != Long.MAX_VALUE && ceiling == lowerBound) return 0;
            if (!started) return tableWork(root.length);
            var frame = stack[depth];
            if (frame.candidate != null) return validationWork;
            return frame.split != 0 ? 0 : tableWork(frame.table.length);
        }

        @Override public double prior(int spent) {
            return V3SolverProfile.weight(features, strategy.name(), spent, ceiling != Long.MAX_VALUE);
        }

        @Override public int weightGroup() { return 1; }

        @Override public V3SearchScheduler.Step advance(int quantum) {
            if (adaptiveOptimal || ceiling != Long.MAX_VALUE && ceiling == lowerBound) {
                done = true;
                return new V3SearchScheduler.Step(0, true, false);
            }
            pass = strategy;
            int before = remaining;
            long previousCeiling = ceiling, previousBound = lowerBound;
            try {
                // These pairs have identical root pivot rules. They advance the same
                // relaxation instead of paying for duplicate prefixes. Once feasible,
                // its basis stays immutable and each pass keeps its own branch stack.
                Pass rootOrder = switch (strategy) {
                    case RETRY -> Pass.PRIMARY;
                    case DEMAND -> Pass.CUTS;
                    default -> strategy;
                };
                var basis = rootBases.get(rootOrder);
                if (basis != null && basis.failed) {
                    incomplete = done = true;
                    return step(before, false);
                }
                if (!started) {
                    if (basis == null) {
                        if (!spend(tableWork(root.length))) return step(before, false);
                        basis = new RootBasis(root.clone(), 1);
                        rootBases.put(rootOrder, basis);
                    }
                    stack[0] = new Frame(basis.table, basis.scale);
                    started = true;
                } else if (depth == 0 && stack[0].split == 0 && stack[0].candidate == null) {
                    stack[0] = new Frame(basis.table, basis.scale);
                }
                while (!done) {
                    if (ceiling != Long.MAX_VALUE && ceiling == lowerBound) { done = true; break; }
                    var frame = stack[depth];
                    var table = frame.table;
                    if (frame.candidate != null) {
                        // Another continuation may have improved the shared incumbent
                        // while this vector was waiting for its physical replay.
                        if (frame.candidateCost >= ceiling) { pop(); continue; }
                        if (validationWork > 0 && (before - remaining >= quantum
                                || validationWork > remaining || validationWork > budget.remaining())) break;
                        if (validationWork > 0 && !spend(validationWork)) break;
                        if (validator.accept(frame.candidate, frame.candidateCost)) {
                            System.arraycopy(frame.candidate, 0, counts, 0, counts.length);
                            saveVector(frame.candidateCost, before);
                        } else {
                            // An integral balance can violate execution constraints omitted
                            // by this relaxation. It supplies no incumbent and leaves this
                            // pass incomplete. Other pivot orders may find another witness.
                            incomplete = true;
                        }
                        pop();
                        continue;
                    }
                    if (frame.split != 0) {
                        if (frame.nextChild == (frame.cut ? 1 : 2) || table[width] / frame.scale >= ceiling) {
                            pop();
                            continue;
                        }
                        boolean up = (frame.split > 0) == (frame.nextChild++ == 0);
                        long[] child = child(table, depth, storage);
                        int row = Math.abs(frame.split);
                        long fraction = table[row] % frame.scale;
                        if (frame.cut) writeCut(table, child, row, frame.scale, fraction);
                        else writeBranch(table, child, row, frame.scale, fraction, up);
                        stack[++depth] = new Frame(child, frame.scale);
                        continue;
                    }
                    int charge = tableWork(table.length);
                    if (before - remaining >= quantum || charge > remaining || charge > budget.remaining()) break;
                    if (!spend(charge)) break;
                    long bound = Java17Compat.ceilDiv(table[width], frame.scale);
                    if (depth == 0) {
                        this.bound = Math.max(this.bound, bound);
                        lowerBound = Math.max(lowerBound, bound);
                    }
                    if (bound >= ceiling || mode == Mode.EXACT && bound > 0) { pop(); continue; }
                    int row = leavingRow(table);
                    if (row >= 0) {
                        int col = enteringColumn(table, row);
                        if (col == 0) pop();
                        else {
                            frame.scale = pivot(table, row, col, frame.scale);
                            if (depth == 0) basis.scale = frame.scale;
                        }
                        continue;
                    }
                    int split = table[width] % frame.scale != 0 ? width : chooseSplit(table, frame.scale);
                    if (split == 0) {
                        var candidate = validator == null ? counts : new long[counts.length];
                        Arrays.fill(candidate, 0);
                        for (int r = 2 * width; r < table.length; r += width) {
                            int id = (int) table[r + idColumn];
                            if (id <= counts.length) candidate[id - 1] = table[r] / frame.scale;
                        }
                        long cost = table[width] / frame.scale;
                        if (validator == null) {
                            saveVector(cost, before);
                            pop();
                        } else {
                            frame.candidate = candidate;
                            frame.candidateCost = cost;
                        }
                    } else if (depth == MAX_DEPTH) {
                        incomplete = true;
                        pop();
                    } else {
                        frame.split = split;
                        frame.cut = useCut(depth, Math.abs(split));
                    }
                }
            } catch (ArithmeticException overflow) {
                // A partially pivoted basis cannot be resumed. Other passes and an
                // already saved integer vector remain valid.
                if (depth == 0) {
                    for (var basis : rootBases.values())
                        if (basis.table == stack[0].table) basis.failed = true;
                }
                incomplete = done = true;
            }
            return step(before, ceiling < previousCeiling || lowerBound > previousBound);
        }

        private void saveVector(long cost, int before) {
            ceiling = cost;
            bestCost = cost;
            if (firstVectorWork < 0) firstVectorWork = work + before - remaining;
        }

        private V3SearchScheduler.Step step(int before, boolean progress) {
            int charged = before - remaining;
            work += charged;
            return new V3SearchScheduler.Step(charged, done, progress);
        }

        private void pop() {
            stack[depth] = null;
            if (depth-- == 0) {
                depth = 0;
                done = true;
                if (!incomplete) exhausted = adaptiveOptimal = true;
            }
        }
    }

    private static final class RootBasis {
        final long[] table;
        long scale;
        boolean failed;

        RootBasis(long[] table, long scale) { this.table = table; this.scale = scale; }
    }

    private static final class Frame {
        final long[] table;
        long scale;
        int split;
        int nextChild;
        boolean cut;
        long[] candidate;
        long candidateCost;

        Frame(long[] table, long scale) { this.table = table; this.scale = scale; }
    }

    private V3ReducedCostSearch levels(long[] table, long scale, int reserve) {
        return new V3ReducedCostSearch(table, width, scale, counts,
                work -> work <= remaining - reserve && spend(work));
    }

    // A feasible fixed target has a flat zero-gap objective. Temporarily allow a
    // negative gap to expose the prices of the limiting resources. While the gap
    // is nonbasic decrease it to the next binding row, then keep it basic. Only
    // a vector with gap exactly zero and all original constraints can be accepted.
    private boolean tryPrices(long[] root, int reserve) {
        if (variables != counts.length + 1 || root[width] != 0
                || root[width + variables] != 1 || root[variables] != variables) return false;
        for (int j = 1; j < variables; j++) if (root[width + j] != 0) return false;
        int charge = tableWork(root.length);
        if (remaining - reserve < charge || !spend(charge)) return false;
        var table = root.clone();
        long scale = 1;
        boolean priced = false;
        try {
            while (remaining - reserve >= charge && spend(charge)) {
                int row = -1;
                for (int r = 2 * width; r < table.length; r += width) {
                    if (priced) {
                        if (table[r + idColumn] == variables || table[r] >= 0) continue;
                        if (row < 0 || table[r + idColumn] < table[row + idColumn]) row = r;
                    } else {
                        if (table[r + variables] <= 0) continue;
                        if (row < 0 || compareProducts(table[r], table[row + variables],
                                table[row], table[r + variables]) < 0) row = r;
                    }
                }
                if (row < 0) {
                    if (!priced || table[width] > 0) return false;
                    if (levels(table, scale, reserve).at(0) != V3ReducedCostSearch.Result.FOUND) return false;
                    ceiling = 0;
                    return true;
                }
                int col = enteringColumn(table, row);
                if (col == 0) return false;
                if (table[col] == variables) priced = true;
                scale = pivot(table, row, col, scale);
            }
        } catch (ArithmeticException overflow) {
            return false;
        }
        return false;
    }

    private int leavingRow(long[] table) {
        int row = -1;
        for (int r = 2 * width; r < table.length; r += width) {
            if (table[r] >= 0) continue;
            if (row < 0 || switch (pass) {
                case CUTS, DEMAND, FRACTIONAL -> table[r] < table[row];
                case REVERSE -> table[r + idColumn] > table[row + idColumn];
                default -> table[r + idColumn] < table[row + idColumn];
            }) row = r;
        }
        return row;
    }

    private int enteringColumn(long[] table, int row) {
        int col = 0;
        for (int j = 1; j <= variables; j++) {
            if (table[row + j] <= 0) continue;
            if (col == 0) {
                col = j;
                continue;
            }
            int cmp = compareProducts(table[width + j], table[row + col], table[width + col], table[row + j]);
            if (cmp < 0 || cmp == 0 && preferPivot(table, row, j, col)) col = j;
        }
        return col;
    }

    private boolean preferPivot(long[] table, int row, int candidate, int current) {
        if (pass == Pass.FRACTIONAL && table[row + candidate] != table[row + current])
            return table[row + candidate] > table[row + current];
        return pass == Pass.REVERSE || pass.demandFirst()
                ? table[candidate] > table[current] : table[candidate] < table[current];
    }

    // Exact signed 128-bit products. Only their low halves compare as unsigned.
    private static int compareProducts(long a, long b, long c, long d) {
        int high = Long.compare(Math.multiplyHigh(a, b), Math.multiplyHigh(c, d));
        return high == 0 ? Long.compareUnsigned(a * b, c * d) : high;
    }

    // Estimate the least objective increase per direction. Prefer a variable whose
    // cheaper branch is still costly and try that branch first. Floating point only
    // orders the search. A negative result requests the floor branch first.
    private int chooseSplit(long[] table, long scale) {
        int split = 0;
        double strongest = -1;
        for (int row = 2 * width; row < table.length; row += width) {
            if (table[row + idColumn] > counts.length) continue;
            long fraction = table[row] % scale;
            if (fraction == 0) continue;
            if (pass.demandFirst() || pass == Pass.FRACTIONAL) {
                long rank = pass.demandFirst() ? counts.length + 1 - table[row + idColumn]
                        : Math.min(fraction, scale - fraction);
                if (rank > strongest) {
                    strongest = rank;
                    split = fraction < scale - fraction ? row : -row;
                }
                continue;
            }
            double down = Double.POSITIVE_INFINITY, up = Double.POSITIVE_INFINITY;
            for (int j = 1; j <= variables; j++) {
                long a = table[row + j];
                if (a > 0) up = Math.min(up, (double) table[width + j] / a);
                if (a < 0) down = Math.min(down, -(double) table[width + j] / a);
            }
            down *= fraction;
            up *= scale - fraction;
            double score = Math.min(up, down) + 0.1 * Math.max(up, down);
            if (pass == Pass.RETRY) {
                // The input index starts at the target. Joint outputs benefit from
                // settling demand first, ordinary routes from settling supply first.
                long id = table[row + idColumn];
                score = mode == Mode.JOINT_QUANTITY ? counts.length + 1 - id : id;
            }
            if (score > strongest) {
                strongest = score;
                boolean preferUp = pass == Pass.PRIMARY && mode != Mode.COST;
                boolean roundUp = pass == Pass.REVERSE ? fraction < scale - fraction
                        : preferUp || up < down || up == down && fraction >= scale - fraction;
                split = roundUp ? row : -row;
            }
        }
        return split;
    }

    // Siblings share storage. Every additional constraint introduces one integral slack.
    private long[] child(long[] table, int depth) {
        return child(table, depth, tables);
    }

    private long[] child(long[] table, int depth, long[][] storage) {
        long[] next = storage[depth];
        if (next == null) next = storage[depth] = new long[table.length + width];
        System.arraycopy(table, 0, next, 0, table.length);
        next[table.length + idColumn] = variables + table.length / width - 1;
        return next;
    }

    // A determinant can exceed 64 bits even when its exact quotient fits the dictionary.
    private static long pivotCell(long a, long b, long c, long d, long divisor) {
        try {
            long numerator = Math.subtractExact(Math.multiplyExact(a, b), Math.multiplyExact(c, d));
            if (numerator % divisor == 0) return numerator / divisor;
        } catch (ArithmeticException intermediateOverflow) {
            var exact = BigInteger.valueOf(a).multiply(BigInteger.valueOf(b))
                    .subtract(BigInteger.valueOf(c).multiply(BigInteger.valueOf(d)))
                    .divideAndRemainder(BigInteger.valueOf(divisor));
            if (exact[1].signum() == 0) return exact[0].longValueExact();
        }
        throw new ArithmeticException("Non-integral pivot");
    }

    // Fraction-free dictionary pivot. The new common denominator is the positive
    // pivot numerator. Every other non-pivot cell is a minor divided by the old scale.
    private long pivot(long[] table, int row, int col, long scale) {
        long pivot = table[row + col];
        for (int r = width; r < table.length; r += width) {
            if (r == row) continue;
            long factor = table[r + col];
            if (factor == 0 && pivot == scale) continue;
            for (int j = 0; j <= variables; j++) {
                if (j == col) continue;
                table[r + j] = pivotCell(table[r + j], pivot, table[row + j], factor, scale);
            }
        }
        for (int j = 0; j <= variables; j++) {
            if (j != col) table[row + j] = Math.negateExact(table[row + j]);
        }
        table[row + col] = scale;
        long basic = table[row + idColumn];
        table[row + idColumn] = table[col];
        table[col] = basic;
        return pivot;
    }
}
