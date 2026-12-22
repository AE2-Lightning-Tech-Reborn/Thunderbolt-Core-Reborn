package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV2.AllocationOrder.DEFAULT;
import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV2.AllocationOrder.STOCK_FIRST;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The default solver shares one admission scan, stock snapshot and work budget across
 * quantity probes. Reduced optimization regions also use this budget.
 */
final class CraftPlannerV3 {
    static final int FIXED_PROBE_WORK = 4_096;
    private static final int MAX_COST_AMOUNT = 32_768;
    private static final int MAX_COST_WORK = 65_536;
    private static final int MAX_DUAL_ALLOCATION_WORK = 65_536;
    private static final long LARGE_CANDIDATE_NANOS = 2 * FeasibleConsumptionOptimizer.PRIMARY_MAX_NANOS;
    private static final int WIDE_ASSEMBLY_INPUTS = 16;

    enum Status { FEASIBLE, PROVEN_INFEASIBLE, UNRESOLVED }
    enum Path {
        SKIPPED, REUSED, STOCK, DAG, FRONTIER, UNIT_FLOW, CAPACITY, PRESOLVED, MATERIAL_BALANCE, INTEGER_SEARCH, BULK, BULK_CANDIDATE,
        RING, RETURNED_MEMBER, JOINED_SUPPLY, COVER, QUANTITY, SMALL_SEARCH,
        TAG_REPAIR, PRICED, REGION, JOINT_OUTPUT, PRODUCIBILITY_ORIENTATION, CYCLE_ORIENTATION,
        FIXED, RANKED, BATCH, REDUCED, OPTIMIZED, SUPPLY, CUTOFF
    }

    record Result<K>(PlanningResult<K> planning, Path path, Status status, int searchWork, Set<Path> attempts) {}

    /** A local ceiling over the calculation-wide counter. A refused slice never consumes the reserve. */
    static final class Budget {
        private final CraftPlannerV2.SharedCounterBudget shared;
        private final Budget parent;
        private final int limit;
        int used;
        boolean refused;

        Budget(int limit) {
            this(new CraftPlannerV2.SharedCounterBudget(limit), limit);
        }

        Budget(CraftPlannerV2.SharedCounterBudget shared, int limit) {
            this.shared = shared;
            this.parent = null;
            this.limit = limit;
        }

        private Budget(Budget parent, int limit) {
            this.shared = parent.shared;
            this.parent = parent;
            this.limit = limit;
        }

        int remaining() { return Math.min(limit - used, shared.remaining); }

        Budget slice(int work) { return new Budget(this, Math.min(Math.max(0, work), remaining())); }

        boolean spend() { return spend(1); }

        boolean spend(int work) {
            int charge = Math.max(1, work);
            boolean accepted = charge <= limit - used
                    && (parent == null ? shared.tryConsume(charge) : parent.spend(charge));
            if (!accepted) {
                refused = true;
                return false;
            }
            used += charge;
            return true;
        }
    }

    static final class Session<K> {
        // No stock-dependent plan may escape its graph, target and calculation thread.
        private CraftPlannerV2.PlanningSession<K> cache;
        private CraftPlannerV2.PlanningSession.Admission<K> admission;
        private final int limit;
        private V3MaterialSearch<K> search;
        private boolean inspected;
        private V3CompactProjection<K> compact;
        private boolean compactInspected;
        private V3StockPruning.Projection<K> stockPruning;
        private boolean stockPruningInspected;
        private boolean scanned;
        private Map<K, List<CraftPattern<K>>> frontier;
        private boolean triedCeilingRoutes;
        private boolean triedFrontierQuantity;
        private int frontierWork;
        private V3SupplyProjection.Index<K> frontierSupply;
        private V3Replenishment.Limits supplyLimits;
        private long requested;
        private boolean triedQuantity;
        private long plannedAmount;
        private long maximum;
        private long upper = Long.MAX_VALUE;
        private CraftPlan<K> planned;
        private long lastDagAmount;
        private CraftPlan<K> lastDagPlan;

        /** The game adapter consumes the plan directly. A DAG needs neither search budgets nor diagnostics. */
        CraftPlan<K> gamePlan(CraftGraph<K> graph, K target, long amount) {
            var dag = gameDag(graph, target);
            if (lastDagPlan != null && amount == lastDagAmount) return lastDagPlan;
            if (dag == null || !graph.seedOnlyKeys().isEmpty()) return gameAlternatives(graph, target, amount);
            var plan = OrdinaryDagPlanner.tryPlan(graph, target, amount, dag);
            if (plan == null) return new Request<>(graph, target, amount, this).plan();
            lastDagAmount = amount;
            lastDagPlan = plan;
            return plan;
        }

        private PrimaryInputIndex.DeterministicOrdinaryDag<K> gameDag(CraftGraph<K> graph, K target) {
            if (cache != null) {
                cache.reachableWork(graph, target);
                return cache.ordinaryDag();
            }
            if (admission == null) admission = new CraftPlannerV2.PlanningSession.Admission<>(graph, target);
            else admission.check(graph, target);
            return admission.scan.deterministicOrdinaryDag();
        }

        private CraftPlan<K> gameAlternatives(CraftGraph<K> graph, K target, long amount) {
            int patterns = cache == null ? admission.scan.patternCount() : cache.scannedPatterns();
            if (patterns > 0 && graph.ordinaryStock(target) == 0
                    && graph.seedOnlyKeys().isEmpty() && !graph.hasHostFeedbackSeeds()) {
                var direct = V3StockInputs.tryPlan(graph, target, amount);
                if (direct != null) return direct;
            }
            return new Request<>(graph, target, amount, this).plan();
        }

        void preparePartial(long amount) {
            if (requested != 0 && requested != amount) throw new IllegalArgumentException("request changed");
            requested = amount;
        }

        boolean allowsPartial() {
            return requested > 0;
        }

        long certifiedAmountBelow(long amount) {
            return requested == amount && plannedAmount < amount ? plannedAmount : 0L;
        }

        long maximumBelow(long amount) {
            return maximum == plannedAmount ? certifiedAmountBelow(amount) : 0;
        }

        void remember(long amount, CraftPlan<K> witness) {
            if (amount <= plannedAmount || !witness.feasible() || !witness.missing().isEmpty()
                    || !witness.usedReusableStock().isEmpty()) return;
            planned = new CraftPlan<>(true, true, Map.copyOf(witness.firings()), Map.copyOf(witness.usedStock()),
                    Map.of(), Map.of(), Map.copyOf(witness.grossDemand()), witness.itemsProcessed(),
                    witness.budgetExhausted());
            plannedAmount = amount;
        }

        Session() { this(CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET); }

        Session(int limit) {
            this.limit = Math.max(1, Math.min(limit, CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET));
        }

        private CraftPlannerV2.PlanningSession<K> searchCache(CraftGraph<K> graph, K target) {
            if (cache == null) {
                if (admission != null) admission.check(graph, target);
                cache = admission == null ? new CraftPlannerV2.PlanningSession<>()
                        : new CraftPlannerV2.PlanningSession<>(admission);
                admission = null;
                cache.refineMissing = false;
                cache.optimizeFeasible = false;
            }
            return cache;
        }
    }

    private CraftPlannerV3() {}

    static boolean enabled() {
        return Boolean.parseBoolean(System.getProperty("thunderbolt.experimentalPlannerV3", "true"));
    }

    static <K> CraftPlan<K> plan(CraftGraph<K> graph, K target, long amount) {
        return solve(graph, target, amount).planning().plan();
    }

    static <K> Result<K> solve(CraftGraph<K> graph, K target, long amount) {
        return solve(graph, target, amount, new Session<>());
    }

    static <K> Result<K> solve(CraftGraph<K> graph, K target, long amount, Session<K> session) {
        return new Request<>(graph, target, amount, session).solve();
    }

    private static final class Request<K> {
        private final long start = System.nanoTime();
        private final CraftGraph<K> graph;
        private final K target;
        private final long amount;
        private final Session<K> session;
        private final CraftPlannerV2.PlanningSession<K> cache;
        private final CraftPlannerV2.SharedCounterBudget shared;
        private final EnumSet<Path> attempts = EnumSet.noneOf(Path.class);
        private final int work, allowance, fallback;
        private final boolean reused;
        private CraftPlan<K> best;
        private CraftPlan<K> priced;
        private CraftPlan<K> supplyAlternative;
        private List<CraftPattern<K>> quantitySupport = List.of();
        private Path supplyPath;
        // Use small fixed allocations for cost probes. Supplied stock projections
        // always use a separate session and the full regional search.
        private boolean preferFixedRegions;
        private CraftPlan<K> preview;
        private CraftPlan<K> attemptedAllocation;
        private CraftPlan<K> baseline;
        private ConservativeReplenishment<K> policy;
        private CraftPlan<K> cyclicSeed;
        private Path path = Path.SKIPPED;
        private Status status = Status.UNRESOLVED;
        private PlanningDiagnostics allocation;
        private InfeasibilityCertificate.AssemblyBound<K> assemblyBound;
        private boolean checkedReachability;
        private boolean checkedBlockedSupply;
        private boolean triedPotential;
        private boolean checkedRingAssembly;
        private boolean rankedFullGraph;
        private boolean triedIndexedSupply;
        private CraftPlan<K> projectedPreview;
        private int quantityReserve;
        private CraftPlan<K> reroutedPreview;
        private boolean cutoff;
        private int probes, improvements;
        private V3Replenishment<K> supply;
        private V3SupplyBounds<K> reversible;
        private V3CycleSupply<K> cycleSupply;
        private int probeLimit = FeasibleConsumptionOptimizer.MAX_V3_PROBES;
        private int regionCostRemaining = 32_768;
        private long optimizationNanos;

        Request(CraftGraph<K> graph, K target, long amount, Session<K> session) {
            this.graph = graph;
            this.target = target;
            this.amount = amount;
            this.session = session;
            cache = session.searchCache(graph, target);
            work = cache.reachableWork(graph, target);
            fallback = CraftPlannerV2.fallbackWorkBudget(work);
            cache.bind(graph, target, session.limit, fallback, fallback);
            shared = cache.searchWorkBudget;
            allowance = probeAllowance();
            reused = session.scanned;
            session.scanned = true;
        }

        // A failed high bit must leave room for intermediate quantities. Group
        // the remaining bit positions in powers of two (1, 2–3, 4–7, ...). A
        // cheap probe leaves its unused share for the next one. Compact and
        // frontier graphs already schedule their own quantity searches.
        private int probeAllowance() {
            if (session.requested <= amount || amount <= 0 || work <= V3MaterialSearch.MAX_GRAPH_WORK
                    || work > CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK) return shared.remaining;
            return quantityAllowance(1 + Long.numberOfTrailingZeros(amount));
        }

        private int quantityAllowance(int bits) {
            return shared.remaining / (Integer.SIZE - Integer.numberOfLeadingZeros(bits));
        }

        CraftPlan<K> plan() {
            return allowance == shared.remaining ? search() : shared.withLimit(allowance, this::search);
        }

