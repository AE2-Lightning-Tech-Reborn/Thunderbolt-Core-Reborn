package com.moakiee.thunderbolt.core.crafting.planner;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Price and assemble demand outside a proposed resource exchange. */
final class V3ExchangeOrder<K> {
    private final V3SupplyColumns<K> model;
    private final CraftPlannerV3.Budget budget;
    private final K hub;
    private final Set<K> frontier;
    private final Map<CraftPattern<K>, Long> active = new LinkedHashMap<>();
    private final Map<K, Long> balance = new HashMap<>();
    private final Map<K, Long> stock = new HashMap<>();
    private final Map<K, CraftPattern<K>> choices = new HashMap<>();
    private final Set<K> internal = new HashSet<>();
    long quantum;

    V3ExchangeOrder(V3SupplyColumns<K> model, CraftPlannerV3.Budget budget, K hub, Set<K> frontier) {
        this.model = model;
        this.budget = budget;
        this.hub = hub;
        this.frontier = frontier;
    }

    boolean prepare(long amount) {
        var target = model.index.keys.getFirst();
        var order = new ArrayList<K>();
        if (!price() || !visit(target, new HashSet<>(), order)) return false;
        balance.put(target, amount);
        for (int i = order.size() - 1; i >= 0; i--) {
            var key = order.get(i);
            long demand = draw(key);
            if (demand > 0) {
                var p = choices.get(key);
                if (!add(p, Sat.ceilDiv(demand, p.outputAmount()))) return false;
                for (var in : p.inputs()) if (in.key().equals(hub))
                    quantum = V3BatchPresolve.gcd(quantum, in.amount());
            }
        }
        return quantum > 0 && balance.getOrDefault(hub, 0L) > 0;
    }

    long paymentCount(CraftPattern<K> payment) {
        int paid = model.index.keyId(payment.output());
        return Sat.ceilDiv(model.sourceRoute(paid).outputAmount(), payment.outputAmount());
    }

    CraftPlan<K> finish(long amount, V3SupplyExchange.Basis<K> basis, CraftPattern<K> payment) {
        for (var p : basis.counts().keySet()) internal.add(p.output());
        for (var key : frontier) if (!external(key, basis)) return null;
        // Displace a whole independent batch. Leave enough real inventory to
        // pay the next inlet even if all competing withdrawals are served first.
        long payments = paymentCount(payment);
        if (!add(payment, payments)) return null;
        long demand = balance.get(hub);
        // Keep one return at the end. Inventory-funded batches can substitute
        // for complete periods whenever they are cheaper per unit of net supply.
        long reserve = basis.reserve();
        var source = stockSource();
        if (source == null) return null;
        long capacity = source.capacity;
        long required = Sat.add(demand, reserve);
        if (required >= Sat.SAT) return null;
        long fewest = Math.max(1, Sat.ceilDiv(Math.max(0, required - capacity), basis.gain()));
        long most = (required - basis.input()) / basis.gain();
        if (fewest > most) return null;
        boolean preferTurns = !source.lots.isEmpty() && (double) basis.cost() / basis.gain()
                < (double) source.lots.getFirst().executionCost() / source.lots.getFirst().outputAmount();
        long unit = source.primary == null ? 1 : source.primary.outputAmount();
        long turns = align(required - available(hub), basis.gain(), unit, fewest, most, preferTurns);
        for (var e : basis.counts().entrySet()) if (!add(e.getKey(), Sat.mul(e.getValue(), turns))) return null;
        long raw = required - turns * basis.gain();
        if (raw < basis.input() || raw > capacity || !seed(source, raw) || !replenish()) return null;
        if (budget.refused || !budget.spend(active.size() * 4)) return null;
        return MaterialDagReplay.tryFeedbackPlan(model.graph.withStockLimits(stock), active,
                model.index.keys.getFirst(), amount, budget);
    }

    // Pay for the order and the final reserve with whole raw lots and
    // whole turns. Round the total up to the joint gcd, then solve the
    // congruence for the cheapest endpoint in the funded interval.
    private static long align(long need, long gain, long unit, long low, long high, boolean maximize) {
        long endpoint = maximize ? high : low;
        long gcd = V3BatchPresolve.gcd(gain, unit);
        long period = unit / gcd;
        if (period == 1 || low == high) return endpoint;
        var modulus = BigInteger.valueOf(period);
        long first = BigInteger.valueOf(Math.ceilDiv(need, gcd))
                .multiply(BigInteger.valueOf(gain / gcd).modInverse(modulus)).mod(modulus).longValueExact();
        long offset = Math.floorMod(maximize ? high - first : first - low, period);
        if (offset > high - low) return endpoint;
        return maximize ? high - offset : low + offset;
    }

