package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Budget;
import com.moakiee.thunderbolt.core.crafting.planner.V3QuantitySearch.Batch;
import com.moakiee.thunderbolt.core.crafting.planner.V3ReturnDemand.Route;

/** Reconnect a joint output on the fractional support to a second outstanding input. */
final class V3FeedbackQuantity<K> {
    private final CraftGraph<K> graph;
    private final K target;
    private final long amount;
    private final Map<K, List<CraftPattern<K>>> routes;
    private final Map<K, List<CraftPattern<K>>> direct;
    private final Budget budget;
    private final Map<K, List<CraftPattern<K>>> preferred = new LinkedHashMap<>();

    private V3FeedbackQuantity(CraftGraph<K> graph, K target, long amount, Map<K, List<CraftPattern<K>>> routes,
            Map<K, List<CraftPattern<K>>> direct, Budget budget) {
        this.graph = graph;
        this.target = target;
        this.amount = amount;
        this.routes = routes;
        this.direct = direct;
        this.budget = budget;
    }

    static <K> Batch<K> search(CraftGraph<K> graph, K target, long amount, Map<K, List<CraftPattern<K>>> routes,
            Set<K> inputs, Map<K, List<CraftPattern<K>>> direct, V3StockSupport.PartialWork work) {
        var budget = work.completion();
        if (budget.refused || routes.size() > V3ResidualProof.MAX_RECIPES) return null;
        var projection = new V3FeedbackQuantity<>(graph, target, amount, routes, direct, budget);
        for (var choices : routes.values()) for (var origin : choices) {
            if (!budget.spend(V3ResidualProof.slots(origin))) return null;
            for (var side : origin.byproducts()) {
                // Reopen only a joint supply omitted by the stock-backed bill.
                if (inputs.contains(origin.output()) || inputs.contains(side.key()) || !routes.containsKey(side.key()))
                    continue;
                var options = V3ReturnDemand.routes(graph, origin.output(), Set.of(side.key()), budget);
                if (options == null) return null;
                for (var entry : options.entrySet()) {
                    if (!inputs.contains(entry.getKey())) continue;
                    if (!projection.rank(origin.output(), side.key(), entry.getKey())) return null;
                    entry.getValue().sort(Comparator.comparingLong(Route::reserve));
                    for (var option : entry.getValue()) {
                        var result = projection.offer(origin, side, option, entry.getValue(), work.improvement());
                        if (result != null || budget.refused) return result;
                    }
                }
            }
        }
        return null;
    }

    private Batch<K> offer(CraftPattern<K> origin, CraftOutput<K> side, Route<K> option, List<Route<K>> lots,
            Budget improvement) {
        K anchor = side.key();
        long gain = Sat.mul(origin.outputAmount(), option.scale());
        long stock = Sat.mul(graph.ordinaryStock(origin.output()), option.scale());
        long reserve = Math.max(0, option.reserve() - stock);
        var band = new V3BatchPresolve.Band<>(origin, gain, option.sale(), option.loss(), reserve,
                Sat.add(reserve, gain - 1));
        var selected = new LinkedHashSet<CraftPattern<K>>();
        var pending = new ArrayDeque<K>();
        var scanned = new LinkedHashSet<K>();
        pending.add(target);
        while (!pending.isEmpty()) {
            PlanningCancellation.check();
            K key = pending.removeFirst();
            if (!scanned.add(key) || key.equals(anchor)) continue;
            if (key.equals(option.sale().output())) {
                selected.add(option.sale());
                selected.addAll(option.conversions());
                selected.add(origin);
                for (var in : origin.inputs()) pending.addLast(in.key());
                continue;
            }
            for (var p : preferred.getOrDefault(key, List.of())) {
                if (!budget.spend(V3ResidualProof.slots(p))) return null;
                if (!p.byproducts().isEmpty()) continue;
                selected.add(p);
                for (var in : p.inputs()) pending.addLast(in.key());
            }
        }
        if (!scanned.contains(anchor) || !selected.contains(origin)) return null;
        for (var k : scanned) {
            if (graph.ordinaryStock(k) > 0 && !routes.containsKey(k)) link(k, anchor, scanned, selected);
            if (budget.refused || selected.size() > V3ResidualProof.MAX_RECIPES) return null;
        }
        // A discarded column can still pay another input through a
        // stock-backed chain. Reuse those columns before solving for lots.
        for (var k : scanned) {
            if (!preferred.containsKey(k)) continue;
            for (var p : graph.patternsFor(k)) {
                if (!budget.spend()) return null;
                if (selected.contains(p) || !V3StockPurchase.unary(p)) continue;
                var chain = outlet(p, scanned);
                if (chain != null && selected.size() + chain.size() <= V3ResidualProof.MAX_RECIPES)
                    selected.addAll(chain);
            }
        }
        var bill = List.copyOf(selected);
        var funded = settle(bill, band, null, budget);
        if (funded == null || funded.amount() >= amount || lots.size() == 1 || improvement.remaining() == 0)
            return funded;
        // Price a second lot only after the first has passed dispatch.
        // Use at most what it cost to find the funded projection.
        var extra = improvement.slice(budget.used);
        var mix = V3FeedbackMix.quote(graph, origin, side, option, lots, bill, direct, funded.plan().firings(), extra);
        if (mix == null) return funded;
        var next = settle(mix.bill(), mix.band(), mix.funding(), extra);
        return next != null && next.amount() > funded.amount() ? next : funded;
    }

