package com.moakiee.thunderbolt.core.crafting.planner;

import com.moakiee.thunderbolt.core.crafting.planner.flow.BoundedIntegerLinearSolver;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** Shared work limits, cancellation-aware counters and diagnostics for one planning calculation. */
final class PlannerWork {
    private PlannerWork() {}

    /**
     * Default hot-node threshold. It does not truncate search: after this many visits the node merely
     * switches from its immutable capacity order to current-pool re-ranking. Normal graphs are resolved
     * by the linear backbone or recover via a handful of backtracks, never approaching this threshold.
     */
    static final int DEFAULT_VISIT_CAP = 256;

    /**
     * Whole-graph preprocessing guard. Optional exact/local stages have their own smaller budgets,
     * but even linear normalization becomes disruptive on a deliberately enormous reachable graph.
     * Exceeding this bound reports the requested key as missing (Policy A), never feasible.
     */
    static final int MAX_REACHABLE_PLANNING_WORK = Math.min(
            Integer.MAX_VALUE - 1,
            Math.max(4_096,
                    Integer.getInteger("thunderbolt.maxReachablePlanningWork", 65_536)));

    /**
     * Upper guard for the graph-scaled {@code O(E log E)} default search budget. Unless set
     * explicitly it buys a few whole-graph retries at the admitted graph size (262,144 at the
     * default graph guard), so raising only the graph guard does not silently disable retries.
     */
    static final int DEFAULT_SEARCH_WORK_BUDGET = Math.max(4_096, Integer.getInteger(
            "thunderbolt.maxCraftSearchWork",
            (int) Math.min(Integer.MAX_VALUE - 1, 4L * MAX_REACHABLE_PLANNING_WORK)));

    private static final int MIN_SEARCH_WORK_BUDGET = 4_096;
    private static final int FALLBACK_WORK_PER_REACHABLE_UNIT = 64;
    private static final int MAX_FALLBACK_WORK_BUDGET = 262_144;
    /** Dense exact solving is optional; keep its worst case below the ordinary fallback cost. */
    static final long MAX_LOW_WIDTH_TABLEAU_CELLS = Math.max(
            1_024L,
            Long.getLong("thunderbolt.maxLowWidthTableauCells", 16_384L));
    static final long MAX_LOW_WIDTH_CELL_WORK = Math.max(
            MAX_LOW_WIDTH_TABLEAU_CELLS,
            Long.getLong("thunderbolt.maxLowWidthCellWork", 2_097_152L));
    /** SCC membership is expanded once, so this linear schedule pass can cover the reachable graph. */
    static final long MAX_BYPRODUCT_SCHEDULE_WORK = Math.max(
            1_024L,
            Long.getLong("thunderbolt.maxByproductScheduleWork", (long) MAX_REACHABLE_PLANNING_WORK));
    /**
     * Maximum number of alternate orientations tried for conversion and stock-backed cycle cuts.
     * Each orientation may retain one priority root per SCC; the fixed attempt bound prevents
     * enumerating the Cartesian product of all component directions.
     */
    static final int MAX_CONVERSION_ORIENTATION_RETRIES = 16;
    static final int MAX_MISSING_REFINEMENT_PROBES = 24;

    /**
     * Stack-overflow safety net for the bounded fallback search. {@code obtain} recurses once per
     * crafting edge along a single root-to-leaf path ({@code obtain → fire → obtain}), so its stack depth
     * equals the depth of the (acyclic) recipe DAG. The clean linear backbone ({@link LinearPass}) is
     * fully iterative and resolves every feasible, non-contended request without recursing — the
     * recursion is entered only when that backbone reports infeasible or hits contention. To keep a
     * pathologically deep recipe chain from overflowing the calculating thread's stack, descent past this
     * many levels degrades only that branch to "missing" (Policy A), allowing its parent to try another
     * route. 256 levels (~512 stack frames with the paired {@code fire}) is far
     * deeper than any real Minecraft recipe chain yet safe on a default thread stack; overridable via
     * {@code -Dthunderbolt.maxCraftDepth} for unusual {@code -Xss} setups.
     */
    static final int MAX_OBTAIN_DEPTH =
            Math.max(16, Integer.getInteger("thunderbolt.maxCraftDepth", 256));

