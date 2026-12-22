package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Price a sibling ingredient from independent stock and from a joint return.
 * Offers rank candidate bills only. The integer allocation pays for shared
 * inputs and the original graph decides whether they can actually fire.
 */
final class V3ReturnQuotes<K> {
    record Offer<K>(long capacity, double rate, int branches, List<CraftPattern<K>> path, long inputs,
            double feedRate) {}

    private final CraftGraph<K> graph;
    private final Set<K> skip;
    private final K feed, source, target;
    private final long demand;
    private final boolean lotPricing, expand, mixed;
    private final Map<K, List<CraftPattern<K>>> reviewed;
    private final Map<K, Long> required = new HashMap<>();
    private final Map<K, Offer<K>> stock = new HashMap<>();
    private final Map<K, Offer<K>> supply = new HashMap<>();
    private final List<CraftPattern<K>> routes = new ArrayList<>();
    private final List<Offer<K>> deliveries = new ArrayList<>();
    private final List<K> queue = new ArrayList<>();
    private final Map<K, Integer> ids = new HashMap<>();
    private CraftPlannerV3.Budget budget;
    private int pos, threshold;

    V3ReturnQuotes(CraftGraph<K> graph, Set<K> skip, K feed, K source, K target, long demand,
            V3ReturnDemand.Pricing pricing, boolean expand) {
        this(graph, skip, feed, source, target, demand, pricing, expand,
                pricing == V3ReturnDemand.Pricing.LOT && !expand ? new HashMap<>() : null);
    }

    private V3ReturnQuotes(CraftGraph<K> graph, Set<K> skip, K feed, K source, K target, long demand,
            V3ReturnDemand.Pricing pricing, boolean expand, Map<K, List<CraftPattern<K>>> reviewed) {
        this.reviewed = reviewed;
        this.graph = graph;
        this.skip = skip;
        this.feed = feed;
        this.source = source;
        this.target = target;
        this.demand = demand;
        this.lotPricing = pricing != V3ReturnDemand.Pricing.PREFIX;
        this.mixed = pricing == V3ReturnDemand.Pricing.MIXED;
        this.expand = expand;
    }

    // Share structural checks only with the retry of this exact bill. The
    // queue, required lots, offers and paths all depend on the stock boundary.
    V3ReturnQuotes<K> reopen() {
        if (!lotPricing || mixed || expand) throw new IllegalStateException("not a first lot quote");
        return new V3ReturnQuotes<>(graph, skip, feed, source, target, demand, V3ReturnDemand.Pricing.LOT,
                true, reviewed);
    }

    Offer<K> stock(K key) { return stock.get(key); }
    List<Offer<K>> deliveries() { return deliveries; }
    boolean expanded() { return expand; }

    private void enqueue(K key) {
        if (ids.putIfAbsent(key, ids.size()) == null) queue.add(key);
    }

    private boolean start() {
        enqueue(target);
        if (lotPricing) required.put(target, demand);
        for (var p : graph.patternsFor(feed)) {
            if (!budget.spend()) return false;
            if (V3StockPurchase.unary(p)) {
                var key = p.inputs().getFirst().key();
                if (skip.contains(key)) continue;
                enqueue(key);
                routes.add(p);
            }
        }
        return true;
    }

    // Grow a prefix up to the next connected quote. Conflict repair prices
    // complete reference lots and needs all alternatives before allocation.
    boolean advance(CraftPlannerV3.Budget budget) {
        this.budget = budget;
        if (queue.isEmpty() && !start()) return false;
        while (pos < queue.size()) {
            int end = queue.size();
            for (; pos < end; pos++) {
                PlanningCancellation.check();
                K key = queue.get(pos);
                long lot = !expand ? 1 : required.getOrDefault(key, demand);
                if (key.equals(source) || skip.contains(key) || graph.ordinaryStock(key) >= lot) continue;
                var cached = reviewed == null ? null : reviewed.get(key);
                var choices = cached != null ? cached : graph.patternsFor(key);
                var scanned = reviewed != null && !expand ? new ArrayList<CraftPattern<K>>() : null;
                outer: for (var p : choices) {
                    if (!budget.spend()) return false;
                    if (cached == null) {
                        if (!p.byproducts().isEmpty() || V3ResidualProof.slots(p) > V3ResidualProof.MAX_SLOTS) continue;
                        if (!budget.spend(3 * p.inputs().size())) return false;
                        if (!V3StockSupport.ordinary(p)) continue;
                        boolean blocked = false;
                        for (var in : p.inputs()) {
                            if (!skip.contains(in.key())) continue;
                            if (!in.key().equals(feed) && graph.ordinaryStock(in.key()) == 0) continue outer;
                            blocked = true;
                        }
                        if (scanned != null) scanned.add(p);
                        if (!expand && blocked) continue;
                    } else if (!budget.spend(p.inputs().size())) {
                        return false;
                    }
                    routes.add(p);
                    // Back-propagate a reference lot for each intermediate.
                    // Alternative recipes can lower this estimate. It ranks
                    // quotes only and never limits the integer allocation.
                    for (var in : p.inputs()) {
                        if (lotPricing && !in.key().equals(target)) {
                            long batches = Sat.ceilDiv(required.getOrDefault(key, demand), p.outputAmount());
                            required.merge(in.key(), Sat.mul(batches, in.amount()), Math::min);
                        }
                        enqueue(in.key());
                    }
                }
                if (scanned != null) reviewed.put(key, scanned);
            }
            if (!ids.containsKey(source) || pos < queue.size() && (lotPricing || routes.size() < threshold)) continue;
            threshold = Math.max(1, routes.size()) * 2;
            if (!price()) return false;
            if (!deliveries.isEmpty()) return true;
        }
        return false;
    }

