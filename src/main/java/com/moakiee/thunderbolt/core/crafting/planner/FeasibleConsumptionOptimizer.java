package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.common.collect.Maps;
import com.moakiee.thunderbolt.core.crafting.planner.feedback.UnorderedByproductSafety;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.IntPredicate;

/**
 * Optional improvement of a certified plan. Prefer fewer executions using ordinary snapshot
 * stock; at equal executions, reduce stock/loss without increasing any material's draw.
 *
 * <p>Fireability and dual cost bounds prune probes. The first policy uses the reachable graph;
 * local withdrawals stay inside incumbent materials. Every replacement requires certification.
 */
final class FeasibleConsumptionOptimizer {
    static final int MAX_PROBES = 32;
    // Retain the Forge JVM override; use the upstream allowance by default.
    static final long MAX_NANOS = Math.max(1_000_000L,
            Long.getLong("thunderbolt.maxConsumptionOptimizationNanos", 2_800_000_000L));
    static final long EXPORT_RESERVE_NANOS = 50_000_000L;
    /**
     * Elapsed time without at least 1% fewer executions; 0 disables the stall cutoff.
     */
    static final long STALL_NANOS = Math.max(0L, Long.getLong("thunderbolt.feasibleOptimizationStallMs", 500L))
            * 1_000_000L;
    static final int MIN_GAIN_PERCENT = 1;
    /** Cheapest fireable alternatives kept per key the incumbent touches. */
    static final int REGION_ALTERNATIVES = 8;
    static final int MAX_REGION_PATTERNS = 2048;
    /** Stock price rounds for the whole-graph policy proposal. */
    static final int POLICY_ROUNDS = 6;
    /** Largest set of same-item producers withdrawn together. */
    static final int MAX_WITHDRAWN = 4;
    /** Larger graphs retain their existing probe allocation and local-search behavior. */
    private static final int MAX_MIXED_PATTERNS = 16;
    /** Bound the extra stock projection and the per-output scans of each joint recipe. */
    private static final int MAX_JOINT_PATTERNS = 256;
    private static final int MAX_JOINT_KEYS = 512;
    private static final int MAX_JOINT_SLOT_VISITS = 4096;

    // Evaluation-only trace.
    static final boolean TRACE = Boolean.getBoolean("thunderbolt.feasibleOptimizationTrace");
    static final ThreadLocal<String> LAST_TRACE = new ThreadLocal<>();

    record Result<K>(CraftPlan<K> plan, int probes, int improvements, int pruned) {}

    /** A null order leaves the rank fallback's DAG check at its original call site. */
    private record Policy<K>(Map<K, List<CraftPattern<K>>> selected, List<K> order) {}

    private FeasibleConsumptionOptimizer() {}

    /** Ordinary candidates are optional; all quantity probes of a calculation share these limits. */
    static final long PRIMARY_MAX_NANOS = 150_000_000L;
    private static final long LARGE_PRIMARY_MAX_NANOS = 500_000_000L;
    static final int PRIMARY_MAX_WORK = 1_048_576;
    private static final int PRIMARY_MAX_SCAN_ROWS = 4_194_304;
    static final int PRIMARY_MIN_GRAPH_WORK = 4_096;
    static final int PRIMARY_MAX_REGION_WORK = 32_768;

    static long primaryNanos(int reachableWork) {
        return Math.min(LARGE_PRIMARY_MAX_NANOS,
                Math.max(PRIMARY_MAX_NANOS, reachableWork * 1_500L));
    }

    record PrimaryResult<K>(CraftPlan<K> plan, CraftGraph<K> graph,
            int keys, int patterns, int inputs, int choices, boolean directStock) {
        PrimaryResult<K> withPlan(CraftPlan<K> candidate) {
            return new PrimaryResult<>(candidate, graph, keys, patterns, inputs, choices, false);
        }
    }

    /**
     * A cheap ordinary witness before compiling the full feedback graph. The pricing model uses
     * primary outputs only: a free byproduct is a valid dual relaxation, never a promised input.
     * Each proposed DAG is counted exactly against the original inventory and certified before use.
     * The normal planner still handles stateful recipes, mixed allocations and rejected proposals.
     */
    static <K> PrimaryResult<K> primaryPlan(CraftGraph<K> graph, K target, long amount,
            IndexCache<K> cache, IntPredicate spendWork) {
        if (amount <= 0 || amount >= Sat.SAT) return null;
        var empty = new CraftPlan<K>(true, true, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, false);
        var state = new Search<K>(graph, target, amount, empty, 0, ignored -> null, cache, spendWork, null);
        state.primaryWork = true;
        CraftPlan<K> best = null;
        boolean directStock = false;
        var union = new HashMap<K, List<CraftPattern<K>>>();
        try {
            state.index = cache.get(graph, target);
            if (state.index == null) return null;
            state.propagateStock();
            long netDemand = Math.max(1L, amount - graph.stock(target));
            for (int phase = 0; phase < 3; phase++) {
                int stockMode = phase;
                if (phase != 0) {
                    // Repricing may expose another scarce intermediate on every round. Keep a
                    // raw-stock-only and a source-only policy as bounded alternatives; exact replay
                    // still draws any useful real inventory, including partially stocked items.
                    var limited = new IntBuf();
                    for (int key = 0; key < state.limits.length; key++) {
                        if ((key & 255) == 0) PlanningCancellation.check();
                        state.limits[key] = graph.stock(state.index.keys.get(key));
                        if (stockMode == 2 || stockMode == 1
                                && state.index.producerStart[key] != state.index.producerStart[key + 1]) state.limits[key] = 0;
                        if (state.limits[key] > 0) limited.add(key);
                    }
                    state.limited = limited.toArray();
                    state.global = state.propagate(state.index.fullTopology().patterns(), true);
                }
                for (boolean cap : new boolean[] {false, true}) {
                    // Spend the second heuristic on requests whose current witness actually
                    // fires an oversized batch. This is candidate selection, not an optimality proof.
                    if (cap && (best == null || best.firings().keySet().stream()
                            .allMatch(p -> p.outputAmount() <= netDemand))) continue;
                    state.policyCap = cap ? netDemand : Double.POSITIVE_INFINITY;
                    double[] price = new double[state.index.keys.size()];
                    var policyCache = state.newPolicyCache();
                    var raised = new IntBuf();
                    boolean finiteRaise = true;
                    int rounds = POLICY_ROUNDS;
                    for (int round = 0; round < rounds; round++) {
                        PlanningCancellation.check();
                        var policy = state.policy(price, policyCache, round == 0 ? null : raised, finiteRaise);
                        if (policy == null) break;
                        var selected = policy.selected();
                        var order = policy.order() == null ? dagOrder(selected) : policy.order();
                        if (order.isEmpty()) break;
                        state.chargePrimary(order.size() + selected.size());
                        for (var entry : selected.entrySet()) {
                            var routes = union.computeIfAbsent(entry.getKey(), ignored -> new ArrayList<>());
                            for (var pattern : entry.getValue()) if (!routes.contains(pattern)) routes.add(pattern);
                        }
                        var fixed = ConservativeReplenishment.compileIgnoringByproducts(graph, order, selected);
                        var proposal = fixed == null ? null : fixed.plan(target, amount, Map.of());
                        if (proposal == null) break;
                        if (proposal.feasible()) {
                            proposal = UnorderedByproductSafety.protect(graph, proposal, target, amount);
                            if (proposal.feasible() && (best == null || improves(best, proposal))) {
                                best = proposal;
                                directStock = phase == 0 && round == 0;
                            }
                            break;
                        }
                        finiteRaise = state.raise(price, proposal.missing().keySet(), round, raised);
                        if (raised.size == 0) break;
                    }
                }
                if (best != null || phase == 0 && state.limited.length == 0) break;
            }
        } catch (PrimaryWorkLimit | PlanningCancellation.OptionalWorkLimit exhausted) {
            // A completed witness survives optional exhaustion; external cancellation propagates.
        }
        if (state.index == null || best == null && union.values().stream().noneMatch(routes -> routes.size() > 1))
            return null; // A rejected single policy adds no alternative for the regional search.
        int choices = 0;
        for (int key = 0; key < state.index.keys.size(); key++)
            if (state.index.producerStart[key + 1] - state.index.producerStart[key] > 1) choices++;
        return new PrimaryResult<>(best, graph.withPatterns(union), state.index.keys.size(),
                state.index.patterns.size(), state.index.needKey.length, choices, directStock);
    }

    private static final class PrimaryWorkLimit extends RuntimeException {
        PrimaryWorkLimit() { super(null, null, false, false); }
    }

    static <K> Result<K> optimize(CraftGraph<K> graph, K target, long amount, CraftPlan<K> initial,
            int probeLimit, Function<CraftGraph<K>, CraftPlan<K>> oracle) {
        return optimize(graph, target, amount, initial, probeLimit, oracle, new IndexCache<>(), work -> true);
    }

    static <K> Result<K> optimize(CraftGraph<K> graph, K target, long amount, CraftPlan<K> initial,
            int probeLimit, Function<CraftGraph<K>, CraftPlan<K>> oracle, IndexCache<K> cache) {
        return optimize(graph, target, amount, initial, probeLimit, oracle, cache, work -> true);
    }

    static <K> Result<K> optimize(CraftGraph<K> graph, K target, long amount, CraftPlan<K> initial,
            int probeLimit, Function<CraftGraph<K>, CraftPlan<K>> oracle, IntPredicate spendWork) {
        return optimize(graph, target, amount, initial, probeLimit, oracle, new IndexCache<>(), spendWork);
    }

    static <K> Result<K> optimize(CraftGraph<K> graph, K target, long amount, CraftPlan<K> initial,
            int probeLimit, Function<CraftGraph<K>, CraftPlan<K>> oracle, IndexCache<K> cache,
            IntPredicate spendWork) {
        try (var budget = new FeasibleOptimizationBudget(MAX_NANOS)) {
            return optimize(graph, target, amount, initial, probeLimit, oracle, cache, spendWork, budget);
        } catch (PlanningCancellation.OptionalWorkLimit exhausted) {
            return new Result<>(initial, 0, 0, 0);
        }
    }

    static <K> Result<K> optimize(CraftGraph<K> graph, K target, long amount, CraftPlan<K> initial,
            int probeLimit, Function<CraftGraph<K>, CraftPlan<K>> oracle, IndexCache<K> cache,
            IntPredicate spendWork, FeasibleOptimizationBudget budget) {
        return optimize(graph, target, amount, initial, probeLimit, oracle, cache, spendWork, budget, false);
    }

    static <K> Result<K> optimize(CraftGraph<K> graph, K target, long amount, CraftPlan<K> initial,
            int probeLimit, Function<CraftGraph<K>, CraftPlan<K>> oracle, IndexCache<K> cache,
            IntPredicate spendWork, FeasibleOptimizationBudget budget, boolean batchFirst) {
        var state = new Search<>(graph, target, amount, initial, probeLimit, oracle, cache, spendWork, budget);
        state.batchFirst = batchFirst;
        try {
            state.run();
            state.mixSmallBatches();
            state.mixTerminalBatches();
            state.probeAvailableAlternatives();
        } catch (PlanningCancellation.OptionalWorkLimit exhausted) {
            // External cancellation and the enclosing router deadline must still propagate.
            state.stop = "time";
        }
        if (TRACE) LAST_TRACE.set(state.trace());
        return new Result<>(state.best, state.probes, state.improvements, state.pruned);
    }

    /** Calculation-owned recipe index. Stock limits and propagation remain private to each probe. */
    static final class IndexCache<K> {
        private final boolean primaryOnly;
        private int primaryScanRemaining = PRIMARY_MAX_SCAN_ROWS;
        IndexCache() { this(false); }
        IndexCache(boolean primaryOnly) { this.primaryOnly = primaryOnly; }
        private CraftGraph<K> graph;
        private K target;
        private Index<K> index;
        private boolean compiled;
        private CraftGraph<K> sizedGraph;
        private K sizedTarget;
        private int expectedKeys, expectedPatterns, expectedInputs, expectedSides;
        private PrimaryInputIndex<K> entryIndex;

        /** Hints from a completed admission scan; duplicate slots may safely overestimate capacity. */
        void expectSize(CraftGraph<K> candidate, K key, int keys, int patterns, int inputs, int sides) {
            sizedGraph = candidate;
            sizedTarget = key;
            expectedKeys = keys;
            expectedPatterns = patterns;
            expectedInputs = inputs;
            expectedSides = sides;
        }

        void shareEntryIndex(PrimaryInputIndex<K> entryIndex) {
            this.entryIndex = entryIndex;
        }

        boolean isCompiled() { return compiled; }

        Index<K> get(CraftGraph<K> candidate, K key) {
            PlanningCancellation.check();
            if (!compiled || graph != candidate || !java.util.Objects.equals(target, key)) {
                // Publish only a completed scan, so cancellation cannot leave a partial index.
                boolean sized = sizedGraph == candidate && java.util.Objects.equals(sizedTarget, key);
                var prepared = sized ? Index.build(candidate, key,
                        expectedKeys, expectedPatterns, expectedInputs, primaryOnly ? 0 : expectedSides,
                        primaryOnly, entryIndex)
                        : Index.build(candidate, key, 0, 0, 0, 0, primaryOnly);
                graph = candidate;
                target = key;
                index = prepared;
                compiled = true;
            }
            return index;
        }
    }

    /**
     * A target-only plan at the largest possible target yield cannot reserve any firing for
     * upstream production. When every target producer consumes only other ordinary keys, all
     * of those inputs must come from inventory. Matching both lower bounds therefore leaves
     * no strict componentwise stock or net-loss improvement at the same execution count.
     */
    static <K> boolean targetOnlyBound(CraftGraph<K> graph, K target, long amount, CraftPlan<K> best) {
        if (graph.hasByproducts() || graph.hasTagConversions()
                || graph.stock(target) != 0 || best.firings().isEmpty()) return false;
        // An upstream firing already disproves this target-only certificate. Check the small
        // incumbent before scanning a potentially wide target portfolio under the stall cutoff.
        for (var pattern : best.firings().keySet()) {
            PlanningCancellation.check();
            if (!pattern.output().equals(target)) return false;
        }
        BigInteger largestOutput = BigInteger.ZERO;
        BigInteger smallestDraw = null;
        for (var pattern : graph.patternsFor(target)) {
            PlanningCancellation.check();
            if (stateful(pattern) || pattern.executionCost() != 1) return false;
            BigInteger draw = BigInteger.ZERO;
            for (var input : pattern.inputs()) {
                PlanningCancellation.check();
                if (input.key().equals(target)) return false;
                draw = draw.add(input.exactAmount());
            }
            largestOutput = largestOutput.max(pattern.exactOutputAmount());
            smallestDraw = smallestDraw == null ? draw : smallestDraw.min(draw);
        }
        if (largestOutput.signum() <= 0) return false;
        var needed = BigInteger.valueOf(amount);
        var lowerExecutions = needed.add(largestOutput).subtract(BigInteger.ONE).divide(largestOutput);
        if (!executions(best).equals(lowerExecutions)) return false;
        BigInteger used = BigInteger.ZERO;
        for (long value : best.usedStock().values()) used = used.add(BigInteger.valueOf(value));
        return smallestDraw.multiply(lowerExecutions).compareTo(used) >= 0;
    }


    private static final class Search<K> {
        private final CraftGraph<K> graph;
        private final K target;
        private final long amount;
        private final int limit;
        private final Function<CraftGraph<K>, CraftPlan<K>> oracle;
        private final IndexCache<K> cache;
        private final IntPredicate spendWork;
        private CraftPlan<K> best;
        private int probes;
        private int mixedProbes;
        private int improvements;
        private int pruned;
        private final FeasibleOptimizationBudget budget;
        private boolean exhausted;
        private boolean targetOptimal;
        private boolean batchFirst;

        private Index<K> index;
        private long[] limits;
        private Map<K, List<CraftPattern<K>>> jointSecondary;
        private long[] jointDemand;
        private boolean[] jointCharged;
        private int[] limited;
        private boolean availableStock = true;
        private double policyCap = Double.POSITIVE_INFINITY;
        private boolean primaryWork;

        private void chargePrimary(int work) {
            if (primaryWork && !spendWork.test(Math.max(1, work))) throw new PrimaryWorkLimit();
        }

        private void chargePrimaryScan(int work) {
            if (!primaryWork) return;
            if (cache.primaryScanRemaining < work) throw new PrimaryWorkLimit();
            cache.primaryScanRemaining -= work;
        }
        private Prop global;
        /** Scratch for sequential key-level SLF passes; never retained by a propagation result. */
        private int[] relaxationRing;
        private boolean[] relaxationQueued;
        private int[] relaxParentPat;
        private int[] relaxTrigger;
        private int[] relaxUpdCount;
        private final int[] cycNodesScratch = new int[33];
        private final int[] cycPatsScratch = new int[33];
        /** Scratch for incremental policy invalidation; never retained across calls. */
        private boolean[] invalidScratch;
        private int[] invalidListScratch;
        private int[] invalidSeedScratch;
        /** Scratch for compact local-region bound checks in withdraw(). */
        private int[] localKeyStamp;
        private int[] localKeyId;
        private int localStamp;
        private int[] localToGlobal;
        private int[] localRkStamp;
        private int localRkStampGen;
        private int[] localActiveSeq;
        private final int[] disabledPosBuf = new int[MAX_WITHDRAWN];
        private int[] localQueue;
        private boolean[] localAvail;
        private boolean[] localSide;
        private boolean[] localProduced;
        private boolean[] localFired;
        private int[] localOrder;
        private double[] localCost;
        private int[] localRing;
        private boolean[] localQueued;
        private int[] localLimited;
        private int[] localZeroSeeds;
        private int[] localParentPat;
        private int[] localTrigger;
        private int[] localUpdCount;
        /** Sequential reachability passes overwrite these buffers; Prop never retains them. */
        private int[] missingScratch;
        private int[] reachabilityQueue;
        private IntBuf readyScratch;
        /** Withdrawal sets extended by the substitutes the planner chose last time. */
        private final ArrayDeque<int[]> chains = new ArrayDeque<>();
        /** Lazily built single-route withdrawal candidates sorted by firings desc, pattern id asc. */
        private int[] withdrawIds;
        private long[] withdrawCounts;
        private int withdrawCursor;
        private int withdrawLength;
        private int withdrawVersion = -1;
        private int withdrawSingleScanVersion = -1;
        /** The last confirmed candidate within the stock limits, improving or not. */
        private CraftPlan<K> lastCandidate;
        private double[] globalCost;
        private int[] globalArgmin;
        /** First full-inventory choices, kept for the final single-route proposals only. */
        private int[] availableChoices;
        private long availableExecBound;
        private long execBound;
        private long stockBound;
        private CraftPlan<K> bestExecPlan;
        private long bestExecutions;
        private CraftPlan<K> bestStockPlan;
        private long bestStock;
        private CraftPlan<K> bestSummaryPlan;
        private BigInteger bestExecutionsBig;
        private Map<CraftPattern<K>, Long> bestStatefulFirings;
        private Map<K, BigInteger> bestNetLoss;
        private CraftPlan<K> limitedStockPlan;
        private CraftGraph<K> limitedStockGraph;
        private CraftPlan<K> bestIdsPlan;
        private int[] bestIds;
        private CraftPlan<K> bestIncumbentPlan;
        private Map<K, List<CraftPattern<K>>> bestIncumbentByOutput;
        private int[] region;
        private int regionClosedLength;
        private int regionVersion;
        private int regionSortedVersion = -1;
        private int[] regionClosedSorted;
        private int[] regionFullSorted;
        private int regionGroupedVersion = -1;
        private Map<K, List<CraftPattern<K>>> regionClosedByOutput;
        private Map<K, List<CraftPattern<K>>> regionFullByOutput;
        private int regionBaseGraphVersion = -1;
        private boolean regionBaseGraphAvailableStock;
        private CraftPlan<K> regionBaseGraphStockPlan;
        private CraftGraph<K> regionClosedBaseGraph;
        private CraftGraph<K> regionFullBaseGraph;
        private int regionClosedByproductCount, regionClosedHostSeedCount, regionClosedTagConvCount;
        private int regionFullByproductCount, regionFullHostSeedCount, regionFullTagConvCount;
        private int regionTopoVersion = -1;
        private RegionTopology regionClosedTopo;
        private RegionTopology regionFullTopo;
        /** Whether the region also offers the alternative producers of its filled inputs. */
        private boolean extendRegion;
        private boolean regionExtensible;

        // Trace
        private String stop = "none";
        private final long started = TRACE ? System.nanoTime() : 0;
        private long indexNanos, propagationNanos;
        private long initialExecutions, initialStock;
        private final List<Long> oracleNanos = TRACE ? new ArrayList<>() : null;
        private int regionSize;

        Search(CraftGraph<K> graph, K target, long amount, CraftPlan<K> initial, int limit,
                Function<CraftGraph<K>, CraftPlan<K>> oracle, IndexCache<K> cache, IntPredicate spendWork,
                FeasibleOptimizationBudget budget) {
            this.graph = graph;
            this.target = target;
            this.amount = amount;
            this.best = initial;
            this.limit = Math.min(MAX_PROBES, limit);
            this.oracle = oracle;
            this.cache = cache;
            this.spendWork = spendWork;
            this.budget = budget;
        }

        /** Finish small ordinary DAGs with integer batch mixes under the same budgets. */
        private void mixSmallBatches() {
            mixSmallBatches(false);
        }

