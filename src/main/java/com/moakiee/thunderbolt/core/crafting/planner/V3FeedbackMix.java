package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Budget;
import com.moakiee.thunderbolt.core.crafting.planner.V3BatchPresolve.Band;
import com.moakiee.thunderbolt.core.crafting.planner.V3BatchPresolve.Funding;
import com.moakiee.thunderbolt.core.crafting.planner.V3ReturnDemand.Route;

/** Estimate the stock needed if the most demanding refund lots run first. */
record V3FeedbackMix<K>(List<CraftPattern<K>> bill, Band<K> band, Funding<K> funding) {
    static <K> V3FeedbackMix<K> quote(CraftGraph<K> graph, CraftPattern<K> origin, CraftOutput<K> side,
            Route<K> first, List<Route<K>> lots, List<CraftPattern<K>> bill,
            Map<K, List<CraftPattern<K>>> direct, Map<CraftPattern<K>, Long> funded, Budget budget) {
        if (budget.refused || first.conversions().isEmpty() || bill.size() >= V3ResidualProof.MAX_RECIPES
                || !funded.containsKey(first.sale())) return null;
        var pack = first.conversions().getLast();
        long size = first.sale().inputs().getFirst().amount();
        for (var bulk : lots) {
            PlanningCancellation.check();
            if (!budget.spend(1 + bulk.conversions().size())) return null;
            if (bulk.reserve() <= first.reserve() || bulk.scale() != first.scale()
                    || !bulk.conversions().equals(first.conversions())) continue;
            long larger = bulk.sale().inputs().getFirst().amount();
            // Both lots draw the same net units per pack. Express the
            // original balance on the packer so the lot split stays free.
            long debit = Sat.mul(first.loss(), larger);
            if (debit >= Sat.SAT || debit != Sat.mul(bulk.loss(), size)) continue;
            long cost = Sat.mul(pack.outputAmount(), first.loss());
            if (cost >= Sat.SAT) continue;
            long divisor = V3BatchPresolve.gcd(cost, size);
            long scale = Sat.mul(first.scale(), size / divisor);
            long gain = Sat.mul(origin.outputAmount(), scale);
            long stock = Sat.mul(graph.ordinaryStock(origin.output()), first.scale());
            long reserve = Sat.mul(Math.max(0, bulk.reserve() - stock), size / divisor);
            if (gain >= Sat.SAT || stock >= Sat.SAT || reserve >= Sat.SAT) continue;
            var band = new Band<>(origin, gain, pack, cost / divisor, reserve, Sat.add(reserve, gain - 1));
            for (var bridge : bill) {
                if (!budget.spend()) return null;
                if (!funded.containsKey(bridge) || !bridge.byproducts().isEmpty() || bridge.inputs().size() != 1
                        || !bridge.inputs().getFirst().key().equals(side.key())) continue;
                var mixed = reopen(graph, bill, bridge.output(), first.sale(), bulk.sale(), direct, budget);
                if (mixed == null) return null;
                var limit = funding(graph, origin, side, first, bulk, bridge, mixed, funded, budget);
                if (limit != null) return new V3FeedbackMix<>(mixed, band, limit);
                if (budget.refused) return null;
            }
        }
        return null;
    }

    // A larger lot also changes stock sharing outside the return loop.
    // Reopen cached stock purchases only at the bridge and contested inputs.
    private static <K> List<CraftPattern<K>> reopen(CraftGraph<K> graph, List<CraftPattern<K>> bill, K shared,
            CraftPattern<K> first, CraftPattern<K> bulk, Map<K, List<CraftPattern<K>>> direct, Budget budget) {
        var mixed = new LinkedHashSet<CraftPattern<K>>();
        var seen = new HashSet<K>();
        var contested = new HashSet<K>();
        for (var p : bill) {
            if (!budget.spend(V3ResidualProof.slots(p))) return null;
            mixed.add(p);
            if (p == first) mixed.add(bulk);
            for (var in : p.inputs()) {
                if (graph.ordinaryStock(in.key()) > 0 && !seen.add(in.key())) contested.add(in.key());
            }
        }
        var keys = new LinkedHashSet<K>();
        keys.add(shared);
        for (var p : bill) for (var in : p.inputs()) if (contested.contains(in.key())) keys.add(p.output());
        for (K key : keys) {
            for (var p : direct.getOrDefault(key, List.of())) {
                if (!budget.spend()) return null;
                if (mixed.size() == V3ResidualProof.MAX_RECIPES) return List.copyOf(mixed);
                mixed.add(p);
            }
        }
        return List.copyOf(mixed);
    }

