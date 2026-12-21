package com.moakiee.thunderbolt.core.crafting.planner;

import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV2.SharedCounterBudget;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Budget;
import com.moakiee.thunderbolt.core.crafting.planner.V3MaterialSearch.CostResult;

/** A second objective for CRAFT_LESS. Every accepted amount has its own replayed firing vector. */
final class V3QuantitySearch<K> {
    private static final int MAX_NEARBY_PROBES = 4;
    private static final int MIN_MODEL_WORK = 4_096;
    private static final int MAX_MODEL_WORK = 131_072;
    private static final int MAX_QUANTITY_MODEL_WORK = 256_000;
    private static final int MAX_LARGE_ASSEMBLY_PREPASS_WORK = 16_384;
    private static final int MAX_PRICE_WORK = 98_304;
    private static final int MAX_CORRECTION_WORK = 163_840;

    // A reduced route set or an interrupted search can establish an attainable
    // amount. Only a matching upper bound on this entire graph can end the walk.
    record Batch<K>(long amount, CraftPlan<K> plan, boolean maximum) {
        Batch(long amount, CraftPlan<K> plan) { this(amount, plan, false); }
    }

    private final CraftGraph<K> graph;
    private final K target;
    private final PrimaryInputIndex<K> index;
    private final V3MaterialSearch<K> material;
    private final SharedCounterBudget shared;
    private int skippedOrderingWork;

    int skippedOrderingWork() {
        return skippedOrderingWork;
    }

    V3QuantitySearch(CraftGraph<K> graph, K target, PrimaryInputIndex<K> index,
            V3MaterialSearch<K> material, SharedCounterBudget shared) {
        this.graph = graph;
        this.target = target;
        this.index = index;
        this.material = material;
        this.shared = shared;
    }

    Batch<K> largest(long requested) {
        var seed = index != null && V3BulkMix.admitsJoint(index) ? seedPartial(requested) : null;
        if (graph.hasByproducts() && V3JointComponents.admits(graph, target, index)
                && !V3BulkMix.admitsJoint(index)) {
            int assemblyWork = Math.min(MAX_MODEL_WORK, shared.remaining / 2);
            assemblyWork = Math.min(assemblyWork,
                    Math.min(MAX_LARGE_ASSEMBLY_PREPASS_WORK, shared.remaining / 10));
            var assembly = V3BulkMix.largestAssembly(graph, target, requested, index,
                    new Budget(shared, assemblyWork));
            if (assembly != null && assembly.plan() != null && assembly.amount() > 0) {
                var candidate = new Batch<>(assembly.amount(), price(assembly.amount(), assembly.plan()), assembly.optimal());
                seed = better(seed, candidate);
                if (candidate.amount() == requested || candidate.maximum()) return seed;
            }
            if (assembly != null && assembly.plan() == null && assembly.upper() > 0
                    && assembly.upper() < requested) {
                int probes = (int) Math.min(64, assembly.upper());
                long candidate = assembly.upper();
                for (int i = 0; i < probes && candidate > 0; i++, candidate--) {
                    int slice = Math.min(MAX_MODEL_WORK, shared.remaining / 2);
                    if (slice < MIN_MODEL_WORK) break;
                    var attempt = V3JointComponents.quantityFeasibility(graph, target, candidate, index,
                            new Budget(shared, slice));
                    if (attempt.result() != null) {
                        var plan = price(candidate, attempt.result().plan());
                        return better(seed, new Batch<>(candidate, plan, true));
                    }
                    if (!attempt.provenInfeasible()) break;
                }
            }
        }
        if (graph.hasByproducts() && !V3BulkMix.admitsJoint(index)) {
            int slice = Math.min(MAX_QUANTITY_MODEL_WORK, shared.remaining - shared.remaining / 64);
            if (index.hasKnownCycle()) {
                // Reuse the SCC result. The skipped sweeps are available to
                // repair a complete order and to try smaller quantities.
                skippedOrderingWork = V3QuantityProjection.orderingWork(index, slice);
            } else {
                var projected = V3QuantityProjection.largest(graph, target, requested, index,
                        new Budget(shared, slice), seed);
                if (projected != null) {
                    seed = better(seed, projected);
                    if (projected.amount() == requested || projected.maximum()) return seed;
                }
            }
        }
        var result = V3BulkMix.largest(graph, target, requested, index,
                new Budget(shared, Math.min(MAX_MODEL_WORK, shared.remaining - shared.remaining / 3)));
        if (graph.hasByproducts() && V3BulkMix.admitsJoint(index) && (result == null || !result.optimal())) {
            // A large coefficient can overflow the dictionary even on a small graph.
            var fixed = V3BatchCeiling.largest(graph, target, requested, index,
                    new Budget(shared, Math.min(16_384, shared.remaining / 4)));
            if (fixed != null && (result == null || fixed.amount() > result.amount())) {
                if (fixed.maximum()) return better(seed, fixed);
                seed = better(seed, fixed);
            }
        }
        if (result == null) return seed;
        if (result.amount() == requested) return new Batch<>(requested, result.plan());
        if (!result.optimal() && (material != null || graph.hasByproducts())) {
            var larger = nearUpperBound(result, requested);
            seed = better(seed, larger);
        }
        // The gap objective ignores execution cost. Price the selected amount
        // before binary probes consume the reserve. A failed search retains the witness.
        return better(seed, result.amount() == 0 ? null
                : new Batch<>(result.amount(), price(result.amount(), result.plan()), result.optimal()));
    }