        private CraftPlan<K> search() {
            // The constructor has validated graph identity, target, thread and cancellation.
            // A repeated probe for an already certified amount needs no additional search.
            if (session.planned != null && amount == session.plannedAmount) {
                path = Path.REUSED;
                attempts.add(path);
                best = session.planned;
                return finish();
            }
            if (amount <= 0) {
                best = new CraftPlan<>(true, true, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, false);
                return finish();
            }
            // Only ordinary, policy-visible inventory counts. In AE2 the graph already
            // hides existing output stock. A seed reserved for feedback cannot fill an order.
            if (amount < Sat.SAT && graph.ordinaryStock(target) >= amount) {
                path = Path.STOCK;
                attempts.add(path);
                best = replay(graph, Map.of(), target, amount);
                return finish();
            }
            if (work > CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK) return largeGraph();
            if (cache.ordinaryDag() != null && amount < Sat.SAT) {
                attempts.add(Path.DAG);
                var dag = cache.ordinaryDag();
                best = OrdinaryDagPlanner.tryPlan(graph, target, amount, dag);
                if (best != null) {
                    path = Path.DAG;
                    // Entry scanning excludes alternative producers, tag and execution
                    // slots, feedback byproducts and cycles. Each ceil-rounded batch is
                    // mandatory after using all local stock. The exact sweep returns null
                    // on saturation, so a remaining raw deficit proves infeasibility.
                    if (!best.feasible() && !best.missing().isEmpty() && !dag.hasSimpleCatalysts()
                            && graph.seedOnlyKeys().isEmpty() && !graph.hasHostFeedbackSeeds())
                        status = Status.PROVEN_INFEASIBLE;
                    return finish();
                }
            }
            boolean ordinary = ordinary();
            if (ordinary && session.requested == 0 && work > MAX_DUAL_ALLOCATION_WORK
                    && V3LargeFrontier.admits(graph, target, amount) && mandatoryLimit() < amount) {
                attempts.add(Path.FRONTIER);
                var candidate = V3LargeFrontier.planOrPreview(graph, target, amount,
                        new Budget(shared, shared.remaining / 2), ignored -> null);
                accept(Path.FRONTIER, candidate);
                if (best != null) return finish();
                // An intermediate may itself be craftable. Keep the full preview search.
                return provenShortage(leafPreview(candidate) ? candidate : null);
            }
            if (ordinary && session.requested == 0 && shortageBeforeSearch()) {
                if (assemblyBound != null) return provenShortage(previewAtBound());
                prepareReversibleBounds();
                return provenShortage(null);
            }
            // A proven shortage needs no binding search. A stateful alternative
            // elsewhere in the closure does not invalidate an ordinary bundle.
            if (graph.hasTagConversions() && graph.hasByproducts()) prepareReturnedSupply();
            CraftPlan<K> pricedAlternative = null;
            if (ordinary && !graph.hasByproducts() && graph.hasTagConversions()
                    && work > V3MaterialSearch.MAX_GRAPH_WORK && shared.remaining >= work / 2) {
                // A full-closure proof leaves only the replenishment preview to compute.
                // Quantity probes still need the shared budget for their smaller witnesses.
                if (session.requested == 0 && work <= FeasibleConsumptionOptimizer.PRIMARY_MAX_REGION_WORK
                        && shared.remaining >= 2 * work && shared.tryConsume(work)) {
                    attempts.add(Path.CAPACITY);
                    if (InfeasibilityCertificate.proveIndexedShortage(graph, target, amount, null,
                            cache.ensurePrimaryInputIndex())) {
                        status = Status.PROVEN_INFEASIBLE;
                        path = Path.CAPACITY;
                        attempts.add(Path.FIXED);
                        var fixed = CraftPlannerV2.allocateFixed(cache, amount, shared.remaining, DEFAULT, true, null, null);
                        best = fixed.plan();
                        allocation = fixed.diagnostics();
                        cutoff = best.budgetExhausted();
                        return finish();
                    }
                }
                attempts.add(Path.PRICED);
                var priced = V3PricedRoutes.tryPlan(graph, cache.ensurePrimaryInputIndex(), amount,
                        new Budget(shared, shared.remaining / 2));
                if (priced != null) {
                    if (!priced.compareWithPortfolio()) {
                        accept(Path.PRICED, priced.plan());
                        return finish();
                    }
                    pricedAlternative = priced.plan();
                }
            }
            if (ordinary && !graph.hasTagConversions() && work <= V3MaterialSearch.MAX_GRAPH_WORK
                    && cache.scannedPatterns() >= 64 && shared.remaining >= 16 * work
                    && UnitBatchDagRecovery.admits(graph, target, amount, work) && materialSearch() != null) {
                attempts.add(Path.PRICED);
                var candidate = session.search.priceBatches(amount, new Budget(shared, 8 * work));
                if (candidate != null) {
                    best = candidate.plan();
                    path = candidate.path();
                    status = candidate.status();
                    attempts.add(path);
                    return finish();
                }
            }
            if (ordinary && graph.hasTagConversions() && work <= V3MaterialSearch.MAX_GRAPH_WORK
                    && shared.remaining >= 1_024) {
                var budget = new Budget(shared, Math.min(16_384, shared.remaining / 4));
                var bindings = V3TagAllocation.tryPlan(graph, target, amount, cache.ensurePrimaryInputIndex(), budget);
                if (bindings != null) {
                    attempts.add(Path.TAG_REPAIR);
                    path = bindings.path();
                    status = bindings.status();
                    best = bindings.plan();
                    if (best != null) return finish();
                } else if (session.requested > 0 && amount < session.plannedAmount && !graph.hasByproducts()) {
                    best = V3TagAllocation.reduce(graph, target, amount, session.planned, work, budget);
                    if (best != null) {
                        path = Path.TAG_REPAIR;
                        attempts.add(path);
                        return finish();
                    }
                }
            }
            if (ordinary && best == null && prepareReversibleBounds() && shared.tryConsume(work)) {
                attempts.add(Path.MATERIAL_BALANCE);
                if (reversible.impossible(Map.of())) {
                    if (session.requested == 0) return provenShortage(null);
                } else {
                    accept(Path.MATERIAL_BALANCE, reversible.replayMinimum(graph, target, amount));
                    if (best != null) return finish();
                }
            }
            if (ordinary && status != Status.PROVEN_INFEASIBLE && canPriceWideClosure()
                    && (session.requested == 0 || session.requested == amount)) {
                if (session.requested != amount || !tryJointMaximum()) priceWideClosure();
                // A failed wide balance can leave very little work for a
                // smaller order. Keep the ordinary missing-items preview,
                // but spend the remaining search on the quantity walk.
                if (session.requested == amount && supplyPath == Path.MATERIAL_BALANCE
                        && supplyAlternative == null && best == null && priced == null
                        && (cache.hasInputFreeProducer ? shared.remaining < 3L * work
                                : attempts.contains(Path.JOINED_SUPPLY))) {
                    if (recoverPartialSupply()) return finish();
                    return shared.withLimit(0, this::quantityPreview);
                }
            }
            // A short primary policy can still miss a cheaper route through a cycle.
            // Retain the ranked alternative unless there is little to gain or the
            // priced plan already exposes a wide choice of stocked intermediates.
            boolean usePrice = best == null && priced != null && !partialAssemblyStock();
            if (usePrice && V3CostSearch.startWithPrice(graph, priced, work)) {
                accept(Path.PRICED, priced);
                preferFixedRegions = true;
            }
            if (ordinary && status != Status.PROVEN_INFEASIBLE) tryRankedOrientation();
            if (usePrice && best == null) accept(Path.PRICED, priced);
            // A wide joint graph can spend the whole request budget pricing an
            // infeasible top amount before its quantity projection gets a turn.
            // In CRAFT_LESS mode, reserve the bounded projection first so its
            // independently replayed lower quantity remains reusable by probes.
            if (best == null && ordinary && session.requested == amount && !session.triedQuantity
                    && graph.hasByproducts() && !V3BulkMix.admitsJoint(cache.ensurePrimaryInputIndex())
                    && shared.remaining >= 131_072) {
                if (tryQuantity(ordinary)) {
                    if (best != null && best.feasible()) optimizeRequestedAmount();
                    return finish();
                }
            }
            var terminal = ordinary && shared.remaining > 0 && status != Status.PROVEN_INFEASIBLE
                    ? searchOrdinary() : null;
            if (terminal != null && terminal.status() == BatchOptimizationResult.Status.COMPLETE
                    && best != null) return finish();
            // Wide groups can require an integer split across several overlapping tags.
            // A direct order still needs the full amount, including its fixed non-tag slots.
            if (ordinary && best == null && session.requested == 0 && graph.hasTagConversions()
                    && status != Status.PROVEN_INFEASIBLE
                    && work <= V3MaterialSearch.MAX_GRAPH_WORK && shared.remaining >= 16_384
                    && !V3BulkMix.admitsJoint(cache.ensurePrimaryInputIndex())) {
                if (recoverExactQuantity()) return finish();
            }
            // Keep private pools, ordered seeds and the replenishment preview on the fixed allocator.
            if (best == null && preview == null) allocate();
            if (terminal != null) accept(Path.BATCH, terminal.plan());
            if (!ordinary && best == null && graph.hasByproducts() && work <= V3MaterialSearch.MAX_GRAPH_WORK
                    && shared.remaining >= 8_192 && amount < Sat.SAT) recoverConsumables();
            if (best == null) finishPreview(ordinary);
            if (ordinary && best.feasible() && (session.requested == 0 || session.requested == amount)
                    && shared.remaining > 0) optimizeRequestedAmount();
            if (pricedAlternative != null) {
                if (!best.feasible()) best = null;
                accept(Path.PRICED, pricedAlternative);
            }
            // The cost search can run out on a tight but feasible order. A gap model
            // may be easier. Retry once, after preserving the normal shortage preview.
            if (ordinary && !best.feasible() && session.requested == 0 && !attempts.contains(Path.QUANTITY)
                    && status != Status.PROVEN_INFEASIBLE && (cutoff || graph.hasByproducts())
                    && work <= V3MaterialSearch.MAX_GRAPH_WORK && shared.remaining >= 16_384) {
                recoverExactQuantity();
            }
            return finish();
        }

        // Reuse the uncut fractional routes only on the first failed full-size
        // probe. Protect at least half the remaining work for smaller probes.
        private boolean recoverPartialSupply() {
            if (quantitySupport.isEmpty() || status != Status.UNRESOLVED) return false;
            var budget = new Budget(shared, shared.remaining / 2);
            var batch = V3StockSupport.partial(graph, target, amount, quantitySupport, budget.slice(work), budget);
            if (batch == null) return false;
            if (batch.amount() < amount) {
                session.remember(batch.amount(), batch.plan());
                return false;
            }
            accept(Path.QUANTITY, batch.plan());
            return best != null;
        }

        private CraftPlan<K> quantityPreview() {
            if (preview == null) allocate();
            if (best == null) best = preview;
            cutoff |= best.budgetExhausted();
            return finish();
        }

        private CraftPlan<K> provenShortage(CraftPlan<K> verifiedPreview) {
            path = Path.CAPACITY;
            attempts.add(path);
            status = Status.PROVEN_INFEASIBLE;
            if (verifiedPreview != null) best = verifiedPreview;
            else allocate();
            if (best == null && cycleSupply != null && cycleSupply.sharedShortage() && preview != null
                    && !preview.missing().isEmpty() && !preview.firings().isEmpty()) {
                // A smaller virtual tag refill may create a physical return path through
                // one of its members. Keep the direct cut only after checking both views.
                var budget = new Budget(shared, Math.min(shared.remaining / 2, 16_384));
                var cut = V3TagPreview.shorten(graph, target, amount, preview,
                        cache.ensurePrimaryInputIndex().keys, budget, true);
                if (V3TagPreview.safeBindings(graph, target, amount, cut.firings(), cut.missing(), budget)
                        && replay(graph.withAdditionalOrdinaryStock(cut.missing()), cut.firings(), target, amount) != null)
                    best = cut;
            }
            if (best == null) finishPreview(true);
            return finish();
        }

        private CraftPlan<K> previewAtBound() {
            var extra = Map.of(assemblyBound.raw(), assemblyBound.minimum());
            var funded = graph.withAdditionalOrdinaryStock(extra);
            var index = cache.ensurePrimaryInputIndex();
            var slice = new Budget(shared, shared.remaining / 4);
            var ring = ConservativeRingSearch.candidateAssembly(funded, index, target, amount);
            CraftPlan<K> plan = null;
            if (ring != null) {
                attempts.add(Path.RING);
                plan = ConservativeRingSearch.tryPlan(funded, index, ring, amount, slice::spend);
            } else {
                if (JointProductExactCoverRecovery.hasBoundedFootprint(funded, target, amount)) {
                    attempts.add(Path.COVER);
                    plan = JointProductExactCoverRecovery.tryBoundedCover(funded, target, amount, slice::spend);
                }
                if (plan == null && !slice.refused) {
                    attempts.add(Path.JOINT_OUTPUT);
                    plan = V3RoutePolicy.tryPlan(funded, target, amount, slice);
                }
            }
            if (plan == null) return null;
            var shortage = MissingRefinement.suppliedPlan(graph, plan, extra, plan);
            return shortage.feasible() ? null : shortage;
        }

        private boolean shortageBeforeSearch() {
            boolean compact = work <= V3MaterialSearch.MAX_GRAPH_WORK;
            // With no stock the first firing must be input-free. Admission already
            // checked every primary producer, including the large-index continuation.
            if (graph.hasSameOrdinaryStock(Map.of()))
                return (graph.hasByproducts() || compact) && !cache.hasInputFreeProducer;
            if (!graph.hasTagConversions()) {
                var roots = graph.patternsFor(target);
                if (work > V3Replenishment.MAX_WORK || shared.remaining < 8L * work || roots.size() != 1)
                    return false;
                // Wide assemblies can spend the whole budget orienting a provably short order.
                if (!graph.hasByproducts()) {
                    if (roots.getFirst().inputs().size() < WIDE_ASSEMBLY_INPUTS || !shared.tryConsume(2 * work))
                        return false;
                    var index = cache.ensurePrimaryInputIndex();
                    for (K key : index.keys) {
                        PlanningCancellation.check();
                        for (var route : graph.patternsFor(key)) if (!V3StockSupport.ordinary(route)) return false;
                    }
                    return InfeasibilityCertificate.proveIndexedShortage(graph, target, amount, null, index);
                }
                // Large single-batch covers already have a one-pass bound in joint().
                if (!compact && singleBatchTarget()) return false;
                assemblyBound = V3SupplyPotential.assemblyBound(graph, target, amount,
                        new Budget(shared, Math.min(8 * work, V3Replenishment.MAX_WORK)));
                return assemblyBound != null;
            }
            // Even with a seed, recolouring and other conversions cannot necessarily
            // replenish every consumed unit. Use only the full, uncut inventory here.
            if (amount <= 1) return false;
            if (!compact) {
                // The primary price may supply a witness without using any of the
                // reserve for a negative proof. Check the potential if pricing fails.
                return !canPriceWideClosure() && proveWideSupplyGap();
            }
            if (graph.hasByproducts() || shared.remaining < 8 * work) return false;
            var index = cache.ensurePrimaryInputIndex();
            if (!V3ProducibilityOrientationSearch.mayContainCycle(index) || !shared.tryConsume(work)) return false;
            attempts.add(Path.CAPACITY);
            cycleSupply = V3CycleSupply.compile(graph, index);
            return cycleSupply != null && cycleSupply.provesShortage(target, amount);
        }

        private boolean prepareReversibleBounds() {
            if (work > V3MaterialSearch.MAX_GRAPH_WORK || shared.remaining < 8 * work) return false;
            var index = cache.ensurePrimaryInputIndex();
            if (!V3ProducibilityOrientationSearch.mayContainCycle(index) || !shared.tryConsume(work)) return false;
            reversible = V3SupplyBounds.compile(graph, index, amount, true);
            return reversible != null;
        }

        // A joint expansion can succeed with an expensive bulk route. Keep that
        // incumbent while exploring an independent acyclic allocation, with or without
        // side outputs. The full integer joint solver already tried the cheap routes.
        private void tryRankedOrientation() {
            boolean greedyJoint = path == Path.JOINT_OUTPUT && allocation == null;
            if (rankedFullGraph || best != null && !greedyJoint
                    || work > V3ProducibilityOrientationSearch.MAX_GRAPH_WORK
                    || shared.remaining < 32_768) return;
            var index = cache.ensurePrimaryInputIndex();
            if (!V3ProducibilityOrientationSearch.mayContainCycle(index)) return;
            rankedFullGraph = true;
            attempts.add(Path.PRODUCIBILITY_ORIENTATION);
            // If no policy has even produced a preview, keep the first fixed pass available.
            int reserve = wideDirectOrder() && priced == null && best == null && preview == null
                    ? Math.min(2 * work, shared.remaining / 2) : Math.min(65_536, shared.remaining / 4);
            var result = V3ProducibilityOrientationSearch.search(graph, target, amount, index,
                    new Budget(shared, shared.remaining - reserve));
            cutoff |= result.cutoff();
            if (result.plan() == null) return;
            if (greedyJoint) {
                cyclicSeed = result.plan();
                preferFixedRegions = false;
            }
            accept(Path.PRODUCIBILITY_ORIENTATION, result.plan());
            // Stock can make a short but costly order feasible. On compact cycles
            // keep the alternative cuts available for comparison before optimizing.
            if (result.orientations() > 1 && work <= V3MaterialSearch.MAX_GRAPH_WORK && graph.hasByproducts())
                tryCycleOrientationPortfolio();
        }

        private void optimizeRequestedAmount() {
            // A successful full request releases the reserve for smaller probes. Price
            // this batch at the ordinary search limit. Keep the first witness as the
            // independent starting point for local improvements.
            V3MaterialSearch.Outcome<K> alternative = null;
            if (amount == session.requested && path != Path.BULK && session.search != null
                    && attempts.contains(Path.INTEGER_SEARCH) && shared.remaining >= 16_384) {
                var budget = new Budget(shared, Math.min(shared.remaining, session.limit / 2));
                alternative = session.search.bulk(amount, budget);
                if (alternative != null && alternative.path() == Path.BULK) {
                    accept(Path.BULK, alternative.plan());
                    return;
                }
            }

            // A larger closure can hide a cheap frontier route. Price it before local probes
            // use the shared low-width allowance, without changing their starting witness.
            boolean large = work > MAX_DUAL_ALLOCATION_WORK;
            var seed = best;
            boolean trim = large && graph.hasByproducts();
            // A seed beyond the regional limit cannot be trimmed. Let the frontier
            // spend that slice on binding and replay under the same overall deadline.
            boolean skipSeedTrim = trim && seed.firings().size() > FeasibleConsumptionOptimizer.MAX_REGION_PATTERNS;
            var frontier = large ? largeCandidate(this::frontierCandidate,
                    skipSeedTrim ? 2 * LARGE_CANDIDATE_NANOS : LARGE_CANDIDATE_NANOS) : null;
            var reduced = trim && !skipSeedTrim ? largeCandidate(this::trimPaidBatches) : null;
            // If even one probe per active pattern would exceed a pass, improve the
            // cheaper policy in small regions. Shorter plans retain their distinct
            // orientation, which can uncover a better combination than the price alone.
            if (priced != null && priced != best && !preferFixedRegions
                    && best.firings().size() > FeasibleConsumptionOptimizer.MAX_PROBES
                    && priced.executionCount().compareTo(best.executionCount()) < 0) {
                accept(Path.PRICED, priced);
                preferFixedRegions = best == priced;
            }
            // For short priced plans, first try substitutions with limited fan-out.
            if (priced != null && best == priced
                    && priced.firings().size() <= FeasibleConsumptionOptimizer.REGION_ALTERNATIVES)
                preferFixedRegions = true;
            if (shared.remaining > 0 && shouldImprove()) improve(seed);
            accept(Path.PRICED, priced);
            if (alternative != null) accept(alternative.path(), alternative.plan());
            // The ranked DAG can split one item across several paid recipes to use
            // every available stock. A single larger batch may cost fewer executions.
            if (path == Path.PRODUCIBILITY_ORIENTATION && work <= V3MaterialSearch.MAX_GRAPH_WORK
                    && preview == null && shared.remaining >= work && splitsProduction()) allocate();
            if (large) {
                accept(Path.FRONTIER, frontier);
                if (trim && best != seed) accept(Path.OPTIMIZED, largeCandidate(this::trimPaidBatches));
                accept(Path.OPTIMIZED, reduced);
            }
        }