    // A side output buys more of a shared ingredient. A sale can unlock a
    // sibling that spends it before the next replenishment. Count only the
    // excess of this draw over the net replenishment needed to earn the lot.
    // Earlier small sales cannot be assumed to subsidize the expensive one.
    private static <K> Funding<K> funding(CraftGraph<K> graph, CraftPattern<K> origin, CraftOutput<K> side,
            Route<K> first, Route<K> bulk, CraftPattern<K> bridge, List<CraftPattern<K>> bill,
            Map<CraftPattern<K>, Long> funded, Budget budget) {
        K shared = bridge.output();
        var raw = prices(bill, shared, budget);
        if (budget.refused) return null;
        var sold = prices(bill, first.sale().output(), budget);
        if (budget.refused) return null;
        double draw = 0;
        for (var p : bill) {
            if (!budget.spend(V3ResidualProof.slots(p))) return null;
            double paid = units(p, sold);
            if (paid > 0) draw = Math.max(draw, units(p, raw) / paid);
        }
        // Multiply through by one whole source lot before subtracting
        // nearly equal prices. No per-unit rounding at the refund boundary.
        long scale = Sat.mul(origin.outputAmount(), first.scale());
        double rate = (double) bridge.outputAmount() / bridge.inputs().getFirst().amount();
        double refill = rate * side.amount() - units(origin, raw);
        draw *= scale;
        double excess = bulk.sale().outputAmount() * draw - bulk.loss() * refill;
        if (!(excess > 0 && Double.isFinite(excess)) || first.sale().outputAmount() * draw > first.loss() * refill)
            return null;
        var net = new IdentityHashMap<CraftPattern<K>, Double>();
        net.put(bulk.sale(), -excess);
        for (var p : bill) {
            if (p == bridge) continue;
            if (p.output().equals(shared)) net.merge(p, (double) p.outputAmount() * scale, Double::sum);
            for (var in : p.inputs()) {
                if (in.key().equals(side.key())) net.merge(p, -rate * scale * in.amount(), Double::sum);
            }
        }
        var outlets = new ArrayList<CraftPattern<K>>();
        for (var p : bill) {
            if (p.byproducts().isEmpty() && funded.containsKey(p) && net.getOrDefault(p, 0.0) < 0) outlets.add(p);
        }
        return new Funding<>(Sat.mul(graph.ordinaryStock(shared), scale), net, first.sale(), outlets);
    }

    // Propagate material per unit through ordinary steps. Freeze each
    // layer and bound the path length. These rates guide candidate selection
    // only, including in the presence of cycles or competing suppliers.
    private static <K> Map<K, Double> prices(List<CraftPattern<K>> bill, K key, Budget budget) {
        var prices = new HashMap<K, Double>();
        prices.put(key, 1.0);
        for (int i = 0; i < bill.size(); i++) {
            PlanningCancellation.check();
            var next = new HashMap<>(prices);
            for (var p : bill) {
                if (!budget.spend(V3ResidualProof.slots(p))) return prices;
                if (!p.byproducts().isEmpty() || p.output().equals(key)) continue;
                double rate = units(p, prices) / p.outputAmount();
                if (rate > 0) next.merge(p.output(), rate, Math::max);
            }
            if (next.equals(prices)) break;
            prices = next;
        }
        return prices;
    }

    private static <K> double units(CraftPattern<K> p, Map<K, Double> prices) {
        double amount = 0;
        for (var in : p.inputs()) amount += in.amount() * prices.getOrDefault(in.key(), 0.0);
        return amount;
    }
}
