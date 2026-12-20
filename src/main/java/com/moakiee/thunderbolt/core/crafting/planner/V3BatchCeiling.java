package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.IdentityHashMap;

import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Budget;

/**
 * Wide assemblies whose useful co-products are leaves. Fix one route per key. With
 * the co-products held constant, all leaf requirements are monotone in the order size.
 * Tighten the amount, recompute the co-products and repeat. A fixed point is only a
 * candidate. Changing routes or drawing stock instead may permit other quantities.
 */
final class V3BatchCeiling<K> {
    private final PrimaryInputIndex<K> index;
    private final int[] order;
    private final Budget budget;
    private final ArrayList<CraftPattern<K>> routes;
    private final BitSet joint = new BitSet();
    private final BitSet leaves = new BitSet();
    private final BitSet coupled = new BitSet();
    private final long[] stock, demand, supply, firings;
    private final ArrayList<JointLimit> limits = new ArrayList<>();
    private int work;
    private int visits;
    private long[] validFrom;

    private void checkpoint() {
        if ((++visits & 255) == 0) PlanningCancellation.check();
    }

    private V3BatchCeiling(PrimaryInputIndex<K> index, int[] order, Budget budget, int work) {
        this.index = index;
        this.order = order;
        this.budget = budget;
        this.work = work;
        routes = new ArrayList<>(order.length);
        stock = new long[order.length];
        demand = new long[order.length];
        supply = new long[order.length];
        firings = new long[order.length];
    }

    static <K> V3QuantitySearch.Batch<K> largest(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, Budget budget) {
        if (index == null || index.hasStatefulInputs || !graph.hasByproducts() || graph.hasHostFeedbackSeeds()
                || !graph.seedOnlyKeys().isEmpty() || !target.equals(index.keys.getFirst())
                || amount <= 0 || amount >= Sat.SAT) return null;
        int work = index.keys.size() + index.patternCount + index.inputCount;
        if (work > budget.remaining() / 3 || !budget.spend(2 * work)) return null;
        int[] order = V3MaterialSearch.topologicalOrder(index);
        if (order == null) return null;
        var run = new V3BatchCeiling<>(index, order, budget, work);
        if (!run.prepare(graph)) return null;
        long upper = run.collectLimits(amount);
        // collectLimits and intersect use only necessary conditions. If this
        // first upper bound replays, no higher order on this graph can fit.
        // Subsequent searches with frozen side supplies yield witnesses only.
        boolean atBound = true;
        while (upper > 0) {
            upper = run.intersect(upper);
            if (upper == 0 || !run.expand(upper, true)) return null;
            if (run.fits()) {
                if (!budget.spend(run.work)) return null;
                var counts = new IdentityHashMap<CraftPattern<K>, Long>();
                for (int k : order) if (run.firings[k] > 0) counts.put(run.routes.get(k), run.firings[k]);
                var plan = CraftPlannerV3.replay(graph, counts, target, upper);
                return plan == null ? null : new V3QuantitySearch.Batch<>(upper, plan, atBound);
            }
            atBound = false;
            long low = 0;
            while (low + 1 < upper) {
                long mid = (low + upper) >>> 1;
                if (!run.expand(mid, false)) return null;
                if (run.fits()) low = mid;
                else upper = mid;
            }
            upper = low;
        }
        return null;
    }

