package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.LazyDiagnosticUnitCosts.diagnosticRouteWithShared;
import static com.moakiee.thunderbolt.core.crafting.planner.PlannerGraphHelpers.compareGraded;
import static com.moakiee.thunderbolt.core.crafting.planner.PlannerGraphHelpers.shortestInputDistances;
import static com.moakiee.thunderbolt.core.crafting.planner.PreparedGraph.lookupId;

import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockSource;
import com.moakiee.thunderbolt.core.crafting.planner.LowWidthPartition.LowWidthComponent;
import com.moakiee.thunderbolt.core.crafting.planner.LowWidthSolver.LowWidthSolve;
import com.moakiee.thunderbolt.core.crafting.planner.PreparedGraph.IndexedLongMap;
import com.moakiee.thunderbolt.core.crafting.planner.PreparedGraph.LazyCapacityOrderMap;
import com.moakiee.thunderbolt.core.crafting.planner.PreparedGraph.RecursiveIndex;
import com.moakiee.thunderbolt.core.crafting.planner.feedback.ConservativeFeedbackAnalysis;
import com.moakiee.thunderbolt.core.crafting.planner.feedback.FeedbackBootstrap;
import com.moakiee.thunderbolt.core.crafting.planner.feedback.PositiveFeedbackIndex;
import com.moakiee.thunderbolt.core.crafting.planner.feedback.UnorderedByproductSafety;
import com.moakiee.thunderbolt.core.crafting.planner.flow.BoundedIntegerLinearSolver;
import com.moakiee.thunderbolt.core.crafting.planner.flow.CommonInputFlow;
import com.moakiee.thunderbolt.core.crafting.planner.flow.UnitMaterialFlow;
import com.moakiee.thunderbolt.core.crafting.planner.flow.WholeBatchAllocation;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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
    /** Dense exact solving is optional; keep its worst case below the ordinary fallback cost. */
    private static final long MAX_LOW_WIDTH_TABLEAU_CELLS = Math.max(
            1_024L,
            Long.getLong("thunderbolt.maxLowWidthTableauCells", 16_384L));
    private static final long MAX_LOW_WIDTH_CELL_WORK = Math.max(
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
    /** Shared by the linear sweep and allocation repair. No returned plan retains this map. */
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
                CraftPlan<K> fast = OrdinaryDagPlanner.tryPlan(graph, target, amount, deterministicDag);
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
        if (!plan.usedReusableStock().isEmpty() || !linearContainerBootstrapReserves.isEmpty()) return plan;
        for (var patterns : patternsByOutput.values()) for (var pattern : patterns) {
            PlanningCancellation.check();
            for (var input : pattern.inputs()) {
                if (input.returned() || input.reusableStockSource() != null)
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

    private static BigInteger executionTotal(CraftPlan<?> plan) {
        return plan.executionCount();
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
            PositiveFeedbackIndex.scan(graph, target, suppressedPositiveFeedbackOutputs);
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
        if (graph.hasByproducts()) {
            PositiveFeedbackIndex.recheck(patternsByOutput, uncutPositiveFeedbackOutputs,
                    suppressedPositiveFeedbackOutputs);
        }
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
        var pass = new LinearPass<>(preparedGraph, bootstrapReserveScratch, capacityOrderScratch);
        CraftPlan<K> linear = pass.plan(replayOrder, target, amount);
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

        var partition = new LowWidthPartition<>(preparedGraph, materialDagProjection, diagnostics);
        var solver = new LowWidthSolver<>(preparedGraph, lowWidthWorkBudget);
        var lowWidth = partition.analyze(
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
            CraftPlan<K> independent = tryIndependentRawStock(partition, solver,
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
                    exact = solver.solve(component, List.of(),
                            solver.isPureByproductMaterialComponent(component) ? witnesses : null);
                }
                diagnostics.recordLowWidthAttempt();
                diagnostics.recordLowWidthResult(exact.status(), exact.integerNodes());
                if (exact.status() == BoundedIntegerLinearSolver.Status.INFEASIBLE) {
                    if (component.infeasibilityProof() && linearDiagnosis != null
                            && !solver.isPureByproductMaterialComponent(component)) {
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
                    if (solver.isPureByproductMaterialComponent(component)) {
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
            var pinned = pass.sweep(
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
            CraftPlan<K> repaired = LinearRepairWorkspace.tryRepair(
                    preparedGraph, searchBudget, diagnostics, bootstrapReserveScratch,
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
                LowWidthSolve<K> retry = solver.solve(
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
    private CraftPlan<K> tryIndependentRawStock(LowWidthPartition<K> partition, LowWidthSolver<K> solver,
            ByproductSchedule<K> schedule, K target, long amount,
            Map<CraftPattern<K>, Long> baseline, int coupledComponents) {
        // Partitioning is linear graph preparation, not integer search. Keep it under the
        // inherited deadline; cold preparation must not spend the component solver's slice.
        var relaxed = partition.analyze(schedule, target, amount, baseline, coupledComponents);
        if (relaxed == null || relaxed.components().size() <= coupledComponents
                || relaxed.components().stream().anyMatch(c -> !c.exactSolverEligible()
                        || !solver.isPureByproductMaterialComponent(c))) return null;
        var witnesses = new IntegerWitnessCache();
        // A structurally bounded propagation proof is core certificate work, not optional search.
        // It retains the shared cell-work limit and caller deadline. In particular, a portfolio of
        // identical narrow kernels must not lose its complete proof to the local search timer.
        var propagated = new IdentityHashMap<CraftPattern<K>, Long>(baseline);
        boolean complete = true;
        for (var component : relaxed.components()) {
            PlanningCancellation.check();
            var result = solver.solve(component, List.of(), witnesses, true);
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
                var result = solver.solve(component, List.of(), witnesses);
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

    private CraftPlan<K> enforceCycleBootstrap(CraftPlan<K> plan, K target, long amount) {
        // Container remainders are normalized as byproducts. Without either side outputs or
        // compiled feedback components, none of the bootstrap checks below can change the plan.
        if (!graph.hasByproducts() && conservativeFeedbackComponents.isEmpty()
                && canonicalFeedbackFallbackComponents.isEmpty()) return plan;
        var result = new FeedbackBootstrap<>(graph, preparedGraph.order,
                conservativeFeedbackComponents, canonicalFeedbackFallbackComponents).check(plan, target, amount);
        return repairFeedbackSeeds && !result.seedShortfalls().isEmpty()
                ? supplySelectedFeedbackSeeds(result.plan(), result.seedShortfalls()) : result.plan();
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

    static <K> long byproductAmount(CraftPattern<K> pattern, K key) {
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

    static <K> long producibleViaIndexedStatic(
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

    static <K> long preexistingStockCapacityStatic(CraftGraph<K> graph, CraftPattern<K> pattern) {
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


    private CraftPlan<K> tryUnitBatchRecovery(List<K> order, K target, long amount) {
        var session = planningSession;
        if (session == null || !session.refineMissing || requiresSeedOrderedPlanning || !cutOutputs.isEmpty()
                || searchBudget.exhausted()
                || !UnitBatchDagRecovery.admits(graph, target, amount, diagnostics.reachableWorkEstimate)) return null;
        return UnitBatchDagRecovery.tryPlan(graph, order, target, amount,
                searchBudget::tryConsume, lowWidthWorkBudget);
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

    private ByproductSchedule<K> lowWidthByproductSchedule(List<K> order) {
        return ByproductSchedule.build(graph, order, patternsByOutput, orderItems, orderItemToId,
                orderItemToIdPrimitive, orderPatternsById, suppressedPositiveFeedbackOutputs,
                MAX_BYPRODUCT_SCHEDULE_WORK);
    }

    /** Stock and earlier side outputs must not erase the primary demand funding a solved firing. */
    private long minimumPrimaryAllocation(K output, Map<CraftPattern<K>, Long> quotas) {
        return FixedPatternAllocation.minimumDemand(patternsByOutput.getOrDefault(output, List.of()), quotas);
    }

    static <K> CraftPattern<K> diagnosticRoute(
            long demand, List<CraftPattern<K>> ordered) {
        if (ordered.size() <= 1) {
            return ordered.get(0);
        }
        return diagnosticRouteWithShared(demand, ordered,
                PlannerGraphHelpers.computeSharedDiagnosticInputs(ordered), null);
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

    // ---- core: obtain d units of x, consuming from pool/stock, crafting the rest ----------------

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
     * {@link FixedPatternAllocation}. This is necessary for batch recipes: sequentially satisfying the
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
                FixedPatternAllocation.allocate(primaryDemand, fixedOrder, fixedFiringQuota);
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
            long unmet = fire(output, pattern, allocation.allocated(), !commitFailure);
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
        if (ps.size() > 1 && preparedGraph.isContendedOutput(y)) {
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
        List<PendingSeedReturn<K>> seedReturns = null;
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
            if (search && (inputUnmet > 0 || missingTotal > entryMissing)) {
                return inputUnmet; // a shortfall appeared; bail early, the caller will roll back
            }
            if (in.returned() && in.uses() == CraftInput.INFINITE_USES && amt > unmet) {
                if (seedReturns == null) seedReturns = new ArrayList<>();
                seedReturns.add(new PendingSeedReturn<>(in, amt - unmet, reusableAcquisition));
            }
        }
        if (seedReturns != null) {
            for (var pending : seedReturns) returnSeed(pending);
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

    private record PendingSeedReturn<K>(CraftInput<K> input, long amount, ReusableSeedAcquisition acquisition) {}

    private void returnSeed(PendingSeedReturn<K> pending) {
        K key = pending.input().key();
        var source = pending.input().reusableStockSource();
        if (source == null) {
            bumpBpPool(indexedRecursive ? recItemId(key) : -1, key, pending.amount());
            return;
        }
        var acquisition = pending.acquisition();
        if (acquisition.sharedReturnable() > 0) {
            bump(reusablePool, new ReusableStockKey<>(source.poolScope(), key), acquisition.sharedReturnable());
        }
        if (acquisition.privateReturnable() > 0) {
            bump(reusablePrivatePool, new ReusableStockRouteKey<>(source, key), acquisition.privateReturnable());
        }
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

    static <K> boolean hasSelfReturnedSeed(CraftPattern<K> pattern) {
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
        long required = graph.seedOnlyStock(key);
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

    private record SolvedLowWidthComponent<K>(
            LowWidthComponent<K> component, LowWidthSolve<K> solve) {
    }

    /** Mutable counters shared by all cut-orientation runs; frozen without extra graph work. */
    static final class DiagnosticsCollector {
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

        void recordDynamicCapacityEvaluation() {
            dynamicCapacityEvaluations = increment(dynamicCapacityEvaluations);
        }

        void recordEquivalentRoutesPruned(int count) {
            if (count > 0) equivalentRoutesPruned = add(equivalentRoutesPruned, count);
        }

        private void recordFailureMemoHit() {
            failureMemoHits = increment(failureMemoHits);
        }

        private void recordFrontierSize(int size) {
            frontierPeak = Math.max(frontierPeak, size);
        }

        void recordSeparatorWidth(int width) {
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
    static final class SearchBudget {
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

        boolean tryConsume() {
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

    record FeedbackSeedBootstrap<K>(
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
}