        private boolean splitsProduction() {
            var seen = new HashSet<K>();
            for (var p : best.firings().keySet()) {
                PlanningCancellation.check();
                if (p.executionCost() > 0 && !seen.add(p.output())) return true;
            }
            return false;
        }

        private CraftPlan<K> largeCandidate(Supplier<CraftPlan<K>> probe) {
            return largeCandidate(probe, LARGE_CANDIDATE_NANOS);
        }

        private CraftPlan<K> largeCandidate(Supplier<CraftPlan<K>> probe, long capNanos) {
            if (shared.remaining <= 0) return null;
            long allowance = Math.min(capNanos, optimizationAllowance());
            if (allowance <= 0) return null;
            long started = System.nanoTime();
            try (var ignored = PlanningCancellation.limitOptionalWork(allowance)) {
                return probe.get();
            } catch (PlanningCancellation.OptionalWorkLimit stop) {
                return null;
            } finally {
                long elapsed = Math.max(0L, System.nanoTime() - started);
                optimizationNanos += elapsed;
                cache.consumptionOptimizationNanos += elapsed;
            }
        }

        private CraftPlan<K> frontierCandidate() {
            int limit = Math.min(4 * MAX_DUAL_ALLOCATION_WORK, shared.remaining / 2);
            if (limit <= 0) return null;
            attempts.add(Path.FRONTIER);
            int reserve = shared.remaining - limit;
            var budget = new Budget(shared, limit);
            return V3LargeFrontier.planOrPreview(graph, target, amount, budget, reduced -> {
                // The regional allocator debits the shared counter itself.
                int available = shared.remaining;
                var plan = region(reduced, reserve, null);
                budget.used += available - shared.remaining;
                return plan;
            });
        }

        // A paid conversion can duplicate a sibling's side output. Credit the side outputs
        // only while trimming. The original graph must certify every surviving firing.
        private CraftPlan<K> trimPaidBatches() {
            var counts = best.firings();
            if (counts.isEmpty() || counts.size() > FeasibleConsumptionOptimizer.MAX_REGION_PATTERNS) return null;
            var budget = new Budget(shared, MAX_COST_WORK);
            var credits = new HashMap<K, Long>();
            var seen = new HashSet<K>();
            for (var entry : counts.entrySet()) {
                PlanningCancellation.check();
                var route = entry.getKey();
                if (route.hasStatefulInputs() || !route.executionSlots().isEmpty()) return null;
                long work = 3L * (1L + route.inputs().size() + route.byproducts().size());
                // trim sorts competing producers using their position in the original group.
                if (!seen.add(route.output())) work += 32L * graph.patternsFor(route.output()).size();
                if (work > budget.remaining() || !budget.spend((int) work)) return null;
                for (var side : route.byproducts())
                    credits.merge(side.key(), Sat.mul(entry.getValue(), side.amount()), Sat::add);
            }
            if (credits.isEmpty()) return null;
            best.usedStock().forEach((key, value) -> credits.merge(key, value, Sat::add));
            var reduced = OrdinaryBatchOptimizer.trim(counts, credits, target, amount, graph);
            if (reduced == null) return null;
            for (var entry : counts.entrySet()) {
                if (!entry.getValue().equals(reduced.get(entry.getKey()))) {
                    attempts.add(Path.OPTIMIZED);
                    return replay(graph, reduced, target, amount);
                }
            }
            return null;
        }

        private void recoverConsumables() {
            var index = cache.ensurePrimaryInputIndex();
            if (!index.hasStatefulInputs || !V3BulkMix.admitsJoint(index)
                    || graph.hasHostFeedbackSeeds() || !graph.seedOnlyKeys().isEmpty()) return;
            attempts.add(Path.QUANTITY);
            var budget = new Budget(shared, Math.min(65_536, shared.remaining / 2));
            var quantity = session.requested == amount
                    ? V3BulkMix.largest(graph, target, amount, index, budget)
                    : V3BulkMix.exact(graph, target, amount, index, budget);
            if (quantity == null || quantity.plan() == null) return;
            if (quantity.amount() == amount) accept(Path.QUANTITY, quantity.plan());
            else session.remember(quantity.amount(), quantity.plan());
        }

        private boolean recoverExactQuantity() {
            attempts.add(Path.QUANTITY);
            var index = cache.ensurePrimaryInputIndex();
            var plan = new V3QuantitySearch<>(graph, target, index, materialSearch(), shared).exact(amount);
            if (plan == null) return false;
            best = plan;
            path = Path.QUANTITY;
            return true;
        }

        private long mandatoryLimit() {
            // Even when the entry scan stopped early, the original graph still contains
            // every target route and the complete side-output index.
            if (shared.remaining < 16_384) return amount;
            attempts.add(Path.CAPACITY);
            var bound = new Budget(shared, 2_048);
            long upper = V3FrontierLimit.upper(graph, target, amount, bound);
            return bound.refused ? amount : upper;
        }

        private boolean leafPreview(CraftPlan<K> candidate) {
            if (candidate == null || candidate.firings().isEmpty() || candidate.missing().isEmpty()) return false;
            for (K key : candidate.missing().keySet()) {
                PlanningCancellation.check();
                if (!graph.patternsFor(key).isEmpty()) return false;
            }
            return true;
        }

        private CraftPlan<K> largeGraph() {
            // When every stock pool is empty and no pattern in the graph is input-free,
            // no first firing can ever execute, proving infeasibility in O(1).
            if (amount > 0 && amount < Sat.SAT && graph.hasSameOrdinaryStock(Map.of())
                    && graph.seedOnlyKeys().isEmpty() && !graph.hasHostFeedbackSeeds()
                    && graph.reusableStock().isEmpty() && !graph.hasInputFreePattern()) {
                path = Path.CAPACITY;
                attempts.add(path);
                status = Status.PROVEN_INFEASIBLE;
                session.upper = 0;
                if (amount == session.requested || session.requested == 0) {
                    preview = V3LargeFrontier.previewOnly(graph, target, amount,
                            new Budget(shared, Math.min(2_048, shared.remaining / 8)));
                }
                best = preview != null && !preview.feasible() && !preview.missing().isEmpty()
                        && !preview.budgetExhausted()
                        ? preview
                        : new CraftPlan<>(true, false, Map.of(), Map.of(), Map.of(),
                                Map.of(target, amount), Map.of(target, amount), 0, false);
                return finish();
            }
            // A partial scan cannot support negative conclusions. Only accept a bounded,
            // independently replayed selection of routes from the original graph.
            // Huge requests can exhaust the budget on infeasible high bits before any
            // useful quantity. A shared mandatory-leaf bound safely skips those bits.
            boolean soughtMaximum = !reused && session.requested == amount && amount >= 16_384
                    && shared.remaining >= 16_384 && V3LargeFrontier.admits(graph, target, 1);
            if (soughtMaximum) {
                attempts.add(Path.CAPACITY);
                tryFrontierMaximum(V3FrontierLimit.upper(graph, target, amount,
                        new Budget(shared, Math.min(16_384, shared.remaining / 8))));
            }
            if (amount > session.upper) {
                if (amount == session.requested && amount < Sat.SAT) {
                    // Preserve a full-order preview for hosts that require one even when
                    // the ordinary output count is known to exceed available supply.
                    preview = V3LargeFrontier.planOrPreview(graph, target, amount,
                            new Budget(shared, Math.min(8_192, shared.remaining / 8)), ignored -> null);
                }
                return shortFrontier();
            }
            if (shared.remaining > 0 && V3LargeFrontier.admits(graph, target, amount)) {
                attempts.add(Path.FRONTIER);
                // A previous probe already indexed a supply projection. Reprice
                // the new quantity before opening a second graph search.
                if (session.requested > amount && session.frontierSupply != null
                        && recoverSupply(V3SupplyProjection.Scope.FRONTIER)) return finishFrontier();
                // The host usually accepts the cached maximum immediately. Only
                // index those routes if it asks for another, smaller quantity.
                if (amount < session.maximum && session.frontier == null && !session.triedCeilingRoutes) {
                    session.triedCeilingRoutes = true;
                    rememberFrontier(session.planned);
                }
                if (session.frontier != null) {
                    preview = V3LargeFrontier.retry(graph, target, amount,
                            new Budget(shared, shared.remaining), session.frontier);
                    accept(Path.FRONTIER, preview);
                    if (best != null) return finishFrontier();
                }
                // Divide work over the remaining bits. Keep the normal search
                // if the original frontier pass fits this share, or if no later
                // bit needs the reserve. Otherwise reuse the ranked projection.
                int bits = session.requested > amount ? 1 + Long.numberOfTrailingZeros(amount) : 1;
                int allowance = shared.remaining / bits;
                var index = session.frontierSupply;
                if (bits > 1 && session.frontierWork > allowance && amount > session.plannedAmount
                        && index != null && index.canReuse()) {
                    if (!session.triedFrontierQuantity) {
                        session.triedFrontierQuantity = true;
                        tryFrontierQuantity(index, new Budget(shared, quantityAllowance(bits)));
                        if (best != null) return finishFrontier();
                    }
                    return shortFrontier();
                }
                int reserve = shared.remaining - allowance;
                int limit = preview == null ? allowance
                        : Math.min(2_048, Math.min(shared.initial / 12, shared.remaining / 4));
                var recovery = session.requested > amount ? null
                        : new V3LargePrices.Recovery<K>(session.requested == amount ? session::remember : null);
                int available = shared.remaining;
                var alternative = V3LargeFrontier.planOrPreview(graph, target, amount,
                        new Budget(shared, limit), reduced -> region(reduced, reserve, null),
                        this::blockedSupply, session.requested > amount, recovery);
                if (amount == session.requested) session.frontierWork = available - shared.remaining;
                if (preview == null || alternative != null && alternative.feasible()) preview = alternative;
                // A mandatory quantity and a blocked first firing are independent proofs.
                // Check the cheap leaf bound before the direct-only startup search.
                if (!reused && !soughtMaximum && ordinary() && leafPreview(preview)) {
                    long upper = mandatoryLimit();
                    if (upper < amount) {
                        if (session.requested == amount) tryFrontierMaximum(upper);
                        return provenShortage(preview);
                    }
                }
                if (preview != null && !preview.feasible() && blockedSupply()) {
                    best = preview;
                    return finish();
                }
                if ((preview == null || !preview.feasible())
                        && shared.remaining >= (session.compact == null ? 4_096 : session.compact.minimumWork(amount))) {
                    if (!session.compactInspected) {
                        session.compactInspected = true;
                        session.compact = V3CompactProjection.compile(graph, target, new Budget(shared, 2_048));
                    }
                    if (session.compact != null) {
                        // Only the last descending bit can make a partial probe odd.
                        boolean finalBit = session.requested > amount && (amount & 1L) != 0;
                        boolean retry = session.frontier != null && session.plannedAmount == 0;
                        int compactLimit = session.compact.searchLimit(shared.remaining, !reused, retry, finalBit);
                        var slice = new Budget(shared, compactLimit);
                        var recovered = session.compact.tryPlan(graph, target, amount, slice);
                        if (recovered == null && !reused && preview != null && session.compact.canRepair(slice)) {
                            // Keep the earlier route selection for cheaper retries at different quantities.
                            accept(Path.FRONTIER, session.compact.repair(graph, target, amount, preview,
                                    new Budget(shared, 8_192)));
                        }
                        if (recovered != null) preview = recovered;
                    }
                }
                if (preview != null && !preview.feasible() && !preview.firings().isEmpty() && session.frontier == null)
                    rememberFrontier(preview);
                accept(Path.FRONTIER, preview);
                // Replay an existing proposal before opening a second projection.
                // An unpriced deficit gets the supply search first. Compare both
                // verified candidates even when both fit the remaining allowance.
                CraftPlan<K> funded = null;
                if (best == null && recovery != null && recovery.funded()) {
                    funded = recovery.retry(graph, target, amount, new Budget(shared, shared.remaining / 2));
                    recovery = null;
                }
                if (best == null || compareFrontierSupply()) recoverSupply(V3SupplyProjection.Scope.FRONTIER);
                if (funded != null) accept(Path.FRONTIER, funded);
                // Check a short certificate before committing the rest to a
                // deep search. Keep a failed probe independent of the final pass.
                if (best == null && status == Status.UNRESOLVED) {
                    // A preview with more unpaid materials than committed
                    // recipes has little structure worth extending yet.
                    int probe = preview != null && preview.missing().size() > preview.firings().size()
                            ? Math.max(FIXED_PROBE_WORK, work / 4) : FIXED_PROBE_WORK;
                    if (materialShortage(probe, true)) return shortFrontier();
                }
                V3DeepFrontier.Attempt<K> widen = null;
                if (best == null && status == Status.UNRESOLVED
                        && (session.requested == 0 || session.requested == amount)
                        && shared.remaining >= (session.requested == 0 ? 4_096 : 32_768)) {
                    int deepLimit = session.requested > 0
                            ? Math.min(shared.remaining / 3, MAX_COST_WORK)
                            : recovery != null && recovery.hasAlternative()
                                    ? shared.remaining * 3 / 4 : shared.remaining;
                    boolean mayWiden = session.requested == 0
                            || session.planned == null && preview != null && preview.usedStock().isEmpty();
                    var deep = V3DeepFrontier.shortlist(graph, target, amount, new Budget(shared, deepLimit), mayWiden);
                    accept(Path.FRONTIER, deep.plan());
                    // For a partial order, reopen a cut only if we have no
                    // funded prefix and every input of a finish has alternatives.
                    if (mayWiden && deep.truncated() && (session.requested == 0 || deep.flexibleFinish())) {
                        widen = deep;
                    }
                }
                // Repricing is useful only if there is a new source or split to
                // try. Share the decision between direct and first quantity probes.
                if (best == null && recovery != null && shared.remaining > 0 && recovery.hasAlternative()) {
                    accept(Path.FRONTIER, recovery.retry(graph, target, amount,
                            new Budget(shared, shared.remaining), widen != null));
                }
                // Retry a failed joint allocation with demand-sensitive prices. Protect
                // the existing allowance for binary search on smaller quantities.
                index = session.frontierSupply;
                if (best == null && status == Status.UNRESOLVED && index != null
                        && (session.requested == 0 || session.requested == amount)) {
                    int protectedWork = session.requested == 0 ? 0 : index.budget.remaining();
                    if (shared.remaining > protectedWork)
                        accept(Path.SUPPLY, V3SupplyProjection.requote(graph, target, amount, index,
                                new Budget(shared, shared.remaining - protectedWork), session.requested == 0));
                }
                if (best == null && widen != null && status == Status.UNRESOLVED && shared.remaining > 0) {
                    int probeReserve = session.requested == 0 ? 0 : shared.remaining / 4;
                    var budget = new Budget(shared, shared.remaining - probeReserve);
                    accept(Path.FRONTIER, session.requested == 0 ? widen.widen(budget) : widen.widenForQuantity(budget));
                }
                // Spend the tail on a partial witness only if the index can use all
                // remaining work. Otherwise keep its capacity for quantity probes.
                if (best == null && session.requested == amount && session.planned == null
                        && index != null && shared.remaining <= index.budget.remaining())
                    tryFrontierQuantity(index, index.budget);
                if (best != null) return finishFrontier();
            }
            return shortFrontier();
        }

