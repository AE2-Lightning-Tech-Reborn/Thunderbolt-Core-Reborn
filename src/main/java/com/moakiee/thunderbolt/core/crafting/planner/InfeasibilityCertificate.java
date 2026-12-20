package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.common.collect.Maps;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Sound, self-certifying infeasibility proofs on the uncut primary-demand reachable closure.
 *
 * <p>Every check is strictly conservative: returning {@code true} guarantees that no finite
 * execution sequence of reachable recipes (under any cycle orientation, batching, tag choice, or
 * byproduct reuse) can satisfy {@code amount} units of {@code target}. Returning {@code false}
 * makes no claim and leaves all existing planning stages intact.
 */
final class InfeasibilityCertificate {
    private static final long POTENTIAL_SCALE = 1L << 20;
    private static final long MAX_SAFE_POTENTIAL = Long.MAX_VALUE >>> 2;
    private static final int MAX_SINGLE_LEAF_PROBES = 3;
    private static final int MAX_FIXPOINT_PATTERNS = 8_192;
    private static final int MIN_BOUND_ITEMS = 16;
    private static final int WIDE_INPUTS = 16;

    private InfeasibilityCertificate() {}

    /**
     * Check the target inputs before {@code primaryPlan} and graph compilation.
     * Small first recipes keep the allocation-free path. Only if the same raw material
     * is short on every primary route do we check the closure for side outputs.
     */
    static <K> boolean isDirectTargetPureRawInfeasible(
            CraftGraph<K> graph,
            K target,
            long amount,
            PrimaryInputIndex<K> index,
            Map<K, Integer> distances) {
        if (amount <= 0L || amount >= Sat.SAT || graph.hasHostFeedbackSeeds()) return false;
        long targetStock = graph.stock(target);
        if (targetStock >= amount) return false;
        List<CraftPattern<K>> rootRoutes = graph.patternsFor(target);
        int rLen = rootRoutes.size();
        if (rLen == 0) return false;
        CraftPattern<K> first = rootRoutes.get(0);
        long firstOut = first.outputAmount();
        if (firstOut <= 0L || firstOut >= Sat.SAT || first.exactOutputAmount().bitLength() > 62) {
            return false;
        }
        long needTarget = amount - targetStock;
        List<CraftInput<K>> firstInputs = first.inputs();
        if (firstInputs.size() > WIDE_INPUTS)
            return wideTargetShortage(graph, target, needTarget, rootRoutes, index, distances);
        for (int s = 0, sLen = firstInputs.size(); s < sLen; s++) {
            CraftInput<K> in = firstInputs.get(s);
            if (in.returned() || in.remainder() != null || in.reusableStockSource() != null) {
                continue;
            }
            K raw = in.key();
            if (raw.equals(target) || !graph.patternsFor(raw).isEmpty()) continue;
            long stockRaw = graph.stock(raw);
            if (stockRaw >= Sat.SAT) continue;
            long c0 = sumOrdinaryConsumption(first, raw);
            if (c0 <= 0L || !productStrictlyLess(stockRaw, firstOut, needTarget, c0)) continue;

            boolean allViolate = true;
            for (int r = 1; r < rLen; r++) {
                if ((r & 511) == 0) PlanningCancellation.check();
                CraftPattern<K> alt = rootRoutes.get(r);
                long altOut = alt.outputAmount();
                if (altOut <= 0L || altOut >= Sat.SAT || alt.exactOutputAmount().bitLength() > 62) {
                    allViolate = false;
                    break;
                }
                long cp = sumOrdinaryConsumption(alt, raw);
                if (cp <= 0L || !productStrictlyLess(stockRaw, altOut, needTarget, cp)) {
                    allViolate = false;
                    break;
                }
            }
            if (!allViolate) continue;
            if (!blockedBySideOutputs(graph, target, raw, null, index, distances)) {
                return true;
            }
        }
        return false;
    }

    // Intersect the deficient raw keys across routes. Each slot contributes once
    // per recipe, including duplicates. A returned or saturated slot invalidates
    // its key, just as in sumOrdinaryConsumption.
    private static <K> boolean wideTargetShortage(CraftGraph<K> graph, K target, long need,
            List<CraftPattern<K>> routes, PrimaryInputIndex<K> index, Map<K, Integer> distances) {
        Map<K, Long> candidates = null;
        int visits = 0;
        for (var route : routes) {
            long out = route.outputAmount();
            if (out >= Sat.SAT) return false;
            var totals = new HashMap<K, Long>();
            for (var input : route.inputs()) {
                if ((visits++ & 511) == 0) PlanningCancellation.check();
                K raw = input.key();
                if (candidates != null && !candidates.containsKey(raw)) continue;
                long amount = input.returned() || input.remainder() != null || input.reusableStockSource() != null
                        || input.amount() >= Sat.SAT ? Sat.SAT : input.amount();
                totals.merge(raw, amount, Sat::add);
            }
            for (var entries = totals.entrySet().iterator(); entries.hasNext();) {
                if ((visits++ & 511) == 0) PlanningCancellation.check();
                var entry = entries.next();
                K raw = entry.getKey();
                long stock = graph.stock(raw);
                if (raw.equals(target) || !graph.patternsFor(raw).isEmpty() || stock >= Sat.SAT
                        || entry.getValue() >= Sat.SAT || !productStrictlyLess(stock, out, need, entry.getValue()))
                    entries.remove();
            }
            if (totals.isEmpty()) return false;
            candidates = totals;
        }
        return !blockedBySideOutputs(graph, target, null, candidates, index, distances);
    }

    record AssemblyBound<K>(K raw, long minimum) {}