    static int bigTemplateSearchBudget() {
        return Math.min(20_000_000, Math.max(MIN_SEARCH_WORK_BUDGET,
                Integer.getInteger("thunderbolt.maxBigTemplateSearchWork", 20_000_000)));
    }

    /**
     * The first planner run remains the ordinary linear/integer path. A bounded conversion-cut retry
     * is charged by the whole reachable graph size, keeping total work near {@code O(E log E)}.
     */
    static <K> int scaledSearchWorkBudget(CraftGraph<K> graph, K target) {
        return scaledSearchWorkBudget(reachableWorkEstimate(graph, target));
    }

    static int scaledSearchWorkBudget(int work) {
        int log = 32 - Integer.numberOfLeadingZeros(Math.max(1, work));
        long scaled = (long) work * (log + 4L);
        return (int) Math.min(
                DEFAULT_SEARCH_WORK_BUDGET,
                Math.max(MIN_SEARCH_WORK_BUDGET, scaled));
    }

    static int fallbackWorkBudget(int reachableWork) {
        long scaled = (long) Math.max(1, reachableWork) * FALLBACK_WORK_PER_REACHABLE_UNIT;
        return (int) Math.min(MAX_FALLBACK_WORK_BUDGET, Math.max(64L, scaled));
    }

    static <K> int reachableWorkEstimate(CraftGraph<K> graph, K target) {
        return reachableWorkEstimate(graph, target, null);
    }

    /** The admission BFS can also supply the objective's shortest primary-input distances. */
    private static <K> int reachableWorkEstimate(CraftGraph<K> graph, K target, Map<K, Integer> distances) {
        return reachableWorkEstimate(graph, target, distances, null);
    }

    private static <K> int reachableWorkEstimate(CraftGraph<K> graph, K target,
            Map<K, Integer> distances, int[] sizes) {
        PlanningCancellation.check();
        Set<K> seen = distances == null ? new HashSet<>() : null;
        Deque<K> queue = new ArrayDeque<>();
        if (distances == null) seen.add(target);
        else distances.put(target, 0);
        queue.add(target);
        long work = 0L;
        while (!queue.isEmpty()) {
            PlanningCancellation.check();
            K key = queue.removeFirst();
            Integer nextDistance = distances == null ? null : distances.get(key) + 1;
            work++;
            if (work > MAX_REACHABLE_PLANNING_WORK) {
                return MAX_REACHABLE_PLANNING_WORK + 1;
            }
            List<CraftPattern<K>> patterns = graph.patternsFor(key);
            for (int p = 0; p < patterns.size(); p++) {
                CraftPattern<K> pattern = patterns.get(p);
                if (sizes != null) sizes[0]++;
                work++;
                if (work > MAX_REACHABLE_PLANNING_WORK) {
                    return MAX_REACHABLE_PLANNING_WORK + 1;
                }
                List<CraftInput<K>> inputs = pattern.inputs();
                if (sizes != null) {
                    sizes[1] += inputs.size();
                    sizes[2] += pattern.byproducts().size();
                }
                for (int slot = 0; slot < inputs.size(); slot++) {
                    CraftInput<K> input = inputs.get(slot);
                    work++;
                    if (work > MAX_REACHABLE_PLANNING_WORK) {
                        return MAX_REACHABLE_PLANNING_WORK + 1;
                    }
                    if (distances == null ? seen.add(input.key())
                            : distances.putIfAbsent(input.key(), nextDistance) == null) {
                        queue.addLast(input.key());
                    }
                }
                int byproductSize = pattern.byproducts().size();
                if (byproductSize > 0) {
                    work += byproductSize;
                    if (work > MAX_REACHABLE_PLANNING_WORK) {
                        return MAX_REACHABLE_PLANNING_WORK + 1;
                    }
                }
            }
        }
        return Math.max(1, (int) work);
    }

