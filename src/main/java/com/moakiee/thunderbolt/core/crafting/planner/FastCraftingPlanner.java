package com.moakiee.thunderbolt.core.crafting.planner;

import java.lang.ref.WeakReference;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import org.jetbrains.annotations.Nullable;

import appeng.api.config.Actionable;
import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.ICraftingService;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import appeng.crafting.CraftingPlan;
import appeng.crafting.inv.ChildCraftingSimulationState;
import appeng.crafting.inv.CraftingSimulationState;
import appeng.crafting.pattern.AECraftingPattern;

import com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot;
import com.moakiee.thunderbolt.api.crafting.PlanningEngineSession;
import com.moakiee.thunderbolt.core.crafting.loop.ClosedLoopPatternDetails;
import com.moakiee.thunderbolt.core.crafting.loop.ReusableSeedPattern;
import com.moakiee.thunderbolt.core.crafting.pattern.CraftingStockPolicy;
import com.moakiee.thunderbolt.core.crafting.pattern.FuzzyPatternInputs;
import com.moakiee.thunderbolt.core.crafting.pattern.IWrappedPatternDetails;
import com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockPattern;
import com.moakiee.thunderbolt.core.crafting.support.CraftingPatternDelegates;
import com.moakiee.thunderbolt.core.crafting.support.CraftingProviderRevision;

/**
 * Bridges one of AE2's per-amount crafting attempts ({@code CraftingCalculation#runCraftAttempt})
 * to a Thunderbolt graph solver, producing AE2-compatible {@link CraftingPlan}s.
 *
 * <p>This is Thunderbolt's single production fast-planner entry. Ordinary AE2 patterns, overload
 * patterns and contracted closed-loop patterns all enter through this adapter; capability interfaces
 * in {@code core.crafting.pattern}, {@code core.crafting.overload} and {@code core.crafting.loop}
 * describe the extra facts needed by the same graph build and solve.
 *
 * <p>Hooking the per-amount attempt (rather than the whole {@code computePlan}) lets AE2 keep driving
 * its own strategy/binary-search loop while we replace only the expensive tree simulation of each
 * attempt. The contract of {@code runCraftAttempt(simulate, amount)} is mirrored exactly:
 * {@code simulate=false} returns a feasible plan or {@code null} (this amount can't be made);
 * {@code simulate=true} must return a non-null plan carrying the missing items.
 *
 * <p>V3 is the default. Both solvers share graph export, exact diagnostics and AE2 plan
 * conversion. A calculation selects its ordinary solver once, including loop retries.
 *
 * <p>Correctness rules:
 * <ul>
 *   <li>Modeled in-engine (no decline): byproducts (shared pool), hard-fuzzy substitution (OR
 *       expansion), catalysts/non-degrading containers ({@code returned}), filled containers
 *       (consumed + leftover byproduct, e.g. bucket→empty), durability tools (use-token chain), and
 *       emittable items (infinite on-demand source → {@code emittedItems}). A recipe step we still
 *       cannot model (e.g. a durability chain longer than the cyclic budget) is dropped so its item
 *       surfaces as <em>missing</em> rather than declining the whole attempt.</li>
 *   <li><b>Recursion / cycle</b> → handled in-engine: the v2 planner breaks back-edges ("去头尾") so a
 *       compress/decompress pair (1 block ⇄ 9 ingots) is planned directly instead of declining. The
 *       reverse side resolves from stock/missing; cuts only remove options, never overstate feasibility.</li>
 *   <li>A <b>feasible</b> plan must satisfy both material accounting and the solver's ordered
 *       execution/startup checks; aggregate balance alone is not a cycle reachability proof.</li>
 *   <li><b>Proven infeasible</b>: best-effort, never declined (Policy A).
 *       {@code simulate=false}→null, {@code simulate=true}→partial plan with missing items.</li>
 *   <li><b>Search budget exhausted</b>: stop enumerating alternatives and finish the current route
 *       deterministically from the already-built graph and current shared pools. Its missing items are
 *       exposed through AE2's simulation result. The missing list is a targeted replenishment
 *       suggestion, not a proof about every alternate route; no second diagnostic plan is run.</li>
 * </ul>
 *
 * <p><b>Execution-time contract (fuzzy substitution).</b> The plan charges concrete keys and
 * exports the original provider patterns and their aggregate counts. Native CPUs resolve the slots
 * again from that stock. For competing raw slots with unequal units or variable returns, V3
 * checks deterministic extraction and can reconcile the withdrawal before export.
 * Durability, late-bound variants and contracted macros retain their own execution contracts.
 *
 * <p><b>Planning-side input discovery.</b> Every input follows AE2's native contract: each
 * {@link IPatternDetails.IInput#getPossibleInputs()} entry anchors one primary-identity candidate
 * group, and concrete stocked/craftable keys from those groups are retained only when
 * {@link IPatternDetails.IInput#isValid(AEKey, Level)} accepts them. This works for ordinary AE2
 * substitutions, tags and custom matchers without requiring a Thunderbolt interface. Optional
 * {@link FuzzyPatternInputs#acceptsSameIdVariants(int)} metadata is only a closure proof: it permits a
 * late-bound same-id output to feed that slot, while an unmarked arbitrary accepted-key set may still
 * consume any concrete output that {@code isValid} accepts.
 *
 * <p>Byte accounting reproduces AE2's formulas (see {@code CraftingTreeNode#request},
 * {@code CraftingTreeProcess#request} and {@code ICraftingSimulationState#addStackBytes}) over the
 * memoized DAG: byte-identical to AE2 for jobs without shared sub-graphs, smaller otherwise.
 */
public final class FastCraftingPlanner {
    private static final int MULTIPLE_PATHS = 1;
    private static final int ALTERNATIVE_PATTERN_SOURCES = 2;
    private static final int FUZZY_INPUT_SLOTS = 4;
    private static final int SLOT_REPLAY = 8;
    private static final int CLOSED_LOOP = 16;
    private static final PlanningDiagnosticSnapshot GRAPH_EXPORT_DIAGNOSTIC =
            PlanningDiagnosticSnapshot.phase("graph_export");
    private static final PlanningDiagnosticSnapshot PLANNING_DIAGNOSTIC =
            PlanningDiagnosticSnapshot.phase("planning");

    /**
     * Hard-fuzzy budget: an input slot that accepts several substitutes is expanded into the cartesian
     * product of concrete choices, each becoming a competing recipe the planner selects among by
     * availability. If a pattern's product of substitute counts exceeds this, we DON'T drop the recipe
     * (that would be a false negative for something AE2 can craft); instead we greedily keep the best
     * {@code FUZZY_NONCYCLE_STEPS} combinations — the lowest rank-sum over per-slot, most-available-first
     * ordered options — bounding the graph without losing the cheapest routes ("贪心前 N" for non-cyclic
     * fuzzy).
     */
    static final long FUZZY_NONCYCLE_STEPS = 64;

    /**
     * Cyclic-fuzzy budget. A durability tool {@code 1·A(n) + 1·B → 1·C + A(n-1)} forms a degradation
     * chain {@code A(n)→A(n-1)→…→broken}. We walk that chain once via {@code getRemainingKey}, capping
     * the walk here ("超步报缺失" → omit that recipe), then reduce it to the closed form
     * {@code uses = chainLen} so a batch costs {@code ceil(times / uses)} full tools instead of one
     * firing per durability point. Also bounds the secondary-fuzzy (re-fuzzy output) collapse.
     */
    static final long FUZZY_CYCLE_STEPS = 8192;

    /** Adapter-side cap before the immutable core graph exists. */
    private static final long MAX_GRAPH_EXPORT_WORK = Math.max(
            4_096L,
            Long.getLong("thunderbolt.maxGraphExportWork", 65_536L));

    private FastCraftingPlanner() {
    }

    /** Only an ordinary V3 session can finish a previous amount after a cooperative budget exit. */
    public static boolean canRetainPartial(PlanningEngineSession session) {
        return session instanceof FastPlannerEngineSession fast && fast.retainPartial;
    }

    /** A proven ordinary maximum still requires the normal per-amount AE2 checks. */
    public static long maximumPartial(PlanningEngineSession session) {
        return session instanceof FastPlannerEngineSession fast && fast.retainPartial ? fast.maximumPartial() : 0;
    }

    /**
     * Single-threaded state for every amount probe made by one AE2 crafting calculation. The
     * inventory/pattern graph is immutable for that calculation, so it is compiled once while the
     * core planner shares its exact and fallback work budgets across {@code CRAFT_LESS} probes.
     */
    public static final class CalculationSession {
        private enum SolverKind {
            V2,
            V3,
            CP_SAT
        }

        private ICraftingService craftingService;
        private CraftingSimulationState networkInv;
        private ChildCraftingSimulationState snapshot;
        private Level level;
        private AEKey output;
        private CraftingStockPolicy reservedStock;
        private Thread owner;
        private CompiledGraph compiledGraph;
        private Map<AEKey, List<IPatternDetails>> extraPatterns = Map.of();
        private boolean contractLoops;

        boolean usesV3() {
            return v3Session != null;
        }

        void preparePartial(long requested) {
            if (v3Session != null) v3Session.preparePartial(requested);
        }

        long certifiedAmountBelow(long requested) {
            return v3Session == null ? 0 : v3Session.certifiedAmountBelow(requested);
        }

        long maximumPartial(long requested) {
            if (v3Session == null || compiledGraph == null || !compiledGraph.emittable.isEmpty()
                    || !compiledGraph.durability.isEmpty()
                    || (compiledGraph.pathFlags & (FUZZY_INPUT_SLOTS | SLOT_REPLAY | CLOSED_LOOP)) != 0) return 0;
            return v3Session.maximumBelow(requested);
        }

        CalculationSession withPatterns(Map<AEKey, List<IPatternDetails>> patterns) {
            var retry = new CalculationSession(solverKind, requireNative);
            retry.extraPatterns = Map.copyOf(patterns);
            return retry;
        }

        CraftGraph<AEKey> graph() {
            return compiledGraph.graph;
        }

        /** Reuse the captured inputs but keep the loop contracted when diagnosing shortages. */
        CalculationSession loopPreview() {
            var preview = withPatterns(extraPatterns);
            if (compiledGraph == null) {
                preview.contractLoops = true;
            } else {
                preview.compiledGraph = contract(compiledGraph, extraPatterns);
            }
            return preview;
        }

        private static CompiledGraph contract(CompiledGraph source, Map<AEKey, List<IPatternDetails>> extraPatterns) {
            var seedMembers = new HashMap<AEKey, Set<IPatternDetails>>();
            for (var alternatives : extraPatterns.values()) {
                for (var pattern : alternatives) {
                    if (pattern instanceof ClosedLoopPatternDetails loop && pattern instanceof ReusableSeedPattern seeds) {
                        for (var key : seeds.totalReusableSeedRequirements().keySet()) {
                            seedMembers.computeIfAbsent(key, ignored -> new HashSet<>()).addAll(loop.memberPatterns());
                        }
                    }
                }
            }
            var routes = new HashMap<AEKey, List<CraftPattern<AEKey>>>();
            for (var key : source.graph.outputKeys()) {
                PlanningCancellation.check();
                var patterns = source.graph.patternsFor(key);
                var loops = extraPatterns.get(key);
                if (loops != null) {
                    var contracted = patterns.stream()
                            .filter(pattern -> loops.contains(pattern.source())).toList();
                    if (!contracted.isEmpty()) patterns = contracted;
                } else if (seedMembers.containsKey(key)) {
                    // Independent recipes can still supply the startup seed.
                    var members = seedMembers.get(key);
                    patterns = patterns.stream().filter(route -> !members.contains(route.source())).toList();
                }
                if (!patterns.isEmpty()) routes.put(key, patterns);
            }
            return new CompiledGraph(source.graph.withPatterns(routes), source.pathFlags,
                    source.durability, source.patternSources, source.emittable, source.forcedInputs);
        }
        private final SolverKind solverKind;
        private final boolean requireNative;
        @Nullable
        private ExactDisplay exactDisplay;
        @Nullable
        private CraftPlannerV2.PlanningSession<AEKey> v2Session;
        @Nullable
        private final CraftPlannerV3.Session<AEKey> v3Session;
        private final CpSatRankedFlowSolver.PlanningSession cpSatSession;

        /** Ordinary orders need neither a second graph session nor a cached BigInteger result. */
        private static final class ExactDisplay {
            final PlannerSession<AEKey> session = new PlannerSession<>();
            ExactCraftPlan<AEKey> preview;
            long amount;
        }

        public CalculationSession() {
            this(CraftPlannerV3.enabled() ? SolverKind.V3 : SolverKind.V2, false);
        }

        private CalculationSession(SolverKind solverKind, boolean requireNative) {
            this.solverKind = solverKind;
            this.requireNative = requireNative;
            this.v3Session = solverKind == SolverKind.V3 ? new CraftPlannerV3.Session<>() : null;
            this.cpSatSession = solverKind == SolverKind.CP_SAT ? new CpSatRankedFlowSolver.PlanningSession() : null;
        }

