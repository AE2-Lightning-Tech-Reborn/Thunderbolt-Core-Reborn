package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.HashMap;
import java.util.Map;

import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV2.PlanningSession;

/** Recheck reductions on a stock overlay of the full graph. Never infer a shortage from a failed probe. */
final class V3Replenishment<K> {
    static final int MAX_WORK = 32_768;
    private static final long MAX_NANOS = 100_000_000L;

    /** Repeated quantity probes share the same calculation-wide limits. */
    static final class Limits {
        private int probes;
        private long nanos;
    }

    @FunctionalInterface
    interface Probe<K> {
        CraftPlan<K> plan(CraftGraph<K> graph, int reserve, Map<K, Long> supplied);
    }

    private final Limits limits;
    private final PlanningSession<K> cache;
    private final PlanningDiagnostics allocation;
    private final int work;
    private final boolean compact;
    private final int charge;
    int probes, improvements;
    long nanos;

    V3Replenishment(Limits limits, PlanningSession<K> cache, PlanningDiagnostics allocation, int work) {
        this.limits = limits;
        this.cache = cache;
        this.allocation = allocation;
        this.work = work;
        compact = work <= V3MaterialSearch.MAX_GRAPH_WORK;
        // A stock-only rebind walks the prepared orientation. A rebuild must pay for
        // the uncut closure, even if the previous allocation used very few patterns.
        charge = !compact && cache.canRebindSupply()
                ? Math.max(1, allocation.reachableItems() + allocation.reachablePatterns() + allocation.inputEdges())
                : work;
    }

    int charge() { return charge; }

    CraftPlan<K> refine(CraftGraph<K> graph, K target, long amount, CraftPlan<K> preview,
            ConservativeReplenishment<K> policy, Probe<K> probe,
            InfeasibilityCertificate.AssemblyBound<K> assemblyBound, boolean directRequest,
            V3SupplyBounds<K> reversible, V3CycleSupply<K> cycleSupply) {
        var shared = cache.searchWorkBudget;
        if (preview.missing().isEmpty() || work > MAX_WORK || !compact && !graph.hasByproducts()
                || !graph.seedOnlyKeys().isEmpty() || graph.hasHostFeedbackSeeds()
                || !preview.usedReusableStock().isEmpty() || amount >= Sat.SAT
                || shared.remaining < 2 * work || limits.probes >= CraftPlannerV2.MAX_MISSING_REFINEMENT_PROBES)
            return preview;
        boolean alternatives = allocation.contendedOutputs() > 0 || graph.hasTagConversions();
        if (!alternatives && !graph.hasByproducts()) return preview;
        long left = Math.min(MAX_NANOS - limits.nanos, PlanningCancellation.remainingNanos(Long.MAX_VALUE) / 4);
        if (left <= 0) return preview;
        long started = System.nanoTime();
        int reserve = shared.remaining - shared.remaining / (compact ? 4 : 2);
        try (var ignored = PlanningCancellation.limitOptionalWork(left)) {
            if (graph.hasByproducts() && compact && !cache.hasStatefulInputs) {
                var reduced = returnedStock(graph, target, amount, preview,
                        new CraftPlannerV3.Budget(shared, shared.remaining - reserve));
                if (reduced != preview) {
                    improvements++;
                    if (reduced.feasible() || !alternatives) return reduced;
                    preview = reduced;
                }
            }
            if (!alternatives) return preview;
            var initial = preview;
            var bound = allocation.cycleCuts() == 0 && policy != null && !policy.ignoresByproducts() ? policy : null;
            if (bound != null && bound.provesMinimumMissing(target, amount, preview.missing())) return preview;
            var index = cache.ensurePrimaryInputIndex();
            if (directRequest && graph.hasByproducts() && preview.missing().size() == 1
                    && (assemblyBound != null || compact)) {
                var covered = coverAtBound(graph, target, amount, preview, assemblyBound, shared.remaining - reserve);
                if (covered != null) return covered;
            }
            var cycles = cycleSupply != null || allocation.cycleCuts() == 0 || reversible != null
                    ? cycleSupply : V3CycleSupply.compile(graph, index);
            var bounds = reversible != null ? reversible
                    : cycles == null ? V3SupplyBounds.compile(graph, index, amount) : null;
            Map<K, Long> minima = reversible != null && shared.remaining - reserve >= 3 * work
                    && shared.tryConsume(work) ? reversible.minimumSupply(preview.missing()) : Map.of();
            return MissingRefinement.refine(graph, preview, index.keys,
                    plan -> bound != null && bound.provesMinimumMissing(target, amount, plan.missing()),
                    (plan, key) -> bound == null ? minima.getOrDefault(key, -1L)
                            : bound.minimumSupply(target, amount, plan.missing(), key),
                    supplied -> {
                        if (limits.probes >= CraftPlannerV2.MAX_MISSING_REFINEMENT_PROBES
                                || shared.remaining - reserve < (compact ? 2 * work : charge)) return null;
                        limits.probes++;
                        probes++;
                        if (cycles != null || bounds != null) {
                            if (!shared.tryConsume(work)) return null;
                            if (cycles != null ? cycles.reject(target, amount, supplied) : bounds.impossible(supplied))
                                return initial;
                        }
                        var overlay = graph.withAdditionalOrdinaryStock(supplied);
                        if (reversible != null) {
                            var ready = reversible.replayMinimum(overlay, target, amount);
                            if (ready != null && ready.feasible()) return ready;
                        }
                        return probe.plan(overlay, reserve, supplied);
                    }, count -> improvements += (int) count);
        } catch (PlanningCancellation.OptionalWorkLimit stop) {
            return preview;
        } finally {
            nanos = System.nanoTime() - started;
            limits.nanos += nanos;
        }
    }