        private void mixSmallBatches(boolean executionsOnly) {
            if (targetOptimal || index == null || !index.choices || index.patterns.size() > MAX_MIXED_PATTERNS
                    || exhausted || probes >= limit)
                return;
            for (var pattern : index.patterns)
                if (stateful(pattern) || !pattern.byproducts().isEmpty()) return;
            IntPredicate charge = this::chargeMixedWork;
            BooleanSupplier reserve = this::reserveMixedProbe;
            while (!exhausted && probes < limit) {
                PlanningCancellation.check();
                var ordinary = OrdinaryBatchOptimizer.startSearch(graph, target, amount, best, charge, reserve);
                var candidate = ordinary.tryWhole(index.keys);
                // Reserve the early slice for the cheap whole-output proof. Upstream expansion
                // retains its established position after policies/withdrawals, where its larger
                // work allowance cannot starve a better full-inventory route proposal.
                if (executionsOnly) {
                    if (candidate == null || executionCount(candidate) >= executionCount(best)
                            || !accept(candidate)) break;
                    continue;
                }
                UpstreamBatchOptimizer.Search<K> upstream = null;
                if (candidate == null && !exhausted && probes < limit) {
                    upstream = UpstreamBatchOptimizer.startSearch(graph, target, amount, best, index.keys,
                            charge, reserve);
                    if (upstream != null) candidate = upstream.tryEstablished();
                }
                // New neighborhoods must not preempt the established upstream replacement path.
                if (candidate == null && !exhausted && probes < limit)
                    candidate = ordinary.tryAdditional();
                // Keep the same upstream allowance after the earlier local neighborhoods finish.
                if (candidate == null && upstream != null && !exhausted && probes < limit)
                    candidate = upstream.tryAdditional();
                // Early batch proofs must not tighten the incumbent stock domain before route
                // search. Equal-execution exchanges and final normalization remain deferred.
                if (!accept(candidate)) break;
            }
            if (!executionsOnly && !exhausted && probes < limit) {
                var normalized = OrdinaryBatchOptimizer.normalizeStock(graph, target, amount, best, charge, reserve);
                accept(normalized);
            }
        }

        /** Larger terminal portfolios use only the allowance left by the established search. */
        private void mixTerminalBatches() {
            if (targetOptimal || index == null || !TerminalBatchOptimizer.acceptsRouteCount(index.patterns.size())
                    || exhausted || probes >= limit) return;
            var candidate = TerminalBatchOptimizer.tryImprove(graph, target, amount, best, index.patterns,
                    this::chargeMixedWork, this::reserveMixedProbe);
            accept(candidate);
            mixTerminalFixedDepthBatches();
        }

        /** Search the supplemental neighborhood only after accepting the established result. */
        private void mixTerminalFixedDepthBatches() {
            if (exhausted || probes >= limit) return;
            var candidate = TerminalFixedDepthOptimizer.tryImprove(graph, target, amount, best,
                    this::chargeMixedWork, this::reserveMixedProbe);
            accept(candidate);
        }

        private boolean chargeMixedWork(int work) {
            if (exhausted || !spendWork.test(work)) {
                exhausted = true;
                stop = "budget";
                return false;
            }
            return true;
        }

        private boolean reserveMixedProbe() {
            if (exhausted || probes >= limit) return false;
            probes++;
            mixedProbes++;
            return true;
        }

        void run() {
            if (limit <= 0 || !best.feasible() || amount <= 0 || amount >= Sat.SAT) return;
            // Saturated accounting belongs to the existing exact display continuation. It is not
            // an executable incumbent whose truncated coordinates can safely be optimized.
            if (best.usedStock().values().stream().anyMatch(Sat::isSaturated)
                    || best.firings().values().stream().anyMatch(Sat::isSaturated)
                    || best.grossDemand().values().stream().anyMatch(Sat::isSaturated)) return;
            initialExecutions = bestExecutionCount();
            // Optional bounds use a saturating long. A weighted objective can saturate even
            // when every individual firing count is executable; do not turn that into a proof.
            if (Sat.isSaturated(initialExecutions)) return;
            if (TRACE) initialStock = bestStockCount();
            if (targetOnlyBound()) {
                targetOptimal = true;
                stop = "target-lb";
                return;
            }
            long indexStarted = TRACE ? System.nanoTime() : 0;
            index = cache.get(graph, target);
            if (TRACE) indexNanos = System.nanoTime() - indexStarted;
            if (index == null) {
                stop = "saturated";
                return;
            }
            if (!index.choices) {
                stop = "fixed"; // Fixed ordinary recipe chains have no allocation to improve.
                return;
            }
            if (graph.hasByproducts() && tryJointProduction()) {
                targetOptimal = true;
                stop = "joint-lb";
                return;
            }
            if (exhausted || probes >= limit) return;

            propagateStock();
            if (!graph.hasByproducts() && index.patterns.size() <= MAX_REGION_PATTERNS) {
                availableChoices = global.freeArgmin;
                availableExecBound = execBound;
            }
            if (proven()) {
                stop = "lb";
                return;
            }

            // A small exact batch proof is cheaper than a whole planning probe. Waiting until
            // withdrawals finish lets unproductive probes consume the entire stall allowance.
            int beforeBatches = improvements;
            if (batchFirst) mixSmallBatches(true);
            if (improvements != beforeBatches) propagateStock();
            CraftPlan<K> beforeRestricted = best;
            probePolicy();
            if (targetOnlyBound()) {
                targetOptimal = true;
                stop = "target-lb";
                return;
            }
            // Keep the full-inventory proposal separate from the established local search. Its
            // confirmed improvement becomes the new incumbent; rejected proposals cannot divert
            // local withdrawals through unrelated stock. Both phases share the same work limits.
            availableStock = false;
            boolean stockLimitsChanged = propagateStock();
            if ((stockLimitsChanged || best != beforeRestricted) && !proven()) probePolicy();
            // Policy probes and withdrawals share the same no-improvement allowance.
            var tried = new HashSet<Integer>();
            while (!exhausted && probes < limit && !stalled()) {
                PlanningCancellation.check();
                if (proven()) {
                    stop = "lb";
                    return;
                }
                if (!withdraw(tried)) {
                    // Every route has had its turn in the closed region; widen it once and retry.
                    if (!extendRegion && regionExtensible) {
                        extendRegion = true;
                        if (region != null) regionSize = region.length;
                        tried.clear();
                        chains.clear();
                        withdrawVersion = -1;
                        withdrawSingleScanVersion = -1;
                        continue;
                    }
                    stop = "done";
                    return;
                }
            }
            stop = exhausted ? "budget" : probes >= limit ? "probes" : stalled() ? "stall" : stop;
        }

        private boolean targetOnlyBound() {
            return FeasibleConsumptionOptimizer.targetOnlyBound(graph, target, amount, best);
        }

        /**
         * Drawing a stocked intermediate can force a separate, expensive recipe for its sibling.
         * Try one ordinary plan without those draws. The oracle still checks actual inventory and
         * execution order. Only a matching lower bound can end the remaining search.
         */
        private boolean tryJointProduction() {
            if (index.primaryOnly || index.sideKey.length == 0 || !best.usedReusableStock().isEmpty()
                    || graph.stock(target) > 0 || index.patterns.size() > MAX_JOINT_PATTERNS
                    || index.keys.size() > MAX_JOINT_KEYS)
                return false;
            var withheld = new HashSet<K>();
            long visits = 0;
            for (var pattern : index.patterns) {
                PlanningCancellation.check();
                long sides = pattern.byproducts().size();
                visits += (pattern.inputs().size() + sides) * (2 + sides);
                if (visits > MAX_JOINT_SLOT_VISITS || pattern.hasStatefulInputs()) return false;
                for (var side : pattern.byproducts()) {
                    if (side.key().equals(pattern.output())) return false;
                    if (best.usedStock().containsKey(pattern.output()) && best.grossDemand().containsKey(side.key()))
                        withheld.add(pattern.output());
                }
            }
            if (withheld.isEmpty()) return false;
            // AE2 registers only the primary output. Include secondary producers in each
            // price constraint without exposing them as independently fireable recipes.
            var secondary = new HashMap<K, List<CraftPattern<K>>>();
            for (var pattern : index.patterns)
                for (var side : pattern.byproducts())
                    secondary.computeIfAbsent(side.key(), ignored -> new ArrayList<>()).add(pattern);
            long[] price = new long[index.keys.size()];
            var stock = new HashMap<K, Long>();
            long scale = 1;
            for (int k = 0; k < index.keys.size(); k++) {
                K key = index.keys.get(k);
                long value = graph.stock(key);
                if (value == 0) continue;
                scale = Sat.add(scale, value);
                if (index.producerStart[k] == index.producerStart[k + 1] && !secondary.containsKey(key))
                    price[k] = 1;
                if (!withheld.contains(key)) stock.put(key, value);
            }
            if (Sat.isSaturated(scale)) return false;
            long bound = jointLowerBound(price, scale, secondary);
            if (bound <= 0 || Sat.isSaturated(bound) || bound / scale >= bestExecutionCount()) return false;
            jointDemand = new long[index.keys.size()];
            jointCharged = new boolean[index.patterns.size()];
            if (jointRawShortage(stock, secondary, -1)) {
                jointSecondary = secondary;
                pruned++;
                return false;
            }
            if (!probe(graph.withStockLimits(stock))) return false;
            return bound == Sat.add(Sat.mul(scale, bestExecutionCount()), bestStockCount());
        }

        /**
         * Propagate mandatory demand once in discovery order. Later arrivals at an already
         * expanded key only weaken the bound. Check raw totals after all parents contributed.
         * A shortage rejects only this stock projection, never the original order.
         */
        private boolean jointRawShortage(Map<K, Long> stock, Map<K, List<CraftPattern<K>>> secondary, int excluded) {
            long[] demand = jointDemand;
            boolean[] charged = jointCharged;
            Arrays.fill(demand, 0L);
            Arrays.fill(charged, false);
            demand[index.keyId(target)] = amount;
            for (int k = 0; k < demand.length; k++) {
                if (demand[k] == 0) continue;
                PlanningCancellation.check();
                K key = index.keys.get(k);
                long missing = demand[k] - stock.getOrDefault(key, 0L);
                int start = index.producerStart[k];
                int end = index.producerStart[k + 1];
                if (missing <= 0) continue;
                if (start < end && index.producer[start] == excluded) start++;
                else if (start < end && index.producer[end - 1] == excluded) end--;
                if (end - start > 1) continue;
                var alternatives = secondary.getOrDefault(key, List.of());
                if (start == end && alternatives.size() != 1) continue;
                int id = start == end ? index.patternId(alternatives.get(0)) : index.producer[start];
                if (charged[id]) continue;
                var route = index.patterns.get(id);
                long output = start == end ? jointYield(route, key) : route.outputAmount();
                if (output <= 0 || !sameJointInputs(key, route, output, alternatives, charged)) continue;

                // One firing may satisfy several siblings. Charge each possible producer
                // to at most one output, even when the graph exposes alternate anchors.
                charged[id] = true;
                for (var other : alternatives) charged[index.patternId(other)] = true;
                long batches = Sat.ceilDiv(missing, output);
                for (var input : route.inputs()) {
                    int j = index.keyId(input.key());
                    demand[j] = Sat.add(demand[j], Sat.mul(batches, input.amount()));
                }
            }
            for (int k = 0; k < demand.length; k++) {
                if (demand[k] == 0 || index.producerStart[k] != index.producerStart[k + 1]) continue;
                K key = index.keys.get(k);
                if (!secondary.containsKey(key) && demand[k] > stock.getOrDefault(key, 0L)) return true;
            }
            return false;
        }

        private long jointYield(CraftPattern<K> route, K key) {
            long produced = 0;
            for (var side : route.byproducts())
                if (side.key().equals(key)) produced = Sat.add(produced, side.amount());
            return produced;
        }

        private boolean sameJointInputs(K key, CraftPattern<K> route, long output,
                List<CraftPattern<K>> alternatives, boolean[] charged) {
            for (var other : alternatives) {
                if (charged[index.patternId(other)] || !route.inputs().equals(other.inputs())) return false;
                if (jointYield(other, key) > output) return false;
            }
            return true;
        }

        /**
         * One execution outweighs all reachable stock. Stocked keys have price at most one.
         * Summing the verified inequalities over any plan bounds the target price by scaled
         * executions plus stock draws. At equality every drawn unit is needed, so neither
         * componentwise stock draws nor positive net losses can improve at the same cost.
         */
        private long jointLowerBound(long[] price, long scale, Map<K, List<CraftPattern<K>>> secondary) {
            boolean[] needed = new boolean[price.length];
            needed[index.keyId(target)] = true;
            for (int key : index.needKey) needed[key] = true;
            // Reverse discovery order usually prices inputs first. Verification below is
            // independent of that order, including when a co-product has several anchors.
            for (int k = price.length - 1; k >= 0; k--) {
                PlanningCancellation.check();
                K key = index.keys.get(k);
                if (!needed[k] || graph.stock(key) > 0) continue;
                long unit = Sat.SAT;
                for (int i = index.producerStart[k]; i < index.producerStart[k + 1]; i++) {
                    var pattern = index.patterns.get(index.producer[i]);
                    long credit = jointCredit(pattern, price, scale);
                    if (credit < 0) return 0;
                    unit = Math.min(unit, credit / pattern.outputAmount());
                }
                for (var pattern : secondary.getOrDefault(key, List.of())) {
                    long credit = jointCredit(pattern, price, scale)
                            - Sat.mul(pattern.outputAmount(), price[index.keyId(pattern.output())]);
                    if (credit < 0) return 0;
                    for (var side : pattern.byproducts())
                        if (side.key().equals(key)) unit = Math.min(unit, credit / side.amount());
                }
                if (!Sat.isSaturated(unit)) price[k] = unit;
            }
            for (int p = 0; p < index.patterns.size(); p++) {
                PlanningCancellation.check();
                var pattern = index.patterns.get(p);
                if (jointCredit(pattern, price, scale) < Sat.mul(price[index.out[p]], pattern.outputAmount()))
                    return 0;
            }
            return Sat.mul(amount, price[index.keyId(target)]);
        }

        private long jointCredit(CraftPattern<K> pattern, long[] price, long scale) {
            long credit = Sat.mul(scale, pattern.executionCost());
            for (var input : pattern.inputs())
                credit = Sat.add(credit, Sat.mul(input.amount(), price[index.keyId(input.key())]));
            if (Sat.isSaturated(credit)) return -1;
            for (var side : pattern.byproducts()) {
                credit -= Sat.mul(side.amount(), price[index.keyId(side.key())]);
                if (credit < 0) return -1;
            }
            return credit;
        }

        private boolean propagateStock() {
            long propagationStarted = TRACE ? System.nanoTime() : 0;
            int n = index.keys.size();
            long[] previousLimits = limits;
            boolean sameLimits = previousLimits != null && previousLimits.length == n && global != null;
            long[] nextLimits = new long[n];
            var limitedKeys = new IntBuf();
            for (int id = 0; id < n; id++) {
                K key = index.keys.get(id);
                long value = availableStock ? graph.stock(key) : best.usedStock().getOrDefault(key, 0L);
                if (value > 0) {
                    nextLimits[id] = value;
                    limitedKeys.add(id);
                }
                if (sameLimits && value != previousLimits[id]) {
                    sameLimits = false;
                }
            }
            if (sameLimits) {
                // Identical stock caps produce the exact same forward fixpoint and dual lower bounds.
                boolean incumbentCovered = true;
                for (var pattern : best.firings().keySet()) {
                    int id = index.patternId(pattern);
                    if (id < 0 || !global.fired[id]) {
                        incumbentCovered = false;
                        break;
                    }
                }
                if (!incumbentCovered) {
                    execBound = 0;
                    stockBound = 0;
                    global.stockBound = 0;
                    global.stockBoundComputed = true;
                }
                if (TRACE) propagationNanos += System.nanoTime() - propagationStarted;
                return false;
            }
            limits = nextLimits;
            limited = limitedKeys.toArray();
            global = propagate(index.fullTopology().patterns(), true);
            globalCost = global.cost;
            globalArgmin = global.argmin;
            execBound = global.execBound;
            stockBound = global.stockBound;
            // The bounds assume every executable plan fires only patterns the fixpoint reaches.
            // The incumbent is executable; if the model disagrees with it, trust no bound.
            for (var pattern : best.firings().keySet()) {
                int id = index.patternId(pattern);
                if (id < 0 || !global.fired[id]) {
                    execBound = 0;
                    stockBound = 0;
                    global.stockBound = 0;
                    global.stockBoundComputed = true;
                    break;
                }
            }
            if (TRACE) propagationNanos += System.nanoTime() - propagationStarted;
            return true;
        }

        private boolean stalled() {
            return budget.stalled();
        }

        private long bestExecutionCount() {
            CraftPlan<K> current = best;
            if (bestExecPlan != current) {
                bestExecutions = executionCount(current);
                bestExecPlan = current;
            }
            return bestExecutions;
        }

        private long bestStockCount() {
            CraftPlan<K> current = best;
            if (bestStockPlan != current) {
                bestStock = stockCount(current);
                bestStockPlan = current;
            }
            return bestStock;
        }

        private boolean proven() {
            long current = bestExecutionCount();
            if (execBound <= current - minimumGain(current)) return false;
            if (execBound > current) return true;
            long currentStock = bestStockCount();
            if (currentStock == 0) return true;
            stockBound = stockBound(global);
            return stockBound >= currentStock;
        }

        private boolean worthwhile(Prop prop) {
            long current = bestExecutionCount();
            if (prop.execBound <= current - minimumGain(current)) return true;
            if (prop.execBound > current) return false;
            long currentStock = bestStockCount();
            if (currentStock == 0) return false;
            return stockBound(prop) < currentStock;
        }

        private boolean worthwhile(long executions, long stock) {
            long current = bestExecutionCount();
            return executions <= current - minimumGain(current)
                    || executions <= current && stock < bestStockCount();
        }

        /**
         * Whole-graph proposals: the cheapest producer per key, with stock free up to a price.
         * A proposal that overdraws some stock raises that item's price (a Lagrangian step on its
         * limit) and is recomputed, so a route that only looked cheap because it spent scarce
         * stock gives way to one that produces it. The fixed DAG's exact replay decides each
         * proposal before the planner is asked to confirm it.
         */
        private void probePolicy() {
            double[] price = new double[index.keys.size()];
            Map<K, List<CraftPattern<K>>> previous = null;
            Set<K> overdrawn = Set.of();
            var policyCache = newPolicyCache();
            var raised = new IntBuf();
            boolean finiteRaise = true;
            for (int round = 0; round < POLICY_ROUNDS && !exhausted && probes < limit; round++) {
                var policy = policy(price, policyCache, round == 0 ? null : raised, finiteRaise);
                if (policy == null) return;
                var selected = policy.selected();
                if (selected.equals(previous)) {
                    // The price was too low to move the argmin; raise it again without replanning.
                    finiteRaise = raise(price, overdrawn, round, raised);
                    if (raised.size == 0) return;
                    continue;
                }
                previous = selected;
                List<K> order = policy.order();
                if (order == null) order = dagOrder(selected);
                if (order.isEmpty()) return;
                boolean changesRoute = best.firings().keySet().stream().anyMatch(p ->
                        !selected.getOrDefault(p.output(), List.of()).contains(p));
                if (!changesRoute) return;
                var candidate = candidateGraph(selected);
                // The ordinary fixed DAG has a cheap exact shortage test. Do not launch a whole
                // alternative search for a policy already known to exceed the available stock.
                var fixed = ConservativeReplenishment.compileFixed(candidate, order, selected);
                if (fixed == null) return;
                var proposal = fixed.plan(target, amount, Map.of());
                if (proposal == null) return;
                if (proposal.feasible()) {
                    if (worthwhile(executionCount(proposal), stockCount(proposal))) probe(candidate);
                    else pruned++;
                    return;
                }
                overdrawn = proposal.missing().keySet();
                finiteRaise = raise(price, overdrawn, round, raised);
                if (raised.size == 0) return;
            }
        }

        /** Price overdrawn stock higher: 0, 1, 8, 64, ..., and prohibitive on the last round. */
        private boolean raise(double[] price, Set<K> overdrawn, int round, IntBuf raisedKeys) {
            raisedKeys.size = 0;
            boolean finite = true;
            for (var key : overdrawn) {
                int id = index.keyId(key);
                if (id < 0 || limits[id] == 0 || Double.isInfinite(price[id])) continue;
                double next = round + 2 >= POLICY_ROUNDS ? Double.POSITIVE_INFINITY
                        : price[id] == 0 ? 1 : price[id] * 8;
                price[id] = next;
                raisedKeys.add(id);
                if (Double.isInfinite(next)) finite = false;
            }
            return finite;
        }

        private PolicyCache newPolicyCache() {
            return new PolicyCache();
        }

        private static final class PolicyCache {
            double[] cost;
            int[] choice;
            boolean settled;
        }