        private void tryFrontierQuantity(V3SupplyProjection.Index<K> index, Budget budget) {
            var batch = V3SupplyProjection.partial(graph, target, amount, index, budget);
            if (batch == null) return;
            if (batch.amount() == amount) accept(Path.SUPPLY, batch.plan());
            else session.remember(batch.amount(), batch.plan());
        }

        private boolean blockedSupply() {
            if (status == Status.PROVEN_INFEASIBLE) return true;
            if (checkedBlockedSupply || reused || shared.remaining < 4_096) return false;
            checkedBlockedSupply = true;
            attempts.add(Path.CAPACITY);
            int limit = V3BlockedSupply.workLimit(graph, target, shared.remaining);
            if (!V3BlockedSupply.prove(graph, target, amount, new Budget(shared, limit))) return false;
            // No producer can start, even for a smaller probe. Only existing stock is deliverable.
            session.upper = graph.ordinaryStock(target);
            status = Status.PROVEN_INFEASIBLE;
            path = Path.CAPACITY;
            return true;
        }

        private void rememberFrontier(CraftPlan<K> plan) {
            session.frontier = V3LargeFrontier.remember(graph, plan,
                    new Budget(shared, Math.min(16_384, shared.remaining / 4)));
        }

        private void tryFrontierMaximum(long upper) {
            if (upper >= amount) return;
            // A mandatory leaf rules out larger trials. Only an executable plan
            // at the bound can end the walk, even if the request misses by one.
            session.upper = upper;
            if (upper <= 0 || upper >= Sat.SAT) return;
            if (preview != null) {
                // A completed preview gives us an actual per-probe cost. Cheap
                // orders can keep the ordinary walk without a second search here.
                int bits = Long.SIZE - Long.numberOfLeadingZeros(upper);
                if (allowance - shared.remaining <= shared.remaining / bits) return;
                rememberFrontier(preview);
            }
            attempts.add(Path.FRONTIER);
            var budget = new Budget(shared, shared.remaining / 3);
            var plan = session.frontier == null
                    ? V3LargeFrontier.tryPlan(graph, target, upper, budget)
                    : V3LargeFrontier.retry(graph, target, upper, budget, session.frontier);
            if (plan == null || !plan.feasible()) return;
            session.remember(upper, plan);
            if (session.plannedAmount == upper) session.maximum = upper;
        }

        private boolean compareFrontierSupply() {
            // A multi-step policy built entirely from source recipes can miss
            // a much cheaper stocked input. Compare only on the full request.
            return (session.requested == 0 || session.requested == amount)
                    && graph.hasByproducts() && best.firings().size() > 1
                    && best.usedStock().isEmpty() && best.usedReusableStock().isEmpty()
                    && !graph.hasSameOrdinaryStock(Map.of());
        }

        private boolean recoverSupply(V3SupplyProjection.Scope scope) {
            boolean partial = session.requested != 0;
            boolean comparing = best != null && best.feasible();
            boolean frontier = scope == V3SupplyProjection.Scope.FRONTIER;
            // Subsequent frontier probes can reuse the existing index below the
            // cold-start threshold, within the same shared budget.
            if (!frontier && (partial && session.requested != amount || comparing)
                    || status != Status.UNRESOLVED
                    || shared.remaining < 8_192 && (!frontier || session.frontierSupply == null)
                    || !attempts.add(Path.SUPPLY)) return false;
            Budget budget;
            CraftPlan<K> plan;
            if (frontier) {
                // Share one index and allowance. The full request gets the same
                // chance as a standalone order. Later trials share what remains.
                if (session.frontierSupply == null) {
                    int available = !partial || session.requested == amount ? shared.remaining : shared.remaining / 2;
                    int limit = Math.min(available, MAX_COST_WORK);
                    session.frontierSupply = new V3SupplyProjection.Index<>(graph, target, new Budget(shared, limit));
                }
                budget = session.frontierSupply.budget;
                plan = V3SupplyProjection.frontier(graph, target, amount, session.frontierSupply);
            } else {
                budget = new Budget(shared, Math.min(shared.remaining, MAX_COST_WORK));
                plan = V3SupplyProjection.recover(graph, target, amount, budget, scope);
            }
            cutoff |= budget.refused;
            if (plan == null) return false;
            if (comparing) {
                accept(Path.SUPPLY, plan);
                return best == plan;
            }
            best = plan;
            path = Path.SUPPLY;
            return true;
        }

        private void prepareReturnedSupply() {
            if ((session.requested == 0 || session.requested == amount) && shared.remaining > 0
                    && V3LargeFrontier.admits(graph, target, amount)) {
                var roots = graph.patternsFor(target);
                if (roots.size() == 1 && roots.getFirst().byproducts().isEmpty()) return;
                attempts.add(Path.RETURNED_MEMBER);
                var budget = new Budget(shared, Math.min(work, shared.remaining / 2));
                supplyAlternative = V3TokenLoop.returnedMember(graph, target, amount, budget,
                        (key, units) -> priceStarter(key, units, budget));
                if (supplyAlternative != null) {
                    supplyPath = Path.RING;
                    attempts.add(supplyPath);
                }
            }
        }

        // A seed may be cheap but deeper than the local projection. An admitted
        // closure already has a bounded index for all of its primary inputs.
        private CraftPlan<K> priceStarter(K key, long units, Budget budget) {
            if (!ordinary() || work > CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK) return null;
            var prices = cache.consumptionIndex;
            if (!prices.isCompiled() && !budget.spend(cache.scannedPatterns())) return null;
            var index = prices.get(graph, target);
            if (index == null || index.keyId(key) < 0) return null;
            return V3SupplyPrices.recoverIndexed(graph, index, key, units, prices.ordinaryInventory(index),
                    budget.slice(budget.remaining() / 2));
        }

        private CraftPlan<K> shortFrontier() {
            // On a truncated graph, give the reusable supply index priority.
            // A scan of the final bill cannot help later quantity probes.
            if (status != Status.PROVEN_INFEASIBLE && amount <= session.upper
                    && graph.hasTagConversions() && graph.hasByproducts()) prepareReturnedSupply();
            cutoff = true;
            long drawn = amount < Sat.SAT ? graph.ordinaryStock(target) : 0;
            best = preview != null ? preview : new CraftPlan<>(true, false, Map.of(),
                    drawn == 0 ? Map.of() : Map.of(target, drawn), Map.of(),
                    Map.of(target, amount - drawn), Map.of(target, amount), 0, true);
            return finish();
        }

        private CraftPlan<K> finishFrontier() {
            if (session.requested > amount + 1 && !session.triedQuantity && graph.hasByproducts()
                    && shared.remaining >= 8_192 && best.usedReusableStock().isEmpty()) {
                session.triedQuantity = true;
                var larger = V3QuantityProjection.extend(graph, target, session.requested - 1, best,
                        new Budget(shared, Math.min(32_768, shared.remaining / 8)));
                if (larger != null && larger.amount() > amount) session.remember(larger.amount(), larger.plan());
            }
            // A partial probe must leave the remaining search work for larger quantities.
            if ((session.requested == 0 || session.requested == amount) && best.usedReusableStock().isEmpty()) {
                if (graph.hasTagConversions() || best.firings().size() == 1)
                    accept(Path.OPTIMIZED, largeCandidate(() -> V3LargePrices.cheaperStockedBatch(
                            graph, target, amount, best, new Budget(shared, shared.remaining), this::region)));
                if (graph.hasByproducts()) accept(Path.OPTIMIZED, largeCandidate(this::trimPaidBatches));
            }
            return finish();
        }

        private BatchOptimizationResult<K> searchOrdinary() {
            boolean compact = work <= V3MaterialSearch.MAX_GRAPH_WORK;
            // A single integer solve handles tight splits on small ordinary graphs. Unit flow
            // remains the first choice for interchangeable tag members and wider networks.
            boolean mixFirst = compact && !graph.hasByproducts() && !graph.hasTagConversions()
                    && V3BulkMix.admitsOrdinary(cache.scannedItems(), cache.scannedPatterns());
            if (mixFirst) mix();
            if (best != null || status == Status.PROVEN_INFEASIBLE) return null;
            if (!graph.hasByproducts() && UnitBatchDagRecovery.admits(graph, target, amount, work))
                unitFlow();

            BatchOptimizationResult<K> terminal = null;
            if (best == null && cache.scannedItems() == 2
                    && cache.scannedPatterns() > V3BulkMix.MAX_PATTERNS
                    && cache.scannedPatterns() == graph.patternsFor(target).size()) {
                attempts.add(Path.BATCH);
                terminal = V3FastTerminal.solve(graph, target, amount, new Budget(shared, shared.remaining / 4));
                if (terminal != null && terminal.status() == BatchOptimizationResult.Status.COMPLETE) {
                    accept(Path.BATCH, terminal.plan());
                    if (best != null) return terminal;
                }
            }
            if (best == null && compact && !mixFirst) mix();
            if (best != null || status == Status.PROVEN_INFEASIBLE) return terminal;
            if (graph.hasByproducts()) joint();
            else if (session.search == null) ordinaryAlternatives();
            if (best == null && work <= SmallConservativeSearch.MAX_WORK && amount <= SmallConservativeSearch.MAX_STOCK
                    && (graph.hasByproducts() || session.search == null) && shared.remaining > 0) {
                attempts.add(Path.SMALL_SEARCH);
                var search = new Budget(shared, Math.min(SmallConservativeSearch.MAX_STATES, shared.remaining / 2));
                accept(Path.SMALL_SEARCH, SmallConservativeSearch.tryJointPlan(graph, target, amount,
                        SmallConservativeSearch.MAX_STATES, search::spend));
            }
            return terminal;
        }

        private void presolved() {
            if (!session.stockPruningInspected) {
                session.stockPruningInspected = true;
                var budget = new Budget(shared, shared.remaining / 8);
                session.stockPruning = V3StockPruning.compile(graph, target, cache.ensurePrimaryInputIndex(), budget);
            }
            var projection = session.stockPruning;
            if (projection == null) return;
            attempts.add(Path.PRESOLVED);
            if (projection.targetUnreachable() && graph.ordinaryStock(target) < amount) {
                // Confirm a negative result with the existing certificate on the
                // entire original closure. Removed alternatives supply no proof.
                if (work <= shared.remaining / 2 && shared.tryConsume(work)
                        && InfeasibilityCertificate.proveIndexedShortage(graph, target, amount,
                                null, cache.ensurePrimaryInputIndex())) {
                    path = Path.CAPACITY;
                    attempts.add(Path.CAPACITY);
                    status = Status.PROVEN_INFEASIBLE;
                }
                return;
            }
            if (projection.scan().work() > V3MaterialSearch.MAX_GRAPH_WORK) return;
            var reduced = projection.graph();
            var budget = new Budget(shared, Math.min(shared.remaining / 4, 32_768));
            var dag = projection.scan().deterministicOrdinaryDag();
            CraftPlan<K> candidate = null;
            if (dag != null) {
                if (budget.spend(projection.scan().work()))
                    candidate = OrdinaryDagPlanner.tryPlan(reduced, target, amount, dag);
            } else {
                var index = projection.scan().index();
                if (index == null) index = PrimaryInputIndex.build(reduced, target);
                var material = V3MaterialSearch.compileAdmitted(reduced, target, index);
                if (material != null) candidate = material.solve(amount, budget).plan();
                else if (V3BulkMix.admitsJoint(index))
                    candidate = V3BulkMix.tryJoint(reduced, target, amount, index, budget);
            }
            // A projection never supplies a missing-items preview or a solver's
            // negative conclusion. Successful counts retain original pattern identities.
            if (candidate != null && budget.spend(projection.scan().work()))
                accept(Path.PRESOLVED, replay(graph, candidate.firings(), target, amount));
        }

        private void finishPreview(boolean ordinary) {
            if (status != Status.PROVEN_INFEASIBLE && graph.hasTagConversions() && shared.remaining > 0 && ordinary) {
                attempts.add(Path.TAG_REPAIR);
                var budget = new Budget(shared, shared.remaining);
                repairInputs(budget);
                cutoff |= budget.refused;
                if (best != null) return;
            }
            // A compact graph may pay for a seed from stock alone. Let
            // ordinary allocations and tag rebindings take precedence.
            if (ordinary && status == Status.UNRESOLVED && graph.hasByproducts()
                    && work <= V3MaterialSearch.MAX_GRAPH_WORK && shared.remaining >= 2 * work
                    && (session.requested == 0 || session.requested == amount)) {
                var budget = new Budget(shared, Math.min(shared.remaining / 2, 8 * work));
                attempts.add(Path.RING);
                accept(Path.RING, V3RecyclingSupply.compact(graph, cache.ensurePrimaryInputIndex(), amount, budget));
                if (best != null) return;
            }
            if (tryQuantity(ordinary)) return;
            if (session.requested == 0 || amount == session.requested && session.planned == null) {
                if (ordinary && graph.hasByproducts() && work > V3MaterialSearch.MAX_GRAPH_WORK) {
                    comparePreviews();
                    if (best != null) return;
                }
                if (session.supplyLimits == null) session.supplyLimits = new V3Replenishment.Limits();
                supply = new V3Replenishment<>(session.supplyLimits, cache, allocation, work);
                // Do not let optional missing-item refinement absorb work
                // saved by the quantity search on this probe.
                best = shared.withLimit(shared.remaining - quantityReserve,
                        () -> supply.refine(graph, target, amount, preview, policy, this::region,
                                assemblyBound, session.requested == 0, reversible, cycleSupply));
                if (ordinary && session.requested == 0 && !best.feasible() && graph.hasTagConversions())
                    best = supply.recheckTags(graph, target, amount, preview, best, baseline,
                            status == Status.PROVEN_INFEASIBLE);
            } else best = preview;
            if (best.feasible()) path = Path.REGION;
            else if (status != Status.PROVEN_INFEASIBLE) {
                path = Path.FIXED;
                // A failed policy, projection or replay never proves infeasibility. Only the
                // full admitted closure may rule out every alternative and every side output.
                // The wide proof already checked reachability. Only a new potential
                // based on the diagnosed shortage can change that result.
                if (ordinary && work <= MAX_DUAL_ALLOCATION_WORK
                        && (!checkedReachability || InfeasibilityCertificate.usesDiagnosis(cache.ensurePrimaryInputIndex()))
                        && shared.tryConsume(work)) {
                    attempts.add(Path.CAPACITY);
                    if (InfeasibilityCertificate.proveIndexedShortage(graph, target, amount, best,
                            cache.ensurePrimaryInputIndex())) {
                        path = Path.CAPACITY;
                        status = Status.PROVEN_INFEASIBLE;
                    }
                }
            }
            // A replenishment preview can switch routes when additional inputs arrive.
            // Redistribute actual inventory across the competing recipes only on a still
            // unresolved order, without consuming the reserve for later quantity probes.
            if (ordinary && !best.feasible() && status == Status.UNRESOLVED && allocation != null
                    && allocation.cycleCuts() > 0 && shared.remaining >= 1_024) {
                if (session.requested == 0) repairDirectPreview();
                else if (session.requested == amount && session.planned == null) repairPartialPreview();
            }
            if (ordinary && !best.feasible() && status == Status.UNRESOLVED
                    && (session.requested == 0 || session.requested == amount)) {
                var indexed = recoverIndexedSupply();
                if (indexed != null && indexed.feasible()) {
                    best = null;
                    accept(Path.PRICED, indexed);
                }
            }
            if (ordinary && !best.feasible() && status == Status.UNRESOLVED
                    && work > MAX_DUAL_ALLOCATION_WORK
                    && (session.requested == 0 || session.requested == amount)
                    && shared.remaining >= 8_192) {
                var recovered = V3DeepFrontier.tryPlan(graph, target, amount,
                        new Budget(shared, Math.min(MAX_COST_WORK, shared.remaining)));
                if (recovered != null && recovered.feasible()) {
                    best = null;
                    accept(Path.FRONTIER, recovered);
                }
            }
            cutoff |= best.budgetExhausted();
        }