        static CalculationSession v2() {
            return new CalculationSession(SolverKind.V2, false);
        }

        static CalculationSession v3() {
            return v3(false);
        }

        static CalculationSession v3(boolean requireNative) {
            return new CalculationSession(SolverKind.V3, requireNative);
        }

        private CraftPlannerV2.PlanningSession<AEKey> v2Session() {
            if (v2Session == null) v2Session = new CraftPlannerV2.PlanningSession<>();
            return v2Session;
        }

        private ExactCraftPlan<AEKey> preview(CompiledGraph compiled, AEKey output, long amount) {
            if (solverKind == SolverKind.V2) {
                // The backup solver may already have prepared an orientation for this calculation.
                return IdOnlyInputGroups.project(ExactDiagnosticPlanner.planWithSession(compiled.graph, output,
                        BigInteger.valueOf(amount), v2Session().state, compiled.emittable));
            }
            // V3 displays must not bind or spend the active solver's search budget.
            if (exactDisplay == null) exactDisplay = new ExactDisplay();
            if (exactDisplay.preview == null || amount != exactDisplay.amount) {
                exactDisplay.preview = IdOnlyInputGroups.project(ExactDiagnosticPlanner.planWithSession(
                        compiled.graph, output, BigInteger.valueOf(amount), exactDisplay.session, compiled.emittable));
                exactDisplay.amount = amount;
            }
            return exactDisplay.preview;
        }

        public static CalculationSession cpSat() {
            return new CalculationSession(SolverKind.CP_SAT, false);
        }

        private void bind(
                ICraftingService candidateCraftingService,
                CraftingSimulationState candidateNetworkInv,
                Level candidateLevel,
                AEKey candidateOutput,
                @Nullable CraftingStockPolicy candidateReservedStock) {
            PlanningCancellation.check();
            Thread current = Thread.currentThread();
            if (owner == null) {
                craftingService = candidateCraftingService;
                networkInv = candidateNetworkInv;
                level = candidateLevel;
                output = candidateOutput;
                reservedStock = candidateReservedStock;
                owner = current;
                return;
            }
            if (owner != current) {
                throw new IllegalStateException("calculation session cannot move between threads");
            }
            if (craftingService != candidateCraftingService
                    || networkInv != candidateNetworkInv
                    || level != candidateLevel
                    || reservedStock != candidateReservedStock
                    || !Objects.equals(output, candidateOutput)) {
                throw new IllegalArgumentException(
                        "calculation session is already bound to another crafting calculation");
            }
        }
    }

    /** Outcome of an attempt: either declined (run AE2) or handled (use {@link #plan}, may be null). */
    public record FastAttempt(
            boolean handled,
            @Nullable CraftingPlan plan,
            @Nullable CraftingPlan simulationFallback,
            Map<ReusableStockUsageKey<AEKey>, Long> usedReusableStock) {
        public FastAttempt {
            usedReusableStock = Map.copyOf(usedReusableStock);
        }

        static FastAttempt decline() {
            return new FastAttempt(false, null, null, Map.of());
        }

        static FastAttempt handled(
                CraftingPlan plan, Map<ReusableStockUsageKey<AEKey>, Long> usedReusableStock) {
            return new FastAttempt(true, plan, null, usedReusableStock);
        }

        static FastAttempt infeasible(
                CraftingPlan simulationFallback,
                Map<ReusableStockUsageKey<AEKey>, Long> usedReusableStock) {
            return new FastAttempt(true, null, simulationFallback, usedReusableStock);
        }
    }

    /**
     * Try to satisfy a single {@code runCraftAttempt(simulate, amount)} call.
     */
    public static FastAttempt tryAttempt(ICraftingService craftingService,
                                         CraftingSimulationState networkInv,
                                         Level level,
                                         AEKey output,
                                         long amount,
                                         boolean simulate) {
        return tryAttempt(
                craftingService, networkInv, level, output, amount, simulate, null,
                new CalculationSession());
    }

    public static FastAttempt tryAttempt(ICraftingService craftingService,
                                         CraftingSimulationState networkInv,
                                         Level level,
                                         AEKey output,
                                         long amount,
                                         boolean simulate,
                                         @Nullable CraftingStockPolicy reservedStock) {
        return tryAttempt(
                craftingService, networkInv, level, output, amount, simulate, reservedStock,
                new CalculationSession());
    }

    public static FastAttempt tryAttempt(ICraftingService craftingService,
                                         CraftingSimulationState networkInv,
                                         Level level,
                                         AEKey output,
                                         long amount,
                                         boolean simulate,
                                         @Nullable CraftingStockPolicy reservedStock,
                                         CalculationSession session) {
        if (amount <= 0) {
            return FastAttempt.decline();
        }
        Objects.requireNonNull(session, "session");
        session.bind(craftingService, networkInv, level, output, reservedStock);

        // bind fixes the parent inventory and output for this calculation. All probes only
        // simulate extractions, so they can share AE2's filtered view and its fuzzy cache.
        if (session.snapshot == null) {
            var view = new ChildCraftingSimulationState(networkInv);
            view.ignore(output);
            session.snapshot = view;
        }
        var snapshot = session.snapshot;

        CompiledGraph compiled = session.compiledGraph;
        if (compiled == null) {
            PlanningCancellation.report(GRAPH_EXPORT_DIAGNOSTIC);
            compiled = compileGraph(
                    craftingService,
                    snapshot,
                    level,
                    output,
                    reservedStock, session);
            if (session.contractLoops && !session.extraPatterns.isEmpty()) {
                compiled = CalculationSession.contract(compiled, session.extraPatterns);
            }
            session.compiledGraph = compiled;
        }

        PlanningCancellation.report(PLANNING_DIAGNOSTIC);
        boolean multi = (compiled.pathFlags & MULTIPLE_PATHS) != 0;
        boolean exactPreview = session.solverKind != CalculationSession.SolverKind.CP_SAT;
        CraftPlan<AEKey> plan = null;
        long bytes;
        if (amount >= Sat.SAT && exactPreview) {
            bytes = Long.MAX_VALUE;
        } else {
            if (session.solverKind == CalculationSession.SolverKind.CP_SAT) {
                CpSatRankedFlowSolver.Result<AEKey> solved =
                        CpSatRankedFlowSolver.solve(compiled.graph, output, amount, session.cpSatSession);
                if (solved.status() != CpSatRankedFlowSolver.Status.SOLVED
                        || solved.plan() == null) {
                    return FastAttempt.decline();
                }
                plan = solved.plan();
            } else if (session.v3Session != null) {
                plan = session.v3Session.gamePlan(compiled.graph, output, amount);
            } else {
                PlanningResult<AEKey> planning = CraftPlannerV2.planDetailed(
                        compiled.graph, output, amount,
                        session.v2Session());
                plan = planning.plan();
            }
            if (!plan.supported()) {
                return FastAttempt.decline();
            }
            boolean needsExact = exactPreview && ExactPlanPreview.needsExact(plan);
            plan = projectInputs(plan, session.usesV3(), compiled.graph.hasTagConversions());
            boolean alternativeSources = (compiled.pathFlags & ALTERNATIVE_PATTERN_SOURCES) != 0;
            boolean fuzzyInputs = (compiled.pathFlags & FUZZY_INPUT_SLOTS) != 0;
            if (needsExact) {
                bytes = Long.MAX_VALUE;
            } else if (session.usesV3() && fuzzyInputs) {
                bytes = computeBytes(plan, plan.grossDemand(), 0, compiled.durability,
                        compiled.patternSources, alternativeSources, FuzzyNodes.PER_SLOT);
            } else {
                bytes = computeBytes(plan, compiled.durability, compiled.patternSources, alternativeSources, fuzzyInputs);
            }
        }
        if (exactPreview && bytes == Long.MAX_VALUE) {
            var exact = session.preview(compiled, output, amount);
            return FastAttempt.handled(ExactPlanPreview.create(output, amount, multi,
                    exact, compiled.durability, compiled.emittable,
                    key -> usableStock(snapshot, key, reservedStock)), Map.of());
        }
        // Emittable shortfalls are supplied by emitters, not crafted, so they don't make a plan
        // infeasible — only a non-emittable shortfall does.
        boolean missing = !plan.feasible() && !noNonEmittableMissing(plan, compiled.emittable);
        var converted = toAe2Plan(output, amount, plan, multi, missing, compiled.durability,
                bytes, compiled.emittable, snapshot, reservedStock);
        if ((compiled.pathFlags & FUZZY_INPUT_SLOTS) != 0) {
            chargeAvailableFuzzyStock(converted.patternTimes(), converted.usedItems(), snapshot, reservedStock, level,
                    compiled.forcedInputs);
        }
        // A single flexible input can compete with a fixed slot in a later pattern.
        // Reserving strict slots within one operation cannot protect that later demand.
        if (session.usesV3() && !missing && (compiled.pathFlags & (FUZZY_INPUT_SLOTS | SLOT_REPLAY)) != 0
                && compiled.durability.isEmpty() && plan.usedReusableStock().isEmpty()
                && !NativeSlotReplay.independentStock(converted, level)) {
            var checked = NativeSlotReplay.reconcile(plan, converted, level,
                    key -> usableStock(snapshot, key, reservedStock), session.requireNative);
            if (checked == null) {
                // This particular withdrawal fails native extraction. Do not discard a valid
                // smaller result, or invent a shortage to display. If no probe succeeds,
                // the full simulation still declines so the next engine can diagnose it.
                if (!simulate && session.v3Session.allowsPartial())
                    return FastAttempt.infeasible(null, Map.of());
                return FastAttempt.decline();
            }
            if (checked.grossDemand() != plan.grossDemand() || checked.containerDelta() != 0) {
                bytes = computeBytes(plan, checked.grossDemand(), checked.containerDelta(),
                        compiled.durability, compiled.patternSources,
                        (compiled.pathFlags & ALTERNATIVE_PATTERN_SOURCES) != 0, FuzzyNodes.PER_SLOT);
                if (bytes == Long.MAX_VALUE) return FastAttempt.decline();
                converted = new CraftingPlan(converted.finalOutput(), bytes, false, multi,
                        converted.usedItems(), converted.emittedItems(), converted.missingItems(), converted.patternTimes());
            }
            // Check before accepting this amount. Finishing can run after a later probe has
            // exhausted the budget, at which point no new extraction work is permitted.
            if (!session.requireNative && NativeSlotReplay.blocksNative(converted, level)) {
                PlanningMetadataStore.blockNative(converted);
            }
        }
        if (missing && !simulate) {
            // AE2 asks for this exact amount again with simulate=true to build the missing-material
            // page. Build that cheap representation now while the graph/snapshot are still available;
            // CraftingCalculationMixin reuses it instead of rebuilding and replanning the same graph.
            return FastAttempt.infeasible(converted, plan.usedReusableStock());
        }
        return FastAttempt.handled(converted, plan.usedReusableStock());
    }

    static CraftPlan<AEKey> projectInputs(CraftPlan<AEKey> plan, boolean v3, boolean hasTags) {
        return v3 && !hasTags ? plan : IdOnlyInputGroups.project(plan);
    }

    private static CompiledGraph compileGraph(
            ICraftingService craftingService,
            ChildCraftingSimulationState snapshot,
            Level level,
            AEKey output,
            @Nullable CraftingStockPolicy reservedStock,
            CalculationSession session) {
        // A durability item can occasionally be used under incompatible semantics in the same
        // reachable graph. Rediscover only those items using conservative whole-item semantics.
        Set<Item> conservativeDurabilityItems = new HashSet<>();
        Map<AEKey, RequirementMode> forcedRequirementModes = new HashMap<>();
        GraphExportBudget exportBudget = new GraphExportBudget(MAX_GRAPH_EXPORT_WORK);
        PrimaryIdentityCraftables primaryIdentityCraftables = new PrimaryIdentityCraftables(
                craftingService, exportBudget);
        GraphBuild graphBuild;
        Map<IPatternDetails, BitSet> forcedInputs = session.requireNative ? new IdentityHashMap<>() : null;
        try {
            while (true) {
                exportBudget.consume();
                primaryIdentityCraftables.beginPass();
                graphBuild = new GraphBuild();
                if (forcedInputs != null) forcedInputs.clear();
                GraphBuildDiscovery discovery = buildGraph(
                        craftingService, snapshot, session.networkInv, level, output,
                        graphBuild.builder, graphBuild.pathFlags, graphBuild.durability,
                        graphBuild.patternSources, graphBuild.emittable, conservativeDurabilityItems,
                        forcedRequirementModes, primaryIdentityCraftables, exportBudget, reservedStock, session.extraPatterns,
                        session.usesV3(), forcedInputs);
                boolean durabilityChanged = conservativeDurabilityItems.addAll(
                        discovery.durabilityConflicts());
                boolean requirementChanged = mergeForcedRequirementModes(
                        forcedRequirementModes, discovery.lateRequirementModes());
                if (!durabilityChanged && !requirementChanged
                        && !primaryIdentityCraftables.hasLateByproducts()) {
                    break;
                }
            }
        } catch (GraphExportLimitExceeded ignored) {
            return CompiledGraph.empty();
        }
        return new CompiledGraph(
                graphBuild.builder.build(),
                graphBuild.pathFlags[0],
                graphBuild.durability,
                graphBuild.patternSources,
                graphBuild.emittable, forcedInputs);
    }

