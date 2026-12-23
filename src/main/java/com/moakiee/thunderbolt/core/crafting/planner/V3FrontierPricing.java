package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Price a union of fully explored alternatives and solved subtrees. A settled
 * route only uses earlier inputs. This gives an acyclic policy even when a
 * bulk conversion can lower an already settled unit price. The policy is a
 * proposal, never a proof. Replay checks the original patterns and inventory.
 */
final class V3FrontierPricing<K> {
    private static final int ROWS_PER_WORK = 16;

    record Graph<K>(int rootId, long[] stk, List<CraftPattern<K>> pats,
            int[] patOut, int[] inStart, int[] inKeyId, long[] inAmt, int[] head, int[] consumer) {}

    // When another DFS is ready to resume, measure the first real reduction
    // in an unpaid bill. Once it improves, let pricing finish its own search.
    static final class Progress {
        private final int shortlistWork;
        private int window;
        private int firstWork, firstConflicts;
        private long firstPressure;
        private boolean stalled;

        Progress(int shortlistWork, int window) {
            this.shortlistWork = shortlistWork;
            this.window = window;
        }

        void beforePricing(int wideWork, int remaining) {
            // If a complete narrow + wide pass would still fit after
            // repeating the narrow search, mixed lots can run as usual.
            if (remaining >= 2L * shortlistWork + wideWork) window = 0;
        }

        boolean stalled() { return stalled; }

        private boolean advance(int work, int conflicts, long pressure, boolean raised) {
            if (window == 0) return raised;
            if (firstConflicts == 0) {
                firstWork = work;
                firstConflicts = conflicts;
                firstPressure = pressure;
            } else if (conflicts < firstConflicts || conflicts == firstConflicts && pressure < firstPressure) {
                window = 0;
                return raised;
            }
            stalled = !raised || work - firstWork >= window;
            return !stalled;
        }
    }

    private final Graph<K> ig;
    private final long amount;
    private final double[] stockPrice, dist;
    private final boolean[] settled;
    private final int[] via, order, waiting;
    private final V3PriceQueue queue;
    private int settledCount;

    V3FrontierPricing(Graph<K> graph, long amount) {
        this.ig = graph;
        this.amount = amount;
        int n = ig.stk.length;
        stockPrice = new double[n];
        dist = new double[n];
        settled = new boolean[n];
        via = new int[n];
        order = new int[n];
        waiting = new int[ig.pats.size()];
        queue = new V3PriceQueue(dist, via);
    }

    CraftPlan<K> improve(CraftGraph<K> graph, K target, CraftPlan<K> incumbent, boolean union,
            CraftPlannerV3.Budget budget) {
        return improve(graph, target, incumbent, union, budget, null);
    }

    CraftPlan<K> improve(CraftGraph<K> graph, K target, CraftPlan<K> incumbent, boolean union,
            CraftPlannerV3.Budget budget, Progress progress) {
        // The incumbent already paid for its leaves. On a joint search a
        // tiny stock should not mask a supplier for the entire order.
        double weight = union ? (double) amount * amount : 0;
        for (int k = 0; k < stockPrice.length; k++) {
            if ((k & 255) == 0) PlanningCancellation.check();
            stockPrice[k] = k != ig.rootId && ig.stk[k] > 0
                    ? weight / ig.stk[k] : Double.POSITIVE_INFINITY;
        }

        boolean repair = union && incumbent == null;
        int rows = ig.stk.length + ig.pats.size() + ig.consumer.length;
        int passWork = Java17Compat.ceilDiv(rows, ROWS_PER_WORK);
        long[] demand = new long[ig.stk.length], previous = null;
        var counts = new IdentityHashMap<CraftPattern<K>, Long>();
        while (budget.remaining() > 0 && !budget.refused && budget.spend(passWork)) {
            settle(repair);
            if (!settled[ig.rootId]) break;
            counts.clear();
            Arrays.fill(demand, 0);
            int status = allocate(demand, counts);
            if (status < 0) break;
            if (status == 0 || union && splitStock(demand, counts, budget)) {
                var candidate = V3SupplyPrices.replay(graph, counts, target, amount, budget);
                if (candidate != null && (incumbent == null
                        || new PlanImprovement<>(incumbent).improvedCost(candidate) != null)) return candidate;
                break;
            }
            if (!raise(demand, weight, previous, progress, budget.used)) break;
            var spare = previous;
            previous = demand;
            demand = spare == null ? new long[ig.stk.length] : spare;
        }
        return incumbent;
    }

