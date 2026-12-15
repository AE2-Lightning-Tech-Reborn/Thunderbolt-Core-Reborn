package com.moakiee.thunderbolt.core.crafting.planner;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;

/**
 * Exact bounded batch optimizer for ordinary terminal targets whose routes all consume the same
 * single leaf material in a 1:1 ratio with output, supporting arbitrary positive execution weights
 * and large route portfolios.
 *
 * <p>Uses the lowest cost-per-unit batch size as the modulus for a congruence shortest-path
 * (residue Dijkstra) solver with dynamic upper-bound pruning, falling back to bounded DP whenever
 * any residue's shortest-path representative output exceeds the inspected production window. Every
 * candidate is independently verified by {@link MaterialDagReplay#tryPlan} and
 * {@link FeasibleConsumptionOptimizer#improves}.
 */
final class WeightedSingleLeafBatchOptimizer {
    static final int MAX_ROUTES = 4_096;
    static final int MAX_MODULUS = 8_192;
    static final int MAX_DP_UPPER = 32_768;
    static final int MAX_LOCAL_OPS = 524_288;
    private static final int INNER_OPS_PER_WORK = 64;
    private static final long INF = Long.MAX_VALUE;
    private static final BigInteger SAT_LIMIT = BigInteger.valueOf(Sat.SAT);

    private WeightedSingleLeafBatchOptimizer() {}

    static <K> BatchOptimizationResult<K> solve(CraftGraph<K> graph, K target, long amount,
            CraftPlan<K> initial, IntPredicate sharedWork) {
        PlanningCancellation.check();
        if (amount <= 0 || amount >= Sat.SAT
                || !initial.supported() || !initial.feasible()
                || !initial.missing().isEmpty() || !initial.usedReusableStock().isEmpty()) {
            return BatchOptimizationResult.unsupported(initial);
        }
        List<CraftPattern<K>> rawPatterns = graph.patternsFor(target);
        if (rawPatterns.size() < 2) {
            return BatchOptimizationResult.unsupported(initial);
        }
        // O(1) fast-reject for non-1:1 or multi-resource or non-leaf targets.
        CraftPattern<K> first = rawPatterns.get(0);
        if (!target.equals(first.output()) || first.executionCost() <= 0
                || first.hasStatefulInputs() || !first.byproducts().isEmpty()
                || hasExecutionSlots(first) || first.inputs().isEmpty()) {
            return BatchOptimizationResult.unsupported(initial);
        }
        K leafKey = first.inputs().get(0).key();
        if (target.equals(leafKey) || !graph.patternsFor(leafKey).isEmpty()) {
            return BatchOptimizationResult.unsupported(initial);
        }

        long targetStock = graph.stock(target);
        if (targetStock >= amount) {
            return BatchOptimizationResult.unsupported(initial);
        }
        long demand = amount - targetStock;
        long leafStock = graph.stock(leafKey);
        if (leafStock < demand || leafStock >= Sat.SAT) {
            return BatchOptimizationResult.unsupported(initial);
        }
        if (initial.grossDemand().values().stream().anyMatch(Sat::isSaturated)
                || initial.usedStock().values().stream().anyMatch(Sat::isSaturated)
                || initial.firings().values().stream().anyMatch(Sat::isSaturated)) {
            return BatchOptimizationResult.unsupported(initial);
        }

        var budget = new Budget(sharedWork);
        if (!budget.spendWork(1)) {
            return BatchOptimizationResult.exhausted(initial);
        }

        var seenPatterns = new IdentityHashMap<CraftPattern<K>, Boolean>();
        var byOutput = new HashMap<Long, Route<K>>();
        var uniqueRoutes = new ArrayList<Route<K>>();
        int uniquePatternCount = 0;

        for (int i = 0, n = rawPatterns.size(); i < n; i++) {
            if (!budget.spendWork(1)) {
                return BatchOptimizationResult.exhausted(initial);
            }
            CraftPattern<K> pattern = rawPatterns.get(i);
            if (seenPatterns.put(pattern, Boolean.TRUE) != null) {
                continue;
            }
            if (++uniquePatternCount > MAX_ROUTES) {
                return BatchOptimizationResult.unsupported(initial);
            }
            if (!target.equals(pattern.output()) || pattern.executionCost() <= 0
                    || pattern.hasStatefulInputs() || !pattern.byproducts().isEmpty()
                    || hasExecutionSlots(pattern) || pattern.inputs().isEmpty()) {
                return BatchOptimizationResult.unsupported(initial);
            }
            BigInteger outExact = pattern.exactOutputAmount();
            if (outExact.signum() <= 0 || outExact.compareTo(SAT_LIMIT) >= 0) {
                return BatchOptimizationResult.unsupported(initial);
            }
            List<CraftInput<K>> inputs = pattern.inputs();
            if (inputs.size() > 1 && !budget.spendWork(inputs.size() - 1)) {
                return BatchOptimizationResult.exhausted(initial);
            }
            BigInteger inSum = BigInteger.ZERO;
            for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                CraftInput<K> input = inputs.get(s);
                if (!leafKey.equals(input.key()) || input.exactAmount().signum() <= 0) {
                    return BatchOptimizationResult.unsupported(initial);
                }
                inSum = inSum.add(input.exactAmount());
            }
            if (!inSum.equals(outExact)) {
                return BatchOptimizationResult.unsupported(initial);
            }
            long output = outExact.longValueExact();
            if (output > leafStock) {
                continue; // Cannot fire even once within available leaf inventory.
            }
            int cost = pattern.executionCost();
            Route<K> existing = byOutput.get(output);
            if (existing == null) {
                Route<K> route = new Route<>(pattern, output, cost);
                byOutput.put(output, route);
                uniqueRoutes.add(route);
            } else if (cost < existing.cost) {
                Route<K> better = new Route<>(pattern, output, cost);
                byOutput.put(output, better);
                int idx = uniqueRoutes.indexOf(existing);
                uniqueRoutes.set(idx, better);
            }
        }
        if (uniqueRoutes.isEmpty()) {
            return BatchOptimizationResult.unsupported(initial);
        }