    /**
     * Before the required assembly fires, no reachable route may increase the
     * combined stock of this part and its raw material. Check every side output
     * for one candidate part. The bound applies when replenishing that raw alone.
     */
    @SuppressWarnings("deprecation")
    static <K> AssemblyBound<K> assemblySupplyBound(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index) {
        var roots = graph.patternsFor(target);
        if (roots.size() != 1 || graph.stock(target) > 0 || amount <= 0 || amount >= Sat.SAT
                || graph.hasHostFeedbackSeeds() || !graph.seedOnlyKeys().isEmpty()
                || index.hasStatefulInputs || !index.keys.get(0).equals(target))
            return null;
        var root = roots.get(0);
        if (root.inputs().size() < 2 || !root.byproducts().isEmpty() || root.outputAmount() >= Sat.SAT) return null;
        long batches = Sat.ceilDiv(amount, root.outputAmount());
        for (var part : root.inputs()) {
            PlanningCancellation.check();
            long need = Sat.mul(batches, part.amount());
            if (target.equals(part.key()) || need >= Sat.SAT || need <= graph.stock(part.key())
                    || !part.exactAmount().equals(BigInteger.valueOf(part.amount()))) continue;
            var suppliers = graph.patternsFor(part.key());
            if (suppliers.isEmpty() || suppliers.get(0).inputs().size() != 1) continue;
            K raw = suppliers.get(0).inputs().get(0).key();
            if (!graph.patternsFor(raw).isEmpty() || graph.stock(raw) >= need - graph.stock(part.key())) continue;
            int visits = 0;
            for (K key : index.keys) {
                for (var route : graph.patternsFor(key)) {
                    if ((visits++ & 255) == 0) PlanningCancellation.check();
                    if (route.executionCost() == 0 || !route.executionSlots().isEmpty()) return null;
                    long made = part.key().equals(key) ? route.outputAmount() : 0;
                    for (var side : route.byproducts()) {
                        if ((visits++ & 255) == 0) PlanningCancellation.check();
                        if (target.equals(side.key()) || raw.equals(side.key())) return null;
                        if (part.key().equals(side.key())) {
                            if (side.amount() >= Sat.SAT
                                    || !side.exactAmount().equals(BigInteger.valueOf(side.amount()))) return null;
                            made = Sat.add(made, side.amount());
                        }
                    }
                    if (made == 0) continue;
                    if (made >= Sat.SAT || route.inputs().size() != 1) return null;
                    var slot = route.inputs().get(0);
                    if (!raw.equals(slot.key()) || slot.amount() < made
                            || !slot.exactAmount().equals(BigInteger.valueOf(slot.amount()))) return null;
                }
            }
            return new AssemblyBound<>(raw, need - graph.stock(part.key()) - graph.stock(raw));
        }
        return null;
    }

    /**
     * Pass 1 (Forward Horn-SAT Producibility Fixpoint, Theorem A): run immediately after the
     * default orientation's linear pass reports infeasible on a cyclic graph. If no reachable
     * recipe producing {@code target} (as primary output, byproduct, or remainder) can ever unlock
     * from positive stock or zero-input recipes, the order is provably infeasible.
     *
     * <p>Exits immediately with {@code false} as soon as {@code target} becomes producible,
     * keeping overhead near zero on feasible cyclic orders.
     */
    static <K> boolean proveHornSatInfeasible(
            CraftGraph<K> graph,
            K target,
            long amount,
            PrimaryInputIndex<K> index,
            Map<K, Integer> distances) {
        return proveHornSatInfeasible(graph, target, amount, index, distances, MAX_FIXPOINT_PATTERNS);
    }

    /** Only potential weights can benefit from a newly available missing-items witness. */
    static boolean usesDiagnosis(PrimaryInputIndex<?> index) {
        return index.patternCount <= MAX_FIXPOINT_PATTERNS;
    }

    /** The caller has already admitted and charged the entire uncut input closure. Use only
     * the linear reachability pass above the size limit for repeated potential relaxations. */
    static <K> boolean proveIndexedShortage(CraftGraph<K> graph, K target, long amount,
            CraftPlan<K> diagnosis, PrimaryInputIndex<K> index) {
        if (usesDiagnosis(index))
            return proveFarkasPotentialInfeasible(graph, target, amount, diagnosis, index, null);
        return proveHornSatInfeasible(graph, target, amount, index, null, index.patternCount);
    }

    private static <K> boolean proveHornSatInfeasible(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, Map<K, Integer> distances, int patternLimit) {
        if (amount <= 0L || amount >= Sat.SAT || graph.hasHostFeedbackSeeds()) return false;
        if (graph.stock(target) >= amount) return false;
        if (hasImmediatelyFireableTargetRoute(graph, target)) return false;

        UncutClosure<K> closure = UncutClosure.build(graph, target, index, distances, 1, patternLimit);
        if (closure == null) return false;

        int n = closure.n;
        int m = closure.m;
        boolean[] obtainable = new boolean[n];
        for (int k = 0; k < n; k++) {
            if ((k & 511) == 0) PlanningCancellation.check();
            if (graph.stock(closure.keys.get(k)) > 0L) obtainable[k] = true;
        }
        int[] missingInputs = new int[m];
        InvertedConsumers inv = buildInvertedConsumers(closure, obtainable, missingInputs);

        int[] fireQueue = new int[m];
        int qHead = 0;
        int qTail = 0;
        boolean[] fireable = new boolean[m];
        for (int pid = 0; pid < m; pid++) {
            if (missingInputs[pid] == 0) {
                if (closure.outIds[pid] == closure.targetId) return false;
                fireable[pid] = true;
                fireQueue[qTail++] = pid;
            }
        }

        while (qHead < qTail) {
            if ((qHead & 511) == 0) PlanningCancellation.check();
            int pid = fireQueue[qHead++];
            int outId = closure.outIds[pid];
            if (outId == closure.targetId) return false;
            qTail = markObtainable(outId, obtainable, inv.starts, inv.pids, missingInputs,
                    fireable, fireQueue, qTail);

            CraftPattern<K> pat = closure.patterns[pid];
            List<CraftOutput<K>> bps = pat.byproducts();
            for (int b = 0, bLen = bps.size(); b < bLen; b++) {
                if ((b & 511) == 511) PlanningCancellation.check();
                K bpKey = bps.get(b).key();
                if (bpKey.equals(target)) return false;
                int bpId = lookupId(closure.keyIds, closure.primitiveIds, bpKey);
                if (bpId >= 0) {
                    qTail = markObtainable(bpId, obtainable, inv.starts, inv.pids, missingInputs,
                            fireable, fireQueue, qTail);
                }
            }
            if (pat.hasStatefulInputs()) {
                List<CraftInput<K>> ins = pat.inputs();
                for (int s = 0, sLen = ins.size(); s < sLen; s++) {
                    if ((s & 511) == 511) PlanningCancellation.check();
                    K rem = ins.get(s).remainder();
                    if (rem != null) {
                        if (rem.equals(target)) return false;
                        int remId = lookupId(closure.keyIds, closure.primitiveIds, rem);
                        if (remId >= 0) {
                            qTail = markObtainable(remId, obtainable, inv.starts, inv.pids,
                                    missingInputs, fireable, fireQueue, qTail);
                        }
                    }
                }
            }
        }
        return true;
    }