    /** Mutable counters shared by all cut-orientation runs; frozen without extra graph work. */
    static final class DiagnosticsCollector {
        final int reachableWorkEstimate;
        private final int configuredSearchBudget;
        private final int configuredResolutionBudget;
        private final int configuredFallbackBudget;
        private int reachableItems;
        private int reachablePatterns;
        private int inputEdges;
        private int contendedOutputs;
        private int cycleCuts;
        private boolean seedOrdered;
        private int planRuns;
        private int compiledOrientations;
        private int reusedCompilations;
        private int hotNodeVisits;
        private int dynamicCapacityEvaluations;
        private int equivalentRoutesPruned;
        private int failureMemoHits;
        private int frontierPeak;
        private int separatorWidthPeak;
        private int lowWidthAttempts;
        private int lowWidthSolved;
        private int lowWidthInfeasible;
        private int lowWidthCutoffs;
        private int lowWidthIntegerNodes;
        int missingRefinementProbes;
        int missingRefinementImprovements;
        long missingRefinementNanos;
        private boolean searchCutoff;
        private int consumedResolutionBudget;
        private boolean resolutionCutoff;
        private int consumedFallbackBudget;
        private boolean fallbackCutoff;
        long graphCompileNanos;
        private long linearPassNanos;
        private long searchNanos;
        final SharedCounterBudget sharedResolutionWorkBudget;
        final SharedCounterBudget sharedFallbackWorkBudget;

        DiagnosticsCollector(
                int reachableWorkEstimate,
                int configuredSearchBudget,
                PlannerSession<?> session) {
            this.reachableWorkEstimate = reachableWorkEstimate;
            this.configuredSearchBudget = Math.max(1, configuredSearchBudget);
            this.configuredResolutionBudget = fallbackWorkBudget(reachableWorkEstimate);
            this.configuredFallbackBudget = fallbackWorkBudget(reachableWorkEstimate);
            this.sharedResolutionWorkBudget = session.resolutionWorkBudget;
            this.sharedFallbackWorkBudget = session.fallbackWorkBudget;
        }

        int fallbackBudgetLimit() {
            return configuredFallbackBudget;
        }

        void recordCompilation(PreparedGraph<?> prepared, long nanos) {
            compiledOrientations = increment(compiledOrientations);
            graphCompileNanos = addNanos(graphCompileNanos, nanos);
            recordShape(prepared);
        }

        // Reusing the orientation preserves its alternatives and cuts. A later quantity
        // probe must see the same topology, while compile work is charged only once.
        private void recordShape(PreparedGraph<?> prepared) {
            reachableItems = Math.max(reachableItems, prepared.items.size());
            reachablePatterns = Math.max(reachablePatterns, prepared.patternCount);
            inputEdges = Math.max(inputEdges, prepared.inputCount);
            contendedOutputs = Math.max(contendedOutputs, prepared.contendedOutputCount);
            cycleCuts = Math.max(cycleCuts, prepared.cutOutputs.size());
            seedOrdered |= prepared.seedOrdered;
        }

        void recordPrimaryCompilation(FeasibleConsumptionOptimizer.PrimaryResult<?> primary) {
            compiledOrientations = increment(compiledOrientations);
            planRuns = increment(planRuns);
            reachableItems = Math.max(reachableItems, primary.keys());
            reachablePatterns = Math.max(reachablePatterns, primary.patterns());
            inputEdges = Math.max(inputEdges, primary.inputs());
            contendedOutputs = Math.max(contendedOutputs, primary.choices());
        }

        void recordRegionalWork(PlanningDiagnostics regional) {
            planRuns = add(planRuns, regional.planRuns());
            compiledOrientations = add(compiledOrientations, regional.compiledOrientations());
            reusedCompilations = add(reusedCompilations, regional.reusedCompilations());
            lowWidthAttempts = add(lowWidthAttempts, regional.lowWidthAttempts());
            lowWidthSolved = add(lowWidthSolved, regional.lowWidthSolved());
            lowWidthInfeasible = add(lowWidthInfeasible, regional.lowWidthInfeasible());
            lowWidthCutoffs = add(lowWidthCutoffs, regional.lowWidthCutoffs());
            lowWidthIntegerNodes = add(lowWidthIntegerNodes, regional.lowWidthIntegerNodes());
            separatorWidthPeak = Math.max(separatorWidthPeak, regional.separatorWidthPeak());
            consumedResolutionBudget = add(consumedResolutionBudget, regional.consumedResolutionBudget());
            consumedFallbackBudget = add(consumedFallbackBudget, regional.consumedFallbackBudget());
            resolutionCutoff |= regional.resolutionCutoff();
            fallbackCutoff |= regional.fallbackCutoff();
        }

        void recordCompilationReuse(PreparedGraph<?> prepared) {
            reusedCompilations = increment(reusedCompilations);
            recordShape(prepared);
        }

