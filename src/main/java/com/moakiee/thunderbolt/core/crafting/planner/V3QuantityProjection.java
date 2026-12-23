package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reduce long chains and wide assemblies to the actual quantity decisions. Only a
 * replay of the expanded original patterns certifies the amount. A declined or
 * exhausted projection says nothing about feasibility.
 */
final class V3QuantityProjection {
    private V3QuantityProjection() {}

    // The full closure exceeded the scan limit. Try to grow the first successful
    // smaller order across a gap caused by whole co-product batches. Only retain
    // the routes. Counts and withdrawals are recomputed and replayed on the original.
    static <K> V3QuantitySearch.Batch<K> extend(CraftGraph<K> graph, K target, long limit,
            CraftPlan<K> witness, CraftPlannerV3.Budget budget) {
        boolean joint = false;
        for (var route : witness.firings().keySet()) {
            long width = 1L + route.inputs().size() + route.byproducts().size();
            if (width > budget.remaining() / 4 || !budget.spend((int) (4 * width))) return null;
            for (var side : route.byproducts()) {
                if (witness.grossDemand().containsKey(side.key())) joint = true;
            }
        }
        if (!joint) return null;
        var selected = new HashMap<K, List<CraftPattern<K>>>();
        for (var route : witness.firings().keySet())
            selected.computeIfAbsent(route.output(), ignored -> new ArrayList<>()).add(route);
        var reduced = graph.withPatterns(selected);
        var index = PrimaryInputIndex.build(reduced, target);
        var result = V3BatchCeiling.largest(reduced, target, limit, index, budget);
        if (result == null) return null;
        var checked = CraftPlannerV3.replay(graph, result.plan().firings(), target, result.amount());
        return checked == null ? null : new V3QuantitySearch.Batch<>(result.amount(), checked);
    }

    // Two passes to order the keys, two to construct the projection and a
    // minimum solve. Only reserve work for a projection that would fit.
    static int orderingWork(PrimaryInputIndex<?> index, int available) {
        long width = (long) index.keys.size() + index.patternCount + index.inputCount;
        return 4 * width + V3BulkMix.MIN_MODEL_WORK <= available ? (int) (2 * width) : 0;
    }

    static <K> V3QuantitySearch.Batch<K> largest(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, CraftPlannerV3.Budget budget) {
        return largest(graph, target, amount, index, budget, null);
    }

    static <K> V3QuantitySearch.Batch<K> largest(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, CraftPlannerV3.Budget budget,
            V3QuantitySearch.Batch<K> incumbent) {
        if (index == null || index.hasStatefulInputs || !graph.hasByproducts()
                || graph.hasHostFeedbackSeeds() || !graph.seedOnlyKeys().isEmpty()
                || amount <= 0 || amount >= Sat.SAT || !target.equals(index.keys.getFirst())) return null;
        int size = index.keys.size();
        int scan = orderingWork(index, budget.remaining());
        if (scan == 0 || index.hasKnownCycle() || !budget.spend(scan)) return null;
        var order = V3MaterialSearch.topologicalOrder(index);
        if (order == null || !budget.spend(scan)) return null;
        var keep = new BitSet(size);
        keep.set(0);
        boolean relevant = false;
        for (K key : index.keys) {
            PlanningCancellation.check();
            for (var route : graph.patternsFor(key)) {
                if (!route.executionSlots().isEmpty() || route.outputAmount() >= Sat.SAT) return null;
                int sides = route.byproducts().size();
                if (sides > budget.remaining() / 4 || sides > 0 && !budget.spend(4 * sides)) return null;
                for (var side : route.byproducts()) {
                    int id = index.keyId(side.key());
                    if (id >= 0) {
                        keep.set(id);
                        relevant = true;
                    }
                }
            }
        }
        if (!relevant) return null;

        // Process consumers first. A key can be substituted only if it belongs
        // to one row, has no incoming side output and cannot be drawn from stock.
        var owners = new HashMap<K, Row<K>>();
        var rows = new ArrayList<Row<K>>();
        for (int id : order) {
            PlanningCancellation.check();
            K key = index.keys.get(id);
            var routes = FixedPatternAllocation.distinctRoutes(graph.patternsFor(key));
            if (routes.isEmpty()) continue;
            var parent = owners.get(key);
            if (!keep.get(id) && parent != null && routes.size() == 1 && graph.ordinaryStock(key) == 0) {
                var producer = routes.getFirst();
                long need = parent.inputs.get(key);
                // With no rounding, exactly need / yield batches accompany every
                // parent firing. A remainder would couple different parent firings.
                if (parent.recipe.executionCost() > 0 && producer.executionCost() > 0
                        && producer.byproducts().isEmpty() && need % producer.outputAmount() == 0) {
                    parent.inputs.remove(key);
                    if (!parent.add(producer, need / producer.outputAmount(), owners, keep, index)) return null;
                    continue;
                }
            }
            for (var recipe : routes) {
                var row = new Row<>(recipe);
                rows.add(row);
                if (!row.add(recipe, 1, owners, keep, index)) return null;
            }
        }

        var selected = new HashMap<K, List<CraftPattern<K>>>();
        boolean unchanged = rows.size() == index.patternCount;
        for (var row : rows) {
            PlanningCancellation.check();
            row.reduce(graph, index, keep);
            unchanged &= row.reduced == row.recipe;
            selected.computeIfAbsent(row.recipe.output(), ignored -> new ArrayList<>()).add(row.reduced);
        }
        // Preserve the original graph and its bound when no row was reduced.
        if (unchanged && !V3BulkMix.admitsJoint(index))
            return choose(graph, target, amount, index, budget, incumbent);
        var reduced = graph.withPatterns(selected);
        var smaller = PrimaryInputIndex.build(reduced, target);
        var mix = V3BulkMix.admitsJoint(smaller)
                ? V3BulkMix.largest(reduced, target, amount, smaller, budget) : null;
        var reducedIncumbent = projectSeed(reduced, target, rows, incumbent);
        var solution = mix != null && mix.plan() != null
                ? new V3QuantitySearch.Batch<>(mix.amount(), mix.plan(), mix.optimal())
                : choose(reduced, target, amount, smaller, budget, reducedIncumbent);
        if (solution == null) return null;
        var expanded = new IdentityHashMap<CraftPattern<K>, Long>();
        for (var row : rows) {
            long count = solution.plan().firings().getOrDefault(row.reduced, 0L);
            if (count == 0) continue;
            for (var part : row.parts.entrySet()) {
                PlanningCancellation.check();
                long times = Sat.mul(count, part.getValue());
                if (times >= Sat.SAT || expanded.put(part.getKey(), times) != null) return null;
            }
        }
        var plan = CraftPlannerV3.replay(graph, expanded, target, solution.amount());
        if (plan == null) return null;
        // Every original route is retained or represented by an equivalent expanded row.
        // The only inlined chain has a unique unstocked producer, no side outputs and an
        // exact integral firing ratio. Dropped raw-input rows only relax constraints.
        // Thus a maximum over this projection is an upper bound on the original graph,
        // while the replay above supplies the matching original-graph witness.
        return new V3QuantitySearch.Batch<>(solution.amount(), plan, solution.maximum());
    }

