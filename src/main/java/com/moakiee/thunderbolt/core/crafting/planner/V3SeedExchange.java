package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.PriorityQueue;

/**
 * A pattern may grow its own stocked output at the expense of other
 * ingredients. Look for a path that spends some of that output to replenish
 * an ingredient. An isolated growth step cannot prove conservation. Require
 * every step of the return path in the integer model, but leave its external
 * suppliers optional. Only verification of the entire vector can accept it.
 */
final class V3SeedExchange<K> {
    private final CraftGraph<K> graph;
    private final K target;
    private final ConsumptionIndex<K> index;
    private final CraftPlannerV3.Budget budget;
    private final long amount;
    private final int root;
    private final long[] stock;
    private final CraftPattern<K> product;
    private V3RecyclingSupply<K> circulation;

    private record Step(int key, int via, double cost, Step from) {}

    private V3SeedExchange(CraftGraph<K> graph, K target, CraftPattern<K> product, long amount,
            ConsumptionIndex<K> index, CraftPlannerV3.Budget budget) {
        this.graph = graph;
        this.target = target;
        this.product = product;
        this.amount = amount;
        this.index = index;
        this.budget = budget;
        root = index.keyId(target);
        stock = new long[index.keys.size()];
    }

    static <K> CraftPlan<K> tryPlan(CraftGraph<K> graph, K target, long amount,
            FeasibleConsumptionOptimizer.IndexCache<K> cache, PrimaryInputIndex<K> primary, CraftPlannerV3.Budget budget) {
        long available = graph.ordinaryStock(target);
        if (available == 0 || available >= amount || !V3LargeFrontier.admits(graph, target, amount)) return null;
        for (var route : graph.patternsFor(target)) {
            PlanningCancellation.check();
            if (!budget.spend()) return null;
            if (route.inputs().size() < 2 || !route.byproducts().isEmpty()
                    || V3ResidualProof.slots(route) > V3ResidualProof.MAX_SLOTS) continue;
            if (!budget.spend(route.inputs().size())) return null;
            if (!V3StockSupport.ordinary(route)) continue;
            long consumed = V3BatchPresolve.bill(route).getOrDefault(target, 0L);
            if (consumed <= 0 || consumed >= route.outputAmount()) continue;
            var index = cache.get(graph, target);
            if (index == null || index.keyId(target) < 0 || !budget.spend(index.keys.size())) return null;
            var plan = new V3SeedExchange<>(graph, target, route, amount, index, budget).solve(primary);
            if (plan != null || budget.refused) return plan;
        }
        return null;
    }

    private CraftPlan<K> solve(PrimaryInputIndex<K> primary) {
        for (int k = 0; k < stock.length; k++) {
            if ((k & 255) == 0) PlanningCancellation.check();
            stock[k] = graph.ordinaryStock(index.keys.get(k));
        }
        var quote = V3SupplyPrices.quoteInputs(graph, index, target, amount, stock, amount, budget);
        if (quote == null) return null;
        var plan = find(quote);
        if (plan != null || budget.refused) return plan;
        circulation = V3RecyclingSupply.replenish(graph, primary, product, budget.slice(budget.remaining() / 2));
        if (circulation != null) {
            plan = find(quote);
            if (plan != null || budget.refused) return plan;
            circulation = null;
        }
        quote.discountLots(budget);
        if (budget.refused) return null;
        plan = find(quote);
        if (plan != null || budget.refused) return plan;
        // Give replenishable routes priority over one-off stocks. A single
        // order's worth of inventory now pays for only one item of the batch.
        var bulk = V3SupplyPrices.quoteInputs(graph, index, target, amount, stock, (double) amount * amount, budget);
        return bulk == null ? null : find(bulk);
    }

