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
 * Experimental, package-private portfolio. One admission scan, one stock snapshot and one
 * calculation budget. No whole-order planner is used, even for reduced optimization regions.
 */
final class CraftPlannerV3 {
    private static final int MAX_COST_AMOUNT = 32_768;
    private static final int MAX_COST_WORK = 65_536;
    private static final int MAX_DUAL_ALLOCATION_WORK = 65_536;
    private static final int POST_PRICING_PROBES = 4;
    private static final int WIDE_ASSEMBLY_INPUTS = 16;

    enum Status { FEASIBLE, PROVEN_INFEASIBLE, UNRESOLVED }
    enum Path {
        SKIPPED, REUSED, STOCK, DAG, FRONTIER, UNIT_FLOW, CAPACITY, PRESOLVED, MATERIAL_BALANCE, INTEGER_SEARCH, BULK, BULK_CANDIDATE,
        RING, COVER, QUANTITY, SMALL_SEARCH,
        TAG_REPAIR, PRICED, REGION, JOINT_OUTPUT, PRODUCIBILITY_ORIENTATION, CYCLE_ORIENTATION,
        FIXED, RANKED, BATCH, REDUCED, OPTIMIZED, CUTOFF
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
        private final CraftPlannerV2.PlanningSession<K> cache = new CraftPlannerV2.PlanningSession<>();
        private final int limit;
        private V3MaterialSearch<K> search;
        private boolean inspected;
        private V3CompactProjection<K> compact;
        private boolean compactInspected;
        private V3StockPruning.Projection<K> stockPruning;
        private boolean stockPruningInspected;
        private boolean scanned;
        private Map<K, List<CraftPattern<K>>> frontier;
        private final V3Replenishment.Limits supplyLimits = new V3Replenishment.Limits();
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
            cache.reachableWork(graph, target);
            if (cache.ordinaryDag() != null && graph.seedOnlyKeys().isEmpty()) {
                if (amount == lastDagAmount && lastDagPlan != null) return lastDagPlan;
                var plan = OrdinaryDagPlanner.tryPlan(graph, target, amount, cache.ordinaryDag());
                if (plan != null) {
                    lastDagAmount = amount;
                    lastDagPlan = plan;
                    return plan;
                }
            } else if (cache.scannedPatterns() > 0 && graph.ordinaryStock(target) == 0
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
            cache.refineMissing = false;
            cache.optimizeFeasible = false;
        }
    }

    private CraftPlannerV3() {}

    static boolean enabled() {
        return Boolean.getBoolean("thunderbolt.experimentalPlannerV3");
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
        private final int work, before, fallback;
        private final boolean reused;
        private CraftPlan<K> best;
        private CraftPlan<K> preview;
        private CraftPlan<K> baseline;
        private ConservativeReplenishment<K> policy;
        private CraftPlan<K> cyclicSeed;
        private Path path = Path.SKIPPED;
        private Status status = Status.UNRESOLVED;
        private PlanningDiagnostics allocation;
        private InfeasibilityCertificate.AssemblyBound<K> assemblyBound;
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
            cache = session.cache;
            work = cache.reachableWork(graph, target);
            fallback = CraftPlannerV2.fallbackWorkBudget(work);
            cache.bind(graph, target, session.limit, fallback, fallback);
            shared = cache.searchWorkBudget;
            before = shared.remaining;
            reused = session.scanned;
            session.scanned = true;
        }

        CraftPlan<K> plan() {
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
                best = OrdinaryDagPlanner.tryPlan(graph, target, amount, cache.ordinaryDag());
                if (best != null) {
                    path = Path.DAG;
                    // The entry scan admits one route per output and no reusable side output.
                    // After stock, each ceil-div is mandatory. A raw deficit is a lower bound.
                    if (!best.feasible() && !best.missing().isEmpty() && ordinary())
                        status = Status.PROVEN_INFEASIBLE;
                    return finish();
                }
            }
            boolean ordinary = ordinary();
            if (ordinary && session.requested == 0 && work > MAX_DUAL_ALLOCATION_WORK
                    && V3LargeFrontier.admits(graph, target, amount) && mandatoryShortage()) {
                attempts.add(Path.FRONTIER);
                var candidate = V3LargeFrontier.planOrPreview(graph, target, amount,
                        new Budget(shared, shared.remaining / 2), ignored -> null);
                accept(Path.FRONTIER, candidate);
                if (best != null) return finish();
                // An intermediate may itself be craftable. Keep the full preview search.
                return provenShortage(leafPreview(candidate) ? candidate : null);
            }
            if (ordinary && session.requested == 0 && shortageBeforeSearch()) {
                prepareReversibleBounds();
                return provenShortage(null);
            }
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
                        var fixed = CraftPlannerV2.allocateFixed(cache, amount, shared.remaining, DEFAULT, null, true);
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
            // Large co-product networks try whole-order pricing in joint() before restricting cycles.
            if (best == null && ordinary && (!graph.hasByproducts() || work <= V3MaterialSearch.MAX_GRAPH_WORK))
                tryProducibilityOrder();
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

