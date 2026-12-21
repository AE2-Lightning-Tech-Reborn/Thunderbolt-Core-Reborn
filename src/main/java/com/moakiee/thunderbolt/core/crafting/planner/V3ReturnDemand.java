package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Use the surplus of one assembly branch on a sibling branch. Eliminate unit
 * conversions to price a batch in terms of its original ingredient. This gives
 * an interval on the net flow, not a prescribed number of production steps.
 */
final class V3ReturnDemand<K> {
    private final CraftGraph<K> graph;
    private final CraftPlannerV3.Budget budget;
    private final Map<K, Offer<K>> stock = new HashMap<>();
    private final Map<K, Offer<K>> supply = new HashMap<>();
    private final List<CraftPattern<K>> routes = new ArrayList<>();
    private final List<Offer<K>> deliveries = new ArrayList<>();
    private final long demand;
    private final Set<K> skip;

    private V3ReturnDemand(CraftGraph<K> graph, CraftPlannerV3.Budget budget, long demand, Set<K> skip) {
        this.graph = graph;
        this.budget = budget;
        this.demand = demand;
        this.skip = skip;
    }

    private record Offer<K>(long capacity, double rate, int branches, List<CraftPattern<K>> path) {}
    private record Route<K>(CraftPattern<K> sale, List<CraftPattern<K>> conversions,
            long scale, long loss, long reserve) {}
    private record Bid<K>(Route<K> route, long debit, long margin, long remainder, Offer<K> delivery) {}

    static boolean isReturnConversion(CraftPattern<?> p, CraftPlannerV3.Budget budget) {
        PlanningCancellation.check();
        if (!budget.spend() || p.inputs().size() != 1 || p.byproducts().isEmpty()) return false;
        int slots = V3ResidualProof.slots(p);
        return slots <= V3ResidualProof.MAX_SLOTS && budget.spend(slots - 1) && V3StockSupport.ordinary(p);
    }

    static <K> CraftPlan<K> solve(CraftGraph<K> graph, CraftPattern<K> product, long amount,
            List<CraftPattern<K>> path, LinkedHashSet<CraftPattern<K>> selected, Set<K> states, K start,
            CraftPlannerV3.Budget budget) {
        var origin = path.get(0);
        if (states.contains(product.output()) || !budget.spend(product.inputs().size())) return null;
        var bill = V3BatchPresolve.bill(product);
        long batches = Sat.ceilDiv(amount - graph.ordinaryStock(product.output()), product.outputAmount());
        for (var side : origin.byproducts()) {
            PlanningCancellation.check();
            if (!budget.spend()) return null;
            if (states.contains(side.key())) continue;
            if (!budget.spend(states.size())) return null;
            var skip = new HashSet<>(states);
            skip.add(side.key());
            skip.add(product.output());
            for (var other : bill.entrySet()) {
                if (!budget.spend()) return null;
                if (states.contains(other.getKey())) continue;
                long demand = Sat.mul(batches, other.getValue());
                if (demand >= Sat.SAT || demand <= graph.ordinaryStock(other.getKey())) continue;
                var search = new V3ReturnDemand<>(graph, budget, demand, skip);
                var plan = search.solve(origin, side, product, other.getKey(), start, amount, selected, path.size());
                if (plan != null || budget.refused) return plan;
            }
        }
        return null;
    }