    /**
     * Pass 2 (Self-Certifying Pure-Raw Farkas Potential on Fireable Subgraph, Theorem B2):
     * deferred until after the first stock-seeded {@code producibilityRanked} orientation also
     * fails, so feasible cyclic orders resolved on orientation 1 pay zero SPFA overhead.
     *
     * <p>Computes a non-increasing integer weight vector over all fireable recipes (with
     * {@code w = 0} on all byproduct/remainder keys and floor division on batch outputs),
     * independently verifies {@code outAmt * w[out] <= sum(inAmt * w[in])} on every fireable
     * recipe, and proves {@code stockPotential < amount * w[target]}. Tests both all-raw weights
     * and the top missing pure-raw leaves individually.
     */
    static <K> boolean proveFarkasPotentialInfeasible(
            CraftGraph<K> graph,
            K target,
            long amount,
            CraftPlan<K> diagnosis,
            PrimaryInputIndex<K> index,
            Map<K, Integer> distances) {
        return proveFarkasPotentialInfeasible(graph, target, amount, diagnosis, index, distances,
                MAX_FIXPOINT_PATTERNS);
    }

    /** V3 can spend a full-closure pass after primary pricing fails.
     * Bound the optional potential search independently of the host's admission setting. */
    static <K> boolean proveWideShortage(CraftGraph<K> graph, K target, long amount,
            CraftPlan<K> diagnosis, PrimaryInputIndex<K> index) {
        if (index.patternCount > 2 * MAX_FIXPOINT_PATTERNS)
            return proveHornSatInfeasible(graph, target, amount, index, null, index.patternCount);
        return proveFarkasPotentialInfeasible(graph, target, amount, diagnosis, index, null,
                2 * MAX_FIXPOINT_PATTERNS);
    }

    private static <K> boolean proveFarkasPotentialInfeasible(CraftGraph<K> graph, K target, long amount,
            CraftPlan<K> diagnosis, PrimaryInputIndex<K> index, Map<K, Integer> distances, int patternLimit) {
        if (amount <= 0L || amount >= Sat.SAT || graph.hasHostFeedbackSeeds()) return false;
        if (graph.stock(target) >= amount) return false;

        UncutClosure<K> closure = UncutClosure.build(graph, target, index, distances, 1, patternLimit);
        if (closure == null) return false;

        int n = closure.n;
        int m = closure.m;
        long[] stockArr = new long[n];
        boolean[] obtainable = new boolean[n];
        for (int k = 0; k < n; k++) {
            if ((k & 511) == 0) PlanningCancellation.check();
            long s = graph.stock(closure.keys.get(k));
            stockArr[k] = s;
            if (s > 0L) obtainable[k] = true;
        }
        int[] missingInputs = new int[m];
        InvertedConsumers inv = buildInvertedConsumers(closure, obtainable, missingInputs);

        // Full Horn-SAT pass to determine the exact fireable subgraph.
        int[] fireQueue = new int[m];
        int qHead = 0;
        int qTail = 0;
        boolean[] fireable = new boolean[m];
        for (int pid = 0; pid < m; pid++) {
            if (missingInputs[pid] == 0) {
                fireable[pid] = true;
                fireQueue[qTail++] = pid;
            }
        }
        boolean targetProduced = false;
        while (qHead < qTail) {
            if ((qHead & 511) == 0) PlanningCancellation.check();
            int pid = fireQueue[qHead++];
            int outId = closure.outIds[pid];
            if (outId == closure.targetId) targetProduced = true;
            qTail = markObtainable(outId, obtainable, inv.starts, inv.pids, missingInputs,
                    fireable, fireQueue, qTail);

            CraftPattern<K> pat = closure.patterns[pid];
            List<CraftOutput<K>> bps = pat.byproducts();
            for (int b = 0, bLen = bps.size(); b < bLen; b++) {
                if ((b & 511) == 511) PlanningCancellation.check();
                K bpKey = bps.get(b).key();
                if (bpKey.equals(target)) targetProduced = true;
                int bpId = lookupId(closure.keyIds, closure.primitiveIds, bpKey);
                if (bpId >= 0) {
                    qTail = markObtainable(bpId, obtainable, inv.starts, inv.pids, missingInputs,
                            fireable, fireQueue, qTail);
                }
            }
            if (pat.hasStatefulInputs()) {
                List<CraftInput<K>> ins = pat.inputs();
                for (int s = 0, sLen = ins.size(); s < sLen; s++) {
                    if ((s & 511) == 511) PlanningCancellation.check();
                    K rem = ins.get(s).remainder();
                    if (rem != null) {
                        if (rem.equals(target)) targetProduced = true;
                        int remId = lookupId(closure.keyIds, closure.primitiveIds, rem);
                        if (remId >= 0) {
                            qTail = markObtainable(remId, obtainable, inv.starts, inv.pids,
                                    missingInputs, fireable, fireQueue, qTail);
                        }
                    }
                }
            }
        }
        if (!targetProduced) return true;

        boolean[] hasFireableProducer = new boolean[n];
        boolean[] sideProduced = new boolean[n];
        for (int pid = 0; pid < m; pid++) {
            if (!fireable[pid]) continue;
            if ((pid & 511) == 0) PlanningCancellation.check();
            hasFireableProducer[closure.outIds[pid]] = true;
            CraftPattern<K> pat = closure.patterns[pid];
            List<CraftOutput<K>> bps = pat.byproducts();
            for (int b = 0, bLen = bps.size(); b < bLen; b++) {
                if ((b & 511) == 511) PlanningCancellation.check();
                int bpId = lookupId(closure.keyIds, closure.primitiveIds, bps.get(b).key());
                if (bpId >= 0) sideProduced[bpId] = true;
            }
            if (pat.hasStatefulInputs()) {
                List<CraftInput<K>> ins = pat.inputs();
                for (int s = 0, sLen = ins.size(); s < sLen; s++) {
                    if ((s & 511) == 511) PlanningCancellation.check();
                    K rem = ins.get(s).remainder();
                    if (rem != null) {
                        int remId = lookupId(closure.keyIds, closure.primitiveIds, rem);
                        if (remId >= 0) sideProduced[remId] = true;
                    }
                }
            }
        }
        if (sideProduced[closure.targetId]) return false;

        long[] weights = new long[n];
        int[] spfaQueue = new int[n];
        boolean[] inQueue = new boolean[n];
        int maxRelaxOps = Math.max(4_096, Math.min(2_000_000, 8 * (n + closure.inputStarts[m])));

        // Attempt 1: All pure-raw leaves weighted equally at POTENTIAL_SCALE.
        if (proveWithPotential(closure, amount, stockArr, fireable, hasFireableProducer,
                sideProduced, inv.starts, inv.pids, weights, spfaQueue, inQueue, maxRelaxOps, -1)) {
            return true;
        }

        // Attempt 2..4: Isolate top missing pure-raw leaves so abundant unrelated leaves cannot
        // mask a deep bottleneck.
        if (diagnosis != null && !diagnosis.missing().isEmpty()) {
            int[] topIds = new int[MAX_SINGLE_LEAF_PROBES];
            long[] topDeficits = new long[MAX_SINGLE_LEAF_PROBES];
            int found = 0;
            for (var entry : diagnosis.missing().entrySet()) {
                long deficit = entry.getValue();
                if (deficit <= 0L) continue;
                int id = lookupId(closure.keyIds, closure.primitiveIds, entry.getKey());
                if (id < 0 || id == closure.targetId || hasFireableProducer[id] || sideProduced[id]) {
                    continue;
                }
                int pos = found;
                if (found < MAX_SINGLE_LEAF_PROBES) {
                    found++;
                } else if (deficit <= topDeficits[MAX_SINGLE_LEAF_PROBES - 1]) {
                    continue;
                } else {
                    pos = MAX_SINGLE_LEAF_PROBES - 1;
                }
                while (pos > 0 && deficit > topDeficits[pos - 1]) {
                    topIds[pos] = topIds[pos - 1];
                    topDeficits[pos] = topDeficits[pos - 1];
                    pos--;
                }
                topIds[pos] = id;
                topDeficits[pos] = deficit;
            }
            for (int i = 0; i < found; i++) {
                if (proveWithPotential(closure, amount, stockArr, fireable, hasFireableProducer,
                        sideProduced, inv.starts, inv.pids, weights, spfaQueue, inQueue,
                        maxRelaxOps, topIds[i])) {
                    return true;
                }
            }
        }
        return false;
    }