        /**
         * Fractional unit costs can select a wasteful batch or overdraw a shared stock. After
         * the established search finishes, change one producer in the free-inventory policy
         * and rebuild its upstream choices. Exact fixed replay decides whether it is worth
         * confirming under the existing 1% gain threshold. These proposals never change the
         * bounds or the earlier search order.
         */
        private void probeAvailableAlternatives() {
            long current = bestExecutionCount();
            if (targetOptimal || availableChoices == null || exhausted || probes >= limit || best.firings().isEmpty()
                    || availableExecBound > current - minimumGain(current) || !best.usedReusableStock().isEmpty()) return;
            long work = index.keys.size() + (long) index.patterns.size();
            for (int p = 0; p < index.patterns.size(); p++) {
                PlanningCancellation.check();
                if (index.stateful[p]) return;
                work += index.patterns.get(p).inputs().size();
            }
            int charge = (int) Math.min(Integer.MAX_VALUE, work);
            if (!spendWork.test(charge)) { exhausted = true; stop = "budget"; return; }
            availableStock = true;
            for (int k = 0; k < limits.length; k++) {
                if ((k & 255) == 0) PlanningCancellation.check();
                limits[k] = graph.stock(index.keys.get(k));
            }
            int[] choice = availableChoices.clone();
            var base = select(choice);
            if (base == null) return;
            int attempts = 0;
            // Index order visits the target first and preserves the original producer order.
            for (int key = 0; key < index.keys.size(); key++) {
                if ((key & 255) == 0) PlanningCancellation.check();
                if (!base.containsKey(index.keys.get(key)) || choice[key] < 0) continue;
                int original = choice[key];
                for (int j = index.producerStart[key]; j < index.producerStart[key + 1]; j++) {
                    int p = index.producer[j];
                    if (p == original) continue;
                    if (attempts++ >= MAX_PROBES || exhausted || probes >= limit) return;
                    PlanningCancellation.check();
                    if (!spendWork.test(charge)) { exhausted = true; stop = "budget"; return; }
                    choice[key] = p;
                    var selected = select(choice);
                    choice[key] = original;
                    if (selected == null) continue;
                    var order = dagOrder(selected);
                    if (order.isEmpty()) continue;
                    var candidate = candidateGraph(selected);
                    var fixed = ConservativeReplenishment.compileFixed(candidate, order, selected);
                    var proposal = fixed == null ? null : fixed.plan(target, amount, Map.of());
                    if (proposal == null || executionCount(proposal) > current - minimumGain(current)
                            || !improves(best, proposal)) continue;
                    probe(candidate);
                    current = bestExecutionCount();
                    if (availableExecBound > current - minimumGain(current)) return;
                }
            }
        }

        /**
         * Cheapest producer per key with limited stock at {@code price}. When the argmin is cyclic,
         * only producers whose inputs all became available strictly earlier are admitted.
         */
        private Policy<K> policy(double[] price) {
            return policy(price, null, null, false);
        }

        private Policy<K> policy(double[] price, PolicyCache cache, IntBuf raisedKeys, boolean finiteRaise) {
            if (!global.targetAvailable) return null;
            int n = index.keys.size();
            boolean free = true;
            for (double value : price) free &= value == 0;
            // The zero-price first round has already been relaxed for the execution bound.
            int[] choice;
            if (free && Double.isInfinite(policyCap)) {
                choice = global.freeArgmin.clone();
                if (cache != null && global.freeCost != null) {
                    cache.cost = global.freeCost.clone();
                    cache.choice = choice.clone();
                    cache.settled = global.freeSettled;
                }
            } else if (cache != null && cache.cost != null && cache.settled && Double.isInfinite(policyCap)
                    && raisedKeys != null && finiteRaise) {
                if (relaxIncrementalPriceRaise(price, cache, raisedKeys)) {
                    choice = cache.choice.clone();
                } else {
                    double[] cost = stockCost(price);
                    choice = new int[n];
                    Arrays.fill(choice, -1);
                    boolean settled = relax(global, 1, cost, choice, policyCap);
                    cache.cost = cost;
                    cache.choice = choice.clone();
                    cache.settled = settled;
                }
            } else {
                double[] cost = stockCost(price);
                choice = new int[n];
                Arrays.fill(choice, -1);
                boolean settled = relax(global, 1, cost, choice, policyCap);
                if (cache != null) {
                    cache.cost = cost;
                    cache.choice = choice.clone();
                    cache.settled = settled;
                }
            }
            var selected = select(choice);
            if (selected != null) {
                List<K> order = dagOrder(selected);
                if (!order.isEmpty()) return new Policy<>(selected, order);
            }
            // Reachability assigns dense, unique ranks in discovery order.
            chargePrimaryScan(n + index.patterns.size() + index.needKey.length);
            int[] byRank = new int[n];
            int count = 0;
            for (int k = 0; k < n; k++) if (global.rank[k] >= 0) {
                byRank[global.rank[k]] = k;
                count++;
            }
            double[] cost = stockCost(price);
            Arrays.fill(choice, -1);
            for (int r = 0; r < count; r++) {
                PlanningCancellation.check();
                int key = byRank[r];
                for (int j = index.producerStart[key]; j < index.producerStart[key + 1]; j++) {
                    int p = index.producer[j];
                    if (!global.fired[p]) continue;
                    boolean earlier = true;
                    for (int i = index.needStart[p]; i < index.needStart[p + 1] && earlier; i++)
                        earlier = global.rank[index.needKey[i]] >= 0
                                && global.rank[index.needKey[i]] < global.rank[key];
                    if (!earlier) continue;
                    double value = index.executionCost[p];
                    for (int i = index.useStart[p]; i < index.useStart[p + 1]; i++)
                        value += cost[index.useKey[i]] * index.useAmount[i];
                    value /= Math.min(index.outAmount[p], policyCap);
                    if (value < cost[key]) {
                        cost[key] = value;
                        choice[key] = p;
                    }
                }
            }
            selected = select(choice);
            return selected == null ? null : new Policy<>(selected, null);
        }

        private double[] stockCost(double[] price) {
            double[] cost = new double[index.keys.size()];
            Arrays.fill(cost, Double.POSITIVE_INFINITY);
            for (int key : limited) cost[key] = price[key];
            for (int k = 0; k < cost.length; k++) if (global.side[k]) cost[k] = 0;
            return cost;
        }

        private Map<K, List<CraftPattern<K>>> select(int[] choice) {
            var selected = new HashMap<K, List<CraftPattern<K>>>();
            var pending = new ArrayDeque<Integer>();
            pending.add(index.keyId(target));
            while (!pending.isEmpty()) {
                PlanningCancellation.check();
                int key = pending.removeFirst();
                K item = index.keys.get(key);
                if (selected.containsKey(item)) continue;
                int p = choice[key];
                if (p < 0) {
                    if (limits[key] == 0 && !global.side[key]) return null;
                    selected.put(item, List.of());
                    continue;
                }
                selected.put(item, List.of(index.patterns.get(p)));
                for (int j = index.needStart[p]; j < index.needStart[p + 1]; j++) pending.add(index.needKey[j]);
            }
            // Held inputs (catalysts, returned containers) come from stock; the replay checks them.
            for (var routes : List.copyOf(selected.values()))
                for (var pattern : routes)
                    for (var input : pattern.inputs()) selected.putIfAbsent(input.key(), List.of());
            return selected;
        }

        /**
         * Withdraw the busiest remaining ordinary route and let the planner reroute it inside the
         * local region. Stateful patterns keep their firings, so they are never withdrawn. A
         * reroute that loses overall may still hold a better route for the withdrawn item alone,
         * so that part is grafted onto the incumbent and confirmed separately. When the planner
         * only swaps in another producer of a withdrawn item, that producer is withdrawn together
         * with it later, so a cheaper route further away gets its turn.
         */
        private boolean withdraw(HashSet<Integer> tried) {
            int busiest = nextWithdrawCandidate(tried);
            int[] withdrawn;
            if (busiest >= 0) {
                tried.add(busiest);
                withdrawn = new int[] {busiest};
            } else {
                // Single withdrawals first; extended ones only once every route has had its turn.
                withdrawn = chains.pollFirst();
                if (withdrawn == null) return false;
            }
            // Dropping a tag member can force the remaining member to cover both
            // exact and fuzzy slots. Prove shortage on the full graph minus that edge,
            // a superset of the restricted region and its grafts.
            if (!localWorthwhileExcluding(withdrawn)
                    || (jointSecondary != null && withdrawn.length == 1
                        && jointRawShortage(best.usedStock(), jointSecondary, withdrawn[0]))) {
                pruned++;
                return true;
            }
            int version = regionVersion;
            boolean improved = probe(regionGraphExcluding(withdrawn));
            var rerouted = lastCandidate;
            int[] reroutedIds = null;
            if (!improved && rerouted != null) {
                reroutedIds = ids(rerouted);
                improved = graft(withdrawn, rerouted, reroutedIds);
            }
            if (!improved && version == regionVersion && rerouted != null
                    && withdrawn.length < MAX_WITHDRAWN) {
                var outputs = new HashSet<Integer>();
                for (int q : withdrawn) outputs.add(index.out[q]);
                var next = new IntBuf();
                for (int q : withdrawn) next.add(q);
                for (int id : reroutedIds) {
                    if (!index.stateful[id] && outputs.contains(index.out[id])
                            && !best.firings().containsKey(index.patterns.get(id)) && next.size < MAX_WITHDRAWN) next.add(id);
                }
                if (next.size > withdrawn.length) chains.addLast(next.toArray());
            }
            if (improved) chains.clear();
            return true;
        }

        private int nextWithdrawCandidate(HashSet<Integer> tried) {
            if (withdrawVersion == regionVersion) {
                return withdrawCursor < withdrawLength ? withdrawIds[withdrawCursor++] : -1;
            }
            return loadNextWithdrawCandidate(tried);
        }

        private int loadNextWithdrawCandidate(HashSet<Integer> tried) {
            if (withdrawSingleScanVersion != regionVersion) {
                int busiest = -1;
                long most = 0;
                int eligible = 0;
                for (var entry : best.firings().entrySet()) {
                    long count = entry.getValue();
                    if (count <= 0) continue;
                    int id = index.patternId(entry.getKey());
                    if (id < 0 || index.stateful[id] || tried.contains(id)) continue;
                    eligible++;
                    // Ties go to the lowest id: pattern maps iterate in identity-hash order.
                    if (count > most || count == most && id < busiest) {
                        busiest = id;
                        most = count;
                    }
                }
                withdrawSingleScanVersion = regionVersion;
                if (eligible <= 1) {
                    withdrawCursor = 0;
                    withdrawLength = 0;
                    withdrawVersion = regionVersion;
                }
                return busiest;
            }
            int cap = best.firings().size();
            if (withdrawIds == null || withdrawIds.length < cap) {
                int size = Math.max(16, cap);
                withdrawIds = new int[size];
                withdrawCounts = new long[size];
            }
            int len = 0;
            for (var entry : best.firings().entrySet()) {
                long count = entry.getValue();
                if (count <= 0) continue;
                int id = index.patternId(entry.getKey());
                if (id < 0 || index.stateful[id] || tried.contains(id)) continue;
                withdrawIds[len] = id;
                withdrawCounts[len] = count;
                len++;
            }
            if (len > 1) sortWithdrawCandidates(withdrawIds, withdrawCounts, 0, len - 1);
            withdrawCursor = 0;
            withdrawLength = len;
            withdrawVersion = regionVersion;
            return withdrawCursor < withdrawLength ? withdrawIds[withdrawCursor++] : -1;
        }

        private static boolean withdrawBefore(int idA, long countA, int idB, long countB) {
            return countA > countB || countA == countB && idA < idB;
        }

        private static void sortWithdrawCandidates(int[] ids, long[] counts, int lo, int hi) {
            while (hi - lo >= 16) {
                int mid = (lo + hi) >>> 1;
                if (withdrawBefore(ids[mid], counts[mid], ids[lo], counts[lo])) swapWithdraw(ids, counts, lo, mid);
                if (withdrawBefore(ids[hi], counts[hi], ids[lo], counts[lo])) swapWithdraw(ids, counts, lo, hi);
                if (withdrawBefore(ids[hi], counts[hi], ids[mid], counts[mid])) swapWithdraw(ids, counts, mid, hi);
                int pivotId = ids[mid];
                long pivotCount = counts[mid];
                int i = lo, j = hi;
                while (i <= j) {
                    while (withdrawBefore(ids[i], counts[i], pivotId, pivotCount)) i++;
                    while (withdrawBefore(pivotId, pivotCount, ids[j], counts[j])) j--;
                    if (i <= j) {
                        swapWithdraw(ids, counts, i, j);
                        i++;
                        j--;
                    }
                }
                if (j - lo < hi - i) {
                    if (lo < j) sortWithdrawCandidates(ids, counts, lo, j);
                    lo = i;
                } else {
                    if (i < hi) sortWithdrawCandidates(ids, counts, i, hi);
                    hi = j;
                }
            }
            for (int i = lo + 1; i <= hi; i++) {
                int id = ids[i];
                long count = counts[i];
                int j = i - 1;
                while (j >= lo && withdrawBefore(id, count, ids[j], counts[j])) {
                    ids[j + 1] = ids[j];
                    counts[j + 1] = counts[j];
                    j--;
                }
                ids[j + 1] = id;
                counts[j + 1] = count;
            }
        }

        private static void swapWithdraw(int[] ids, long[] counts, int a, int b) {
            int tmpId = ids[a];
            ids[a] = ids[b];
            ids[b] = tmpId;
            long tmpCount = counts[a];
            counts[a] = counts[b];
            counts[b] = tmpCount;
        }

        /**
         * The planner reroutes a withdrawn item but may also disturb unrelated items. Keep only
         * its new routes for the withdrawn items and whatever those newly need, graft them onto
         * the incumbent's routes, and confirm the single-route result.
         */
        private boolean graft(int[] withdrawn, CraftPlan<K> rerouted) {
            return graft(withdrawn, rerouted, ids(rerouted));
        }

        private boolean graft(int[] withdrawn, CraftPlan<K> rerouted, int[] reroutedIds) {
            var incumbent = bestIncumbentByOutput();
            var replacement = new HashMap<K, List<CraftPattern<K>>>();
            for (int id : reroutedIds)
                replacement.computeIfAbsent(index.keys.get(index.out[id]), ignored -> new ArrayList<>()).add(index.patterns.get(id));
            var selected = new HashMap<K, List<CraftPattern<K>>>();
            var pending = new ArrayDeque<K>();
            for (int q : withdrawn) {
                K key = index.keys.get(index.out[q]);
                if (!selected.containsKey(key)) {
                    selected.put(key, replacement.getOrDefault(key, List.of()));
                    pending.add(key);
                }
            }
            pending.add(target);
            var visited = new HashSet<K>();
            boolean changed = false;
            while (!pending.isEmpty()) {
                PlanningCancellation.check();
                K key = pending.removeFirst();
                // A shared dependency can be queued by several parents before its first visit.
                // Selection also contains the preselected withdrawal roots, so it is not a visited set.
                if (!visited.add(key)) continue;
                List<CraftPattern<K>> routes = selected.get(key);
                if (routes == null) {
                    routes = incumbent.getOrDefault(key, replacement.getOrDefault(key, List.of()));
                    selected.put(key, routes);
                }
                for (var pattern : routes) {
                    changed |= !best.firings().containsKey(pattern);
                    for (var input : pattern.inputs()) if (!selected.containsKey(input.key())) pending.add(input.key());
                }
            }
            if (!changed || selected.equals(replacement)) return false;
            var candidate = candidateGraph(selected);
            List<K> order = dagOrder(selected);
            if (!order.isEmpty()) {
                var fixed = ConservativeReplenishment.compileFixed(candidate, order, selected);
                var proposal = fixed == null ? null : fixed.plan(target, amount, Map.of());
                if (proposal != null && (!proposal.feasible()
                        || !worthwhile(executionCount(proposal), stockCount(proposal)))) {
                    pruned++;
                    return false;
                }
            }
            return probe(candidate);
        }

        /**
         * The incumbent's patterns, the cheapest fireable alternatives for every key it touches,
         * and producers for inputs those alternatives would otherwise lack; once widened, also
         * alternative producers of those inputs.
         */
        private int[] sharedRegion() {
            if (region != null) return region;
            int n = index.keys.size();
            boolean[] in = new boolean[index.patterns.size()];
            boolean[] produced = new boolean[n];
            boolean[] incumbent = new boolean[index.patterns.size()];
            var list = new IntBuf();
            var touched = new LinkedHashSet<Integer>();
            for (int p : bestIds()) {
                incumbent[p] = true;
                in[p] = true;
                produced[index.out[p]] = true;
                list.add(p);
                touched.add(index.out[p]);
                for (int j = index.needStart[p]; j < index.needStart[p + 1]; j++) touched.add(index.needKey[j]);
            }
            touched.add(index.keyId(target));
            int[] topIds = new int[REGION_ALTERNATIVES];
            double[] topCosts = new double[REGION_ALTERNATIVES];
            for (int key : touched) {
                PlanningCancellation.check();
                int cap = Math.min(REGION_ALTERNATIVES, MAX_REGION_PATTERNS - list.size);
                if (cap <= 0) break;
                int topCount = 0;
                for (int j = index.producerStart[key]; j < index.producerStart[key + 1]; j++) {
                    int p = index.producer[j];
                    if (!in[p] && global.fired[p] && !index.stateful[p]) {
                        topCount = insertTopAlternative(topIds, topCosts, topCount, cap, p, patternCost(p));
                    }
                }
                for (int i = 0; i < topCount; i++) {
                    int p = topIds[i];
                    in[p] = true;
                    produced[key] = true;
                    list.add(p);
                }
            }
            var filled = new IntBuf();
            for (int i = 0; i < list.size && list.size < MAX_REGION_PATTERNS; i++) {
                int p = list.data[i];
                for (int j = index.needStart[p]; j < index.needStart[p + 1]; j++) {
                    int key = index.needKey[j];
                    if (produced[key] || limits[key] > 0) continue;
                    produced[key] = true;
                    filled.add(key);
                    for (int extra : new int[] {globalArgmin[key], global.first[key]}) {
                        if (extra >= 0 && !in[extra] && (!index.stateful[extra] || incumbent[extra])
                                && list.size < MAX_REGION_PATTERNS) {
                            in[extra] = true;
                            list.add(extra);
                        }
                    }
                }
            }
            // Equally cheap producers of those inputs can differ in which stock they draw. Once
            // the region is closed, the widened region also offers the cheapest few that need
            // nothing it lacks. They crowd the planner's choices, so they come second.
            int closed = list.size;
            for (int f = 0; f < filled.size && list.size < MAX_REGION_PATTERNS; f++) {
                PlanningCancellation.check();
                int key = filled.data[f];
                int cap = Math.min(REGION_ALTERNATIVES, MAX_REGION_PATTERNS - list.size);
                int topCount = 0;
                outer:
                for (int k = index.producerStart[key]; k < index.producerStart[key + 1]; k++) {
                    int q = index.producer[k];
                    if (in[q] || !global.fired[q] || index.stateful[q]) continue;
                    for (int j = index.needStart[q]; j < index.needStart[q + 1]; j++)
                        if (!produced[index.needKey[j]] && limits[index.needKey[j]] == 0) continue outer;
                    topCount = insertTopAlternative(topIds, topCosts, topCount, cap, q, patternCost(q));
                }
                for (int i = 0; i < topCount; i++) {
                    int q = topIds[i];
                    in[q] = true;
                    list.add(q);
                }
            }
            regionExtensible = list.size > closed;
            region = list.toArray();
            regionClosedLength = closed;
            regionSize = sharedRegionLength();
            return region;
        }

        private int sharedRegionLength() {
            return extendRegion ? region.length : regionClosedLength;
        }

        private static int insertTopAlternative(int[] ids, double[] costs, int count, int cap, int id, double cost) {
            if (count == cap && Double.compare(cost, costs[cap - 1]) >= 0) return count;
            int pos = count < cap ? count++ : cap - 1;
            while (pos > 0 && Double.compare(cost, costs[pos - 1]) < 0) {
                ids[pos] = ids[pos - 1];
                costs[pos] = costs[pos - 1];
                pos--;
            }
            ids[pos] = id;
            costs[pos] = cost;
            return count;
        }

        /** A plan's fired pattern ids in index order, independent of map iteration order. */
        private int[] ids(CraftPlan<K> plan) {
            var ids = new IntBuf();
            for (var pattern : plan.firings().keySet()) {
                int id = index.patternId(pattern);
                if (id >= 0) ids.add(id);
            }
            int[] sorted = ids.toArray();
            Arrays.sort(sorted);
            return sorted;
        }

        private double patternCost(int p) {
            double value = index.executionCost[p];
            for (int j = index.useStart[p]; j < index.useStart[p + 1]; j++) {
                double cost = globalCost[index.useKey[j]];
                value += (Double.isInfinite(cost) ? 0 : cost) * index.useAmount[j];
            }
            return value / index.outAmount[p];
        }

        private int[] bestIds() {
            CraftPlan<K> current = best;
            if (bestIdsPlan != current) {
                bestIds = ids(current);
                bestIdsPlan = current;
            }
            return bestIds;
        }

        private Map<K, List<CraftPattern<K>>> bestIncumbentByOutput() {
            CraftPlan<K> current = best;
            if (bestIncumbentPlan != current) {
                var grouped = new HashMap<K, List<CraftPattern<K>>>();
                for (int id : bestIds()) {
                    grouped.computeIfAbsent(index.keys.get(index.out[id]), ignored -> new ArrayList<>())
                            .add(index.patterns.get(id));
                }
                grouped.replaceAll((k, v) -> List.copyOf(v));
                bestIncumbentByOutput = grouped;
                bestIncumbentPlan = current;
            }
            return bestIncumbentByOutput;
        }

        private int[] sortedRegionIds() {
            if (regionSortedVersion != regionVersion) {
                regionClosedSorted = null;
                regionFullSorted = null;
                regionSortedVersion = regionVersion;
            }
            if (!extendRegion) {
                if (regionClosedSorted == null) {
                    regionClosedSorted = buildOrderedRegionIds(region, regionClosedLength);
                }
                return regionClosedSorted;
            }
            if (regionFullSorted == null) {
                regionFullSorted = buildOrderedRegionIds(region, region.length);
            }
            return regionFullSorted;
        }