    private CraftPlan<K> solve(CraftPattern<K> origin, CraftOutput<K> side, CraftPattern<K> product,
            K other, K start, long amount, Set<CraftPattern<K>> core, int required) {
        var alternatives = new LinkedHashMap<K, List<Route<K>>>();
        var returns = graph.patternsFor(side.key());
        for (var p : returns) {
            if (!isReturnConversion(p, budget)) {
                if (budget.refused) return null;
                continue;
            }
            var slot = p.inputs().get(0);
            var chain = new ArrayList<CraftPattern<K>>();
            var rate = debit(slot.key(), new Rate(slot.amount(), 1), side.key(), chain, new HashSet<>());
            if (budget.refused) return null;
            if (rate == null) continue;
            long refund = Sat.mul(p.outputAmount(), rate.batches);
            if (rate.units <= refund) continue;
            for (var item : p.byproducts()) {
                if (!budget.spend()) return null;
                K key = item.key();
                if (skip.contains(key)) continue;
                var active = graph.patternsFor(key);
                for (var q : active) {
                    if (!budget.spend()) return null;
                    if (q.inputs().size() != 1 || q.byproducts().size() != p.byproducts().size()
                            || q.source() != p.source()) continue;
                    if (!budget.spend(3 * V3ResidualProof.slots(q))) return null;
                    if (!V3TokenCycles.sameExecution(p, q) || !V3StockSupport.ordinary(q)) continue;
                    var offer = new Route<>(q, chain, rate.batches, rate.units - refund, refund);
                    alternatives.computeIfAbsent(key, ignored -> new ArrayList<>()).add(offer);
                    break;
                }
            }
        }
        for (var entry : alternatives.entrySet()) {
            stock.clear();
            supply.clear();
            routes.clear();
            deliveries.clear();
            if (!project(other, start, entry.getKey())) {
                if (budget.refused) return null;
                continue;
            }
            var direct = stock.get(other);
            var bids = new ArrayList<Bid<K>>();
            for (var delivery : deliveries) {
                if (!budget.spend(entry.getValue().size())) return null;
                for (var route : entry.getValue()) {
                    PlanningCancellation.check();
                    if (!budget.spend(route.conversions.size())) return null;
                    double price = delivery.rate / route.sale.outputAmount();
                    double quantity = demand * price;
                    if (!(quantity > 0 && quantity < Sat.SAT)) continue;
                    long full = (long) Math.floor(quantity);
                    long rest = Math.max(0, demand - (long) (full / price));
                    if (rest > 0 && (direct == null || direct.path.isEmpty() || direct.capacity < rest)) {
                        full++;
                        rest = 0;
                    }
                    if (full == 0) continue;
                    long net = Sat.mul(full, route.loss);
                    long debit = peak(route, full, net);
                    if (budget.refused) return null;
                    long scaled = Sat.mul(debit, route.scale);
                    if (scaled < Sat.SAT && scaled >= net)
                        bids.add(new Bid<>(route, debit, scaled - net, rest, delivery));
                }
            }
            bids.sort(Comparator.<Bid<K>>comparingLong(Bid::debit).thenComparingLong(Bid::remainder));
            for (var bid : bids) {
                PlanningCancellation.check();
                if (!budget.spend()) return null;
                var route = bid.route;
                var selected = new LinkedHashSet<>(core);
                var external = stock.get(start);
                if (external != null) selected.addAll(external.path);
                selected.add(product);
                selected.addAll(route.conversions);
                selected.add(route.sale);
                selected.addAll(bid.delivery.path);
                if (selected.size() > V3ResidualProof.MAX_RECIPES) continue;
                var bands = new ArrayList<V3BatchPresolve.Band<K>>();
                if (bid.remainder > 0) {
                    selected.addAll(direct.path);
                    var q = direct.path.get(0);
                    bands.add(V3BatchPresolve.Band.batch(q, Sat.ceilDiv(bid.remainder, q.outputAmount())));
                }
                // Retain the peak funding gap while allowing whole-lot overrun.
                long gain = Sat.mul(side.amount(), route.scale);
                bands.add(new V3BatchPresolve.Band<>(origin, gain, route.sale, route.loss,
                        bid.margin, Sat.add(bid.margin, gain - 1)));
                var limits = new HashMap<K, Long>();
                for (var p : selected) {
                    if (!budget.spend(1 + p.inputs().size())) return null;
                    for (var in : p.inputs())
                        if (!in.key().equals(side.key())) limits.put(in.key(), graph.ordinaryStock(in.key()));
                }
                limits.put(product.output(), graph.ordinaryStock(product.output()));
                var plan = V3CandidateBalance.joined(graph.withStockLimits(limits), new ArrayList<>(selected),
                        required, product.output(), amount, bands, budget);
                if (plan != null || budget.refused) return plan;
            }
        }
        return null;
    }

