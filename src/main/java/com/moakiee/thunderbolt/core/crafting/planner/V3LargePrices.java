package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * Build a bounded primary-only projection for a wide choice encountered during expansion.
 * Favor dependencies reached through narrow choices. The offer price does not assume
 * every side output is available to every consumer. Replay restores the exact originals.
 */
final class V3LargePrices<K> {
    static final int MAX_CHOICES = 32;
    private static final int MAX_SIDES = 64;
    private static final int LIMIT = Math.min(65_536, CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK);

    private final CraftGraph<K> graph;
    private final CraftPlannerV3.Budget budget;
    private final long amount;
    private final int limit;
    private final IdentityHashMap<CraftPattern<K>, CraftPattern<K>> originals = new IdentityHashMap<>();
    private final HashMap<K, List<CraftPattern<K>>> retained = new HashMap<>();
    private final List<CraftPattern<K>> directReturns = new ArrayList<>();
    private int width = 1, patterns, slots;
    private boolean shortlisted;

    private record Key<K>(K key, int rank, int sequence) {}
    private record Choice<K>(CraftPattern<K> route, double price, int sequence) {}

    V3LargePrices(CraftGraph<K> graph, long amount, CraftPlannerV3.Budget budget) {
        this(graph, amount, budget, LIMIT);
    }

    private V3LargePrices(CraftGraph<K> graph, long amount, CraftPlannerV3.Budget budget, int limit) {
        this.limit = Math.min(limit, LIMIT);
        this.graph = graph;
        this.budget = budget;
        this.amount = amount;
    }

    /**
     * Direct stock or a stocked tag can stop expansion before a cheaper bulk route
     * gets priced. Compare only if a competing final batch could beat the paid route,
     * even before accounting for its ingredients. A single binding needs only a small
     * projection. Split bindings can benefit from following a longer production chain.
     */
    static <K> CraftPlan<K> cheaperStockedBatch(CraftGraph<K> graph, K target, long amount, CraftPlan<K> plan,
            CraftPlannerV3.Budget budget, Function<CraftGraph<K>, CraftPlan<K>> region) {
        var routes = graph.patternsFor(target);
        if (routes.size() < 2 || routes.size() > MAX_CHOICES
                || !budget.spend(2 * routes.size())) return null;
        long need = amount - graph.ordinaryStock(target);
        if (need <= 0) return null;
        for (var route : routes) {
            Long times = plan.firings().get(route);
            if (times == null || route.inputs().size() != 1) continue;
            var members = graph.patternsFor(route.inputs().getFirst().key());
            if (plan.firings().size() > 1 && (members.isEmpty() || members.size() > MAX_CHOICES
                    || members.getFirst().executionCost() != 0)) continue;
            long cost = Sat.mul(times, route.executionCost());
            for (var other : routes) {
                if (Sat.mul(other.executionCost(), Sat.ceilDiv(need, other.outputAmount())) >= cost) continue;
                int width = plan.firings().size() <= 2 ? V3MaterialSearch.MAX_GRAPH_WORK : LIMIT;
                return new V3LargePrices<>(graph, amount, budget, width).tryPlan(target, region);
            }
            return null;
        }
        return null;
    }

    CraftPlan<K> tryPlan(K target, Function<CraftGraph<K>, CraftPlan<K>> region) {
        return tryPlan(target, region, null);
    }

    /** Keep the index and rejected vector local to one full request. */
    static final class Recovery<K> {
        private Map<CraftPattern<K>, Long> counts;
        private ConsumptionIndex<K> index;
        private long[] inventory;
        private Map<CraftPattern<K>, CraftPattern<K>> originals;
        private final BiConsumer<Long, CraftPlan<K>> partial;
        private boolean[] supplied;

        Recovery(BiConsumer<Long, CraftPlan<K>> partial) { this.partial = partial; }

        boolean hasAlternative() { return funded() || index != null; }

        boolean funded() { return counts != null; }

        CraftPlan<K> retry(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget) {
            var candidate = counts == null ? null : V3SupplyPrices.replay(graph, counts, target, amount, budget);
            if (budget.refused || index == null || inventory == null) return candidate;
            return V3SupplyPrices.recover(graph, index, originals, target, amount,
                    candidate, inventory, partial, budget, supplied);
        }
    }