        /**
         * Sorts region pattern ids ascending and partitions incumbent routes ahead of alternatives
         * while preserving ascending id order within each group.
         */
        private int[] buildOrderedRegionIds(int[] source, int len) {
            int[] sorted = Arrays.copyOf(source, len);
            Arrays.sort(sorted);
            int[] ordered = new int[len];
            int[] others = new int[len];
            int incLen = 0, otherLen = 0;
            Map<CraftPattern<K>, Long> bestFirings = best.firings();
            for (int i = 0; i < len; i++) {
                int p = sorted[i];
                if (bestFirings.containsKey(index.patterns.get(p))) {
                    ordered[incLen++] = p;
                } else {
                    others[otherLen++] = p;
                }
            }
            System.arraycopy(others, 0, ordered, incLen, otherLen);
            return ordered;
        }

        private Map<K, List<CraftPattern<K>>> regionPatternsByOutput() {
            if (regionGroupedVersion != regionVersion) {
                regionClosedByOutput = null;
                regionFullByOutput = null;
                regionGroupedVersion = regionVersion;
            }
            if (!extendRegion) {
                if (regionClosedByOutput == null) {
                    regionClosedByOutput = buildRegionPatternsByOutput(sortedRegionIds());
                }
                return regionClosedByOutput;
            }
            if (regionFullByOutput == null) {
                regionFullByOutput = buildRegionPatternsByOutput(sortedRegionIds());
            }
            return regionFullByOutput;
        }

        private Map<K, List<CraftPattern<K>>> buildRegionPatternsByOutput(int[] ordered) {
            var grouped = new HashMap<K, List<CraftPattern<K>>>();
            for (int i = 0, len = ordered.length; i < len; i++) {
                int p = ordered[i];
                grouped.computeIfAbsent(index.keys.get(index.out[p]), ignored -> new ArrayList<>())
                        .add(index.patterns.get(p));
            }
            grouped.replaceAll((k, v) -> List.copyOf(v));
            return grouped;
        }

        private CraftGraph<K> regionBaseGraph() {
            CraftPlan<K> stockPlan = availableStock ? null : best;
            if (regionBaseGraphVersion != regionVersion
                    || regionBaseGraphAvailableStock != availableStock
                    || regionBaseGraphStockPlan != stockPlan) {
                regionClosedBaseGraph = null;
                regionFullBaseGraph = null;
                regionBaseGraphVersion = regionVersion;
                regionBaseGraphAvailableStock = availableStock;
                regionBaseGraphStockPlan = stockPlan;
            }
            if (!extendRegion) {
                if (regionClosedBaseGraph == null) {
                    var byOut = regionPatternsByOutput();
                    regionClosedBaseGraph = candidateGraph(byOut);
                    int bp = 0, hs = 0, tc = 0;
                    for (var list : byOut.values()) {
                        for (int i = 0, n = list.size(); i < n; i++) {
                            var p = list.get(i);
                            if (!p.byproducts().isEmpty()) bp++;
                            if (p.hasHostFeedbackSeed()) hs++;
                            if (p.executionCost() == 0) tc++;
                        }
                    }
                    regionClosedByproductCount = bp;
                    regionClosedHostSeedCount = hs;
                    regionClosedTagConvCount = tc;
                }
                return regionClosedBaseGraph;
            }
            if (regionFullBaseGraph == null) {
                var byOut = regionPatternsByOutput();
                regionFullBaseGraph = candidateGraph(byOut);
                int bp = 0, hs = 0, tc = 0;
                for (var list : byOut.values()) {
                    for (int i = 0, n = list.size(); i < n; i++) {
                        var p = list.get(i);
                        if (!p.byproducts().isEmpty()) bp++;
                        if (p.hasHostFeedbackSeed()) hs++;
                        if (p.executionCost() == 0) tc++;
                    }
                }
                regionFullByproductCount = bp;
                regionFullHostSeedCount = hs;
                regionFullTagConvCount = tc;
            }
            return regionFullBaseGraph;
        }

        private CraftGraph<K> regionGraphExcluding(int[] withdrawn) {
            int wLen = withdrawn.length;
            if (wLen == 0) return regionBaseGraph();
            Map<K, List<CraftPattern<K>>> base = regionPatternsByOutput();
            if (wLen == 1) {
                int w0 = withdrawn[0];
                K key = index.keys.get(index.out[w0]);
                List<CraftPattern<K>> routes = base.get(key);
                if (routes == null) return regionBaseGraph();
                CraftPattern<K> dropped = index.patterns.get(w0);
                List<CraftPattern<K>> filtered = filterExcludingOne(routes, dropped);
                if (filtered == routes) return regionBaseGraph();
                CraftGraph<K> baseGraph = regionBaseGraph();
                int bp = (extendRegion ? regionFullByproductCount : regionClosedByproductCount)
                        - (!dropped.byproducts().isEmpty() ? 1 : 0);
                int hs = (extendRegion ? regionFullHostSeedCount : regionClosedHostSeedCount)
                        - (dropped.hasHostFeedbackSeed() ? 1 : 0);
                int tc = (extendRegion ? regionFullTagConvCount : regionClosedTagConvCount)
                        - (dropped.executionCost() == 0 ? 1 : 0);
                return baseGraph.withSinglePatternOverride(key, filtered, bp > 0, hs > 0, tc > 0);
            }
            var selected = new HashMap<K, List<CraftPattern<K>>>(base);
            for (int i = 0; i < wLen; i++) {
                int wi = withdrawn[i];
                int outId = index.out[wi];
                if (seenWithdrawnOutput(withdrawn, i, outId)) continue;
                K key = index.keys.get(outId);
                List<CraftPattern<K>> routes = selected.get(key);
                if (routes == null) continue;
                List<CraftPattern<K>> filtered = filterExcludingOutput(routes, withdrawn, i, outId);
                if (filtered.isEmpty()) selected.remove(key);
                else if (filtered != routes) selected.put(key, filtered);
            }
            return candidateGraph(selected);
        }

        private boolean seenWithdrawnOutput(int[] withdrawn, int limit, int outId) {
            for (int prev = 0; prev < limit; prev++) {
                if (index.out[withdrawn[prev]] == outId) return true;
            }
            return false;
        }

        private static <K> List<CraftPattern<K>> filterExcludingOne(
                List<CraftPattern<K>> routes, CraftPattern<K> excluded) {
            int size = routes.size();
            if (size == 1) return routes.get(0) == excluded ? List.of() : routes;
            if (size == 2) {
                if (routes.get(0) == excluded) return List.of(routes.get(1));
                if (routes.get(1) == excluded) return List.of(routes.get(0));
                return routes;
            }
            int found = -1;
            for (int i = 0; i < size; i++) {
                if (routes.get(i) == excluded) {
                    found = i;
                    break;
                }
            }
            if (found < 0) return routes;
            var kept = new ArrayList<CraftPattern<K>>(size - 1);
            for (int i = 0; i < size; i++) {
                if (i != found) kept.add(routes.get(i));
            }
            return List.copyOf(kept);
        }

        private List<CraftPattern<K>> filterExcludingOutput(
                List<CraftPattern<K>> routes, int[] withdrawn, int firstIdx, int outId) {
            int size = routes.size();
            ArrayList<CraftPattern<K>> kept = null;
            for (int i = 0; i < size; i++) {
                CraftPattern<K> route = routes.get(i);
                boolean drop = false;
                for (int j = firstIdx; j < withdrawn.length; j++) {
                    int wj = withdrawn[j];
                    if (index.out[wj] == outId && index.patterns.get(wj) == route) {
                        drop = true;
                        break;
                    }
                }
                if (drop) {
                    if (kept == null) {
                        kept = new ArrayList<>(size - 1);
                        for (int k = 0; k < i; k++) kept.add(routes.get(k));
                    }
                } else if (kept != null) {
                    kept.add(route);
                }
            }
            if (kept == null) return routes;
            return kept.isEmpty() ? List.of() : List.copyOf(kept);
        }

        private CraftGraph<K> limitedStockGraph() {
            CraftPlan<K> current = best;
            if (limitedStockPlan != current) {
                limitedStockGraph = graph.withStockLimits(current.usedStock());
                limitedStockPlan = current;
            }
            return limitedStockGraph;
        }

        private CraftGraph<K> candidateGraph(Map<K, List<CraftPattern<K>>> selected) {
            return (availableStock ? graph : limitedStockGraph()).withPatterns(selected);
        }

        private boolean improvesBest(CraftPlan<K> candidate) {
            CraftPlan<K> current = best;
            if (!candidate.supported() || !candidate.feasible() || !candidate.missing().isEmpty()
                    || !noMore(candidate.usedReusableStock(), current.usedReusableStock())) return false;
            if (bestSummaryPlan != current) {
                bestStatefulFirings = statefulFirings(current);
                bestExecutionsBig = executions(current);
                bestNetLoss = null;
                bestSummaryPlan = current;
            }
            if (!bestStatefulFirings.equals(statefulFirings(candidate))) return false;
            int cmp = executions(candidate).compareTo(bestExecutionsBig);
            if (cmp != 0) return cmp < 0;
            if (!noMore(candidate.usedStock(), current.usedStock())) return false;
            var oldLoss = bestNetLoss;
            if (oldLoss == null) {
                oldLoss = netLoss(current);
                bestNetLoss = oldLoss;
            }
            var newLoss = netLoss(candidate);
            for (var entry : newLoss.entrySet())
                if (entry.getValue().compareTo(oldLoss.getOrDefault(entry.getKey(), BigInteger.ZERO)) > 0) return false;
            boolean reduced = MissingRefinement.strictlyDominates(candidate.usedStock(), current.usedStock())
                    || MissingRefinement.strictlyDominates(candidate.usedReusableStock(), current.usedReusableStock());
            for (var entry : oldLoss.entrySet())
                reduced |= newLoss.getOrDefault(entry.getKey(), BigInteger.ZERO).compareTo(entry.getValue()) < 0;
            return reduced;
        }

        private boolean probe(CraftGraph<K> candidateGraph) {
            PlanningCancellation.check();
            if (exhausted || probes >= limit) return false;
            probes++;
            long probeStarted = TRACE ? System.nanoTime() : 0;
            CraftPlan<K> candidate;
            try (var ignored = PlanningCancellation.limitOptionalWork(budget.remainingNanos())) {
                candidate = oracle.apply(candidateGraph);
                PlanningCancellation.check();
            } finally {
                if (TRACE) oracleNanos.add(System.nanoTime() - probeStarted);
            }
            lastCandidate = null;
            if (candidate == null) {
                exhausted = true;
                return false;
            }
            for (var entry : candidate.usedStock().entrySet())
                if (entry.getValue() < 0 || entry.getValue() > candidateGraph.stock(entry.getKey())) return false;
            lastCandidate = candidate;
            return accept(candidate);
        }

        private boolean accept(CraftPlan<K> candidate) {
            if (candidate == null || !improvesBest(candidate)) return false;
            budget.improved(best, candidate);
            best = candidate;
            improvements++;
            region = null;
            regionClosedLength = 0;
            regionClosedSorted = null;
            regionFullSorted = null;
            regionClosedByOutput = null;
            regionFullByOutput = null;
            regionClosedBaseGraph = null;
            regionFullBaseGraph = null;
            regionClosedTopo = null;
            regionFullTopo = null;
            regionVersion++;
            limitedStockPlan = null;
            limitedStockGraph = null;
            return true;
        }

        /**
         * Forward fixpoint and dual costs over the given patterns under the available stock.
         * Every executable plan fires only reached patterns: a first firing needs its inputs from
         * stock or from an earlier firing. On reached patterns, y = c / s satisfies
         * y(out) * out - sum y(in) * in <= executionCost (byproduct keys priced at 0), so amount * y(target)
         * bounds executions; a second potential that also prices limited stock subtracts it.
         */
        private Prop propagate(int[] patterns, boolean keepChoices) {
            PlanningCancellation.check();
            int n = index.keys.size(), m = patterns.length;
            // The fixed linear scan belongs to admitted graph compilation, like the core's
            // initial DAG pass. Like the existing optimizer, shared search work charges proposed
            // regions; the calculation-owned scan cap separately bounds every relaxed row.
            chargePrimary(1);
            var prop = new Prop();
            prop.patterns = patterns;
            Topology topology = index.fullTopology;
            int[] head, consumer;
            if (topology != null && patterns == topology.patterns()) {
                prop.full = true;
                head = topology.consumerStart();
                consumer = topology.consumer();
                prop.consumerMeta = topology.consumerMeta();
            } else {
                head = new int[n + 1];
                for (int p : patterns)
                    for (int j = index.needStart[p]; j < index.needStart[p + 1]; j++) head[index.needKey[j] + 1]++;
                for (int k = 0; k < n; k++) head[k + 1] += head[k];
                consumer = new int[head[n]];
                int[] fill = Arrays.copyOf(head, n);
                for (int li = 0; li < m; li++) {
                    int p = patterns[li];
                    for (int j = index.needStart[p]; j < index.needStart[p + 1]; j++) consumer[fill[index.needKey[j]]++] = li;
                }
            }
            if (missingScratch == null || missingScratch.length < m) missingScratch = new int[m];
            int[] missing = missingScratch;
            for (int li = 0; li < m; li++)
                missing[li] = index.needStart[patterns[li] + 1] - index.needStart[patterns[li]];
            prop.consumerStart = head;
            prop.consumer = consumer;
            prop.avail = new boolean[n];
            prop.side = new boolean[n];
            prop.produced = new boolean[n];
            prop.rank = new int[n];
            prop.first = new int[n];
            Arrays.fill(prop.rank, -1);
            Arrays.fill(prop.first, -1);
            prop.fired = new boolean[m];
            prop.order = new int[m];
            if (reachabilityQueue == null || reachabilityQueue.length < n) reachabilityQueue = new int[n];
            int[] queue = reachabilityQueue;
            int qh = 0, qt = 0, rank = 0;
            for (int key : limited) {
                if (!prop.avail[key]) {
                    prop.avail[key] = true;
                    prop.rank[key] = rank++;
                    queue[qt++] = key;
                }
            }
            if (readyScratch == null) readyScratch = new IntBuf();
            var ready = readyScratch;
            ready.size = 0;
            for (int li = 0; li < m; li++) if (missing[li] == 0) ready.add(li);
            int readyAt = 0;
            while (readyAt < ready.size || qh < qt) {
                PlanningCancellation.check();
                while (readyAt < ready.size) {
                    int li = ready.data[readyAt++];
                    int p = patterns[li];
                    prop.fired[li] = true;
                    prop.order[prop.firedCount++] = li;
                    int out = index.out[p];
                    prop.produced[out] = true;
                    if (!prop.avail[out]) {
                        prop.avail[out] = true;
                        prop.rank[out] = rank++;
                        prop.first[out] = p;
                        queue[qt++] = out;
                    }
                    for (int j = index.sideStart[p]; j < index.sideStart[p + 1]; j++) {
                        int side = index.sideKey[j];
                        prop.side[side] = true;
                        if (!prop.avail[side]) {
                            prop.avail[side] = true;
                            prop.rank[side] = rank++;
                            prop.first[side] = p;
                            queue[qt++] = side;
                        }
                    }
                }
                if (qh < qt) {
                    int key = queue[qh++];
                    for (int j = head[key]; j < head[key + 1]; j++) if (--missing[consumer[j]] == 0) ready.add(consumer[j]);
                }
            }
            int t = index.keyId(target);
            prop.targetAvailable = prop.avail[t];
            if (!prop.targetAvailable) return prop;

            // Stock free up to its limit.
            double[] free = new double[n];
            Arrays.fill(free, Double.POSITIVE_INFINITY);
            for (int key : limited) free[key] = 0;
            for (int k = 0; k < n; k++) if (prop.side[k]) free[k] = 0;
            if (keepChoices) {
                prop.freeArgmin = new int[n];
                Arrays.fill(prop.freeArgmin, -1);
            }
            prop.freeSettled = relax(prop, 1, free, prop.freeArgmin);
            if (primaryWork) {
                // This restricted graph proposes witnesses; it proves no bound on the full graph.
                prop.freeCost = free;
                prop.cost = free;
                prop.argmin = prop.freeArgmin;
                return prop;
            }
            boolean hadFreeInf = false;
            for (int k = 0; k < n; k++) if (prop.avail[k] && Double.isInfinite(free[k])) {
                hadFreeInf = true;
                break;
            }
            double scale = settle(prop, free);
            double freeBound = Double.isInfinite(scale) ? 0 : amount * free[t] / scale;
            if (availableStock) {
                // This phase only proposes a whole-inventory policy. The local region uses the
                // next, capped-stock propagation, so production prices are not needed yet.
                prop.execBound = Math.max(
                        exactPotentialBound(free, 1), (long) Math.ceil(freeBound * (1 - 1e-9) - 1e-9));
                prop.freeCost = free;
                prop.cost = free;
                prop.argmin = prop.freeArgmin;
                return prop;
            }
            boolean anyLimitedProduced = false;
            for (int key : limited) {
                if (prop.produced[key]) {
                    anyLimitedProduced = true;
                    break;
                }
            }
            // Every available unproduced key is either in limited or a side byproduct. When no
            // limited key is produced, the priced pass has the exact same initial seeds as free
            // and zero limited-stock deduction; if free left infinite keys, only relax those seeds.
            if (!anyLimitedProduced) {
                if (!hadFreeInf) {
                    prop.execBound = Math.max(
                        exactPotentialBound(free, 1), (long) Math.ceil(freeBound * (1 - 1e-9) - 1e-9));
                    prop.freeCost = free;
                    prop.cost = free;
                    prop.argmin = keepChoices ? prop.freeArgmin : null;
                    return prop;
                }
                if (keepChoices) prop.freeCost = free.clone();
                double[] priced = free;
                int[] argmin = keepChoices ? prop.freeArgmin.clone() : null;
                var zeroSeeds = new IntBuf();
                for (int k = 0; k < n; k++) if (prop.avail[k] && priced[k] == 0.0 && !prop.side[k] && limits[k] == 0) {
                    // settle(prop, free) already converted remaining +INF available keys to 0.0.
                    zeroSeeds.add(k);
                }
                if (zeroSeeds.size > 0) {
                    if (prop.freeSettled) relaxFromSeeds(prop, 1, priced, argmin, Double.POSITIVE_INFINITY,
                            zeroSeeds.data, zeroSeeds.size, false);
                    else relax(prop, 1, priced, argmin);
                }
                scale = settle(prop, priced);
                double bound = Math.max(freeBound, Double.isInfinite(scale) ? 0 : amount * priced[t] / scale);
                prop.execBound = Math.max(
                        exactPotentialBound(priced, 1), (long) Math.ceil(bound * (1 - 1e-9) - 1e-9));
                prop.cost = priced;
                prop.argmin = argmin;
                return prop;
            }
            if (keepChoices) prop.freeCost = free;
            // Stock priced by production, then charged for its limit.
            // Keep freeCost intact when choices are kept so probePolicy can relax incrementally.
            double[] priced = keepChoices ? new double[n] : free;
            Arrays.fill(priced, Double.POSITIVE_INFINITY);
            for (int k = 0; k < n; k++) if (prop.side[k] || prop.avail[k] && !prop.produced[k]) priced[k] = 0;
            int[] argmin = keepChoices ? new int[n] : null;
            if (argmin != null) Arrays.fill(argmin, -1);
            boolean settled = relax(prop, 1, priced, argmin);
            var zeroSeeds = new IntBuf();
            for (int k = 0; k < n; k++) if (prop.avail[k] && Double.isInfinite(priced[k])) {
                priced[k] = 0;
                zeroSeeds.add(k);
            }
            if (zeroSeeds.size > 0) {
                if (settled) relaxFromSeeds(prop, 1, priced, argmin, Double.POSITIVE_INFINITY,
                        zeroSeeds.data, zeroSeeds.size, false);
                else relax(prop, 1, priced, argmin);
            }
            scale = settle(prop, priced);
            double charged = amount * priced[t];
            for (int key : limited) charged -= limits[key] * priced[key] * (1 + 1e-9);
            double bound = Math.max(freeBound, Double.isInfinite(scale) ? 0 : charged / scale);
            prop.execBound = Math.max(0L, (long) Math.ceil(bound * (1 - 1e-9) - 1e-9));
            prop.execBound = Math.max(prop.execBound, exactPotentialBound(priced, 1));
            prop.cost = priced;
            prop.argmin = argmin;

            return prop;
        }