    private Batch<K> settle(List<CraftPattern<K>> bill, V3BatchPresolve.Band<K> band,
            V3BatchPresolve.Funding<K> funding, Budget allowance) {
        return V3CandidateBalance.partialSupply(graph::ordinaryStock, bill, target, amount, List.of(band), funding, allowance,
                (counts, n) -> {
                    var ordered = new LinkedHashMap<CraftPattern<K>, Long>();
                    for (var p : bill) if (counts.containsKey(p)) ordered.put(p, counts.get(p));
                    return MaterialDagReplay.tryFeedbackPlan(graph, ordered, target, n, allowance);
                });
    }

    // Capacity guides route selection only. Propagate whole lots one layer
    // at a time, so registration order cannot give a cycle extra iterations.
    // Competing consumers are settled together in the integer projection.
    private boolean rank(K source, K anchor, K sale) {
        preferred.clear();
        var pool = new ArrayList<CraftPattern<K>>();
        for (var entry : routes.entrySet()) {
            var key = entry.getKey();
            if (source.equals(key) || anchor.equals(key) || sale.equals(key)) continue;
            var options = new LinkedHashSet<>(entry.getValue());
            options.addAll(V3StockSupport.stocked(graph, key, direct, budget));
            if (!budget.spend(options.size())) return false;
            for (var p : options) if (p.byproducts().isEmpty()) pool.add(p);
        }
        var capacity = new HashMap<K, Long>();
        var next = new HashMap<K, Long>();
        for (int i = 0; i < routes.size(); i++) {
            PlanningCancellation.check();
            for (var p : pool) {
                if (!budget.spend(V3ResidualProof.slots(p))) return false;
                next.merge(p.output(), capacity(p, capacity, source), Math::max);
            }
            if (capacity.equals(next)) break;
            capacity.putAll(next);
        }
        for (var p : pool) {
            if (!budget.spend(V3ResidualProof.slots(p))) return false;
            if (capacity(p, capacity, source) >= capacity.getOrDefault(p.output(), 0L)
                    || p.inputs().stream().anyMatch(i -> i.key().equals(anchor)))
                preferred.computeIfAbsent(p.output(), ignored -> new ArrayList<>()).add(p);
        }
        return true;
    }

    private long capacity(CraftPattern<K> p, Map<K, Long> capacity, K source) {
        long batches = Sat.SAT;
        for (var in : p.inputs()) {
            if (in.key().equals(source)) return 0;
            long available = Math.max(graph.ordinaryStock(in.key()), capacity.getOrDefault(in.key(), 0L));
            batches = Math.min(batches, available / in.amount());
        }
        return Sat.mul(batches, p.outputAmount());
    }

    private List<CraftPattern<K>> outlet(CraftPattern<K> p, Set<K> scanned) {
        var chain = new ArrayList<CraftPattern<K>>();
        while (chain.size() < V3ResidualProof.MAX_RECIPES && budget.spend()) {
            var input = p.inputs().getFirst();
            if (scanned.contains(input.key())) return null;
            chain.add(p);
            var tail = preferred.get(input.key());
            if (tail == null) return chain.size() > 1 && graph.ordinaryStock(input.key()) >= input.amount() ? chain : null;
            if (tail.size() != 1 || !V3StockPurchase.unary(tail.getFirst()) || chain.contains(tail.getFirst()))
                return null;
            p = tail.getFirst();
        }
        return null;
    }

    private void link(K key, K anchor, Set<K> internal, Set<CraftPattern<K>> selected) {
        for (var p : graph.patternsFor(key)) {
            if (!budget.spend(V3ResidualProof.slots(p))) return;
            if (!p.byproducts().isEmpty() || !V3StockSupport.ordinary(p)) continue;
            var path = new ArrayList<CraftPattern<K>>();
            boolean connected = false, ok = true;
            for (var in : p.inputs()) {
                K input = in.key();
                if (input.equals(anchor)) {
                    connected = true;
                    continue;
                }
                CraftPattern<K> via = null;
                for (var q : graph.patternsFor(input)) {
                    if (!budget.spend()) return;
                    if (V3StockPurchase.unary(q) && q.inputs().getFirst().key().equals(anchor)) {
                        via = q;
                        break;
                    }
                }
                if (via != null) {
                    connected = true;
                    path.add(via);
                } else if (graph.ordinaryStock(input) < in.amount()) {
                    for (var q : V3StockSupport.stocked(graph, input, direct, budget)) {
                        if (!budget.spend(V3ResidualProof.slots(q))) return;
                        if (q.inputs().stream().noneMatch(i -> internal.contains(i.key()))
                                && (via == null || q.outputAmount() > via.outputAmount())) via = q;
                    }
                    if (via == null) {
                        ok = false;
                        break;
                    }
                    path.add(via);
                }
            }
            if (ok && connected) {
                selected.add(p);
                selected.addAll(path);
                return;
            }
        }
    }
}