    CraftPlan<K> tryPlan(K target, Function<CraftGraph<K>, CraftPlan<K>> region, Recovery<K> recovery) {
        PlanningCancellation.check();
        if (!V3LargeFrontier.admits(graph, target, amount)) return null;
        var queue = new PriorityQueue<>(Comparator.<Key<K>>comparingInt(Key::rank).thenComparingInt(Key::sequence));
        var seen = new HashSet<K>();
        queue.add(new Key<>(target, 0, 0));
        seen.add(target);
        while (!queue.isEmpty() && width < limit) {
            if (!budget.spend()) return null;
            var current = queue.remove();
            var options = candidates(current.key, false);
            if (budget.refused) return null;
            if (options.isEmpty()) continue;
            int rank = current.rank + Integer.SIZE - Integer.numberOfLeadingZeros(options.size());
            var accepted = new ArrayList<CraftPattern<K>>(options.size());
            for (var option : options) {
                int inputs = option.inputs().size();
                long size = 1L + inputs + option.byproducts().size();
                if (size + inputs > limit - width) continue;
                width += (int) size;
                patterns++;
                slots += inputs;
                accepted.add(primary(option));
                int visited = 0;
                for (var slot : option.inputs()) {
                    if ((++visited & 255) == 0) PlanningCancellation.check();
                    if (seen.add(slot.key())) {
                        queue.add(new Key<>(slot.key(), rank, seen.size()));
                        width++;
                    }
                }
            }
            if (!accepted.isEmpty()) retained.put(current.key, accepted);
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            if (!budget.spend(width)) return null;
            var projection = graph.withPatterns(retained);
            var index = new FeasibleConsumptionOptimizer.IndexCache<K>(true);
            index.expectSize(projection, target, seen.size(), patterns, slots, 0);
            if (projection.hasByproducts()) return null;
            boolean retain = attempt == 0 && recovery != null && shortlisted;
            var result = FeasibleConsumptionOptimizer.primaryPlan(projection, target, amount, index, budget::spend,
                    retain ? supplied -> recovery.supplied = supplied : null);
            if (retain && index.isCompiled()) {
                recovery.index = index.get(projection, target);
                recovery.inventory = index.ordinaryInventory(recovery.index);
                recovery.originals = originals;
            }
            if (result == null || budget.refused) return null;
            var proposal = result.plan() != null ? result.plan() : region.apply(result.graph());
            if (proposal == null || !proposal.supported()) return null;
            if (!proposal.feasible() && !proposal.missing().isEmpty()) {
                projection = stockedRegion(result.graph());
                if (projection == null) return null;
                proposal = region.apply(projection);
                if (proposal == null || !proposal.feasible()) return null;
            }
            var plan = restore(target, proposal, projection, recovery);
            if (plan != null || attempt != 0 || budget.refused || budget.remaining() < width
                    || !removeReturns(proposal)) return plan;
        }
        return null;
    }

    private CraftPattern<K> primary(CraftPattern<K> route) {
        if (route.byproducts().isEmpty()) return route;
        var primary = route.projectMaterials(route.inputs(), List.of());
        originals.put(primary, route);
        if (V3StockSupport.returnsInput(route)) directReturns.add(primary);
        return primary;
    }

    /**
     * When pricing favored intermediate production that ultimately runs out of raw material,
     * offer the reduced region a direct inventory split. Keep the original snapshot and bound
     * the new inputs and side outputs even though only primary outputs enter the allocator.
     */
    private CraftGraph<K> stockedRegion(CraftGraph<K> reduced) {
        var replacement = new HashMap<K, List<CraftPattern<K>>>();
        boolean changed = false;
        int remaining = limit / 2;
        for (K key : reduced.outputKeys()) {
            List<CraftPattern<K>> direct = graph.patternsFor(key).size() > MAX_CHOICES
                    ? candidates(key, true) : List.of();
            if (budget.refused) return null;
            var options = direct.isEmpty() ? reduced.patternsFor(key) : direct;
            var selected = new ArrayList<CraftPattern<K>>(options.size());
            for (var route : options) {
                var source = originals.getOrDefault(route, route);
                long size = 1L + source.inputs().size() + source.byproducts().size();
                if (size > remaining || !budget.spend((int) size)) return null;
                remaining -= (int) size;
                selected.add(primary(route));
            }
            changed |= !direct.isEmpty();
            replacement.put(key, selected);
        }
        return changed ? graph.withPatterns(replacement) : null;
    }

    private CraftPlan<K> restore(K target, CraftPlan<K> proposal, CraftGraph<K> projection, Recovery<K> recovery) {
        if (proposal == null || !proposal.feasible() || !proposal.supported()
                || !proposal.missing().isEmpty() || !proposal.usedReusableStock().isEmpty()) return null;
        var counts = new IdentityHashMap<CraftPattern<K>, Long>();
        for (var entry : proposal.firings().entrySet()) {
            var key = entry.getKey();
            if (!projection.patternsFor(key.output()).contains(key) || entry.getValue() <= 0) return null;
            var original = originals.getOrDefault(key, key);
            if (!budget.spend(1 + original.inputs().size() + original.byproducts().size())) return null;
            if (counts.merge(original, entry.getValue(), Sat::add) >= Sat.SAT) return null;
        }
        var plan = CraftPlannerV3.replay(graph, counts, target, amount);
        if (plan == null && recovery != null && recovery.counts == null) recovery.counts = counts;
        return plan;
    }