    private boolean price() {
        stock.clear();
        supply.clear();
        deliveries.clear();
        for (var key : queue) {
            if (!budget.spend()) return false;
            long count = graph.ordinaryStock(key);
            if (count > 0) stock.put(key, new Offer<>(count, 0, 0, List.of(), 0, 0));
        }
        supply.put(source, new Offer<>(Sat.SAT, 1, 0, List.of(), 0, 0));
        var consumers = new HashMap<K, List<Integer>>();
        for (int j = 0; j < routes.size(); j++) {
            if (!budget.spend(1 + routes.get(j).inputs().size())) return false;
            for (var input : routes.get(j).inputs())
                consumers.computeIfAbsent(input.key(), key -> new ArrayList<>()).add(j);
        }
        if (!propagate(false, consumers)) return false;
        if (mixed && !poolStock()) return false;
        if (expand) {
            // The funded cycle may serve more than one branch. Expose that
            // option only after independent startup has been priced. The
            // ordinary integer model must fund all competing draws together.
            var starter = stock.get(feed);
            stock.put(feed, new Offer<>(Sat.SAT, 0, 0, starter == null ? List.of() : starter.path,
                    starter == null ? 0 : starter.inputs, 1));
        }
        return propagate(true, consumers);
    }

    // A split order can exhaust several independent raw stocks. Quote the
    // union of direct purchases, keeping only one conversion per raw input.
    // Overlap with other bills is settled by the shared integer allocation.
    private boolean poolStock() {
        var offers = new HashMap<K, Map<K, CraftPattern<K>>>();
        for (var p : routes) {
            PlanningCancellation.check();
            if (!budget.spend()) return false;
            if (p.inputs().size() != 1 || skip.contains(p.output())) continue;
            var key = p.inputs().getFirst().key();
            if (key.equals(p.output()) || skip.contains(key) || capacity(p) == 0) continue;
            offers.computeIfAbsent(p.output(), ignored -> new LinkedHashMap<>())
                    .merge(key, p, (a, b) -> capacity(a) >= capacity(b) ? a : b);
        }
        for (var entry : offers.entrySet()) {
            var choices = entry.getValue();
            if (choices.size() < 2 || choices.size() > V3ResidualProof.MAX_RECIPES) continue;
            if (!budget.spend(choices.size())) return false;
            long total = 0, inputs = 0;
            for (var p : choices.values()) {
                total = Sat.add(total, capacity(p));
                inputs |= bit(p.inputs().getFirst().key());
            }
            var old = stock.get(entry.getKey());
            if (old == null || total > old.capacity)
                stock.put(entry.getKey(), new Offer<>(total, 0, 0, List.copyOf(choices.values()), inputs, 0));
        }
        return true;
    }

    private long capacity(CraftPattern<K> p) {
        var in = p.inputs().getFirst();
        return Sat.mul(graph.ordinaryStock(in.key()) / in.amount(), p.outputAmount());
    }

    // Reconsider a recipe only when an input offer improves. Keep simultaneous
    // layers so a registration order cannot leak a newly funded batch into the same pass.
    private boolean propagate(boolean active, Map<K, List<Integer>> consumers) {
        var dest = active ? supply : stock;
        var dirty = new BitSet(routes.size());
        if (!active) dirty.set(0, routes.size());
        else if (!markConsumers(dest, consumers, dirty)) return false;
        while (!dirty.isEmpty()) {
            var next = relax(active, dirty);
            if (budget.refused) return false;
            if (next.isEmpty()) break;
            for (var entry : next.entrySet()) {
                if (!budget.spend()) return false;
                dest.put(entry.getKey(), entry.getValue());
            }
            if (active && !expand && dest.containsKey(target) && dest.get(target).capacity >= demand) break;
            dirty.clear();
            if (!markConsumers(next, consumers, dirty)) return false;
        }
        return true;
    }

    private boolean markConsumers(Map<K, Offer<K>> changed, Map<K, List<Integer>> consumers, BitSet dirty) {
        for (K key : changed.keySet()) {
            if (!budget.spend()) return false;
            for (int j : consumers.getOrDefault(key, List.of())) {
                if (!budget.spend()) return false;
                dirty.set(j);
            }
        }
        return true;
    }