        // Verify incumbent lives strictly inside this validated single-leaf terminal domain.
        for (var entry : initial.firings().entrySet()) {
            if (!budget.spendWork(1)) {
                return BatchOptimizationResult.exhausted(initial);
            }
            if (!seenPatterns.containsKey(entry.getKey())
                    || entry.getValue() <= 0 || entry.getValue() >= Sat.SAT) {
                return BatchOptimizationResult.unsupported(initial);
            }
        }
        for (var entry : initial.usedStock().entrySet()) {
            if (!budget.spendWork(1)) {
                return BatchOptimizationResult.exhausted(initial);
            }
            K key = entry.getKey();
            long used = entry.getValue();
            if ((!key.equals(target) && !key.equals(leafKey))
                    || used < 0 || used > graph.stock(key)) {
                return BatchOptimizationResult.unsupported(initial);
            }
        }

        BigInteger bestCost = initial.executionCount();
        long bestOutput = initial.usedStock().getOrDefault(leafKey, 0L);
        Candidate<K> bestCandidate = null;

        // Pass 1: evaluate every single-route firing count ceil(demand / output) within leafStock.
        // This covers all routes with output >= demand (which never combine with other routes)
        // and tightens bestCost before modular shortest path.
        var combRoutes = new ArrayList<Route<K>>(uniqueRoutes.size());
        long maxCombOutput = 0L;
        for (int i = 0, n = uniqueRoutes.size(); i < n; i++) {
            if (!budget.spendWork(1)) {
                return finish(graph, target, amount, initial, bestCandidate, false, budget);
            }
            Route<K> route = uniqueRoutes.get(i);
            long count = Sat.ceilDiv(demand, route.output);
            if (count <= leafStock / route.output) {
                long produced = count * route.output;
                BigInteger cost = BigInteger.valueOf(count).multiply(BigInteger.valueOf(route.cost));
                if (isBetter(cost, produced, bestCost, bestOutput)) {
                    bestCost = cost;
                    bestOutput = produced;
                    bestCandidate = Candidate.single(route, count);
                }
            }
            if (route.output < demand) {
                combRoutes.add(route);
                if (route.output > maxCombOutput) {
                    maxCombOutput = route.output;
                }
            }
        }

        if (combRoutes.isEmpty()) {
            return finish(graph, target, amount, initial, bestCandidate, true, budget);
        }