        private CraftPlan<K> provenShortage(CraftPlan<K> leafPreview) {
            path = Path.CAPACITY;
            attempts.add(path);
            status = Status.PROVEN_INFEASIBLE;
            if (leafPreview != null) best = leafPreview;
            else allocate();
            if (best == null) finishPreview(true);
            return finish();
        }

        private boolean shortageBeforeSearch() {
            boolean compact = work <= V3MaterialSearch.MAX_GRAPH_WORK;
            if (graph.hasSameOrdinaryStock(Map.of()))
                return (graph.hasByproducts() || compact) && noInitialProducer();
            // Even with a seed, recolouring and other conversions cannot necessarily
            // replenish every consumed unit. Use only the full, uncut inventory here.
            if (!compact || amount <= 1 || graph.hasByproducts() || !graph.hasTagConversions()
                    || shared.remaining < 8 * work) return false;
            var index = cache.ensurePrimaryInputIndex();
            if (!V3ProducibilityOrientationSearch.mayContainCycle(index) || !shared.tryConsume(work)) return false;
            attempts.add(Path.CAPACITY);
            cycleSupply = V3CycleSupply.compile(graph, index);
            return cycleSupply != null && cycleSupply.provesShortage(target, amount);
        }

        // On empty stock the first firing must be input-free. Check the entire admitted
        // closure, including every alternative, before going straight to replenishment.
        private boolean noInitialProducer() {
            int count = cache.scannedPatterns();
            if (count > shared.remaining / 2 || !shared.tryConsume(count)) return false;
            var index = cache.ensurePrimaryInputIndex();
            for (int p = 0; p < index.patternCount; p++) {
                if ((p & 1023) == 0) PlanningCancellation.check();
                if (index.inputStarts[p] == index.inputStarts[p + 1]) return false;
            }
            return true;
        }

        private boolean prepareReversibleBounds() {
            if (work > V3MaterialSearch.MAX_GRAPH_WORK || shared.remaining < 8 * work) return false;
            var index = cache.ensurePrimaryInputIndex();
            if (!V3ProducibilityOrientationSearch.mayContainCycle(index) || !shared.tryConsume(work)) return false;
            reversible = V3SupplyBounds.compile(graph, index, amount, true);
            return reversible != null;
        }

        private void tryProducibilityOrder() {
            if (status == Status.PROVEN_INFEASIBLE || work > V3ProducibilityOrientationSearch.MAX_GRAPH_WORK
                    || shared.remaining < 32_768) return;
            var index = cache.ensurePrimaryInputIndex();
            if (!V3ProducibilityOrientationSearch.mayContainCycle(index)) return;
            attempts.add(Path.PRODUCIBILITY_ORIENTATION);
            int reserve = Math.min(65_536, shared.remaining / 4);
            var result = V3ProducibilityOrientationSearch.search(graph, target, amount, index,
                    new Budget(shared, shared.remaining - reserve));
            cutoff |= result.cutoff();
            accept(Path.PRODUCIBILITY_ORIENTATION, result.plan());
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
            var frontier = large ? largeCandidate(this::frontierCandidate) : null;
            var reduced = trim ? largeCandidate(this::trimPaidBatches) : null;
            if (shared.remaining > 0 && shouldImprove()) improve();
            if (alternative != null) accept(alternative.path(), alternative.plan());
            if (large) {
                accept(Path.FRONTIER, frontier);
                if (trim && best != seed) accept(Path.OPTIMIZED, largeCandidate(this::trimPaidBatches));
                accept(Path.OPTIMIZED, reduced);
            }
        }