    private static <K> V3QuantitySearch.Batch<K> choose(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, CraftPlannerV3.Budget budget,
            V3QuantitySearch.Batch<K> incumbent) {
        var fixed = V3BatchCeiling.largest(graph, target, amount, index, budget);
        return fixed != null ? fixed : V3JointComponents.largest(graph, target, amount, index, budget, incumbent);
    }

    private static <K> V3QuantitySearch.Batch<K> projectSeed(CraftGraph<K> graph, K target,
            List<Row<K>> rows, V3QuantitySearch.Batch<K> incumbent) {
        if (incumbent == null || incumbent.plan() == null || incumbent.amount() <= 0) return null;
        var fired = new IdentityHashMap<CraftPattern<K>, Long>();
        for (var row : rows) {
            long count = incumbent.plan().firings().getOrDefault(row.recipe, 0L);
            if (count > 0) fired.put(row.reduced, count);
        }
        var plan = CraftPlannerV3.replay(graph, fired, target, incumbent.amount());
        return plan == null ? null : new V3QuantitySearch.Batch<>(incumbent.amount(), plan);
    }

    private static final class Row<K> {
        final CraftPattern<K> recipe;
        final Map<CraftPattern<K>, Long> parts = new IdentityHashMap<>();
        final Map<K, Long> inputs = new LinkedHashMap<>();
        CraftPattern<K> reduced;

        Row(CraftPattern<K> recipe) {
            this.recipe = recipe;
        }

        boolean add(CraftPattern<K> pattern, long times, Map<K, Row<K>> owners,
                BitSet keep, PrimaryInputIndex<K> index) {
            if (parts.put(pattern, times) != null) return false;
            int slots = 0;
            for (var input : pattern.inputs()) {
                if ((++slots & 255) == 0) PlanningCancellation.check();
                K key = input.key();
                if (!CraftPlannerV3.bounded(input.exactAmount(), input.amount())
                        || inputs.merge(key, Sat.mul(input.amount(), times), Sat::add) >= Sat.SAT) return false;
                var other = owners.putIfAbsent(key, this);
                if (other != null && other != this) keep.set(index.keyId(key));
            }
            return true;
        }

        void reduce(CraftGraph<K> graph, PrimaryInputIndex<K> index, BitSet keep) {
            if (recipe.executionCost() == 0) {
                reduced = recipe;
                return;
            }
            // A raw input exclusive to this row is a scalar bound on its firing
            // count. Only the tightest such bound matters. Preserve shared keys.
            var slots = new ArrayList<CraftInput<K>>();
            long limit = Long.MAX_VALUE;
            CraftInput<K> tightest = null;
            for (var entry : inputs.entrySet()) {
                PlanningCancellation.check();
                K key = entry.getKey();
                long units = entry.getValue();
                if (keep.get(index.keyId(key)) || !graph.patternsFor(key).isEmpty()) {
                    slots.add(CraftInput.of(key, units));
                } else {
                    long bound = graph.ordinaryStock(key) / units;
                    if (bound < limit) {
                        limit = bound;
                        tightest = CraftInput.of(key, units);
                    }
                }
            }
            if (tightest != null) slots.add(tightest);
            if (parts.size() == 1 && slots.size() == recipe.inputs().size()) {
                reduced = recipe;
                return;
            }
            // This model optimizes only quantity. Charges come from the expanded vector.
            reduced = new CraftPattern<>(recipe.output(), recipe.outputAmount(), slots, recipe.byproducts(), recipe);
        }
    }
}