    private static final class GraphBuild {
        private final CraftGraph.Builder<AEKey> builder = CraftGraph.builder();
        private final int[] pathFlags = {0};
        private final Map<AEKey, DurabilityChain<AEKey>> durability = new HashMap<>();
        private final Map<AEKey, Set<IPatternDetails>> patternSources = new HashMap<>();
        private final Set<AEKey> emittable = new HashSet<>();
    }

    private static final class CompiledGraph {
        private final CraftGraph<AEKey> graph;
        private final int pathFlags;
        private final Map<AEKey, DurabilityChain<AEKey>> durability;
        private final Map<AEKey, Set<IPatternDetails>> patternSources;
        private final Set<AEKey> emittable;
        private final @Nullable Map<IPatternDetails, BitSet> forcedInputs;

        private CompiledGraph(
                CraftGraph<AEKey> graph,
                int pathFlags,
                Map<AEKey, DurabilityChain<AEKey>> durability,
                Map<AEKey, Set<IPatternDetails>> patternSources,
                Set<AEKey> emittable, @Nullable Map<IPatternDetails, BitSet> forcedInputs) {
            this.graph = graph;
            this.pathFlags = pathFlags;
            this.durability = Map.copyOf(durability);
            this.patternSources = Map.copyOf(patternSources);
            this.emittable = Set.copyOf(emittable);
            this.forcedInputs = forcedInputs;
        }

        private static CompiledGraph empty() {
            return new CompiledGraph(
                    CraftGraph.<AEKey>builder().build(), 0, Map.of(), Map.of(), Set.of(), null);
        }
    }

    private static final class GraphExportBudget {
        private long remaining;

        private GraphExportBudget(long work) {
            remaining = Math.max(1L, work);
        }

        private void consume() {
            PlanningCancellation.check();
            if (remaining-- <= 0L) {
                throw GraphExportLimitExceeded.INSTANCE;
            }
        }
    }

    private static final class GraphExportLimitExceeded extends RuntimeException {
        private static final GraphExportLimitExceeded INSTANCE = new GraphExportLimitExceeded();

        private GraphExportLimitExceeded() {
            super(null, null, false, false);
        }
    }