        private CraftPlan<K> largeCandidate(Supplier<CraftPlan<K>> probe) {
            if (shared.remaining <= 0) return null;
            long allowance = Math.min(2 * FeasibleConsumptionOptimizer.PRIMARY_MAX_NANOS, optimizationAllowance());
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

        private boolean mandatoryShortage() {
            // Even when the entry scan stopped early, the original graph still contains
            // every target route and the complete side-output index.
            if (shared.remaining < 16_384) return false;
            attempts.add(Path.CAPACITY);
            var bound = new Budget(shared, 2_048);
            return V3FrontierLimit.upper(graph, target, amount, bound) < amount && !bound.refused;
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
            // A partial scan cannot support negative conclusions. Only accept a bounded,
            // independently replayed selection of routes from the original graph.
            // Huge requests can exhaust the budget on infeasible high bits before any
            // useful quantity. A shared mandatory-leaf bound safely skips those bits.
            if (!reused && session.requested == amount && amount >= 16_384 && shared.remaining >= 16_384
                    && V3LargeFrontier.admits(graph, target, 1)) tryFrontierMaximum();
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
                if (session.frontier != null) {
                    preview = V3LargeFrontier.retry(graph, target, amount,
                            new Budget(shared, shared.remaining), session.frontier);
                    accept(Path.FRONTIER, preview);
                    if (best != null) return finishFrontier();
                }
                // A repeated shortage is local to the selected routes. Still allow other
                // producers, while preserving work for the remaining CRAFT_LESS bits.
                int limit = preview == null ? shared.remaining
                        : Math.min(2_048, Math.min(shared.initial / 12, shared.remaining / 4));
                var alternative = V3LargeFrontier.planOrPreview(graph, target, amount,
                        new Budget(shared, limit), this::region);
                if (preview == null || alternative != null && alternative.feasible()) preview = alternative;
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
                        int allowance = session.compact.searchLimit(shared.remaining, !reused, retry, finalBit);
                        var slice = new Budget(shared, allowance);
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
                    session.frontier = V3LargeFrontier.remember(graph, preview,
                            new Budget(shared, Math.min(16_384, shared.remaining / 4)));
                accept(Path.FRONTIER, preview);
                if (best != null) return finishFrontier();
            }
            return shortFrontier();
        }

        private void tryFrontierMaximum() {
            attempts.add(Path.CAPACITY);
            session.upper = V3FrontierLimit.upper(graph, target, amount,
                    new Budget(shared, Math.min(16_384, shared.remaining / 8)));
            long upper = session.upper;
            if (upper <= 0 || upper >= Sat.SAT || amount / upper < 4) return;
            // The necessary bound alone lets later bit probes skip everything
            // above it. If constructing the maximum plan fails, do not spend the
            // remaining request budget retrying a quantity already ruled out.
            if (upper >= amount) return;
            attempts.add(Path.FRONTIER);
            var plan = V3LargeFrontier.tryPlan(graph, target, upper,
                    new Budget(shared, shared.remaining / 3));
            if (plan == null) return;
            session.remember(upper, plan);
            if (session.plannedAmount == upper) session.maximum = upper;
        }