    private static <K> boolean hasImmediatelyFireableTargetRoute(CraftGraph<K> graph, K target) {
        List<CraftPattern<K>> routes = graph.patternsFor(target);
        for (int r = 0, rLen = routes.size(); r < rLen; r++) {
            List<CraftInput<K>> ins = routes.get(r).inputs();
            boolean ready = true;
            for (int s = 0, sLen = ins.size(); s < sLen; s++) {
                if ((s & 511) == 511) PlanningCancellation.check();
                CraftInput<K> in = ins.get(s);
                if (in.reusableStockSource() != null) continue;
                if (graph.stock(in.key()) <= 0L) {
                    ready = false;
                    break;
                }
            }
            if (ready) return true;
        }
        return false;
    }

    private static <K> boolean proveWithPotential(
            UncutClosure<K> closure,
            long amount,
            long[] stockArr,
            boolean[] fireable,
            boolean[] hasFireableProducer,
            boolean[] sideProduced,
            int[] consumerStarts,
            int[] consumerPids,
            long[] w,
            int[] queue,
            boolean[] inQueue,
            int maxRelaxOps,
            int singleRawId) {
        if (!computeCertifiedWeights(
                closure.targetId, closure.n, closure.m, closure.patterns, closure.outIds,
                closure.inputStarts, closure.inputKeys, fireable, hasFireableProducer, sideProduced,
                consumerStarts, consumerPids, w, queue, inQueue, maxRelaxOps, singleRawId)) {
            return false;
        }
        long targetWeight = w[closure.targetId];
        BigInteger needPot = BigInteger.valueOf(amount).multiply(BigInteger.valueOf(targetWeight));
        BigInteger stockPot = BigInteger.ZERO;
        for (int k = 0; k < closure.n; k++) {
            long s = stockArr[k];
            long wk = w[k];
            if (s > 0L && wk > 0L) {
                if (s >= Sat.SAT) return false;
                stockPot = stockPot.add(BigInteger.valueOf(s).multiply(BigInteger.valueOf(wk)));
                if (stockPot.compareTo(needPot) >= 0) return false;
            }
        }
        return stockPot.compareTo(needPot) < 0;
    }

    private record InvertedConsumers(int[] starts, int[] pids) {}

    private static <K> InvertedConsumers buildInvertedConsumers(
            UncutClosure<K> closure,
            boolean[] obtainable,
            int[] missingInputs) {
        int n = closure.n;
        int m = closure.m;
        int[] consumerCounts = new int[n];
        for (int pid = 0; pid < m; pid++) {
            if ((pid & 511) == 0) PlanningCancellation.check();
            CraftPattern<K> pat = closure.patterns[pid];
            boolean stateful = pat.hasStatefulInputs();
            List<CraftInput<K>> ins = stateful ? pat.inputs() : null;
            int start = closure.inputStarts[pid];
            int end = closure.inputStarts[pid + 1];
            int miss = 0;
            for (int e = start; e < end; e++) {
                if ((e & 511) == 511) PlanningCancellation.check();
                if (stateful && ins.get(e - start).reusableStockSource() != null) {
                    continue;
                }
                int inId = closure.inputKeys[e];
                consumerCounts[inId]++;
                if (!obtainable[inId]) miss++;
            }
            missingInputs[pid] = miss;
        }
        int[] consumerStarts = new int[n + 1];
        int acc = 0;
        for (int k = 0; k < n; k++) {
            consumerStarts[k] = acc;
            int cnt = consumerCounts[k];
            consumerCounts[k] = acc;
            acc += cnt;
        }
        consumerStarts[n] = acc;
        int[] consumerPids = new int[acc];
        for (int pid = 0; pid < m; pid++) {
            if ((pid & 511) == 0) PlanningCancellation.check();
            CraftPattern<K> pat = closure.patterns[pid];
            boolean stateful = pat.hasStatefulInputs();
            List<CraftInput<K>> ins = stateful ? pat.inputs() : null;
            int start = closure.inputStarts[pid];
            int end = closure.inputStarts[pid + 1];
            for (int e = start; e < end; e++) {
                if ((e & 511) == 511) PlanningCancellation.check();
                if (stateful && ins.get(e - start).reusableStockSource() != null) {
                    continue;
                }
                int inId = closure.inputKeys[e];
                consumerPids[consumerCounts[inId]++] = pid;
            }
        }
        return new InvertedConsumers(consumerStarts, consumerPids);
    }

    private static int markObtainable(
            int id,
            boolean[] obtainable,
            int[] consumerStarts,
            int[] consumerPids,
            int[] missingInputs,
            boolean[] fireable,
            int[] fireQueue,
            int qTail) {
        if (obtainable[id]) return qTail;
        obtainable[id] = true;
        int start = consumerStarts[id];
        int end = consumerStarts[id + 1];
        for (int c = start; c < end; c++) {
            if ((c & 511) == 511) PlanningCancellation.check();
            int pid = consumerPids[c];
            if (!fireable[pid] && --missingInputs[pid] == 0) {
                fireable[pid] = true;
                fireQueue[qTail++] = pid;
            }
        }
        return qTail;
    }

