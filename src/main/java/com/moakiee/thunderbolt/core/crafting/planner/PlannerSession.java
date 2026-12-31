package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.PlannerGraphHelpers.shortestInputDistances;
import static com.moakiee.thunderbolt.core.crafting.planner.PlannerWork.MAX_LOW_WIDTH_CELL_WORK;
import static com.moakiee.thunderbolt.core.crafting.planner.PlannerWork.MAX_LOW_WIDTH_TABLEAU_CELLS;
import static com.moakiee.thunderbolt.core.crafting.planner.PlannerWork.MAX_REACHABLE_PLANNING_WORK;

import com.moakiee.thunderbolt.core.crafting.planner.PlannerWork.SharedCounterBudget;
import com.moakiee.thunderbolt.core.crafting.planner.feedback.PositiveFeedbackIndex;
import com.moakiee.thunderbolt.core.crafting.planner.flow.BoundedIntegerLinearSolver;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Single-threaded state shared by every amount probe of one external crafting calculation.
 *
 * <p>AE2's {@code CRAFT_LESS} strategy may call the planner once per quantity bit. Reusing this
 * object makes those probes share exact/search/fallback budgets and immutable graph compilation,
 * instead of multiplying every bound by {@code O(log requestedAmount)}. Create one session per
 * calculation and discard it when that calculation finishes.
 */
final class PlannerSession<K> {
    private static final int MIN_INDEXED_DAG_ITEMS = 256;

    CraftGraph<K> graph;
    K target;
    private Thread owner;
    BoundedIntegerLinearSolver.WorkBudget lowWidthWorkBudget;
    SharedCounterBudget searchWorkBudget;
    SharedCounterBudget resolutionWorkBudget;
    SharedCounterBudget fallbackWorkBudget;
    final Map<Orientation<K>, PreparedGraph<K>> preparedByOrientation = new HashMap<>();
    /** Default orientation only; recipe policy is independent of the probed quantity. */
    ConservativeReplenishment<K> replenishment;
    boolean replenishmentCompiled;
    List<ConservativeReplenishment<K>> cutPolicies = List.of();
    boolean refineMissing = true;
    boolean optimizeFeasible = true;
    final FeasibleConsumptionOptimizer.IndexCache<K> consumptionIndex =
            new FeasibleConsumptionOptimizer.IndexCache<>();
    private FeasibleConsumptionOptimizer.IndexCache<K> primaryIndex;
    int scannedPatternCount;
    private int scannedInputCount;
    int consumptionOptimizationProbes;
    long consumptionOptimizationNanos;
    int reachableWorkEstimate;
    boolean hasStatefulInputs;
    boolean hasInputFreeProducer;
    private Map<K, Integer> inputDistances;
    PrimaryInputIndex<K> primaryInputIndex;
    private Map<CraftPattern<K>, Set<K>> fixedUncutFeedback;
    PrimaryInputIndex.DeterministicOrdinaryDag<K> deterministicOrdinaryDag;
    RefinementProbeState<K> refinementProbe;
    boolean requireFullPreparation;
    ProducibleRouteOrder.StructuralIndex<K> structuralIndex;
    private CycleAnalysis<K> cycleAnalysis;

    boolean isFeasibilityProbeOnly() {
        return refinementProbe != null;
    }

    void shareBudgetsFrom(PlannerSession<K> source) {
        lowWidthWorkBudget = source.lowWidthWorkBudget;
        searchWorkBudget = source.searchWorkBudget;
        resolutionWorkBudget = source.resolutionWorkBudget;
        fallbackWorkBudget = source.fallbackWorkBudget;
    }

    void shareTopologyFrom(PlannerSession<K> source, CraftGraph<K> nextGraph, K nextTarget) {
        this.graph = nextGraph;
        this.target = nextTarget;
        this.owner = Thread.currentThread();
        this.reachableWorkEstimate = source.reachableWorkEstimate;
        this.inputDistances = source.inputDistances;
        this.primaryInputIndex = source.primaryInputIndex;
        this.deterministicOrdinaryDag = source.deterministicOrdinaryDag;
        this.scannedPatternCount = source.scannedPatternCount;
        this.scannedInputCount = source.scannedInputCount;
        this.hasStatefulInputs = source.hasStatefulInputs;
        this.hasInputFreeProducer = source.hasInputFreeProducer;
        this.cycleAnalysis = source.cycleAnalysis;
        this.structuralIndex = source.structuralIndex;
    }

    PreparedGraph<K> defaultPreparation() {
        return preparedByOrientation.get(new Orientation<K>(List.of(), false));
    }