        /**
         * Incremental invalidation when scarce-stock prices rise finitely from a settled policy.
         * Returns false when the invalidated subgraph is too large or fails to settle, signalling
         * a clean full-graph fallback.
         */
        private boolean relaxIncrementalPriceRaise(double[] price, PolicyCache cache, IntBuf raisedKeys) {
            int n = index.keys.size();
            if (invalidScratch == null || invalidScratch.length < n) invalidScratch = new boolean[n];
            if (invalidListScratch == null || invalidListScratch.length < n) invalidListScratch = new int[n];
            if (invalidSeedScratch == null || invalidSeedScratch.length < n) invalidSeedScratch = new int[n];
            boolean[] invalid = invalidScratch;
            int[] invalidList = invalidListScratch;
            int[] seeds = invalidSeedScratch;
            int invalidCount = 0;
            int invalidLimit = Math.max(1024, (int) (n * 0.4));
            double[] cost = cache.cost;
            int[] choice = cache.choice;
            int[] consumerStart = global.consumerStart, consumer = global.consumer;
            int[] patterns = global.patterns, outputs = index.out;
            boolean[] side = global.side;
            try {
                for (int i = 0; i < raisedKeys.size; i++) {
                    int k = raisedKeys.data[i];
                    if (choice[k] == -1 && !side[k] && !invalid[k]) {
                        invalid[k] = true;
                        invalidList[invalidCount++] = k;
                    }
                }
                if (invalidCount == 0) return true;
                for (int cursor = 0; cursor < invalidCount; cursor++) {
                    if ((cursor & 255) == 0) PlanningCancellation.check();
                    int u = invalidList[cursor];
                    for (int j = consumerStart[u], end = consumerStart[u + 1]; j < end; j++) {
                        int li = consumer[j];
                        if (!global.fired[li]) continue;
                        int p = patterns[li];
                        int v = outputs[p];
                        if (!invalid[v] && choice[v] == p) {
                            invalid[v] = true;
                            invalidList[invalidCount++] = v;
                            if (invalidCount > invalidLimit) return false;
                        }
                    }
                }
                for (int i = 0; i < invalidCount; i++) {
                    int v = invalidList[i];
                    cost[v] = side[v] ? 0.0 : (limits[v] > 0 ? price[v] : Double.POSITIVE_INFINITY);
                    choice[v] = -1;
                }
                int seedCount = 0;
                int[] producerStart = index.producerStart, producer = index.producer;
                for (int i = 0; i < invalidCount; i++) {
                    if ((i & 255) == 0) PlanningCancellation.check();
                    int v = invalidList[i];
                    boolean seeded = Double.isFinite(cost[v]);
                    for (int j = producerStart[v], end = producerStart[v + 1]; j < end; j++) {
                        int p = producer[j];
                        if (!global.fired[p]) continue;
                        if (relaxPattern(p, 1.0, cost, choice, Double.POSITIVE_INFINITY)) seeded = true;
                    }
                    if (seeded) seeds[seedCount++] = v;
                }
                cache.settled = relaxFromSeeds(global, 1.0, cost, choice, Double.POSITIVE_INFINITY,
                        seeds, seedCount, false);
                return cache.settled;
            } finally {
                for (int i = 0; i < invalidCount; i++) invalid[invalidList[i]] = false;
            }
        }

        private RegionTopology regionTopology() {
            if (regionTopoVersion != regionVersion) {
                regionClosedTopo = null;
                regionFullTopo = null;
                regionTopoVersion = regionVersion;
            }
            if (!extendRegion) {
                if (regionClosedTopo == null) {
                    regionClosedTopo = buildRegionTopology(sharedRegion(), sharedRegionLength());
                }
                return regionClosedTopo;
            }
            if (regionFullTopo == null) {
                regionFullTopo = buildRegionTopology(sharedRegion(), sharedRegionLength());
            }
            return regionFullTopo;
        }

        private RegionTopology buildRegionTopology(int[] patterns, int m) {
            int n = index.keys.size();
            int targetId = index.keyId(target);
            if (localKeyStamp == null || localKeyStamp.length < n) {
                localKeyStamp = new int[n];
                localKeyId = new int[n];
            }
            if (++localStamp == 0) {
                Arrays.fill(localKeyStamp, 0);
                localStamp = 1;
            }
            int stamp = localStamp;
            int[] keyStamp = localKeyStamp, keyId = localKeyId;
            int[] outArr = index.out, needStartIdx = index.needStart, needKeyIdx = index.needKey;
            int[] sideStartIdx = index.sideStart, sideKeyIdx = index.sideKey;
            int[] useStartIdx = index.useStart, useKeyIdx = index.useKey, execIdx = index.executionCost;
            double[] useAmountIdx = index.useAmount, outAmountIdx = index.outAmount, selfUseIdx = index.selfUseAmount;
            if (localToGlobal == null || localToGlobal.length < 64) localToGlobal = new int[64];
            int[] regOut = new int[m];
            int[] regNeedCount = new int[m];
            boolean[] introducesKey = new boolean[m];
            int localN = 0;
            keyStamp[targetId] = stamp;
            keyId[targetId] = 0;
            localToGlobal[localN++] = targetId;
            int needEdgeCount = 0, sideEdgeCount = 0, useEdgeCount = 0, zeroNeedCount = 0;
            for (int ri = 0; ri < m; ri++) {
                int p = patterns[ri];
                int beforeN = localN;
                int out = outArr[p];
                if (keyStamp[out] != stamp) {
                    keyStamp[out] = stamp;
                    keyId[out] = localN;
                    if (localN == localToGlobal.length) localToGlobal = Arrays.copyOf(localToGlobal, localN * 2);
                    localToGlobal[localN++] = out;
                }
                regOut[ri] = keyId[out];
                int ns = needStartIdx[p], ne = needStartIdx[p + 1];
                int nc = ne - ns;
                regNeedCount[ri] = nc;
                if (nc == 0) zeroNeedCount++;
                needEdgeCount += nc;
                for (int j = ns; j < ne; j++) {
                    int u = needKeyIdx[j];
                    if (keyStamp[u] != stamp) {
                        keyStamp[u] = stamp;
                        keyId[u] = localN;
                        if (localN == localToGlobal.length) localToGlobal = Arrays.copyOf(localToGlobal, localN * 2);
                        localToGlobal[localN++] = u;
                    }
                }
                int ss = sideStartIdx[p], se = sideStartIdx[p + 1];
                sideEdgeCount += se - ss;
                for (int j = ss; j < se; j++) {
                    int s = sideKeyIdx[j];
                    if (keyStamp[s] != stamp) {
                        keyStamp[s] = stamp;
                        keyId[s] = localN;
                        if (localN == localToGlobal.length) localToGlobal = Arrays.copyOf(localToGlobal, localN * 2);
                        localToGlobal[localN++] = s;
                    }
                }
                useEdgeCount += useStartIdx[p + 1] - useStartIdx[p];
                introducesKey[ri] = localN > beforeN;
            }
            int[] toGlobal = Arrays.copyOf(localToGlobal, localN);
            int[] identitySeq = new int[localN];
            for (int k = 0; k < localN; k++) identitySeq[k] = k;
            int[] head = new int[localN + 1];
            int[] regNeedStart = new int[m + 1];
            int[] regNeedKey = new int[needEdgeCount];
            int[] regSideStart = new int[m + 1];
            int[] regSideKey = new int[sideEdgeCount];
            int[] regUseStart = new int[m + 1];
            int[] regUseKey = new int[useEdgeCount];
            double[] regUseAmount = new double[useEdgeCount];
            double[] regOutAmount = new double[m];
            double[] regSelfUse = selfUseIdx == null ? null : new double[m];
            int[] regExecCost = new int[m];
            int[] zeroNeed = new int[zeroNeedCount];
            int needAt = 0, sideAt = 0, useAt = 0, zeroAt = 0;
            boolean hasZeroExternal = false;
            boolean checkZeroExt = index.zeroExternalUsePatterns.length > 0;
            for (int ri = 0; ri < m; ri++) {
                int p = patterns[ri];
                regNeedStart[ri] = needAt;
                if (regNeedCount[ri] == 0) zeroNeed[zeroAt++] = ri;
                for (int j = needStartIdx[p], ne = needStartIdx[p + 1]; j < ne; j++) {
                    int rk = keyId[needKeyIdx[j]];
                    regNeedKey[needAt++] = rk;
                    head[rk + 1]++;
                }
                regSideStart[ri] = sideAt;
                for (int j = sideStartIdx[p], se = sideStartIdx[p + 1]; j < se; j++) {
                    regSideKey[sideAt++] = keyId[sideKeyIdx[j]];
                }
                regUseStart[ri] = useAt;
                int us = useStartIdx[p], ue = useStartIdx[p + 1];
                for (int j = us; j < ue; j++) {
                    regUseKey[useAt] = keyId[useKeyIdx[j]];
                    regUseAmount[useAt] = useAmountIdx[j];
                    useAt++;
                }
                regOutAmount[ri] = outAmountIdx[p];
                regExecCost[ri] = execIdx[p];
                if (regSelfUse != null) regSelfUse[ri] = selfUseIdx[p];
                if (checkZeroExt && !hasZeroExternal) {
                    double self = regSelfUse == null ? 0.0 : regSelfUse[ri];
                    if ((ue - us) - (self > 0.0 ? 1 : 0) == 0) hasZeroExternal = true;
                }
            }
            regNeedStart[m] = needAt;
            regSideStart[m] = sideAt;
            regUseStart[m] = useAt;
            for (int k = 0; k < localN; k++) head[k + 1] += head[k];
            int[] fill = Arrays.copyOf(head, localN);
            int[] consumer = new int[needEdgeCount];
            for (int ri = 0; ri < m; ri++) {
                for (int j = regNeedStart[ri], ne = regNeedStart[ri + 1]; j < ne; j++) {
                    consumer[fill[regNeedKey[j]]++] = ri;
                }
            }
            return new RegionTopology(patterns, m, localN, toGlobal, identitySeq, regOut, regNeedCount,
                    regNeedStart, regNeedKey, regSideStart, regSideKey, regUseStart, regUseKey,
                    regUseAmount, regOutAmount, regSelfUse, regExecCost, head, consumer, zeroNeed,
                    introducesKey, hasZeroExternal);
        }

        private int findDisabledPositions(RegionTopology topo, int[] withdrawn, int[] disabledOut) {
            int[] pats = topo.patterns;
            int rLen = topo.patternCount;
            int wLen = withdrawn.length;
            if (wLen == 1) {
                int w0 = withdrawn[0];
                for (int ri = 0; ri < rLen; ri++) {
                    if (pats[ri] == w0) {
                        disabledOut[0] = ri;
                        return 1;
                    }
                }
                return 0;
            }
            int count = 0;
            for (int ri = 0; ri < rLen; ri++) {
                int p = pats[ri];
                for (int j = 0; j < wLen; j++) {
                    if (p == withdrawn[j]) {
                        disabledOut[count++] = ri;
                        if (count == wLen) return count;
                        break;
                    }
                }
            }
            return count;
        }

        private int prepareActiveKeyStamp(int regN) {
            if (localRkStamp == null || localRkStamp.length < regN) {
                localRkStamp = new int[regN];
                localActiveSeq = new int[regN];
            }
            if (++localRkStampGen == 0) {
                Arrays.fill(localRkStamp, 0);
                localRkStampGen = 1;
            }
            return localRkStampGen;
        }

        private static int appendStampedKeys(int[] keys, int from, int to, int stamp, int[] rkStamp,
                int[] seq, int activeN) {
            for (int j = from; j < to; j++) {
                int u = keys[j];
                if (rkStamp[u] != stamp) {
                    rkStamp[u] = stamp;
                    seq[activeN++] = u;
                }
            }
            return activeN;
        }

        private int computeActiveKeyOrder(RegionTopology topo, int[] disabled, int disabledCount) {
            int stamp = prepareActiveKeyStamp(topo.keyCount);
            int[] rkStamp = localRkStamp;
            int[] seq = localActiveSeq;
            int activeN = 0;
            rkStamp[0] = stamp;
            seq[activeN++] = 0;
            int[] out = topo.out, needStart = topo.needStart, needKey = topo.needKey;
            int[] sideStart = topo.sideStart, sideKey = topo.sideKey;
            int rLen = topo.patternCount;
            int nextDisIdx = 0;
            int nextDis = disabledCount > 0 ? disabled[0] : -1;
            for (int ri = 0; ri < rLen; ri++) {
                if (ri == nextDis) {
                    nextDis = ++nextDisIdx < disabledCount ? disabled[nextDisIdx] : -1;
                    continue;
                }
                int ro = out[ri];
                if (rkStamp[ro] != stamp) { rkStamp[ro] = stamp; seq[activeN++] = ro; }
                activeN = appendStampedKeys(needKey, needStart[ri], needStart[ri + 1], stamp, rkStamp, seq, activeN);
                activeN = appendStampedKeys(sideKey, sideStart[ri], sideStart[ri + 1], stamp, rkStamp, seq, activeN);
            }
            return activeN;
        }

        private boolean localWorthwhileExcluding(int[] withdrawn) {
            RegionTopology topo = regionTopology();
            int[] disabled = withdrawn.length <= disabledPosBuf.length
                    ? disabledPosBuf : new int[withdrawn.length];
            int disabledCount = findDisabledPositions(topo, withdrawn, disabled);
            return localWorthwhileTopology(topo, disabled, disabledCount);
        }

        /**
         * Compact O(|region|) reachability and dual-bound check for withdraw() without allocating
         * or scanning full-graph O(n) arrays.
         */
        private boolean localWorthwhile(int[] patterns) {
            return localWorthwhile(patterns, patterns.length);
        }

        private boolean localWorthwhile(int[] patterns, int m) {
            return localWorthwhileTopology(buildRegionTopology(patterns, m), null, 0);
        }

        private boolean localWorthwhileTopology(RegionTopology topo, int[] disabled, int disabledCount) {
            int regN = topo.keyCount;
            int rLen = topo.patternCount;
            boolean orderIntact = true;
            for (int i = 0; i < disabledCount; i++) {
                if (topo.introducesKey[disabled[i]]) {
                    orderIntact = false;
                    break;
                }
            }
            int activeN;
            int[] activeSeq;
            if (orderIntact) {
                activeN = regN;
                activeSeq = topo.identitySeq;
            } else {
                activeN = computeActiveKeyOrder(topo, disabled, disabledCount);
                activeSeq = localActiveSeq;
            }
            if (missingScratch == null || missingScratch.length < rLen) missingScratch = new int[Math.max(16, rLen)];
            int[] missing = missingScratch;
            System.arraycopy(topo.needCount, 0, missing, 0, rLen);
            for (int i = 0; i < disabledCount; i++) missing[disabled[i]] = -1;
            if (localAvail == null || localAvail.length < regN) {
                localAvail = new boolean[regN];
                localSide = new boolean[regN];
                localProduced = new boolean[regN];
                localQueue = new int[regN];
                localCost = new double[regN];
                localLimited = new int[regN];
                localZeroSeeds = new int[regN];
            } else {
                Arrays.fill(localAvail, 0, regN, false);
                Arrays.fill(localSide, 0, regN, false);
                Arrays.fill(localProduced, 0, regN, false);
            }
            if (localFired == null || localFired.length < rLen) {
                localFired = new boolean[Math.max(16, rLen)];
                localOrder = new int[Math.max(16, rLen)];
            } else {
                Arrays.fill(localFired, 0, rLen, false);
            }
            boolean[] avail = localAvail, side = localSide, produced = localProduced, fired = localFired;
            int[] queue = localQueue, order = localOrder, limitedLocal = localLimited;
            int[] toGlobal = topo.toGlobal, head = topo.head, consumer = topo.consumer;
            int[] regOut = topo.out, sideStart = topo.sideStart, sideKey = topo.sideKey;
            int qh = 0, qt = 0, limitedCount = 0;
            for (int i = 0; i < activeN; i++) {
                int rk = activeSeq[i];
                if (limits[toGlobal[rk]] > 0) {
                    limitedLocal[limitedCount++] = rk;
                    avail[rk] = true;
                    queue[qt++] = rk;
                }
            }
            if (readyScratch == null) readyScratch = new IntBuf();
            var ready = readyScratch;
            ready.size = 0;
            for (int ri : topo.zeroNeed) if (missing[ri] == 0) ready.add(ri);
            int readyAt = 0, firedCount = 0;
            while (readyAt < ready.size || qh < qt) {
                PlanningCancellation.check();
                while (readyAt < ready.size) {
                    int ri = ready.data[readyAt++];
                    fired[ri] = true;
                    order[firedCount++] = ri;
                    int lo = regOut[ri];
                    produced[lo] = true;
                    if (!avail[lo]) {
                        avail[lo] = true;
                        queue[qt++] = lo;
                    }
                    for (int j = sideStart[ri], se = sideStart[ri + 1]; j < se; j++) {
                        int ls = sideKey[j];
                        side[ls] = true;
                        if (!avail[ls]) {
                            avail[ls] = true;
                            queue[qt++] = ls;
                        }
                    }
                }
                if (qh < qt) {
                    int lk = queue[qh++];
                    for (int j = head[lk], end = head[lk + 1]; j < end; j++)
                        if (--missing[consumer[j]] == 0) ready.add(consumer[j]);
                }
            }
            if (!avail[0]) return false;

            double[] cost = localCost;
            // Free-stock pass.
            Arrays.fill(cost, 0, regN, Double.POSITIVE_INFINITY);
            for (int i = 0; i < limitedCount; i++) cost[limitedLocal[i]] = 0.0;
            for (int lk = 0; lk < regN; lk++) if (side[lk]) cost[lk] = 0.0;
            relaxLocal(topo, activeSeq, activeN, fired, order, firedCount, 1.0, cost, null, 0, true);
            boolean hadFreeInf = false;
            for (int lk = 0; lk < regN; lk++) if (avail[lk] && Double.isInfinite(cost[lk])) {
                hadFreeInf = true;
                break;
            }
            double scale = settleLocal(topo, order, firedCount, avail, cost);
            double freeBound = Double.isInfinite(scale) ? 0.0 : amount * cost[0] / scale;
            boolean anyLimitedProduced = false;
            if (!availableStock) {
                for (int i = 0; i < limitedCount; i++) {
                    if (produced[limitedLocal[i]]) {
                        anyLimitedProduced = true;
                        break;
                    }
                }
            }
            long localExecBound;
            if (availableStock || (!anyLimitedProduced && !hadFreeInf)) {
                localExecBound = Math.max(0L, (long) Math.ceil(freeBound * (1 - 1e-9) - 1e-9));
            } else {
                Arrays.fill(cost, 0, regN, Double.POSITIVE_INFINITY);
                for (int lk = 0; lk < regN; lk++) if (side[lk] || avail[lk] && !produced[lk]) cost[lk] = 0.0;
                boolean settled = relaxLocal(topo, activeSeq, activeN, fired, order, firedCount, 1.0, cost, null, 0, true);
                int zeroCount = 0;
                for (int i = 0; i < activeN; i++) {
                    int lk = activeSeq[i];
                    if (avail[lk] && Double.isInfinite(cost[lk])) {
                        cost[lk] = 0.0;
                        localZeroSeeds[zeroCount++] = lk;
                    }
                }
                if (zeroCount > 0) {
                    if (settled) relaxLocal(topo, activeSeq, activeN, fired, order, firedCount, 1.0, cost,
                            localZeroSeeds, zeroCount, false);
                    else relaxLocal(topo, activeSeq, activeN, fired, order, firedCount, 1.0, cost, null, 0, true);
                }
                scale = settleLocal(topo, order, firedCount, avail, cost);
                double charged = amount * cost[0];
                for (int i = 0; i < limitedCount; i++) {
                    int lk = limitedLocal[i];
                    charged -= limits[toGlobal[lk]] * cost[lk] * (1 + 1e-9);
                }
                double bound = Math.max(freeBound, Double.isInfinite(scale) ? 0.0 : charged / scale);
                localExecBound = Math.max(0L, (long) Math.ceil(bound * (1 - 1e-9) - 1e-9));
            }
            long current = bestExecutionCount();
            if (localExecBound <= current - minimumGain(current)) return true;
            if (localExecBound > current) return false;
            long currentStock = bestStockCount();
            if (currentStock == 0) return false;

            // Stock-unit bound on the same compact local graph.
            Arrays.fill(cost, 0, regN, Double.POSITIVE_INFINITY);
            for (int i = 0; i < limitedCount; i++) cost[limitedLocal[i]] = 1.0;
            for (int lk = 0; lk < regN; lk++) if (side[lk]) cost[lk] = 0.0;
            boolean exact = relaxLocal(topo, activeSeq, activeN, fired, order, firedCount, 0.0, cost, null, 0, true);
            for (int lk = 0; lk < regN; lk++) if (avail[lk] && Double.isInfinite(cost[lk])) cost[lk] = 0.0;
            int[] useStart = topo.useStart, useKey = topo.useKey;
            double[] useAmount = topo.useAmount, outAmount = topo.outAmount;
            for (int i = 0; i < firedCount && exact; i++) {
                int ri = order[i];
                double consumed = 0.0;
                for (int j = useStart[ri], ue = useStart[ri + 1]; j < ue; j++)
                    consumed += cost[useKey[j]] * useAmount[j];
                exact = cost[regOut[ri]] * outAmount[ri] <= consumed * (1 + 1e-9) + 1e-9;
            }
            long localStockBound = exact ? Math.max(0L, (long) Math.ceil(amount * cost[0] * (1 - 1e-9) - 1e-9)) : 0L;
            return localStockBound < currentStock;
        }

