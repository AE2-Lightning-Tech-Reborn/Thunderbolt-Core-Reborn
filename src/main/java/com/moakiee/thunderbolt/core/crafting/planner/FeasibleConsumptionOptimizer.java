package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.common.collect.Maps;
import static com.moakiee.thunderbolt.core.crafting.planner.ConsumptionIndex.META_1IN_1OUT;
import static com.moakiee.thunderbolt.core.crafting.planner.ConsumptionIndex.META_1IN_AMT1;
import static com.moakiee.thunderbolt.core.crafting.planner.ConsumptionIndex.META_GENERAL;
import static com.moakiee.thunderbolt.core.crafting.planner.ConsumptionIndex.META_MULTI_1OUT;
import static com.moakiee.thunderbolt.core.crafting.planner.ConsumptionIndex.META_OUT_MASK;
import static com.moakiee.thunderbolt.core.crafting.planner.ConsumptionIndex.META_SHIFT;
import static com.moakiee.thunderbolt.core.crafting.planner.ConsumptionIndex.META_TAG;

import com.moakiee.thunderbolt.core.crafting.planner.ConsumptionIndex.IntBuf;
import com.moakiee.thunderbolt.core.crafting.planner.feedback.UnorderedByproductSafety;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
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
    /** Extra bounded probes used only by V3 to cross a rejected, higher-cost route transition. */
    static final int MAX_DETOUR_PROBES = 42;
    private static final int MAX_DETOUR_BRANCH_PROBES = 16;
    static final int MAX_V3_PROBES = MAX_PROBES + MAX_DETOUR_PROBES;
    private static final int MAX_DETOUR_SEEDS = 4;
    private static final int MAX_DETOUR_EXECUTION_MULTIPLIER = 2;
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
    private static final int V3_REGION_ALTERNATIVES = 64;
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

    record Result<K>(CraftPlan<K> plan, int probes, int improvements, int pruned,
            List<CraftPlan<K>> detourSeeds, List<String> probeTrace) {
        Result(CraftPlan<K> plan, int probes, int improvements, int pruned) {
            this(plan, probes, improvements, pruned, List.of(), List.of());
        }
    }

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

    // The first propagation uses the whole inventory. Later policies reuse
    // its arrays, so retain only the target bit from the unrestricted pass.
    record PrimaryReachability(boolean withStock, boolean[] restricted) {}

    /**
     * A cheap ordinary witness before compiling the full feedback graph. The pricing model uses
     * primary outputs only: a free byproduct is a valid dual relaxation, never a promised input.
     * Each proposed DAG is counted exactly against the original inventory and certified before use.
     * The normal planner still handles stateful recipes, mixed allocations and rejected proposals.
     */
    static <K> PrimaryResult<K> primaryPlan(CraftGraph<K> graph, K target, long amount,
            IndexCache<K> cache, IntPredicate spendWork) {
        return primaryPlan(graph, target, amount, cache, spendWork, null);
    }

    static <K> PrimaryResult<K> primaryPlan(CraftGraph<K> graph, K target, long amount,
            IndexCache<K> cache, IntPredicate spendWork, Consumer<PrimaryReachability> restricted) {
        if (amount <= 0 || amount >= Sat.SAT) return null;
        var empty = new CraftPlan<K>(true, true, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, false);
        var state = new Search<K>(graph, target, amount, empty, 0, ignored -> null, cache, spendWork, null);
        state.primaryWork = true;
        boolean restrictedStock = false;
        CraftPlan<K> best = null;
        boolean directStock = false;
        var union = new HashMap<K, List<CraftPattern<K>>>();
        try {
            state.index = cache.get(graph, target);
            if (state.index == null) return null;
            state.propagateStock();
            boolean withStock = state.global.targetAvailable;
            long netDemand = Math.max(1L, amount - graph.stock(target));
            for (int phase = 0; phase < 3; phase++) {
                if (phase != 0) {
                    // These pricing policies use nested inventories: all stock, raw leaves,
                    // then none. Copy the shared snapshot before the first restriction.
                    if (phase == 1) state.limits = state.limits.clone();
                    int kept = 0;
                    for (int i = 0; i < state.limited.length; i++) {
                        if ((i & 255) == 0) PlanningCancellation.check();
                        int key = state.limited[i];
                        if (phase == 1 && state.index.producerStart[key] == state.index.producerStart[key + 1])
                            state.limited[kept++] = key;
                        else state.limits[key] = 0;
                    }
                    if (kept == state.limited.length) continue;
                    restrictedStock = true;
                    state.limited = Arrays.copyOf(state.limited, kept);
                    state.global = state.propagate(state.index.fullTopology().patterns(), true, state.global);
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
                if (best != null || state.limited.length == 0) break;
            }
            // Only the final completed policy owns the recycled reachability
            // arrays. A projection can use them to rank stock-dependent routes.
            if (restrictedStock && restricted != null)
                restricted.accept(new PrimaryReachability(withStock, state.global.avail));
        } catch (PrimaryWorkLimit | PlanningCancellation.OptionalWorkLimit exhausted) {
            // A completed witness survives optional exhaustion; external cancellation propagates.
        }
        if (state.index == null || best == null && union.values().stream().noneMatch(routes -> routes.size() > 1))
            return null; // A rejected single policy adds no alternative for the regional search.
        return new PrimaryResult<>(best, graph.withPatterns(union), state.index.keys.size(),
                state.index.patterns.size(), state.index.needKey.length, state.index.choiceCount, directStock);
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

    /** Limit the alternatives retained per material for this pass only. */
    static <K> Result<K> optimize(CraftGraph<K> graph, K target, long amount, CraftPlan<K> initial,
            int probeLimit, Function<CraftGraph<K>, CraftPlan<K>> oracle, IndexCache<K> cache,
            IntPredicate spendWork, int alternatives) {
        return optimizeRegions(graph, target, amount, initial, probeLimit, oracle, cache, spendWork,
                alternatives, false, null);
    }

    /** Reuse only completed full-graph fixpoints inside a single request's cost search. */
    static final class PropagationCache {
        private record Entry(ConsumptionIndex<?> index, long amount, long[] limits, int[] limited, Prop prop) {}
        private Entry available;
        private Entry restricted;
    }

    static <K> Result<K> optimizeRegions(CraftGraph<K> graph, K target, long amount, CraftPlan<K> initial,
            int probeLimit, Function<CraftGraph<K>, CraftPlan<K>> oracle, IndexCache<K> cache,
            IntPredicate spendWork, int alternatives, boolean detours, PropagationCache reuse) {
        if (alternatives < 1 || alternatives > REGION_ALTERNATIVES)
            throw new IllegalArgumentException("invalid local alternative count");
        try (var budget = new FeasibleOptimizationBudget(MAX_NANOS)) {
            var state = new Search<>(graph, target, amount, initial, probeLimit, oracle, cache, spendWork, budget);
            state.regionAlternatives = alternatives;
            if (detours) state.enableDetours();
            if (reuse != null && graph.hasByproducts() && !cache.primaryOnly) state.reuse = reuse;
            return optimizeInternal(state, detours);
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
        return optimizeInternal(state, false);
    }

    private static <K> Result<K> optimizeInternal(Search<K> state, boolean exploreDetours) {
        try {
            state.run();
            if (exploreDetours) state.exploreDetours();
            state.mixSmallBatches();
            state.mixTerminalBatches();
            state.probeAvailableAlternatives();
        } catch (PlanningCancellation.OptionalWorkLimit exhausted) {
            // External cancellation and the enclosing router deadline must still propagate.
            state.stop = "time";
        }
        if (TRACE) LAST_TRACE.set(state.trace());
        return new Result<>(state.best, state.probes, state.improvements, state.pruned,
                List.copyOf(state.detourSeeds), state.traceProbes == null ? List.of() : List.copyOf(state.traceProbes));
    }

    /** Only the immutable graph's inventory is shared. Probe-specific caps remain private. */
    static final class IndexCache<K> {
        private final boolean primaryOnly;
        private int primaryScanRemaining = PRIMARY_MAX_SCAN_ROWS;
        IndexCache() { this(false); }
        IndexCache(boolean primaryOnly) { this.primaryOnly = primaryOnly; }
        private CraftGraph<K> graph;
        private K target;
        private ConsumptionIndex<K> index;
        private boolean compiled;
        private long[] inventory;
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

        ConsumptionIndex<K> get(CraftGraph<K> candidate, K key) {
            PlanningCancellation.check();
            if (!compiled || graph != candidate || !java.util.Objects.equals(target, key)) {
                // Publish only a completed scan, so cancellation cannot leave a partial index.
                boolean sized = sizedGraph == candidate && java.util.Objects.equals(sizedTarget, key);
                var prepared = sized ? ConsumptionIndex.build(candidate, key,
                        expectedKeys, expectedPatterns, expectedInputs, primaryOnly ? 0 : expectedSides,
                        primaryOnly, entryIndex)
                        : ConsumptionIndex.build(candidate, key, 0, 0, 0, 0, primaryOnly);
                graph = candidate;
                target = key;
                index = prepared;
                inventory = null;
                compiled = true;
            }
            return index;
        }

        // Repricing reads this snapshot only for the same compiled projection.
        // Per-probe restrictions always operate on separate arrays.
        long[] ordinaryInventory(ConsumptionIndex<K> requested) {
            return requested != null && index == requested && graph.seedOnlyKeys().isEmpty() ? inventory : null;
        }

        private long[] inventory(CraftGraph<K> source, ConsumptionIndex<K> requested) {
            boolean current = graph == source && index == requested;
            if (current && inventory != null) return inventory;
            long[] snapshot = new long[requested.keys.size()];
            for (int id = 0; id < snapshot.length; id++) {
                if ((id & 255) == 0) PlanningCancellation.check();
                snapshot[id] = source.stock(requested.keys.get(id));
            }
            if (current) inventory = snapshot;
            return snapshot;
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
            if (pattern.hasStatefulInputs() || pattern.executionCost() != 1) return false;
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
        if (!best.executionCount().equals(lowerExecutions)) return false;
        for (var pattern : best.firings().keySet()) if (!pattern.output().equals(target)) return false;
        BigInteger used = BigInteger.ZERO;
        for (long value : best.usedStock().values()) used = used.add(BigInteger.valueOf(value));
        return smallestDraw.multiply(lowerExecutions).compareTo(used) >= 0;
    }


    private static final class Search<K> {
        private final CraftGraph<K> graph;
        private final K target;
        private final long amount;
        private final int limit;
        private int regionAlternatives = REGION_ALTERNATIVES;
        private final Function<CraftGraph<K>, CraftPlan<K>> oracle;
        private final IndexCache<K> cache;
        private final IntPredicate spendWork;
        private boolean collectDetours;
        private List<CraftPlan<K>> detourSeeds = List.of();
        private Set<Map<CraftPattern<K>, Long>> exploredDetours = Set.of();
        private CraftPlan<K> best;
        private int probes;
        private int detourRuns;
        private int detourProbes;
        private int mixedProbes;
        private int improvements;
        private int pruned;
        private final FeasibleOptimizationBudget budget;
        private boolean exhausted;
        private boolean targetOptimal;
        private boolean batchFirst;

        private ConsumptionIndex<K> index;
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
        private PropagationCache reuse;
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
        private boolean stockBoundComputed;
        private CraftPlan<K> bestExecPlan;
        private long bestExecutions;
        private CraftPlan<K> bestStockPlan;
        private long bestStock;
        private PlanImprovement<K> comparison;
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
        private final List<String> traceProbes = TRACE ? new ArrayList<>() : null;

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

        private void enableDetours() {
            collectDetours = true;
            regionAlternatives = V3_REGION_ALTERNATIVES;
            detourSeeds = new ArrayList<>(MAX_DETOUR_SEEDS);
            exploredDetours = new HashSet<>();
        }

        /** Keep rejected plans as private seeds and adopt them only after they find a better result. */
        private void exploreDetours() {
            if (detourSeeds.isEmpty() || probes >= limit) return;
            int remaining = Math.min(MAX_DETOUR_PROBES, limit - probes);
            while (!detourSeeds.isEmpty() && remaining > 0) {
                PlanningCancellation.check();
                detourSeeds.sort((left, right) -> {
                    int retained = Integer.compare(detourRetainedPatterns(right), detourRetainedPatterns(left));
                    if (retained != 0) return retained;
                    int novelty = Integer.compare(detourNovelty(right), detourNovelty(left));
                    if (novelty != 0) return novelty;
                    int cost = Long.compare(executionCount(left), executionCount(right));
                    return cost != 0 ? cost : Long.compare(stockCount(left), stockCount(right));
                });
                CraftPlan<K> seed = detourSeeds.remove(0);
                if (!seed.feasible() || !withinDetourRange(seed)
                        || !exploredDetours.add(Map.copyOf(seed.firings()))) continue;
                int allowance = Math.min(remaining, MAX_DETOUR_BRANCH_PROBES);
                if (TRACE) traceProbes.add("detour-seed/" + detourRetainedPatterns(seed) + "/"
                        + detourNovelty(seed) + "/" + candidateSummary(seed));
                detourRuns++;
                var search = new Search<>(graph, target, amount, seed, allowance, oracle, cache, spendWork, budget);
                search.enableDetours();
                search.reuse = reuse;
                var branch = optimizeInternal(search, false);
                int spent = Math.min(allowance, branch.probes());
                probes += spent;
                detourProbes += spent;
                pruned += branch.pruned();
                remaining -= spent;
                if (TRACE) for (String probe : branch.probeTrace())
                    traceProbes.add("detour-probe/" + probe);
                if (TRACE) traceProbes.add("detour-result/" + spent + "/"
                        + (branch.plan() == null ? "null" : candidateSummary(branch.plan())));
                boolean improved = branch.plan() != null && acceptCandidate(branch.plan());
                if (improved) {
                    if (TRACE) traceProbes.add("detour-improve/" + candidateSummary(best));
                    detourSeeds.clear();
                }
                for (var candidate : branch.detourSeeds()) retainDetour(candidate);
            }
        }

        private boolean withinDetourRange(CraftPlan<K> candidate) {
            BigInteger candidateCost = BigInteger.valueOf(executionCount(candidate));
            BigInteger incumbentCost = BigInteger.valueOf(executionCount(best));
            return candidateCost.compareTo(incumbentCost.multiply(
                    BigInteger.valueOf(MAX_DETOUR_EXECUTION_MULTIPLIER))) <= 0;
        }

        private int detourNovelty(CraftPlan<K> candidate) {
            Map<CraftPattern<K>, Long> incumbent = best.firings();
            int novelty = 0;
            for (var pattern : candidate.firings().keySet()) if (!incumbent.containsKey(pattern)) novelty++;
            return novelty;
        }

        private int detourRetainedPatterns(CraftPlan<K> candidate) {
            Map<CraftPattern<K>, Long> incumbent = best.firings();
            int retained = 0;
            for (var pattern : candidate.firings().keySet()) if (incumbent.containsKey(pattern)) retained++;
            return retained;
        }

        private void retainDetour(CraftPlan<K> candidate) {
            if (!collectDetours || !candidate.feasible() || !withinDetourRange(candidate)
                    || detourNovelty(candidate) == 0
                    || exploredDetours.contains(Map.copyOf(candidate.firings()))) return;
            for (var retained : detourSeeds) if (retained.firings().equals(candidate.firings())) return;
            detourSeeds.add(candidate);
            detourSeeds.sort((left, right) -> {
                int retained = Integer.compare(detourRetainedPatterns(right), detourRetainedPatterns(left));
                if (retained != 0) return retained;
                int novelty = Integer.compare(detourNovelty(right), detourNovelty(left));
                if (novelty != 0) return novelty;
                int cost = Long.compare(executionCount(left), executionCount(right));
                return cost != 0 ? cost : Long.compare(stockCount(left), stockCount(right));
            });
            if (detourSeeds.size() > MAX_DETOUR_SEEDS) detourSeeds.remove(detourSeeds.size() - 1);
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
                if (pattern.hasStatefulInputs() || !pattern.byproducts().isEmpty()) return;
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
            PlanningCancellation.check();
            var saved = reuse == null ? null : availableStock ? reuse.available : reuse.restricted;
            if (saved != null && (saved.index() != index || saved.amount() != amount)) saved = null;
            // The index belongs to one immutable graph and target. Full stock is implicit.
            // Different withdrawals may share a restricted bound only at identical caps.
            long[] next = availableStock ? cache.inventory(graph, index) : restrictedLimits();
            boolean changed = global == null || !Arrays.equals(limits, next);
            if (changed) {
                limits = next;
                if (saved != null && Arrays.equals(limits, saved.limits())) {
                    limited = saved.limited();
                    global = saved.prop();
                } else {
                    var keys = availableStock ? new IntBuf() : new IntBuf(Math.min(limits.length, best.usedStock().size()));
                    for (int id = 0; id < limits.length; id++) {
                        if ((id & 255) == 0) PlanningCancellation.check();
                        if (limits[id] > 0) keys.add(id);
                    }
                    limited = keys.toArray();
                    // Cached fixpoints still belong to other seeds. Only recycle private buffers.
                    global = propagate(index.fullTopology().patterns(), true, reuse == null ? global : null);
                    if (reuse != null) {
                        var entry = new PropagationCache.Entry(index, amount, limits, limited, global);
                        if (availableStock) reuse.available = entry;
                        else reuse.restricted = entry;
                    }
                }
                globalCost = global.cost;
                globalArgmin = global.argmin;
                execBound = global.execBound;
                stockBound = 0;
                stockBoundComputed = false;
            }
            // Invalidate bounds for this incumbent only. Other seeds may share the same fixpoint.
            for (var pattern : best.firings().keySet()) {
                int id = index.patternId(pattern);
                if (id < 0 || !global.fired[id]) {
                    execBound = 0;
                    stockBound = 0;
                    stockBoundComputed = true;
                    break;
                }
            }
            if (TRACE) propagationNanos += System.nanoTime() - propagationStarted;
            return changed;
        }

        private long[] restrictedLimits() {
            // Map the verified draw once, then visit in index order to preserve route ties.
            long[] caps = new long[index.keys.size()];
            int visited = 0;
            for (var entry : best.usedStock().entrySet()) {
                if ((visited++ & 255) == 0) PlanningCancellation.check();
                int id = index.keyId(entry.getKey());
                if (id >= 0) caps[id] = entry.getValue();
            }
            return caps;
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
            return !worthwhile(global);
        }

        // A local propagation has its own bound. A full-graph bound may also
        // have been invalidated for this incumbent after retrieving the fixpoint.
        private boolean worthwhile(Prop prop) {
            long bound = prop == global ? execBound : prop.execBound;
            long current = bestExecutionCount();
            if (bound <= current - minimumGain(current)) return true;
            if (bound > current) return false;
            long currentStock = bestStockCount();
            return currentStock > 0 && stockBound(prop) < currentStock;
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
            limits = cache.inventory(graph, index);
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
                // Selection only reads the policy. A finite raise takes its own copy
                // on the first invalidation, preserving the baseline for other probes.
                choice = global.freeArgmin;
                if (cache != null && global.freeCost != null) {
                    cache.cost = global.freeCost;
                    cache.choice = choice;
                    cache.settled = global.freeSettled;
                }
            } else if (cache != null && cache.cost != null && cache.settled && Double.isInfinite(policyCap)
                    && raisedKeys != null && finiteRaise && relaxIncrementalPriceRaise(price, cache, raisedKeys)) {
                choice = cache.choice;
            } else {
                double[] cost = stockCost(price);
                choice = new int[n];
                Arrays.fill(choice, -1);
                boolean settled = relax(global, 1, cost, choice, policyCap);
                if (cache != null) {
                    cache.cost = cost;
                    cache.choice = choice;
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
            // Rank repair is a separate proposal, not the basis for the next price raise.
            choice = new int[n];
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
            boolean[] side = global.side;
            if (side != null) {
                for (int k = 0; k < cost.length; k++) if (side[k]) cost[k] = 0;
            }
            return cost;
        }

        private Map<K, List<CraftPattern<K>>> select(int[] choice) {
            var selected = new HashMap<K, List<CraftPattern<K>>>();
            var pending = new ArrayDeque<Integer>();
            pending.add(index.keyId(target));
            boolean heldInputs = false;
            boolean[] side = global.side;
            while (!pending.isEmpty()) {
                PlanningCancellation.check();
                int key = pending.removeFirst();
                K item = index.keys.get(key);
                if (selected.containsKey(item)) continue;
                int p = choice[key];
                if (p < 0) {
                    if (limits[key] == 0 && (side == null || !side[key])) return null;
                    selected.put(item, List.of());
                    continue;
                }
                heldInputs |= index.stateful[p];
                selected.put(item, List.of(index.patterns.get(p)));
                for (int j = index.needStart[p]; j < index.needStart[p + 1]; j++) pending.add(index.needKey[j]);
            }
            if (!heldInputs) return selected;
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
            boolean localWorthwhile = localWorthwhileExcluding(withdrawn);
            if (TRACE && Integer.toString(target.hashCode()).equals(
                    System.getProperty("thunderbolt.feasibleOptimizationTraceTarget")))
                System.err.println("withdraw=" + index.patterns.get(withdrawn[0]).source()
                        + " worthwhile=" + localWorthwhile);
            if (!localWorthwhile
                    || (jointSecondary != null && withdrawn.length == 1
                        && jointRawShortage(best.usedStock(), jointSecondary, withdrawn[0]))) {
                pruned++;
                return true;
            }
            int version = regionVersion;
            boolean improved = probe(regionGraphExcluding(withdrawn));
            var rerouted = lastCandidate;
            if (TRACE && Integer.toString(target.hashCode()).equals(
                    System.getProperty("thunderbolt.feasibleOptimizationTraceTarget")))
                System.err.println("withdraw-result=" + index.patterns.get(withdrawn[0]).source()
                        + " improved=" + improved + " candidate="
                        + (rerouted == null ? "null" : candidateSummary(rerouted)));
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
            int[] topIds = new int[regionAlternatives];
            double[] topCosts = new double[regionAlternatives];
            for (int key : touched) {
                PlanningCancellation.check();
                int cap = Math.min(regionAlternatives, MAX_REGION_PATTERNS - list.size);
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
                int cap = Math.min(regionAlternatives, MAX_REGION_PATTERNS - list.size);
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
                if (TRACE) traceProbes.add("null");
                exhausted = true;
                return false;
            }
            if (!candidate.supported()) {
                if (TRACE) traceProbes.add("declined");
                return false;
            }
            for (var entry : candidate.usedStock().entrySet())
                if (entry.getValue() < 0 || entry.getValue() > candidateGraph.stock(entry.getKey())) {
                    if (TRACE) traceProbes.add("invalid-stock/" + candidateSummary(candidate));
                    return false;
                }
            lastCandidate = candidate;
            if (!acceptCandidate(candidate)) {
                retainDetour(candidate);
                if (TRACE) traceProbes.add("reject/" + candidateSummary(candidate));
                return false;
            }
            if (TRACE) traceProbes.add("improve/" + candidateSummary(candidate));
            return true;
        }

        private boolean accept(CraftPlan<K> candidate) {
            return candidate != null && acceptCandidate(candidate);
        }

        private boolean acceptCandidate(CraftPlan<K> candidate) {
            if (comparison == null || comparison.incumbent != best) comparison = new PlanImprovement<>(best);
            BigInteger cost = comparison.improvedCost(candidate);
            if (cost == null) return false;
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

        private String candidateSummary(CraftPlan<K> plan) {
            var text = new StringBuilder().append(executionCount(plan)).append(':');
            boolean first = true;
            for (var entry : plan.firings().entrySet()) {
                if (!first) text.append(',');
                first = false;
                var pattern = entry.getKey();
                String source = String.valueOf(pattern.source());
                int id = source.indexOf("id=");
                int end = id < 0 ? -1 : source.indexOf(',', id);
                text.append(pattern.output()).append('#')
                        .append(id < 0 ? source.hashCode()
                                : source.substring(id + 3, end < 0 ? source.indexOf(']', id) : end))
                        .append('x').append(entry.getValue());
            }
            return text.toString();
        }

        /**
         * Forward fixpoint and dual costs over the given patterns under the available stock.
         * Every executable plan fires only reached patterns: a first firing needs its inputs from
         * stock or from an earlier firing. On reached patterns, y = c / s satisfies
         * y(out) * out - sum y(in) * in <= executionCost (byproduct keys priced at 0), so amount * y(target)
         * bounds executions; a second potential that also prices limited stock subtracts it.
         */
        private Prop propagate(int[] patterns, boolean keepChoices, Prop previous) {
            PlanningCancellation.check();
            int n = index.keys.size(), m = patterns.length;
            // The fixed linear scan belongs to admitted graph compilation, like the core's
            // initial DAG pass. Like the existing optimizer, shared search work charges proposed
            // regions; the calculation-owned scan cap separately bounds every relaxed row.
            chargePrimary(1);
            var prop = new Prop();
            prop.patterns = patterns;
            var topology = index.topologyFor(patterns);
            prop.full = index.isFull(topology);
            int[] head = topology.consumerStart();
            int[] consumer = topology.consumer();
            prop.consumerMeta = topology.consumerMeta();
            if (missingScratch == null || missingScratch.length < m) missingScratch = new int[m];
            int[] missing = missingScratch;
            int[] needStart = index.needStart;
            for (int li = 0; li < m; li++) {
                int p = patterns[li];
                missing[li] = needStart[p + 1] - needStart[p];
            }
            prop.consumerStart = head;
            prop.consumer = consumer;
            boolean trackSides = !primaryWork && index.sideStart != null;
            // A replacement over the same topology owns the old reachability buffers.
            // Prices and choices may still be used by the full-inventory policy.
            if (previous != null && previous.patterns == patterns) {
                prop.avail = previous.avail;
                prop.side = trackSides ? (previous.side != null ? previous.side : new boolean[n]) : null;
                prop.produced = previous.produced;
                prop.rank = previous.rank;
                prop.first = previous.first;
                prop.fired = previous.fired;
                prop.order = previous.order;
                Arrays.fill(prop.avail, false);
                if (prop.side != null) Arrays.fill(prop.side, false);
                Arrays.fill(prop.produced, false);
                Arrays.fill(prop.fired, false);
                Arrays.fill(prop.order, 0, previous.firedCount, 0);
            } else {
                prop.avail = new boolean[n];
                prop.side = trackSides ? new boolean[n] : null;
                prop.produced = new boolean[n];
                prop.rank = new int[n];
                prop.first = new int[n];
                prop.fired = new boolean[m];
                prop.order = new int[m];
            }
            boolean[] avail = prop.avail;
            boolean[] sideArr = prop.side;
            boolean[] produced = prop.produced;
            int[] rankArr = prop.rank;
            int[] firstArr = prop.first;
            boolean[] fired = prop.fired;
            int[] order = prop.order;
            Arrays.fill(rankArr, -1);
            Arrays.fill(firstArr, -1);
            if (reachabilityQueue == null || reachabilityQueue.length < n) reachabilityQueue = new int[n];
            int[] queue = reachabilityQueue;
            int qh = 0, qt = 0, rank = 0;
            for (int key : limited) {
                if (!avail[key]) {
                    avail[key] = true;
                    rankArr[key] = rank++;
                    queue[qt++] = key;
                }
            }
            // Each row becomes ready once. FIFO discovery order is also the firing order.
            int ready = 0;
            for (int li = 0; li < m; li++) if (missing[li] == 0) order[ready++] = li;
            int[] outArr = index.out;
            int[] sideStart = trackSides ? index.sideStart : null;
            int[] sideKey = trackSides ? index.sideKey : null;
            int firedCount = 0;
            int cancelStep = 0;
            while (firedCount < ready || qh < qt) {
                if ((cancelStep++ & 1023) == 0) PlanningCancellation.check();
                while (firedCount < ready) {
                    int li = order[firedCount++];
                    int p = patterns[li];
                    fired[li] = true;
                    int out = outArr[p];
                    produced[out] = true;
                    if (!avail[out]) {
                        avail[out] = true;
                        rankArr[out] = rank++;
                        firstArr[out] = p;
                        queue[qt++] = out;
                    }
                    // A primary policy must supply each input from stock or its own producer.
                    if (sideStart == null) continue;
                    for (int j = sideStart[p], sEnd = sideStart[p + 1]; j < sEnd; j++) {
                        int side = sideKey[j];
                        sideArr[side] = true;
                        if (!avail[side]) {
                            avail[side] = true;
                            rankArr[side] = rank++;
                            firstArr[side] = p;
                            queue[qt++] = side;
                        }
                    }
                }
                if (qh < qt) {
                    int key = queue[qh++];
                    for (int j = head[key], cEnd = head[key + 1]; j < cEnd; j++) {
                        int c = consumer[j];
                        if (--missing[c] == 0) order[ready++] = c;
                    }
                }
            }
            prop.firedCount = firedCount;
            int t = index.keyId(target);
            prop.targetAvailable = avail[t];
            if (!prop.targetAvailable) return prop;

            // Stock free up to its limit.
            double[] free = new double[n];
            Arrays.fill(free, Double.POSITIVE_INFINITY);
            for (int key : limited) free[key] = 0;
            if (sideArr != null) {
                for (int k = 0; k < n; k++) if (sideArr[k]) free[k] = 0;
            }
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
                for (int k = 0; k < n; k++) if (avail[k] && priced[k] == 0.0 && (sideArr == null || !sideArr[k]) && limits[k] == 0) {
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
            for (int k = 0; k < n; k++) if ((sideArr != null && sideArr[k]) || (avail[k] && !produced[k])) priced[k] = 0;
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
                    if (choice[k] == -1 && (side == null || !side[k]) && !invalid[k]) {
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
                if (cost == global.freeCost) {
                    cache.cost = cost.clone();
                    cache.choice = choice.clone();
                    cost = cache.cost;
                    choice = cache.choice;
                }
                for (int i = 0; i < invalidCount; i++) {
                    int v = invalidList[i];
                    cost[v] = (side != null && side[v]) ? 0.0 : (limits[v] > 0 ? price[v] : Double.POSITIVE_INFINITY);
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
                if (sideStartIdx != null) {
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
                if (sideStartIdx != null) {
                    for (int j = sideStartIdx[p], se = sideStartIdx[p + 1]; j < se; j++) {
                        regSideKey[sideAt++] = keyId[sideKeyIdx[j]];
                    }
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

        // Removing the sole producer of a required, unstocked key makes the
        // target unreachable. Side producers count even if they never fire.
        private boolean[] requiredRoutes(RegionTopology topo) {
            int[] only = new int[topo.keyCount];
            for (int i = 0; i < topo.patternCount; i++) {
                if ((i & 255) == 0) PlanningCancellation.check();
                int output = topo.out[i];
                only[output] = only[output] == 0 ? i + 1 : -1;
                for (int j = topo.sideStart[i]; j < topo.sideStart[i + 1]; j++) {
                    if ((j & 255) == 0) PlanningCancellation.check();
                    int side = topo.sideKey[j];
                    only[side] = only[side] == 0 ? i + 1 : -1;
                }
            }
            var forced = new boolean[topo.patternCount];
            var queue = new IntBuf();
            queue.add(0);
            for (int at = 0; at < queue.size; at++) {
                if ((at & 255) == 0) PlanningCancellation.check();
                int key = queue.data[at];
                int route = only[key] - 1;
                if (route < 0 || forced[route] || limits[topo.toGlobal[key]] > 0) continue;
                forced[route] = true;
                for (int j = topo.needStart[route]; j < topo.needStart[route + 1]; j++) {
                    if ((j & 255) == 0) PlanningCancellation.check();
                    queue.add(topo.needKey[j]);
                }
            }
            return forced;
        }

        private boolean localWorthwhileExcluding(int[] withdrawn) {
            RegionTopology topo = regionTopology();
            int[] disabled = withdrawn.length <= disabledPosBuf.length
                    ? disabledPosBuf : new int[withdrawn.length];
            int disabledCount = findDisabledPositions(topo, withdrawn, disabled);
            // Large regions can spend the entire stall interval proving the
            // same mandatory chain separately for each of its withdrawals.
            if (topo.patternCount > MAX_PROBES && disabledCount == 1) {
                if (topo.requiredLimits != limits) {
                    topo.required = requiredRoutes(topo);
                    topo.requiredLimits = limits;
                }
                if (topo.required[disabled[0]]) return false;
            }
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
            if (prop == global && stockBoundComputed) return stockBound;
            int n = index.keys.size(), t = index.keyId(target);
            // Stock units: y <= 1 on limited keys, y(out) * out <= sum y(in) * in.
            double[] units = new double[n];
            Arrays.fill(units, Double.POSITIVE_INFINITY);
            for (int key : limited) units[key] = 1;
            if (prop.side != null) {
                for (int k = 0; k < n; k++) if (prop.side[k]) units[k] = 0;
            }
            boolean exact = relax(prop, 0, units, null);
            for (int k = 0; k < n; k++) if (prop.avail[k] && Double.isInfinite(units[k])) units[k] = 0;
            for (int i = 0; i < prop.firedCount && exact; i++) {
                int p = prop.patterns[prop.order[i]];
                double consumed = 0;
                for (int j = index.useStart[p]; j < index.useStart[p + 1]; j++)
                    consumed += units[index.useKey[j]] * index.useAmount[j];
                exact = units[index.out[p]] * index.outAmount[p] <= consumed * (1 + 1e-9) + 1e-9;
            }
            long bound = exact ? Math.max(0L, (long) Math.ceil(amount * units[t] * (1 - 1e-9) - 1e-9)) : 0L;
            bound = Math.max(bound, exactPotentialBound(units, 0));
            if (prop == global) {
                stockBound = bound;
                stockBoundComputed = true;
            }
            return bound;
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
            int[] useStart = index.useStart, useKey = index.useKey, execCosts = index.executionCost;
            double[] useAmount = index.useAmount, outAmount = index.outAmount, selfUse = index.selfUseAmount;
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
                            if (oc == 0.0 || out == key) continue;
                            if (kind == META_GENERAL) {
                                if (!relaxGeneralCompact(p, out, oc, work, cost, argmin,
                                        useStart, useKey, useAmount, outAmount, execCosts, selfUse)) continue;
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

        private static boolean relaxGeneralCompact(int p, int out, double oc, double work, double[] cost,
                int[] argmin, int[] useStart, int[] useKey, double[] useAmount, double[] outAmount,
                int[] execCosts, double[] selfUse) {
            int execCost = execCosts[p];
            double threshold = execCost == 0 ? oc : oc * (1 - 1e-12);
            double value = work * execCost;
            int from = useStart[p], inputEnd = useStart[p + 1];
            double self = selfUse == null ? 0.0 : selfUse[p];
            double denom = outAmount[p];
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
                double cutoff = Math.min(Double.MAX_VALUE, threshold * denom);
                for (int j = from; j < inputEnd && value <= cutoff; j++)
                    value += cost[useKey[j]] * useAmount[j];
                if (value > cutoff) return false;
            }
            if (Double.isInfinite(value)) return false;
            value /= denom;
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
            boolean[] avail = prop.avail;
            for (int k = 0; k < cost.length; k++) if (avail[k] && Double.isInfinite(cost[k])) cost[k] = 0;
            int[] patterns = prop.patterns, order = prop.order;
            int[] execCosts = index.executionCost, outArr = index.out;
            int[] useStart = index.useStart, useKey = index.useKey;
            double[] outAmount = index.outAmount, useAmount = index.useAmount;
            double scale = 1;
            for (int i = 0, fc = prop.firedCount; i < fc; i++) {
                int p = patterns[order[i]];
                int ec = execCosts[p];
                if (ec == 0) {
                    // The explicit tag factory guarantees a consumed 1:1 edge. Comparing its
                    // two potentials directly avoids rounding a zero-RHS inequality into a
                    // positive allowance. Keep the policy, but abandon this bound if unsettled.
                    double output = cost[outArr[p]];
                    double member = cost[useKey[useStart[p]]];
                    if (!Double.isFinite(output) || !Double.isFinite(member) || output > member)
                        return Double.POSITIVE_INFINITY;
                    continue;
                }
                double excess = cost[outArr[p]] * outAmount[p];
                for (int j = useStart[p], end = useStart[p + 1]; j < end; j++)
                    excess -= cost[useKey[j]] * useAmount[j];
                scale = Math.max(scale, excess / ec * (1 + 1e-9));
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
            if (collectDetours) text.append(",\"detourSeeds\":").append(detourSeeds.size())
                    .append(",\"detourRuns\":").append(detourRuns)
                    .append(",\"detourProbes\":").append(detourProbes);
            text.append(",\"pruned\":").append(pruned);
            text.append(",\"indexMs\":").append(indexNanos / 1e6).append(",\"propMs\":").append(propagationNanos / 1e6);
            text.append(",\"oracleMs\":[");
            for (int i = 0; i < oracleNanos.size(); i++) text.append(i == 0 ? "" : ",").append(oracleNanos.get(i) / 1e6);
            text.append("],\"regionSources\":[");
            if (region != null) {
                for (int i = 0; i < region.length; i++) {
                    if (i != 0) text.append(',');
                    String source = String.valueOf(index.patterns.get(region[i]).source());
                    text.append('"').append(source.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
                }
            }
            text.append("],\"probeResults\":[");
            if (traceProbes != null) {
                for (int i = 0; i < traceProbes.size(); i++) {
                    if (i != 0) text.append(',');
                    String probe = traceProbes.get(i);
                    text.append('"').append(probe.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
                }
            }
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
    }

    /** Region topology and its latest stock-dependent withdrawal bound, cached per (regionVersion, extendRegion). */
    private static final class RegionTopology {
        private long[] requiredLimits;
        private boolean[] required;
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

    static <K> boolean improves(CraftPlan<K> best, CraftPlan<K> candidate) {
        return new PlanImprovement<>(best).improvedCost(candidate) != null;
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

    /** Revisit the selected slots directly instead of retaining a second copy of every edge. */
    static <K> List<K> dagOrder(Map<K, List<CraftPattern<K>>> patterns) {
        var degree = com.google.common.collect.Maps.<K, Incoming>newHashMapWithExpectedSize(patterns.size());
        long pass = 0;
        for (var routes : patterns.values()) {
            PlanningCancellation.check();
            pass++;
            for (var pattern : routes) for (var input : pattern.inputs()) {
                var edge = degree.computeIfAbsent(input.key(), ignored -> new Incoming());
                if (edge.firstVisit(pass)) edge.parents++;
            }
        }
        // The order doubles as the FIFO. Preserve map iteration and first occurrence within
        // an output's routes, including non-consecutive duplicate inputs.
        var order = new ArrayList<K>(patterns.size());
        for (K key : patterns.keySet()) if (!degree.containsKey(key)) order.add(key);
        for (int next = 0; next < order.size(); next++) {
            PlanningCancellation.check();
            pass++;
            var routes = patterns.get(order.get(next));
            if (routes == null) return List.of();
            for (var pattern : routes) for (var input : pattern.inputs()) {
                var edge = degree.get(input.key());
                if (edge.firstVisit(pass) && --edge.parents == 0) order.add(input.key());
            }
        }
        return order.size() == patterns.size() ? order : List.of();
    }

    private static final class Incoming {
        int parents;
        long lastVisit;

        boolean firstVisit(long pass) {
            if (lastVisit == pass) return false;
            lastVisit = pass;
            return true;
        }
    }
}