    // Prices propose a policy only. Cyclic, saturated and incomplete policies are discarded.
    private boolean price() {
        double[] cost = new double[model.rows];
        Arrays.fill(cost, Double.POSITIVE_INFINITY);
        int raw = model.row[model.index.keyId(hub)];
        cost[raw] = 1;
        for (K key : frontier) {
            int row = model.row[model.index.keyId(key)];
            if (row < 0) return false;
            cost[row] = 1;
        }
        int[] pick = new int[model.rows];
        Arrays.fill(pick, -1);
        while (true) {
            double previous = cost[0];
            if (!budget.spend(1 + model.columns.size() / 8)) return false;
            boolean change = false;
            for (int j = model.columns.size() - 1; j >= 0; j--) {
                if ((j & 255) == 0) PlanningCancellation.check();
                var c = model.columns.get(j);
                if (c.seed >= 0) continue;
                double price = 0;
                for (int a = 0; a < c.rows.length; a++)
                    if (c.values[a] < 0) price -= c.values[a] * cost[c.rows[a]];
                if (!Double.isFinite(price)) continue;
                for (int a = 0; a < c.rows.length; a++) {
                    int k = c.rows[a];
                    if (c.values[a] <= 0 || k == raw || frontier.contains(model.index.keys.get(model.keys[k]))) continue;
                    double candidate = price / c.values[a];
                    if (candidate >= cost[k]) continue;
                    cost[k] = candidate;
                    pick[k] = j;
                    change = true;
                }
            }
            if (!change || Double.isFinite(previous) && cost[0] == previous) break;
        }
        for (int i = 0; i < pick.length; i++) {
            if (pick[i] < 0) continue;
            var col = model.columns.get(pick[i]);
            K key = model.index.keys.get(model.keys[i]);
            if (col.route.output().equals(key)) choices.put(key, col.route);
            else for (var p : col.aliases) if (p.output().equals(key)) choices.put(key, p);
        }
        return true;
    }

    private boolean visit(K key, Set<K> seen, List<K> order) {
        if (key.equals(hub) || frontier.contains(key) || model.source[model.index.keyId(key)] >= 0) return true;
        if (!seen.add(key)) return order.contains(key);
        var p = choices.get(key);
        if (p == null || seen.size() > V3ResidualProof.MAX_RECIPES || !budget.spend(1 + p.inputs().size())) return false;
        for (var in : p.inputs()) if (!visit(in.key(), seen, order)) return false;
        order.add(key);
        return true;
    }

    // If a component intermediate is also needed by a sibling, refill it from
    // outside the component. Move upstream until a stocked source is reachable.
    private boolean external(K key, V3SupplyExchange.Basis<K> basis) {
        var pending = new ArrayList<K>();
        pending.add(key);
        for (int i = 0; i < pending.size(); i++) {
            PlanningCancellation.check();
            key = pending.get(i);
            long need = draw(key);
            if (need <= 0) continue;
            if (supply(key, need)) continue;
            if (budget.refused) return false;
            CraftPattern<K> via = null;
            for (var p : basis.counts().keySet()) if (p.output().equals(key)) via = p;
            if (via == null || !V3StockPurchase.unary(via) || !add(via, Sat.ceilDiv(need, via.outputAmount()))) return false;
            pending.add(via.inputs().getFirst().key());
        }
        return true;
    }

    private boolean supply(K key, long need) {
        var paid = V3StockPurchase.find(model.graph, key, need, internal,
                k -> available(k) - balance.getOrDefault(k, 0L), Sat.SAT, budget);
        if (paid == null) return false;
        for (var v = paid; v.parent() != null; v = v.parent())
            if (!add(v.recipe(), v.batches())) return false;
        for (var v = paid; v.parent() != null; v = v.parent())
            if (draw(v.key()) > 0) return false;
        return true;
    }

    private long available(K key) {
        return model.graph.ordinaryStock(key) - stock.getOrDefault(key, 0L);
    }