    /**
     * A side output can close a cycle that was invisible to primary pricing. On a rejected
     * proposal, omit only routes that return one of their own upstream requirements. An
     * unrelated sibling may legitimately need the same side output. Reprice at most once.
     */
    private boolean removeReturns(CraftPlan<K> proposal) {
        var upstream = new HashMap<K, List<K>>();
        for (var route : proposal.firings().keySet()) {
            if (!budget.spend(1 + route.inputs().size())) return false;
            var inputs = upstream.computeIfAbsent(route.output(), ignored -> new ArrayList<>());
            for (var input : route.inputs()) inputs.add(input.key());
        }
        boolean changed = false;
        for (var route : proposal.firings().keySet()) {
            var source = originals.get(route);
            if (source == null) continue;
            if (!budget.spend(source.byproducts().size())) return false;
            if (source.byproducts().stream().noneMatch(side -> proposal.grossDemand().containsKey(side.key())))
                continue;
            var seen = new HashSet<K>();
            var queue = new ArrayDeque<K>();
            for (var input : route.inputs()) queue.add(input.key());
            while (!queue.isEmpty()) {
                K key = queue.remove();
                if (!seen.add(key)) continue;
                var inputs = upstream.getOrDefault(key, List.of());
                if (!budget.spend(1 + inputs.size())) return false;
                queue.addAll(inputs);
            }
            if (source.byproducts().stream().noneMatch(side -> seen.contains(side.key()))) continue;
            var options = retained.get(route.output());
            if (options == null || !budget.spend(options.size())) return false;
            changed |= options.removeIf(candidate -> originals.get(candidate) == source);
            if (options.isEmpty()) retained.remove(route.output());
        }
        // If the first policy used a direct return, repricing can simply pick
        // the same feedback through a different ingredient. Keep the original
        // shortlist until this point: dropping routes while collecting it
        // changes which other dependencies fit. Only prune this DAG retry.
        if (changed && directReturns.stream().anyMatch(proposal.firings()::containsKey)) {
            for (var invalid : directReturns) {
                PlanningCancellation.check();
                var options = retained.get(invalid.output());
                if (options == null) continue;
                if (!budget.spend(options.size())) return false;
                options.remove(invalid);
                if (options.isEmpty()) retained.remove(invalid.output());
            }
        }
        return changed;
    }

    /** Retain caller order among shortlisted routes, even when one replaces another. */
    @SuppressWarnings("deprecation")
    private List<CraftPattern<K>> candidates(K key, boolean directOnly) {
        var all = graph.patternsFor(key);
        if (all.isEmpty()) return List.of();
        var result = new ArrayList<CraftPattern<K>>(Math.min(MAX_CHOICES, all.size()));
        var order = Comparator.<Choice<K>>comparingDouble(Choice::price).thenComparingInt(Choice::sequence);
        var keep = all.size() > MAX_CHOICES ? new PriorityQueue<>(MAX_CHOICES, order.reversed()) : null;
        // Repeated registrations count toward scan work, but cannot occupy all shortlist
        // slots. Expansions sharing a source remain distinct by pattern identity.
        var active = keep == null ? null : new IdentityHashMap<CraftPattern<K>, Boolean>(MAX_CHOICES);
        int sequence = 0;
        candidate: for (var p : all) {
            if (!budget.spend()) return List.of();
            if (active != null && active.containsKey(p)) continue;
            if (p.hasStatefulInputs() || !p.executionSlots().isEmpty() || p.byproducts().size() > MAX_SIDES
                    || p.outputAmount() >= Sat.SAT || !key.equals(p.output())) continue;
            long size = 1L + p.inputs().size() + p.byproducts().size();
            if (directOnly ? size > limit / 2 : size + p.inputs().size() > limit - width) continue;
            double price = p.executionCost();
            for (var slot : p.inputs()) {
                if (!budget.spend()) return List.of();
                var routes = graph.patternsFor(slot.key());
                if (key.equals(slot.key()) || !CraftPlannerV3.bounded(slot.exactAmount(), slot.amount())
                        || (directOnly || routes.isEmpty()) && graph.ordinaryStock(slot.key()) < slot.amount())
                    continue candidate;
                // Prefer lower weighted material use. A narrow supply chain gets a small
                // surcharge, so scarce inputs do not crowd out equally priced alternatives.
                if (p.executionCost() != 0) price += slot.amount() + 1.0 / (1.0 + routes.size());
                else {
                    price = graph.ordinaryStock(slot.key()) >= Sat.mul(amount, slot.amount())
                            ? Double.NEGATIVE_INFINITY : -routes.size();
                }
            }
            if (p.executionCost() != 0) price /= Math.min(amount, p.outputAmount());
            if (keep == null) result.add(p);
            else {
                if (keep.size() == MAX_CHOICES) {
                    shortlisted = true;
                    if (price >= keep.element().price) continue;
                    active.remove(keep.remove().route);
                }
                active.put(p, Boolean.TRUE);
                keep.add(new Choice<>(p, price, sequence++));
            }
        }
        if (keep != null) {
            var ordered = new ArrayList<>(keep);
            ordered.sort(Comparator.comparingInt(Choice::sequence));
            for (var choice : ordered) result.add(choice.route);
        }
        return result;
    }
}
