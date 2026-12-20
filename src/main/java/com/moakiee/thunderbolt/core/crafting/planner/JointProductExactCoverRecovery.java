package com.moakiee.thunderbolt.core.crafting.planner;

import com.moakiee.thunderbolt.core.crafting.planner.feedback.UnorderedByproductSafety;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntPredicate;

/**
 * Bounded MRV exact-cover recovery for two-level joint-product subproblems under finite resources.
 *
 * <p>When a target assembly requires multiple outputs produced jointly by multi-output supplier
 * recipes (including AWR-style graphs where one physical recipe is registered under multiple output
 * anchor views sharing the same {@code source}), this recovery deduplicates physical recipes,
 * searches a resource-feasible covering by Minimum Remaining Values (MRV) with sound aggregate
 * lower-bound pruning and symmetry-breaking branching, emits exactly one view per physical recipe,
 * and independently certifies the result via {@link MaterialDagReplay#tryPlan} and
 * {@link UnorderedByproductSafety#protect}.
 */
final class JointProductExactCoverRecovery {
    static final long MAX_NANOS = 100_000_000L;
    static final int MAX_NODES = 4_096;
    static final int MAX_DEPTH = 256;
    static final int MAX_TARGET_PATTERNS = 8;
    static final int MAX_DEMANDED_ITEMS = 256;
    static final int MAX_RESOURCES = 16;
    static final int MAX_CANDIDATES = 2_048;
    static final int MAX_LOCAL_OPS = 524_288;
    static final int MAX_REASSIGN_STEPS = 4_096;
    private static final int INNER_OPS_PER_WORK = 64;
    private static final long SAFE_PRODUCT_LIMIT = 1_000_000_000L;
    private static final BigInteger SAT_LIMIT = BigInteger.valueOf(Sat.SAT);

    private JointProductExactCoverRecovery() {}