    // A fixed ordinary orientation can fire only primary-input ancestors
    // of the target. Every refill of one of their inputs is in that same
    // closure. A byproduct alone does not introduce another consumer.
    // Cache only the uncut facts. Each orientation rechecks its own cuts.
    Map<CraftPattern<K>, Set<K>> fixedUncutFeedback() {
        if (fixedUncutFeedback != null) return fixedUncutFeedback;
        if (!graph.hasByproducts()) return Map.of();
        if (hasStatefulInputs || graph.hasHostFeedbackSeeds() || !graph.seedOnlyKeys().isEmpty()) return null;
        var consumers = new IdentityHashMap<CraftPattern<K>, Set<K>>();
        var refills = new HashMap<K, List<CraftPattern<K>>>();
        int work = 0;
        for (var key : inputDistances().keySet()) {
            if ((work++ & 255) == 0) PlanningCancellation.check();
            for (var pattern : graph.patternsFor(key)) {
                if ((work++ & 255) == 0) PlanningCancellation.check();
                if (pattern.byproducts().isEmpty()) continue;
                // recheck takes the candidate identities as keys and derives the
                // actual growing returns from all original refill alternatives.
                consumers.put(pattern, Set.of());
                for (var slot : pattern.inputs()) {
                    if ((work++ & 255) == 0) PlanningCancellation.check();
                    refills.computeIfAbsent(slot.key(), graph::patternsFor);
                }
            }
        }
        var raw = new IdentityHashMap<CraftPattern<K>, Set<K>>();
        PositiveFeedbackIndex.recheck(refills, consumers, raw);
        fixedUncutFeedback = snapshotPatternValues(raw, Set::copyOf);
        return fixedUncutFeedback;
    }

    boolean canRebindSupply() {
        var prepared = defaultPreparation();
        return prepared != null && prepared.canRebindStock();
    }

    /** Only a stock overlay of the original graph may reuse its default orientation. */
    void prepareSupplyProbe(PlannerSession<K> source, CraftGraph<K> overlay, Map<K, Long> supplied) {
        shareTopologyFrom(source, overlay, source.target);
        fixedUncutFeedback = source.fixedUncutFeedback;
        refinementProbe = new RefinementProbeState<>(source.replenishment, null, supplied);
        var key = new Orientation<K>(List.of(), false);
        var prepared = source.defaultPreparation();
        if (prepared != null && prepared.canRebindStock())
            preparedByOrientation.put(key, prepared.rebindStock(overlay, supplied));
    }

    int scannedItems() { return inputDistances == null ? 0 : inputDistances.size(); }
    int scannedPatterns() { return scannedPatternCount; }
    int scannedInputs() { return scannedInputCount; }
    PrimaryInputIndex.DeterministicOrdinaryDag<K> ordinaryDag() { return deterministicOrdinaryDag; }

    PlannerSession() {}

    /** One complete entry scan can serve a game DAG without allocating search state. */
    static final class Admission<K> {
        private final CraftGraph<K> graph;
        private final K target;
        private final Thread owner = Thread.currentThread();
        final PrimaryInputIndex.EntryScan<K> scan;

        Admission(CraftGraph<K> graph, K target) {
            this.graph = graph;
            this.target = target;
            scan = PrimaryInputIndex.scanReachable(graph, target, MAX_REACHABLE_PLANNING_WORK);
        }

        void check(CraftGraph<K> candidate, K key) {
            PlanningCancellation.check();
            requireOwner(owner, graph, target, candidate, key);
        }
    }

    PlannerSession(Admission<K> entry) {
        this.graph = entry.graph;
        this.target = entry.target;
        this.owner = entry.owner;
        publishScan(graph, target, entry.scan);
    }

    int reachableWork(CraftGraph<K> candidateGraph, K candidateTarget) {
        validateOwner(candidateGraph, candidateTarget);
        if (reachableWorkEstimate == 0) {
            var scan = PrimaryInputIndex.scanReachable(
                    candidateGraph, candidateTarget, MAX_REACHABLE_PLANNING_WORK);
            publishScan(candidateGraph, candidateTarget, scan);
        }
        return reachableWorkEstimate;
    }