    private static <K> long sumOrdinaryConsumption(CraftPattern<K> pattern, K key) {
        long sum = 0L;
        List<CraftInput<K>> ins = pattern.inputs();
        for (int s = 0, sLen = ins.size(); s < sLen; s++) {
            if ((s & 511) == 511) PlanningCancellation.check();
            CraftInput<K> in = ins.get(s);
            if (!in.key().equals(key)) continue;
            if (in.returned() || in.remainder() != null || in.reusableStockSource() != null) {
                return -1L;
            }
            long amt = in.amount();
            if (amt <= 0L || amt >= Sat.SAT) return -1L;
            sum = Sat.add(sum, amt);
            if (sum >= Sat.SAT) return -1L;
        }
        return sum;
    }

    /** Exact unsigned/positive 128-bit check for {@code a * b < c * d}. */
    private static boolean productStrictlyLess(long a, long b, long c, long d) {
        long h1 = Math.multiplyHigh(a, b);
        long h2 = Math.multiplyHigh(c, d);
        if (h1 != h2) return h1 < h2;
        return Long.compareUnsigned(a * b, c * d) < 0;
    }

    // The caller passes either one raw key or a mutable set of deficient keys.
    // A side-produced target rules out the proof. Otherwise only the affected
    // keys lose their status as pure raw materials.
    private static <K> boolean blockedBySideOutputs(
            CraftGraph<K> graph,
            K target,
            K raw, Map<K, Long> candidates,
            PrimaryInputIndex<K> index,
            Map<K, Integer> distances) {
        if (!graph.hasByproducts() && index != null && !index.hasStatefulInputs) {
            return false;
        }
        Iterable<K> reachable = index != null ? index.keys : (distances != null ? distances.keySet() : null);
        if (reachable == null) return true;
        int checked = 0;
        for (K k : reachable) {
            if ((++checked & 511) == 0) PlanningCancellation.check();
            List<CraftPattern<K>> routes = graph.patternsFor(k);
            for (int r = 0, rLen = routes.size(); r < rLen; r++) {
                if ((++checked & 511) == 0) PlanningCancellation.check();
                CraftPattern<K> p = routes.get(r);
                List<CraftOutput<K>> bps = p.byproducts();
                for (int b = 0, bLen = bps.size(); b < bLen; b++) {
                    if ((b & 511) == 511) PlanningCancellation.check();
                    K bk = bps.get(b).key();
                    if (bk.equals(target) || invalidatesRaw(bk, raw, candidates)) return true;
                }
                if (p.hasStatefulInputs()) {
                    List<CraftInput<K>> ins = p.inputs();
                    for (int s = 0, sLen = ins.size(); s < sLen; s++) {
                        if ((s & 511) == 511) PlanningCancellation.check();
                        K rem = ins.get(s).remainder();
                        if (rem != null && (rem.equals(target) || invalidatesRaw(rem, raw, candidates))) return true;
                    }
                }
            }
        }
        return false;
    }

    private static <K> boolean invalidatesRaw(K produced, K raw, Map<K, Long> candidates) {
        if (candidates == null) return produced.equals(raw);
        candidates.remove(produced);
        return candidates.isEmpty();
    }

    private static <K> int lookupId(Map<K, Integer> keyIds, boolean primitive, K key) {
        if (primitive) return PrimitiveMapOps.getKeyId(keyIds, key);
        Integer id = keyIds.get(key);
        return id == null ? -1 : id.intValue();
    }

    private static final class UncutClosure<K> {
        final List<K> keys;
        final Map<K, Integer> keyIds;
        final boolean primitiveIds;
        final int n;
        final int m;
        final int targetId;
        final int[] patternStarts;
        final int[] outIds;
        final int[] inputStarts;
        final int[] inputKeys;
        final CraftPattern<K>[] patterns;

        private UncutClosure(
                List<K> keys, Map<K, Integer> keyIds, boolean primitiveIds,
                int n, int m, int targetId, int[] patternStarts, int[] outIds,
                int[] inputStarts, int[] inputKeys, CraftPattern<K>[] patterns) {
            this.keys = keys;
            this.keyIds = keyIds;
            this.primitiveIds = primitiveIds;
            this.n = n;
            this.m = m;
            this.targetId = targetId;
            this.patternStarts = patternStarts;
            this.outIds = outIds;
            this.inputStarts = inputStarts;
            this.inputKeys = inputKeys;
            this.patterns = patterns;
        }

        @SuppressWarnings("unchecked")
        static <K> UncutClosure<K> build(
                CraftGraph<K> graph,
                K target,
                PrimaryInputIndex<K> index,
                Map<K, Integer> distances,
                int minItems, int patternLimit) {
            List<K> keys;
            Map<K, Integer> keyIds;
            boolean primitiveIds;
            int n;
            int m;
            int[] patternStarts;
            int[] inputStarts;
            int[] inputKeys;
            CraftPattern<K>[] patterns;

            if (index != null) {
                keys = index.keys;
                keyIds = index.keyIds;
                primitiveIds = index.primitiveKeyIds;
                n = keys.size();
                m = index.patternCount;
                if (n < minItems || m == 0 || m > patternLimit) return null;
                patternStarts = index.patternStarts;
                inputStarts = index.inputStarts;
                inputKeys = index.inputKeys;
                patterns = (CraftPattern<K>[]) new CraftPattern<?>[m];
                int cursor = 0;
                for (int k = 0; k < n; k++) {
                    if ((k & 511) == 0) PlanningCancellation.check();
                    List<CraftPattern<K>> routes = graph.patternsFor(keys.get(k));
                    int expected = patternStarts[k + 1] - patternStarts[k];
                    if (routes.size() != expected) return null;
                    for (int r = 0; r < expected; r++) {
                        patterns[cursor++] = routes.get(r);
                    }
                }
            } else {
                if (distances == null || distances.size() < minItems) return null;
                n = distances.size();
                keys = new ArrayList<>(n);
                keyIds = Maps.newHashMapWithExpectedSize(n);
                primitiveIds = false;
                for (K k : distances.keySet()) {
                    keyIds.put(k, keys.size());
                    keys.add(k);
                }
                patternStarts = new int[n + 1];
                int totalPats = 0;
                int totalIns = 0;
                for (int k = 0; k < n; k++) {
                    if ((k & 511) == 0) PlanningCancellation.check();
                    patternStarts[k] = totalPats;
                    List<CraftPattern<K>> routes = graph.patternsFor(keys.get(k));
                    for (int r = 0, rLen = routes.size(); r < rLen; r++) {
                        totalPats++;
                        totalIns += routes.get(r).inputs().size();
                    }
                }
                patternStarts[n] = totalPats;
                m = totalPats;
                if (m == 0 || m > patternLimit) return null;
                patterns = (CraftPattern<K>[]) new CraftPattern<?>[m];
                inputStarts = new int[m + 1];
                inputKeys = new int[totalIns];
                int pCur = 0;
                int iCur = 0;
                for (int k = 0; k < n; k++) {
                    List<CraftPattern<K>> routes = graph.patternsFor(keys.get(k));
                    for (int r = 0, rLen = routes.size(); r < rLen; r++) {
                        CraftPattern<K> pat = routes.get(r);
                        patterns[pCur] = pat;
                        inputStarts[pCur] = iCur;
                        List<CraftInput<K>> ins = pat.inputs();
                        for (int s = 0, sLen = ins.size(); s < sLen; s++) {
                            if ((s & 511) == 511) PlanningCancellation.check();
                            Integer id = keyIds.get(ins.get(s).key());
                            if (id == null) return null;
                            inputKeys[iCur++] = id.intValue();
                        }
                        pCur++;
                    }
                }
                inputStarts[m] = iCur;
            }

            int targetId = lookupId(keyIds, primitiveIds, target);
            if (targetId < 0) return null;

            int[] outIds = new int[m];
            for (int k = 0; k < n; k++) {
                Arrays.fill(outIds, patternStarts[k], patternStarts[k + 1], k);
            }
            return new UncutClosure<>(keys, keyIds, primitiveIds, n, m, targetId,
                    patternStarts, outIds, inputStarts, inputKeys, patterns);
        }
    }