        private void recordDeterministicOrdinaryDag(
                PrimaryInputIndex.DeterministicOrdinaryDag<?> dag, boolean reused, long linearNanos) {
            planRuns = increment(planRuns);
            if (reused) {
                reusedCompilations = increment(reusedCompilations);
            } else {
                compiledOrientations = increment(compiledOrientations);
            }
            reachableItems = Math.max(reachableItems, dag.keys.length);
            reachablePatterns = Math.max(reachablePatterns, dag.patternCount());
            inputEdges = Math.max(inputEdges, dag.inputCount);
            linearPassNanos = addNanos(linearPassNanos, linearNanos);
        }

        void recordPlanRun() {
            planRuns = increment(planRuns);
        }

        void recordHotNodeVisit() {
            hotNodeVisits = increment(hotNodeVisits);
        }

        void recordDynamicCapacityEvaluation() {
            dynamicCapacityEvaluations = increment(dynamicCapacityEvaluations);
        }

        void recordEquivalentRoutesPruned(int count) {
            if (count > 0) equivalentRoutesPruned = add(equivalentRoutesPruned, count);
        }

        void recordFailureMemoHit() {
            failureMemoHits = increment(failureMemoHits);
        }

        void recordFrontierSize(int size) {
            frontierPeak = Math.max(frontierPeak, size);
        }

        void recordSeparatorWidth(int width) {
            separatorWidthPeak = Math.max(separatorWidthPeak, Math.max(0, width));
        }

        void recordLowWidthAttempt() {
            lowWidthAttempts = increment(lowWidthAttempts);
        }

        void recordLowWidthResult(
                BoundedIntegerLinearSolver.Status status, int integerNodes) {
            lowWidthIntegerNodes = add(lowWidthIntegerNodes, Math.max(0, integerNodes));
            switch (status) {
                case SOLVED -> lowWidthSolved = increment(lowWidthSolved);
                case INFEASIBLE -> lowWidthInfeasible = increment(lowWidthInfeasible);
                case BUDGET_EXHAUSTED -> lowWidthCutoffs = increment(lowWidthCutoffs);
                default -> {
                    // Unsupported/overflow/internal results simply retain the ordinary fallback.
                }
            }
        }

        void recordLowWidthCapacityProof() {
            lowWidthInfeasible = increment(lowWidthInfeasible);
        }

        void recordSearchCutoff() {
            searchCutoff = true;
        }

        boolean tryConsumeResolutionWork() {
            if (consumedResolutionBudget >= configuredResolutionBudget
                    || !sharedResolutionWorkBudget.tryConsume(1)) {
                resolutionCutoff = true;
                return false;
            }
            consumedResolutionBudget = increment(consumedResolutionBudget);
            return true;
        }

        boolean resolutionExhausted() {
            return resolutionCutoff;
        }

        private void recordFallbackWork() {
            consumedFallbackBudget = increment(consumedFallbackBudget);
        }

        private void recordFallbackCutoff() {
            fallbackCutoff = true;
        }

        void addLinearPassNanos(long nanos) {
            linearPassNanos = addNanos(linearPassNanos, nanos);
        }

        void addSearchNanos(long nanos) {
            searchNanos = addNanos(searchNanos, nanos);
        }

        PlanningDiagnostics finish(long started, SearchBudget budget) {
            int consumed = budget == null ? 0 : budget.consumed();
            return new PlanningDiagnostics(
                    reachableWorkEstimate,
                    reachableItems,
                    reachablePatterns,
                    inputEdges,
                    contendedOutputs,
                    cycleCuts,
                    seedOrdered,
                    configuredSearchBudget,
                    consumed,
                    configuredResolutionBudget,
                    consumedResolutionBudget,
                    configuredFallbackBudget,
                    consumedFallbackBudget,
                    planRuns,
                    compiledOrientations,
                    reusedCompilations,
                    hotNodeVisits,
                    dynamicCapacityEvaluations,
                    equivalentRoutesPruned,
                    failureMemoHits,
                    frontierPeak,
                    searchCutoff,
                    resolutionCutoff,
                    fallbackCutoff,
                    graphCompileNanos,
                    linearPassNanos,
                    searchNanos,
                    Math.max(0L, System.nanoTime() - started),
                    separatorWidthPeak,
                    lowWidthAttempts,
                    lowWidthSolved,
                    lowWidthInfeasible,
                    lowWidthCutoffs,
                    lowWidthIntegerNodes,
                    missingRefinementProbes,
                    missingRefinementImprovements,
                    missingRefinementNanos);
        }

