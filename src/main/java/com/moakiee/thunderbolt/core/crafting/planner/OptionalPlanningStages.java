package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.function.IntPredicate;

import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV2.PlanningSession;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV2.planCore;

/** Bounded recovery and feasible-plan improvement around the core planner's certified result. */
final class OptionalPlanningStages {
    private OptionalPlanningStages() {}

    static <K> PlanningResult<K> planDetailed(
            CraftGraph<K> graph,
            K target,
            long amount,
            int visitCap,
            int searchWorkBudget,
            int reachableWork,
            PlanningSession<K> session) {
        long started = System.nanoTime();
        PlanningResult<K> initial = planCore(graph, target, amount, visitCap, searchWorkBudget, reachableWork, session);
        // Optional stock substitutions do not track host-only catalyst reservations.
        if (session.deterministicOrdinaryDagCompleted || !graph.seedOnlyKeys().isEmpty()) return initial;
        boolean terminalRecovery = TerminalBatchRecovery.hasBoundedFootprint(graph, target, initial.diagnostics());
        boolean exactCoverRecovery = !initial.plan().feasible()
                && JointProductExactCoverRecovery.hasBoundedFootprint(graph, target, amount);
        if (session.state.refineMissing && !initial.plan().feasible()
                && session.state.searchWorkBudget.remaining > 0
                && (reachableWork <= SmallConservativeSearch.MAX_WORK || terminalRecovery || exactCoverRecovery)) {
            long recoveryLimit = terminalRecovery
                    ? TerminalBatchRecovery.MAX_NANOS
                    : exactCoverRecovery
                            ? JointProductExactCoverRecovery.MAX_NANOS
                            : SmallConservativeSearch.MAX_NANOS;
            long allowance = Math.min(recoveryLimit - session.conservativeSearchNanos,
                    PlanningCancellation.remainingNanos(Long.MAX_VALUE) / 8L);
            if (allowance > 0) {
                long recoveryStarted = System.nanoTime();
                int workBefore = session.state.searchWorkBudget.remaining;
                boolean[] recoveryWorkRejected = {false};
                CraftPlan<K> recovered = null;
                try (var ignored = PlanningCancellation.limitOptionalWork(allowance)) {
                    IntPredicate recoveryWork = work -> {
                        if (session.state.searchWorkBudget.tryConsume(work)) return true;
                        recoveryWorkRejected[0] = true;
                        return false;
                    };
                    if (reachableWork <= SmallConservativeSearch.MAX_WORK)
                        recovered = SmallConservativeSearch.tryPlan(graph, target, amount,
                                SmallConservativeSearch.MAX_STATES, () -> recoveryWork.test(1));
                    if (recovered == null && terminalRecovery && !recoveryWorkRejected[0]
                            && session.state.searchWorkBudget.remaining > 0)
                        recovered = TerminalBatchRecovery.tryPlan(graph, target, amount,
                                SmallConservativeSearch.MAX_STATES, recoveryWork);
                    if (recovered == null && exactCoverRecovery && !recoveryWorkRejected[0]
                            && session.state.searchWorkBudget.remaining > 0)
                        recovered = JointProductExactCoverRecovery.tryPlan(graph, target, amount, recoveryWork);
                } catch (PlanningCancellation.OptionalWorkLimit exhausted) {
                    // Optional recovery never invalidates the already-verified missing plan.
                } finally {
                    session.conservativeSearchNanos += Math.max(0L, System.nanoTime() - recoveryStarted);
                }
                CraftPlan<K> selected = recovered == null ? initial.plan() : recovered;
                if (recovered == null && recoveryWorkRejected[0])
                    selected = PlanSelection.markBudgetExhausted(selected);
                initial = new PlanningResult<>(selected,
                        initial.diagnostics().withAdditionalSearchWork(
                                workBefore - session.state.searchWorkBudget.remaining, System.nanoTime() - started,
                                recoveryWorkRejected[0]));
            }
        }
        int probeLimit = FeasibleConsumptionOptimizer.MAX_PROBES;
        if (!session.state.optimizeFeasible || !initial.plan().feasible() || amount <= 0
                || amount >= Sat.SAT
                || session.state.consumptionOptimizationProbes >= probeLimit)
            return initial;
        // Fixed ordinary chains (and active plans whose touched closure has no alternatives or byproducts)
        // need no optional scan or second planning pass.
        if (initial.diagnostics().contendedOutputs() == 0) return initial;
        if (initial.plan() == session.conservativeRingOptimalPlan) return initial;
        if (!hasActiveAlternativeRoute(graph, initial.plan())) return initial;
        long remaining = PlanningCancellation.remainingNanos(Long.MAX_VALUE);
        long reserve = Math.max(FeasibleConsumptionOptimizer.EXPORT_RESERVE_NANOS, remaining / 10);
        long allowance = Math.min(FeasibleConsumptionOptimizer.MAX_NANOS - session.state.consumptionOptimizationNanos,
                remaining - reserve);
        if (allowance <= 0 || session.state.searchWorkBudget.remaining <= 0) return initial;
        long optimizationStarted = System.nanoTime();
        FeasibleConsumptionOptimizer.Result<K> optimized;
        CraftPlan<K> seed = initial.plan();
        int mixedProbes = 0, mixedImprovements = 0;
            try (var budget = new FeasibleOptimizationBudget(allowance)) {
                // Certify small portfolios before allocating a mixed-batch search.
            int targetRoutes = graph.patternsFor(target).size();
            if (targetRoutes >= 2 && targetRoutes <= 6
                    && FeasibleConsumptionOptimizer.targetOnlyBound(graph, target, amount, initial.plan()))
                return initial;
            var smallDag = targetRoutes <= 1
                    ? SmallDagBatchOptimizer.solve(graph, target, amount, seed,
                            session.state.searchWorkBudget::tryConsume)
                    : null;
            if (smallDag != null && FeasibleConsumptionOptimizer.improves(seed, smallDag)) {
                budget.improved(seed, smallDag);
                seed = smallDag;
                mixedProbes = 1;
                mixedImprovements = 1;
            }
            var mixed = TwoRouteBatchOptimizer.solve(graph, target, amount, seed,
                    session.state.searchWorkBudget::tryConsume);
            if (mixed.status() == BatchOptimizationResult.Status.UNSUPPORTED) {
                mixed = MultiRouteBatchOptimizer.solve(graph, target, amount, seed,
                        session.state.searchWorkBudget::tryConsume);
            }
            boolean skipGeneral = canSkipGeneralOptimization(graph, target, initial.plan(), mixed);
            if (!skipGeneral) {
                var singleLeaf = WeightedSingleLeafBatchOptimizer.solve(graph, target, amount,
                        mixed.plan(), session.state.searchWorkBudget::tryConsume);
                if (singleLeaf.plan() != mixed.plan()) {
                    mixed = singleLeaf;
                }
                if (singleLeaf.status() == BatchOptimizationResult.Status.COMPLETE
                        && graph.stock(target) == 0L) {
                    skipGeneral = true;
                }
            }
            if (mixed.plan() != seed) {
                budget.improved(seed, mixed.plan());
                seed = mixed.plan();
                mixedProbes = 1;
                mixedImprovements = 1;
            }
            // The local exact search proves optimality only inside incumbent stock draws.
            // Upstream may now use other available inventory to reduce executions, so only
            // skip its scan when that larger inventory domain is exactly the same domain.
            if (skipGeneral) {
                optimized = new FeasibleConsumptionOptimizer.Result<>(seed, 0, 0, 0);
            } else {
                optimized = FeasibleConsumptionOptimizer.optimize(graph, target, amount, seed,
                        probeLimit - session.state.consumptionOptimizationProbes - mixedProbes,
                        candidateGraph -> {
                            // Charge the reachable local region, not the whole integration pack.
                            var probe = new PlanningSession<K>();
                            int localWork = probe.state.reachableWork(candidateGraph, target);
                            if (!session.state.searchWorkBudget.tryConsume(localWork)) return null;
                            probe.state.optimizeFeasible = false;
                            probe.state.refineMissing = false;
                            probe.state.shareBudgetsFrom(session.state);
                            // Stock-dependent capacities are rebuilt; sharing PreparedGraph would reuse
                            // the incumbent's larger stock. Patterns and all work limits remain shared.
                            return planCore(candidateGraph, target, amount, visitCap, searchWorkBudget,
                                    localWork, probe).plan();
                        }, session.state.consumptionIndex, session.state.searchWorkBudget::tryConsume);
            }
        } catch (PlanningCancellation.OptionalWorkLimit exhausted) {
            // Keep the last certified witness on optional expiry; external cancellation propagates.
            optimized = new FeasibleConsumptionOptimizer.Result<>(seed, 0, 0, 0);
        } finally {
            session.state.consumptionOptimizationNanos += Math.max(0L, System.nanoTime() - optimizationStarted);
        }
        int probes = optimized.probes() + mixedProbes;
        int improvements = optimized.improvements() + mixedImprovements;
        session.state.consumptionOptimizationProbes += probes;
        return new PlanningResult<>(optimized.plan(), initial.diagnostics().withConsumptionOptimization(
                probes, improvements, System.nanoTime() - optimizationStarted,
                System.nanoTime() - started));
    }

    static <K> boolean hasActiveAlternativeRoute(CraftGraph<K> graph, CraftPlan<K> plan) {
        if (graph.hasByproducts()) return true;
        for (K key : plan.grossDemand().keySet()) {
            if (graph.patternsFor(key).size() > 1) return true;
        }
        return false;
    }

    static <K> boolean canSkipGeneralOptimization(CraftGraph<K> graph, K target,
            CraftPlan<K> initial, BatchOptimizationResult<K> mixed) {
        return mixed.status() == BatchOptimizationResult.Status.COMPLETE
                && mixed.plan().usedStock().getOrDefault(target, 0L) == 0L
                && graph.hasSameOrdinaryStock(initial.usedStock());
    }
}