        // Upper production bound for any cost-minimal combination of combRoutes:
        // removing one firing from P >= demand + maxCombOutput still leaves >= demand.
        long upper = Math.min(leafStock, addClamped(demand, maxCombOutput - 1L));

        // Pick base route minimizing executionCost / output (tie-break: smaller output, then graph order).
        int baseIndex = 0;
        Route<K> base = combRoutes.get(0);
        for (int i = 1, n = combRoutes.size(); i < n; i++) {
            if (!budget.spendInnerOp()) {
                return finish(graph, target, amount, initial, bestCandidate, false, budget);
            }
            Route<K> cand = combRoutes.get(i);
            int cmp = compareUnitCost(cand.cost, cand.output, base.cost, base.output);
            if (cmp < 0 || (cmp == 0 && cand.output < base.output)) {
                base = cand;
                baseIndex = i;
            }
        }

        boolean provablyOptimal = false;
        boolean needDp = false;
        long dpUpper = upper;
        boolean hasModularFilter = false;
        int filterModulus = 0;
        long filterBaseCost = 0L;
        BigInteger filterDeltaCap = null;

        if (base.output <= MAX_MODULUS) {
            int modulus = (int) base.output;
            long baseCost = base.cost;
            BigInteger bigMod = BigInteger.valueOf(modulus);
            BigInteger bigBaseCost = BigInteger.valueOf(baseCost);
            BigInteger bigDemand = BigInteger.valueOf(demand);
            BigInteger deltaCapBig = bestCost.multiply(bigMod).subtract(bigDemand.multiply(bigBaseCost));
            if (deltaCapBig.signum() < 0) {
                // Even the continuous lower bound demand * baseCost / modulus exceeds bestCost.
                provablyOptimal = true;
            } else {
                long deltaCap = clampDeltaCap(deltaCapBig);

                // Keep at most one best-weight route per nonzero residue for Dijkstra.
                int[] bestRouteForRem = new int[modulus];
                long[] bestWeightForRem = new long[modulus];
                long[] bestOutputForRem = new long[modulus];
                Arrays.fill(bestRouteForRem, -1);
                Arrays.fill(bestWeightForRem, INF);

                for (int i = 0, n = combRoutes.size(); i < n; i++) {
                    if (i == baseIndex) continue;
                    if (!budget.spendInnerOp()) {
                        return finish(graph, target, amount, initial, bestCandidate, false, budget);
                    }
                    Route<K> route = combRoutes.get(i);
                    int rem = (int) (route.output % modulus);
                    if (rem == 0) continue; // Dominated by base route.
                    BigInteger wBig = BigInteger.valueOf(route.cost).multiply(bigMod)
                            .subtract(BigInteger.valueOf(route.output).multiply(bigBaseCost));
                    if (wBig.signum() < 0 || wBig.compareTo(deltaCapBig) > 0) continue;
                    long w = wBig.longValueExact();
                    if (w < bestWeightForRem[rem]
                            || (w == bestWeightForRem[rem] && route.output < bestOutputForRem[rem])) {
                        bestWeightForRem[rem] = w;
                        bestOutputForRem[rem] = route.output;
                        bestRouteForRem[rem] = i;
                    }
                }

                // Collect and sort edges by (edgeDelta asc, edgeOutput asc) for early loop termination.
                int edgeCount = 0;
                for (int r = 1; r < modulus; r++) {
                    if (bestRouteForRem[r] >= 0) edgeCount++;
                }
                int[] order = new int[edgeCount];
                int ow = 0;
                for (int r = 1; r < modulus; r++) {
                    if (bestRouteForRem[r] >= 0) order[ow++] = r;
                }
                sortResidueEdges(order, bestWeightForRem, bestOutputForRem);

                int[] edgeRem = new int[edgeCount];
                long[] edgeDelta = new long[edgeCount];
                long[] edgeOutput = new long[edgeCount];
                int[] edgeCost = new int[edgeCount];
                int[] edgeRouteIdx = new int[edgeCount];
                for (int e = 0; e < edgeCount; e++) {
                    int r = order[e];
                    int idx = bestRouteForRem[r];
                    Route<K> route = combRoutes.get(idx);
                    edgeRem[e] = r;
                    edgeDelta[e] = bestWeightForRem[r];
                    edgeOutput[e] = route.output;
                    edgeCost[e] = route.cost;
                    edgeRouteIdx[e] = idx;
                }

                // Residue Dijkstra minimizing lexicographically (delta, representativeOutput).
                long[] distDelta = new long[modulus];
                long[] distOutput = new long[modulus];
                long[] distPathCost = new long[modulus];
                int[] parentRem = new int[modulus];
                int[] parentEdge = new int[modulus];
                Arrays.fill(distDelta, INF);
                Arrays.fill(distOutput, INF);
                Arrays.fill(parentRem, -1);
                Arrays.fill(parentEdge, -1);
                distDelta[0] = 0L;
                distOutput[0] = 0L;
                distPathCost[0] = 0L;

                var heap = new ResidueMinHeap(Math.max(16, modulus));
                heap.push(0, 0L, 0L);

                int demandRem = (int) (demand % modulus);
                boolean exactOnly = (upper == demand);
                boolean dijkstraComplete = true;
                boolean overflowed = false;

                while (!heap.isEmpty()) {
                    if (!budget.spendWork(1)) {
                        dijkstraComplete = false;
                        break;
                    }
                    int u = heap.popRem();
                    long d = heap.poppedDelta;
                    long y = heap.poppedOutput;
                    if (d != distDelta[u] || y != distOutput[u]) continue;
                    if (d > deltaCap) break;

                    // Dynamically harvest feasible candidate and tighten deltaCap on the fly.
                    int offset = u - demandRem;
                    if (offset < 0) offset += modulus;
                    long pMin = addClamped(demand, offset);
                    if (pMin <= upper) {
                        if (y <= pMin) {
                            long k = (pMin - y) / modulus;
                            BigInteger totalCost = BigInteger.valueOf(distPathCost[u])
                                    .add(BigInteger.valueOf(k).multiply(bigBaseCost));
                            if (isBetter(totalCost, pMin, bestCost, bestOutput)) {
                                bestCost = totalCost;
                                bestOutput = pMin;
                                bestCandidate = Candidate.modular(u, pMin, k, base, combRoutes,
                                        edgeRouteIdx, parentRem, parentEdge, modulus);
                                deltaCapBig = bestCost.multiply(bigMod).subtract(bigDemand.multiply(bigBaseCost));
                                deltaCap = clampDeltaCap(deltaCapBig);
                            }
                        } else if (y <= upper) {
                            BigInteger totalCost = BigInteger.valueOf(distPathCost[u]);
                            if (isBetter(totalCost, y, bestCost, bestOutput)) {
                                bestCost = totalCost;
                                bestOutput = y;
                                bestCandidate = Candidate.modular(u, y, 0L, base, combRoutes,
                                        edgeRouteIdx, parentRem, parentEdge, modulus);
                                deltaCapBig = bestCost.multiply(bigMod).subtract(bigDemand.multiply(bigBaseCost));
                                deltaCap = clampDeltaCap(deltaCapBig);
                            }
                        }
                        // When leafStock == demand, demandRem is the sole feasible residue;
                        // once popped, its (distDelta, distOutput) is finalized.
                        if (exactOnly && u == demandRem) {
                            break;
                        }
                    }

                    if (d > deltaCap) break;
                    long uCost = distPathCost[u];
                    for (int e = 0; e < edgeCount; e++) {
                        long ed = edgeDelta[e];
                        if (d > deltaCap - ed) break; // Edges are sorted by edgeDelta ascending.
                        if (!budget.spendInnerOp()) {
                            dijkstraComplete = false;
                            break;
                        }
                        long nd = d + ed;
                        long eo = edgeOutput[e];
                        if (y > INF - 1L - eo || uCost > INF - 1L - edgeCost[e]) {
                            overflowed = true;
                            continue;
                        }
                        long ny = y + eo;
                        int v = u + edgeRem[e];
                        if (v >= modulus) v -= modulus;
                        long curD = distDelta[v];
                        if (nd < curD || (nd == curD && ny < distOutput[v])) {
                            distDelta[v] = nd;
                            distOutput[v] = ny;
                            distPathCost[v] = uCost + edgeCost[e];
                            parentRem[v] = u;
                            parentEdge[v] = e;
                            heap.push(v, nd, ny);
                        }
                    }
                    if (!dijkstraComplete) break;
                }

                // Re-scan finalized residues in case early exit happened via d > deltaCap
                // (all residues with distDelta <= deltaCap were already popped and harvested above).
                if (dijkstraComplete && !overflowed) {
                    long maxUncovered = 0L;
                    for (int r = 0; r < modulus; r++) {
                        if (distDelta[r] == INF) continue;
                        int offset = r - demandRem;
                        if (offset < 0) offset += modulus;
                        long pMin = addClamped(demand, offset);
                        if (pMin > upper) continue;
                        long repOut = distOutput[r];
                        if (repOut <= pMin) continue;
                        long q = (repOut - pMin) / modulus;
                        BigInteger lb = BigInteger.valueOf(distPathCost[r])
                                .subtract(BigInteger.valueOf(q).multiply(bigBaseCost));
                        if (isBetter(lb, pMin, bestCost, bestOutput)) {
                            needDp = true;
                            long limit = Math.min(upper, repOut - modulus);
                            if (limit > maxUncovered) maxUncovered = limit;
                        }
                    }
                    if (!needDp) {
                        provablyOptimal = true;
                    } else {
                        dpUpper = maxUncovered;
                        hasModularFilter = true;
                        filterModulus = modulus;
                        filterBaseCost = baseCost;
                        filterDeltaCap = bestCost.multiply(bigMod).subtract(bigDemand.multiply(bigBaseCost));
                    }
                }
            }
        } else {
            needDp = true;
        }