        private boolean repairBatches(Budget budget) {
            attempts.add(Path.REGION);
            projectedPreview = preview;
            var repaired = V3BatchProjection.solve(graph, target, amount, preview, cache.defaultPreparation(),
                    budget, V3BatchProjection.Mode.EXPANDED);
            return acceptRepair(repaired, Path.REGION, budget);
        }

        private boolean acceptRepair(CraftPlan<K> repaired, Path source, Budget budget) {
            if (repaired == null) {
                cutoff |= budget.refused;
                return false;
            }
            path = source;
            best = repaired;
            return true;
        }

        private boolean shouldRebalance() {
            // Rebalance the original batches when a refill resolved a deficit
            // or held cost flat. If it just added work, reopen the uncut graph.
            return preview.missing().size() > 1
                    && (best.missing().size() < preview.missing().size()
                            || best.executionCount().compareTo(preview.executionCount()) <= 0);
        }

        private void repairDirectPreview() {
            // With a verified alternative, compare the original batch choices
            // on cost even if a refill reduced the shortage to one input.
            boolean project = work > V3MaterialSearch.MAX_GRAPH_WORK;
            if (project) {
                boolean rebalance = supplyAlternative == null ? best.missing().size() > 1 : shouldRebalance();
                if (rebalance && preview != projectedPreview && repairBatches(new Budget(shared, shared.remaining)))
                    return;
                if (supplyAlternative == null && recoverSupply(V3SupplyProjection.Scope.LOCAL)) return;
            }
            attempts.add(Path.REGION);
            var budget = new Budget(shared, shared.remaining);
            if (!acceptRepair(repairShortage(budget), Path.REGION, budget) && project)
                recoverSupply(V3SupplyProjection.Scope.LOCAL);
        }

        private void repairPartialPreview() {
            // Retain a graph pass for lower bits. Use only repairs that can
            // charge the local slice, including all of their nested searches.
            if (work <= V3MaterialSearch.MAX_GRAPH_WORK || work > V3Replenishment.MAX_WORK
                    || shared.remaining <= 2 * work) return;
            // Keep the skipped ordering passes for the next quantities where
            // possible, leaving at least one graph pass for this repair.
            int reserve = Math.clamp(quantityReserve, work, shared.remaining - work);
            var budget = new Budget(shared, Math.min(2 * work, shared.remaining - reserve));
            if (shouldRebalance()) {
                if (repairBatches(budget)) return;
            } else if (attempts.add(Path.SUPPLY)) {
                var plan = V3SupplyProjection.solve(graph, target, amount, budget, V3SupplyProjection.Scope.LOCAL);
                if (acceptRepair(plan, Path.SUPPLY, budget)) return;
            }
            if (budget.refused) return;
            attempts.add(Path.REGION);
            var plan = V3NeighborhoodRepair.tryPlan(graph, target, amount, best, attemptedAllocation, budget);
            acceptRepair(plan, Path.REGION, budget);
        }

        private CraftPlan<K> repairShortage(Budget budget) {
            var prepared = cache.defaultPreparation();
            boolean wide = work > V3Replenishment.MAX_WORK;
            boolean rerouteFirst = wide && best.missing().size() > 1;
            CraftPlan<K> repaired = null;
            // Many coupled deficits need a joint redistribution. Large closures
            // can often fit just the two allocations selected by a linear sweep.
            boolean longChain = preview.firings().size() > FeasibleConsumptionOptimizer.MAX_PROBES;
            if ((wide || longChain) && attemptedAllocation != null && best.missing().size() == 1
                    && attemptedAllocation.firings().size() > best.firings().size()) {
                // A short preview may have collapsed the only alternative chain.
                // In a smaller closure we can also keep both sides of binary choices.
                repaired = V3BatchProjection.solve(graph, target, amount, attemptedAllocation, prepared, budget,
                        wide ? V3BatchProjection.Mode.EXPANDED : V3BatchProjection.Mode.PAIRED);
            } else if (rerouteFirst && best != reroutedPreview)
                repaired = V3NeighborhoodRepair.reroute(graph, target, amount, best, prepared, budget);
            else if (!wide && preview.missing().size() > 1 && longChain)
                repaired = V3BatchProjection.solve(graph, target, amount, preview, prepared, budget,
                        V3BatchProjection.Mode.STRICT);
            if (repaired == null)
                repaired = V3NeighborhoodRepair.tryPlan(graph, target, amount, best, attemptedAllocation, budget);
            if (!rerouteFirst && repaired == null && (wide || best.missing().size() > 1))
                repaired = V3NeighborhoodRepair.reroute(graph, target, amount, best, prepared, budget);
            if (repaired != null) return repaired;

            if (!wide && attemptedAllocation != null && attemptedAllocation.missing().size() == 1
                    && shared.remaining > 2L * work) {
                attempts.add(Path.CYCLE_ORIENTATION);
                var cut = CraftPlannerV2.allocateFirstCut(cache, amount, attemptedAllocation, 4_096);
                if (cut != null && cut.feasible()) {
                    repaired = replay(graph, cut.firings(), target, amount);
                    if (repaired != null) return repaired;
                }
            }
            if (wide || !graph.hasTagConversions() || preview == projectedPreview) return null;
            return V3BatchProjection.solve(graph, target, amount, preview, prepared, budget,
                    V3BatchProjection.Mode.EXPANDED);
        }

        private boolean hasQuantityBudget() {
            if (shared.remaining >= 16_384) return work <= V3MaterialSearch.MAX_GRAPH_WORK || graph.hasByproducts();
            // A small joint order can have a hole between two feasible batches. Even
            // below the dictionary minimum, the fixed-route ceiling gets a quarter
            // of the remaining work. Leave enough for its setup, expansion and replay.
            return session.search == null && work <= shared.remaining / 16
                    && V3BulkMix.compactJointQuantity(graph, cache.ensurePrimaryInputIndex());
        }

        private boolean tryQuantity(boolean ordinary) {
            if (!ordinary || session.requested != amount || session.triedQuantity || !hasQuantityBudget()) return false;
            session.triedQuantity = true;
            attempts.add(Path.QUANTITY);
            var model = new V3QuantitySearch<>(graph, target, cache.ensurePrimaryInputIndex(),
                    work <= V3MaterialSearch.MAX_GRAPH_WORK ? materialSearch() : null, shared);
            var quantity = model.largest(amount);
            quantityReserve = model.skippedOrderingWork();
            if (quantity == null) return false;
            if (quantity.amount() == amount) {
                accept(Path.BULK_CANDIDATE, quantity.plan());
                return true;
            }
            session.remember(quantity.amount(), quantity.plan());
            if (quantity.maximum()) session.maximum = quantity.amount();
            return false;
        }

        // A policy that ignores side outputs can inflate many independent shortages.
        // Compare the physical frontier with this preview, keeping incomparable lists intact.
        private void comparePreviews() {
            int missing = preview.missing().size();
            if (missing < 2 || shared.remaining <= work) return;
            if (missing > 16 || work > 16_384) {
                attempts.add(Path.FRONTIER);
                var budget = new Budget(shared, Math.min(65_536, shared.remaining / 4));
                var candidate = V3LargeFrontier.planOrPreview(graph, target, amount, budget, ignored -> null);
                if (candidate != null) {
                    if (candidate.feasible()) {
                        accept(Path.FRONTIER, candidate);
                        return;
                    }
                    if (MissingRefinement.strictlyDominates(candidate.missing(), preview.missing())) preview = candidate;
                }
            }
            if (work > MAX_DUAL_ALLOCATION_WORK && missing <= 16 && allocation.cycleCuts() > 0
                    && !attempts.contains(Path.RANKED) && shared.remaining > work) {
                var ranked = stockFirst();
                if (ranked != null && best == null)
                    preview = V3Replenishment.recheck(graph, target, amount, preview, ranked.plan());
            }
        }

        private boolean ordinary() {
            return amount < Sat.SAT && graph.seedOnlyKeys().isEmpty() && !graph.hasHostFeedbackSeeds()
                    && !cache.hasStatefulInputs;
        }

        private boolean consumesTarget() {
            var routes = graph.patternsFor(target);
            if (routes.size() != 1) return false;
            for (var input : routes.getFirst().inputs()) {
                PlanningCancellation.check();
                if (input.key().equals(target)) return true;
            }
            return false;
        }

        private boolean singleBatchTarget() {
            long need = amount - graph.stock(target);
            for (var pattern : graph.patternsFor(target)) {
                PlanningCancellation.check();
                if (pattern.outputAmount() >= need) return true;
            }
            return false;
        }

        private void ordinaryAlternatives() {
            boolean multipleBatches = !singleBatchTarget();
            boolean beyondMix = work > V3MaterialSearch.MAX_GRAPH_WORK;
            // A fixed allocation keeps mixed batches that single-policy pricing can discard.
            // Reserve the extra full compilation for moderate graphs. Rank stocked routes
            // first for larger quantities, where one priced policy can strand partial inputs.
            if (beyondMix && multipleBatches) {
                boolean tryFixed = work <= MAX_DUAL_ALLOCATION_WORK && preview == null;
                boolean rankFirst = !tryFixed || shared.remaining >= 2 * cache.scannedPatterns()
                        && stockedTagAlternatives();
                if (rankFirst) stockFirst();
                if (best == null && tryFixed) allocate();
                if (best == null && !rankFirst) stockFirst();
            }
            if (best == null) price();
            if (best == null && beyondMix && !multipleBatches) stockFirst();
            if (best == null && beyondMix && shared.remaining > 0) presolved();
        }

        // A fixed cut can strand a partial inventory behind an interchangeable input.
        // Try the stock ordering first only on a single mandatory tag input; otherwise
        // keep the default ordering, which also considers alternative target recipes.
        private boolean stockedTagAlternatives() {
            var routes = graph.patternsFor(target);
            if (!graph.hasTagConversions() || routes.size() != 1) return false;
            var inputs = routes.getFirst().inputs();
            if (inputs.size() != 1) return false;
            K first = null;
            for (var member : graph.patternsFor(inputs.getFirst().key())) {
                PlanningCancellation.check();
                if (member.executionCost() != 0) continue;
                K item = member.inputs().getFirst().key();
                if (graph.stock(item) < member.inputs().getFirst().amount()) continue;
                if (first != null && !first.equals(item)) return true;
                first = item;
            }
            return false;
        }

        private boolean shouldImprove() {
            if (path == Path.RING || path == Path.BULK) return false;
            // A narrow withdrawal cannot represent the complete joint allocation that
            // survived the failed price policies, in particular a reserved token walk.
            if (path == Path.JOINT_OUTPUT && preferFixedRegions) return false;
            if (path == Path.COVER && cache.scannedPatterns() > V3MaterialSearch.MAX_COST_PATTERNS) return false;
            // On compact joint networks the joint policy already considers all co-products.
            // A much wider unit-flow network is split by the optimizer's region cap, separating
            // consumers that competed for the same stock. Preserve the complete allocation.
            int patterns = cache.scannedPatterns();
            if (attempts.contains(Path.JOINT_OUTPUT) && (path == Path.JOINT_OUTPUT || path == Path.PRICED)
                    && patterns <= FeasibleConsumptionOptimizer.MAX_REGION_PATTERNS)
                return false;
            if (attempts.contains(Path.UNIT_FLOW) && patterns > FeasibleConsumptionOptimizer.MAX_REGION_PATTERNS)
                return false;
            return OptionalPlanningStages.hasActiveAlternativeRoute(graph, best);
        }

        private void unitFlow() {
            var index = cache.ensurePrimaryInputIndex();
            int[] order = V3MaterialSearch.topologicalOrder(index);
            if (order == null) return;
            var keys = new ArrayList<K>(order.length);
            for (int key : order) keys.add(index.keys.get(key));
            attempts.add(Path.UNIT_FLOW);
            accept(Path.UNIT_FLOW, UnitBatchDagRecovery.tryPlan(graph, keys, target, amount,
                    shared::tryConsume, cache.lowWidthWorkBudget));
            boolean unitFeasible = best != null;
            if (unitFeasible && graph.hasTagConversions() && shared.tryConsume(work)) exactTagBatches(keys);
            if (unitFeasible && cache.scannedPatterns() > FeasibleConsumptionOptimizer.MAX_REGION_PATTERNS
                    && !hasSpareStock(index)) return;
            // Unit batches preserve shared stock but can waste executions on buffered chains.
            // A fixed order also handles sparse exceptions cheaply before opening the integer tree.
            if (shared.remaining > 0) allocate();
            // Sparse chains can improve late when both allocations work. Once a unit
            // allocation fails, a short pass on the fixed witness usually suffices.
            if (!unitFeasible && best != null) probeLimit = 6;
            else if (path == Path.UNIT_FLOW && cache.scannedPatterns() > 128) probeLimit = 8;
        }

        private boolean hasSpareStock(PrimaryInputIndex<K> index) {
            for (int i = 1; i < index.keys.size(); i++) {
                if ((i & 255) == 0) PlanningCancellation.check();
                K key = index.keys.get(i);
                if (graph.stock(key) > best.usedStock().getOrDefault(key, 0L)) return true;
            }
            return false;
        }

        private void exactTagBatches(List<K> keys) {
            // Try cheaper exact batches before assigning competing tags again. Keep all tag
            // edges so that changed sibling demand cannot spend a raw item twice.
            var selected = new HashMap<K, List<CraftPattern<K>>>();
            boolean changed = false;
            for (K key : keys) {
                PlanningCancellation.check();
                var routes = graph.patternsFor(key);
                if (routes.isEmpty()) continue;
                long need = best.grossDemand().getOrDefault(key, 0L) - graph.stock(key);
                CraftPattern<K> chosen = null;
                long minimum = Sat.SAT;
                if (need > 0 && routes.size() > 1 && routes.getFirst().executionCost() > 0) {
                    for (var route : routes) {
                        if (route.executionCost() == 0 || need % route.outputAmount() != 0) continue;
                        long cost = Sat.mul(need / route.outputAmount(), route.executionCost());
                        if (cost < minimum) {
                            minimum = cost;
                            chosen = route;
                        }
                    }
                }
                changed |= chosen != null && !best.firings().containsKey(chosen);
                selected.put(key, chosen == null ? routes : List.of(chosen));
            }
            if (changed) accept(Path.UNIT_FLOW, UnitBatchDagRecovery.tryPlan(graph.withPatterns(selected),
                    keys, target, amount, shared::tryConsume, cache.lowWidthWorkBudget));
        }