        private boolean relaxLocal(RegionTopology topo, int[] activeSeq, int activeN,
                boolean[] fired, int[] order, int firedCount, double work, double[] cost,
                int[] seeds, int seedCount, boolean relaxZeroExternal) {
            int regN = topo.keyCount;
            int ringLength = regN + 1;
            if (localRing == null || localRing.length < ringLength) localRing = new int[ringLength];
            if (localQueued == null || localQueued.length < regN) localQueued = new boolean[regN];
            boolean contractCycles = work > 0.0;
            int[] parentPat = null, trigger = null, updCount = null;
            if (contractCycles) {
                if (localParentPat == null || localParentPat.length < regN) {
                    localParentPat = new int[regN];
                    localTrigger = new int[regN];
                    localUpdCount = new int[regN];
                }
                parentPat = localParentPat;
                trigger = localTrigger;
                updCount = localUpdCount;
                Arrays.fill(parentPat, 0, regN, -1);
                Arrays.fill(trigger, 0, regN, -1);
                Arrays.fill(updCount, 0, regN, 0);
            }
            int[] ring = localRing;
            boolean[] queued = localQueued;
            int[] head = topo.head, consumer = topo.consumer, regOut = topo.out;
            int[] useStart = topo.useStart, useKey = topo.useKey, execCosts = topo.execCost;
            double[] useAmount = topo.useAmount, outAmount = topo.outAmount, selfUse = topo.selfUse;
            int rHead = 0, rTail = 0, rSize = 0;
            try {
                if (seeds != null) {
                    for (int i = 0; i < seedCount; i++) {
                        int lk = seeds[i];
                        if (queued[lk] || !Double.isFinite(cost[lk])) continue;
                        queued[lk] = true;
                        if (rSize > 0 && cost[lk] < cost[ring[rHead]]) {
                            rHead = rHead == 0 ? ringLength - 1 : rHead - 1;
                            ring[rHead] = lk;
                        } else {
                            ring[rTail] = lk;
                            rTail = rTail + 1 == ringLength ? 0 : rTail + 1;
                        }
                        rSize++;
                    }
                } else {
                    for (int i = 0; i < activeN; i++) {
                        int lk = activeSeq[i];
                        double c = cost[lk];
                        if (!Double.isFinite(c)) continue;
                        queued[lk] = true;
                        if (c == 0.0 && rSize > 0 && cost[ring[rHead]] > 0.0) {
                            rHead = rHead == 0 ? ringLength - 1 : rHead - 1;
                            ring[rHead] = lk;
                        } else {
                            ring[rTail] = lk;
                            rTail = rTail + 1 == ringLength ? 0 : rTail + 1;
                        }
                        rSize++;
                    }
                }
                if (relaxZeroExternal && topo.hasZeroExternalUse) {
                    for (int i = 0; i < firedCount; i++) {
                        int ri = order[i];
                        int from = useStart[ri], inputEnd = useStart[ri + 1];
                        double self = selfUse == null ? 0.0 : selfUse[ri];
                        if ((inputEnd - from) - (self > 0.0 ? 1 : 0) != 0) continue;
                        int lo = regOut[ri];
                        if (relaxLocalPattern(ri, lo, work, cost, outAmount, useStart, useKey,
                                useAmount, execCosts, selfUse)) {
                            if (contractCycles) { parentPat[lo] = ri; trigger[lo] = -1; }
                            if (!queued[lo]) {
                                queued[lo] = true;
                                if (rSize > 0 && cost[lo] < cost[ring[rHead]]) {
                                    rHead = rHead == 0 ? ringLength - 1 : rHead - 1;
                                    ring[rHead] = lo;
                                } else {
                                    ring[rTail] = lo;
                                    rTail = rTail + 1 == ringLength ? 0 : rTail + 1;
                                }
                                rSize++;
                            }
                        }
                    }
                }
                long budget = (work == 0.0 ? 8L : 16L) * firedCount + 1024;
                while (rSize > 0 && budget > 0) {
                    if ((budget & 4095) == 0) PlanningCancellation.check();
                    int lk = ring[rHead];
                    rHead = rHead + 1 == ringLength ? 0 : rHead + 1;
                    rSize--;
                    queued[lk] = false;
                    double ck = cost[lk];
                    for (int j = head[lk], end = head[lk + 1]; j < end && budget > 0; j++) {
                        int ri = consumer[j];
                        if (!fired[ri]) continue;
                        budget--;
                        int lo = regOut[ri];
                        boolean improved;
                        if (execCosts[ri] == 0) {
                            if (ck < cost[lo]) {
                                cost[lo] = ck;
                                improved = true;
                            } else {
                                improved = false;
                            }
                        } else {
                            improved = relaxLocalPattern(ri, lo, work, cost, outAmount, useStart, useKey,
                                    useAmount, execCosts, selfUse);
                        }
                        if (!improved) continue;
                        if (contractCycles) {
                            parentPat[lo] = ri;
                            trigger[lo] = lk;
                            int uc = ++updCount[lo];
                            if (uc >= 4 && (uc & 3) == 0) {
                                int packed = contractLocalCycle(lo, lk, ri, work, cost, parentPat, trigger,
                                        outAmount, useStart, useKey, useAmount, execCosts, selfUse,
                                        ring, queued, ringLength, rHead, rTail, rSize);
                                if (packed != 0) {
                                    rHead = cycHeadOut;
                                    rTail = cycTailOut;
                                    rSize = cycSizeOut;
                                }
                            }
                        }
                        if (!queued[lo]) {
                            queued[lo] = true;
                            if (rSize > 0 && cost[lo] < cost[ring[rHead]]) {
                                rHead = rHead == 0 ? ringLength - 1 : rHead - 1;
                                ring[rHead] = lo;
                            } else {
                                ring[rTail] = lo;
                                rTail = rTail + 1 == ringLength ? 0 : rTail + 1;
                            }
                            rSize++;
                        }
                    }
                }
                return rSize == 0;
            } finally {
                while (rSize > 0) {
                    queued[ring[rHead]] = false;
                    rHead = rHead + 1 == ringLength ? 0 : rHead + 1;
                    rSize--;
                }
            }
        }

        private int cycHeadOut, cycTailOut, cycSizeOut;

        private int contractLocalCycle(int lo, int lk, int ri, double work, double[] cost,
                int[] parentPat, int[] trigger, double[] outAmount, int[] useStart, int[] useKey,
                double[] useAmount, int[] execCosts, double[] selfUse,
                int[] ring, boolean[] queued, int ringLength, int rHead, int rTail, int rSize) {
            int[] cycNodes = cycNodesScratch, cycPats = cycPatsScratch;
            int len = 0, cur = lk;
            cycNodes[0] = lo; cycPats[0] = ri;
            boolean found = false;
            while (cur >= 0 && len < 32) {
                if (cur == lo) { found = true; break; }
                int cp = parentPat[cur];
                if (cp < 0) break;
                len++; cycNodes[len] = cur; cycPats[len] = cp;
                cur = trigger[cur];
            }
            if (!found || len < 1) return 0;
            double A = 1.0, B = 0.0;
            for (int step = 0; step <= len; step++) {
                int node = cycNodes[step];
                int nextNode = step == len ? lo : cycNodes[step + 1];
                int pat = cycPats[step];
                double sAmt = selfUse == null ? 0.0 : selfUse[pat];
                double d = outAmount[pat] - sAmt;
                if (d <= 0.0) return 0;
                double edgeCoeff = 0.0, other = work * execCosts[pat];
                for (int u = useStart[pat], ue = useStart[pat + 1]; u < ue; u++) {
                    int lu = useKey[u];
                    if (sAmt > 0.0 && lu == node) continue;
                    if (lu == nextNode) edgeCoeff += useAmount[u];
                    else other += cost[lu] * useAmount[u];
                }
                if (edgeCoeff <= 0.0 || !Double.isFinite(other)) return 0;
                B += A * (other / d);
                A *= (edgeCoeff / d);
            }
            if (!(A > 0.0 && A < 1.0 - 1e-12 && Double.isFinite(B))) return 0;
            double fixed = B / (1.0 - A);
            if (!(fixed < cost[lo])) return 0;
            cost[lo] = fixed;
            double cNext = fixed;
            for (int step = len; step >= 1; step--) {
                int node = cycNodes[step];
                int nextNode = step == len ? lo : cycNodes[step + 1];
                int pat = cycPats[step];
                double sAmt = selfUse == null ? 0.0 : selfUse[pat];
                double d = outAmount[pat] - sAmt;
                double val = work * execCosts[pat];
                for (int u = useStart[pat], ue = useStart[pat + 1]; u < ue; u++) {
                    int lu = useKey[u];
                    if (sAmt > 0.0 && lu == node) continue;
                    val += (lu == nextNode ? cNext : cost[lu]) * useAmount[u];
                }
                val /= d;
                if (val < cost[node]) {
                    cost[node] = val;
                    cNext = val;
                    if (!queued[node]) {
                        queued[node] = true;
                        if (rSize > 0 && val < cost[ring[rHead]]) {
                            rHead = rHead == 0 ? ringLength - 1 : rHead - 1;
                            ring[rHead] = node;
                        } else {
                            ring[rTail] = node;
                            rTail = rTail + 1 == ringLength ? 0 : rTail + 1;
                        }
                        rSize++;
                    }
                } else {
                    cNext = cost[node];
                }
            }
            cycHeadOut = rHead; cycTailOut = rTail; cycSizeOut = rSize;
            return 1;
        }

        private static boolean relaxLocalPattern(int ri, int lo, double work, double[] cost,
                double[] outAmount, int[] useStart, int[] useKey, double[] useAmount,
                int[] execCosts, double[] selfUse) {
            double outCost = cost[lo];
            if (outCost == 0.0) return false;
            int execCost = execCosts[ri];
            double threshold = execCost == 0 ? outCost : outCost * (1 - 1e-12);
            double value = work * execCost;
            int from = useStart[ri], inputEnd = useStart[ri + 1];
            double self = selfUse == null ? 0.0 : selfUse[ri];
            double denom = outAmount[ri];
            if (self > 0.0) {
                return relaxLocalPatternSelfUse(lo, threshold, value, denom - self, from, inputEnd,
                        cost, useKey, useAmount);
            }
            if (inputEnd - from == 1) {
                value += cost[useKey[from]] * useAmount[from];
            } else if (inputEnd != from) {
                double cutoff = Math.min(Double.MAX_VALUE, threshold * denom);
                for (int j = from; j < inputEnd && value <= cutoff; j++)
                    value += cost[useKey[j]] * useAmount[j];
                if (value > cutoff) return false;
            }
            if (Double.isInfinite(value)) return false;
            value /= denom;
            if (!(value < threshold)) return false;
            cost[lo] = value;
            return true;
        }

        private static boolean relaxLocalPatternSelfUse(int lo, double threshold, double value, double denom,
                int from, int inputEnd, double[] cost, int[] useKey, double[] useAmount) {
            if (denom <= 0.0) return false;
            double cutoff = Math.min(Double.MAX_VALUE, threshold * denom);
            for (int j = from; j < inputEnd && value <= cutoff; j++) {
                int lu = useKey[j];
                if (lu == lo) continue;
                value += cost[lu] * useAmount[j];
            }
            if (value > cutoff || Double.isInfinite(value)) return false;
            value /= denom;
            if (!(value < threshold)) return false;
            cost[lo] = value;
            return true;
        }

        private static double settleLocal(RegionTopology topo, int[] order, int firedCount,
                boolean[] avail, double[] cost) {
            int regN = topo.keyCount;
            for (int lk = 0; lk < regN; lk++) if (avail[lk] && Double.isInfinite(cost[lk])) cost[lk] = 0.0;
            double scale = 1.0;
            int[] regOut = topo.out, useStart = topo.useStart, useKey = topo.useKey, execCosts = topo.execCost;
            double[] outAmount = topo.outAmount, useAmount = topo.useAmount;
            for (int i = 0; i < firedCount; i++) {
                int ri = order[i];
                int execCost = execCosts[ri];
                if (execCost == 0) {
                    double output = cost[regOut[ri]];
                    double member = cost[useKey[useStart[ri]]];
                    if (!Double.isFinite(output) || !Double.isFinite(member) || output > member)
                        return Double.POSITIVE_INFINITY;
                    continue;
                }
                double excess = cost[regOut[ri]] * outAmount[ri];
                for (int j = useStart[ri], ue = useStart[ri + 1]; j < ue; j++)
                    excess -= cost[useKey[j]] * useAmount[j];
                scale = Math.max(scale, excess / execCost * (1 + 1e-9));
            }
            return scale;
        }

        /** Stock units can reject a probe only after executions cannot improve enough. */
        private long stockBound(Prop prop) {
            if (prop.stockBoundComputed) return prop.stockBound;
            int n = index.keys.size(), t = index.keyId(target);
            // Stock units: y <= 1 on limited keys, y(out) * out <= sum y(in) * in.
            double[] units = new double[n];
            Arrays.fill(units, Double.POSITIVE_INFINITY);
            for (int key : limited) units[key] = 1;
            for (int k = 0; k < n; k++) if (prop.side[k]) units[k] = 0;
            boolean exact = relax(prop, 0, units, null);
            for (int k = 0; k < n; k++) if (prop.avail[k] && Double.isInfinite(units[k])) units[k] = 0;
            for (int i = 0; i < prop.firedCount && exact; i++) {
                int p = prop.patterns[prop.order[i]];
                double consumed = 0;
                for (int j = index.useStart[p]; j < index.useStart[p + 1]; j++)
                    consumed += units[index.useKey[j]] * index.useAmount[j];
                exact = units[index.out[p]] * index.outAmount[p] <= consumed * (1 + 1e-9) + 1e-9;
            }
            prop.stockBound = exact ? Math.max(0L, (long) Math.ceil(amount * units[t] * (1 - 1e-9) - 1e-9)) : 0L;
            prop.stockBound = Math.max(prop.stockBound, exactPotentialBound(units, 0));
            prop.stockBoundComputed = true;
            return prop.stockBound;
        }

        /**
         * Small-denominator potentials often give an exact dual certificate on ordinary DAGs.
         * Rounding only proposes the weights: original BigInteger amounts must validate every row,
         * including routes outside a local region. A failed check leaves the floating bound intact.
         */
        private long exactPotentialBound(double[] proposed, int work) {
            BigInteger scale = index.potentialScale();
            var weights = new BigInteger[index.keys.size()];
            for (int k = 0; k < weights.length; k++) {
                if ((k & 255) == 0) PlanningCancellation.check();
                double value = proposed[k] * scale.doubleValue();
                if (Double.isNaN(value) || value < 0 || value > (1L << 53)) return 0L;
                weights[k] = BigInteger.valueOf(Math.round(value));
            }
            if (work == 0) for (int k : limited)
                if (weights[k].compareTo(scale) > 0) return 0L;
            for (int p = 0; p < index.patterns.size(); p++) {
                PlanningCancellation.check();
                var pattern = index.patterns.get(p);
                if (index.stateful[p] || !pattern.byproducts().isEmpty()) return 0L;
                BigInteger cost = scale.multiply(BigInteger.valueOf((long) work * pattern.executionCost()));
                for (var input : pattern.inputs()) {
                    PlanningCancellation.check();
                    cost = cost.add(weights[index.ids.get(input.key())].multiply(input.exactAmount()));
                }
                if (weights[index.out[p]].multiply(pattern.exactOutputAmount()).compareTo(cost) > 0)
                    return 0L;
            }
            BigInteger bound = weights[index.ids.get(target)].multiply(BigInteger.valueOf(amount));
            if (work != 0) for (int k : limited)
                bound = bound.subtract(weights[k].multiply(BigInteger.valueOf(limits[k])));
            return bound.max(BigInteger.ZERO).add(scale).subtract(BigInteger.ONE).divide(scale)
                    .min(BigInteger.valueOf(Sat.SAT)).longValueExact();
        }

        /** Key-level SLF label-correcting shortest costs over reached patterns; false when work cap stops it. */
        private boolean relax(Prop prop, double work, double[] cost, int[] argmin) {
            return relax(prop, work, cost, argmin, Double.POSITIVE_INFINITY);
        }

        private boolean relax(Prop prop, double work, double[] cost, int[] argmin, double cap) {
            return relaxFromSeeds(prop, work, cost, argmin, cap, null, 0, true);
        }

        private boolean relaxFromSeeds(Prop prop, double work, double[] cost, int[] argmin, double cap,
                int[] seeds, int seedCount, boolean relaxZeroExternal) {
            int n = cost.length;
            int ringLength = n + 1;
            if (relaxationRing == null || relaxationRing.length < ringLength) relaxationRing = new int[ringLength];
            if (relaxationQueued == null || relaxationQueued.length < n) relaxationQueued = new boolean[n];
            boolean contractCycles = work > 0.0 && Double.isInfinite(cap);
            int[] parentPat = null, trigger = null, updCount = null;
            if (contractCycles) {
                if (relaxParentPat == null || relaxParentPat.length < n) {
                    relaxParentPat = new int[n];
                    relaxTrigger = new int[n];
                    relaxUpdCount = new int[n];
                }
                parentPat = relaxParentPat;
                trigger = relaxTrigger;
                updCount = relaxUpdCount;
                Arrays.fill(parentPat, 0, n, -1);
                Arrays.fill(trigger, 0, n, -1);
                Arrays.fill(updCount, 0, n, 0);
            }
            int[] ring = relaxationRing;
            boolean[] queued = relaxationQueued;
            int[] patterns = prop.patterns, consumerStart = prop.consumerStart, consumer = prop.consumer;
            boolean[] fired = prop.fired;
            int[] outputs = index.out, execCosts = index.executionCost;
            int[] useStart = index.useStart, useKey = index.useKey;
            double[] useAmount = index.useAmount, outAmount = index.outAmount, selfUse = index.selfUseAmount;
            boolean infiniteCap = Double.isInfinite(cap);
            int head = 0, tail = 0, size = 0;
            try {
                if (seeds != null) {
                    for (int i = 0; i < seedCount; i++) {
                        int k = seeds[i];
                        if (queued[k] || !Double.isFinite(cost[k])) continue;
                        queued[k] = true;
                        if (size > 0 && cost[k] < cost[ring[head]]) {
                            head = head == 0 ? ringLength - 1 : head - 1;
                            ring[head] = k;
                        } else {
                            ring[tail] = k;
                            tail = tail + 1 == ringLength ? 0 : tail + 1;
                        }
                        size++;
                    }
                } else {
                    for (int k = 0; k < n; k++) {
                        double c = cost[k];
                        if (!Double.isFinite(c)) continue;
                        queued[k] = true;
                        if (c == 0.0 && size > 0 && cost[ring[head]] > 0.0) {
                            head = head == 0 ? ringLength - 1 : head - 1;
                            ring[head] = k;
                        } else {
                            ring[tail] = k;
                            tail = tail + 1 == ringLength ? 0 : tail + 1;
                        }
                        size++;
                    }
                }
                if (relaxZeroExternal && index.zeroExternalUsePatterns.length > 0) {
                    if (prop.full) {
                        for (int p : index.zeroExternalUsePatterns) {
                            if (!fired[p]) continue;
                            if (relaxPattern(p, work, cost, argmin, cap)) {
                                int out = outputs[p];
                                if (contractCycles) { parentPat[out] = p; trigger[out] = -1; }
                                if (!queued[out]) {
                                    queued[out] = true;
                                    if (size > 0 && cost[out] < cost[ring[head]]) {
                                        head = head == 0 ? ringLength - 1 : head - 1;
                                        ring[head] = out;
                                    } else {
                                        ring[tail] = out;
                                        tail = tail + 1 == ringLength ? 0 : tail + 1;
                                    }
                                    size++;
                                }
                            }
                        }
                    } else {
                        for (int i = 0; i < prop.firedCount; i++) {
                            int p = patterns[prop.order[i]];
                            int ext = (useStart[p + 1] - useStart[p]) - (selfUse != null && selfUse[p] > 0.0 ? 1 : 0);
                            if (ext != 0) continue;
                            if (relaxPattern(p, work, cost, argmin, cap)) {
                                int out = outputs[p];
                                if (contractCycles) { parentPat[out] = p; trigger[out] = -1; }
                                if (!queued[out]) {
                                    queued[out] = true;
                                    if (size > 0 && cost[out] < cost[ring[head]]) {
                                        head = head == 0 ? ringLength - 1 : head - 1;
                                        ring[head] = out;
                                    } else {
                                        ring[tail] = out;
                                        tail = tail + 1 == ringLength ? 0 : tail + 1;
                                    }
                                    size++;
                                }
                            }
                        }
                    }
                }
                long budget = (work == 0.0 ? 8L : 16L) * prop.firedCount + 1024;
                int[] consumerMeta = infiniteCap ? prop.consumerMeta : null;
                int initialSize = size;
                size = 0; // helper owns ring cleanup from this point on
                if (consumerMeta != null) {
                    return relaxLoopCompact(prop, consumerMeta, work, cost, argmin, contractCycles,
                            parentPat, trigger, updCount, ring, queued, ringLength, head, tail, initialSize, budget);
                }
                return relaxLoopGeneric(prop, work, cost, argmin, cap, infiniteCap, contractCycles,
                        parentPat, trigger, updCount, ring, queued, ringLength, head, tail, initialSize, budget);
            } finally {
                while (size > 0) {
                    queued[ring[head]] = false;
                    head = head + 1 == ringLength ? 0 : head + 1;
                    size--;
                }
            }
        }