        // Bounded exact DP fallback when some residue representative exceeds the window or modulus is huge.
        if (needDp && dpUpper >= demand && dpUpper <= MAX_DP_UPPER) {
            int limit = (int) dpUpper;
            long[] dpCost = new long[limit + 1];
            int[] dpParent = new int[limit + 1];
            Arrays.fill(dpCost, INF);
            Arrays.fill(dpParent, -1);
            dpCost[0] = 0L;

            BigInteger bigFilterMod = hasModularFilter ? BigInteger.valueOf(filterModulus) : null;
            BigInteger bigFilterBaseCost = hasModularFilter ? BigInteger.valueOf(filterBaseCost) : null;
            boolean dpComplete = true;
            for (int i = 0, n = combRoutes.size(); i < n; i++) {
                Route<K> route = combRoutes.get(i);
                if (route.output > limit) continue;
                if (hasModularFilter && filterDeltaCap != null && filterDeltaCap.signum() >= 0) {
                    BigInteger wBig = BigInteger.valueOf(route.cost).multiply(bigFilterMod)
                            .subtract(BigInteger.valueOf(route.output).multiply(bigFilterBaseCost));
                    if (wBig.compareTo(filterDeltaCap) > 0) continue;
                }
                int out = (int) route.output;
                int cost = route.cost;
                if (!budget.spendWork(1) || !budget.spendInnerOps(limit - out + 1)) {
                    dpComplete = false;
                    break;
                }
                for (int p = out; p <= limit; p++) {
                    long prev = dpCost[p - out];
                    if (prev == INF || prev > INF - 1L - cost) continue;
                    long cand = prev + cost;
                    if (cand < dpCost[p]) {
                        dpCost[p] = cand;
                        dpParent[p] = i;
                    }
                }
            }

            if (dpComplete) {
                int start = (int) demand;
                for (int p = start; p <= limit; p++) {
                    long c = dpCost[p];
                    if (c == INF) continue;
                    BigInteger costBig = BigInteger.valueOf(c);
                    if (isBetter(costBig, p, bestCost, bestOutput)) {
                        bestCost = costBig;
                        bestOutput = p;
                        bestCandidate = Candidate.dp(p, combRoutes, dpParent);
                    }
                }
                provablyOptimal = true;
            }
        }