        private boolean wideDirectOrder() {
            return session.requested == 0 && work > V3Replenishment.MAX_WORK && work <= MAX_DUAL_ALLOCATION_WORK;
        }

        private int repairReserve() {
            return (int) Math.min(2L * work, 2L * shared.remaining / 3);
        }

        private int allocationLimit() {
            if (work > V3MaterialSearch.MAX_GRAPH_WORK && graph.hasByproducts() && ordinary()) {
                // Beyond the replenishment probe limit, leave room to reprice one
                // orientation and redistribute the selected batches on the original stock.
                if (wideDirectOrder() && status == Status.UNRESOLVED) {
                    // Scale the initial fixed probe with the number of scanned producers.
                    // Leave enough work to change the cut and repair the batch allocation.
                    if (preferFixedRegions)
                        return Math.min(shared.remaining, Math.max(FIXED_PROBE_WORK, cache.scannedPatterns() / 2));
                    return shared.remaining - repairReserve();
                }
                // A rejected price on a tagged graph often needs a second binding
                // and a batch redistribution after the fixed pass.
                if (preferFixedRegions && session.requested == 0 && graph.hasTagConversions()
                        && status == Status.UNRESOLVED)
                    return shared.remaining - (int) Math.min(6L * work, shared.remaining / 2);
                return shared.remaining - Math.min(65_536, shared.remaining / 4);
            }
            if (!graph.hasTagConversions() || !ordinary()) return session.limit;
            return shared.remaining - Math.min(8_192, shared.remaining / 8);
        }

        private void repairInputs(Budget budget) {
            accept(Path.TAG_REPAIR, V3TagRepair.tryPlan(graph, target, amount, preview, budget,
                    cache.lowWidthWorkBudget));
            // A smaller missing list can hide a physical batch vector that fits after rebinding.
            if (best == null && baseline != null && baseline != preview)
                accept(Path.TAG_REPAIR, V3TagRepair.tryPlan(graph, target, amount, baseline, budget,
                        cache.lowWidthWorkBudget));
            if (best == null && baseline != null && policy != null)
                accept(Path.TAG_REPAIR, V3TagRepair.reserveMembers(graph, target, amount, baseline, policy,
                        work, budget, cache.lowWidthWorkBudget));
            if (best == null)
                accept(Path.TAG_REPAIR, V3TagRepair.substitute(graph, target, amount, preview, budget,
                        cache.lowWidthWorkBudget));
        }

        private void allocate() {
            attempts.add(Path.FIXED);
            int limit = best == null ? allocationLimit() : Math.min(FIXED_PROBE_WORK, shared.remaining);
            var fixed = CraftPlannerV2.allocateFixed(cache, amount, limit, DEFAULT,
                    status == Status.PROVEN_INFEASIBLE, (attempted, candidate, fixedPolicy) -> {
                        attemptedAllocation = attempted;
                        baseline = candidate;
                        policy = fixedPolicy;
                    }, this::verifyLinear);
            allocation = fixed.diagnostics();
            preview = fixed.plan();
            accept(Path.FIXED, preview);
        }

        private CraftPlan<K> verifyLinear(CraftPlan<K> linear) {
            if (session.requested != 0 || status != Status.UNRESOLVED || !ordinary()) return null;
            int charge = linear.grossDemand().size();
            for (var route : linear.firings().keySet()) {
                PlanningCancellation.check();
                charge += 1 + route.inputs().size() + route.byproducts().size();
                if (charge > shared.remaining || !V3StockSupport.ordinary(route)) return null;
            }
            return shared.tryConsume(charge) ? replay(graph, linear.firings(), target, amount) : null;
        }

        private V3MaterialSearch<K> materialSearch() {
            if (!session.inspected) {
                session.search = V3MaterialSearch.compileAdmitted(graph, target, cache.ensurePrimaryInputIndex());
                session.inspected = true;
            }
            return session.search;
        }

        private void mix() {
            var search = materialSearch();
            if (search == null) return;
            int slice = shared.remaining / 2;
            if (session.requested > 0) slice = Math.min(slice, 16_384);
            var budget = new Budget(shared, slice);
            var outcome = search.solve(amount, budget);
            attempts.add(Path.INTEGER_SEARCH);
            if (outcome.path() == Path.BULK || outcome.path() == Path.BULK_CANDIDATE) attempts.add(Path.BULK);
            cutoff |= outcome.path() == Path.CUTOFF;
            status = outcome.status();
            path = outcome.path();
            best = outcome.plan();
        }

        private ConservativeRingSearch.SearchResult<K> ringAssembly(PrimaryInputIndex<K> index) {
            if (checkedRingAssembly || work > ConservativeRingSearch.MAX_GRAPH_WORK) return null;
            checkedRingAssembly = true;
            var assembly = ConservativeRingSearch.candidateAssembly(graph, index, target, amount, true);
            if (assembly == null) return null;
            attempts.add(Path.RING);
            return ConservativeRingSearch.tryPlanWithCertificate(graph, index, assembly, amount, shared::tryConsume, true);
        }

        private void joint() {
            var index = cache.ensurePrimaryInputIndex();
            var ring = ringAssembly(index);
            if (ring != null) {
                accept(Path.RING, ring.plan());
                if (ring.optimal()) return;
            }
            // The entry scan includes side outputs. Above this limit the partition
            // would decline in markProducers, before solving a single component.
            if (session.search == null && work > V3MaterialSearch.MAX_GRAPH_WORK
                    && !V3BulkMix.admitsJoint(index) && V3JointComponents.admits(graph, target, index)) {
                int scan = index.keys.size() + index.patternCount + index.inputCount;
                // Use at most the initial charge of the rejected partition.
                if (work <= 4 * scan && shared.remaining / 2 >= Math.max(scan, V3BulkMix.MIN_ASSEMBLY_WORK)
                        && shared.tryConsume(scan))
                    assemblyBound = InfeasibilityCertificate.assemblySupplyBound(graph, target, amount, index);
                if (assemblyBound != null) {
                    attempts.add(Path.CAPACITY);
                    path = Path.CAPACITY;
                    status = Status.PROVEN_INFEASIBLE;
                    if (session.requested == 0 && shared.remaining >= 2 * scan
                            && JointProductExactCoverRecovery.hasBoundedFootprint(graph, target, amount)) {
                        var extra = Map.of(assemblyBound.raw(), assemblyBound.minimum());
                        attempts.add(Path.COVER);
                        var covered = JointProductExactCoverRecovery.tryBoundedCover(
                                graph.withAdditionalOrdinaryStock(extra), target, amount,
                                new Budget(shared, shared.remaining / 2)::spend);
                        if (covered != null) {
                            var shortage = MissingRefinement.suppliedPlan(graph, covered, extra, covered);
                            if (!shortage.feasible()) best = shortage;
                        }
                    }
                    return;
                }
            } else if (session.search == null && (V3BulkMix.admitsJoint(index)
                    || V3JointComponents.admits(graph, target, index))) {
                attempts.add(Path.BULK);
                int limit = shared.remaining / 2;
                // One small component search can settle the whole assembly. Partial
                // requests still reserve the other half for quantity probes.
                if (!session.allowsPartial() && limit < 4_096 && V3JointComponents.admits(graph, target, index))
                    limit = Math.min(4_096, shared.remaining - shared.remaining / 4);
                var joint = session.requested > 0
                        ? V3JointComponents.feasible(graph, target, amount, index, new Budget(shared, limit))
                        : V3JointComponents.solve(graph, target, amount, index, new Budget(shared, limit));
                if (joint != null) {
                    accept(joint.optimal() ? Path.BULK : Path.BULK_CANDIDATE, joint.plan());
                    if (best != null) return;
                }
            }
            if (JointProductExactCoverRecovery.hasBoundedFootprint(graph, target, amount)) {
                attempts.add(Path.COVER);
                accept(Path.COVER, JointProductExactCoverRecovery.tryBoundedCover(graph, target, amount, shared::tryConsume));
                if (best != null) return;
            }
            boolean tryJoint = !attempts.contains(Path.JOINT_OUTPUT);
            if (work > V3MaterialSearch.MAX_GRAPH_WORK) {
                if (priced != null) accept(Path.PRICED, priced);
                else if (!attempts.contains(Path.PRICED)) price();
                // A price policy for the next bit may miss the split used by
                // the previous one. Reuse that split when a full pass no longer fits.
                if (best == null && amount > session.plannedAmount && amount < session.requested
                        && session.planned != null && shared.remaining < work) {
                    accept(Path.QUANTITY, V3LotExtension.extend(graph, target, amount,
                            session.plannedAmount, session.planned, new Budget(shared, shared.remaining)));
                    if (best != null) return;
                }
                if (best == null && shared.remaining > 0) {
                    presolved();
                    if (best != null || status == Status.PROVEN_INFEASIBLE) return;
                }
                if (partialAssemblyStock()) {
                    // In a wide assembly a single co-product pass can cover many siblings.
                    // Compare it with the priced plan, which may use buffered intermediates.
                    if (graph.patternsFor(target).getFirst().inputs().size() >= WIDE_ASSEMBLY_INPUTS) {
                        // Repeat only if this smaller slice ran out before it could finish.
                        tryJoint = jointCandidate(shared.remaining / 4);
                        if (best != null) return;
                    }
                    var ranked = stockFirst();
                    // A different orientation exposes conversions that withdrawals from a priced
                    // DAG cannot reach. Keep the cheaper incumbent intact while probing that seed.
                    if (ranked != null && ranked.plan().feasible() && ranked.diagnostics().cycleCuts() > 0)
                        cyclicSeed = ranked.plan();
                }
            }
            if (best == null) {
                tryCycleOrientationPortfolio();
                if (best == null && tryJoint) {
                    // Keep the fixed allocator available when a greedy expansion hits its limit.
                    int reserve = wideDirectOrder() ? repairReserve() : Math.min(4_096, shared.remaining / 4);
                    cutoff |= jointCandidate(shared.remaining - reserve);
                }
            }
            // On small orders the first full expansion can spend orders of magnitude more
            // than a stocked route. Charge one ranking step per pattern in the shared index.
            if (path == Path.JOINT_OUTPUT && work > V3MaterialSearch.MAX_GRAPH_WORK
                    && singleBatchTarget()) stockFirst();
        }

        private boolean jointCandidate(int allowance) {
            attempts.add(Path.JOINT_OUTPUT);
            var budget = new Budget(shared, allowance);
            accept(Path.JOINT_OUTPUT, V3RoutePolicy.tryPlan(graph, target, amount, budget));
            return budget.refused;
        }

        /** Try additional V3-owned cycle cuts independently of any incumbent. */
        private void tryCycleOrientationPortfolio() {
            if (!ordinary() || !graph.hasByproducts() || status == Status.PROVEN_INFEASIBLE
                    || work > CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK) return;
            if (work <= V3CycleOrientationSearch.MAX_GRAPH_WORK && shared.remaining >= 8_192) {
                attempts.add(Path.CYCLE_ORIENTATION);
                int allowance = Math.min(16_384, shared.remaining / 3);
                if (allowance < work) {
                    cutoff = true;
                } else {
                    var result = V3CycleOrientationSearch.searchAdmitted(
                            graph, target, amount, null, new Budget(shared, allowance), 8,
                            cache.ensurePrimaryInputIndex(), work);
                    cutoff |= result.cutoff();
                    accept(Path.CYCLE_ORIENTATION, result.plan());
                }
            }
        }

        // Pricing an entire batch with one policy can miss partial inventory on multiple
        // direct ingredients. Compare a stock-aware allocation on those assemblies.
        private boolean partialAssemblyStock() {
            var routes = graph.patternsFor(target);
            if (routes.size() != 1) return false;
            var assembly = routes.getFirst();
            long deficit = amount - graph.stock(target);
            if (deficit <= assembly.outputAmount()) return false;
            long batches = Sat.ceilDiv(deficit, assembly.outputAmount());
            K partial = null;
            for (var input : assembly.inputs()) {
                PlanningCancellation.check();
                long available = graph.stock(input.key());
                if (available <= 0 || available >= Sat.mul(input.amount(), batches)) continue;
                if (partial != null && !partial.equals(input.key())) return true;
                partial = input.key();
            }
            return false;
        }

        private PlanningResult<K> stockFirst() {
            if (!shared.tryConsume(cache.scannedPatterns())) return null;
            attempts.add(Path.RANKED);
            var ranked = CraftPlannerV2.allocateFixed(cache, amount, Math.min(65_536, shared.remaining), STOCK_FIRST);
            accept(Path.RANKED, ranked.plan());
            if (best == ranked.plan()) allocation = ranked.diagnostics();
            return ranked;
        }

        // Try a necessary input bound before spending the quantity search on an impossible
        // top amount. The witness is for the smaller request only. The full request still
        // returns its own shortage preview, and no failed projection changes the binary walk.
        private boolean tryJointMaximum() {
            long upper = V3FrontierLimit.upper(graph, target, amount, new Budget(shared, shared.remaining / 16));
            if (upper <= 0 || upper >= amount) return false;
            attempts.add(Path.JOINT_OUTPUT);
            var budget = new Budget(shared, shared.remaining - Math.max(work, shared.remaining / 4));
            var plan = V3RoutePolicy.tryPlan(graph, target, upper, budget);
            cutoff |= budget.refused;
            if (plan == null) return false;
            session.remember(upper, plan);
            if (session.plannedAmount != upper) return false;
            session.maximum = upper;
            session.triedQuantity = true;
            status = Status.PROVEN_INFEASIBLE;
            path = Path.CAPACITY;
            attempts.add(path);
            return true;
        }

        private boolean canPriceWideClosure() {
            return graph.hasByproducts() && work > FeasibleConsumptionOptimizer.PRIMARY_MIN_GRAPH_WORK
                    && shared.remaining >= 4L * work;
        }

        private boolean proveWideSupplyGap() {
            return (session.requested == 0 || session.requested == amount) && amount > 1 && graph.hasTagConversions()
                    && work <= MAX_DUAL_ALLOCATION_WORK && shared.remaining >= 2L * work
                    && V3SupplyPotential.provesShortage(graph, target, amount, new Budget(shared, 2_048));
        }

        /**
         * The wide reachability check and the supply model both read the complete
         * closure. A verified supply plan already establishes reachability. Keep
         * that witness while the normal fixed and regional paths compare costs.
         */
        private V3SparseSupply.Conflict<K> prepareSupplyAlternative() {
            if (supplyAlternative != null || shared.remaining < 3L * work) return null;
            // Called for a fixed order or the first full quantity only.
            // Smaller probes never rebuild the stock-dependent dictionary.
            int initial = shared.remaining / 2;
            // Continue pivoting only while two full scans still fit.
            int extra = cache.hasInputFreeProducer ? Math.max(0, shared.remaining - 2 * work - initial) : 0;
            var budget = new Budget(shared, initial + extra);
            supplyPath = Path.MATERIAL_BALANCE;
            attempts.add(supplyPath);
            var mode = cache.hasInputFreeProducer ? V3SparseSupply.Mode.ORDINARY
                    : session.requested == amount ? V3SparseSupply.Mode.PARTIAL : V3SparseSupply.Mode.TRACE;
            var result = V3SparseSupply.propose(graph, cache.ensurePrimaryInputIndex(), amount, budget, extra, mode);
            if (result == null) return null;
            quantitySupport = result.support();
            supplyAlternative = result.plan();
            // Charge at least the normal entry scan for an entire supply pass,
            // including the patterns rejected by startup and availability.
            if (supplyAlternative != null && budget.used < work) budget.spend(work - budget.used);
            return result.conflict();
        }