    /** Cheap structural filter; {@link #tryPlan} validates the full two-level domain. */
    static <K> boolean hasBoundedFootprint(CraftGraph<K> graph, K target, long amount) {
        if (!graph.hasByproducts() || amount <= 0 || amount >= Sat.SAT) return false;
        if (graph.stock(target) >= amount) return false;
        List<CraftPattern<K>> targets = graph.patternsFor(target);
        if (targets.isEmpty() || targets.size() > MAX_TARGET_PATTERNS) return false;
        for (int i = 0, n = targets.size(); i < n; i++) {
            CraftPattern<K> root = targets.get(i);
            if (!target.equals(root.output()) || root.executionCost() <= 0
                    || root.hasStatefulInputs() || hasExecutionSlots(root)) continue;
            List<CraftInput<K>> inputs = root.inputs();
            if (inputs.size() < 2 || inputs.size() > MAX_DEMANDED_ITEMS) continue;
            int inspected = 0;
            for (int s = 0, sLen = inputs.size(); s < sLen && inspected < 256; s++) {
                K key = inputs.get(s).key();
                if (target.equals(key)) continue;
                List<CraftPattern<K>> producers = graph.patternsFor(key);
                for (int p = 0, pLen = Math.min(producers.size(), 8); p < pLen; p++) {
                    inspected++;
                    if (!producers.get(p).byproducts().isEmpty()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Null means uncertified or outside this recovery's scope, never an infeasibility proof. */
    static <K> CraftPlan<K> tryPlan(CraftGraph<K> graph, K target, long amount, IntPredicate spendWork) {
        return tryPlan(graph, target, amount, MAX_NODES, spendWork);
    }

    static <K> CraftPlan<K> tryPlan(CraftGraph<K> graph, K target, long amount, int nodeLimit,
            IntPredicate spendWork) {
        return tryPlan(graph, target, amount, nodeLimit, new Budget(spendWork, MAX_NANOS));
    }

    /** The V3 portfolio shares a request counter and an external cancellation deadline. */
    static <K> CraftPlan<K> tryBoundedCover(CraftGraph<K> graph, K target, long amount, IntPredicate spendWork) {
        return tryPlan(graph, target, amount, MAX_NODES, new Budget(spendWork, 0));
    }

    private static <K> CraftPlan<K> tryPlan(CraftGraph<K> graph, K target, long amount, int nodeLimit,
            Budget budget) {
        PlanningCancellation.check();
        if (nodeLimit <= 0 || !graph.hasByproducts() || amount <= 0 || amount >= Sat.SAT) return null;
        long targetStock = graph.stock(target);
        if (targetStock >= amount) return null;
        long targetNeed = amount - targetStock;
        List<CraftPattern<K>> targetPatterns = graph.patternsFor(target);
        if (targetPatterns.isEmpty() || targetPatterns.size() > MAX_TARGET_PATTERNS) return null;

        var seenRoots = new IdentityHashMap<CraftPattern<K>, Boolean>();
        for (int i = 0, n = targetPatterns.size(); i < n; i++) {
            if (!budget.spendWork(1)) return null;
            CraftPattern<K> root = targetPatterns.get(i);
            if (seenRoots.put(root, Boolean.TRUE) != null) continue;
            CraftPlan<K> plan = tryRoot(graph, target, amount, targetNeed, root, nodeLimit, budget);
            if (plan != null) return plan;
            if (budget.exhausted) return null;
        }
        return null;
    }

    private static <K> CraftPlan<K> tryRoot(CraftGraph<K> graph, K target, long amount, long targetNeed,
            CraftPattern<K> root, int nodeLimit, Budget budget) {
        if (!target.equals(root.output()) || root.executionCost() <= 0
                || root.hasStatefulInputs() || hasExecutionSlots(root)) return null;
        BigInteger rootOut = root.exactOutputAmount();
        if (rootOut.signum() <= 0 || rootOut.compareTo(SAT_LIMIT) >= 0) return null;
        long rootOutLong = rootOut.longValueExact();
        long rootFirings = Sat.ceilDiv(targetNeed, rootOutLong);
        if (rootFirings <= 0 || rootFirings >= Sat.SAT) return null;

        var rootInputNeed = new LinkedHashMap<K, Long>();
        List<CraftInput<K>> rootInputs = root.inputs();
        if (rootInputs.size() < 2) return null;
        for (int s = 0, sLen = rootInputs.size(); s < sLen; s++) {
            if (!budget.spendInnerOp()) return null;
            CraftInput<K> input = rootInputs.get(s);
            K key = input.key();
            if (target.equals(key)) return null;
            BigInteger amt = input.exactAmount();
            if (amt.signum() <= 0 || amt.compareTo(SAT_LIMIT) >= 0) return null;
            BigInteger scaled = amt.multiply(BigInteger.valueOf(rootFirings));
            if (scaled.compareTo(SAT_LIMIT) >= 0) return null;
            long prev = rootInputNeed.getOrDefault(key, 0L);
            long add = scaled.longValueExact();
            if (prev >= Sat.SAT - add) return null;
            rootInputNeed.put(key, prev + add);
        }
        if (rootInputNeed.size() < 2 || rootInputNeed.size() > MAX_DEMANDED_ITEMS) return null;

        // Collect and deduplicate physical supplier recipes reachable from root's inputs.
        var physicalMap = new HashMap<PhysicalKey<K>, PhysicalCandidate<K>>();
        var allCandidates = new ArrayList<PhysicalCandidate<K>>();
        var seenViews = new IdentityHashMap<CraftPattern<K>, Boolean>();
        var producedKeys = new HashSet<K>();
        boolean hasMultiOutput = false;

        for (K key : rootInputNeed.keySet()) {
            List<CraftPattern<K>> patterns = graph.patternsFor(key);
            if (!budget.spendWork(1)) return null;
            for (int p = 0, pLen = patterns.size(); p < pLen; p++) {
                if (!budget.spendInnerOp()) return null;
                CraftPattern<K> pattern = patterns.get(p);
                if (seenViews.put(pattern, Boolean.TRUE) != null) continue;
                if (pattern.executionCost() <= 0 || pattern.hasStatefulInputs() || hasExecutionSlots(pattern)
                        || pattern.inputs().isEmpty()) continue;
                Map<K, Long> inMap = normalizedInputs(pattern, budget);
                if (inMap == null) {
                    if (budget.exhausted) return null;
                    continue;
                }
                Map<K, Long> outMap = normalizedOutputs(pattern, budget);
                if (outMap == null) {
                    if (budget.exhausted) return null;
                    continue;
                }
                Object sourceId = pattern.source() != null ? pattern.source() : pattern;
                var physKey = new PhysicalKey<>(sourceId, pattern.executionCost(), inMap, outMap);
                PhysicalCandidate<K> cand = physicalMap.get(physKey);
                if (cand == null) {
                    if (allCandidates.size() >= MAX_CANDIDATES) return null;
                    cand = new PhysicalCandidate<>(pattern.executionCost(), inMap, outMap);
                    physicalMap.put(physKey, cand);
                    allCandidates.add(cand);
                    producedKeys.addAll(outMap.keySet());
                    if (outMap.size() >= 2) hasMultiOutput = true;
                }
                cand.addView(pattern);
            }
        }
        if (!hasMultiOutput || allCandidates.isEmpty()) return null;

        // Partition root's inputs into stock-paid direct inputs and demanded supplier outputs.
        var reservedStock = new HashMap<K, Long>();
        var demandedKeys = new ArrayList<K>();
        var demandIndex = new HashMap<K, Integer>();
        var initialDemands = new ArrayList<Long>();

        for (var entry : rootInputNeed.entrySet()) {
            if (!budget.spendInnerOp()) return null;
            K key = entry.getKey();
            long need = entry.getValue();
            long stock = graph.stock(key);
            if (!producedKeys.contains(key)) {
                if (stock < need) return null; // Mandatory leaf input cannot be met.
                reservedStock.put(key, need);
            } else {
                long useDirect = Math.min(stock, need);
                if (useDirect > 0L) reservedStock.put(key, useDirect);
                long deficit = need - useDirect;
                if (deficit > 0L) {
                    demandIndex.put(key, demandedKeys.size());
                    demandedKeys.add(key);
                    initialDemands.add(deficit);
                }
            }
        }
        if (demandedKeys.isEmpty()) {
            var direct = new IdentityHashMap<CraftPattern<K>, Long>(2);
            direct.put(root, rootFirings);
            return certify(graph, target, amount, direct);
        }

        // Filter to clean 2-layer leaf-backed candidates: inputs disjoint from producedKeys U {target},
        // fireable at least once from remaining stock, and producing at least one demanded key.
        var activeCandidates = new ArrayList<PhysicalCandidate<K>>();
        var resourceKeys = new ArrayList<K>();
        var resourceIndex = new HashMap<K, Integer>();
        var resourceStock = new ArrayList<Long>();

        for (int i = 0, n = allCandidates.size(); i < n; i++) {
            if (!budget.spendInnerOp()) return null;
            PhysicalCandidate<K> cand = allCandidates.get(i);
            boolean producesDemanded = false;
            for (K outKey : cand.outputs.keySet()) {
                if (demandIndex.containsKey(outKey)) {
                    producesDemanded = true;
                    break;
                }
            }
            if (!producesDemanded) continue;
            boolean validInputs = true;
            for (var inEntry : cand.inputs.entrySet()) {
                K inKey = inEntry.getKey();
                if (target.equals(inKey) || producedKeys.contains(inKey)) {
                    validInputs = false;
                    break;
                }
                long avail = graph.stock(inKey) - reservedStock.getOrDefault(inKey, 0L);
                if (avail < inEntry.getValue()) {
                    validInputs = false;
                    break;
                }
            }
            if (!validInputs) continue;
            for (K inKey : cand.inputs.keySet()) {
                if (!resourceIndex.containsKey(inKey)) {
                    if (resourceKeys.size() >= MAX_RESOURCES) return null;
                    resourceIndex.put(inKey, resourceKeys.size());
                    resourceKeys.add(inKey);
                    resourceStock.add(graph.stock(inKey) - reservedStock.getOrDefault(inKey, 0L));
                }
            }
            activeCandidates.add(cand);
        }
        if (activeCandidates.isEmpty() || resourceKeys.isEmpty()) return null;

        // Build compact primitive tables for search.
        int numDemands = demandedKeys.size();
        int numResources = resourceKeys.size();
        int numCands = activeCandidates.size();

        long[] remDemand = new long[numDemands];
        long totalRemDemand = 0L;
        for (int d = 0; d < numDemands; d++) {
            remDemand[d] = initialDemands.get(d);
            if (totalRemDemand > Long.MAX_VALUE - remDemand[d]) return null;
            totalRemDemand += remDemand[d];
        }
        long[] remStock = new long[numResources];
        for (int r = 0; r < numResources; r++) {
            remStock[r] = resourceStock.get(r);
        }

        int[][] candResIdx = new int[numCands][];
        long[][] candResAmt = new long[numCands][];
        long[] candResFlat = new long[numCands * numResources];
        int[][] candDemIdx = new int[numCands][];
        long[][] candDemAmt = new long[numCands][];
        int[] candCost = new int[numCands];

        @SuppressWarnings("unchecked")
        ArrayList<Integer>[] demCandLists = new ArrayList[numDemands];
        for (int d = 0; d < numDemands; d++) demCandLists[d] = new ArrayList<>();

        for (int c = 0; c < numCands; c++) {
            if (!budget.spendInnerOp()) return null;
            PhysicalCandidate<K> cand = activeCandidates.get(c);
            candCost[c] = cand.executionCost;

            int inSize = cand.inputs.size();
            int[] rIdx = new int[inSize];
            long[] rAmt = new long[inSize];
            int rw = 0;
            int flatBase = c * numResources;
            for (var e : cand.inputs.entrySet()) {
                int r = resourceIndex.get(e.getKey());
                rIdx[rw] = r;
                rAmt[rw] = e.getValue();
                candResFlat[flatBase + r] = e.getValue();
                rw++;
            }
            candResIdx[c] = rIdx;
            candResAmt[c] = rAmt;

            int demCount = 0;
            for (K outKey : cand.outputs.keySet()) {
                if (demandIndex.containsKey(outKey)) demCount++;
            }
            int[] dIdx = new int[demCount];
            long[] dAmt = new long[demCount];
            int dw = 0;
            for (var e : cand.outputs.entrySet()) {
                Integer d = demandIndex.get(e.getKey());
                if (d != null) {
                    dIdx[dw] = d;
                    dAmt[dw] = e.getValue();
                    demCandLists[d].add(c);
                    dw++;
                }
            }
            candDemIdx[c] = dIdx;
            candDemAmt[c] = dAmt;
        }

        int[][] demCands = new int[numDemands][];
        long[][] demCandOut = new long[numDemands][];
        for (int d = 0; d < numDemands; d++) {
            ArrayList<Integer> list = demCandLists[d];
            if (list.isEmpty()) return null; // Uncoverable demanded item.
            int len = list.size();
            int[] cs = new int[len];
            long[] outs = new long[len];
            for (int j = 0; j < len; j++) {
                int c = list.get(j);
                cs[j] = c;
                outs[j] = activeCandidates.get(c).outputs.get(demandedKeys.get(d));
            }
            demCands[d] = cs;
            demCandOut[d] = outs;
        }

        var solver = new Search<>(graph, target, amount, root, rootFirings, rootInputNeed,
                activeCandidates, numDemands, numResources, numCands,
                candResIdx, candResAmt, candResFlat, candDemIdx, candDemAmt, candCost,
                demCands, demCandOut, remDemand, remStock, totalRemDemand, nodeLimit, budget);
        return solver.solve();
    }

    private static <K> Map<K, Long> normalizedInputs(CraftPattern<K> pattern, Budget budget) {
        List<CraftInput<K>> inputs = pattern.inputs();
        var map = new LinkedHashMap<K, Long>(inputs.size() * 2);
        for (int i = 0, n = inputs.size(); i < n; i++) {
            if (i > 0 && !budget.spendInnerOp()) return null;
            CraftInput<K> input = inputs.get(i);
            BigInteger amt = input.exactAmount();
            if (amt.signum() <= 0 || amt.compareTo(SAT_LIMIT) >= 0) return null;
            long val = amt.longValueExact();
            long prev = map.getOrDefault(input.key(), 0L);
            if (prev >= Sat.SAT - val) return null;
            map.put(input.key(), prev + val);
        }
        return map;
    }

    private static <K> Map<K, Long> normalizedOutputs(CraftPattern<K> pattern, Budget budget) {
        BigInteger primAmt = pattern.exactOutputAmount();
        if (primAmt.signum() <= 0 || primAmt.compareTo(SAT_LIMIT) >= 0) return null;
        List<CraftOutput<K>> sides = pattern.byproducts();
        var map = new LinkedHashMap<K, Long>((1 + sides.size()) * 2);
        map.put(pattern.output(), primAmt.longValueExact());
        for (int i = 0, n = sides.size(); i < n; i++) {
            if (!budget.spendInnerOp()) return null;
            CraftOutput<K> side = sides.get(i);
            BigInteger amt = side.exactAmount();
            if (amt.signum() <= 0 || amt.compareTo(SAT_LIMIT) >= 0) return null;
            long val = amt.longValueExact();
            long prev = map.getOrDefault(side.key(), 0L);
            if (prev >= Sat.SAT - val) return null;
            map.put(side.key(), prev + val);
        }
        return map;
    }

    private static <K> CraftPlan<K> certify(CraftGraph<K> graph, K target, long amount,
            Map<CraftPattern<K>, Long> firings) {
        CraftPlan<K> replayed = MaterialDagReplay.tryPlan(graph, firings, target, amount);
        if (replayed == null || !replayed.feasible()) return null;
        CraftPlan<K> safe = UnorderedByproductSafety.protect(graph, replayed, target, amount);
        return (safe != null && safe.feasible() && safe.missing().isEmpty()) ? safe : null;
    }

    @SuppressWarnings("deprecation")
    private static boolean hasExecutionSlots(CraftPattern<?> pattern) {
        return !pattern.executionSlots().isEmpty();
    }

    private static final class Search<K> {
        private final CraftGraph<K> graph;
        private final K target;
        private final long amount;
        private final CraftPattern<K> root;
        private final long rootFirings;
        private final Map<K, Long> rootInputNeed;
        private final List<PhysicalCandidate<K>> candidates;
        private final int numDemands;
        private final int numResources;
        private final int numCands;
        private final int[][] candResIdx;
        private final long[][] candResAmt;
        private final long[] candResFlat;
        private final int[][] candDemIdx;
        private final long[][] candDemAmt;
        private final int[] candCost;
        private final int[][] demCands;
        private final long[][] demCandOut;
        private final long[] remDemand;
        private final long[] remStock;
        private long totalRemDemand;
        private final long[] counts;
        private final boolean[] banned;
        private final boolean[] candUsable;
        private final long[] candUseful;
        private final int[] demAdmissibleCount;
        private final boolean[] allConsumeRes;
        private final long[] bestRatioUseful;
        private final long[] bestRatioIn;
        private final int nodeLimit;
        private final Budget budget;
        private int nodesVisited;
        private boolean stopped;

        Search(CraftGraph<K> graph, K target, long amount, CraftPattern<K> root, long rootFirings,
                Map<K, Long> rootInputNeed, List<PhysicalCandidate<K>> candidates,
                int numDemands, int numResources, int numCands,
                int[][] candResIdx, long[][] candResAmt, long[] candResFlat,
                int[][] candDemIdx, long[][] candDemAmt, int[] candCost,
                int[][] demCands, long[][] demCandOut,
                long[] remDemand, long[] remStock, long totalRemDemand,
                int nodeLimit, Budget budget) {
            this.graph = graph;
            this.target = target;
            this.amount = amount;
            this.root = root;
            this.rootFirings = rootFirings;
            this.rootInputNeed = rootInputNeed;
            this.candidates = candidates;
            this.numDemands = numDemands;
            this.numResources = numResources;
            this.numCands = numCands;
            this.candResIdx = candResIdx;
            this.candResAmt = candResAmt;
            this.candResFlat = candResFlat;
            this.candDemIdx = candDemIdx;
            this.candDemAmt = candDemAmt;
            this.candCost = candCost;
            this.demCands = demCands;
            this.demCandOut = demCandOut;
            this.remDemand = remDemand;
            this.remStock = remStock;
            this.totalRemDemand = totalRemDemand;
            this.counts = new long[numCands];
            this.banned = new boolean[numCands];
            this.candUsable = new boolean[numCands];
            this.candUseful = new long[numCands];
            this.demAdmissibleCount = new int[numDemands];
            this.allConsumeRes = new boolean[numResources];
            this.bestRatioUseful = new long[numResources];
            this.bestRatioIn = new long[numResources];
            this.nodeLimit = nodeLimit;
            this.budget = budget;
        }

        CraftPlan<K> solve() {
            return dfs(0);
        }

        private CraftPlan<K> dfs(int depth) {
            if (stopped) return null;
            if (++nodesVisited > nodeLimit || !budget.spendWork(1)) {
                stopped = true;
                return null;
            }
            if (totalRemDemand == 0L) {
                return verifySolution();
            }
            if (depth >= MAX_DEPTH) return null;

            // Step 1: Identify currently usable candidates and aggregate useful/resource ratios.
            if (!budget.spendInnerOps(numCands)) {
                stopped = true;
                return null;
            }
            Arrays.fill(allConsumeRes, true);
            Arrays.fill(bestRatioUseful, 0L);
            Arrays.fill(bestRatioIn, 1L);
            int usableTotal = 0;

            for (int c = 0; c < numCands; c++) {
                candUsable[c] = false;
                if (banned[c]) continue;
                int[] rIdx = candResIdx[c];
                long[] rAmt = candResAmt[c];
                boolean fits = true;
                for (int i = 0; i < rIdx.length; i++) {
                    if (remStock[rIdx[i]] < rAmt[i]) {
                        fits = false;
                        break;
                    }
                }
                if (!fits) continue;
                int[] dIdx = candDemIdx[c];
                long[] dAmt = candDemAmt[c];
                long useful = 0L;
                for (int i = 0; i < dIdx.length; i++) {
                    long rem = remDemand[dIdx[i]];
                    if (rem > 0L) {
                        useful += Math.min(dAmt[i], rem);
                    }
                }
                if (useful <= 0L) continue;
                candUsable[c] = true;
                candUseful[c] = useful;
                usableTotal++;

                int flatBase = c * numResources;
                for (int r = 0; r < numResources; r++) {
                    if (!allConsumeRes[r]) continue;
                    long inAmt = candResFlat[flatBase + r];
                    if (inAmt <= 0L) {
                        allConsumeRes[r] = false;
                    } else if (compareRatio(useful, inAmt, bestRatioUseful[r], bestRatioIn[r]) > 0) {
                        bestRatioUseful[r] = useful;
                        bestRatioIn[r] = inAmt;
                    }
                }
            }
            if (usableTotal == 0) return null;

            // Step 2: Sound aggregate lower bound + per-candidate slack pruning.
            for (int r = 0; r < numResources; r++) {
                if (!allConsumeRes[r]) continue;
                long uBest = bestRatioUseful[r];
                long iBest = bestRatioIn[r];
                if (uBest <= 0L) return null;
                if (!productAtMost(totalRemDemand, iBest, remStock[r], uBest)) {
                    return null;
                }
            }
            for (int r = 0; r < numResources; r++) {
                if (!allConsumeRes[r]) continue;
                long uBest = bestRatioUseful[r];
                long iBest = bestRatioIn[r];
                for (int c = 0; c < numCands; c++) {
                    if (!candUsable[c]) continue;
                    long inAmt = candResFlat[c * numResources + r];
                    if (!productAtMost(totalRemDemand - candUseful[c], iBest, remStock[r] - inAmt, uBest)) {
                        candUsable[c] = false;
                    }
                }
            }

            // Step 3: MRV selection among remaining demanded items (with immediate 0-candidate fail-first).
            int bestD = -1;
            int bestCnt = Integer.MAX_VALUE;
            int soleCandForBest = -1;
            long soleOutForBest = 0L;

            for (int d = 0; d < numDemands; d++) {
                if (remDemand[d] <= 0L) {
                    demAdmissibleCount[d] = 0;
                    continue;
                }
                int[] cs = demCands[d];
                long[] outs = demCandOut[d];
                int cnt = 0;
                int lastC = -1;
                long lastOut = 0L;
                for (int i = 0; i < cs.length; i++) {
                    int c = cs[i];
                    if (candUsable[c]) {
                        cnt++;
                        lastC = c;
                        lastOut = outs[i];
                    }
                }
                demAdmissibleCount[d] = cnt;
                if (cnt == 0) return null; // Fail-first: impossible to satisfy d.
                if (cnt < bestCnt || (cnt == bestCnt && remDemand[d] > remDemand[bestD])) {
                    bestCnt = cnt;
                    bestD = d;
                    soleCandForBest = lastC;
                    soleOutForBest = lastOut;
                }
            }
            if (bestD < 0) return null;

            // Step 4: Forced unit propagation when MRV == 1.
            if (bestCnt == 1) {
                long k = Sat.ceilDiv(remDemand[bestD], soleOutForBest);
                if (k > maxFirable(soleCandForBest)) return null;
                return tryBranch(soleCandForBest, k, depth);
            }

            // Step 5: Collect and order admissible candidates for bestD (useful desc, LCV score asc, cost asc).
            int[] cs = demCands[bestD];
            long[] outs = demCandOut[bestD];
            int[] branchCands = new int[bestCnt];
            long[] branchOuts = new long[bestCnt];
            long[] branchUseful = new long[bestCnt];
            long[] branchLcv = new long[bestCnt];
            int bw = 0;
            for (int i = 0; i < cs.length; i++) {
                int c = cs[i];
                if (!candUsable[c]) continue;
                branchCands[bw] = c;
                branchOuts[bw] = outs[i];
                branchUseful[bw] = candUseful[c];
                long lcv = 0L;
                int[] dIdx = candDemIdx[c];
                for (int j = 0; j < dIdx.length; j++) {
                    int other = dIdx[j];
                    if (other != bestD && remDemand[other] > 0L) {
                        lcv += demAdmissibleCount[other];
                    }
                }
                branchLcv[bw] = lcv;
                bw++;
            }
            sortBranchCandidates(branchCands, branchOuts, branchUseful, branchLcv, candCost);

            // Exact disjoint partition: branch j fires branchCands[j] >= 1 while banning branchCands[0..j-1].
            int bannedCount = 0;
            try {
                for (int j = 0; j < bestCnt; j++) {
                    int c = branchCands[j];
                    long k = (j == bestCnt - 1) ? Sat.ceilDiv(remDemand[bestD], branchOuts[j]) : 1L;
                    if (k <= maxFirable(c)) {
                        CraftPlan<K> found = tryBranch(c, k, depth);
                        if (found != null) return found;
                        if (stopped) return null;
                    }
                    if (j < bestCnt - 1) {
                        banned[c] = true;
                        bannedCount = j + 1;
                    }
                }
                return null;
            } finally {
                for (int j = 0; j < bannedCount; j++) {
                    banned[branchCands[j]] = false;
                }
            }
        }

        private CraftPlan<K> tryBranch(int c, long k, int depth) {
            int[] rIdx = candResIdx[c];
            long[] rAmt = candResAmt[c];
            for (int i = 0; i < rIdx.length; i++) {
                remStock[rIdx[i]] -= rAmt[i] * k;
            }
            int[] dIdx = candDemIdx[c];
            long[] dAmt = candDemAmt[c];
            long[] savedDem = new long[dIdx.length];
            long prevTotal = totalRemDemand;
            for (int i = 0; i < dIdx.length; i++) {
                int d = dIdx[i];
                long old = remDemand[d];
                savedDem[i] = old;
                if (old > 0L) {
                    long prod = k > old / dAmt[i] ? old : dAmt[i] * k;
                    remDemand[d] = old - prod;
                    totalRemDemand -= prod;
                }
            }
            counts[c] += k;
            try {
                return dfs(depth + 1);
            } finally {
                counts[c] -= k;
                totalRemDemand = prevTotal;
                for (int i = 0; i < dIdx.length; i++) {
                    remDemand[dIdx[i]] = savedDem[i];
                }
                for (int i = 0; i < rIdx.length; i++) {
                    remStock[rIdx[i]] += rAmt[i] * k;
                }
            }
        }

        private long maxFirable(int c) {
            int[] rIdx = candResIdx[c];
            long[] rAmt = candResAmt[c];
            long max = Long.MAX_VALUE;
            for (int i = 0; i < rIdx.length; i++) {
                long cap = remStock[rIdx[i]] / rAmt[i];
                if (cap < max) max = cap;
            }
            return max;
        }

        private CraftPlan<K> verifySolution() {
            // Reconstruct firings emitting EXACTLY ONE CraftPattern view per physical recipe.
            var headroom = new HashMap<K, BigInteger>();
            headroom.put(target, BigInteger.valueOf(amount));
            for (var e : rootInputNeed.entrySet()) {
                headroom.merge(e.getKey(), BigInteger.valueOf(e.getValue()), BigInteger::add);
            }
            var selected = new ArrayList<Integer>();
            for (int c = 0; c < numCands; c++) {
                long times = counts[c];
                if (times <= 0L) continue;
                if (times >= Sat.SAT) return null;
                selected.add(c);
                PhysicalCandidate<K> cand = candidates.get(c);
                BigInteger bigTimes = BigInteger.valueOf(times);
                for (var e : cand.inputs.entrySet()) {
                    headroom.merge(e.getKey(), BigInteger.valueOf(e.getValue()).multiply(bigTimes), BigInteger::add);
                }
            }
            // Deduct root's own minimum primary demand.
            BigInteger rootMinPrim = root.exactOutputAmount()
                    .multiply(BigInteger.valueOf(rootFirings - 1L)).add(BigInteger.ONE);
            BigInteger targetRoom = headroom.getOrDefault(target, BigInteger.ZERO).subtract(rootMinPrim);
            if (targetRoom.signum() < 0) return null;
            headroom.put(target, targetRoom);

            // Most constrained view lists pick first.
            selected.sort((a, b) -> Integer.compare(
                    candidates.get(a).views.size(), candidates.get(b).views.size()));

            int n = selected.size();
            @SuppressWarnings("unchecked")
            CraftPattern<K>[] assignedView = (CraftPattern<K>[]) new CraftPattern<?>[n];
            BigInteger[] assignedReq = new BigInteger[n];
            BigInteger[][] viewReqs = new BigInteger[n][];
            boolean allUnitReq = true;

            for (int i = 0; i < n; i++) {
                int c = selected.get(i);
                long times = counts[c];
                if (times > 1L) allUnitReq = false;
                PhysicalCandidate<K> cand = candidates.get(c);
                int vLen = cand.views.size();
                BigInteger[] reqs = new BigInteger[vLen];
                viewReqs[i] = reqs;
                BigInteger timesMinusOne = times == 1L ? BigInteger.ZERO : BigInteger.valueOf(times - 1L);

                CraftPattern<K> bestView = null;
                BigInteger bestReq = null;
                BigInteger bestRemaining = null;
                for (int vIdx = 0; vIdx < vLen; vIdx++) {
                    CraftPattern<K> view = cand.views.get(vIdx);
                    BigInteger req = times == 1L
                            ? BigInteger.ONE
                            : view.exactOutputAmount().multiply(timesMinusOne).add(BigInteger.ONE);
                    reqs[vIdx] = req;
                    BigInteger rem = headroom.getOrDefault(view.output(), BigInteger.ZERO).subtract(req);
                    if (rem.signum() >= 0 && (bestRemaining == null || rem.compareTo(bestRemaining) > 0)) {
                        bestView = view;
                        bestReq = req;
                        bestRemaining = rem;
                    }
                }
                if (bestView != null) {
                    headroom.put(bestView.output(), bestRemaining);
                    assignedView[i] = bestView;
                    assignedReq[i] = bestReq;
                    continue;
                }
                if (!reassignToPlace(i, selected, viewReqs, assignedView, assignedReq, headroom, allUnitReq)) {
                    if (budget.exhausted) stopped = true;
                    return null;
                }
            }

            var firings = new IdentityHashMap<CraftPattern<K>, Long>(n + 2);
            firings.put(root, rootFirings);
            for (int i = 0; i < n; i++) {
                firings.put(assignedView[i], counts[selected.get(i)]);
            }
            return certify(graph, target, amount, firings);
        }

        private boolean reassignToPlace(int idx, List<Integer> selected, BigInteger[][] viewReqs,
                CraftPattern<K>[] assignedView, BigInteger[] assignedReq,
                Map<K, BigInteger> headroom, boolean allUnitReq) {
            if (!budget.spendWork(1)) return false;
            int[] stepsLeft = { MAX_REASSIGN_STEPS };
            // Stage 1: Augmenting-path reassignment (exact O(E) when allUnitReq; fast single-eviction path otherwise).
            PhysicalCandidate<K> cand = candidates.get(selected.get(idx));
            BigInteger[] reqs = viewReqs[idx];
            boolean[] visitedRecipe = new boolean[idx];
            Set<K> visitedKey = allUnitReq ? new HashSet<>() : null;
            for (int vIdx = 0, vLen = cand.views.size(); vIdx < vLen; vIdx++) {
                if (!consumeReassignStep(stepsLeft)) return false;
                CraftPattern<K> view = cand.views.get(vIdx);
                K key = view.output();
                BigInteger req = reqs[vIdx];
                BigInteger avail = headroom.getOrDefault(key, BigInteger.ZERO);
                BigInteger deficit = req.subtract(avail);
                if (deficit.signum() <= 0) {
                    headroom.put(key, avail.subtract(req));
                    assignedView[idx] = view;
                    assignedReq[idx] = req;
                    return true;
                }
                if (!allUnitReq) Arrays.fill(visitedRecipe, false);
                if (tryAugmentOnKey(idx, key, deficit, selected, viewReqs, assignedView, assignedReq,
                        headroom, visitedRecipe, visitedKey, allUnitReq, stepsLeft)) {
                    BigInteger nowAvail = headroom.getOrDefault(key, BigInteger.ZERO);
                    headroom.put(key, nowAvail.subtract(req));
                    assignedView[idx] = view;
                    assignedReq[idx] = req;
                    return true;
                }
                if (budget.exhausted || stepsLeft[0] <= 0) return false;
            }
            // For unit headroom (times == 1 for all 0..idx), bipartite augmenting-path completeness
            // proves no valid assignment exists on 0..idx when Stage 1 fails.
            if (allUnitReq) return false;

            // Stage 2: General multi-firing bounded MRV backtracking over the conflicting connected component.
            return tryBacktrackComponent(idx, selected, viewReqs, assignedView, assignedReq, headroom, stepsLeft);
        }

        private boolean tryAugmentOnKey(int limit, K needKey, BigInteger deficit,
                List<Integer> selected, BigInteger[][] viewReqs,
                CraftPattern<K>[] assignedView, BigInteger[] assignedReq,
                Map<K, BigInteger> headroom, boolean[] visitedRecipe, Set<K> visitedKey,
                boolean allUnitReq, int[] stepsLeft) {
            if (visitedKey != null && !visitedKey.add(needKey)) return false;
            for (int j = 0; j < limit; j++) {
                if (visitedRecipe[j]) continue;
                CraftPattern<K> curView = assignedView[j];
                if (!needKey.equals(curView.output())) continue;
                BigInteger curReq = assignedReq[j];
                if (curReq.compareTo(deficit) < 0) continue;
                if (!consumeReassignStep(stepsLeft)) return false;
                visitedRecipe[j] = true;
                if (tryRelocateRecipe(j, limit, needKey, curReq, selected, viewReqs,
                        assignedView, assignedReq, headroom, visitedRecipe, visitedKey, allUnitReq, stepsLeft)) {
                    return true;
                }
                if (budget.exhausted || stepsLeft[0] <= 0) return false;
            }
            return false;
        }

        private boolean tryRelocateRecipe(int j, int limit, K oldKey, BigInteger oldReq,
                List<Integer> selected, BigInteger[][] viewReqs,
                CraftPattern<K>[] assignedView, BigInteger[] assignedReq,
                Map<K, BigInteger> headroom, boolean[] visitedRecipe, Set<K> visitedKey,
                boolean allUnitReq, int[] stepsLeft) {
            PhysicalCandidate<K> cand = candidates.get(selected.get(j));
            BigInteger[] reqs = viewReqs[j];
            for (int vIdx = 0, vLen = cand.views.size(); vIdx < vLen; vIdx++) {
                CraftPattern<K> altView = cand.views.get(vIdx);
                K altKey = altView.output();
                if (oldKey.equals(altKey)) continue;
                if (!consumeReassignStep(stepsLeft)) return false;
                BigInteger altReq = reqs[vIdx];
                BigInteger altAvail = headroom.getOrDefault(altKey, BigInteger.ZERO);
                BigInteger altDeficit = altReq.subtract(altAvail);
                if (altDeficit.signum() <= 0) {
                    headroom.put(altKey, altAvail.subtract(altReq));
                    headroom.put(oldKey, headroom.getOrDefault(oldKey, BigInteger.ZERO).add(oldReq));
                    assignedView[j] = altView;
                    assignedReq[j] = altReq;
                    return true;
                }
                if (tryAugmentOnKey(limit, altKey, altDeficit, selected, viewReqs,
                        assignedView, assignedReq, headroom, visitedRecipe, visitedKey, allUnitReq, stepsLeft)) {
                    BigInteger updatedAlt = headroom.getOrDefault(altKey, BigInteger.ZERO);
                    headroom.put(altKey, updatedAlt.subtract(altReq));
                    headroom.put(oldKey, headroom.getOrDefault(oldKey, BigInteger.ZERO).add(oldReq));
                    assignedView[j] = altView;
                    assignedReq[j] = altReq;
                    return true;
                }
                if (budget.exhausted || stepsLeft[0] <= 0) return false;
            }
            return false;
        }

        private boolean tryBacktrackComponent(int idx, List<Integer> selected, BigInteger[][] viewReqs,
                CraftPattern<K>[] assignedView, BigInteger[] assignedReq,
                Map<K, BigInteger> headroom, int[] stepsLeft) {
            // Extract only the connected component of recipes in 0..idx sharing candidate output keys with idx.
            boolean[] inComp = new boolean[idx + 1];
            var compRecipes = new ArrayList<Integer>();
            var compKeys = new HashSet<K>();
            var keyQueue = new ArrayList<K>();
            inComp[idx] = true;
            compRecipes.add(idx);
            for (CraftPattern<K> v : candidates.get(selected.get(idx)).views) {
                if (compKeys.add(v.output())) keyQueue.add(v.output());
            }
            for (int qHead = 0; qHead < keyQueue.size(); qHead++) {
                K key = keyQueue.get(qHead);
                for (int j = 0; j < idx; j++) {
                    if (inComp[j]) continue;
                    if (!consumeReassignStep(stepsLeft)) return false;
                    PhysicalCandidate<K> cand = candidates.get(selected.get(j));
                    boolean touches = false;
                    for (int vIdx = 0, vLen = cand.views.size(); vIdx < vLen; vIdx++) {
                        if (key.equals(cand.views.get(vIdx).output())) {
                            touches = true;
                            break;
                        }
                    }
                    if (!touches) continue;
                    inComp[j] = true;
                    compRecipes.add(j);
                    for (int vIdx = 0, vLen = cand.views.size(); vIdx < vLen; vIdx++) {
                        K out = cand.views.get(vIdx).output();
                        if (compKeys.add(out)) keyQueue.add(out);
                    }
                }
            }

            int m = compRecipes.size();
            int[] members = new int[m];
            @SuppressWarnings("unchecked")
            CraftPattern<K>[] savedView = (CraftPattern<K>[]) new CraftPattern<?>[m];
            BigInteger[] savedReq = new BigInteger[m];
            for (int t = 0; t < m; t++) {
                int r = compRecipes.get(t);
                members[t] = r;
                savedView[t] = assignedView[r];
                savedReq[t] = assignedReq[r];
                if (savedView[t] != null) {
                    K key = savedView[t].output();
                    headroom.put(key, headroom.getOrDefault(key, BigInteger.ZERO).add(savedReq[t]));
                    assignedView[r] = null;
                    assignedReq[r] = null;
                }
            }

            boolean[] placed = new boolean[m];
            boolean ok = backtrackPlace(0, m, members, placed, selected, viewReqs,
                    assignedView, assignedReq, headroom, stepsLeft);
            if (!ok) {
                // Restore prior assignments cleanly.
                for (int t = 0; t < m; t++) {
                    int r = members[t];
                    assignedView[r] = savedView[t];
                    assignedReq[r] = savedReq[t];
                    if (savedView[t] != null) {
                        K key = savedView[t].output();
                        headroom.put(key, headroom.getOrDefault(key, BigInteger.ZERO).subtract(savedReq[t]));
                    }
                }
            }
            return ok;
        }

        private boolean backtrackPlace(int placedCount, int m, int[] members, boolean[] placed,
                List<Integer> selected, BigInteger[][] viewReqs,
                CraftPattern<K>[] assignedView, BigInteger[] assignedReq,
                Map<K, BigInteger> headroom, int[] stepsLeft) {
            if (placedCount == m) return true;
            if (!consumeReassignStep(stepsLeft)) return false;

            // MRV: pick unplaced recipe with fewest feasible views; tie-break by largest minimum requirement.
            int bestT = -1;
            int bestFeasible = Integer.MAX_VALUE;
            BigInteger bestMinReq = null;
            for (int t = 0; t < m; t++) {
                if (placed[t]) continue;
                int r = members[t];
                PhysicalCandidate<K> cand = candidates.get(selected.get(r));
                BigInteger[] reqs = viewReqs[r];
                int feasible = 0;
                BigInteger minReq = null;
                for (int vIdx = 0, vLen = cand.views.size(); vIdx < vLen; vIdx++) {
                    BigInteger req = reqs[vIdx];
                    if (headroom.getOrDefault(cand.views.get(vIdx).output(), BigInteger.ZERO).compareTo(req) >= 0) {
                        feasible++;
                        if (minReq == null || req.compareTo(minReq) < 0) minReq = req;
                    }
                }
                if (feasible == 0) return false;
                if (feasible < bestFeasible
                        || (feasible == bestFeasible && minReq.compareTo(bestMinReq) > 0)) {
                    bestFeasible = feasible;
                    bestMinReq = minReq;
                    bestT = t;
                }
            }
            if (bestT < 0) return false;

            int r = members[bestT];
            PhysicalCandidate<K> cand = candidates.get(selected.get(r));
            BigInteger[] reqs = viewReqs[r];
            placed[bestT] = true;
            for (int vIdx = 0, vLen = cand.views.size(); vIdx < vLen; vIdx++) {
                CraftPattern<K> view = cand.views.get(vIdx);
                K key = view.output();
                BigInteger req = reqs[vIdx];
                BigInteger avail = headroom.getOrDefault(key, BigInteger.ZERO);
                if (avail.compareTo(req) < 0) continue;
                headroom.put(key, avail.subtract(req));
                assignedView[r] = view;
                assignedReq[r] = req;
                if (backtrackPlace(placedCount + 1, m, members, placed, selected, viewReqs,
                        assignedView, assignedReq, headroom, stepsLeft)) {
                    return true;
                }
                assignedView[r] = null;
                assignedReq[r] = null;
                headroom.put(key, avail);
                if (budget.exhausted || stepsLeft[0] <= 0) {
                    placed[bestT] = false;
                    return false;
                }
            }
            placed[bestT] = false;
            return false;
        }

        private boolean consumeReassignStep(int[] stepsLeft) {
            if (stepsLeft[0] <= 0) return false;
            stepsLeft[0]--;
            return budget.spendInnerOp();
        }

        private static void sortBranchCandidates(int[] cands, long[] outs, long[] useful,
                long[] lcv, int[] cost) {
            int n = cands.length;
            for (int i = 1; i < n; i++) {
                int c = cands[i];
                long o = outs[i];
                long u = useful[i];
                long l = lcv[i];
                int k = cost[c];
                int j = i - 1;
                while (j >= 0 && comesBefore(u, l, k, c, useful[j], lcv[j], cost[cands[j]], cands[j])) {
                    cands[j + 1] = cands[j];
                    outs[j + 1] = outs[j];
                    useful[j + 1] = useful[j];
                    lcv[j + 1] = lcv[j];
                    j--;
                }
                cands[j + 1] = c;
                outs[j + 1] = o;
                useful[j + 1] = u;
                lcv[j + 1] = l;
            }
        }

        private static boolean comesBefore(long u1, long l1, int cost1, int idx1,
                long u2, long l2, int cost2, int idx2) {
            if (u1 != u2) return u1 > u2;
            if (l1 != l2) return l1 < l2;
            if (cost1 != cost2) return cost1 < cost2;
            return idx1 < idx2;
        }

        private static int compareRatio(long num1, long den1, long num2, long den2) {
            if (num1 <= SAFE_PRODUCT_LIMIT && den2 <= SAFE_PRODUCT_LIMIT
                    && num2 <= SAFE_PRODUCT_LIMIT && den1 <= SAFE_PRODUCT_LIMIT) {
                return Long.compare(num1 * den2, num2 * den1);
            }
            return BigInteger.valueOf(num1).multiply(BigInteger.valueOf(den2))
                    .compareTo(BigInteger.valueOf(num2).multiply(BigInteger.valueOf(den1)));
        }

        private static boolean productAtMost(long a1, long b1, long a2, long b2) {
            if (a1 <= 0L) return true;
            if (a2 <= 0L || b2 <= 0L) return false;
            if (a1 <= SAFE_PRODUCT_LIMIT && b1 <= SAFE_PRODUCT_LIMIT
                    && a2 <= SAFE_PRODUCT_LIMIT && b2 <= SAFE_PRODUCT_LIMIT) {
                return a1 * b1 <= a2 * b2;
            }
            return BigInteger.valueOf(a1).multiply(BigInteger.valueOf(b1))
                    .compareTo(BigInteger.valueOf(a2).multiply(BigInteger.valueOf(b2))) <= 0;
        }
    }

    private static final class PhysicalKey<K> {
        private final Object sourceIdentity;
        private final int executionCost;
        private final Map<K, Long> inputs;
        private final Map<K, Long> outputs;
        private final int hash;

        PhysicalKey(Object sourceIdentity, int executionCost, Map<K, Long> inputs, Map<K, Long> outputs) {
            this.sourceIdentity = sourceIdentity;
            this.executionCost = executionCost;
            this.inputs = inputs;
            this.outputs = outputs;
            int h = System.identityHashCode(sourceIdentity);
            h = 31 * h + executionCost;
            h = 31 * h + inputs.hashCode();
            h = 31 * h + outputs.hashCode();
            this.hash = h;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof PhysicalKey<?> other)) return false;
            return sourceIdentity == other.sourceIdentity
                    && executionCost == other.executionCost
                    && inputs.equals(other.inputs)
                    && outputs.equals(other.outputs);
        }
    }

    private static final class PhysicalCandidate<K> {
        final int executionCost;
        final Map<K, Long> inputs;
        final Map<K, Long> outputs;
        final List<CraftPattern<K>> views = new ArrayList<>(4);

        PhysicalCandidate(int executionCost, Map<K, Long> inputs, Map<K, Long> outputs) {
            this.executionCost = executionCost;
            this.inputs = inputs;
            this.outputs = outputs;
        }

        void addView(CraftPattern<K> view) {
            for (int i = 0, n = views.size(); i < n; i++) {
                if (views.get(i) == view) return;
            }
            views.add(view);
        }
    }

    private static final class Budget {
        private final IntPredicate sharedWork;
        private final long deadlineNanos;
        private int localOpsRemaining = MAX_LOCAL_OPS;
        private int innerAccum;
        boolean exhausted;

        Budget(IntPredicate sharedWork, long nanos) {
            this.sharedWork = sharedWork;
            this.deadlineNanos = nanos == 0 ? 0 : System.nanoTime() + nanos;
        }

        private boolean expired() {
            return deadlineNanos != 0 && System.nanoTime() - deadlineNanos >= 0L;
        }

        boolean spendWork(int work) {
            PlanningCancellation.check();
            if (exhausted) return false;
            if (work > localOpsRemaining || expired()) {
                exhausted = true;
                return false;
            }
            if (!sharedWork.test(work)) {
                exhausted = true;
                return false;
            }
            localOpsRemaining -= work;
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
                PlanningCancellation.check();
                if (expired() || !sharedWork.test(1)) {
                    exhausted = true;
                    return false;
                }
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
            if (units > 0) {
                PlanningCancellation.check();
                if (expired() || !sharedWork.test(units)) {
                    exhausted = true;
                    return false;
                }
            }
            return true;
        }
    }
}