    // Prices of untouched inventory and chosen subtrees have not changed.
    // Propagate invalidation forward once, in settlement order. Rebuilding is
    // preferable when more consumer edges need revisiting than can be reused.
    private int retainSuppliers() {
        int kept = 0, invalidated = 0;
        for (int i = 0; i < settledCount; i++) {
            if ((i & 255) == 0) PlanningCancellation.check();
            int k = order[i], p = via[k];
            boolean retain = p < 0 ? stockPrice[k] == dist[k] : supplied(p);
            if (retain) {
                order[kept++] = k;
            } else {
                settled[k] = false;
                dist[k] = Double.POSITIVE_INFINITY;
                invalidated += ig.head[k + 1] - ig.head[k];
                if (invalidated > ig.consumer.length - invalidated) return 0;
            }
        }
        return kept;
    }

    private boolean supplied(int p) {
        for (int e = ig.inStart[p]; e < ig.inStart[p + 1]; e++) {
            if ((e & 255) == 255) PlanningCancellation.check();
            if (!settled[ig.inKeyId[e]]) return false;
        }
        return true;
    }

    private void settle(boolean repair) {
        // A repair pass drains its queue so every saved price is final for
        // this policy. A one-off quote can stop as soon as the root settles.
        settledCount = repair ? retainSuppliers() : 0;
        if (settledCount == 0) {
            Arrays.fill(settled, false);
            queue.reset();
        }
        for (int k = 0; k < stockPrice.length; k++) {
            if ((k & 255) == 0) PlanningCancellation.check();
            if (!settled[k]) queue.offer(k, -1, stockPrice[k]);
        }
        for (int p = 0; p < waiting.length; p++) {
            if ((p & 255) == 0) PlanningCancellation.check();
            if (settled[ig.patOut[p]]) continue;
            int missing = ig.inStart[p + 1] - ig.inStart[p];
            if (settledCount > 0) {
                for (int e = ig.inStart[p]; e < ig.inStart[p + 1]; e++) {
                    if ((e & 255) == 255) PlanningCancellation.check();
                    if (settled[ig.inKeyId[e]]) missing--;
                }
            }
            waiting[p] = missing;
            if (missing == 0) offer(p);
        }
        int visits = 0;
        while (!queue.isEmpty()) {
            if ((++visits & 255) == 0) PlanningCancellation.check();
            int k = queue.remove();
            settled[k] = true;
            order[settledCount++] = k;
            if (k == ig.rootId && !repair) break;
            for (int c = ig.head[k]; c < ig.head[k + 1]; c++) {
                if ((++visits & 255) == 0) PlanningCancellation.check();
                int p = ig.consumer[c];
                if (!settled[ig.patOut[p]] && --waiting[p] == 0) offer(p);
            }
        }
    }

    private void offer(int p) {
        var pat = ig.pats.get(p);
        double cost = pat.executionCost();
        for (int e = ig.inStart[p]; e < ig.inStart[p + 1]; e++) {
            if ((e & 255) == 255) PlanningCancellation.check();
            cost += ig.inAmt[e] * dist[ig.inKeyId[e]];
        }
        int out = ig.patOut[p];
        long units = out == ig.rootId ? Math.min(amount, pat.outputAmount()) : pat.outputAmount();
        queue.offer(out, p, cost / units);
    }