    // For a fixed bill, every other consumer may run before the last
    // returning batch. Fund all net withdrawals and the largest single
    // refundable input. Ignore speculative cross-recipe credits here.
    // This is only a candidate refill, never a shortage proof.
    static <K> CraftPlan<K> returnedStock(CraftGraph<K> graph, K target, long amount, CraftPlan<K> preview,
            CraftPlannerV3.Budget budget) {
        var missing = preview.missing();
        if (missing.isEmpty() || missing.containsKey(target) || preview.firings().isEmpty()
                || !preview.usedReusableStock().isEmpty() || graph.hasHostFeedbackSeeds()
                || !graph.seedOnlyKeys().isEmpty() || preview.firings().size() > V3ResidualProof.MAX_SLOTS)
            return preview;
        var spent = new HashMap<K, Long>();
        var reserve = new HashMap<K, Long>();
        int slots = 0;
        for (var entry : preview.firings().entrySet()) {
            PlanningCancellation.check();
            var p = entry.getKey();
            int width = V3ResidualProof.slots(p);
            slots += width;
            if (slots > V3ResidualProof.MAX_SLOTS || !budget.spend(width) || !V3StockSupport.ordinary(p))
                return preview;
            var returned = new HashMap<K, Long>();
            for (var side : p.byproducts()) returned.merge(side.key(), side.amount(), Sat::add);
            for (var input : V3BatchPresolve.bill(p).entrySet()) {
                var key = input.getKey();
                if (!missing.containsKey(key)) continue;
                long credit = Math.min(input.getValue(), returned.getOrDefault(key, 0L));
                if (credit > 0) reserve.merge(key, credit, Math::max);
                spent.merge(key, Sat.mul(input.getValue() - credit, entry.getValue()), Sat::add);
            }
        }
        if (reserve.isEmpty() || !budget.spend(missing.size())) return preview;
        var extra = new HashMap<>(missing);
        for (var entry : reserve.entrySet()) {
            K key = entry.getKey();
            long total = Sat.add(spent.get(key), entry.getValue());
            if (total >= Sat.SAT) continue;
            long needed = Math.max(0, total - graph.ordinaryStock(key));
            if (needed == 0) extra.remove(key);
            else if (needed < missing.get(key)) extra.put(key, needed);
        }
        if (!MissingRefinement.strictlyDominates(extra, missing)) return preview;
        if (graph.hasTagConversions()
                && !V3TagPreview.safeBindings(graph, target, amount, preview.firings(), extra, budget)) return preview;
        var funded = extra.isEmpty() ? graph : graph.withAdditionalOrdinaryStock(extra);
        var ready = MaterialDagReplay.tryFeedbackPlan(funded, preview.firings(), target, amount, budget);
        return ready == null ? preview : MissingRefinement.suppliedPlan(graph, preview, extra, ready);
    }