        private boolean relaxLoopCompact(Prop prop, int[] consumerMeta, double work, double[] cost, int[] argmin,
                boolean contractCycles, int[] parentPat, int[] trigger, int[] updCount,
                int[] ring, boolean[] queued, int ringLength, int head, int tail, int size, long budget) {
            int[] consumerStart = prop.consumerStart, consumer = prop.consumer;
            boolean[] fired = prop.fired, avail = prop.avail;
            int[] useStart = index.useStart, useKey = index.useKey;
            double[] useAmount = index.useAmount, outAmount = index.outAmount;
            boolean trackPrimary = primaryWork;
            int primarySteps = 0;
            try {
                while (size > 0 && budget > 0) {
                    if ((budget & 4095) == 0) PlanningCancellation.check();
                    int key = ring[head];
                    head = head + 1 == ringLength ? 0 : head + 1;
                    size--;
                    queued[key] = false;
                    if (!avail[key]) continue;
                    double ck = cost[key];
                    double wck = work + ck;
                    boolean finiteWck = Double.isFinite(wck);
                    for (int j = consumerStart[key], end = consumerStart[key + 1]; j < end && budget > 0; j++) {
                        int meta = consumerMeta[j];
                        int kind = meta >>> META_SHIFT;
                        int out = meta & META_OUT_MASK;
                        int p;
                        if (kind == META_TAG) {
                            budget--;
                            if (trackPrimary && (primarySteps++ & 255) == 0) chargePrimaryScan(256);
                            double oc = cost[out];
                            if (ck > oc) continue;
                            p = consumer[j];
                            if (ck < oc) {
                                cost[out] = ck;
                                if (argmin != null) argmin[out] = p;
                            } else {
                                if (argmin != null && argmin[out] >= 0 && p < argmin[out]) argmin[out] = p;
                                continue;
                            }
                        } else if (kind == META_1IN_1OUT) {
                            budget--;
                            if (trackPrimary && (primarySteps++ & 255) == 0) chargePrimaryScan(256);
                            double oc = cost[out];
                            if (oc == 0.0 || !finiteWck || wck > oc) continue;
                            p = consumer[j];
                            if (!(wck < oc * (1 - 1e-12))) {
                                if (argmin != null && wck == oc && argmin[out] >= 0 && p < argmin[out]) argmin[out] = p;
                                continue;
                            }
                            cost[out] = wck;
                            if (argmin != null) argmin[out] = p;
                        } else if (kind == META_1IN_AMT1) {
                            budget--;
                            if (trackPrimary && (primarySteps++ & 255) == 0) chargePrimaryScan(256);
                            double oc = cost[out];
                            if (oc == 0.0 || !finiteWck) continue;
                            p = consumer[j];
                            double value = wck / outAmount[p];
                            if (!(value < oc * (1 - 1e-12))) {
                                if (argmin != null && value == oc && argmin[out] >= 0 && p < argmin[out]) argmin[out] = p;
                                continue;
                            }
                            cost[out] = value;
                            if (argmin != null) argmin[out] = p;
                        } else {
                            p = consumer[j];
                            if (!fired[p]) continue;
                            budget--;
                            if (trackPrimary && (primarySteps++ & 255) == 0) chargePrimaryScan(256);
                            double oc = cost[out];
                            if (oc == 0.0) continue;
                            if (kind == META_GENERAL) {
                                if (!relaxPattern(p, work, cost, argmin, Double.POSITIVE_INFINITY)) continue;
                            } else {
                                if (kind == META_MULTI_1OUT && wck > oc) continue;
                                if (!relaxOrdinaryPattern(p, out, oc, kind == META_MULTI_1OUT, work, cost, argmin,
                                        useStart, useKey, useAmount, outAmount)) continue;
                            }
                        }
                        if (contractCycles) {
                            parentPat[out] = p;
                            trigger[out] = key;
                            int uc = ++updCount[out];
                            if (uc >= 4 && (uc & 3) == 0
                                    && contractCycle(out, key, p, work, cost, parentPat, trigger,
                                            ring, queued, ringLength, head, tail, size) != 0) {
                                head = cycHeadOut;
                                tail = cycTailOut;
                                size = cycSizeOut;
                            }
                        }
                        if (!queued[out]) {
                            queued[out] = true;
                            if (size > 0 && cost[out] < cost[ring[head]]) {
                                head = head == 0 ? ringLength - 1 : head - 1;
                                ring[head] = out;
                            } else {
                                ring[tail] = out;
                                tail = tail + 1 == ringLength ? 0 : tail + 1;
                            }
                            size++;
                        }
                    }
                }
                return size == 0;
            } finally {
                while (size > 0) {
                    queued[ring[head]] = false;
                    head = head + 1 == ringLength ? 0 : head + 1;
                    size--;
                }
            }
        }

        private static boolean relaxOrdinaryPattern(int p, int out, double oc, boolean unitOut, double work,
                double[] cost, int[] argmin, int[] useStart, int[] useKey, double[] useAmount, double[] outAmount) {
            double threshold = oc * (1 - 1e-12);
            double value = work;
            int from = useStart[p], inputEnd = useStart[p + 1];
            double denom = unitOut ? 1.0 : outAmount[p];
            if (inputEnd - from == 1) {
                value += cost[useKey[from]] * useAmount[from];
            } else if (inputEnd != from) {
                double cutoff = Math.min(Double.MAX_VALUE, unitOut ? threshold : threshold * denom);
                for (int k = from; k < inputEnd && value <= cutoff; k++)
                    value += cost[useKey[k]] * useAmount[k];
                if (value > cutoff) return false;
            }
            if (Double.isInfinite(value)) return false;
            if (!unitOut) value /= denom;
            if (!(value < threshold)) {
                if (argmin != null && value == oc && argmin[out] >= 0 && p < argmin[out]) argmin[out] = p;
                return false;
            }
            cost[out] = value;
            if (argmin != null) argmin[out] = p;
            return true;
        }

        private boolean relaxLoopGeneric(Prop prop, double work, double[] cost, int[] argmin, double cap,
                boolean infiniteCap, boolean contractCycles, int[] parentPat, int[] trigger, int[] updCount,
                int[] ring, boolean[] queued, int ringLength, int head, int tail, int size, long budget) {
            int[] patterns = prop.patterns, consumerStart = prop.consumerStart, consumer = prop.consumer;
            boolean[] fired = prop.fired;
            int[] outputs = index.out, execCosts = index.executionCost;
            int primarySteps = 0;
            try {
                while (size > 0 && budget > 0) {
                    if ((budget & 4095) == 0) PlanningCancellation.check();
                    int key = ring[head];
                    head = head + 1 == ringLength ? 0 : head + 1;
                    size--;
                    queued[key] = false;
                    double ck = cost[key];
                    for (int j = consumerStart[key], end = consumerStart[key + 1]; j < end && budget > 0; j++) {
                        int li = consumer[j];
                        if (!fired[li]) continue;
                        budget--;
                        if (primaryWork && (primarySteps++ & 255) == 0) chargePrimaryScan(256);
                        int p = patterns[li];
                        int out = outputs[p];
                        boolean improved;
                        if (infiniteCap && execCosts[p] == 0) {
                            // Pure 1:1 zero-cost tag edge: avoid index indirection and division.
                            double oc = cost[out];
                            if (ck < oc) {
                                cost[out] = ck;
                                if (argmin != null) argmin[out] = p;
                                improved = true;
                            } else {
                                if (argmin != null && argmin[out] >= 0 && ck == oc && p < argmin[out]) argmin[out] = p;
                                improved = false;
                            }
                        } else {
                            improved = relaxPattern(p, work, cost, argmin, cap);
                        }
                        if (!improved) continue;
                        if (contractCycles) {
                            parentPat[out] = p;
                            trigger[out] = key;
                            int uc = ++updCount[out];
                            if (uc >= 4 && (uc & 3) == 0
                                    && contractCycle(out, key, p, work, cost, parentPat, trigger,
                                            ring, queued, ringLength, head, tail, size) != 0) {
                                head = cycHeadOut;
                                tail = cycTailOut;
                                size = cycSizeOut;
                            }
                        }
                        if (!queued[out]) {
                            queued[out] = true;
                            if (size > 0 && cost[out] < cost[ring[head]]) {
                                head = head == 0 ? ringLength - 1 : head - 1;
                                ring[head] = out;
                            } else {
                                ring[tail] = out;
                                tail = tail + 1 == ringLength ? 0 : tail + 1;
                            }
                            size++;
                        }
                    }
                }
                return size == 0;
            } finally {
                while (size > 0) {
                    queued[ring[head]] = false;
                    head = head + 1 == ringLength ? 0 : head + 1;
                    size--;
                }
            }
        }

        private int contractCycle(int out, int key, int p, double work, double[] cost,
                int[] parentPat, int[] trigger, int[] ring, boolean[] queued,
                int ringLength, int head, int tail, int size) {
            int[] cycNodes = cycNodesScratch, cycPats = cycPatsScratch;
            int len = 0, cur = key;
            cycNodes[0] = out; cycPats[0] = p;
            boolean found = false;
            while (cur >= 0 && len < 32) {
                if (cur == out) { found = true; break; }
                int cp = parentPat[cur];
                if (cp < 0) break;
                len++; cycNodes[len] = cur; cycPats[len] = cp;
                cur = trigger[cur];
            }
            if (!found || len < 1) return 0;
            int[] useStart = index.useStart, useKey = index.useKey, execCosts = index.executionCost;
            double[] useAmount = index.useAmount, outAmount = index.outAmount, selfUse = index.selfUseAmount;
            double A = 1.0, B = 0.0;
            for (int step = 0; step <= len; step++) {
                int node = cycNodes[step];
                int nextNode = step == len ? out : cycNodes[step + 1];
                int pat = cycPats[step];
                double sAmt = selfUse == null ? 0.0 : selfUse[pat];
                double d = outAmount[pat] - sAmt;
                if (d <= 0.0) return 0;
                double edgeCoeff = 0.0, other = work * execCosts[pat];
                for (int u = useStart[pat], ue = useStart[pat + 1]; u < ue; u++) {
                    int uk = useKey[u];
                    if (sAmt > 0.0 && uk == node) continue;
                    if (uk == nextNode) edgeCoeff += useAmount[u];
                    else other += cost[uk] * useAmount[u];
                }
                if (edgeCoeff <= 0.0 || !Double.isFinite(other)) return 0;
                B += A * (other / d);
                A *= (edgeCoeff / d);
            }
            if (!(A > 0.0 && A < 1.0 - 1e-12 && Double.isFinite(B))) return 0;
            double fixed = B / (1.0 - A);
            if (!(fixed < cost[out])) return 0;
            cost[out] = fixed;
            double cNext = fixed;
            for (int step = len; step >= 1; step--) {
                int node = cycNodes[step];
                int nextNode = step == len ? out : cycNodes[step + 1];
                int pat = cycPats[step];
                double sAmt = selfUse == null ? 0.0 : selfUse[pat];
                double d = outAmount[pat] - sAmt;
                double val = work * execCosts[pat];
                for (int u = useStart[pat], ue = useStart[pat + 1]; u < ue; u++) {
                    int uk = useKey[u];
                    if (sAmt > 0.0 && uk == node) continue;
                    val += (uk == nextNode ? cNext : cost[uk]) * useAmount[u];
                }
                val /= d;
                if (val < cost[node]) {
                    cost[node] = val;
                    cNext = val;
                    if (!queued[node]) {
                        queued[node] = true;
                        if (size > 0 && val < cost[ring[head]]) {
                            head = head == 0 ? ringLength - 1 : head - 1;
                            ring[head] = node;
                        } else {
                            ring[tail] = node;
                            tail = tail + 1 == ringLength ? 0 : tail + 1;
                        }
                        size++;
                    }
                } else {
                    cNext = cost[node];
                }
            }
            cycHeadOut = head; cycTailOut = tail; cycSizeOut = size;
            return 1;
        }

        private boolean relaxPattern(int p, double work, double[] cost, int[] argmin, double cap) {
            int out = index.out[p];
            double outCost = cost[out];
            if (outCost == 0.0 && Double.isInfinite(cap)) return false;
            int execCost = index.executionCost[p];
            double threshold = execCost == 0 ? outCost : outCost * (1 - 1e-12);
            double value = work * execCost;
            int[] useStart = index.useStart, useKey = index.useKey;
            double[] useAmount = index.useAmount, outAmount = index.outAmount;
            int from = useStart[p], inputEnd = useStart[p + 1];
            double self = index.selfUseAmount == null ? 0.0 : index.selfUseAmount[p];
            double denom = Math.min(outAmount[p], cap);
            if (self > 0.0) {
                denom -= self;
                if (denom <= 0.0) return false;
                double cutoff = Math.min(Double.MAX_VALUE, threshold * denom);
                for (int j = from; j < inputEnd && value <= cutoff; j++) {
                    int u = useKey[j];
                    if (u == out) continue;
                    value += cost[u] * useAmount[j];
                }
                if (value > cutoff) return false;
            } else if (inputEnd - from == 1) {
                value += cost[useKey[from]] * useAmount[from];
            } else if (inputEnd != from) {
                double cutoff = Math.min(Double.MAX_VALUE,
                        (Double.isFinite(cap) && argmin != null ? outCost * (1 + 1e-12) : threshold) * denom);
                // Remaining terms are non-negative. Strictly exceeding the rounded product
                // also exceeds its exact value, so the final quotient cannot beat threshold.
                // Equality still takes the original division; infinity remains rejected.
                for (int j = from; j < inputEnd && value <= cutoff; j++)
                    value += cost[useKey[j]] * useAmount[j];
                if (value > cutoff) return false;
            }
            if (Double.isInfinite(value)) return false;
            value /= denom;
            if (!(value < threshold)) {
                if (argmin != null && argmin[out] >= 0) {
                    if (Double.isFinite(cap)) {
                        if (value <= outCost * (1 + 1e-12)
                                && (outAmount[p] > outAmount[argmin[out]]
                                        || outAmount[p] == outAmount[argmin[out]] && p < argmin[out])) {
                            argmin[out] = p;
                        }
                    } else if (value == outCost && p < argmin[out]) {
                        argmin[out] = p;
                    }
                }
                return false;
            }
            cost[out] = value;
            if (argmin != null) argmin[out] = p;
            return true;
        }

        /** Scale paid rows; a violated free row cannot be repaired by any positive scaling. */
        private double settle(Prop prop, double[] cost) {
            for (int k = 0; k < cost.length; k++) if (prop.avail[k] && Double.isInfinite(cost[k])) cost[k] = 0;
            double scale = 1;
            for (int i = 0; i < prop.firedCount; i++) {
                int p = prop.patterns[prop.order[i]];
                if (index.executionCost[p] == 0) {
                    // The explicit tag factory guarantees a consumed 1:1 edge. Comparing its
                    // two potentials directly avoids rounding a zero-RHS inequality into a
                    // positive allowance. Keep the policy, but abandon this bound if unsettled.
                    double output = cost[index.out[p]];
                    double member = cost[index.useKey[index.useStart[p]]];
                    if (!Double.isFinite(output) || !Double.isFinite(member) || output > member)
                        return Double.POSITIVE_INFINITY;
                    continue;
                }
                double excess = cost[index.out[p]] * index.outAmount[p];
                for (int j = index.useStart[p]; j < index.useStart[p + 1]; j++)
                    excess -= cost[index.useKey[j]] * index.useAmount[j];
                scale = Math.max(scale, excess / index.executionCost[p] * (1 + 1e-9));
            }
            return scale;
        }

        private long minimumGain(long executions) {
            return Math.max(1L, (executions * MIN_GAIN_PERCENT + 99) / 100);
        }

        String trace() {
            var text = new StringBuilder("{\"stop\":\"").append(stop).append('"');
            if (index != null) text.append(",\"keys\":").append(index.keys.size())
                    .append(",\"patterns\":").append(index.patterns.size());
            if (global != null) text.append(",\"fired\":").append(global.firedCount);
            text.append(",\"region\":").append(regionSize);
            text.append(",\"execBound\":").append(execBound).append(",\"stockBound\":").append(stockBound);
            text.append(",\"exec0\":").append(initialExecutions).append(",\"exec1\":").append(bestExecutionCount());
            text.append(",\"stock0\":").append(initialStock).append(",\"stock1\":").append(bestStockCount());
            text.append(",\"oracle\":").append(probes - mixedProbes).append(",\"mixed\":").append(mixedProbes)
                    .append(",\"improvements\":").append(improvements);
            text.append(",\"pruned\":").append(pruned);
            text.append(",\"indexMs\":").append(indexNanos / 1e6).append(",\"propMs\":").append(propagationNanos / 1e6);
            text.append(",\"oracleMs\":[");
            for (int i = 0; i < oracleNanos.size(); i++) text.append(i == 0 ? "" : ",").append(oracleNanos.get(i) / 1e6);
            text.append("],\"totalMs\":").append((System.nanoTime() - started) / 1e6).append('}');
            return text.toString();
        }
    }

    private static final class Prop {
        boolean full;
        int[] patterns;
        int[] consumerStart;
        int[] consumer;
        int[] consumerMeta;
        boolean[] fired;
        int[] order;
        int firedCount;
        boolean[] avail;
        boolean[] side;
        boolean[] produced;
        int[] rank;
        int[] first;
        boolean targetAvailable;
        double[] cost;
        int[] argmin;
        /** First-round policy choices and costs before stock is charged a scarcity price. */
        double[] freeCost;
        int[] freeArgmin;
        boolean freeSettled;
        long execBound;
        long stockBound;
        boolean stockBoundComputed;
    }

    /** Read-only consumer adjacency in original pattern order, independent of stock and amount. */
    private record Topology(int[] patterns, int[] consumerStart, int[] consumer, int[] consumerMeta) {}

    /** 4-bit pattern-shape code in bits 28..31 of {@link Topology#consumerMeta}; output key id in bits 0..27. */
    private static final int CONSUMER_META_MIN_EDGES = 4_096;
    private static final int META_OUT_MASK = 0x0FFFFFFF;
    private static final int META_SHIFT = 28;
    private static final int META_GENERAL = 0;
    private static final int META_TAG = 1;
    private static final int META_1IN_1OUT = 2;
    private static final int META_1IN_AMT1 = 3;
    private static final int META_MULTI_1OUT = 4;
    private static final int META_ORDINARY = 5;

    /** Read-only local-region topology cached per (regionVersion, extendRegion) for withdraw() lower-bound checks. */
    private static final class RegionTopology {
        final int[] patterns;
        final int patternCount;
        final int keyCount;
        final int[] toGlobal;
        final int[] identitySeq;
        final int[] out;
        final int[] needCount;
        final int[] needStart;
        final int[] needKey;
        final int[] sideStart;
        final int[] sideKey;
        final int[] useStart;
        final int[] useKey;
        final double[] useAmount;
        final double[] outAmount;
        final double[] selfUse;
        final int[] execCost;
        final int[] head;
        final int[] consumer;
        final int[] zeroNeed;
        final boolean[] introducesKey;
        final boolean hasZeroExternalUse;

        RegionTopology(int[] patterns, int patternCount, int keyCount, int[] toGlobal, int[] identitySeq,
                int[] out, int[] needCount, int[] needStart, int[] needKey, int[] sideStart, int[] sideKey,
                int[] useStart, int[] useKey, double[] useAmount, double[] outAmount, double[] selfUse,
                int[] execCost, int[] head, int[] consumer, int[] zeroNeed, boolean[] introducesKey,
                boolean hasZeroExternalUse) {
            this.patterns = patterns;
            this.patternCount = patternCount;
            this.keyCount = keyCount;
            this.toGlobal = toGlobal;
            this.identitySeq = identitySeq;
            this.out = out;
            this.needCount = needCount;
            this.needStart = needStart;
            this.needKey = needKey;
            this.sideStart = sideStart;
            this.sideKey = sideKey;
            this.useStart = useStart;
            this.useKey = useKey;
            this.useAmount = useAmount;
            this.outAmount = outAmount;
            this.selfUse = selfUse;
            this.execCost = execCost;
            this.head = head;
            this.consumer = consumer;
            this.zeroNeed = zeroNeed;
            this.introducesKey = introducesKey;
            this.hasZeroExternalUse = hasZeroExternalUse;
        }
    }

    /** Integer view of the reachable graph, built once per request. */
    private static final class Index<K> {
        private static final int LINEAR_SLOT_LIMIT = 32;
        final List<K> keys;
        final Map<K, Integer> ids;
        final boolean primitiveIds;
        final ArrayList<CraftPattern<K>> patterns;
        private Map<K, Map<CraftPattern<K>, Integer>> widePatternIds;
        boolean choices;
        int[] out;
        int[] executionCost;
        double[] outAmount;
        boolean[] stateful;
        /** Inputs that must be present to fire: all but host-owned reusable stock. */
        int[] needStart, needKey;
        /** Consumed (non-returned) inputs, merged per key. */
        int[] useStart, useKey;
        double[] useAmount;
        /** Consumed amount of the pattern's own output key (null when no self-consuming patterns exist). */
        double[] selfUseAmount;
        /** Patterns with no consumed inputs other than their own output key. */
        int[] zeroExternalUsePatterns;
        /** Byproducts other than the output key. */
        int[] sideStart, sideKey;
        int[] producerStart, producer;
        private boolean producersInOrder;
        final boolean primaryOnly;
        private Topology fullTopology;
        private BigInteger potentialScale;

        BigInteger potentialScale() {
            if (potentialScale != null) return potentialScale;
            var scale = BigInteger.ONE;
            for (var pattern : patterns) {
                PlanningCancellation.check();
                var output = pattern.exactOutputAmount();
                scale = scale.divide(scale.gcd(output)).multiply(output);
                // This is a certificate proposal, not an admission or numeric domain limit.
                // Large denominators retain the existing floating bounds and optional search.
                if (scale.bitLength() > 20) { scale = BigInteger.ONE; break; }
            }
            potentialScale = scale;
            return scale;
        }

        private Index(int keys, int patterns, PrimaryInputIndex<K> sharedKeys, boolean primaryOnly) {
            this.primaryOnly = primaryOnly;
            this.keys = sharedKeys != null ? sharedKeys.keys
                    : keys == 0 ? new ArrayList<>() : new ArrayList<>(keys);
            if (sharedKeys != null) {
                this.ids = sharedKeys.keyIds;
                this.primitiveIds = sharedKeys.primitiveKeyIds;
            } else if (keys > PrimitiveMapOps.LARGE_THRESHOLD) {
                this.ids = PrimitiveMapOps.newKeyIdMap(keys);
                this.primitiveIds = true;
            } else {
                this.ids = keys == 0 ? new HashMap<>() : Maps.newHashMapWithExpectedSize(keys);
                this.primitiveIds = false;
            }
            this.patterns = patterns == 0 ? new ArrayList<>() : new ArrayList<>(patterns);
        }