    // Rank a path by length and the cost of its off-path inputs. A logarithmic
    // price keeps a single bulk lot from drowning out every other expenditure.
    private CraftPlan<K> find(V3SupplyPrices<K> quote) {
        var distance = new double[stock.length];
        Arrays.fill(distance, Double.POSITIVE_INFINITY);
        var open = new PriorityQueue<>(Comparator.comparingDouble(Step::cost).thenComparingInt(Step::key)
                .thenComparingInt(Step::via));
        for (var input : product.inputs()) {
            if (circulation != null && circulation.independent(input.key())) continue;
            int k = index.keyId(input.key());
            if (k < 0 || k == root || distance[k] == 0) continue;
            distance[k] = 0;
            open.add(new Step(k, -1, 0, null));
        }
        while (!open.isEmpty()) {
            PlanningCancellation.check();
            var step = open.remove();
            if (!budget.spend()) return null;
            int k = step.key;
            if (k == root) {
                var plan = allocate(step, quote);
                if (plan != null || budget.refused) return plan;
                continue;
            }
            if (step.cost > distance[k]) continue;
            for (int cursor = index.producerStart[k]; cursor < index.producerStart[k + 1]; cursor++) {
                int p = index.producer[cursor];
                var route = index.patterns.get(p);
                if (!budget.spend()) return null;
                if (route.inputs().isEmpty() || V3ResidualProof.slots(route) > V3ResidualProof.MAX_SLOTS) continue;
                int from = index.useStart[p], to = index.useStart[p + 1];
                if (!budget.spend(to - from)) return null;
                if (!V3StockSupport.ordinary(route)) continue;
                double total = 0;
                int missing = 0;
                boolean self = false;
                for (int j = from; j < to; j++) {
                    int in = index.useKey[j];
                    if (in == k) self = true;
                    double cost = quote.unitCost(in) * index.useAmount[j];
                    if (Double.isFinite(cost)) total += cost;
                    else missing++;
                }
                if (self || missing > 1) continue;
                for (int j = from; j < to; j++) {
                    int child = index.useKey[j];
                    if (distance[child] <= step.cost + 1) continue;
                    double value = quote.unitCost(child) * index.useAmount[j];
                    if (missing == 1 && Double.isFinite(value)) continue;
                    double cost = step.cost + 1 + Math.log1p(missing > 0 ? total : total - value);
                    if (!(cost < distance[child])) continue;
                    // Keep distinct closures of the loop, including those
                    // using a more expensive final conversion.
                    if (child != root) distance[child] = cost;
                    open.add(new Step(child, p, cost, step));
                }
            }
        }
        return null;
    }

    private CraftPlan<K> allocate(Step step, V3SupplyPrices<K> quote) {
        var support = new ArrayDeque<CraftPattern<K>>();
        for (var edge = step; edge.from != null; edge = edge.from) {
            if (support.size() >= V3ResidualProof.MAX_RECIPES - 1) return null;
            support.addFirst(index.patterns.get(edge.via));
        }
        support.addFirst(product);
        var all = new LinkedHashSet<>(support);
        var queue = new ArrayList<>(support);
        for (int pos = 0; pos < queue.size(); pos++) {
            PlanningCancellation.check();
            var p = queue.get(pos);
            if (!budget.spend(V3ResidualProof.slots(p))) return null;
            for (var in : p.inputs()) {
                int k = index.keyId(in.key());
                if (k < 0 || k == root) continue;
                var supplier = circulation == null ? null : circulation.supplier(in.key());
                if (supplier == null) supplier = quote.supplier(k);
                if (supplier != null && all.add(supplier)) queue.add(supplier);
            }
            if (queue.size() > V3ResidualProof.MAX_RECIPES) return null;
        }
        // With two linked loops, a coarse transfer can tie up the entire
        // startup stock of the other loop. Try divisible, equal-yield lots
        // first in that case. Keep the cheaper bulk quote for a single loop.
        if (circulation == null) {
            var plan = V3CandidateBalance.joined(graph, queue, support.size(), target, amount, List.of(), budget);
            if (plan != null || budget.refused) return plan;
        }
        var finer = new LinkedHashSet<CraftPattern<K>>();
        boolean changed = false;
        int required = 0;
        for (int i = 0; i < queue.size(); i++) {
            var p = queue.get(i);
            var candidate = finerLot(p);
            if (budget.refused) return null;
            changed |= candidate != p;
            finer.add(candidate);
            if (i < support.size()) required = finer.size();
        }
        if (changed) {
            var plan = V3CandidateBalance.joined(graph, new ArrayList<>(finer), required, target, amount,
                    List.of(), budget);
            if (plan != null || budget.refused) return plan;
        }
        return circulation == null ? null
                : V3CandidateBalance.joined(graph, queue, support.size(), target, amount, List.of(), budget);
    }

    private CraftPattern<K> finerLot(CraftPattern<K> route) {
        if (route.inputs().size() != 1) return route;
        var input = route.inputs().getFirst();
        if (input.amount() <= 1) return route;
        var best = route;
        for (var p : graph.patternsFor(route.output())) {
            PlanningCancellation.check();
            if (!budget.spend()) break;
            if (p.outputAmount() >= best.outputAmount() || !V3StockPurchase.unary(p)) continue;
            var in = p.inputs().getFirst();
            if (!in.key().equals(input.key()) || input.amount() % in.amount() != 0) continue;
            long scale = input.amount() / in.amount();
            if (route.outputAmount() % scale == 0 && route.outputAmount() / scale == p.outputAmount()) best = p;
        }
        return best;
    }
}