    // Quote independent raw material by its full output, including any
    // stock already held at the cut. Larger equivalent lots compete by cost.
    private record Source<K>(CraftPattern<K> primary, long capacity, List<CraftPattern<K>> lots) {}

    private Source<K> stockSource() {
        var routes = model.graph.patternsFor(hub);
        if (!budget.spend(routes.size())) return null;
        CraftPattern<K> best = null;
        long cap = 0;
        long held = available(hub);
        for (var p : routes) {
            if (!V3StockPurchase.unary(p)) continue;
            var input = p.inputs().getFirst();
            if (internal.contains(input.key())) continue;
            long output = Sat.mul(available(input.key()) / input.amount(), p.outputAmount());
            // Maximize funded output. Prefer the smaller denomination at equal capacity.
            if (output > cap || output == cap && best != null && p.outputAmount() < best.outputAmount()) {
                best = p;
                cap = output;
            }
        }
        if (best == null) return held > 0 ? new Source<>(null, held, List.of()) : null;
        var lots = new ArrayList<CraftPattern<K>>();
        var unit = best.inputs().getFirst();
        if (!budget.spend(routes.size())) return null;
        for (var p : routes) {
            if (!V3StockPurchase.unary(p)) continue;
            var input = p.inputs().getFirst();
            if (!unit.key().equals(input.key())) continue;
            long left = Sat.mul(input.amount(), best.outputAmount());
            if (left < Sat.SAT && left == Sat.mul(unit.amount(), p.outputAmount())) lots.add(p);
        }
        // Equal unit prices are common. Spend the largest whole lots first to
        // minimize firings, then pay for the remainder with smaller denominations.
        lots.sort(Comparator.<CraftPattern<K>>comparingDouble(p -> (double) p.executionCost() / p.outputAmount())
                .thenComparing(Comparator.comparingLong(CraftPattern<K>::outputAmount).reversed()));
        return new Source<>(best, Sat.add(held, cap), lots);
    }

    private boolean seed(Source<K> source, long raw) {
        long take = Math.min(available(hub), raw);
        if (take < raw && source.primary != null) {
            long excess = Math.floorMod(take - raw, source.primary.outputAmount());
            take = Math.max(0, take - excess);
        }
        if (take > 0) {
            stock.merge(hub, take, Long::sum);
            if (!post(hub, -take)) return false;
            raw -= take;
        }
        if (raw <= 0) return true;
        var single = source.primary;
        if (single == null) return false;
        for (var p : source.lots) {
            if (p.outputAmount() > raw || p.outputAmount() % single.outputAmount() != 0) continue;
            if (!add(p, raw / p.outputAmount())) return false;
            raw %= p.outputAmount();
        }
        if (raw > 0 && !add(single, Sat.ceilDiv(raw, single.outputAmount()))) return false;
        return draw(single.inputs().getFirst().key()) <= 0;
    }

    private boolean replenish() {
        if (!budget.spend(model.sources)) return false;
        for (int a = model.sources - 1; a >= 0; a--) {
            if ((a & 255) == 0) PlanningCancellation.check();
            int id = model.order[a];
            K key = model.index.keys.get(id);
            long needed = draw(key);
            if (needed > 0) {
                var p = model.sourceRoute(id);
                if (!add(p, Sat.ceilDiv(needed, p.outputAmount()))) return false;
            }
        }
        return true;
    }

    private long draw(K key) {
        long need = balance.getOrDefault(key, 0L);
        if (need <= 0) return need;
        long take = Math.min(need, available(key));
        if (take > 0) {
            stock.merge(key, take, Long::sum);
            balance.put(key, need - take);
        }
        return need - take;
    }

    private boolean add(CraftPattern<K> p, long n) {
        if (n <= 0 || n >= Sat.SAT || !budget.spend(1 + p.inputs().size() + p.byproducts().size())
                || active.merge(p, n, Sat::add) >= Sat.SAT || active.size() > V3ResidualProof.MAX_RECIPES) return false;
        if (!post(p.output(), -Sat.mul(n, p.outputAmount()))) return false;
        for (var slot : p.inputs()) if (!post(slot.key(), Sat.mul(n, slot.amount()))) return false;
        for (var side : p.byproducts()) if (!post(side.key(), -Sat.mul(n, side.amount()))) return false;
        return true;
    }

    private boolean post(K key, long value) {
        return Math.abs(value) < Sat.SAT && Math.abs(balance.merge(key, value, Long::sum)) < Sat.SAT;
    }
}
