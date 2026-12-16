package com.moakiee.thunderbolt.core.crafting.planner;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;

/**
 * Experimental planner, intentionally not registered as a game engine. V2 provides the initial
 * incumbent (including tool, cycle and preview semantics). A complete, already executable plan
 * is never displaced by a speculative mix. Missing is a replenishment proposal, not a proof.
 */
final class CraftPlannerV3 {
    enum Status { FEASIBLE, PROVEN_INFEASIBLE, UNRESOLVED }
    enum Path { V2, CAPACITY, MATERIAL_BALANCE, INTEGER_SEARCH, JOINT_OUTPUT, CUTOFF }

    record Result<K>(PlanningResult<K> planning, Path path, Status status, int searchWork, CraftPlan<K> initialPlan) {}

    static final class Budget {
        final int limit;
        int used;
        boolean refused;

        Budget(int limit) {
            this.limit = limit;
        }

        boolean spend() {
            if ((used & 255) == 0) PlanningCancellation.check();
            if (used >= limit) {
                refused = true;
                return false;
            }
            used++;
            return true;
        }
    }

    /** A calculation's quantity probes share both the V2 session and the extra recovery envelope. */
    static final class Session<K> {
        private final CraftPlannerV2.PlanningSession<K> initial = new CraftPlannerV2.PlanningSession<>();
        private long remainingNanos = 150_000_000L;
        private int remainingWork = 1_000_000;
        private V3MaterialSearch<K> search;
        private boolean inspected;
    }

    private CraftPlannerV3() {}

    static <K> CraftPlan<K> plan(CraftGraph<K> graph, K target, long amount) {
        return solve(graph, target, amount).planning().plan();
    }

    static <K> Result<K> solve(CraftGraph<K> graph, K target, long amount) {
        return solve(graph, target, amount, new Session<>());
    }

    static <K> Result<K> solve(CraftGraph<K> graph, K target, long amount, Session<K> session) {
        long start = System.nanoTime();
        var initial = CraftPlannerV2.planDetailed(graph, target, amount, session.initial);
        if (initial.plan().feasible()) return new Result<>(initial, Path.V2, Status.FEASIBLE, 0, initial.plan());

        int work = initial.diagnostics().reachableWorkEstimate();
        // Never bypass the calculation's graph admission guard or reclassify exact previews.
        if (amount <= 0 || amount >= Sat.SAT || initial.diagnostics().planRuns() == 0
                || session.initial.deterministicOrdinaryDagCompleted
                || !initial.plan().supported() || !graph.seedOnlyKeys().isEmpty()
                || graph.hasHostFeedbackSeeds()) {
            return new Result<>(initial, Path.V2, Status.UNRESOLVED, 0, initial.plan());
        }
        boolean inspect = work <= V3MaterialSearch.MAX_GRAPH_WORK;
        if (!inspect && !graph.hasByproducts())
            return new Result<>(initial, Path.V2, Status.UNRESOLVED, 0, initial.plan());

        long allowance = Math.min(session.remainingNanos, PlanningCancellation.remainingNanos(Long.MAX_VALUE) / 2);
        var budget = new Budget(session.remainingWork);
        if (allowance <= 0 || session.remainingWork <= 0)
            return finish(initial, null, Path.CUTOFF, Status.UNRESOLVED, budget, start);
        long started = System.nanoTime();
        try (var ignored = PlanningCancellation.limitOptionalWork(allowance)) {
            if (inspect && !session.inspected) {
                session.search = V3MaterialSearch.compile(graph, target);
                session.inspected = true;
            }
            if (session.search != null) {
                var outcome = session.search.solve(amount, budget);
                return finish(initial, outcome.plan(), outcome.path(), outcome.status(), budget, start);
            }
            if (graph.hasByproducts()) {
                var candidate = V3RoutePolicy.tryPlan(graph, target, amount, budget);
                if (candidate != null)
                    return finish(initial, candidate, Path.JOINT_OUTPUT, Status.FEASIBLE, budget, start);
            }
            return finish(initial, null, budget.refused ? Path.CUTOFF : Path.V2, Status.UNRESOLVED, budget, start);
        } catch (PlanningCancellation.OptionalWorkLimit stop) {
            // Do not catch external deadline, cancellation or interruption.
            return finish(initial, null, Path.CUTOFF, Status.UNRESOLVED, budget, start);
        } finally {
            session.remainingWork -= budget.used;
            session.remainingNanos -= Math.max(0L, System.nanoTime() - started);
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

    private static <K> Result<K> finish(PlanningResult<K> initial, CraftPlan<K> candidate,
            Path path, Status status, Budget budget, long started) {
        var plan = candidate == null ? initial.plan() : candidate;
        if (path == Path.CUTOFF && !plan.budgetExhausted()) plan = CraftPlannerV2.markBudgetExhausted(plan);
        // Preserve V2's phase counters. Work units spent on recovery are reported separately.
        var diagnostics = initial.diagnostics().withAdditionalSearchWork(
                0, Math.max(0L, System.nanoTime() - started), path == Path.CUTOFF);
        return new Result<>(new PlanningResult<>(plan, diagnostics), path, status, budget.used, initial.plan());
    }
}