        private CraftPlan<K> shortFrontier() {
            if (!reused && ordinary() && !attempts.contains(Path.CAPACITY)
                    && leafPreview(preview) && mandatoryShortage()) return provenShortage(preview);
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
            if ((session.requested == 0 || session.requested == amount) && graph.hasByproducts()
                    && best.usedReusableStock().isEmpty())
                accept(Path.OPTIMIZED, largeCandidate(this::trimPaidBatches));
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
            if (tryQuantity(ordinary)) return;
            if (session.requested == 0 || amount == session.requested && session.planned == null) {
                if (ordinary && graph.hasByproducts() && work > V3MaterialSearch.MAX_GRAPH_WORK) {
                    comparePreviews();
                    if (best != null) return;
                }
                supply = new V3Replenishment<>(session.supplyLimits, cache, allocation, work);
                best = supply.refine(graph, target, amount, preview, policy, this::region,
                        assemblyBound, session.requested == 0, reversible, cycleSupply);
                if (ordinary && session.requested == 0 && !best.feasible() && graph.hasTagConversions())
                    best = supply.recheckTags(graph, target, amount, preview, best, status != Status.PROVEN_INFEASIBLE);
            } else best = preview;
            if (best.feasible()) path = Path.REGION;
            else if (status != Status.PROVEN_INFEASIBLE) {
                path = Path.FIXED;
                // A failed policy, projection or replay never proves infeasibility. Only the
                // full admitted closure may rule out every alternative and every side output.
                if (ordinary && work <= MAX_DUAL_ALLOCATION_WORK && shared.tryConsume(work)) {
                    attempts.add(Path.CAPACITY);
                    if (InfeasibilityCertificate.proveIndexedShortage(graph, target, amount, best,
                            cache.ensurePrimaryInputIndex())) {
                        path = Path.CAPACITY;
                        status = Status.PROVEN_INFEASIBLE;
                    }
                }
            }
            cutoff |= best.budgetExhausted();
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
            var quantity = new V3QuantitySearch<>(graph, target, cache.ensurePrimaryInputIndex(),
                    work <= V3MaterialSearch.MAX_GRAPH_WORK ? materialSearch() : null, shared).largest(amount);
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

        private int allocationLimit() {
            // Leave room for a linear repair of the selected batches after a costly failed search.
            if (work > V3MaterialSearch.MAX_GRAPH_WORK && graph.hasByproducts() && ordinary())
                return shared.remaining - Math.min(65_536, shared.remaining / 4);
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
            int limit = best == null ? allocationLimit() : Math.min(4_096, shared.remaining);
            var fixed = CraftPlannerV2.allocateFixed(cache, amount, limit, DEFAULT, (candidate, fixedPolicy) -> {
                baseline = candidate;
                policy = fixedPolicy;
            });
            allocation = fixed.diagnostics();
            preview = fixed.plan();
            accept(Path.FIXED, preview);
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

        private void joint() {
            var index = cache.ensurePrimaryInputIndex();
            if (work <= ConservativeRingSearch.MAX_GRAPH_WORK) {
                var assembly = ConservativeRingSearch.candidateAssembly(graph, index, target, amount);
                if (assembly != null) {
                    attempts.add(Path.RING);
                    var ring = ConservativeRingSearch.tryPlanWithCertificate(graph, index, assembly, amount,
                            shared::tryConsume);
                    if (ring != null) {
                        accept(Path.RING, ring.plan());
                        if (ring.optimal()) return;
                    }
                }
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
            boolean tryJoint = true;
            if (work > V3MaterialSearch.MAX_GRAPH_WORK) {
                price();
                // Once a single target route has a priced supply policy, only upstream
                // substitutions remain. Multiple target routes can benefit from later splits.
                if (best != null && work <= MAX_DUAL_ALLOCATION_WORK && graph.patternsFor(target).size() == 1)
                    probeLimit = Math.min(probeLimit, POST_PRICING_PROBES);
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
            if (best == null && tryJoint) {
                tryCycleOrientationPortfolio();
                if (best == null) cutoff |= jointCandidate(shared.remaining);
            }
            // On small orders the first full expansion can spend orders of magnitude more
            // than a stocked route. Charge one ranking step per pattern in the shared index.
            if (path == Path.JOINT_OUTPUT && work > V3MaterialSearch.MAX_GRAPH_WORK
                    && singleBatchTarget()) stockFirst();
            if (work > V3MaterialSearch.MAX_GRAPH_WORK && work <= V3ProducibilityOrientationSearch.MAX_GRAPH_WORK
                    && attempts.contains(Path.JOINT_OUTPUT)) {
                // For a second witness, allow three scans for ranking and three for filtering,
                // indexing and ordering. Leave the full search available if we still need a witness.
                if (best == null || shared.remaining >= 6L * work) tryProducibilityOrder();
                // After comparing whole-graph policies, bound the cost of rebuilding local regions.
                if (best != null) probeLimit = Math.min(probeLimit, POST_PRICING_PROBES);
            }
        }

        private boolean jointCandidate(int allowance) {
            attempts.add(Path.JOINT_OUTPUT);
            var budget = new Budget(shared, allowance);
            accept(Path.JOINT_OUTPUT, V3RoutePolicy.tryPlan(graph, target, amount, budget));
            return budget.refused;
        }

        /** Try additional V3-owned cycle cuts when the ranked DAG view did not find a witness. */
        private void tryCycleOrientationPortfolio() {
            if (!ordinary() || !graph.hasByproducts() || status == Status.PROVEN_INFEASIBLE
                    || best != null || work > CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK) return;
            if (work <= V3CycleOrientationSearch.MAX_GRAPH_WORK && shared.remaining >= 8_192) {
                attempts.add(Path.CYCLE_ORIENTATION);
                int allowance = Math.min(16_384, shared.remaining / 3);
                if (allowance > 0) {
                    var result = V3CycleOrientationSearch.search(
                            graph, target, amount, null, new Budget(shared, allowance), 8);
                    cutoff |= result.cutoff();
                    accept(Path.CYCLE_ORIENTATION, result.plan());
                    if (best != null) return;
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

        private void price() {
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
            if (reduced.hasByproducts() && size <= V3ProducibilityOrientationSearch.MAX_GRAPH_WORK) {
                // Whole-batch rounding matters most when one target batch suffices. Reject
                // only this withdrawal, keeping the incumbent and subsequent cost probes.
                if (supplied == null && best != null && size <= V3MaterialSearch.MAX_GRAPH_WORK
                        && size <= shared.remaining / 2 && singleBatchTarget() && shared.tryConsume(size)) {
                    var bounds = V3SupplyBounds.compile(reduced, local.ensurePrimaryInputIndex(), amount);
                    if (bounds != null && bounds.impossible(Map.of()))
                        return new CraftPlan<>(false, false, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, false);
                }
                int available = Math.max(0, shared.remaining - reserve);
                int allowance = Math.min(16_384, available / 2);
                if (allowance > 0) {
                    attempts.add(Path.PRODUCIBILITY_ORIENTATION);
                    var result = V3ProducibilityOrientationSearch.search(reduced, target, amount,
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
                if (allowance > 0) {
                    attempts.add(Path.CYCLE_ORIENTATION);
                    var cycleCandidate = V3CycleOrientationSearch.search(
                            reduced, target, amount, best, new Budget(shared, allowance), 12);
                    if (cycleCandidate.plan() != null) return cycleCandidate.plan();
                }
            }
            local.refineMissing = local.optimizeFeasible = false;
            local.searchWorkBudget = shared;
            local.lowWidthWorkBudget = cache.lowWidthWorkBudget;
            local.resolutionWorkBudget = cache.resolutionWorkBudget;
            local.fallbackWorkBudget = cache.fallbackWorkBudget;
            int limit = supplied == null ? 32_768 : Math.min(size, 1_024);
            int allowance = Math.min(limit, (shared.remaining - reserve) / 4);
            var fixed = CraftPlannerV2.allocateFixed(local, amount, allowance, DEFAULT);
            // A default cut can remove a usable conversion. Retry only failed cyclic regions,
            // using their actual inventory and the same request-wide work counter.
            // Re-ranking a large region with many shortages crowds out other withdrawals.
            if ((supplied == null || size <= V3MaterialSearch.MAX_GRAPH_WORK)
                    && !fixed.plan().feasible() && fixed.diagnostics().cycleCuts() > 0
                    && (path == Path.RANKED || size <= V3MaterialSearch.MAX_GRAPH_WORK
                            || fixed.plan().missing().size() == 1)
                    && size <= shared.remaining - reserve && shared.tryConsume(size)) {
                var ranked = CraftPlannerV2.allocateFixed(local, amount,
                        Math.min(32_768, (shared.remaining - reserve) / 4), STOCK_FIRST);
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

        private void improve() {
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
                var seed = cyclicSeed != null ? cyclicSeed : best;
                var optimized = FeasibleConsumptionOptimizer.optimizeWithDetours(graph, target, amount, seed, left,
                        this::region, cache.consumptionIndex, shared::tryConsume);
                probes = optimized.probes();
                improvements = optimized.improvements();
                accept(Path.OPTIMIZED, optimized.plan());
            } catch (PlanningCancellation.OptionalWorkLimit stop) {
                // Keep the last complete witness. Interrupts and external deadlines propagate.
            } finally {
                long elapsed = Math.max(0L, System.nanoTime() - started);
                optimizationNanos += elapsed;
                cache.consumptionOptimizationNanos += elapsed;
                cache.consumptionOptimizationProbes += probes;
            }
        }

        private CraftPlan<K> finish() {
            if (best.feasible()) status = Status.FEASIBLE;
            else if (cutoff && status != Status.PROVEN_INFEASIBLE) {
                path = Path.CUTOFF;
                best = CraftPlannerV2.markBudgetExhausted(best);
            }
            // A single immutable high-water mark bounds retention across a binary search.
            if (shared.remaining < before) session.remember(amount, best);
            return best;
        }

        Result<K> solve() {
            plan();
            int consumed = before - shared.remaining;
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