    private void publishScan(CraftGraph<K> candidateGraph, K candidateTarget, PrimaryInputIndex.EntryScan<K> scan) {
        int work = scan.work();
        // Publish only a completed admitted traversal; small/acyclic graphs keep no edge tables.
        if (work <= MAX_REACHABLE_PLANNING_WORK) {
            inputDistances = scan.distances();
            primaryInputIndex = scan.index();
            deterministicOrdinaryDag = scan.deterministicOrdinaryDag();
            scannedPatternCount = scan.patternCount();
            scannedInputCount = scan.inputCount();
            hasStatefulInputs = scan.hasStatefulInputs();
            hasInputFreeProducer = scan.hasInputFreeProducer();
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

    FeasibleConsumptionOptimizer.IndexCache<K> primaryIndex() {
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

    void releaseUnusedEntryIndex() {
        if (primaryInputIndex == null || structuralIndex != null) return;
        primaryInputIndex = null;
        consumptionIndex.shareEntryIndex(null);
        if (primaryIndex != null) primaryIndex.shareEntryIndex(null);
    }

    PrimaryInputIndex<K> admittedDagIndex() {
        var index = primaryInputIndex;
        return index != null && index.keys.size() >= MIN_INDEXED_DAG_ITEMS
                && index.distancesMapIfCreated() == inputDistances ? index : null;
    }

    PrimaryInputIndex<K> ensurePrimaryInputIndex() {
        if (primaryInputIndex == null) {
            primaryInputIndex = PrimaryInputIndex.build(
                    graph, target, inputDistances == null ? 0 : inputDistances.size());
        }
        return primaryInputIndex;
    }

    ProducibleRouteOrder.StructuralIndex<K> structuralIndex() {
        if (structuralIndex == null) {
            structuralIndex = ProducibleRouteOrder.buildStructuralIndex(ensurePrimaryInputIndex());
        }
        return structuralIndex;
    }

    CycleAnalysis<K> cycleAnalysis() {
        if (cycleAnalysis == null) {
            cycleAnalysis = CycleAnalysis.analyze(graph, structuralIndex());
        }
        return cycleAnalysis;
    }

    Map<K, Integer> explicitCutStableRank() {
        return primaryInputIndex == null ? null : primaryInputIndex.unmodifiableKeyIds();
    }

    Map<K, Integer> inputDistances() {
        if (inputDistances == null) inputDistances = shortestInputDistances(graph, target);
        return inputDistances;
    }

    void bind(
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
            searchWorkBudget = new SharedCounterBudget(searchLimit);
            resolutionWorkBudget = new SharedCounterBudget(resolutionLimit);
            fallbackWorkBudget = new SharedCounterBudget(fallbackLimit);
        }
    }

    void validateOwner(CraftGraph<K> candidateGraph, K candidateTarget) {
        PlanningCancellation.check();
        if (graph == null) {
            graph = candidateGraph;
            target = candidateTarget;
            owner = Thread.currentThread();
            return;
        }
        requireOwner(owner, graph, target, candidateGraph, candidateTarget);
    }

    private static <K> void requireOwner(Thread owner, CraftGraph<K> graph, K target,
            CraftGraph<K> candidateGraph, K candidateTarget) {
        if (owner != Thread.currentThread()) {
            throw new IllegalStateException("planning session cannot move between threads");
        }
        if (graph != candidateGraph || !Objects.equals(target, candidateTarget)) {
            throw new IllegalArgumentException(
                    "planning session is already bound to another graph or target");
        }
    }

    /** Lazily allocated cold-path state carried only by MissingRefinement feasibility probes. */
    static final class RefinementProbeState<K> {
        final ConservativeReplenishment<K> sharedReplenishment;
        List<MaterialDagOrders.Candidate<K>> materialDagOrderTemplates;
        boolean materialDagOrderTemplatesComplete;
        final Map<K, Long> materialDagAdditionalStock;

        RefinementProbeState(
                ConservativeReplenishment<K> sharedReplenishment,
                List<MaterialDagOrders.Candidate<K>> materialDagOrderTemplates,
                Map<K, Long> materialDagAdditionalStock) {
            this.sharedReplenishment = sharedReplenishment;
            this.materialDagOrderTemplates = materialDagOrderTemplates;
            this.materialDagAdditionalStock = materialDagAdditionalStock;
        }
    }

    record Orientation<K>(List<K> roots, boolean explicitCuts, int producibilityMode) {
        Orientation { roots = List.copyOf(roots); }
        Orientation(List<K> roots, boolean explicitCuts) { this(roots, explicitCuts, 0); }
    }

    /** Empty feedback metadata needs no identity table; nonempty snapshots retain original keys. */
    static <K, V> Map<CraftPattern<K>, V> snapshotPatternValues(
            Map<CraftPattern<K>, V> source, UnaryOperator<V> freeze) {
        if (source.isEmpty()) return Map.of();
        var snapshot = new IdentityHashMap<CraftPattern<K>, V>(source.size());
        source.forEach((pattern, value) -> snapshot.put(pattern, freeze.apply(value)));
        return snapshot;
    }
}