    // The kth raw lot must be paid before any of its outputs are usable.
    // Expand sales backwards to count lots, then propagate complete batches
    // forward to bound the refunds available before each purchase.
    private long peak(Route<K> route, long sales, long net) {
        long best = Sat.ceilDiv(Sat.add(net, route.reserve), route.scale);
        long need = Sat.mul(sales, route.sale.inputs().get(0).amount());
        long lots = 0;
        for (int idx = route.conversions.size() - 1; idx >= 0; idx--) {
            var p = route.conversions.get(idx);
            lots = Sat.ceilDiv(need, p.outputAmount());
            need = Sat.mul(lots, p.inputs().get(0).amount());
        }
        if (need >= Sat.SAT || lots == 0) return best;
        return peak(route, 1, lots, best);
    }

    private long peak(Route<K> route, long first, long last, long best) {
        if (!budget.spend(route.conversions.size() + 1)) return Sat.SAT;
        PlanningCancellation.check();
        var start = route.conversions.get(0);
        long available = Sat.mul(first - 1, start.inputs().get(0).amount());
        for (var p : route.conversions) {
            long batches = available / p.inputs().get(0).amount();
            available = Sat.mul(batches, p.outputAmount());
            if (available >= Sat.SAT) return Sat.SAT;
        }
        long completed = available / route.sale.inputs().get(0).amount();
        long refunded = Sat.mul(completed, route.reserve / route.scale);
        if (refunded >= Sat.SAT) return Sat.SAT;
        // Refunds are monotone. The last cost minus the first refund is
        // an upper bound for this whole interval, including partial packs.
        long high = Sat.mul(last, start.inputs().get(0).amount()) - refunded;
        if (high <= best || first == last) return Math.max(best, high);
        long mid = first + (last - first) / 2;
        best = peak(route, mid + 1, last, best);
        return budget.refused ? Sat.SAT : peak(route, first, mid, best);
    }

    // The conversion need only divide a group of payments. Keep its rate
    // rational until the band is written. Individual firings remain integral.
    private record Rate(long units, long batches) {
        Rate through(long input, long output) {
            long a = V3BatchPresolve.gcd(units, output);
            long b = V3BatchPresolve.gcd(batches, input);
            long n = Sat.mul(units / a, input / b);
            long d = Sat.mul(batches / b, output / a);
            if (n >= Sat.SAT || d >= Sat.SAT) return null;
            long divisor = V3BatchPresolve.gcd(n, d);
            return new Rate(n / divisor, d / divisor);
        }
    }

    private Rate debit(K key, Rate rate, K source, List<CraftPattern<K>> chain, Set<K> seen) {
        if (source.equals(key)) return rate;
        if (skip.contains(key) || seen.size() >= V3ResidualProof.MAX_RECIPES || !seen.add(key)) return null;
        var options = graph.patternsFor(key);
        for (var p : options) {
            if (!budget.spend()) return null;
            if (!V3StockPurchase.unary(p)) continue;
            var in = p.inputs().get(0);
            var next = rate.through(in.amount(), p.outputAmount());
            if (next == null) continue;
            var cost = debit(in.key(), next, source, chain, seen);
            if (budget.refused) return null;
            if (cost != null) {
                chain.add(p);
                return cost;
            }
        }
        seen.remove(key);
        return null;
    }

    private boolean project(K target, K feed, K source) {
        // Treat available inventory as the boundary of this projection. Price
        // the independent supply and the proposed return separately.
        var queue = new ArrayList<K>();
        var seen = new HashSet<K>();
        queue.add(target);
        seen.add(target);
        for (var p : graph.patternsFor(feed)) {
            if (!budget.spend()) return false;
            if (V3StockPurchase.unary(p)) {
                var key = p.inputs().get(0).key();
                if (skip.contains(key)) continue;
                if (seen.add(key)) queue.add(key);
                routes.add(p);
            }
        }
        for (int i = 0; i < queue.size(); i++) {
            PlanningCancellation.check();
            K key = queue.get(i);
            var choices = graph.patternsFor(key);
            if (key.equals(source) || graph.ordinaryStock(key) > 0) continue;
            outer: for (var p : choices) {
                if (!budget.spend()) return false;
                if (!p.byproducts().isEmpty() || V3ResidualProof.slots(p) > V3ResidualProof.MAX_SLOTS) continue;
                if (!budget.spend(3 * p.inputs().size())) return false;
                if (!V3StockSupport.ordinary(p)) continue;
                for (var in : p.inputs()) if (skip.contains(in.key())) continue outer;
                routes.add(p);
                for (var in : p.inputs()) if (seen.add(in.key())) queue.add(in.key());
            }
        }
        if (!seen.contains(source)) return false;
        for (var key : queue) {
            if (!budget.spend()) return false;
            long count = graph.ordinaryStock(key);
            if (count > 0) stock.put(key, new Offer<>(count, 0, 0, List.of()));
        }
        supply.put(source, new Offer<>(Sat.SAT, 1, 0, List.of()));
        var consumers = new HashMap<K, List<Integer>>();
        for (int j = 0; j < routes.size(); j++) {
            if (!budget.spend(1 + routes.get(j).inputs().size())) return false;
            for (var input : routes.get(j).inputs())
                consumers.computeIfAbsent(input.key(), key -> new ArrayList<>()).add(j);
        }
        return propagate(false, target, consumers) && propagate(true, target, consumers);
    }

