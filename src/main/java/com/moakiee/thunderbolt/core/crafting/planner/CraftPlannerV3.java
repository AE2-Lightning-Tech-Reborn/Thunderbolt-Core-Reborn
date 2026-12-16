package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV2.AllocationOrder.DEFAULT;
import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV2.AllocationOrder.STOCK_FIRST;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Experimental, package-private portfolio. One admission scan, one stock snapshot and one
 * calculation budget. No whole-order planner is used, even for reduced optimization regions.
 */
final class CraftPlannerV3 {
    enum Status { FEASIBLE, PROVEN_INFEASIBLE, UNRESOLVED }
    enum Path {
        SKIPPED, DAG, UNIT_FLOW, CAPACITY, MATERIAL_BALANCE, INTEGER_SEARCH, RING, COVER,
        PRICED, REGION, JOINT_OUTPUT, FIXED, RANKED, BATCH, REDUCED, OPTIMIZED, CUTOFF
    }

    record Result<K>(PlanningResult<K> planning, Path path, Status status, int searchWork, Set<Path> attempts) {}

    /** A local ceiling over the calculation-wide counter. A refused slice never consumes the reserve. */
    static final class Budget {
        private final CraftPlannerV2.SharedCounterBudget shared;
        private final int limit;
        int used;
        boolean refused;

        Budget(int limit) {
            this(new CraftPlannerV2.SharedCounterBudget(limit), limit);
        }

        Budget(CraftPlannerV2.SharedCounterBudget shared, int limit) {
            this.shared = shared;
            this.limit = limit;
        }

        boolean spend() { return spend(1); }

        boolean spend(int work) {
            int charge = Math.max(1, work);
            if (charge > limit - used || !shared.tryConsume(charge)) {
                refused = true;
                return false;
            }
            used += charge;
            return true;
        }
    }

    static final class Session<K> {
        // Reuse topology, indices and low-width limits only. Quantity-dependent decisions stay local.
        private final CraftPlannerV2.PlanningSession<K> cache = new CraftPlannerV2.PlanningSession<>();
        private final int limit;
        private V3MaterialSearch<K> search;
        private boolean inspected;
        private boolean scanned;

        Session() { this(CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET); }

        Session(int limit) {
            this.limit = Math.max(1, Math.min(limit, CraftPlannerV2.DEFAULT_SEARCH_WORK_BUDGET));
            cache.refineMissing = false;
            cache.optimizeFeasible = false;
        }
    }

    private CraftPlannerV3() {}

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
        private Path path = Path.SKIPPED;
        private Status status = Status.UNRESOLVED;
        private PlanningDiagnostics allocation;
        private boolean cutoff;
        private int probes, improvements;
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