    private static <K> Batch<K> better(Batch<K> incumbent, Batch<K> candidate) {
        if (candidate == null) return incumbent;
        return incumbent == null || candidate.amount() > incumbent.amount() || candidate.maximum()
                ? candidate : incumbent;
    }

    /**
     * Preserve an affordable CRAFT_LESS probe before spending most of the shared
     * order budget on a proof over every quantity. These are the same descending
     * power-of-two quantities the host's maximum search tests first. A witness is
     * useful even when the bounded maximum model cannot finish.
     */
    private Batch<K> seedPartial(long requested) {
        if (requested <= 1 || !graph.hasByproducts() || shared.remaining < 16_384
                || !V3JointComponents.admits(graph, target, index)) return null;
        var budget = new Budget(shared, Math.min(65_536, shared.remaining / 4));
        for (long candidate = Long.highestOneBit(requested); candidate > 0; candidate >>>= 1) {
            if (candidate >= requested) continue;
            if (budget.remaining() < V3BulkMix.MIN_ASSEMBLY_WORK) break;
            var joint = V3JointComponents.feasible(graph, target, candidate, index, budget);
            if (joint != null && joint.plan() != null) {
                return new Batch<>(candidate, joint.plan());
            }
            if (budget.refused) break;
        }
        return null;
    }

    private Batch<K> nearUpperBound(V3BulkMix.Quantity<K> result, long requested) {
        int reserve = Math.max(shared.remaining / 6, shared.remaining - MAX_CORRECTION_WORK);
        int count = (int) Math.min(MAX_NEARBY_PROBES, result.upper() - result.amount());
        // With several uncertain levels above a replayed material plan, an expensive
        // cost search at the top can strand the first feasible integer just below it.
        // Keep the full request's share until its upper bound actually falls.
        boolean spread = result.upper() < requested && count > 2 && result.amount() > 0
                && material != null && !graph.hasTagConversions();
        // Joint production needs extra columns for the primary demand of each
        // active producer. Allow a full price pass before retrying a smaller batch.
        int minimum = material == null ? MAX_PRICE_WORK : MAX_MODEL_WORK / 2;
        for (int i = 0; i < count; i++) {
            long candidate = result.upper() - i;
            // Split the reserve between competing quantities while there is room
            // for two dictionaries. Avoid progressively starving each retry.
            int available = shared.remaining - reserve;
            int block = count - i == 1 ? available
                    : Math.min(available, spread ? minimum : Math.max(minimum, available / 2));
            if (block < MIN_MODEL_WORK) break;

            // Try the cost objective first. Different relaxations find different integer
            // points. Skip the exhaustive rollback search while other quantities compete.
            int stop = shared.remaining - block;
            var cost = new Budget(shared, Math.min(spread ? MAX_MODEL_WORK / 4 : MAX_PRICE_WORK, block));
            var priced = priceBatch(candidate, cost, false);
            if (priced.plan() != null) {
                var plan = priced.completed() ? priced.plan() : price(candidate, priced.plan());
                return new Batch<>(candidate, plan);
            }

            // Use the rest of this probe for zero-gap feasibility.
            int slice = shared.remaining - stop;
            if (slice < MIN_MODEL_WORK) continue;
            var exact = V3BulkMix.exact(graph, target, candidate, index, new Budget(shared, slice));
            if (exact != null) return new Batch<>(candidate, price(candidate, exact.plan()));
        }
        return null;
    }

    CraftPlan<K> exact(long amount) {
        var result = V3BulkMix.exact(graph, target, amount, index,
                new Budget(shared, Math.min(MAX_MODEL_WORK, shared.remaining)));
        if (result != null) return price(result.amount(), result.plan());
        if (graph.hasByproducts() && index != null && !V3BulkMix.admitsJoint(index)
                && V3JointComponents.admits(graph, target, index)) {
            int slice = Math.min(MAX_QUANTITY_MODEL_WORK, shared.remaining - shared.remaining / 64);
            var projected = V3QuantityProjection.largest(graph, target, amount, index,
                    new Budget(shared, slice));
            if (projected != null && projected.amount() == amount)
                return price(amount, projected.plan());
        }
        return null;
    }

    private CraftPlan<K> price(long amount, CraftPlan<K> witness) {
        if (shared.remaining < 16_384 || !OptionalPlanningStages.hasActiveAlternativeRoute(graph, witness))
            return witness;
        var budget = new Budget(shared, Math.min(32_768, shared.remaining / 4));
        var attempt = priceBatch(amount, budget, true);
        witness = cheaper(witness, attempt.plan());
        // Keep the last replayed plan if the cost search cuts off. A larger pass
        // can still improve an unproved price within the original order budget.
        if (!attempt.completed() && shared.remaining > 32_768) {
            var larger = new Budget(shared, Math.min(MAX_MODEL_WORK, shared.remaining));
            witness = cheaper(witness, priceBatch(amount, larger, false).plan());
        }
        return witness;
    }

    private CostResult<K> priceBatch(long amount, Budget budget, boolean allowRollback) {
        if (material == null) {
            var priced = V3BulkMix.tryJointResult(graph, target, amount, index, budget);
            if (priced != null) return new CostResult<>(priced.plan(), priced.optimal());
        } else {
            var priced = allowRollback ? material.solve(amount, budget) : material.bulk(amount, budget);
            if (priced != null) return new CostResult<>(priced.plan(), priced.path() == CraftPlannerV3.Path.BULK);
        }
        return new CostResult<>(null, false);
    }

    private CraftPlan<K> cheaper(CraftPlan<K> incumbent, CraftPlan<K> candidate) {
        return candidate != null && new PlanImprovement<>(incumbent).improvedCost(candidate) != null
                ? candidate : incumbent;
    }
}