        Topology fullTopology() {
            if (fullTopology != null) return fullTopology;
            PlanningCancellation.check();
            int n = keys.size(), m = patterns.size();
            int[] all = producersInOrder ? producer : new int[m];
            int[] head = new int[n + 1];
            for (int p = 0; p < m; p++) {
                if ((p & 4095) == 0) PlanningCancellation.check();
                if (!producersInOrder) all[p] = p;
                for (int j = needStart[p]; j < needStart[p + 1]; j++) head[needKey[j] + 1]++;
            }
            for (int k = 0; k < n; k++) head[k + 1] += head[k];
            int[] consumer = new int[head[n]];
            int[] consumerMeta = !primaryOnly && head[n] >= CONSUMER_META_MIN_EDGES && n <= META_OUT_MASK
                    ? new int[head[n]] : null;
            int[] fill = Arrays.copyOf(head, n);
            double[] selfArr = selfUseAmount;
            for (int p = 0; p < m; p++) {
                if ((p & 4095) == 0) PlanningCancellation.check();
                int ns = needStart[p], ne = needStart[p + 1];
                int meta = 0;
                if (consumerMeta != null) {
                    int o = out[p];
                    int ec = executionCost[p];
                    boolean noSelf = selfArr == null || selfArr[p] == 0.0;
                    int us = useStart[p], ue = useStart[p + 1];
                    int kind;
                    if (ec == 0 && ne - ns == 1 && ue - us == 1 && useKey[us] == needKey[ns] && noSelf) {
                        kind = META_TAG;
                    } else if (ec == 1 && noSelf) {
                        if (ne - ns == 1 && ue - us == 1 && useKey[us] == needKey[ns] && useAmount[us] == 1.0) {
                            kind = outAmount[p] == 1.0 ? META_1IN_1OUT : META_1IN_AMT1;
                        } else if (!stateful[p] && outAmount[p] == 1.0 && ue > us) {
                            kind = META_MULTI_1OUT;
                        } else {
                            kind = META_ORDINARY;
                        }
                    } else {
                        kind = META_GENERAL;
                    }
                    meta = o | (kind << META_SHIFT);
                }
                for (int j = ns; j < ne; j++) {
                    int pos = fill[needKey[j]]++;
                    consumer[pos] = p;
                    if (consumerMeta != null) consumerMeta[pos] = meta;
                }
            }
            PlanningCancellation.check();
            fullTopology = new Topology(all, head, consumer, consumerMeta);
            return fullTopology;
        }

        int keyId(K key) {
            if (primitiveIds) return PrimitiveMapOps.getKeyId(ids, key);
            Integer id = ids.get(key);
            return id == null ? -1 : id.intValue();
        }

        int patternId(CraftPattern<K> pattern) {
            int key = keyId(pattern.output());
            if (key < 0) return -1;
            int start = producerStart[key], end = producerStart[key + 1];
            if (end - start > LINEAR_SLOT_LIMIT) {
                // Most producers never occur in a witness. Index only queried wide outputs.
                if (widePatternIds == null) widePatternIds = new HashMap<>();
                var ids = widePatternIds.get(pattern.output());
                if (ids == null) {
                    ids = PrimitiveMapOps.newPatternIdMap(end - start);
                    for (int j = start; j < end; j++) {
                        if ((j & 1023) == 0) PlanningCancellation.check();
                        int id = producer[j];
                        PrimitiveMapOps.putPatternId(ids, patterns.get(id), id);
                    }
                    widePatternIds.put(pattern.output(), ids);
                }
                return PrimitiveMapOps.getPatternId(ids, pattern);
            }
            for (int j = start; j < end; j++) {
                int id = producer[j];
                if (patterns.get(id) == pattern) return id;
            }
            return -1;
        }

        private int id(K key) {
            if (primitiveIds) {
                int id = PrimitiveMapOps.getKeyId(ids, key);
                if (id < 0) {
                    id = keys.size();
                    PrimitiveMapOps.putKeyId(ids, key, id);
                    keys.add(key);
                }
                return id;
            }
            Integer id = ids.get(key);
            if (id == null) {
                int next = keys.size();
                ids.put(key, next);
                keys.add(key);
                return next;
            }
            return id.intValue();
        }

        static <K> Index<K> build(CraftGraph<K> graph, K target) {
            return build(graph, target, 0, 0, 0, 0);
        }

        static <K> Index<K> build(CraftGraph<K> graph, K target,
                int keysHint, int patternsHint, int inputsHint, int sidesHint) {
            return build(graph, target, keysHint, patternsHint, inputsHint, sidesHint, false);
        }
        static <K> Index<K> build(CraftGraph<K> graph, K target,
                int keysHint, int patternsHint, int inputsHint, int sidesHint, boolean primary) {
            return build(graph, target, keysHint, patternsHint, inputsHint, sidesHint, primary, null);
        }

        static <K> Index<K> build(CraftGraph<K> graph, K target,
                int keysHint, int patternsHint, int inputsHint, int sidesHint, boolean primary,
                PrimaryInputIndex<K> entry) {
            var builder = new IndexBuilder<>(entry, primary, keysHint, patternsHint, inputsHint, sidesHint);
            return builder.scan(graph, target) ? builder.finish() : null;
        }

        private void finishProducers() {
            int n = keys.size();
            producerStart = new int[n + 1];
            // Side outputs can number keys ahead of their primary BFS visit. Otherwise the
            // producer table is also the full propagation order, including after deduplication.
            producersInOrder = true;
            int previous = -1;
            for (int key : out) {
                producerStart[key + 1]++;
                if (key < previous) producersInOrder = false;
                previous = key;
            }
            for (int k = 0; k < n; k++) producerStart[k + 1] += producerStart[k];
            producer = new int[out.length];
            if (producersInOrder) {
                for (int p = 0; p < out.length; p++) producer[p] = p;
                return;
            }
            int[] fill = Arrays.copyOf(producerStart, n);
            for (int p = 0; p < out.length; p++) producer[fill[out[p]]++] = p;
        }

        private void finishSelfAndZeroUse() {
            int m = out.length;
            double[] selfArr = null;
            var zeroExt = new IntBuf();
            for (int p = 0; p < m; p++) {
                int from = useStart[p], end = useStart[p + 1];
                int o = out[p];
                double selfAmt = 0.0;
                for (int j = from; j < end; j++) {
                    if (useKey[j] == o) {
                        selfAmt = useAmount[j];
                        break;
                    }
                }
                if (selfAmt > 0.0) {
                    if (selfArr == null) selfArr = new double[m];
                    selfArr[p] = selfAmt;
                }
                if ((end - from) - (selfAmt > 0.0 ? 1 : 0) == 0) zeroExt.add(p);
            }
            this.selfUseAmount = selfArr;
            this.zeroExternalUsePatterns = zeroExt.toArray();
        }
    }

    private static final class IndexBuilder<K> {
        private final Index<K> index;
        private final PrimaryInputIndex<K> entry;
        private final boolean primary;
        private final boolean sharedKeys;
        private final boolean ordinaryInputs;
        private final IntBuf pending;
        private final BitSet enqueued;
        private final int[] entryToIndex;
        private final IntBuf outs, executionCosts, needStart, needKey, useStart, useKey, sideStart, sideKey;
        private final DoubleBuf outAmounts;
        private final BoolBuf states;
        private final LongBuf useAmount;

        IndexBuilder(PrimaryInputIndex<K> entry, boolean primary, int keys, int patterns, int inputs, int sides) {
            this.entry = entry;
            this.primary = primary;
            // Full pricing indexes each side key before the inputs. Primary-only skips whole
            // stateful routes. Either can change key numbering relative to the admission BFS.
            sharedKeys = entry != null && (primary ? !entry.hasStatefulInputs : sides == 0);
            ordinaryInputs = entry != null && (primary || !entry.hasStatefulInputs);
            index = new Index<>(keys, patterns, sharedKeys ? entry : null, primary);
            pending = sharedKeys ? null : new IntBuf(keys);
            enqueued = sharedKeys || entry != null ? null : new BitSet(keys);
            entryToIndex = entry != null && !sharedKeys ? new int[entry.keys.size()] : null;
            outs = new IntBuf(patterns);
            executionCosts = new IntBuf(patterns);
            outAmounts = new DoubleBuf(patterns);
            states = new BoolBuf(patterns);
            useStart = new IntBuf(patterns + 1);
            useKey = new IntBuf(inputs);
            useAmount = new LongBuf(inputs);
            needStart = ordinaryInputs ? useStart : new IntBuf(patterns + 1);
            needKey = ordinaryInputs ? useKey : new IntBuf(inputs);
            sideStart = new IntBuf(patterns + 1);
            sideKey = new IntBuf(sides);
            useStart.add(0);
            if (!ordinaryInputs) needStart.add(0);
            sideStart.add(0);
        }

        boolean scan(CraftGraph<K> graph, K target) {
            Map<Integer, IdentityHashMap<CraftPattern<K>, Boolean>> scratch = null;
            if (!sharedKeys) {
                int targetId = index.id(target);
                if (entry == null) enqueued.set(targetId);
                else entryToIndex[0] = targetId + 1;
                pending.add(0);
            }
            for (int cursor = 0; cursor < (sharedKeys ? entry.keys.size() : pending.size); cursor++) {
                PlanningCancellation.check();
                int position = sharedKeys ? cursor : pending.data[cursor];
                int keyId = entryToIndex == null ? position : entryToIndex[position] - 1;
                var routes = graph.patternsFor(index.keys.get(keyId));
                index.choices |= routes.size() > 1;
                int firstPosition = entry == null ? 0 : entry.patternStarts[position];
                int firstId = index.patterns.size();
                // Each output is visited once. Deduplicate in its contiguous range, using
                // size-bucketed scratch for wide tags so clearing stays linear in route count.
                IdentityHashMap<CraftPattern<K>, Boolean> wide = null;
                if (routes.size() > Index.LINEAR_SLOT_LIMIT) {
                    if (scratch == null) scratch = new HashMap<>();
                    wide = scratch.computeIfAbsent(Integer.numberOfLeadingZeros(routes.size()),
                            ignored -> new IdentityHashMap<>(routes.size()));
                    wide.clear();
                }
                for (int route = 0; route < routes.size(); route++) {
                    if ((route & 1023) == 1023) PlanningCancellation.check();
                    var pattern = routes.get(route);
                    if (primary && pattern.hasStatefulInputs()) continue;
                    if (wide == null ? registered(pattern, firstId) : wide.put(pattern, Boolean.TRUE) != null) continue;
                    if (!append(pattern, keyId, firstPosition + route)) return false;
                }
            }
            return true;
        }

        private boolean registered(CraftPattern<K> pattern, int firstId) {
            for (int id = firstId; id < index.patterns.size(); id++)
                if (index.patterns.get(id) == pattern) return true;
            return false;
        }

        private boolean append(CraftPattern<K> pattern, int keyId, int routePosition) {
            long produced = pattern.outputAmount();
            if (produced >= Sat.SAT) return false;
            produced = appendSides(pattern, keyId, produced);
            if (produced < 0 || !appendInputs(pattern, routePosition)) return false;
            index.patterns.add(pattern);
            outs.add(keyId);
            executionCosts.add(pattern.executionCost());
            outAmounts.add(produced);
            states.add(pattern.hasStatefulInputs());
            if (!ordinaryInputs) needStart.add(needKey.size);
            useStart.add(useKey.size);
            sideStart.add(sideKey.size);
            return true;
        }

        private long appendSides(CraftPattern<K> pattern, int keyId, long produced) {
            var byproducts = pattern.byproducts();
            int from = sideKey.size;
            var wide = !primary && byproducts.size() > Index.LINEAR_SLOT_LIMIT ? new HashSet<Integer>() : null;
            for (int slot = 0; slot < byproducts.size(); slot++) {
                if ((slot & 255) == 255) PlanningCancellation.check();
                var side = byproducts.get(slot);
                long value = side.amount();
                if (value >= Sat.SAT) return -1;
                if (primary) continue; // The surplus is checked for saturation but supplies no key.
                int sideId = index.id(side.key());
                if (sideId == keyId) produced = Sat.add(produced, value);
                else if (wide == null ? sideKey.indexOf(sideId, from) < 0 : wide.add(sideId)) sideKey.add(sideId);
            }
            return produced;
        }

        private boolean appendInputs(CraftPattern<K> pattern, int routePosition) {
            var inputs = pattern.inputs();
            int start = entry == null ? 0 : entry.inputStarts[routePosition];
            int needFrom = needKey.size, useFrom = useKey.size;
            boolean wide = inputs.size() > Index.LINEAR_SLOT_LIMIT;
            var wideNeed = wide && !ordinaryInputs ? new HashSet<Integer>() : null;
            var wideUse = wide ? new HashMap<Integer, Integer>() : null;
            for (int slot = 0; slot < inputs.size(); slot++) {
                if ((slot & 255) == 255) PlanningCancellation.check();
                var input = inputs.get(slot);
                long value = input.amount();
                if (value >= Sat.SAT) return false;
                int inputId = inputId(input, start + slot);
                if (!ordinaryInputs && input.reusableStockSource() == null
                        && (wideNeed == null ? needKey.indexOf(inputId, needFrom) < 0 : wideNeed.add(inputId)))
                    needKey.add(inputId);
                // CraftPattern includes consumed-container remainders in the side outputs.
                if (ordinaryInputs || !input.returned()) appendUse(inputId, value, useFrom, wideUse);
            }
            return true;
        }

        private int inputId(CraftInput<K> input, int slot) {
            if (entry != null) {
                int rawId = entry.inputKeys[slot];
                if (sharedKeys) return rawId;
                int id = entryToIndex[rawId];
                if (id != 0) return id - 1;
                id = index.id(entry.keys.get(rawId));
                entryToIndex[rawId] = id + 1;
                pending.add(rawId);
                return id;
            }
            int id = index.id(input.key());
            if (!enqueued.get(id)) {
                enqueued.set(id);
                pending.add(id);
            }
            return id;
        }

        private void appendUse(int id, long value, int from, HashMap<Integer, Integer> wide) {
            int at = wide == null ? useKey.indexOf(id, from) : wide.getOrDefault(id, -1);
            if (at >= 0) {
                useAmount.data[at] = Sat.add(useAmount.data[at], value);
            } else {
                if (wide != null) wide.put(id, useKey.size);
                useKey.add(id);
                useAmount.add(value);
            }
        }

        Index<K> finish() {
            index.out = outs.toArray();
            index.executionCost = executionCosts.toArray();
            index.outAmount = outAmounts.toArray();
            index.stateful = states.toArray();
            index.useStart = useStart.toArray();
            index.useKey = useKey.toArray();
            index.useAmount = useAmount.toDoubles();
            index.needStart = ordinaryInputs ? index.useStart : needStart.toArray();
            index.needKey = ordinaryInputs ? index.useKey : needKey.toArray();
            index.sideStart = sideStart.toArray();
            index.sideKey = sideKey.toArray();
            index.finishProducers();
            index.finishSelfAndZeroUse();
            return index;
        }
    }

    private static final class IntBuf {
        int[] data;
        int size;

        IntBuf() { this(16); }
        IntBuf(int capacity) { data = new int[Math.max(16, capacity)]; }

        void add(int value) {
            if (size == data.length) data = Arrays.copyOf(data, size * 2);
            data[size++] = value;
        }

        int indexOf(int value, int from) {
            for (int i = from; i < size; i++) if (data[i] == value) return i;
            return -1;
        }

        int[] toArray() {
            return size == data.length ? data : Arrays.copyOf(data, size);
        }
    }

    private static final class BoolBuf {
        boolean[] data;
        int size;

        BoolBuf(int capacity) { data = new boolean[Math.max(16, capacity)]; }

        void add(boolean value) {
            if (size == data.length) data = Arrays.copyOf(data, size * 2);
            data[size++] = value;
        }

        boolean[] toArray() {
            return size == data.length ? data : Arrays.copyOf(data, size);
        }
    }

    private static final class DoubleBuf {
        double[] data;
        int size;

        DoubleBuf(int capacity) { data = new double[Math.max(16, capacity)]; }

        void add(double value) {
            if (size == data.length) data = Arrays.copyOf(data, size * 2);
            data[size++] = value;
        }

        double[] toArray() {
            return size == data.length ? data : Arrays.copyOf(data, size);
        }
    }

    private static final class LongBuf {
        long[] data;
        int size;

        LongBuf(int capacity) { data = new long[Math.max(16, capacity)]; }

        void add(long value) {
            if (size == data.length) data = Arrays.copyOf(data, size * 2);
            data[size++] = value;
        }

        /** Cost passes used this same widening conversion at every multiply and divide. */
        double[] toDoubles() {
            double[] result = new double[size];
            for (int i = 0; i < size; i++) result[i] = data[i];
            return result;
        }
    }

    /**
     * Fewer executions may use different ordinary stock from the same inventory snapshot.
     * Equal executions require no greater material draws and less stock or net resource loss.
     * Host-private reusable stock and stateful firings retain the incumbent's constraints.
     */
    static <K> boolean improves(CraftPlan<K> best, CraftPlan<K> candidate) {
        if (!candidate.supported() || !candidate.feasible() || !candidate.missing().isEmpty()
                || !noMore(candidate.usedReusableStock(), best.usedReusableStock())
                || !statefulFirings(best).equals(statefulFirings(candidate))) return false;
        // Saving a few items is not worth hundreds of extra machine operations.
        int executions = executions(candidate).compareTo(executions(best));
        if (executions != 0) return executions < 0;
        if (!noMore(candidate.usedStock(), best.usedStock())) return false;
        var oldLoss = netLoss(best);
        var newLoss = netLoss(candidate);
        for (var entry : newLoss.entrySet())
            if (entry.getValue().compareTo(oldLoss.getOrDefault(entry.getKey(), BigInteger.ZERO)) > 0) return false;
        boolean reduced = MissingRefinement.strictlyDominates(candidate.usedStock(), best.usedStock())
                || MissingRefinement.strictlyDominates(candidate.usedReusableStock(), best.usedReusableStock());
        for (var entry : oldLoss.entrySet())
            reduced |= newLoss.getOrDefault(entry.getKey(), BigInteger.ZERO).compareTo(entry.getValue()) < 0;
        return reduced;
    }

    private static <K> boolean noMore(Map<K, Long> candidate, Map<K, Long> best) {
        for (var entry : candidate.entrySet())
            if (entry.getValue() < 0 || entry.getValue() > best.getOrDefault(entry.getKey(), 0L)) return false;
        return true;
    }

    private static <K> Map<CraftPattern<K>, Long> statefulFirings(CraftPlan<K> plan) {
        Map<CraftPattern<K>, Long> result = null;
        for (var entry : plan.firings().entrySet()) {
            if (stateful(entry.getKey())) {
                if (result == null) result = new HashMap<>();
                result.put(entry.getKey(), entry.getValue());
            }
        }
        return result == null ? Map.of() : result;
    }

    /** Catalysts, seeds, returned containers and durability carriers. */
    private static boolean stateful(CraftPattern<?> pattern) {
        return pattern.hasStatefulInputs();
    }

    private static <K> Map<K, BigInteger> netLoss(CraftPlan<K> plan) {
        var loss = new HashMap<K, BigInteger>();
        plan.firings().forEach((pattern, count) -> {
            PlanningCancellation.check();
            var times = BigInteger.valueOf(count);
            for (var input : pattern.inputs()) if (!input.returned())
                loss.merge(input.key(), input.exactAmount().multiply(times), BigInteger::add);
            loss.merge(pattern.output(), pattern.exactOutputAmount().multiply(times).negate(), BigInteger::add);
            for (var side : pattern.byproducts())
                loss.merge(side.key(), side.exactAmount().multiply(times).negate(), BigInteger::add);
        });
        loss.entrySet().removeIf(e -> e.getValue().signum() <= 0);
        return loss;
    }

    private static BigInteger executions(CraftPlan<?> plan) {
        return plan.executionCount();
    }

    private static long executionCount(CraftPlan<?> plan) {
        long total = 0;
        for (var entry : plan.firings().entrySet())
            if (entry.getKey().executionCost() != 0)
                total = Sat.add(total, Sat.mul(entry.getValue(), entry.getKey().executionCost()));
        return total;
    }

    private static long stockCount(CraftPlan<?> plan) {
        long total = 0;
        for (long count : plan.usedStock().values()) total = Sat.add(total, count);
        return total;
    }

    private static <K> List<K> dagOrder(Map<K, List<CraftPattern<K>>> patterns) {
        var edges = new LinkedHashMap<K, LinkedHashSet<K>>();
        var degree = new HashMap<K, Integer>();
        patterns.forEach((key, routes) -> {
            PlanningCancellation.check();
            var inputs = new LinkedHashSet<K>();
            for (var pattern : routes) for (var input : pattern.inputs()) inputs.add(input.key());
            edges.put(key, inputs);
            for (K input : inputs) degree.merge(input, 1, Integer::sum);
        });
        var pending = new ArrayDeque<K>();
        for (K key : patterns.keySet()) if (degree.getOrDefault(key, 0) == 0) pending.addLast(key);
        var result = new ArrayList<K>();
        while (!pending.isEmpty()) {
            PlanningCancellation.check();
            K key = pending.removeFirst();
            result.add(key);
            for (K input : edges.get(key)) if (degree.merge(input, -1, Integer::sum) == 0) pending.addLast(input);
        }
        return result.size() == patterns.size() ? result : List.of();
    }
}