    // Quote a common number of batches. Every ingredient needs that much
    // capacity and at least one must be supplied from the proposed return.
    private long fundedBatches(CraftPattern<K> route) {
        long batches = Sat.SAT;
        long returned = 0;
        for (var in : route.inputs()) {
            if (!budget.spend()) return 0;
            var sale = supply.get(in.key());
            var stored = stock.get(in.key());
            long paid = sale == null ? 0 : sale.capacity / in.amount();
            long free = stored == null ? 0 : stored.capacity / in.amount();
            batches = Math.min(batches, Math.max(paid, free));
            returned = Math.max(returned, paid);
        }
        return Math.min(batches, returned);
    }

    private Offer<K> quote(K key, long units, long batches) {
        var offer = supply.get(key);
        return offer != null && offer.capacity / units >= batches ? offer : null;
    }

    private Map<K, Offer<K>> relax(boolean active, BitSet dirty) {
        var dest = active ? supply : stock;
        var next = new HashMap<K, Offer<K>>();
        outer: for (int j = dirty.nextSetBit(0); j >= 0; j = dirty.nextSetBit(j + 1)) {
            PlanningCancellation.check();
            var p = routes.get(j);
            if (!budget.spend()) return next;
            long lot = required.getOrDefault(p.output(), demand);
            if (active && graph.ordinaryStock(p.output()) >= (expand ? lot : p.outputAmount())) continue;
            long batches = 0;
            if (active && lotPricing) {
                batches = fundedBatches(p);
                if (budget.refused) return next;
                if (batches == 0) continue;
            }
            long cap = Sat.SAT;
            int branches = 0;
            int size = 1;
            double price = 0;
            double feedRate = 0;
            for (var in : p.inputs()) {
                if (!budget.spend()) return next;
                var child = active ? quote(in.key(), in.amount(), batches) : null;
                if (child != null) branches++;
                else child = stock.get(in.key());
                if (child == null || child.capacity < in.amount()) continue outer;
                cap = Math.min(cap, child.capacity / in.amount());
                price += child.rate * in.amount();
                feedRate += (in.key().equals(feed) ? 1 : child.feedRate) * in.amount();
                size += child.path.size();
            }
            if (size > V3ResidualProof.MAX_RECIPES || active && branches == 0) continue;
            cap = Sat.mul(cap, p.outputAmount());
            price /= p.outputAmount();
            feedRate /= p.outputAmount();
            var best = next.getOrDefault(p.output(), dest.get(p.output()));
            boolean terminal = active && p.output().equals(target) && cap >= demand && price > 0;
            boolean better = best == null
                    || prefer(best, cap, price, branches, size, active, lot, p.outputAmount(), feedRate);
            if (!terminal && !better) continue;
            var steps = new ArrayList<CraftPattern<K>>(size);
            steps.add(p);
            long dependencies = 0;
            long output = bit(p.output());
            for (var in : p.inputs()) {
                if (!budget.spend()) return next;
                var child = active ? quote(in.key(), in.amount(), batches) : null;
                if (child == null) child = stock.get(in.key());
                if ((child.inputs & output) != 0 && uses(child, p.output())) {
                    if (budget.refused) return next;
                    continue outer;
                }
                dependencies |= bit(in.key()) | child.inputs;
                if (child.path.isEmpty()) continue;
                if (!budget.spend(1 + child.path.size() / 8)) return next;
                steps.addAll(child.path);
            }
            var offer = new Offer<>(cap, price, branches, steps, dependencies, feedRate);
            if (terminal) deliveries.add(offer);
            if (better) next.put(p.output(), offer);
        }
        return next;
    }

    // A fixed-size membership filter avoids scanning the same subtree at
    // every join. Colliding local ids always go through an exact check.
    // Only a feed introduced by start() may be absent from the input queue.
    private long bit(K key) {
        var id = ids.get(key);
        return id == null ? 0 : 1L << (id % Long.SIZE);
    }

    private boolean uses(Offer<K> child, K output) {
        for (var step : child.path) {
            if (!budget.spend(1 + step.inputs().size())) return true;
            for (var input : step.inputs()) if (input.key().equals(output)) return true;
        }
        return false;
    }

    private boolean prefer(Offer<K> best, long cap, double price, int branches, int size, boolean active, long lot,
            long batch, double feedRate) {
        if (!active) return cap > best.capacity;
        if (Math.min(lot, cap) != Math.min(lot, best.capacity)) return cap > best.capacity;
        // A larger rate absorbs more of the jointly produced surplus instead
        // of spending other inventory. At the destination keep all funded
        // alternatives and rank them by the actual whole-lot payment.
        if (!lotPricing && price != best.rate) return price > best.rate;
        // Expanded pricing treats the loop as a supplier with unlimited
        // capacity. A second draw from it still competes with the finisher.
        if (expand && feedRate != best.feedRate) return feedRate < best.feedRate;
        if (branches != best.branches) return branches > best.branches;
        if (size != best.path.size()) return size < best.path.size();
        // Equally funded routes can require very different initial payments.
        // A smaller output lot leaves more freedom at an integral join.
        return batch < best.path.getFirst().outputAmount();
    }
}