        // A rejected price can supply a small union of alternatives. Keep it alongside
        // the fixed allocation and the joint search on the original graph.
        private void priceWideClosure() {
            var primary = primaryPrice();
            priced = primary == null ? null : primary.plan();
            if (priced != null) return;
            // An unavailable price is only a scheduling hint. Confirm a shortage against
            // the uncut graph. The default allocator still builds a usable missing-items plan.
            boolean shortage = proveWideSupplyGap();
            // When primary pricing has no policy and stock is the only boundary,
            // disjoint rings can settle the order without either sparse dictionary.
            // Keep the ordinary orientation comparison for non-optimal witnesses.
            if (!shortage && primary == null && !cache.hasInputFreeProducer && best == null) {
                var ring = ringAssembly(cache.ensurePrimaryInputIndex());
                if (ring != null) {
                    if (!ring.optimal()) tryRankedOrientation();
                    accept(Path.RING, ring.plan());
                    return;
                }
            }
            // Without a representable target column the sparse supply queue
            // cannot leave its root. Let the joint expansion handle wide bills
            // before spending any remaining work on a shortage proof in finish().
            var roots = graph.patternsFor(target);
            boolean oversizedAssembly = roots.size() == 1 && !V3SupplyColumns.fitsSlots(roots.getFirst());
            var conflict = shortage || oversizedAssembly ? null : prepareSupplyAlternative();
            checkedReachability = supplyAlternative != null
                    || !shortage && shared.remaining >= 3L * work && shared.tryConsume(work);
            if (shortage || supplyAlternative == null && checkedReachability && InfeasibilityCertificate.proveWideShortage(
                    graph, target, amount, null, cache.ensurePrimaryInputIndex())) {
                path = Path.CAPACITY;
                attempts.add(path);
                status = Status.PROVEN_INFEASIBLE;
                return;
            }
            // With a free boundary, repricing a smaller quantity can reuse
            // the fixed allocator. Reserve its pass as well as the two scans.
            if (session.requested == amount && cache.hasInputFreeProducer && supplyAlternative == null
                    && supplyPath == Path.MATERIAL_BALANCE && shared.remaining < 3L * work) return;
            if (best == null && supplyAlternative == null && shared.remaining > 2L * work) {
                // After a failed price or sparse allocation, try joining returns.
                // Bound discovery to a pass in each direction. A funded return
                // can use the rest for integer settlement and dispatch proofs.
                // Keep two passes for the fixed regions in either case.
                var completion = new Budget(shared, shared.remaining - 2 * work);
                var joined = completion.slice(2 * work);
                // Every extension closes a primary-input path back to its anchor.
                if (V3ProducibilityOrientationSearch.mayContainCycle(cache.ensurePrimaryInputIndex(), joined)) {
                    attempts.add(Path.JOINED_SUPPLY);
                    supplyAlternative = V3SeedExchange.tryPlan(graph, target, amount, cache.consumptionIndex,
                            cache.ensurePrimaryInputIndex(), completion);
                    if (supplyAlternative == null && conflict != null && !completion.refused)
                        supplyAlternative = V3NestedSupply.repair(graph, target, amount, conflict, completion);
                    if (supplyAlternative == null && !completion.refused)
                        supplyAlternative = V3JoinedSupply.solve(graph, target, amount, joined, completion);
                    if (supplyAlternative == null && conflict != null && conflict.mix() != null && !completion.refused)
                        supplyAlternative = V3JoinedSupply.mixed(graph, target, amount, conflict.mix(), completion);
                    if (supplyAlternative == null && conflict != null && conflict.hasJointReturn() && !completion.refused)
                        supplyAlternative = V3SparseSupply.returnTarget(graph, cache.ensurePrimaryInputIndex(), amount, completion);
                    if (supplyAlternative != null) {
                        supplyPath = Path.RING;
                        attempts.add(supplyPath);
                    }
                }
            }
            boolean compact = work <= V3Replenishment.MAX_WORK;
            if (primary != null) {
                preferFixedRegions = true;
                // Joint production can cover many siblings with a single expansion. Try the
                // cheap policies now, before a failed fixed allocation can exhaust the request.
                attempts.add(Path.JOINT_OUTPUT);
                var greedy = new Budget(shared, Math.min(work, shared.remaining / 4));
                accept(Path.JOINT_OUTPUT, V3RoutePolicy.tryGreedy(graph, target, amount, greedy));
                cutoff |= greedy.refused;
                if (best != null) {
                    if (compact && shared.remaining > 3L * work) comparePriceRegion(primary.graph());
                    return;
                }
            }
            // With an input-free boundary the sparse allocation already
            // reserved a fixed pass. Otherwise protect both orderings.
            // For one batch the cover search builds the refill preview first.
            int fixedReserve = cache.hasInputFreeProducer ? work : 2 * work;
            int proofLimit = Math.min(shared.remaining / 2, shared.remaining - fixedReserve);
            if (!oversizedAssembly && proofLimit > 0 && session.requested == 0 && best == null && supplyAlternative == null
                    && (!singleBatchTarget() || consumesTarget() || cache.hasInputFreeProducer)) {
                // A short feedback check and a complete stock valuation compete
                // for the same work. Keep the reserved allocation passes intact.
                if (proofLimit < 2L * work && materialShortage(proofLimit / 2, true)) return;
                if (materialShortage(Math.min(proofLimit, shared.remaining - fixedReserve), false, fixedReserve)) return;
            }
            if (primary == null) return;
            allocate();
            boolean triedCombined = best == null && wideDirectOrder() && allocation.searchCutoff()
                    && shared.remaining > 2L * work;
            if (triedCombined) {
                // A small union can solve the bottleneck without ranking the full closure.
                // Otherwise spend the reserve on an independent cut before other orderings.
                var combined = priceRegion(primary.graph(), shared.remaining / 2, true);
                if (combined != null && combined.feasible()) {
                    priced = combined;
                    tryAllocationOrder(CraftPlannerV2.AllocationOrder.PRODUCIBLE);
                    if (best == null) accept(Path.REGION, priced);
                    return;
                }
                tryRankedOrientation();
                if (best != null) {
                    preferFixedRegions = false;
                    return;
                }
                // After a failed cut, reassign the scarce stock in the existing
                // orientation before compiling two more full orderings.
                if (rankedFullGraph && preview.missing().size() > 1
                        && preview.firings().size() > FeasibleConsumptionOptimizer.MAX_PROBES) {
                    attempts.add(Path.REGION);
                    var budget = new Budget(shared, Math.min(work, shared.remaining));
                    accept(Path.REGION, V3NeighborhoodRepair.reroute(graph, target, amount, preview,
                            cache.defaultPreparation(), budget));
                    if (best != null) return;
                    if (!budget.refused) reroutedPreview = preview;
                }
            }
            if (best == null) {
                boolean seeded = allocation.cycleCuts() > 0 && !graph.hasSameOrdinaryStock(Map.of());
                // After an unsuccessful redistribution the unseeded ordering has
                // already failed on the full graph. Start with stocked alternatives.
                boolean rerouted = reroutedPreview != null && session.requested == 0;
                if (rerouted) {
                    if (shared.remaining < work && recoverSupply(V3SupplyProjection.Scope.LOCAL)) return;
                    if (seeded) tryAllocationOrder(STOCK_FIRST);
                    if (best != null) return;
                    var scope = preview.usedStock().size() > preview.missing().size()
                            ? V3SupplyProjection.Scope.EXPANDED : V3SupplyProjection.Scope.LOCAL;
                    if (recoverSupply(scope)) return;
                }
                tryAllocationOrder(CraftPlannerV2.AllocationOrder.PRODUCIBLE);
                // A cut may hide the only stocked route even when the failed preview
                // consumed nothing. Inspect the inventory rather than that preview.
                if (best == null && !rerouted && seeded) tryAllocationOrder(STOCK_FIRST);
            }
            if (compact && best == null && shared.remaining > 3L * work) {
                accept(Path.REGION, priceRegion(primary.graph(), shared.remaining / 2, false));
                if (best != null) {
                    preferFixedRegions = false;
                    return;
                }
            }
            if (!triedCombined) comparePriceRegion(primary.graph());
            // Coupled shortages can share a cheaper supplier even if a direct
            // order already has one verified alternative to compare at finish().
            boolean coupled = preview != null && preview.missing().size() > 1;
            boolean split = !compact && best == null && !attempts.contains(Path.SUPPLY)
                    && (session.requested == amount || session.requested == 0 && (supplyAlternative == null || coupled));
            if (best == null && shared.remaining > 2L * work) {
                int reserve = Math.max(work, shared.remaining / 4);
                if (split) reserve = Math.max(reserve, MAX_COST_WORK);
                var budget = new Budget(shared, shared.remaining - reserve);
                accept(Path.JOINT_OUTPUT, V3RoutePolicy.trySupported(graph, target, amount, budget));
                cutoff |= budget.refused;
            }
            if (split && best == null && recoverSupply(V3SupplyProjection.Scope.LOCAL)) return;
            // Many simultaneous deficits often indicate a bad cut. Solve the
            // existing orientation before another full ranking spends its reserve.
            if (best == null && preview != null && session.requested == 0 && status == Status.UNRESOLVED
                    && allocation.cycleCuts() > 0 && preview.missing().size() > 16
                    && work <= V3Replenishment.MAX_WORK && shared.remaining <= 5L * work) {
                attempts.add(Path.REGION);
                var budget = new Budget(shared, (int) Math.min(4L * work, 3L * shared.remaining / 4));
                accept(Path.REGION, V3BatchProjection.solve(graph, target, amount, preview,
                        cache.defaultPreparation(), budget, V3BatchProjection.Mode.EXPANDED));
                projectedPreview = preview;
                cutoff |= budget.refused;
            }
            if (best == null && priced == null && status == Status.UNRESOLVED
                    && (session.requested == 0 || session.requested == amount)) {
                var recovered = recoverIndexedSupply();
                if (recovered != null) priced = recovered;
            }
        }

        private CraftPlan<K> recoverIndexedSupply() {
            if (triedIndexedSupply || !cache.consumptionIndex.isCompiled() || shared.remaining < 16_384)
                return null;
            triedIndexedSupply = true;
            var idx = cache.consumptionIndex.get(graph, target);
            if (idx == null || idx.keyId(target) < 0) return null;
            var inv = cache.consumptionIndex.ordinaryInventory(idx);
            int limit = Math.min(Math.max(MAX_COST_WORK, work), shared.remaining / 2);
            return V3SupplyPrices.recoverIndexed(graph, idx, target, amount, inv, new Budget(shared, limit));
        }

        // A feasible allocation and a combined price policy can admit different
        // substitutions. Keep both starting points until the cost search finishes.
        private void comparePriceRegion(CraftGraph<K> reduced) {
            var regional = priceRegion(reduced, best == null ? 0 : shared.remaining / 2, true);
            if (best == null) accept(Path.REGION, regional);
            else if (regional != null && regional.feasible()) priced = regional;
        }

        private CraftPlan<K> priceRegion(CraftGraph<K> reduced, int reserve, boolean fixed) {
            attempts.add(Path.REGION);
            return region(reduced, reserve, null, fixed);
        }

        private void tryAllocationOrder(CraftPlannerV2.AllocationOrder order) {
            if (!shared.tryConsume(cache.scannedPatterns())) return;
            attempts.add(Path.RANKED);
            var ranked = CraftPlannerV2.allocateFixed(cache, amount, Math.min(FIXED_PROBE_WORK, shared.remaining), order);
            accept(Path.RANKED, ranked.plan());
        }

        private FeasibleConsumptionOptimizer.PrimaryResult<K> primaryPrice() {
            // Primary-output prices are cheap on large closures with stocked intermediates.
            // The rejected policies can still supply a small union for an integer allocation.
            attempts.add(Path.PRICED);
            var pricing = new Budget(shared, Math.min(FeasibleConsumptionOptimizer.PRIMARY_MAX_WORK,
                    shared.remaining / 2));
            // Admission excluded stateful routes, so both passes visit the same primary
            // producers. Keep one topology and enable side supply only during improvement.
            var primary = FeasibleConsumptionOptimizer.primaryPlan(graph, target, amount,
                    cache.consumptionIndex, pricing::spend);
            cutoff |= pricing.refused;
            return primary;
        }

        private void price() {
            var primary = primaryPrice();
            if (primary != null) {
                if (primary.plan() != null) accept(Path.PRICED, primary.plan());
                else {
                    attempts.add(Path.REGION);
                    accept(Path.REGION, region(primary.graph()));
                }
            }
        }

        /** Reduced regions have their own inventory. Their failure cannot prove anything about the full graph. */
        private CraftPlan<K> region(CraftGraph<K> reduced) {
            return region(reduced, 0, null);
        }

        // Only a replenishment keeps every original route. An optimization projection must
        // compute its own index, capacities and orientation, even when it has the same size.
        private CraftPlan<K> region(CraftGraph<K> reduced, int reserve, Map<K, Long> supplied) {
            return region(reduced, reserve, supplied, preferFixedRegions);
        }