    /**
     * Reusable stock-independent single-leaf Farkas lower bound for {@link MissingRefinement}.
     * Certifies every weight vector over ALL reachable patterns (not just those fireable under
     * current stock), so the bound remains valid for any hypothetical supplement map.
     */
    static <K> MinimumSupplyBound<K> minimumSupplyBound(
            CraftGraph<K> graph,
            K target,
            long amount,
            PrimaryInputIndex<K> index,
            Map<K, Integer> distances) {
        if (amount <= 0L || amount >= Sat.SAT || graph.hasHostFeedbackSeeds()) return null;
        if (graph.stock(target) >= amount) return null;
        return MinimumSupplyBound.build(graph, target, amount, index, distances);
    }

    static final class MinimumSupplyBound<K> {
        private final long amount;
        private final UncutClosure<K> closure;
        private final long[] stockArr;
        private final boolean[] allFireable;
        private final boolean[] hasProducer;
        private final boolean[] sideProduced;
        private final int[] consumerStarts;
        private final int[] consumerPids;
        private final long[] weights;
        private final int[] spfaQueue;
        private final boolean[] inQueue;
        private final int maxRelaxOps;

        private MinimumSupplyBound(
                long amount, UncutClosure<K> closure, long[] stockArr,
                boolean[] allFireable, boolean[] hasProducer, boolean[] sideProduced,
                int[] consumerStarts, int[] consumerPids, int maxRelaxOps) {
            this.amount = amount;
            this.closure = closure;
            this.stockArr = stockArr;
            this.allFireable = allFireable;
            this.hasProducer = hasProducer;
            this.sideProduced = sideProduced;
            this.consumerStarts = consumerStarts;
            this.consumerPids = consumerPids;
            this.weights = new long[closure.n];
            this.spfaQueue = new int[closure.n];
            this.inQueue = new boolean[closure.n];
            this.maxRelaxOps = maxRelaxOps;
        }

        static <K> MinimumSupplyBound<K> build(
                CraftGraph<K> graph, K target, long amount,
                PrimaryInputIndex<K> index, Map<K, Integer> distances) {
            UncutClosure<K> closure = UncutClosure.build(graph, target, index, distances,
                    MIN_BOUND_ITEMS, MAX_FIXPOINT_PATTERNS);
            if (closure == null) return null;

            int n = closure.n;
            int m = closure.m;
            boolean[] hasProducer = new boolean[n];
            for (int k = 0; k < n; k++) {
                if (closure.patternStarts[k + 1] > closure.patternStarts[k]) {
                    hasProducer[k] = true;
                }
            }

            boolean[] sideProduced = new boolean[n];
            int[] consumerCounts = new int[n];
            for (int pid = 0; pid < m; pid++) {
                if ((pid & 511) == 0) PlanningCancellation.check();
                CraftPattern<K> pat = closure.patterns[pid];
                List<CraftOutput<K>> bps = pat.byproducts();
                for (int b = 0, bLen = bps.size(); b < bLen; b++) {
                    if ((b & 511) == 511) PlanningCancellation.check();
                    int bpId = lookupId(closure.keyIds, closure.primitiveIds, bps.get(b).key());
                    if (bpId >= 0) sideProduced[bpId] = true;
                }
                boolean stateful = pat.hasStatefulInputs();
                List<CraftInput<K>> ins = stateful ? pat.inputs() : null;
                int start = closure.inputStarts[pid];
                int end = closure.inputStarts[pid + 1];
                for (int e = start; e < end; e++) {
                    if ((e & 511) == 511) PlanningCancellation.check();
                    if (stateful) {
                        CraftInput<K> in = ins.get(e - start);
                        K rem = in.remainder();
                        if (rem != null) {
                            int remId = lookupId(closure.keyIds, closure.primitiveIds, rem);
                            if (remId >= 0) sideProduced[remId] = true;
                        }
                        if (in.returned() || in.reusableStockSource() != null) continue;
                    }
                    consumerCounts[closure.inputKeys[e]]++;
                }
            }
            if (sideProduced[closure.targetId]) return null;

            int[] consumerStarts = new int[n + 1];
            int acc = 0;
            for (int k = 0; k < n; k++) {
                consumerStarts[k] = acc;
                acc += consumerCounts[k];
            }
            consumerStarts[n] = acc;
            int[] consumerPids = new int[acc];
            int[] fill = Arrays.copyOf(consumerStarts, n);
            for (int pid = 0; pid < m; pid++) {
                if ((pid & 511) == 0) PlanningCancellation.check();
                CraftPattern<K> pat = closure.patterns[pid];
                boolean stateful = pat.hasStatefulInputs();
                List<CraftInput<K>> ins = stateful ? pat.inputs() : null;
                int start = closure.inputStarts[pid];
                int end = closure.inputStarts[pid + 1];
                for (int e = start; e < end; e++) {
                    if ((e & 511) == 511) PlanningCancellation.check();
                    if (stateful) {
                        CraftInput<K> in = ins.get(e - start);
                        if (in.returned() || in.reusableStockSource() != null) continue;
                    }
                    consumerPids[fill[closure.inputKeys[e]]++] = pid;
                }
            }

            long[] stockArr = new long[n];
            for (int k = 0; k < n; k++) {
                stockArr[k] = graph.stock(closure.keys.get(k));
            }
            boolean[] allFireable = new boolean[m];
            Arrays.fill(allFireable, true);
            int maxRelaxOps = Math.max(4_096, Math.min(500_000, 8 * (n + acc)));
            return new MinimumSupplyBound<>(
                    amount, closure, stockArr, allFireable, hasProducer,
                    sideProduced, consumerStarts, consumerPids, maxRelaxOps);
        }

