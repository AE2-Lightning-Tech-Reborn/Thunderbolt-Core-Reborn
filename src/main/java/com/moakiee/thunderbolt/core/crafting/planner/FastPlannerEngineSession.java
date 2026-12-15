package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import appeng.api.networking.crafting.CalculationStrategy;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.stacks.AEKey;
import appeng.crafting.CraftingPlan;

import com.moakiee.thunderbolt.ae2.crafting.ExactPlanReports;
import com.moakiee.thunderbolt.api.crafting.PlanningAttempt;
import com.moakiee.thunderbolt.api.crafting.PlanningAttemptContext;
import com.moakiee.thunderbolt.api.crafting.PlanningDiagnosticSnapshot;
import com.moakiee.thunderbolt.api.crafting.PlanningEngineSession;
import com.moakiee.thunderbolt.api.crafting.PlanningExitException;
import com.moakiee.thunderbolt.api.crafting.PlanningRequest;
import com.moakiee.thunderbolt.core.crafting.pattern.CraftingStockPolicy;

/**
 * Shared session lifecycle for the built-in graph planners. Each calculation owns its probe state
 * and metadata; third-party engines remain free to implement {@link PlanningEngineSession} directly.
 */
final class FastPlannerEngineSession implements PlanningEngineSession {
    private final Probe probe;
    private final Map<CraftingPlan, Map<ReusableStockUsageKey<AEKey>, Long>> reusableStock =
            new IdentityHashMap<>();

    FastPlannerEngineSession(
            PlanningRequest request, FastCraftingPlanner.CalculationSession graphSession) {
        this(request, graphSession, null);
    }

    FastPlannerEngineSession(PlanningRequest request, FastCraftingPlanner.CalculationSession graphSession,
            V2LoopFallback fallback) {
        this(new Probe() {
            private List<Retry> retries;

            @Override
            public void onMissingPlan(CraftingPlan plan) {
                if (retries != null) fallback.onMissingPlan(plan);
            }

            @Override
            public FastCraftingPlanner.FastAttempt attempt(long amount, boolean simulate) {
                boolean craftLessProbe = request.strategy() == CalculationStrategy.CRAFT_LESS
                        && amount != request.requestedAmount();
                // Binary search reuses the full order's catalog and per-host sessions.
                boolean reuse = craftLessProbe && retries != null && !retries.isEmpty();
                FastCraftingPlanner.FastAttempt ordinary = null;
                if (!reuse) {
                    ordinary = run(graphSession, amount, simulate);
                    var incomplete = ordinary.simulationFallback() != null
                            ? ordinary.simulationFallback() : ordinary.plan();
                    if (fallback == null || incomplete == null || incomplete.missingItems().isEmpty()) return ordinary;
                    if (retries == null) {
                        retries = fallback.discover(graphSession.graph(), incomplete).stream()
                                .map(Retry::new).toList();
                    }
                    if (retries.isEmpty()) return ordinary;
                    if (ExactPlanReports.get(incomplete) != null) {
                        return contractedPreview(amount, simulate, ordinary);
                    }
                }

                FastCraftingPlanner.FastAttempt oversized = null;
                FastCraftingPlanner.FastAttempt preview = null;
                Retry previewHost = null;
                for (var retry : retries) {
                    PlanningCancellation.check();
                    var candidate = run(retry.session(), amount, simulate);
                    var plan = candidate.plan() != null ? candidate.plan() : candidate.simulationFallback();
                    if (plan == null) continue;
                    if (!retry.alternative().accepts().test(plan)) {
                        if (reuse && !plan.simulation() && plan.missingItems().isEmpty()
                                && !usesAnyClosedLoop(plan)) return candidate;
                        continue;
                    }
                    if (!plan.simulation() && plan.missingItems().isEmpty()) {
                        if (plan.bytes() <= retry.alternative().availableBytes()) return candidate;
                        // Retain the material plan for AE2's CPU-size diagnostic if no host fits.
                        if (oversized == null) oversized = candidate;
                    } else if (preview == null && plan.simulation() && !plan.missingItems().isEmpty()) {
                        preview = candidate;
                        previewHost = retry;
                    }
                }
                if (oversized != null) return oversized;
                if (reuse) return FastCraftingPlanner.FastAttempt.infeasible(null, Map.of());
                if (craftLessProbe || (preview != null
                        && !needsContractedPreview(preview, graphSession.graph(), previewHost.alternative()))) {
                    return preview != null ? preview : ordinary;
                }
                return contractedPreview(amount, simulate, preview != null ? preview : ordinary);
            }

            private FastCraftingPlanner.FastAttempt contractedPreview(long amount, boolean simulate,
                    FastCraftingPlanner.FastAttempt fallback) {
                FastCraftingPlanner.FastAttempt best = null;
                CraftingPlan bestPlan = null;
                for (var retry : retries) {
                    PlanningCancellation.check();
                    var candidate = run(retry.session().loopPreview(), amount, simulate);
                    var plan = candidate.plan() != null ? candidate.plan() : candidate.simulationFallback();
                    if (plan == null || !plan.simulation() || !retry.alternative().accepts().test(plan)) continue;
                    if (plan.missingItems().isEmpty()) return candidate;
                    if (bestPlan == null || reducesShortage(plan, bestPlan)) {
                        best = candidate;
                        bestPlan = plan;
                    }
                }
                return best != null ? best : fallback;
            }

            private static boolean usesAnyClosedLoop(CraftingPlan plan) {
                for (var pattern : plan.patternTimes().keySet()) {
                    if (pattern instanceof com.moakiee.thunderbolt.core.crafting.loop.ClosedLoopPatternDetails) {
                        return true;
                    }
                }
                return false;
            }

            private FastCraftingPlanner.FastAttempt run(FastCraftingPlanner.CalculationSession session,
                    long amount, boolean simulate) {
                return FastCraftingPlanner.tryAttempt(
                        request.craftingService(), request.networkInventory(), request.level(),
                        request.output(), amount, simulate,
                        request.requester() instanceof CraftingStockPolicy policy ? policy : null, session);
            }
        });
    }