        Result<K> solve() {
            if (amount <= 0) {
                best = new CraftPlan<>(true, true, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), 0, false);
                return finish();
            }
            if (work > CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK) {
                cutoff = true;
                best = new CraftPlan<>(true, false, Map.of(), Map.of(), Map.of(),
                        Map.of(target, amount), Map.of(target, amount), 0, true);
                return finish();
            }
            if (cache.ordinaryDag() != null && amount < Sat.SAT) {
                attempts.add(Path.DAG);
                best = OrdinaryDagPlanner.tryPlan(graph, target, amount, cache.ordinaryDag());
                if (best != null) {
                    path = Path.DAG;
                    return finish();
                }
            }
            if (ordinary() && shared.remaining > 0) {
                if (!graph.hasByproducts() && UnitBatchDagRecovery.admits(graph, target, amount, work))
                    unitFlow();
                if (best == null && work <= V3MaterialSearch.MAX_GRAPH_WORK) mix();
                if (best == null && status != Status.PROVEN_INFEASIBLE) {
                    if (graph.hasByproducts()) joint();
                    else if (session.search == null) {
                        price();
                        // Large reversible chains can have no admissible material DAG. Price
                        // policies may drop a required conversion even with real stock at hand.
                        if (work > V3MaterialSearch.MAX_GRAPH_WORK && (best == null || !singleBatchTarget()))
                            stockFirst();
                    }
                }
            }
            // Keep private pools, ordered seeds and the replenishment preview on the fixed allocator.
            if (best == null) {
                if (preview == null) allocate();
                if (best == null) best = preview;
                if (status != Status.PROVEN_INFEASIBLE || best.feasible()) path = Path.FIXED;
                cutoff |= best.budgetExhausted();
            }
            boolean smallJoint = path == Path.JOINT_OUTPUT && work <= V3MaterialSearch.MAX_GRAPH_WORK;
            if (best.feasible() && ordinary() && path != Path.RING && !smallJoint && shared.remaining > 0
                    && OptionalPlanningStages.hasActiveAlternativeRoute(graph, best)) improve();
            return finish();
        }

        private boolean ordinary() {
            return amount < Sat.SAT && graph.seedOnlyKeys().isEmpty() && !graph.hasHostFeedbackSeeds()
                    && !cache.ensurePrimaryInputIndex().hasStatefulInputs;
        }

        private boolean singleBatchTarget() {
            long need = amount - graph.stock(target);
            for (var pattern : graph.patternsFor(target)) {
                PlanningCancellation.check();
                if (pattern.outputAmount() >= need) return true;
            }
            return false;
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
            // Unit batches preserve shared stock but can waste executions on buffered chains.
            // A fixed order also handles sparse exceptions cheaply before opening the integer tree.
            if (shared.remaining > 0) allocate();
        }

        private void allocate() {
            attempts.add(Path.FIXED);
            int limit = best == null ? session.limit : Math.min(4_096, shared.remaining);
            var fixed = CraftPlannerV2.allocateFixed(cache, amount, limit, DEFAULT);
            allocation = fixed.diagnostics();
            preview = fixed.plan();
            accept(Path.FIXED, preview);
        }

        private void mix() {
            if (!session.inspected) {
                session.search = V3MaterialSearch.compileAdmitted(graph, target, cache.ensurePrimaryInputIndex());
                session.inspected = true;
            }
            if (session.search == null) return;
            var budget = new Budget(shared, shared.remaining / 2);
            var outcome = session.search.solve(amount, budget);
            attempts.add(Path.INTEGER_SEARCH);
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
            if (JointProductExactCoverRecovery.hasBoundedFootprint(graph, target, amount)) {
                attempts.add(Path.COVER);
                accept(Path.COVER, JointProductExactCoverRecovery.tryPlan(graph, target, amount, shared::tryConsume));
                if (best != null) return;
            }
            if (work > V3MaterialSearch.MAX_GRAPH_WORK) price();
            if (best == null) {
                attempts.add(Path.JOINT_OUTPUT);
                var budget = new Budget(shared, shared.remaining);
                accept(Path.JOINT_OUTPUT, V3RoutePolicy.tryPlan(graph, target, amount, budget));
                cutoff |= budget.refused;
            }
            // On small orders the first full expansion can spend orders of magnitude more
            // than a stocked route. Charge one ranking step per pattern in the shared index.
            if (path == Path.JOINT_OUTPUT && work > V3MaterialSearch.MAX_GRAPH_WORK
                    && singleBatchTarget()) stockFirst();
        }

        private void stockFirst() {
            if (!shared.tryConsume(cache.scannedPatterns())) return;
            attempts.add(Path.RANKED);
            var ranked = CraftPlannerV2.allocateFixed(cache, amount, Math.min(65_536, shared.remaining), STOCK_FIRST);
            accept(Path.RANKED, ranked.plan());
            if (best == ranked.plan()) allocation = ranked.diagnostics();
        }

        private void price() {
            // Primary-output prices are cheap on large closures with stocked intermediates.
            // The rejected policies can still supply a small union for an integer allocation.
            attempts.add(Path.PRICED);
            var pricing = new Budget(shared, Math.min(FeasibleConsumptionOptimizer.PRIMARY_MAX_WORK,
                    shared.remaining / 2));
            var primary = FeasibleConsumptionOptimizer.primaryPlan(graph, target, amount,
                    cache.primaryIndex(), pricing::spend);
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
            var local = new CraftPlannerV2.PlanningSession<K>();
            int size = local.reachableWork(reduced, target);
            if (size > Math.min(FeasibleConsumptionOptimizer.PRIMARY_MAX_REGION_WORK,
                    CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK) || !shared.tryConsume(size)) return null;
            if (local.ordinaryDag() != null)
                return OrdinaryDagPlanner.tryPlan(reduced, target, amount, local.ordinaryDag());
            if (size <= V3MaterialSearch.MAX_GRAPH_WORK) {
                var search = V3MaterialSearch.compileAdmitted(reduced, target, local.ensurePrimaryInputIndex());
                if (search != null) {
                    var result = search.solve(amount, new Budget(shared, Math.min(8_192, shared.remaining / 4)));
                    if (result.plan() != null) return result.plan();
                }
            }
            local.refineMissing = local.optimizeFeasible = false;
            local.searchWorkBudget = shared;
            local.lowWidthWorkBudget = cache.lowWidthWorkBudget;
            local.resolutionWorkBudget = cache.resolutionWorkBudget;
            local.fallbackWorkBudget = cache.fallbackWorkBudget;
            return CraftPlannerV2.allocateFixed(local, amount, Math.min(32_768, shared.remaining / 4), DEFAULT).plan();
        }

        private void accept(Path source, CraftPlan<K> candidate) {
            if (candidate == null || !candidate.supported() || !candidate.feasible() || !candidate.missing().isEmpty())
                return;
            if (best == candidate) return;
            if (best != null && new PlanImprovement<>(best).improvedCost(candidate) == null) return;
            best = candidate;
            path = source;
        }

        private void improve() {
            long allowance = Math.min(FeasibleConsumptionOptimizer.MAX_NANOS - cache.consumptionOptimizationNanos,
                    PlanningCancellation.remainingNanos(Long.MAX_VALUE) / 2);
            int left = FeasibleConsumptionOptimizer.MAX_PROBES - cache.consumptionOptimizationProbes;
            if (allowance <= 0 || left <= 0) return;
            long started = System.nanoTime();
            try (var ignored = PlanningCancellation.limitOptionalWork(allowance)) {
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
                if (session.search != null && amount <= 32_768) {
                    attempts.add(Path.REDUCED);
                    var slice = new Budget(shared, Math.min(12_288, shared.remaining / 4));
                    accept(Path.REDUCED, session.search.reduceCost(amount, best, slice));
                    if (!slice.refused && FeasibleConsumptionOptimizer.targetOnlyBound(graph, target, amount, best))
                        return;
                }
                attempts.add(Path.OPTIMIZED);
                var optimized = FeasibleConsumptionOptimizer.optimize(graph, target, amount, best, left,
                        this::region, cache.consumptionIndex, shared::tryConsume);
                probes = optimized.probes();
                improvements = optimized.improvements();
                accept(Path.OPTIMIZED, optimized.plan());
            } catch (PlanningCancellation.OptionalWorkLimit stop) {
                // Keep the last complete witness. Interrupts and external deadlines propagate.
            } finally {
                optimizationNanos = Math.max(0L, System.nanoTime() - started);
                cache.consumptionOptimizationNanos += optimizationNanos;
                cache.consumptionOptimizationProbes += probes;
            }
        }

        private Result<K> finish() {
            if (best.feasible()) status = Status.FEASIBLE;
            else if (cutoff && status != Status.PROVEN_INFEASIBLE) {
                path = Path.CUTOFF;
                best = CraftPlannerV2.markBudgetExhausted(best);
            }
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
                    elapsed, cutoff).withConsumptionOptimization(probes, improvements, optimizationNanos, elapsed);
            return new Result<>(new PlanningResult<>(best, diagnostics), path, status, consumed, Collections.unmodifiableSet(attempts));
        }
    }

    /** The ordinary result must represent exact totals even when several patterns share an output. */
    static <K> CraftPlan<K> replay(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts, K target, long amount) {
        if (!boundedOutputs(counts)) return null;
        var plan = MaterialDagReplay.tryPlan(graph, counts, target, amount);
        if (plan == null) return null;
        for (long demand : plan.grossDemand().values()) if (demand >= Sat.SAT) return null;
        return plan;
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