    private boolean prepare(CraftGraph<K> graph) {
        for (int k = 0; k < order.length; k++) {
            PlanningCancellation.check();
            K key = index.keys.get(k);
            stock[k] = graph.ordinaryStock(key);
            if (stock[k] >= Sat.SAT) return false;
            for (var route : graph.patternsFor(key)) {
                checkpoint();
                if (route.outputAmount() >= Sat.SAT || !route.executionSlots().isEmpty()) return false;
                int sides = route.byproducts().size();
                if (sides == 0) continue;
                if (!budget.spend(sides)) return false;
                work += sides;
                for (var side : route.byproducts()) {
                    checkpoint();
                    int id = index.keyId(side.key());
                    if (id < 0) continue;
                    if (index.patternStarts[id] != index.patternStarts[id + 1]
                            || !CraftPlannerV3.bounded(side.exactAmount(), side.amount())) return false;
                    if (leaves.get(id)) coupled.set(id);
                    leaves.set(id);
                }
            }
        }
        if (leaves.isEmpty()) return false;
        for (int k = 0; k < order.length; k++) {
            PlanningCancellation.check();
            CraftPattern<K> selected = null;
            candidate: for (var route : graph.patternsFor(index.keys.get(k))) {
                checkpoint();
                for (var input : route.inputs()) {
                    checkpoint();
                    if (!CraftPlannerV3.bounded(input.exactAmount(), input.amount())) return false;
                    int id = index.keyId(input.key());
                    if (index.patternStarts[id] == index.patternStarts[id + 1]
                            && !leaves.get(id) && stock[id] < input.amount()) continue candidate;
                }
                if (selected != null) return false;
                selected = route;
                for (var side : route.byproducts()) if (index.keyId(side.key()) >= 0) joint.set(k);
            }
            routes.add(selected);
            if (selected != null && k != 0) {
                for (var input : selected.inputs()) coupled.set(index.keyId(input.key()));
            }
        }
        return !joint.isEmpty();
    }

    // Let m assemblies consume a primary and b side units each. A producer
    // yielding q and y can fire k times only when a*m >= (k-1)*q + gcd(a,q).
    // Combining this with b*m <= stock + k*y bounds the integer k directly.
    // Rounding the bound on m alone can leave millions of infeasible batches.
    private long collectLimits(long amount) {
        var root = routes.getFirst();
        if (root == null || joint.get(0) || stock[0] != 0) return amount;
        for (var slot : root.inputs()) {
            checkpoint();
            int k = index.keyId(slot.key());
            demand[k] = Sat.add(demand[k], slot.amount());
        }
        long batches = Sat.ceilDiv(amount, root.outputAmount());
        for (int key = joint.nextSetBit(1); key >= 0; key = joint.nextSetBit(key + 1)) {
            if (coupled.get(key) || demand[key] == 0) continue;
            PlanningCancellation.check();
            var route = routes.get(key);
            long q = route.outputAmount(), a = demand[key];
            long cap = Sat.SAT;
            for (var input : route.inputs()) {
                checkpoint();
                int id = index.keyId(input.key());
                if (routes.get(id) == null && !leaves.get(id))
                    cap = Math.min(cap, stock[id] / input.amount());
            }
            long available = Sat.add(stock[key], Sat.mul(q, cap));
            if (available < Sat.SAT) batches = Math.min(batches, available / a);
            for (var side : route.byproducts()) {
                checkpoint();
                int id = index.keyId(side.key());
                if (id < 0 || coupled.get(id) || demand[id] == 0) continue;
                long b = demand[id], y = side.amount();
                long cost = Sat.mul(q, b), credit = Sat.mul(a, y);
                if (cost < Sat.SAT && cost > credit) {
                    long room = Sat.add(Sat.mul(a, stock[id]), Sat.mul(q - gcd(a, q), b));
                    if (room < Sat.SAT) cap = Math.min(cap, room / (cost - credit));
                }
                limits.add(new JointLimit(a, b, q, y, stock[id], cap));
            }
        }
        // Try the tightest side supplies first. A tie cannot affect correctness.
        if (limits.size() > 1) {
            if (!budget.spend(limits.size())) return 0;
            limits.sort(java.util.Comparator.comparingLong(limit -> limit.coveredBy(limit.cap)));
        }
        return Math.min(amount, Sat.mul(batches, root.outputAmount()));
    }

    private record JointLimit(long a, long b, long q, long y, long stock, long cap) {
        long coveredBy(long k) {
            long available = Sat.add(stock, Sat.mul(k, y));
            return available >= Sat.SAT ? Sat.SAT : available / b;
        }
    }