        /**
         * Returns a proven lower bound on the required additional supply of {@code key} (holding
         * every other missing item fixed at {@code currentMissing}), or {@code -1L} if unavailable.
         */
        long minimumSupply(Map<K, Long> currentMissing, K key) {
            int rawId = lookupId(closure.keyIds, closure.primitiveIds, key);
            if (rawId < 0 || rawId == closure.targetId || hasProducer[rawId] || sideProduced[rawId]) {
                return -1L;
            }
            if (!computeCertifiedWeights(
                    closure.targetId, closure.n, closure.m, closure.patterns, closure.outIds,
                    closure.inputStarts, closure.inputKeys, allFireable, hasProducer, sideProduced,
                    consumerStarts, consumerPids, weights, spfaQueue, inQueue, maxRelaxOps, rawId)) {
                return -1L;
            }
            long wTarget = weights[closure.targetId];
            long wKey = weights[rawId];
            if (wTarget <= 0L || wKey <= 0L) return -1L;

            BigInteger needPot = BigInteger.valueOf(amount).multiply(BigInteger.valueOf(wTarget));
            BigInteger otherPot = BigInteger.ZERO;
            for (int k = 0; k < closure.n; k++) {
                long s = stockArr[k];
                long wk = weights[k];
                if (s > 0L && wk > 0L) {
                    if (s >= Sat.SAT) return -1L;
                    otherPot = otherPot.add(BigInteger.valueOf(s).multiply(BigInteger.valueOf(wk)));
                    if (otherPot.compareTo(needPot) >= 0) return -1L;
                }
            }
            for (var entry : currentMissing.entrySet()) {
                K other = entry.getKey();
                if (other.equals(key)) continue;
                long sup = entry.getValue();
                if (sup <= 0L) continue;
                int oid = lookupId(closure.keyIds, closure.primitiveIds, other);
                if (oid < 0) continue;
                long wk = weights[oid];
                if (wk <= 0L) continue;
                if (sup >= Sat.SAT) return -1L;
                otherPot = otherPot.add(BigInteger.valueOf(sup).multiply(BigInteger.valueOf(wk)));
                if (otherPot.compareTo(needPot) >= 0) return -1L;
            }
            BigInteger deficitPot = needPot.subtract(otherPot);
            BigInteger wkBig = BigInteger.valueOf(wKey);
            BigInteger minReq = deficitPot.add(wkBig.subtract(BigInteger.ONE)).divide(wkBig);
            if (minReq.bitLength() > 62) return -1L;
            long val = minReq.longValue();
            return val > 0L ? val : -1L;
        }
    }

    private static <K> boolean computeCertifiedWeights(
            int targetId,
            int n,
            int m,
            CraftPattern<K>[] patterns,
            int[] outIds,
            int[] inputStarts,
            int[] inputKeys,
            boolean[] fireable,
            boolean[] hasFireableProducer,
            boolean[] sideProduced,
            int[] consumerStarts,
            int[] consumerPids,
            long[] w,
            int[] queue,
            boolean[] inQueue,
            int maxRelaxOps,
            int singleRawId) {
        Arrays.fill(inQueue, false);
        int qHead = 0;
        int qTail = 0;
        int qSize = 0;
        for (int k = 0; k < n; k++) {
            if (sideProduced[k]) {
                w[k] = 0L;
                queue[qTail++] = k;
                if (qTail == n) qTail = 0;
                inQueue[k] = true;
                qSize++;
            } else if (!hasFireableProducer[k]) {
                w[k] = (singleRawId < 0 || k == singleRawId) ? POTENTIAL_SCALE : 0L;
                queue[qTail++] = k;
                if (qTail == n) qTail = 0;
                inQueue[k] = true;
                qSize++;
            } else {
                w[k] = Long.MAX_VALUE;
            }
        }
        for (int pid = 0; pid < m; pid++) {
            if (!fireable[pid]) continue;
            if (inputStarts[pid] == inputStarts[pid + 1]) {
                int outId = outIds[pid];
                if (w[outId] > 0L) {
                    w[outId] = 0L;
                    if (!inQueue[outId]) {
                        queue[qTail++] = outId;
                        if (qTail == n) qTail = 0;
                        inQueue[outId] = true;
                        qSize++;
                    }
                }
            }
        }

        int[] relaxCounts = new int[n];
        int ops = relaxQueue(n, consumerStarts, consumerPids, fireable, outIds, patterns,
                inputStarts, inputKeys, w, queue, inQueue, relaxCounts, qHead, qTail, qSize, maxRelaxOps, 0);
        if (ops < 0) return false;

        if (relaxRemainingInfinite(n, m, consumerStarts, consumerPids, fireable, outIds, patterns,
                inputStarts, inputKeys, w, queue, inQueue, relaxCounts, maxRelaxOps, ops) < 0) {
            return false;
        }
        if (w[targetId] <= 0L) return false;

        // Independent self-certification pass: verify every fireable pattern is non-increasing.
        for (int pid = 0; pid < m; pid++) {
            if (!fireable[pid]) continue;
            if ((pid & 511) == 0) PlanningCancellation.check();
            CraftPattern<K> pat = patterns[pid];
            long outAmt = pat.outputAmount();
            if (outAmt <= 0L || outAmt >= Sat.SAT || pat.exactOutputAmount().bitLength() > 62) {
                return false;
            }
            int outId = outIds[pid];
            long wo = w[outId];
            if (sideProduced[outId] && wo != 0L) return false;
            if (wo == 0L) continue;
            if (Math.multiplyHigh(outAmt, wo) != 0L) return false;
            long lhs = outAmt * wo;
            if (lhs < 0L) return false;

            List<CraftInput<K>> ins = pat.inputs();
            int start = inputStarts[pid];
            long rhs = 0L;
            for (int s = 0, sLen = ins.size(); s < sLen; s++) {
                if ((s & 511) == 511) PlanningCancellation.check();
                CraftInput<K> in = ins.get(s);
                if (in.returned() || in.reusableStockSource() != null) continue;
                long wi = w[inputKeys[start + s]];
                if (wi == 0L) continue;
                long inAmt = in.amount();
                if (inAmt <= 0L || inAmt >= Sat.SAT) return false;
                if (Math.multiplyHigh(inAmt, wi) != 0L) {
                    rhs = Long.MAX_VALUE;
                    break;
                }
                long term = inAmt * wi;
                if (term < 0L || Long.MAX_VALUE - rhs < term) {
                    rhs = Long.MAX_VALUE;
                    break;
                }
                rhs += term;
            }
            if (lhs > rhs) return false;
        }
        return true;
    }