    private static boolean noNonEmittableMissing(CraftPlan<AEKey> plan, Set<AEKey> emittable) {
        for (AEKey k : plan.missing().keySet()) {
            if (!emittable.contains(k)) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameItem(AEKey a, AEKey b) {
        return a instanceof AEItemKey ai && b instanceof AEItemKey bi && ai.getItem() == bi.getItem();
    }

    /**
     * A planned durability step is executable only when AE2's pattern input accepts the exact
     * returned variant. In particular, a crafting pattern with substitutions disabled accepts the
     * encoded tool but rejects the damaged key returned after the first craft. Counting that key as
     * reusable stock would produce a feasible plan that the CPU can never dispatch.
     */
    static boolean acceptsDurabilityRemainder(
            IPatternDetails.IInput input, AEKey remainder, Level level) {
        return remainder != null && input.isValid(remainder, level);
    }

    /**
     * BFS the reachable recipe graph.
     *
     * @return durability conflicts plus demand modes discovered after their node was already expanded;
     *         either condition requires a clean graph rebuild
     */
    private static GraphBuildDiscovery buildGraph(ICraftingService craftingService,
                                      ChildCraftingSimulationState snapshot,
                                      CraftingSimulationState networkInv,
                                      Level level,
                                      AEKey root,
                                      CraftGraph.Builder<AEKey> builder,
                                      int[] pathFlags,
                                      Map<AEKey, DurabilityChain<AEKey>> durability,
                                      Map<AEKey, Set<IPatternDetails>> patternSources,
                                      Set<AEKey> emittable,
                                      Set<Item> conservativeDurabilityItems,
                                      Map<AEKey, RequirementMode> forcedRequirementModes,
                                      PrimaryIdentityCraftables primaryIdentityCraftables,
                                      GraphExportBudget exportBudget,
                                      @Nullable CraftingStockPolicy reservedStock,
                                      Map<AEKey, List<IPatternDetails>> extraPatterns,
                                      boolean mixedTagUnits, @Nullable Map<IPatternDetails, BitSet> forcedInputs) {
        ChildCraftingSimulationState reusableSeedSnapshot = null;
        Set<AEKey> seen = new HashSet<>();
        Deque<AEKey> queue = new ArrayDeque<>();
        // Memoized "how much is already in the network" per key (SIMULATE probe), used to rank fuzzy
        // substitutes most-available-first so the bounded keep-best-32 picks the cheapest routes.
        Map<AEKey, Long> availability = new HashMap<>();
        Map<AEKey, Boolean> lateBoundOutputs = new HashMap<>();
        IdOnlyInputGroups idOnlyGroups = null;
        RequirementModes requirementModes = new RequirementModes(root, forcedRequirementModes);
        // Unit-system bookkeeping. A durability chain prices its links in USES (carrier pool); every
        // other node is priced in whole ITEMS. The same physical stock must never be counted under
        // both systems (or under two incompatible chains), so we track:
        //   itemUnitKeys — keys stocked/consumed as whole items (BFS-polled nodes + plain inputs);
        //   linkOwner    — every link of every registered chain -> that chain (uses-priced keys).
        // linkOwner doubles as the merge index: a slot whose declared start key is a mid-chain link of
        // an already-built chain reuses that chain when their step granularities line up ("相接"),
        // instead of building a second, overlapping chain. Any overlap that ISN'T such a clean merge
        // (a link priced as a whole item, or two chains stepping the same tool at different
        // durability-per-craft granularities) is a genuine conflict. Such an item is rediscovered on
        // a clean pass using conservative whole-item semantics; the rest of the graph stays optimized.
        Set<AEKey> itemUnitKeys = new HashSet<>();
        Map<AEKey, DurabilityChain<AEKey>> linkOwner = new HashMap<>();
        Set<Item> durabilityConflicts = new HashSet<>();
        seen.add(root);
        queue.add(root);

        while (!queue.isEmpty()) {
            exportBudget.consume();
            AEKey key = queue.poll();
            AEKey catalogKey = LateBoundOutputKey.physical(key);
            boolean lateBound = key instanceof LateBoundOutputKey;
            requirementModes.markProcessed(key);

            // Durability carrier: a finite-use token resource. Its stock (= aggregate uses over the
            // whole chain, 链长×数量) was set once at capture, so we don't re-stock it here — but we DO
            // craft it: a normal tool is craftable, and one crafted (full) tool yields n uses, so the
            // tool's real pattern is registered with its output scaled by n (优先按链长×数量).
            DurabilityChain<AEKey> carrier = durability.get(key);
            long outputScale = 1;
            if (carrier != null) {
                outputScale = carrier.n();
            } else if (!lateBound) {
                long available = usableStock(snapshot, key, reservedStock);
                if (available > 0) {
                    builder.stock(key, available);
                }
                itemUnitKeys.add(key); // this node is priced in whole items from here on
            }

            // Emittable items (e.g. via level/energy emitters) are an infinite on-demand source.
            // This virtual stock includes real inventory; plan conversion splits it back into
            // policy-allowed physical stock and the shortfall supplied by the emitter.
            if (!lateBound && craftingService.canEmitFor(key)) {
                emittable.add(key);
                builder.stock(key, Sat.SAT);
                continue;
            }

            Collection<IPatternDetails> patterns = craftingService.getCraftingFor(catalogKey);
            var extra = extraPatterns.isEmpty() ? null : extraPatterns.get(catalogKey);
            if (extra != null) {
                var combined = new ArrayList<>(extra);
                combined.addAll(patterns);
                patterns = combined;
            }
            // Count only the primary-output views we actually register (see restriction below); the raw
            // getCraftingFor count would over-report "multiple paths" for secondary-output aliases.
            int registeredForKey = 0;
            IPatternDetails firstSource = null;
            Set<IPatternDetails> alternatives = null;

            for (IPatternDetails details : patterns) {
                exportBudget.consume();
                // Primary-output restriction: a pattern becomes a craft node ONLY under its declared
                // primary output. getCraftingFor(key) also returns patterns where `key` is merely a
                // SECONDARY output; if we registered those as a second node producing `key`, the same
                // real IPatternDetails would be fireable through two nodes and toAe2Plan (which merges
                // firings by source) could schedule it twice -> double-craft (over-draws stock, piles up
                // byproducts). So we skip non-primary views here: `key` is instead supplied from the
                // byproduct pool when its real primary is crafted, never by a second firing of this
                // source. Trade-off (accepted): an item that is ONLY ever a secondary output, with no
                // pattern of its own, surfaces as missing (Policy A best-effort) rather than being
                // made by deliberately over-producing the primary.
                GenericStack primaryStack = details.getPrimaryOutput();
                if (primaryStack == null || !catalogKey.equals(primaryStack.what())) {
                    continue;
                }
                if (lateBound ? !isLateBoundOutput(details, catalogKey, exportBudget)
                        : !producerMatchesRequirement(
                                details, key, requirementModes.modeFor(key), exportBudget)) {
                    continue;
                }
                // Only sibling sources can add unused nodes. Count them before checking the
                // slots, since AE2 also charges for siblings with no usable input combination.
                if (firstSource == null) {
                    firstSource = details;
                } else if (details == firstSource) {
                    // Expand one source once per output view. Duplicate references would create
                    // independent routes and could pay twice for a single byproduct batch.
                    continue;
                } else {
                    if (alternatives == null) {
                        alternatives = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
                        alternatives.add(firstSource);
                    }
                    if (!alternatives.add(details)) continue;
                }
                if (details instanceof ClosedLoopPatternDetails) pathFlags[0] |= CLOSED_LOOP;
                List<GenericStack> outputs = details.getOutputs();
                GenericStack primary = null;
                List<CraftOutput<AEKey>> byproducts = new ArrayList<>(Math.max(0, outputs.size() - 1));
                for (GenericStack out : outputs) {
                    exportBudget.consume();
                    if (primary == null && catalogKey.equals(out.what())) {
                        primary = out;
                    } else {
                        // An uncertain secondary output must not leak into a strict resource pool,
                        // including when its primary becomes reachable through the new mixed route.
                        AEKey byproductKey = isLateBoundOutput(details, out.what(), exportBudget)
                                ? new LateBoundOutputKey(out.what()) : out.what();
                        byproducts.add(CraftOutput.of(byproductKey, out.amount()));
                        primaryIdentityCraftables.addByproduct(byproductKey);
                    }
                }
                if (primary == null) {
                    continue; // defensive: primary not enumerated in getOutputs(); skip this pattern
                }

                if (details instanceof ReusableStockPattern seeded) {
                    var source = seeded.reusableStockSource();
                    var physicalVariants = seeded.availableReusableStockSnapshot();
                    for (var entry : physicalVariants.entrySet()) {
                        exportBudget.consume();
                        if (entry.getKey() == null || entry.getValue() == null || entry.getValue() <= 0) continue;
                        builder.reusableStock(
                                source.storageScope(), entry.getKey(), entry.getValue());
                    }
                    for (var requirement : seeded.reusableStockRequirements().entrySet()) {
                        exportBudget.consume();
                        if (requirement.getKey() == null || requirement.getValue() == null
                                || requirement.getValue() <= 0) continue;
                        var acceptedVariants = new ArrayList<AEKey>();
                        for (var actual : physicalVariants.keySet()) {
                            exportBudget.consume();
                            if (actual != null
                                    && seeded.acceptsReusableStockVariant(requirement.getKey(), actual)) {
                                acceptedVariants.add(actual);
                            }
                        }
                        builder.reusableStockRoute(source, requirement.getKey(), acceptedVariants);
                    }
                    // AE2 intentionally ignores pre-existing stock of the requested output. When a
                    // contracted gain loop uses that same key as its catalyst, publish only the part
                    // hidden by that ignore view. For a dependency key, its ordinary stock was
                    // already published above and the allocator reserves the seed from that same
                    // pool; publishing it twice would undercount loop firings by one seed batch.
                    long selfSeedRequired = seeded.reusableStockRequirements()
                            .getOrDefault(key, 0L);
                    if (selfSeedRequired > 0) {
                        if (reusableSeedSnapshot == null) {
                            reusableSeedSnapshot = new ChildCraftingSimulationState(networkInv);
                        }
                        long supplemental = ReusableStockFallback.supplementalSelfSeedStock(
                                selfSeedRequired,
                                usableStock(reusableSeedSnapshot, key, reservedStock),
                                usableStock(snapshot, key, reservedStock));
                        builder.selfSeedStock(key, supplemental);
                    }
                }

                // Per-slot acceptable concrete options for the hard-fuzzy (OR) expansion.
                IPatternDetails.IInput[] inputs = details.getInputs();
                // Resolve optional same-id closure metadata through wrappers. Concrete candidates do
                // not depend on this interface: all slots use getPossibleInputs as discovery anchors
                // and isValid as the authoritative membership test, matching AE2.
                var providerDetails = CraftingPatternDelegates.forProviderLookup(details);
                FuzzyPatternInputs overloadView =
                        providerDetails instanceof FuzzyPatternInputs op
                        ? op
                        : null;
                boolean craftingPattern = isCraftingPattern(providerDetails);
                var forced = forcedInputs != null && NativeSlotDependencies.ordinaryPattern(details)
                        ? NativeForcedInputs.forPlanning(inputs, level, snapshot, primaryIdentityCraftables) : null;
                // Keep strict processing inputs flat until a slot actually needs alternatives.
                boolean simple = mixedTagUnits && !craftingPattern && overloadView == null
                        && conservativeDurabilityItems.isEmpty() && linkOwner.isEmpty() && outputScale == 1;
                List<CraftInput<AEKey>> direct = simple ? new ArrayList<>(inputs.length) : null;
                List<List<SlotChoice>> slotOptions = new ArrayList<>(inputs.length);
                List<RequirementMode> slotRequirementModes = new ArrayList<>(inputs.length);
                int firstDeferredSlot = -1;
                List<CraftInput<AEKey>> firstDeferredOpts = null;
                List<DeferredTagSlot> extraDeferredTagSlots = null;
                long combos = 1;
                boolean patternUnsatisfiable = false;
                for (int slot = 0; slot < inputs.length; slot++) {
                    exportBudget.consume();
                    IPatternDetails.IInput in = inputs[slot];
                    // Durability semantics are inferred only for real crafting patterns. Processing
                    // patterns cannot encode component-dependent tool degradation reliably, so even a
                    // custom input that reports a same-item remainder stays outside this optimization.
                    ChainLookup lookup = craftingPattern
                            ? durabilityChain(in, craftingService, snapshot, level, builder,
                                    durability, linkOwner, itemUnitKeys, conservativeDurabilityItems,
                                    exportBudget, reservedStock)
                            : ChainLookup.NONE;
                    if (lookup.conflict()) {
                        durabilityConflicts.add(lookup.conflictItem());
                        patternUnsatisfiable = true;
                        break;
                    }
                    DurabilityChain<AEKey> chain = lookup.chain();
                    if (chain != null) {
                        GenericStack[] possible = in.getPossibleInputs();
                        if (possible.length > 1) pathFlags[0] |= FUZZY_INPUT_SLOTS;
                        // Chain "uses" per firing = tools in the slot x multiplier. One chain step
                        // already encodes this slot's per-craft durability cost (the chain was built
                        // from this slot's own getRemainingKey), so a 2-durability-per-craft recipe
                        // simply produces a chain whose length is the firings a full tool survives.
                        slotOptions.add(List.of(new SlotChoice(List.of(
                                CraftInput.of(chain.carrier(), Math.max(1, possible[0].amount()))
                                        .scaled(Math.max(1, in.getMultiplier()))))));
                        // A durability carrier means one exact full tool. An ID_ONLY producer is
                        // late-bound and must never be priced as that full carrier.
                        slotRequirementModes.add(RequirementMode.STRICT);
                        continue; // single deterministic option, never enqueued for crafting
                    }
                    boolean sameIdClosure = overloadView != null
                            && overloadView.acceptsSameIdVariants(slot);
                    List<GenericStack> templates = inputTemplates(
                            in, snapshot, primaryIdentityCraftables, level, exportBudget, pathFlags, mixedTagUnits);
                    templates = addConservativeDurabilityTemplates(
                            in, templates, craftingService, snapshot, level,
                            conservativeDurabilityItems, exportBudget);
                    if (templates.size() > 1) pathFlags[0] |= SLOT_REPLAY;
                    if (direct != null) {
                        if (templates.size() == 1 && in.getRemainingKey(templates.getFirst().what()) == null) {
                            exportBudget.consume();
                            var template = templates.getFirst();
                            itemUnitKeys.add(template.what());
                            var input = CraftInput.of(template.what(), template.amount());
                            long multiplier = Math.max(1, in.getMultiplier());
                            direct.add(multiplier == 1 && input.amount() <= Sat.SAT ? input : input.scaled(multiplier));
                            continue;
                        }
                        for (var input : direct) {
                            slotOptions.add(List.of(new SlotChoice(List.of(input))));
                            slotRequirementModes.add(RequirementMode.STRICT);
                        }
                        direct = null;
                    }
                    if (forced != null && forced.get(slot) && templates.size() > 1
                            && templates.getFirst().equals(in.getPossibleInputs()[0])) {
                        templates = List.of(templates.getFirst());
                        forcedInputs.computeIfAbsent(details, ignored -> new BitSet()).set(slot);
                        pathFlags[0] |= MULTIPLE_PATHS;
                    }
                    List<CraftInput<AEKey>> opts = new ArrayList<>(templates.size());
                    boolean allowGrouping = true;
                    boolean hasBundledRemainder = false;
                    for (GenericStack template : templates) {
                        exportBudget.consume();
                        AEKey inputKey = template.what();
                        if (linkOwner.containsKey(inputKey)) {
                            // Whole-item consumption of a key some chain prices in uses (its carrier
                            // OR any mid-chain damaged variant) would mix the two unit systems.
                            DurabilityChain<AEKey> owner = linkOwner.get(inputKey);
                            if (owner.carrier() instanceof AEItemKey carrierKey) {
                                durabilityConflicts.add(carrierKey.getItem());
                            }
                            patternUnsatisfiable = true;
                            break;
                        }
                        itemUnitKeys.add(inputKey);
                        AEKey remaining = in.getRemainingKey(inputKey) instanceof AEKey r ? r : null;
                        if (remaining == null) {
                            opts.add(CraftInput.of(inputKey, template.amount()));
                            // Exact stock/outputs remain shared by both consumers. Unknown
                            // byproducts always have their own resource; unknown primary outputs
                            // need that split when an exact consumer also demands the catalog key.
                            // Connect both here, including a purely ID_ONLY byproduct consumer.
                            if (sameIdClosure
                                    && lateBoundOutputs.computeIfAbsent(inputKey, candidate -> {
                                        if (primaryIdentityCraftables.hasLateBoundByproduct(candidate)) return true;
                                        if (forcedRequirementModes.get(candidate) != RequirementMode.MIXED) return false;
                                        for (var producer : craftingService.getCraftingFor(candidate)) {
                                            exportBudget.consume();
                                            if (isLateBoundOutput(producer, candidate, exportBudget)) return true;
                                        }
                                        return false;
                                    })) {
                                opts.add(CraftInput.of(new LateBoundOutputKey(inputKey), template.amount()));
                            }
                        } else if (remaining.equals(inputKey)) {
                            allowGrouping = false;
                            if (details instanceof ReusableStockPattern seeded
                                    && seeded.reusableStockRequirements().getOrDefault(inputKey, 0L) > 0) {
                                opts.add(CraftInput.returnedFrom(inputKey, template.amount(), seeded.reusableStockSource()));
                            } else {
                                opts.add(CraftInput.returned(inputKey, template.amount()));
                            }
                        } else if (sameItem(inputKey, remaining)) {
                            if (inputKey instanceof AEItemKey itemKey
                                    && conservativeDurabilityItems.contains(itemKey.getItem())) {
                                allowGrouping = false;
                                // Local conflict fallback: consume one concrete tool per firing and
                                // deliberately ignore its damaged return in the planning graph. Runtime
                                // still returns that tool, so this can only over-prepare tools; it cannot
                                // over-promise stock or double-count a tool between pattern semantics.
                                opts.add(CraftInput.of(inputKey, template.amount()));
                            }
                            // Otherwise durabilityChain declined it (non-crafting pattern, non-chain
                            // remainder semantics, or cyclic budget). Drop the option so this recipe
                            // safely surfaces as missing instead of inventing durability behavior.
                        } else {
                            // Different leftover item (e.g. filled bucket -> empty bucket): consume the
                            // full input and hand back the remainder as a byproduct, so refilling it
                            // closes a cycle the planner resolves instead of declining.
                            opts.add(CraftInput.consumedReturning(inputKey, template.amount(), remaining));
                            hasBundledRemainder |= template.amount() > 1;
                            primaryIdentityCraftables.addByproduct(remaining);
                        }
                    }
                    if (patternUnsatisfiable) {
                        break;
                    }
                    if (opts.isEmpty()) {
                        patternUnsatisfiable = true; // this recipe can't be fired; surfaces as missing
                        break;
                    }
                    if (sameIdClosure && allowGrouping && !hasBundledRemainder) {
                        if (idOnlyGroups == null) idOnlyGroups = new IdOnlyInputGroups();
                        AEKey group = idOnlyGroups.register(opts, builder, candidate -> {
                            requirementModes.require(candidate, RequirementMode.ID_ONLY);
                            if (seen.add(candidate)) queue.add(candidate);
                        }, exportBudget::consume);
                        if (group != null) {
                            slotOptions.add(List.of(new SlotChoice(List.of(
                                    CraftInput.of(group, Math.max(1, in.getMultiplier()))))));
                            slotRequirementModes.add(RequirementMode.ID_ONLY);
                            if (opts.size() > 1) pathFlags[0] |= MULTIPLE_PATHS;
                            continue;
                        }
                    }
                    if (opts.size() > 1) {
                        for (CraftInput<AEKey> o : opts) {
                            availability.computeIfAbsent(o.key(),
                                k -> k instanceof LateBoundOutputKey ? 0L
                                        : usableStock(snapshot, k, reservedStock));
                        }
                        opts.sort(Comparator.comparingLong(
                            (CraftInput<AEKey> o) -> availability.get(o.key())).reversed());
                    }
                    if (hasBundledRemainder) {
                        if (idOnlyGroups == null) idOnlyGroups = new IdOnlyInputGroups();
                        if (opts.size() > 1) pathFlags[0] |= MULTIPLE_PATHS;
                        RequirementMode mode = sameIdClosure ? RequirementMode.ID_ONLY : RequirementMode.STRICT;
                        opts = idOnlyGroups.normalizeContainerBundles(opts, !sameIdClosure && allowGrouping,
                                availability, builder, candidate -> {
                                    requirementModes.require(candidate, mode);
                                    if (seen.add(candidate)) queue.add(candidate);
                                }, exportBudget::consume);
                    } else if (opts.size() > 1 && !sameIdClosure && allowGrouping) {
                        long slotUnits = Math.max(1, in.getMultiplier());
                        // A Cartesian expansion can omit every executable binding when
                        // substitutes cost different amounts. V3 keeps each member's
                        // actual bundle on its own zero-cost conversion edge.
                        if (mixedTagUnits && NativeSlotDependencies.ordinaryPattern(details)) {
                            if (idOnlyGroups == null) idOnlyGroups = new IdOnlyInputGroups();
                            var group = idOnlyGroups.registerMixedTag(opts, slotUnits, builder, candidate -> {
                                requirementModes.require(candidate, RequirementMode.STRICT);
                                if (seen.add(candidate)) queue.add(candidate);
                            }, exportBudget::consume);
                            if (group != null) {
                                slotOptions.add(List.of(new SlotChoice(List.of(group))));
                                slotRequirementModes.add(RequirementMode.STRICT);
                                pathFlags[0] |= MULTIPLE_PATHS;
                                continue;
                            }
                        }
                        int slotIndex = slotOptions.size();
                        slotOptions.add(null);
                        slotRequirementModes.add(RequirementMode.STRICT);
                        if (slotUnits > 1 || opts.size() > 4) {
                            if (idOnlyGroups == null) idOnlyGroups = new IdOnlyInputGroups();
                            combos = applyTagGroupOrExpand(slotIndex, opts, slotUnits, combos,
                                    slotOptions, idOnlyGroups, builder, requirementModes, seen, queue,
                                    availability, exportBudget, pathFlags);
                        } else if (firstDeferredSlot < 0) {
                            firstDeferredSlot = slotIndex;
                            firstDeferredOpts = opts;
                        } else {
                            if (extraDeferredTagSlots == null) extraDeferredTagSlots = new ArrayList<>(2);
                            extraDeferredTagSlots.add(new DeferredTagSlot(slotIndex, opts, slotUnits));
                        }
                        continue;
                    }
                    List<SlotChoice> choices = expandSlotChoices(opts, in.getMultiplier(), availability);
                    slotOptions.add(choices);
                    slotRequirementModes.add(
                            sameIdClosure ? RequirementMode.ID_ONLY : RequirementMode.STRICT);
                    // Saturating product: a raw `combos *= opts.size()` can overflow Long for patterns
                    // with many fuzzy slots over large tags, wrapping to a small value that slips past
                    // the budget check below. Sat.mul clamps so the budget comparison stays correct.
                    combos = Sat.mul(combos, choices.size());
                }
                if (patternUnsatisfiable) {
                    continue; // skip this recipe; if nothing else makes `key` it surfaces as missing
                }
                if (direct != null) {
                    exportBudget.consume();
                    for (var input : direct) {
                        requirementModes.require(input.key(), RequirementMode.STRICT);
                        if (seen.add(input.key())) queue.add(input.key());
                    }
                    builder.pattern(new CraftPattern<>(key, primary.amount(), direct, byproducts, details));
                    registeredForKey++;
                    continue;
                }
                if (firstDeferredSlot >= 0) {
                    if (extraDeferredTagSlots == null && combos <= 1) {
                        List<SlotChoice> choices = expandSlotChoices(firstDeferredOpts, 1L, availability);
                        slotOptions.set(firstDeferredSlot, choices);
                        combos = Sat.mul(combos, choices.size());
                    } else {
                        if (idOnlyGroups == null) idOnlyGroups = new IdOnlyInputGroups();
                        combos = resolveDeferredTagSlots(
                                firstDeferredSlot, firstDeferredOpts, extraDeferredTagSlots, combos,
                                slotOptions, idOnlyGroups, builder,
                                requirementModes, seen, queue, availability, exportBudget, pathFlags);
                    }
                }
                if (combos > 1) {
                    pathFlags[0] |= MULTIPLE_PATHS; // fuzzy expanded into competing recipes
                }
                // For a craftable durability tool, one firing makes one full tool = n uses.
                BigInteger outAmount = BigInteger.valueOf(primary.amount()).multiply(BigInteger.valueOf(outputScale));
                // Keep the best (lowest rank-sum) up to FUZZY_NONCYCLE_STEPS combinations; when the
                // product is within budget this emits all of them, otherwise it greedily keeps the front.
                emitBestCombinations(
                        builder, seen, queue, key, outAmount, byproducts, slotOptions,
                        slotRequirementModes, requirementModes, details, exportBudget);
                registeredForKey++;
            }
            if (alternatives != null) {
                patternSources.put(key, Collections.unmodifiableSet(alternatives));
                pathFlags[0] |= ALTERNATIVE_PATTERN_SOURCES;
            }
            if (registeredForKey > 1) {
                pathFlags[0] |= MULTIPLE_PATHS; // genuinely distinct recipes whose primary output is `key`
            }
        }
        return new GraphBuildDiscovery(
                Set.copyOf(durabilityConflicts), requirementModes.lateChanges());
    }

    /**
     * Concrete templates to consider for one input slot. Every declared possible input is a discovery
     * anchor, exactly as in AE2. For each anchor we inspect same-primary stocked and craftable variants,
     * then retain only keys accepted by {@link IPatternDetails.IInput#isValid}. The declared templates
     * remain first so their own producer routes retain precedence. This deliberately does not consult
     * {@link FuzzyPatternInputs}: arbitrary accepted-key sets work through the native {@code IInput}
     * contract, while the optional fuzzy declaration is reserved for late-bound output compatibility.
     */
    private static long resolveDeferredTagSlots(
            int firstSlot,
            List<CraftInput<AEKey>> firstOpts,
            @Nullable List<DeferredTagSlot> extraSlots,
            long combos,
            List<List<SlotChoice>> slotOptions,
            IdOnlyInputGroups idOnlyGroups,
            CraftGraph.Builder<AEKey> builder,
            RequirementModes requirementModes,
            Set<AEKey> seen,
            Deque<AEKey> queue,
            Map<AEKey, Long> availability,
            GraphExportBudget exportBudget,
            int[] pathFlags) {
        combos = applyTagGroupOrExpand(
                firstSlot, firstOpts, 1L, combos, slotOptions, idOnlyGroups, builder,
                requirementModes, seen, queue, availability, exportBudget, pathFlags);
        if (extraSlots != null) {
            for (int i = 0; i < extraSlots.size(); i++) {
                DeferredTagSlot deferred = extraSlots.get(i);
                combos = applyTagGroupOrExpand(
                        deferred.slotIndex, deferred.opts, deferred.units, combos, slotOptions, idOnlyGroups,
                        builder, requirementModes, seen, queue, availability, exportBudget, pathFlags);
            }
        }
        return combos;
    }

    private static long applyTagGroupOrExpand(
            int slotIndex,
            List<CraftInput<AEKey>> opts,
            long units,
            long combos,
            List<List<SlotChoice>> slotOptions,
            IdOnlyInputGroups idOnlyGroups,
            CraftGraph.Builder<AEKey> builder,
            RequirementModes requirementModes,
            Set<AEKey> seen,
            Deque<AEKey> queue,
            Map<AEKey, Long> availability,
            GraphExportBudget exportBudget,
            int[] pathFlags) {
        CraftInput<AEKey> groupInput = idOnlyGroups.registerTagGroup(opts, units, builder, candidate -> {
            requirementModes.require(candidate, RequirementMode.STRICT);
            if (seen.add(candidate)) queue.add(candidate);
        }, exportBudget::consume);
        if (groupInput != null) {
            slotOptions.set(slotIndex, List.of(new SlotChoice(List.of(groupInput))));
            pathFlags[0] |= MULTIPLE_PATHS;
            return combos;
        }
        List<SlotChoice> choices = expandSlotChoices(opts, units, availability);
        slotOptions.set(slotIndex, choices);
        return Sat.mul(combos, choices.size());
    }

    private static List<GenericStack> inputTemplates(
            IPatternDetails.IInput in,
            ChildCraftingSimulationState snapshot,
            PrimaryIdentityCraftables craftableIndex,
            Level level,
            GraphExportBudget exportBudget,
            int[] pathFlags, boolean compact) {
        GenericStack[] possible = in.getPossibleInputs();
        if (possible.length > 1) pathFlags[0] |= FUZZY_INPUT_SLOTS;
        if (compact && possible.length == 1 && possible[0] != null && possible[0].what() != null) {
            var template = possible[0];
            var key = template.what();
            exportBudget.consume();
            // A single declared key can still expand to stocked or craftable variants.
            boolean valid = in.isValid(key, level);
            LinkedHashMap<AEKey, GenericStack> expanded = null;
            for (int pass = 0; pass < 2; pass++) {
                var variants = pass == 0 ? snapshot.findFuzzyTemplates(key) : craftableIndex.get(key.dropSecondary());
                for (var variant : variants) {
                    exportBudget.consume();
                    if (variant == null || key.equals(variant) || expanded != null && expanded.containsKey(variant)
                            || !in.isValid(variant, level)) continue;
                    if (expanded == null) {
                        expanded = new LinkedHashMap<>();
                        if (valid) expanded.put(key, template);
                    }
                    expanded.put(variant, new GenericStack(variant, template.amount()));
                }
            }
            if (expanded != null) return new ArrayList<>(expanded.values());
            return valid ? List.of(template) : List.of();
        }
        return expandInputTemplates(
                in,
                possible,
                snapshot::findFuzzyTemplates,
                craftableIndex::get,
                level,
                exportBudget);
    }

    static List<GenericStack> expandInputTemplates(
            IPatternDetails.IInput in,
            Function<AEKey, ? extends Iterable<AEKey>> stockedVariants,
            Function<AEKey, ? extends Iterable<AEKey>> craftableVariants,
            Level level) {
        return expandInputTemplates(
                in, in.getPossibleInputs(), stockedVariants, craftableVariants, level, null);
    }

    private static List<GenericStack> expandInputTemplates(
            IPatternDetails.IInput in,
            GenericStack[] possible,
            Function<AEKey, ? extends Iterable<AEKey>> stockedVariants,
            Function<AEKey, ? extends Iterable<AEKey>> craftableVariants,
            Level level,
            @Nullable GraphExportBudget exportBudget) {
        LinkedHashMap<AEKey, GenericStack> byKey = new LinkedHashMap<>();
        for (GenericStack template : possible) {
            consumeExportWork(exportBudget);
            if (template == null || template.what() == null) {
                continue;
            }
            if (!byKey.containsKey(template.what()) && in.isValid(template.what(), level)) {
                byKey.put(template.what(), template);
            }
            var stocked = stockedVariants.apply(template.what());
            if (stocked != null) {
                for (AEKey candidate : stocked) {
                    consumeExportWork(exportBudget);
                    if (candidate != null && !byKey.containsKey(candidate) && in.isValid(candidate, level)) {
                        byKey.put(candidate, new GenericStack(candidate, template.amount()));
                    }
                }
            }
            AEKey identity = template.what().dropSecondary();
            var craftables = craftableVariants.apply(identity);
            if (craftables != null) {
                for (AEKey candidate : craftables) {
                    consumeExportWork(exportBudget);
                    if (candidate != null && !byKey.containsKey(candidate) && in.isValid(candidate, level)) {
                        byKey.put(candidate, new GenericStack(candidate, template.amount()));
                    }
                }
            }
        }
        return new ArrayList<>(byKey.values());
    }

    private static void consumeExportWork(@Nullable GraphExportBudget exportBudget) {
        if (exportBudget != null) exportBudget.consume();
        else PlanningCancellation.check();
    }

    private static boolean producerMatchesRequirement(
            IPatternDetails details,
            AEKey requestedKey,
            RequirementMode requirementMode,
            GraphExportBudget exportBudget) {
        var providerDetails = CraftingPatternDelegates.forProviderLookup(details);
        if (!(providerDetails instanceof FuzzyPatternInputs overload)) {
            return true;
        }
        var outputs = providerDetails.getOutputs();
        for (int slot = 0; slot < outputs.size(); slot++) {
            exportBudget.consume();
            var output = outputs.get(slot);
            if (output != null && requestedKey.equals(output.what())) {
                return PatternInputMatchPolicy.accepts(
                        new GenericStack[] {new GenericStack(requestedKey, 1)},
                        requirementMode.acceptsIdOnlyOutput(),
                        output.what(),
                        overload.producesSameIdVariants(slot));
            }
        }
        return true;
    }

    private static boolean isLateBoundOutput(
            IPatternDetails details, AEKey key, GraphExportBudget budget) {
        var provider = CraftingPatternDelegates.forProviderLookup(details);
        if (!(provider instanceof FuzzyPatternInputs fuzzy)) return false;
        var outputs = provider.getOutputs();
        for (int slot = 0; slot < outputs.size(); slot++) {
            budget.consume();
            var output = outputs.get(slot);
            if (output != null && key.equals(output.what()) && fuzzy.producesSameIdVariants(slot)) return true;
        }
        return false;
    }

    enum RequirementMode {
        // A direct order selects a concrete catalog entry, including the entry advertised by a
        // late-bound producer. It is not a downstream ingredient's promise about components.
        REQUESTED_OUTPUT,
        STRICT,
        ID_ONLY,
        MIXED;

        boolean acceptsIdOnlyOutput() {
            return this == REQUESTED_OUTPUT || this == ID_ONLY;
        }

        static RequirementMode merge(RequirementMode left, RequirementMode right) {
            // Any actual ingredient demand takes precedence over the root's catalog selection.
            // In particular, a later STRICT consumer must still exclude late-bound producers.
            if (left == REQUESTED_OUTPUT) return right;
            if (right == REQUESTED_OUTPUT) return left;
            return left == right ? left : MIXED;
        }
    }

    private record GraphBuildDiscovery(
            Set<Item> durabilityConflicts,
            Map<AEKey, RequirementMode> lateRequirementModes) {
    }

    /**
     * Tracks the demand capability attached to each concrete graph key. Late changes to producer
     * eligibility, or any newly mixed demand requiring split consumer options, rebuild the graph
     * with that mode forced from the start. This makes the split independent of BFS order.
     */
    static final class RequirementModes {
        private final Map<AEKey, RequirementMode> modes;
        private final Set<AEKey> processed = new HashSet<>();
        private final Map<AEKey, RequirementMode> lateChanges = new HashMap<>();

        RequirementModes(AEKey root, Map<AEKey, RequirementMode> forcedModes) {
            modes = new HashMap<>(forcedModes);
            require(root, RequirementMode.REQUESTED_OUTPUT);
        }

        RequirementMode modeFor(AEKey key) {
            return modes.getOrDefault(key, RequirementMode.STRICT);
        }

        void markProcessed(AEKey key) {
            processed.add(key);
        }

        void require(AEKey key, RequirementMode requested) {
            var previous = modes.get(key);
            var merged = previous == null ? requested : RequirementMode.merge(previous, requested);
            if (merged == previous) {
                return;
            }
            modes.put(key, merged);
            // A mixed demand also changes already-emitted consumer choices, even if BFS has not
            // expanded the material itself yet. Rebuild once with the split known from the start.
            if (processed.contains(key) || merged == RequirementMode.MIXED) {
                lateChanges.merge(key, merged, RequirementMode::merge);
            }
        }

        Map<AEKey, RequirementMode> lateChanges() {
            return Map.copyOf(lateChanges);
        }
    }

    /**
     * Indexes the native primary-output catalog once, then supplements it with byproducts of
     * reachable recipes. AE2 does not advertise secondary outputs through getCraftables/getCraftingFor.
     * A new byproduct in an already-queried family requires a bounded rebuild so discovery order
     * cannot prevent an earlier input from seeing an accepted component variant.
     */
    static final class PrimaryIdentityCraftables {
        private static final Cache<ICraftingService, CatalogSlot> CATALOG_CACHE =
                CacheBuilder.newBuilder().weakKeys().build();
        private static final int RECENT_CLEANUP_MASK = 255;
        private static volatile @Nullable RecentCatalog recentCatalog;
        private static int recentHitCounter;

        private record CachedCatalog(long revision, Map<AEKey, List<AEKey>> byIdentity) {}

        private static final class CatalogSlot {
            volatile @Nullable CachedCatalog current;
        }

        private static final class RecentCatalog {
            final WeakReference<ICraftingService> service;
            final WeakReference<CachedCatalog> snapshot;

            RecentCatalog(ICraftingService service, CachedCatalog snapshot) {
                this.service = new WeakReference<>(service);
                this.snapshot = new WeakReference<>(snapshot);
            }
        }

        private final @Nullable ICraftingService craftingService;
        private final @Nullable Supplier<? extends Iterable<AEKey>> source;
        private final @Nullable GraphExportBudget exportBudget;
        private @Nullable Map<AEKey, Set<AEKey>> byproducts;
        private @Nullable Set<AEKey> lateBoundByproducts;
        private final Set<AEKey> queriedIdentities = new HashSet<>();
        private boolean lateByproducts;
        private @Nullable Map<AEKey, List<AEKey>> byIdentity;

        PrimaryIdentityCraftables(Supplier<? extends Iterable<AEKey>> source) {
            this(null, source, null);
        }

        PrimaryIdentityCraftables(
                ICraftingService craftingService,
                @Nullable GraphExportBudget exportBudget) {
            this(Objects.requireNonNull(craftingService, "craftingService"), null, exportBudget);
        }

        private PrimaryIdentityCraftables(
                @Nullable ICraftingService craftingService,
                @Nullable Supplier<? extends Iterable<AEKey>> source,
                @Nullable GraphExportBudget exportBudget) {
            this.craftingService = craftingService;
            this.source = source;
            this.exportBudget = exportBudget;
        }

        void beginPass() {
            queriedIdentities.clear();
            lateByproducts = false;
        }

        void addByproduct(AEKey output) {
            AEKey physical = LateBoundOutputKey.physical(output);
            AEKey identity = physical.dropSecondary();
            if (byproducts == null) byproducts = new HashMap<>();
            boolean changed = byproducts.computeIfAbsent(identity,
                    ignored -> new java.util.LinkedHashSet<>()).add(physical);
            if (output instanceof LateBoundOutputKey) {
                if (lateBoundByproducts == null) lateBoundByproducts = new HashSet<>();
                changed |= lateBoundByproducts.add(physical);
            }
            if (changed && queriedIdentities.contains(identity)) lateByproducts = true;
        }

        boolean hasLateByproducts() {
            return lateByproducts;
        }

        boolean hasLateBoundByproduct(AEKey key) {
            return lateBoundByproducts != null && lateBoundByproducts.contains(key);
        }

        List<AEKey> get(AEKey identity) {
            queriedIdentities.add(identity);
            if (byIdentity == null) {
                byIdentity = resolveNativeCatalog();
            }
            List<AEKey> primary = byIdentity.get(identity);
            if (primary == null) primary = List.of();
            Set<AEKey> secondary = byproducts == null ? null : byproducts.get(identity);
            if (secondary == null) return primary;
            var combined = new java.util.LinkedHashSet<AEKey>(primary);
            combined.addAll(secondary);
            return List.copyOf(combined);
        }

        private Map<AEKey, List<AEKey>> resolveNativeCatalog() {
            if (craftingService instanceof CraftingProviderRevision tracked) {
                long revisionBefore = tracked.thunderbolt$getCraftingProviderRevision();
                RecentCatalog recent = recentCatalog;
                if (recent != null && recent.service.get() == craftingService) {
                    CachedCatalog cached = recent.snapshot.get();
                    if (cached != null && cached.revision == revisionBefore) {
                        if ((++recentHitCounter & RECENT_CLEANUP_MASK) == 0) {
                            CATALOG_CACHE.cleanUp();
                        }
                        return cached.byIdentity;
                    }
                }
                CatalogSlot slot = CATALOG_CACHE.getIfPresent(craftingService);
                if (slot != null) {
                    CachedCatalog cached = slot.current;
                    if (cached != null && cached.revision == revisionBefore) {
                        recentCatalog = new RecentCatalog(craftingService, cached);
                        return cached.byIdentity;
                    }
                } else {
                    slot = CATALOG_CACHE.asMap().computeIfAbsent(
                            craftingService, ignored -> new CatalogSlot());
                }
                synchronized (slot) {
                    long lockedRevision = tracked.thunderbolt$getCraftingProviderRevision();
                    CachedCatalog cached = slot.current;
                    if (cached != null && cached.revision == lockedRevision) {
                        recentCatalog = new RecentCatalog(craftingService, cached);
                        return cached.byIdentity;
                    }
                    Map<AEKey, List<AEKey>> built = scanCatalog(
                            craftingService.getCraftables(ignored -> true), null);
                    if (tracked.thunderbolt$getCraftingProviderRevision() == lockedRevision) {
                        CachedCatalog published = new CachedCatalog(lockedRevision, built);
                        slot.current = published;
                        recentCatalog = new RecentCatalog(craftingService, published);
                    }
                    return built;
                }
            }
            Iterable<AEKey> craftables = craftingService != null
                    ? craftingService.getCraftables(ignored -> true)
                    : Objects.requireNonNull(source).get();
            return scanCatalog(craftables, exportBudget);
        }

        private static Map<AEKey, List<AEKey>> scanCatalog(
                @Nullable Iterable<AEKey> craftables,
                @Nullable GraphExportBudget budget) {
            if (craftables == null || (craftables instanceof Collection<?> c && c.isEmpty())) {
                return Map.of();
            }
            Map<AEKey, List<AEKey>> map = craftables instanceof Collection<?> c && c.size() <= 12
                    ? HashMap.newHashMap(c.size())
                    : new HashMap<>();
            List<AEKey> multiMemberKeys = null;
            for (var craftable : craftables) {
                if (budget != null) budget.consume();
                else PlanningCancellation.check();
                if (craftable == null) continue;
                AEKey primary = craftable.dropSecondary();
                List<AEKey> existing = map.get(primary);
                if (existing == null) {
                    map.put(primary, List.of(craftable));
                } else if (existing instanceof ArrayList<AEKey> list) {
                    list.add(craftable);
                } else {
                    var list = new ArrayList<AEKey>();
                    list.add(existing.get(0));
                    list.add(craftable);
                    map.put(primary, list);
                    if (multiMemberKeys == null) multiMemberKeys = new ArrayList<>();
                    multiMemberKeys.add(primary);
                }
            }
            if (multiMemberKeys != null) {
                for (int i = 0; i < multiMemberKeys.size(); i++) {
                    if ((i & 255) == 0) PlanningCancellation.check();
                    AEKey key = multiMemberKeys.get(i);
                    map.put(key, List.copyOf(map.get(key)));
                }
            }
            return map.isEmpty() ? Map.of() : Collections.unmodifiableMap(map);
        }
    }

    private static boolean mergeForcedRequirementModes(
            Map<AEKey, RequirementMode> forced,
            Map<AEKey, RequirementMode> discovered) {
        boolean changed = false;
        for (var entry : discovered.entrySet()) {
            PlanningCancellation.check();
            var previous = forced.get(entry.getKey());
            var merged = previous == null
                    ? entry.getValue() : RequirementMode.merge(previous, entry.getValue());
            if (merged != previous) {
                forced.put(entry.getKey(), merged);
                changed = true;
            }
        }
        return changed;
    }

    static boolean isCraftingPattern(IPatternDetails details) {
        var current = details;
        var visited = java.util.Collections.newSetFromMap(
                new java.util.IdentityHashMap<IPatternDetails, Boolean>());
        while (current instanceof IWrappedPatternDetails wrapped) {
            PlanningCancellation.check();
            if (!visited.add(current)) {
                return false;
            }
            current = wrapped.wrappedPatternDetails();
            if (current == null) {
                return false;
            }
        }
        return current instanceof AECraftingPattern;
    }

    /**
     * Add concrete, currently stocked/craftable variants for durability items whose optimized chain
     * representation conflicted elsewhere in the graph. Each variant remains an ordinary whole-item
     * option, so all patterns share the same physical stock instead of receiving private token pools.
     */
    private static List<GenericStack> addConservativeDurabilityTemplates(
            IPatternDetails.IInput in,
            List<GenericStack> base,
            ICraftingService craftingService,
            ChildCraftingSimulationState snapshot,
            Level level,
            Set<Item> conservativeDurabilityItems,
            GraphExportBudget exportBudget) {
        if (conservativeDurabilityItems.isEmpty()) {
            return base;
        }
        Map<AEKey, GenericStack> byKey = new LinkedHashMap<>();
        for (GenericStack template : base) {
            exportBudget.consume();
            byKey.putIfAbsent(template.what(), template);
        }
        for (GenericStack possible : in.getPossibleInputs()) {
            exportBudget.consume();
            if (!(possible.what() instanceof AEItemKey template)
                    || !conservativeDurabilityItems.contains(template.getItem())) {
                continue;
            }
            Item item = template.getItem();
            if (craftingService.getFuzzyCraftable(template, k -> in.isValid(k, level))
                    instanceof AEItemKey craftable
                    && craftable.getItem() == item) {
                byKey.putIfAbsent(craftable, new GenericStack(craftable, possible.amount()));
            }
            for (AEKey variant : snapshot.findFuzzyTemplates(template)) {
                exportBudget.consume();
                if (variant instanceof AEItemKey itemVariant
                        && itemVariant.getItem() == item
                        && in.isValid(variant, level)) {
                    byKey.putIfAbsent(variant, new GenericStack(variant, possible.amount()));
                }
            }
        }
        return new ArrayList<>(byKey.values());
    }

    /** Result of a durability-slot probe: a usable chain, nothing, or an item-local unit conflict. */
    private record ChainLookup(
            @Nullable DurabilityChain<AEKey> chain,
            @Nullable Item conflictItem) {
        static final ChainLookup NONE = new ChainLookup(null, null);

        static ChainLookup conflict(Item item) {
            return new ChainLookup(null, item);
        }

        boolean conflict() {
            return conflictItem != null;
        }
    }

    /**
     * Detect a durability-tool input from an AE2 crafting pattern and capture its degradation chain
     * once, delegating the chain building / reduction to the engine ({@link DurabilityChain}). Callers
     * must not invoke this for processing or other pattern kinds. A chain is accepted only when this
     * input's remainder stays on the same item id; null, unchanged, and different-id remainders are not
     * durability semantics.
     *
     * <p>The only AE2-specific bits are the two lambdas: {@code remaining} follows
     * {@code getRemainingKey} but returns {@code null} when the step leaves the tool's own {@link Item}
     * (a container like a bucket degrades into a <em>different</em> item → not durability), and
     * {@code stock} probes each exact variant's count (so partial tools are counted). The aggregate uses
     * become the carrier's stock in the graph.
     *
     * <p><b>Chains are matched to SLOT semantics, not just to the item.</b> {@code getRemainingKey} is
     * per-input: one recipe may cost 1 durability per craft, another 2. The chain is built by stepping
     * <em>this slot's</em> rule, so a 2-per-craft slot yields a chain whose length is the firings a full
     * tool survives — self-consistent on its own.
     *
     * <p><b>Anchoring at the fullest tool.</b> A slot's declared template need not be the full tool: an
     * overload pattern is captured from real items the player inserts, so its template is frequently a
     * <em>partially used</em> tool, while the tool that will actually refill the pool is crafted brand
     * new (full). Building the chain straight from a damaged template would miss the fuller variants
     * above it and, worse, never discover the tool's own craft recipe (that recipe's output is the full
     * key, which nothing else would poll). {@link #fullestAnchor} therefore relocates the anchor to the
     * fullest same-item variant the slot accepts (craftable variant first, à la AE2's
     * {@code CraftingTreeNode.findCraftedStack}, otherwise the longest-downward-walk stock variant). That
     * makes the fullest tool the single carrier for every slot on the orbit, so discovery order stops
     * mattering and we never need to re-anchor a chain backward.
     *
     * <p><b>Merge by connectivity ("相接"), not by item identity.</b> {@code linkOwner} indexes every
     * link of every already-built chain back to that chain. When a slot's (anchored) start key is
     * already a link of an existing chain we <em>reuse</em> that chain — but only when this slot's own
     * step from that link lands on the chain's <em>next</em> link, i.e. the two share the same
     * durability-per-craft granularity and lie on one orbit. That is precisely the case where two slots
     * start at different damage levels of the same tool yet connect into one chain, so pooling their
     * stock once is sound. If the step lands elsewhere (e.g. a 2-per-craft slot meeting a 1-per-craft
     * chain), the same physical tools would be priced in two incompatible "uses" units on one pool with
     * no sound linear split, so it reports an item-local conflict. The graph is then rebuilt with that
     * item represented as concrete whole-item inputs; unrelated durability items retain their reduced
     * chains. The same conflict is reported when a fresh chain's links overlap keys already priced as
     * whole items ({@code itemUnitKeys}) or links owned by another chain.
     *
     * <p>Returns {@link ChainLookup#NONE} when this slot is not a reducible durability tool (plain
     * item, container, or a chain longer than {@link #FUZZY_CYCLE_STEPS}).
     */
    private static ChainLookup durabilityChain(IPatternDetails.IInput in,
                                               ICraftingService craftingService,
                                               ChildCraftingSimulationState snapshot,
                                               Level level,
                                               CraftGraph.Builder<AEKey> builder,
                                               Map<AEKey, DurabilityChain<AEKey>> registry,
                                               Map<AEKey, DurabilityChain<AEKey>> linkOwner,
                                               Set<AEKey> itemUnitKeys,
                                               Set<Item> conservativeDurabilityItems,
                                               GraphExportBudget exportBudget,
                                               @Nullable CraftingStockPolicy reservedStock) {
        GenericStack[] possible = in.getPossibleInputs();
        if (possible.length == 0 || !(possible[0].what() instanceof AEItemKey template)) {
            return ChainLookup.NONE;
        }
        Item item = template.getItem();
        if (conservativeDurabilityItems.contains(item)) {
            return ChainLookup.NONE;
        }
        AEItemKey full = fullestAnchor(
                in, craftingService, snapshot, level, template, item, exportBudget);
        AEKey remaining = in.getRemainingKey(full);
        // Classify the resolved craftable/stock anchor, not the declared template. AE2 permits a
        // pattern to accidentally encode a damaged output for a damageable input; in that case the
        // pristine declared template may appear unchanged while the fuzzy craftable variant starts a
        // real degradation chain. Returning before fullestAnchor would miss that pattern entirely.
        if (full.equals(remaining)) {
            return ChainLookup.NONE; // true unbreakable / non-degrading catalyst
        }
        // One degradation step under THIS slot's rule (null = consumed outright / leaves the item).
        AEKey step = remaining instanceof AEItemKey next && next.getItem() == item ? next : null;
        if (step != null && !acceptsDurabilityRemainder(in, step, level)) {
            // The recipe returns a damaged tool, but this strict pattern cannot consume it again.
            // Rebuild this item with conservative whole-item semantics instead of promising a
            // durability pool whose physical variants the CPU will reject during extraction.
            return ChainLookup.conflict(item);
        }

        // Merge index: is this slot's start key already a link of some built chain?
        DurabilityChain<AEKey> owner = linkOwner.get(full);
        if (owner != null) {
            if (step == null) {
                return ChainLookup.NONE; // plain consumption; the caller's linkOwner check declines
            }
            // "相接": stepping this slot's rule from `full` must land on the chain's next link, i.e.
            // both step at the same durability-per-craft granularity along the same orbit.
            List<AEKey> links = owner.links();
            int idx = links.indexOf(full);
            AEKey chainNext = idx >= 0 && idx + 1 < links.size() ? links.get(idx + 1) : null;
            return step.equals(chainNext)
                    ? new ChainLookup(owner, null)
                    : ChainLookup.conflict(item); // same tool link, different per-craft granularity
        }
        if (step == null) {
            return ChainLookup.NONE;
        }

        DurabilityChain<AEKey> chain = DurabilityChain.build(
                full,
                k -> {
                    exportBudget.consume();
                    return in.getRemainingKey(k) instanceof AEItemKey next
                            && next.getItem() == item
                            && acceptsDurabilityRemainder(in, next, level) ? next : null;
                },
                k -> {
                    exportBudget.consume();
                    return usableStock(snapshot, k, reservedStock);
                },
                FUZZY_CYCLE_STEPS);
        if (chain == null) {
            return ChainLookup.NONE;
        }
        for (AEKey link : chain.links()) {
            exportBudget.consume();
            if (itemUnitKeys.contains(link) || linkOwner.containsKey(link)) {
                return ChainLookup.conflict(item); // already counted under another unit system / chain
            }
        }
        registry.put(chain.carrier(), chain); // carrier == full == links[0]
        for (AEKey link : chain.links()) {
            exportBudget.consume();
            linkOwner.put(link, chain);
        }
        builder.stockExact(full, chain.exactTotalUses()); // carrier stock = aggregate uses (set once)
        return new ChainLookup(chain, null);
    }

    private static long usableStock(
            ChildCraftingSimulationState snapshot,
            AEKey key,
            @Nullable CraftingStockPolicy reservedStock) {
        long actual = Math.max(0L, snapshot.extract(key, Long.MAX_VALUE, Actionable.SIMULATE));
        if (reservedStock == null) return actual;
        if (reservedStock.groupsSecondaryVariants(key)) {
            var group = new LinkedHashMap<AEKey, Long>();
            group.put(key, actual);
            for (AEKey variant : snapshot.findFuzzyTemplates(key)) {
                PlanningCancellation.check();
                if (!key.dropSecondary().equals(variant.dropSecondary())) continue;
                long amount = Math.max(0L,
                        snapshot.extract(variant, Long.MAX_VALUE, Actionable.SIMULATE));
                group.put(variant, amount);
            }
            return Math.max(0L, Math.min(actual,
                    reservedStock.usablePreexistingStock(key, actual, Map.copyOf(group))));
        }
        return Math.max(0L, Math.min(actual, reservedStock.usablePreexistingStock(key, actual)));
    }

    /**
     * Pick the fullest (most-uses-remaining) same-item variant this slot accepts, to anchor its chain.
     *
     * <p>The relative durability of two variants is decided <em>structurally</em> — the one whose
     * downward {@code getRemainingKey} walk is longer takes more crafts to break, so it has more uses
     * left — never by reading a damage value (modded tools may not use vanilla durability at all).
     *
     * <p>A craftable variant, when present, is the absolute fullest: a freshly crafted tool is at max
     * durability, so no stock variant can beat it. So we take AE2's {@code getFuzzyCraftable} answer
     * directly when it exists (and skip the potentially expensive stock scan). Only when nothing
     * craftable is valid for the slot do we widen the search to same-item stock variants (fuzzy,
     * ignore-NBT) and the declared template, keeping the one with the longest downward walk. Any variant
     * that turns out to sit off this slot's step lattice simply isn't reached by the anchor's walk and
     * is left uncounted — an undercount, which is safe (it can only over-report missing, never
     * over-promise).
     */
    private static AEItemKey fullestAnchor(IPatternDetails.IInput in, ICraftingService craftingService,
                                           ChildCraftingSimulationState snapshot, Level level,
                                           AEItemKey template, Item item,
                                           GraphExportBudget exportBudget) {
        if (craftingService.getFuzzyCraftable(template, k -> in.isValid(k, level)) instanceof AEItemKey craftable
                && craftable.getItem() == item) {
            return craftable; // craftable == full durability == absolute fullest; no scan needed
        }
        AEItemKey anchor = template;
        long best = downwardLength(in, template, item, level, exportBudget);
        for (AEKey variant : snapshot.findFuzzyTemplates(template)) {
            exportBudget.consume();
            if (!(variant instanceof AEItemKey ik) || ik.getItem() != item || ik.equals(anchor)
                    || !in.isValid(ik, level)) {
                continue;
            }
            long len = downwardLength(in, ik, item, level, exportBudget);
            if (len > best) {
                best = len;
                anchor = ik;
            }
        }
        return anchor;
    }

    /** Number of links on {@code from}'s downward chain (uses left + 1), capped at the cyclic budget. */
    private static long downwardLength(
            IPatternDetails.IInput in,
            AEItemKey from,
            Item item,
            Level level,
            GraphExportBudget exportBudget) {
        long len = 1;
        Set<AEKey> guard = new HashSet<>();
        AEKey cur = from;
        guard.add(cur);
        while (in.getRemainingKey(cur) instanceof AEItemKey next
                && next.getItem() == item
                && acceptsDurabilityRemainder(in, next, level)
                && guard.add(next)) {
            exportBudget.consume();
            cur = next;
            if (++len > FUZZY_CYCLE_STEPS) {
                break;
            }
        }
        return len;
    }

    /**
     * Emit up to {@link #FUZZY_NONCYCLE_STEPS} {@link CraftPattern}s for the per-slot substitute options,
     * choosing the lowest rank-sum (most-available-first) combinations when the full cartesian product
     * exceeds the budget. All share the same {@code source} {@link IPatternDetails}. The planner
     * treats them as competing recipes and picks per availability. Runtime input allocation belongs
     * to the executing CPU; exported tasks retain their registered pattern identities.
     */
    private static void emitBestCombinations(
            CraftGraph.Builder<AEKey> builder,
            Set<AEKey> seen,
            Deque<AEKey> queue,
            AEKey key,
            BigInteger outputAmount,
            List<CraftOutput<AEKey>> byproducts,
            List<List<SlotChoice>> slotOptions,
            List<RequirementMode> slotRequirementModes,
            RequirementModes requirementModes,
            IPatternDetails source,
            GraphExportBudget exportBudget) {
        for (List<SlotChoice> selectedSlots
                : BoundedCombinations.bestFirst(slotOptions, (int) FUZZY_NONCYCLE_STEPS)) {
            exportBudget.consume();
            List<CraftInput<AEKey>> coreInputs = new ArrayList<>();
            for (int slot = 0; slot < selectedSlots.size(); slot++) {
                SlotChoice selected = selectedSlots.get(slot);
                RequirementMode mode = slotRequirementModes.get(slot);
                for (var input : selected.inputs()) {
                    if (!IdOnlyInputGroups.isGroup(input.key())) requirementModes.require(input.key(), mode);
                }
                coreInputs.addAll(selected.inputs());
            }
            // A container option (consume full, return empty) contributes its leftover as a byproduct of
            // THIS combination, so we copy the shared byproduct list and append per-chosen-option leftovers.
            List<CraftOutput<AEKey>> combo = byproducts;
            for (CraftInput<AEKey> opt : coreInputs) {
                if (!IdOnlyInputGroups.isGroup(opt.key()) && seen.add(opt.key())) {
                    queue.add(opt.key());
                }
                if (opt.remainder() != null) {
                    requirementModes.require(opt.remainder(), RequirementMode.STRICT);
                    if (combo == byproducts) {
                        combo = new ArrayList<>(byproducts);
                    }
                    combo.add(CraftOutput.exact(opt.remainder(), opt.exactAmount()));
                    if (seen.add(opt.remainder())) {
                        queue.add(opt.remainder());
                    }
                }
            }
            builder.pattern(new CraftPattern<>(key, outputAmount, coreInputs, combo, source));
        }
    }

    /** One concrete integer allocation of a fuzzy slot across its accepted substitutes. */
    private record SlotChoice(List<CraftInput<AEKey>> inputs) {
        private SlotChoice {
            inputs = List.copyOf(inputs);
        }
    }

    private record DeferredTagSlot(int slotIndex, List<CraftInput<AEKey>> opts, long units) {}

    /**
     * Expands a slot multiplier into bounded integer partitions across its concrete substitutes.
     * AE2 may satisfy one slot with a mixture (for example two acacia, one birch and one oak plank),
     * whereas treating every substitute as an all-or-nothing recipe incorrectly requires all units
     * to come from one key. Pure allocations are retained and mixed allocations are ranked by how
     * many firings the current network stock can immediately support.
     */
    private static List<SlotChoice> expandSlotChoices(
            List<CraftInput<AEKey>> options,
            long multiplier,
            Map<AEKey, Long> availability) {
        long units = Math.max(1, multiplier);
        if (options.size() == 1) {
            return List.of(new SlotChoice(templateInputs(options.getFirst(), units)));
        }

        int limit = (int) FUZZY_NONCYCLE_STEPS;
        List<long[]> allocations = new ArrayList<>(limit);

        // Always retain every pure route that fits the budget.
        for (int i = 0; i < options.size() && allocations.size() < limit; i++) {
            long[] counts = new long[options.size()];
            counts[i] = units;
            allocations.add(counts);
        }

        // Then add mixed partitions, best substitute first. Enumeration is capped, so even very
        // large multipliers or tags cannot make graph construction unbounded.
        enumerateMixedAllocations(options.size(), 0, units, new long[options.size()], allocations, limit);

        List<SlotChoice> choices = new ArrayList<>(allocations.size());
        for (long[] allocation : allocations) {
            List<CraftInput<AEKey>> inputs = new ArrayList<>();
            for (int i = 0; i < allocation.length; i++) {
                if (allocation[i] > 0) {
                    inputs.addAll(templateInputs(options.get(i), allocation[i]));
                }
            }
            choices.add(new SlotChoice(inputs));
        }
        choices.sort(Comparator.comparingLong(
                (SlotChoice choice) -> immediatelySupportedFirings(choice, availability)).reversed());
        return choices;
    }

    private static void enumerateMixedAllocations(
            int optionCount,
            int index,
            long remaining,
            long[] counts,
            List<long[]> out,
            int limit) {
        if (out.size() >= limit) {
            return;
        }
        if (index == optionCount - 1) {
            counts[index] = remaining;
            int nonZero = 0;
            for (long count : counts) {
                if (count > 0) nonZero++;
            }
            if (nonZero > 1) {
                out.add(Arrays.copyOf(counts, counts.length));
            }
            return;
        }
        for (long count = remaining; count >= 0 && out.size() < limit; count--) {
            counts[index] = count;
            enumerateMixedAllocations(optionCount, index + 1, remaining - count, counts, out, limit);
            if (count == 0) break; // avoid long underflow
        }
        counts[index] = 0;
    }

    private static List<CraftInput<AEKey>> templateInputs(CraftInput<AEKey> template, long units) {
        if (template.returned() && template.reusableStockSource() == null && template.amount() > 1) {
            var consumed = CraftInput.of(template.key(), template.amount() - 1);
            return List.of(CraftInput.returned(template.key(), units), consumed.scaled(units));
        }
        return List.of(units == 1 && template.amount() <= Sat.SAT ? template : template.scaled(units));
    }

    private static long immediatelySupportedFirings(
            SlotChoice choice,
            Map<AEKey, Long> availability) {
        long supported = Sat.SAT;
        for (CraftInput<AEKey> input : choice.inputs()) {
            supported = Math.min(supported,
                    input.firingsFrom(availability.getOrDefault(input.key(), 0L)));
        }
        return supported;
    }

    private static CraftingPlan toAe2Plan(AEKey output, long amount, CraftPlan<AEKey> plan,
                                          boolean multiplePaths, boolean simulation,
                                          Map<AEKey, DurabilityChain<AEKey>> durability,
                                          long bytes, Set<AEKey> emittable,
                                          ChildCraftingSimulationState snapshot,
                                          @Nullable CraftingStockPolicy reservedStock) {
        // Several CraftPatterns may share one IPatternDetails (fuzzy combos / multi-output nodes), so
        // accumulate firing counts per real pattern.
        Map<IPatternDetails, Long> patternTimes = new HashMap<>();
        for (Map.Entry<CraftPattern<AEKey>, Long> e : plan.firings().entrySet()) {
            PlanningCancellation.check();
            patternTimes.merge((IPatternDetails) e.getKey().source(), e.getValue(), Sat::add);
        }

        KeyCounter usedItems = new KeyCounter();
        KeyCounter emittedItems = new KeyCounter();
        for (Map.Entry<AEKey, Long> e : plan.usedStock().entrySet()) {
            PlanningCancellation.check();
            if (emittable.contains(e.getKey())) {
                long fromStock = Math.min(e.getValue(), usableStock(snapshot, e.getKey(), reservedStock));
                if (fromStock > 0) usedItems.add(e.getKey(), fromStock);
                long fromEmitter = e.getValue() - fromStock;
                if (fromEmitter > 0) emittedItems.add(e.getKey(), fromEmitter);
                continue;
            }
            DurabilityChain<AEKey> chain = durability.get(e.getKey());
            if (chain == null) {
                usedItems.add(e.getKey(), e.getValue());
            } else {
                // tokens drawn from stock -> real tools, most-degraded first
                chain.chargeFromStock(e.getValue(), usedItems::add);
            }
        }

        KeyCounter missingItems = new KeyCounter();
        for (Map.Entry<AEKey, Long> e : plan.missing().entrySet()) {
            PlanningCancellation.check();
            if (emittable.contains(e.getKey())) {
                emittedItems.add(e.getKey(), e.getValue()); // emitter supplies the shortfall on demand
                continue;
            }
            DurabilityChain<AEKey> chain = durability.get(e.getKey());
            if (chain == null) {
                // CraftPlan.missing contains only the concrete route retained by the planner. A key
                // accepted by a fuzzy slot must therefore remain visible even when another accepted
                // candidate happens to be produced by some fired pattern. Suppressing the whole slot
                // here could otherwise export simulation=true with an empty missingItems counter.
                missingItems.add(LateBoundOutputKey.physical(e.getKey()), e.getValue());
            } else {
                // Missing uses become full tools to craft/supply: ceil(uses / n).
                missingItems.add(chain.carrier(), Sat.ceilDiv(e.getValue(), chain.n()));
            }
        }

        var result = new CraftingPlan(
                new GenericStack(output, amount),
                bytes,
                simulation,
                multiplePaths,
                usedItems,
                emittedItems,
                missingItems,
                patternTimes);
        return result;
    }

    private static void chargeAvailableFuzzyStock(
            Map<IPatternDetails, Long> patternTimes,
            KeyCounter usedItems,
            ChildCraftingSimulationState snapshot,
            @Nullable CraftingStockPolicy reservedStock,
            Level level, @Nullable Map<IPatternDetails, BitSet> forcedInputs) {
        for (var sourceEntry : patternTimes.entrySet()) {
            PlanningCancellation.check();
            long times = sourceEntry.getValue();
            var slots = sourceEntry.getKey().getInputs();
            var forced = forcedInputs == null ? null : forcedInputs.get(sourceEntry.getKey());
            for (int i = 0; i < slots.length; i++) {
                // A mandatory first choice may itself be crafted. Padding this slot
                // with a stocked alternative would withdraw an unusable extra item.
                if (forced != null && forced.get(i)) continue;
                var slot = slots[i];
                GenericStack[] possible = slot.getPossibleInputs();
                if (possible.length <= 1) continue;
                // Stock-first padding is only meaningful for ordinary consumable slots. Tool uses
                // and returned seeds have already been translated to physical items above. Charging
                // them once per firing again can reserve many tools that one chain already covers.
                boolean returnsItem = false;
                for (GenericStack option : possible) {
                    if (slot.getRemainingKey(option.what()) != null) {
                        returnsItem = true;
                        break;
                    }
                }
                if (returnsItem) continue;
                long remainingUnits = Sat.mul(times, Math.max(1, slot.getMultiplier()));
                for (GenericStack option : possible) {
                    long unitAmount = Math.max(1, option.amount());
                    long used = usedItems.get(option.what());
                    if (used > 0 && slot.isValid(option.what(), level)) {
                        remainingUnits = Math.max(0, remainingUnits - used / unitAmount);
                    }
                }
                for (GenericStack option : possible) {
                    if (remainingUnits <= 0) break;
                    long unitAmount = Math.max(1, option.amount());
                    long alreadyUsed = usedItems.get(option.what());
                    long availableStock = usableStock(snapshot, option.what(), reservedStock);
                    long unusedStock = Math.max(0, availableStock - alreadyUsed);
                    long extraUnits = Math.min(remainingUnits, unusedStock / unitAmount);
                    if (extraUnits > 0 && slot.isValid(option.what(), level)) {
                        usedItems.add(option.what(), Sat.mul(extraUnits, unitAmount));
                        remainingUnits -= extraUnits;
                    }
                }
            }
        }
    }

    /**
     * Reproduces AE2's byte total: {@code addStackBytes} per requested node
     * ({@code items / amountPerByte * 8}), plus one byte per pattern firing, one byte per returned
     * container firing, and {@code 8 * nodeCount}.
     */
    private static long computeBytes(CraftPlan<AEKey> plan,
                                     Map<AEKey, DurabilityChain<AEKey>> durability,
                                     Map<AEKey, Set<IPatternDetails>> patternSources,
                                     boolean hasAlternativeSources,
                                     boolean hasFuzzyInputs) {
        return computeBytes(plan, plan.grossDemand(), 0, durability, patternSources, hasAlternativeSources,
                hasFuzzyInputs ? FuzzyNodes.LEGACY : FuzzyNodes.NONE);
    }

    private static long computeBytes(CraftPlan<AEKey> plan,
                                     Map<AEKey, Long> grossDemand,
                                     long containerDelta,
                                     Map<AEKey, DurabilityChain<AEKey>> durability,
                                     Map<AEKey, Set<IPatternDetails>> patternSources,
                                     boolean hasAlternativeSources,
                                     FuzzyNodes fuzzyNodes) {
        double bytes = 0;
        for (Map.Entry<AEKey, Long> e : grossDemand.entrySet()) {
            PlanningCancellation.check();
            int amountPerByte = Math.max(1, e.getKey().getType().getAmountPerByte());
            // AE2 charges a node request for every requested input unit. A durability carrier is
            // represented in use-units in the graph, which is exactly the number of requests made by
            // the parent process; do not collapse it to the number of physical tools crafted here.
            bytes += (double) e.getValue() / amountPerByte * 8.0;
        }
        for (long times : plan.firings().values()) {
            bytes += times;
        }
        for (Map.Entry<CraftPattern<AEKey>, Long> entry : plan.firings().entrySet()) {
            PlanningCancellation.check();
            long times = entry.getValue();
            for (CraftInput<AEKey> input : entry.getKey().inputs()) {
                if (input.returned() || input.remainder() != null || durability.containsKey(input.key())) {
                    bytes += (double) Sat.mul(times, input.amount());
                }
            }
        }
        // The same provider pattern can resolve to a different number of returning
        // inputs after native extraction. Keep its original firing count.
        bytes += containerDelta;
        long nodeCount = grossDemand.size();
        if (fuzzyNodes != FuzzyNodes.NONE) {
            nodeCount -= fuzzyNodeReduction(plan, grossDemand, fuzzyNodes);
        }
        if (hasAlternativeSources) {
            nodeCount = Sat.add(nodeCount, unusedAlternativeNodeCount(plan, patternSources));
        }
        bytes += 8.0 * Math.max(0, nodeCount);
        return (long) Math.ceil(bytes);
    }

    /**
     * AE2 creates every sibling {@code CraftingTreeProcess} when a craftable node is expanded, so the
     * input nodes of an unused alternative still occupy eight bytes each. The compact planner keeps
     * only demanded keys in {@code grossDemand}; restore those sibling nodes without defeating AE2's
     * lazy behavior for nodes satisfied entirely from stock (which have no selected source at all).
     */
    private static long unusedAlternativeNodeCount(
            CraftPlan<AEKey> plan,
            Map<AEKey, Set<IPatternDetails>> patternSources) {
        Map<AEKey, Set<IPatternDetails>> selectedByOutput = new HashMap<>();
        for (Map.Entry<CraftPattern<AEKey>, Long> entry : plan.firings().entrySet()) {
            if (entry.getValue() <= 0) continue;
            CraftPattern<AEKey> pattern = entry.getKey();
            if (!patternSources.containsKey(pattern.output())) continue;
            selectedByOutput.computeIfAbsent(pattern.output(),
                    ignored -> java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()))
                    .add((IPatternDetails) pattern.source());
        }

        long extra = 0;
        for (Map.Entry<AEKey, Set<IPatternDetails>> entry : selectedByOutput.entrySet()) {
            PlanningCancellation.check();
            Set<IPatternDetails> selected = entry.getValue();
            for (IPatternDetails source : patternSources.getOrDefault(entry.getKey(), Set.of())) {
                if (!selected.contains(source)) {
                    extra = Sat.add(extra, source.getInputs().length);
                }
            }
        }
        return extra;
    }

    private enum FuzzyNodes { NONE, LEGACY, PER_SLOT }

    /**
     * V2 and CP-SAT collapse alternatives independently in each slot. V3 charges one node per
     * flexible slot and keeps any physical node also required by a strict sibling.
     */
    private static long fuzzyNodeReduction(CraftPlan<AEKey> plan, Map<AEKey, Long> grossDemand, FuzzyNodes mode) {
        Set<IPatternDetails> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<AEKey> union = mode == FuzzyNodes.PER_SLOT ? new HashSet<>() : null;
        Set<AEKey> strict = mode == FuzzyNodes.PER_SLOT ? new HashSet<>() : null;
        long reduction = 0;
        for (CraftPattern<AEKey> pattern : plan.firings().keySet()) {
            PlanningCancellation.check();
            IPatternDetails source = (IPatternDetails) pattern.source();
            if (!visited.add(source)) continue;
            for (IPatternDetails.IInput slot : source.getInputs()) {
                GenericStack[] options = slot.getPossibleInputs();
                if (options.length < 2) {
                    if (strict != null && options.length == 1) strict.add(options[0].what());
                    continue;
                }
                var members = union != null ? union : new HashSet<AEKey>();
                boolean present = false;
                for (GenericStack option : options) {
                    if (!grossDemand.containsKey(option.what())) continue;
                    members.add(option.what());
                    present = true;
                }
                if (present) reduction += union == null ? members.size() - 1L : -1L;
            }
        }
        if (union != null) {
            union.removeAll(strict);
            reduction += union.size();
        }
        return reduction;
    }
}