    // Returns 0 if feasible, 1 if overdrawn stock, -1 if saturated.
    private int allocate(long[] demand, IdentityHashMap<CraftPattern<K>, Long> counts) {
        demand[ig.rootId] = amount;
        boolean over = false;
        for (int i = settledCount - 1; i >= 0; i--) {
            if ((i & 255) == 255) PlanningCancellation.check();
            int k = order[i];
            long req = demand[k];
            if (req <= ig.stk[k]) continue;
            int p = via[k];
            if (p < 0) {
                over = true;
                continue;
            }
            var pat = ig.pats.get(p);
            long times = Sat.ceilDiv(req - ig.stk[k], pat.outputAmount());
            if (counts.merge(pat, times, Sat::add) >= Sat.SAT) return -1;
            for (int e = ig.inStart[p], eEnd = ig.inStart[p + 1]; e < eEnd; e++) {
                if ((e & 255) == 255) PlanningCancellation.check();
                int ik = ig.inKeyId[e];
                demand[ik] = Sat.add(demand[ik], Sat.mul(times, ig.inAmt[e]));
                if (demand[ik] >= Sat.SAT) return -1;
            }
        }
        return over ? 1 : 0;
    }

    // One shortest path per output cannot represent a large order split
    // across several interchangeable stocks. Replace whole firings only
    // after all sibling demands are known. The candidate still needs replay.
    private boolean splitStock(long[] demand,
            IdentityHashMap<CraftPattern<K>, Long> counts, CraftPlannerV3.Budget allowance) {
        if (!allowance.spend(Java17Compat.ceilDiv(ig.pats.size() + demand.length, ROWS_PER_WORK))) return false;
        for (int i = 0; i < ig.pats.size(); i++) {
            if ((i & 255) == 0) PlanningCancellation.check();
            int out = ig.patOut[i], original = via[out];
            if (original < 0 || original == i || demand[out] <= ig.stk[out]) continue;
            int from = ig.inStart[original], to = ig.inStart[i];
            if (ig.inStart[original + 1] != from + 1 || ig.inStart[i + 1] != to + 1) continue;
            int shortKey = ig.inKeyId[from], spare = ig.inKeyId[to];
            if (via[shortKey] >= 0 || demand[shortKey] <= ig.stk[shortKey]
                    || spare == ig.rootId || demand[spare] >= ig.stk[spare]) continue;
            var old = ig.pats.get(original);
            var other = ig.pats.get(i);
            if (other.outputAmount() != old.outputAmount() || other.executionCost() > old.executionCost()) continue;
            long have = counts.getOrDefault(old, 0L);
            long need = Sat.ceilDiv(demand[shortKey] - ig.stk[shortKey], ig.inAmt[from]);
            long moved = Math.min(Math.min(have, need), (ig.stk[spare] - demand[spare]) / ig.inAmt[to]);
            if (moved == 0) continue;
            if (moved == have) counts.remove(old);
            else counts.put(old, have - moved);
            counts.put(other, moved);
            demand[shortKey] -= moved * ig.inAmt[from];
            demand[spare] += moved * ig.inAmt[to];
        }
        for (int k = 0; k < demand.length; k++) {
            if ((k & 255) == 0) PlanningCancellation.check();
            if (via[k] < 0 && demand[k] > ig.stk[k]) return false;
        }
        return true;
    }

    private boolean raise(long[] demand, double weight, long[] previous, Progress progress, int work) {
        boolean raised = false;
        int conflicts = 0;
        long pressure = 0;
        for (int k = 0; k < ig.stk.length; k++) {
            if ((k & 255) == 255) PlanningCancellation.check();
            if (demand[k] > ig.stk[k] && via[k] < 0 && ig.stk[k] > 0 && Double.isFinite(stockPrice[k])) {
                if (progress != null && progress.window > 0) {
                    conflicts++;
                    pressure = Math.max(pressure, Sat.ceilDiv(demand[k], ig.stk[k]));
                }
                double base = weight > 0 ? weight / ig.stk[k] : Math.max(1.0, (double) amount / ig.stk[k]);
                double next = V3SupplyPrices.raise(base, stockPrice[k], demand[k], ig.stk[k],
                        previous == null ? 0 : previous[k]);
                raised |= next > stockPrice[k];
                stockPrice[k] = next;
            }
        }
        return progress == null ? raised : progress.advance(work, conflicts, pressure, raised);
    }
}