        return finish(graph, target, amount, initial, bestCandidate, provablyOptimal, budget);
    }

    @SuppressWarnings("deprecation")
    private static boolean hasExecutionSlots(CraftPattern<?> pattern) {
        return !pattern.executionSlots().isEmpty();
    }

    private static long clampDeltaCap(BigInteger cap) {
        if (cap.signum() < 0) return -1L;
        return cap.compareTo(BigInteger.valueOf(INF - 1L)) >= 0 ? INF - 1L : cap.longValueExact();
    }

    private static void sortResidueEdges(int[] order, long[] weight, long[] output) {
        // Insertion/shell sort on primitive int[] with zero boxing.
        int n = order.length;
        for (int gap = n >>> 1; gap > 0; gap >>>= 1) {
            for (int i = gap; i < n; i++) {
                int r = order[i];
                long w = weight[r];
                long o = output[r];
                int j = i;
                while (j >= gap) {
                    int prev = order[j - gap];
                    long pw = weight[prev];
                    if (pw < w || (pw == w && output[prev] <= o)) break;
                    order[j] = prev;
                    j -= gap;
                }
                order[j] = r;
            }
        }
    }

    private static <K> BatchOptimizationResult<K> finish(CraftGraph<K> graph, K target, long amount,
            CraftPlan<K> initial, Candidate<K> bestCandidate, boolean provablyOptimal, Budget budget) {
        if (bestCandidate == null) {
            if (provablyOptimal) {
                return BatchOptimizationResult.complete(initial);
            }
            return budget.sharedExhausted
                    ? BatchOptimizationResult.exhausted(initial)
                    : BatchOptimizationResult.unsupported(initial);
        }
        Map<CraftPattern<K>, Long> firings = bestCandidate.materialize();
        if (firings == null || firings.isEmpty()) {
            return BatchOptimizationResult.unsupported(initial);
        }
        long replayWork = firings.size();
        for (var entry : firings.entrySet()) {
            long count = entry.getValue();
            if (count <= 0 || count >= Sat.SAT) {
                return BatchOptimizationResult.unsupported(initial);
            }
            replayWork += 2L * entry.getKey().inputs().size();
        }
        if (!budget.spendWork(replayWork)) {
            return BatchOptimizationResult.exhausted(initial);
        }
        CraftPlan<K> replayed = MaterialDagReplay.tryPlan(graph, firings, target, amount);
        if (replayed == null || !FeasibleConsumptionOptimizer.improves(initial, replayed)) {
            return provablyOptimal
                    ? BatchOptimizationResult.complete(initial)
                    : BatchOptimizationResult.unsupported(initial);
        }
        return provablyOptimal
                ? BatchOptimizationResult.complete(replayed)
                : BatchOptimizationResult.exhausted(replayed);
    }

    private static boolean isBetter(BigInteger cost, long output, BigInteger bestCost, long bestOutput) {
        int cmp = cost.compareTo(bestCost);
        return cmp < 0 || (cmp == 0 && output < bestOutput);
    }

    private static int compareUnitCost(int costA, long outA, int costB, long outB) {
        BigInteger lhs = BigInteger.valueOf(costA).multiply(BigInteger.valueOf(outB));
        BigInteger rhs = BigInteger.valueOf(costB).multiply(BigInteger.valueOf(outA));
        return lhs.compareTo(rhs);
    }

    private static long addClamped(long a, long b) {
        if (b <= 0L) return a;
        return a >= Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
    }

    private record Route<K>(CraftPattern<K> pattern, long output, int cost) {}

    private static final class Candidate<K> {
        private final Map<CraftPattern<K>, Long> firings;

        private Candidate(Map<CraftPattern<K>, Long> firings) {
            this.firings = firings;
        }

        static <K> Candidate<K> single(Route<K> route, long count) {
            var map = new IdentityHashMap<CraftPattern<K>, Long>(2);
            map.put(route.pattern, count);
            return new Candidate<>(map);
        }

        static <K> Candidate<K> modular(int rem, long targetProd, long baseCount, Route<K> base,
                List<Route<K>> combRoutes, int[] edgeRouteIdx, int[] parentRem, int[] parentEdge, int modulus) {
            var map = new IdentityHashMap<CraftPattern<K>, Long>();
            if (baseCount > 0L) {
                map.put(base.pattern, baseCount);
            }
            int cur = rem;
            int steps = 0;
            long sumOut = baseCount * base.output;
            while (cur != 0) {
                if (++steps > modulus) return null;
                int e = parentEdge[cur];
                if (e < 0) return null;
                Route<K> r = combRoutes.get(edgeRouteIdx[e]);
                map.merge(r.pattern, 1L, Long::sum);
                sumOut += r.output;
                cur = parentRem[cur];
            }
            if (sumOut != targetProd) return null;
            return new Candidate<>(map);
        }

        static <K> Candidate<K> dp(int targetProd, List<Route<K>> combRoutes, int[] dpParent) {
            var map = new IdentityHashMap<CraftPattern<K>, Long>();
            int cur = targetProd;
            int steps = 0;
            while (cur > 0) {
                if (++steps > targetProd) return null;
                int idx = dpParent[cur];
                if (idx < 0) return null;
                Route<K> r = combRoutes.get(idx);
                map.merge(r.pattern, 1L, Long::sum);
                cur -= (int) r.output;
            }
            if (cur != 0) return null;
            return new Candidate<>(map);
        }

        Map<CraftPattern<K>, Long> materialize() {
            return firings;
        }
    }

    /** Primitive binary min-heap keyed by lexicographical (delta, output). */
    private static final class ResidueMinHeap {
        private int[] rem;
        private long[] delta;
        private long[] output;
        private int size;
        long poppedDelta;
        long poppedOutput;

        ResidueMinHeap(int capacity) {
            int cap = Math.max(16, capacity);
            rem = new int[cap];
            delta = new long[cap];
            output = new long[cap];
        }

        boolean isEmpty() {
            return size == 0;
        }

        void push(int r, long d, long y) {
            if (size == rem.length) {
                int next = rem.length << 1;
                rem = Arrays.copyOf(rem, next);
                delta = Arrays.copyOf(delta, next);
                output = Arrays.copyOf(output, next);
            }
            int i = size++;
            while (i > 0) {
                int p = (i - 1) >>> 1;
                long pd = delta[p];
                if (d > pd || (d == pd && y >= output[p])) break;
                rem[i] = rem[p];
                delta[i] = pd;
                output[i] = output[p];
                i = p;
            }
            rem[i] = r;
            delta[i] = d;
            output[i] = y;
        }

        int popRem() {
            int top = rem[0];
            poppedDelta = delta[0];
            poppedOutput = output[0];
            int last = --size;
            if (last > 0) {
                int r = rem[last];
                long d = delta[last];
                long y = output[last];
                int i = 0;
                int half = last >>> 1;
                while (i < half) {
                    int child = (i << 1) + 1;
                    int right = child + 1;
                    long cd = delta[child];
                    long cy = output[child];
                    if (right < last) {
                        long rd = delta[right];
                        long ry = output[right];
                        if (rd < cd || (rd == cd && ry < cy)) {
                            child = right;
                            cd = rd;
                            cy = ry;
                        }
                    }
                    if (d < cd || (d == cd && y <= cy)) break;
                    rem[i] = rem[child];
                    delta[i] = cd;
                    output[i] = cy;
                    i = child;
                }
                rem[i] = r;
                delta[i] = d;
                output[i] = y;
            }
            return top;
        }
    }

    private static final class Budget {
        private final IntPredicate sharedWork;
        private int localOpsRemaining = MAX_LOCAL_OPS;
        private int innerAccum;
        boolean exhausted;
        boolean sharedExhausted;

        Budget(IntPredicate sharedWork) {
            this.sharedWork = sharedWork;
        }

        boolean spendWork(long work) {
            PlanningCancellation.check();
            if (exhausted) return false;
            int cost = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, work));
            if (cost > localOpsRemaining) {
                exhausted = true;
                return false;
            }
            if (!sharedWork.test(cost)) {
                exhausted = true;
                sharedExhausted = true;
                return false;
            }
            localOpsRemaining -= cost;
            return true;
        }

        boolean spendInnerOp() {
            if (exhausted) return false;
            if (--localOpsRemaining < 0) {
                exhausted = true;
                return false;
            }
            if (++innerAccum >= INNER_OPS_PER_WORK) {
                innerAccum = 0;
                return chargeShared(1);
            }
            return true;
        }

        boolean spendInnerOps(int ops) {
            if (exhausted) return false;
            if (ops <= 0) return true;
            if (ops > localOpsRemaining) {
                exhausted = true;
                return false;
            }
            localOpsRemaining -= ops;
            int total = innerAccum + ops;
            int units = total / INNER_OPS_PER_WORK;
            innerAccum = total % INNER_OPS_PER_WORK;
            return units == 0 || chargeShared(units);
        }

        private boolean chargeShared(int units) {
            PlanningCancellation.check();
            if (!sharedWork.test(units)) {
                exhausted = true;
                sharedExhausted = true;
                return false;
            }
            return true;
        }
    }
}