    // Reconsider a recipe only when an input offer improves. Keep simultaneous
    // layers so a registration order cannot leak a newly funded batch into the same pass.
    private boolean propagate(boolean active, K target, Map<K, List<Integer>> consumers) {
        var dest = active ? supply : stock;
        var dirty = new BitSet(routes.size());
        if (!active) dirty.set(0, routes.size());
        else if (!markConsumers(dest, consumers, dirty)) return false;
        while (!dirty.isEmpty()) {
            var next = relax(active, target, dirty);
            if (budget.refused) return false;
            if (next.isEmpty()) break;
            for (var entry : next.entrySet()) {
                if (!budget.spend()) return false;
                dest.put(entry.getKey(), entry.getValue());
            }
            if (active && dest.containsKey(target) && dest.get(target).capacity >= demand) break;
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

    private Map<K, Offer<K>> relax(boolean active, K target, BitSet dirty) {
        var dest = active ? supply : stock;
        var next = new HashMap<K, Offer<K>>();
        outer: for (int j = dirty.nextSetBit(0); j >= 0; j = dirty.nextSetBit(j + 1)) {
            var p = routes.get(j);
            if (!budget.spend()) return next;
            if (active && graph.ordinaryStock(p.output()) >= p.outputAmount()) continue;
            long cap = Sat.SAT;
            int branches = 0;
            int size = 1;
            double price = 0;
            for (var in : p.inputs()) {
                if (!budget.spend()) return next;
                var child = active ? supply.get(in.key()) : null;
                if (child != null) branches++;
                else child = stock.get(in.key());
                if (child == null || child.capacity < in.amount()) continue outer;
                cap = Math.min(cap, child.capacity / in.amount());
                price += child.rate * in.amount();
                size += child.path.size();
            }
            if (size > V3ResidualProof.MAX_RECIPES || active && branches == 0) continue;
            cap = Sat.mul(cap, p.outputAmount());
            price /= p.outputAmount();
            var best = next.getOrDefault(p.output(), dest.get(p.output()));
            boolean terminal = active && p.output().equals(target) && cap >= demand && price > 0;
            boolean better = best == null || prefer(best, cap, price, branches, size, active);
            if (!terminal && !better) continue;
            var steps = new ArrayList<CraftPattern<K>>(size);
            steps.add(p);
            for (var in : p.inputs()) {
                if (!budget.spend()) return next;
                var child = active ? supply.get(in.key()) : null;
                if (child == null) child = stock.get(in.key());
                for (var q : child.path) {
                    if (!budget.spend(1 + q.inputs().size())) return next;
                    for (var input : q.inputs()) if (input.key().equals(p.output())) continue outer;
                    steps.add(q);
                }
            }
            var offer = new Offer<>(cap, price, branches, steps);
            if (terminal) deliveries.add(offer);
            if (better) next.put(p.output(), offer);
        }
        return next;
    }

    private boolean prefer(Offer<K> best, long cap, double price, int branches, int size, boolean active) {
        if (!active) return cap > best.capacity;
        if (Math.min(demand, cap) != Math.min(demand, best.capacity)) return cap > best.capacity;
        // A larger rate absorbs more of the jointly produced surplus instead
        // of spending other inventory. At the destination keep all funded
        // alternatives and rank them by the actual whole-lot payment.
        if (price != best.rate) return price > best.rate;
        if (branches != best.branches) return branches > best.branches;
        return size < best.path.size();
    }
}
