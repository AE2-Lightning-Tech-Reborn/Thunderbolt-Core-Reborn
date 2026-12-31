package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.FixedOrderAllocator.allocator;
import static com.moakiee.thunderbolt.core.crafting.planner.PlanSelection.betterPlan;
import static com.moakiee.thunderbolt.core.crafting.planner.PlanSelection.markBudgetExhausted;
import static com.moakiee.thunderbolt.core.crafting.planner.PlannerWork.MAX_CONVERSION_ORIENTATION_RETRIES;
import static com.moakiee.thunderbolt.core.crafting.planner.PlannerWork.bigTemplateSearchBudget;
import static com.moakiee.thunderbolt.core.crafting.planner.PlannerWork.fallbackWorkBudget;

import com.moakiee.thunderbolt.core.crafting.planner.PlannerSession.Orientation;
import com.moakiee.thunderbolt.core.crafting.planner.PlannerSession.RefinementProbeState;
import com.moakiee.thunderbolt.core.crafting.planner.PlannerWork.DiagnosticsCollector;
import com.moakiee.thunderbolt.core.crafting.planner.PlannerWork.SearchBudget;
import com.moakiee.thunderbolt.core.crafting.planner.feedback.UnorderedByproductSafety;
import com.moakiee.thunderbolt.core.crafting.planner.flow.BoundedIntegerLinearSolver;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * V2 entry points and retry policy. Both V2 and V3 use {@link FixedOrderAllocator} for
 * an individual orientation. Only V2 runs the retry portfolio and preview refinement here.
 *
 * <p>This is the evolution of the v1 planner (closed-form two-pass, removed). It keeps v1's strengths
 * — quantity-independent batching ({@code ceil} arithmetic), {@code returned} (container/catalyst)
 * inputs in closed form, saturating arithmetic — and adds:
 *
 * <ul>
 *   <li><b>In-engine cycle breaking ("去头尾")</b>: instead of declining when the recipe graph has a
 *       cycle, a DFS from the target drops back-edges, keeping the recipe direction toward the target
 *       and cutting the reverse. A compress/decompress pair (1 block ⇄ 9 ingots) is planned directly;
 *       the reverse side resolves from stock/missing. Cuts only remove options, so feasibility is never
 *       overstated (no false positives).</li>
 *   <li><b>Shared pool + byproducts</b>: stock and crafting byproducts live in one mutable pool;
 *       demand draws byproducts first, then stock, then crafts. Multi-output patterns are supported
 *       (a pattern's extra outputs feed sibling demands).</li>
 *   <li><b>Dynamic-capacity greedy</b>: among an item's recipes, the one with the highest current
 *       capacity ({@code stock + craftable}) is preferred. Concrete fuzzy expansions of one real
 *       recipe are kept in a source group and consume already-stocked variants before recursively
 *       crafting another accepted variant.</li>
 *   <li><b>Budgeted backtracking</b>: contended items (more than one recipe) are searched in
 *       capacity order with a {@code trail} for commit/rollback. No node drops candidates at a fixed
 *       route count: a hot node re-ranks every materially distinct route against the current pools and
 *       search continues while the plan-wide deterministic work budget remains. Failed speculative
 *       subtrees are memoized only for the exact node, amount, depth and rollback-restored availability
 *       state, preventing repeated proof work without reusing a stale inventory result.</li>
 *   <li><b>Global integer flow</b>: every bounded-width material conflict, including a single fork
 *       that competes with a later sibling, is solved as one integral balance model. Its firing vector
 *       is validated in deterministic producer/seed order; ordinary recipe choices never trigger
 *       a whole-plan replay. Unsupported stateful or over-budget components retain the bounded local
 *       fallback, while conversion SCCs may retry a small fixed set of cut orientations.</li>
 *   <li><b>Consumable-bound no-goods</b>: an unavoidable direct raw-consumable shortage is proven
 *       against the exact current pool and quantity, rather than tied to a whole recipe identity.
 *       Thus materially different routes that both require eight unavailable C are pruned alike,
 *       while a route requiring one available C remains eligible.</li>
 * </ul>
 *
 * <p><b>Soundness (no false positives):</b> the pool is never overdrawn (a draw is capped by what is
 * actually present), so a plan reports {@link CraftPlan#feasible() feasible} only when every demand was
 * met from stock or from a craft whose own inputs were met. Shortfalls always surface in
 * {@link CraftPlan#missing()}.
 */
public final class CraftPlannerV2<K> {
    private CraftPlannerV2() {}

    public static final int DEFAULT_VISIT_CAP = PlannerWork.DEFAULT_VISIT_CAP;
    public static final int DEFAULT_SEARCH_WORK_BUDGET = PlannerWork.DEFAULT_SEARCH_WORK_BUDGET;
    public static final int MAX_OBTAIN_DEPTH = PlannerWork.MAX_OBTAIN_DEPTH;
    static final int MAX_REACHABLE_PLANNING_WORK = PlannerWork.MAX_REACHABLE_PLANNING_WORK;
    static final long MAX_BYPRODUCT_SCHEDULE_WORK = PlannerWork.MAX_BYPRODUCT_SCHEDULE_WORK;
    static final int MAX_MISSING_REFINEMENT_PROBES = PlannerWork.MAX_MISSING_REFINEMENT_PROBES;
    private static final long MAX_MISSING_REFINEMENT_NANOS = 100_000_000L;

    /**
     * Single-threaded state shared by every amount probe of one external crafting calculation.
     *
     * <p>AE2's {@code CRAFT_LESS} strategy may call the planner once per quantity bit. Reusing this
     * object makes those probes share exact/search/fallback budgets and immutable graph compilation,
     * instead of multiplying every bound by {@code O(log requestedAmount)}. Create one session per
     * calculation and discard it when that calculation finishes.
     */
    public static final class PlanningSession<K> {
        final PlannerSession<K> state = new PlannerSession<>();

        private long primaryPolicyNanos;
        private int primaryPolicyWork;
        private CraftPlan<K> primaryFallback;
        CraftPlan<K> conservativeRingOptimalPlan;
        private int missingRefinementProbes;
        private List<MaterialDagOrders.Candidate<K>> materialDagOrders;
        private Map<Integer, PreparedGraph<K>> preparedMaterialDagOrders;
        private int preferredMaterialDagOrder;
        private MaterialDagOrders.CertificateFamily<K> materialDagCertificates;
        private int materialDagCertificatePrefix;
        private boolean materialDagOrdersComplete;
        private int materialDagOrderAttempts;
        private long materialDagOrderNanos;
        long conservativeSearchNanos;
        private long missingRefinementNanos;
        private boolean deterministicOrdinaryDagUsed;
        boolean deterministicOrdinaryDagCompleted;

        private Map<Integer, PreparedGraph<K>> preparedMaterialDagOrders() {
            Map<Integer, PreparedGraph<K>> map = preparedMaterialDagOrders;
            if (map == null) {
                map = new HashMap<>();
                preparedMaterialDagOrders = map;
            }
            return map;
        }

        public PlanningSession() {}

        PlanningSession<K> newProbe() {
            var probe = new PlanningSession<K>();
            probe.state.refineMissing = false;
            probe.state.optimizeFeasible = false;
            probe.state.shareBudgetsFrom(state);
            return probe;
        }
    }

    public static <K> CraftPlan<K> plan(CraftGraph<K> graph, K target, long amount) {
        var session = new PlanningSession<K>();
        int reachableWork = session.state.reachableWork(graph, target);
        return planDetailed(
                graph, target, amount, DEFAULT_VISIT_CAP,
                PlannerWork.scaledSearchWorkBudget(reachableWork), reachableWork,
                session).plan();
    }

    public static <K> CraftPlan<K> plan(CraftGraph<K> graph, K target, long amount, int visitCap) {
        var session = new PlanningSession<K>();
        int reachableWork = session.state.reachableWork(graph, target);
        return planDetailed(
                graph, target, amount, visitCap,
                PlannerWork.scaledSearchWorkBudget(reachableWork), reachableWork,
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
        int reachableWork = session.state.reachableWork(graph, target);
        return planDetailed(
                graph, target, amount, DEFAULT_VISIT_CAP,
                PlannerWork.scaledSearchWorkBudget(reachableWork), reachableWork, session);
    }

    /** Reuses immutable compilation and all work budgets across quantity probes of one calculation. */
    public static <K> PlanningResult<K> planDetailed(
            CraftGraph<K> graph,
            K target,
            long amount,
            PlanningSession<K> session) {
        Objects.requireNonNull(session, "session");
        int reachableWork = session.state.reachableWork(graph, target);
        return planDetailed(
                graph, target, amount, DEFAULT_VISIT_CAP,
                PlannerWork.scaledSearchWorkBudget(reachableWork), reachableWork, session);
    }

    /** Exact display-only continuation using this session's normalized V2 graph. */
    public static <K> ExactCraftPlan<K> planExactDiagnostic(CraftGraph<K> graph, K target,
            BigInteger amount, PlanningSession<K> session, Set<K> emitted) {
        return ExactDiagnosticPlanner.planWithSession(graph, target, amount, session.state, emitted);
    }

    /** Finds a bounded ordinary template for independently certified oversized execution. */
    public static <K> Optional<CraftPlan<K>> findExactExecutionTemplate(
            CraftGraph<K> graph, K target, BigInteger amount, Map<K, BigInteger> stock) {
        return ExactBigTemplates.findUnitTemplate(graph, target, amount, stock);
    }

    public static <K> long inferExactTemplateBatch(CraftGraph<K> graph, K target) {
        return ExactBigTemplates.inferTemplateBatch(graph, target);
    }

    public static <K> Optional<CraftPlan<K>> findScaledExactExecutionTemplate(
            CraftGraph<K> graph, K target, BigInteger totalAmount, long batchAmount,
            Map<K, BigInteger> stock, boolean keepSubBatchSeeds) {
        return ExactBigTemplates.findScaledTemplate(
                graph, target, totalAmount, batchAmount, stock, keepSubBatchSeeds);
    }

    public static <K> Optional<CraftPlan<K>> findResidualExactPlan(
            CraftGraph<K> graph, K target, long remainderAmount, Map<K, BigInteger> residualStock) {
        return ExactBigTemplates.findResidualPlan(
                graph, target, remainderAmount, residualStock);
    }

    static <K> Optional<CraftPlan<K>> planBoundedExactTemplate(
            CraftGraph<K> graph, K target, long templateAmount, Map<K, Long> limits) {
        int budget = bigTemplateSearchBudget();
        var templateGraph = graph.withStockLimits(limits);
        var session = new PlanningSession<K>();
        session.state.optimizeFeasible = false;
        var plan = planDetailed(templateGraph, target, templateAmount, DEFAULT_VISIT_CAP, budget,
                session.state.reachableWork(templateGraph, target), session).plan();
        return plan.feasible() ? Optional.of(plan) : Optional.empty();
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
                session.state.reachableWork(graph, target), session);
    }

    private static <K> PlanningResult<K> planDetailed(
            CraftGraph<K> graph, K target, long amount, int visitCap,
            int searchWorkBudget, int reachableWork, PlanningSession<K> session) {
        session.primaryFallback = null;
        var result = OptionalPlanningStages.planDetailed(graph, target, amount, visitCap,
                searchWorkBudget, reachableWork, session);
        if (result.plan().feasible()) session.state.releaseUnusedEntryIndex();
        return PlanSelection.finish(result, session.primaryFallback);
    }

    static <K> PlanningResult<K> planCore(
            CraftGraph<K> graph, K target, long amount, int visitCap, int searchWorkBudget,
            int reachableWork, PlanningSession<K> session) {
        long started = System.nanoTime();
        session.conservativeRingOptimalPlan = null;
        session.deterministicOrdinaryDagCompleted = false;
        session.state.validateOwner(graph, target);
        int fallbackLimit = fallbackWorkBudget(reachableWork);
        if (amount <= 0) {
            CraftPlan<K> empty = new CraftPlan<>(
                    true, true, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, false);
            return new PlanningResult<>(empty, DeterministicCatalystDag.deterministicDiagnostics(
                    reachableWork, searchWorkBudget, fallbackLimit,
                    0, 0, 0, 0, 0, 0, 0L, System.nanoTime() - started));
        }
        if (reachableWork <= MAX_REACHABLE_PLANNING_WORK) {
            var deterministicDag = session.state.requireFullPreparation ? null : session.state.deterministicOrdinaryDag;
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
        session.state.bind(
                graph,
                target,
                searchWorkBudget,
                fallbackLimit,
                fallbackLimit);
        DiagnosticsCollector diagnostics =
                new DiagnosticsCollector(reachableWork, searchWorkBudget, session.state);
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
                searchWorkBudget, session.state.searchWorkBudget, diagnostics);
        boolean directGlobalInfeasible = session.state.scannedPatternCount >= 64
                && InfeasibilityCertificate.isDirectTargetPureRawInfeasible(
                        graph, target, amount, session.state.primaryInputIndex, session.state.inputDistances());
        // Large byproduct closures pay for feedback analysis even when an ordinary DAG suffices.
        // Pure ordinary graphs retain their established first-pass route and batch choices.
        if (!directGlobalInfeasible && session.state.optimizeFeasible && graph.hasByproducts()
                && graph.seedOnlyKeys().isEmpty()
                && reachableWork > FeasibleConsumptionOptimizer.PRIMARY_MIN_GRAPH_WORK && amount < Sat.SAT) {
            long allowance = Math.min(FeasibleConsumptionOptimizer.PRIMARY_MAX_NANOS - session.primaryPolicyNanos,
                    PlanningCancellation.remainingNanos(Long.MAX_VALUE) / 8);
            int workAllowance = Math.min(FeasibleConsumptionOptimizer.PRIMARY_MAX_WORK - session.primaryPolicyWork,
                    Math.min(session.state.searchWorkBudget.remaining / 2,
                            Math.max(0, session.state.searchWorkBudget.remaining - reachableWork
                                    - Math.max(4_096, reachableWork / 16))));
            if (allowance > 0 && workAllowance > 0) {
                long primaryStarted = System.nanoTime();
                int workBefore = session.state.searchWorkBudget.remaining;
                FeasibleConsumptionOptimizer.PrimaryResult<K> primary = null;
                PlanningResult<K> regional = null;
                try (var ignored = PlanningCancellation.limitOptionalWork(allowance)) {
                    // Leave room to combine the rejected fixed policies into one small region.
                    int[] left = {workAllowance - Math.min(65_536, workAllowance / 4)};
                    primary = FeasibleConsumptionOptimizer.primaryPlan(graph, target, amount, session.state.primaryIndex(),
                            work -> {
                                if (work > left[0]) return false;
                                if (!budget.tryConsume(work)) return false;
                                left[0] -= work;
                                return true;
                            });
                    if (primary != null && primary.plan() == null) {
                        var probe = session.newProbe();
                        int localWork = probe.state.reachableWork(primary.graph(), target);
                        int localAllowance = workAllowance - (workBefore - session.state.searchWorkBudget.remaining);
                        if (localWork <= FeasibleConsumptionOptimizer.PRIMARY_MAX_REGION_WORK
                                && localWork < localAllowance && budget.tryConsume(localWork)) {
                            regional = planCore(primary.graph(), target, amount, visitCap,
                                    localAllowance - localWork, localWork, probe);
                            if (regional.plan().feasible()) primary = primary.withPlan(regional.plan());
                        }
                    }
                } catch (PlanningCancellation.OptionalWorkLimit exhausted) {
                    // Keep any completed ordinary witness; external cancellation is never caught.
                } finally {
                    session.primaryPolicyNanos += Math.max(0L, System.nanoTime() - primaryStarted);
                    session.primaryPolicyWork += workBefore - session.state.searchWorkBudget.remaining;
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
        Map<K, Integer> objectiveDistances = session.state.inputDistances();
        BoundedIntegerLinearSolver.WorkBudget lowWidthWorkBudget = session.state.lowWidthWorkBudget;
        int orientationCharge = reachableWork;
        PrimaryInputIndex<K> dagIndex = session.state.admittedDagIndex();
        Map<Orientation<K>, PreparedGraph<K>> preparedByOrientation = session.state.preparedByOrientation;
        List<K> firstOrientation = List.of();
        FixedOrderAllocator<K> firstPlanner = allocator(session.state, new Orientation<>(firstOrientation, false),
                visitCap, budget, diagnostics);
        firstPlanner.certifiedGlobalInfeasible = directGlobalInfeasible;
        CraftPlan<K> rawFirst = firstPlanner.run(target, amount, firstOrientation, dagIndex);
        CraftPlan<K> first = UnorderedByproductSafety.protect(graph, rawFirst, target, amount);
        preparedByOrientation.put(new Orientation<>(firstOrientation, false), firstPlanner.preparedGraph);
        if (first.feasible()) {
            return finishProtected(rawFirst, first, diagnostics, budget, started, graph, target, amount, session);
        }
        if (session.state.refineMissing) {
            firstPlanner.refinement = new PreviewRefinement<>(firstPlanner, session);
        }
        if (firstPlanner.certifiedGlobalInfeasible) {
            session.state.replenishment = firstPlanner.replenishment;
            session.state.replenishmentCompiled = firstPlanner.replenishmentCompiled;
            session.state.cutPolicies = firstPlanner.cutPolicies;
            return finish(firstPlanner.guaranteeReplenishment(first, target, amount),
                    diagnostics, budget, started, graph, target, amount, session);
        }
        RefinementProbeState<K> probe = session.state.refinementProbe;
        if (probe != null) {
            if (probe.sharedReplenishment != null && probe.materialDagAdditionalStock != null) {
                CraftPlan<K> baseProbe = probe.sharedReplenishment.plan(
                        target, amount, probe.materialDagAdditionalStock);
                if (baseProbe != null && baseProbe.feasible()) {
                    return finish(baseProbe, diagnostics, budget, started, graph, target, amount, session);
                }
            }
            CraftPlan<K> dagOrdered = tryMaterialDagOrders(firstPlanner, session, target, amount);
            if (dagOrdered != null) return finish(dagOrdered, diagnostics, budget, started, graph, target, amount, session);
            return finish(first, diagnostics, budget, started, graph, target, amount, session);
        }
        // The original graph still contains all physical routes before the ranked and explicit cuts.
        if (session.state.refineMissing && reachableWork <= ConservativeRingSearch.MAX_GRAPH_WORK) {
            var assembly = ConservativeRingSearch.candidateAssembly(graph, session.state.primaryInputIndex, target, amount);
            if (assembly != null) {
                var rings = ConservativeRingSearch.tryPlanWithCertificate(
                        graph, session.state.primaryInputIndex, assembly, amount, budget::tryConsume);
                if (rings != null) {
                    if (rings.optimal()) session.conservativeRingOptimalPlan = rings.plan();
                    return new PlanningResult<>(rings.plan(), diagnostics.finish(started, budget));
                }
            }
        }
        CraftPlan<K> baseline = firstPlanner.replenishmentPlan(target, amount);
        session.state.replenishment = firstPlanner.replenishment;
        session.state.replenishmentCompiled = firstPlanner.replenishmentCompiled;
        session.state.cutPolicies = firstPlanner.cutPolicies;
        if (baseline != null && baseline.feasible()) {
            return finish(baseline, diagnostics, budget, started, graph, target, amount, session);
        }
        CraftPlan<K> dagOrdered = tryMaterialDagCertificates(firstPlanner, session, target, amount);
        if (dagOrdered == null) dagOrdered = tryMaterialDagOrders(firstPlanner, session, target, amount);
        if (dagOrdered != null) return finish(dagOrdered, diagnostics, budget, started, graph, target, amount, session);
        CraftPlan<K> ranked = null;
        ProducibleRouteOrder.StructuralIndex<K> producibilityStructuralIndex = session.state.structuralIndex;
        for (boolean stockSeeded : new boolean[] {true, false}) {
            if (firstPlanner.cutOutputs.isEmpty()) break;
            // Same charge as an orientation retry: the ranked DAG is one more whole-graph run.
            if (!budget.tryConsume(orientationCharge)) break;
            Orientation<K> key = new Orientation<>(List.of(), false, stockSeeded ? 1 : 2);
            PreparedGraph<K> prepared = preparedByOrientation.get(key);
            if (prepared == null && producibilityStructuralIndex == null) {
                producibilityStructuralIndex = session.state.structuralIndex();
            }
            FixedOrderAllocator<K> planner = prepared == null
                    ? new FixedOrderAllocator<>(graph, visitCap, budget, lowWidthWorkBudget, diagnostics)
                    : new FixedOrderAllocator<>(prepared, visitCap, budget, lowWidthWorkBudget, diagnostics);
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
                    && !session.state.isFeasibilityProbeOnly()
                    && (session.state.optimizeFeasible || session.state.refineMissing)
                    && InfeasibilityCertificate.proveFarkasPotentialInfeasible(
                            graph, target, amount,
                            ranked != null ? ranked : first,
                            session.state.primaryInputIndex, objectiveDistances)) {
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
                ? null : session.state.cycleAnalysis();
        Map<K, Integer> explicitCutStableRank = session.state.explicitCutStableRank();
        boolean orientationCutoff = false;
        int orientationAttempts = 0;
        // Preserve the existing DFS orientations. An explicit incoming-producer cut offers an
        // additional DAG family, but must not replace directions the old traversal could execute.
        for (boolean explicitCuts : new boolean[] {false, true}) {
            if (cycleAnalysis == null) break;
            var frontier = new CycleOrientationFrontier<>(graph, target, objectiveDistances,
                    cycleAnalysis, explicitCuts);
            orientationCutoff |= frontier.expand(firstOrientation, first,
                    firstPlanner.preparedGraph, firstPlanner.cutOutputs);
            diagnostics.recordFrontierSize(frontier.size());

            while (frontier.size() > 0) {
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
                FixedOrderAllocator<K> planner = prepared == null
                        ? new FixedOrderAllocator<>(
                                graph,
                                visitCap,
                                budget,
                                lowWidthWorkBudget,
                                diagnostics)
                        : new FixedOrderAllocator<>(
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
                orientationCutoff |= frontier.expand(orientation, candidate,
                        planner.preparedGraph, planner.cutOutputs);
                diagnostics.recordFrontierSize(frontier.size());
            }
        }
        if (orientationCutoff) {
            diagnostics.recordSearchCutoff();
            bestIncomplete = markBudgetExhausted(bestIncomplete);
        }
        return finish(firstPlanner.guaranteeReplenishment(bestIncomplete, target, amount), diagnostics, budget, started, graph, target, amount, session);
    }

    /** Small material-order portfolio; every result is a complete ordinary DAG replay, never a splice. */
    private static <K> CraftPlan<K> tryMaterialDagCertificates(FixedOrderAllocator<K> allocator,
            PlanningSession<K> session, K target, long amount) {
        if (allocator.diagnostics.reachableWorkEstimate > MaterialDagOrders.MAX_GRAPH_WORK) return null;
        if (session.materialDagCertificates == null) {
            var accepted = new ArrayList<CraftPlan<K>>(1);
            var family = MaterialDagOrders.compileCertificateFamily(allocator.graph, target, allocator.lowWidthWorkBudget, order -> {
                CraftPlan<K> plan = tryMaterialDagCertificate(allocator, order, target, amount);
                if (plan == null) return false;
                accepted.add(plan);
                return true;
            }, allocator.preparedGraph.order);
            // A deadline/work-limited prefix is never a complete proof of infeasibility.
            if (family.portfolio().complete()) session.materialDagCertificates = family;
            if (!accepted.isEmpty()) return accepted.get(0);
        } else {
            for (var order : session.materialDagCertificates.portfolio().candidates()) {
                CraftPlan<K> plan = tryMaterialDagCertificate(allocator, order, target, amount);
                if (plan != null) return plan;
            }
        }
        return null;
    }

    private static <K> CraftPlan<K> tryMaterialDagCertificate(FixedOrderAllocator<K> allocator,
            MaterialDagOrders.Candidate<K> order,
            K target, long amount) {
        PlanningCancellation.check();
        if (!order.maySupply(amount)) return null;
        if (!allocator.lowWidthWorkBudget.tryConsume(16L * reachableWorkEstimate(order.graph(), target))) return null;
        var plan = order.tryFixedPlan(target, amount, allocator.lowWidthWorkBudget);
        if (plan == null) return null;
        plan = UnorderedByproductSafety.protect(allocator.graph, order.restore(plan), target, amount);
        PlanningCancellation.check();
        return plan.feasible() ? plan : null;
    }
    /** Small material-order portfolio; every result is a complete ordinary DAG replay, never a splice. */
    private static <K> CraftPlan<K> tryMaterialDagOrders(FixedOrderAllocator<K> allocator,
            PlanningSession<K> session, K target, long amount) {
        if (allocator.diagnostics.reachableWorkEstimate > MaterialDagOrders.MAX_GRAPH_WORK
                || session.materialDagOrderAttempts >= 120) return null;
        // Replenishment probes already run inside the caller's bounded optional deadline.
        // Quartering that slice again gives a 100 ms refinement only ~25 ms to certify a
        // smaller supplement, turning a portfolio timeout into a heuristic false negative.
        // Keep the portfolio's own cumulative cap and all shared work budgets unchanged.
        var scope = MaterialDagOrders.limitWork(session.materialDagOrderNanos, !session.state.refineMissing);
        if (scope == null) return null;
        long started = System.nanoTime();
        RefinementProbeState<K> probeState = session.state.refinementProbe;
        boolean reusedPortfolio = session.materialDagOrders != null
                || (probeState != null && probeState.materialDagOrderTemplates != null);
        int triedFullPrefix = 0;
        try (var ignored = scope) {
            if (session.materialDagOrders == null) {
                var templates = probeState == null ? null : probeState.materialDagOrderTemplates;
                var primary = templates == null ? session.materialDagCertificates : null;
                session.materialDagCertificatePrefix = primary != null && primary.reusableFor(allocator.graph, target)
                        ? primary.portfolio().candidates().size() : 0;
                class PortfolioProbe {
                    int index;
                    int fullIndex;
                    CraftPlan<K> accepted;
                    boolean test(MaterialDagOrders.Candidate<K> order) {
                        int current = index++;
                        accepted = tryMaterialDagOrder(allocator, order, current, target, amount, session, true,
                                current < session.materialDagCertificatePrefix);
                        return accepted != null || session.materialDagOrderAttempts >= 120;
                    }
                    boolean finishFamily(List<MaterialDagOrders.Candidate<K>> orders) {
                        for (; fullIndex < orders.size() && session.materialDagOrderAttempts < 120; fullIndex++) {
                            accepted = tryMaterialDagOrder(allocator, orders.get(fullIndex), fullIndex, target, amount, session, false,
                                    fullIndex < session.materialDagCertificatePrefix);
                            if (accepted != null) return true;
                        }
                        return session.materialDagOrderAttempts >= 120;
                    }
                }
                var probe = new PortfolioProbe();
                var portfolio = templates == null
                        ? MaterialDagOrders.compilePortfolio(allocator.graph, target, allocator.lowWidthWorkBudget, probe::test,
                                allocator.preparedGraph.order, probe::finishFamily, primary)
                        : MaterialDagOrders.refreshPortfolio(templates,
                                probeState.materialDagAdditionalStock, target, allocator.lowWidthWorkBudget, probe::test,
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
                var candidate = tryMaterialDagOrder(allocator, session.materialDagOrders.get(index),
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
            return tryMaterialDagOrders(allocator, session, target, amount);
        }
        return null;
    }

    private static <K> CraftPlan<K> tryMaterialDagOrder(FixedOrderAllocator<K> allocator,
            MaterialDagOrders.Candidate<K> order, int index,
            K target, long amount, PlanningSession<K> session, boolean fixedOnly, boolean fixedAlreadyTried) {
        PlanningCancellation.check();
        if (!order.maySupply(amount) || session.materialDagOrderAttempts >= 120) return null;
        if (fixedOnly && fixedAlreadyTried) return null;
        CraftGraph<K> projected = order.graph();
        int charge = reachableWorkEstimate(projected, target);
        // Compilation and replay retain the same shared work/attempt/cumulative time limits.
        if (!allocator.lowWidthWorkBudget.tryConsume(16L * charge)) return null;
        if (!fixedAlreadyTried) {
            var fixed = order.tryFixedPlan(target, amount, allocator.lowWidthWorkBudget);
            if (fixed != null) {
                fixed = UnorderedByproductSafety.protect(allocator.graph, order.restore(fixed), target, amount);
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
        FixedOrderAllocator<K> planner = prepared == null
                ? new FixedOrderAllocator<>(projected, allocator.visitCap, allocator.searchBudget, allocator.lowWidthWorkBudget, allocator.diagnostics)
                : new FixedOrderAllocator<>(prepared, allocator.visitCap, allocator.searchBudget, allocator.lowWidthWorkBudget, allocator.diagnostics);
        planner.objectiveDistances = allocator.objectiveDistances;
        planner.materialDagProjection = true;
        CraftPlan<K> candidate = planner.run(target, amount, List.of());
        preparedOrders.putIfAbsent(index, planner.preparedGraph);
        if (!candidate.feasible()) return null;
        candidate = UnorderedByproductSafety.protect(allocator.graph, order.restore(candidate), target, amount);
        PlanningCancellation.check();
        if (!candidate.feasible()) return null;
        session.preferredMaterialDagOrder = index;
        return candidate;
    }

    /** V2 alone may recursively replan a supplemented preview. */
    private static final class PreviewRefinement<K> implements FixedOrderAllocator.Refinement<K> {
        private final FixedOrderAllocator<K> allocator;
        private final PlanningSession<K> session;

        PreviewRefinement(FixedOrderAllocator<K> allocator, PlanningSession<K> session) {
            this.session = session;
            this.allocator = allocator;
        }

        @Override
        public CraftPlan<K> refine(CraftPlan<K> plan, K target, long amount) {
            if (!session.state.refineMissing || plan.feasible() || plan.missing().isEmpty()
                    || session.missingRefinementProbes >= MAX_MISSING_REFINEMENT_PROBES) return plan;
            int probeCharge = allocator.diagnostics.reachableWorkEstimate;
            if (allocator.searchBudget.remaining < probeCharge || session.state.searchWorkBudget.remaining < probeCharge) {
                return plan;
            }
            long remaining = MAX_MISSING_REFINEMENT_NANOS - session.missingRefinementNanos;
            // Reserve time for the original caller to finish adapting its already-valid plan.
            remaining = Math.min(remaining, PlanningCancellation.remainingNanos(Long.MAX_VALUE) / 4L);
            if (remaining <= 0L) return plan;
            long started = System.nanoTime();
            try (var ignored = PlanningCancellation.limitOptionalWork(remaining)) {
                var farkasBound = (!allocator.cutOutputs.isEmpty() || allocator.replenishment == null || allocator.replenishment.ignoresByproducts())
                        ? InfeasibilityCertificate.minimumSupplyBound(
                                allocator.graph, target, amount, session.state.primaryInputIndex, allocator.objectiveDistances)
                        : null;
                return MissingRefinement.refine(allocator.graph, plan, allocator.preparedGraph.order,
                        current -> allocator.replenishment != null && allocator.cutOutputs.isEmpty()
                                && allocator.replenishment.provesMinimumMissing(target, amount, current.missing()),
                        (current, key) -> {
                            long base = allocator.replenishment != null && allocator.cutOutputs.isEmpty()
                                    ? allocator.replenishment.minimumSupply(target, amount, current.missing(), key) : -1L;
                            if (farkasBound != null) {
                                long upper = current.missing().getOrDefault(key, 0L);
                                if (upper > 0L && farkasBound.minimumSupply(current.missing(), key) >= upper) {
                                    return upper;
                                }
                            }
                            return base;
                        },
                        supplied -> probeReplenishment(supplied, target, amount),
                        count -> allocator.diagnostics.missingRefinementImprovements++);
            } catch (PlanningCancellation.OptionalWorkLimit exhausted) {
                // Building the supply bound can hit the private deadline before the first probe.
                return plan;
            } finally {
                long elapsed = Math.max(0L, System.nanoTime() - started);
                session.missingRefinementNanos += elapsed;
                allocator.diagnostics.missingRefinementNanos += elapsed;
            }
        }

        @Override
        public boolean recheck(CraftPlan<K> candidate, K target, long amount) {
            if (!session.state.refineMissing) return false;
            long remaining = Math.min(Math.max(MAX_MISSING_REFINEMENT_NANOS,
                            Math.min(2_000_000_000L, allocator.diagnostics.reachableWorkEstimate * 25_000L))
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
                allocator.diagnostics.missingRefinementNanos += elapsed;
            }
        }

        private CraftPlan<K> probeReplenishment(Map<K, Long> supplied, K target, long amount) {
            int charge = allocator.diagnostics.reachableWorkEstimate;
            if (session.missingRefinementProbes >= MAX_MISSING_REFINEMENT_PROBES
                    || allocator.searchBudget.remaining < charge
                    || session.state.searchWorkBudget.remaining < charge) return null;
            if (!allocator.searchBudget.tryConsume(charge)) return null;
            session.missingRefinementProbes++;
            allocator.diagnostics.missingRefinementProbes++;
            CraftGraph<K> suppliedGraph = allocator.graph.withAdditionalOrdinaryStock(supplied);
            var probeSession = session.newProbe();
            probeSession.state.refinementProbe = new RefinementProbeState<>(
                    allocator.replenishment, session.materialDagOrders, supplied);
            probeSession.state.refinementProbe.materialDagOrderTemplatesComplete = session.materialDagOrdersComplete;
            probeSession.state.shareTopologyFrom(session.state, suppliedGraph, target);
            if (allocator.preparedGraph != null && allocator.preparedGraph.canRebindStock() && !allocator.producibilityRanked && !allocator.explicitCuts) {
                probeSession.state.preparedByOrientation.put(
                        new Orientation<>(List.of(), false),
                        allocator.preparedGraph.rebindStock(suppliedGraph, supplied));
            }
            // The stock-sensitive capacities are recompiled. Reusing PreparedGraph without rebinding
            // would silently reuse the old stock limits; rebindStock recomputes only capacityById and
            // lazy capacity orders while sharing the stock-independent orientation topology.
            return planDetailed(suppliedGraph, target, amount, 1,
                    1, charge, probeSession).plan();
        }
    }

    private static <K> PlanningResult<K> finish(
            CraftPlan<K> plan,
            DiagnosticsCollector diagnostics,
            SearchBudget budget,
            long started, CraftGraph<K> graph, K target, long amount, PlanningSession<K> session) {
        plan = UnorderedByproductSafety.protect(graph, plan, target, amount);
        if (!plan.feasible() && session.primaryFallback != null) plan = session.primaryFallback;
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
        return new PlanningResult<>(plan, diagnostics.finish(started, budget));
    }

    static <K> int scaledSearchWorkBudget(CraftGraph<K> graph, K target) {
        return PlannerWork.scaledSearchWorkBudget(graph, target);
    }

    static <K> int reachableWorkEstimate(CraftGraph<K> graph, K target) {
        return PlannerWork.reachableWorkEstimate(graph, target);
    }
}