    // A pattern with n inputs occurs on n consumer edges. Retain the potential
    // of its known prefix so the first finite weight of each input advances the
    // scan once. A later decrease can only reduce an already included term.
    private static final class WideRow {
        int next;
        long potential;
        final Map<Integer, Long> units = new HashMap<>();

        void decrease(int key, long delta) {
            // The old term, including every duplicate slot, fit MAX_SAFE_POTENTIAL.
            potential -= units.getOrDefault(key, 0L) * delta;
        }
    }

    private static <K> int relaxQueue(
            int n,
            int[] consumerStarts,
            int[] consumerPids,
            boolean[] fireable,
            int[] outIds,
            CraftPattern<K>[] patterns,
            int[] inputStarts,
            int[] inputKeys,
            long[] w,
            int[] queue,
            boolean[] inQueue,
            int[] relaxCounts,
            int qHead,
            int qTail,
            int qSize,
            int maxRelaxOps,
            int ops) {
        WideRow[] rows = null;
        while (qSize > 0) {
            if ((ops & 511) == 0) PlanningCancellation.check();
            int u = queue[qHead++];
            if (qHead == n) qHead = 0;
            inQueue[u] = false;
            qSize--;

            int cStart = consumerStarts[u];
            int cEnd = consumerStarts[u + 1];
            for (int c = cStart; c < cEnd; c++) {
                if (++ops > maxRelaxOps) return -1;
                if ((ops & 511) == 0) PlanningCancellation.check();
                int pid = consumerPids[c];
                if (!fireable[pid]) continue;
                int outId = outIds[pid];
                long curOut = w[outId];
                if (curOut == 0L) continue;

                CraftPattern<K> pat = patterns[pid];
                long outAmt = pat.outputAmount();
                if (outAmt <= 0L || outAmt >= Sat.SAT) return -1;
                List<CraftInput<K>> ins = pat.inputs();
                int start = inputStarts[pid];
                WideRow row = null;
                if (ins.size() > WIDE_INPUTS) {
                    if (rows == null) rows = new WideRow[patterns.length];
                    if (rows[pid] == null) rows[pid] = new WideRow();
                    row = rows[pid];
                }
                long inPot = row == null ? 0L : row.potential;
                int s = row == null ? 0 : row.next;
                for (; s < ins.size(); s++) {
                    if ((s & 511) == 511) PlanningCancellation.check();
                    CraftInput<K> in = ins.get(s);
                    if (in.returned() || in.reusableStockSource() != null) continue;
                    long wi = w[inputKeys[start + s]];
                    if (wi == Long.MAX_VALUE) break;
                    if (wi == 0L) continue;
                    long inAmt = in.amount();
                    if (inAmt <= 0L || inAmt >= Sat.SAT) return -1;
                    if (Math.multiplyHigh(inAmt, wi) != 0L) return -1;
                    long term = inAmt * wi;
                    if (term < 0L || term > MAX_SAFE_POTENTIAL - inPot) return -1;
                    inPot += term;
                    if (row != null) row.units.merge(inputKeys[start + s], inAmt, Long::sum);
                }
                if (row != null) {
                    row.next = s;
                    row.potential = inPot;
                }
                if (s < ins.size()) continue;
                long cand = inPot / outAmt;
                if (cand < curOut) {
                    if (++relaxCounts[outId] >= 16) cand = 0L;
                    w[outId] = cand;
                    if (rows != null && curOut != Long.MAX_VALUE) {
                        int first = consumerStarts[outId];
                        for (int e = first; e < consumerStarts[outId + 1]; e++) {
                            if ((e & 511) == 511) PlanningCancellation.check();
                            int id = consumerPids[e];
                            // The inverted list groups duplicate slots by pattern.
                            if (rows[id] != null && (e == first || consumerPids[e - 1] != id))
                                rows[id].decrease(outId, curOut - cand);
                        }
                    }
                    if (!inQueue[outId]) {
                        queue[qTail++] = outId;
                        if (qTail == n) qTail = 0;
                        inQueue[outId] = true;
                        qSize++;
                    }
                }
            }
        }
        return ops;
    }

    /**
     * Any fireable node with no pure-raw ancestor (for example, a self-contained stocked cycle)
     * remains at {@code Long.MAX_VALUE} after the initial pass. Seeding {@code 0} on pure
     * self-contained cycle outputs and continuing relaxation lets downstream consumers still
     * propagate finite pure-raw lower bounds; the subsequent self-certification pass verifies
     * every fireable pattern independently.
     */
    private static <K> int relaxRemainingInfinite(
            int n,
            int m,
            int[] consumerStarts,
            int[] consumerPids,
            boolean[] fireable,
            int[] outIds,
            CraftPattern<K>[] patterns,
            int[] inputStarts,
            int[] inputKeys,
            long[] w,
            int[] queue,
            boolean[] inQueue,
            int[] relaxCounts,
            int maxRelaxOps,
            int ops) {
        boolean[] seedZero = null;
        for (int pid = 0; pid < m; pid++) {
            if (!fireable[pid]) continue;
            int outId = outIds[pid];
            if (w[outId] != Long.MAX_VALUE) continue;
            CraftPattern<K> pat = patterns[pid];
            List<CraftInput<K>> ins = pat.inputs();
            int start = inputStarts[pid];
            boolean allInf = true;
            for (int s = 0, len = ins.size(); s < len; s++) {
                if ((s & 511) == 511) PlanningCancellation.check();
                CraftInput<K> in = ins.get(s);
                if (in.returned() || in.reusableStockSource() != null) continue;
                if (w[inputKeys[start + s]] != Long.MAX_VALUE) {
                    allInf = false;
                    break;
                }
            }
            if (allInf) {
                if (seedZero == null) seedZero = new boolean[n];
                seedZero[outId] = true;
            }
        }
        if (seedZero != null) {
            int qTail = 0;
            int qSize = 0;
            for (int k = 0; k < n; k++) {
                if (seedZero[k]) {
                    w[k] = 0L;
                    queue[qTail++] = k;
                    if (qTail == n) qTail = 0;
                    inQueue[k] = true;
                    qSize++;
                }
            }
            ops = relaxQueue(n, consumerStarts, consumerPids, fireable, outIds, patterns,
                    inputStarts, inputKeys, w, queue, inQueue, relaxCounts, 0, qTail, qSize, maxRelaxOps, ops);
            if (ops < 0) return -1;
        }
        for (int k = 0; k < n; k++) {
            if (w[k] == Long.MAX_VALUE) w[k] = 0L;
        }
        return ops;
    }
}