    // At m assemblies a producer can fire up to k = ceil(a*m/q) times.
    // All smaller candidates have at most k batches, so we can jump directly to
    // what those batches cover. The row remains valid down to the first assembly
    // that still justifies batch k. Cross a boundary and revisit the earlier rows.
    private long intersect(long amount) {
        if (limits.isEmpty()) return amount;
        long yield = routes.getFirst().outputAmount();
        long batches = Sat.ceilDiv(amount, yield);
        // Every subsequent pass starts below the previous result. Crossing
        // the lower end of an interval invalidates just that row.
        if (validFrom == null) {
            validFrom = new long[limits.size()];
            Arrays.fill(validFrom, Sat.SAT);
        }
        long lower = 0;
        int cursor = 0, scans = 0;
        while (cursor < limits.size() && batches > 0) {
            // Charge each fresh row and each block of eight array comparisons.
            if ((scans & 255) == 0) PlanningCancellation.check();
            if ((scans++ & 7) == 0 && !budget.spend()) return 0;
            if (batches < validFrom[cursor]) {
                if (!budget.spend()) return 0;
                var limit = limits.get(cursor);
                long k = Math.min(limit.cap, Sat.ceilDiv(Sat.mul(limit.a, batches), limit.q));
                long previous = k == 0 ? 0 : Sat.mul(k - 1, limit.q);
                validFrom[cursor] = k == 0 ? 0 : previous >= Sat.SAT ? batches
                        : Math.min(batches, previous / limit.a + 1);
                batches = Math.min(batches, limit.coveredBy(k));
            }
            lower = Math.max(lower, validFrom[cursor++]);
            if (batches < lower) {
                cursor = 0;
                lower = 0;
            }
        }
        return Math.min(amount, Sat.mul(batches, yield));
    }

    private static long gcd(long a, long b) {
        while (b != 0) {
            long r = a % b;
            a = b;
            b = r;
        }
        return a;
    }

    // For an exclusive side output used only by the assembly the whole requirement
    // is already known. Stock can replace primary batches down to that minimum. For
    // other side outputs keep the maximum justified by the primary demand.
    private long batches(int key, CraftPattern<K> route) {
        long count = Sat.ceilDiv(Math.max(0, demand[key] - stock[key]), route.outputAmount());
        if (!joint.get(key)) return count;
        long limit = Sat.ceilDiv(demand[key], route.outputAmount());
        if (limit == count) return limit;
        for (var side : route.byproducts()) {
            checkpoint();
            int id = index.keyId(side.key());
            if (id < 0) continue;
            if (coupled.get(id)) return limit;
            long shortfall = Math.max(0, demand[id] - stock[id]);
            count = Math.max(count, Sat.ceilDiv(shortfall, side.amount()));
        }
        return Math.min(limit, count);
    }

    private boolean expand(long amount, boolean updateSupply) {
        PlanningCancellation.check();
        if (!budget.spend(work)) return false;
        if (updateSupply) System.arraycopy(stock, 0, supply, 0, stock.length);
        Arrays.fill(demand, 0L);
        demand[0] = amount;
        for (int k : order) {
            checkpoint();
            var route = routes.get(k);
            if (route == null) continue;
            long count = batches(k, route);
            firings[k] = count;
            if (count == 0) continue;
            if (updateSupply) for (var side : route.byproducts()) {
                checkpoint();
                int id = index.keyId(side.key());
                if (id >= 0) supply[id] = Sat.add(supply[id], Sat.mul(count, side.amount()));
            }
            for (var input : route.inputs()) {
                checkpoint();
                int id = index.keyId(input.key());
                demand[id] = Sat.add(demand[id], Sat.mul(count, input.amount()));
                if (demand[id] >= Sat.SAT) return false;
            }
        }
        return true;
    }

    private boolean fits() {
        for (int k : order) if (routes.get(k) == null && demand[k] > supply[k]) return false;
        return true;
    }
}