        private static int increment(int value) {
            return value == Integer.MAX_VALUE ? value : value + 1;
        }

        private static int add(int left, int right) {
            return left > Integer.MAX_VALUE - right ? Integer.MAX_VALUE : left + right;
        }

        private static long addNanos(long left, long right) {
            long nonNegativeRight = Math.max(0L, right);
            return left > Long.MAX_VALUE - nonNegativeRight
                    ? Long.MAX_VALUE
                    : left + nonNegativeRight;
        }
    }

    /**
     * Monotonic plan-wide alternative-search guard. Once a request is denied, callers stop exploring
     * alternatives and finish the current plan through a deterministic capacity-first route.
     */
    static final class SearchBudget {
        final int initial;
        private final int sharedAtStart;
        int remaining;
        private final SharedCounterBudget shared;
        private final DiagnosticsCollector diagnostics;
        boolean exhausted;

        SearchBudget(
                int work,
                SharedCounterBudget shared,
                DiagnosticsCollector diagnostics) {
            this.initial = Math.max(1, work);
            this.remaining = initial;
            this.shared = shared;
            this.sharedAtStart = shared.remaining;
            this.diagnostics = diagnostics;
        }

        boolean tryConsume() {
            if (remaining > 0 && shared.tryConsumeOne()) {
                remaining--;
                return true;
            }
            return markExhausted();
        }

        boolean tryConsume(int work) {
            int requested = Math.max(1, work);
            if (remaining < requested || !shared.tryConsume(requested)) {
                return markExhausted();
            }
            remaining -= requested;
            return true;
        }

        private boolean markExhausted() {
            PlanningCancellation.check();
            if (!exhausted) {
                exhausted = true;
                diagnostics.recordSearchCutoff();
            }
            return false;
        }

        boolean exhausted() {
            return exhausted;
        }

        int consumed() {
            return Math.min(initial, sharedAtStart - shared.remaining);
        }
    }

    /** Monotonic counter shared by every quantity probe in one planning session. */
    static final class SharedCounterBudget {
        private static final int CANCEL_CHECK_STRIDE = 64;
        final int initial;
        int remaining;
        private int nextCheck;

        SharedCounterBudget(int work) {
            initial = Math.max(1, work);
            remaining = initial;
            nextCheck = remaining;
        }

        /** Limit every nested consumer, including allocators holding this same counter. */
        <T> T withLimit(int allowance, Supplier<T> action) {
            if (allowance >= remaining) return action.get();
            int held = remaining - Math.max(0, allowance);
            remaining -= held;
            try {
                return action.get();
            } finally {
                remaining += held;
                // A smaller counter may have moved the cancellation threshold below the reserve.
                nextCheck = remaining;
            }
        }

        boolean tryConsumeOne() {
            int r = remaining;
            if (r <= nextCheck) return slowConsumeOne(r);
            remaining = r - 1;
            return true;
        }

        private boolean slowConsumeOne(int r) {
            PlanningCancellation.check();
            if (r <= 0) return false;
            nextCheck = Math.max(0, r - CANCEL_CHECK_STRIDE);
            remaining = r - 1;
            return true;
        }

        boolean tryConsume(int work) {
            if (work <= 1) return tryConsumeOne();
            return tryConsumeMany(work);
        }

        private boolean tryConsumeMany(int work) {
            PlanningCancellation.check();
            if (remaining < work) return false;
            remaining -= work;
            if (nextCheck > remaining) nextCheck = remaining;
            return true;
        }
    }

    /** Bounds the deterministic tail after alternative search has stopped. */
    static final class FallbackBudget {
        private int remaining;
        private final SharedCounterBudget shared;
        private final DiagnosticsCollector diagnostics;

        FallbackBudget(
                int work,
                SharedCounterBudget shared,
                DiagnosticsCollector diagnostics) {
            this.remaining = Math.max(1, work);
            this.shared = shared;
            this.diagnostics = diagnostics;
        }

        boolean tryConsume() {
            if (remaining > 0 && shared.tryConsumeOne()) {
                remaining--;
                diagnostics.recordFallbackWork();
                return true;
            }
            PlanningCancellation.check();
            diagnostics.recordFallbackCutoff();
            return false;
        }
    }
}