        private CraftPlan<K> region(CraftGraph<K> reduced, int reserve, Map<K, Long> supplied, boolean fixed) {
            var local = new CraftPlannerV2.PlanningSession<K>();
            if (supplied != null) local.prepareSupplyProbe(cache, reduced, supplied);
            int size = local.reachableWork(reduced, target);
            int charge = supplied == null ? size : supply.charge();
            if (size > Math.min(FeasibleConsumptionOptimizer.PRIMARY_MAX_REGION_WORK,
                    CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK) || charge > shared.remaining - reserve
                    || !shared.tryConsume(charge)) return null;
            if (FeasibleConsumptionOptimizer.TRACE && Integer.toString(target.hashCode()).equals(
                    System.getProperty("thunderbolt.feasibleOptimizationTraceTarget")))
                System.err.println("region size=" + size + " scanPatterns=" + local.scannedPatterns()
                        + " dag=" + (local.ordinaryDag() != null) + " graphWork=" + work
                        + " regionCostRemaining=" + regionCostRemaining);
            if (local.ordinaryDag() != null && !Boolean.getBoolean("thunderbolt.plannerV3.skipRegionDag"))
                return OrdinaryDagPlanner.tryPlan(reduced, target, amount, local.ordinaryDag());
            // When the full price policies failed together, keep the smaller withdrawal
            // regions cheap. Full stock overlays still need their own material and cycle passes.
            if (fixed && supplied == null) return fixedRegion(local, size, reserve, null, true);
            if (reduced.hasByproducts() && size <= V3ProducibilityOrientationSearch.MAX_GRAPH_WORK) {
                // Whole-batch rounding matters most when one target batch suffices. Reject
                // only this withdrawal, keeping the incumbent and subsequent cost probes.
                if (supplied == null && best != null && size <= V3MaterialSearch.MAX_GRAPH_WORK
                        && local.scannedPatterns() <= V3SupplyBounds.MAX_PATTERNS
                        && (work <= V3Replenishment.MAX_WORK || shared.remaining > work)
                        && size <= (shared.remaining - reserve) / 2 && singleBatchTarget() && shared.tryConsume(size)) {
                    var bounds = V3SupplyBounds.compile(reduced, local.ensurePrimaryInputIndex(), amount);
                    if (bounds != null && bounds.impossible(Map.of()))
                        return new CraftPlan<>(false, false, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, false);
                }
                int available = Math.max(0, shared.remaining - reserve);
                int allowance = Math.min(16_384, available / 2);
                if (allowance > 0) {
                    attempts.add(Path.PRODUCIBILITY_ORIENTATION);
                    var result = V3ProducibilityOrientationSearch.searchRegion(reduced, target, amount,
                            local.ensurePrimaryInputIndex(), new Budget(shared, allowance));
                    if (result.plan() != null) return result.plan();
                }
            }
            // Avoid repeatedly enumerating wide regions of a much larger closure.
            if (!Boolean.getBoolean("thunderbolt.plannerV3.skipRegionMaterial")
                    && size <= V3MaterialSearch.MAX_GRAPH_WORK && (work <= V3MaterialSearch.MAX_GRAPH_WORK
                    || local.scannedPatterns() <= V3MaterialSearch.MAX_COST_PATTERNS)) {
                var search = supplied == null
                        ? V3MaterialSearch.compileAdmitted(reduced, target, local.ensurePrimaryInputIndex())
                        : session.search == null ? null : session.search.withSupply(reduced, supplied);
                if (FeasibleConsumptionOptimizer.TRACE && Integer.toString(target.hashCode()).equals(
                        System.getProperty("thunderbolt.feasibleOptimizationTraceTarget")))
                    System.err.println("region materialSearch=" + (search != null));
                if (search != null) {
                    var result = search.solve(amount, new Budget(shared,
                            Math.min(8_192, (shared.remaining - reserve) / 4)));
                    CraftPlan<K> materialPlan = result.plan();
                    if (materialPlan != null && amount <= MAX_COST_AMOUNT
                            && Boolean.getBoolean("thunderbolt.plannerV3.experimentalRegionCostSearch")
                            && regionCostRemaining > 0) {
                        int allowance = Math.min(regionCostRemaining,
                                Math.max(0, (shared.remaining - reserve) / 4));
                        if (allowance > 0) {
                            attempts.add(Path.REDUCED);
                            var costBudget = new Budget(shared, allowance);
                            var costResult = search.reduceCost(amount, materialPlan, costBudget);
                            regionCostRemaining -= costBudget.used;
                            if (costResult.plan() != null && costResult.plan().feasible())
                                materialPlan = costResult.plan();
                        }
                    }
                    if (FeasibleConsumptionOptimizer.TRACE && Integer.toString(target.hashCode()).equals(
                            System.getProperty("thunderbolt.feasibleOptimizationTraceTarget")) && materialPlan != null)
                        System.err.println("region material path="+result.path()+" status="+result.status()+
                                " cost="+materialPlan.executionCount()+" items="+materialPlan.itemsProcessed());
                    if (materialPlan != null) return materialPlan;
                    if (supplied != null && result.status() == Status.PROVEN_INFEASIBLE) return preview;
                }
            }
            if (reduced.hasByproducts()) {
                int allowance = Math.min(16_384, Math.max(0, (shared.remaining - reserve) / 4));
                if (allowance >= size) {
                    attempts.add(Path.CYCLE_ORIENTATION);
                    var cycleCandidate = V3CycleOrientationSearch.searchAdmitted(
                            reduced, target, amount, best, new Budget(shared, allowance), 12,
                            local.ensurePrimaryInputIndex(), size);
                    if (cycleCandidate.plan() != null) return cycleCandidate.plan();
                }
            }
            return fixedRegion(local, size, reserve, supplied, false);
        }

        private CraftPlan<K> fixedRegion(CraftPlannerV2.PlanningSession<K> local, int size, int reserve,
                Map<K, Long> supplied, boolean narrow) {
            local.refineMissing = local.optimizeFeasible = false;
            local.searchWorkBudget = shared;
            local.lowWidthWorkBudget = cache.lowWidthWorkBudget;
            local.resolutionWorkBudget = cache.resolutionWorkBudget;
            local.fallbackWorkBudget = cache.fallbackWorkBudget;
            int limit = narrow ? FIXED_PROBE_WORK : 32_768;
            if (supplied != null) limit = Math.min(size, 1_024);
            int allowance = Math.min(limit, (shared.remaining - reserve) / 4);
            var fixed = CraftPlannerV2.allocateFixed(local, amount, allowance, DEFAULT);
            // A default cut can remove a usable conversion. Retry only failed cyclic regions,
            // using their actual inventory and the same request-wide work counter.
            // Re-ranking a large region with many shortages crowds out other withdrawals.
            if ((supplied == null || size <= V3MaterialSearch.MAX_GRAPH_WORK)
                    && !fixed.plan().feasible() && fixed.diagnostics().cycleCuts() > 0
                    && (narrow || path == Path.RANKED || size <= V3MaterialSearch.MAX_GRAPH_WORK
                            || fixed.plan().missing().size() == 1)
                    && size <= shared.remaining - reserve && shared.tryConsume(size)) {
                var ranked = CraftPlannerV2.allocateFixed(local, amount,
                        Math.min(narrow ? FIXED_PROBE_WORK : 32_768, (shared.remaining - reserve) / 4), STOCK_FIRST);
                if (ranked.plan().feasible()) return ranked.plan();
            }
            return fixed.plan();
        }

        private void accept(Path source, CraftPlan<K> candidate) {
            if (candidate == null || !candidate.supported() || !candidate.feasible() || !candidate.missing().isEmpty())
                return;
            if (best == candidate) return;
            if (source == Path.OPTIMIZED && path == Path.SMALL_SEARCH && graph.hasByproducts()) {
                // A regional allocator can include a startup reserve in gross demand. Keep the
                // small search's physical accounting and all-orders guarantee after optimization.
                candidate = replaySmall(graph.withStockLimits(candidate.usedStock()), candidate.firings(), target, amount);
                if (candidate == null) return;
            }
            if (best != null && new PlanImprovement<>(best).improvedCost(candidate) == null) return;
            best = candidate;
            path = source;
        }

        private long optimizationAllowance() {
            return Math.min(FeasibleConsumptionOptimizer.MAX_NANOS - cache.consumptionOptimizationNanos,
                    PlanningCancellation.remainingNanos(Long.MAX_VALUE) / 2);
        }

        private void improve(CraftPlan<K> original) {
            long allowance = optimizationAllowance();
            int left = Math.min(probeLimit,
                    FeasibleConsumptionOptimizer.MAX_V3_PROBES - cache.consumptionOptimizationProbes);
            if (allowance <= 0 || left <= 0) return;
            long started = System.nanoTime();
            try (var ignored = PlanningCancellation.limitOptionalWork(allowance)) {
                // Enumerating quantities is ineffective on large batches. Let a single
                // fixed allocation compete with the tight-balance witness before local probes.
                if (amount > MAX_COST_AMOUNT && session.search != null && preview == null
                        && cache.scannedPatterns() <= V3MaterialSearch.MAX_COST_PATTERNS) {
                    allocate();
                    left = Math.min(left, 8);
                }
                if (graph.patternsFor(target).size() >= 2) {
                    if (FeasibleConsumptionOptimizer.targetOnlyBound(graph, target, amount, best)) return;
                    attempts.add(Path.BATCH);
                    var mixed = TwoRouteBatchOptimizer.solve(graph, target, amount, best, shared::tryConsume);
                    if (mixed.status() == BatchOptimizationResult.Status.UNSUPPORTED)
                        mixed = MultiRouteBatchOptimizer.solve(graph, target, amount, best, shared::tryConsume);
                    accept(Path.BATCH, mixed.plan());
                    if (OptionalPlanningStages.canSkipGeneralOptimization(graph, target, best, mixed)) return;
                    var single = WeightedSingleLeafBatchOptimizer.solve(graph, target, amount, best, shared::tryConsume);
                    accept(Path.BATCH, single.plan());
                    if (single.status() == BatchOptimizationResult.Status.COMPLETE && graph.stock(target) == 0) return;
                }
                if (amount <= MAX_COST_AMOUNT && work <= V3MaterialSearch.MAX_GRAPH_WORK
                        && cache.scannedPatterns() <= V3MaterialSearch.MAX_COST_PATTERNS && materialSearch() != null) {
                    attempts.add(Path.REDUCED);
                    var slice = new Budget(shared, Math.min(MAX_COST_WORK, shared.remaining / 3));
                    var result = session.search.reduceCost(amount, best, slice);
                    accept(Path.REDUCED, result.plan());
                    // Only a completed pass over the full material closure can replace
                    // general cost probes. A failed replay or cutoff leaves the reserve intact.
                    if (result.completed()) return;
                    if (preview == null && shared.remaining > 0) allocate();
                }
                attempts.add(Path.OPTIMIZED);
                var search = new V3CostSearch<>(graph, target, amount, cache, attempts, left,
                        (reduced, reserve, fixed) -> region(reduced, reserve, null, fixed),
                        (source, candidate) -> {
                            accept(source, candidate);
                            return best;
                        });
                try {
                    search.run(best, cyclicSeed != null ? cyclicSeed : best, priced, original, path,
                            preferFixedRegions, preview != null);
                } finally {
                    probes += search.probes;
                    improvements += search.improvements;
                }
            } catch (PlanningCancellation.OptionalWorkLimit stop) {
                // Keep the last complete witness. Interrupts and external deadlines propagate.
            } finally {
                long elapsed = Math.max(0L, System.nanoTime() - started);
                optimizationNanos += elapsed;
                cache.consumptionOptimizationNanos += elapsed;
                cache.consumptionOptimizationProbes += probes;
            }
        }

        private boolean materialShortage(int limit, boolean quick) {
            return materialShortage(limit, quick, shared.remaining);
        }

        private boolean materialShortage(int limit, boolean quick, int reserve) {
            if (triedPotential || session.requested != 0 || limit <= 0 || !ordinary()) return false;
            // Outside the admitted closure, retain the existing leaf bounds
            // for single-output graphs. Only joint supply needs a separate
            // traversal of the complete side-output index.
            boolean truncated = work > CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK;
            if ((truncated || quick) && !graph.hasByproducts()) return false;
            triedPotential = !quick;
            var budget = new Budget(shared, quick ? Math.min(limit, shared.remaining / 2) : limit);
            boolean sparse = truncated || budget.remaining() < 2L * work;
            boolean proved = quick
                    ? V3SparsePotential.quick(graph, target, amount, budget)
                    : V3SparsePotential.proveNonGrowing(graph, target, amount, budget, sparse, truncated);
            // A complete pass can spend its entire allowance on a wide
            // stock valuation. If the sparse objective has not run, price
            // each additional row against the unreserved work still left.
            if (!proved && !quick && !sparse && shared.remaining > reserve) {
                proved = V3SparsePotential.reprice(graph, target, amount, new Budget(shared, shared.remaining - reserve));
            }
            if (!proved) return false;
            status = Status.PROVEN_INFEASIBLE;
            path = Path.CAPACITY;
            attempts.add(path);
            return true;
        }

        private CraftPlan<K> finish() {
            if (supplyAlternative != null && status != Status.PROVEN_INFEASIBLE) {
                if (!best.feasible()) best = null;
                accept(supplyPath, supplyAlternative);
            }
            if (best.feasible()) {
                status = Status.FEASIBLE;
            } else if (status != Status.PROVEN_INFEASIBLE) {
                materialShortage(shared.remaining, false);
                if (cutoff && status != Status.PROVEN_INFEASIBLE) {
                    path = Path.CUTOFF;
                    best = CraftPlannerV2.markBudgetExhausted(best);
                }
            }
            // A single immutable high-water mark bounds retention across a binary search.
            if (shared.remaining < allowance) session.remember(amount, best);
            return best;
        }

        Result<K> solve() {
            int available = shared.remaining;
            plan();
            int consumed = available - shared.remaining;
            long elapsed = Math.max(0L, System.nanoTime() - start);
            var diagnostics = allocation;
            if (diagnostics == null) {
                int runs = attempts.isEmpty() ? 0 : 1;
                diagnostics = DeterministicCatalystDag.deterministicDiagnostics(work, session.limit, fallback,
                        cache.scannedItems(), cache.scannedPatterns(), cache.scannedInputs(), runs,
                        reused ? 0 : runs, reused ? runs : 0, path == Path.DAG ? elapsed : 0L, elapsed);
            }
            diagnostics = diagnostics.withAdditionalSearchWork(consumed - diagnostics.consumedSearchBudget(),
                    elapsed, cutoff).withOptionalWork(supply == null ? 0 : supply.probes,
                            supply == null ? 0 : supply.improvements, supply == null ? 0L : supply.nanos,
                            probes, improvements, optimizationNanos, elapsed);
            return new Result<>(new PlanningResult<>(best, diagnostics), path, status, consumed, Collections.unmodifiableSet(attempts));
        }
    }

    /** The ordinary result must represent exact totals even when several patterns share an output. */
    static <K> CraftPlan<K> replay(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts, K target, long amount) {
        return replay(graph, counts, target, amount, false);
    }

    static <K> CraftPlan<K> replay(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts, K target, long amount,
            boolean allowLeafMissing) {
        if (!boundedOutputs(counts)) return null;
        var plan = allowLeafMissing ? MaterialDagReplay.tryLeafMissingPlan(graph, counts, target, amount)
                : MaterialDagReplay.tryPlan(graph, counts, target, amount);
        if (plan == null) return null;
        for (long demand : plan.grossDemand().values()) if (demand >= Sat.SAT) return null;
        return plan;
    }

    static <K> CraftPlan<K> replayConsumables(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts,
            K target, long amount) {
        if (!boundedOutputs(counts)) return null;
        var plan = MaterialDagReplay.tryConsumablePlan(graph, counts, target, amount);
        if (plan == null) return null;
        for (long demand : plan.grossDemand().values()) if (demand >= Sat.SAT) return null;
        return plan;
    }

    /** A material balance with feedback also needs a real seed and safety under every CPU order. */
    static <K> CraftPlan<K> replaySmall(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts,
            K target, long amount) {
        var dag = replay(graph, counts, target, amount);
        if (dag != null) return dag;
        if (!boundedOutputs(counts)) return null;
        var plan = MaterialDagReplay.trySmallPlan(graph, counts, target, amount);
        if (plan == null) return null;
        for (long demand : plan.grossDemand().values()) if (demand >= Sat.SAT) return null;
        return SmallConservativeSearch.conservative(new ArrayList<>(plan.grossDemand().keySet()), counts)
                ? plan : null;
    }

    static boolean bounded(BigInteger exact, long value) {
        return exact.bitLength() <= 61 && value < Sat.SAT && exact.longValue() == value;
    }

    static <K> boolean boundedOutputs(Map<CraftPattern<K>, Long> counts) {
        var produced = new HashMap<K, Long>();
        int slots = 0;
        for (var entry : counts.entrySet()) {
            PlanningCancellation.check();
            var pattern = entry.getKey();
            long times = entry.getValue();
            if (produced.merge(pattern.output(), Sat.mul(times, pattern.outputAmount()), Sat::add) >= Sat.SAT)
                return false;
            for (var side : pattern.byproducts()) {
                if ((++slots & 255) == 0) PlanningCancellation.check();
                if (produced.merge(side.key(), Sat.mul(times, side.amount()), Sat::add) >= Sat.SAT) return false;
            }
        }
        return true;
    }

}
