package com.moakiee.thunderbolt.core.crafting.planner;

import com.moakiee.thunderbolt.core.crafting.planner.V3ReturnQuotes.Offer;
import java.util.ArrayList;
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
    private CraftPlannerV3.Budget budget;
    private final CraftPlannerV3.Budget completion;
    private final Assembly<K> assembly;
    enum Pricing { PREFIX, LOT, MIXED }
    private final Pricing pricing;
    private final long demand;
    private final Set<K> skip;

    private record Assembly<K>(CraftPattern<K> origin, CraftOutput<K> side, CraftPattern<K> product,
            K other, K start, long amount, Set<CraftPattern<K>> core, int required) {}

    private V3ReturnDemand(CraftGraph<K> graph, Assembly<K> assembly, long demand, Set<K> skip,
            CraftPlannerV3.Budget budget, CraftPlannerV3.Budget completion, Pricing pricing) {
        this.pricing = pricing;
        this.graph = graph;
        this.assembly = assembly;
        this.completion = completion;
        this.budget = budget;
        this.demand = demand;
        this.skip = skip;
    }

    record Route<K>(CraftPattern<K> sale, List<CraftPattern<K>> conversions,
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
            CraftPlannerV3.Budget budget, CraftPlannerV3.Budget completion, Pricing pricing, V3ReturnMix<K> mix) {
        var origin = path.get(0);
        if (states.contains(product.output()) || !budget.spend(product.inputs().size())) return null;
        var bill = V3BatchPresolve.bill(product);
        long batches = mix == null ? Sat.ceilDiv(amount - graph.ordinaryStock(product.output()), product.outputAmount())
                : mix.batches();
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
                var assembly = new Assembly<>(origin, side, product, other.getKey(), start, amount, selected, path.size());
                var plan = new V3ReturnDemand<>(graph, assembly, demand, skip, budget, completion, pricing).solve(mix);
                if (plan != null || budget.refused) return plan;
            }
        }
        return null;
    }

    private CraftPlan<K> solve(V3ReturnMix<K> mix) {
        var side = assembly.side;
        var alternatives = routes(graph, side.key(), skip, budget);
        if (alternatives == null) return null;
        for (var entry : alternatives.entrySet()) {
            if (mix != null) {
                var plan = split(mix, entry.getKey(), entry.getValue());
                if (plan != null || budget.refused) return plan;
                continue;
            }
            var quotes = new V3ReturnQuotes<>(graph, skip, assembly.start, entry.getKey(),
                    assembly.other, demand, pricing, false);
            var plan = project(entry.getValue(), quotes);
            if (plan != null || budget.refused) return plan;
            // Only a known conflict justifies looking through stocked inputs.
            // Try the smaller inventory-funded bill before opening its suppliers.
            if (pricing == Pricing.LOT) {
                plan = project(entry.getValue(), quotes.reopen());
                if (plan != null || budget.refused) return plan;
            }
        }
        return null;
    }

    // Reuse the same physical conversion and net debit calculation for
    // fixed demand and for variable-quantity projections. Only registered
    // primary orientations may justify a sale on the selected bill.
    static <K> Map<K, List<Route<K>>> routes(CraftGraph<K> graph, K source, Set<K> skip,
            CraftPlannerV3.Budget budget) {
        var alternatives = new LinkedHashMap<K, List<Route<K>>>();
        var returns = graph.patternsFor(source);
        for (var p : returns) {
            if (!isReturnConversion(p, budget)) {
                if (budget.refused) return null;
                continue;
            }
            var slot = p.inputs().get(0);
            var chain = new ArrayList<CraftPattern<K>>();
            var rate = debit(graph, slot.key(), new Rate(slot.amount(), 1), source, chain, new HashSet<>(), skip, budget);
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
        return alternatives;
    }

    private CraftPlan<K> project(List<Route<K>> options, V3ReturnQuotes<K> quotes) {
        while (quotes.advance(budget)) {
            // Only a connection to a funded sale can access completion work.
            budget = completion;
            var plan = settle(options, quotes);
            if (plan != null || budget.refused) return plan;
        }
        return null;
    }

    private CraftPlan<K> split(V3ReturnMix<K> mix, K source, List<Route<K>> options) {
        if (!budget.spend(skip.size() + assembly.core.size())) return null;
        var cut = new HashSet<>(skip);
        var base = new LinkedHashSet<>(assembly.core);
        if (!mix.attach(assembly.other, source, cut, base, budget)) return null;
        var starter = mix.starter(graph, base, skip, budget);
        if (starter == null) return null;
        var alias = returnPrimary();
        if (alias == null) return null;
        var quotes = new V3ReturnQuotes<>(graph, cut, assembly.start, source, assembly.other, demand, pricing, true);
        if (!quotes.advance(budget)) return null;
        if (!mix.order(base, quotes.deliveries(), budget) || !budget.spend(options.size())) return null;
        options.sort(Comparator.comparingLong(Route::reserve));
        long remaining = (long) quotes.deliveries().size() * options.size();
        for (var delivery : quotes.deliveries()) {
            for (var route : options) {
                PlanningCancellation.check();
                if (!budget.spend(base.size() + route.conversions.size() + delivery.path().size())) return null;
                var selected = new LinkedHashSet<>(base);
                selected.addAll(route.conversions);
                selected.add(route.sale);
                selected.addAll(delivery.path());
                var bands = new ArrayList<V3BatchPresolve.Band<K>>();
                bands.add(starter);
                // Price the refundable part of the next lot as collateral.
                // Let the integer solve divide the order between finishers.
                int shares = --remaining == 0 ? 1 : 2;
                var plan = balance(selected, bands, route, route.reserve, shares, alias);
                if (plan != null || budget.refused) return plan;
            }
        }
        return null;
    }

    private CraftPlan<K> settle(List<Route<K>> options, V3ReturnQuotes<K> quotes) {
        var direct = quotes.stock(assembly.other);
        var bids = new ArrayList<Bid<K>>();
        for (var delivery : quotes.deliveries()) {
            if (!budget.spend(options.size())) return null;
            for (var route : options) {
                PlanningCancellation.check();
                if (!budget.spend(route.conversions.size())) return null;
                double price = delivery.rate() / route.sale.outputAmount();
                double quantity = demand * price;
                if (!(quantity > 0 && quantity < Sat.SAT)) continue;
                long full = (long) Math.floor(quantity);
                long rest = Math.max(0, demand - (long) (full / price));
                if (rest > 0 && (direct == null || direct.path().isEmpty() || direct.capacity() < rest)) {
                    full++;
                    rest = 0;
                }
                if (full > 0) bid(bids, delivery, route, full, rest);
                // A locally affordable remainder can consume a starter that
                // the feedback loop needs. Also quote a whole return lot.
                if (pricing == Pricing.LOT && rest > 0) bid(bids, delivery, route, full + 1, 0);
                if (budget.refused) return null;
            }
        }
        if (!quotes.expanded()) {
            bids.sort(Comparator.<Bid<K>>comparingLong(Bid::debit).thenComparingLong(Bid::remainder));
        } else {
            // An integral unit rate avoids accumulating fractional payments at
            // the joins. Prefer shorter bills and less collateral on ties.
            bids.sort(Comparator.<Bid<K>>comparingDouble(b -> Math.abs(b.delivery.rate() - Math.rint(b.delivery.rate())))
                    .thenComparingDouble(b -> b.delivery.rate())
                    .thenComparingInt(b -> b.delivery.path().size()).thenComparingLong(Bid::margin));
        }
        int pending = bids.size();
        for (var bid : bids) {
            PlanningCancellation.check();
            if (!budget.spend()) return null;
            // Several deliveries can quote the same sale. Splitting the
            // remaining work equally across their Cartesian product can
            // starve even the first integer solve. Retain a sibling search.
            int shares = quotes.expanded() ? Math.min(2, pending) : pending;
            var plan = allocate(bid, direct, quotes.stock(assembly.start), shares);
            pending--;
            if (plan != null && quotes.expanded() && budget.remaining() > 0) {
                // The easiest lot to start may be costly over the whole bill.
                // Compare the lowest debit for this delivery only, retaining
                // work for the alternative primary orientation in balance().
                var cheapest = bid;
                if (!budget.spend(bids.size())) return plan;
                for (var other : bids) {
                    PlanningCancellation.check();
                    if (other.delivery == bid.delivery && other.debit < cheapest.debit) cheapest = other;
                }
                if (cheapest != bid) {
                    var alternative = allocate(cheapest, direct, quotes.stock(assembly.start), 2);
                    if (alternative != null && new PlanImprovement<>(plan).improvedCost(alternative) != null)
                        return alternative;
                }
            }
            if (plan != null || budget.refused) return plan;
        }
        return null;
    }

    private void bid(List<Bid<K>> bids, Offer<K> delivery, Route<K> route, long sales, long rest) {
        long net = Sat.mul(sales, route.loss);
        long debit = peak(route, sales, net);
        long scaled = Sat.mul(debit, route.scale);
        if (scaled < Sat.SAT && scaled >= net)
            bids.add(new Bid<>(route, debit, scaled - net, rest, delivery));
    }

    // Quote one independent startup batch. This is a candidate constraint,
    // not evidence that a different startup or dispatch is impossible.
    private boolean startup(Set<CraftPattern<K>> selected, List<V3BatchPresolve.Band<K>> bands) {
        K start = assembly.start;
        long initial = graph.ordinaryStock(start);
        long required = 0;
        int left = assembly.required;
        for (var p : assembly.core) {
            if (left-- == 0) break;
            if (!budget.spend(p.inputs().size())) return false;
            long need = 0;
            for (var in : p.inputs()) if (in.key().equals(start)) need = Sat.add(need, in.amount());
            required = Math.max(required, need);
        }
        if (initial >= required) return true;
        for (var p : selected) {
            if (!budget.spend()) return false;
            if (!p.output().equals(start) || p.inputs().size() != 1 || skip.contains(p.inputs().get(0).key())) continue;
            long batches = Sat.ceilDiv(required - initial, p.outputAmount());
            if (batches <= V3CandidateBalance.MAX_INPUT)
                bands.add(new V3BatchPresolve.Band<>(p, 1, null, 0, batches, V3CandidateBalance.MAX_INPUT));
            break;
        }
        return true;
    }

    private CraftPlan<K> allocate(Bid<K> bid, Offer<K> direct, Offer<K> external, int pending) {
        var product = assembly.product;
        var route = bid.route;
        var selected = new LinkedHashSet<>(assembly.core);
        if (external != null) selected.addAll(external.path());
        selected.add(product);
        selected.addAll(route.conversions);
        selected.add(route.sale);
        selected.addAll(bid.delivery.path());
        if (selected.size() > V3ResidualProof.MAX_RECIPES) return null;
        var bands = new ArrayList<V3BatchPresolve.Band<K>>();
        if (bid.remainder > 0) {
            selected.addAll(direct.path());
            var q = direct.path().get(0);
            bands.add(V3BatchPresolve.Band.batch(q, Sat.ceilDiv(bid.remainder, q.outputAmount())));
        }
        if (!startup(selected, bands)) return null;
        return balance(selected, bands, route, bid.margin, pending, null);
    }

    private CraftPlan<K> balance(Set<CraftPattern<K>> selected, List<V3BatchPresolve.Band<K>> bands,
            Route<K> route, long margin, int pending, CraftPattern<K> primary) {
        if (selected.size() > V3ResidualProof.MAX_RECIPES) return null;
        var side = assembly.side;
        K target = assembly.product.output();
        var limits = new HashMap<K, Long>();
        for (var p : selected) {
            if (!budget.spend(1 + p.inputs().size())) return null;
            for (var in : p.inputs())
                if (!in.key().equals(side.key())) limits.put(in.key(), graph.ordinaryStock(in.key()));
        }
        limits.put(target, graph.ordinaryStock(target));
        var local = graph.withStockLimits(limits);
        var patterns = new ArrayList<>(selected);
        long gain = Sat.mul(side.amount(), route.scale);
        long upper = Sat.add(margin, gain - 1);
        if (gain >= Sat.SAT || upper >= Sat.SAT) return null;
        // Retain the peak funding gap while allowing whole-lot overrun.
        if (primary == null) {
            bands.add(new V3BatchPresolve.Band<>(assembly.origin, gain, route.sale, route.loss, margin, upper));
            var plan = V3CandidateBalance.joined(local, patterns, assembly.required, target, assembly.amount, bands,
                    budget.slice(budget.remaining() / pending));
            if (plan != null || budget.refused) return plan;
            bands.remove(bands.size() - 1);
            primary = returnPrimary();
            if (primary == null) return null;
        }
        patterns.set(0, primary);
        bands.add(new V3BatchPresolve.Band<>(primary, gain, route.sale, route.loss, margin, upper));
        return V3CandidateBalance.joined(local, patterns, assembly.required, target, assembly.amount, bands,
                budget.slice(budget.remaining() / pending));
    }

    // Only a second registered orientation of this same physical execution
    // can use the refund as its primary justification.
    private CraftPattern<K> returnPrimary() {
        var origin = assembly.origin;
        for (var alias : graph.patternsFor(assembly.side.key())) {
            PlanningCancellation.check();
            if (!budget.spend()) return null;
            if (alias.source() != origin.source() || alias == origin) continue;
            int slots = V3ResidualProof.slots(alias);
            if (slots > V3ResidualProof.MAX_SLOTS) continue;
            if (!budget.spend(3 * slots)) return null;
            if (V3TokenCycles.sameExecution(origin, alias) && V3StockSupport.ordinary(alias)) return alias;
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

    private static <K> Rate debit(CraftGraph<K> graph, K key, Rate rate, K source, List<CraftPattern<K>> chain,
            Set<K> seen, Set<K> skip, CraftPlannerV3.Budget budget) {
        if (source.equals(key)) return rate;
        if (skip.contains(key) || seen.size() >= V3ResidualProof.MAX_RECIPES || !seen.add(key)) return null;
        var options = graph.patternsFor(key);
        for (var p : options) {
            if (!budget.spend()) return null;
            if (!V3StockPurchase.unary(p)) continue;
            var in = p.inputs().get(0);
            var next = rate.through(in.amount(), p.outputAmount());
            if (next == null) continue;
            var cost = debit(graph, in.key(), next, source, chain, seen, skip, budget);
            if (budget.refused) return null;
            if (cost != null) {
                chain.add(p);
                return cost;
            }
        }
        seen.remove(key);
        return null;
    }
}