    // A necessary quantity becomes a usable preview only after an exact cover on
    // that stock overlay passes the original material and execution checks.
    private CraftPlan<K> coverAtBound(CraftGraph<K> graph, K target, long amount, CraftPlan<K> preview,
            InfeasibilityCertificate.AssemblyBound<K> bound, int available) {
        var shared = cache.searchWorkBudget;
        var only = preview.missing().entrySet().iterator().next();
        // Reserve the ordinary refinement probes when a tight cover cannot be found.
        if (only.getValue() <= 1 || available < 8 * work || !graph.patternsFor(only.getKey()).isEmpty()
                || limits.probes + 2 >= CraftPlannerV2.MAX_MISSING_REFINEMENT_PROBES
                || !JointProductExactCoverRecovery.hasBoundedFootprint(graph, target, amount)) return null;
        if (bound == null) {
            if (!shared.tryConsume(work)) return null;
            bound = InfeasibilityCertificate.assemblySupplyBound(graph, target, amount, cache.ensurePrimaryInputIndex());
        }
        if (bound == null || !bound.raw().equals(only.getKey()) || bound.minimum() >= only.getValue()) return null;
        var extra = Map.of(bound.raw(), bound.minimum());
        var budget = new CraftPlannerV3.Budget(shared, Math.min(4_096, available / 4));
        probes++;
        limits.probes++;
        var ready = JointProductExactCoverRecovery.tryPlan(
                graph.withAdditionalOrdinaryStock(extra), target, amount, budget::spend);
        if (ready == null || ready.usedStock().getOrDefault(bound.raw(), 0L) - graph.stock(bound.raw())
                != bound.minimum()) return null;
        var verified = MissingRefinement.suppliedPlan(graph, preview, extra, ready);
        if (verified == preview) return null;
        improvements++;
        return verified;
    }

    // A smaller supply can expose a different set of competing physical tag inputs.
    CraftPlan<K> recheckTags(CraftGraph<K> graph, K target, long amount, CraftPlan<K> preview,
            CraftPlan<K> reduced, CraftPlan<K> baseline, boolean provenShortage) {
        var shared = cache.searchWorkBudget;
        if (work > MAX_WORK || shared.remaining < 2 || compact && allocation.cycleCuts() == 0) return reduced;
        var budget = new CraftPlannerV3.Budget(shared, Math.min(16_384, shared.remaining / 2));
        // Keep the verified quantity when a stocked member covers only part of the
        // request. The previous preview may have asked for the full tag demand.
        if (compact) return V3TagPreview.shorten(graph, target, amount, reduced,
                cache.ensurePrimaryInputIndex().keys, budget, true);
        if (!provenShortage && reduced != preview) {
            var ready = V3TagRepair.tryPlan(graph, target, amount, reduced, budget, cache.lowWidthWorkBudget);
            if (ready != null) return ready;
        }
        var current = V3TagPreview.choose(graph, target, amount, preview, reduced,
                cache.ensurePrimaryInputIndex().keys, budget);
        if (!provenShortage || allocation.cycleCuts() == 0 || baseline == null || shared.remaining < 2L * work)
            return current;
        return preferStablePreview(graph, target, amount, current, baseline, new CraftPlannerV3.Budget(shared, 2 * work));
    }

    // A proof can stop the fixed allocator at its first cut. With many competing
    // inputs, that cut can be expensive and hard to reproduce once stock changes.
    // Recheck the stable policy after refinement, including actual tag members.
    static <K> CraftPlan<K> preferStablePreview(CraftGraph<K> graph, K target, long amount,
            CraftPlan<K> current, CraftPlan<K> stable, CraftPlannerV3.Budget budget) {
        var extra = stable.missing();
        if (extra.isEmpty() || extra.size() >= current.missing().size() || extra.containsKey(target)
                || !stable.usedReusableStock().isEmpty() || !current.usedReusableStock().isEmpty()
                || !budget.spend(current.firings().size() + stable.firings().size())
                || stable.executionCount().compareTo(current.executionCount()) >= 0) return current;
        for (var route : stable.firings().keySet()) {
            PlanningCancellation.check();
            if (!budget.spend(1 + route.inputs().size() + route.byproducts().size())) return current;
        }
        if (!V3TagPreview.safeBindings(graph, target, amount, stable.firings(), extra, budget)) return current;
        var funded = graph.withAdditionalOrdinaryStock(extra);
        var ready = CraftPlannerV3.replay(funded, stable.firings(), target, amount);
        return ready == null ? current : MissingRefinement.suppliedPlan(graph, current, extra, ready);
    }

    // The alternate orientation may draw intermediates. Verify its exact stock overlay
    // before splitting the actual extraction back into original and supplied items.
    static <K> CraftPlan<K> recheck(CraftGraph<K> graph, K target, long amount, CraftPlan<K> preview,
            CraftPlan<K> alternative) {
        var supplied = alternative.missing();
        if (supplied.isEmpty() || supplied.containsKey(target) || !alternative.usedReusableStock().isEmpty()
                || !MissingRefinement.strictlyDominates(supplied, preview.missing())) return preview;
        var ready = CraftPlannerV3.replay(graph.withAdditionalOrdinaryStock(supplied),
                alternative.firings(), target, amount);
        return ready == null ? preview : MissingRefinement.suppliedPlan(graph, preview, supplied, ready);
    }
}