    // Preserve host priority for ties and incomparable shortages (e.g. fluid vs item).
    private static boolean reducesShortage(CraftingPlan candidate, CraftingPlan current) {
        boolean improved = false;
        for (var missing : current.missingItems()) {
            if (candidate.missingItems().get(missing.getKey()) < missing.getLongValue()) improved = true;
        }
        if (!improved) return false;
        for (var missing : candidate.missingItems()) {
            if (current.missingItems().get(missing.getKey()) < missing.getLongValue()) return false;
        }
        return true;
    }

    static boolean needsContractedPreview(FastCraftingPlanner.FastAttempt attempt, CraftGraph<AEKey> graph,
            V2LoopFallback.Alternative host) {
        var plan = attempt.plan() != null ? attempt.plan() : attempt.simulationFallback();
        if (plan == null) return true;
        for (var missing : plan.missingItems()) {
            if (!graph.patternsFor(missing.getKey()).isEmpty()) return true;
        }
        for (var pattern : ExactPlanReports.patterns(plan)) {
            var primary = pattern.getPrimaryOutput();
            if (primary == null) continue;
            var loops = host.recipes().get(primary.what());
            if (loops != null && !loops.contains(pattern)) return true;
        }
        return false;
    }

    private record Retry(V2LoopFallback.Alternative alternative, FastCraftingPlanner.CalculationSession session) {
        Retry(V2LoopFallback.Alternative alternative) {
            this(alternative, FastCraftingPlanner.CalculationSession.withPatterns(alternative.recipes()));
        }
    }

    FastPlannerEngineSession(Probe probe) {
        this.probe = Objects.requireNonNull(probe, "probe");
    }

    @Override
    public PlanningAttempt attempt(long amount, boolean simulate, PlanningAttemptContext context) {
        final FastCraftingPlanner.FastAttempt result;
        try {
            context.checkpoint();
            result = probe.attempt(amount, simulate);
        } catch (PlanningExitException exit) {
            return PlanningAttempt.DECLINE;
        }
        if (!result.handled()) {
            return PlanningAttempt.DECLINE;
        }
        if (result.usedReusableStock().isEmpty()) {
            if (!reusableStock.isEmpty()) {
                reusableStock.remove(result.plan());
                reusableStock.remove(result.simulationFallback());
            }
        } else {
            if (result.plan() != null) reusableStock.put(result.plan(), result.usedReusableStock());
            if (result.simulationFallback() != null) {
                reusableStock.put(result.simulationFallback(), result.usedReusableStock());
            }
        }
        return new PlanningAttempt(
                PlanningAttempt.Status.HANDLED, result.plan(), result.simulationFallback());
    }

    @Override
    public ICraftingPlan finish(ICraftingPlan result, PlanningAttemptContext context) {
        context.report(PlanningDiagnosticSnapshot.phase("finishing"));
        if (result instanceof CraftingPlan craftingPlan) {
            if (craftingPlan.simulation() && !craftingPlan.missingItems().isEmpty()) {
                probe.onMissingPlan(craftingPlan);
            }
            var used = reusableStock.get(craftingPlan);
            if (used != null) {
                PlanningMetadataStore.record(craftingPlan, used);
            }
        }
        return result;
    }

    @Override
    public void close() {
        reusableStock.clear();
    }

    @FunctionalInterface
    interface Probe {
        FastCraftingPlanner.FastAttempt attempt(long amount, boolean simulate);

        default void onMissingPlan(CraftingPlan plan) {}
    }
}
