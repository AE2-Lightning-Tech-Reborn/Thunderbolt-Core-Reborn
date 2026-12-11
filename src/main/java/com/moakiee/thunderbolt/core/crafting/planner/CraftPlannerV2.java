package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.common.collect.Sets;

import com.google.common.collect.Maps;

import com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockSource;

import java.math.BigInteger;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import java.util.function.UnaryOperator;

/**
 * Quantity-independent planning over shared stock/byproduct pools, with a linear DAG pass,
 * bounded integer conflict solving and local fallback. Cycle cuts only remove routes.
 *
 * <p>Speculative search rolls back both pools and learned state. Exact flow candidates require
 * execution/startup validation; aggregate balance alone does not prove a cyclic plan feasible.
 * Budget exhaustion retains a conservative missing-material witness, not a global optimum.
 */
public final class CraftPlannerV2<K> {

    /** Hot-node visits trigger current-pool re-ranking, not search truncation. */
    public static final int DEFAULT_VISIT_CAP = 256;

    /** Preprocessing limit; exceeding it reports the target missing, never feasible. */
    private static final int MAX_REACHABLE_PLANNING_WORK = Math.min(
            Integer.MAX_VALUE - 1,
            Math.max(4_096,
                    Integer.getInteger("thunderbolt.maxReachablePlanningWork", 65_536)));

    /** Upper guard for graph-scaled search retries. */
    public static final int DEFAULT_SEARCH_WORK_BUDGET = Math.max(4_096, Integer.getInteger(
            "thunderbolt.maxCraftSearchWork",
            (int) Math.min(Integer.MAX_VALUE - 1, 4L * MAX_REACHABLE_PLANNING_WORK)));

    private static final int MIN_SEARCH_WORK_BUDGET = 4_096;
    private static final int FALLBACK_WORK_PER_REACHABLE_UNIT = 64;
    private static final int MAX_FALLBACK_WORK_BUDGET = 262_144;
    /** Generic exact-flow gate; ordinary and individually wide components skip dense solving. */
    private static final int MAX_LOW_WIDTH_SEPARATOR = 12;
    /** Unsafe-but-validated byproduct balances may need a wider frontier than ordinary flow. */
    private static final int MAX_VALIDATED_BYPRODUCT_SEPARATOR = 36;
    // Larger sparse components may reduce to tiny exact kernels. The existing tableau/cell-work
    // gates still apply after integer presolve; this does not admit larger dense relaxations.
    private static final int[] EMPTY_COMPONENT_ITEMS = new int[0];
    private static final int MAX_LOW_WIDTH_VARIABLES = 384;
    private static final int MAX_LOW_WIDTH_CONSTRAINTS = 512;
    private static final int MAX_LOW_WIDTH_INTEGER_NODES = 64;
    /** Dense exact solving is optional; keep its worst case below the ordinary fallback cost. */
    private static final long MAX_LOW_WIDTH_TABLEAU_CELLS = Math.max(
            1_024L,
            Long.getLong("thunderbolt.maxLowWidthTableauCells", 16_384L));
    private static final long MAX_LOW_WIDTH_CELL_WORK = Math.max(
            MAX_LOW_WIDTH_TABLEAU_CELLS,
            Long.getLong("thunderbolt.maxLowWidthCellWork", 2_097_152L));
    /** SCC membership is expanded once, so this linear schedule pass can cover the reachable graph. */
    private static final long MAX_BYPRODUCT_SCHEDULE_WORK = Math.max(
            1_024L,
            Long.getLong("thunderbolt.maxByproductScheduleWork", (long) MAX_REACHABLE_PLANNING_WORK));
    /**
     * Maximum number of alternate orientations tried for conversion and stock-backed cycle cuts.
     * Each orientation may retain one priority root per SCC; the fixed attempt bound prevents
     * enumerating the Cartesian product of all component directions.
     */
    static final int MAX_CONVERSION_ORIENTATION_RETRIES = 16;
    static final int MAX_MISSING_REFINEMENT_PROBES = 24;
    private static final long MAX_MISSING_REFINEMENT_NANOS = 100_000_000L;

    /**
     * Bounds recursive {@code obtain → fire → obtain} fallback depth; deeper branches report missing
     * so parents can try other routes. The linear pass is iterative. Override with
     * {@code -Dthunderbolt.maxCraftDepth} when using a different {@code -Xss}.
     */
    public static final int MAX_OBTAIN_DEPTH =
            Math.max(16, Integer.getInteger("thunderbolt.maxCraftDepth", 256));

    /**
     * Single-threaded state shared by every amount probe of one external crafting calculation.
     *
     * <p>AE2's {@code CRAFT_LESS} strategy may call the planner once per quantity bit. Reusing this
     * object makes those probes share exact/search/fallback budgets and immutable graph compilation,
     * instead of multiplying every bound by {@code O(log requestedAmount)}. Create one session per
     * calculation and discard it when that calculation finishes.
     */
    public static final class PlanningSession<K> {
        private CraftGraph<K> graph;
        private K target;
        private Thread owner;
        BoundedIntegerLinearSolver.WorkBudget lowWidthWorkBudget;
        SharedCounterBudget searchWorkBudget;
        SharedCounterBudget resolutionWorkBudget;
        SharedCounterBudget fallbackWorkBudget;
        private final Map<Orientation<K>, PreparedGraph<K>> preparedByOrientation = new HashMap<>();
        /** Default orientation only; recipe policy is independent of the probed quantity. */
        private ConservativeReplenishment<K> replenishment;
        private boolean replenishmentCompiled;
        private List<ConservativeReplenishment<K>> cutPolicies = List.of();
        boolean refineMissing = true;
        boolean optimizeFeasible = true;
        final FeasibleConsumptionOptimizer.IndexCache<K> consumptionIndex =
                new FeasibleConsumptionOptimizer.IndexCache<>();
        private FeasibleConsumptionOptimizer.IndexCache<K> primaryIndex;
        private int scannedPatternCount;
        private int scannedInputCount;
        private long primaryPolicyNanos;
        private int primaryPolicyWork;
        private CraftPlan<K> primaryFallback;
        CraftPlan<K> conservativeRingOptimalPlan;
        int consumptionOptimizationProbes;
        long consumptionOptimizationNanos;
        private int missingRefinementProbes;
        private List<MaterialDagOrders.Candidate<K>> materialDagOrders;
        private boolean materialDagOrdersComplete;
        private Map<Integer, PreparedGraph<K>> preparedMaterialDagOrders;
        private int preferredMaterialDagOrder;
        private int materialDagOrderAttempts;
        private long materialDagOrderNanos;
        long conservativeSearchNanos;
        private long missingRefinementNanos;
        private MaterialDagOrders.CertificateFamily<K> materialDagCertificates;
        private int materialDagCertificatePrefix;
        private int reachableWorkEstimate;
        private Map<K, Integer> inputDistances;
        private PrimaryInputIndex<K> primaryInputIndex;
        private PrimaryInputIndex.DeterministicOrdinaryDag<K> deterministicOrdinaryDag;
        private boolean deterministicOrdinaryDagUsed;
        boolean deterministicOrdinaryDagCompleted;
        private RefinementProbeState<K> refinementProbe;
        boolean requireFullPreparation;
        private ProducibleRouteOrder.StructuralIndex<K> structuralIndex;
        private CycleAnalysis<K> cycleAnalysis;

        boolean isFeasibilityProbeOnly() {
            return refinementProbe != null;
        }

        void shareTopologyFrom(PlanningSession<K> source, CraftGraph<K> nextGraph, K nextTarget) {
            this.graph = nextGraph;
            this.target = nextTarget;
            this.owner = Thread.currentThread();
            this.reachableWorkEstimate = source.reachableWorkEstimate;
            this.inputDistances = source.inputDistances;
            this.primaryInputIndex = source.primaryInputIndex;
            this.deterministicOrdinaryDag = source.deterministicOrdinaryDag;
            this.scannedPatternCount = source.scannedPatternCount;
            this.scannedInputCount = source.scannedInputCount;
            this.cycleAnalysis = source.cycleAnalysis;
            this.structuralIndex = source.structuralIndex;
        }

        public PlanningSession() {
        }

        /** Share work limits, but rebuild stock-dependent analysis and disable nested optional stages. */
        PlanningSession<K> newProbe() {
            var probe = new PlanningSession<K>();
            probe.refineMissing = false;
            probe.optimizeFeasible = false;
            probe.lowWidthWorkBudget = lowWidthWorkBudget;
            probe.searchWorkBudget = searchWorkBudget;
            probe.resolutionWorkBudget = resolutionWorkBudget;
            probe.fallbackWorkBudget = fallbackWorkBudget;
            return probe;
        }

        int reachableWork(CraftGraph<K> candidateGraph, K candidateTarget) {
            validateOwner(candidateGraph, candidateTarget);
            return compileReachableGraph(candidateGraph, candidateTarget);
        }

        private int compileReachableGraph(CraftGraph<K> candidateGraph, K candidateTarget) {
            if (reachableWorkEstimate == 0) {
                var scan = PrimaryInputIndex.scanReachable(
                        candidateGraph, candidateTarget, MAX_REACHABLE_PLANNING_WORK);
                int work = scan.work();
                // Publish only a completed admitted traversal; small/acyclic graphs keep no edge tables.
                if (work <= MAX_REACHABLE_PLANNING_WORK) {
                    inputDistances = scan.distances();
                    primaryInputIndex = scan.index();
                    deterministicOrdinaryDag = scan.deterministicOrdinaryDag();
                    scannedPatternCount = scan.patternCount();
                    scannedInputCount = scan.inputCount();
                    consumptionIndex.shareEntryIndex(primaryInputIndex);
                    consumptionIndex.expectSize(candidateGraph, candidateTarget, inputDistances.size(),
                            scan.patternCount(), scan.inputCount(), scan.byproductCount());
                    if (primaryIndex != null) {
                        primaryIndex.shareEntryIndex(primaryInputIndex);
                        primaryIndex.expectSize(candidateGraph, candidateTarget, inputDistances.size(),
                                scan.patternCount(), scan.inputCount(), 0);
                    }
                }
                reachableWorkEstimate = work;
            }
            return reachableWorkEstimate;
        }

        private FeasibleConsumptionOptimizer.IndexCache<K> primaryIndex() {
            FeasibleConsumptionOptimizer.IndexCache<K> index = primaryIndex;
            if (index == null) {
                index = new FeasibleConsumptionOptimizer.IndexCache<>(true);
                if (primaryInputIndex != null) index.shareEntryIndex(primaryInputIndex);
                if (inputDistances != null) {
                    index.expectSize(graph, target, inputDistances.size(),
                            scannedPatternCount, scannedInputCount, 0);
                }
                primaryIndex = index;
            }
            return index;
        }

        private Map<Integer, PreparedGraph<K>> preparedMaterialDagOrders() {
            Map<Integer, PreparedGraph<K>> map = preparedMaterialDagOrders;
            if (map == null) {
                map = new HashMap<>();
                preparedMaterialDagOrders = map;
            }
            return map;
        }

        private void releaseUnusedEntryIndex() {
            if (primaryInputIndex == null || structuralIndex != null) return;
            primaryInputIndex = null;
            consumptionIndex.shareEntryIndex(null);
            if (primaryIndex != null) primaryIndex.shareEntryIndex(null);
        }

        private PrimaryInputIndex<K> admittedDagIndex() {
            var index = primaryInputIndex;
            return index != null && index.keys.size() >= MIN_INDEXED_DAG_ITEMS
                    && index.distancesMapIfCreated() == inputDistances ? index : null;
        }

        private PrimaryInputIndex<K> ensurePrimaryInputIndex() {
            if (primaryInputIndex == null) {
                primaryInputIndex = PrimaryInputIndex.build(
                        graph, target, inputDistances == null ? 0 : inputDistances.size());
            }
            return primaryInputIndex;
        }

        private ProducibleRouteOrder.StructuralIndex<K> structuralIndex() {
            if (structuralIndex == null) {
                structuralIndex = ProducibleRouteOrder.buildStructuralIndex(ensurePrimaryInputIndex());
            }
            return structuralIndex;
        }

        private CycleAnalysis<K> cycleAnalysis() {
            if (cycleAnalysis == null) {
                cycleAnalysis = CycleAnalysis.analyze(graph, structuralIndex());
            }
            return cycleAnalysis;
        }

        private Map<K, Integer> explicitCutStableRank() {
            return primaryInputIndex == null ? null : primaryInputIndex.unmodifiableKeyIds();
        }

        private Map<K, Integer> inputDistances() {
            if (inputDistances == null) inputDistances = shortestInputDistances(graph, target);
            return inputDistances;
        }

        private void bind(
                CraftGraph<K> candidateGraph,
                K candidateTarget,
                int searchLimit,
                int resolutionLimit,
                int fallbackLimit) {
            validateOwner(candidateGraph, candidateTarget);
            if (lowWidthWorkBudget == null) {
                lowWidthWorkBudget = BoundedIntegerLinearSolver.WorkBudget.wallClockBounded(
                        MAX_LOW_WIDTH_TABLEAU_CELLS,
                        MAX_LOW_WIDTH_CELL_WORK,
                        PlanningCancellation.remainingNanos(Long.MAX_VALUE));
            }
            if (searchWorkBudget == null) searchWorkBudget = new SharedCounterBudget(searchLimit);
            if (resolutionWorkBudget == null) resolutionWorkBudget = new SharedCounterBudget(resolutionLimit);
            if (fallbackWorkBudget == null) fallbackWorkBudget = new SharedCounterBudget(fallbackLimit);
        }

        private void validateOwner(CraftGraph<K> candidateGraph, K candidateTarget) {
            PlanningCancellation.check();
            Thread current = Thread.currentThread();
            if (graph == null) {
                graph = candidateGraph;
                target = candidateTarget;
                owner = current;
                return;
            }
            if (owner != current) {
                throw new IllegalStateException("planning session cannot move between threads");
            }
            if (graph != candidateGraph || !Objects.equals(target, candidateTarget)) {
                throw new IllegalArgumentException(
                        "planning session is already bound to another graph or target");
            }
        }
    }

    /** Lazily allocated cold-path state carried only by MissingRefinement feasibility probes. */
    private static final class RefinementProbeState<K> {
        final ConservativeReplenishment<K> sharedReplenishment;
        List<MaterialDagOrders.Candidate<K>> materialDagOrderTemplates;
        boolean materialDagOrderTemplatesComplete;
        final Map<K, Long> materialDagAdditionalStock;

        RefinementProbeState(
                ConservativeReplenishment<K> sharedReplenishment,
                List<MaterialDagOrders.Candidate<K>> materialDagOrderTemplates,
                boolean materialDagOrderTemplatesComplete,
                Map<K, Long> materialDagAdditionalStock) {
            this.sharedReplenishment = sharedReplenishment;
            this.materialDagOrderTemplates = materialDagOrderTemplates;
            this.materialDagOrderTemplatesComplete = materialDagOrderTemplatesComplete;
            this.materialDagAdditionalStock = materialDagAdditionalStock;
        }
    }

    /** Lazily allocated cold-path diagnostic cost cache and rebind write-back origins. */
    private static final class DiagnosticReuseState<K> {
        final PreparedGraph<K> topologyOrigin;
        final PreparedGraph<K> footprintOrigin;
        long[] orderDiagnosticCosts;
        long[] replayDiagnosticCosts;

        DiagnosticReuseState(PreparedGraph<K> topologyOrigin, PreparedGraph<K> footprintOrigin) {
            this.topologyOrigin = topologyOrigin;
            this.footprintOrigin = footprintOrigin;
        }
    }

    private final CraftGraph<K> graph;
    private final int visitCap;
    private final SearchBudget searchBudget;
    private final FallbackBudget fallbackBudget;
    private boolean repairFeedbackSeeds = true;
    private boolean explicitCuts;
    private record Orientation<K>(List<K> roots, boolean explicitCuts, int producibilityMode) {
        private Orientation { roots = List.copyOf(roots); }
        private Orientation(List<K> roots, boolean explicitCuts) {
            this(roots, explicitCuts, 0);
        }
    }
    /** Selects cycle cuts in the order in which routes become producible. */
    private boolean producibilityRanked;
    private boolean producibilityStockSeeded;
    private ProducibleRouteOrder.StructuralIndex<K> producibilityStructuralIndex;
    private int[] producibilityOrdinals;
    private int producibilityRankedCount;
    private Map<K, Integer> producibilityOrdinal = new HashMap<>(0);
    private Map<K, Set<K>> producibilityCycleMembers = Map.of();
    private final Map<K, Set<K>> explicitCutMembers = new HashMap<>();
    private final Map<K, Integer> explicitCutRanks = new HashMap<>();
    private final Map<K, Set<K>> explicitRankMembers = new HashMap<>();
    private CycleAnalysis<K> explicitCutCycleAnalysis;
    private Map<K, Integer> explicitCutStableRank;
    /** Shared by every local component, cut-orientation retry, and quantity probe in one session. */
    private final BoundedIntegerLinearSolver.WorkBudget lowWidthWorkBudget;
    private final DiagnosticsCollector diagnostics;
    /** Root-distance tiers used by every exact component in the current run. */
    private Map<K, Integer> objectiveDistances = Map.of();
    /** Immutable graph analysis shared by every quantity probe with the same cycle orientation. */
    private PreparedGraph<K> preparedGraph;
    private ConservativeReplenishment<K> replenishment;
    private boolean replenishmentCompiled;
    private List<ConservativeReplenishment<K>> cutPolicies = List.of();
    private boolean replenishmentEvaluated;
    private CraftPlan<K> replenishmentBaseline;
    private Map<K, Long> flowLeafDiagnosis;
    private List<CraftPlan<K>> cutPolicyPlans = List.of();
    private PlanningSession<K> planningSession;
    /** Primary and credited side-output arcs are acyclic in a bounded material-order candidate. */
    private boolean materialDagProjection;
    private boolean independentRawStockCutoff;
    private List<K> activeReplayOrder = List.of();
    private Map<K, Integer> activeReplayRanks;
    /** Idle demand buffers; nested aggregate boundaries borrow separate buffers. */
    private AggregateDemands aggregateDemands;
    private final Set<K> cutOutputs = new LinkedHashSet<>();
    private final Map<CraftPattern<K>, Set<K>> suppressedPositiveFeedbackOutputs =
            new IdentityHashMap<>(0);
    /** A fact of the original graph/target, independent of stock, quantity and cut orientation. */
    private Map<CraftPattern<K>, Set<K>> uncutPositiveFeedbackOutputs;
    /** One physical remainder batch withheld from linear byproduct credit to start a feedback path. */
    private final Map<CraftPattern<K>, Map<K, Long>> linearContainerBootstrapReserves =
            new IdentityHashMap<>(0);
    private Map<K, Long> reservedSelfSeeds;
    /**
     * A narrowly proven two-node startup path for a contracted loop:
     * {@code A -> returned seed B -> net A}. The normal {@code A -> B} converter is also the
     * requested final step, so one physical A must be held aside long enough to manufacture the
     * first B seed instead of being consumed as ordinary final-output input.
     */
    private final Map<CraftPattern<K>, List<FeedbackSeedBootstrap<K>>> feedbackSeedBootstraps =
            new IdentityHashMap<>(0);
    private final Map<CraftPattern<K>, List<FeedbackSeedBootstrap<K>>> feedbackSeedConverters =
            new IdentityHashMap<>(0);
    private Map<FeedbackSeedBootstrap<K>, Long> reservedFeedbackSeedOutputs;
    /** Portion of each held feedback-output state borrowed from its private reusable-seed host. */
    private Map<FeedbackSeedBootstrap<K>, Long> reservedFeedbackSeedHostOutputs;
    /** Proven ordinary feedback state machines, classified before linear/integer planning. */
    private List<ConservativeFeedbackAnalysis.Component<K>> conservativeFeedbackComponents = List.of();
    /** Proven non-growing ordinary SCCs that use bounded canonical prefix replay. */
    private List<ConservativeFeedbackAnalysis.FallbackComponent<K>>
            canonicalFeedbackFallbackComponents = List.of();
    /** Component members that can obtain their first state from an acyclic producer. */
    private final Set<CraftPattern<K>> craftableConservativeFeedbackPatterns =
            java.util.Collections.newSetFromMap(new IdentityHashMap<>(0));
    private boolean requiresSeedOrderedPlanning;
    private boolean hasSelfReturnedSeeds;
    /** Ordinary unchanged catalysts may share one seed in the linear pass when no byproduct can feed it. */
    private final Set<K> ordinaryReturnedSeedKeys = new HashSet<>();
    private final Set<K> reachableByproductKeys = new HashSet<>();
    /**
     * Outputs whose resolution can reach a seed-order-sensitive pattern. Aggregating one of these
     * outputs could reorder sibling seed acquisitions, while ordinary dependency cones below the
     * sensitive pattern remain safe to fold into one topological sweep.
     */
    private final Set<K> seedOrderedDependencyCone = new HashSet<>();

    // Current recursion depth of the bounded fallback search (obtain/fire). Guards against stack overflow
    // on degenerate deep chains; see MAX_OBTAIN_DEPTH. Not part of the rolled-back planning state.
    private int depth;

    /** Memo for {@link #isAggregable}: which nodes resolve deterministically without route search. */
    private Map<K, Boolean> aggregableMemo;
    /** Lazily built key set for {@link #byproductFeedableKeys()}. */
    private Set<K> byproductFeedableKeys;

    private Map<K, List<CraftPattern<K>>> patternsByOutput = new HashMap<>();
    /** Compact integer index aligned with {@code preparedGraph.order} ({@code 0..V-1}). */
    private Object[] orderItems;
    private Map<K, Integer> orderItemToId;
    private boolean orderItemToIdPrimitive;
    private List<CraftPattern<K>>[] orderPatternsById;
    private long[] capacityById;
    private List<CraftPattern<K>>[] capacityOrderById;
    /**
     * Capacity is immutable after the DAG pass. Keep both the score and the stable order so fallback
     * retries do not repeatedly sort the same patterns and re-walk every input from inside TimSort's
     * comparator.
     */
    private IdentityHashMap<CraftPattern<K>, Long> capacityScoreByPattern = new IdentityHashMap<>();
    private Map<K, List<CraftPattern<K>>> capacityOrderByOutput = Map.of();
    private CapacityRouteOrder<K> capacityOrderScratch;
    /** Per-firing unavoidable ordinary raw inputs, lazily built per prepared orientation. */
    private Map<CraftPattern<K>, Map<K, Long>> directRawConsumablesByPattern;
    /**
     * Learned lower bounds keyed by the consumable and exact rollback-restored availability state.
     * The value is the smallest quantity already proven unavailable in that state, so the proof is
     * reusable across unrelated patterns with an equal or larger requirement.
     */
    private Map<ConsumableProofState<K>, Long> provenDirectConsumableShortfalls;
    // Supply upper bounds for this compiled graph, selected producers and inventory.
    // Replays share the frozen capacity map while keeping their own mutable
    // capacity-score memo and current demand reservations.
    private Map<K, Long> capacity;

    // Recursive state is initialized together only when the linear/exact paths need fallback.
    // All writes go through the trail so a branch can be rolled back.
    private static final int REC_ITEM_SHIFT = 6;
    private static final int REC_ITEM_SIZE = 1 << REC_ITEM_SHIFT;
    private static final int REC_ITEM_MASK = REC_ITEM_SIZE - 1;
    private static final int REC_PAT_SHIFT = 8;
    private static final int REC_PAT_SIZE = 1 << REC_PAT_SHIFT;
    private static final int REC_PAT_MASK = REC_PAT_SIZE - 1;

    private boolean indexedRecursive;
    private boolean certifiedGlobalInfeasible;
    private RecursiveIndex<K> recIndex;
    private long[][] bpPoolPages;
    private long[][] stockLeftPages;
    private long[][] usedStockPages;
    private long[][] missingPages;
    private long[][] grossDemandPages;
    private long[][] reservedSelfSeedsPages;
    private long[][] firingsPages;
    private int[][] visitPages;
    private byte[][] aggregablePages;
    private int[][] hotCapMemoStampPages;
    private long[][] hotCapMemoValuePages;
    private int[][] hotCapEvalStampPages;
    private int hotCapMemoEpoch;
    private int hotCapEvalEpoch;
    private long[] hotRouteScoresScratch;
    private Map<K, Long> hotCapOverflowMemo;
    private Set<K> hotCapOverflowEval;

    private Map<K, Long> bpPool;      // byproduct / surplus supply (fallback / reflection test path)
    private Map<K, Long> stockLeft;   // remaining inventory snapshot
    private Map<K, Long> usedStock;   // drawn from inventory
    /** Route-private host borrows that may still be reassigned by the global variant matcher. */
    private Map<ReusableStockRouteKey<K>, Long> reusableBorrowedDemand;
    /** Returned non-exact variants, reusable only by the route/consumer that owns them. */
    private Map<ReusableStockRouteKey<K>, Long> reusablePrivatePool;
    /** Returned exact variants, safely reusable by every route in the logical shared pool. */
    private Map<ReusableStockKey<K>, Long> reusablePool;
    /** Exact host allocations already exposed as shared credit; these can no longer be rematched. */
    private Map<ReusableStockUsageKey<K>, Long> pinnedExactReusableStock;
    private Map<ReusableStockUsageKey<K>, Long> usedReusableStock;
    private Map<K, Long> missing;     // unmet at raw leaves
    private Map<K, Long> grossDemand; // pre-extraction request totals (bytes)
    /** Reused only by the linear pass; never exposed in a returned plan. */
    private final Map<K, Long> bootstrapReserveScratch = new HashMap<>();
    private Map<CraftPattern<K>, Long> firings;
    /** Exact component quotas retained when only an unresolved sibling reaches recursive fallback. */
    private Map<CraftPattern<K>, Long> fixedFiringQuota;
    private Set<K> fixedFallbackItems;
    private IdentityHashMap<CraftPattern<K>, List<CraftInput<K>>> staticInputAcquisitionOrder;
    /** Pure-material outputs with batch routes that need split primary credit during fixed replay. */
    private final Set<K> fixedBatchReplayOutputs = new HashSet<>();
    private final Set<K> fixedByproductReplayItems = new HashSet<>();
    // Node-local search state is monotonic: rollback restores inventory, not knowledge already learned.
    private Map<K, Integer> visit;
    // Exact failure memo for speculative calls. availabilityState is restored with trail rollback,
    // so a proof is reused only when node, amount and every availability-affecting map are identical.
    private Set<SearchFailure<K>> failedSpeculativeSearches;
    private UndoTrail trail;
    private long availabilityState;
    private long nextAvailabilityState;
    private int processed;

    // Running sum of all unmet (missing) amounts; trail-restored. A search branch is accepted iff it
    // introduces no new missing, so the decision survives nested single-recipe commits.
    private long missingTotal;

    private CraftPlannerV2(
            CraftGraph<K> graph,
            int visitCap,
            SearchBudget searchBudget,
            BoundedIntegerLinearSolver.WorkBudget lowWidthWorkBudget,
            DiagnosticsCollector diagnostics) {
        this.graph = graph;
        this.visitCap = Math.max(1, visitCap);
        this.searchBudget = searchBudget;
        this.fallbackBudget = new FallbackBudget(
                diagnostics.fallbackBudgetLimit(),
                diagnostics.sharedFallbackWorkBudget,
                diagnostics);
        this.lowWidthWorkBudget = lowWidthWorkBudget;
        this.diagnostics = diagnostics;
    }

    private CraftPlannerV2(
            PreparedGraph<K> preparedGraph,
            int visitCap,
            SearchBudget searchBudget,
            BoundedIntegerLinearSolver.WorkBudget lowWidthWorkBudget,
            DiagnosticsCollector diagnostics) {
        this(
                preparedGraph.graph,
                visitCap,
                searchBudget,
                lowWidthWorkBudget,
                diagnostics);
        this.preparedGraph = preparedGraph;
        loadPreparedGraph(preparedGraph);
    }

    public static <K> CraftPlan<K> plan(CraftGraph<K> graph, K target, long amount) {
        var session = new PlanningSession<K>();
        int reachableWork = session.compileReachableGraph(graph, target);
        return planDetailed(
                graph, target, amount, DEFAULT_VISIT_CAP,
                scaledSearchWorkBudget(reachableWork), reachableWork,
                session).plan();
    }

    public static <K> CraftPlan<K> plan(CraftGraph<K> graph, K target, long amount, int visitCap) {
        var session = new PlanningSession<K>();
        int reachableWork = session.compileReachableGraph(graph, target);
        return planDetailed(
                graph, target, amount, visitCap,
                scaledSearchWorkBudget(reachableWork), reachableWork,
                session).plan();
    }

    static <K> CraftPlan<K> plan(
            CraftGraph<K> graph,
            K target,
            long amount,
            int visitCap,
            int searchWorkBudget) {
        return planDetailed(graph, target, amount, visitCap, searchWorkBudget).plan();
    }

    /**
     * Plans the request and returns measurements collected by that exact run. Diagnostics never cause
     * a second traversal or a second planning pass.
     */
    public static <K> PlanningResult<K> planDetailed(
            CraftGraph<K> graph, K target, long amount) {
        var session = new PlanningSession<K>();
        int reachableWork = session.compileReachableGraph(graph, target);
        return planDetailed(
                graph, target, amount, DEFAULT_VISIT_CAP,
                scaledSearchWorkBudget(reachableWork), reachableWork, session);
    }

    /** Reuses immutable compilation and all work budgets across quantity probes of one calculation. */
    public static <K> PlanningResult<K> planDetailed(
            CraftGraph<K> graph,
            K target,
            long amount,
            PlanningSession<K> session) {
        Objects.requireNonNull(session, "session");
        int reachableWork = session.reachableWork(graph, target);
        return planDetailed(
                graph, target, amount, DEFAULT_VISIT_CAP,
                scaledSearchWorkBudget(reachableWork), reachableWork, session);
    }

    /** Exact display-only continuation using this session's normalized V2 graph. */
    public static <K> ExactCraftPlan<K> planExactDiagnostic(CraftGraph<K> graph, K target,
            BigInteger amount, PlanningSession<K> session, Set<K> emitted) {
        if (amount.signum() <= 0) throw new IllegalArgumentException("amount");
        ExactDiagnosticPlanner.checked(amount);
        PreparedGraph<K> prepared = session.preparedByOrientation.get(new Orientation<>(List.of(), false));
        if (prepared == null) {
            int reachableWork = session.reachableWork(graph, target);
            if (reachableWork > MAX_REACHABLE_PLANNING_WORK) {
                return new ExactCraftPlan<>(Map.of(), Map.of(), Map.of(target, amount),
                        Map.of(target, amount), true);
            }
            var deterministicDag = session.requireFullPreparation ? null : session.deterministicOrdinaryDag;
            if (deterministicDag != null) {
                return ExactBigTemplates.planDeterministicOrdinaryDag(graph, amount, deterministicDag, emitted);
            }
            // Exact display needs only the default orientation's normalized graph, without
            // spending search/orientation retries on a saturating long-path shortage probe.
            prepared = prepareDefaultOrientation(graph, target, session);
        }
        if (prepared == null) {
            return new ExactCraftPlan<>(Map.of(), Map.of(), Map.of(target, amount),
                    Map.of(target, amount), true);
        }
        return new ExactDiagnosticPlanner<>(graph, prepared.byproductSchedule.order(),
                prepared.patternsByOutput, prepared.suppressedPositiveFeedbackOutputs,
                prepared.linearContainerBootstrapReserves, emitted)
                .plan(target, amount, prepared.seedOrdered || !prepared.cutOutputs.isEmpty()
                        || prepared.contendedOutputCount > 0);
    }

    /** Finds a bounded ordinary template for independently certified oversized execution. */
    public static <K> Optional<CraftPlan<K>> findExactExecutionTemplate(
            CraftGraph<K> graph, K target, BigInteger amount, Map<K, BigInteger> stock) {
        return ExactBigTemplates.findUnitTemplate(graph, target, amount, stock, MAX_REACHABLE_PLANNING_WORK);
    }

    public static <K> long inferExactTemplateBatch(CraftGraph<K> graph, K target) {
        return ExactBigTemplates.inferTemplateBatch(graph, target, MAX_REACHABLE_PLANNING_WORK);
    }

    public static <K> Optional<CraftPlan<K>> findScaledExactExecutionTemplate(
            CraftGraph<K> graph, K target, BigInteger totalAmount, long batchAmount,
            Map<K, BigInteger> stock, boolean keepSubBatchSeeds) {
        return ExactBigTemplates.findScaledTemplate(
                graph, target, totalAmount, batchAmount, stock, keepSubBatchSeeds, MAX_REACHABLE_PLANNING_WORK);
    }

    public static <K> Optional<CraftPlan<K>> findResidualExactPlan(
            CraftGraph<K> graph, K target, long remainderAmount, Map<K, BigInteger> residualStock) {
        return ExactBigTemplates.findResidualPlan(
                graph, target, remainderAmount, residualStock, MAX_REACHABLE_PLANNING_WORK);
    }

    static <K> Optional<CraftPlan<K>> planBoundedExactTemplate(
            CraftGraph<K> graph, K target, long templateAmount, Map<K, Long> limits) {
        int budget = Math.min(20_000_000, Math.max(MIN_SEARCH_WORK_BUDGET,
                Integer.getInteger("thunderbolt.maxBigTemplateSearchWork", 20_000_000)));
        var templateGraph = graph.withStockLimits(limits);
        var session = new PlanningSession<K>();
        session.optimizeFeasible = false;
        var plan = planDetailed(templateGraph, target, templateAmount, DEFAULT_VISIT_CAP, budget,
                session.compileReachableGraph(templateGraph, target), session).plan();
        return plan.feasible() ? Optional.of(plan) : Optional.empty();
    }

    private static <K> PreparedGraph<K> prepareDefaultOrientation(
            CraftGraph<K> graph, K target, PlanningSession<K> session) {
        Objects.requireNonNull(session, "session");
        int reachableWork = session.reachableWork(graph, target);
        if (reachableWork > MAX_REACHABLE_PLANNING_WORK) {
            return null;
        }
        int searchWorkBudget = scaledSearchWorkBudget(reachableWork);
        int fallbackLimit = fallbackWorkBudget(reachableWork);
        session.bind(graph, target, searchWorkBudget, fallbackLimit, fallbackLimit);
        DiagnosticsCollector diagnostics =
                new DiagnosticsCollector(reachableWork, searchWorkBudget, session);
        SearchBudget budget = new SearchBudget(
                searchWorkBudget, session.searchWorkBudget, diagnostics);
        CraftPlannerV2<K> planner = new CraftPlannerV2<>(
                graph, DEFAULT_VISIT_CAP, budget, session.lowWidthWorkBudget, diagnostics);
        planner.objectiveDistances = session.inputDistances();
        planner.planningSession = session;
        PreparedGraph<K> compiled = planner.compileOrientation(
                target, List.of(), session.admittedDagIndex());
        session.preparedByOrientation.put(new Orientation<>(List.of(), false), compiled);
        return compiled;
    }

    static <K> PlanningResult<K> planDetailed(
            CraftGraph<K> graph,
            K target,
            long amount,
            int visitCap,
            int searchWorkBudget) {
        var session = new PlanningSession<K>();
        return planDetailed(
                graph, target, amount, visitCap, searchWorkBudget,
                session.compileReachableGraph(graph, target), session);
    }

    private static <K> PlanningResult<K> planDetailed(
            CraftGraph<K> graph, K target, long amount, int visitCap,
            int searchWorkBudget, int reachableWork, PlanningSession<K> session) {
        session.primaryFallback = null;
        var result = OptionalPlanningStages.planDetailed(graph, target, amount, visitCap,
                searchWorkBudget, reachableWork, session);
        if (result.plan().feasible()) session.releaseUnusedEntryIndex();
        // Repriced policies can discard useful partial stock. Preserve the established search's
        // incumbent and compare the independent ordinary witness only after its optimization ends.
        var fallback = session.primaryFallback;
        if (fallback != null && FeasibleConsumptionOptimizer.improves(result.plan(), fallback))
            return new PlanningResult<>(fallback, result.diagnostics());
        return result;
    }

    static <K> PlanningResult<K> planCore(
            CraftGraph<K> graph, K target, long amount, int visitCap, int searchWorkBudget,
            int reachableWork, PlanningSession<K> session) {
        long started = System.nanoTime();
        session.conservativeRingOptimalPlan = null;
        session.deterministicOrdinaryDagCompleted = false;
        session.validateOwner(graph, target);
        int fallbackLimit = fallbackWorkBudget(reachableWork);
        if (amount <= 0) {
            CraftPlan<K> empty = new CraftPlan<>(
                    true, true, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, false);
            return new PlanningResult<>(empty, DeterministicCatalystDag.deterministicDiagnostics(
                    reachableWork, searchWorkBudget, fallbackLimit,
                    0, 0, 0, 0, 0, 0, 0L, System.nanoTime() - started));
        }
        if (reachableWork <= MAX_REACHABLE_PLANNING_WORK) {
            var deterministicDag = session.requireFullPreparation ? null : session.deterministicOrdinaryDag;
            if (deterministicDag != null && amount < Sat.SAT) {
                long linearStarted = System.nanoTime();
                CraftPlan<K> fast = tryDeterministicOrdinaryDag(graph, target, amount, deterministicDag);
                if (fast != null) {
                    long now = System.nanoTime();
                    long linearNanos = Math.max(0L, now - linearStarted);
                    boolean reused = session.deterministicOrdinaryDagUsed;
                    session.deterministicOrdinaryDagUsed = true;
                    session.deterministicOrdinaryDagCompleted = !fast.feasible();
                    return new PlanningResult<>(fast, DeterministicCatalystDag.deterministicDiagnostics(
                            reachableWork, searchWorkBudget, fallbackLimit,
                            deterministicDag.keys.length, deterministicDag.patternCount(),
                            deterministicDag.inputCount, 1, reused ? 0 : 1, reused ? 1 : 0,
                            linearNanos, Math.max(0L, now - started)));
                }
            }
        }
        session.bind(
                graph,
                target,
                searchWorkBudget,
                fallbackLimit,
                fallbackLimit);
        DiagnosticsCollector diagnostics =
                new DiagnosticsCollector(reachableWork, searchWorkBudget, session);
        if (reachableWork > MAX_REACHABLE_PLANNING_WORK) {
            CraftPlan<K> boundedMissing = new CraftPlan<>(
                    true,
                    false,
                    Map.of(),
                    Map.of(),
                    Map.of(),
                    Map.of(target, amount),
                    Map.of(target, amount),
                    0,
                    true);
            return new PlanningResult<>(boundedMissing, diagnostics.finish(started, null));
        }
        SearchBudget budget = new SearchBudget(
                searchWorkBudget, session.searchWorkBudget, diagnostics);
        boolean directGlobalInfeasible = session.scannedPatternCount >= 64
                && InfeasibilityCertificate.isDirectTargetPureRawInfeasible(
                        graph, target, amount, session.primaryInputIndex, session.inputDistances());
        // Large byproduct closures pay for feedback analysis even when an ordinary DAG suffices.
        // Pure ordinary graphs retain their established first-pass route and batch choices.
        if (!directGlobalInfeasible && session.optimizeFeasible && graph.hasByproducts()
                && reachableWork > FeasibleConsumptionOptimizer.PRIMARY_MIN_GRAPH_WORK && amount < Sat.SAT) {
            long allowance = Math.min(FeasibleConsumptionOptimizer.primaryNanos(reachableWork) - session.primaryPolicyNanos,
                    PlanningCancellation.remainingNanos(Long.MAX_VALUE) / 8);
            int workAllowance = Math.min(FeasibleConsumptionOptimizer.PRIMARY_MAX_WORK - session.primaryPolicyWork,
                    Math.min(session.searchWorkBudget.remaining / 2,
                            Math.max(0, session.searchWorkBudget.remaining - reachableWork
                                    - Math.max(4_096, reachableWork / 16))));
            if (allowance > 0 && workAllowance > 0) {
                long primaryStarted = System.nanoTime();
                int workBefore = session.searchWorkBudget.remaining;
                FeasibleConsumptionOptimizer.PrimaryResult<K> primary = null;
                PlanningResult<K> regional = null;
                try (var ignored = PlanningCancellation.limitOptionalWork(allowance)) {
                    // Leave room to combine the rejected fixed policies into one small region.
                    int[] left = {workAllowance - Math.min(65_536, workAllowance / 4)};
                    primary = FeasibleConsumptionOptimizer.primaryPlan(graph, target, amount, session.primaryIndex(),
                            work -> {
                                if (work > left[0]) return false;
                                if (!budget.tryConsume(work)) return false;
                                left[0] -= work;
                                return true;
                            });
                    if (primary != null && primary.plan() == null) {
                        var probe = new PlanningSession<K>();
                        int localWork = probe.reachableWork(primary.graph(), target);
                        int localAllowance = workAllowance - (workBefore - session.searchWorkBudget.remaining);
                        if (localWork <= FeasibleConsumptionOptimizer.PRIMARY_MAX_REGION_WORK
                                && localWork < localAllowance && budget.tryConsume(localWork)) {
                            probe.optimizeFeasible = false;
                            probe.refineMissing = false;
                            probe.lowWidthWorkBudget = session.lowWidthWorkBudget;
                            probe.searchWorkBudget = session.searchWorkBudget;
                            probe.resolutionWorkBudget = session.resolutionWorkBudget;
                            probe.fallbackWorkBudget = session.fallbackWorkBudget;
                            regional = planCore(primary.graph(), target, amount, visitCap,
                                    localAllowance - localWork, localWork, probe);
                            if (regional.plan().feasible()) primary = primary.withPlan(regional.plan());
                        }
                    }
                } catch (PlanningCancellation.OptionalWorkLimit exhausted) {
                    // Keep any completed ordinary witness; external cancellation is never caught.
                } finally {
                    session.primaryPolicyNanos += Math.max(0L, System.nanoTime() - primaryStarted);
                    session.primaryPolicyWork += workBefore - session.searchWorkBudget.remaining;
                }
                diagnostics.graphCompileNanos += Math.max(0L, System.nanoTime() - primaryStarted);
                if (regional != null) diagnostics.recordRegionalWork(regional.diagnostics());
                if (primary != null && primary.plan() != null) {
                    session.primaryFallback = primary.plan();
                    if (primary.directStock()) {
                        diagnostics.recordPrimaryCompilation(primary);
                        return finish(primary.plan(), diagnostics, budget, started, graph, target, amount, session);
                    }
                }
            }
        }
        Map<K, Integer> objectiveDistances = session.inputDistances();
        BoundedIntegerLinearSolver.WorkBudget lowWidthWorkBudget = session.lowWidthWorkBudget;
        int orientationCharge = reachableWork;
        PrimaryInputIndex<K> dagIndex = session.admittedDagIndex();
        Map<Orientation<K>, PreparedGraph<K>> preparedByOrientation = session.preparedByOrientation;
        List<K> firstOrientation = List.of();
        PreparedGraph<K> firstPrepared =
                preparedByOrientation.get(new Orientation<>(firstOrientation, false));
        CraftPlannerV2<K> firstPlanner = firstPrepared == null
                ? new CraftPlannerV2<>(
                        graph,
                        visitCap,
                        budget,
                        lowWidthWorkBudget,
                        diagnostics)
                : new CraftPlannerV2<>(
                        firstPrepared,
                        visitCap,
                        budget,
                        lowWidthWorkBudget,
                        diagnostics);
        firstPlanner.objectiveDistances = objectiveDistances;
        firstPlanner.planningSession = session;
        firstPlanner.certifiedGlobalInfeasible = directGlobalInfeasible;
        firstPlanner.replenishment = session.replenishment;
        firstPlanner.replenishmentCompiled = session.replenishmentCompiled;
        firstPlanner.cutPolicies = session.cutPolicies;
        CraftPlan<K> rawFirst = firstPlanner.run(target, amount, firstOrientation, dagIndex);
        CraftPlan<K> first = UnorderedByproductSafety.protect(graph, rawFirst, target, amount);
        preparedByOrientation.put(new Orientation<>(firstOrientation, false), firstPlanner.preparedGraph);
        if (first.feasible()) {
            return finishProtected(rawFirst, first, diagnostics, budget, started, graph, target, amount, session);
        }
        if (firstPlanner.certifiedGlobalInfeasible) {
            session.replenishment = firstPlanner.replenishment;
            session.replenishmentCompiled = firstPlanner.replenishmentCompiled;
            session.cutPolicies = firstPlanner.cutPolicies;
            return finish(firstPlanner.guaranteeReplenishment(first, target, amount),
                    diagnostics, budget, started, graph, target, amount, session);
        }
        RefinementProbeState<K> probe = session.refinementProbe;
        if (probe != null) {
            if (probe.sharedReplenishment != null && probe.materialDagAdditionalStock != null) {
                CraftPlan<K> baseProbe = probe.sharedReplenishment.plan(
                        target, amount, probe.materialDagAdditionalStock);
                if (baseProbe != null && baseProbe.feasible()) {
                    return finish(baseProbe, diagnostics, budget, started, graph, target, amount, session);
                }
            }
            CraftPlan<K> dagOrdered = firstPlanner.tryMaterialDagOrders(target, amount);
            if (dagOrdered != null) return finish(dagOrdered, diagnostics, budget, started, graph, target, amount, session);
            return finish(first, diagnostics, budget, started, graph, target, amount, session);
        }
        // The original graph still contains all physical routes before the ranked and explicit cuts.
        if (session.refineMissing && reachableWork <= ConservativeRingSearch.MAX_GRAPH_WORK) {
            var assembly = ConservativeRingSearch.candidateAssembly(graph, session.primaryInputIndex, target, amount);
            if (assembly != null) {
                var rings = ConservativeRingSearch.tryPlanWithCertificate(
                        graph, session.primaryInputIndex, assembly, amount, budget::tryConsume);
                if (rings != null) {
                    if (rings.optimal()) session.conservativeRingOptimalPlan = rings.plan();
                    return new PlanningResult<>(rings.plan(), diagnostics.finish(started, budget));
                }
            }
        }
        CraftPlan<K> baseline = firstPlanner.replenishmentPlan(target, amount);
        session.replenishment = firstPlanner.replenishment;
        session.replenishmentCompiled = firstPlanner.replenishmentCompiled;
        session.cutPolicies = firstPlanner.cutPolicies;
        if (baseline != null && baseline.feasible()) {
            return finish(baseline, diagnostics, budget, started, graph, target, amount, session);
        }
        CraftPlan<K> dagOrdered = firstPlanner.tryMaterialDagCertificates(target, amount);
        if (dagOrdered == null) dagOrdered = firstPlanner.tryMaterialDagOrders(target, amount);
        if (dagOrdered != null) return finishProtected(dagOrdered, diagnostics, budget, started);
        CraftPlan<K> ranked = null;
        ProducibleRouteOrder.StructuralIndex<K> producibilityStructuralIndex = session.structuralIndex;
        for (boolean stockSeeded : new boolean[] {true, false}) {
            if (firstPlanner.cutOutputs.isEmpty()) break;
            if (!budget.tryConsume(orientationCharge)) break;
            Orientation<K> key = new Orientation<>(List.of(), false, stockSeeded ? 1 : 2);
            PreparedGraph<K> prepared = preparedByOrientation.get(key);
            if (prepared == null && producibilityStructuralIndex == null) {
                producibilityStructuralIndex = session.structuralIndex();
            }
            CraftPlannerV2<K> planner = prepared == null
                    ? new CraftPlannerV2<>(graph, visitCap, budget, lowWidthWorkBudget, diagnostics)
                    : new CraftPlannerV2<>(prepared, visitCap, budget, lowWidthWorkBudget, diagnostics);
            planner.objectiveDistances = objectiveDistances;
            planner.producibilityRanked = true;
            planner.producibilityStockSeeded = stockSeeded;
            planner.producibilityStructuralIndex = producibilityStructuralIndex;
            planner.uncutPositiveFeedbackOutputs = firstPlanner.uncutPositiveFeedbackOutputs;
            CraftPlan<K> rawCandidate = planner.run(target, amount, List.of(), dagIndex);
            if (producibilityStructuralIndex == null) {
                producibilityStructuralIndex = planner.producibilityStructuralIndex;
            }
            preparedByOrientation.putIfAbsent(key, planner.preparedGraph);
            CraftPlan<K> candidate = UnorderedByproductSafety.protect(graph, rawCandidate, target, amount);
            if (candidate.feasible()) {
                return finishProtected(
                        rawCandidate, candidate, diagnostics, budget, started, graph, target, amount, session);
            }
            if (!candidate.budgetExhausted()) {
                ranked = ranked == null ? candidate : betterPlan(ranked, candidate, objectiveDistances);
            }
            if (stockSeeded
                    && !first.budgetExhausted()
                    && !firstPlanner.requiresSeedOrderedPlanning
                    && budget.initial > 1
                    && !session.isFeasibilityProbeOnly()
                    && (session.optimizeFeasible || session.refineMissing)
                    && InfeasibilityCertificate.proveFarkasPotentialInfeasible(
                            graph, target, amount,
                            ranked != null ? ranked : first,
                            session.primaryInputIndex, objectiveDistances)) {
                CraftPlan<K> diagnosis = ranked == null ? first : betterPlan(first, ranked, objectiveDistances);
                return finish(firstPlanner.guaranteeReplenishment(diagnosis, target, amount),
                        diagnostics, budget, started, graph, target, amount, session);
            }
        }
        if (first.budgetExhausted()) {
            return finish(firstPlanner.guaranteeReplenishment(first, target, amount), diagnostics, budget, started, graph, target, amount, session);
        }
        CraftPlan<K> bestIncomplete = ranked == null ? first : betterPlan(first, ranked, objectiveDistances);

        CycleAnalysis<K> cycleAnalysis = firstPlanner.cutOutputs.isEmpty()
                ? null : session.cycleAnalysis();
        Map<K, Integer> explicitCutStableRank = session.explicitCutStableRank();
        boolean orientationCutoff = false;
        int orientationAttempts = 0;
        // Preserve the existing DFS orientations. An explicit incoming-producer cut offers an
        // additional DAG family, but must not replace directions the old traversal could execute.
        for (boolean explicitCuts : new boolean[] {false, true}) {
            if (cycleAnalysis == null) break;
            Deque<List<K>> frontier = new ArrayDeque<>();
            Set<List<K>> seenOrientations = new HashSet<>();
            seenOrientations.add(firstOrientation);
            orientationCutoff |= enqueueOrientations(
                    frontier, seenOrientations, firstOrientation,
                    firstPlanner.orientationRoots(first, cycleAnalysis, target, explicitCuts), cycleAnalysis,
                    explicitCuts);
            if (!explicitCuts) {
                List<K> combined = firstPlanner.combinedOrientationRoots(first, cycleAnalysis, target);
                if (!combined.isEmpty() && seenOrientations.add(combined)) frontier.addFirst(combined);
            }

            diagnostics.recordFrontierSize(frontier.size());

            while (!frontier.isEmpty()) {
                if (orientationAttempts >= MAX_CONVERSION_ORIENTATION_RETRIES) {
                    diagnostics.recordSearchCutoff();
                    return finish(firstPlanner.guaranteeReplenishment(
                            markBudgetExhausted(bestIncomplete), target, amount), diagnostics, budget, started, graph, target, amount, session);
                }
                List<K> orientation = frontier.removeFirst();
                if (!budget.tryConsume(orientationCharge)) {
                    return finish(firstPlanner.guaranteeReplenishment(
                            markBudgetExhausted(bestIncomplete), target, amount), diagnostics, budget, started, graph, target, amount, session);
                }
                orientationAttempts++;
                PreparedGraph<K> prepared = preparedByOrientation.get(new Orientation<>(orientation, explicitCuts));
                CraftPlannerV2<K> planner = prepared == null
                        ? new CraftPlannerV2<>(
                                graph,
                                visitCap,
                                budget,
                                lowWidthWorkBudget,
                                diagnostics)
                        : new CraftPlannerV2<>(
                                prepared,
                                visitCap,
                                budget,
                                lowWidthWorkBudget,
                                diagnostics);
                planner.objectiveDistances = objectiveDistances;
                planner.explicitCuts = explicitCuts;
                if (explicitCuts) {
                    planner.explicitCutCycleAnalysis = cycleAnalysis;
                    planner.explicitCutStableRank = explicitCutStableRank;
                }
                planner.uncutPositiveFeedbackOutputs = firstPlanner.uncutPositiveFeedbackOutputs;
                CraftPlan<K> rawCandidate = planner.run(target, amount, orientation, dagIndex);
                if (explicitCuts && explicitCutStableRank == null) {
                    explicitCutStableRank = planner.explicitCutStableRank;
                }
                CraftPlan<K> candidate = UnorderedByproductSafety.protect(graph, rawCandidate, target, amount);
                preparedByOrientation.putIfAbsent(new Orientation<>(orientation, explicitCuts), planner.preparedGraph);
                if (candidate.feasible()) {
                    return finishProtected(
                            rawCandidate, candidate, diagnostics, budget, started, graph, target, amount, session);
                }
                if (candidate.budgetExhausted()) {
                    return finish(
                            firstPlanner.guaranteeReplenishment(markBudgetExhausted(betterPlan(
                                    bestIncomplete, candidate, objectiveDistances)), target, amount),
                            diagnostics, budget, started, graph, target, amount, session);
                }
                bestIncomplete = betterPlan(bestIncomplete, candidate, objectiveDistances);
                // Keep this attempt's other component choices while repairing its remaining shortfall.
                // Every combination is replayed from the original stock; plans are never spliced.
                orientationCutoff |= enqueueOrientations(
                        frontier, seenOrientations, orientation,
                        planner.orientationRoots(candidate, cycleAnalysis, target, explicitCuts), cycleAnalysis,
                        explicitCuts);
                diagnostics.recordFrontierSize(frontier.size());
            }
        }
        if (orientationCutoff) {
            diagnostics.recordSearchCutoff();
            bestIncomplete = markBudgetExhausted(bestIncomplete);
        }
        return finish(firstPlanner.guaranteeReplenishment(bestIncomplete, target, amount), diagnostics, budget, started, graph, target, amount, session);
    }

    /**
     * Direct topological demand sweep for an acyclic, single-route ordinary DAG admitted
     * during entry scanning. Writes only private local arrays and publishes a plan only when every
     * quantity and intermediate value stays below {@link Sat#SAT}. Uncovered raw leaves form
     * a replenishment witness for the same recipe counts; saturation falls back to general planning.
     */
    @SuppressWarnings("unchecked")
    private static <K> CraftPlan<K> tryDeterministicOrdinaryDag(
            CraftGraph<K> graph,
            K target,
            long amount,
            PrimaryInputIndex.DeterministicOrdinaryDag<K> dag) {
        PlanningCancellation.check();
        long rootStock = graph.stock(target);
        if (rootStock >= amount) {
            Map<K, Long> single = Map.of(target, amount);
            return new CraftPlan<>(true, true, Map.of(), single, Map.of(), Map.of(), single, 1, false);
        }
        if (dag.hasSimpleCatalysts()) {
            return DeterministicCatalystDag.tryPlan(graph, target, amount, rootStock, dag);
        }
        CraftPattern<K>[] patterns = dag.patterns;
        Object[] keys = dag.keys;
        int[] inputStarts = dag.inputStarts;
        if (rootStock == 0L && inputStarts[1] == 1) {
            long inStock = graph.stock((K) keys[1]);
            if (inStock > 0L) {
                CraftPlan<K> direct = tryCoveredSingleDirectInput(
                        target, amount, patterns[0], (K) keys[1], inStock);
                if (direct != null) return direct;
            }
        }
        int n = keys.length;
        int[] inputKeyIds = dag.inputKeyIds;
        int[] topoOrder = dag.topoOrder;
        long[] need = new long[n];
        long[] used = null;
        long[] fired = new long[n];
        need[0] = amount;
        int done = 0;
        int usedCount = 0;
        int firedCount = 0;
        int onlyUsedIdx = -1;

        for (int step = 0; step < n; step++) {
            if ((step & 255) == 0 && step > 0) PlanningCancellation.check();
            int i = topoOrder == null ? step : topoOrder[step];
            long d = need[i];
            if (d <= 0L) continue;
            if (d >= Sat.SAT) return null;
            done++;
            K key = (K) keys[i];
            long stock = i == 0 ? rootStock : graph.stock(key);
            if (stock > 0L) {
                long fromStock = Math.min(d, stock);
                if (used == null) used = new long[n];
                used[i] = fromStock;
                usedCount++;
                onlyUsedIdx = i;
                d -= fromStock;
                if (d == 0L) continue;
            }
            CraftPattern<K> pattern = i < patterns.length ? patterns[i] : null;
            if (pattern == null) {
                return DeterministicCatalystDag.finishOrdinaryShortage(graph, target, amount, dag,
                        need, used, fired, step, i, d, done, usedCount, firedCount, onlyUsedIdx);
            }
            long outAmt = pattern.outputAmount();
            if (outAmt >= Sat.SAT) return null;
            long times = Sat.ceilDiv(d, outAmt);
            if (times <= 0L || times >= Sat.SAT || Sat.mul(times, outAmt) >= Sat.SAT) return null;
            fired[i] = times;
            firedCount++;
            List<CraftInput<K>> inputs = pattern.inputs();
            int inStart = inputStarts[i];
            for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                if ((s & 4095) == 0 && s > 0) PlanningCancellation.check();
                long inAmt = inputs.get(s).amount();
                if (inAmt >= Sat.SAT) return null;
                long req = Sat.mul(inAmt, times);
                if (req >= Sat.SAT) return null;
                int inId = inputKeyIds[inStart + s];
                long nextNeed = Sat.add(need[inId], req);
                if (nextNeed >= Sat.SAT) return null;
                need[inId] = nextNeed;
            }
        }

        Map<CraftPattern<K>, Long> firedMap;
        if (firedCount == 0) {
            firedMap = Map.of();
        } else {
            firedMap = new IdentityHashMap<>(firedCount);
            for (int i = 0; i < n; i++) {
                long t = fired[i];
                if (t > 0L) firedMap.put(patterns[i], t);
            }
        }
        Map<K, Long> usedMap;
        if (usedCount == 0) {
            usedMap = Map.of();
        } else if (usedCount == 1) {
            usedMap = Map.of((K) keys[onlyUsedIdx], used[onlyUsedIdx]);
        } else {
            usedMap = Maps.newHashMapWithExpectedSize(usedCount);
            for (int i = 0; i < n; i++) {
                long u = used[i];
                if (u > 0L) usedMap.put((K) keys[i], u);
            }
        }
        Map<K, Long> grossMap;
        if (done == 1) {
            grossMap = Map.of(target, amount);
        } else {
            grossMap = Maps.newHashMapWithExpectedSize(done);
            for (int i = 0; i < n; i++) {
                long g = need[i];
                if (g > 0L) grossMap.put((K) keys[i], g);
            }
        }
        return new CraftPlan<>(true, true, firedMap, usedMap, Map.of(), Map.of(), grossMap, done, false);
    }

    /** Completes a zero-target-stock, single-input root pattern before allocating whole-DAG scratch arrays. */
    private static <K> CraftPlan<K> tryCoveredSingleDirectInput(
            K target, long amount, CraftPattern<K> rootPattern, K inKey, long inStock) {
        long outAmt = rootPattern.outputAmount();
        CraftInput<K> input = rootPattern.inputs().get(0);
        long inAmt = input.amount();
        if (outAmt >= Sat.SAT || inAmt >= Sat.SAT) return null;
        long times = Sat.ceilDiv(amount, outAmt);
        if (times <= 0L || times >= Sat.SAT || Sat.mul(times, outAmt) >= Sat.SAT) return null;
        long req = Sat.mul(inAmt, times);
        if (req <= 0L || req >= Sat.SAT || inStock < req) return null;
        BigInteger exactIn = input.exactAmount();
        if (exactIn.bitLength() > 62 || exactIn.longValue() != inAmt) return null;
        Map<CraftPattern<K>, Long> firedMap = new IdentityHashMap<>(1);
        firedMap.put(rootPattern, times);
        Map<K, Long> grossMap = Maps.newHashMapWithExpectedSize(2);
        grossMap.put(target, amount);
        grossMap.put(inKey, req);
        return new CraftPlan<>(
                true, true, firedMap, Map.of(inKey, req),
                Map.of(), Map.of(), grossMap, 2, false);
    }

    /** Rebuildable primary DAG certificates, independent of optional route-search time. */
    private CraftPlan<K> tryMaterialDagCertificates(K target, long amount) {
        PlanningSession<K> session = planningSession;
        if (diagnostics.reachableWorkEstimate > MaterialDagOrders.MAX_GRAPH_WORK) return null;
        if (session.materialDagCertificates == null) {
            var accepted = new ArrayList<CraftPlan<K>>(1);
            var family = MaterialDagOrders.compileCertificateFamily(graph, target, lowWidthWorkBudget, order -> {
                CraftPlan<K> plan = tryMaterialDagCertificate(order, target, amount);
                if (plan == null) return false;
                accepted.add(plan);
                return true;
            }, preparedGraph.order);
            // A deadline/work-limited prefix is never a complete proof of infeasibility.
            if (family.portfolio().complete()) session.materialDagCertificates = family;
            if (!accepted.isEmpty()) return accepted.get(0);
        } else {
            for (var order : session.materialDagCertificates.portfolio().candidates()) {
                CraftPlan<K> plan = tryMaterialDagCertificate(order, target, amount);
                if (plan != null) return plan;
            }
        }
        return null;
    }

    private CraftPlan<K> tryMaterialDagCertificate(MaterialDagOrders.Candidate<K> order,
            K target, long amount) {
        PlanningCancellation.check();
        if (!order.maySupply(amount)) return null;
        if (!lowWidthWorkBudget.tryConsume(16L * reachableWorkEstimate(order.graph(), target))) return null;
        var plan = order.tryFixedPlan(target, amount, lowWidthWorkBudget);
        if (plan == null) return null;
        plan = UnorderedByproductSafety.protect(graph, order.restore(plan), target, amount);
        PlanningCancellation.check();
        return plan.feasible() ? plan : null;
    }
    /** Small material-order portfolio; every result is a complete ordinary DAG replay, never a splice. */
    private CraftPlan<K> tryMaterialDagOrders(K target, long amount) {
        PlanningSession<K> session = planningSession;
        if (diagnostics.reachableWorkEstimate > MaterialDagOrders.MAX_GRAPH_WORK
                || session.materialDagOrderAttempts >= 120) return null;
        // Replenishment probes already run inside the caller's bounded optional deadline.
        // Quartering that slice again gives a 100 ms refinement only ~25 ms to certify a
        // smaller supplement, turning a portfolio timeout into a heuristic false negative.
        // Keep the portfolio's own cumulative cap and all shared work budgets unchanged.
        var scope = MaterialDagOrders.limitWork(session.materialDagOrderNanos, !session.refineMissing);
        if (scope == null) return null;
        long started = System.nanoTime();
        RefinementProbeState<K> probeState = session.refinementProbe;
        boolean reusedPortfolio = session.materialDagOrders != null
                || (probeState != null && probeState.materialDagOrderTemplates != null);
        int triedFullPrefix = 0;
        try (var ignored = scope) {
            if (session.materialDagOrders == null) {
                var templates = probeState == null ? null : probeState.materialDagOrderTemplates;
                var primary = templates == null ? session.materialDagCertificates : null;
                session.materialDagCertificatePrefix = primary != null && primary.reusableFor(graph, target)
                        ? primary.portfolio().candidates().size() : 0;
                class PortfolioProbe {
                    int index;
                    int fullIndex;
                    CraftPlan<K> accepted;
                    boolean test(MaterialDagOrders.Candidate<K> order) {
                        int current = index++;
                        accepted = tryMaterialDagOrder(order, current, target, amount, session, true,
                                current < session.materialDagCertificatePrefix);
                        return accepted != null || session.materialDagOrderAttempts >= 120;
                    }
                    boolean finishFamily(List<MaterialDagOrders.Candidate<K>> orders) {
                        for (; fullIndex < orders.size() && session.materialDagOrderAttempts < 120; fullIndex++) {
                            accepted = tryMaterialDagOrder(orders.get(fullIndex), fullIndex, target, amount, session, false,
                                    fullIndex < session.materialDagCertificatePrefix);
                            if (accepted != null) return true;
                        }
                        return session.materialDagOrderAttempts >= 120;
                    }
                }
                var probe = new PortfolioProbe();
                var portfolio = templates == null
                        ? MaterialDagOrders.compilePortfolio(graph, target, lowWidthWorkBudget, probe::test,
                                preparedGraph.order, probe::finishFamily, primary)
                        : MaterialDagOrders.refreshPortfolio(templates,
                                probeState.materialDagAdditionalStock, target, lowWidthWorkBudget, probe::test,
                                session.preferredMaterialDagOrder);
                session.materialDagOrders = portfolio.candidates();
                triedFullPrefix = probe.fullIndex;
                session.materialDagOrdersComplete = portfolio.complete()
                        && (templates == null || probeState.materialDagOrderTemplatesComplete);
                if (probe.accepted != null) return probe.accepted;
                session.preferredMaterialDagOrder = 0;
            }
            // Complete the cheap policy scan before any full planning probe can consume the
            // remaining deadline. Cached supports and harder allocations retain the full path.
            int count = session.materialDagOrders.size();
            for (int offset = triedFullPrefix; offset < count && session.materialDagOrderAttempts < 120; offset++) {
                int index = (session.preferredMaterialDagOrder + offset) % count;
                var candidate = tryMaterialDagOrder(session.materialDagOrders.get(index),
                        index, target, amount, session, false, index < session.materialDagCertificatePrefix);
                if (candidate != null) return candidate;
            }
        } catch (PlanningCancellation.OptionalWorkLimit exhausted) {
            // Only this optional portfolio stopped; retain the ordinary cut/search fallback.
        } finally {
            session.materialDagOrderNanos += Math.max(0L, System.nanoTime() - started);
        }
        if (reusedPortfolio && !session.materialDagOrdersComplete) {
            // The original portfolio may have stopped before reaching a support enabled by
            // replenishment. Reused supports are a fast path, never an infeasibility proof.
            // Try stock-local compilation only if the same cumulative time/attempt/work
            // bounds permit it; do not carry index-based preparations across portfolios.
            // A fresh compilation rejected by the shared work budget cannot make progress
            // by recursively repeating it. Only a reused prefix receives this one retry.
            if (probeState != null) {
                probeState.materialDagOrderTemplates = null;
                probeState.materialDagOrderTemplatesComplete = false;
            }
            session.materialDagOrders = null;
            session.materialDagOrdersComplete = false;
            if (session.preparedMaterialDagOrders != null) session.preparedMaterialDagOrders.clear();
            session.materialDagCertificatePrefix = 0;
            session.preferredMaterialDagOrder = 0;
            return tryMaterialDagOrders(target, amount);
        }
        return null;
    }

    private CraftPlan<K> tryMaterialDagOrder(MaterialDagOrders.Candidate<K> order, int index,
            K target, long amount, PlanningSession<K> session, boolean fixedOnly, boolean fixedAlreadyTried) {
        PlanningCancellation.check();
        if (!order.maySupply(amount) || session.materialDagOrderAttempts >= 120) return null;
        if (fixedOnly && fixedAlreadyTried) return null;
        CraftGraph<K> projected = order.graph();
        int charge = reachableWorkEstimate(projected, target);
        // Compilation and replay retain the same shared work/attempt/cumulative time limits.
        if (!lowWidthWorkBudget.tryConsume(16L * charge)) return null;
        if (!fixedAlreadyTried) {
            var fixed = order.tryFixedPlan(target, amount, lowWidthWorkBudget);
            if (fixed != null) {
                fixed = UnorderedByproductSafety.protect(graph, order.restore(fixed), target, amount);
                PlanningCancellation.check();
                if (fixed.feasible()) {
                    session.preferredMaterialDagOrder = index;
                    return fixed;
                }
            }
        }
        if (fixedOnly) return null;
        session.materialDagOrderAttempts++;
        var preparedOrders = session.preparedMaterialDagOrders();
        PreparedGraph<K> prepared = preparedOrders.get(index);
        CraftPlannerV2<K> planner = prepared == null
                ? new CraftPlannerV2<>(projected, visitCap, searchBudget, lowWidthWorkBudget, diagnostics)
                : new CraftPlannerV2<>(prepared, visitCap, searchBudget, lowWidthWorkBudget, diagnostics);
        planner.objectiveDistances = objectiveDistances;
        planner.materialDagProjection = true;
        CraftPlan<K> candidate = planner.run(target, amount, List.of());
        preparedOrders.putIfAbsent(index, planner.preparedGraph);
        if (!candidate.feasible()) return null;
        candidate = UnorderedByproductSafety.protect(graph, order.restore(candidate), target, amount);
        PlanningCancellation.check();
        if (!candidate.feasible()) return null;
        session.preferredMaterialDagOrder = index;
        return candidate;
    }

    private CraftPlan<K> replenishmentPlan(K target, long amount) {
        if (!replenishmentCompiled) {
            replenishment = ConservativeReplenishment.compileOrIgnoreByproducts(
                    graph, preparedGraph.order, patternsByOutput,
                    preparedGraph.itemToId, preparedGraph.patternsById);
            cutPolicies = compileCutPolicies(target);
            replenishmentCompiled = true;
        }
        if (!replenishmentEvaluated) {
            replenishmentBaseline = replenishment == null ? null : replenishment.plan(target, amount, Map.of());
            var evaluated = new ArrayList<CraftPlan<K>>();
            for (var policy : cutPolicies) {
                CraftPlan<K> candidate = policy.plan(target, amount, Map.of());
                if (candidate != null) evaluated.add(candidate);
                if (candidate != null && (replenishmentBaseline == null
                        || MissingRefinement.strictlyDominates(candidate.missing(), replenishmentBaseline.missing())))
                    replenishmentBaseline = candidate;
            }
            cutPolicyPlans = List.copyOf(evaluated);
            // An oversized probe declines only this quantity, not the session's reusable policy.
            replenishmentEvaluated = true;
        }
        return replenishmentBaseline;
    }

    private List<ConservativeReplenishment<K>> compileCutPolicies(K target) {
        if (cutOutputs.isEmpty() || diagnostics.reachableWorkEstimate > 128) return List.of();
        CycleAnalysis<K> cycles = planningSession != null
                ? planningSession.cycleAnalysis()
                : CycleAnalysis.analyze(graph, target);
        return SmallDagPolicies.compile(graph, target, cycles);
    }

    /** A cheaper diagnosis is retained only if its supplement also makes the stable policy ready. */
    private CraftPlan<K> guaranteeReplenishment(CraftPlan<K> candidate, K target, long amount) {
        if (candidate.feasible()) return candidate;
        CraftPlan<K> baseline = replenishmentPlan(target, amount);
        if (baseline == null) return refineOrdinaryByproductMissing(candidate, target, amount);
        if (replenishment == null || (replenishment.ignoresByproducts() && !cutPolicyPlans.isEmpty()
                && candidate.firings().keySet().stream().allMatch(pattern -> pattern.byproducts().isEmpty())))
            return refineOrdinaryByproductMissing(preferDominatingPolicy(candidate), target, amount);
        CraftPlan<K> selected;
        if (baseline.missing().entrySet().stream().allMatch(entry ->
                candidate.missing().getOrDefault(entry.getKey(), 0L) >= entry.getValue())) {
            selected = MissingRefinement.strictlyDominates(baseline.missing(), candidate.missing())
                    ? baseline : candidate;
        } else {
            CraftPlan<K> supplied = replenishment.plan(target, amount, candidate.missing());
            boolean reproduced = supplied != null && supplied.feasible();
            for (var policy : cutPolicies) {
                if (reproduced) break;
                CraftPlan<K> alternative = policy.plan(target, amount, candidate.missing());
                reproduced = alternative != null && alternative.feasible();
            }
            boolean candidateRecheck = !reproduced
                    && (candidate.missing().equals(flowLeafDiagnosis) || candidate.firings().keySet().stream()
                    .anyMatch(pattern -> !pattern.byproducts().isEmpty()))
                    && rechecksReplenishment(candidate, target, amount);
            selected = supplied != null && supplied.feasible() ? candidate
                    : reproduced && MissingRefinement.strictlyDominates(candidate.missing(), baseline.missing())
                            || candidateRecheck ? candidate : baseline;
        }
        selected = preferDominatingPolicy(selected);
        if (candidate.budgetExhausted()) selected = markBudgetExhausted(selected);
        if (cutOutputs.isEmpty() && (preparedGraph.contendedOutputCount == 0
                || replenishment.provesMinimumMissing(target, amount, selected.missing()))) {
            return selected;
        }
        return refineMissing(selected, target, amount);
    }

    private CraftPlan<K> refineOrdinaryByproductMissing(CraftPlan<K> plan, K target, long amount) {
        // Ordinary side outputs lack a monotone recipe policy, but a fully replayed calculation
        // with the exact proposed supplement is still a replenishment witness. Stateful tools and
        // private pools retain their established path rather than being folded into this probe.
        if (!plan.usedReusableStock().isEmpty()) return plan;
        for (var patterns : patternsByOutput.values()) for (var pattern : patterns) {
            PlanningCancellation.check();
            for (var input : pattern.inputs()) {
                if (input.returned() || input.remainder() != null || input.reusableStockSource() != null)
                    return plan;
            }
        }
        return refineMissing(plan, target, amount);
    }

    private CraftPlan<K> preferDominatingPolicy(CraftPlan<K> original) {
        CraftPlan<K> selected = original;
        // Preserve incomparable supply vectors: a different distance tier or smaller sum alone
        // does not prove a Pareto improvement. Each accepted policy survives replenishment.
        for (var alternative : cutPolicyPlans) {
            if (MissingRefinement.strictlyDominates(alternative.missing(), selected.missing()))
                selected = alternative;
        }
        return original.budgetExhausted() ? markBudgetExhausted(selected) : selected;
    }

    private CraftPlan<K> refineMissing(CraftPlan<K> plan, K target, long amount) {
        PlanningSession<K> session = planningSession;
        if (!session.refineMissing || plan.feasible() || plan.missing().isEmpty()
                || session.missingRefinementProbes >= MAX_MISSING_REFINEMENT_PROBES) return plan;
        int probeCharge = diagnostics.reachableWorkEstimate;
        if (searchBudget.remaining < probeCharge || session.searchWorkBudget.remaining < probeCharge) {
            return plan;
        }
        long remaining = MAX_MISSING_REFINEMENT_NANOS - session.missingRefinementNanos;
        // Reserve time for the original caller to finish adapting its already-valid plan.
        remaining = Math.min(remaining, PlanningCancellation.remainingNanos(Long.MAX_VALUE) / 4L);
        if (remaining <= 0L) return plan;
        long started = System.nanoTime();
        try (var ignored = PlanningCancellation.limitOptionalWork(remaining)) {
            var farkasBound = (!cutOutputs.isEmpty() || replenishment == null || replenishment.ignoresByproducts())
                    ? InfeasibilityCertificate.minimumSupplyBound(
                            graph, target, amount, session.primaryInputIndex, objectiveDistances)
                    : null;
            return MissingRefinement.refine(graph, plan, preparedGraph.order,
                    current -> replenishment != null && cutOutputs.isEmpty()
                            && replenishment.provesMinimumMissing(target, amount, current.missing()),
                    (current, key) -> {
                        long base = replenishment != null && cutOutputs.isEmpty()
                                ? replenishment.minimumSupply(target, amount, current.missing(), key) : -1L;
                        if (farkasBound != null) {
                            long upper = current.missing().getOrDefault(key, 0L);
                            if (upper > 0L && farkasBound.minimumSupply(current.missing(), key) >= upper) {
                                return upper;
                            }
                        }
                        return base;
                    },
                    supplied -> probeReplenishment(supplied, target, amount),
                    count -> diagnostics.missingRefinementImprovements++);
        } finally {
            long elapsed = Math.max(0L, System.nanoTime() - started);
            session.missingRefinementNanos += elapsed;
            diagnostics.missingRefinementNanos += elapsed;
        }
    }

    private boolean rechecksReplenishment(CraftPlan<K> candidate, K target, long amount) {
        // The unary-flow diagnosis already carries a complete material DAG. Certify its
        // exact supplement directly, so slower Java 17 cold starts do not discard a proof
        // merely because a redundant optional planning pass expires.
        if (candidate.usedReusableStock().isEmpty()) {
            var ready = MaterialDagReplay.tryPlan(graph.withAdditionalStock(candidate.missing()),
                    candidate.firings(), target, amount);
            if (ready != null && ready.feasible()) return true;
        }
        PlanningSession<K> session = planningSession;
        if (!session.refineMissing) return false;
        long remaining = Math.min(Math.max(MAX_MISSING_REFINEMENT_NANOS,
                        Math.min(2_000_000_000L, diagnostics.reachableWorkEstimate * 25_000L))
                        - session.missingRefinementNanos,
                PlanningCancellation.remainingNanos(Long.MAX_VALUE) / 4L);
        if (remaining <= 0L) return false;
        long started = System.nanoTime();
        try (var ignored = PlanningCancellation.limitOptionalWork(remaining)) {
            CraftPlan<K> ready = probeReplenishment(candidate.missing(), target, amount);
            return ready != null && ready.feasible();
        } catch (PlanningCancellation.OptionalWorkLimit exhausted) {
            return false;
        } finally {
            long elapsed = Math.max(0L, System.nanoTime() - started);
            session.missingRefinementNanos += elapsed;
            diagnostics.missingRefinementNanos += elapsed;
        }
    }

    private CraftPlan<K> probeReplenishment(Map<K, Long> supplied, K target, long amount) {
        PlanningSession<K> session = planningSession;
        int charge = diagnostics.reachableWorkEstimate;
        if (session.missingRefinementProbes >= MAX_MISSING_REFINEMENT_PROBES
                || searchBudget.remaining < charge
                || session.searchWorkBudget.remaining < charge) return null;
        if (!searchBudget.tryConsume(charge)) return null;
        session.missingRefinementProbes++;
        diagnostics.missingRefinementProbes++;
        CraftGraph<K> suppliedGraph = graph.withAdditionalOrdinaryStock(supplied);
        if (replenishment != null && !replenishment.ignoresByproducts() && cutOutputs.isEmpty()) {
            // A leaf-route switch can spend stock the fixed policy left unused. Allocate the
            // proposed inventory in batches before rebuilding the full graph, then certify every
            // firing against that exact inventory. This shares the existing work/deadline limits.
            var direct = replenishment.planBatchAware(target, amount, supplied, lowWidthWorkBudget);
            if (direct != null && direct.feasible()) {
                var ready = MaterialDagReplay.tryPlan(suppliedGraph, direct.firings(), target, amount);
                if (ready != null && ready.feasible()) return ready;
            }
        }
        var probeSession = session.newProbe();
        probeSession.preferredMaterialDagOrder = session.preferredMaterialDagOrder;
        probeSession.refinementProbe = new RefinementProbeState<>(
                replenishment, session.materialDagOrders, session.materialDagOrdersComplete, supplied);
        probeSession.shareTopologyFrom(session, suppliedGraph, target);
        if (preparedGraph != null && preparedGraph.canRebindStock() && !producibilityRanked && !explicitCuts) {
            probeSession.preparedByOrientation.put(
                    new Orientation<>(List.of(), false),
                    preparedGraph.rebindStock(suppliedGraph, supplied));
        }
        // The stock-sensitive capacities are recompiled. Reusing PreparedGraph without rebinding
        // would silently reuse the old stock limits; rebindStock recomputes only capacityById and
        // lazy capacity orders while sharing the stock-independent orientation topology.
        return planDetailed(suppliedGraph, target, amount, 1,
                1, charge, probeSession).plan();
    }

    /** One hint per affected conversion SCC, replayed together against the original stock. */
    private List<K> combinedOrientationRoots(CraftPlan<K> plan, CycleAnalysis<K> cycles, K target) {
        var selected = new ArrayList<K>();
        var covered = new HashSet<K>();
        for (K root : orientationRoots(plan, cycles, target, false, Integer.MAX_VALUE)) {
            if (covered.contains(root) || !cycles.mayReorient(root)) continue;
            selected.add(root);
            covered.addAll(cycles.membersOf(root));
        }
        // Tiny combinations already fit the existing search. A single additional candidate avoids
        // spending one whole-plan retry per independent component on larger graphs.
        return selected.size() >= 3 ? List.copyOf(selected) : List.of();
    }

    /** At most one more than the retry limit, so omitted directions remain an explicit cutoff. */
    private List<K> orientationRoots(CraftPlan<K> plan, CycleAnalysis<K> cycleAnalysis, K target,
                                     boolean explicitCuts) {
        return orientationRoots(plan, cycleAnalysis, target, explicitCuts, MAX_CONVERSION_ORIENTATION_RETRIES);
    }

    private List<K> orientationRoots(CraftPlan<K> plan, CycleAnalysis<K> cycleAnalysis, K target,
                                     boolean explicitCuts, int rootLimit) {
        // The DFS cut position inside a cycle depends on sibling arrival order, so a bad cut can
        // surface its shortfall on ANOTHER member of the same cycle instead of on the recorded
        // cut output. Attribute missing at member granularity and try the most-starved
        // orientation first, so the bounded retries go to the cuts that actually hurt.
        List<Map.Entry<K, Long>> reorientCandidates = new ArrayList<>();
        Map<K, Long> causalMissing = new HashMap<>(plan.missing());
        // A cut may force an otherwise unnecessary raw route. Its deficit then lives outside the
        // SCC (D -> E), so retain the selected route's causal chain back to the cut output E.
        for (int i = preparedGraph.order.size() - 1; i >= 0; i--) {
            K output = preparedGraph.order.get(i);
            long shortfall = causalMissing.getOrDefault(output, 0L);
            var routes = patternsByOutput.getOrDefault(output, List.of());
            for (int p = 0; p < routes.size(); p++) {
                var pattern = routes.get(p);
                if (plan.firings().getOrDefault(pattern, 0L) <= 0L) continue;
                var inputs = pattern.inputs();
                for (int slot = 0; slot < inputs.size(); slot++) {
                    var input = inputs.get(slot);
                    shortfall = Sat.add(shortfall, causalMissing.getOrDefault(input.key(), 0L));
                }
            }
            if (shortfall > 0L) causalMissing.put(output, shortfall);
        }
        Map<K, Long> missingByCycleMember = new HashMap<>();
        for (K cutOutput : cutOutputs) {
            Long attributedMissing = missingByCycleMember.get(cutOutput);
            if (attributedMissing == null) {
                Set<K> members = cycleAnalysis.membersOf(cutOutput);
                attributedMissing = causalMissing.getOrDefault(cutOutput, 0L);
                for (K member : members) {
                    if (!member.equals(cutOutput)) {
                        attributedMissing = Sat.add(
                                attributedMissing, causalMissing.getOrDefault(member, 0L));
                    }
                }
                // Many cut recipes can share one complex SCC. Attribute its deficit once,
                // instead of rescanning every member for each cut (quadratic in SCC size).
                for (K member : members) missingByCycleMember.put(member, attributedMissing);
                missingByCycleMember.put(cutOutput, attributedMissing);
            }
            if (attributedMissing > 0) {
                reorientCandidates.add(Map.entry(cutOutput, attributedMissing));
            }
        }
        // A cut can force a competing acyclic recipe and move the entire deficit outside its SCC.
        // No selected-input attribution then reaches the cut, although repairing it frees that raw
        // route. Probe the structural cuts when this happens, under the same shared retry budget.
        if (reorientCandidates.isEmpty()) {
            for (K output : preparedGraph.order) {
                if (cutOutputs.contains(output)) reorientCandidates.add(Map.entry(output, 0L));
            }
        }
        reorientCandidates.sort((left, right) -> Long.compare(right.getValue(), left.getValue()));
        Set<K> orientationRoots = new LinkedHashSet<>();
        Set<K> affectedCycleMembers = new HashSet<>();
        for (Map.Entry<K, Long> candidate : reorientCandidates) {
            K cutOutput = candidate.getKey();
            if (!affectedCycleMembers.contains(cutOutput)) {
                affectedCycleMembers.addAll(cycleAnalysis.membersOf(cutOutput));
            }
        }

        if (!explicitCuts) {
            for (Map.Entry<K, Long> candidate : reorientCandidates) {
                if (orientationRoots.size() > rootLimit) break;
                if (cycleAnalysis.mayReorient(candidate.getKey())) orientationRoots.add(candidate.getKey());
            }
        }
        // A legacy DFS root cuts its descendants; an explicit cut removes incoming producers at
        // the root itself. Retain the former's input hints and the latter's stocked-boundary hints.
        List<K> stockedOrder = new ArrayList<>(preparedGraph.order);
        if (explicitCuts) stockedOrder.sort(java.util.Comparator.comparingInt(
                (K key) -> -objectiveDistances.getOrDefault(key, 0)));
        for (K stocked : stockedOrder) {
            if (orientationRoots.size() > rootLimit) break;
            if (!affectedCycleMembers.contains(stocked) || graph.stock(stocked) <= 0L) continue;
            if (explicitCuts) orientationRoots.add(stocked);
            else for (CraftPattern<K> pattern : graph.patternsFor(stocked)) {
                for (CraftInput<K> input : pattern.inputs()) {
                    if (orientationRoots.size() > rootLimit) break;
                    if (!input.returned() && input.remainder() == null
                            && cycleAnalysis.membersOf(stocked).contains(input.key())
                            && !input.key().equals(target)) orientationRoots.add(input.key());
                }
            }
        }
        if (explicitCuts) {
            for (Map.Entry<K, Long> candidate : reorientCandidates) {
                if (orientationRoots.size() > rootLimit) break;
                if (affectedCycleMembers.contains(candidate.getKey())) orientationRoots.add(candidate.getKey());
            }
        }
        // The useful cut need not already have stock: an acyclic external producer can supply it.
        for (K member : preparedGraph.order) {
            if (orientationRoots.size() > rootLimit) break;
            if (affectedCycleMembers.contains(member)) orientationRoots.add(member);
        }
        return List.copyOf(orientationRoots);
    }

    /**
     * Depth-first extensions preserve progress in other SCCs instead of restarting every cut alone.
     * Replacing a root in the same SCC is necessary: the first DFS root already fixes its direction.
     * The new root runs first because another component's DFS may also reach this upstream SCC.
     * Only direction hints are combined; shared raw stock, seeds and byproducts are validated anew.
     */
    private static <K> boolean enqueueOrientations(
            Deque<List<K>> frontier,
            Set<List<K>> seen,
            List<K> previous,
            List<K> roots,
            CycleAnalysis<K> cycleAnalysis,
            boolean explicitCuts) {
        int count = Math.min(roots.size(), MAX_CONVERSION_ORIENTATION_RETRIES);
        // DFS directions combine repaired components first. Explicit cut sets grow breadth-first,
        // so one bad singleton cannot spend every retry on its supersets before another is tested.
        for (int position = 0; position < count; position++) {
            PlanningCancellation.check();
            int i = explicitCuts ? position : count - 1 - position;
            K root = roots.get(i);
            if (explicitCuts && previous.contains(root)) continue;
            Set<K> members = cycleAnalysis.membersOf(root);
            List<K> combined = new ArrayList<>(previous.size() + 1);
            combined.add(root);
            for (K retained : previous) {
                if (!root.equals(retained) && (explicitCuts || !members.contains(retained))) {
                    combined.add(retained);
                }
            }
            List<K> orientation = explicitCuts ? cycleAnalysis.canonicalCuts(combined) : List.copyOf(combined);
            if (seen.add(orientation)) {
                if (explicitCuts) frontier.addLast(orientation);
                else frontier.addFirst(orientation);
            }
        }
        // The initial run plus at most 16 retries each enqueue at most 16 states. No full product
        // is materialized, even when many components or many roots in one component are eligible.
        return roots.size() > count;
    }

    private static <K> PlanningResult<K> finish(
            CraftPlan<K> plan,
            DiagnosticsCollector diagnostics,
            SearchBudget budget,
            long started, CraftGraph<K> graph, K target, long amount, PlanningSession<K> session) {
        plan = UnorderedByproductSafety.protect(graph, plan, target, amount);
        if (!plan.feasible() && session.primaryFallback != null) plan = session.primaryFallback;
        return finishProtected(plan, diagnostics, budget, started);
    }

    /** Only completed protect() results may use this path; keep the outer exit checkpoint. */
    private static <K> PlanningResult<K> finishProtected(CraftPlan<K> plan,
            DiagnosticsCollector diagnostics, SearchBudget budget, long started) {
        PlanningCancellation.check();
        return new PlanningResult<>(plan, diagnostics.finish(started, budget));
    }

    private static <K> PlanningResult<K> finishProtected(
            CraftPlan<K> rawPlan,
            CraftPlan<K> protectedPlan,
            DiagnosticsCollector diagnostics,
            SearchBudget budget,
            long started, CraftGraph<K> graph, K target, long amount, PlanningSession<K> session) {
        CraftPlan<K> plan = protectedPlan == rawPlan && protectedPlan.feasible()
                ? protectedPlan
                : UnorderedByproductSafety.protect(graph, protectedPlan, target, amount);
        if (!plan.feasible() && session.primaryFallback != null) plan = session.primaryFallback;
        return finishProtected(plan, diagnostics, budget, started);
    }

    /**
     * The first planner run remains the ordinary linear/integer path. A bounded conversion-cut retry
     * is charged by the whole reachable graph size, keeping total work near {@code O(E log E)}.
     */
    static <K> int scaledSearchWorkBudget(CraftGraph<K> graph, K target) {
        return scaledSearchWorkBudget(reachableWorkEstimate(graph, target));
    }

    private static int scaledSearchWorkBudget(int work) {
        int log = 32 - Integer.numberOfLeadingZeros(Math.max(1, work));
        long scaled = (long) work * (log + 4L);
        return (int) Math.min(
                DEFAULT_SEARCH_WORK_BUDGET,
                Math.max(MIN_SEARCH_WORK_BUDGET, scaled));
    }

    private static int fallbackWorkBudget(int reachableWork) {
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

    /**
     * Exact planner preference: missing first, then stock use, then recipe executions. Missing and
     * stock are compared as vectors indexed by shortest dependency distance from the requested
     * root. Missing is minimized near-to-far, while stock use is minimized far-to-near: the latter
     * prefers consuming an already-made near-root item over consuming deeper ingredients to remake
     * it, without rewarding a recipe merely for consuming more units. This avoids overflow-prone
     * scalar weights and makes the priority independent of request magnitude.
     */
    private static <K> CraftPlan<K> betterPlan(
            CraftPlan<K> current,
            CraftPlan<K> candidate,
            Map<K, Integer> distances) {
        int comparison = compareGraded(
                gradedAmounts(candidate.missing(), Map.of(), distances),
                gradedAmounts(current.missing(), Map.of(), distances),
                false);
        if (comparison < 0) return candidate;
        if (comparison > 0) return current;

        comparison = compareGraded(
                gradedAmounts(candidate.usedStock(), candidate.usedReusableStock(), distances),
                gradedAmounts(current.usedStock(), current.usedReusableStock(), distances),
                true);
        if (comparison < 0) return candidate;
        if (comparison > 0) return current;

        BigInteger candidateExecutions = executionTotal(candidate);
        BigInteger currentExecutions = executionTotal(current);
        return candidateExecutions.compareTo(currentExecutions) < 0 ? candidate : current;
    }

    private static <K> java.util.NavigableMap<Integer, Long> gradedAmounts(
            Map<K, Long> ordinary,
            Map<ReusableStockUsageKey<K>, Long> reusable,
            Map<K, Integer> distances) {
        java.util.NavigableMap<Integer, Long> tiers = new java.util.TreeMap<>();
        for (Map.Entry<K, Long> entry : ordinary.entrySet()) {
            int distance = distances.getOrDefault(entry.getKey(), Integer.MAX_VALUE);
            tiers.merge(distance, entry.getValue(), Sat::add);
        }
        for (Map.Entry<ReusableStockUsageKey<K>, Long> entry : reusable.entrySet()) {
            int distance = distances.getOrDefault(entry.getKey().key(), Integer.MAX_VALUE);
            tiers.merge(distance, entry.getValue(), Sat::add);
        }
        return tiers;
    }

    private static int compareGraded(
            java.util.NavigableMap<Integer, Long> left,
            java.util.NavigableMap<Integer, Long> right,
            boolean deepestFirst) {
        java.util.NavigableSet<Integer> tiers = new java.util.TreeSet<>(left.keySet());
        tiers.addAll(right.keySet());
        Iterable<Integer> orderedTiers = deepestFirst ? tiers.descendingSet() : tiers;
        for (int tier : orderedTiers) {
            int comparison = Long.compare(
                    left.getOrDefault(tier, 0L), right.getOrDefault(tier, 0L));
            if (comparison != 0) return comparison;
        }
        return 0;
    }

    private static BigInteger executionTotal(CraftPlan<?> plan) {
        return plan.executionCount();
    }

    private static <K> Map<K, Integer> shortestInputDistances(CraftGraph<K> graph, K target) {
        Map<K, Integer> distances = new LinkedHashMap<>();
        Deque<K> queue = new ArrayDeque<>();
        distances.put(target, 0);
        queue.addLast(target);
        while (!queue.isEmpty()) {
            PlanningCancellation.check();
            K output = queue.removeFirst();
            int nextDistance = distances.get(output) + 1;
            for (CraftPattern<K> pattern : graph.patternsFor(output)) {
                for (CraftInput<K> input : pattern.inputs()) {
                    Integer previous = distances.get(input.key());
                    if (previous == null || nextDistance < previous) {
                        distances.put(input.key(), nextDistance);
                        queue.addLast(input.key());
                    }
                }
            }
        }
        return Map.copyOf(distances);
    }

    static <K> CraftPlan<K> markBudgetExhausted(CraftPlan<K> plan) {
        return new CraftPlan<>(
                plan.supported(),
                plan.feasible(),
                plan.firings(),
                plan.usedStock(),
                plan.usedReusableStock(),
                plan.missing(),
                plan.grossDemand(),
                plan.itemsProcessed(),
                true);
    }

    private PreparedGraph<K> compileOrientation(
            K target, List<K> priorityRoots, PrimaryInputIndex<K> dagIndex) {
        PlanningCancellation.check();
        long compileStarted = System.nanoTime();
        if (uncutPositiveFeedbackOutputs == null) {
            identifyPositiveFeedbackByproducts(target, false);
            uncutPositiveFeedbackOutputs = snapshotPatternValues(
                    suppressedPositiveFeedbackOutputs, Set::copyOf);
        } else {
            suppressedPositiveFeedbackOutputs.putAll(uncutPositiveFeedbackOutputs);
        }

        // Build an acyclic view of the reachable recipe graph: a DFS from the target drops any
        // recipe whose input is an ancestor still being expanded (a back-edge), i.e. AE2's
        // "去头尾". The resulting graph facts are frozen and reused by amount probes and any
        // retry of this cycle orientation.
        int dagHint = objectiveDistances.size();
        Set<K> items = dagHint > 16 ? Sets.newLinkedHashSetWithExpectedSize(dagHint) : new LinkedHashSet<>();
        List<K> postOrder = new ArrayList<>(Math.max(16, dagHint));
        buildDag(target, priorityRoots, postOrder, items, dagIndex);
        // A reverse recipe removed by this DAG cannot amplify the side output any more.
        // Keep suppression for every retained growing return, including unused alternatives.
        suppressedPositiveFeedbackOutputs.clear();
        identifyPositiveFeedbackByproducts(target, true);
        if (!requiresSeedOrderedPlanning
                && ordinaryReturnedSeedKeys.stream().anyMatch(reachableByproductKeys::contains)) {
            // A byproduct might otherwise appear in the aggregate pool before the pattern that
            // needs the catalyst is executable.
            requiresSeedOrderedPlanning = true;
        }
        List<K> order = new ArrayList<>(postOrder.size());
        for (int i = postOrder.size() - 1; i >= 0; i--) {
            order.add(postOrder.get(i));
        }
        buildOrderIndex(order);
        // Include primary and byproduct material flow in SCC classification before any
        // algebraic pass can treat a returned state as supply. Only proven non-growing marked
        // graphs survive as ordinary feedback components; gain/ambiguous loops are excluded.
        ConservativeFeedbackAnalysis.Analysis<K> feedbackAnalysis =
                ConservativeFeedbackAnalysis.analyzeAll(order, patternsByOutput, orderItemToId, orderPatternsById);
        conservativeFeedbackComponents = feedbackAnalysis.components();
        canonicalFeedbackFallbackComponents = feedbackAnalysis.fallbacks();
        boolean requiresCraftableFeedbackOrder = false;
        for (ConservativeFeedbackAnalysis.Component<K> component
                : conservativeFeedbackComponents) {
            if (component.hasExternalProducer()) {
                craftableConservativeFeedbackPatterns.addAll(component.patterns());
                boolean containerFeedback = component.patterns().stream()
                        .flatMap(pattern -> pattern.inputs().stream())
                        .anyMatch(input -> input.remainder() != null);
                requiresCraftableFeedbackOrder |= !containerFeedback;
            }
        }
        if (requiresCraftableFeedbackOrder) {
            // A general feedback seed made by an acyclic producer still needs ordered validation:
            // aggregate balance may cancel its input against its own later output. A container
            // remainder is the narrow exception because fireLinear withholds one returned batch
            // and the conservative prefix postcondition validates the exact startup marking.
            requiresSeedOrderedPlanning = true;
        }
        indexLinearContainerBootstrapReserves();
        indexSeedOrderedDependencyCone(order);
        this.capacity = capacityFromOrder(order, items.size());
        ByproductSchedule<K> compiledByproductSchedule = lowWidthByproductSchedule(order);
        PreparedGraph<K> compiled = snapshotPreparedGraph(order, items, compiledByproductSchedule);
        diagnostics.recordPreparedGraph(compiled, false, System.nanoTime() - compileStarted);
        return compiled;
    }

    private CraftPlan<K> run(K target, long amount, List<K> priorityRoots) {
        return run(target, amount, priorityRoots, null);
    }

    private CraftPlan<K> run(K target, long amount, List<K> priorityRoots, PrimaryInputIndex<K> dagIndex) {
        PlanningCancellation.check();
        diagnostics.recordPlanRun();
        if (amount <= 0) {
            return new CraftPlan<>(true, true, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, false);
        }
        if (objectiveDistances.isEmpty()) {
            objectiveDistances = shortestInputDistances(graph, target);
        }

        Set<K> items;
        if (preparedGraph == null) {
            preparedGraph = compileOrientation(target, priorityRoots, dagIndex);
            items = preparedGraph.items;
        } else {
            items = preparedGraph.items;
            diagnostics.recordPreparedGraph(preparedGraph, true, 0L);
        }

        // Build the same conservative producer-before-consumer schedule for every normalized DAG.
        // Seed-sensitive graphs may use its safe edges for the count model, but only the recursive
        // replay below may accept the result as executable; the aggregate pass alone is not allowed to
        // bootstrap a returned catalyst from its own outputs.
        ByproductSchedule<K> byproductSchedule = preparedGraph.byproductSchedule;
        List<K> replayOrder = byproductSchedule.order();
        activeReplayOrder = replayOrder;
        activeReplayRanks = null;

        CraftPlan<K> linearDiagnosis = null;
        // 1) Linear backbone (v2-memo-deps / v2-lazy-deduct): one topological aggregation pass,
        //    each item resolved exactly once = O(n + E). On a seed-sensitive graph this is a demand
        //    baseline only; accepting it directly could let an output algebraically start its own seed.
        long linearStarted = System.nanoTime();
        CraftPlan<K> linear = linearPass(replayOrder, target, amount);
        diagnostics.addLinearPassNanos(System.nanoTime() - linearStarted);
        if (linear.feasible() && !requiresSeedOrderedPlanning) {
            return enforceCycleBootstrap(linear, target, amount);
        }
        if (!requiresSeedOrderedPlanning || !linear.feasible()) {
            linearDiagnosis = linear;
        }
        boolean cyclicMainPlan = !cutOutputs.isEmpty()
                && planningSession != null
                && !planningSession.isFeasibilityProbeOnly()
                && (planningSession.optimizeFeasible || planningSession.refineMissing);
        if (!certifiedGlobalInfeasible && !linear.feasible() && !requiresSeedOrderedPlanning
                && searchBudget.initial > 1 && cyclicMainPlan) {
            certifiedGlobalInfeasible = InfeasibilityCertificate.proveHornSatInfeasible(
                    graph, target, amount, planningSession.primaryInputIndex, objectiveDistances);
        }
        if (certifiedGlobalInfeasible && !linear.feasible() && !cutOutputs.isEmpty()) {
            return enforceCycleBootstrap(linearDiagnosis, target, amount);
        }

        Map<CraftPattern<K>, Long> fixedFirings = new IdentityHashMap<>();
        Set<K> fixedItems = new HashSet<>();
        Set<CraftPattern<K>> orderedValidationPatterns =
                java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        Set<K> orderedValidationItems = new HashSet<>();
        Set<CraftPattern<K>> speculativeByproductPatterns =
                java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        Set<K> speculativeByproductItems = new HashSet<>();
        List<SolvedLowWidthComponent<K>> solvedComponents = new ArrayList<>();

        LowWidthAnalysis<K> lowWidth = analyzeLowWidthComponents(
                byproductSchedule, target, amount, linear.firings());
        if (lowWidth != null) {
            replayOrder = lowWidth.replayOrder();
        }
        boolean capacityProvedInfeasible = !requiresSeedOrderedPlanning
                && lowWidth != null
                && lowWidth.optimisticTargetCapacity() < amount;
        if (capacityProvedInfeasible) {
            // Sum-of-routes capacity deliberately double-counts shared stock, so falling below
            // the request is a proof of infeasibility on an ordinary DAG. Stateful startup stays on
            // exact replay because its one-time reserve is intentionally absent from this capacity.
            diagnostics.recordLowWidthCapacityProof();
            // Keep the proof, but let sparse flow improve the leaf diagnosis before returning.
        }

        CraftPlan<K> independentDiagnosis = null;
        if (lowWidth != null && byproductSchedule.hasRelevantByproducts()
                && lowWidth.components().stream().anyMatch(c -> !c.exactSolverEligible())) {
            CraftPlan<K> independent = tryIndependentRawStock(
                    byproductSchedule, target, amount, linear.firings(), lowWidth.components().size());
            if (independent != null && independent.feasible()) return independent;
            independentDiagnosis = independent;
        }

        var leafSupplyFirings = new IdentityHashMap<CraftPattern<K>, Long>();
        var leafSupplyPatterns = java.util.Collections.newSetFromMap(new IdentityHashMap<CraftPattern<K>, Boolean>());
        boolean componentProvedInfeasible = false;
        if (lowWidth != null) {
            var witnesses = new IntegerWitnessCache();
            for (LowWidthComponent<K> component : lowWidth.components()) {
                LowWidthSolve<K> exact;
                // A recognized unary network has a direct integral solver and a leaf diagnosis.
                // Try it before the dense model at every width; unsupported recipes keep their
                // existing admission limits and every exported result still goes through replay.
                var unit = UnitMaterialFlow.trySolveWithLeafSupply(graph, component.items(), component.patterns(),
                        component.externalDemand(), component.externalSupply(), lowWidthWorkBudget);
                if (unit == null) unit = CommonInputFlow.trySolve(graph, component.items(), component.patterns(),
                        component.externalDemand(), component.externalSupply(), lowWidthWorkBudget);
                if (unit == null && !capacityProvedInfeasible)
                    unit = WholeBatchAllocation.trySolve(graph, component.items(), component.patterns(),
                            component.externalDemand(), component.externalSupply(), lowWidthWorkBudget);
                if (unit != null) {
                    if (unit.leafSupplyFirings() != null) {
                        leafSupplyFirings.putAll(unit.leafSupplyFirings());
                        leafSupplyPatterns.addAll(component.patterns());
                    }
                    exact = new LowWidthSolve<>(unit.status(), unit.firings(), Set.of(), 0);
                } else {
                    if (!component.exactSolverEligible() || capacityProvedInfeasible) continue;
                    exact = solveLowWidthComponent(component, List.of(),
                            isPureByproductMaterialComponent(component) ? witnesses : null);
                }
                diagnostics.recordLowWidthAttempt();
                diagnostics.recordLowWidthResult(exact.status(), exact.integerNodes());
                if (exact.status() == BoundedIntegerLinearSolver.Status.INFEASIBLE) {
                    if (component.infeasibilityProof() && linearDiagnosis != null
                            && !isPureByproductMaterialComponent(component)) {
                        // A pure byproduct model also restricts primary-demand support. Its failure still
                        // needs ordered shortage replay to retain useful side-output credit.
                        // This proves only the current cut orientation. planDetailed remains responsible
                        // for trying the other admitted conversion orientations before final failure.
                        componentProvedInfeasible = true;
                    }
                    continue;
                }
                if (exact.firings() != null) {
                    solvedComponents.add(new SolvedLowWidthComponent<>(component, exact));
                    fixedFirings.putAll(exact.firings());
                    fixedItems.addAll(component.items());
                    if (isPureByproductMaterialComponent(component)) {
                        fixedByproductReplayItems.addAll(component.items());
                        orderedValidationPatterns.addAll(component.patterns());
                        orderedValidationItems.addAll(component.items());
                        for (CraftPattern<K> pattern : component.patterns()) {
                            if (pattern.outputAmount() > 1L) {
                                fixedBatchReplayOutputs.add(pattern.output());
                            }
                        }
                    }
                    if (component.requiresOrderedValidation()) {
                        orderedValidationPatterns.addAll(component.patterns());
                        orderedValidationItems.addAll(component.items());
                    }
                    if (component.reusesByproducts()) {
                        speculativeByproductPatterns.addAll(component.patterns());
                        speculativeByproductItems.addAll(component.items());
                    }
                }
            }
        }

        if (!leafSupplyPatterns.isEmpty()) {
            // Include every solved component and the fixed request prefix before diagnosing.
            // A local virtual source cannot authorize a feasible plan or hide another deficit.
            var candidate = new IdentityHashMap<CraftPattern<K>, Long>(linear.firings());
            for (var solved : solvedComponents)
                for (var pattern : solved.component().patterns()) candidate.remove(pattern);
            for (var pattern : leafSupplyPatterns) candidate.remove(pattern);
            candidate.putAll(fixedFirings);
            candidate.putAll(leafSupplyFirings);
            CraftPlan<K> diagnosis = MaterialDagReplay.tryLeafMissingPlan(graph, candidate, target, amount);
            if (diagnosis != null) {
                if (diagnosis.feasible()) return enforceCycleBootstrap(diagnosis, target, amount);
                flowLeafDiagnosis = diagnosis.missing();
                if (independentDiagnosis == null
                        || !MissingRefinement.strictlyDominates(independentDiagnosis.missing(), diagnosis.missing()))
                    independentDiagnosis = diagnosis;
            }
        }
        if (componentProvedInfeasible || capacityProvedInfeasible) {
            CraftPlan<K> diagnosis = independentDiagnosis != null
                    && !MissingRefinement.strictlyDominates(linearDiagnosis.missing(), independentDiagnosis.missing())
                    ? independentDiagnosis : linearDiagnosis;
            return enforceCycleBootstrap(diagnosis, target, amount);
        }

        if (!fixedItems.isEmpty() && !orderedValidationItems.isEmpty()) {
            // Side outputs can feed a different recipe for the same primary output, or a sibling
            // hidden behind a wrapper. Item-at-a-time recursive replay can order those badly even
            // though the solved counts form a full material DAG. Certify the whole vector directly.
            var candidateFirings = new IdentityHashMap<CraftPattern<K>, Long>(linear.firings());
            for (var component : solvedComponents)
                for (var pattern : component.component().patterns()) candidateFirings.remove(pattern);
            candidateFirings.putAll(fixedFirings);
            CraftPlan<K> dagPlan = MaterialDagReplay.tryPlan(graph, candidateFirings, target, amount);
            if (dagPlan != null) return dagPlan;
            if (diagnostics.reachableWorkEstimate <= MaterialDagOrders.MAX_GRAPH_WORK) {
                CraftPlan<K> smallPlan = MaterialDagReplay.trySmallPlan(graph, candidateFirings, target, amount);
                if (smallPlan != null) return smallPlan;
            }
        }

        if (!fixedItems.isEmpty()
                && orderedValidationItems.isEmpty()
                && !requiresSeedOrderedPlanning) {
            // Replay the complete request once. Solved components use their exact firing vector;
            // wide/cutoff components keep the ordinary dynamic-capacity allocation. This is the
            // common fast path for a globally wide graph made from independent narrow kernels.
            LinearPassState<K> pinned = linearPassState(
                    replayOrder, target, amount, Map.of(), fixedFirings, fixedItems);
            if (!pinned.fixedAllocationFailed() && pinned.miss().isEmpty()) {
                CraftPlan<K> exactHybrid = new CraftPlan<>(
                        true, true, pinned.fired(), pinned.used(), Map.of(), Map.of(),
                        pinned.gross(), pinned.done(), false);
                return enforceCycleBootstrap(exactHybrid, target, amount);
            }
            if (pinned.fixedAllocationFailed()) {
                // A balance-feasible byproduct vector may deliberately overproduce a primary
                // output solely to obtain its side output. Ordered replay validates that
                // relaxation. Reopen only rejected byproduct components; independent ordinary
                // components remain pinned.
                discardSpeculativeByproductFixes(
                        fixedFirings,
                        fixedItems,
                        speculativeByproductPatterns,
                        speculativeByproductItems);
            }
        }
        if (!requiresSeedOrderedPlanning && orderedValidationItems.isEmpty()) {
            // 1b) Allocation repair: search over the contended outputs' route allocations only,
            //     each candidate evaluated by one O(E) sweep. The sweep is the same aggregation
            //     the linear backbone uses, so this applies exactly where the backbone's feasible
            //     answers are already trusted: catalysts resolve through the shared seed reserve,
            //     fixed conversion rings arrive here already cut to a DAG, and contracted
            //     gain/feedback loops keep their compile-time bookkeeping. Unlike the recursive
            //     search this can SPLIT one product's demand across routes; the cycle-bootstrap
            //     check afterwards may still veto a plan, in which case the recursion runs.
            CraftPlan<K> repaired = allocationRepair(
                    replayOrder, target, amount, fixedFirings, fixedItems);
            if (repaired != null && repaired.feasible()) {
                CraftPlan<K> bootstrapped = enforceCycleBootstrap(repaired, target, amount);
                if (bootstrapped.feasible()) {
                    return bootstrapped;
                }
            }
        }

        CraftPlan<K> unitBatches = tryUnitBatchRecovery(replayOrder, target, amount);
        if (unitBatches != null) return unitBatches;

        if (orderedValidationItems.isEmpty()) {
            // Recursive execution already has exact byproduct ordering. A relaxed aggregate vector
            // that did not pass complete validation must not become a hard recursive quota.
            discardSpeculativeByproductFixes(
                    fixedFirings,
                    fixedItems,
                    speculativeByproductPatterns,
                    speculativeByproductItems);
        }

        // 2) Contended cone only: fall back to the budgeted recursive search (trail + rollback).
        initializeRecursiveExecution();
        if (!indexedRecursive) {
            for (K x : items) {
                PlanningCancellation.check();
                stockLeft.put(x, graph.stock(x));
            }
        }
        int recursiveMark = trail.size();
        int processedAtRecursiveMark = processed;
        fixedFiringQuota.putAll(fixedFirings);
        fixedFallbackItems.addAll(fixedItems);
        long searchStarted = System.nanoTime();
        obtain(target, amount, true);
        CraftPlan<K> fallback = snapshotRecursivePlan();

        if (!fallback.feasible()
                && !orderedValidationItems.isEmpty()
                && !searchBudget.exhausted()
                && !diagnostics.resolutionExhausted()) {
            // The integer seed model deliberately uses a cheap host-capacity relaxation. Validate its
            // selected active set with the real ordered acquisition/max-flow machinery. A failed
            // validation becomes a no-good over that component's route-support bits; solve once more
            // before reopening the compatibility fallback. The shared exact-work budget bounds every
            // retry, and independent ordinary components stay pinned.
            resetRecursiveExecution(recursiveMark, processedAtRecursiveMark);
            for (SolvedLowWidthComponent<K> solvedComponent : solvedComponents) {
                LowWidthComponent<K> component = solvedComponent.component();
                LowWidthSolve<K> rejected = solvedComponent.solve();
                if (!component.requiresOrderedValidation()
                        || rejected.decisionSupport().isEmpty()
                        || searchBudget.exhausted()
                        || diagnostics.resolutionExhausted()) {
                    continue;
                }
                diagnostics.recordLowWidthAttempt();
                LowWidthSolve<K> retry = solveLowWidthComponent(
                        component, List.of(rejected.decisionSupport()));
                diagnostics.recordLowWidthResult(retry.status(), retry.integerNodes());
                if (retry.firings() == null) {
                    continue;
                }

                Map<CraftPattern<K>, Long> retriedFirings =
                        new IdentityHashMap<>(fixedFirings);
                for (CraftPattern<K> pattern : component.patterns()) {
                    retriedFirings.remove(pattern);
                }
                retriedFirings.putAll(retry.firings());
                var retriedVector = new IdentityHashMap<CraftPattern<K>, Long>(linear.firings());
                for (var solved : solvedComponents)
                    for (var pattern : solved.component().patterns()) retriedVector.remove(pattern);
                retriedVector.putAll(retriedFirings);
                CraftPlan<K> certified = MaterialDagReplay.tryPlan(graph, retriedVector, target, amount);
                if (certified == null && diagnostics.reachableWorkEstimate <= MaterialDagOrders.MAX_GRAPH_WORK)
                    certified = MaterialDagReplay.trySmallPlan(graph, retriedVector, target, amount);
                if (certified != null) {
                    diagnostics.addSearchNanos(System.nanoTime() - searchStarted);
                    return certified;
                }
                fixedFiringQuota.putAll(retriedFirings);
                fixedFallbackItems.addAll(fixedItems);
                obtain(target, amount, true);
                CraftPlan<K> retried = snapshotRecursivePlan();
                if (retried.feasible()) {
                    diagnostics.addSearchNanos(System.nanoTime() - searchStarted);
                    return enforceCycleBootstrap(retried, target, amount);
                }
                resetRecursiveExecution(recursiveMark, processedAtRecursiveMark);
            }

            // A cutoff, unsupported state detail, or multi-component conflict stays on the existing
            // bounded compatibility path. It does not trigger a whole-plan rerun.
            for (CraftPattern<K> pattern : orderedValidationPatterns) {
                fixedFirings.remove(pattern);
            }
            fixedItems.removeAll(orderedValidationItems);
            fixedFiringQuota.putAll(fixedFirings);
            fixedFallbackItems.addAll(fixedItems);
            obtain(target, amount, true);
            fallback = snapshotRecursivePlan();
        }
        diagnostics.addSearchNanos(System.nanoTime() - searchStarted);
        if (!fallback.feasible() && independentRawStockCutoff)
            fallback = markBudgetExhausted(fallback);
        if (!fallback.feasible() && independentDiagnosis != null) {
            boolean cutoff = fallback.budgetExhausted();
            // Both are complete diagnoses. Prefer the globally balanced proposal unless the
            // fallback actually dominates it. A raw leaf used directly by the root is still a
            // leaf; dependency distance alone must not discard its smaller shared-stock deficit.
            if (!MissingRefinement.strictlyDominates(fallback.missing(), independentDiagnosis.missing()))
                fallback = independentDiagnosis;
            if (cutoff) fallback = markBudgetExhausted(fallback);
        }
        boolean budgetTruncated = fallback.budgetExhausted();
        // A budget-truncated descent stops mid-graph and reports still-craftable intermediates as
        // missing (e.g. "2 x complex component" instead of the millions of raw units their subtree
        // needs). The aggregate pass has already expanded the same request all the way to raw leaves,
        // so its diagnosis is the actionable one; the plan stays flagged budget-exhausted because
        // alternate routes were still never fully explored.
        if (budgetTruncated && linearDiagnosis != null && hasCraftableMissing(fallback)) {
            CraftPlan<K> diagnosis = new CraftPlan<>(true, false,
                    linearDiagnosis.firings(),
                    linearDiagnosis.usedStock(),
                    linearDiagnosis.usedReusableStock(),
                    linearDiagnosis.missing(),
                    linearDiagnosis.grossDemand(),
                    linearDiagnosis.itemsProcessed(),
                    true);
            return enforceCycleBootstrap(diagnosis, target, amount);
        }
        return enforceCycleBootstrap(fallback, target, amount);
    }

    /** Relax only raw-stock coupling, then certify the combined vector against the actual inventory.
     * Local solutions are proposals: no local feasibility or infeasibility escapes this method.
     * A leaf shortage is retained only as a diagnosis while the normal search still tries to solve. */
    private CraftPlan<K> tryIndependentRawStock(ByproductSchedule<K> schedule, K target, long amount,
            Map<CraftPattern<K>, Long> baseline, int coupledComponents) {
        // Partitioning is linear graph preparation, not integer search. Keep it under the
        // inherited deadline; cold preparation must not spend the component solver's slice.
        var relaxed = analyzeLowWidthComponents(schedule, target, amount, baseline, coupledComponents);
        if (relaxed == null || relaxed.components().size() <= coupledComponents
                || relaxed.components().stream().anyMatch(c -> !c.exactSolverEligible()
                        || !isPureByproductMaterialComponent(c))) return null;
        var witnesses = new IntegerWitnessCache();
        // A structurally bounded propagation proof is core certificate work, not optional search.
        // It retains the shared cell-work limit and caller deadline. In particular, a portfolio of
        // identical narrow kernels must not lose its complete proof to the local search timer.
        var propagated = new IdentityHashMap<CraftPattern<K>, Long>(baseline);
        boolean complete = true;
        for (var component : relaxed.components()) {
            PlanningCancellation.check();
            var result = solveLowWidthComponent(component, List.of(), witnesses, true);
            if (result.firings() == null) {
                complete = false;
                break;
            }
            diagnostics.recordLowWidthAttempt();
            diagnostics.recordLowWidthResult(result.status(), result.integerNodes());
            for (var pattern : component.patterns()) propagated.remove(pattern);
            propagated.putAll(result.firings());
        }
        if (complete) {
            var certified = MaterialDagReplay.tryLeafMissingPlan(graph, propagated, target, amount);
            if (certified != null) return certified;
        }
        long available = PlanningCancellation.remainingNanos(Long.MAX_VALUE);
        // Replenishment probes already run inside the shared 100 ms optional deadline. Dividing
        // that remaining slice again can reject the same cheap component proof during the recheck.
        boolean replenishmentProbe = planningSession != null && !planningSession.refineMissing;
        // Scale this linear portfolio with graph size on Java 17, still bounded by the
        // caller deadline and shared solver work budget. A fixed 250 ms slice drops
        // thousands of independently certified components on colder runtimes.
        long portfolioNanos = Math.min(2_000_000_000L,
                Math.max(250_000_000L, diagnostics.reachableWorkEstimate * 25_000L));
        long limit = Math.min(portfolioNanos, replenishmentProbe ? available : available / 4);
        if (limit <= 0) return null;
        Map<CraftPattern<K>, Long> counts;
        try (var ignored = PlanningCancellation.limitOptionalWork(limit)) {
            counts = new IdentityHashMap<CraftPattern<K>, Long>(baseline);
            for (var component : relaxed.components()) {
                diagnostics.recordLowWidthAttempt();
                var result = solveLowWidthComponent(component, List.of(), witnesses);
                diagnostics.recordLowWidthResult(result.status(), result.integerNodes());
                if (result.firings() == null) return null;
                List<CraftPattern<K>> compPatterns = component.patterns();
                for (int p = 0, pLen = compPatterns.size(); p < pLen; p++) counts.remove(compPatterns.get(p));
                counts.putAll(result.firings());
            }
        } catch (PlanningCancellation.OptionalWorkLimit exhausted) {
            independentRawStockCutoff = true;
            diagnostics.recordLowWidthResult(BoundedIntegerLinearSolver.Status.BUDGET_EXHAUSTED, 0);
            return null;
        }
        // Candidate search is complete. Perform its one linear whole-inventory certificate
        // under the caller's restored deadline, rather than discarding a completed vector when
        // the local search slice expires during verification. Parent optional/router deadlines
        // and cancellation remain active; no unverified vector can leave this method.
        return MaterialDagReplay.tryLeafMissingPlan(graph, counts, target, amount);
    }

    private void initializeRecursiveExecution() {
        reservedFeedbackSeedOutputs = new HashMap<>();
        reservedFeedbackSeedHostOutputs = new HashMap<>();
        provenDirectConsumableShortfalls = new HashMap<>();
        reusableBorrowedDemand = new HashMap<>();
        reusablePrivatePool = new HashMap<>();
        reusablePool = new HashMap<>();
        pinnedExactReusableStock = new HashMap<>();
        usedReusableStock = new HashMap<>();
        fixedFiringQuota = new IdentityHashMap<>();
        fixedFallbackItems = new HashSet<>();
        staticInputAcquisitionOrder = null;
        failedSpeculativeSearches = new HashSet<>();
        trail = new UndoTrail();

        if (preparedGraph != null) {
            indexedRecursive = true;
            List<K> baseOrder = activeReplayOrder.isEmpty() ? preparedGraph.order : activeReplayOrder;
            recIndex = preparedGraph.recursiveIndex(baseOrder);
            int itemPages = (recIndex.items.length + REC_ITEM_MASK) >>> REC_ITEM_SHIFT;
            int patPages = (recIndex.patterns.length + REC_PAT_MASK) >>> REC_PAT_SHIFT;
            bpPoolPages = new long[itemPages][];
            stockLeftPages = new long[itemPages][];
            usedStockPages = new long[itemPages][];
            missingPages = new long[itemPages][];
            grossDemandPages = new long[itemPages][];
            reservedSelfSeedsPages = hasSelfReturnedSeeds ? new long[itemPages][] : null;
            firingsPages = new long[patPages][];
            visitPages = new int[itemPages][];
            aggregablePages = new byte[itemPages][];
            hotCapMemoStampPages = null;
            hotCapMemoValuePages = null;
            hotCapEvalStampPages = null;
            hotCapMemoEpoch = 0;
            hotCapEvalEpoch = 0;
            hotCapOverflowMemo = null;
            hotCapOverflowEval = null;
            // Keep Map fields lazily null unless an unindexed key/pattern arrives.
            reservedSelfSeeds = null;
            aggregableMemo = null;
            bpPool = null;
            stockLeft = null;
            usedStock = null;
            missing = null;
            grossDemand = null;
            firings = null;
            visit = null;
        } else {
            indexedRecursive = false;
            recIndex = null;
            bpPoolPages = null;
            stockLeftPages = null;
            usedStockPages = null;
            missingPages = null;
            grossDemandPages = null;
            reservedSelfSeedsPages = null;
            firingsPages = null;
            visitPages = null;
            aggregablePages = null;
            hotCapMemoStampPages = null;
            hotCapMemoValuePages = null;
            hotCapEvalStampPages = null;
            hotCapMemoEpoch = 0;
            hotCapEvalEpoch = 0;
            hotCapOverflowMemo = null;
            hotCapOverflowEval = null;
            reservedSelfSeeds = new HashMap<>();
            aggregableMemo = new HashMap<>();
            bpPool = new HashMap<>();
            stockLeft = new HashMap<>();
            usedStock = new HashMap<>();
            missing = new HashMap<>();
            grossDemand = new HashMap<>();
            firings = new IdentityHashMap<>();
            visit = new HashMap<>();
        }
    }

    private void resetRecursiveExecution(int trailMark, int processedAtMark) {
        rollback(trailMark);
        processed = processedAtMark;
        depth = 0;
        fixedFiringQuota.clear();
        fixedFallbackItems.clear();
        failedSpeculativeSearches.clear();
    }

    @SuppressWarnings("unchecked")
    private CraftPlan<K> snapshotRecursivePlan() {
        if (!indexedRecursive) {
            boolean feasible = missing.isEmpty();
            boolean budgetTruncated =
                    (searchBudget.exhausted() || diagnostics.resolutionExhausted()) && !feasible;
            return new CraftPlan<>(true, feasible,
                    new IdentityHashMap<>(firings),
                    new HashMap<>(usedStock),
                    new HashMap<>(usedReusableStock),
                    new HashMap<>(missing),
                    new HashMap<>(grossDemand),
                    processed,
                    budgetTruncated);
        }
        boolean feasible = missingTotal == 0L;
        boolean budgetTruncated =
                (searchBudget.exhausted() || diagnostics.resolutionExhausted()) && !feasible;
        Map<CraftPattern<K>, Long> firedMap = firings == null
                ? new IdentityHashMap<>() : new IdentityHashMap<>(firings);
        CraftPattern<K>[] patterns = recIndex.patterns;
        for (int p = 0; p < firingsPages.length; p++) {
            long[] page = firingsPages[p];
            if (page == null) continue;
            int base = p << REC_PAT_SHIFT;
            int limit = Math.min(REC_PAT_SIZE, patterns.length - base);
            for (int o = 0; o < limit; o++) {
                long v = page[o];
                if (v != 0L) firedMap.put(patterns[base + o], v);
            }
        }
        Map<K, Long> usedMap = materializeItemPages(usedStockPages, usedStock);
        Map<K, Long> missingMap = materializeItemPages(missingPages, missing);
        Map<K, Long> grossMap = materializeItemPages(grossDemandPages, grossDemand);
        return new CraftPlan<>(true, feasible,
                firedMap,
                usedMap,
                new HashMap<>(usedReusableStock),
                missingMap,
                grossMap,
                processed,
                budgetTruncated);
    }

    @SuppressWarnings("unchecked")
    private Map<K, Long> materializeItemPages(long[][] pages, Map<K, Long> overflow) {
        Map<K, Long> result = overflow == null ? new HashMap<>() : new HashMap<>(overflow);
        Object[] items = recIndex.items;
        for (int p = 0; p < pages.length; p++) {
            long[] page = pages[p];
            if (page == null) continue;
            int base = p << REC_ITEM_SHIFT;
            int limit = Math.min(REC_ITEM_SIZE, items.length - base);
            for (int o = 0; o < limit; o++) {
                long v = page[o];
                if (v != 0L) result.put((K) items[base + o], v);
            }
        }
        return result;
    }

    /** True when a missing entry still has a producing pattern, i.e. the diagnosis was cut short. */
    private boolean hasCraftableMissing(CraftPlan<K> plan) {
        for (K key : plan.missing().keySet()) {
            if (!patternsByOutput.getOrDefault(key, List.of()).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static <K> int lookupId(Map<K, Integer> map, boolean primitive, Object key) {
        if (primitive) return PrimitiveMapOps.getKeyId(map, key);
        Integer id = map.get(key);
        return id == null ? -1 : id.intValue();
    }

    @SuppressWarnings("unchecked")
    private void buildOrderIndex(List<K> order) {
        int n = order.size();
        Object[] itemsArr = new Object[n];
        boolean primitive = n > PrimitiveMapOps.LARGE_THRESHOLD;
        Map<K, Integer> idMap = primitive ? PrimitiveMapOps.newKeyIdMap(n) : Maps.newHashMapWithExpectedSize(n);
        List<CraftPattern<K>>[] byId = (List<CraftPattern<K>>[]) new List<?>[n];
        for (int i = 0; i < n; i++) {
            K key = order.get(i);
            itemsArr[i] = key;
            if (primitive) PrimitiveMapOps.putKeyId(idMap, key, i);
            else idMap.put(key, i);
            List<CraftPattern<K>> ps = patternsByOutput.get(key);
            if (ps == null) {
                byId[i] = List.of();
            } else if (ps.isEmpty()) {
                List<CraftPattern<K>> empty = List.of();
                if (ps != empty) patternsByOutput.put(key, empty);
                byId[i] = empty;
            } else {
                List<CraftPattern<K>> frozen = List.copyOf(ps);
                if (frozen != ps) patternsByOutput.put(key, frozen);
                byId[i] = frozen;
            }
        }
        this.orderItems = itemsArr;
        this.orderItemToId = idMap;
        this.orderItemToIdPrimitive = primitive;
        this.orderPatternsById = byId;
    }

    @SuppressWarnings("unchecked")
    private PreparedGraph<K> snapshotPreparedGraph(
            List<K> order,
            Set<K> items,
            ByproductSchedule<K> byproductSchedule) {
        // Discovery is finished. Freeze its privately owned table in place instead of rebuilding
        // every hash bucket. Uncut recipe lists already belong to the immutable CraftGraph.
        if (orderPatternsById == null || patternsByOutput.size() > order.size()) {
            patternsByOutput.replaceAll((key, value) -> List.copyOf(value));
        }
        patternsByOutput = java.util.Collections.unmodifiableMap(patternsByOutput);
        if (!(capacity instanceof IndexedLongMap<?>)) {
            capacity = java.util.Collections.unmodifiableMap(capacity);
        }

        var frozenSuppressed = snapshotPatternValues(suppressedPositiveFeedbackOutputs, Set::copyOf);
        var frozenContainerReserves = snapshotPatternValues(linearContainerBootstrapReserves, Map::copyOf);
        var frozenBootstraps = snapshotPatternValues(feedbackSeedBootstraps, List::copyOf);
        var frozenConverters = snapshotPatternValues(feedbackSeedConverters, List::copyOf);

        // These structural tables are published read-only when compilation finishes. Capacity
        // scores may gain a memo entry later, but depend only on this fixed graph/capacity snapshot;
        // the session is thread-confined and loadPreparedGraph copies that memo for each replay.

        int patternCount = 0;
        int inputCount = 0;
        int contended = 0;
        boolean denseOrderPatterns = orderPatternsById != null
                && orderItemToId != null
                && orderItems != null
                && capacityById != null
                && patternsByOutput.size() <= orderPatternsById.length;
        if (denseOrderPatterns && patternsByOutput.size() == orderPatternsById.length) {
            for (int i = 0, len = orderPatternsById.length; i < len; i++) {
                List<CraftPattern<K>> patterns = orderPatternsById[i];
                int pLen = patterns.size();
                patternCount += pLen;
                if (pLen > 1) contended++;
                for (int p = 0; p < pLen; p++) inputCount += patterns.get(p).inputs().size();
            }
        } else {
            for (List<CraftPattern<K>> patterns : patternsByOutput.values()) {
                patternCount += patterns.size();
                if (patterns.size() > 1) contended++;
                for (int p = 0; p < patterns.size(); p++) inputCount += patterns.get(p).inputs().size();
            }
        }
        capacityScoreByPattern.clear();
        if (denseOrderPatterns) {
            List<CraftPattern<K>>[] capOrderByIdArr = (List<CraftPattern<K>>[]) new List<?>[orderPatternsById.length];
            LazyCapacityOrderMap<K> lazyMap = new LazyCapacityOrderMap<>(
                    graph, orderItems, orderItemToId, orderItemToIdPrimitive, orderPatternsById,
                    capacityById, capacity, frozenBootstraps, capOrderByIdArr, contended);
            this.capacityOrderById = capOrderByIdArr;
            this.capacityOrderByOutput = lazyMap;
        } else {
            indexCapacityOrder();
        }

        return new PreparedGraph<>(
                graph,
                List.copyOf(order),
                Set.copyOf(items),
                Set.copyOf(cutOutputs),
                patternsByOutput,
                orderItems,
                orderItemToId,
                orderItemToIdPrimitive,
                orderPatternsById,
                capacityById,
                capacityOrderById,
                uncutPositiveFeedbackOutputs,
                frozenSuppressed,
                frozenContainerReserves,
                frozenBootstraps,
                frozenConverters,
                conservativeFeedbackComponents,
                canonicalFeedbackFallbackComponents,
                requiresSeedOrderedPlanning,
                hasSelfReturnedSeeds,
                Set.copyOf(seedOrderedDependencyCone),
                capacity,
                capacityScoreByPattern,
                capacityOrderByOutput,
                byproductSchedule,
                patternCount,
                inputCount,
                contended);
    }

    /** Empty feedback metadata needs no identity table; nonempty snapshots retain original keys. */
    private static <K, V> Map<CraftPattern<K>, V> snapshotPatternValues(
            Map<CraftPattern<K>, V> source, UnaryOperator<V> freeze) {
        if (source.isEmpty()) return Map.of();
        var snapshot = new IdentityHashMap<CraftPattern<K>, V>(source.size());
        source.forEach((pattern, value) -> snapshot.put(pattern, freeze.apply(value)));
        return snapshot;
    }

    @SuppressWarnings("unchecked")
    private void loadPreparedGraph(PreparedGraph<K> prepared) {
        cutOutputs.addAll(prepared.cutOutputs);
        patternsByOutput = prepared.patternsByOutput;
        orderItems = prepared.orderItems;
        orderItemToId = prepared.itemToId;
        orderItemToIdPrimitive = prepared.itemToIdPrimitive;
        orderPatternsById = prepared.patternsById;
        capacityById = prepared.capacityById;
        capacityOrderById = prepared.capacityOrderById;
        uncutPositiveFeedbackOutputs = prepared.uncutPositiveFeedbackOutputs;
        suppressedPositiveFeedbackOutputs.putAll(prepared.suppressedPositiveFeedbackOutputs);
        linearContainerBootstrapReserves.putAll(prepared.linearContainerBootstrapReserves);
        feedbackSeedBootstraps.putAll(prepared.feedbackSeedBootstraps);
        feedbackSeedConverters.putAll(prepared.feedbackSeedConverters);
        conservativeFeedbackComponents = prepared.conservativeFeedbackComponents;
        canonicalFeedbackFallbackComponents = prepared.canonicalFeedbackFallbackComponents;
        for (ConservativeFeedbackAnalysis.Component<K> component
                : conservativeFeedbackComponents) {
            if (component.hasExternalProducer()) {
                craftableConservativeFeedbackPatterns.addAll(component.patterns());
            }
        }
        requiresSeedOrderedPlanning = prepared.seedOrdered;
        hasSelfReturnedSeeds = prepared.hasSelfReturnedSeeds;
        seedOrderedDependencyCone.addAll(prepared.seedOrderedDependencyCone);
        capacity = prepared.capacity;
        // IdentityHashMap.clone copies its backing table without allocating an entry per score.
        // Each replay still owns a mutable memo; only immutable keys and Long values are shared.
        capacityScoreByPattern = (IdentityHashMap<CraftPattern<K>, Long>) prepared.capacityScoreByPattern.clone();
        capacityOrderByOutput = prepared.capacityOrderByOutput;
    }

    /**
     * A balanced container cycle still needs one physical state token to start. A purely algebraic
     * flow can otherwise schedule {@code full -> empty -> full} with zero initial containers. When a
     * fired consumed-returning input is refilled by another fired pattern, require one batch from
     * inventory unless some fired acyclic producer supplies either state from outside the pair.
     */
    private CraftPlan<K> enforceCycleBootstrap(CraftPlan<K> plan, K target, long amount) {
        // Container remainders are normalized as byproducts. Without either side outputs or
        // compiled feedback components, none of the bootstrap checks below can change the plan.
        if (!graph.hasByproducts() && conservativeFeedbackComponents.isEmpty()
                && canonicalFeedbackFallbackComponents.isEmpty()) return plan;
        Map<K, List<CraftPattern<K>>> firedByOutput = new HashMap<>();
        for (Map.Entry<CraftPattern<K>, Long> entry : plan.firings().entrySet()) {
            if (entry.getValue() > 0) {
                firedByOutput.computeIfAbsent(entry.getKey().output(), ignored -> new ArrayList<>())
                        .add(entry.getKey());
            }
        }

        Map<K, Long> used = new HashMap<>(plan.usedStock());
        Map<K, Long> missing = new HashMap<>(plan.missing());
        Set<Set<K>> handled = new java.util.HashSet<>();

        for (CraftPattern<K> consumer : plan.firings().keySet()) {
            if (plan.firings().getOrDefault(consumer, 0L) <= 0) continue;
            for (CraftInput<K> transition : consumer.inputs()) {
                K remainder = transition.remainder();
                if (remainder == null) continue;
                if (transition.key().equals(remainder)) continue;

                long refillRequirement = Long.MAX_VALUE;
                for (CraftPattern<K> refill : firedByOutput.getOrDefault(transition.key(), List.of())) {
                    for (CraftInput<K> refillInput : refill.inputs()) {
                        if (remainder.equals(refillInput.key())) {
                            refillRequirement = Math.min(refillRequirement, refillInput.amount());
                        }
                    }
                }
                if (refillRequirement == Long.MAX_VALUE) continue;

                Set<K> states = Set.of(transition.key(), remainder);
                if (!handled.add(states)) continue;
                if (used.getOrDefault(transition.key(), 0L) > 0
                        || used.getOrDefault(remainder, 0L) > 0
                        || hasExternalBootstrapProducer(states, firedByOutput)) {
                    continue;
                }

                long required = Math.max(1L, Math.min(transition.amount(), refillRequirement));
                K chosen = graph.stock(transition.key()) >= graph.stock(remainder)
                        ? transition.key() : remainder;
                long extracted = Math.min(required, graph.stock(chosen));
                if (extracted > 0) {
                    used.merge(chosen, extracted, Sat::add);
                }
                if (extracted < required) {
                    missing.merge(chosen, required - extracted, Sat::add);
                }
            }
        }

        Set<K> preciselyScheduledStates = enforceConservativeFeedbackBootstrap(
                plan, target, amount, used, missing);
        enforceCanonicalFeedbackFallback(
                plan, target, amount, used, missing, preciselyScheduledStates);
        Set<K> seedShortfalls = enforceSelectedFeedbackPrefixes(
                plan, target, amount, used, missing, preciselyScheduledStates);

        CraftPlan<K> checked = new CraftPlan<>(plan.supported(), missing.isEmpty(), plan.firings(), used,
                plan.usedReusableStock(), missing, plan.grossDemand(), plan.itemsProcessed(),
                plan.budgetExhausted());
        return repairFeedbackSeeds && !seedShortfalls.isEmpty()
                ? supplySelectedFeedbackSeeds(checked, seedShortfalls) : checked;
    }

    /** Manufacture a missing startup seed before the chosen plan, using only uncommitted stock. */
    private CraftPlan<K> supplySelectedFeedbackSeeds(CraftPlan<K> plan, Set<K> seeds) {
        var used = new HashMap<>(plan.usedStock());
        var missing = new HashMap<>(plan.missing());
        var fired = new IdentityHashMap<>(plan.firings());
        var gross = new HashMap<>(plan.grossDemand());
        int processed = plan.itemsProcessed();
        for (K seed : seeds) {
            long need = missing.getOrDefault(seed, 0L);
            if (need <= 0 || graph.patternsFor(seed).isEmpty()) continue;
            if (!searchBudget.tryConsume(diagnostics.reachableWorkEstimate)) break;
            var prefix = new CraftPlannerV2<>(graph.withoutStock(used), visitCap,
                    searchBudget, lowWidthWorkBudget, diagnostics);
            // Prefixes cannot recursively open another seed-repair search. They must stand on
            // their own executed inputs, under the same calculation's remaining work budgets.
            prefix.repairFeedbackSeeds = false;
            CraftPlan<K> supplied = prefix.run(seed, need, List.of());
            if (!supplied.feasible() || !supplied.usedReusableStock().isEmpty()
                    || supplied.firings().keySet().stream().flatMap(p -> p.inputs().stream())
                    .anyMatch(input -> input.returned() || input.reusableStockSource() != null)) continue;
            // The prefix executes first. Its target replaces exactly this external seed supply;
            // every other extracted item is disjoint from the original plan's draws.
            missing.remove(seed);
            supplied.usedStock().forEach((key, n) -> used.merge(key, n, Sat::add));
            supplied.firings().forEach((pattern, n) -> fired.merge(pattern, n, Sat::add));
            supplied.grossDemand().forEach((key, n) -> gross.merge(key, n, Sat::add));
            processed += supplied.itemsProcessed();
        }
        return new CraftPlan<>(plan.supported(), missing.isEmpty(), fired, used,
                plan.usedReusableStock(), missing, gross, processed, plan.budgetExhausted());
    }

    /**
     * An unused alternative can merge a harmless partial return into a larger, unclassified SCC.
     * The compiled SCC checks must not then let its return finance its own first input. Rebuild
     * only the selected material support, and require a concrete prefix for its ordinary cycles.
     * This guard adds supply only; it neither selects growing routes nor credits suppressed returns.
     */
    private Set<K> enforceSelectedFeedbackPrefixes(CraftPlan<K> plan, K target, long amount,
                                                 Map<K, Long> used, Map<K, Long> missing,
                                                 Set<K> alreadyScheduled) {
        if (plan.firings().keySet().stream().noneMatch(p -> !p.byproducts().isEmpty())) return Set.of();
        Set<K> seedShortfalls = new LinkedHashSet<>();
        var active = new ArrayList<CraftPattern<K>>();
        for (K item : preparedGraph.order) {
            for (CraftPattern<K> pattern : graph.patternsFor(item))
                if (plan.firings().getOrDefault(pattern, 0L) > 0) active.add(pattern);
        }
        for (Set<K> states : ConservativeFeedbackAnalysis.cyclicComponents(active)) {
            if (alreadyScheduled.containsAll(states)) {
                // Keep the previously certified marking, but still allow its missing seed to be
                // manufactured from stock not committed to the main plan.
                for (K state : states) {
                    if (missing.getOrDefault(state, 0L) > 0) seedShortfalls.add(state);
                }
                continue;
            }
            var internal = new ArrayList<CraftPattern<K>>();
            boolean ordinary = true;
            for (CraftPattern<K> pattern : active) {
                boolean consumes = pattern.inputs().stream().anyMatch(input -> states.contains(input.key()));
                boolean produces = states.contains(pattern.output()) || pattern.byproducts().stream()
                        .anyMatch(output -> states.contains(output.key()));
                if (!consumes || !produces) continue;
                ordinary &= pattern.inputs().stream().noneMatch(input -> input.returned()
                        || input.reusableStockSource() != null);
                internal.add(pattern);
            }
            if (!ordinary || internal.isEmpty()) continue; // Dedicated tool/private-host semantics.
            var order = new ArrayList<K>();
            for (K key : preparedGraph.order) if (states.contains(key)) order.add(key);
            for (K key : states) if (!order.contains(key)) order.add(key);
            var options = ConservativeFeedbackAnalysis.fixedCountSchedules(states, internal, plan.firings());
            var required = chooseFeedbackRequirement(states, order, internal, options,
                    plan.firings(), target, amount);
            if (required == null) throw new IllegalStateException("selected feedback has no prefix");
            for (K key : order) {
                long current = Sat.add(used.getOrDefault(key, 0L), missing.getOrDefault(key, 0L));
                long need = Math.max(current, required.getOrDefault(key, 0L));
                long drawn = Math.min(need, graph.stock(key));
                if (drawn > 0) used.put(key, drawn);
                if (need > drawn) {
                    missing.put(key, need - drawn);
                    seedShortfalls.add(key);
                }
                else missing.remove(key);
            }
        }
        return seedShortfalls;
    }

    /**
     * Reserves one executable initial marking for every proven non-growing ordinary feedback SCC
     * used by this plan. The aggregate solver may erase the state retained after a balanced or lossy
     * round; this postcondition restores the physical token before the first transition.
     *
     * <p>Seed alternatives are the bounded cyclic rotations computed during graph compilation. A
     * state already drawn (or already reported missing) for net demand can serve as that same token,
     * as can a fired acyclic producer entering the SCC from outside. Components not fully used by the
     * chosen firing vector are left to ordinary accounting and the legacy partial-return check.
     */
    private Set<K> enforceConservativeFeedbackBootstrap(
            CraftPlan<K> plan,
            K target,
            long targetAmount,
            Map<K, Long> used,
            Map<K, Long> missing) {
        Set<K> handledStates = new HashSet<>();
        for (ConservativeFeedbackAnalysis.Component<K> component
                : conservativeFeedbackComponents) {
            boolean active = true;
            for (CraftPattern<K> pattern : component.patterns()) {
                if (plan.firings().getOrDefault(pattern, 0L) <= 0) {
                    active = false;
                    break;
                }
            }
            if (!active) continue;

            List<ConservativeFeedbackAnalysis.ScheduleOption<K>> options =
                    ConservativeFeedbackAnalysis.scheduleOptions(component, plan.firings());
            if (options.isEmpty()) continue;
            Map<K, Long> chosen = chooseFeedbackRequirement(
                    component.states(), component.stateOrder(), component.patterns(), options,
                    plan.firings(), target, targetAmount);
            if (chosen == null) continue;
            handledStates.addAll(component.states());

            // Replace the aggregate net-flow accounting for SCC states with the initial marking of
            // the chosen concrete schedule. This removes intermediary shortages created solely by a
            // cycle cut while retaining every real external sink demand in the formula above.
            replaceFeedbackAccounting(component.stateOrder(), chosen, used, missing);
        }
        return handledStates;
    }

    /**
     * Bounded canonical-prefix fallback for proven non-growing ordinary Petri SCCs. The schedule is
     * reconstructed solely from the graph and actual firing multiset; no search witness or context
     * is carried into a later refill calculation. Complicated nets may receive a non-minimal initial
     * marking, but a missing-free result always has a concrete executable order.
     */
    private void enforceCanonicalFeedbackFallback(
            CraftPlan<K> plan,
            K target,
            long targetAmount,
            Map<K, Long> used,
            Map<K, Long> missing,
            Set<K> preciselyScheduledStates) {
        for (ConservativeFeedbackAnalysis.FallbackComponent<K> component
                : canonicalFeedbackFallbackComponents) {
            if (!java.util.Collections.disjoint(component.states(), preciselyScheduledStates)) {
                continue;
            }
            if (!hasActiveFeedbackCycle(component, plan.firings())) continue;
            List<ConservativeFeedbackAnalysis.ScheduleOption<K>> options =
                    ConservativeFeedbackAnalysis.scheduleOptions(component, plan.firings());
            if (options.isEmpty()) continue;
            Map<K, Long> chosen = chooseFeedbackRequirement(
                    component.states(), component.stateOrder(), component.patterns(), options,
                    plan.firings(), target, targetAmount);
            if (chosen == null) continue;
            replaceFeedbackAccounting(component.stateOrder(), chosen, used, missing);
            preciselyScheduledStates.addAll(component.states());
        }
    }

    private Map<K, Long> chooseFeedbackRequirement(
            Set<K> states,
            List<K> stateOrder,
            List<CraftPattern<K>> componentPatterns,
            List<ConservativeFeedbackAnalysis.ScheduleOption<K>> options,
            Map<CraftPattern<K>, Long> fired,
            K target,
            long targetAmount) {
        Map<K, BigInteger> externalSupply = externalFeedbackSupply(
                states, componentPatterns, fired);
        Map<K, BigInteger> externalDemand = externalFeedbackDemand(
                states, componentPatterns, fired, target, targetAmount);
        Map<K, Integer> distances = shortestInputDistances(graph, target);
        FeedbackRequirement<K> best = null;
        for (ConservativeFeedbackAnalysis.ScheduleOption<K> option : options) {
            Map<K, Long> amounts = new LinkedHashMap<>();
            int firstRank = Integer.MAX_VALUE;
            java.util.NavigableMap<Integer, Long> missingByDistance = new java.util.TreeMap<>();
            java.util.NavigableMap<Integer, Long> usedByDistance = new java.util.TreeMap<>();
            for (int rank = 0; rank < stateOrder.size(); rank++) {
                K key = stateOrder.get(rank);
                BigInteger supply = externalSupply.getOrDefault(key, BigInteger.ZERO);
                BigInteger scheduleNeed = option.required()
                        .getOrDefault(key, BigInteger.ZERO).subtract(supply);
                BigInteger finalNeed = externalDemand.getOrDefault(key, BigInteger.ZERO)
                        .subtract(supply)
                        .subtract(option.delta().getOrDefault(key, BigInteger.ZERO));
                long required = plannerAmount(scheduleNeed.max(finalNeed).max(BigInteger.ZERO));
                if (required > 0L) {
                    amounts.put(key, required);
                    firstRank = Math.min(firstRank, rank);
                }
                long stock = graph.stock(key);
                long shortage = Math.max(0L, required - stock);
                int distance = distances.getOrDefault(key, Integer.MAX_VALUE);
                if (shortage > 0L) {
                    missingByDistance.merge(distance, shortage, Sat::add);
                }
                long stockUsed = Math.min(required, stock);
                if (stockUsed > 0L) {
                    usedByDistance.merge(distance, stockUsed, Sat::add);
                }
            }
            FeedbackRequirement<K> candidate = new FeedbackRequirement<>(
                    amounts,
                    java.util.Collections.unmodifiableNavigableMap(missingByDistance),
                    java.util.Collections.unmodifiableNavigableMap(usedByDistance),
                    firstRank);
            if (candidate.betterThan(best)) best = candidate;
        }
        return best == null ? null : best.amounts();
    }

    private static int compareFeedbackRequirement(
            FeedbackRequirement<?> left, FeedbackRequirement<?> right) {
        int comparison = compareGraded(
                left.missingByDistance(), right.missingByDistance(), false);
        if (comparison != 0) return comparison;
        comparison = compareGraded(left.usedByDistance(), right.usedByDistance(), true);
        if (comparison != 0) return comparison;
        // Rotations of one fixed feedback firing vector have identical execution counts. Prefer
        // the smaller concrete startup marking only after every declared objective tier ties; this
        // also avoids choosing an unnecessarily stateful read-arc rotation.
        comparison = Integer.compare(left.amounts().size(), right.amounts().size());
        if (comparison != 0) return comparison;
        return Integer.compare(left.firstRank(), right.firstRank());
    }

    private void replaceFeedbackAccounting(
            List<K> stateOrder,
            Map<K, Long> requirement,
            Map<K, Long> used,
            Map<K, Long> missing) {
        for (K key : stateOrder) {
            used.remove(key);
            missing.remove(key);
            long required = requirement.getOrDefault(key, 0L);
            long extracted = Math.min(required, graph.stock(key));
            if (extracted > 0L) used.put(key, extracted);
            if (extracted < required) missing.put(key, required - extracted);
        }
    }

    private record FeedbackRequirement<K>(
            Map<K, Long> amounts,
            java.util.NavigableMap<Integer, Long> missingByDistance,
            java.util.NavigableMap<Integer, Long> usedByDistance,
            int firstRank) {
        boolean betterThan(FeedbackRequirement<K> other) {
            if (other == null) return true;
            return compareFeedbackRequirement(this, other) < 0;
        }
    }

    private boolean hasActiveFeedbackCycle(
            ConservativeFeedbackAnalysis.FallbackComponent<K> component,
            Map<CraftPattern<K>, Long> fired) {
        Map<K, LinkedHashSet<K>> edges = new LinkedHashMap<>();
        Map<K, Integer> indegree = new LinkedHashMap<>();
        for (K state : component.stateOrder()) {
            edges.put(state, new LinkedHashSet<>());
            indegree.put(state, 0);
        }
        for (CraftPattern<K> pattern : component.patterns()) {
            if (fired.getOrDefault(pattern, 0L) <= 0L) continue;
            List<K> outputs = new ArrayList<>();
            if (component.states().contains(pattern.output())) outputs.add(pattern.output());
            for (CraftOutput<K> output : pattern.byproducts()) {
                if (component.states().contains(output.key())) outputs.add(output.key());
            }
            for (CraftInput<K> input : pattern.inputs()) {
                if (!component.states().contains(input.key())) continue;
                for (K output : outputs) {
                    if (edges.get(input.key()).add(output)) {
                        indegree.merge(output, 1, Integer::sum);
                    }
                }
            }
        }
        Deque<K> ready = new ArrayDeque<>();
        for (K state : component.stateOrder()) {
            if (indegree.getOrDefault(state, 0) == 0) ready.addLast(state);
        }
        int removed = 0;
        while (!ready.isEmpty()) {
            K state = ready.removeFirst();
            removed++;
            for (K output : edges.getOrDefault(state, new LinkedHashSet<>())) {
                int remaining = indegree.merge(output, -1, Integer::sum);
                if (remaining == 0) ready.addLast(output);
            }
        }
        return removed < component.states().size();
    }

    /** Supply that can be scheduled before the feedback component without consuming its state. */
    private Map<K, BigInteger> externalFeedbackSupply(
            Set<K> states,
            List<CraftPattern<K>> componentPatterns,
            Map<CraftPattern<K>, Long> fired) {
        Map<K, BigInteger> result = new HashMap<>();
        Set<CraftPattern<K>> internal = new HashSet<>(componentPatterns);
        for (Map.Entry<CraftPattern<K>, Long> entry : fired.entrySet()) {
            CraftPattern<K> pattern = entry.getKey();
            long times = entry.getValue();
            if (times <= 0 || internal.contains(pattern)) continue;
            boolean consumesState = pattern.inputs().stream()
                    .anyMatch(input -> states.contains(input.key()));
            if (consumesState) continue;

            if (states.contains(pattern.output())) {
                mergeProduct(result, pattern.output(), pattern.outputAmount(), times);
            }
            for (CraftOutput<K> output : pattern.byproducts()) {
                if (states.contains(output.key())) {
                    mergeProduct(result, output.key(), output.amount(), times);
                }
            }
        }
        return result;
    }

    /** Demand scheduled after the feedback component, including the top-level requested state. */
    private Map<K, BigInteger> externalFeedbackDemand(
            Set<K> states,
            List<CraftPattern<K>> componentPatterns,
            Map<CraftPattern<K>, Long> fired,
            K target,
            long targetAmount) {
        Map<K, BigInteger> result = new HashMap<>();
        Set<CraftPattern<K>> internal = new HashSet<>(componentPatterns);
        if (states.contains(target) && targetAmount > 0L) {
            result.put(target, BigInteger.valueOf(targetAmount));
        }
        for (Map.Entry<CraftPattern<K>, Long> entry : fired.entrySet()) {
            CraftPattern<K> pattern = entry.getKey();
            long times = entry.getValue();
            if (times <= 0L || internal.contains(pattern)) continue;
            for (CraftInput<K> input : pattern.inputs()) {
                if (!states.contains(input.key())) continue;
                result.merge(input.key(), BigInteger.valueOf(input.unitsFor(times)), BigInteger::add);
            }
        }
        return result;
    }

    private static <K> void mergeProduct(
            Map<K, BigInteger> values, K key, long amount, long times) {
        values.merge(key,
                BigInteger.valueOf(amount).multiply(BigInteger.valueOf(times)),
                BigInteger::add);
    }

    private static long plannerAmount(BigInteger amount) {
        return amount.compareTo(BigInteger.valueOf(Sat.SAT)) >= 0
                ? Sat.SAT
                : amount.longValueExact();
    }

    private static long gcd(long a, long b) {
        a = Math.max(1L, a);
        b = Math.max(1L, b);
        while (b != 0) {
            long next = a % b;
            a = b;
            b = next;
        }
        return a;
    }

    /**
     * Finds direct byproduct feedback whose material state grows after one balanced round, for example
     * {@code A -> B + C; C -> 2 A}. Such a loop is intentionally not a capability of the ordinary
     * planner: it must first be compiled into one closed-loop macro pattern. We therefore keep the raw
     * member recipes visible, but do not let the growing feedback byproduct enter the shared pool.
     * Existing stock of the returned state remains usable, so finite non-feedback crafts still work.
     *
     * <p>This deliberately local guard indexes actual feedback edges; arbitrary SCC coefficient
     * solving remains exclusively in the closed-loop analyzer.
     */
    private static final class PositiveFeedbackScratch {
        Object[] inKeys;
        long[] inAmts;
        Object[] retKeys;
        long[] retAmts;

        void ensureInputs() {
            if (inKeys == null) {
                inKeys = new Object[8];
                inAmts = new long[8];
            }
        }

        void ensureByproducts() {
            if (retKeys == null) {
                retKeys = new Object[4];
                retAmts = new long[4];
            }
        }
    }

    private void identifyPositiveFeedbackByproducts(K target, boolean compiled) {
        if (!graph.hasByproducts()) return;
        // Each output's refill inputs are indexed once for this exact uncut/cut projection.
        // Unrelated alternatives must not be rescanned for every consumer/byproduct pair.
        Map<K, RefillIndex<K>> refillsByInput = new HashMap<>();
        PositiveFeedbackScratch scratch = new PositiveFeedbackScratch();
        if (compiled && uncutPositiveFeedbackOutputs != null) {
            // A cut only removes refill alternatives. A consumer without a growing return in
            // the original graph cannot acquire one here; recheck only the original witnesses.
            for (CraftPattern<K> consumer : uncutPositiveFeedbackOutputs.keySet()) {
                PlanningCancellation.check();
                identifyPositiveFeedbackReturns(consumer, true, refillsByInput, scratch);
            }
            return;
        }
        Set<K> seen = new LinkedHashSet<>();
        Deque<K> queue = new ArrayDeque<>();
        seen.add(target);
        queue.add(target);

        while (!queue.isEmpty()) {
            PlanningCancellation.check();
            K output = queue.remove();
            var routes = graph.patternsFor(output);
            for (int r = 0, rSize = routes.size(); r < rSize; r++) {
                CraftPattern<K> consumer = routes.get(r);
                PlanningCancellation.check();
                var inputs = consumer.inputs();
                for (int s = 0, sSize = inputs.size(); s < sSize; s++) {
                    PlanningCancellation.check();
                    if (seen.add(inputs.get(s).key())) queue.add(inputs.get(s).key());
                }
                var byproducts = consumer.byproducts();
                for (int s = 0, sSize = byproducts.size(); s < sSize; s++) {
                    PlanningCancellation.check();
                    if (seen.add(byproducts.get(s).key())) queue.add(byproducts.get(s).key());
                }

                identifyPositiveFeedbackReturns(consumer, compiled, refillsByInput, scratch);
            }
        }
    }

    private void identifyPositiveFeedbackReturns(CraftPattern<K> consumer, boolean compiled,
            Map<K, RefillIndex<K>> refillsByInput, PositiveFeedbackScratch scratch) {
        var byproducts = consumer.byproducts();
        int bpCount = byproducts.size();
        if (bpCount == 0) return;
        var inputs = consumer.inputs();
        int inputCount = inputs.size();
        // Zero-allocation fast path: single ordinary input + single byproduct.
        if (inputCount == 1 && bpCount == 1) {
            PlanningCancellation.check();
            CraftInput<K> input = inputs.get(0);
            if (input.returned() || input.remainder() != null) return;
            long consumedAmount = input.amount();
            if (consumedAmount <= 0) return;
            RefillIndex<K> refills = refillsByInput.computeIfAbsent(
                    input.key(), key -> feedbackRefills(key, compiled));
            if (refills.isEmpty()) return;
            CraftOutput<K> outputEntry = byproducts.get(0);
            long returnedAmount = outputEntry.amount();
            if (returnedAmount <= 0) return;
            K byproduct = outputEntry.key();
            int slot = refills.findSlot(byproduct);
            if (slot >= 0) {
                checkPositiveFeedbackGain(consumer, byproduct, consumedAmount, returnedAmount, refills, slot);
            }
            return;
        }
        // Fast path for small recipes: reuse analysis-scoped scratch arrays instead of per-recipe allocation.
        if (inputCount <= 8) {
            identifyPositiveFeedbackReturnsSmall(consumer, compiled, refillsByInput, scratch, inputs, inputCount,
                    byproducts, bpCount);
            return;
        }
        identifyPositiveFeedbackReturnsWide(consumer, compiled, refillsByInput, inputs, inputCount, byproducts, bpCount);
    }

    private void identifyPositiveFeedbackReturnsSmall(CraftPattern<K> consumer, boolean compiled,
            Map<K, RefillIndex<K>> refillsByInput, PositiveFeedbackScratch scratch,
            List<CraftInput<K>> inputs, int inputCount, List<CraftOutput<K>> byproducts, int bpCount) {
        scratch.ensureInputs();
        Object[] inKeys = scratch.inKeys;
        long[] inAmts = scratch.inAmts;
        int inSize = 0;
        for (int s = 0; s < inputCount; s++) {
            PlanningCancellation.check();
            CraftInput<K> input = inputs.get(s);
            if (!input.returned() && input.remainder() == null) {
                K k = input.key();
                int at = -1;
                for (int i = 0; i < inSize; i++) {
                    if (inKeys[i].equals(k)) { at = i; break; }
                }
                if (at >= 0) inAmts[at] = Sat.add(inAmts[at], input.amount());
                else { inKeys[inSize] = k; inAmts[inSize] = input.amount(); inSize++; }
            }
        }
        if (inSize == 0) return;
        if (bpCount == 1) {
            checkSingleByproductSmall(consumer, compiled, refillsByInput, inKeys, inAmts, inSize, byproducts.get(0));
            return;
        }
        checkMultiByproductSmall(consumer, compiled, refillsByInput, scratch, inKeys, inAmts, inSize,
                byproducts, bpCount);
    }

    @SuppressWarnings("unchecked")
    private void checkSingleByproductSmall(CraftPattern<K> consumer, boolean compiled,
            Map<K, RefillIndex<K>> refillsByInput, Object[] inKeys, long[] inAmts, int inSize,
            CraftOutput<K> outputEntry) {
        K byproduct = outputEntry.key();
        long returnedAmount = outputEntry.amount();
        for (int idx = 0; idx < inSize; idx++) {
            PlanningCancellation.check();
            K consumedKey = (K) inKeys[idx];
            long consumedAmount = inAmts[idx];
            if (consumedAmount <= 0) continue;
            RefillIndex<K> refills = refillsByInput.computeIfAbsent(
                    consumedKey, key -> feedbackRefills(key, compiled));
            if (refills.isEmpty() || returnedAmount <= 0) continue;
            int slot = refills.findSlot(byproduct);
            if (slot >= 0) {
                checkPositiveFeedbackGain(consumer, byproduct, consumedAmount, returnedAmount, refills, slot);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void checkMultiByproductSmall(CraftPattern<K> consumer, boolean compiled,
            Map<K, RefillIndex<K>> refillsByInput, PositiveFeedbackScratch scratch,
            Object[] inKeys, long[] inAmts, int inSize, List<CraftOutput<K>> byproducts, int bpCount) {
        Object[] retKeys = null;
        long[] retAmts = null;
        int retSize = 0;
        Map<K, Long> returnedMap = null;
        for (int idx = 0; idx < inSize; idx++) {
            PlanningCancellation.check();
            K consumedKey = (K) inKeys[idx];
            long consumedAmount = inAmts[idx];
            if (consumedAmount <= 0) continue;
            RefillIndex<K> refills = refillsByInput.computeIfAbsent(
                    consumedKey, key -> feedbackRefills(key, compiled));
            if (refills.isEmpty()) continue;
            if (retKeys == null && returnedMap == null) {
                if (bpCount <= 4) {
                    scratch.ensureByproducts();
                    retKeys = scratch.retKeys;
                    retAmts = scratch.retAmts;
                    retSize = aggregateSmallByproducts(byproducts, bpCount, retKeys, retAmts);
                } else {
                    returnedMap = aggregateWideByproducts(byproducts, bpCount);
                }
            }
            if (retKeys != null) {
                for (int bIdx = 0; bIdx < retSize; bIdx++) {
                    PlanningCancellation.check();
                    K byproduct = (K) retKeys[bIdx];
                    long returnedAmount = retAmts[bIdx];
                    if (returnedAmount <= 0) continue;
                    int slot = refills.findSlot(byproduct);
                    if (slot < 0) continue;
                    checkPositiveFeedbackGain(consumer, byproduct, consumedAmount, returnedAmount, refills, slot);
                }
            } else {
                checkPositiveFeedbackReturnsMap(consumer, consumedAmount, returnedMap, refills);
            }
        }
    }

    private int aggregateSmallByproducts(List<CraftOutput<K>> byproducts, int bpCount,
            Object[] retKeys, long[] retAmts) {
        int retSize = 0;
        for (int s = 0; s < bpCount; s++) {
            PlanningCancellation.check();
            CraftOutput<K> outputEntry = byproducts.get(s);
            K bk = outputEntry.key();
            int at = -1;
            for (int i = 0; i < retSize; i++) {
                if (retKeys[i].equals(bk)) { at = i; break; }
            }
            if (at >= 0) retAmts[at] = Sat.add(retAmts[at], outputEntry.amount());
            else { retKeys[retSize] = bk; retAmts[retSize] = outputEntry.amount(); retSize++; }
        }
        return retSize;
    }

    private Map<K, Long> aggregateWideByproducts(List<CraftOutput<K>> byproducts, int bpCount) {
        Map<K, Long> returnedMap = new LinkedHashMap<>();
        for (int s = 0; s < bpCount; s++) {
            PlanningCancellation.check();
            CraftOutput<K> outputEntry = byproducts.get(s);
            returnedMap.merge(outputEntry.key(), outputEntry.amount(), Sat::add);
        }
        return returnedMap;
    }

    private void identifyPositiveFeedbackReturnsWide(CraftPattern<K> consumer, boolean compiled,
            Map<K, RefillIndex<K>> refillsByInput, List<CraftInput<K>> inputs, int inputCount,
            List<CraftOutput<K>> byproducts, int bpCount) {
        // Aggregate once: scanning the whole input list again for every key makes a wide
        // root quadratic, even when there is no feedback edge to inspect.
        Map<K, Long> ordinaryInputs = new LinkedHashMap<>();
        for (int s = 0; s < inputCount; s++) {
            PlanningCancellation.check();
            CraftInput<K> input = inputs.get(s);
            if (!input.returned() && input.remainder() == null)
                ordinaryInputs.merge(input.key(), input.amount(), Sat::add);
        }
        Map<K, Long> returnedOutputs = new LinkedHashMap<>();
        for (int s = 0; s < bpCount; s++) {
            PlanningCancellation.check();
            CraftOutput<K> outputEntry = byproducts.get(s);
            returnedOutputs.merge(outputEntry.key(), outputEntry.amount(), Sat::add);
        }
        for (var consumed : ordinaryInputs.entrySet()) {
            PlanningCancellation.check();
            K consumedKey = consumed.getKey();
            long consumedAmount = consumed.getValue();
            if (consumedAmount <= 0) continue;
            RefillIndex<K> refills = refillsByInput.computeIfAbsent(
                    consumedKey, key -> feedbackRefills(key, compiled));
            // Join only the smaller key set. Wide multi-output recipes often have few
            // actual refill edges; walking every side output per input is quadratic.
            // Suppression is a membership set, so intersection traversal order is immaterial.
            if (refills.isEmpty()) continue;
            checkPositiveFeedbackReturnsMap(consumer, consumedAmount, returnedOutputs, refills);
        }
    }

    @SuppressWarnings("unchecked")
    private void checkPositiveFeedbackReturnsMap(CraftPattern<K> consumer, long consumedAmount,
            Map<K, Long> returnedOutputs, RefillIndex<K> refills) {
        if (refills.size < returnedOutputs.size()) {
            Object[] ks = refills.keys;
            for (int slot = 0, len = ks.length; slot < len; slot++) {
                K byproduct = (K) ks[slot];
                if (byproduct == null) continue;
                PlanningCancellation.check();
                long returnedAmount = returnedOutputs.getOrDefault(byproduct, 0L);
                if (returnedAmount <= 0) continue;
                checkPositiveFeedbackGain(consumer, byproduct, consumedAmount, returnedAmount, refills, slot);
            }
        } else {
            for (var entry : returnedOutputs.entrySet()) {
                PlanningCancellation.check();
                long returnedAmount = entry.getValue();
                if (returnedAmount <= 0) continue;
                K byproduct = entry.getKey();
                int slot = refills.findSlot(byproduct);
                if (slot < 0) continue;
                checkPositiveFeedbackGain(consumer, byproduct, consumedAmount, returnedAmount, refills, slot);
            }
        }
    }

    private void checkPositiveFeedbackGain(CraftPattern<K> consumer, K byproduct, long consumedAmount,
            long returnedAmount, RefillIndex<K> refills, int slot) {
        long bestIn = refills.firstIn[slot];
        long bestOut = refills.firstOut[slot];
        // Saturating a common-factor round cannot turn a non-gain into a gain.
        // The largest exact output/input ratio proves all refills non-growing at once.
        if (!positiveProductGreater(bestOut, returnedAmount, consumedAmount, bestIn)) return;
        PlanningCancellation.check();
        if (isStrictPositiveFeedbackGain(consumedAmount, returnedAmount, bestIn, bestOut)) {
            suppressedPositiveFeedbackOutputs
                    .computeIfAbsent(consumer, ignored -> new LinkedHashSet<>())
                    .add(byproduct);
            return; // This is an existence predicate, not a count of gain routes.
        }
        RefillOverflow extra = refills.overflow == null ? null : refills.overflow[slot];
        if (extra == null) return;
        long[] pairs = extra.pairs;
        for (int i = 0, end = extra.pairCount << 1; i < end; i += 2) {
            PlanningCancellation.check();
            if (isStrictPositiveFeedbackGain(consumedAmount, returnedAmount, pairs[i], pairs[i + 1])) {
                suppressedPositiveFeedbackOutputs
                        .computeIfAbsent(consumer, ignored -> new LinkedHashSet<>())
                        .add(byproduct);
                return;
            }
        }
    }

    private static boolean isStrictPositiveFeedbackGain(
            long consumedAmount, long returnedAmount, long refillInput, long refillOutput) {
        long common = gcd(returnedAmount, refillInput);
        long consumerBatch = refillInput / common;
        long refillBatch = returnedAmount / common;
        long consumedPerRound = Sat.mul(consumedAmount, consumerBatch);
        long recoveredPerRound = Sat.mul(refillOutput, refillBatch);
        return recoveredPerRound > consumedPerRound;
    }

    @SuppressWarnings("unchecked")
    private RefillIndex<K> feedbackRefills(K output, boolean compiled) {
        var routes = compiled ? patternsByOutput.getOrDefault(output, List.of()) : graph.patternsFor(output);
        int rSize = routes.size();
        if (rSize == 0) return RefillIndex.empty();
        int initCap;
        if (rSize == 1) {
            int inCount = routes.get(0).inputs().size();
            initCap = inCount <= 2 ? 4 : (inCount <= 5 ? 8 : 16);
        } else if (rSize <= 4) {
            initCap = 8;
        } else if (rSize <= 10) {
            initCap = 16;
        } else {
            initCap = 32;
        }
        var index = new RefillIndex<K>(initCap);
        Object[] smallKeys = null;
        long[] smallAmts = null;
        for (int r = 0; r < rSize; r++) {
            CraftPattern<K> pattern = routes.get(r);
            PlanningCancellation.check();
            var inputs = pattern.inputs();
            int inputCount = inputs.size();
            long outAmt = pattern.outputAmount();
            if (inputCount == 1) {
                PlanningCancellation.check();
                CraftInput<K> input = inputs.get(0);
                if (!input.returned() && input.remainder() == null) {
                    long amount = Sat.add(0L, input.amount());
                    if (amount > 0) index.add(input.key(), amount, outAmt);
                }
            } else if (inputCount <= 8) {
                if (smallKeys == null) {
                    smallKeys = new Object[8];
                    smallAmts = new long[8];
                }
                int size = 0;
                for (int s = 0; s < inputCount; s++) {
                    PlanningCancellation.check();
                    CraftInput<K> input = inputs.get(s);
                    if (!input.returned() && input.remainder() == null) {
                        K key = input.key();
                        long amt = Sat.add(0L, input.amount());
                        int at = -1;
                        for (int i = 0; i < size; i++) {
                            if (smallKeys[i].equals(key)) { at = i; break; }
                        }
                        if (at >= 0) smallAmts[at] = Sat.add(smallAmts[at], amt);
                        else { smallKeys[size] = key; smallAmts[size] = amt; size++; }
                    }
                }
                for (int i = 0; i < size; i++) {
                    long amount = smallAmts[i];
                    if (amount <= 0) continue;
                    index.add((K) smallKeys[i], amount, outAmt);
                }
            } else {
                var amounts = new HashMap<K, Long>();
                for (int s = 0; s < inputCount; s++) {
                    PlanningCancellation.check();
                    CraftInput<K> input = inputs.get(s);
                    if (!input.returned() && input.remainder() == null)
                        // The former per-key scan saturated from zero, including its first slot.
                        amounts.merge(input.key(), Sat.add(0L, input.amount()), Sat::add);
                }
                for (var entry : amounts.entrySet()) {
                    long amount = entry.getValue();
                    if (amount <= 0) continue;
                    index.add(entry.getKey(), amount, outAmt);
                }
            }
        }
        return index.isEmpty() ? RefillIndex.empty() : index;
    }

    /**
     * Compact open-addressing map from refill input key to candidate batch pairs (input, output).
     * Stores the single / maximum-ratio candidate inline in primitive arrays with zero per-entry
     * object allocation; additional batches for the same key spill into a paired long[] bucket.
     */
    private static final class RefillIndex<K> {
        private static final RefillIndex<?> EMPTY = new RefillIndex<>();

        Object[] keys;
        long[] firstIn;
        long[] firstOut;
        RefillOverflow[] overflow;
        int size;
        private int threshold;

        private RefillIndex() {
            this.keys = new Object[0];
            this.firstIn = new long[0];
            this.firstOut = new long[0];
            this.size = 0;
            this.threshold = 0;
        }

        RefillIndex(int capacity) {
            this.keys = new Object[capacity];
            this.firstIn = new long[capacity];
            this.firstOut = new long[capacity];
            this.threshold = (capacity * 3) >>> 2;
        }

        @SuppressWarnings("unchecked")
        static <K> RefillIndex<K> empty() {
            return (RefillIndex<K>) EMPTY;
        }

        boolean isEmpty() {
            return size == 0;
        }

        int findSlot(K key) {
            if (size == 0) return -1;
            Object[] ks = this.keys;
            int mask = ks.length - 1;
            int pos = spread(key.hashCode()) & mask;
            while (true) {
                Object existing = ks[pos];
                if (existing == null) return -1;
                if (existing == key || existing.equals(key)) return pos;
                pos = (pos + 1) & mask;
            }
        }

        void add(K key, long amount, long outAmt) {
            Object[] ks = this.keys;
            int mask = ks.length - 1;
            int pos = spread(key.hashCode()) & mask;
            while (true) {
                Object existing = ks[pos];
                if (existing == null) {
                    ks[pos] = key;
                    firstIn[pos] = amount;
                    firstOut[pos] = outAmt;
                    if (++size > threshold) grow();
                    return;
                }
                if (existing == key || existing.equals(key)) {
                    // Only the maximum ratio must stay in firstIn/firstOut. Retain every other
                    // batch size: the maximum-ratio round can saturate while a smaller round
                    // remains a strict gain.
                    long spillIn = amount;
                    long spillOut = outAmt;
                    if (positiveProductGreater(outAmt, firstIn[pos], firstOut[pos], amount)) {
                        spillIn = firstIn[pos];
                        spillOut = firstOut[pos];
                        firstIn[pos] = amount;
                        firstOut[pos] = outAmt;
                    }
                    RefillOverflow[] ov = this.overflow;
                    if (ov == null) {
                        ov = new RefillOverflow[ks.length];
                        this.overflow = ov;
                    }
                    RefillOverflow bucket = ov[pos];
                    if (bucket == null) {
                        ov[pos] = new RefillOverflow(spillIn, spillOut);
                    } else {
                        bucket.add(spillIn, spillOut);
                    }
                    return;
                }
                pos = (pos + 1) & mask;
            }
        }

        private void grow() {
            Object[] oldKeys = this.keys;
            long[] oldIn = this.firstIn;
            long[] oldOut = this.firstOut;
            RefillOverflow[] oldOv = this.overflow;
            int newCap = oldKeys.length << 1;
            int mask = newCap - 1;
            Object[] newKeys = new Object[newCap];
            long[] newIn = new long[newCap];
            long[] newOut = new long[newCap];
            RefillOverflow[] newOv = oldOv != null ? new RefillOverflow[newCap] : null;
            for (int i = 0, len = oldKeys.length; i < len; i++) {
                Object k = oldKeys[i];
                if (k == null) continue;
                int pos = spread(k.hashCode()) & mask;
                while (newKeys[pos] != null) pos = (pos + 1) & mask;
                newKeys[pos] = k;
                newIn[pos] = oldIn[i];
                newOut[pos] = oldOut[i];
                if (newOv != null) newOv[pos] = oldOv[i];
            }
            this.keys = newKeys;
            this.firstIn = newIn;
            this.firstOut = newOut;
            this.overflow = newOv;
            this.threshold = (newCap * 3) >>> 2;
        }

        private static int spread(int h) {
            return h ^ (h >>> 16);
        }
    }

    private static final class RefillOverflow {
        long[] pairs;
        int pairCount;

        RefillOverflow(long inputAmount, long outputAmount) {
            this.pairs = new long[] { inputAmount, outputAmount };
            this.pairCount = 1;
        }

        void add(long inputAmount, long outputAmount) {
            int pos = pairCount << 1;
            if (pos == pairs.length) {
                pairs = Arrays.copyOf(pairs, pos << 1);
            }
            pairs[pos] = inputAmount;
            pairs[pos + 1] = outputAmount;
            pairCount++;
        }
    }

    /** Exact unsigned 128-bit product comparison for non-negative long factors. */
    private static boolean positiveProductGreater(long a, long b, long c, long d) {
        long leftHigh = Math.multiplyHigh(a, b), rightHigh = Math.multiplyHigh(c, d);
        return leftHigh > rightHigh || leftHigh == rightHigh
                && Long.compareUnsigned(a * b, c * d) > 0;
    }

    private static <K> long byproductAmount(CraftPattern<K> pattern, K key) {
        long result = 0L;
        for (CraftOutput<K> output : pattern.byproducts()) {
            if (key.equals(output.key())) result = Sat.add(result, output.amount());
        }
        return result;
    }

    /**
     * The linear pass aggregates all byproducts before resolving their consumers. For a path such as
     * {@code full -> intermediate -> empty}, crediting every returned {@code empty} lets the path
     * bootstrap itself from zero physical containers. Withhold one returned batch so ordinary demand
     * obtains that bootstrap from stock or a real producer; the remaining returns still serve the
     * rest of the batch.
     */
    private void indexLinearContainerBootstrapReserves() {
        linearContainerBootstrapReserves.clear();
        // Container remainders are normalized into byproducts by CraftPattern.
        if (!graph.hasByproducts()) return;
        for (List<CraftPattern<K>> patterns : patternsByOutput.values()) {
            PlanningCancellation.check();
            for (int p = 0, pLen = patterns.size(); p < pLen; p++) {
                CraftPattern<K> consumer = patterns.get(p);
                if (consumer.byproducts().isEmpty()) continue;
                Map<K, Long> reserves = null;
                var inputs = consumer.inputs();
                for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                    CraftInput<K> transition = inputs.get(s);
                    K remainder = transition.remainder();
                    if (remainder == null || transition.key().equals(remainder)) continue;
                    long returned = byproductAmount(consumer, remainder);
                    if (returned <= 0 || !dependsOn(transition.key(), remainder)) continue;
                    if (reserves == null) reserves = new HashMap<>();
                    reserves.merge(remainder, transition.amount(), Sat::add);
                }
                if (reserves == null) continue;
                reserves.replaceAll((key, required) ->
                        Math.min(required, byproductAmount(consumer, key)));
                reserves.values().removeIf(amount -> amount <= 0);
                if (!reserves.isEmpty()) {
                    linearContainerBootstrapReserves.put(consumer, Map.copyOf(reserves));
                }
            }
        }
    }

    private boolean dependsOn(K output, K requiredInput) {
        Set<K> seen = new HashSet<>();
        Deque<K> queue = new ArrayDeque<>();
        seen.add(output);
        queue.add(output);
        while (!queue.isEmpty()) {
            PlanningCancellation.check();
            K current = queue.removeFirst();
            var patterns = patternsByOutput.getOrDefault(current, List.of());
            for (int p = 0, pLen = patterns.size(); p < pLen; p++) {
                var inputs = patterns.get(p).inputs();
                for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                    K key = inputs.get(s).key();
                    if (requiredInput.equals(key)) return true;
                    if (seen.add(key)) queue.addLast(key);
                }
            }
        }
        return false;
    }

    private boolean mayReuseByproduct(CraftPattern<K> pattern, K key) {
        return !suppressedPositiveFeedbackOutputs
                .getOrDefault(pattern, Set.of())
                .contains(key);
    }

    private boolean hasExternalBootstrapProducer(
            Set<K> states,
            Map<K, List<CraftPattern<K>>> firedByOutput) {
        for (K state : states) {
            var producers = firedByOutput.getOrDefault(state, List.of());
            for (int p = 0, pLen = producers.size(); p < pLen; p++) {
                var inputs = producers.get(p).inputs();
                boolean consumesCycleState = false;
                for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                    if (states.contains(inputs.get(s).key())) {
                        consumesCycleState = true;
                        break;
                    }
                }
                if (!consumesCycleState) {
                    return true;
                }
            }
        }
        return false;
    }

    // ---- graph construction ------------------------------------------------

    private static final int MIN_INDEXED_DAG_ITEMS = 256;

    private static final int GRAY = 1; // on the current DFS path (an ancestor)
    private static final int BLACK = 2; // fully expanded

    private static final class Frame<K> {
        final K node;
        final List<K> children;
        int i;

        Frame(K node, List<K> children) {
            this.node = node;
            this.children = children;
        }
    }

    private static final class IndexedDagFrame<K> {
        final K node;
        final List<K> children;
        final int nodeId;
        final int start;
        final int end;
        int i;

        IndexedDagFrame(K node, int nodeId, List<K> auxiliaryChildren, int start, int size) {
            this.node = node;
            this.children = auxiliaryChildren;
            this.nodeId = nodeId;
            this.start = start;
            i = auxiliaryChildren == null ? start : 0;
            end = auxiliaryChildren == null ? size : auxiliaryChildren.size();
        }
    }

    /** Child slices live until their frame exits. Admission IDs only index these work arrays. */
    private static final class IndexedDag<K> {
        final PrimaryInputIndex<K> index;
        final Set<K> items;
        final byte[] colors;
        final boolean[] discovered;
        final int[] seen;
        private Map<K, Integer> auxiliaryColors;
        private Set<K> auxiliarySeen;
        private List<K> auxiliaryChildren;
        int[] children = new int[32];
        int start, size, stamp;

        IndexedDag(PrimaryInputIndex<K> index, Set<K> items) {
            this.index = index;
            this.items = items;
            int keys = index.keys.size();
            colors = new byte[keys];
            discovered = new boolean[keys];
            seen = new int[keys];
        }

        int id(K key) {
            return index.keyId(key);
        }

        int color(K key, int id) {
            if (id >= 0) return colors[id];
            return auxiliaryColors == null ? 0 : auxiliaryColors.getOrDefault(key, 0);
        }

        void color(K key, int id, int color) {
            if (id >= 0) {
                colors[id] = (byte) color;
            } else {
                if (auxiliaryColors == null) auxiliaryColors = new HashMap<>();
                auxiliaryColors.put(key, color);
            }
        }

        void discover(K key, int id) {
            if (id >= 0) {
                if (discovered[id]) return;
                discovered[id] = true;
            }
            items.add(key);
        }

        void beginFrame() {
            start = size;
            stamp++;
            auxiliaryChildren = null;
            if (auxiliarySeen != null) auxiliarySeen.clear();
        }

        int slotId(K key, int inputStart, int slot) {
            return inputStart >= 0 ? index.inputKeys[inputStart + slot] : id(key);
        }

        int patternInputStart(int nodeId, int patternIndex) {
            return nodeId < 0 ? -1 : index.inputStarts[index.patternStarts[nodeId] + patternIndex];
        }

        void add(K key, int id) {
            if (id < 0) {
                addAuxiliary(key);
                return;
            }
            if (seen[id] == stamp) return;
            seen[id] = stamp;
            discover(key, id);
            if (auxiliaryChildren != null) {
                auxiliaryChildren.add(key);
            } else {
                if (size == children.length) children = Arrays.copyOf(children, size * 2);
                children[size++] = id;
            }
        }

        private void addAuxiliary(K key) {
            if (auxiliarySeen == null) auxiliarySeen = new HashSet<>();
            if (!auxiliarySeen.add(key)) return;
            if (auxiliaryChildren == null) {
                auxiliaryChildren = new ArrayList<>(size - start + 1);
                for (int i = start; i < size; i++) auxiliaryChildren.add(index.keys.get(children[i]));
                size = start;
            }
            auxiliaryChildren.add(key);
            items.add(key);
        }

        IndexedDagFrame<K> finishFrame(K key, int id) {
            return new IndexedDagFrame<>(key, id, auxiliaryChildren, start, size);
        }
    }

    private static final class FixedPatternAllocation<K> {
        private final CraftPattern<K> pattern;
        private final long times;
        private final long produced;
        private final long minimumOwn;
        private long allocated;

        private FixedPatternAllocation(
                CraftPattern<K> pattern, long times, long produced, long minimumOwn) {
            this.pattern = pattern;
            this.times = times;
            this.produced = produced;
            this.minimumOwn = minimumOwn;
        }

        private CraftPattern<K> pattern() {
            return pattern;
        }

        private long times() {
            return times;
        }

        private long produced() {
            return produced;
        }

        private long minimumOwn() {
            return minimumOwn;
        }
    }

    /**
     * Iterative DFS from {@code target} that records each node's <em>acyclic</em> recipe set into
     * {@link #patternsByOutput} and emits a post-order. A recipe is kept only if none of its inputs is an
     * ancestor currently on the DFS path ({@code GRAY}); such a recipe would close a cycle ("去头尾"), so
     * it is dropped and the input is satisfied from stock/another recipe instead. Each node and edge is
     * touched once → {@code O(n + E)}; iterative (not recursive) so deep graphs can't overflow the stack.
     */
    private void buildDag(K target, List<K> priorityRoots, List<K> postOrderOut, Set<K> itemsOut,
            PrimaryInputIndex<K> dagIndex) {
        if (producibilityRanked) rankProducibleRoutes(target);
        int sizeHint = producibilityRanked && producibilityRankedCount > 0
                ? producibilityRankedCount
                : (producibilityRanked && !producibilityOrdinal.isEmpty()
                        ? producibilityOrdinal.size()
                        : objectiveDistances.size());
        if (patternsByOutput.isEmpty() && sizeHint > 16) {
            patternsByOutput = Maps.newHashMapWithExpectedSize(sizeHint);
        }
        if (explicitCuts && !priorityRoots.isEmpty()) {
            CycleAnalysis<K> cycles = explicitCutCycleAnalysis != null
                    ? explicitCutCycleAnalysis
                    : CycleAnalysis.analyze(graph, target);
            for (K root : priorityRoots) explicitCutMembers.put(root, cycles.membersOf(root));
            rankExplicitCutComponents(priorityRoots, target);
        }
        if (dagIndex != null) {
            buildIndexedDagRoots(target, priorityRoots, postOrderOut, new IndexedDag<>(dagIndex, itemsOut));
        } else {
            Map<K, Integer> color = sizeHint > 16 ? Maps.newHashMapWithExpectedSize(sizeHint) : new HashMap<>();
            for (int i = 0, n = priorityRoots.size(); i < n; i++) {
                buildDagRoot(priorityRoots.get(i), color, postOrderOut, itemsOut);
            }
            buildDagRoot(target, color, postOrderOut, itemsOut);
        }
    }

    /**
     * Layer ordinary routes outward from the chosen cut seeds. DFS over the union of alternatives
     * can otherwise discard a useful downstream producer just because an unused reverse recipe is
     * registered first. Each retained internal input precedes its output in this candidate DAG.
     * Hyperedge readiness is indexed once; shortest max-input ranks cost O(E + V log V).
     */
    private void rankExplicitCutComponents(List<K> roots, K target) {
        Map<K, Integer> stableRank = explicitCutStableRank;
        if (stableRank == null) {
            stableRank = computeExplicitCutStableRank(target);
            explicitCutStableRank = stableRank;
        }
        Map<K, Integer> tieBreakRank = stableRank;
        Set<Set<K>> handled = new HashSet<>();
        for (K root : roots) {
            Set<K> members = explicitCutMembers.get(root);
            if (members.isEmpty() || !handled.add(members)) continue;
            for (K member : members) explicitRankMembers.put(member, members);
            Map<CraftPattern<K>, Integer> pending = new IdentityHashMap<>();
            Map<CraftPattern<K>, Integer> maximumInputRank = new IdentityHashMap<>();
            Map<K, List<CraftPattern<K>>> consumers = new HashMap<>();
            Map<CraftPattern<K>, Boolean> unfundedInputs = new IdentityHashMap<>();
            record Ranked<K>(K key, int rank, boolean unfunded) {}
            var ready = new java.util.PriorityQueue<Ranked<K>>(
                    java.util.Comparator.<Ranked<K>, Boolean>comparing(Ranked::unfunded)
                            .thenComparingInt(Ranked::rank)
                            .thenComparingInt(item -> -objectiveDistances.getOrDefault(item.key(), 0))
                            .thenComparingInt(item -> tieBreakRank.getOrDefault(item.key(), Integer.MAX_VALUE)));
            for (K seed : roots) if (members.contains(seed)) ready.add(new Ranked<>(seed, 0, false));
            for (K output : members) {
                for (CraftPattern<K> pattern : graph.patternsFor(output)) {
                    PlanningCancellation.check();
                    if (pattern.inputs().stream().anyMatch(input -> input.returned()
                            || input.reusableStockSource() != null)) continue;
                    Set<K> dependencies = new HashSet<>();
                    for (CraftInput<K> input : pattern.inputs()) {
                        if (members.contains(input.key())) dependencies.add(input.key());
                    }
                    boolean unfunded = pattern.inputs().stream().anyMatch(input ->
                            !members.contains(input.key()) && graph.patternsFor(input.key()).isEmpty()
                                    && graph.stock(input.key()) < input.amount());
                    unfundedInputs.put(pattern, unfunded);
                    if (dependencies.isEmpty()) ready.add(new Ranked<>(output, 1, unfunded));
                    else {
                        pending.put(pattern, dependencies.size());
                        for (K input : dependencies) {
                            consumers.computeIfAbsent(input, ignored -> new ArrayList<>()).add(pattern);
                        }
                    }
                }
            }
            while (!ready.isEmpty()) {
                PlanningCancellation.check();
                Ranked<K> next = ready.remove();
                // Equal-depth routes can still feed each other. Orient those ties toward the
                // request instead of dropping both directions merely because depths are equal.
                if (explicitCutRanks.putIfAbsent(next.key(), explicitCutRanks.size()) != null) continue;
                for (CraftPattern<K> pattern : consumers.getOrDefault(next.key(), List.of())) {
                    int rank = maximumInputRank.merge(pattern, next.rank(), Math::max);
                    boolean unfunded = unfundedInputs.merge(pattern, next.unfunded(), (a, b) -> a || b);
                    if (pending.merge(pattern, -1, Integer::sum) == 0) {
                        ready.add(new Ranked<>(pattern.output(), rank + 1, unfunded));
                    }
                }
            }
        }
    }

    private Map<K, Integer> computeExplicitCutStableRank(K target) {
        int sizeHint = objectiveDistances.size();
        Map<K, Integer> stableRank = sizeHint > 16 ? Maps.newHashMapWithExpectedSize(sizeHint) : new HashMap<>();
        Deque<K> visit = new ArrayDeque<>();
        stableRank.put(target, 0);
        visit.add(target);
        while (!visit.isEmpty()) {
            PlanningCancellation.check();
            List<CraftPattern<K>> patterns = graph.patternsFor(visit.removeFirst());
            for (int p = 0, pLen = patterns.size(); p < pLen; p++) {
                List<CraftInput<K>> inputs = patterns.get(p).inputs();
                for (int i = 0, iLen = inputs.size(); i < iLen; i++) {
                    K key = inputs.get(i).key();
                    if (stableRank.putIfAbsent(key, stableRank.size()) == null) {
                        visit.addLast(key);
                    }
                }
            }
        }
        return stableRank;
    }

    /**
     * Hyperedge Kahn order over the whole reachable graph, O(E log V). Sources are tiered: input-free
     * recipes (and, when {@link #producibilityStockSeeded}, stocked raw leaves) first, then stocked
     * intermediates when stock-seeded, then the remaining raw leaves.
     * A recipe becomes ready once every consumed input has been ranked, so the first recipe to rank
     * each member always survives {@link #retainsProducibleRoute}.
     */
    private void rankProducibleRoutes(K target) {
        if (producibilityStructuralIndex == null) {
            producibilityStructuralIndex = ProducibleRouteOrder.buildStructuralIndex(
                    graph, target, objectiveDistances);
        }
        var ranked = ProducibleRouteOrder.rankIndexed(
                graph, producibilityStructuralIndex, objectiveDistances,
                producibilityStockSeeded, this::ranksAsDependency);
        producibilityOrdinals = ranked.ordinals();
        producibilityRankedCount = ranked.rankedCount();
    }

    private boolean ranksAsDependency(CraftPattern<K> pattern, CraftInput<K> input) {
        return !isSelfReturnedSeed(pattern, input) && !isHostBackedReusableSeed(input);
    }

    /** Edges between distinct SCCs cannot close a cycle; inside one, retain only earlier-ranked inputs. */
    private boolean retainsProducibleRouteIndexed(
            CraftPattern<K> pattern,
            int[] inputKeys,
            int inputStart,
            int inputEnd,
            int[] sccIds,
            int[] ordinals,
            int ownScc,
            int ownOrdinal) {
        if (!pattern.hasStatefulInputs()) {
            for (int at = inputStart; at < inputEnd; at++) {
                int inKey = inputKeys[at];
                if (sccIds[inKey] != ownScc) continue;
                int dependency = ordinals[inKey];
                if (ownOrdinal < 0 || dependency < 0 || dependency >= ownOrdinal) return false;
            }
            return true;
        }
        var inputs = pattern.inputs();
        for (int at = inputStart, slot = 0; at < inputEnd; at++, slot++) {
            if (!ranksAsDependency(pattern, inputs.get(slot))) continue;
            int inKey = inputKeys[at];
            if (sccIds[inKey] != ownScc) continue;
            int dependency = ordinals[inKey];
            if (ownOrdinal < 0 || dependency < 0 || dependency >= ownOrdinal) return false;
        }
        return true;
    }

    /** Fallback map-based check kept for tests that inject producibility maps directly. */
    private boolean retainsProducibleRoute(
            CraftPattern<K> pattern, Set<K> members, Integer own) {
        var inputs = pattern.inputs();
        boolean hasStateful = pattern.hasStatefulInputs();
        for (int slot = 0, iLen = inputs.size(); slot < iLen; slot++) {
            CraftInput<K> input = inputs.get(slot);
            if (hasStateful && !ranksAsDependency(pattern, input)) continue;
            K key = input.key();
            if (!members.contains(key)) continue;
            Integer dependency = producibilityOrdinal.get(key);
            if (own == null || dependency == null || dependency.intValue() >= own.intValue()) return false;
        }
        return true;
    }

    private void buildDagRoot(
            K root,
            Map<K, Integer> color,
            List<K> postOrderOut,
            Set<K> itemsOut) {
        if (color.containsKey(root)) return;
        Deque<Frame<K>> stack = new ArrayDeque<>();
        color.put(root, GRAY);
        itemsOut.add(root);
        stack.push(frameFor(root, color, itemsOut));
        while (!stack.isEmpty()) {
            PlanningCancellation.check();
            Frame<K> f = stack.peek();
            if (f.i < f.children.size()) {
                K c = f.children.get(f.i++);
                if (color.get(c) == null) { // WHITE -> descend (GRAY children are excluded by frameFor)
                    color.put(c, GRAY);
                    stack.push(frameFor(c, color, itemsOut));
                }
            } else {
                color.put(f.node, BLACK);
                postOrderOut.add(f.node);
                stack.pop();
            }
        }
    }

    private void buildIndexedDagRoots(K target, List<K> priorityRoots, List<K> postOrder, IndexedDag<K> dag) {
        for (int i = 0, n = priorityRoots.size(); i < n; i++) {
            buildIndexedDagRoot(priorityRoots.get(i), postOrder, dag);
        }
        buildIndexedDagRoot(target, postOrder, dag);
    }

    private void buildIndexedDagRoot(K root, List<K> postOrder, IndexedDag<K> dag) {
        int rootId = dag.id(root);
        if (dag.color(root, rootId) != 0) return;
        dag.discover(root, rootId);
        Deque<IndexedDagFrame<K>> stack = new ArrayDeque<>();
        stack.push(enterIndexedFrame(root, rootId, dag));
        while (!stack.isEmpty()) {
            PlanningCancellation.check();
            var frame = stack.peek();
            if (frame.i == frame.end) {
                dag.color(frame.node, frame.nodeId, BLACK);
                postOrder.add(frame.node);
                dag.size = frame.start;
                stack.pop();
            } else if (frame.children == null) {
                int id = dag.children[frame.i++];
                if (dag.colors[id] == 0) stack.push(enterIndexedFrame(dag.index.keys.get(id), id, dag));
            } else {
                K key = frame.children.get(frame.i++);
                int id = dag.id(key);
                if (dag.color(key, id) == 0) stack.push(enterIndexedFrame(key, id, dag));
            }
        }
    }

    private IndexedDagFrame<K> enterIndexedFrame(K key, int id, IndexedDag<K> dag) {
        dag.color(key, id, GRAY);
        dag.beginFrame();
        frameFor(key, null, dag.items, dag, id);
        return dag.finishFrame(key, id);
    }

    private Frame<K> frameFor(K x, Map<K, Integer> color, Set<K> itemsOut) {
        return frameFor(x, color, itemsOut, null, -1);
    }

    private Frame<K> frameFor(K x, Map<K, Integer> color, Set<K> itemsOut, IndexedDag<K> indexed, int nodeId) {
        List<CraftPattern<K>> all = graph.patternsFor(x);
        int allSize = all.size();
        if (allSize == 0) {
            patternsByOutput.put(x, List.of());
            return indexed == null ? new Frame<>(x, List.of()) : null;
        }
        // Recipe lists in CraftGraph are immutable. Copy only when a cut first changes this list;
        // use the registration position because the same pattern may appear more than once.
        List<CraftPattern<K>> usable = null;
        K singleChild = null;
        List<K> children = null;
        Set<K> childSet = null;
        int[] prodSccIds = null;
        int[] prodOrdinals = null;
        int[] prodInputStarts = null;
        int[] prodInputKeys = null;
        int prodPatBase = -1;
        int prodScc = -1;
        int prodOwnOrd = -1;
        Set<K> prodMembers = null;
        Integer prodOwn = null;
        if (producibilityRanked) {
            if (producibilityOrdinals != null) {
                ProducibleRouteOrder.StructuralIndex<K> structural = producibilityStructuralIndex;
                if (structural != null && structural.hasCycles()) {
                    PrimaryInputIndex<K> prodIndex = structural.index();
                    int k = prodIndex.keyId(x);
                    if (k >= 0) {
                        int[] sccIds = structural.cycleComponentIds();
                        int scc = sccIds[k];
                        if (scc >= 0) {
                            prodSccIds = sccIds;
                            prodOrdinals = producibilityOrdinals;
                            prodInputStarts = prodIndex.inputStarts;
                            prodInputKeys = prodIndex.inputKeys;
                            prodPatBase = prodIndex.patternStarts[k];
                            prodScc = scc;
                            prodOwnOrd = prodOrdinals[k];
                        }
                    }
                }
            } else if (!producibilityCycleMembers.isEmpty()) {
                prodMembers = producibilityCycleMembers.get(x);
                if (prodMembers != null && !prodMembers.isEmpty()) {
                    prodOwn = producibilityOrdinal.get(x);
                } else {
                    prodMembers = null;
                }
            }
        }
        boolean checkProducibleIndexed = prodScc >= 0;
        boolean checkProducibleMap = !checkProducibleIndexed && prodMembers != null;
        Set<K> cutMembers = explicitCutMembers.isEmpty() ? null : explicitCutMembers.get(x);
        Integer cutRank = explicitCutRanks.isEmpty() ? null : explicitCutRanks.get(x);
        Set<K> rankMembers = cutRank == null ? null : explicitRankMembers.get(x);
        boolean graphHasByproducts = graph.hasByproducts();
        boolean hasFeedbackConverters = !feedbackSeedConverters.isEmpty();
        for (int patternIndex = 0; patternIndex < allSize; patternIndex++) {
            CraftPattern<K> p = all.get(patternIndex);
            if (graphHasByproducts) {
                List<CraftOutput<K>> byproducts = p.byproducts();
                for (int slot = 0, bSize = byproducts.size(); slot < bSize; slot++) {
                    reachableByproductKeys.add(byproducts.get(slot).key());
                }
            }
            if (checkProducibleIndexed) {
                int pIdx = prodPatBase + patternIndex;
                if (!retainsProducibleRouteIndexed(
                        p, prodInputKeys, prodInputStarts[pIdx], prodInputStarts[pIdx + 1],
                        prodSccIds, prodOrdinals, prodScc, prodOwnOrd)) {
                    cutOutputs.add(x);
                    if (usable == null) usable = new ArrayList<>(all.subList(0, patternIndex));
                    continue;
                }
            } else if (checkProducibleMap && !retainsProducibleRoute(p, prodMembers, prodOwn)) {
                cutOutputs.add(x);
                if (usable == null) usable = new ArrayList<>(all.subList(0, patternIndex));
                continue;
            }
            List<CraftInput<K>> inputs = p.inputs();
            int iSize = inputs.size();
            boolean hasStateful = p.hasStatefulInputs();
            if (cutMembers != null) {
                boolean cutHit = false;
                for (int slot = 0; slot < iSize; slot++) {
                    CraftInput<K> input = inputs.get(slot);
                    if ((!hasStateful || (!input.returned() && input.reusableStockSource() == null))
                            && cutMembers.contains(input.key())) {
                        cutHit = true;
                        break;
                    }
                }
                if (cutHit) {
                    // Cut the incoming cyclic producer, while preserving producers from outside the
                    // SCC. Merely starting DFS here cuts its children and can lose both required arms.
                    cutOutputs.add(x);
                    if (usable == null) usable = new ArrayList<>(all.subList(0, patternIndex));
                    continue;
                }
            }
            if (cutRank != null) {
                int rankVal = cutRank.intValue();
                boolean rankHit = false;
                for (int slot = 0; slot < iSize; slot++) {
                    CraftInput<K> input = inputs.get(slot);
                    if ((!hasStateful || (!input.returned() && input.reusableStockSource() == null))
                            && rankMembers.contains(input.key())
                            && explicitCutRanks.getOrDefault(input.key(), Integer.MAX_VALUE) >= rankVal) {
                        rankHit = true;
                        break;
                    }
                }
                if (rankHit) {
                    cutOutputs.add(x);
                    if (usable == null) usable = new ArrayList<>(all.subList(0, patternIndex));
                    continue;
                }
            }
            int inputStart = indexed == null ? -1 : indexed.patternInputStart(nodeId, patternIndex);
            CraftInput<K> firstBackEdge = null;
            List<CraftInput<K>> backEdges = null;
            // Scan every input before cutting: even a rejected route contributes returned-seed
            // metadata from slots after its first back edge.
            if (!hasStateful) {
                for (int slot = 0; slot < iSize; slot++) {
                    CraftInput<K> in = inputs.get(slot);
                    if (isGrayDagInput(in.key(), color, indexed, inputStart, slot)) {
                        if (firstBackEdge == null) firstBackEdge = in;
                        else {
                            if (backEdges == null) backEdges = new ArrayList<>(2);
                            backEdges.add(in);
                        }
                    }
                }
            } else {
                for (int slot = 0; slot < iSize; slot++) {
                    CraftInput<K> in = inputs.get(slot);
                    if (in.returned() && in.uses() == CraftInput.INFINITE_USES) {
                        if (isSelfReturnedSeed(p, in)) {
                            hasSelfReturnedSeeds = true;
                            requiresSeedOrderedPlanning = true;
                        } else if (in.reusableStockSource() != null) {
                            requiresSeedOrderedPlanning = true;
                        } else {
                            ordinaryReturnedSeedKeys.add(in.key());
                        }
                    }
                    if (isSelfReturnedSeed(p, in) || isHostBackedReusableSeed(in)) continue;
                    if (isGrayDagInput(in.key(), color, indexed, inputStart, slot)) {
                        if (firstBackEdge == null) firstBackEdge = in;
                        else {
                            if (backEdges == null) backEdges = new ArrayList<>(2);
                            backEdges.add(in);
                        }
                    }
                }
            }

            if (firstBackEdge != null) {
                List<FeedbackSeedBootstrap<K>> resolvedBackEdges = null;
                int resolvedBackEdgeCount = 0;
                int backEdgeCount = backEdges == null ? 1 : backEdges.size() + 1;
                for (int b = 0; b < backEdgeCount; b++) {
                    CraftInput<K> backEdge = b == 0 ? firstBackEdge : backEdges.get(b - 1);
                    List<FeedbackSeedBootstrap<K>> direct =
                            directFeedbackSeedBootstraps(p, backEdge);
                    if (!direct.isEmpty()) {
                        if (resolvedBackEdges == null) {
                            resolvedBackEdges = new ArrayList<>(backEdgeCount);
                        }
                        resolvedBackEdges.addAll(direct);
                        resolvedBackEdgeCount++;
                        continue;
                    }
                    FeedbackSeedBootstrap<K> bootstrap =
                            feedbackSeedBootstrapFromConverter(p, backEdge);
                    if (bootstrap == null) {
                        break;
                    }
                    if (resolvedBackEdges == null) {
                        resolvedBackEdges = new ArrayList<>(backEdgeCount);
                    }
                    resolvedBackEdges.add(bootstrap);
                    resolvedBackEdgeCount++;
                }
                if (resolvedBackEdgeCount != backEdgeCount) {
                    cutOutputs.add(x);
                    if (usable == null) usable = new ArrayList<>(all.subList(0, patternIndex));
                    continue;
                }
                for (int b = 0, bLen = resolvedBackEdges.size(); b < bLen; b++) {
                    addFeedbackSeedBootstrap(resolvedBackEdges.get(b));
                }
                hasFeedbackConverters = !feedbackSeedConverters.isEmpty();
            }
            if (usable != null) usable.add(p);
            if (indexed != null) {
                hasFeedbackConverters = collectIndexedDagInputs(
                        p, inputs, indexed, inputStart, firstBackEdge == null, hasFeedbackConverters);
                continue;
            }
            if (!hasStateful && firstBackEdge == null && !hasFeedbackConverters) {
                for (int slot = 0; slot < iSize; slot++) {
                    K key = inputs.get(slot).key();
                    if (children == null) {
                        if (singleChild == null) {
                            singleChild = key;
                            itemsOut.add(key);
                        } else if (!singleChild.equals(key)) {
                            children = new ArrayList<>(4);
                            children.add(singleChild);
                            children.add(key);
                            itemsOut.add(key);
                        }
                    } else {
                        if (childSet == null && children.size() == 8) childSet = new HashSet<>(children);
                        if (childSet == null ? !children.contains(key) : childSet.add(key)) {
                            children.add(key);
                            itemsOut.add(key);
                        }
                    }
                }
            } else {
                for (int slot = 0; slot < iSize; slot++) {
                    CraftInput<K> in = inputs.get(slot);
                    if (hasStateful && isHostBackedReusableSeed(in) && !isSelfReturnedSeed(p, in)) {
                        for (FeedbackSeedBootstrap<K> bootstrap : feedbackSeedBootstraps(
                                p, in, graph.patternsFor(in.key()))) {
                            addFeedbackSeedBootstrap(bootstrap);
                            hasFeedbackConverters = true;
                            itemsOut.add(in.key());
                            var auxInputs = bootstrap.converter().inputs();
                            for (int a = 0, aLen = auxInputs.size(); a < aLen; a++) {
                                CraftInput<K> auxiliary = auxInputs.get(a);
                                if (auxiliary == bootstrap.converterInput()) continue;
                                K auxKey = auxiliary.key();
                                if (children == null) {
                                    if (singleChild == null) {
                                        singleChild = auxKey;
                                    } else if (!singleChild.equals(auxKey)) {
                                        children = new ArrayList<>(4);
                                        children.add(singleChild);
                                        children.add(auxKey);
                                    }
                                } else {
                                    if (childSet == null && children.size() == 8) childSet = new HashSet<>(children);
                                    if (childSet == null ? !children.contains(auxKey) : childSet.add(auxKey)) {
                                        children.add(auxKey);
                                    }
                                }
                                itemsOut.add(auxKey);
                            }
                        }
                    }
                    if ((hasStateful && (isSelfReturnedSeed(p, in) || isHostBackedReusableSeed(in)))
                            || isFeedbackSeed(p, in)
                            || (hasFeedbackConverters && isFeedbackConverterInput(p, in))) {
                        continue;
                    }
                    K key = in.key();
                    if (children == null) {
                        if (singleChild == null) {
                            singleChild = key;
                            itemsOut.add(key);
                        } else if (!singleChild.equals(key)) {
                            children = new ArrayList<>(4);
                            children.add(singleChild);
                            children.add(key);
                            itemsOut.add(key);
                        }
                    } else {
                        if (childSet == null && children.size() == 8) childSet = new HashSet<>(children);
                        if (childSet == null ? !children.contains(key) : childSet.add(key)) {
                            children.add(key);
                            itemsOut.add(key);
                        }
                    }
                }
            }
        }
        patternsByOutput.put(x, usable == null ? all : usable);
        if (indexed != null) return null;
        List<K> childList = children != null ? children
                : singleChild != null ? List.of(singleChild) : List.of();
        return new Frame<>(x, childList);
    }

    private boolean isGrayDagInput(K key, Map<K, Integer> color, IndexedDag<K> indexed,
            int inputStart, int slot) {
        if (indexed != null) return indexed.color(key, indexed.slotId(key, inputStart, slot)) == GRAY;
        Integer present = color.get(key);
        return present != null && present == GRAY;
    }

    private boolean collectIndexedDagInputs(CraftPattern<K> pattern, List<CraftInput<K>> inputs,
            IndexedDag<K> dag, int inputStart, boolean noBackEdges, boolean hasConverters) {
        boolean stateful = pattern.hasStatefulInputs();
        if (!stateful && noBackEdges && !hasConverters) {
            for (int slot = 0, size = inputs.size(); slot < size; slot++) {
                K key = inputs.get(slot).key();
                dag.add(key, dag.slotId(key, inputStart, slot));
            }
            return false;
        }
        for (int slot = 0, size = inputs.size(); slot < size; slot++) {
            var input = inputs.get(slot);
            boolean selfSeed = stateful && isSelfReturnedSeed(pattern, input);
            boolean hostSeed = stateful && isHostBackedReusableSeed(input);
            if (hostSeed && !selfSeed) hasConverters |= discoverIndexedBootstrap(pattern, input, dag);
            if (selfSeed || hostSeed || isFeedbackSeed(pattern, input)
                    || (hasConverters && isFeedbackConverterInput(pattern, input))) continue;
            K key = input.key();
            dag.add(key, dag.slotId(key, inputStart, slot));
        }
        return hasConverters;
    }

    private boolean discoverIndexedBootstrap(CraftPattern<K> pattern, CraftInput<K> input, IndexedDag<K> dag) {
        boolean found = false;
        for (var bootstrap : feedbackSeedBootstraps(pattern, input, graph.patternsFor(input.key()))) {
            addFeedbackSeedBootstrap(bootstrap);
            dag.discover(input.key(), dag.id(input.key()));
            found = true;
            var converterInputs = bootstrap.converter().inputs();
            for (int slot = 0, size = converterInputs.size(); slot < size; slot++) {
                var auxiliary = converterInputs.get(slot);
                if (auxiliary == bootstrap.converterInput()) continue;
                K key = auxiliary.key();
                dag.add(key, dag.id(key));
            }
        }
        return found;
    }

    /**
     * Marks only the consumer-side cone above seed-order-sensitive patterns. The topological order is
     * target first, so scanning it backwards lets the marker flow from an input to every output that
     * may resolve it. Dependency cones below a sensitive pattern are deliberately left unmarked and
     * can still use {@link #obtainAggregate}.
     */
    private void indexSeedOrderedDependencyCone(List<K> order) {
        if (!requiresSeedOrderedPlanning) {
            return;
        }
        for (int i = order.size() - 1; i >= 0; i--) {
            PlanningCancellation.check();
            K output = order.get(i);
            boolean affected = directlyRequiresSeedOrder(output);
            if (!affected) {
                var patterns = patternsByOutput.getOrDefault(output, List.of());
                outer:
                for (int p = 0, pLen = patterns.size(); p < pLen; p++) {
                    var inputs = patterns.get(p).inputs();
                    for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                        if (seedOrderedDependencyCone.contains(inputs.get(s).key())) {
                            affected = true;
                            break outer;
                        }
                    }
                }
            }
            if (affected) {
                seedOrderedDependencyCone.add(output);
            }
        }
    }

    /** The exact local conditions that raise the graph-wide seed-order safety gate. */
    private boolean directlyRequiresSeedOrder(K output) {
        var patterns = patternsByOutput.getOrDefault(output, List.of());
        for (int p = 0, pLen = patterns.size(); p < pLen; p++) {
            CraftPattern<K> pattern = patterns.get(p);
            if (craftableConservativeFeedbackPatterns.contains(pattern)) return true;
            // A converter admitted to bootstrap a contracted loop is still a real dependency
            // when another (ordinary) recipe consumes its output. Its upstream consumers must
            // not enter an aggregate sweep that assumes the feedback edge was cut to a DAG.
            if (feedbackSeedConverters.containsKey(pattern)) return true;
            var inputs = pattern.inputs();
            for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                CraftInput<K> input = inputs.get(s);
                if (!input.returned() || input.uses() != CraftInput.INFINITE_USES) {
                    continue;
                }
                if (isSelfReturnedSeed(pattern, input)
                        || input.reusableStockSource() != null
                        || reachableByproductKeys.contains(input.key())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * A complete private-host seed is already an acyclic startup source. It must not be treated as a
     * graph edge back to an ancestor merely because the same state is also craftable downstream.
     */
    private boolean isHostBackedReusableSeed(CraftInput<K> input) {
        return input.returned()
                && input.uses() == CraftInput.INFINITE_USES
                && input.reusableStockSource() != null
                && graph.reusableStock(input.reusableStockSource(), input.key()) >= input.amount();
    }

    private void addFeedbackSeedBootstrap(FeedbackSeedBootstrap<K> bootstrap) {
        List<FeedbackSeedBootstrap<K>> seeds = feedbackSeedBootstraps.computeIfAbsent(
                bootstrap.loopPattern(), ignored -> new ArrayList<>());
        if (!seeds.contains(bootstrap)) {
            seeds.add(bootstrap);
        }
        List<FeedbackSeedBootstrap<K>> converters = feedbackSeedConverters.computeIfAbsent(
                bootstrap.converter(), ignored -> new ArrayList<>());
        if (!converters.contains(bootstrap)) {
            converters.add(bootstrap);
        }
    }

    /**
     * Proves the only feedback shape handled inside the ordinary planner: a contracted loop pattern
     * with reusable seed {@code B} produces {@code A}, while an already-kept ordinary pattern converts
     * {@code A} back into {@code B}. This does not admit a general SCC; it merely records the
     * executable one-step bootstrap that the target-first DAG cut would otherwise hide.
     */
    private List<FeedbackSeedBootstrap<K>> directFeedbackSeedBootstraps(
            CraftPattern<K> loopPattern, CraftInput<K> seedInput) {
        return feedbackSeedBootstraps(loopPattern, seedInput,
                patternsByOutput.getOrDefault(seedInput.key(), List.of()));
    }

    private List<FeedbackSeedBootstrap<K>> feedbackSeedBootstraps(
            CraftPattern<K> loopPattern, CraftInput<K> seedInput, List<CraftPattern<K>> converters) {
        if (!seedInput.returned()
                || seedInput.uses() != CraftInput.INFINITE_USES
                || seedInput.reusableStockSource() == null) {
            return List.of();
        }

        List<FeedbackSeedBootstrap<K>> result = new ArrayList<>();
        for (CraftPattern<K> candidate : converters) {
            CraftInput<K> input = feedbackConverterInput(
                    candidate, loopPattern.output(), seedInput.key());
            if (input == null) continue;
            result.add(new FeedbackSeedBootstrap<>(
                    loopPattern, seedInput, candidate, input));
        }
        return result;
    }

    /**
     * Recognizes the same proof when DFS encounters the ordinary {@code A -> B} converter as the
     * back-edge. This is the orientation used by a downstream request such as
     * {@code charged A -> A -> loop(B seed, net A)}.
     */
    private FeedbackSeedBootstrap<K> feedbackSeedBootstrapFromConverter(
            CraftPattern<K> converter, CraftInput<K> converterInput) {
        if (!graph.hasHostFeedbackSeeds()) return null;
        for (CraftPattern<K> loopPattern
                : patternsByOutput.getOrDefault(converterInput.key(), List.of())) {
            for (CraftInput<K> seedInput : loopPattern.inputs()) {
                if (seedInput.key().equals(converter.output())
                        && seedInput.returned()
                        && seedInput.uses() == CraftInput.INFINITE_USES
                        && seedInput.reusableStockSource() != null
                        && feedbackConverterInput(
                                converter, loopPattern.output(), seedInput.key())
                                == converterInput) {
                    return new FeedbackSeedBootstrap<>(
                            loopPattern, seedInput, converter, converterInput);
                }
            }
        }
        return null;
    }

    /**
     * The single loop-state input of a candidate bootstrap converter, or null when the candidate
     * cannot serve as one. Exactly one ordinary input consumes the loop's output state; every other
     * input must be an ordinary material from outside the cycle (e.g. the reaction chamber's water),
     * obtained normally when the bootstrap fires. Byproducts stay excluded so the converter's only
     * effect on the cycle is the state conversion itself.
     */
    private CraftInput<K> feedbackConverterInput(
            CraftPattern<K> candidate, K loopOutput, K seedKey) {
        if (!candidate.byproducts().isEmpty()) return null;
        CraftInput<K> loopInput = null;
        for (CraftInput<K> input : candidate.inputs()) {
            if (input.returned() || input.remainder() != null
                    || input.reusableStockSource() != null) {
                return null;
            }
            if (input.key().equals(loopOutput)) {
                if (loopInput != null) return null;
                loopInput = input;
            } else if (input.key().equals(seedKey)) {
                return null;
            }
        }
        return loopInput;
    }

    /** cap[X] = stock + max recipe-producible (reverse-topo, byproducts ignored = optimistic upper bound). */
    private Map<K, Long> capacityFromOrder(List<K> order, int sizeHint) {
        int n = order.size();
        Map<K, Integer> idMap = orderItemToId;
        boolean primitive = orderItemToIdPrimitive;
        List<CraftPattern<K>>[] byId = orderPatternsById;
        if (idMap != null && byId != null && byId.length == n && orderItems != null) {
            long[] capArr = new long[n];
            if (!feedbackSeedBootstraps.isEmpty()) {
                Arrays.fill(capArr, -1L);
            }
            IndexedLongMap<K> cap = new IndexedLongMap<>(orderItems, idMap, primitive, capArr);
            for (int i = n - 1; i >= 0; i--) {
                PlanningCancellation.check();
                @SuppressWarnings("unchecked")
                K x = (K) orderItems[i];
                long best = 0L;
                List<CraftPattern<K>> patterns = byId[i];
                for (int pIndex = 0, pLen = patterns.size(); pIndex < pLen; pIndex++) {
                    CraftPattern<K> p = patterns.get(pIndex);
                    best = Math.max(best, producibleViaIndexed(p, capArr, idMap, primitive, cap, null));
                    if (Sat.isSaturated(best)) {
                        break;
                    }
                }
                capArr[i] = Sat.add(graph.stock(x), best);
            }
            this.capacityById = capArr;
            return cap;
        }
        Map<K, Long> cap = Maps.newHashMapWithExpectedSize(Math.max(n, sizeHint));
        for (int i = n - 1; i >= 0; i--) {
            PlanningCancellation.check();
            K x = order.get(i);
            long best = 0;
            List<CraftPattern<K>> patterns = patternsByOutput.getOrDefault(x, List.of());
            for (int pIndex = 0; pIndex < patterns.size(); pIndex++) {
                CraftPattern<K> p = patterns.get(pIndex);
                best = Math.max(best, producibleVia(p, cap));
                if (Sat.isSaturated(best)) {
                    break;
                }
            }
            cap.put(x, Sat.add(graph.stock(x), best));
        }
        return cap;
    }

    private long producibleViaIndexed(
            CraftPattern<K> p,
            long[] capArr,
            Map<K, Integer> idMap,
            boolean primitiveIds,
            Map<K, Long> cap,
            Map<CraftPattern<K>, Long> memo) {
        return producibleViaIndexedStatic(
                p, graph, capArr, idMap, primitiveIds, cap, orderPatternsById, patternsByOutput,
                feedbackSeedBootstraps, memo);
    }

    private static <K> long producibleViaIndexedStatic(
            CraftPattern<K> p,
            CraftGraph<K> graph,
            long[] capArr,
            Map<K, Integer> idMap,
            boolean primitiveIds,
            Map<K, Long> cap,
            List<CraftPattern<K>>[] patternsById,
            Map<K, List<CraftPattern<K>>> patternsByOutput,
            Map<CraftPattern<K>, List<FeedbackSeedBootstrap<K>>> bootstrapsByPattern,
            Map<CraftPattern<K>, Long> memo) {
        if (memo != null) {
            Long cached = memo.get(p);
            if (cached != null) {
                return cached;
            }
        }
        long bound = Sat.SAT;
        boolean hasStateful = p.hasStatefulInputs();
        boolean feedbackSeedsBootstrappable = hasStateful
                && canBootstrapAllFeedbackSeedsStatic(graph, bootstrapsByPattern, p, cap);
        List<CraftInput<K>> inputs = p.inputs();
        for (int slot = 0, sLen = inputs.size(); slot < sLen; slot++) {
            CraftInput<K> in = inputs.get(slot);
            long c;
            if (hasStateful && in.reusableStockSource() != null) {
                int inId = lookupId(idMap, primitiveIds, in.key());
                long capVal = inId < 0 ? 0L : Math.max(0L, capArr[inId]);
                c = Sat.add(graph.reusableStock(in.reusableStockSource(), in.key()), capVal);
                if (feedbackSeedsBootstrappable
                        && feedbackSeedBootstrapStatic(graph, bootstrapsByPattern, p, in, cap) != null) {
                    c = Math.max(c, in.amount());
                }
            } else if (hasStateful && isSelfReturnedSeed(p, in)) {
                c = graph.stock(in.key());
                int inId = lookupId(idMap, primitiveIds, in.key());
                List<CraftPattern<K>> alternatives = inId >= 0
                        ? patternsById[inId]
                        : (patternsByOutput != null ? patternsByOutput.getOrDefault(in.key(), List.of()) : List.of());
                for (int a = 0, aLen = alternatives.size(); a < aLen; a++) {
                    CraftPattern<K> alternative = alternatives.get(a);
                    if (alternative == p || hasSelfReturnedSeed(alternative)) continue;
                    c = Sat.add(c, producibleViaIndexedStatic(
                            alternative, graph, capArr, idMap, primitiveIds, cap, patternsById, patternsByOutput,
                            bootstrapsByPattern, memo));
                    if (c >= in.amount()) break;
                }
            } else {
                int inId = lookupId(idMap, primitiveIds, in.key());
                c = inId < 0 ? 0L : Math.max(0L, capArr[inId]);
            }
            bound = Math.min(bound, in.firingsFrom(c));
            if (bound == 0) {
                if (memo != null) {
                    memo.put(p, 0L);
                }
                return 0;
            }
        }
        long result = Sat.mul(bound, p.outputAmount());
        if (memo != null) {
            memo.put(p, result);
        }
        return result;
    }

    private long producibleVia(CraftPattern<K> p, Map<K, Long> cap) {
        return producibleVia(p, cap, null);
    }

    private long producibleVia(
            CraftPattern<K> p,
            Map<K, Long> cap,
            Map<CraftPattern<K>, Long> memo) {
        if (memo != null) {
            Long cached = memo.get(p);
            if (cached != null) {
                return cached;
            }
        }
        long bound = Sat.SAT;
        boolean feedbackSeedsBootstrappable = canBootstrapAllFeedbackSeeds(p, cap);
        List<CraftInput<K>> inputs = p.inputs();
        for (int slot = 0; slot < inputs.size(); slot++) {
            CraftInput<K> in = inputs.get(slot);
            long c;
            if (in.reusableStockSource() != null) {
                c = Sat.add(
                        graph.reusableStock(in.reusableStockSource(), in.key()),
                        cap.getOrDefault(in.key(), 0L));
                if (feedbackSeedsBootstrappable
                        && feedbackSeedBootstrap(p, in, cap) != null) {
                    // One physical output-state token can be converted into the reusable seed. Once
                    // that seed exists it supports every firing, exactly like a host-owned catalyst.
                    c = Math.max(c, in.amount());
                }
            } else if (isSelfReturnedSeed(p, in)) {
                c = graph.stock(in.key());
                for (CraftPattern<K> alternative : patternsByOutput.getOrDefault(in.key(), List.of())) {
                    if (alternative == p || hasSelfReturnedSeed(alternative)) continue;
                    c = Sat.add(c, producibleVia(alternative, cap, memo));
                    if (c >= in.amount()) break;
                }
            } else {
                c = cap.getOrDefault(in.key(), 0L);
            }
            bound = Math.min(bound, in.firingsFrom(c)); // finite-use tools bound by uses·units
            if (bound == 0) {
                if (memo != null) {
                    memo.put(p, 0L);
                }
                return 0;
            }
        }
        long result = Sat.mul(bound, p.outputAmount());
        if (memo != null) {
            memo.put(p, result);
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private void indexCapacityOrder() {
        capacityScoreByPattern.clear();
        if (orderPatternsById != null && orderItems != null) {
            int n = orderPatternsById.length;
            List<CraftPattern<K>>[] capOrderByIdArr = (List<CraftPattern<K>>[]) new List<?>[n];
            Map<K, List<CraftPattern<K>>> orders = new HashMap<>();
            for (int i = 0; i < n; i++) {
                PlanningCancellation.check();
                List<CraftPattern<K>> ps = orderPatternsById[i];
                if (ps.size() < 2) {
                    capOrderByIdArr[i] = ps;
                    continue;
                }
                for (int p = 0, pLen = ps.size(); p < pLen; p++) capacityScore(ps.get(p));
                List<CraftPattern<K>> ordered = List.copyOf(groupedCapacityOrder(
                        ps, this::capacityScore, this::preexistingStockCapacity));
                capOrderByIdArr[i] = ordered;
                orders.put((K) orderItems[i], ordered);
            }
            capacityOrderById = capOrderByIdArr;
            capacityOrderByOutput = java.util.Collections.unmodifiableMap(orders);
            return;
        }
        Map<K, List<CraftPattern<K>>> orders = new HashMap<>();
        for (Map.Entry<K, List<CraftPattern<K>>> entry : patternsByOutput.entrySet()) {
            PlanningCancellation.check();
            // The original list is already the capacity order for zero or one route. Its
            // score remains available lazily from the same immutable capacity snapshot.
            if (entry.getValue().size() < 2) continue;
            List<CraftPattern<K>> ordered = entry.getValue();
            for (int p = 0; p < ordered.size(); p++) capacityScore(ordered.get(p));
            ordered = groupedCapacityOrder(
                    ordered, this::capacityScore, this::preexistingStockCapacity);
            orders.put(entry.getKey(), List.copyOf(ordered));
        }
        capacityOrderByOutput = java.util.Collections.unmodifiableMap(orders);
    }

    private long capacityScore(CraftPattern<K> pattern) {
        Long cached = capacityScoreByPattern.get(pattern);
        if (cached != null) {
            return cached;
        }
        if (capacityById != null && orderItemToId != null) {
            return producibleViaIndexed(pattern, capacityById, orderItemToId, orderItemToIdPrimitive,
                    capacity, capacityScoreByPattern);
        }
        return producibleVia(pattern, capacity, capacityScoreByPattern);
    }

    /** Capacity supplied directly by the immutable inventory snapshot. */
    private long preexistingStockCapacity(CraftPattern<K> pattern) {
        return preexistingStockCapacityStatic(graph, pattern);
    }

    private static <K> long preexistingStockCapacityStatic(CraftGraph<K> graph, CraftPattern<K> pattern) {
        long bound = Sat.SAT;
        List<CraftInput<K>> inputs = pattern.inputs();
        for (int slot = 0, sLen = inputs.size(); slot < sLen; slot++) {
            CraftInput<K> input = inputs.get(slot);
            bound = Math.min(bound, input.firingsFrom(graph.stock(input.key())));
            if (bound == 0) return 0L;
        }
        return Sat.mul(bound, pattern.outputAmount());
    }

    private void indexDirectRawConsumables() {
        directRawConsumablesByPattern = PlannerGraphHelpers.buildDirectRawConsumables(
                orderPatternsById, orderItemToId, orderItemToIdPrimitive, patternsByOutput);
    }

    private List<CraftPattern<K>> capacityOrder(K key) {
        if (orderItemToId != null) {
            int id = lookupId(orderItemToId, orderItemToIdPrimitive, key);
            if (id >= 0) {
                if (capacityOrderByOutput instanceof LazyCapacityOrderMap<K> lazy) {
                    return lazy.orderForId(id);
                }
                if (capacityOrderById != null) {
                    List<CraftPattern<K>> ordered = capacityOrderById[id];
                    if (ordered != null) return ordered;
                }
            }
        }
        return capacityOrderByOutput.getOrDefault(
                key, patternsByOutput.getOrDefault(key, List.of()));
    }

    private boolean canBootstrapAllFeedbackSeeds(
            CraftPattern<K> pattern, Map<K, Long> materialCapacity) {
        return canBootstrapAllFeedbackSeedsStatic(graph, feedbackSeedBootstraps, pattern, materialCapacity);
    }

    private static <K> boolean canBootstrapAllFeedbackSeedsStatic(
            CraftGraph<K> graph,
            Map<CraftPattern<K>, List<FeedbackSeedBootstrap<K>>> bootstrapsByPattern,
            CraftPattern<K> pattern,
            Map<K, Long> materialCapacity) {
        List<FeedbackSeedBootstrap<K>> bootstraps = bootstrapsByPattern.get(pattern);
        if (bootstraps == null || bootstraps.isEmpty()) return false;
        long requiredOutput = 0L;
        long availableOutput = graph.stock(pattern.output());
        Set<Object> countedStorageScopes = new HashSet<>();
        boolean foundSeed = false;
        for (CraftInput<K> seed : pattern.inputs()) {
            FeedbackSeedBootstrap<K> bootstrap =
                    feedbackSeedBootstrapStatic(graph, bootstrapsByPattern, pattern, seed, materialCapacity);
            if (bootstrap == null) continue;
            foundSeed = true;
            long hostAvailable = graph.reusableStock(seed.reusableStockSource(), seed.key());
            long seedShortfall = Math.max(0L, seed.amount() - hostAvailable);
            if (feedbackBootstrapSeedCapacityStatic(graph, bootstrap, materialCapacity) < seedShortfall) {
                return false;
            }
            requiredOutput = Sat.add(
                    requiredOutput, bootstrap.outputUnitsFor(seedShortfall));
            Object storageScope = seed.reusableStockSource().storageScope();
            if (countedStorageScopes.add(storageScope)) {
                availableOutput = Sat.add(
                        availableOutput, graph.reusableStock(storageScope, pattern.output()));
            }
        }
        return foundSeed && availableOutput >= requiredOutput;
    }

    /**
     * Resolves the whole request in a single topological pass (target → leaves). Each item is visited
     * once, its full demand already aggregated, then split across recipes by current remaining
     * capacity. Capacity is reserved with O(1) deduction ({@code need} doubles as the reservation
     * counter), so there is no recompute loop — this is the {@code O(n + E)} clean backbone. If it
     * comes back feasible the plan is exact and contention never bound; otherwise the caller escalates
     * to the bounded search on the contended cone.
     */
    private CraftPlan<K> linearPass(List<K> order, K target, long amount) {
        LinearPassState<K> pass = linearPassState(order, target, amount, Map.of());
        boolean feasible = pass.miss().isEmpty();
        return new CraftPlan<>(true, feasible, pass.fired(), pass.used(), Map.of(), pass.miss(),
                pass.gross(), pass.done(), false);
    }

    /** Everything one aggregation sweep learned; the allocation-repair loop reads it back. */
    private record LinearPassState<K>(
            Map<K, Long> need,
            Map<CraftPattern<K>, Long> fired,
            Map<K, Long> used,
            Map<K, Long> miss,
            Map<K, Long> gross,
            Map<CraftPattern<K>, Long> allocatedUnits,
            int done,
            boolean fixedAllocationFailed) {
    }

    private CraftPlan<K> tryUnitBatchRecovery(List<K> order, K target, long amount) {
        var session = planningSession;
        if (session == null || !session.refineMissing || requiresSeedOrderedPlanning || !cutOutputs.isEmpty()
                || searchBudget.exhausted()
                || !UnitBatchDagRecovery.admits(graph, target, amount, diagnostics.reachableWorkEstimate)) return null;
        return UnitBatchDagRecovery.tryPlan(graph, order, target, amount,
                searchBudget::tryConsume, lowWidthWorkBudget);
    }

    /**
     * Anytime allocation search whose decision variables are ONLY the contended outputs' route
     * allocations. Each iteration is one O(E) aggregation sweep under per-route unit caps; when the
     * sweep is infeasible, the largest raw shortfall is attributed backward through the realized
     * demand flow to the contended route that pulled most of it, that route's cap is tightened by
     * the attributed amount, and the freed demand re-splits across sibling routes on the next sweep.
     * This finds mixed allocations (partially route A, remainder route B) that the all-or-nothing
     * recursive search cannot express, and its cost scales with the number of contended outputs
     * rather than with root-to-leaf path counts. Returns {@code null} when repair gave up — the
     * recursive search then runs unchanged.
     */
    private CraftPlan<K> allocationRepair(
            List<K> order,
            K target,
            long amount,
            Map<CraftPattern<K>, Long> fixedFirings,
            Set<K> fixedItems) {
        int orderSize = order.size();
        PreparedGraph<K> pg = preparedGraph;
        boolean matchOrder = pg != null && pg.itemToId != null && order == pg.order;
        boolean matchReplay = !matchOrder && pg != null && pg.itemToId != null
                && order == pg.byproductSchedule.order();
        if ((matchOrder || matchReplay) && pg.contendedOutputCount == 0) {
            return null;
        }
        boolean hasFixed = !fixedItems.isEmpty();
        int contended = 0;
        if (matchOrder) {
            Object[] itemsArr = pg.orderItems;
            List<CraftPattern<K>>[] patsById = pg.patternsById;
            for (int i = 0; i < orderSize; i++) {
                if (patsById[i].size() < 2) continue;
                if ((!hasFixed || !fixedItems.contains(itemsArr[i]))
                        && pg.isContendedOutputByOrderId(i)) {
                    if (++contended >= 30) break;
                }
            }
        } else if (matchReplay) {
            Object[] itemsArr = pg.replayItems();
            List<CraftPattern<K>>[] patsById = pg.replayPatternsById();
            int[] toOrderId = pg.replayToOrderId();
            for (int i = 0; i < orderSize; i++) {
                if (patsById[i].size() < 2) continue;
                Object key = itemsArr[i];
                if (hasFixed && fixedItems.contains(key)) continue;
                int oid = toOrderId == null ? i : toOrderId[i];
                @SuppressWarnings("unchecked")
                boolean isCont = oid >= 0
                        ? pg.isContendedOutputByOrderId(oid)
                        : isContendedOutput((K) key);
                if (isCont && ++contended >= 30) break;
            }
        } else {
            for (int i = 0; i < orderSize; i++) {
                K output = order.get(i);
                if ((!hasFixed || !fixedItems.contains(output)) && isContendedOutput(output)) {
                    if (++contended >= 30) break;
                }
            }
        }
        if (contended == 0) {
            return null; // nothing to reallocate; the plain pass already had the only answer
        }
        int maxIterations = (int) Math.min(64L, 4L + 2L * contended);
        LinearRepairWorkspace workspace = new LinearRepairWorkspace(
                order, matchOrder, matchReplay, fixedFirings, fixedItems);
        int targetId = lookupId(workspace.itemToId, workspace.itemToIdPrimitive, target);
        if (targetId < 0) {
            return null;
        }
        for (int i = 0; i < maxIterations; i++) {
            PlanningCancellation.check();
            if (!searchBudget.tryConsume()) {
                return null;
            }
            diagnostics.recordDynamicCapacityEvaluation();
            workspace.runSweep(targetId, amount);
            if (workspace.fixedAllocationFailed) {
                return null;
            }
            if (workspace.dirtyMissCount == 0) {
                return workspace.toFeasiblePlan();
            }
            if (!workspace.tightenBlamedRoute()) {
                return null;
            }
        }
        return null;
    }

    /**
     * Reusable sparse-paged workspace for {@link #allocationRepair}, borrowing read-only
     * {@link PreparedGraph} item indices when {@code order} matches and indexing only touched
     * patterns compactly so large graphs with low active-cone density avoid full-graph allocation.
     */
    private final class LinearRepairWorkspace {
        private static final int PAGE_SHIFT = 6;
        private static final int PAGE_SIZE = 1 << PAGE_SHIFT;
        private static final int PAGE_MASK = PAGE_SIZE - 1;

        private final List<K> order;
        private final int itemCount;
        private final int numPages;
        private final Object[] items;
        private final Map<K, Integer> itemToId;
        private final boolean itemToIdPrimitive;
        private final List<CraftPattern<K>>[] patternsByItem;
        private final int[] toOrderId;
        private final long[] capByOrderId;
        private final boolean hasFixed;
        private final Set<K> fixedItems;
        private final Map<CraftPattern<K>, Long> fixedFirings;
        private final boolean hasBootstrapReserves;

        // Lazy per-item stock cache (64 items/page, -1L = uncached).
        private final long[][] stockPages;

        // Compact on-demand pattern tables (only patterns actually touched during repair).
        private int activePatternCount;
        private CraftPattern<K>[] allPatterns;
        private int[] patternOutId;
        private boolean[] patContended;
        private final IdentityHashMap<CraftPattern<K>, Integer> patternToId;
        private int[][] patInIds;
        private int[][] patBpIds;
        private long[] fired;
        private long[] allocatedUnits;
        private boolean[] patDirty;
        private long[] caps;
        private boolean[] ineffective;
        private int[] dirtyPats;
        private int dirtyPatCount;
        private int currentAllocItemId = -1;
        private CapacityRouteOrder<K> repairRouteOrder;

        // Per-sweep sparse paged item arrays, cleared in O(dirty) between iterations.
        private final long[][] needPages;
        private long[][] bpPages;
        private final long[][] usedPages;
        private long[][] missPages;
        private final long[][] grossPages;
        private long[][] returnedSeedReservePages;
        private final long[] itemDirtyBits;
        private int[] dirtyItems;
        private int dirtyItemCount;
        private int[] dirtyMiss = new int[16];
        private int dirtyMissCount;
        private Map<K, Long> extraNeed;

        // Reusable sparse CSR consumer graph and paged blame buffers for tightenBlamedRoute.
        private int[][] consDegPages;
        private int[][] consHeadPages;
        private int[][] consPosPages;
        private long[] consItemDirtyBits;
        private int[] dirtyConsItems;
        private int[] consPat = new int[64];
        private long[] consUnits = new long[64];
        private double[][] blamePages;
        private boolean[] blamePageDirty;
        private int[] dirtyBlamePages = new int[16];
        private int dirtyBlamePageCount;

        private int done;
        private boolean fixedAllocationFailed;
        private LazyDiagnosticUnitCosts diagnosticUnitCosts;

        @SuppressWarnings("unchecked")
        private LinearRepairWorkspace(
                List<K> order,
                boolean matchOrder,
                boolean matchReplay,
                Map<CraftPattern<K>, Long> fixedFirings,
                Set<K> fixedItems) {
            this.order = order;
            this.fixedFirings = fixedFirings;
            this.fixedItems = fixedItems;
            this.hasFixed = !fixedItems.isEmpty();
            this.hasBootstrapReserves = !linearContainerBootstrapReserves.isEmpty();

            if (matchOrder) {
                PreparedGraph<K> pg = preparedGraph;
                this.items = pg.orderItems;
                this.itemToId = pg.itemToId;
                this.itemToIdPrimitive = pg.itemToIdPrimitive;
                this.patternsByItem = pg.patternsById;
                this.toOrderId = null;
                this.capByOrderId = pg.capacityById;
                this.itemCount = this.items.length;
            } else if (matchReplay) {
                PreparedGraph<K> pg = preparedGraph;
                this.items = pg.replayItems();
                this.itemToId = pg.replayItemToId();
                this.itemToIdPrimitive = pg.replayItemToIdPrimitive();
                this.patternsByItem = pg.replayPatternsById();
                this.toOrderId = pg.replayToOrderId();
                this.capByOrderId = pg.capacityById;
                this.itemCount = this.items.length;
            } else {
                int n = order.size();
                this.itemCount = n;
                this.items = new Object[n];
                this.itemToIdPrimitive = n > PrimitiveMapOps.LARGE_THRESHOLD;
                this.itemToId = this.itemToIdPrimitive ? PrimitiveMapOps.newKeyIdMap(n) : Maps.newHashMapWithExpectedSize(n);
                this.patternsByItem = (List<CraftPattern<K>>[]) new List<?>[n];
                for (int i = 0; i < n; i++) {
                    K key = order.get(i);
                    this.items[i] = key;
                    if (this.itemToIdPrimitive) PrimitiveMapOps.putKeyId(this.itemToId, key, i);
                    else this.itemToId.put(key, i);
                    this.patternsByItem[i] = patternsByOutput.getOrDefault(key, List.of());
                }
                this.toOrderId = null;
                this.capByOrderId = null;
            }

            this.numPages = (this.itemCount + PAGE_MASK) >>> PAGE_SHIFT;
            this.stockPages = new long[numPages][];
            this.needPages = new long[numPages][];
            this.usedPages = new long[numPages][];
            this.grossPages = new long[numPages][];
            this.itemDirtyBits = new long[numPages];

            int initItems = Math.min(256, Math.max(64, this.itemCount));
            this.dirtyItems = new int[initItems];
            this.dirtyConsItems = new int[initItems];
            int initPats = Math.min(256, Math.max(64, this.itemCount));
            this.allPatterns = (CraftPattern<K>[]) new CraftPattern<?>[initPats];
            this.patternOutId = new int[initPats];
            this.patContended = new boolean[initPats];
            this.patternToId = new IdentityHashMap<>(initPats);
            this.patInIds = new int[initPats][];
            this.patBpIds = new int[initPats][];
            this.fired = new long[initPats];
            this.allocatedUnits = new long[initPats];
            this.patDirty = new boolean[initPats];
            this.dirtyPats = new int[initPats];
            this.caps = new long[initPats];
            Arrays.fill(this.caps, -1L);
            this.ineffective = new boolean[initPats];
        }

        private void growPatternArrays() {
            int oldLen = allPatterns.length;
            int newLen = oldLen << 1;
            allPatterns = Arrays.copyOf(allPatterns, newLen);
            patternOutId = Arrays.copyOf(patternOutId, newLen);
            patContended = Arrays.copyOf(patContended, newLen);
            patInIds = Arrays.copyOf(patInIds, newLen);
            patBpIds = Arrays.copyOf(patBpIds, newLen);
            fired = Arrays.copyOf(fired, newLen);
            allocatedUnits = Arrays.copyOf(allocatedUnits, newLen);
            patDirty = Arrays.copyOf(patDirty, newLen);
            caps = Arrays.copyOf(caps, newLen);
            Arrays.fill(caps, oldLen, newLen, -1L);
            ineffective = Arrays.copyOf(ineffective, newLen);
        }

        private int ensurePatternId(CraftPattern<K> r, int outId) {
            Integer existing = patternToId.get(r);
            if (existing != null) return existing.intValue();
            int pid = activePatternCount++;
            if (pid == allPatterns.length) growPatternArrays();
            allPatterns[pid] = r;
            patternOutId[pid] = outId;
            patContended[pid] = isContendedItem(outId);
            patternToId.put(r, pid);
            return pid;
        }

        @SuppressWarnings("unchecked")
        private long stockOf(int id) {
            int pIdx = id >>> PAGE_SHIFT;
            int off = id & PAGE_MASK;
            long[] page = stockPages[pIdx];
            if (page == null) {
                page = new long[PAGE_SIZE];
                Arrays.fill(page, -1L);
                stockPages[pIdx] = page;
            }
            long v = page[off];
            if (v < 0L) {
                v = graph.stock((K) items[id]);
                page[off] = v;
            }
            return v;
        }

        @SuppressWarnings("unchecked")
        private long capOf(int id) {
            if (capByOrderId != null) {
                int oid = toOrderId == null ? id : toOrderId[id];
                if (oid >= 0) return capByOrderId[oid];
            }
            return capacity.getOrDefault((K) items[id], 0L);
        }

        @SuppressWarnings("unchecked")
        private boolean isContendedItem(int id) {
            if (hasFixed && fixedItems.contains(items[id])) return false;
            if (patternsByItem[id].size() < 2) return false;
            if (capByOrderId != null) {
                int oid = toOrderId == null ? id : toOrderId[id];
                if (oid >= 0) return preparedGraph.isContendedOutputByOrderId(oid);
            }
            return isContendedOutput((K) items[id]);
        }

        private long getNeed(int id) {
            long[] page = needPages[id >>> PAGE_SHIFT];
            return page == null ? 0L : page[id & PAGE_MASK];
        }

        private void markItemDirty(int id) {
            int pIdx = id >>> PAGE_SHIFT;
            long bit = 1L << (id & PAGE_MASK);
            if ((itemDirtyBits[pIdx] & bit) == 0L) {
                itemDirtyBits[pIdx] |= bit;
                if (dirtyItemCount == dirtyItems.length) {
                    dirtyItems = Arrays.copyOf(dirtyItems, dirtyItemCount << 1);
                }
                dirtyItems[dirtyItemCount++] = id;
            }
        }

        private void markPatDirty(int pid) {
            if (!patDirty[pid]) {
                patDirty[pid] = true;
                if (dirtyPatCount == dirtyPats.length) {
                    dirtyPats = Arrays.copyOf(dirtyPats, dirtyPatCount << 1);
                }
                dirtyPats[dirtyPatCount++] = pid;
            }
        }

        private void resetSweep() {
            for (int i = 0; i < dirtyItemCount; i++) {
                int id = dirtyItems[i];
                int pIdx = id >>> PAGE_SHIFT;
                int off = id & PAGE_MASK;
                long[] p;
                if ((p = needPages[pIdx]) != null) p[off] = 0L;
                if (bpPages != null && (p = bpPages[pIdx]) != null) p[off] = 0L;
                if ((p = usedPages[pIdx]) != null) p[off] = 0L;
                if (missPages != null && (p = missPages[pIdx]) != null) p[off] = 0L;
                if ((p = grossPages[pIdx]) != null) p[off] = 0L;
                if (returnedSeedReservePages != null && (p = returnedSeedReservePages[pIdx]) != null) {
                    p[off] = 0L;
                }
                itemDirtyBits[pIdx] &= ~(1L << off);
            }
            dirtyItemCount = 0;
            dirtyMissCount = 0;
            if (extraNeed != null) extraNeed.clear();
            for (int i = 0; i < dirtyPatCount; i++) {
                int pid = dirtyPats[i];
                fired[pid] = 0L;
                allocatedUnits[pid] = 0L;
                patDirty[pid] = false;
            }
            dirtyPatCount = 0;
            done = 0;
            fixedAllocationFailed = false;
            diagnosticUnitCosts = null;
        }

        private void addNeed(int id, K key, long amt) {
            if (amt <= 0L) return;
            if (id >= 0) {
                markItemDirty(id);
                int pIdx = id >>> PAGE_SHIFT;
                long[] page = needPages[pIdx];
                if (page == null) {
                    page = new long[PAGE_SIZE];
                    needPages[pIdx] = page;
                }
                int off = id & PAGE_MASK;
                page[off] = Sat.add(page[off], amt);
            } else {
                if (extraNeed == null) extraNeed = new HashMap<>();
                extraNeed.merge(key, amt, Sat::add);
            }
        }

        private void addBp(int id, long amt) {
            if (amt <= 0L || id < 0) return;
            markItemDirty(id);
            if (bpPages == null) bpPages = new long[numPages][];
            int pIdx = id >>> PAGE_SHIFT;
            long[] page = bpPages[pIdx];
            if (page == null) {
                page = new long[PAGE_SIZE];
                bpPages[pIdx] = page;
            }
            int off = id & PAGE_MASK;
            page[off] = Sat.add(page[off], amt);
        }

        private void addMiss(int id, long amt) {
            if (amt <= 0L) return;
            markItemDirty(id);
            if (missPages == null) missPages = new long[numPages][];
            int pIdx = id >>> PAGE_SHIFT;
            long[] page = missPages[pIdx];
            if (page == null) {
                page = new long[PAGE_SIZE];
                missPages[pIdx] = page;
            }
            int off = id & PAGE_MASK;
            if (page[off] == 0L) {
                if (dirtyMissCount == dirtyMiss.length) {
                    dirtyMiss = Arrays.copyOf(dirtyMiss, dirtyMissCount << 1);
                }
                dirtyMiss[dirtyMissCount++] = id;
            }
            page[off] = Sat.add(page[off], amt);
        }

        @SuppressWarnings("unchecked")
        private void runSweep(int targetId, long amount) {
            resetSweep();
            addNeed(targetId, null, amount);

            for (int pIdx = 0; pIdx < numPages; pIdx++) {
                PlanningCancellation.check();
                long[] needPage = needPages[pIdx];
                if (needPage == null) continue;
                int base = pIdx << PAGE_SHIFT;
                int limit = Math.min(PAGE_SIZE, itemCount - base);
                for (int o = 0; o < limit; o++) {
                    long d = needPage[o];
                    if (d <= 0L) continue;
                    PlanningCancellation.check();
                    int i = base + o;
                    done++;
                    long[] grossPage = grossPages[pIdx];
                    if (grossPage == null) {
                        grossPage = new long[PAGE_SIZE];
                        grossPages[pIdx] = grossPage;
                    }
                    grossPage[o] = d;
                    K x = (K) items[i];
                    List<CraftPattern<K>> ps = patternsByItem[i];
                    boolean fixed = hasFixed && fixedItems.contains(x);
                    long reservedProduction = fixed
                            ? minimumPrimaryAllocationByPatterns(ps, fixedFirings) : 0L;
                    if (bpPages != null) {
                        long[] bpPage = bpPages[pIdx];
                        if (bpPage != null) {
                            long bpAvail = bpPage[o];
                            long fromBp = Math.min(Math.max(0L, d - reservedProduction), bpAvail);
                            if (fromBp > 0L) {
                                bpPage[o] = bpAvail - fromBp;
                                d -= fromBp;
                            }
                        }
                    }
                    long fromStock = Math.min(Math.max(0L, d - reservedProduction), stockOf(i));
                    if (fromStock > 0L) {
                        long[] usedPage = usedPages[pIdx];
                        if (usedPage == null) {
                            usedPage = new long[PAGE_SIZE];
                            usedPages[pIdx] = usedPage;
                        }
                        usedPage[o] = Sat.add(usedPage[o], fromStock);
                        d -= fromStock;
                    }
                    if (d <= 0L) continue;

                    if (fixed) {
                        long unmet = allocateFixed(i, d, ps);
                        if (unmet > 0L) {
                            addMiss(i, unmet);
                            fixedAllocationFailed = true;
                        }
                        continue;
                    }
                    if (ps.isEmpty()) {
                        addMiss(i, d);
                        continue;
                    }
                    allocate(i, d, ps);
                }
            }
        }

        private long allocateFixed(int itemId, long demand, List<CraftPattern<K>> patterns) {
            List<FixedPatternAllocation<K>> selected =
                    fixedPatternAllocations(demand, patterns, fixedFirings);
            if (selected.isEmpty()) return demand;
            for (int i = 0, n = selected.size(); i < n; i++) {
                FixedPatternAllocation<K> allocation = selected.get(i);
                int pid = ensurePatternId(allocation.pattern(), itemId);
                markPatDirty(pid);
                allocatedUnits[pid] = Sat.add(allocatedUnits[pid], allocation.allocated);
                fire(itemId, pid, allocation.times(), allocation.allocated);
            }
            return 0L;
        }

        private void allocate(int itemId, long demand, List<CraftPattern<K>> patterns) {
            currentAllocItemId = itemId;
            List<CraftPattern<K>> ordered = patterns.size() < 2
                    ? patterns : CapacityRouteOrder.smallOrder(patterns, this::capRemainingViaPattern);
            if (ordered == null) {
                if (repairRouteOrder == null) repairRouteOrder = new CapacityRouteOrder<>();
                ordered = repairRouteOrder.repairOrder(
                        patterns, this::capRemainingViaPattern, this::stockRemainingViaPattern);
            }
            long missing = allocateOrdered(itemId, demand, ordered);
            if (missing > 0L) allocateDiagnosticRoute(itemId, missing, ordered);
        }

        private long allocateOrdered(int itemId, long d, List<CraftPattern<K>> ordered) {
            for (int i = 0, n = ordered.size(); i < n; i++) {
                if (d <= 0L) break;
                CraftPattern<K> r = ordered.get(i);
                int pid = ensurePatternId(r, itemId);
                long p = capRemainingViaPid(pid);
                long cap = caps[pid];
                if (cap >= 0L) {
                    p = Math.min(p, Math.max(0L, cap - allocatedUnits[pid]));
                }
                if (p <= 0L) continue;
                long make = Math.min(d, p);
                long t = Sat.ceilDiv(make, r.outputAmount());
                long consumed = Math.min(d, Sat.mul(t, r.outputAmount()));
                markPatDirty(pid);
                allocatedUnits[pid] = Sat.add(allocatedUnits[pid], consumed);
                fire(itemId, pid, t, consumed);
                d -= consumed;
            }
            return d;
        }

        private void allocateDiagnosticRoute(int itemId, long demand, List<CraftPattern<K>> ordered) {
            if (diagnosticUnitCosts == null) diagnosticUnitCosts = new LazyDiagnosticUnitCosts(order);
            int oid = capByOrderId == null ? -1 : (toOrderId == null ? itemId : toOrderId[itemId]);
            CraftPattern<K> route = oid >= 0 && preparedGraph != null
                    ? diagnosticRouteForOrderId(oid, demand, ordered, diagnosticUnitCosts)
                    : diagnosticRoute(demand, ordered, diagnosticUnitCosts);
            int pid = ensurePatternId(route, itemId);
            long runs = Sat.ceilDiv(demand, route.outputAmount());
            markPatDirty(pid);
            allocatedUnits[pid] = Sat.add(allocatedUnits[pid], demand);
            fire(itemId, pid, runs, demand);
        }

        private int[] ensurePatInIds(int pid) {
            int[] inIds = patInIds[pid];
            if (inIds == null) {
                var inputs = allPatterns[pid].inputs();
                int inLen = inputs.size();
                inIds = new int[inLen];
                for (int s = 0; s < inLen; s++) {
                    inIds[s] = lookupId(itemToId, itemToIdPrimitive, inputs.get(s).key());
                }
                patInIds[pid] = inIds;
            }
            return inIds;
        }

        private int[] ensurePatBpIds(int pid) {
            int[] bpIds = patBpIds[pid];
            if (bpIds == null) {
                CraftPattern<K> r = allPatterns[pid];
                var byproducts = r.byproducts();
                int bpLen = byproducts.size();
                if (bpLen == 0) return null;
                bpIds = new int[bpLen];
                for (int b = 0; b < bpLen; b++) {
                    K bpKey = byproducts.get(b).key();
                    if (mayReuseByproduct(r, bpKey)) {
                        bpIds[b] = lookupId(itemToId, itemToIdPrimitive, bpKey);
                    } else {
                        bpIds[b] = -2; // suppressed
                    }
                }
                patBpIds[pid] = bpIds;
            }
            return bpIds;
        }

        private void fire(int outId, int pid, long t, long consumedOwn) {
            CraftPattern<K> r = allPatterns[pid];
            long previousFirings = fired[pid];
            markPatDirty(pid);
            fired[pid] = Sat.add(previousFirings, t);

            var inputs = r.inputs();
            int[] inIds = ensurePatInIds(pid);
            boolean hasStateful = r.hasStatefulInputs();
            for (int s = 0, sLen = inIds.length; s < sLen; s++) {
                CraftInput<K> in = inputs.get(s);
                long amt = in.unitsFor(t);
                int inId = inIds[s];
                if (hasStateful
                        && in.returned()
                        && in.uses() == CraftInput.INFINITE_USES
                        && in.reusableStockSource() == null) {
                    if (inId >= 0) {
                        if (returnedSeedReservePages == null) {
                            returnedSeedReservePages = new long[numPages][];
                        }
                        int rPageIdx = inId >>> PAGE_SHIFT;
                        long[] rPage = returnedSeedReservePages[rPageIdx];
                        if (rPage == null) {
                            rPage = new long[PAGE_SIZE];
                            returnedSeedReservePages[rPageIdx] = rPage;
                        }
                        int rOff = inId & PAGE_MASK;
                        long prevReserve = rPage[rOff];
                        if (amt > prevReserve) {
                            addNeed(inId, in.key(), amt - prevReserve);
                            rPage[rOff] = amt;
                        }
                    } else {
                        addNeed(-1, in.key(), amt);
                    }
                } else {
                    addNeed(inId, in.key(), amt);
                }
            }

            if (!r.byproducts().isEmpty()) {
                int[] bpIds = ensurePatBpIds(pid);
                Map<K, Long> bootstrapReserves = hasBootstrapReserves
                        ? linearContainerBootstrapReserves.getOrDefault(r, Map.of()) : Map.of();
                if (!bootstrapReserves.isEmpty()) {
                    bootstrapReserveScratch.clear();
                    bootstrapReserveScratch.putAll(bootstrapReserves);
                    bootstrapReserves = bootstrapReserveScratch;
                    bootstrapReserves.replaceAll((key, reserve) -> Math.max(
                            0L, reserve - Math.min(
                                    reserve, Sat.mul(byproductAmount(r, key), previousFirings))));
                }
                var byproducts = r.byproducts();
                for (int b = 0, bLen = bpIds.length; b < bLen; b++) {
                    int bpId = bpIds[b];
                    if (bpId == -2) continue; // suppressed
                    CraftOutput<K> out = byproducts.get(b);
                    long produced = Sat.mul(out.amount(), t);
                    long withheld = bootstrapReserves.isEmpty() ? 0L
                            : Math.min(produced, bootstrapReserves.getOrDefault(out.key(), 0L));
                    if (withheld > 0L) {
                        bootstrapReserves.put(out.key(), bootstrapReserves.get(out.key()) - withheld);
                    }
                    if (produced > withheld && bpId >= 0) {
                        addBp(bpId, produced - withheld);
                    }
                }
            }

            long surplus = Sat.mul(t, r.outputAmount()) - consumedOwn;
            if (surplus > 0L) {
                addBp(outId, surplus);
            }
        }

        private long capRemainingViaPattern(CraftPattern<K> pattern) {
            return capRemainingViaPid(ensurePatternId(pattern, currentAllocItemId));
        }

        private long capRemainingViaPid(int pid) {
            CraftPattern<K> r = allPatterns[pid];
            long bound = Sat.SAT;
            var inputs = r.inputs();
            int[] inIds = ensurePatInIds(pid);
            for (int s = 0, sLen = inIds.length; s < sLen; s++) {
                CraftInput<K> in = inputs.get(s);
                int inId = inIds[s];
                long cr;
                if (inId >= 0) {
                    cr = Math.max(0L, capOf(inId) - getNeed(inId));
                } else {
                    long extra = extraNeed == null ? 0L : extraNeed.getOrDefault(in.key(), 0L);
                    cr = Math.max(0L, capacity.getOrDefault(in.key(), 0L) - extra);
                }
                bound = Math.min(bound, in.firingsFrom(cr));
                if (bound == 0L) return 0L;
            }
            return Sat.mul(bound, r.outputAmount());
        }

        private long stockRemainingViaPattern(CraftPattern<K> pattern) {
            int pid = ensurePatternId(pattern, currentAllocItemId);
            long bound = Sat.SAT;
            var inputs = pattern.inputs();
            int[] inIds = ensurePatInIds(pid);
            for (int s = 0, sLen = inIds.length; s < sLen; s++) {
                CraftInput<K> in = inputs.get(s);
                int inId = inIds[s];
                long remaining;
                if (inId >= 0) {
                    remaining = Math.max(0L, stockOf(inId) - getNeed(inId));
                } else {
                    long extra = extraNeed == null ? 0L : extraNeed.getOrDefault(in.key(), 0L);
                    remaining = Math.max(0L, graph.stock(in.key()) - extra);
                }
                bound = Math.min(bound, in.firingsFrom(remaining));
                if (bound == 0L) return 0L;
            }
            return Sat.mul(bound, pattern.outputAmount());
        }

        private void ensureBlameTables() {
            if (consDegPages == null) {
                consDegPages = new int[numPages][];
                consHeadPages = new int[numPages][];
                consPosPages = new int[numPages][];
                consItemDirtyBits = new long[numPages];
                blamePages = new double[numPages][];
                blamePageDirty = new boolean[numPages];
            }
        }

        private void addBlame(int id, double share) {
            int pIdx = id >>> PAGE_SHIFT;
            double[] page = blamePages[pIdx];
            if (page == null) {
                page = new double[PAGE_SIZE];
                blamePages[pIdx] = page;
            }
            if (!blamePageDirty[pIdx]) {
                blamePageDirty[pIdx] = true;
                if (dirtyBlamePageCount == dirtyBlamePages.length) {
                    dirtyBlamePages = Arrays.copyOf(dirtyBlamePages, dirtyBlamePageCount << 1);
                }
                dirtyBlamePages[dirtyBlamePageCount++] = pIdx;
            }
            page[id & PAGE_MASK] += share;
        }

        private boolean tightenBlamedRoute() {
            int shortLeaf = -1;
            long shortfall = 0L;
            for (int i = 0; i < dirtyMissCount; i++) {
                int id = dirtyMiss[i];
                long m = missPages[id >>> PAGE_SHIFT][id & PAGE_MASK];
                if (m > shortfall) {
                    shortLeaf = id;
                    shortfall = m;
                }
            }
            if (shortLeaf < 0) return false;

            ensureBlameTables();

            // Build sparse CSR consumers only for items actually demanded by fired patterns this sweep.
            int dirtyConsCount = 0;
            int totalEdges = 0;
            for (int i = 0; i < dirtyPatCount; i++) {
                int pid = dirtyPats[i];
                long times = fired[pid];
                if (times <= 0L) continue;
                var inputs = allPatterns[pid].inputs();
                int[] inIds = patInIds[pid];
                for (int s = 0, sLen = inIds.length; s < sLen; s++) {
                    int inId = inIds[s];
                    if (inId < 0) continue;
                    long units = inputs.get(s).unitsFor(times);
                    if (units > 0L) {
                        int pIdx = inId >>> PAGE_SHIFT;
                        int off = inId & PAGE_MASK;
                        long bit = 1L << off;
                        if ((consItemDirtyBits[pIdx] & bit) == 0L) {
                            consItemDirtyBits[pIdx] |= bit;
                            if (dirtyConsCount == dirtyConsItems.length) {
                                dirtyConsItems = Arrays.copyOf(dirtyConsItems, dirtyConsCount << 1);
                            }
                            dirtyConsItems[dirtyConsCount++] = inId;
                        }
                        int[] degPage = consDegPages[pIdx];
                        if (degPage == null) {
                            degPage = new int[PAGE_SIZE];
                            consDegPages[pIdx] = degPage;
                            consHeadPages[pIdx] = new int[PAGE_SIZE];
                            consPosPages[pIdx] = new int[PAGE_SIZE];
                        }
                        degPage[off]++;
                        totalEdges++;
                    }
                }
            }
            if (totalEdges == 0) return false;
            if (consPat.length < totalEdges) {
                int newCap = Math.max(totalEdges, consPat.length << 1);
                consPat = new int[newCap];
                consUnits = new long[newCap];
            }
            int offset = 0;
            for (int i = 0; i < dirtyConsCount; i++) {
                int id = dirtyConsItems[i];
                int pIdx = id >>> PAGE_SHIFT;
                int off = id & PAGE_MASK;
                consHeadPages[pIdx][off] = offset;
                consPosPages[pIdx][off] = offset;
                offset += consDegPages[pIdx][off];
            }
            for (int i = 0; i < dirtyPatCount; i++) {
                int pid = dirtyPats[i];
                long times = fired[pid];
                if (times <= 0L) continue;
                var inputs = allPatterns[pid].inputs();
                int[] inIds = patInIds[pid];
                for (int s = 0, sLen = inIds.length; s < sLen; s++) {
                    int inId = inIds[s];
                    if (inId < 0) continue;
                    long units = inputs.get(s).unitsFor(times);
                    if (units > 0L) {
                        int pos = consPosPages[inId >>> PAGE_SHIFT][inId & PAGE_MASK]++;
                        consPat[pos] = pid;
                        consUnits[pos] = units;
                    }
                }
            }

            // Propagate blame once backward across reverse topological order, skipping empty pages.
            addBlame(shortLeaf, (double) shortfall);
            for (int pIdx = numPages - 1; pIdx >= 0; pIdx--) {
                if (!blamePageDirty[pIdx]) continue;
                int[] degPage = consDegPages[pIdx];
                if (degPage == null) continue;
                long[] needPage = needPages[pIdx];
                if (needPage == null) continue;
                double[] blamePage = blamePages[pIdx];
                int[] headPage = consHeadPages[pIdx];
                int base = pIdx << PAGE_SHIFT;
                int limit = Math.min(PAGE_SIZE, itemCount - base);
                for (int o = limit - 1; o >= 0; o--) {
                    double blame = blamePage[o];
                    if (blame <= 0.0) continue;
                    long demand = needPage[o];
                    if (demand <= 0L) continue;
                    int deg = degPage[o];
                    if (deg == 0) continue;
                    double invDemand = blame / (double) demand;
                    for (int e = headPage[o], end = e + deg; e < end; e++) {
                        double share = invDemand * (double) consUnits[e];
                        if (share <= 0.0) continue;
                        addBlame(patternOutId[consPat[e]], share);
                    }
                }
            }

            // Pick the highest-blame eligible contended route; if its cap does not tighten,
            // mark ineffective and select the next candidate without rebuilding consumers/blame.
            long leafDemand = getNeed(shortLeaf);
            boolean result = false;
            while (true) {
                int blamedPid = -1;
                double blamedShare = 0.0;
                for (int pIdx = numPages - 1; pIdx >= 0; pIdx--) {
                    if (!blamePageDirty[pIdx]) continue;
                    int[] degPage = consDegPages[pIdx];
                    if (degPage == null) continue;
                    long[] needPage = needPages[pIdx];
                    if (needPage == null) continue;
                    double[] blamePage = blamePages[pIdx];
                    int[] headPage = consHeadPages[pIdx];
                    int base = pIdx << PAGE_SHIFT;
                    int limit = Math.min(PAGE_SIZE, itemCount - base);
                    for (int o = limit - 1; o >= 0; o--) {
                        double blame = blamePage[o];
                        if (blame <= 0.0) continue;
                        long demand = needPage[o];
                        if (demand <= 0L) continue;
                        int deg = degPage[o];
                        if (deg == 0) continue;
                        double invDemand = blame / (double) demand;
                        for (int e = headPage[o], end = e + deg; e < end; e++) {
                            int pid = consPat[e];
                            if (!patContended[pid] || ineffective[pid]) continue;
                            double share = invDemand * (double) consUnits[e];
                            if (share > blamedShare) {
                                blamedPid = pid;
                                blamedShare = share;
                            }
                        }
                    }
                }
                if (blamedPid < 0) {
                    result = false;
                    break;
                }
                long allocated = allocatedUnits[blamedPid];
                double contribution = blamedShare / (double) shortfall * (double) leafDemand;
                long delta = contribution <= 0.0
                        ? allocated
                        : (long) Math.ceil((double) shortfall * (double) allocated / contribution);
                long newCap = Math.max(0L, allocated - Math.max(1L, delta));
                long existing = caps[blamedPid];
                if (existing >= 0L && existing <= newCap) {
                    ineffective[blamedPid] = true;
                    continue;
                }
                caps[blamedPid] = newCap;
                result = true;
                break;
            }

            for (int i = 0; i < dirtyConsCount; i++) {
                int id = dirtyConsItems[i];
                int pIdx = id >>> PAGE_SHIFT;
                int off = id & PAGE_MASK;
                consDegPages[pIdx][off] = 0;
                consItemDirtyBits[pIdx] &= ~(1L << off);
            }
            for (int i = 0; i < dirtyBlamePageCount; i++) {
                int pIdx = dirtyBlamePages[i];
                Arrays.fill(blamePages[pIdx], 0.0);
                blamePageDirty[pIdx] = false;
            }
            dirtyBlamePageCount = 0;
            return result;
        }

        @SuppressWarnings("unchecked")
        private CraftPlan<K> toFeasiblePlan() {
            Map<CraftPattern<K>, Long> firedMap = new IdentityHashMap<>(dirtyPatCount);
            for (int i = 0; i < dirtyPatCount; i++) {
                int pid = dirtyPats[i];
                if (fired[pid] > 0L) firedMap.put(allPatterns[pid], fired[pid]);
            }
            Map<K, Long> usedMap = Maps.newHashMapWithExpectedSize(dirtyItemCount);
            Map<K, Long> grossMap = Maps.newHashMapWithExpectedSize(dirtyItemCount);
            for (int i = 0; i < dirtyItemCount; i++) {
                int id = dirtyItems[i];
                int pIdx = id >>> PAGE_SHIFT;
                int off = id & PAGE_MASK;
                K key = (K) items[id];
                long[] usedPage = usedPages[pIdx];
                if (usedPage != null && usedPage[off] > 0L) usedMap.put(key, usedPage[off]);
                long[] grossPage = grossPages[pIdx];
                if (grossPage != null && grossPage[off] > 0L) grossMap.put(key, grossPage[off]);
            }
            return new CraftPlan<>(true, true, firedMap, usedMap, Map.of(), Map.of(),
                    grossMap, done, false);
        }
    }

    private boolean isContendedOutput(K output) {
        if (preparedGraph != null && orderItemToId != null) {
            int id = lookupId(orderItemToId, orderItemToIdPrimitive, output);
            if (id >= 0) return preparedGraph.isContendedOutputByOrderId(id);
        }
        List<CraftPattern<K>> ps = patternsByOutput.getOrDefault(output, List.of());
        if (ps.size() < 2) return false;
        var footprints = preparedGraph.materialFootprints();
        if (footprints.isEmpty()) return true;
        Integer first = footprints.get(ps.get(0));
        if (first == null) return true;
        for (int i = 1, size = ps.size(); i < size; i++) {
            Integer fp = footprints.get(ps.get(i));
            if (fp == null || !first.equals(fp)) return true;
        }
        return false;
    }

    private boolean isContendedOutputByOrderId(int orderId, K output) {
        if (preparedGraph != null && orderId >= 0) {
            return preparedGraph.isContendedOutputByOrderId(orderId);
        }
        return isContendedOutput(output);
    }

    /**
     * Discovers independent ordinary-material conflict components in one topological sweep. A
     * reusable byproduct is another positive coefficient on its concrete item row: it joins decision
     * cones that can exchange that supply, but surplus never creates a demand of its own. Stateful
     * patterns disqualify only their local component; an unrelated byproduct or container no longer
     * disables exact solving for the whole AE2 network.
     */
    private LowWidthAnalysis<K> analyzeLowWidthComponents(
            ByproductSchedule<K> byproductSchedule,
            K target,
            long amount,
            Map<CraftPattern<K>, Long> baselineFirings) {
        return analyzeLowWidthComponents(byproductSchedule, target, amount, baselineFirings, -1);
    }

    @SuppressWarnings("unchecked")
    private LowWidthAnalysis<K> analyzeLowWidthComponents(
            ByproductSchedule<K> byproductSchedule, K target, long amount,
            Map<CraftPattern<K>, Long> baselineFirings, int coupledComponents) {
        if (preparedGraph.contendedOutputCount < 1 && !byproductSchedule.hasRelevantByproducts()
                && !requiresSeedOrderedPlanning) {
            return null;
        }

        List<K> analysisOrder = byproductSchedule.order();
        int orderSize = analysisOrder.size();
        boolean reusePrepared = preparedGraph != null
                && analysisOrder == preparedGraph.byproductSchedule.order()
                && preparedGraph.itemToId != null;
        Map<K, Integer> itemIdMap;
        boolean primitiveIds;
        List<CraftPattern<K>>[] replayPatterns = null;
        int[] replayToOrder = null;
        if (reusePrepared) {
            itemIdMap = preparedGraph.replayItemToId();
            primitiveIds = preparedGraph.replayItemToIdPrimitive();
            replayPatterns = preparedGraph.replayPatternsById();
            replayToOrder = preparedGraph.replayToOrderId();
            LowWidthTemplate<K> cachedTemplate = coupledComponents < 0
                    ? preparedGraph.coupledLowWidthTemplate
                    : preparedGraph.relaxedLowWidthTemplate;
            if (cachedTemplate != null
                    && cachedTemplate.matches(target, materialDagProjection, coupledComponents)) {
                return materializeLowWidthAnalysis(
                        cachedTemplate, byproductSchedule, itemIdMap, primitiveIds, target, amount, baselineFirings);
            }
        } else {
            primitiveIds = orderSize > PrimitiveMapOps.LARGE_THRESHOLD;
            itemIdMap = primitiveIds ? PrimitiveMapOps.newKeyIdMap(orderSize) : Maps.newHashMapWithExpectedSize(orderSize);
            if (primitiveIds) {
                for (int i = 0; i < orderSize; i++) PrimitiveMapOps.putKeyId(itemIdMap, analysisOrder.get(i), i);
            } else {
                for (int i = 0; i < orderSize; i++) itemIdMap.put(analysisOrder.get(i), i);
            }
        }

        boolean[] relaxedRaw = null;
        boolean hasRelaxedRaw = false;
        if (coupledComponents >= 0) {
            relaxedRaw = new boolean[orderSize];
            // A raw key may have one independent row in each relaxed component. Actual shared
            // extraction is checked later in the full vector; generated material still couples.
            for (int i = 0; i < orderSize; i++) {
                List<CraftPattern<K>> routes = replayPatterns != null
                        ? replayPatterns[i]
                        : patternsByOutput.getOrDefault(analysisOrder.get(i), List.of());
                if (routes.isEmpty()) {
                    relaxedRaw[i] = true;
                    hasRelaxedRaw = true;
                }
            }
            if (hasRelaxedRaw) {
                for (int i = 0; i < orderSize; i++) {
                    var routes = replayPatterns != null
                            ? replayPatterns[i]
                            : patternsByOutput.getOrDefault(analysisOrder.get(i), List.of());
                    for (int p = 0, pSize = routes.size(); p < pSize; p++) {
                        var byproducts = routes.get(p).byproducts();
                        for (int s = 0, sSize = byproducts.size(); s < sSize; s++) {
                            int sid = lookupId(itemIdMap, primitiveIds, byproducts.get(s).key());
                            if (sid >= 0) relaxedRaw[sid] = false;
                        }
                    }
                }
            }
        }

        int[] decisionById = null;
        int decisionCount = 0;
        LowWidthDecisions<K> cachedDecisions = reusePrepared ? preparedGraph.lowWidthDecisions : null;
        if (cachedDecisions != null && cachedDecisions.matches(target, materialDagProjection)) {
            decisionById = cachedDecisions.decisionById;
            decisionCount = cachedDecisions.decisionCount;
        } else {
            // Stock versus crafting is also a decision when crafting supplies a useful side output.
            // Include its primary consumer ancestors below the target: a stocked wrapper may need to
            // be remade to fund that producer. Independent sibling cones then remain separate exact
            // components instead of being merged merely because each item has only one recipe.
            boolean[] sideOutputChoices = null;
            if (byproductSchedule.hasRelevantByproducts()) {
                sideOutputChoices = new boolean[orderSize];
                for (int i = orderSize - 1; i >= 0; i--) {
                    PlanningCancellation.check();
                    K output = analysisOrder.get(i);
                    if (output.equals(target)) continue;
                    var routes = replayPatterns != null
                            ? replayPatterns[i]
                            : patternsByOutput.getOrDefault(output, List.of());
                    for (int p = 0, pSize = routes.size(); p < pSize; p++) {
                        var pattern = routes.get(p);
                        boolean choice = false;
                        var byproducts = pattern.byproducts();
                        for (int s = 0, sSize = byproducts.size(); s < sSize; s++) {
                            if (byproductSchedule.models(pattern, byproducts.get(s).key())) {
                                choice = true;
                                break;
                            }
                        }
                        if (!choice) {
                            var inputs = pattern.inputs();
                            for (int s = 0, sSize = inputs.size(); s < sSize; s++) {
                                int iid = lookupId(itemIdMap, primitiveIds, inputs.get(s).key());
                                if (iid >= 0 && sideOutputChoices[iid]) {
                                    choice = true;
                                    break;
                                }
                            }
                        }
                        if (choice) {
                            sideOutputChoices[i] = true;
                            break;
                        }
                    }
                }
            }
            decisionById = new int[orderSize];
            Arrays.fill(decisionById, -1);
            // A bounded material-DAG candidate may need to remake a stocked ancestor to fund an
            // otherwise unneeded intermediate's useful side output. Include that ancestor's demand
            // in the same model; freezing it at the baseline would rule out a valid allocation.
            if (materialDagProjection) {
                int targetId = lookupId(itemIdMap, primitiveIds, target);
                if (targetId >= 0) decisionById[targetId] = decisionCount++;
            }
            for (int i = 0; i < orderSize; i++) {
                PlanningCancellation.check();
                if (decisionById[i] >= 0) continue;
                K output = analysisOrder.get(i);
                // Stock used as finished output can also be needed to start a self-returning route.
                // Keep that choice with its upstream materials: the stock-first baseline alone cannot
                // freeze their demand before ordered seed acquisition has decided whether to copy it.
                boolean seedStockChoice = false;
                if (hasSelfReturnedSeeds && graph.stock(output) > 0L) {
                    var routes = replayPatterns != null
                            ? replayPatterns[i]
                            : patternsByOutput.getOrDefault(output, List.of());
                    for (int p = 0, pSize = routes.size(); p < pSize; p++) {
                        if (hasSelfReturnedSeed(routes.get(p))) {
                            seedStockChoice = true;
                            break;
                        }
                    }
                }
                boolean contended = replayPatterns != null
                        ? isContendedOutputByOrderId(replayToOrder == null ? i : replayToOrder[i], output)
                        : isContendedOutput(output);
                if (contended || (sideOutputChoices != null && sideOutputChoices[i]) || seedStockChoice) {
                    decisionById[i] = decisionCount++;
                }
            }
            // A single material fork can still constrain another fixed branch through shared stock.
            // Solve it in the same global balance model instead of committing locally and replaying the
            // entire plan after a later sibling exposes the conflict.
            if (decisionCount == 0 && byproductSchedule.hasRelevantByproducts()) {
                // Even one recipe per item has an allocation choice: using stocked primary output can
                // suppress the recipe whose byproduct another branch needs. Model that shared request.
                int targetId = lookupId(itemIdMap, primitiveIds, target);
                if (targetId >= 0) decisionById[targetId] = decisionCount++;
            }
            PlanningCancellation.check();
            if (reusePrepared) {
                preparedGraph.lowWidthDecisions =
                        new LowWidthDecisions<>(target, materialDagProjection, decisionById, decisionCount);
            }
        }
        if (decisionCount == 0 && !byproductSchedule.hasRelevantByproducts()) {
            if (reusePrepared) {
                LowWidthTemplate<K> empty = LowWidthTemplate.empty(target, materialDagProjection, coupledComponents);
                if (coupledComponents < 0) preparedGraph.coupledLowWidthTemplate = empty;
                else preparedGraph.relaxedLowWidthTemplate = empty;
            }
            return null;
        }

        IntDisjointSet unions = new IntDisjointSet(decisionCount);
        int[] ownerById = new int[orderSize];
        Arrays.fill(ownerById, -1);
        Map<K, Integer> extraOwnerByItem = null;
        boolean hasByproducts = byproductSchedule.hasRelevantByproducts();
        for (int i = 0; i < orderSize; i++) {
            PlanningCancellation.check();
            int owner = ownerById[i];
            int decision = decisionById[i];
            if (decision >= 0) {
                if (owner >= 0) {
                    unions.union(owner, decision);
                }
                owner = decision;
                ownerById[i] = decision;
            }
            if (owner < 0) {
                continue;
            }
            var routes = replayPatterns != null
                    ? replayPatterns[i]
                    : patternsByOutput.getOrDefault(analysisOrder.get(i), List.of());
            for (int p = 0, pSize = routes.size(); p < pSize; p++) {
                CraftPattern<K> pattern = routes.get(p);
                var inputs = pattern.inputs();
                for (int slot = 0, sSize = inputs.size(); slot < sSize; slot++) {
                    K key = inputs.get(slot).key();
                    int idx = lookupId(itemIdMap, primitiveIds, key);
                    if (idx >= 0) {
                        if (relaxedRaw == null || !relaxedRaw[idx]) {
                            int prev = ownerById[idx];
                            if (prev < 0) ownerById[idx] = owner;
                            else unions.union(prev, owner);
                        }
                    } else {
                        if (extraOwnerByItem == null) extraOwnerByItem = new HashMap<>();
                        unionItemOwner(extraOwnerByItem, unions, key, owner);
                    }
                }
                if (hasByproducts) {
                    var byproducts = pattern.byproducts();
                    for (int slot = 0, sSize = byproducts.size(); slot < sSize; slot++) {
                        K key = byproducts.get(slot).key();
                        if (byproductSchedule.models(pattern, key)) {
                            int idx = lookupId(itemIdMap, primitiveIds, key);
                            if (idx >= 0) {
                                int prev = ownerById[idx];
                                if (prev < 0) ownerById[idx] = owner;
                                else unions.union(prev, owner);
                            } else {
                                if (extraOwnerByItem == null) extraOwnerByItem = new HashMap<>();
                                unionItemOwner(extraOwnerByItem, unions, key, owner);
                            }
                        }
                    }
                }
            }
        }

        LowWidthTemplate<K> template = buildLowWidthTemplate(
                byproductSchedule,
                analysisOrder,
                orderSize,
                itemIdMap,
                primitiveIds,
                replayPatterns,
                relaxedRaw,
                hasRelaxedRaw,
                hasByproducts,
                decisionCount,
                unions,
                ownerById,
                target,
                coupledComponents);
        PlanningCancellation.check();
        if (reusePrepared) {
            if (coupledComponents < 0) preparedGraph.coupledLowWidthTemplate = template;
            else preparedGraph.relaxedLowWidthTemplate = template;
        }
        return materializeLowWidthAnalysis(
                template, byproductSchedule, itemIdMap, primitiveIds, target, amount, baselineFirings);
    }

    @SuppressWarnings("unchecked")
    private LowWidthTemplate<K> buildLowWidthTemplate(
            ByproductSchedule<K> byproductSchedule,
            List<K> analysisOrder,
            int orderSize,
            Map<K, Integer> itemIdMap,
            boolean primitiveIds,
            List<CraftPattern<K>>[] replayPatterns,
            boolean[] relaxedRaw,
            boolean hasRelaxedRaw,
            boolean hasByproducts,
            int decisionCount,
            IntDisjointSet unions,
            int[] ownerById,
            K target,
            int coupledComponents) {
        int[] rootToComp = new int[decisionCount];
        Arrays.fill(rootToComp, -1);
        int[] componentById = new int[orderSize];
        Arrays.fill(componentById, -1);
        int[] compItemCounts = new int[Math.min(decisionCount, orderSize)];
        int compCount = 0;
        for (int i = 0; i < orderSize; i++) {
            PlanningCancellation.check();
            int owner = ownerById[i];
            if (owner < 0) {
                continue;
            }
            int root = unions.find(owner);
            int comp = rootToComp[root];
            if (comp < 0) {
                comp = compCount++;
                rootToComp[root] = comp;
                if (comp >= compItemCounts.length) {
                    compItemCounts = Arrays.copyOf(compItemCounts, compItemCounts.length * 2 + 1);
                }
            }
            componentById[i] = comp;
            compItemCounts[comp]++;
        }

        int[] routeCounts = null;
        if (coupledComponents >= 0) {
            if (compCount > coupledComponents) {
                routeCounts = countRelaxedRoutes(
                        analysisOrder, replayPatterns, componentById, compItemCounts, compCount);
            }
            if (routeCounts == null) {
                int peak = computeRejectedRelaxedPeakWidth(byproductSchedule, analysisOrder, itemIdMap,
                        primitiveIds, replayPatterns, componentById, compCount);
                return LowWidthTemplate.rejected(target, materialDagProjection, coupledComponents, peak);
            }
        }
        int[][] compItemIds = new int[compCount][];
        List<K>[] itemsByComp = (List<K>[]) new List<?>[compCount];
        int[] compFill = new int[compCount];
        for (int c = 0; c < compCount; c++) {
            compItemIds[c] = new int[compItemCounts[c]];
            itemsByComp[c] = new ArrayList<>(compItemCounts[c]);
        }
        for (int i = 0; i < orderSize; i++) {
            int comp = componentById[i];
            if (comp < 0) continue;
            compItemIds[comp][compFill[comp]++] = i;
            itemsByComp[comp].add(analysisOrder.get(i));
        }

        if (hasRelaxedRaw && !appendRelaxedInputs(
                analysisOrder, itemIdMap, primitiveIds, replayPatterns, relaxedRaw, compItemIds, itemsByComp)) {
            int peak = computeRejectedRelaxedPeakWidth(byproductSchedule, analysisOrder, itemIdMap,
                    primitiveIds, replayPatterns, componentById, compCount);
            return LowWidthTemplate.rejected(target, materialDagProjection, coupledComponents, peak);
        }

        List<CraftPattern<K>>[] patternsByComp = (List<CraftPattern<K>>[]) new List<?>[compCount];
        boolean[] supportedByComp = new boolean[compCount];
        boolean[] orderedValidationByComp = new boolean[compCount];
        boolean[] proofByComp = new boolean[compCount];
        Set<K> unsafeItems = byproductSchedule.unsafeItems();
        boolean hasUnsafe = !unsafeItems.isEmpty();
        boolean hasSuppressed = !suppressedPositiveFeedbackOutputs.isEmpty();
        boolean hasBootstraps = !feedbackSeedBootstraps.isEmpty();
        boolean hasConverters = !feedbackSeedConverters.isEmpty();
        for (int c = 0; c < compCount; c++) {
            PlanningCancellation.check();
            int[] ids = compItemIds[c];
            List<CraftPattern<K>> componentPatterns = routeCounts == null
                    ? new ArrayList<>() : new ArrayList<>(routeCounts[c]);
            boolean supported = true;
            boolean orderedValidation = false;
            boolean exactProof = true;
            for (int idx = 0, idLen = ids.length; idx < idLen; idx++) {
                int itemId = ids[idx];
                K output = analysisOrder.get(itemId);
                if (hasUnsafe && unsafeItems.contains(output)) {
                    // Unsafe byproduct precedences are deliberately not credited. A solved vector is
                    // still sound, but failure of that conservative model is not an infeasibility proof;
                    // only the recursive executor may validate the resulting fixed firing vector.
                    orderedValidation = true;
                    exactProof = false;
                }
                List<CraftPattern<K>> outputPatterns = replayPatterns != null
                        ? replayPatterns[itemId]
                        : patternsByOutput.getOrDefault(output, List.of());
                int pLen = outputPatterns.size();
                if (pLen == 0) continue;
                if (routeCounts == null) componentPatterns.addAll(outputPatterns);
                for (int p = 0; p < pLen; p++) {
                    CraftPattern<K> pattern = outputPatterns.get(p);
                    if (routeCounts != null) componentPatterns.add(pattern);
                    if (hasByproducts && byproductSchedule.hasSpeculativeByproduct(pattern)) {
                        orderedValidation = true;
                        exactProof = false;
                    }
                    if ((hasSuppressed && suppressedPositiveFeedbackOutputs.containsKey(pattern))
                            || (hasBootstraps && feedbackSeedBootstraps.containsKey(pattern))
                            || (hasConverters && feedbackSeedConverters.containsKey(pattern))) {
                        orderedValidation = true;
                        exactProof = false;
                    }
                    if (pattern.hasStatefulInputs()) {
                        var inputs = pattern.inputs();
                        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                            CraftInput<K> input = inputs.get(s);
                            if (input.returned()
                                    && input.uses() != CraftInput.INFINITE_USES) {
                                // Production durability chains are normalized to ordinary use-currency
                                // edges by FastCraftingPlanner. Keep the core finite-use fallback outside
                                // this matrix until it has its own ceil(x / uses) auxiliary variable.
                                supported = false;
                            }
                            if (input.returned() || input.remainder() != null
                                    || input.reusableStockSource() != null) {
                                orderedValidation = true;
                                exactProof = false;
                            }
                        }
                    }
                }
            }
            patternsByComp[c] = componentPatterns;
            supportedByComp[c] = supported;
            orderedValidationByComp[c] = orderedValidation;
            proofByComp[c] = exactProof;
        }

        List<K>[] frozenItemsByComp = (List<K>[]) new List<?>[compCount];
        List<CraftPattern<K>>[] frozenPatternsByComp = (List<CraftPattern<K>>[]) new List<?>[compCount];
        boolean[] hasComponentByproductsByComp = new boolean[compCount];
        int[] widths = new int[compCount];
        boolean[] hasSpeculativeByproductByComp = new boolean[compCount];
        boolean[] exactEligibleByComp = new boolean[compCount];
        int[] boundaryStamp = compCount > 0 ? new int[orderSize] : null;
        for (int c = 0; c < compCount; c++) {
            PlanningCancellation.check();
            List<K> items = itemsByComp[c];
            int[] ids = compItemIds[c];
            List<CraftPattern<K>> patterns = patternsByComp[c];
            int curStamp = c + 1;
            int boundarySize = 0;
            int width = 0;
            boolean hasSpeculativeByproduct = false;
            boolean hasComponentByproducts = false;
            for (int idx = 0, idLen = ids.length; idx < idLen; idx++) {
                int outId = ids[idx];
                if (boundaryStamp[outId] == curStamp) {
                    boundaryStamp[outId] = 0;
                    boundarySize--;
                }
                List<CraftPattern<K>> outPatterns = replayPatterns != null
                        ? replayPatterns[outId]
                        : patternsByOutput.getOrDefault(analysisOrder.get(outId), List.of());
                for (int p = 0, pLen = outPatterns.size(); p < pLen; p++) {
                    CraftPattern<K> pattern = outPatterns.get(p);
                    var inputs = pattern.inputs();
                    for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                        int inId = lookupId(itemIdMap, primitiveIds, inputs.get(s).key());
                        if (inId >= 0) {
                            if (componentById[inId] == c && boundaryStamp[inId] != curStamp) {
                                boundaryStamp[inId] = curStamp;
                                boundarySize++;
                            }
                        }
                    }
                    if (hasByproducts) {
                        var byproducts = pattern.byproducts();
                        for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
                            K bpKey = byproducts.get(b).key();
                            if (byproductSchedule.models(pattern, bpKey)) {
                                int bpId = lookupId(itemIdMap, primitiveIds, bpKey);
                                if (bpId >= 0) {
                                    if (componentById[bpId] == c) {
                                        hasComponentByproducts = true;
                                        if (!hasSpeculativeByproduct
                                                && byproductSchedule.isSpeculative(pattern, bpKey)) {
                                            hasSpeculativeByproduct = true;
                                        }
                                        if (boundaryStamp[bpId] != curStamp) {
                                            boundaryStamp[bpId] = curStamp;
                                            boundarySize++;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (boundarySize > width) width = boundarySize;
            }
            boolean validatedByproductWidth = hasSpeculativeByproduct
                    && width <= MAX_VALIDATED_BYPRODUCT_SEPARATOR;
            // Ordinary balances are bounded by actual post-presolve tableau allocation and work.
            // A wide stock separator alone need not reject a small matrix or a sparse reduction.
            // Components needing ordered validation retain their narrower structural admission.
            boolean exactEligible = !patterns.isEmpty()
                    && supportedByComp[c]
                    && (width <= MAX_LOW_WIDTH_SEPARATOR || validatedByproductWidth
                            || !orderedValidationByComp[c])
                    && patterns.size() <= MAX_LOW_WIDTH_VARIABLES
                    && items.size() <= MAX_LOW_WIDTH_CONSTRAINTS;
            frozenItemsByComp[c] = List.copyOf(items);
            frozenPatternsByComp[c] = List.copyOf(patterns);
            hasComponentByproductsByComp[c] = hasComponentByproducts;
            widths[c] = width;
            hasSpeculativeByproductByComp[c] = hasSpeculativeByproduct;
            exactEligibleByComp[c] = exactEligible;
        }

        long optimisticCapacity = byproductSchedule.hasRelevantByproducts()
                ? Sat.SAT
                : (replayPatterns != null
                        ? optimisticTargetCapacityIndexed(analysisOrder, itemIdMap, primitiveIds, replayPatterns, target)
                        : optimisticTargetCapacity(analysisOrder, target));
        return new LowWidthTemplate<>(
                target,
                materialDagProjection,
                coupledComponents,
                false,
                -1,
                componentById,
                frozenItemsByComp,
                frozenPatternsByComp,
                hasComponentByproductsByComp,
                widths,
                hasSpeculativeByproductByComp,
                exactEligibleByComp,
                orderedValidationByComp,
                proofByComp,
                optimisticCapacity,
                List.copyOf(analysisOrder));
    }

    @SuppressWarnings("unchecked")
    private LowWidthAnalysis<K> materializeLowWidthAnalysis(
            LowWidthTemplate<K> template,
            ByproductSchedule<K> byproductSchedule,
            Map<K, Integer> itemIdMap,
            boolean primitiveIds,
            K target,
            long amount,
            Map<CraftPattern<K>, Long> baselineFirings) {
        if (template.empty) {
            if (template.rejectedPeakWidth >= 0) {
                diagnostics.recordSeparatorWidth(template.rejectedPeakWidth);
            }
            return null;
        }
        int compCount = template.itemsByComp.length;
        int[] componentById = template.componentById;
        boolean hasByproducts = byproductSchedule.hasRelevantByproducts();

        // Firings outside a component are deterministic prefix work. Their consumption is fixed
        // boundary demand; reusable byproducts they emit are fixed boundary supply. Keeping these as
        // separate non-negative maps avoids signed saturation and makes unused excess harmless.
        Map<K, Long>[] externalDemandByComp = (Map<K, Long>[]) new Map<?, ?>[compCount];
        Map<K, Long>[] externalSupplyByComp = (Map<K, Long>[]) new Map<?, ?>[compCount];
        int targetId = lookupId(itemIdMap, primitiveIds, target);
        if (targetId >= 0) {
            int targetComp = componentById[targetId];
            if (targetComp >= 0) {
                Map<K, Long> dm = externalDemandByComp[targetComp];
                if (dm == null) externalDemandByComp[targetComp] = dm = new HashMap<>();
                dm.merge(target, amount, Sat::add);
            }
        }
        for (Map.Entry<CraftPattern<K>, Long> firing : baselineFirings.entrySet()) {
            PlanningCancellation.check();
            long times = firing.getValue();
            if (times <= 0) {
                continue;
            }
            CraftPattern<K> pattern = firing.getKey();
            int outId = lookupId(itemIdMap, primitiveIds, pattern.output());
            int outputComp = outId < 0 ? -1 : componentById[outId];
            var inputs = pattern.inputs();
            for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                CraftInput<K> input = inputs.get(s);
                int inId = lookupId(itemIdMap, primitiveIds, input.key());
                if (inId >= 0) {
                    int inputComp = componentById[inId];
                    if (inputComp >= 0 && inputComp != outputComp) {
                        Map<K, Long> dm = externalDemandByComp[inputComp];
                        if (dm == null) externalDemandByComp[inputComp] = dm = new HashMap<>();
                        dm.merge(input.key(), input.unitsFor(times), Sat::add);
                    }
                }
            }
            if (hasByproducts) {
                var byproducts = pattern.byproducts();
                for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
                    CraftOutput<K> byproduct = byproducts.get(b);
                    if (!byproductSchedule.reuses(pattern, byproduct.key())) {
                        continue;
                    }
                    int supId = lookupId(itemIdMap, primitiveIds, byproduct.key());
                    if (supId >= 0) {
                        int suppliedComp = componentById[supId];
                        if (suppliedComp >= 0 && suppliedComp != outputComp) {
                            Map<K, Long> sm = externalSupplyByComp[suppliedComp];
                            if (sm == null) externalSupplyByComp[suppliedComp] = sm = new HashMap<>();
                            sm.merge(byproduct.key(), Sat.mul(times, byproduct.amount()), Sat::add);
                        }
                    }
                }
            }
        }

        List<LowWidthComponent<K>> components = new ArrayList<>(compCount);
        for (int c = 0; c < compCount; c++) {
            diagnostics.recordSeparatorWidth(template.widths[c]);
            Map<K, Long> extDemand = externalDemandByComp[c];
            Map<K, Long> extSupply = externalSupplyByComp[c];
            boolean hasCompByproducts = template.hasComponentByproducts[c];
            components.add(new LowWidthComponent<>(
                    template.itemsByComp[c],
                    template.patternsByComp[c],
                    extDemand == null ? Map.of() : Map.copyOf(extDemand),
                    extSupply == null ? Map.of() : Map.copyOf(extSupply),
                    hasCompByproducts,
                    hasCompByproducts ? byproductSchedule : null,
                    template.widths[c],
                    template.hasSpeculativeByproduct[c],
                    template.exactEligible[c],
                    template.orderedValidation[c],
                    template.exactProof[c]));
        }
        return new LowWidthAnalysis<>(
                List.copyOf(components), template.optimisticCapacity, template.analysisOrder);
    }

    private List<CraftPattern<K>> analysisPatterns(List<K> order, List<CraftPattern<K>>[] replay, int itemId) {
        return replay == null ? patternsByOutput.getOrDefault(order.get(itemId), List.of()) : replay[itemId];
    }

    private int[] countRelaxedRoutes(List<K> order, List<CraftPattern<K>>[] replay,
            int[] componentById, int[] itemCounts, int componentCount) {
        for (int c = 0; c < componentCount; c++)
            if (itemCounts[c] > MAX_LOW_WIDTH_CONSTRAINTS) return null;
        int[] routeCounts = new int[componentCount];
        for (int item = 0; item < componentById.length; item++) {
            PlanningCancellation.check();
            int c = componentById[item];
            if (c >= 0 && (routeCounts[c] += analysisPatterns(order, replay, item).size()) > MAX_LOW_WIDTH_VARIABLES)
                return null;
        }
        return routeCounts;
    }

    private boolean appendRelaxedInputs(List<K> order, Map<K, Integer> itemIdMap, boolean primitiveIds,
            List<CraftPattern<K>>[] replay, boolean[] relaxedRaw, int[][] compItemIds, List<K>[] itemsByComp) {
        int[] rawStamp = new int[order.size()];
        for (int c = 0; c < compItemIds.length; c++) {
            PlanningCancellation.check();
            int[] ids = compItemIds[c];
            int[] extraIds = collectRelaxedInputs(order, itemIdMap, primitiveIds, replay, relaxedRaw, ids, rawStamp, c + 1);
            if (extraIds == null) return false;
            if (extraIds.length == 0) continue;
            int[] merged = Arrays.copyOf(ids, ids.length + extraIds.length);
            System.arraycopy(extraIds, 0, merged, ids.length, extraIds.length);
            compItemIds[c] = merged;
            for (int id : extraIds) itemsByComp[c].add(order.get(id));
        }
        return true;
    }

    private int[] collectRelaxedInputs(List<K> order, Map<K, Integer> itemIdMap, boolean primitiveIds,
            List<CraftPattern<K>>[] replay, boolean[] relaxedRaw, int[] items, int[] rawStamp, int stamp) {
        int availableRows = MAX_LOW_WIDTH_CONSTRAINTS - items.length;
        int[] extra = EMPTY_COMPONENT_ITEMS;
        int size = 0;
        for (int item : items) {
            PlanningCancellation.check();
            var routes = analysisPatterns(order, replay, item);
            for (int route = 0, routeCount = routes.size(); route < routeCount; route++) {
                var inputs = routes.get(route).inputs();
                for (int slot = 0, inputCount = inputs.size(); slot < inputCount; slot++) {
                    int id = lookupId(itemIdMap, primitiveIds, inputs.get(slot).key());
                    if (id < 0 || !relaxedRaw[id] || rawStamp[id] == stamp) continue;
                    if (size == availableRows) return null;
                    if (size == extra.length) extra = Arrays.copyOf(extra, Math.min(availableRows, size * 2 + 8));
                    extra[size++] = id;
                    rawStamp[id] = stamp;
                }
            }
        }
        return size == extra.length ? extra : Arrays.copyOf(extra, size);
    }

    private int computeRejectedRelaxedPeakWidth(ByproductSchedule<K> schedule, List<K> order,
            Map<K, Integer> itemIdMap, boolean primitiveIds, List<CraftPattern<K>>[] replay,
            int[] componentById, int componentCount) {
        // Filtering the analysis order by component gives the same separator sweep. Relaxed raw
        // leaves have no output routes and never enter the separator.
        int[] boundaryStamp = new int[order.size()];
        int[] boundarySize = new int[componentCount];
        int peak = 0;
        for (int item = 0; item < componentById.length; item++) {
            PlanningCancellation.check();
            int c = componentById[item];
            if (c < 0) continue;
            int stamp = c + 1;
            int width = boundarySize[c];
            if (boundaryStamp[item] == stamp) {
                boundaryStamp[item] = 0;
                width--;
            }
            var routes = analysisPatterns(order, replay, item);
            for (int route = 0, routeCount = routes.size(); route < routeCount; route++) {
                width += markRelaxedSeparator(routes.get(route), schedule, itemIdMap, primitiveIds,
                        componentById, boundaryStamp, stamp);
            }
            boundarySize[c] = width;
            peak = Math.max(peak, width);
        }
        return peak;
    }

    private int markRelaxedSeparator(CraftPattern<K> pattern, ByproductSchedule<K> schedule,
            Map<K, Integer> itemIdMap, boolean primitiveIds, int[] componentById, int[] boundaryStamp, int stamp) {
        int added = 0;
        var inputs = pattern.inputs();
        for (int s = 0, size = inputs.size(); s < size; s++)
            added += markSeparatorKey(inputs.get(s).key(), itemIdMap, primitiveIds, componentById, boundaryStamp, stamp);
        var byproducts = pattern.byproducts();
        for (int s = 0, size = byproducts.size(); s < size; s++) {
            K key = byproducts.get(s).key();
            if (schedule.models(pattern, key))
                added += markSeparatorKey(key, itemIdMap, primitiveIds, componentById, boundaryStamp, stamp);
        }
        return added;
    }

    private int markSeparatorKey(K key, Map<K, Integer> itemIdMap, boolean primitiveIds,
            int[] componentById, int[] boundaryStamp, int stamp) {
        int id = lookupId(itemIdMap, primitiveIds, key);
        if (id < 0 || componentById[id] + 1 != stamp || boundaryStamp[id] == stamp) return 0;
        boundaryStamp[id] = stamp;
        return 1;
    }

    private static <K> void unionItemOwner(
            Map<K, Integer> ownerByItem,
            IntDisjointSet unions,
            K item,
            int owner) {
        Integer existing = ownerByItem.putIfAbsent(item, owner);
        if (existing != null) {
            unions.union(owner, existing);
        }
    }

    private static <K> void discardSpeculativeByproductFixes(
            Map<CraftPattern<K>, Long> fixedFirings,
            Set<K> fixedItems,
            Set<CraftPattern<K>> speculativePatterns,
            Set<K> speculativeItems) {
        for (CraftPattern<K> pattern : speculativePatterns) {
            fixedFirings.remove(pattern);
        }
        fixedItems.removeAll(speculativeItems);
        speculativePatterns.clear();
        speculativeItems.clear();
    }

    private static <K> boolean addByproductKey(
            IdentityHashMap<CraftPattern<K>, Set<K>> map, CraftPattern<K> pattern, K key) {
        Set<K> existing = map.get(pattern);
        if (existing == null) {
            map.put(pattern, Set.of(key));
            return false;
        }
        if (existing instanceof HashSet<K> mutable) {
            mutable.add(key);
            return false;
        }
        if (existing.contains(key)) {
            return false;
        }
        HashSet<K> upgraded = Sets.newHashSetWithExpectedSize(4);
        upgraded.add(existing.iterator().next());
        upgraded.add(key);
        map.put(pattern, upgraded);
        return true;
    }

    private static <K> Map<CraftPattern<K>, Set<K>> freezeByproductMap(
            IdentityHashMap<CraftPattern<K>, Set<K>> mutable, boolean needsFreeze) {
        if (mutable.isEmpty()) return Map.of();
        if (needsFreeze) {
            mutable.replaceAll((pattern, keys) -> keys instanceof HashSet<K>
                    ? (keys.size() == 1 ? Set.of(keys.iterator().next()) : Set.copyOf(keys))
                    : keys);
        }
        return java.util.Collections.unmodifiableMap(mutable);
    }

    /**
     * Builds one stable material-flow order that places a reusable byproduct producer before the
     * corresponding item row whenever that precedence is acyclic. Candidate byproduct precedences
     * that participate in an SCC are omitted as a group: finding a maximum acyclic subset would turn
     * this linear preprocessing step into another combinatorial problem. Omitted outputs remain in the
     * established shared pool and may still be consumed by recursive execution; the integer solver
     * simply does not claim them as guaranteed supply.
     */
    private ByproductSchedule<K> lowWidthByproductSchedule(List<K> order) {
        PlanningCancellation.check();
        if (!graph.hasByproducts()) {
            return new ByproductSchedule<>(
                    List.copyOf(order), Map.of(), Map.of(), Set.of());
        }
        int orderSize = order.size();
        boolean reuseOrderIndex = orderItemToId != null && orderPatternsById != null
                && orderPatternsById.length == orderSize
                && (orderSize == 0 || orderItems[0] == order.get(0));
        Map<K, Integer> itemIds;
        boolean itemIdsPrimitive;
        if (reuseOrderIndex) {
            itemIds = orderItemToId;
            itemIdsPrimitive = orderItemToIdPrimitive;
        } else {
            itemIds = Maps.newHashMapWithExpectedSize(orderSize);
            itemIdsPrimitive = false;
            for (int i = 0; i < orderSize; i++) {
                itemIds.put(order.get(i), i);
            }
        }

        int consCap = Math.max(16, orderSize * 2);
        int[] consIn = new int[consCap];
        int[] consOut = new int[consCap];
        int consCount = 0;

        int candCap = 16;
        @SuppressWarnings("unchecked")
        CraftPattern<K>[] candPattern = (CraftPattern<K>[]) new CraftPattern<?>[candCap];
        int[] candOutId = new int[candCap];
        int[] candBpId = new int[candCap];
        int candCount = 0;
        boolean[] hasBarrier = new boolean[orderSize];

        long work = 0L;
        for (int i = 0; i < orderSize; i++) {
            PlanningCancellation.check();
            List<CraftPattern<K>> patterns = reuseOrderIndex
                    ? orderPatternsById[i]
                    : patternsByOutput.getOrDefault(order.get(i), List.of());
            for (int p = 0, pLen = patterns.size(); p < pLen; p++) {
                if (++work > MAX_BYPRODUCT_SCHEDULE_WORK) {
                    return new ByproductSchedule<>(
                            List.copyOf(order), Map.of(), Map.of(), Set.of());
                }
                CraftPattern<K> pattern = patterns.get(p);
                var inputs = pattern.inputs();
                for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                    if (++work > MAX_BYPRODUCT_SCHEDULE_WORK) {
                        return new ByproductSchedule<>(
                                List.copyOf(order), Map.of(), Map.of(), Set.of());
                    }
                    int inId = lookupId(itemIds, itemIdsPrimitive, inputs.get(s).key());
                    if (inId >= 0) {
                        if (consCount == consIn.length) {
                            int newCap = consIn.length << 1;
                            consIn = Arrays.copyOf(consIn, newCap);
                            consOut = Arrays.copyOf(consOut, newCap);
                        }
                        consIn[consCount] = inId;
                        consOut[consCount] = i;
                        consCount++;
                    }
                }
                var byproducts = pattern.byproducts();
                for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
                    if (++work > MAX_BYPRODUCT_SCHEDULE_WORK) {
                        return new ByproductSchedule<>(
                                List.copyOf(order), Map.of(), Map.of(), Set.of());
                    }
                    K bpKey = byproducts.get(b).key();
                    int bpId = lookupId(itemIds, itemIdsPrimitive, bpKey);
                    if (bpId < 0) continue;
                    if (bpId == i || !mayReuseByproduct(pattern, bpKey)) continue;
                    if (candCount == candPattern.length) {
                        int newCap = candPattern.length << 1;
                        candPattern = Arrays.copyOf(candPattern, newCap);
                        candOutId = Arrays.copyOf(candOutId, newCap);
                        candBpId = Arrays.copyOf(candBpId, newCap);
                    }
                    candPattern[candCount] = pattern;
                    candOutId[candCount] = i;
                    candBpId[candCount] = bpId;
                    candCount++;
                    hasBarrier[bpId] = true;
                }
            }
        }
        if (candCount == 0) {
            return new ByproductSchedule<>(
                    List.copyOf(order), Map.of(), Map.of(), Set.of());
        }

        // Assign stable integer node IDs: for each item in order, its barrier (if any) precedes it.
        int[] barrierNodeOf = new int[orderSize];
        int[] itemNodeOf = new int[orderSize];
        int barrierCount = 0;
        for (int i = 0; i < orderSize; i++) {
            if (hasBarrier[i]) barrierCount++;
        }
        int nodeCount = orderSize + barrierCount;
        int[] itemOfNode = new int[nodeCount];
        int[] barrierKeyOfNode = new int[nodeCount];
        int nextNode = 0;
        for (int i = 0; i < orderSize; i++) {
            if ((i & 255) == 0) PlanningCancellation.check();
            if (hasBarrier[i]) {
                barrierNodeOf[i] = nextNode;
                itemOfNode[nextNode] = -1;
                barrierKeyOfNode[nextNode] = i;
                nextNode++;
            } else {
                barrierNodeOf[i] = -1;
            }
            itemNodeOf[i] = nextNode;
            itemOfNode[nextNode] = i;
            barrierKeyOfNode[nextNode] = -1;
            nextNode++;
        }

        // Count raw outgoing degree for CSR construction:
        // 1) ordinary edges item(out) -> item(in) for out != in (from consOut/consIn)
        // 2) barrier edges barrier(k) -> item(k) and barrier(k) -> item(consumer)
        // 3) candidate edges item(out) -> barrier(bp)
        int[] rawDeg = new int[nodeCount];
        for (int e = 0; e < consCount; e++) {
            int inItem = consIn[e];
            int outItem = consOut[e];
            if (outItem != inItem) rawDeg[itemNodeOf[outItem]]++;
            if (hasBarrier[inItem]) rawDeg[barrierNodeOf[inItem]]++;
        }
        for (int i = 0; i < orderSize; i++) {
            if (hasBarrier[i]) rawDeg[barrierNodeOf[i]]++;
        }
        for (int c = 0; c < candCount; c++) {
            rawDeg[itemNodeOf[candOutId[c]]]++;
        }

        int[] rawHead = new int[nodeCount + 1];
        for (int u = 0; u < nodeCount; u++) rawHead[u + 1] = rawHead[u] + rawDeg[u];
        int totalRawEdges = rawHead[nodeCount];
        int[] writePos = Arrays.copyOf(rawHead, nodeCount);
        int[] rawTo = new int[totalRawEdges];

        for (int e = 0; e < consCount; e++) {
            int inItem = consIn[e];
            int outItem = consOut[e];
            if (outItem != inItem) {
                int from = itemNodeOf[outItem];
                rawTo[writePos[from]++] = itemNodeOf[inItem];
            }
        }
        for (int i = 0; i < orderSize; i++) {
            if (hasBarrier[i]) {
                int bNode = barrierNodeOf[i];
                rawTo[writePos[bNode]++] = itemNodeOf[i];
            }
        }
        for (int e = 0; e < consCount; e++) {
            int inItem = consIn[e];
            if (hasBarrier[inItem]) {
                int bNode = barrierNodeOf[inItem];
                rawTo[writePos[bNode]++] = itemNodeOf[consOut[e]];
            }
        }
        for (int c = 0; c < candCount; c++) {
            int from = itemNodeOf[candOutId[c]];
            rawTo[writePos[from]++] = barrierNodeOf[candBpId[c]];
        }

        // Deduplicate outgoing edges per vertex in-place while preserving first-seen neighbor order.
        int[] head = rawHead;
        int[] to = rawTo;
        compactOutgoingEdgesInPlace(nodeCount, head, to);

        int[] scc = PlannerGraphHelpers.tarjanScc(nodeCount, head, to);

        IdentityHashMap<CraftPattern<K>, Set<K>> reusable = new IdentityHashMap<>();
        IdentityHashMap<CraftPattern<K>, Set<K>> speculative = new IdentityHashMap<>();
        boolean reusableNeedsFreeze = false;
        boolean speculativeNeedsFreeze = false;
        boolean[] acceptedBarrier = new boolean[orderSize];
        boolean[] unsafeScc = new boolean[nodeCount];
        boolean hasUnsafe = false;
        for (int c = 0; c < candCount; c++) {
            PlanningCancellation.check();
            int outItem = candOutId[c];
            int bpItem = candBpId[c];
            int producerScc = scc[itemNodeOf[outItem]];
            if (producerScc == scc[barrierNodeOf[bpItem]]) {
                unsafeScc[producerScc] = true;
                hasUnsafe = true;
                speculativeNeedsFreeze |= addByproductKey(speculative, candPattern[c], order.get(bpItem));
                continue;
            }
            reusableNeedsFreeze |= addByproductKey(reusable, candPattern[c], order.get(bpItem));
            acceptedBarrier[bpItem] = true;
        }

        Set<K> unsafeItems = hasUnsafe ? new HashSet<>() : Set.of();
        if (hasUnsafe) {
            for (int i = 0; i < orderSize; i++) {
                if (unsafeScc[scc[itemNodeOf[i]]]) {
                    unsafeItems.add(order.get(i));
                }
            }
        }
        if (reusable.isEmpty()) {
            return new ByproductSchedule<>(
                    List.copyOf(order), Map.of(),
                    freezeByproductMap(speculative, speculativeNeedsFreeze),
                    hasUnsafe ? Set.copyOf(unsafeItems) : Set.of());
        }

        // Compute indegrees on the pruned graph (dropping intra-SCC item->barrier edges and
        // all outgoing edges of unaccepted barriers).
        int[] indegree = new int[nodeCount];
        for (int u = 0; u < nodeCount; u++) {
            int bKey = barrierKeyOfNode[u];
            if (bKey >= 0 && !acceptedBarrier[bKey]) continue;
            boolean uIsItem = itemOfNode[u] >= 0;
            int uScc = scc[u];
            for (int e = head[u], end = head[u + 1]; e < end; e++) {
                int v = to[e];
                if (uIsItem && itemOfNode[v] < 0 && uScc == scc[v]) {
                    to[e] = -1;
                    continue;
                }
                indegree[v]++;
            }
        }

        // Stable Kahn topological sort using a primitive int min-heap over stable node IDs.
        int[] heap = new int[nodeCount];
        int heapSize = 0;
        for (int u = 0; u < nodeCount; u++) {
            if (indegree[u] == 0) {
                // Inserting u in strictly ascending order already satisfies the min-heap invariant.
                heap[heapSize++] = u;
            }
        }
        List<K> replayOrder = new ArrayList<>(orderSize);
        int visitedCount = 0;
        while (heapSize > 0) {
            PlanningCancellation.check();
            int u = heap[0];
            int last = heap[--heapSize];
            if (heapSize > 0) {
                int idx = 0, half = heapSize >>> 1;
                while (idx < half) {
                    int child = (idx << 1) + 1;
                    int right = child + 1;
                    if (right < heapSize && heap[right] < heap[child]) child = right;
                    if (last <= heap[child]) break;
                    heap[idx] = heap[child];
                    idx = child;
                }
                heap[idx] = last;
            }
            visitedCount++;
            int itemIdx = itemOfNode[u];
            if (itemIdx >= 0) {
                replayOrder.add(order.get(itemIdx));
            }
            int bKey = barrierKeyOfNode[u];
            if (bKey >= 0 && !acceptedBarrier[bKey]) continue;
            for (int e = head[u], end = head[u + 1]; e < end; e++) {
                int v = to[e];
                if (v >= 0 && --indegree[v] == 0) {
                    int idx = heapSize++;
                    while (idx > 0) {
                        int parent = (idx - 1) >>> 1;
                        int pv = heap[parent];
                        if (pv <= v) break;
                        heap[idx] = pv;
                        idx = parent;
                    }
                    heap[idx] = v;
                }
            }
        }

        if (visitedCount != nodeCount) {
            // Defensive fail-closed path. Normal edges are already acyclic and inter-SCC candidate
            // edges cannot form a cycle, so this should be unreachable unless graph equality changed.
            Set<K> allUnsafe = new HashSet<>(unsafeItems);
            IdentityHashMap<CraftPattern<K>, Set<K>> allSpeculative =
                    new IdentityHashMap<>();
            boolean allSpeculativeNeedsFreeze = false;
            for (int c = 0; c < candCount; c++) {
                K outKey = order.get(candOutId[c]);
                K bpKey = order.get(candBpId[c]);
                allUnsafe.add(outKey);
                allUnsafe.add(bpKey);
                allSpeculativeNeedsFreeze |= addByproductKey(allSpeculative, candPattern[c], bpKey);
            }
            return new ByproductSchedule<>(
                    List.copyOf(order), Map.of(),
                    freezeByproductMap(allSpeculative, allSpeculativeNeedsFreeze),
                    Set.copyOf(allUnsafe));
        }
        return new ByproductSchedule<>(
                List.copyOf(replayOrder), freezeByproductMap(reusable, reusableNeedsFreeze),
                freezeByproductMap(speculative, speculativeNeedsFreeze),
                hasUnsafe ? Set.copyOf(unsafeItems) : Set.of());
    }

    /** Compacts and deduplicates CSR outgoing edges in-place, preserving first-seen neighbor order. */
    static int compactOutgoingEdgesInPlace(int nodeCount, int[] head, int[] to) {
        int[] stamp = new int[nodeCount];
        int uniqueEdges = 0;
        int rowStart = head[0];
        for (int u = 0; u < nodeCount; u++) {
            int rowEnd = head[u + 1];
            head[u] = uniqueEdges;
            int mark = u + 1;
            for (int e = rowStart; e < rowEnd; e++) {
                int v = to[e];
                if (stamp[v] != mark) {
                    stamp[v] = mark;
                    to[uniqueEdges++] = v;
                }
            }
            rowStart = rowEnd;
        }
        head[nodeCount] = uniqueEdges;
        return uniqueEdges;
    }

    /** Safe route-summing upper bound; shared stock is deliberately counted more than once. */
    private long optimisticTargetCapacity(List<K> order, K target) {
        Map<K, Long> optimistic = new HashMap<>(order.size() * 2);
        for (int i = order.size() - 1; i >= 0; i--) {
            K output = order.get(i);
            long total = graph.stock(output);
            var patterns = patternsByOutput.getOrDefault(output, List.of());
            for (int p = 0; p < patterns.size(); p++) {
                CraftPattern<K> pattern = patterns.get(p);
                long firings = Sat.SAT;
                var inputs = pattern.inputs();
                for (int slot = 0; slot < inputs.size(); slot++) {
                    CraftInput<K> input = inputs.get(slot);
                    long available = optimistic.getOrDefault(
                            input.key(), graph.stock(input.key()));
                    firings = Math.min(
                            firings,
                            input.firingsFrom(available));
                    if (firings == 0) {
                        break;
                    }
                }
                total = Sat.add(total, Sat.mul(firings, pattern.outputAmount()));
            }
            optimistic.put(output, total);
        }
        return optimistic.getOrDefault(target, graph.stock(target));
    }

    private long optimisticTargetCapacityIndexed(
            List<K> order,
            Map<K, Integer> itemIdMap,
            boolean primitiveIds,
            List<CraftPattern<K>>[] replayPatterns,
            K target) {
        int orderSize = order.size();
        long[] optimistic = new long[orderSize];
        boolean[] computed = new boolean[orderSize];
        for (int i = orderSize - 1; i >= 0; i--) {
            K output = order.get(i);
            long total = graph.stock(output);
            List<CraftPattern<K>> patterns = replayPatterns[i];
            for (int p = 0, pLen = patterns.size(); p < pLen; p++) {
                CraftPattern<K> pattern = patterns.get(p);
                long firings = Sat.SAT;
                var inputs = pattern.inputs();
                for (int slot = 0, sLen = inputs.size(); slot < sLen; slot++) {
                    CraftInput<K> input = inputs.get(slot);
                    int inId = lookupId(itemIdMap, primitiveIds, input.key());
                    long available = (inId >= 0 && computed[inId])
                            ? optimistic[inId]
                            : graph.stock(input.key());
                    firings = Math.min(firings, input.firingsFrom(available));
                    if (firings == 0) {
                        break;
                    }
                }
                total = Sat.add(total, Sat.mul(firings, pattern.outputAmount()));
            }
            optimistic[i] = total;
            computed[i] = true;
        }
        int tid = lookupId(itemIdMap, primitiveIds, target);
        return (tid >= 0 && computed[tid]) ? optimistic[tid] : graph.stock(target);
    }

    private LowWidthSolve<K> solveLowWidthComponent(
            LowWidthComponent<K> model,
            List<Set<CraftPattern<K>>> noGoodSupports) {
        return solveLowWidthComponent(model, noGoodSupports, null);
    }

    private LowWidthSolve<K> solveLowWidthComponent(
            LowWidthComponent<K> model,
            List<Set<CraftPattern<K>>> noGoodSupports, IntegerWitnessCache witnesses) {
        return solveLowWidthComponent(model, noGoodSupports, witnesses, false);
    }

    private LowWidthSolve<K> solveLowWidthComponent(
            LowWidthComponent<K> model, List<Set<CraftPattern<K>>> noGoodSupports,
            IntegerWitnessCache witnesses, boolean propagationOnly) {
        int patternVariableCount = model.patterns().size();
        IdentityHashMap<CraftPattern<K>, Integer> patternVariable = new IdentityHashMap<>();
        Set<CraftPattern<K>> decisionPatterns =
                java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        for (int variable = 0; variable < patternVariableCount; variable++) {
            CraftPattern<K> pattern = model.patterns().get(variable);
            patternVariable.put(pattern, variable);
            if (model.requiresOrderedValidation() && isContendedOutput(pattern.output())) {
                decisionPatterns.add(pattern);
            }
        }
        Map<K, Integer> rowByItem = new HashMap<>(model.items().size() * 2);
        for (int row = 0; row < model.items().size(); row++) {
            rowByItem.put(model.items().get(row), row);
        }

        // Returned inputs are activation costs, not per-firing material coefficients. One binary z_p
        // says whether pattern p fires at all; one reserve per logical pool/key then represents the
        // largest reusable state that must exist before any member of that pool starts. Host-private
        // supply gets a separate variable so it can never leak into an ordinary material row.
        IdentityHashMap<CraftPattern<K>, Integer> activationByPattern = new IdentityHashMap<>();
        LinkedHashMap<SeedReserveKey<K>, SeedGroupModel<K>> seedGroups = new LinkedHashMap<>();
        int variableCount = patternVariableCount;
        boolean pureByproductMaterialComponent =
                isPureByproductMaterialComponent(model);
        boolean compactByproductFirstPass =
                pureByproductMaterialComponent && noGoodSupports.isEmpty();
        if (!compactByproductFirstPass) {
            for (CraftPattern<K> pattern : model.patterns()) {
                if (!decisionPatterns.contains(pattern)) continue;
                activationByPattern.put(pattern, variableCount++);
            }
        } else {
            // Batch primary support needs z_p even on the compact first solve:
            // minimumOwn(p) = outputAmount * x_p - (outputAmount - 1) * z_p.
            for (CraftPattern<K> pattern : model.patterns()) {
                if (!decisionPatterns.contains(pattern)) continue;
                if (pattern.outputAmount() != 1L) {
                    activationByPattern.put(pattern, variableCount++);
                }
            }
        }
        if (pureByproductMaterialComponent) {
            // Stock substitution is a decision even when an item has only one producer. Its
            // batch support must be constrained just like a contended route's primary demand.
            for (CraftPattern<K> pattern : model.patterns()) {
                if (pattern.outputAmount() > 1L && !activationByPattern.containsKey(pattern))
                    activationByPattern.put(pattern, variableCount++);
            }
        }
        for (CraftPattern<K> pattern : model.patterns()) {
            for (CraftInput<K> input : pattern.inputs()) {
                if (!input.returned()) continue;
                if (input.uses() != CraftInput.INFINITE_USES) {
                    return LowWidthSolve.unsupported();
                }
                if (!activationByPattern.containsKey(pattern)) {
                    activationByPattern.put(pattern, variableCount++);
                }
            }
        }
        for (CraftPattern<K> pattern : model.patterns()) {
            Integer activation = activationByPattern.get(pattern);
            if (activation == null) continue;
            for (CraftInput<K> input : pattern.inputs()) {
                if (!input.returned() || input.uses() != CraftInput.INFINITE_USES) continue;
                ReusableStockSource source = input.reusableStockSource();
                SeedReserveKey<K> key = source == null
                        ? new SeedReserveKey<>(input.key(), null, null)
                        : new SeedReserveKey<>(
                                input.key(), source.storageScope(), source.poolScope());
                SeedGroupModel<K> group = seedGroups.computeIfAbsent(
                        key, ignored -> new SeedGroupModel<>(key));
                group.requirements.add(new SeedActivation<>(pattern, input, activation));
                if (source != null) {
                    for (K actual : graph.reusableStockCandidates(source, input.key())) {
                        group.acceptedHostKeys.add(actual);
                    }
                }
            }
        }
        for (SeedGroupModel<K> group : seedGroups.values()) {
            group.ordinaryReserveVariable = variableCount++;
            if (group.key.storageScope() != null) {
                group.hostReserveVariable = variableCount++;
            }
        }
        if (variableCount > MAX_LOW_WIDTH_VARIABLES) {
            return LowWidthSolve.unsupported();
        }

        boolean sparseBalances = pureByproductMaterialComponent && variableCount >= 96;
        int rowCount = model.items().size();
        var coefficients = new LowWidthRows(rowCount, variableCount, sparseBalances);
        for (int row = 0; row < rowCount; row++) coefficients.allocate(row);
        var primaryDemandRows = pureByproductMaterialComponent
                ? new LowWidthRows(rowCount, variableCount, sparseBalances) : null;
        try {
            if (primaryDemandRows != null) {
                for (CraftPattern<K> pattern : model.patterns()) {
                    Integer row = rowByItem.get(pattern.output());
                    if (row == null) return LowWidthSolve.unsupported();
                    if (!primaryDemandRows.hasRow(row)) primaryDemandRows.allocate(row);
                }
            }
            for (int variable = 0; variable < patternVariableCount; variable++) {
                CraftPattern<K> pattern = model.patterns().get(variable);
                Integer outputRow = rowByItem.get(pattern.output());
                if (outputRow == null) {
                    return LowWidthSolve.unsupported();
                }
                coefficients.add(outputRow, variable, pattern.outputAmount());
                if (primaryDemandRows != null) {
                    primaryDemandRows.set(outputRow, variable, -pattern.outputAmount());
                    if (pattern.outputAmount() != 1L) {
                        Integer activation = activationByPattern.get(pattern);
                        if (activation == null) return LowWidthSolve.unsupported();
                        primaryDemandRows.add(outputRow, activation, pattern.outputAmount() - 1L);
                    }
                }
                for (CraftInput<K> input : pattern.inputs()) {
                    if (input.returned()) {
                        if (input.uses() != CraftInput.INFINITE_USES) {
                            return LowWidthSolve.unsupported();
                        }
                        continue;
                    }
                    Integer inputRow = rowByItem.get(input.key());
                    if (inputRow == null) {
                        return LowWidthSolve.unsupported();
                    }
                    long balance = coefficients.add(inputRow, variable, -input.amount());
                    if (primaryDemandRows != null) {
                        // The ordinary balance has the opposite sign before any byproduct credit.
                        // Check the sign change even for a row without a primary producer.
                        long demand = Math.negateExact(balance);
                        if (primaryDemandRows.hasRow(inputRow)) primaryDemandRows.set(inputRow, variable, demand);
                    }
                }
                for (CraftOutput<K> byproduct : pattern.byproducts()) {
                    if (!model.reusesByproduct(pattern, byproduct.key())) {
                        continue;
                    }
                    Integer byproductRow = rowByItem.get(byproduct.key());
                    if (byproductRow == null) {
                        return LowWidthSolve.unsupported();
                    }
                    coefficients.add(byproductRow, variable, byproduct.amount());
                }
            }

            for (SeedGroupModel<K> group : seedGroups.values()) {
                Integer row = rowByItem.get(group.key.key());
                if (row != null) {
                    // Host-private seeds are intentionally absent from the ordinary reachable-item
                    // order when nothing can consume or produce their key on the network. In that
                    // case the startup constraint below still caps the ordinary reserve by physical
                    // stock, but no material-balance row needs to reserve it from another demand.
                    coefficients.add(row, group.ordinaryReserveVariable, -1L);
                }
            }
        } catch (ArithmeticException ignored) {
            return LowWidthSolve.unsupported();
        }

        List<BoundedIntegerLinearSolver.Constraint> constraints =
                new ArrayList<>(model.items().size() + 4 * variableCount);
        for (int row = 0; row < model.items().size(); row++) {
            K item = model.items().get(row);
            long external = model.externalDemand().getOrDefault(item, 0L);
            long available = Sat.add(
                    graph.stock(item), model.externalSupply().getOrDefault(item, 0L));
            long minimum;
            try {
                minimum = Math.subtractExact(external, available);
            } catch (ArithmeticException ignored) {
                return LowWidthSolve.unsupported();
            }
            constraints.add(coefficients.constraint(row, minimum));
        }

        addRawResourceCut(model, constraints, variableCount);

        // A route may not fire solely to manufacture a byproduct: each selected route receives at
        // least (times - 1) * outputAmount + 1 units of real primary demand. The activation term is
        // zero for unit recipes and accounts exactly for permitted batch-rounding surplus otherwise.
        if (primaryDemandRows != null) {
            for (int row = 0; row < rowCount; row++) {
                if (!primaryDemandRows.hasRow(row)) continue;
                K output = model.items().get(row);
                constraints.add(primaryDemandRows.constraint(row, -model.externalDemand().getOrDefault(output, 0L)));
            }
        }

        try {
            // Identity maps preserve recipe identity, not iteration order. Stable row order keeps
            // a bounded simplex search independent of JVM object allocation and identity hashes.
            for (CraftPattern<K> pattern : model.patterns()) {
                Integer activationVariable = activationByPattern.get(pattern);
                if (activationVariable == null) continue;
                Integer patternIndex = patternVariable.get(pattern);
                if (patternIndex == null) return LowWidthSolve.unsupported();

                int[] link = {patternIndex, activationVariable};
                constraints.add(BoundedIntegerLinearSolver.Constraint.sparse(
                        variableCount, link, new long[] {-1L, Sat.SAT}, 0L));
                constraints.add(BoundedIntegerLinearSolver.Constraint.sparse(
                        variableCount, link, new long[] {1L, -1L}, 0L));
                constraints.add(BoundedIntegerLinearSolver.Constraint.sparse(
                        variableCount, new int[] {activationVariable}, new long[] {-1L}, -1L));
            }

            for (Set<CraftPattern<K>> rejectedSupport : noGoodSupports) {
                long[] noGood = new long[variableCount];
                int selected = 0;
                for (CraftPattern<K> pattern : model.patterns()) {
                    if (!decisionPatterns.contains(pattern)) continue;
                    Integer activation = activationByPattern.get(pattern);
                    if (activation == null) return LowWidthSolve.unsupported();
                    if (rejectedSupport.contains(pattern)) {
                        noGood[activation] = -1L;
                        selected++;
                    } else {
                        noGood[activation] = 1L;
                    }
                }
                // At least one decision bit must differ from the rejected execution vector.
                constraints.add(new BoundedIntegerLinearSolver.Constraint(
                        noGood, 1L - selected));
            }

            Map<Object, List<Integer>> hostVariablesByStorage = new LinkedHashMap<>();
            for (SeedGroupModel<K> group : seedGroups.values()) {
                Set<CraftPattern<K>> consumers =
                        java.util.Collections.newSetFromMap(new IdentityHashMap<>());
                for (SeedActivation<K> requirement : group.requirements) {
                    consumers.add(requirement.pattern());
                    long activation = -requirement.input().amount();
                    if (group.hostReserveVariable >= 0) {
                        constraints.add(BoundedIntegerLinearSolver.Constraint.sparse(variableCount,
                                new int[] {requirement.activationVariable(), group.ordinaryReserveVariable,
                                        group.hostReserveVariable}, new long[] {activation, 1L, 1L}, 0L));
                    } else {
                        constraints.add(BoundedIntegerLinearSolver.Constraint.sparse(variableCount,
                                new int[] {requirement.activationVariable(), group.ordinaryReserveVariable},
                                new long[] {activation, 1L}, 0L));
                    }
                }

                // A seed may be made by an acyclic alternative or an already-safe byproduct producer,
                // but never by a pattern that itself needs this same seed pool. This is the startup
                // barrier that rejects `seed -> net +seed` with no physical initial state.
                long[] startup = new long[variableCount];
                startup[group.ordinaryReserveVariable] = -1L;
                for (int variable = 0; variable < patternVariableCount; variable++) {
                    CraftPattern<K> producer = model.patterns().get(variable);
                    if (consumers.contains(producer)) continue;
                    if (group.key.key().equals(producer.output())) {
                        startup[variable] = Math.addExact(
                                startup[variable], producer.outputAmount());
                    }
                    for (CraftOutput<K> byproduct : producer.byproducts()) {
                        if (group.key.key().equals(byproduct.key())
                                && model.reusesByproduct(producer, byproduct.key())) {
                            startup[variable] = Math.addExact(
                                    startup[variable], byproduct.amount());
                        }
                    }
                }
                long startupStock = Sat.add(
                        graph.stock(group.key.key()),
                        model.externalSupply().getOrDefault(group.key.key(), 0L));
                constraints.add(new BoundedIntegerLinearSolver.Constraint(
                        startup, -startupStock));

                if (group.hostReserveVariable >= 0) {
                    long hostCapacity = 0L;
                    for (K actual : group.acceptedHostKeys) {
                        hostCapacity = Sat.add(
                                hostCapacity,
                                graph.reusableStock(group.key.storageScope(), actual));
                    }
                    constraints.add(BoundedIntegerLinearSolver.Constraint.sparse(variableCount,
                            new int[] {group.hostReserveVariable}, new long[] {-1L}, -hostCapacity));
                    hostVariablesByStorage
                            .computeIfAbsent(
                                    group.key.storageScope(), ignored -> new ArrayList<>())
                            .add(group.hostReserveVariable);
                }
            }

            // Different logical loop pools still compete for one physical host inventory. Per-route
            // accepted-key caps above plus this storage-wide cap are a cheap relaxation of fuzzy
            // matching; the existing exact max-flow and ordered validation remain final authority.
            for (Map.Entry<Object, List<Integer>> entry : hostVariablesByStorage.entrySet()) {
                long total = 0L;
                for (Map.Entry<ReusableStockKey<K>, Long> stock : graph.reusableStock().entrySet()) {
                    if (entry.getKey().equals(stock.getKey().scope())) {
                        total = Sat.add(total, stock.getValue());
                    }
                }
                long[] storageCapacity = new long[variableCount];
                for (int variable : entry.getValue()) {
                    storageCapacity[variable] = -1L;
                }
                constraints.add(new BoundedIntegerLinearSolver.Constraint(
                        storageCapacity, -total));
            }
        } catch (ArithmeticException ignored) {
            return LowWidthSolve.unsupported();
        }

        int nodeBudget = Math.min(
                MAX_LOW_WIDTH_INTEGER_NODES,
                Math.max(16, 2 * variableCount + 4 * model.separatorWidth()));
        BoundedIntegerLinearSolver.Result result = propagationOnly
                ? witnesses.tryPropagate(variableCount, constraints, Sat.SAT, nodeBudget, lowWidthWorkBudget)
                : witnesses == null ? BoundedIntegerLinearSolver.solve(
                variableCount,
                constraints,
                Sat.SAT,
                nodeBudget,
                lowWidthWorkBudget) : witnesses.solve(variableCount, constraints, Sat.SAT, nodeBudget, lowWidthWorkBudget);
        if (result == null) return LowWidthSolve.unsupported();
        if (!result.solved()) {
            return new LowWidthSolve<>(
                    result.status(), null, Set.of(), result.visitedNodes());
        }
        Map<CraftPattern<K>, Long> fired = new IdentityHashMap<>();
        Set<CraftPattern<K>> decisionSupport =
                java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        long[] values = result.values();
        for (int i = 0; i < patternVariableCount; i++) {
            if (values[i] > 0L) {
                CraftPattern<K> pattern = model.patterns().get(i);
                fired.put(pattern, values[i]);
                if (decisionPatterns.contains(pattern)) {
                    decisionSupport.add(pattern);
                }
            }
        }
        return new LowWidthSolve<>(
                result.status(),
                fired,
                java.util.Collections.unmodifiableSet(decisionSupport),
                result.visitedNodes());
    }

    /**
     * A nonnegative weighted sum of material rows cancels economical internal production and exposes
     * the extra raw cost of competing routes. Tight inventories can then fix many route variables
     * before a dense LP is considered. Weights are merely a heuristic for a useful redundant row;
     * correctness comes from combining the actual balance rows, including their stock offsets.
     */
    private void addRawResourceCut(LowWidthComponent<K> model,
            List<BoundedIntegerLinearSolver.Constraint> balances, int variableCount) {
        Map<K, List<CraftPattern<K>>> producers = new HashMap<>();
        for (CraftPattern<K> pattern : model.patterns()) {
            if (!pattern.byproducts().isEmpty()) return;
            for (CraftInput<K> input : pattern.inputs()) {
                if (input.returned() || input.remainder() != null || input.reusableStockSource() != null) return;
            }
            producers.computeIfAbsent(pattern.output(), ignored -> new ArrayList<>()).add(pattern);
        }
        var costs = RawResourcePotential.weights(model.items(), producers);
        if (costs.isEmpty()) return;
        BigInteger[] weights = model.items().stream().map(costs::get).toArray(BigInteger[]::new);
        if (!lowWidthWorkBudget.tryConsume((long) weights.length * variableCount)) return;
        var cut = IntegerResourceCuts.weightedSum(balances, weights);
        if (cut != null) balances.add(cut);
    }

    /**
     * True for an exact component whose state is ordinary consumed material plus side outputs. Catalysts, returned containers, fuzzy reusable hosts and feedback
     * macros keep their established ordered-validation/replay semantics.
     */
    private boolean isPureByproductMaterialComponent(LowWidthComponent<K> model) {
        if (!model.reusesByproducts()) {
            return false;
        }
        for (CraftPattern<K> pattern : model.patterns()) {
            if (suppressedPositiveFeedbackOutputs.containsKey(pattern)
                    || feedbackSeedBootstraps.containsKey(pattern)
                    || feedbackSeedConverters.containsKey(pattern)) {
                return false;
            }
            for (CraftInput<K> input : pattern.inputs()) {
                if (input.returned()
                        || input.remainder() != null
                        || input.reusableStockSource() != null) {
                    return false;
                }
            }
        }
        return true;
    }

    private static final class LowWidthRows {
        private final long[][] dense;
        private final SparseCoefficientRow[] sparse;
        private final int variableCount;

        LowWidthRows(int rowCount, int variableCount, boolean sparse) {
            this.variableCount = variableCount;
            this.dense = sparse ? null : new long[rowCount][];
            this.sparse = sparse ? new SparseCoefficientRow[rowCount] : null;
        }

        void allocate(int row) {
            if (dense != null) dense[row] = new long[variableCount];
            else sparse[row] = new SparseCoefficientRow();
        }

        boolean hasRow(int row) {
            return dense != null ? dense[row] != null : sparse[row] != null;
        }

        long add(int row, int column, long delta) {
            if (dense == null) return sparse[row].update(column, delta, false);
            return dense[row][column] = Math.addExact(dense[row][column], delta);
        }

        void set(int row, int column, long value) {
            if (dense != null) dense[row][column] = value;
            else sparse[row].update(column, value, true);
        }

        BoundedIntegerLinearSolver.Constraint constraint(int row, long minimum) {
            return dense != null ? new BoundedIntegerLinearSolver.Constraint(dense[row], minimum)
                    : sparse[row].constraint(variableCount, minimum);
        }
    }

    private static final class SparseCoefficientRow {
        private int[] columns = new int[4];
        private long[] values = new long[4];
        private int size;

        long update(int column, long value, boolean replace) {
            int at;
            if (size == 0 || column > columns[size - 1]) at = -size - 1;
            else if (column == columns[size - 1]) at = size - 1;
            else at = Arrays.binarySearch(columns, 0, size, column);
            if (at >= 0) return values[at] = replace ? value : Math.addExact(values[at], value);
            if (value == 0) return 0;
            at = -at - 1;
            if (size == columns.length) {
                columns = Arrays.copyOf(columns, size * 2);
                values = Arrays.copyOf(values, size * 2);
            }
            System.arraycopy(columns, at, columns, at + 1, size - at);
            System.arraycopy(values, at, values, at + 1, size - at);
            columns[at] = column;
            values[at] = value;
            size++;
            return value;
        }

        BoundedIntegerLinearSolver.Constraint constraint(int variables, long minimum) {
            int count = 0;
            for (int i = 0; i < size; i++) {
                if (values[i] == 0) continue;
                columns[count] = columns[i];
                values[count] = values[i];
                count++;
            }
            return BoundedIntegerLinearSolver.Constraint.sparse(variables,
                    Arrays.copyOf(columns, count), Arrays.copyOf(values, count), minimum);
        }
    }

    /**
     * One topological aggregation sweep. {@code capUnits} (possibly empty) bounds how many units of
     * its own output each pattern may be allocated; the bound is soft — demand nobody has capacity
     * or cap room for is still pushed down the primary recipe so shortfalls always surface at raw
     * leaves, never as silently dropped demand.
     */
    private LinearPassState<K> linearPassState(
            List<K> order, K target, long amount, Map<CraftPattern<K>, Long> capUnits) {
        return linearPassState(order, target, amount, capUnits, Map.of(), Set.of());
    }

    private LinearPassState<K> linearPassState(
            List<K> order,
            K target,
            long amount,
            Map<CraftPattern<K>, Long> capUnits,
            Map<CraftPattern<K>, Long> fixedFirings,
            Set<K> fixedItems) {
        if (preparedGraph != null && preparedGraph.itemToId != null && preparedGraph.capacityById != null) {
            if (order == preparedGraph.order) {
                return linearPassStateIndexed(
                        order,
                        preparedGraph.orderItems,
                        preparedGraph.itemToId,
                        preparedGraph.itemToIdPrimitive,
                        preparedGraph.patternsById,
                        null,
                        preparedGraph.capacityById,
                        target,
                        amount,
                        capUnits,
                        fixedFirings,
                        fixedItems);
            }
            if (order == preparedGraph.byproductSchedule.order()) {
                return linearPassStateIndexed(
                        order,
                        preparedGraph.replayItems(),
                        preparedGraph.replayItemToId(),
                        preparedGraph.replayItemToIdPrimitive(),
                        preparedGraph.replayPatternsById(),
                        preparedGraph.replayToOrderId(),
                        preparedGraph.capacityById,
                        target,
                        amount,
                        capUnits,
                        fixedFirings,
                        fixedItems);
            }
        }
        var diagnosticUnitCosts = new LazyDiagnosticUnitCosts(order);
        Map<K, Long> need = new HashMap<>();
        Map<K, Long> bp = new HashMap<>();       // byproduct / surplus pool
        Map<K, Long> used = new HashMap<>();
        Map<K, Long> miss = new HashMap<>();
        Map<K, Long> gross = new HashMap<>();
        // One unchanged catalyst can serve every compatible pattern sequentially. Track the largest
        // seed reserve separately so ordinary consumption of the same key is still added on top.
        Map<K, Long> returnedSeedReserve = new HashMap<>();
        Map<CraftPattern<K>, Long> fired = new IdentityHashMap<>();
        Map<CraftPattern<K>, Long> allocatedUnits = new IdentityHashMap<>();
        need.put(target, amount);
        int done = 0;
        boolean fixedAllocationFailed = false;

        for (K x : order) {
            PlanningCancellation.check();
            long d = need.getOrDefault(x, 0L);
            if (d <= 0) {
                continue;
            }
            done++;
            gross.put(x, d);

            long reservedProduction = fixedItems.contains(x)
                    ? minimumPrimaryAllocation(x, fixedFirings) : 0L;
            long fromBp = Math.min(Math.max(0L, d - reservedProduction), lget(bp, x));
            if (fromBp > 0) {
                bp.put(x, lget(bp, x) - fromBp);
                d -= fromBp;
            }
            // The material order contains each key once; this sweep never revisits its stock.
            long fromStock = Math.min(Math.max(0L, d - reservedProduction), graph.stock(x));
            if (fromStock > 0) {
                used.merge(x, fromStock, Sat::add);
                d -= fromStock;
            }
            if (d <= 0) {
                continue;
            }

            if (fixedItems.contains(x)) {
                long unmet = allocateFixedLinear(
                        x,
                        d,
                        patternsByOutput.getOrDefault(x, List.of()),
                        need,
                        bp,
                        returnedSeedReserve,
                        fired,
                        allocatedUnits,
                        fixedFirings);
                if (unmet > 0) {
                    miss.merge(x, unmet, Sat::add);
                    fixedAllocationFailed = true;
                }
                continue;
            }

            List<CraftPattern<K>> ps = patternsByOutput.getOrDefault(x, List.of());
            if (ps.isEmpty()) {
                miss.merge(x, d, Sat::add);
                continue;
            }
            allocateLinear(
                    x,
                    d,
                    ps,
                    need,
                    bp,
                    returnedSeedReserve,
                    fired,
                    capUnits,
                    allocatedUnits,
                    diagnosticUnitCosts);
        }

        return new LinearPassState<>(
                need, fired, used, miss, gross, allocatedUnits, done, fixedAllocationFailed);
    }

    /** Sparse paged primitive state for one-shot linear sweeps (linearPass / pinned). */
    private final class PagedLinearState {
        private final int numPages;
        private final Map<K, Integer> idMap;
        private final boolean idMapPrimitive;
        private final int[] toOrderId;
        private final long[] capByOrderId;
        private final long[][] needPages;
        private long[][] bpPages;
        private long[][] seedReservePages;
        private Map<K, Long> extraNeed;
        private Map<K, Long> extraSeedReserve;
        private final Map<CraftPattern<K>, Long> fired;
        private final Map<CraftPattern<K>, Long> allocatedUnits;

        private PagedLinearState(
                int size,
                Map<K, Integer> idMap,
                boolean idMapPrimitive,
                int[] toOrderId,
                long[] capByOrderId,
                boolean trackAllocated) {
            this.numPages = (size + REC_ITEM_MASK) >>> REC_ITEM_SHIFT;
            this.idMap = idMap;
            this.idMapPrimitive = idMapPrimitive;
            this.toOrderId = toOrderId;
            this.capByOrderId = capByOrderId;
            this.needPages = new long[numPages][];
            this.fired = new IdentityHashMap<>();
            this.allocatedUnits = trackAllocated ? new IdentityHashMap<>() : null;
        }

        private void addNeedById(int id, long delta) {
            int p = id >>> REC_ITEM_SHIFT;
            long[] page = needPages[p];
            if (page == null) needPages[p] = page = new long[REC_ITEM_SIZE];
            int o = id & REC_ITEM_MASK;
            page[o] = Sat.add(page[o], delta);
        }

        private void addNeed(K key, long delta) {
            int id = lookupId(idMap, idMapPrimitive, key);
            if (id >= 0) {
                addNeedById(id, delta);
            } else {
                if (extraNeed == null) extraNeed = new HashMap<>();
                extraNeed.merge(key, delta, Sat::add);
            }
        }

        private long getNeed(int id) {
            long[] page = needPages[id >>> REC_ITEM_SHIFT];
            return page == null ? 0L : page[id & REC_ITEM_MASK];
        }

        private void addBpById(int id, long delta) {
            if (bpPages == null) bpPages = new long[numPages][];
            int p = id >>> REC_ITEM_SHIFT;
            long[] page = bpPages[p];
            if (page == null) bpPages[p] = page = new long[REC_ITEM_SIZE];
            int o = id & REC_ITEM_MASK;
            page[o] = Sat.add(page[o], delta);
        }

        private void addBp(K key, long delta) {
            int id = lookupId(idMap, idMapPrimitive, key);
            if (id >= 0) {
                addBpById(id, delta);
            }
        }

        private void reserveSeed(K key, long amt) {
            int id = lookupId(idMap, idMapPrimitive, key);
            if (id >= 0) {
                if (seedReservePages == null) seedReservePages = new long[numPages][];
                int p = id >>> REC_ITEM_SHIFT;
                long[] page = seedReservePages[p];
                if (page == null) seedReservePages[p] = page = new long[REC_ITEM_SIZE];
                int o = id & REC_ITEM_MASK;
                long prev = page[o];
                if (amt > prev) {
                    addNeedById(id, amt - prev);
                    page[o] = amt;
                }
            } else {
                if (extraSeedReserve == null) extraSeedReserve = new HashMap<>();
                long prev = extraSeedReserve.getOrDefault(key, 0L);
                if (amt > prev) {
                    if (extraNeed == null) extraNeed = new HashMap<>();
                    extraNeed.merge(key, amt - prev, Sat::add);
                    extraSeedReserve.put(key, amt);
                }
            }
        }

        private long capRemainingVia(CraftPattern<K> r) {
            long bound = Sat.SAT;
            var inputs = r.inputs();
            for (int slot = 0, sLen = inputs.size(); slot < sLen; slot++) {
                CraftInput<K> in = inputs.get(slot);
                K key = in.key();
                int id = lookupId(idMap, idMapPrimitive, key);
                long cap;
                long reserved;
                if (id >= 0) {
                    int oid = toOrderId == null ? id : toOrderId[id];
                    cap = oid >= 0 ? capByOrderId[oid] : capacity.getOrDefault(key, 0L);
                    reserved = getNeed(id);
                } else {
                    cap = capacity.getOrDefault(key, 0L);
                    reserved = extraNeed == null ? 0L : extraNeed.getOrDefault(key, 0L);
                }
                long cr = Math.max(0L, cap - reserved);
                bound = Math.min(bound, in.firingsFrom(cr));
                if (bound == 0L) return 0L;
            }
            return Sat.mul(bound, r.outputAmount());
        }

        private long preexistingStockRemainingCapacity(CraftPattern<K> pattern) {
            long bound = Sat.SAT;
            var inputs = pattern.inputs();
            for (int slot = 0, sLen = inputs.size(); slot < sLen; slot++) {
                CraftInput<K> input = inputs.get(slot);
                K key = input.key();
                int id = lookupId(idMap, idMapPrimitive, key);
                long reserved = id >= 0
                        ? getNeed(id)
                        : (extraNeed == null ? 0L : extraNeed.getOrDefault(key, 0L));
                long remaining = Math.max(0L, graph.stock(key) - reserved);
                bound = Math.min(bound, input.firingsFrom(remaining));
                if (bound == 0L) return 0L;
            }
            return Sat.mul(bound, pattern.outputAmount());
        }
    }

    @SuppressWarnings("unchecked")
    private LinearPassState<K> linearPassStateIndexed(
            List<K> order,
            Object[] itemsArr,
            Map<K, Integer> idMap,
            boolean idMapPrimitive,
            List<CraftPattern<K>>[] patternsById,
            int[] toOrderId,
            long[] capByOrderId,
            K target,
            long amount,
            Map<CraftPattern<K>, Long> capUnits,
            Map<CraftPattern<K>, Long> fixedFirings,
            Set<K> fixedItems) {
        var diagnosticUnitCosts = new LazyDiagnosticUnitCosts(order);
        int n = itemsArr.length;
        boolean hasCaps = !capUnits.isEmpty();
        boolean hasFixed = !fixedItems.isEmpty();
        PagedLinearState state = new PagedLinearState(n, idMap, idMapPrimitive, toOrderId, capByOrderId, hasCaps);
        Map<K, Long> used = new HashMap<>();
        Map<K, Long> miss = null;
        Map<K, Long> gross = new HashMap<>();
        state.addNeed(target, amount);
        int done = 0;
        boolean fixedAllocationFailed = false;

        int numPages = state.numPages;
        long[][] needPages = state.needPages;
        for (int pIdx = 0; pIdx < numPages; pIdx++) {
            if ((pIdx & 15) == 0) PlanningCancellation.check();
            long[] needPage = needPages[pIdx];
            if (needPage == null) continue;
            int base = pIdx << REC_ITEM_SHIFT;
            int limit = Math.min(REC_ITEM_SIZE, n - base);
            for (int o = 0; o < limit; o++) {
                long d = needPage[o];
                if (d <= 0L) continue;
                if ((done & 63) == 0) PlanningCancellation.check();
                int id = base + o;
                K x = (K) itemsArr[id];
                done++;
                gross.put(x, d);

                List<CraftPattern<K>> ps = patternsById[id];
                boolean isFixed = hasFixed && fixedItems.contains(x);
                long reservedProduction = isFixed ? minimumPrimaryAllocationByPatterns(ps, fixedFirings) : 0L;
                long[][] bpPages = state.bpPages;
                if (bpPages != null) {
                    long[] bpPage = bpPages[pIdx];
                    if (bpPage != null) {
                        long bpAvail = bpPage[o];
                        long fromBp = Math.min(Math.max(0L, d - reservedProduction), bpAvail);
                        if (fromBp > 0L) {
                            bpPage[o] = bpAvail - fromBp;
                            d -= fromBp;
                        }
                    }
                }
                long fromStock = Math.min(Math.max(0L, d - reservedProduction), graph.stock(x));
                if (fromStock > 0L) {
                    used.merge(x, fromStock, Sat::add);
                    d -= fromStock;
                }
                if (d <= 0L) continue;

                if (isFixed) {
                    long unmet = allocateFixedLinearIndexed(id, ps, d, state, fixedFirings);
                    if (unmet > 0L) {
                        if (miss == null) miss = new HashMap<>();
                        miss.merge(x, unmet, Sat::add);
                        fixedAllocationFailed = true;
                    }
                    continue;
                }

                if (ps.isEmpty()) {
                    if (miss == null) miss = new HashMap<>();
                    miss.merge(x, d, Sat::add);
                    continue;
                }
                allocateLinearIndexed(id, d, ps, state, capUnits, diagnosticUnitCosts);
            }
        }

        return new LinearPassState<>(
                Map.of(),
                state.fired,
                used,
                miss == null ? Map.of() : miss,
                gross,
                state.allocatedUnits == null ? Map.of() : state.allocatedUnits,
                done,
                fixedAllocationFailed);
    }

    private long minimumPrimaryAllocationByPatterns(
            List<CraftPattern<K>> patterns, Map<CraftPattern<K>, Long> quotas) {
        long required = 0L;
        for (int i = 0, n = patterns.size(); i < n; i++) {
            CraftPattern<K> pattern = patterns.get(i);
            long times = quotas.getOrDefault(pattern, 0L);
            if (times > 0L) required = Sat.add(required,
                    Sat.add(Sat.mul(times - 1L, pattern.outputAmount()), 1L));
        }
        return required;
    }

    private long allocateFixedLinearIndexed(
            int outId,
            List<CraftPattern<K>> patterns,
            long demand,
            PagedLinearState state,
            Map<CraftPattern<K>, Long> fixedFirings) {
        List<FixedPatternAllocation<K>> selected =
                fixedPatternAllocations(demand, patterns, fixedFirings);
        if (selected.isEmpty()) return demand;

        for (int i = 0, n = selected.size(); i < n; i++) {
            FixedPatternAllocation<K> allocation = selected.get(i);
            CraftPattern<K> pattern = allocation.pattern();
            if (state.allocatedUnits != null) {
                state.allocatedUnits.merge(pattern, allocation.allocated, Sat::add);
            }
            fireLinearIndexed(outId, pattern, allocation.times(), allocation.allocated, state);
        }
        return 0L;
    }

    private void allocateLinearIndexed(
            int outId,
            long d,
            List<CraftPattern<K>> ps,
            PagedLinearState state,
            Map<CraftPattern<K>, Long> capUnits,
            LazyDiagnosticUnitCosts diagnosticUnitCosts) {
        if (ps.size() == 1) {
            CraftPattern<K> r = ps.get(0);
            long p = state.capRemainingVia(r);
            d = applyLinearRoute(outId, d, r, p, state, capUnits, !capUnits.isEmpty());
            if (d > 0L) {
                long t = Sat.ceilDiv(d, r.outputAmount());
                if (state.allocatedUnits != null) {
                    state.allocatedUnits.merge(r, d, Sat::add);
                }
                fireLinearIndexed(outId, r, t, d, state);
            }
            return;
        }
        allocateMultiRouteLinearIndexed(outId, d, ps, state, capUnits, diagnosticUnitCosts);
    }

    private void allocateMultiRouteLinearIndexed(
            int outId,
            long d,
            List<CraftPattern<K>> ps,
            PagedLinearState state,
            Map<CraftPattern<K>, Long> capUnits,
            LazyDiagnosticUnitCosts diagnosticUnitCosts) {
        int psSize = ps.size();
        boolean hasCaps = !capUnits.isEmpty();
        if (psSize == 2) {
            CraftPattern<K> p0 = ps.get(0);
            CraftPattern<K> p1 = ps.get(1);
            Object s0 = p0.source();
            Object s1 = p1.source();
            if (s0 == null || s1 == null || s0 != s1) {
                long c0 = state.capRemainingVia(p0);
                long c1 = state.capRemainingVia(p1);
                boolean swap = c1 > c0;
                CraftPattern<K> first = swap ? p1 : p0;
                CraftPattern<K> second = swap ? p0 : p1;
                long firstCap = swap ? c1 : c0;
                d = applyLinearRoute(outId, d, first, firstCap, state, capUnits, hasCaps);
                if (d > 0L) {
                    long secondCap = state.capRemainingVia(second);
                    d = applyLinearRoute(outId, d, second, secondCap, state, capUnits, hasCaps);
                }
                if (d > 0L) {
                    List<CraftPattern<K>> ordered = swap ? List.of(p1, p0) : ps;
                    CraftPattern<K> r0 = diagnosticRoute(d, ordered, diagnosticUnitCosts);
                    long t = Sat.ceilDiv(d, r0.outputAmount());
                    if (state.allocatedUnits != null) {
                        state.allocatedUnits.merge(r0, d, Sat::add);
                    }
                    fireLinearIndexed(outId, r0, t, d, state);
                }
                return;
            }
        }
        if (capacityOrderScratch == null) capacityOrderScratch = new CapacityRouteOrder<>();
        boolean alreadyOrdered = capacityOrderScratch.orderPositions(
                ps, state::capRemainingVia, state::preexistingStockRemainingCapacity);
        long precomputedFirstCap = capacityOrderScratch.firstTotalScore();
        for (int i = 0; i < psSize; i++) {
            if (d <= 0L) break;
            CraftPattern<K> r = ps.get(alreadyOrdered ? i : capacityOrderScratch.positionAt(i));
            long p = i == 0 ? precomputedFirstCap : state.capRemainingVia(r);
            d = applyLinearRoute(outId, d, r, p, state, capUnits, hasCaps);
        }
        if (d > 0L) {
            List<CraftPattern<K>> diagOrdered = alreadyOrdered ? ps : capacityOrderScratch.freezeCurrent();
            CraftPattern<K> r0 = diagnosticRoute(d, diagOrdered, diagnosticUnitCosts);
            long t = Sat.ceilDiv(d, r0.outputAmount());
            if (state.allocatedUnits != null) {
                state.allocatedUnits.merge(r0, d, Sat::add);
            }
            fireLinearIndexed(outId, r0, t, d, state);
        }
    }

    private long applyLinearRoute(
            int outId,
            long d,
            CraftPattern<K> r,
            long p,
            PagedLinearState state,
            Map<CraftPattern<K>, Long> capUnits,
            boolean hasCaps) {
        if (hasCaps) {
            Long cap = capUnits.get(r);
            if (cap != null) {
                p = Math.min(p, Math.max(0L, cap.longValue() - state.allocatedUnits.getOrDefault(r, 0L)));
            }
        }
        if (p <= 0L) return d;
        long make = Math.min(d, p);
        long t = Sat.ceilDiv(make, r.outputAmount());
        long consumed = Math.min(d, Sat.mul(t, r.outputAmount()));
        if (state.allocatedUnits != null) {
            state.allocatedUnits.merge(r, consumed, Sat::add);
        }
        fireLinearIndexed(outId, r, t, consumed, state);
        return d - consumed;
    }

    private void fireLinearIndexed(
            int outId, CraftPattern<K> r, long t, long consumedOwn, PagedLinearState state) {
        Long prevObj = state.fired.get(r);
        long previousFirings = prevObj == null ? 0L : prevObj.longValue();
        state.fired.put(r, Sat.add(previousFirings, t));
        var inputs = r.inputs();
        boolean hasStateful = r.hasStatefulInputs();
        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
            CraftInput<K> in = inputs.get(s);
            long amt = in.unitsFor(t);
            if (hasStateful
                    && in.returned()
                    && in.uses() == CraftInput.INFINITE_USES
                    && in.reusableStockSource() == null) {
                state.reserveSeed(in.key(), amt);
            } else {
                state.addNeed(in.key(), amt);
            }
        }
        var byproducts = r.byproducts();
        int bLen = byproducts.size();
        if (bLen > 0) {
            Map<K, Long> bootstrapReserves = linearContainerBootstrapReserves.isEmpty()
                    ? Map.of() : linearContainerBootstrapReserves.getOrDefault(r, Map.of());
            if (!bootstrapReserves.isEmpty()) {
                bootstrapReserveScratch.clear();
                bootstrapReserveScratch.putAll(bootstrapReserves);
                bootstrapReserves = bootstrapReserveScratch;
                bootstrapReserves.replaceAll((key, reserve) -> Math.max(
                        0L, reserve - Math.min(
                                reserve, Sat.mul(byproductAmount(r, key), previousFirings))));
            }
            for (int b = 0; b < bLen; b++) {
                CraftOutput<K> out = byproducts.get(b);
                K outKey = out.key();
                if (mayReuseByproduct(r, outKey)) {
                    long produced = Sat.mul(out.amount(), t);
                    long withheld = bootstrapReserves.isEmpty() ? 0L
                            : Math.min(produced, bootstrapReserves.getOrDefault(outKey, 0L));
                    if (withheld > 0L) {
                        bootstrapReserves.put(outKey, bootstrapReserves.get(outKey) - withheld);
                    }
                    if (produced > withheld) {
                        state.addBp(outKey, produced - withheld);
                    }
                }
            }
        }
        long surplus = Sat.mul(t, r.outputAmount()) - consumedOwn;
        if (surplus > 0L) {
            state.addBpById(outId, surplus);
        }
    }

    /** Replays one solved component's integer firing vector without reopening its route choices. */
    private long allocateFixedLinear(
            K output,
            long demand,
            List<CraftPattern<K>> patterns,
            Map<K, Long> need,
            Map<K, Long> bp,
            Map<K, Long> returnedSeedReserve,
            Map<CraftPattern<K>, Long> fired,
            Map<CraftPattern<K>, Long> allocatedUnits,
            Map<CraftPattern<K>, Long> fixedFirings) {
        List<FixedPatternAllocation<K>> selected =
                fixedPatternAllocations(demand, patterns, fixedFirings);
        if (selected.isEmpty()) return demand;

        for (int i = 0, n = selected.size(); i < n; i++) {
            FixedPatternAllocation<K> allocation = selected.get(i);
            CraftPattern<K> pattern = allocation.pattern();
            allocatedUnits.merge(pattern, allocation.allocated, Sat::add);
            fireLinear(
                    output,
                    pattern,
                    allocation.times(),
                    allocation.allocated,
                    need,
                    bp,
                    returnedSeedReserve,
                    fired);
        }
        return 0L;
    }

    /**
     * Assigns primary demand to an exact firing vector. Every active route receives enough demand to
     * justify its final firing; any remaining batch surplus is still available to the shared pool.
     */
    private List<FixedPatternAllocation<K>> fixedPatternAllocations(
            long demand,
            List<CraftPattern<K>> patterns,
            Map<CraftPattern<K>, Long> quotas) {
        List<FixedPatternAllocation<K>> selected = new ArrayList<>();
        long minimumAllocated = 0L;
        long totalProduced = 0L;
        for (int i = 0, n = patterns.size(); i < n; i++) {
            CraftPattern<K> pattern = patterns.get(i);
            long times = quotas.getOrDefault(pattern, 0L);
            if (times <= 0L) continue;
            long produced = Sat.mul(times, pattern.outputAmount());
            long minimumOwn = Sat.add(
                    Sat.mul(times - 1L, pattern.outputAmount()), 1L);
            minimumAllocated = Sat.add(minimumAllocated, minimumOwn);
            totalProduced = Sat.add(totalProduced, produced);
            selected.add(new FixedPatternAllocation<>(pattern, times, produced, minimumOwn));
        }
        if (selected.isEmpty() || minimumAllocated > demand || totalProduced < demand) {
            return List.of();
        }

        long remainingExtra = demand - minimumAllocated;
        for (int i = 0, n = selected.size(); i < n; i++) {
            FixedPatternAllocation<K> allocation = selected.get(i);
            long extra = Math.min(
                    remainingExtra, allocation.produced() - allocation.minimumOwn());
            allocation.allocated = Sat.add(allocation.minimumOwn(), extra);
            remainingExtra -= extra;
        }
        return remainingExtra == 0L ? selected : List.of();
    }

    /** Stock and earlier side outputs must not erase the primary demand funding a solved firing. */
    private long minimumPrimaryAllocation(K output, Map<CraftPattern<K>, Long> quotas) {
        long required = 0L;
        var patterns = patternsByOutput.getOrDefault(output, List.of());
        for (int i = 0, n = patterns.size(); i < n; i++) {
            CraftPattern<K> pattern = patterns.get(i);
            long times = quotas.getOrDefault(pattern, 0L);
            if (times > 0L) required = Sat.add(required,
                    Sat.add(Sat.mul(times - 1L, pattern.outputAmount()), 1L));
        }
        return required;
    }

    /** Split {@code d} of {@code x} across recipes by current remaining capacity (dynamic balance). */
    private void allocateLinear(K x, long d, List<CraftPattern<K>> ps,
                                Map<K, Long> need, Map<K, Long> bp,
                                Map<K, Long> returnedSeedReserve,
                                Map<CraftPattern<K>, Long> fired,
                                Map<CraftPattern<K>, Long> capUnits,
                                Map<CraftPattern<K>, Long> allocatedUnits,
                                Supplier<Map<K, Long>> diagnosticUnitCosts) {
        List<CraftPattern<K>> ordered = ps.size() < 2 ? ps : groupedCapacityOrder(
                ps,
                pattern -> capRemainingVia(pattern, need),
                pattern -> preexistingStockRemainingCapacity(pattern, need));

        for (int i = 0, n = ordered.size(); i < n; i++) {
            if (d <= 0) {
                break;
            }
            CraftPattern<K> r = ordered.get(i);
            long p = capRemainingVia(r, need);
            Long cap = capUnits.get(r);
            if (cap != null) {
                p = Math.min(p, Math.max(0L, cap - allocatedUnits.getOrDefault(r, 0L)));
            }
            if (p <= 0) {
                continue;
            }
            long make = Math.min(d, p);
            long t = Sat.ceilDiv(make, r.outputAmount());
            long consumed = Math.min(d, Sat.mul(t, r.outputAmount()));
            allocatedUnits.merge(r, consumed, Sat::add);
            fireLinear(x, r, t, consumed, need, bp, returnedSeedReserve, fired);
            d -= consumed;
        }
        // Leftover nobody had capacity for: push demand down one concrete recipe so the deficit
        // surfaces at raw leaves. Prefer a route component-wise no worse on shared constrained inputs,
        // then use the ordinary downstream raw cost to avoid an arbitrarily inflated missing report.
        if (d > 0) {
            CraftPattern<K> r0 = diagnosticRoute(d, ordered, diagnosticUnitCosts);
            long t = Sat.ceilDiv(d, r0.outputAmount());
            allocatedUnits.merge(r0, d, Sat::add);
            fireLinear(x, r0, t, d, need, bp, returnedSeedReserve, fired);
        }
    }

    private CraftPattern<K> diagnosticRoute(
            long demand, List<CraftPattern<K>> ordered) {
        if (ordered.size() <= 1) {
            return ordered.get(0);
        }
        return diagnosticRouteWithShared(demand, ordered,
                PlannerGraphHelpers.computeSharedDiagnosticInputs(ordered), null);
    }

    private CraftPattern<K> diagnosticRouteForOrderId(
            int orderId,
            long demand,
            List<CraftPattern<K>> ordered,
            Supplier<Map<K, Long>> diagnosticUnitCosts) {
        if (ordered.size() <= 1) {
            return ordered.get(0);
        }
        Object[] shared = preparedGraph.sharedDiagnosticInputsForPatterns(orderId, ordered);
        return diagnosticRouteWithShared(demand, ordered, shared, diagnosticUnitCosts);
    }

    private CraftPattern<K> diagnosticRoute(
            long demand,
            List<CraftPattern<K>> ordered,
            Supplier<Map<K, Long>> diagnosticUnitCosts) {
        if (ordered.size() <= 1) {
            return ordered.get(0);
        }
        return diagnosticRouteWithShared(
                demand, ordered, PlannerGraphHelpers.computeSharedDiagnosticInputs(ordered), diagnosticUnitCosts);
    }

    private CraftPattern<K> diagnosticRouteWithShared(
            long demand,
            List<CraftPattern<K>> ordered,
            Object[] shared,
            Supplier<Map<K, Long>> diagnosticUnitCosts) {
        if (shared.length == 0 && diagnosticUnitCosts == null) {
            return ordered.get(0);
        }
        CraftPattern<K> best = ordered.get(0);
        for (int i = 1, size = ordered.size(); i < size; i++) {
            CraftPattern<K> candidate = ordered.get(i);
            int sharedComparison = shared.length == 0
                    ? 0
                    : compareSharedInputs(candidate, best, demand, shared);
            if (sharedComparison < 0) {
                best = candidate;
            } else if (sharedComparison == 0 && diagnosticUnitCosts != null) {
                long candCost;
                long bestCost;
                if (diagnosticUnitCosts instanceof LazyDiagnosticUnitCosts lazy) {
                    candCost = lazy.rawCost(candidate, demand);
                    bestCost = lazy.rawCost(best, demand);
                } else {
                    Map<K, Long> costs = diagnosticUnitCosts.get();
                    candCost = diagnosticRawCost(candidate, demand, costs);
                    bestCost = diagnosticRawCost(best, demand, costs);
                }
                if (candCost < bestCost) {
                    best = candidate;
                }
            }
        }
        return best;
    }

    /** One linear pass shares this cost sweep only after an unresolved route needs its tie-break. */
    private final class LazyDiagnosticUnitCosts implements Supplier<Map<K, Long>> {
        private final List<K> order;
        private Map<K, Long> costs;
        private long[] costsById;
        private Map<K, Integer> costIdMap;
        private boolean costIdMapPrimitive;
        private Object[] indexedKeys;
        private boolean computed;

        private LazyDiagnosticUnitCosts(List<K> order) {
            this.order = order;
        }

        private void ensureComputed() {
            if (computed) return;
            int n = order.size();
            long[] arr = new long[n];
            Arrays.fill(arr, Sat.SAT);
            boolean hasAny = false;
            Map<K, Integer> idMap;
            boolean idMapPrimitive = false;
            List<CraftPattern<K>>[] byId = null;
            Object[] keysArr = null;
            if (preparedGraph != null && preparedGraph.itemToId != null) {
                if (order == preparedGraph.order) {
                    idMap = preparedGraph.itemToId;
                    idMapPrimitive = preparedGraph.itemToIdPrimitive;
                    byId = preparedGraph.patternsById;
                    keysArr = preparedGraph.orderItems;
                } else if (order == preparedGraph.byproductSchedule.order()) {
                    idMap = preparedGraph.replayItemToId();
                    idMapPrimitive = preparedGraph.replayItemToIdPrimitive();
                    byId = preparedGraph.replayPatternsById();
                    keysArr = preparedGraph.replayItems();
                } else {
                    idMap = null;
                }
            } else {
                idMap = null;
            }
            if (idMap != null && byId != null && byId.length == n) {
                boolean isOrder = order == preparedGraph.order;
                long[] cachedArr = preparedGraph.cachedDiagnosticUnitCosts(isOrder);
                if (cachedArr != null) {
                    this.indexedKeys = keysArr;
                    this.costsById = cachedArr.length == 0 ? null : cachedArr;
                    this.costIdMap = idMap;
                    this.costIdMapPrimitive = idMapPrimitive;
                    if (cachedArr.length == 0) this.costs = Map.of();
                    this.computed = true;
                    return;
                }
                for (int i = n - 1; i >= 0; i--) {
                    order.get(i);
                    List<CraftPattern<K>> patterns = byId[i];
                    int pLen = patterns.size();
                    if (pLen == 0) {
                        arr[i] = 1L;
                        hasAny = true;
                        continue;
                    }
                    if (!hasAny) continue;
                    long best = Sat.SAT;
                    for (int p = 0; p < pLen; p++) {
                        best = Math.min(best, diagnosticRawCostIndexed(patterns.get(p), 1L, arr, idMap, idMapPrimitive));
                    }
                    if (best < Sat.SAT) {
                        arr[i] = best;
                    }
                }
                preparedGraph.storeDiagnosticUnitCosts(isOrder, hasAny ? arr : PreparedGraph.EMPTY_DIAG_COSTS);
                this.indexedKeys = keysArr;
            } else {
                idMap = Maps.newHashMapWithExpectedSize(n);
                for (int i = n - 1; i >= 0; i--) {
                    K item = order.get(i);
                    List<CraftPattern<K>> patterns = patternsByOutput.getOrDefault(item, List.of());
                    int pLen = patterns.size();
                    if (pLen == 0) {
                        arr[i] = 1L;
                        idMap.put(item, i);
                        hasAny = true;
                        continue;
                    }
                    if (!hasAny) continue;
                    long best = Sat.SAT;
                    for (int p = 0; p < pLen; p++) {
                        best = Math.min(best, diagnosticRawCostIndexed(patterns.get(p), 1L, arr, idMap, false));
                    }
                    if (best < Sat.SAT) {
                        arr[i] = best;
                        idMap.put(item, i);
                    }
                }
                this.indexedKeys = null;
            }
            this.costsById = hasAny ? arr : null;
            this.costIdMap = idMap;
            this.costIdMapPrimitive = idMapPrimitive;
            if (!hasAny) this.costs = Map.of();
            this.computed = true;
        }

        private long rawCost(CraftPattern<K> pattern, long demand) {
            ensureComputed();
            if (costsById == null) return Sat.SAT;
            return diagnosticRawCostIndexed(pattern, demand, costsById, costIdMap, costIdMapPrimitive);
        }

        @Override
        @SuppressWarnings("unchecked")
        public Map<K, Long> get() {
            if (costs != null) return costs;
            ensureComputed();
            if (costsById == null) {
                costs = Map.of();
                return costs;
            }
            Map<K, Long> materialized = Maps.newHashMapWithExpectedSize(costIdMap.size());
            if (indexedKeys != null) {
                for (int i = 0, len = costsById.length; i < len; i++) {
                    long c = costsById[i];
                    if (c < Sat.SAT) materialized.put((K) indexedKeys[i], c);
                }
            } else {
                for (Map.Entry<K, Integer> entry : costIdMap.entrySet()) {
                    long c = costsById[entry.getValue().intValue()];
                    if (c < Sat.SAT) materialized.put(entry.getKey(), c);
                }
            }
            costs = materialized;
            return costs;
        }
    }

    /**
     * Bottom-up raw-material cost used only to choose a concrete missing route when every recipe has
     * zero executable capacity. It never changes feasibility or credits unavailable material. Stateful
     * inputs and byproducts stay on the established route order because their startup/reuse semantics
     * cannot be represented by an additive raw cost.
     */
    private Map<K, Long> diagnosticUnitCosts(List<K> order) {
        return new LazyDiagnosticUnitCosts(order).get();
    }

    private long diagnosticRawCostIndexed(
            CraftPattern<K> pattern, long demand, long[] costsById, Map<K, Integer> idMap, boolean idMapPrimitive) {
        if (!pattern.byproducts().isEmpty()) {
            return Sat.SAT;
        }
        long firings = Sat.ceilDiv(demand, pattern.outputAmount());
        long total = 0L;
        var inputs = pattern.inputs();
        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
            CraftInput<K> input = inputs.get(s);
            if (input.returned() || input.remainder() != null) {
                return Sat.SAT;
            }
            int id = lookupId(idMap, idMapPrimitive, input.key());
            if (id < 0) {
                return Sat.SAT;
            }
            long unitCost = costsById[id];
            if (unitCost >= Sat.SAT) {
                return Sat.SAT;
            }
            total = Sat.add(total, Sat.mul(input.unitsFor(firings), unitCost));
        }
        return total;
    }

    private long diagnosticRawCost(
            CraftPattern<K> pattern, long demand, Map<K, Long> diagnosticUnitCosts) {
        if (diagnosticUnitCosts.isEmpty() || !pattern.byproducts().isEmpty()) {
            return Sat.SAT;
        }
        long firings = Sat.ceilDiv(demand, pattern.outputAmount());
        long total = 0L;
        var inputs = pattern.inputs();
        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
            CraftInput<K> input = inputs.get(s);
            if (input.returned() || input.remainder() != null) {
                return Sat.SAT;
            }
            Long unitCost = diagnosticUnitCosts.get(input.key());
            if (unitCost == null) {
                return Sat.SAT;
            }
            total = Sat.add(total, Sat.mul(input.unitsFor(firings), unitCost));
        }
        return total;
    }

    /**
     * Compare material draws componentwise. The previous comparison used the pair
     * (max(0, units - available), units), which has exactly the same order as units.
     */
    @SuppressWarnings("unchecked")
    private static <K> int compareSharedInputs(
            CraftPattern<K> candidate,
            CraftPattern<K> current,
            long demand,
            Object[] shared) {
        boolean less = false;
        boolean more = false;
        for (int i = 0, len = shared.length; i < len; i++) {
            K key = (K) shared[i];
            long candidateUnits = routeInputUnits(candidate, key, demand);
            long currentUnits = routeInputUnits(current, key, demand);
            less |= candidateUnits < currentUnits;
            more |= candidateUnits > currentUnits;
            if (less && more) return 0;
        }
        return less ? -1 : more ? 1 : 0;
    }

    private static <K> long routeInputUnits(
            CraftPattern<K> pattern, K key, long outputDemand) {
        long firings = Sat.ceilDiv(outputDemand, pattern.outputAmount());
        long total = 0L;
        var inputs = pattern.inputs();
        for (int slot = 0; slot < inputs.size(); slot++) {
            CraftInput<K> input = inputs.get(slot);
            if (!input.returned() && input.key().equals(key)) {
                total = Sat.add(total, input.unitsFor(firings));
            }
        }
        return total;
    }

    private void fireLinear(K x, CraftPattern<K> r, long t, long consumedOwn,
                            Map<K, Long> need, Map<K, Long> bp,
                            Map<K, Long> returnedSeedReserve,
                            Map<CraftPattern<K>, Long> fired) {
        long previousFirings = fired.getOrDefault(r, 0L);
        fired.merge(r, t, Sat::add);
        var inputs = r.inputs();
        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
            CraftInput<K> in = inputs.get(s);
            long amt = in.unitsFor(t); // closed form: normal=amount·t, catalyst=amount, finite-use=amount·ceil(t/uses)
            if (in.returned()
                    && in.uses() == CraftInput.INFINITE_USES
                    && in.reusableStockSource() == null) {
                long previousReserve = returnedSeedReserve.getOrDefault(in.key(), 0L);
                if (amt > previousReserve) {
                    need.merge(in.key(), amt - previousReserve, Sat::add);
                    returnedSeedReserve.put(in.key(), amt);
                }
            } else {
                need.merge(in.key(), amt, Sat::add);
            }
        }
        Map<K, Long> bootstrapReserves = linearContainerBootstrapReserves.isEmpty()
                ? Map.of() : linearContainerBootstrapReserves.getOrDefault(r, Map.of());
        if (!bootstrapReserves.isEmpty()) {
            bootstrapReserveScratch.clear();
            bootstrapReserveScratch.putAll(bootstrapReserves);
            bootstrapReserves = bootstrapReserveScratch;
            bootstrapReserves.replaceAll((key, reserve) -> Math.max(
                    0L, reserve - Math.min(
                            reserve, Sat.mul(byproductAmount(r, key), previousFirings))));
        }
        var byproducts = r.byproducts();
        for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
            CraftOutput<K> out = byproducts.get(b);
            if (mayReuseByproduct(r, out.key())) {
                long produced = Sat.mul(out.amount(), t);
                long withheld = bootstrapReserves.isEmpty() ? 0L
                        : Math.min(produced, bootstrapReserves.getOrDefault(out.key(), 0L));
                if (withheld > 0) {
                    bootstrapReserves.put(out.key(), bootstrapReserves.get(out.key()) - withheld);
                }
                if (produced > withheld) {
                    bp.merge(out.key(), produced - withheld, Sat::add);
                }
            }
        }
        long surplus = Sat.mul(t, r.outputAmount()) - consumedOwn;
        if (surplus > 0) {
            bp.merge(x, surplus, Sat::add);
        }
    }

    /** capRemaining(input) = static capacity − already-reserved demand; combined over a recipe's inputs. */
    private long capRemainingVia(CraftPattern<K> r, Map<K, Long> need) {
        long bound = Sat.SAT;
        var inputs = r.inputs();
        for (int slot = 0; slot < inputs.size(); slot++) {
            CraftInput<K> in = inputs.get(slot);
            long cr = Math.max(0L, capacity.getOrDefault(in.key(), 0L) - need.getOrDefault(in.key(), 0L));
            bound = Math.min(bound, in.firingsFrom(cr));
            if (bound == 0) {
                return 0;
            }
        }
        return Sat.mul(bound, r.outputAmount());
    }

    private long preexistingStockRemainingCapacity(
            CraftPattern<K> pattern, Map<K, Long> need) {
        long bound = Sat.SAT;
        var inputs = pattern.inputs();
        for (int slot = 0; slot < inputs.size(); slot++) {
            CraftInput<K> input = inputs.get(slot);
            long remaining = Math.max(
                    0L, graph.stock(input.key()) - need.getOrDefault(input.key(), 0L));
            bound = Math.min(bound, input.firingsFrom(remaining));
            if (bound == 0) return 0L;
        }
        return Sat.mul(bound, pattern.outputAmount());
    }

    private List<CraftPattern<K>> groupedCapacityOrder(
            List<CraftPattern<K>> patterns,
            ToLongFunction<CraftPattern<K>> totalCapacity,
            ToLongFunction<CraftPattern<K>> directStockCapacity) {
        var small = CapacityRouteOrder.smallOrder(patterns, totalCapacity);
        if (small != null) return small;
        if (capacityOrderScratch == null) capacityOrderScratch = new CapacityRouteOrder<>();
        return capacityOrderScratch.freeze(patterns, totalCapacity, directStockCapacity);
    }

    private long lget(Map<K, Long> m, K k) {
        Long v = m.get(k);
        return v == null ? 0L : v;
    }

    /**
     * @param commitFailure whether an exhausted route must commit its greedy partial plan and concrete
     *                      missing leaves. Speculative parents pass {@code false}: they only need a
     *                      non-zero result before rolling the branch back.
     * @return the amount of {@code x} that could not be obtained
     */
    private long obtain(K x, long d, boolean commitFailure) {
        PlanningCancellation.check();
        if (d <= 0) {
            return 0;
        }
        int xId = indexedRecursive ? recItemId(x) : -1;
        bumpGrossDemand(xId, x, d);
        if (hasSelfReturnedSeeds) reserveSelfSeed(xId, x);
        if (!feedbackSeedBootstraps.isEmpty()) reserveFeedbackSeedOutput(xId, x, d);
        boolean isFixed = !fixedFallbackItems.isEmpty() && fixedFallbackItems.contains(x);
        long reservedProduction = isFixed
                ? minimumPrimaryAllocation(x, fixedFiringQuota) : 0L;
        d -= drawPools(xId, x, Math.max(0L, d - reservedProduction));
        if (d <= 0) {
            return 0;
        }

        // This is a branch-local safety guard. Report only the unstocked remainder as missing so the
        // parent may roll this branch back and try another route; never invalidate unrelated nodes.
        // Exact firing quotas still require recursive input acquisition and must obey it as well.
        if (depth >= MAX_OBTAIN_DEPTH) {
            if (commitFailure) addMissing(xId, x, d);
            return d;
        }

        if (isFixed) {
            return obtainFixedComponent(x, d, commitFailure);
        }

        List<CraftPattern<K>> ps = patternsByOutput.getOrDefault(x, List.of());
        if (ps.isEmpty()) {
            if (commitFailure) addMissing(xId, x, d);
            return d;
        }

        // An uncontended cone needs no route search: resolve it with one topological demand
        // aggregation instead of per-edge recursion. Recursion multiplies obtain() calls by the
        // number of root-to-node paths (exponential when a deep chain's tiers share nodes), so the
        // recursive search below is reserved for genuinely contended nodes.
        if (isAggregable(xId, x)) {
            return obtainAggregate(x, d, commitFailure);
        }

        // Depth is part of the proof identity: a route rejected only because it reached the stack
        // guard must remain eligible when the same node is later reached through a shorter parent path.
        SearchFailure<K> failureKey = new SearchFailure<>(x, d, availabilityState, depth);
        if (!commitFailure && failedSpeculativeSearches.contains(failureKey)) {
            diagnostics.recordFailureMemoHit();
            return d;
        }

        // Stateful/cyclic boundaries cannot use the aggregate sweep and therefore need their own
        // bounded resolution guard. This is deliberately separate from alternative-search work: a
        // single returned seed or container is deterministic and must not consume search budget.
        if (!diagnostics.tryConsumeResolutionWork()) {
            return commitFailure ? commitBudgetFallback(x, d) : d;
        }

        if (processed < Integer.MAX_VALUE) {
            processed++;
        }

        // A single recipe needs no alternate search, but its descendants still resolve their own
        // contention normally. It consumes resolution work above, never alternative-search work.
        if (ps.size() == 1) {
            long unmet = fire(x, ps.get(0), d, !commitFailure);
            if (!commitFailure && unmet > 0
                    && !searchBudget.exhausted() && !diagnostics.resolutionExhausted()) {
                failedSpeculativeSearches.add(failureKey);
            }
            return unmet;
        }

        List<CraftPattern<K>> distinctBranches = distinctMaterialBranchesForItem(x);
        if (distinctBranches.size() == 1) {
            // There is no materially different alternative to discover. Commit the representative
            // once instead of speculatively expanding it, rolling it back, and expanding it again.
            long unmet = fire(x, distinctBranches.get(0), d, !commitFailure);
            if (!commitFailure && unmet > 0
                    && !searchBudget.exhausted() && !diagnostics.resolutionExhausted()) {
                failedSpeculativeSearches.add(failureKey);
            }
            return unmet;
        }

        // Only a materially contended node reaches this point. Once alternative-search work is
        // exhausted, finish its selected capacity-first route through the separately bounded tail.
        if (searchBudget.exhausted()) {
            return commitFailure ? commitBudgetFallback(x, d) : d;
        }

        int v = getVisit(xId, x);
        if (v >= visitCap) {
            diagnostics.recordHotNodeVisit();
            return obtainHot(x, d, commitFailure, failureKey);
        }
        setVisit(xId, x, v + 1);

        for (int i = 0, n = distinctBranches.size(); i < n; i++) {
            CraftPattern<K> r = distinctBranches.get(i);
            if (hasProvenDirectConsumableShortfall(r, d)) {
                continue;
            }
            if (!searchBudget.tryConsume()) {
                return commitFailure ? commitBestEffort(distinctBranches, x, d) : d;
            }
            int mark = trail.size();
            long beforeMissing = missingTotal;
            long unmet = fire(x, r, d, true);
            if (searchBudget.exhausted() || diagnostics.resolutionExhausted()) {
                rollback(mark);
                return commitFailure ? commitBestEffort(distinctBranches, x, d) : d;
            }
            if (unmet == 0 && missingTotal == beforeMissing) {
                return unmet; // this recipe satisfied d without introducing any shortfall
            }
            rollback(mark); // restores pool/firings/missing(+total); try the next recipe
        }
        if (!commitFailure) {
            failedSpeculativeSearches.add(failureKey);
            return d;
        }
        // Root/final route: commit the highest-capacity one and record its concrete missing leaves.
        return commitBestEffort(distinctBranches, x, d);
    }

    /**
     * Recursive counterpart of the pinned linear replay. It consumes only the remaining firing
     * quotas proven for this independent exact component, so search in a wide sibling cannot reopen
     * or overwrite the component's route allocation. Quota writes use the ordinary trail and are
     * therefore rollback-safe if an unresolved ancestor is speculative.
     */
    private long obtainFixedComponent(K output, long demand, boolean commitFailure) {
        if (processed < Integer.MAX_VALUE) {
            processed++;
        }
        long remaining = demand;
        long inputUnmet = 0L;
        List<CraftPattern<K>> fixedOrder = new ArrayList<>(
                patternsByOutput.getOrDefault(output, List.of()));
        // A self-output gain macro must acquire its seed before an alternative producer's output can
        // be counted as finished target demand. Stable sorting changes only that startup boundary;
        // ordinary patterns retain graph/preference order.
        fixedOrder.sort((left, right) -> Boolean.compare(
                hasInfiniteReturnedSeed(right), hasInfiniteReturnedSeed(left)));
        if (fixedBatchReplayOutputs.contains(output)) {
            return obtainAllocatedFixedComponent(output, demand, commitFailure, fixedOrder);
        }
        for (CraftPattern<K> pattern : fixedOrder) {
            long quota = get(fixedFiringQuota, pattern);
            if (quota <= 0L || remaining <= 0L) {
                continue;
            }
            long times = Math.min(quota, Sat.ceilDiv(remaining, pattern.outputAmount()));
            long produced = Sat.mul(times, pattern.outputAmount());
            long requested = Math.min(remaining, produced);
            put(fixedFiringQuota, pattern, quota - times);
            long unmet = fire(output, pattern, requested, !commitFailure);
            inputUnmet = Sat.add(inputUnmet, unmet);
            remaining -= requested;
            if (!commitFailure && unmet > 0L) {
                return Sat.add(inputUnmet, remaining);
            }
        }
        // Acquiring a selected recipe's inputs can materialize another part of this very request
        // as a byproduct. Consume that newly available pool before diagnosing the unmet suffix.
        if (remaining > 0L && fixedByproductReplayItems.contains(output))
            remaining -= drawPools(output, remaining);
        if (remaining > 0L) {
            if (commitFailure) {
                addMissing(output, remaining);
            }
            inputUnmet = Sat.add(inputUnmet, remaining);
        }
        return inputUnmet;
    }

    /**
     * Replays every selected pure-material route with the same minimum-primary allocation used by
     * {@link #allocateFixedLinear}. This is necessary for batch recipes: sequentially satisfying the
     * whole primary demand with the first routes can otherwise leave a selected later route unfired,
     * so its solver-promised byproducts never enter the real ordered pool.
     */
    private long obtainAllocatedFixedComponent(
            K output,
            long demand,
            boolean commitFailure,
            List<CraftPattern<K>> fixedOrder) {
        long primaryProduced = 0L;
        for (CraftPattern<K> pattern : fixedOrder)
            primaryProduced = Sat.add(primaryProduced, Sat.mul(
                    get(fixedFiringQuota, pattern), pattern.outputAmount()));
        long primaryDemand = Math.min(demand, primaryProduced);
        List<FixedPatternAllocation<K>> selected =
                fixedPatternAllocations(primaryDemand, fixedOrder, fixedFiringQuota);
        if (selected.isEmpty()) {
            if (commitFailure) {
                addMissing(output, demand);
            }
            return demand;
        }

        long inputUnmet = 0L;
        for (FixedPatternAllocation<K> allocation : selected) {
            CraftPattern<K> pattern = allocation.pattern();
            put(fixedFiringQuota, pattern,
                    get(fixedFiringQuota, pattern) - allocation.times());
            long unmet = fire(output, pattern, allocation.allocated, !commitFailure);
            inputUnmet = Sat.add(inputUnmet, unmet);
            if (!commitFailure && unmet > 0L) {
                return inputUnmet;
            }
        }
        long remaining = demand - primaryDemand;
        if (remaining > 0L) remaining -= drawPools(output, remaining);
        if (remaining > 0L && commitFailure) addMissing(output, remaining);
        return Sat.add(inputUnmet, remaining);
    }

    private static <K> boolean hasInfiniteReturnedSeed(CraftPattern<K> pattern) {
        var inputs = pattern.inputs();
        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
            CraftInput<K> input = inputs.get(s);
            if (input.returned() && input.uses() == CraftInput.INFINITE_USES) {
                return true;
            }
        }
        return false;
    }

    /**
     * A node revisited under many parent alternatives is re-ranked against the exact current pools.
     * Every materially distinct route remains eligible: the plan-wide work budget, rather than a
     * per-node candidate cutoff, is the only search bound.
     */
    private long obtainHot(
            K x, long d, boolean commitFailure, SearchFailure<K> failureKey) {
        List<CraftPattern<K>> distinctBranches = hotRouteOrder(x);
        if (searchBudget.exhausted()) {
            return commitFailure ? commitBestEffort(distinctBranches, x, d) : d;
        }
        for (int i = 0, n = distinctBranches.size(); i < n; i++) {
            CraftPattern<K> route = distinctBranches.get(i);
            if (hasProvenDirectConsumableShortfall(route, d)) {
                continue;
            }
            if (!searchBudget.tryConsume()) {
                return commitFailure ? commitBestEffort(distinctBranches, x, d) : d;
            }
            int mark = trail.size();
            long beforeMissing = missingTotal;
            long unmet = fire(x, route, d, true);
            if (searchBudget.exhausted() || diagnostics.resolutionExhausted()) {
                rollback(mark);
                return commitFailure ? commitBestEffort(distinctBranches, x, d) : d;
            }
            if (unmet == 0 && missingTotal == beforeMissing) {
                return 0L;
            }
            rollback(mark);
        }
        if (!commitFailure) {
            failedSpeculativeSearches.add(failureKey);
            return d;
        }
        return commitBestEffort(distinctBranches, x, d);
    }

    /**
     * Re-ranks the immutable capacity order using the inventory/byproduct pools of this exact branch.
     * Only ordinary DAG material edges participate in the dynamic estimate; returned/reusable inputs
     * retain their already-proven static score because their availability has separate reservation
     * semantics. Sorting is stable, so equal estimates preserve the caller-defined preference order.
     */
    private List<CraftPattern<K>> hotRouteOrder(K x) {
        List<CraftPattern<K>> cached = distinctMaterialBranchesForItem(x);
        int count = cached.size();
        if (count < 2) {
            return cached;
        }
        long[] scores = ensureHotRouteScores(count);
        int memoEpoch = prepareHotCapMemoEpoch();
        boolean alreadyDescending = true;
        for (int i = 0; i < count; i++) {
            int evalEpoch = prepareHotCapEvalEpoch();
            long score = currentCapacityVia(cached.get(i), memoEpoch, evalEpoch);
            if (searchBudget.exhausted()) {
                return cached;
            }
            scores[i] = score;
            if (i > 0 && score > scores[i - 1]) {
                alreadyDescending = false;
            }
        }
        if (alreadyDescending) {
            return cached;
        }
        return sortHotRoutesDescending(cached, scores, count);
    }

    private long[] ensureHotRouteScores(int count) {
        long[] scores = hotRouteScoresScratch;
        if (scores == null || scores.length < count) {
            scores = new long[Math.max(16, count)];
            hotRouteScoresScratch = scores;
        }
        return scores;
    }

    private int prepareHotCapMemoEpoch() {
        if (hotCapOverflowMemo != null && !hotCapOverflowMemo.isEmpty()) {
            hotCapOverflowMemo.clear();
        }
        if (!indexedRecursive) {
            return 0;
        }
        if (hotCapMemoStampPages == null) {
            int itemPages = (recIndex.items.length + REC_ITEM_MASK) >>> REC_ITEM_SHIFT;
            hotCapMemoStampPages = new int[itemPages][];
            hotCapMemoValuePages = new long[itemPages][];
            hotCapEvalStampPages = new int[itemPages][];
        }
        int next = ++hotCapMemoEpoch;
        if (next == 0) {
            clearStampPages(hotCapMemoStampPages);
            hotCapMemoEpoch = 1;
            return 1;
        }
        return next;
    }

    private int prepareHotCapEvalEpoch() {
        if (hotCapOverflowEval != null && !hotCapOverflowEval.isEmpty()) {
            hotCapOverflowEval.clear();
        }
        if (!indexedRecursive) {
            return 0;
        }
        int next = ++hotCapEvalEpoch;
        if (next == 0) {
            clearStampPages(hotCapEvalStampPages);
            hotCapEvalEpoch = 1;
            return 1;
        }
        return next;
    }

    private static void clearStampPages(int[][] pages) {
        if (pages == null) return;
        for (int i = 0; i < pages.length; i++) {
            if (pages[i] != null) Arrays.fill(pages[i], 0);
        }
    }

    @SuppressWarnings("unchecked")
    static <K> List<CraftPattern<K>> sortHotRoutesDescending(
            List<CraftPattern<K>> cached, long[] scores, int count) {
        CraftPattern<K>[] arr = (CraftPattern<K>[]) new CraftPattern<?>[count];
        for (int i = 0; i < count; i++) {
            arr[i] = cached.get(i);
        }
        if (count <= 32) {
            for (int i = 1; i < count; i++) {
                CraftPattern<K> route = arr[i];
                long score = scores[i];
                int j = i - 1;
                while (j >= 0 && scores[j] < score) {
                    arr[j + 1] = arr[j];
                    scores[j + 1] = scores[j];
                    j--;
                }
                arr[j + 1] = route;
                scores[j + 1] = score;
            }
            return Arrays.asList(arr);
        }
        return mergeSortHotRoutesDescending(arr, scores, count);
    }

    @SuppressWarnings("unchecked")
    private static <K> List<CraftPattern<K>> mergeSortHotRoutesDescending(
            CraftPattern<K>[] arr, long[] scores, int count) {
        CraftPattern<K>[] tmpArr = (CraftPattern<K>[]) new CraftPattern<?>[count];
        long[] tmpScores = new long[count];
        CraftPattern<K>[] srcA = arr;
        CraftPattern<K>[] dstA = tmpArr;
        long[] srcS = scores;
        long[] dstS = tmpScores;
        for (int width = 1; width < count; width <<= 1) {
            for (int left = 0; left < count; left += width << 1) {
                int mid = Math.min(left + width, count);
                int right = Math.min(left + (width << 1), count);
                int l = left, r = mid, out = left;
                while (l < mid && r < right) {
                    if (srcS[l] >= srcS[r]) {
                        dstA[out] = srcA[l];
                        dstS[out++] = srcS[l++];
                    } else {
                        dstA[out] = srcA[r];
                        dstS[out++] = srcS[r++];
                    }
                }
                while (l < mid) {
                    dstA[out] = srcA[l];
                    dstS[out++] = srcS[l++];
                }
                while (r < right) {
                    dstA[out] = srcA[r];
                    dstS[out++] = srcS[r++];
                }
            }
            CraftPattern<K>[] swapA = srcA; srcA = dstA; dstA = swapA;
            long[] swapS = srcS; srcS = dstS; dstS = swapS;
        }
        return Arrays.asList(srcA);
    }

    /**
     * Consumable-bound no-good proof for this exact rollback-restored pool. Full material footprints
     * need not match: {@code 5 A + 8 C} and {@code 4 B + 8 C} are both impossible when fewer than
     * {@code 8 C} remain and C has no producer. Quantity is aggregated across duplicate slots, so a
     * route needing only one available C is never pruned by another route's eight-C shortfall.
     *
     * <p>Only ordinary, directly consumed raw leaves participate. Returned/reusable inputs and
     * craftable intermediates keep their normal reservation and recursive-search semantics.
     */
    private boolean hasProvenDirectConsumableShortfall(CraftPattern<K> pattern, long demand) {
        Map<CraftPattern<K>, Map<K, Long>> index = directRawConsumablesByPattern;
        if (index == null) {
            index = preparedGraph != null
                    ? preparedGraph.directRawConsumables()
                    : PlannerGraphHelpers.buildDirectRawConsumables(orderPatternsById, orderItemToId, orderItemToIdPrimitive, patternsByOutput);
            directRawConsumablesByPattern = index;
        }
        Map<K, Long> direct = index.get(pattern);
        if (direct == null || direct.isEmpty()) return false;
        long times = Sat.ceilDiv(demand, pattern.outputAmount());
        for (Map.Entry<K, Long> entry : direct.entrySet()) {
            long required = Sat.mul(entry.getValue(), times);
            K key = entry.getKey();
            ConsumableProofState<K> state =
                    new ConsumableProofState<>(key, availabilityState);
            Long unavailableFrom = provenDirectConsumableShortfalls.get(state);
            if (unavailableFrom != null && required >= unavailableFrom) {
                return true;
            }
            int id = indexedRecursive ? recItemId(key) : -1;
            long available = Sat.add(
                    getStockLeft(id, key), getBpPool(id, key));
            if (available < required) {
                provenDirectConsumableShortfalls.merge(state, required, Math::min);
                return true;
            }
        }
        return false;
    }

    private Map<K, Long> directRawConsumables(CraftPattern<K> pattern) {
        K firstKey = null;
        long firstAmount = 0L;
        Map<K, Long> perFiring = null;
        for (CraftInput<K> input : pattern.inputs()) {
            if (input.returned() || input.reusableStockSource() != null
                    || !patternsByOutput.getOrDefault(input.key(), List.of()).isEmpty()) continue;
            if (perFiring != null) {
                perFiring.merge(input.key(), input.amount(), Sat::add);
            } else if (firstKey == null) {
                firstKey = input.key();
                firstAmount = input.amount();
            } else if (firstKey.equals(input.key())) {
                firstAmount = Sat.add(firstAmount, input.amount());
            } else {
                perFiring = new HashMap<>();
                perFiring.put(firstKey, firstAmount);
                perFiring.put(input.key(), input.amount());
            }
        }
        if (perFiring != null) return Map.copyOf(perFiring);
        return firstKey == null ? Map.of() : Map.of(firstKey, firstAmount);
    }

    private long currentCapacityVia(
            CraftPattern<K> pattern,
            int memoEpoch,
            int evalEpoch) {
        if (indexedRecursive) {
            Integer pidObj = recIndex.patternToId.get(pattern);
            if (pidObj != null) {
                return currentCapacityViaPid(pidObj.intValue(), memoEpoch, evalEpoch);
            }
        }
        diagnostics.recordDynamicCapacityEvaluation();
        if (!searchBudget.tryConsume()) {
            return 0L;
        }
        long bound = Sat.SAT;
        var inputs = pattern.inputs();
        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
            CraftInput<K> input = inputs.get(s);
            if (input.returned() || input.reusableStockSource() != null) {
                return capacityScore(pattern);
            }
            long available = currentCapacity(input.key(), memoEpoch, evalEpoch);
            bound = Math.min(bound, input.firingsFrom(available));
            if (bound == 0) {
                return 0L;
            }
        }
        return Sat.mul(bound, pattern.outputAmount());
    }

    private long currentCapacityViaPid(int pid, int memoEpoch, int evalEpoch) {
        diagnostics.recordDynamicCapacityEvaluation();
        if (!searchBudget.tryConsume()) {
            return 0L;
        }
        int[] inIds = recIndex.patternInputItemIds(pid);
        int pPage = pid >>> RecursiveIndex.PAGE_SHIFT;
        int pOff = pid & RecursiveIndex.PAGE_MASK;
        long[] inAmts = recIndex.patternInputAmtPages[pPage][pOff];
        long bound = Sat.SAT;
        for (int s = 0, sLen = inIds.length; s < sLen; s++) {
            long amt = inAmts[s];
            if (amt < 0L) {
                return capacityScore(recIndex.patterns[pid]);
            }
            int inId = inIds[s];
            long available = inId >= 0
                    ? currentCapacityById(inId, memoEpoch, evalEpoch)
                    : currentCapacityOverflow(recIndex.patterns[pid].inputs().get(s).key(), memoEpoch, evalEpoch);
            long firings = available / amt;
            if (firings < bound) {
                bound = firings;
                if (bound == 0L) {
                    return 0L;
                }
            }
        }
        return Sat.mul(bound, recIndex.patternOutputAmtPages[pPage][pOff]);
    }

    @SuppressWarnings("unchecked")
    private long currentCapacityById(int id, int memoEpoch, int evalEpoch) {
        int page = id >>> REC_ITEM_SHIFT;
        int off = id & REC_ITEM_MASK;
        int[] ms = hotCapMemoStampPages[page];
        if (ms != null && ms[off] == memoEpoch) {
            return hotCapMemoValuePages[page][off];
        }
        K key = (K) recIndex.items[id];
        long immediate = Sat.add(getStockLeft(id, key), getBpPool(id, key));
        int[] es = hotCapEvalStampPages[page];
        if (es != null && es[off] == evalEpoch) {
            return immediate;
        }
        if (es == null) {
            es = new int[REC_ITEM_SIZE];
            hotCapEvalStampPages[page] = es;
        }
        es[off] = evalEpoch;
        long bestCrafted = 0L;
        if (id < recIndex.patternsByItemId.length) {
            int[] pids = recIndex.patternIdsForItem(id);
            for (int p = 0, pLen = pids.length; p < pLen; p++) {
                bestCrafted = Math.max(
                        bestCrafted,
                        currentCapacityViaPid(pids[p], memoEpoch, evalEpoch));
                if (searchBudget.exhausted()) {
                    es[off] = 0;
                    return immediate;
                }
                if (Sat.isSaturated(bestCrafted)) {
                    break;
                }
            }
        } else {
            bestCrafted = currentCapacityOverflowPatterns(key, memoEpoch, evalEpoch);
            if (searchBudget.exhausted()) {
                es[off] = 0;
                return immediate;
            }
        }
        es[off] = 0;
        long result = Sat.add(immediate, bestCrafted);
        storeHotCapMemo(page, off, memoEpoch, result);
        return result;
    }

    private long currentCapacityOverflowPatterns(K key, int memoEpoch, int evalEpoch) {
        long bestCrafted = 0L;
        List<CraftPattern<K>> patterns = patternsByOutput.getOrDefault(key, List.of());
        for (int p = 0, pLen = patterns.size(); p < pLen; p++) {
            bestCrafted = Math.max(
                    bestCrafted,
                    currentCapacityVia(patterns.get(p), memoEpoch, evalEpoch));
            if (searchBudget.exhausted() || Sat.isSaturated(bestCrafted)) {
                break;
            }
        }
        return bestCrafted;
    }

    private long currentCapacity(K key, int memoEpoch, int evalEpoch) {
        int id = indexedRecursive ? recItemId(key) : -1;
        if (id < 0) {
            return currentCapacityOverflow(key, memoEpoch, evalEpoch);
        }
        return currentCapacityById(id, memoEpoch, evalEpoch);
    }

    private void storeHotCapMemo(int page, int off, int memoEpoch, long result) {
        int[] ms = hotCapMemoStampPages[page];
        if (ms == null) {
            ms = new int[REC_ITEM_SIZE];
            hotCapMemoStampPages[page] = ms;
            hotCapMemoValuePages[page] = new long[REC_ITEM_SIZE];
        }
        ms[off] = memoEpoch;
        hotCapMemoValuePages[page][off] = result;
    }

    private long currentCapacityOverflow(K key, int memoEpoch, int evalEpoch) {
        Map<K, Long> memo = hotCapOverflowMemo;
        if (memo != null) {
            Long cached = memo.get(key);
            if (cached != null) {
                return cached.longValue();
            }
        }
        long immediate = Sat.add(getStockLeft(-1, key), getBpPool(-1, key));
        Set<K> evaluating = hotCapOverflowEval;
        if (evaluating == null) {
            evaluating = new HashSet<>();
            hotCapOverflowEval = evaluating;
        }
        if (!evaluating.add(key)) {
            return immediate;
        }
        long bestCrafted = 0L;
        List<CraftPattern<K>> patterns = patternsByOutput.getOrDefault(key, List.of());
        for (int p = 0, pLen = patterns.size(); p < pLen; p++) {
            bestCrafted = Math.max(
                    bestCrafted,
                    currentCapacityVia(patterns.get(p), memoEpoch, evalEpoch));
            if (searchBudget.exhausted()) {
                evaluating.remove(key);
                return immediate;
            }
            if (Sat.isSaturated(bestCrafted)) {
                break;
            }
        }
        evaluating.remove(key);
        long result = Sat.add(immediate, bestCrafted);
        if (memo == null) {
            memo = new HashMap<>();
            hotCapOverflowMemo = memo;
        }
        memo.put(key, result);
        return result;
    }

    private List<CraftPattern<K>> distinctMaterialBranchesForItem(K x) {
        if (preparedGraph != null && orderItemToId != null) {
            int id = lookupId(orderItemToId, orderItemToIdPrimitive, x);
            if (id >= 0) {
                return preparedGraph.distinctMaterialBranchesByOrderId(id, diagnostics);
            }
        }
        return distinctMaterialBranches(capacityOrder(x));
    }

    private List<CraftPattern<K>> distinctMaterialBranches(List<CraftPattern<K>> ordered) {
        if (ordered.size() < 2) {
            return ordered;
        }
        var materialFootprints = preparedGraph.materialFootprints();
        if (materialFootprints.isEmpty()) return ordered;
        Set<Integer> seen = new HashSet<>();
        List<CraftPattern<K>> distinct = new ArrayList<>(ordered.size());
        for (int i = 0; i < ordered.size(); i++) {
            CraftPattern<K> pattern = ordered.get(i);
            Integer footprint = materialFootprints.get(pattern);
            if (footprint == null || seen.add(footprint)) {
                distinct.add(pattern);
            }
        }
        diagnostics.recordEquivalentRoutesPruned(ordered.size() - distinct.size());
        return distinct;
    }

    /**
     * True when {@code y}'s own resolution is fully deterministic: at most one materially distinct
     * route, ordinary consumed inputs only (no catalysts, containers, tools or reusable-stock
     * seeds), no byproducts, and no cycle/feedback bookkeeping. Such a node never benefits from the
     * branching search, so its demand can be folded into an aggregate sweep. Descendants are NOT
     * required to be aggregable — a sweep hands their aggregated demand back to {@link #obtain}.
     */
    private boolean isAggregable(int id, K y) {
        if (!seedOrderedDependencyCone.isEmpty() && seedOrderedDependencyCone.contains(y)) {
            return false;
        }
        if (indexedRecursive && id >= 0) {
            int p = id >>> REC_ITEM_SHIFT;
            int o = id & REC_ITEM_MASK;
            byte[] page = aggregablePages[p];
            if (page != null) {
                byte cached = page[o];
                if (cached != 0) return cached == 2;
            } else {
                aggregablePages[p] = page = new byte[REC_ITEM_SIZE];
            }
            boolean result = computeAggregable(y);
            page[o] = (byte) (result ? 2 : 1);
            return result;
        }
        if (aggregableMemo == null) aggregableMemo = new HashMap<>();
        Boolean cached = aggregableMemo.get(y);
        if (cached != null) {
            return cached;
        }
        boolean result = computeAggregable(y);
        aggregableMemo.put(y, result);
        return result;
    }

    private boolean computeAggregable(K y) {
        if (cutOutputs.contains(y)) {
            return false;
        }
        List<CraftPattern<K>> ps = patternsByOutput.getOrDefault(y, List.of());
        if (ps.isEmpty()) {
            return false; // raw leaf: obtain()'s ordinary path already handles it in O(1)
        }
        if (ps.size() > 1 && isContendedOutput(y)) {
            return false;
        }
        for (int p = 0, pSize = ps.size(); p < pSize; p++) {
            CraftPattern<K> r = ps.get(p);
            if (!r.byproducts().isEmpty()
                    || suppressedPositiveFeedbackOutputs.containsKey(r)
                    || feedbackSeedBootstraps.containsKey(r)
                    || feedbackSeedConverters.containsKey(r)) {
                return false;
            }
            var inputs = r.inputs();
            for (int s = 0, sSize = inputs.size(); s < sSize; s++) {
                CraftInput<K> in = inputs.get(s);
                if (in.returned() || in.remainder() != null || in.reusableStockSource() != null) {
                    return false;
                }
                // A byproduct-feedable input depends on sibling firing order, which the
                // topologically ordered sweep would change; leave such nodes to the recursion.
                if (byproductFeedableKeys().contains(in.key())) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Keys some reachable pattern emits as a byproduct; consumers of these stay on the recursion. */
    private Set<K> byproductFeedableKeys() {
        if (byproductFeedableKeys == null) {
            Set<K> keys = new HashSet<>();
            for (List<CraftPattern<K>> patterns : patternsByOutput.values()) {
                for (int p = 0, pLen = patterns.size(); p < pLen; p++) {
                    var byproducts = patterns.get(p).byproducts();
                    for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
                        keys.add(byproducts.get(b).key());
                    }
                }
            }
            byproductFeedableKeys = keys;
        }
        return byproductFeedableKeys;
    }

    /**
     * Aggregates demand before expanding each uncontended descendant once; other descendants pass
     * their total demand to {@link #obtain}. Trail-logged mutations keep the sweep rollback-safe.
     * The caller already recorded {@code x}'s gross demand, seed reservations and pool draw.
     */
    @SuppressWarnings("unchecked")
    private long obtainAggregate(K x, long d, boolean commitFailure) {
        List<K> aggregateOrder = activeReplayOrder.isEmpty()
                ? preparedGraph.order
                : activeReplayOrder;
        boolean directIndexed = indexedRecursive && recIndex != null && recIndex.replayOrder == aggregateOrder;
        Map<K, Integer> ranks = directIndexed ? recIndex.itemToId : replayRanks();
        boolean ranksPrimitive = directIndexed && recIndex.itemToIdPrimitive;
        int rootRank = lookupId(ranks, ranksPrimitive, x);
        if (rootRank < 0) return 0L;
        int orderSize = aggregateOrder.size();
        if (rootRank >= orderSize) return 0L;
        var need = aggregateDemands;
        aggregateDemands = need == null ? null : need.next;
        if (need == null || need.size < orderSize)
            need = new AggregateDemands(orderSize);
        need.put(rootRank, d);
        var inputRankCache = directIndexed ? null : replayInputRanks(ranks);
        long unmet = 0L;
        boolean hasFixed = !fixedFallbackItems.isEmpty();
        boolean checkSelfSeeds = hasSelfReturnedSeeds;
        boolean checkFeedbackBootstraps = !feedbackSeedBootstraps.isEmpty();
        // Visit only demanded rows, in exactly the same order as the full sweep. All parents
        // still contribute before their shared input is expanded; unrelated rows cost no work.
        try {
            while (!need.isEmpty()) {
                PlanningCancellation.check();
                int rank = need.removeFirst();
                K y = directIndexed ? (K) recIndex.items[rank] : aggregateOrder.get(rank);
                long dy = need.take(rank);
                if (dy <= 0) {
                    continue;
                }
                if (rank != rootRank) {
                    // A boundary owns its pool draw and exact quota reservation. Drawing stock here
                    // first can erase the primary demand that funds a required side output; calling
                    // obtain afterwards also used to record that demand twice.
                    if ((hasFixed && fixedFallbackItems.contains(y))
                            || !isAggregable(directIndexed ? rank : -1, y)) {
                        depth++;
                        long u;
                        try {
                            u = obtain(y, dy, commitFailure);
                        } finally {
                            depth--;
                        }
                        unmet = Sat.add(unmet, u);
                        if (!commitFailure && (u > 0 || searchBudget.exhausted()
                                || diagnostics.resolutionExhausted())) {
                            return unmet;
                        }
                        continue;
                    }
                    int yId = directIndexed ? rank : (indexedRecursive ? recItemId(y) : -1);
                    bumpGrossDemand(yId, y, dy);
                    if (checkSelfSeeds) reserveSelfSeed(yId, y);
                    if (checkFeedbackBootstraps) reserveFeedbackSeedOutput(yId, y, dy);
                    dy -= drawPools(yId, y, dy);
                    if (dy <= 0) continue;
                }
                CraftPattern<K> r;
                int pid;
                if (directIndexed) {
                    pid = recIndex.defaultPatternId(rank);
                    r = recIndex.patterns[pid];
                } else {
                    List<CraftPattern<K>> psy = patternsByOutput.getOrDefault(y, List.of());
                    r = psy.size() == 1 ? psy.get(0) : capacityOrder(y).get(0);
                    pid = -1;
                }
                if (processed < Integer.MAX_VALUE) {
                    processed++;
                }
                long times = Sat.ceilDiv(dy, r.outputAmount());
                if (directIndexed) {
                    bumpFiringById(pid, times);
                } else {
                    bumpFiring(r, times);
                }
                var inputs = r.inputs();
                int[] inRanks;
                if (directIndexed) {
                    inRanks = recIndex.patternInputRanks[pid];
                    if (inRanks == null) {
                        int inLen = inputs.size();
                        inRanks = new int[inLen];
                        for (int slot = 0; slot < inLen; slot++) {
                            int nr = lookupId(ranks, ranksPrimitive, inputs.get(slot).key());
                            inRanks[slot] = nr >= 0 && nr < orderSize ? nr : -1;
                        }
                        recIndex.patternInputRanks[pid] = inRanks;
                    }
                } else {
                    inRanks = inputRankCache.get(r);
                    if (inRanks == null) {
                        int inLen = inputs.size();
                        inRanks = new int[inLen];
                        for (int slot = 0; slot < inLen; slot++) {
                            Integer next = ranks.get(inputs.get(slot).key());
                            inRanks[slot] = next == null ? -1 : next.intValue();
                        }
                        inputRankCache.put(r, inRanks);
                    }
                }
                for (int slot = 0; slot < inRanks.length; slot++) {
                    int next = inRanks[slot];
                    // Match the ordered sweep: earlier or omitted rows cannot be revisited.
                    if (next > rank) need.add(next, inputs.get(slot).unitsFor(times));
                }
                long surplus = Sat.mul(times, r.outputAmount()) - dy;
                if (surplus > 0) {
                    int yId = directIndexed ? rank : (indexedRecursive ? recItemId(y) : -1);
                    bumpBpPool(yId, y, surplus);
                }
            }
            return unmet;
        } finally {
            need.clear();
            need.next = aggregateDemands;
            aggregateDemands = need;
        }
    }

    /** Sparse rank queue; positive amounts also identify ranks already in the primitive int min-heap. */
    static final class AggregateDemands {
        private static final int PAGE_SHIFT = 6;
        private static final int PAGE_MASK = (1 << PAGE_SHIFT) - 1;
        final int size;
        final long[][] amounts;
        private int[] heap = new int[16];
        private int heapSize;
        AggregateDemands next;

        AggregateDemands(int size) {
            this.size = size;
            // Small nested cones allocate amount pages only for the ranks they actually touch.
            amounts = new long[(size + PAGE_MASK) >>> PAGE_SHIFT][];
        }

        private long[] page(int rank) {
            int index = rank >>> PAGE_SHIFT;
            long[] page = amounts[index];
            if (page == null) amounts[index] = page = new long[1 << PAGE_SHIFT];
            return page;
        }

        private void pushHeap(int rank) {
            int i = heapSize++;
            if (i == heap.length) heap = Arrays.copyOf(heap, i << 1);
            while (i > 0) {
                int parent = (i - 1) >>> 1;
                int pv = heap[parent];
                if (pv <= rank) break;
                heap[i] = pv;
                i = parent;
            }
            heap[i] = rank;
        }

        void put(Integer rank, long amount) { put(rank.intValue(), amount); }

        void put(int rank, long amount) {
            long[] page = page(rank);
            int offset = rank & PAGE_MASK;
            if (page[offset] == 0) pushHeap(rank);
            page[offset] = amount;
        }

        void add(Integer rank, long amount) { add(rank.intValue(), amount); }

        void add(int rank, long amount) {
            long[] page = page(rank);
            int offset = rank & PAGE_MASK;
            if (page[offset] == 0) pushHeap(rank);
            page[offset] = Sat.add(page[offset], amount);
        }

        boolean isEmpty() { return heapSize == 0; }

        int removeFirst() {
            int result = heap[0];
            int last = heap[--heapSize];
            if (heapSize > 0) {
                int i = 0, half = heapSize >>> 1;
                while (i < half) {
                    int child = (i << 1) + 1;
                    int right = child + 1;
                    if (right < heapSize && heap[right] < heap[child]) child = right;
                    if (last <= heap[child]) break;
                    heap[i] = heap[child];
                    i = child;
                }
                heap[i] = last;
            }
            return result;
        }

        long take(int rank) {
            long[] page = amounts[rank >>> PAGE_SHIFT];
            int offset = rank & PAGE_MASK;
            long amount = page[offset];
            page[offset] = 0;
            return amount;
        }

        void clear() {
            // Early speculative failure and cancellation can leave unvisited demands.
            for (int i = 0; i < heapSize; i++) {
                int rank = heap[i];
                amounts[rank >>> PAGE_SHIFT][rank & PAGE_MASK] = 0;
            }
            heapSize = 0;
        }
    }

    private Map<K, Integer> replayRanks() {
        if (activeReplayRanks == null) {
            List<K> order = activeReplayOrder.isEmpty() ? preparedGraph.order : activeReplayOrder;
            var ranks = Maps.<K, Integer>newHashMapWithExpectedSize(order.size());
            for (int i = 0, size = order.size(); i < size; i++) {
                PlanningCancellation.check();
                ranks.put(order.get(i), i);
            }
            activeReplayRanks = ranks;
            activeReplayInputRanks = null;
        }
        return activeReplayRanks;
    }

    private IdentityHashMap<CraftPattern<K>, int[]> activeReplayInputRanks;
    private Map<K, Integer> activeReplayInputRanksOwner;

    private IdentityHashMap<CraftPattern<K>, int[]> replayInputRanks(Map<K, Integer> ranks) {
        if (activeReplayInputRanks == null || activeReplayInputRanksOwner != ranks) {
            activeReplayInputRanks = new IdentityHashMap<>();
            activeReplayInputRanksOwner = ranks;
        }
        return activeReplayInputRanks;
    }

    private long commitBudgetFallback(K x, long d) {
        if (!fallbackBudget.tryConsume()) {
            addMissing(x, d);
            return d;
        }
        if (preparedGraph != null && orderItemToId != null) {
            int orderId = lookupId(orderItemToId, orderItemToIdPrimitive, x);
            if (orderId >= 0) {
                List<CraftPattern<K>> routes = preparedGraph.distinctMaterialBranchesByOrderId(orderId, diagnostics);
                if (routes.isEmpty()) {
                    addMissing(x, d);
                    return d;
                }
                CraftPattern<K> selected = routes.size() == 1
                        ? routes.get(0)
                        : diagnosticRouteWithShared(
                                d, routes, preparedGraph.sharedDiagnosticInputsForDistinct(orderId, routes), null);
                return fire(x, selected, d, false);
            }
        }
        List<CraftPattern<K>> routes = distinctMaterialBranchesForItem(x);
        if (routes.isEmpty()) {
            addMissing(x, d);
            return d;
        }
        return commitBestEffort(routes, x, d);
    }

    private long commitBestEffort(List<CraftPattern<K>> ps, K x, long d) {
        CraftPattern<K> selected;
        if (ps.size() <= 1) {
            selected = ps.get(0);
        } else if (preparedGraph != null && orderItemToId != null) {
            int id = lookupId(orderItemToId, orderItemToIdPrimitive, x);
            selected = id >= 0
                    ? diagnosticRouteWithShared(
                            d, ps, preparedGraph.sharedDiagnosticInputsForDistinct(id, ps), null)
                    : diagnosticRoute(d, ps);
        } else {
            selected = diagnosticRoute(d, ps);
        }
        return fire(x, selected, d, false);
    }

    /** Acquire a sibling producer before the inputs supplied by its reusable side outputs. */
    private List<CraftInput<K>> inputAcquisitionOrder(CraftPattern<K> pattern) {
        var inputs = pattern.inputs();
        int inLen = inputs.size();
        if (inLen < 2 || reachableByproductKeys.isEmpty()) {
            return inputs;
        }
        boolean hasFixedByproductReplay = !fixedByproductReplayItems.isEmpty();
        boolean hasFixedFallback = !fixedFallbackItems.isEmpty();
        boolean cacheStatic = !hasFixedByproductReplay && !hasFixedFallback;
        if (cacheStatic && staticInputAcquisitionOrder != null) {
            List<CraftInput<K>> cached = staticInputAcquisitionOrder.get(pattern);
            if (cached != null) return cached;
        }
        boolean relevant = false;
        boolean anyFixedByproduct = false;
        for (int s = 0; s < inLen; s++) {
            CraftInput<K> input = inputs.get(s);
            if (input.returned() || input.reusableStockSource() != null || input.remainder() != null) {
                if (cacheStatic) cacheStaticInputOrder(pattern, inputs);
                return inputs;
            }
            K key = input.key();
            if (!relevant && reachableByproductKeys.contains(key)) {
                relevant = true;
            }
            if (hasFixedByproductReplay && fixedByproductReplayItems.contains(key)) {
                relevant = true;
                anyFixedByproduct = true;
            }
        }
        // Neither a sibling-precedence destination nor a solved replay item can occur here.
        if (!relevant) {
            if (cacheStatic) cacheStaticInputOrder(pattern, inputs);
            return inputs;
        }
        // Zero-allocation fast path when BFS cannot expand beyond direct sibling inputs.
        if (!anyFixedByproduct && (!hasFixedByproductReplay || !hasFixedFallback) && inLen <= 16) {
            boolean hasOrderIndex = orderItemToId != null && orderPatternsById != null;
            int work = 0;
            boolean hasEdge = false;
            outer:
            for (int s = 0; s < inLen; s++) {
                K source = inputs.get(s).key();
                for (int prev = 0; prev < s; prev++) {
                    if (source.equals(inputs.get(prev).key())) continue outer;
                }
                PlanningCancellation.check();
                if (++work > 4096) {
                    if (cacheStatic) cacheStaticInputOrder(pattern, inputs);
                    return inputs;
                }
                List<CraftPattern<K>> producers;
                if (hasOrderIndex) {
                    int sid = lookupId(orderItemToId, orderItemToIdPrimitive, source);
                    producers = sid < 0 ? List.of() : orderPatternsById[sid];
                } else {
                    producers = patternsByOutput.getOrDefault(source, List.of());
                }
                boolean checkQuota = hasFixedFallback && fixedFallbackItems.contains(source);
                for (int p = 0, pLen = producers.size(); p < pLen; p++) {
                    CraftPattern<K> producer = producers.get(p);
                    if (checkQuota && fixedFiringQuota.getOrDefault(producer, 0L) <= 0L) continue;
                    var byproducts = producer.byproducts();
                    int bLen = byproducts.size();
                    if (bLen == 0) continue;
                    for (int b = 0; b < bLen; b++) {
                        if (++work > 4096) {
                            if (cacheStatic) cacheStaticInputOrder(pattern, inputs);
                            return inputs;
                        }
                        K destination = byproducts.get(b).key();
                        if (!source.equals(destination)
                                && containsInputKey(inputs, inLen, destination)
                                && mayReuseByproduct(producer, destination)) {
                            hasEdge = true;
                            break outer;
                        }
                    }
                }
            }
            if (!hasEdge) {
                if (cacheStatic) cacheStaticInputOrder(pattern, inputs);
                return inputs;
            }
        }
        Map<K, List<CraftInput<K>>> groups = new LinkedHashMap<>();
        for (int s = 0; s < inLen; s++) {
            CraftInput<K> input = inputs.get(s);
            groups.computeIfAbsent(input.key(), ignored -> new ArrayList<>()).add(input);
        }
        Map<K, Set<K>> after = new HashMap<>();
        Map<K, Integer> indegree = new HashMap<>();
        int work = 0;
        for (K source : groups.keySet()) {
            Deque<K> pending = new ArrayDeque<>();
            Set<K> visited = new HashSet<>();
            pending.add(source);
            while (!pending.isEmpty()) {
                PlanningCancellation.check();
                K current = pending.removeFirst();
                if (!visited.add(current)) continue;
                if (++work > 4096) {
                    if (cacheStatic) cacheStaticInputOrder(pattern, inputs);
                    return inputs;
                }
                var producers = patternsByOutput.getOrDefault(current, List.of());
                for (int p = 0, pLen = producers.size(); p < pLen; p++) {
                    CraftPattern<K> producer = producers.get(p);
                    if (hasFixedFallback && fixedFallbackItems.contains(current)
                            && fixedFiringQuota.getOrDefault(producer, 0L) <= 0L) continue;
                    var byproducts = producer.byproducts();
                    for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
                        if (++work > 4096) {
                            if (cacheStatic) cacheStaticInputOrder(pattern, inputs);
                            return inputs;
                        }
                        K destination = byproducts.get(b).key();
                        if (!source.equals(destination) && groups.containsKey(destination)
                                && mayReuseByproduct(producer, destination)
                                && after.computeIfAbsent(source, ignored -> new LinkedHashSet<>()).add(destination))
                            indegree.merge(destination, 1, Integer::sum);
                    }
                    // Follow solved side-output components and their deterministic wrappers.
                    // Unselected cyclic alternatives must not impose new sibling precedence.
                    boolean selectedComponent = hasFixedByproductReplay
                            && fixedByproductReplayItems.contains(current)
                            && hasFixedFallback
                            && fixedFallbackItems.contains(current);
                    boolean wrapper = hasFixedByproductReplay
                            && hasFixedFallback
                            && producers.size() == 1;
                    if (selectedComponent || wrapper) {
                        var prodInputs = producer.inputs();
                        for (int s = 0, sLen = prodInputs.size(); s < sLen; s++) {
                            if (++work > 4096) return inputs;
                            CraftInput<K> input = prodInputs.get(s);
                            if (!input.returned() && input.remainder() == null
                                    && input.reusableStockSource() == null) pending.addLast(input.key());
                        }
                    }
                }
            }
        }
        List<K> baseOrder = new ArrayList<>(groups.keySet());
        if (anyFixedByproduct) {
            // The compiled byproduct schedule also includes supplies produced deeper in a sibling
            // cone. A direct-sibling scan alone misses those when exact quotas deliberately keep
            // that cone active despite already stocked intermediate outputs.
            Map<K, Integer> ranks = replayRanks();
            baseOrder.sort(java.util.Comparator.comparingInt(key ->
                    ranks.getOrDefault(key, Integer.MAX_VALUE)));
        } else if (indegree.isEmpty()) {
            if (cacheStatic) cacheStaticInputOrder(pattern, inputs);
            return inputs;
        }
        Deque<K> ready = new ArrayDeque<>();
        for (int i = 0, n = baseOrder.size(); i < n; i++) {
            K key = baseOrder.get(i);
            if (!indegree.containsKey(key)) ready.addLast(key);
        }
        List<CraftInput<K>> result = new ArrayList<>(inLen);
        while (!ready.isEmpty()) {
            K key = ready.removeFirst();
            result.addAll(groups.get(key));
            for (K next : after.getOrDefault(key, Set.of())) {
                if (indegree.merge(next, -1, Integer::sum) == 0) ready.addLast(next);
            }
        }
        // Sibling cycles still need the existing seed rules. An ordering hint is never an
        // execution proof: fire() obtains every real input before exposing this pattern's outputs.
        List<CraftInput<K>> ordered = result.size() == inLen ? result : inputs;
        if (cacheStatic) cacheStaticInputOrder(pattern, ordered);
        return ordered;
    }

    private void cacheStaticInputOrder(CraftPattern<K> pattern, List<CraftInput<K>> ordered) {
        if (staticInputAcquisitionOrder == null) {
            staticInputAcquisitionOrder = new IdentityHashMap<>();
        }
        staticInputAcquisitionOrder.put(pattern, ordered);
    }

    private static <K> boolean containsInputKey(List<CraftInput<K>> inputs, int inLen, K key) {
        for (int i = 0; i < inLen; i++) {
            if (key.equals(inputs.get(i).key())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Fire {@code r} enough times to make {@code d} of {@code x}, obtaining its inputs recursively and
     * injecting outputs (surplus + byproducts) into the pool.
     *
     * @param search if true, abort accounting is meaningful: returns total input shortfall so the
     *               caller can decide to roll back and try another recipe.
     * @return input shortfall (0 means this recipe fully satisfied d).
     */
    private long fire(K x, CraftPattern<K> r, long d, boolean search) {
        PlanningCancellation.check();
        long entryMissing = missingTotal;
        long times = Sat.ceilDiv(d, r.outputAmount());
        bumpFiring(r, times);

        long inputUnmet = 0;
        List<CraftInput<K>> orderedInputs = inputAcquisitionOrder(r);
        for (int s = 0, sLen = orderedInputs.size(); s < sLen; s++) {
            CraftInput<K> in = orderedInputs.get(s);
            PlanningCancellation.check();
            long amt = in.unitsFor(times); // closed form per flavour
            long unmet;
            ReusableSeedAcquisition reusableAcquisition = null;
            if (in.reusableStockSource() != null) {
                reusableAcquisition = obtainReusableSeed(r, in, amt, search);
                unmet = reusableAcquisition.unmet();
            } else if (isSelfReturnedSeed(r, in)) {
                int inId = indexedRecursive ? recItemId(in.key()) : -1;
                long obtained = drawReservedSelfSeed(inId, in.key(), amt);
                if (obtained < amt) {
                    obtained = Sat.add(obtained, drawPools(inId, in.key(), amt - obtained));
                }
                long stillNeeded = amt - obtained;
                unmet = stillNeeded > 0
                        ? craftSelfSeedFromAlternative(in.key(), stillNeeded, r)
                        : 0L;
                if (!search && unmet > 0) addMissing(inId, in.key(), unmet);
            } else {
                depth++;
                try {
                    unmet = obtain(in.key(), amt, !search);
                } finally {
                    depth--;
                }
            }
            inputUnmet = Sat.add(inputUnmet, unmet);
            if (search && (searchBudget.exhausted() || diagnostics.resolutionExhausted())) {
                return inputUnmet;
            }
            if (in.returned() && in.uses() == CraftInput.INFINITE_USES) {
                // true catalyst/container: the seed is handed back, net consumption zero —
                // return what we actually got into the pool for reuse downstream. A finite-use
                // tool is degraded (consumed) by these firings, so nothing goes back.
                long returned = amt - unmet;
                if (returned > 0) {
                    if (in.reusableStockSource() != null) {
                        var source = in.reusableStockSource();
                        var route = new ReusableStockRouteKey<K>(source, in.key());
                        if (reusableAcquisition.sharedReturnable() > 0) {
                            bump(reusablePool,
                                    new ReusableStockKey<>(source.poolScope(), in.key()),
                                    reusableAcquisition.sharedReturnable());
                        }
                        if (reusableAcquisition.privateReturnable() > 0) {
                            bump(reusablePrivatePool, route,
                                    reusableAcquisition.privateReturnable());
                        }
                    } else {
                        int inId = indexedRecursive ? recItemId(in.key()) : -1;
                        bumpBpPool(inId, in.key(), returned);
                    }
                }
            }
            if (search && (inputUnmet > 0 || missingTotal > entryMissing)) {
                return inputUnmet; // a shortfall appeared; bail early, the caller will roll back
            }
        }

        long produced = Sat.mul(times, r.outputAmount());
        long surplus = produced - d;
        if (surplus > 0) {
            int xId = indexedRecursive ? recItemId(x) : -1;
            bumpBpPool(xId, x, surplus);
        }
        var byproducts = r.byproducts();
        for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
            CraftOutput<K> out = byproducts.get(b);
            if (mayReuseByproduct(r, out.key())) {
                int outId = indexedRecursive ? recItemId(out.key()) : -1;
                bumpBpPool(outId, out.key(), Sat.mul(out.amount(), times));
            }
        }
        return inputUnmet;
    }

    /**
     * Draws a reusable seed only through its logical loop pool. A pool first reuses its own returned
     * state, then borrows from the shared physical host inventory, and finally falls back to normal
     * network stock/crafting. Ordinary recipes can never see either private layer.
     */
    private ReusableSeedAcquisition obtainReusableSeed(
            CraftPattern<K> pattern, CraftInput<K> input, long amount, boolean search) {
        var source = input.reusableStockSource();
        if (source == null || amount <= 0) {
            return new ReusableSeedAcquisition(Math.max(0L, amount), 0L, 0L);
        }

        var route = new ReusableStockRouteKey<K>(source, input.key());
        long fromPrivate = Math.min(amount, get(reusablePrivatePool, route));
        if (fromPrivate > 0) {
            put(reusablePrivatePool, route, get(reusablePrivatePool, route) - fromPrivate);
        }

        long remaining = amount - fromPrivate;
        var poolKey = new ReusableStockKey<K>(source.poolScope(), input.key());
        long fromPool = Math.min(remaining, get(reusablePool, poolKey));
        if (fromPool > 0) {
            put(reusablePool, poolKey, get(reusablePool, poolKey) - fromPool);
        }

        remaining -= fromPool;
        long borrowedExact = 0L;
        long borrowedPrivate = 0L;
        if (remaining > 0) {
            var borrowed = borrowReusableStock(source, input.key(), remaining);
            if (borrowed.amount() > 0) {
                borrowedExact = borrowed.pinnedExactAmount();
                borrowedPrivate = borrowed.amount() - borrowedExact;
                remaining -= borrowed.amount();
            }
        }

        long externalExact = 0L;
        if (remaining > 0 && isSelfReturnedSeed(pattern, input)) {
            // A normal-network seed is reserved before ordinary demand can consume the same key.
            // Host stock still has priority; this path is only the fallback when the private host
            // could not provide the complete bootstrap state.
            int inId = indexedRecursive ? recItemId(input.key()) : -1;
            long reserved = drawReservedSelfSeed(inId, input.key(), remaining);
            remaining -= reserved;
            externalExact = reserved;
        }
        if (remaining > 0 && isFeedbackSeed(pattern, input)) {
            // Cutting the converter's back-edge forbids recursive seed fabrication, not drawing
            // an already physical seed from ordinary stock (or an earlier completed producer).
            int inId = indexedRecursive ? recItemId(input.key()) : -1;
            long stocked = drawPools(inId, input.key(), remaining);
            remaining -= stocked;
            externalExact = Sat.add(externalExact, stocked);
            long bootstrapped = consumeFeedbackSeedBootstrap(pattern, input, remaining);
            remaining -= bootstrapped;
            externalExact = Sat.add(externalExact, bootstrapped);
        }
        if (remaining <= 0) {
            return new ReusableSeedAcquisition(
                    0L,
                    Sat.add(Sat.add(fromPool, borrowedExact), externalExact),
                    Sat.add(fromPrivate, borrowedPrivate));
        }
        long unmet;
        long externalRequest = remaining;
        if (isSelfReturnedSeed(pattern, input)) {
            unmet = craftSelfSeedFromAlternative(input.key(), remaining, pattern);
            if (unmet > 0) addMissing(input.key(), unmet);
        } else if (isFeedbackSeed(pattern, input)) {
            // Following this key recursively would reopen the ancestor request that this exact
            // two-node bootstrap closes. If neither host stock nor the held output token sufficed,
            // report the seed itself as missing instead of recursing until the depth guard.
            unmet = remaining;
            if (!search) addMissing(input.key(), unmet);
        } else {
            depth++;
            try {
                unmet = obtain(input.key(), remaining, !search);
            } finally {
                depth--;
            }
        }
        externalExact = Sat.add(externalExact, externalRequest - unmet);
        return new ReusableSeedAcquisition(
                unmet,
                Sat.add(Sat.add(fromPool, borrowedExact), externalExact),
                Sat.add(fromPrivate, borrowedPrivate));
    }

    /**
     * Adds as much demand as the global physical-variant matching problem can satisfy. Every probe
     * re-solves all still-private routes together, so an earlier fuzzy request may be reassigned when
     * a later, more constrained request arrives. An exact allocation is removed from that rematchable
     * set as soon as its returned catalyst is exposed as shared credit; future probes subtract the
     * pinned physical units first. This keeps route matching order-independent without invalidating a
     * shared credit that a later pattern may already have consumed.
     */
    private BorrowedReusableSeed borrowReusableStock(
            ReusableStockSource source, K plannedKey, long requested) {
        if (requested <= 0) return new BorrowedReusableSeed(0L, 0L);
        var route = new ReusableStockRouteKey<K>(source, plannedKey);
        long existing = get(reusableBorrowedDemand, route);
        long low = borrowableReusableStock(source, plannedKey, requested);
        if (low <= 0) return new BorrowedReusableSeed(0L, 0L);

        var demands = new HashMap<>(reusableBorrowedDemand);
        demands.put(route, addNonNegative(existing, low));
        var allocation = ReusableStockMatcher.allocate(
                availableReusableStock(), demands,
                candidate -> graph.reusableStockCandidates(candidate.source(), candidate.plannedKey()));
        if (!allocation.feasible()) {
            throw new IllegalStateException("feasible reusable-stock probe produced no allocation");
        }

        var matchedUsage = reusableUsage(allocation);
        var exactUsage = new ReusableStockUsageKey<K>(
                source.storageScope(), source.poolScope(), source.routingScope(),
                plannedKey, plannedKey);
        long pinnedExact = Math.min(low, get(matchedUsage, exactUsage));
        if (pinnedExact > 0) {
            put(pinnedExactReusableStock, exactUsage,
                    Sat.add(get(pinnedExactReusableStock, exactUsage), pinnedExact));
        }
        put(reusableBorrowedDemand, route, demands.get(route) - pinnedExact);

        // Removing the just-pinned exact edge and the same amount of route demand preserves the
        // feasible residual allocation. Re-solving keeps every still-private fuzzy assignment free
        // to move while the exposed exact shared credit is permanently excluded from host supply.
        allocation = ReusableStockMatcher.allocate(
                availableReusableStock(), reusableBorrowedDemand,
                candidate -> graph.reusableStockCandidates(candidate.source(), candidate.plannedKey()));
        if (!allocation.feasible()) {
            throw new IllegalStateException("pinning an exact reusable allocation broke residual matching");
        }
        matchedUsage = reusableUsage(allocation);
        var desiredUsage = new HashMap<ReusableStockUsageKey<K>, Long>(pinnedExactReusableStock);
        for (var entry : matchedUsage.entrySet()) {
            desiredUsage.merge(entry.getKey(), entry.getValue(), CraftPlannerV2::addNonNegative);
        }
        replaceTracked(usedReusableStock, desiredUsage);
        return new BorrowedReusableSeed(low, pinnedExact);
    }

    /** Read-only capacity probe with the same shared-host/fuzzy constraints as acquisition. */
    private long borrowableReusableStock(ReusableStockSource source, K key, long requested) {
        if (requested <= 0L) return 0L;
        var route = new ReusableStockRouteKey<K>(source, key);
        long existing = get(reusableBorrowedDemand, route);
        if (isReusableDemandFeasible(route, addNonNegative(existing, requested))) return requested;
        long low = 0L;
        long high = requested;
        while (low < high) {
            long distance = high - low;
            long middle = low + (distance >>> 1) + (distance & 1L);
            if (isReusableDemandFeasible(route, addNonNegative(existing, middle))) low = middle;
            else high = middle - 1L;
        }
        return low;
    }

    /** Ordinary inventory is a fallback only after the route's currently usable private supply. */
    private long reusableSeedShortfall(CraftInput<K> input) {
        var source = input.reusableStockSource();
        if (source == null) return input.amount();
        long remaining = input.amount();
        remaining -= Math.min(remaining,
                get(reusablePrivatePool, new ReusableStockRouteKey<>(source, input.key())));
        remaining -= Math.min(remaining,
                get(reusablePool, new ReusableStockKey<>(source.poolScope(), input.key())));
        return remaining - borrowableReusableStock(source, input.key(), remaining);
    }

    private Map<ReusableStockUsageKey<K>, Long> reusableUsage(
            ReusableStockMatcher.Result<K> allocation) {
        var desiredUsage = new HashMap<ReusableStockUsageKey<K>, Long>();
        for (var entry : allocation.allocation().entrySet()) {
            var allocationKey = entry.getKey();
            var allocationRoute = allocationKey.route();
            var allocationSource = allocationRoute.source();
            var usage = new ReusableStockUsageKey<K>(
                    allocationSource.storageScope(),
                    allocationSource.poolScope(),
                    allocationSource.routingScope(),
                    allocationRoute.plannedKey(),
                    allocationKey.actualKey());
            desiredUsage.merge(usage, entry.getValue(), CraftPlannerV2::addNonNegative);
        }
        return desiredUsage;
    }

    /** Physical host snapshot with exact shared credits removed from future max-flow probes. */
    private Map<ReusableStockKey<K>, Long> availableReusableStock() {
        var available = new HashMap<ReusableStockKey<K>, Long>(graph.reusableStock());
        for (var pinned : pinnedExactReusableStock.entrySet()) {
            var physical = new ReusableStockKey<K>(
                    pinned.getKey().storageScope(), pinned.getKey().actualKey());
            long left = get(available, physical) - pinned.getValue();
            if (left > 0) available.put(physical, left);
            else available.remove(physical);
        }
        return available;
    }

    private boolean isReusableDemandFeasible(ReusableStockRouteKey<K> route, long routeDemand) {
        var demands = new HashMap<>(reusableBorrowedDemand);
        if (routeDemand > 0) demands.put(route, routeDemand);
        return ReusableStockMatcher.allocate(
                availableReusableStock(), demands,
                candidate -> graph.reusableStockCandidates(candidate.source(), candidate.plannedKey()))
                .feasible();
    }

    private <T> void replaceTracked(Map<T, Long> target, Map<T, Long> replacement) {
        var keys = new HashSet<T>();
        keys.addAll(target.keySet());
        keys.addAll(replacement.keySet());
        for (var key : keys) {
            long next = get(replacement, key);
            if (get(target, key) != next) {
                put(target, key, next);
            }
        }
    }

    private static long addNonNegative(long left, long right) {
        return left >= Long.MAX_VALUE - right ? Long.MAX_VALUE : left + right;
    }

    private record ReusableSeedAcquisition(
            long unmet, long sharedReturnable, long privateReturnable) {
    }

    private record BorrowedReusableSeed(long amount, long pinnedExactAmount) {
    }

    private static <K> boolean isSelfReturnedSeed(CraftPattern<K> pattern, CraftInput<K> input) {
        return input.returned()
                && input.uses() == CraftInput.INFINITE_USES
                && pattern.output().equals(input.key());
    }

    private boolean isFeedbackSeed(CraftPattern<K> pattern, CraftInput<K> input) {
        return feedbackSeedBootstrap(pattern, input) != null;
    }

    private FeedbackSeedBootstrap<K> feedbackSeedBootstrap(
            CraftPattern<K> pattern, CraftInput<K> input) {
        return feedbackSeedBootstrap(pattern, input, capacity);
    }

    private FeedbackSeedBootstrap<K> feedbackSeedBootstrap(
            CraftPattern<K> pattern,
            CraftInput<K> input,
            Map<K, Long> materialCapacity) {
        return feedbackSeedBootstrapStatic(graph, feedbackSeedBootstraps, pattern, input, materialCapacity);
    }

    private static <K> FeedbackSeedBootstrap<K> feedbackSeedBootstrapStatic(
            CraftGraph<K> graph,
            Map<CraftPattern<K>, List<FeedbackSeedBootstrap<K>>> bootstrapsByPattern,
            CraftPattern<K> pattern,
            CraftInput<K> input,
            Map<K, Long> materialCapacity) {
        FeedbackSeedBootstrap<K> best = null;
        long bestCapacity = -1L;
        long bestStateCost = Long.MAX_VALUE;
        List<FeedbackSeedBootstrap<K>> bootstraps = bootstrapsByPattern.get(pattern);
        if (bootstraps == null) return null;
        for (int i = 0; i < bootstraps.size(); i++) {
            FeedbackSeedBootstrap<K> bootstrap = bootstraps.get(i);
            if (bootstrap.seedInput() != input) continue;
            long candidateCapacity =
                    feedbackBootstrapSeedCapacityStatic(graph, bootstrap, materialCapacity);
            long candidateStateCost = bootstrap.outputUnitsFor(input.amount());
            if (best == null
                    || candidateCapacity > bestCapacity
                    || (candidateCapacity == bestCapacity
                    && candidateStateCost < bestStateCost)) {
                best = bootstrap;
                bestCapacity = candidateCapacity;
                bestStateCost = candidateStateCost;
            }
        }
        return best;
    }

    /**
     * Seed output supported by a converter's non-loop inputs. The loop-state input is reserved
     * separately, so including it here would make the feedback edge prove its own capacity.
     */
    private long feedbackBootstrapSeedCapacity(
            FeedbackSeedBootstrap<K> bootstrap, Map<K, Long> materialCapacity) {
        return feedbackBootstrapSeedCapacityStatic(graph, bootstrap, materialCapacity);
    }

    private static <K> long feedbackBootstrapSeedCapacityStatic(
            CraftGraph<K> graph, FeedbackSeedBootstrap<K> bootstrap, Map<K, Long> materialCapacity) {
        CraftInput<K> seed = bootstrap.seedInput();
        long availableLoopState = graph.stock(bootstrap.loopPattern().output());
        if (seed.reusableStockSource() != null) {
            availableLoopState = Sat.add(
                    availableLoopState,
                    graph.reusableStock(
                            seed.reusableStockSource().storageScope(),
                            bootstrap.loopPattern().output()));
        }
        long firings = bootstrap.converterInput().firingsFrom(availableLoopState);
        for (CraftInput<K> auxiliary : bootstrap.converter().inputs()) {
            if (auxiliary == bootstrap.converterInput()) continue;
            long available = materialCapacity == null
                    ? graph.stock(auxiliary.key())
                    : materialCapacity.getOrDefault(
                            auxiliary.key(), graph.stock(auxiliary.key()));
            firings = Math.min(firings, auxiliary.firingsFrom(available));
            if (firings == 0) return 0L;
        }
        return Sat.mul(firings, bootstrap.converter().outputAmount());
    }

    private boolean isFeedbackConverterInput(CraftPattern<K> pattern, CraftInput<K> input) {
        List<FeedbackSeedBootstrap<K>> converters = feedbackSeedConverters.get(pattern);
        if (converters == null) return false;
        for (int i = 0; i < converters.size(); i++) {
            FeedbackSeedBootstrap<K> bootstrap = converters.get(i);
            if (bootstrap.converterInput() == input) return true;
        }
        return false;
    }

    private static <K> boolean hasSelfReturnedSeed(CraftPattern<K> pattern) {
        var inputs = pattern.inputs();
        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
            if (isSelfReturnedSeed(pattern, inputs.get(s))) return true;
        }
        return false;
    }

    /** Crafts only the catalyst seed via a non-self alternative; the gain macro itself is excluded. */
    private long craftSelfSeedFromAlternative(K key, long amount, CraftPattern<K> excluded) {
        List<CraftPattern<K>> alternatives = new ArrayList<>();
        for (CraftPattern<K> pattern : patternsByOutput.getOrDefault(key, List.of())) {
            if (pattern != excluded && !hasSelfReturnedSeed(pattern)) alternatives.add(pattern);
        }
        alternatives.sort((a, b) -> Long.compare(capacityScore(b), capacityScore(a)));
        boolean competing = alternatives.size() > 1;
        for (CraftPattern<K> alternative : alternatives) {
            boolean admitted = competing
                    ? searchBudget.tryConsume()
                    : diagnostics.tryConsumeResolutionWork();
            if (!admitted) {
                // The outer committed route will retain this deterministic dependency tree; a
                // speculative parent will roll the same writes back at its own mark.
                if (!fallbackBudget.tryConsume()) {
                    return amount;
                }
                if (!consumeFixedBootstrapOutput(alternative, amount)) {
                    continue;
                }
                fire(key, alternative, amount, false);
                return 0L;
            }
            int mark = trail.size();
            long beforeMissing = missingTotal;
            if (!consumeFixedBootstrapOutput(alternative, amount)) {
                rollback(mark);
                continue;
            }
            long unmet = fire(key, alternative, amount, true);
            if (searchBudget.exhausted() || diagnostics.resolutionExhausted()) {
                rollback(mark);
                return amount;
            }
            if (unmet == 0 && missingTotal == beforeMissing) return 0L;
            rollback(mark);
        }
        return amount;
    }

    private boolean consumeFixedBootstrapOutput(CraftPattern<K> pattern, long amount) {
        return consumeFixedBootstrapFirings(
                pattern, Sat.ceilDiv(amount, pattern.outputAmount()));
    }

    /** Charges a startup-only firing against the exact component before ordinary demand sees it. */
    private boolean consumeFixedBootstrapFirings(CraftPattern<K> pattern, long times) {
        if (!fixedFallbackItems.contains(pattern.output())) {
            return true;
        }
        long quota = get(fixedFiringQuota, pattern);
        if (times <= 0L || quota < times) {
            return false;
        }
        put(fixedFiringQuota, pattern, quota - times);
        return true;
    }

    /** Holds a self-output catalyst aside before ordinary demand can consume it as finished output. */
    private void reserveSelfSeed(int id, K key) {
        if (!hasSelfReturnedSeeds) return;
        long required = 0L;
        var patterns = patternsByOutput.getOrDefault(key, List.of());
        boolean isFixed = !fixedFallbackItems.isEmpty() && fixedFallbackItems.contains(key);
        for (int p = 0, pLen = patterns.size(); p < pLen; p++) {
            CraftPattern<K> pattern = patterns.get(p);
            if (isFixed && get(fixedFiringQuota, pattern) <= 0L) continue;
            var inputs = pattern.inputs();
            for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                CraftInput<K> input = inputs.get(s);
                if (isSelfReturnedSeed(pattern, input)) {
                    required = Math.max(required, reusableSeedShortfall(input));
                }
            }
        }
        if (required <= 0L) return;
        long alreadyReserved = getReservedSelfSeed(id, key);
        long additional = Math.max(0L, required - alreadyReserved);
        if (additional <= 0L) return;
        long available = getStockLeft(id, key);
        long held = Math.min(additional, available);
        if (held > 0L) {
            putStockLeft(id, key, available - held);
            putReservedSelfSeed(id, key, Sat.add(alreadyReserved, held));
        }
    }

    private long drawReservedSelfSeed(int id, K key, long amount) {
        long available = getReservedSelfSeed(id, key);
        long drawn = Math.min(amount, available);
        if (drawn > 0L) {
            putReservedSelfSeed(id, key, available - drawn);
            bumpUsedStock(id, key, drawn);
        }
        return drawn;
    }

    /**
     * Holds the physical output-state token only when ordinary demand would exhaust that state and the
     * feedback loop is the currently preferred way to cover the shortfall. The held item is not charged
     * to {@code usedStock} until the explicit converter actually consumes it.
     */
    private void reserveFeedbackSeedOutput(int id, K key, long demand) {
        if (feedbackSeedBootstraps.isEmpty()) return;
        long immediatelyAvailable = Sat.add(getBpPool(id, key), getStockLeft(id, key));
        if (demand <= immediatelyAvailable) return;

        List<CraftPattern<K>> patterns = patternsByOutput.getOrDefault(key, List.of());
        if (patterns.isEmpty()) return;
        CraftPattern<K> preferred = capacityOrder(key).get(0);
        List<FeedbackSeedBootstrap<K>> bootstraps = feedbackSeedBootstraps.get(preferred);
        if (bootstraps == null || bootstraps.isEmpty()) return;

        Map<FeedbackSeedBootstrap<K>, Long> additionalBySeed = new HashMap<>();
        long totalAdditional = 0L;
        var preferredInputs = preferred.inputs();
        for (int s = 0, sLen = preferredInputs.size(); s < sLen; s++) {
            CraftInput<K> seed = preferredInputs.get(s);
            FeedbackSeedBootstrap<K> bootstrap =
                    feedbackSeedBootstrap(preferred, seed);
            if (bootstrap == null) continue;
            long seedShortfall = reusableSeedShortfall(seed);
            long required = bootstrap.outputUnitsFor(seedShortfall);
            long alreadyReserved = get(reservedFeedbackSeedOutputs, bootstrap);
            long additional = Math.max(0L, required - alreadyReserved);
            if (additional > 0) {
                additionalBySeed.put(bootstrap, additional);
                totalAdditional = Sat.add(totalAdditional, additional);
            }
        }
        if (totalAdditional <= 0) return;
        int mark = trail.size();
        long availableStock = getStockLeft(id, key);
        for (Map.Entry<FeedbackSeedBootstrap<K>, Long> entry : additionalBySeed.entrySet()) {
            FeedbackSeedBootstrap<K> bootstrap = entry.getKey();
            long additional = entry.getValue();
            long ordinary = Math.min(additional, availableStock);
            availableStock -= ordinary;
            long hostNeeded = additional - ordinary;
            long hostBorrowed = 0L;
            if (hostNeeded > 0) {
                var borrowed = borrowReusableStock(
                        bootstrap.bootstrapSource(), key, hostNeeded);
                hostBorrowed = borrowed.amount();
                if (hostBorrowed < hostNeeded) {
                    rollback(mark);
                    return;
                }
            }
            put(reservedFeedbackSeedOutputs, bootstrap,
                    Sat.add(get(reservedFeedbackSeedOutputs, bootstrap), additional));
            if (hostBorrowed > 0) {
                put(reservedFeedbackSeedHostOutputs, bootstrap,
                        Sat.add(get(reservedFeedbackSeedHostOutputs, bootstrap), hostBorrowed));
            }
        }
        putStockLeft(id, key, availableStock);
    }

    /**
     * Executes the proven ordinary converter against the held output-state stock and exposes its
     * product as the loop's reusable seed. The converter firing is recorded normally, so AE2 schedules
     * the same real pattern once for bootstrap plus however many times final output requires.
     */
    private long consumeFeedbackSeedBootstrap(
            CraftPattern<K> pattern, CraftInput<K> input, long requested) {
        FeedbackSeedBootstrap<K> bootstrap = feedbackSeedBootstrap(pattern, input);
        if (bootstrap == null || requested <= 0) return 0L;

        long firings = Sat.ceilDiv(requested, bootstrap.converter().outputAmount());
        long requiredOutput = bootstrap.converterInput().unitsFor(firings);
        long reserved = get(reservedFeedbackSeedOutputs, bootstrap);
        if (requiredOutput > reserved) return 0L;

        // Auxiliary converter inputs (e.g. the reaction chamber's water) are ordinary materials
        // from outside the cycle; obtain them for the bootstrap firings before committing, and
        // abandon the bootstrap cleanly when any of them cannot be covered.
        int mark = trail.size();
        long beforeMissing = missingTotal;
        if (!consumeFixedBootstrapFirings(bootstrap.converter(), firings)) {
            rollback(mark);
            return 0L;
        }
        var auxInputs = bootstrap.converter().inputs();
        for (int s = 0, sLen = auxInputs.size(); s < sLen; s++) {
            CraftInput<K> auxiliary = auxInputs.get(s);
            if (auxiliary == bootstrap.converterInput()) continue;
            long unmet;
            depth++;
            try {
                unmet = obtain(auxiliary.key(), auxiliary.unitsFor(firings), false);
            } finally {
                depth--;
            }
            if (unmet > 0 || missingTotal > beforeMissing) {
                rollback(mark);
                return 0L;
            }
        }

        put(reservedFeedbackSeedOutputs, bootstrap, reserved - requiredOutput);
        long reservedFromHost = get(reservedFeedbackSeedHostOutputs, bootstrap);
        long fromHost = Math.min(requiredOutput, reservedFromHost);
        if (fromHost > 0) {
            put(reservedFeedbackSeedHostOutputs, bootstrap, reservedFromHost - fromHost);
        }
        long fromOrdinaryStock = requiredOutput - fromHost;
        int outId = indexedRecursive ? recItemId(pattern.output()) : -1;
        if (fromOrdinaryStock > 0) {
            bumpUsedStock(outId, pattern.output(), fromOrdinaryStock);
        }
        bumpGrossDemand(outId, pattern.output(), requiredOutput);
        bumpFiring(bootstrap.converter(), firings);

        long produced = Sat.mul(firings, bootstrap.converter().outputAmount());
        long supplied = Math.min(requested, produced);
        long surplus = produced - supplied;
        if (surplus > 0) {
            int inId = indexedRecursive ? recItemId(input.key()) : -1;
            bumpBpPool(inId, input.key(), surplus);
        }
        return supplied;
    }

    /** Draw up to {@code d} of {@code x}: byproduct pool first, then inventory (counted as used stock). */
    private long drawPools(K x, long d) {
        return drawPools(indexedRecursive ? recItemId(x) : -1, x, d);
    }

    private long drawPools(int id, K x, long d) {
        long got = 0;
        long bpAvail = getBpPool(id, x);
        if (bpAvail > 0L) {
            long bp = Math.min(d, bpAvail);
            if (bp > 0L) {
                putBpPool(id, x, bpAvail - bp);
                got += bp;
                d -= bp;
            }
        }
        if (d > 0L) {
            long stockAvail = getStockLeft(id, x);
            if (stockAvail > 0L) {
                long st = Math.min(d, stockAvail);
                if (st > 0L) {
                    putStockLeft(id, x, stockAvail - st);
                    bumpUsedStock(id, x, st);
                    got += st;
                }
            }
        }
        return got;
    }

    // ---- trail-logged mutation helpers -----------------------------------------------------------

    private int recItemId(K key) {
        return lookupId(recIndex.itemToId, recIndex.itemToIdPrimitive, key);
    }

    private long getPaged(long[][] pages, int id) {
        long[] page = pages[id >>> REC_ITEM_SHIFT];
        return page == null ? 0L : page[id & REC_ITEM_MASK];
    }

    private long[] ensureItemPage(long[][] pages, int id) {
        int p = id >>> REC_ITEM_SHIFT;
        long[] page = pages[p];
        if (page == null) pages[p] = page = new long[REC_ITEM_SIZE];
        return page;
    }

    private long getBpPool(int id, K key) {
        if (indexedRecursive && id >= 0) return getPaged(bpPoolPages, id);
        return bpPool == null ? 0L : get(bpPool, key);
    }

    private void putBpPool(int id, K key, long newVal) {
        if (indexedRecursive && id >= 0) {
            long[] page = ensureItemPage(bpPoolPages, id);
            int o = id & REC_ITEM_MASK;
            long old = page[o];
            long oldState = availabilityState;
            trail.recordSlot(UndoTrail.ARR_BP_POOL, id, old, oldState);
            availabilityState = ++nextAvailabilityState;
            page[o] = newVal;
            return;
        }
        if (bpPool == null) bpPool = new HashMap<>();
        put(bpPool, key, newVal);
    }

    private void bumpBpPool(int id, K key, long delta) {
        if (delta == 0L) return;
        putBpPool(id, key, Sat.add(getBpPool(id, key), delta));
    }

    private long getStockLeft(int id, K key) {
        if (indexedRecursive && id >= 0) {
            int p = id >>> REC_ITEM_SHIFT;
            int o = id & REC_ITEM_MASK;
            long[] page = stockLeftPages[p];
            if (page == null) {
                page = new long[REC_ITEM_SIZE];
                Arrays.fill(page, -1L);
                stockLeftPages[p] = page;
            }
            long val = page[o];
            if (val < 0L) {
                val = graph.stock(key);
                page[o] = val;
            }
            return val;
        }
        return stockLeft == null ? 0L : get(stockLeft, key);
    }

    private void putStockLeft(int id, K key, long newVal) {
        if (indexedRecursive && id >= 0) {
            long old = getStockLeft(id, key); // ensures page exists and old >= 0
            long oldState = availabilityState;
            trail.recordSlot(UndoTrail.ARR_STOCK_LEFT, id, old, oldState);
            availabilityState = ++nextAvailabilityState;
            stockLeftPages[id >>> REC_ITEM_SHIFT][id & REC_ITEM_MASK] = newVal;
            return;
        }
        if (stockLeft == null) stockLeft = new HashMap<>();
        put(stockLeft, key, newVal);
    }

    private void bumpUsedStock(int id, K key, long delta) {
        if (delta == 0L) return;
        if (indexedRecursive && id >= 0) {
            long[] page = ensureItemPage(usedStockPages, id);
            int o = id & REC_ITEM_MASK;
            long old = page[o];
            trail.recordSlot(UndoTrail.ARR_USED_STOCK, id, old, 0L);
            page[o] = Sat.add(old, delta);
            return;
        }
        if (usedStock == null) usedStock = new HashMap<>();
        put(usedStock, key, Sat.add(get(usedStock, key), delta));
    }

    private void bumpGrossDemand(int id, K key, long delta) {
        if (delta == 0L) return;
        if (indexedRecursive && id >= 0) {
            long[] page = ensureItemPage(grossDemandPages, id);
            int o = id & REC_ITEM_MASK;
            long old = page[o];
            trail.recordSlot(UndoTrail.ARR_GROSS_DEMAND, id, old, 0L);
            page[o] = Sat.add(old, delta);
            return;
        }
        if (grossDemand == null) grossDemand = new HashMap<>();
        put(grossDemand, key, Sat.add(get(grossDemand, key), delta));
    }

    private long getReservedSelfSeed(int id, K key) {
        if (indexedRecursive && id >= 0) {
            return reservedSelfSeedsPages == null ? 0L : getPaged(reservedSelfSeedsPages, id);
        }
        return reservedSelfSeeds == null ? 0L : get(reservedSelfSeeds, key);
    }

    private void putReservedSelfSeed(int id, K key, long newVal) {
        if (indexedRecursive && id >= 0) {
            if (reservedSelfSeedsPages == null) {
                reservedSelfSeedsPages = new long[bpPoolPages.length][];
            }
            long[] page = ensureItemPage(reservedSelfSeedsPages, id);
            int o = id & REC_ITEM_MASK;
            long old = page[o];
            long oldState = availabilityState;
            trail.recordSlot(UndoTrail.ARR_RESERVED_SELF_SEEDS, id, old, oldState);
            availabilityState = ++nextAvailabilityState;
            page[o] = newVal;
            return;
        }
        if (reservedSelfSeeds == null) reservedSelfSeeds = new HashMap<>();
        put(reservedSelfSeeds, key, newVal);
    }

    private int getVisit(int id, K key) {
        if (indexedRecursive && id >= 0) {
            int[] page = visitPages[id >>> REC_ITEM_SHIFT];
            return page == null ? 0 : page[id & REC_ITEM_MASK];
        }
        return visit == null ? 0 : visit.getOrDefault(key, 0);
    }

    private void setVisit(int id, K key, int value) {
        if (indexedRecursive && id >= 0) {
            int p = id >>> REC_ITEM_SHIFT;
            int[] page = visitPages[p];
            if (page == null) visitPages[p] = page = new int[REC_ITEM_SIZE];
            page[id & REC_ITEM_MASK] = value;
            return;
        }
        if (visit == null) visit = new HashMap<>();
        visit.put(key, value);
    }

    private static <T> long get(Map<T, Long> m, T k) {
        Long v = m.get(k);
        return v == null ? 0L : v;
    }

    private <T> void put(Map<T, Long> m, T k, long newVal) {
        Long old = m.get(k);
        long oldAvailabilityState = availabilityState;
        boolean tracksAvailability = tracksAvailability(m);
        trail.recordMap(m, k, old, tracksAvailability, oldAvailabilityState);
        if (tracksAvailability) {
            availabilityState = ++nextAvailabilityState;
        }
        if (newVal == 0) {
            m.remove(k);
        } else {
            m.put(k, newVal);
        }
    }

    private boolean tracksAvailability(Map<?, Long> map) {
        return map == bpPool
                || map == stockLeft
                || map == reservedSelfSeeds
                || map == reservedFeedbackSeedOutputs
                || map == reservedFeedbackSeedHostOutputs
                || map == reusableBorrowedDemand
                || map == reusablePrivatePool
                || map == reusablePool
                || map == pinnedExactReusableStock
                || map == fixedFiringQuota;
    }

    private <T> void bump(Map<T, Long> m, T k, long delta) {
        if (delta == 0) {
            return;
        }
        put(m, k, Sat.add(get(m, k), delta));
    }

    private void addMissing(K k, long amt) {
        addMissing(indexedRecursive ? recItemId(k) : -1, k, amt);
    }

    private void addMissing(int id, K k, long amt) {
        if (amt <= 0) {
            return;
        }
        if (indexedRecursive && id >= 0) {
            long[] page = ensureItemPage(missingPages, id);
            int o = id & REC_ITEM_MASK;
            long oldVal = page[o];
            trail.recordSlot(UndoTrail.ARR_MISSING, id, oldVal, 0L);
            page[o] = Sat.add(oldVal, amt);
        } else {
            if (missing == null) missing = new HashMap<>();
            put(missing, k, Sat.add(get(missing, k), amt));
        }
        long old = missingTotal;
        trail.recordMissingTotal(old);
        missingTotal = Sat.add(missingTotal, amt);
    }

    private void bumpFiring(CraftPattern<K> r, long delta) {
        if (indexedRecursive) {
            Integer pid = recIndex.patternToId.get(r);
            if (pid != null) {
                bumpFiringById(pid.intValue(), delta);
                return;
            }
            if (firings == null) firings = new IdentityHashMap<>();
        }
        Long old = firings.get(r);
        trail.recordMap(firings, r, old, false, 0L);
        firings.put(r, Sat.add(old == null ? 0L : old, delta));
    }

    private void bumpFiringById(int pid, long delta) {
        int p = pid >>> REC_PAT_SHIFT;
        long[] page = firingsPages[p];
        if (page == null) firingsPages[p] = page = new long[REC_PAT_SIZE];
        int o = pid & REC_PAT_MASK;
        long old = page[o];
        trail.recordSlot(UndoTrail.ARR_FIRINGS, pid, old, 0L);
        page[o] = Sat.add(old, delta);
    }

    private void rollback(int mark) {
        while (trail.size() > mark) {
            trail.undoLast();
        }
    }

    /** Same LIFO mutations, in reusable segments that never copy earlier undo records. */
    private final class UndoTrail {
        private static final byte MAP = 0;
        private static final byte AVAILABILITY_MAP = 1;
        private static final byte MISSING_TOTAL = 2;
        private static final byte ARR_BP_POOL = 3;
        private static final byte ARR_STOCK_LEFT = 4;
        private static final byte ARR_USED_STOCK = 5;
        private static final byte ARR_MISSING = 6;
        private static final byte ARR_GROSS_DEMAND = 7;
        private static final byte ARR_RESERVED_SELF_SEEDS = 8;
        private static final byte ARR_FIRINGS = 9;
        private static final int MAX_SEGMENT_CAPACITY = 1024;

        private Segment current = new Segment(16, null);
        private int offset;
        private int size;

        int size() {
            return size;
        }

        void recordMap(Map<?, Long> map, Object key, Long old, boolean tracksAvailability, long state) {
            ensureCapacity();
            current.maps[offset] = map;
            current.keys[offset] = key;
            current.oldValues[offset] = old;
            current.oldStates[offset] = state;
            current.kinds[offset] = tracksAvailability ? AVAILABILITY_MAP : MAP;
            offset++;
            size++;
        }

        void recordSlot(byte kind, int slot, long oldVal, long oldState) {
            ensureCapacity();
            current.kinds[offset] = kind;
            current.slots[offset] = slot;
            current.oldLongs[offset] = oldVal;
            current.oldStates[offset] = oldState;
            offset++;
            size++;
        }

        void recordMissingTotal(long old) {
            ensureCapacity();
            current.oldStates[offset] = old;
            current.kinds[offset] = MISSING_TOTAL;
            offset++;
            size++;
        }

        private void ensureCapacity() {
            if (offset < current.kinds.length) return;
            if (current.next == null) {
                int capacity = Math.min(current.kinds.length * 2, MAX_SEGMENT_CAPACITY);
                current.next = new Segment(capacity, current);
            }
            current = current.next;
            offset = 0;
        }

        @SuppressWarnings("unchecked") // Each key is restored only to the map that recorded it.
        void undoLast() {
            if (offset == 0) {
                current = current.previous;
                offset = current.kinds.length;
            }
            int index = --offset;
            size--;
            byte kind = current.kinds[index];
            long state = current.oldStates[index];
            if (kind >= ARR_BP_POOL) {
                int slot = current.slots[index];
                long oldVal = current.oldLongs[index];
                switch (kind) {
                    case ARR_BP_POOL -> {
                        bpPoolPages[slot >>> REC_ITEM_SHIFT][slot & REC_ITEM_MASK] = oldVal;
                        availabilityState = state;
                    }
                    case ARR_STOCK_LEFT -> {
                        stockLeftPages[slot >>> REC_ITEM_SHIFT][slot & REC_ITEM_MASK] = oldVal;
                        availabilityState = state;
                    }
                    case ARR_USED_STOCK ->
                            usedStockPages[slot >>> REC_ITEM_SHIFT][slot & REC_ITEM_MASK] = oldVal;
                    case ARR_MISSING ->
                            missingPages[slot >>> REC_ITEM_SHIFT][slot & REC_ITEM_MASK] = oldVal;
                    case ARR_GROSS_DEMAND ->
                            grossDemandPages[slot >>> REC_ITEM_SHIFT][slot & REC_ITEM_MASK] = oldVal;
                    case ARR_RESERVED_SELF_SEEDS -> {
                        reservedSelfSeedsPages[slot >>> REC_ITEM_SHIFT][slot & REC_ITEM_MASK] = oldVal;
                        availabilityState = state;
                    }
                    case ARR_FIRINGS ->
                            firingsPages[slot >>> REC_PAT_SHIFT][slot & REC_PAT_MASK] = oldVal;
                    default -> throw new IllegalStateException("unknown undo kind: " + kind);
                }
                return;
            }
            if (kind == MISSING_TOTAL) {
                missingTotal = state;
                return;
            }
            var map = (Map<Object, Long>) current.maps[index];
            Object key = current.keys[index];
            Long old = current.oldValues[index];
            // Rolled-back branches must not remain reachable through reusable array capacity.
            current.maps[index] = null;
            current.keys[index] = null;
            current.oldValues[index] = null;
            if (old == null) map.remove(key);
            else map.put(key, old);
            if (kind == AVAILABILITY_MAP) availabilityState = state;
        }

        private static final class Segment {
            final Object[] maps;
            final Object[] keys;
            final Long[] oldValues;
            final int[] slots;
            final long[] oldLongs;
            final long[] oldStates;
            final byte[] kinds;
            final Segment previous;
            Segment next;

            Segment(int capacity, Segment previous) {
                maps = new Object[capacity];
                keys = new Object[capacity];
                oldValues = new Long[capacity];
                slots = new int[capacity];
                oldLongs = new long[capacity];
                oldStates = new long[capacity];
                kinds = new byte[capacity];
                this.previous = previous;
            }
        }
    }

    private record SearchFailure<K>(K key, long amount, long availabilityState, int depth) {
    }

    private record ConsumableProofState<K>(K key, long availabilityState) {
    }

    private record LowWidthAnalysis<K>(
            List<LowWidthComponent<K>> components,
            long optimisticTargetCapacity,
            List<K> replayOrder) {
    }

    private static final class LowWidthComponent<K> {
        private final List<K> items;
        private final List<CraftPattern<K>> patterns;
        private final Map<K, Long> externalDemand;
        private final Map<K, Long> externalSupply;
        private final boolean hasComponentByproducts;
        private final ByproductSchedule<K> byproductSchedule;
        private Map<CraftPattern<K>, Set<K>> reusableByproducts;
        private final int separatorWidth;
        private final boolean hasSpeculativeByproducts;
        private final boolean exactSolverEligible;
        private final boolean requiresOrderedValidation;
        private final boolean infeasibilityProof;

        private LowWidthComponent(
                List<K> items,
                List<CraftPattern<K>> patterns,
                Map<K, Long> externalDemand,
                Map<K, Long> externalSupply,
                boolean hasComponentByproducts,
                ByproductSchedule<K> byproductSchedule,
                int separatorWidth,
                boolean hasSpeculativeByproducts,
                boolean exactSolverEligible,
                boolean requiresOrderedValidation,
                boolean infeasibilityProof) {
            this.items = items;
            this.patterns = patterns;
            this.externalDemand = externalDemand;
            this.externalSupply = externalSupply;
            this.hasComponentByproducts = hasComponentByproducts;
            this.byproductSchedule = byproductSchedule;
            this.separatorWidth = separatorWidth;
            this.hasSpeculativeByproducts = hasSpeculativeByproducts;
            this.exactSolverEligible = exactSolverEligible;
            this.requiresOrderedValidation = requiresOrderedValidation;
            this.infeasibilityProof = infeasibilityProof;
        }

        private List<K> items() { return items; }
        private List<CraftPattern<K>> patterns() { return patterns; }
        private Map<K, Long> externalDemand() { return externalDemand; }
        private Map<K, Long> externalSupply() { return externalSupply; }
        private int separatorWidth() { return separatorWidth; }
        private boolean hasSpeculativeByproducts() { return hasSpeculativeByproducts; }
        private boolean exactSolverEligible() { return exactSolverEligible; }
        private boolean requiresOrderedValidation() { return requiresOrderedValidation; }
        private boolean infeasibilityProof() { return infeasibilityProof; }

        private boolean reusesByproduct(CraftPattern<K> pattern, K key) {
            if (!hasComponentByproducts) return false;
            Map<CraftPattern<K>, Set<K>> map = reusableByproducts;
            if (map == null) {
                map = buildComponentByproducts();
                reusableByproducts = map;
            }
            Set<K> keys = map.get(pattern);
            return keys != null && keys.contains(key);
        }

        private Map<CraftPattern<K>, Set<K>> buildComponentByproducts() {
            Set<K> itemSet = Sets.newHashSetWithExpectedSize(items.size());
            itemSet.addAll(items);
            IdentityHashMap<CraftPattern<K>, Set<K>> map = new IdentityHashMap<>();
            boolean needsFreeze = false;
            for (int p = 0, pLen = patterns.size(); p < pLen; p++) {
                CraftPattern<K> pattern = patterns.get(p);
                var byproducts = pattern.byproducts();
                for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
                    K bpKey = byproducts.get(b).key();
                    if (byproductSchedule.models(pattern, bpKey) && itemSet.contains(bpKey)) {
                        needsFreeze |= addByproductKey(map, pattern, bpKey);
                    }
                }
            }
            return freezeByproductMap(map, needsFreeze);
        }

        private boolean reusesByproducts() {
            // Supply emitted by a deterministic pattern just outside this component is still
            // byproduct-sensitive: the fixed vector is valid only if full ordered validation can
            // actually expose that boundary credit before this component consumes it.
            return hasComponentByproducts || !externalSupply.isEmpty();
        }
    }

    /** One reusable startup reserve in either ordinary network stock or a host-private loop pool. */
    private record SeedReserveKey<K>(K key, Object storageScope, Object poolScope) {
    }

    private record SeedActivation<K>(
            CraftPattern<K> pattern, CraftInput<K> input, int activationVariable) {
    }

    /** Mutable only while one low-width matrix is being compiled. */
    private static final class SeedGroupModel<K> {
        private final SeedReserveKey<K> key;
        private final List<SeedActivation<K>> requirements = new ArrayList<>();
        private final Set<K> acceptedHostKeys = new LinkedHashSet<>();
        private int ordinaryReserveVariable = -1;
        private int hostReserveVariable = -1;

        private SeedGroupModel(SeedReserveKey<K> key) {
            this.key = key;
        }
    }

    private record ByproductSchedule<K>(
            List<K> order,
            Map<CraftPattern<K>, Set<K>> reusableByproducts,
            Map<CraftPattern<K>, Set<K>> speculativeByproducts,
            Set<K> unsafeItems) {

        private boolean reuses(CraftPattern<K> pattern, K key) {
            if (reusableByproducts.isEmpty()) return false;
            Set<K> keys = reusableByproducts.get(pattern);
            return keys != null && keys.contains(key);
        }

        private boolean models(CraftPattern<K> pattern, K key) {
            return reuses(pattern, key)
                    || isSpeculative(pattern, key);
        }

        private boolean isSpeculative(CraftPattern<K> pattern, K key) {
            if (speculativeByproducts.isEmpty()) return false;
            Set<K> keys = speculativeByproducts.get(pattern);
            return keys != null && keys.contains(key);
        }

        private boolean hasSpeculativeByproduct(CraftPattern<K> pattern) {
            return !speculativeByproducts.isEmpty() && speculativeByproducts.containsKey(pattern);
        }

        private boolean hasRelevantByproducts() {
            return !reusableByproducts.isEmpty()
                    || !speculativeByproducts.isEmpty()
                    || !unsafeItems.isEmpty();
        }
    }

    private record LowWidthSolve<K>(
            BoundedIntegerLinearSolver.Status status,
            Map<CraftPattern<K>, Long> firings,
            Set<CraftPattern<K>> decisionSupport,
            int integerNodes) {

        private static <K> LowWidthSolve<K> unsupported() {
            return unsupported(0);
        }

        private static <K> LowWidthSolve<K> unsupported(int nodes) {
            return new LowWidthSolve<>(
                    BoundedIntegerLinearSolver.Status.INVALID_INPUT, null, Set.of(), nodes);
        }
    }

    private record SolvedLowWidthComponent<K>(
            LowWidthComponent<K> component, LowWidthSolve<K> solve) {
    }

    /** Compact integer index for recursive fallback state, built lazily per replay order. */
    private static final class RecursiveIndex<K> {
        private final List<K> replayOrder;
        private final Object[] items;
        private final Map<K, Integer> itemToId;
        private final boolean itemToIdPrimitive;
        private final List<CraftPattern<K>>[] patternsByItemId;
        private final CraftPattern<K>[] patterns;
        private final IdentityHashMap<CraftPattern<K>, Integer> patternToId;
        private final int[] defaultPatternIdByItem;
        private final PreparedGraph<K> capacityOwner;
        private final boolean replayMatchesOwnerOrder;
        private final Map<K, List<CraftPattern<K>>> capacityOrderFallback;
        private final int[][] patternInputRanks;
        private static final int PAGE_SHIFT = 8;
        private static final int PAGE_SIZE = 1 << PAGE_SHIFT;
        private static final int PAGE_MASK = PAGE_SIZE - 1;
        private static final int[] EMPTY_PIDS = new int[0];
        private int[][][] patternIdsByItemPages;
        private int[][][] patternInputIdPages;
        private long[][][] patternInputAmtPages;
        private long[][] patternOutputAmtPages;

        @SuppressWarnings("unchecked")
        private RecursiveIndex(
                List<K> replayOrder,
                Set<K> allItems,
                Map<K, List<CraftPattern<K>>> patternsByOutput,
                Map<K, List<CraftPattern<K>>> capacityOrderByOutput,
                int expectedPatternCount,
                Map<K, Integer> baseItemToId,
                boolean baseItemToIdPrimitive,
                Object[] baseItems,
                List<CraftPattern<K>>[] basePatternsById,
                PreparedGraph<K> capacityOwner,
                boolean replayMatchesOwnerOrder) {
            this.replayOrder = replayOrder;
            this.capacityOwner = capacityOwner;
            this.replayMatchesOwnerOrder = replayMatchesOwnerOrder;
            this.capacityOrderFallback = capacityOrderByOutput;
            int orderSize = replayOrder.size();
            boolean reuseBase = baseItemToId != null && baseItems != null
                    && basePatternsById != null
                    && baseItems.length == orderSize;
            Map<K, Integer> itemMap;
            boolean primitiveMap;
            ArrayList<K> extraItems = null;
            ArrayList<K> itemList = null;
            if (reuseBase) {
                itemMap = baseItemToId;
                primitiveMap = baseItemToIdPrimitive;
                if (allItems.size() > orderSize) {
                    for (K key : allItems) {
                        if (!itemMap.containsKey(key)) {
                            if (extraItems == null) {
                                itemMap = primitiveMap
                                        ? PrimitiveMapOps.copyKeyIdMap(baseItemToId)
                                        : new HashMap<>(baseItemToId);
                                extraItems = new ArrayList<>();
                            }
                            int nextId = orderSize + extraItems.size();
                            if (primitiveMap) PrimitiveMapOps.putKeyId(itemMap, key, nextId);
                            else itemMap.put(key, nextId);
                            extraItems.add(key);
                        }
                    }
                }
            } else {
                int cap = Math.max(orderSize, allItems.size());
                itemList = new ArrayList<>(cap);
                primitiveMap = cap > PrimitiveMapOps.LARGE_THRESHOLD;
                itemMap = primitiveMap ? PrimitiveMapOps.newKeyIdMap(cap) : Maps.newHashMapWithExpectedSize(cap);
                for (int i = 0; i < orderSize; i++) {
                    K key = replayOrder.get(i);
                    if (primitiveMap) PrimitiveMapOps.putKeyId(itemMap, key, i);
                    else itemMap.put(key, i);
                    itemList.add(key);
                }
                if (allItems.size() > orderSize) {
                    for (K key : allItems) {
                        if (!itemMap.containsKey(key)) {
                            int nextId = itemList.size();
                            if (primitiveMap) PrimitiveMapOps.putKeyId(itemMap, key, nextId);
                            else itemMap.put(key, nextId);
                            itemList.add(key);
                        }
                    }
                }
            }
            IdentityHashMap<CraftPattern<K>, Integer> patMap =
                    new IdentityHashMap<>(Math.max(16, expectedPatternCount));
            ArrayList<CraftPattern<K>> patList = new ArrayList<>(Math.max(16, expectedPatternCount));
            if (reuseBase) {
                for (int i = 0; i < orderSize; i++) {
                    List<CraftPattern<K>> ps = basePatternsById[i];
                    for (int p = 0, pLen = ps.size(); p < pLen; p++) {
                        CraftPattern<K> pattern = ps.get(p);
                        if (!patMap.containsKey(pattern)) {
                            patMap.put(pattern, patList.size());
                            patList.add(pattern);
                        }
                        var inputs = pattern.inputs();
                        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                            K key = inputs.get(s).key();
                            if (!itemMap.containsKey(key)) {
                                if (extraItems == null) {
                                    itemMap = primitiveMap
                                            ? PrimitiveMapOps.copyKeyIdMap(baseItemToId)
                                            : new HashMap<>(baseItemToId);
                                    extraItems = new ArrayList<>();
                                }
                                int nextId = orderSize + extraItems.size();
                                if (primitiveMap) PrimitiveMapOps.putKeyId(itemMap, key, nextId);
                                else itemMap.put(key, nextId);
                                extraItems.add(key);
                            }
                        }
                        var byproducts = pattern.byproducts();
                        for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
                            K key = byproducts.get(b).key();
                            if (!itemMap.containsKey(key)) {
                                if (extraItems == null) {
                                    itemMap = primitiveMap
                                            ? PrimitiveMapOps.copyKeyIdMap(baseItemToId)
                                            : new HashMap<>(baseItemToId);
                                    extraItems = new ArrayList<>();
                                }
                                int nextId = orderSize + extraItems.size();
                                if (primitiveMap) PrimitiveMapOps.putKeyId(itemMap, key, nextId);
                                else itemMap.put(key, nextId);
                                extraItems.add(key);
                            }
                        }
                    }
                }
                if (extraItems == null) {
                    this.items = baseItems;
                } else {
                    Object[] merged = Arrays.copyOf(baseItems, orderSize + extraItems.size());
                    for (int e = 0, eLen = extraItems.size(); e < eLen; e++) {
                        merged[orderSize + e] = extraItems.get(e);
                    }
                    this.items = merged;
                }
            } else {
                for (List<CraftPattern<K>> ps : patternsByOutput.values()) {
                    for (int p = 0, pLen = ps.size(); p < pLen; p++) {
                        CraftPattern<K> pattern = ps.get(p);
                        if (!patMap.containsKey(pattern)) {
                            patMap.put(pattern, patList.size());
                            patList.add(pattern);
                        }
                        var inputs = pattern.inputs();
                        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                            K key = inputs.get(s).key();
                            if (!itemMap.containsKey(key)) {
                                int nextId = itemList.size();
                                if (primitiveMap) PrimitiveMapOps.putKeyId(itemMap, key, nextId);
                                else itemMap.put(key, nextId);
                                itemList.add(key);
                            }
                        }
                        var byproducts = pattern.byproducts();
                        for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
                            K key = byproducts.get(b).key();
                            if (!itemMap.containsKey(key)) {
                                int nextId = itemList.size();
                                if (primitiveMap) PrimitiveMapOps.putKeyId(itemMap, key, nextId);
                                else itemMap.put(key, nextId);
                                itemList.add(key);
                            }
                        }
                    }
                }
                this.items = itemList.toArray();
            }
            this.itemToId = itemMap;
            this.itemToIdPrimitive = primitiveMap;
            if (reuseBase) {
                this.patternsByItemId = basePatternsById;
            } else {
                List<CraftPattern<K>>[] byId = (List<CraftPattern<K>>[]) new List<?>[orderSize];
                for (int i = 0; i < orderSize; i++) {
                    byId[i] = patternsByOutput.getOrDefault(replayOrder.get(i), List.of());
                }
                this.patternsByItemId = byId;
            }
            this.patterns = patList.toArray((CraftPattern<K>[]) new CraftPattern<?>[patList.size()]);
            this.patternToId = patMap;
            int[] defaultPid = new int[orderSize];
            Arrays.fill(defaultPid, -2);
            this.defaultPatternIdByItem = defaultPid;
            this.patternInputRanks = new int[this.patterns.length][];
        }

        private int defaultPatternId(int rank) {
            int pid = defaultPatternIdByItem[rank];
            if (pid != -2) return pid;
            List<CraftPattern<K>> ps = patternsByItemId[rank];
            if (ps.isEmpty()) {
                pid = -1;
            } else {
                CraftPattern<K> chosen;
                if (ps.size() == 1) {
                    chosen = ps.get(0);
                } else if (capacityOwner != null) {
                    List<CraftPattern<K>> ordered = replayMatchesOwnerOrder
                            ? capacityOwner.capacityOrderForId(rank)
                            : capacityOwner.replayCapacityOrderForId(rank);
                    chosen = ordered.get(0);
                } else {
                    @SuppressWarnings("unchecked")
                    K key = (K) items[rank];
                    chosen = capacityOrderFallback.getOrDefault(key, ps).get(0);
                }
                pid = patternToId.get(chosen).intValue();
            }
            defaultPatternIdByItem[rank] = pid;
            return pid;
        }

        private int[] patternIdsForItem(int itemId) {
            int[][][] pages = patternIdsByItemPages;
            if (pages == null) {
                pages = new int[(patternsByItemId.length + PAGE_MASK) >>> PAGE_SHIFT][][];
                patternIdsByItemPages = pages;
            }
            int p = itemId >>> PAGE_SHIFT;
            int[][] page = pages[p];
            if (page == null) {
                page = new int[PAGE_SIZE][];
                pages[p] = page;
            }
            int o = itemId & PAGE_MASK;
            int[] pids = page[o];
            if (pids != null) return pids;
            List<CraftPattern<K>> ps = patternsByItemId[itemId];
            int len = ps.size();
            if (len == 0) {
                page[o] = EMPTY_PIDS;
                return EMPTY_PIDS;
            }
            pids = new int[len];
            for (int i = 0; i < len; i++) {
                pids[i] = patternToId.get(ps.get(i)).intValue();
            }
            page[o] = pids;
            return pids;
        }

        private int[] patternInputItemIds(int pid) {
            int[][][] idPages = patternInputIdPages;
            if (idPages == null) {
                int numPages = (patterns.length + PAGE_MASK) >>> PAGE_SHIFT;
                idPages = new int[numPages][][];
                patternInputIdPages = idPages;
                patternInputAmtPages = new long[numPages][][];
                patternOutputAmtPages = new long[numPages][];
            }
            int p = pid >>> PAGE_SHIFT;
            int[][] idPage = idPages[p];
            if (idPage == null) {
                idPage = new int[PAGE_SIZE][];
                idPages[p] = idPage;
                patternInputAmtPages[p] = new long[PAGE_SIZE][];
                patternOutputAmtPages[p] = new long[PAGE_SIZE];
            }
            int o = pid & PAGE_MASK;
            int[] inIds = idPage[o];
            if (inIds != null) return inIds;
            CraftPattern<K> pattern = patterns[pid];
            List<CraftInput<K>> inputs = pattern.inputs();
            int len = inputs.size();
            inIds = new int[len];
            long[] inAmts = new long[len];
            for (int s = 0; s < len; s++) {
                CraftInput<K> input = inputs.get(s);
                if (input.returned() || input.reusableStockSource() != null) {
                    inIds[s] = -1;
                    inAmts[s] = -1L;
                } else {
                    inIds[s] = lookupId(itemToId, itemToIdPrimitive, input.key());
                    inAmts[s] = input.amount();
                }
            }
            patternOutputAmtPages[p][o] = pattern.outputAmount();
            patternInputAmtPages[p][o] = inAmts;
            idPage[o] = inIds;
            return inIds;
        }
    }

    /** Frozen discovery for one orientation, with thread-confined, lazily published lookup tables. */
    private static final class PreparedGraph<K> {
        private final CraftGraph<K> graph;
        private final List<K> order;
        private final Set<K> items;
        private final Set<K> cutOutputs;
        private final Map<K, List<CraftPattern<K>>> patternsByOutput;
        private final Object[] orderItems;
        private final Map<K, Integer> itemToId;
        private final boolean itemToIdPrimitive;
        private final List<CraftPattern<K>>[] patternsById;
        private final long[] capacityById;
        private final List<CraftPattern<K>>[] capacityOrderById;
        private final Map<CraftPattern<K>, Set<K>> uncutPositiveFeedbackOutputs;
        private final Map<CraftPattern<K>, Set<K>> suppressedPositiveFeedbackOutputs;
        private final Map<CraftPattern<K>, Map<K, Long>> linearContainerBootstrapReserves;
        private final Map<CraftPattern<K>, List<FeedbackSeedBootstrap<K>>> feedbackSeedBootstraps;
        private final Map<CraftPattern<K>, List<FeedbackSeedBootstrap<K>>> feedbackSeedConverters;
        private final List<ConservativeFeedbackAnalysis.Component<K>> conservativeFeedbackComponents;
        private final List<ConservativeFeedbackAnalysis.FallbackComponent<K>>
                canonicalFeedbackFallbackComponents;
        private final boolean seedOrdered;
        private final boolean hasSelfReturnedSeeds;
        private final Set<K> seedOrderedDependencyCone;
        private final Map<K, Long> capacity;
        private final IdentityHashMap<CraftPattern<K>, Long> capacityScoreByPattern;
        private final Map<K, List<CraftPattern<K>>> capacityOrderByOutput;
        private final LazyCapacityOrderMap<K> lazyCapacityOrder;
        private static final long[] EMPTY_DIAG_COSTS = new long[0];
        private Map<CraftPattern<K>, Map<K, Long>> directRawConsumablesByPattern;
        private Map<CraftPattern<K>, Integer> materialFootprintByPattern;
        private boolean materialFootprintsPrimitive;
        /** Lazy per-order-id static feature caches (never trigger materialFootprints eagerly). */
        private byte[] contendedById;
        private List<CraftPattern<K>>[] distinctBranchesById;
        private int[] distinctPrunedById;
        private Object[][] sharedDiagnosticInputsByDistinctId;
        private Object[][] sharedDiagnosticInputsByPatternId;
        /** Cold-path diagnostic cost cache and MissingRefinement rebind origins. */
        private DiagnosticReuseState<K> diagnosticReuse;
        private final boolean replayOrderMatchesOrder;
        private Object[] replayItems;
        private Map<K, Integer> replayItemToId;
        private boolean replayItemToIdPrimitive;
        private List<CraftPattern<K>>[] replayPatternsById;
        private int[] replayToOrderId;
        private RecursiveIndex<K> recursiveIndex;
        private LowWidthDecisions<K> lowWidthDecisions;
        private LowWidthTemplate<K> coupledLowWidthTemplate;
        private LowWidthTemplate<K> relaxedLowWidthTemplate;
        private final ByproductSchedule<K> byproductSchedule;
        private final int patternCount;
        private final int inputCount;
        private final int contendedOutputCount;

        @SuppressWarnings("unchecked")
        private PreparedGraph(
                CraftGraph<K> graph,
                List<K> order,
                Set<K> items,
                Set<K> cutOutputs,
                Map<K, List<CraftPattern<K>>> patternsByOutput,
                Object[] orderItems,
                Map<K, Integer> itemToId,
                boolean itemToIdPrimitive,
                List<CraftPattern<K>>[] patternsById,
                long[] capacityById,
                List<CraftPattern<K>>[] capacityOrderById,
                Map<CraftPattern<K>, Set<K>> uncutPositiveFeedbackOutputs,
                Map<CraftPattern<K>, Set<K>> suppressedPositiveFeedbackOutputs,
                Map<CraftPattern<K>, Map<K, Long>> linearContainerBootstrapReserves,
                Map<CraftPattern<K>, List<FeedbackSeedBootstrap<K>>> feedbackSeedBootstraps,
                Map<CraftPattern<K>, List<FeedbackSeedBootstrap<K>>> feedbackSeedConverters,
                List<ConservativeFeedbackAnalysis.Component<K>> conservativeFeedbackComponents,
                List<ConservativeFeedbackAnalysis.FallbackComponent<K>>
                        canonicalFeedbackFallbackComponents,
                boolean seedOrdered,
                boolean hasSelfReturnedSeeds,
                Set<K> seedOrderedDependencyCone,
                Map<K, Long> capacity,
                IdentityHashMap<CraftPattern<K>, Long> capacityScoreByPattern,
                Map<K, List<CraftPattern<K>>> capacityOrderByOutput,
                ByproductSchedule<K> byproductSchedule,
                int patternCount,
                int inputCount,
                int contendedOutputCount) {
            this.graph = graph;
            this.order = order;
            this.items = items;
            this.cutOutputs = cutOutputs;
            this.patternsByOutput = patternsByOutput;
            this.orderItems = orderItems;
            this.itemToId = itemToId;
            this.itemToIdPrimitive = itemToIdPrimitive;
            this.patternsById = patternsById;
            this.capacityById = capacityById;
            this.capacityOrderById = capacityOrderById;
            this.uncutPositiveFeedbackOutputs = uncutPositiveFeedbackOutputs;
            this.suppressedPositiveFeedbackOutputs = suppressedPositiveFeedbackOutputs;
            this.linearContainerBootstrapReserves = linearContainerBootstrapReserves;
            this.feedbackSeedBootstraps = feedbackSeedBootstraps;
            this.feedbackSeedConverters = feedbackSeedConverters;
            this.conservativeFeedbackComponents = List.copyOf(conservativeFeedbackComponents);
            this.canonicalFeedbackFallbackComponents =
                    List.copyOf(canonicalFeedbackFallbackComponents);
            this.seedOrdered = seedOrdered;
            this.hasSelfReturnedSeeds = hasSelfReturnedSeeds;
            this.seedOrderedDependencyCone = seedOrderedDependencyCone;
            this.capacity = capacity;
            this.capacityScoreByPattern = capacityScoreByPattern;
            this.capacityOrderByOutput = capacityOrderByOutput;
            this.lazyCapacityOrder = capacityOrderByOutput instanceof LazyCapacityOrderMap<?>
                    ? (LazyCapacityOrderMap<K>) capacityOrderByOutput : null;
            this.byproductSchedule = byproductSchedule;
            this.patternCount = patternCount;
            this.inputCount = inputCount;
            this.contendedOutputCount = contendedOutputCount;
            List<K> ro = byproductSchedule.order();
            boolean sameOrder = orderItems != null && ro.size() == orderItems.length;
            if (sameOrder) {
                for (int i = 0, len = ro.size(); i < len; i++) {
                    if (ro.get(i) != orderItems[i]) {
                        sameOrder = false;
                        break;
                    }
                }
            }
            this.replayOrderMatchesOrder = sameOrder;
        }

        private boolean canRebindStock() {
            return orderItems != null && itemToId != null && patternsById != null && lazyCapacityOrder != null;
        }

        @SuppressWarnings("unchecked")
        private PreparedGraph<K> rebindStock(CraftGraph<K> nextGraph, Map<K, Long> supplied) {
            boolean rawLeavesOnly = true;
            for (var entry : supplied.entrySet()) {
                if (entry.getValue() != null && entry.getValue() > 0L
                        && !patternsByOutput.getOrDefault(entry.getKey(), List.of()).isEmpty()) {
                    rawLeavesOnly = false;
                    break;
                }
            }
            int n = orderItems.length;
            long[] capArr = new long[n];
            if (!feedbackSeedBootstraps.isEmpty()) {
                Arrays.fill(capArr, -1L);
            }
            IndexedLongMap<K> nextCap = new IndexedLongMap<>(orderItems, itemToId, itemToIdPrimitive, capArr);
            for (int i = n - 1; i >= 0; i--) {
                if ((i & 511) == 0) PlanningCancellation.check();
                K x = (K) orderItems[i];
                long best = 0L;
                List<CraftPattern<K>> patterns = patternsById[i];
                for (int pIndex = 0, pLen = patterns.size(); pIndex < pLen; pIndex++) {
                    best = Math.max(best, producibleViaIndexedStatic(
                            patterns.get(pIndex), nextGraph, capArr, itemToId, itemToIdPrimitive,
                            nextCap, patternsById, patternsByOutput, feedbackSeedBootstraps, null));
                    if (Sat.isSaturated(best)) break;
                }
                capArr[i] = Sat.add(nextGraph.stock(x), best);
            }
            List<CraftPattern<K>>[] capOrderByIdArr = (List<CraftPattern<K>>[]) new List<?>[n];
            LazyCapacityOrderMap<K> lazyMap = new LazyCapacityOrderMap<>(
                    nextGraph, orderItems, itemToId, itemToIdPrimitive, patternsById,
                    capArr, nextCap, feedbackSeedBootstraps, capOrderByIdArr, contendedOutputCount);
            PreparedGraph<K> copy = new PreparedGraph<>(
                    nextGraph, order, items, cutOutputs, patternsByOutput,
                    orderItems, itemToId, itemToIdPrimitive, patternsById,
                    capArr, capOrderByIdArr, uncutPositiveFeedbackOutputs,
                    suppressedPositiveFeedbackOutputs, linearContainerBootstrapReserves,
                    feedbackSeedBootstraps, feedbackSeedConverters,
                    conservativeFeedbackComponents, canonicalFeedbackFallbackComponents,
                    seedOrdered, hasSelfReturnedSeeds, seedOrderedDependencyCone,
                    nextCap, new IdentityHashMap<>(), lazyMap,
                    byproductSchedule, patternCount, inputCount, contendedOutputCount);
            PreparedGraph<K> rootTopo = this.topologyOrigin() != null ? this.topologyOrigin() : this;
            PreparedGraph<K> rootFp = rawLeavesOnly
                    ? (this.footprintOrigin() != null ? this.footprintOrigin() : this) : null;
            copy.diagnosticReuse = new DiagnosticReuseState<>(rootTopo, rootFp);
            copy.directRawConsumablesByPattern = rootTopo.directRawConsumablesByPattern;
            copy.sharedDiagnosticInputsByPatternId = rootTopo.sharedDiagnosticInputsByPatternId;
            copy.replayItems = rootTopo.replayItems;
            copy.replayItemToId = rootTopo.replayItemToId;
            copy.replayItemToIdPrimitive = rootTopo.replayItemToIdPrimitive;
            copy.replayPatternsById = rootTopo.replayPatternsById;
            copy.replayToOrderId = rootTopo.replayToOrderId;
            if (rootFp != null) {
                copy.materialFootprintByPattern = rootFp.materialFootprintByPattern;
                copy.materialFootprintsPrimitive = rootFp.materialFootprintsPrimitive;
                copy.contendedById = rootFp.contendedById;
            }
            return copy;
        }

        private PreparedGraph<K> topologyOrigin() {
            return diagnosticReuse != null ? diagnosticReuse.topologyOrigin : null;
        }

        private PreparedGraph<K> footprintOrigin() {
            return diagnosticReuse != null ? diagnosticReuse.footprintOrigin : null;
        }

        private DiagnosticReuseState<K> ensureDiagnosticReuse() {
            DiagnosticReuseState<K> state = diagnosticReuse;
            if (state == null) {
                state = new DiagnosticReuseState<>(null, null);
                diagnosticReuse = state;
            }
            return state;
        }

        private long[] cachedDiagnosticUnitCosts(boolean isOrder) {
            DiagnosticReuseState<K> state = diagnosticReuse;
            if (state == null) return null;
            long[] local = isOrder ? state.orderDiagnosticCosts : state.replayDiagnosticCosts;
            if (local != null) return local;
            PreparedGraph<K> topo = state.topologyOrigin;
            if (topo == null || topo.diagnosticReuse == null) return null;
            return isOrder ? topo.diagnosticReuse.orderDiagnosticCosts : topo.diagnosticReuse.replayDiagnosticCosts;
        }

        private void storeDiagnosticUnitCosts(boolean isOrder, long[] arr) {
            DiagnosticReuseState<K> state = ensureDiagnosticReuse();
            if (isOrder) {
                state.orderDiagnosticCosts = arr;
                if (state.topologyOrigin != null) {
                    state.topologyOrigin.ensureDiagnosticReuse().orderDiagnosticCosts = arr;
                }
            } else {
                state.replayDiagnosticCosts = arr;
                if (state.topologyOrigin != null) {
                    state.topologyOrigin.ensureDiagnosticReuse().replayDiagnosticCosts = arr;
                }
            }
        }

        private List<CraftPattern<K>> capacityOrderForId(int orderId) {
            if (lazyCapacityOrder != null) {
                return lazyCapacityOrder.orderForId(orderId);
            }
            return capacityOrderById != null ? capacityOrderById[orderId] : patternsById[orderId];
        }

        @SuppressWarnings("unchecked")
        private List<CraftPattern<K>> replayCapacityOrderForId(int replayId) {
            if (replayOrderMatchesOrder) return capacityOrderForId(replayId);
            ensureReplayIndex();
            int oid = replayToOrderId[replayId];
            if (oid >= 0) return capacityOrderForId(oid);
            List<CraftPattern<K>> ps = replayPatternsById[replayId];
            return ps.size() < 2 ? ps : capacityOrderByOutput.getOrDefault((K) replayItems[replayId], ps);
        }

        @SuppressWarnings("unchecked")
        private void ensureReplayIndex() {
            if (replayOrderMatchesOrder || replayItemToId != null) return;
            List<K> ro = byproductSchedule.order();
            int len = ro.size();
            Object[] rItems = new Object[len];
            boolean primitive = len > PrimitiveMapOps.LARGE_THRESHOLD;
            Map<K, Integer> rIds = primitive ? PrimitiveMapOps.newKeyIdMap(len) : Maps.newHashMapWithExpectedSize(len);
            List<CraftPattern<K>>[] rPatterns = (List<CraftPattern<K>>[]) new List<?>[len];
            int[] toOrder = new int[len];
            for (int i = 0; i < len; i++) {
                K key = ro.get(i);
                rItems[i] = key;
                if (primitive) PrimitiveMapOps.putKeyId(rIds, key, i);
                else rIds.put(key, i);
                int idx = itemToId != null ? lookupId(itemToId, itemToIdPrimitive, key) : -1;
                if (idx >= 0) {
                    toOrder[i] = idx;
                    rPatterns[i] = patternsById[idx];
                } else {
                    toOrder[i] = -1;
                    rPatterns[i] = patternsByOutput.getOrDefault(key, List.of());
                }
            }
            this.replayItems = rItems;
            this.replayItemToId = rIds;
            this.replayItemToIdPrimitive = primitive;
            this.replayPatternsById = rPatterns;
            this.replayToOrderId = toOrder;
        }

        private Object[] replayItems() {
            if (replayOrderMatchesOrder) return orderItems;
            ensureReplayIndex();
            return replayItems;
        }

        private Map<K, Integer> replayItemToId() {
            if (replayOrderMatchesOrder) return itemToId;
            ensureReplayIndex();
            return replayItemToId;
        }

        private boolean replayItemToIdPrimitive() {
            if (replayOrderMatchesOrder) return itemToIdPrimitive;
            ensureReplayIndex();
            return replayItemToIdPrimitive;
        }

        private List<CraftPattern<K>>[] replayPatternsById() {
            if (replayOrderMatchesOrder) return patternsById;
            ensureReplayIndex();
            return replayPatternsById;
        }

        private int[] replayToOrderId() {
            if (replayOrderMatchesOrder) return null;
            ensureReplayIndex();
            return replayToOrderId;
        }

        private boolean isContendedOutputByOrderId(int orderId) {
            List<CraftPattern<K>> ps = patternsById[orderId];
            if (ps.size() < 2) return false;
            byte[] cache = contendedById;
            if (cache != null) {
                byte cached = cache[orderId];
                if (cached != 0) return cached == 2;
            }
            Map<CraftPattern<K>, Integer> footprints = materialFootprints();
            if (footprints.isEmpty()) return true;
            boolean contended = false;
            if (materialFootprintsPrimitive) {
                int first = PrimitiveMapOps.getFootprintId(footprints, ps.get(0));
                if (first == 0) {
                    contended = true;
                } else {
                    for (int i = 1, size = ps.size(); i < size; i++) {
                        int fp = PrimitiveMapOps.getFootprintId(footprints, ps.get(i));
                        if (fp == 0 || first != fp) {
                            contended = true;
                            break;
                        }
                    }
                }
            } else {
                Integer first = footprints.get(ps.get(0));
                if (first == null) {
                    contended = true;
                } else {
                    for (int i = 1, size = ps.size(); i < size; i++) {
                        Integer fp = footprints.get(ps.get(i));
                        if (fp == null || !first.equals(fp)) {
                            contended = true;
                            break;
                        }
                    }
                }
            }
            if (cache == null) {
                PreparedGraph<K> fpOrigin = footprintOrigin();
                if (fpOrigin != null && fpOrigin.contendedById != null) {
                    cache = fpOrigin.contendedById;
                } else {
                    cache = new byte[patternsById.length];
                    if (fpOrigin != null) fpOrigin.contendedById = cache;
                }
                contendedById = cache;
            }
            cache[orderId] = (byte) (contended ? 2 : 1);
            return contended;
        }

        @SuppressWarnings("unchecked")
        private List<CraftPattern<K>> distinctMaterialBranchesByOrderId(
                int orderId, DiagnosticsCollector diagnostics) {
            List<CraftPattern<K>> ordered = capacityOrderForId(orderId);
            int size = ordered.size();
            if (size < 2) return ordered;
            List<CraftPattern<K>>[] cache = distinctBranchesById;
            if (cache != null) {
                List<CraftPattern<K>> cached = cache[orderId];
                if (cached != null) {
                    diagnostics.recordEquivalentRoutesPruned(distinctPrunedById[orderId]);
                    return cached;
                }
            }
            Map<CraftPattern<K>, Integer> footprints = materialFootprints();
            if (footprints.isEmpty()) return ordered;
            boolean primitiveFp = materialFootprintsPrimitive;
            List<CraftPattern<K>> distinct;
            if (size <= 16) {
                int[] seen = new int[size];
                int seenCount = 0;
                List<CraftPattern<K>> filtered = null;
                for (int i = 0; i < size; i++) {
                    CraftPattern<K> pattern = ordered.get(i);
                    int fp;
                    if (primitiveFp) {
                        fp = PrimitiveMapOps.getFootprintId(footprints, pattern);
                    } else {
                        Integer fpObj = footprints.get(pattern);
                        fp = fpObj == null ? 0 : fpObj.intValue();
                    }
                    boolean keep;
                    if (fp == 0) {
                        keep = true;
                    } else {
                        keep = true;
                        for (int j = 0; j < seenCount; j++) {
                            if (seen[j] == fp) {
                                keep = false;
                                break;
                            }
                        }
                        if (keep) seen[seenCount++] = fp;
                    }
                    if (keep) {
                        if (filtered != null) filtered.add(pattern);
                    } else if (filtered == null) {
                        filtered = new ArrayList<>(size - 1);
                        for (int k = 0; k < i; k++) filtered.add(ordered.get(k));
                    }
                }
                distinct = filtered == null ? ordered : List.copyOf(filtered);
            } else {
                Set<Integer> seen = Sets.newHashSetWithExpectedSize(size);
                List<CraftPattern<K>> filtered = new ArrayList<>(size);
                for (int i = 0; i < size; i++) {
                    CraftPattern<K> pattern = ordered.get(i);
                    Integer fp = footprints.get(pattern);
                    if (fp == null || seen.add(fp)) {
                        filtered.add(pattern);
                    }
                }
                distinct = filtered.size() == size ? ordered : List.copyOf(filtered);
            }
            int pruned = size - distinct.size();
            if (cache == null) {
                cache = (List<CraftPattern<K>>[]) new List<?>[patternsById.length];
                distinctBranchesById = cache;
                distinctPrunedById = new int[patternsById.length];
            }
            cache[orderId] = distinct;
            distinctPrunedById[orderId] = pruned;
            diagnostics.recordEquivalentRoutesPruned(pruned);
            return distinct;
        }

        private Object[] sharedDiagnosticInputsForDistinct(int orderId, List<CraftPattern<K>> routes) {
            Object[][] cache = sharedDiagnosticInputsByDistinctId;
            if (cache != null) {
                Object[] cached = cache[orderId];
                if (cached != null) return cached;
            }
            Object[] computed = PlannerGraphHelpers.computeSharedDiagnosticInputs(routes);
            if (cache == null) {
                cache = new Object[patternsById.length][];
                sharedDiagnosticInputsByDistinctId = cache;
            }
            cache[orderId] = computed;
            return computed;
        }

        private Object[] sharedDiagnosticInputsForPatterns(int orderId, List<CraftPattern<K>> routes) {
            Object[][] cache = sharedDiagnosticInputsByPatternId;
            if (cache != null) {
                Object[] cached = cache[orderId];
                if (cached != null) return cached;
            }
            Object[] computed = PlannerGraphHelpers.computeSharedDiagnosticInputs(routes);
            if (cache == null) {
                cache = new Object[patternsById.length][];
                sharedDiagnosticInputsByPatternId = cache;
            }
            cache[orderId] = computed;
            return computed;
        }

        private RecursiveIndex<K> recursiveIndex(List<K> replayOrder) {
            RecursiveIndex<K> cached = recursiveIndex;
            if (cached == null || cached.replayOrder != replayOrder) {
                Map<K, Integer> baseIds = null;
                boolean baseIdsPrimitive = false;
                Object[] baseIt = null;
                List<CraftPattern<K>>[] basePats = null;
                PreparedGraph<K> capOwner = null;
                boolean matchesOrder = false;
                if (replayOrder == order && itemToId != null) {
                    baseIds = itemToId;
                    baseIdsPrimitive = itemToIdPrimitive;
                    baseIt = orderItems;
                    basePats = patternsById;
                    capOwner = this;
                    matchesOrder = true;
                } else if (replayOrder == byproductSchedule.order() && itemToId != null) {
                    baseIds = replayItemToId();
                    baseIdsPrimitive = replayItemToIdPrimitive();
                    baseIt = replayItems();
                    basePats = replayPatternsById();
                    capOwner = this;
                    matchesOrder = replayOrderMatchesOrder;
                }
                cached = new RecursiveIndex<>(
                        replayOrder, items, patternsByOutput, capacityOrderByOutput, patternCount,
                        baseIds, baseIdsPrimitive, baseIt, basePats, capOwner, matchesOrder);
                recursiveIndex = cached;
            }
            return cached;
        }

        private Map<CraftPattern<K>, Map<K, Long>> directRawConsumables() {
            Map<CraftPattern<K>, Map<K, Long>> cached = directRawConsumablesByPattern;
            PreparedGraph<K> topoOrigin = topologyOrigin();
            if (cached == null && topoOrigin != null) {
                cached = topoOrigin.directRawConsumablesByPattern;
                directRawConsumablesByPattern = cached;
            }
            if (cached == null) {
                // Defer direct raw-consumable indexing until recursive pruning first reads it;
                // publish only after the full orientation scan completes so cancellation stays retryable.
                cached = PlannerGraphHelpers.buildDirectRawConsumables(patternsById, itemToId, itemToIdPrimitive, patternsByOutput);
                directRawConsumablesByPattern = cached;
                if (topoOrigin != null) topoOrigin.directRawConsumablesByPattern = cached;
            }
            return cached;
        }

        private Map<CraftPattern<K>, Integer> materialFootprints() {
            PreparedGraph<K> fpOrigin = footprintOrigin();
            if (materialFootprintByPattern == null && fpOrigin != null
                    && fpOrigin.materialFootprintByPattern != null) {
                materialFootprintByPattern = fpOrigin.materialFootprintByPattern;
                materialFootprintsPrimitive = fpOrigin.materialFootprintsPrimitive;
            }
            if (materialFootprintByPattern == null) {
                // Linear plans need no equivalence proof. Publish only a completed immutable
                // index; a cancelled build remains retryable on this exact stock/orientation.
                materialFootprintByPattern = MaterialFootprintIndex.build(
                        graph, order, patternsByOutput, itemToId, patternsById, patternCount);
                materialFootprintsPrimitive = patternCount > PrimitiveMapOps.LARGE_THRESHOLD
                        && PrimitiveMapOps.isPrimitivePatternMap(materialFootprintByPattern);
                if (fpOrigin != null) {
                    fpOrigin.materialFootprintByPattern = materialFootprintByPattern;
                    fpOrigin.materialFootprintsPrimitive = materialFootprintsPrimitive;
                }
            }
            return materialFootprintByPattern;
        }
    }

    /** Read-only Map view over a dense primitive long[] table aligned with {@code orderItems}. */
    private static final class IndexedLongMap<K> extends AbstractMap<K, Long> {
        private final Object[] orderItems;
        private final Map<K, Integer> itemToId;
        private final boolean itemToIdPrimitive;
        private final long[] values;

        private IndexedLongMap(
                Object[] orderItems, Map<K, Integer> itemToId, boolean itemToIdPrimitive, long[] values) {
            this.orderItems = orderItems;
            this.itemToId = itemToId;
            this.itemToIdPrimitive = itemToIdPrimitive;
            this.values = values;
        }

        @Override public int size() { return orderItems.length; }
        @Override public boolean isEmpty() { return orderItems.length == 0; }
        @Override public Long put(K key, Long value) { throw new UnsupportedOperationException(); }
        @Override public Long remove(Object key) { throw new UnsupportedOperationException(); }
        @Override public void putAll(Map<? extends K, ? extends Long> m) { throw new UnsupportedOperationException(); }
        @Override public void clear() { throw new UnsupportedOperationException(); }

        @Override
        public boolean containsKey(Object key) {
            int id = lookupId(itemToId, itemToIdPrimitive, key);
            return id >= 0 && values[id] >= 0L;
        }

        @Override
        public Long get(Object key) {
            int id = lookupId(itemToId, itemToIdPrimitive, key);
            if (id < 0) return null;
            long v = values[id];
            return v < 0L ? null : Long.valueOf(v);
        }

        @Override
        public Long getOrDefault(Object key, Long defaultValue) {
            int id = lookupId(itemToId, itemToIdPrimitive, key);
            if (id < 0) return defaultValue;
            long v = values[id];
            return v < 0L ? defaultValue : Long.valueOf(v);
        }

        @Override
        public Set<Entry<K, Long>> entrySet() {
            return new AbstractSet<>() {
                @Override public int size() { return orderItems.length; }

                @Override
                public Iterator<Entry<K, Long>> iterator() {
                    return new Iterator<>() {
                        private int index;

                        @Override public boolean hasNext() { return index < orderItems.length; }

                        @Override
                        @SuppressWarnings("unchecked")
                        public Entry<K, Long> next() {
                            if (index >= orderItems.length) throw new NoSuchElementException();
                            int i = index++;
                            return new SimpleImmutableEntry<>((K) orderItems[i], values[i]);
                        }
                    };
                }
            };
        }
    }

    /**
     * Read-only lazy Map view computing per-node capacity-sorted route lists on first access.
     * Avoids sorting thousands of unvisited multi-route outputs during orientation compilation while
     * preserving exact immutability, keySet membership, and sharing semantics across replays.
     */
    private static final class LazyCapacityOrderMap<K> extends AbstractMap<K, List<CraftPattern<K>>> {
        private final CraftGraph<K> graph;
        private final Object[] orderItems;
        private final Map<K, Integer> itemToId;
        private final boolean itemToIdPrimitive;
        private final List<CraftPattern<K>>[] patternsById;
        private final long[] capacityById;
        private final Map<K, Long> capacity;
        private final Map<CraftPattern<K>, List<FeedbackSeedBootstrap<K>>> bootstrapsByPattern;
        private final List<CraftPattern<K>>[] cacheById;
        private final int multiRouteCount;
        private final ToLongFunction<CraftPattern<K>> unmemoizedScoreFn;
        private final ToLongFunction<CraftPattern<K>> directStockFn;
        private CapacityRouteOrder<K> scratch;

        private LazyCapacityOrderMap(
                CraftGraph<K> graph,
                Object[] orderItems,
                Map<K, Integer> itemToId,
                boolean itemToIdPrimitive,
                List<CraftPattern<K>>[] patternsById,
                long[] capacityById,
                Map<K, Long> capacity,
                Map<CraftPattern<K>, List<FeedbackSeedBootstrap<K>>> bootstrapsByPattern,
                List<CraftPattern<K>>[] cacheById,
                int multiRouteCount) {
            this.graph = graph;
            this.orderItems = orderItems;
            this.itemToId = itemToId;
            this.itemToIdPrimitive = itemToIdPrimitive;
            this.patternsById = patternsById;
            this.capacityById = capacityById;
            this.capacity = capacity;
            this.bootstrapsByPattern = bootstrapsByPattern;
            this.cacheById = cacheById;
            this.multiRouteCount = multiRouteCount;
            this.unmemoizedScoreFn = pattern -> producibleViaIndexedStatic(
                    pattern, graph, capacityById, itemToId, itemToIdPrimitive, capacity, patternsById, null,
                    bootstrapsByPattern, null);
            this.directStockFn = p -> preexistingStockCapacityStatic(graph, p);
        }

        private List<CraftPattern<K>> orderForId(int id) {
            List<CraftPattern<K>> cached = cacheById[id];
            if (cached != null) return cached;
            List<CraftPattern<K>> ps = patternsById[id];
            if (ps.size() < 2) {
                cacheById[id] = ps;
                return ps;
            }
            List<CraftPattern<K>> ordered = CapacityRouteOrder.smallOrder(ps, unmemoizedScoreFn);
            if (ordered == null) {
                Map<CraftPattern<K>, Long> localMemo = new IdentityHashMap<>(ps.size());
                ToLongFunction<CraftPattern<K>> scoreFn = pattern -> producibleViaIndexedStatic(
                        pattern, graph, capacityById, itemToId, itemToIdPrimitive, capacity, patternsById, null,
                        bootstrapsByPattern, localMemo);
                if (scratch == null) scratch = new CapacityRouteOrder<>();
                ordered = scratch.freeze(ps, scoreFn, directStockFn);
            }
            List<CraftPattern<K>> frozen = List.copyOf(ordered);
            cacheById[id] = frozen;
            return frozen;
        }

        @Override public int size() { return multiRouteCount; }
        @Override public boolean isEmpty() { return multiRouteCount == 0; }
        @Override public List<CraftPattern<K>> put(K key, List<CraftPattern<K>> value) { throw new UnsupportedOperationException(); }
        @Override public List<CraftPattern<K>> remove(Object key) { throw new UnsupportedOperationException(); }
        @Override public void putAll(Map<? extends K, ? extends List<CraftPattern<K>>> m) { throw new UnsupportedOperationException(); }
        @Override public void clear() { throw new UnsupportedOperationException(); }

        @Override
        public boolean containsKey(Object key) {
            int id = lookupId(itemToId, itemToIdPrimitive, key);
            return id >= 0 && patternsById[id].size() > 1;
        }

        @Override
        public List<CraftPattern<K>> get(Object key) {
            int id = lookupId(itemToId, itemToIdPrimitive, key);
            if (id < 0 || patternsById[id].size() < 2) return null;
            return orderForId(id);
        }

        @Override
        public Set<Entry<K, List<CraftPattern<K>>>> entrySet() {
            return new AbstractSet<>() {
                @Override public int size() { return multiRouteCount; }

                @Override
                public Iterator<Entry<K, List<CraftPattern<K>>>> iterator() {
                    return new Iterator<>() {
                        private int cursor = advance(0);

                        private int advance(int from) {
                            while (from < patternsById.length && patternsById[from].size() < 2) from++;
                            return from;
                        }

                        @Override public boolean hasNext() { return cursor < patternsById.length; }

                        @Override
                        @SuppressWarnings("unchecked")
                        public Entry<K, List<CraftPattern<K>>> next() {
                            if (cursor >= patternsById.length) throw new NoSuchElementException();
                            int id = cursor;
                            cursor = advance(id + 1);
                            return new SimpleImmutableEntry<>((K) orderItems[id], orderForId(id));
                        }
                    };
                }
            };
        }
    }

    /** Cached decision nodes shared by coupled and raw-stock-relaxed low-width passes. */
    private static final class LowWidthDecisions<K> {
        final K target;
        final boolean materialDagProjection;
        final int[] decisionById;
        final int decisionCount;

        LowWidthDecisions(K target, boolean materialDagProjection, int[] decisionById, int decisionCount) {
            this.target = target;
            this.materialDagProjection = materialDagProjection;
            this.decisionById = decisionById;
            this.decisionCount = decisionCount;
        }

        boolean matches(K queryTarget, boolean queryProjection) {
            return this.materialDagProjection == queryProjection && this.target.equals(queryTarget);
        }
    }

    /** Static per-(PreparedGraph, target, projection, mode) component partition; reused across amount probes. */
    private static final class LowWidthTemplate<K> {
        final K target;
        final boolean materialDagProjection;
        final int coupledComponents;
        final boolean empty;
        final int rejectedPeakWidth;
        final int[] componentById;
        final List<K>[] itemsByComp;
        final List<CraftPattern<K>>[] patternsByComp;
        final boolean[] hasComponentByproducts;
        final int[] widths;
        final boolean[] hasSpeculativeByproduct;
        final boolean[] exactEligible;
        final boolean[] orderedValidation;
        final boolean[] exactProof;
        final long optimisticCapacity;
        final List<K> analysisOrder;

        LowWidthTemplate(
                K target,
                boolean materialDagProjection,
                int coupledComponents,
                boolean empty,
                int rejectedPeakWidth,
                int[] componentById,
                List<K>[] itemsByComp,
                List<CraftPattern<K>>[] patternsByComp,
                boolean[] hasComponentByproducts,
                int[] widths,
                boolean[] hasSpeculativeByproduct,
                boolean[] exactEligible,
                boolean[] orderedValidation,
                boolean[] exactProof,
                long optimisticCapacity,
                List<K> analysisOrder) {
            this.target = target;
            this.materialDagProjection = materialDagProjection;
            this.coupledComponents = coupledComponents;
            this.empty = empty;
            this.rejectedPeakWidth = rejectedPeakWidth;
            this.componentById = componentById;
            this.itemsByComp = itemsByComp;
            this.patternsByComp = patternsByComp;
            this.hasComponentByproducts = hasComponentByproducts;
            this.widths = widths;
            this.hasSpeculativeByproduct = hasSpeculativeByproduct;
            this.exactEligible = exactEligible;
            this.orderedValidation = orderedValidation;
            this.exactProof = exactProof;
            this.optimisticCapacity = optimisticCapacity;
            this.analysisOrder = analysisOrder;
        }

        static <K> LowWidthTemplate<K> empty(K target, boolean materialDagProjection, int coupledComponents) {
            return new LowWidthTemplate<>(target, materialDagProjection, coupledComponents,
                    true, -1, null, null, null, null, null, null, null, null, null, 0L, List.of());
        }

        static <K> LowWidthTemplate<K> rejected(
                K target, boolean materialDagProjection, int coupledComponents, int peakWidth) {
            return new LowWidthTemplate<>(target, materialDagProjection, coupledComponents,
                    true, peakWidth, null, null, null, null, null, null, null, null, null, 0L, List.of());
        }

        boolean matches(K queryTarget, boolean queryProjection, int queryCoupledComponents) {
            return this.coupledComponents == queryCoupledComponents
                    && this.materialDagProjection == queryProjection
                    && this.target.equals(queryTarget);
        }
    }

    /** Mutable counters shared by all cut-orientation runs; frozen without extra graph work. */
    private static final class DiagnosticsCollector {
        private final int reachableWorkEstimate;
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
        private int missingRefinementProbes;
        private int missingRefinementImprovements;
        private long missingRefinementNanos;
        private boolean searchCutoff;
        private int consumedResolutionBudget;
        private boolean resolutionCutoff;
        private int consumedFallbackBudget;
        private boolean fallbackCutoff;
        private long graphCompileNanos;
        private long linearPassNanos;
        private long searchNanos;
        private final SharedCounterBudget sharedResolutionWorkBudget;
        private final SharedCounterBudget sharedFallbackWorkBudget;

        private DiagnosticsCollector(
                int reachableWorkEstimate,
                int configuredSearchBudget,
                PlanningSession<?> session) {
            this.reachableWorkEstimate = reachableWorkEstimate;
            this.configuredSearchBudget = Math.max(1, configuredSearchBudget);
            this.configuredResolutionBudget = fallbackWorkBudget(reachableWorkEstimate);
            this.configuredFallbackBudget = configuredResolutionBudget;
            this.sharedResolutionWorkBudget = session.resolutionWorkBudget;
            this.sharedFallbackWorkBudget = session.fallbackWorkBudget;
        }

        private int fallbackBudgetLimit() {
            return configuredFallbackBudget;
        }

        private void recordPreparedGraph(PreparedGraph<?> prepared, boolean reused, long nanos) {
            if (reused) {
                reusedCompilations = increment(reusedCompilations);
            } else {
                compiledOrientations = increment(compiledOrientations);
                graphCompileNanos = addNanos(graphCompileNanos, nanos);
            }
            // Cache hits retain graph facts; contendedOutputs also gates optional optimization.
            reachableItems = Math.max(reachableItems, prepared.items.size());
            reachablePatterns = Math.max(reachablePatterns, prepared.patternCount);
            inputEdges = Math.max(inputEdges, prepared.inputCount);
            contendedOutputs = Math.max(contendedOutputs, prepared.contendedOutputCount);
            cycleCuts = Math.max(cycleCuts, prepared.cutOutputs.size());
            seedOrdered |= prepared.seedOrdered;
        }

        private void recordPrimaryCompilation(FeasibleConsumptionOptimizer.PrimaryResult<?> primary) {
            compiledOrientations = increment(compiledOrientations);
            planRuns = increment(planRuns);
            reachableItems = Math.max(reachableItems, primary.keys());
            reachablePatterns = Math.max(reachablePatterns, primary.patterns());
            inputEdges = Math.max(inputEdges, primary.inputs());
            contendedOutputs = Math.max(contendedOutputs, primary.choices());
        }

        private void recordRegionalWork(PlanningDiagnostics regional) {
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

        private void recordCompilationReuse() {
            reusedCompilations = increment(reusedCompilations);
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

        private void recordPlanRun() {
            planRuns = increment(planRuns);
        }

        private void recordHotNodeVisit() {
            hotNodeVisits = increment(hotNodeVisits);
        }

        private void recordDynamicCapacityEvaluation() {
            dynamicCapacityEvaluations = increment(dynamicCapacityEvaluations);
        }

        private void recordEquivalentRoutesPruned(int count) {
            if (count > 0) equivalentRoutesPruned = add(equivalentRoutesPruned, count);
        }

        private void recordFailureMemoHit() {
            failureMemoHits = increment(failureMemoHits);
        }

        private void recordFrontierSize(int size) {
            frontierPeak = Math.max(frontierPeak, size);
        }

        private void recordSeparatorWidth(int width) {
            separatorWidthPeak = Math.max(separatorWidthPeak, Math.max(0, width));
        }

        private void recordLowWidthAttempt() {
            lowWidthAttempts = increment(lowWidthAttempts);
        }

        private void recordLowWidthResult(
                BoundedIntegerLinearSolver.Status status, int integerNodes) {
            lowWidthIntegerNodes = add(lowWidthIntegerNodes, Math.max(0, integerNodes));
            switch (status) {
                case SOLVED -> lowWidthSolved = increment(lowWidthSolved);
                case INFEASIBLE -> lowWidthInfeasible = increment(lowWidthInfeasible);
                case BUDGET_EXHAUSTED -> lowWidthCutoffs = increment(lowWidthCutoffs);
                default -> {} // Other statuses retain ordinary fallback.
            }
        }

        private void recordLowWidthCapacityProof() {
            lowWidthInfeasible = increment(lowWidthInfeasible);
        }

        private void recordSearchCutoff() {
            searchCutoff = true;
        }

        private boolean tryConsumeResolutionWork() {
            if (consumedResolutionBudget >= configuredResolutionBudget
                    || !sharedResolutionWorkBudget.tryConsume(1)) {
                resolutionCutoff = true;
                return false;
            }
            consumedResolutionBudget = increment(consumedResolutionBudget);
            return true;
        }

        private boolean resolutionExhausted() {
            return resolutionCutoff;
        }

        private void recordFallbackWork() {
            consumedFallbackBudget = increment(consumedFallbackBudget);
        }

        private void recordFallbackCutoff() {
            fallbackCutoff = true;
        }

        private void addLinearPassNanos(long nanos) {
            linearPassNanos = addNanos(linearPassNanos, nanos);
        }

        private void addSearchNanos(long nanos) {
            searchNanos = addNanos(searchNanos, nanos);
        }

        private PlanningDiagnostics finish(long started, SearchBudget budget) {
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
    private static final class SearchBudget {
        private final int initial;
        private final int sharedAtStart;
        private int remaining;
        private final SharedCounterBudget shared;
        private final DiagnosticsCollector diagnostics;
        private boolean exhausted;

        private SearchBudget(
                int work,
                SharedCounterBudget shared,
                DiagnosticsCollector diagnostics) {
            this.initial = Math.max(1, work);
            this.remaining = initial;
            this.shared = shared;
            this.sharedAtStart = shared.remaining;
            this.diagnostics = diagnostics;
        }

        private boolean tryConsume() {
            if (remaining > 0 && shared.tryConsumeOne()) {
                remaining--;
                return true;
            }
            return markExhausted();
        }

        private boolean tryConsume(int work) {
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

        private boolean exhausted() {
            return exhausted;
        }

        private int consumed() {
            return Math.min(initial, sharedAtStart - shared.remaining);
        }
    }

    /** Monotonic counter shared by every quantity probe in one planning session. */
    static final class SharedCounterBudget {
        private static final int CANCEL_CHECK_STRIDE = 64;
        int remaining;
        private int nextCheck;

        SharedCounterBudget(int work) {
            remaining = Math.max(1, work);
            nextCheck = remaining;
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
    private static final class FallbackBudget {
        private int remaining;
        private final SharedCounterBudget shared;
        private final DiagnosticsCollector diagnostics;

        private FallbackBudget(
                int work,
                SharedCounterBudget shared,
                DiagnosticsCollector diagnostics) {
            this.remaining = Math.max(1, work);
            this.shared = shared;
            this.diagnostics = diagnostics;
        }

        private boolean tryConsume() {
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

    private record FeedbackSeedBootstrap<K>(
            CraftPattern<K> loopPattern,
            CraftInput<K> seedInput,
            CraftPattern<K> converter,
            CraftInput<K> converterInput) {

        long outputUnitsFor(long seedAmount) {
            long firings = Sat.ceilDiv(seedAmount, converter.outputAmount());
            return converterInput.unitsFor(firings);
        }

        ReusableStockSource bootstrapSource() {
            ReusableStockSource owner = seedInput.reusableStockSource();
            return new ReusableStockSource(
                    owner.storageScope(),
                    owner.poolScope(),
                    new ReusableBootstrapRoute<>(owner.routingScope(), seedInput.key()));
        }
    }

    /** Tiny union-find used only during the O(V+E) conflict-component discovery pass. */
    private static final class IntDisjointSet {
        private final int[] parent;
        private final byte[] rank;

        private IntDisjointSet(int size) {
            parent = new int[size];
            rank = new byte[size];
            for (int i = 0; i < size; i++) {
                parent[i] = i;
            }
        }

        private int find(int value) {
            int root = value;
            while (parent[root] != root) {
                root = parent[root];
            }
            while (parent[value] != value) {
                int next = parent[value];
                parent[value] = root;
                value = next;
            }
            return root;
        }

        private void union(int left, int right) {
            int leftRoot = find(left);
            int rightRoot = find(right);
            if (leftRoot == rightRoot) {
                return;
            }
            if (rank[leftRoot] < rank[rightRoot]) {
                parent[leftRoot] = rightRoot;
            } else if (rank[leftRoot] > rank[rightRoot]) {
                parent[rightRoot] = leftRoot;
            } else {
                parent[rightRoot] = leftRoot;
                rank[leftRoot]++;
            }
        }
    }


}
