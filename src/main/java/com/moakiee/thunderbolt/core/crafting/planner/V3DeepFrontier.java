package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.common.collect.Maps;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * Memoized multi-pass AND-OR DFS for deep wide hypergraphs where breadth-first
 * frontier expansion truncates before reaching stocked leaves. Candidates are
 * prioritized by stock readiness and narrowest unstocked dependency degree, with
 * live promotion of already-solved subtrees across passes. Monotonic rank
 * preservation keeps the selected subgraph strictly acyclic, and incremental
 * invalidation with soft shadow pricing recovers from shared-leaf overdraws.
 * Every returned plan is independently certified on the original graph.
 */
final class V3DeepFrontier<K> {
    private static final int MAX_DEPTH = 64;
    private static final int MAX_ELIGIBLE_CACHE = 96;
    private enum Tier { READY, ASSEMBLY, CONVERSION, JOINT, CONTESTED, SIDE_CONVERSION }

    private static final int TIERS = Tier.values().length;
    private static final int MAX_SIDES = 64;
    private static final int MAX_SORTED_INPUTS = 64;
    private static final int CANDIDATES_PER_WORK = 8;
    private static final int SLOTS_PER_WORK = 32;

    // The initial pass bounds each tier separately. If it ran out of
    // candidates, the caller may use leftover work to score a whole list.
    private enum Mode { SHORTLIST, FULL_LOTS, EXPANDED }
    private enum Expansion { DIRECT, QUANTITY, SECOND_CHOICE }
    // A feasibility search without an alternative owns the rest of its slice.
    enum Alternative { NONE, WIDEN, QUANTITY, INCUMBENT }

    record Attempt<K>(CraftPlan<K> plan, boolean truncated, boolean flexibleFinish, V3DeepFrontier<K> search) {
        CraftPlan<K> widen(CraftPlannerV3.Budget budget) {
            return search.catalog.widen(budget, Expansion.DIRECT, canResume() ? search.pricingProgress() : null);
        }

        CraftPlan<K> widenForQuantity(CraftPlannerV3.Budget budget) {
            return search.catalog.widen(budget, Expansion.QUANTITY, null);
        }

        boolean canResume() { return search.paused != null && search.budget.remaining() > 0; }

        CraftPlan<K> resume() { return canResume() ? search.run(Alternative.NONE) : null; }

        CraftPlan<K> improveCost() { return canResume() ? search.run(Alternative.INCUMBENT) : null; }
    }

    // Only complete, structural eligibility can cross passes. In particular,
    // failure at one lot size, a penalty and a back-edge all belong to one DFS.
    private static final class Catalog<K> {
        final CraftGraph<K> graph;
        final K target;
        final long amount;
        final Map<K, Eligible<K>> complete = new HashMap<>();

        Catalog(CraftGraph<K> graph, K target, long amount) {
            this.graph = graph;
            this.target = target;
            this.amount = amount;
        }

        CraftPlan<K> widen(CraftPlannerV3.Budget budget, Expansion expansion, V3FrontierPricing.Progress progress) {
            int available = budget.remaining();
            boolean priceUnion = expansion != Expansion.QUANTITY;
            var full = new V3DeepFrontier<>(this, budget, Mode.FULL_LOTS);
            full.secondChoice = expansion == Expansion.SECOND_CHOICE;
            var plan = full.run(Alternative.NONE);
            // Reprice a concrete conflict immediately. If no complete DAG
            // emerged, collect the mixed-lot subtrees before pricing the union.
            if (!budget.refused && (plan != null ? priceUnion : full.stockConflict))
                plan = full.reprice(plan, true, plan == null ? progress : null);
            if (plan != null || budget.refused || budget.remaining() == 0 || progress != null && progress.stalled())
                return plan;
            var expanded = new V3DeepFrontier<>(this, budget, Mode.EXPANDED);
            plan = expanded.run(Alternative.NONE);
            if (priceUnion && plan == null && !budget.refused) plan = expanded.reprice(null, true, null);
            // If both widths rejected exactly the same firings, change the first
            // genuine choice once. A fresh catalog isolates the alternate DAG.
            if (plan != null || progress == null || budget.refused || full.rejected == null
                    || expanded.rejected == null || !sameFirings(full.rejected, expanded.rejected)) return plan;
            int spent = available - budget.remaining();
            if (spent <= 0 || spent > budget.remaining()) return null;
            return new Catalog<>(graph, target, amount).widen(budget.slice(spent), Expansion.SECOND_CHOICE, null);
        }
    }

    private final Mode mode;
    private final int initialWork;
    private final Catalog<K> catalog;
    private final int width;
    private boolean truncated, flexibleFinish, stockConflict;
    private boolean secondChoice, relaxationWorsened;
    private Map<CraftPattern<K>, Long> rejected;
    private Allocation<K> paused;
    private int pausedRound;
    private int nextWidth;
    private final CraftGraph<K> graph;
    private final boolean hasTags;
    private final K target;
    private final long amount;
    private final CraftPlannerV3.Budget budget;
    private final SlotScan scan;

    private final HashSet<K> avoidLeaves = new HashSet<>();
    private final HashMap<K, Double> keyPenalty = new HashMap<>();
    private final HashMap<K, CraftPattern<K>> tagBestRoute = new HashMap<>();
    private final HashMap<K, Long> tagBestStock = new HashMap<>();
    private final HashMap<K, Eligible<K>> eligibleCache = new HashMap<>();

    private final HashMap<K, Integer> solvedRank = new HashMap<>();
    private final HashMap<K, CraftPattern<K>> chosen = new HashMap<>();
    private final HashSet<K> deadGlobal = new HashSet<>();
    private final HashSet<K> onStack = new HashSet<>();
    private final HashSet<K> failedPass = new HashSet<>();
    private final ArrayList<Scored<K>> scoredScratch = new ArrayList<>();

    private record Eligible<K>(List<CraftPattern<K>> routes, boolean truncated) {}
    private record Scored<K>(CraftPattern<K> route, Tier tier, double p1, double p2, double p3, int sequence) {}
    private record Ordered<K>(List<CraftPattern<K>> routes, boolean skippedTemp) {}
    private record Allocation<K>(CraftPlan<K> plan, List<K> overdrawn, HashMap<K, Long> demand,
            IdentityHashMap<CraftPattern<K>, Long> counts) {}

    private V3DeepFrontier(Catalog<K> catalog, CraftPlannerV3.Budget budget, Mode mode) {
        this.catalog = catalog;
        this.mode = mode;
        initialWork = budget.remaining();
        this.width = mode == Mode.SHORTLIST ? MAX_ELIGIBLE_CACHE : Math.max(MAX_ELIGIBLE_CACHE, budget.remaining());
        this.graph = catalog.graph;
        this.hasTags = graph.hasTagConversions();
        this.target = catalog.target;
        this.amount = catalog.amount;
        this.budget = budget;
        this.scan = new SlotScan(budget);
    }

    // Carry unused slots across short recipes. On early rejection only the current
    // block has been charged, even for a column with thousands of inputs.
    private static final class SlotScan {
        private final CraftPlannerV3.Budget budget;
        private int credit;

        SlotScan(CraftPlannerV3.Budget budget) {
            this.budget = budget;
        }

        boolean visit(int slot) {
            // The route visit covers its first input, including unary tag edges.
            if (slot == 0) return true;
            if ((slot & 255) == 0) PlanningCancellation.check();
            return charge(1);
        }

        boolean charge(int slots) {
            credit -= slots;
            if (credit >= 0) return true;
            int work = Java17Compat.ceilDiv(-credit, SLOTS_PER_WORK);
            credit = (int) (credit + (long) work * SLOTS_PER_WORK);
            return budget.spend(work);
        }
    }

    static <K> CraftPlan<K> tryPlan(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget) {
        PlanningCancellation.check();
        if (amount <= 0 || amount >= Sat.SAT || !V3LargeFrontier.admits(graph, target, amount)
                || budget.remaining() <= 0) return null;
        return shortlist(graph, target, amount, budget, Alternative.NONE).plan;
    }

    static <K> Attempt<K> shortlist(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget) {
        return shortlist(graph, target, amount, budget, Alternative.WIDEN);
    }

    // All callers have already admitted this target and quantity.
    static <K> Attempt<K> shortlist(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget,
            Alternative alternative) {
        var catalog = new Catalog<>(graph, target, amount);
        var search = new V3DeepFrontier<>(catalog, budget, Mode.SHORTLIST);
        var plan = search.run(alternative);
        return new Attempt<>(plan, search.truncated, search.flexibleFinish, search);
    }

    static <K> CraftPlan<K> widen(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget) {
        // A short pile blocks a proposed lot, even when it could pay for
        // a smaller one. Discard that pass's choices and negative cache
        // before considering mixed lots. Neither pass proves a shortage.
        return new Catalog<>(graph, target, amount).widen(budget, Expansion.DIRECT, null);
    }

    private V3FrontierPricing.Progress pricingProgress() {
        // A depleted intermediate can be made again. Leave all iterations
        // available for finding its supplier. For raw stock, use the smaller
        // of the observed cost per DFS round and cost per contested material.
        for (K key : paused.overdrawn) {
            PlanningCancellation.check();
            if (!graph.patternsFor(key).isEmpty()) return new V3FrontierPricing.Progress(budget.used, 0);
        }
        int work = budget.used / Math.max(paused.overdrawn.size(), pausedRound + 1);
        return new V3FrontierPricing.Progress(budget.used, Math.max(1, work));
    }

    private CraftPlan<K> run(Alternative alternative) {
        List<K> lastHardAvoided = null;
        HashMap<K, Double> lastShadow = null;
        Map<CraftPattern<K>, Long> prevCounts = null;
        boolean hardMode = true;
        int started = budget.used, previous = 0;
        // A paid plan already exists on a cost retry. A plateau may
        // consume up to the work that found it, including the wider pass.
        int reconsiderAt = alternative == Alternative.INCUMBENT ? initialWork - budget.remaining() : 0;
        int bestBill = Integer.MAX_VALUE, lastMove = started;
        double bestGap = Double.POSITIVE_INFINITY;
        for (int round = pausedRound; budget.remaining() > 0 && !budget.refused; round++) {
            PlanningCancellation.check();
            boolean solved = paused != null || findDag();
            if (budget.refused) return null;
            if (!solved) {
                if (lastHardAvoided != null && lastShadow != null) {
                    avoidLeaves.removeAll(lastHardAvoided);
                    lastHardAvoided = null;
                    hardMode = false;
                    deadGlobal.clear();
                    tagBestRoute.clear();
                    tagBestStock.clear();
                    applyShadowPenalties(lastShadow);
                    lastShadow = null;
                    continue;
                }
                return null;
            }
            var result = paused != null ? paused : allocateAndVerify();
            paused = null;
            if (result == null) return null;
            if (result.plan != null) return reprice(result.plan, false, null);
            int conflicts = result.overdrawn.size();
            if (conflicts == 0) return null;
            stockConflict = true;
            // Once all suppliers are visible, switching to another leaf
            // with the same deficit is a job for joint allocation.
            if (mode != Mode.SHORTLIST && round > 0 && conflicts >= previous) {
                rejected = result.counts;
                relaxationWorsened = !hardMode && conflicts > previous;
                return null;
            }
            // A first DAG supplies the cost per contested material. On a
            // plateau, count how many whole inventories the worst draw
            // needs. A tiny relative change that still requires the same
            // number of stocks should not restart the search window.
            if (round == 0 && alternative != Alternative.NONE) {
                reconsiderAt = Java17Compat.ceilDiv(budget.used - started, conflicts);
                started = budget.used;
            }
            if (reconsiderAt > 0) {
                double gap = worstShortage(result, alternative);
                if (conflicts < bestBill || conflicts == bestBill && gap < bestGap) {
                    bestGap = gap;
                    bestBill = conflicts;
                    lastMove = budget.used;
                }
                boolean stalled = budget.used - lastMove >= reconsiderAt;
                boolean worse = conflicts > previous && budget.used - started >= reconsiderAt;
                // A falling conflict count can be progress even while the
                // bill is still worse than an earlier local minimum.
                if (alternative == Alternative.WIDEN && truncated && conflicts >= previous && (worse || stalled)) {
                    // Hard exclusions and the rejected bill are sufficient
                    // to resume. A shadow-price relaxation is local to a pass.
                    if (hardMode) {
                        paused = result;
                        pausedRound = round;
                    }
                    return null;
                }
                if (stalled && (alternative == Alternative.QUANTITY || alternative == Alternative.INCUMBENT))
                    return null;
            }
            previous = conflicts;
            if (!hardMode && prevCounts != null && sameFirings(prevCounts, result.counts)) return null;
            prevCounts = result.counts;
            lastShadow = computeShadowPenalties(result.overdrawn, result.demand);
            if (lastShadow == null) return null;
            if (hardMode) {
                lastHardAvoided = result.overdrawn;
                avoidLeaves.addAll(result.overdrawn);
            } else {
                applyShadowPenalties(lastShadow);
            }
            tagBestRoute.clear();
            tagBestStock.clear();
            invalidateAncestors(result.overdrawn);
        }
        return null;
    }

    private double worstShortage(Allocation<K> allocation, Alternative alternative) {
        double gap = 0;
        for (K key : allocation.overdrawn) {
            long stock = graph.ordinaryStock(key);
            long demand = allocation.demand.get(key);
            // A fractional gain can still raise the quantity bound when a
            // smaller request is allowed to consume the same inventory.
            if (alternative == Alternative.QUANTITY) gap = Math.max(gap, (double) (demand - stock) / demand);
            else if (stock == 0) return Double.POSITIVE_INFINITY;
            else gap = Math.max(gap, Sat.ceilDiv(demand, stock));
        }
        return gap;
    }

    // IdentityHashMap.equals also compares boxed counts by identity.
    private static <K> boolean sameFirings(Map<CraftPattern<K>, Long> previous, Map<CraftPattern<K>, Long> current) {
        if (previous.size() != current.size()) return false;
        for (var entry : current.entrySet()) {
            PlanningCancellation.check();
            if (!entry.getValue().equals(previous.get(entry.getKey()))) return false;
        }
        return true;
    }

    private boolean findDag() {
        if (solvedRank.containsKey(target)) return true;
        // Start with a single scoring block. Double only when a visited
        // list had another candidate, never past the observed list width.
        for (int candLimit = CANDIDATES_PER_WORK; ; candLimit = (int) Math.min(nextWidth, 2L * candLimit)) {
            nextWidth = 0;
            while (!budget.refused && budget.remaining() > 0) {
                PlanningCancellation.check();
                failedPass.clear();
                onStack.clear();
                int before = solvedRank.size();
                int rank = dfs(target, amount, 0, candLimit);
                if (rank >= 0) return true;
                if (budget.refused || solvedRank.size() == before) break;
            }
            if (budget.refused) return false;
            nextWidth = Math.min(nextWidth, width);
            if (nextWidth <= candLimit) return solvedRank.containsKey(target);
        }
    }

    // Returns >= 0 (strict DAG rank) on success, -1 if exhaustively dead under current avoidLeaves,
    // or -2 if blocked by a cycle, depth cap, candidate cap, or budget cutoff.
    private int dfs(K key, long needHint, int depth, int candLimit) {
        Integer known = solvedRank.get(key);
        if (known != null) return known;
        if (deadGlobal.contains(key)) return -1;
        if (failedPass.contains(key) || onStack.contains(key) || depth >= MAX_DEPTH) return -2;

        boolean isTarget = key.equals(target);
        long req = Math.max(1L, needHint);
        long directStock = isTarget || avoidLeaves.contains(key) ? 0L : graph.ordinaryStock(key);
        if (!isTarget && !keyPenalty.containsKey(key) && directStock >= req) {
            solvedRank.put(key, 0);
            return 0;
        }
        if (graph.patternsFor(key).isEmpty()) {
            if (directStock > 0 && (mode != Mode.FULL_LOTS || directStock >= req)) {
                solvedRank.put(key, 0);
                return 0;
            }
            deadGlobal.add(key);
            return -1;
        }
        if (!isTarget && hasTags && !keyPenalty.containsKey(key)) {
            var tagRoute = bestStockedTag(key);
            if (budget.refused) return -2;
            if (tagRoute != null && tagBestStock.getOrDefault(key, 0L) >= req) {
                K mem = tagRoute.inputs().get(0).key();
                if (!onStack.contains(mem) && !keyPenalty.containsKey(mem)) {
                    // Direct demand may already require production of this stocked member.
                    Integer memberRank = solvedRank.putIfAbsent(mem, 0);
                    int rank = memberRank == null ? 1 : memberRank + 1;
                    chosen.put(key, tagRoute);
                    solvedRank.put(key, rank);
                    return rank;
                }
            }
        }

        if (!budget.spend()) return -2;
        var eligible = eligibleCache.get(key);
        if (eligible == null) {
            eligible = computeEligible(key);
            if (budget.refused || eligible == null) return -2;
        }
        onStack.add(key);
        var ordered = orderCandidates(key, req, candLimit, eligible);
        if (budget.refused || ordered == null) {
            onStack.remove(key);
            return -2;
        }
        int foundRank = tryCandidates(key, req, depth, candLimit, ordered);
        if (foundRank >= 0) {
            onStack.remove(key);
            return foundRank;
        }
        if (budget.refused) {
            onStack.remove(key);
            return -2;
        }
        // Fall back to partial or penalized direct stock only after crafting alternatives fail.
        if (directStock > 0 && (mode != Mode.FULL_LOTS || directStock >= req)) {
            onStack.remove(key);
            solvedRank.put(key, 0);
            return 0;
        }
        onStack.remove(key);
        if (foundRank == -1) {
            deadGlobal.add(key);
            return -1;
        }
        failedPass.add(key);
        return -2;
    }

    private int tryCandidates(K key, long req, int depth, int candLimit, Ordered<K> ordered) {
        boolean tempSkip = ordered.skippedTemp;
        var cands = ordered.routes;
        for (int ci = 0, lim = cands.size(); ci < lim; ci++) {
            PlanningCancellation.check();
            if (!budget.spend()) return -2;
            var p = cands.get(ci);
            var inputs = p.inputs();
            int inSize = inputs.size();
            // Resolve the scarcest ingredient first. A DFS may encounter
            // the same intermediate through a much smaller sibling demand.
            if (mode != Mode.SHORTLIST && inSize > 1 && inSize <= MAX_SORTED_INPUTS) {
                if (!scan.charge(inSize)) return -2;
                inputs = new ArrayList<>(inputs);
                inputs.sort(Comparator.<CraftInput<K>>comparingLong(i -> graph.ordinaryStock(i.key()) / i.amount())
                        .thenComparingInt(i -> graph.patternsFor(i.key()).size()));
            }
            long times = Sat.ceilDiv(req, p.outputAmount());
            int maxInRank = 0;
            boolean ok = true;
            for (int si = 0; si < inSize; si++) {
                if (!scan.visit(si)) return -2;
                var slot = inputs.get(si);
                K inKey = slot.key();
                if (onStack.contains(inKey) || failedPass.contains(inKey)) {
                    tempSkip = true;
                    ok = false;
                    break;
                }
                int r = dfs(inKey, Sat.mul(times, slot.amount()), depth + 1, candLimit);
                if (r < 0) {
                    if (r == -2) tempSkip = true;
                    ok = false;
                    break;
                }
                if (r > maxInRank) maxInRank = r;
            }
            if (ok) {
                int myRank = maxInRank + 1;
                chosen.put(key, p);
                solvedRank.put(key, myRank);
                return myRank;
            }
            if (budget.refused) return -2;
        }
        return tempSkip ? -2 : -1;
    }

    private long tagStockAvailable(K key) {
        Long cached = tagBestStock.get(key);
        if (cached != null) return cached;
        bestStockedTag(key);
        return tagBestStock.getOrDefault(key, 0L);
    }

    private CraftPattern<K> bestStockedTag(K key) {
        if (tagBestStock.containsKey(key)) return tagBestRoute.get(key);
        var routes = graph.patternsFor(key);
        int len = routes.size();
        if (len == 0 || routes.get(0).executionCost() != 0) {
            tagBestStock.put(key, 0L);
            return null;
        }
        if (!budget.spend(Java17Compat.ceilDiv(len, 4))) return null;
        CraftPattern<K> best = null;
        long bestStock = 0L;
        for (int i = 0; i < len; i++) {
            if ((i & 255) == 255) PlanningCancellation.check();
            var p = routes.get(i);
            if (p.executionCost() != 0 || p.outputAmount() != 1 || p.inputs().size() != 1
                    || !p.byproducts().isEmpty() || !V3StockSupport.ordinary(p)) continue;
            var slot = p.inputs().get(0);
            K mem = slot.key();
            if (mem.equals(key) || mem.equals(target) || avoidLeaves.contains(mem)) continue;
            long avail = graph.ordinaryStock(mem) / slot.amount();
            if (avail > bestStock) {
                bestStock = avail;
                best = p;
            }
        }
        tagBestStock.put(key, bestStock);
        if (best != null) tagBestRoute.put(key, best);
        return best;
    }

    private static <K> int compareScored(Scored<K> a, Scored<K> b) {
        int c = a.tier.compareTo(b.tier);
        if (c != 0) return c;
        c = Double.compare(a.p1, b.p1);
        if (c != 0) return c;
        c = Double.compare(a.p2, b.p2);
        if (c != 0) return c;
        c = Double.compare(a.p3, b.p3);
        return c != 0 ? c : Integer.compare(a.sequence, b.sequence);
    }

    @SuppressWarnings("deprecation")
    private Eligible<K> computeEligible(K key) {
        var all = graph.patternsFor(key);
        int allSize = all.size();
        boolean bucketed = allSize > width;
        if (!bucketed && mode != Mode.SHORTLIST) {
            var known = catalog.complete.get(key);
            if (known != null) {
                eligibleCache.put(key, known);
                return known;
            }
        }
        Comparator<Scored<K>> worstFirst = (a, b) -> compareScored(b, a);
        @SuppressWarnings("unchecked")
        PriorityQueue<Scored<K>>[] buckets = bucketed ? new PriorityQueue[TIERS] : null;
        // Do not materialize wide lists larger than a subsequent pass could
        // possibly use. The candidate ranking and replay remain separately charged.
        var flat = bucketed && allSize > budget.remaining() ? null
                : new ArrayList<CraftPattern<K>>(Math.min(MAX_ELIGIBLE_CACHE, allSize));
        boolean complete = flat != null;
        boolean truncated = false;
        int seq = 0;

        candidate: for (int pi = 0; pi < allSize; pi++) {
            if ((pi & 255) == 255) PlanningCancellation.check();
            if ((pi & 3) == 0 && !budget.spend()) return null;
            var p = all.get(pi);
            var inputs = p.inputs();
            int inSize = inputs.size();
            int bySize = p.byproducts().size();
            if (p.hasStatefulInputs() || p.hasUnboundedInputs() || !p.executionSlots().isEmpty()
                    || bySize > MAX_SIDES || p.outputAmount() >= Sat.SAT || !key.equals(p.output())) continue;
            if (p.executionCost() == 0 && inSize != 1) continue;
            // Final replay alone costs one unit per slot. Skip unaffordable columns
            // before scanning them, leaving the remaining work for other routes.
            if (1L + inSize + bySize > budget.remaining()) {
                complete = false;
                continue;
            }

            boolean flexible = key.equals(target) && inSize > 0;
            boolean allReady = true;
            double maxFrac = 0.0;
            int unstockedDeg = 0;
            for (int si = 0; si < inSize; si++) {
                if (!scan.visit(si)) return null;
                var slot = inputs.get(si);
                K inKey = slot.key();
                if (inKey.equals(key) || inKey.equals(target)) continue candidate;
                var inRoutes = graph.patternsFor(inKey);
                long direct = graph.ordinaryStock(inKey);
                if (inRoutes.isEmpty() && direct < slot.amount()) continue candidate;
                if (inRoutes.size() < 2) flexible = false;
                if (!bucketed) continue;
                boolean checkTag = hasTags && direct == 0
                        && !(inSize == 1 && bySize > 0) && inRoutes.size() <= 64
                        && !inRoutes.isEmpty() && inRoutes.get(0).executionCost() == 0;
                long avail = direct > 0 ? direct : checkTag ? tagStockAvailable(inKey) : 0L;
                if (budget.refused) return null;
                if (avail >= slot.amount()) {
                    double frac = (double) slot.amount() / avail;
                    if (frac > maxFrac) maxFrac = frac;
                } else {
                    allReady = false;
                    unstockedDeg += inRoutes.size();
                }
            }
            flexibleFinish |= flexible;
            if (flat != null) flat.add(p);
            if (!bucketed) continue;
            var item = scoreEligible(p, inSize, bySize, allReady, maxFrac, unstockedDeg, seq++);
            if (offerBucket(buckets, item, worstFirst)) truncated = true;
        }

        List<CraftPattern<K>> routes;
        if (bucketed) {
            routes = new ArrayList<>(MAX_ELIGIBLE_CACHE);
            for (var q : buckets) {
                if (q == null) continue;
                for (var s : q) routes.add(s.route);
            }
        } else {
            routes = flat;
        }
        this.truncated |= truncated;
        var result = new Eligible<K>(routes, truncated);
        if (complete && mode != Mode.EXPANDED)
            catalog.complete.put(key, bucketed ? new Eligible<>(flat, false) : result);
        eligibleCache.put(key, result);
        return result;
    }

    private Scored<K> scoreEligible(CraftPattern<K> p, int inSize, int bySize,
            boolean allReady, double maxFrac, int unstockedDeg, int seq) {
        double unitExec = (double) p.executionCost() / Math.max(1L, p.outputAmount());
        if (p.executionCost() == 0) {
            var slot = p.inputs().get(0);
            long stk = graph.ordinaryStock(slot.key());
            if (stk >= slot.amount()) {
                return new Scored<>(p, Tier.CONTESTED, -1.0, -(double) (stk / slot.amount()), 0.0, seq);
            }
            return new Scored<>(p, Tier.CONTESTED, 0.0, graph.patternsFor(slot.key()).size(), 0.0, seq);
        }
        if (allReady) {
            return new Scored<>(p, Tier.READY, maxFrac / Math.max(1L, p.outputAmount()), unitExec, bySize, seq);
        }
        if (inSize >= 2 && bySize == 0) {
            return new Scored<>(p, Tier.ASSEMBLY, inSize, unstockedDeg, unitExec, seq);
        }
        if (bySize == 0) {
            return new Scored<>(p, Tier.CONVERSION, unstockedDeg, unitExec, 0.0, seq);
        }
        if (inSize >= 2) {
            return new Scored<>(p, Tier.JOINT, bySize, unstockedDeg, inSize, seq);
        }
        return new Scored<>(p, Tier.SIDE_CONVERSION, bySize, unstockedDeg, unitExec, seq);
    }

    private static <K> boolean offerBucket(PriorityQueue<Scored<K>>[] buckets, Scored<K> item,
            Comparator<Scored<K>> worstFirst) {
        int bucket = item.tier.ordinal();
        var q = buckets[bucket];
        // Divide the per-key cache evenly across distinct route classes.
        int cap = MAX_ELIGIBLE_CACHE / TIERS;
        if (q == null) {
            q = new PriorityQueue<>(cap, worstFirst);
            buckets[bucket] = q;
        }
        if (q.size() == cap) {
            if (compareScored(item, q.element()) >= 0) return true;
            q.remove();
            q.add(item);
            return true;
        }
        q.add(item);
        return false;
    }

    private Ordered<K> orderCandidates(K key, long needHint, int candLimit, Eligible<K> eligible) {
        var all = eligible.routes;
        int len = all.size();
        if (len == 0) return new Ordered<>(List.of(), eligible.truncated);
        if (len == 1) {
            var p = all.get(0);
            var inputs = p.inputs();
            boolean skipped = eligible.truncated;
            for (int si = 0, inSize = inputs.size(); si < inSize; si++) {
                if (!scan.visit(si)) return null;
                var slot = inputs.get(si);
                K inKey = slot.key();
                if (onStack.contains(inKey) || failedPass.contains(inKey)) {
                    return new Ordered<>(List.of(), true);
                }
                if (deadGlobal.contains(inKey)) return new Ordered<>(List.of(), skipped);
                if (!solvedRank.containsKey(inKey) && graph.patternsFor(inKey).isEmpty()) {
                    long direct = avoidLeaves.contains(inKey) ? 0L : graph.ordinaryStock(inKey);
                    if (direct < slot.amount()) return new Ordered<>(List.of(), skipped);
                }
            }
            return new Ordered<>(all, skipped);
        }
        if (len > CANDIDATES_PER_WORK && !budget.spend(len / CANDIDATES_PER_WORK)) return null;

        boolean isTarget = key.equals(target);
        boolean skippedTemp = eligible.truncated;
        var scored = scoredScratch;
        scored.clear();
        int seq = 0;

        candidate: for (int pi = 0; pi < len; pi++) {
            if ((pi & 255) == 255) PlanningCancellation.check();
            var p = all.get(pi);
            var inputs = p.inputs();
            int inSize = inputs.size();
            int bySize = p.byproducts().size();

            boolean allReady = true;
            int solvedOrStocked = 0;
            double maxFrac = 0.0;
            double inPenalty = 0.0;
            int unstockedDeg = 0;

            for (int si = 0; si < inSize; si++) {
                if (!scan.visit(si)) return null;
                var slot = inputs.get(si);
                K inKey = slot.key();
                if (onStack.contains(inKey) || failedPass.contains(inKey)) {
                    skippedTemp = true;
                    continue candidate;
                }
                if (deadGlobal.contains(inKey)) continue candidate;
                Double pen = keyPenalty.get(inKey);
                if (pen != null) inPenalty += pen * slot.amount();
                Integer rank = solvedRank.get(inKey);
                if (rank != null && (mode == Mode.SHORTLIST || rank > 0 || graph.ordinaryStock(inKey)
                        >= Sat.mul(Sat.ceilDiv(needHint, p.outputAmount()), slot.amount()))) {
                    solvedOrStocked++;
                    continue;
                }
                var inRoutes = graph.patternsFor(inKey);
                long direct = avoidLeaves.contains(inKey) ? 0L : graph.ordinaryStock(inKey);
                if (inRoutes.isEmpty() && direct < slot.amount()) continue candidate;
                boolean checkTag = hasTags && direct == 0
                        && !(inSize == 1 && bySize > 0) && inRoutes.size() <= 64
                        && !inRoutes.isEmpty() && inRoutes.get(0).executionCost() == 0;
                long avail = direct > 0 ? direct : checkTag ? tagStockAvailable(inKey) : 0L;
                if (budget.refused) return null;
                if (avail >= slot.amount()) {
                    solvedOrStocked++;
                    double frac = (double) slot.amount() / avail;
                    if (frac > maxFrac) maxFrac = frac;
                } else {
                    allReady = false;
                    unstockedDeg += inRoutes.size();
                }
            }

            scored.add(classifyCandidate(p, isTarget, needHint, inSize, bySize,
                    allReady, solvedOrStocked, maxFrac, inPenalty, unstockedDeg, seq++));
        }

        scored.sort(V3DeepFrontier::compareScored);
        int keep = Math.min(candLimit, scored.size());
        if (secondChoice && keep > 1) {
            secondChoice = false;
            java.util.Collections.swap(scored, 0, 1);
        }
        if (scored.size() > candLimit) {
            skippedTemp = true;
            nextWidth = Math.max(nextWidth, scored.size());
        }
        var routes = new ArrayList<CraftPattern<K>>(keep);
        for (int i = 0; i < keep; i++) routes.add(scored.get(i).route);
        return new Ordered<>(routes, skippedTemp);
    }

    private Scored<K> classifyCandidate(CraftPattern<K> p, boolean isTarget, long needHint,
            int inSize, int bySize, boolean allReady, int solvedOrStocked,
            double maxFrac, double inPenalty, int unstockedDeg, int seq) {
        if (p.executionCost() == 0) {
            return classifyTagCandidate(p, needHint, inPenalty, seq);
        }
        long denom = isTarget ? Math.min(needHint, p.outputAmount()) : p.outputAmount();
        double unitExec = (double) p.executionCost() / Math.max(1L, denom);
        if (allReady && inPenalty == 0.0) {
            long batches = Sat.ceilDiv(needHint, p.outputAmount());
            var tier = (maxFrac == 0.0 || maxFrac * batches <= 1.0) ? Tier.READY : Tier.CONTESTED;
            return new Scored<>(p, tier, maxFrac / Math.max(1L, p.outputAmount()), unitExec, bySize, seq);
        }
        if (inPenalty > 0.0) {
            var tier = inSize == 1 && bySize > 0 ? Tier.SIDE_CONVERSION : Tier.CONTESTED;
            return new Scored<>(p, tier, inPenalty / Math.max(1L, p.outputAmount()), unstockedDeg, unitExec, seq);
        }
        if (inSize >= 2 && bySize == 0) {
            return new Scored<>(p, Tier.ASSEMBLY, -(double) solvedOrStocked / inSize, inSize, unstockedDeg, seq);
        }
        if (bySize == 0) {
            return new Scored<>(p, Tier.CONVERSION, unstockedDeg, unitExec, 0.0, seq);
        }
        if (inSize >= 2) {
            return new Scored<>(p, Tier.JOINT, bySize, -(double) solvedOrStocked / inSize, unstockedDeg, seq);
        }
        return new Scored<>(p, Tier.SIDE_CONVERSION, bySize, unstockedDeg, unitExec, seq);
    }

    private Scored<K> classifyTagCandidate(CraftPattern<K> p, long needHint, double inPenalty, int seq) {
        var slot = p.inputs().get(0);
        K mem = slot.key();
        long stk = avoidLeaves.contains(mem) ? 0L : graph.ordinaryStock(mem);
        if (stk >= slot.amount() && inPenalty == 0.0) {
            var tier = (stk / slot.amount()) >= needHint ? Tier.READY : Tier.CONTESTED;
            return new Scored<>(p, tier, -(double) (stk / slot.amount()), 0.0, 0.0, seq);
        }
        if (solvedRank.containsKey(mem) && inPenalty == 0.0) {
            return new Scored<>(p, Tier.READY, 0.0, solvedRank.get(mem), 0.0, seq);
        }
        if (inPenalty > 0.0) {
            return new Scored<>(p, Tier.CONTESTED, inPenalty, graph.patternsFor(mem).size(), 0.0, seq);
        }
        return new Scored<>(p, Tier.CONVERSION, graph.patternsFor(mem).size(), 0.0, 0.0, seq);
    }

    private Allocation<K> allocateAndVerify() {
        var reachable = new ArrayList<K>();
        var visited = new HashSet<K>();
        var queue = new ArrayDeque<K>();
        visited.add(target);
        queue.add(target);
        while (!queue.isEmpty()) {
            PlanningCancellation.check();
            K k = queue.remove();
            reachable.add(k);
            var p = chosen.get(k);
            if (p == null) continue;
            var inputs = p.inputs();
            if (!scan.charge(inputs.size())) return null;
            for (int i = 0, n = inputs.size(); i < n; i++) {
                if ((i & 255) == 255) PlanningCancellation.check();
                K inKey = inputs.get(i).key();
                if (visited.add(inKey)) queue.add(inKey);
            }
        }
        reachable.sort((a, b) -> Integer.compare(
                solvedRank.getOrDefault(b, 0), solvedRank.getOrDefault(a, 0)));

        var demand = Maps.<K, Long>newHashMapWithExpectedSize(reachable.size());
        var counts = new IdentityHashMap<CraftPattern<K>, Long>();
        var overdrawn = new ArrayList<K>();
        demand.put(target, amount);

        for (int i = 0, n = reachable.size(); i < n; i++) {
            if ((i & 255) == 255) PlanningCancellation.check();
            K k = reachable.get(i);
            long req = demand.getOrDefault(k, 0L);
            if (req <= 0) continue;
            long stk = graph.ordinaryStock(k);
            if (req <= stk) continue;
            var p = chosen.get(k);
            if (p == null) {
                overdrawn.add(k);
                continue;
            }
            long need = req - stk;
            long times = Sat.ceilDiv(need, p.outputAmount());
            if (counts.merge(p, times, Sat::add) >= Sat.SAT) return null;
            var inputs = p.inputs();
            if (!scan.charge(inputs.size())) return null;
            for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                if ((s & 255) == 255) PlanningCancellation.check();
                var slot = inputs.get(s);
                long add = Sat.mul(times, slot.amount());
                long next = Sat.add(demand.getOrDefault(slot.key(), 0L), add);
                if (next >= Sat.SAT) return null;
                demand.put(slot.key(), next);
            }
        }
        if (!overdrawn.isEmpty()) return new Allocation<>(null, overdrawn, demand, counts);
        var plan = V3SupplyPrices.replay(graph, counts, target, amount, budget);
        return plan == null ? null : new Allocation<>(plan, List.of(), demand, counts);
    }

    // Dijkstra on the union of solved subtrees and fully scanned alternatives.
    // The prices merely select a DAG. Exact allocation and replay are mandatory
    // even when that DAG replaces a failed attempt.
    private CraftPlan<K> reprice(CraftPlan<K> incumbent, boolean union, V3FrontierPricing.Progress progress) {
        if (budget.remaining() < 2_048 || solvedRank.size() < 2 && (!union || catalog.complete.size() < 2))
            return incumbent;
        int work = union && incumbent == null ? budget.remaining() : Math.min(16_384, budget.remaining() / 2);
        var optBudget = budget.slice(work);
        if (progress != null) progress.beforePricing(budget.used, budget.remaining());
        // If softening exclusions increased conflicts, price only the
        // current pass. The earlier routes remain in the resumable DFS.
        var alternatives = progress != null && relaxationWorsened ? eligibleCache : catalog.complete;
        var ig = buildImproveGraph(optBudget, union, alternatives);
        return ig == null ? incumbent : new V3FrontierPricing<>(ig, amount)
                .improve(graph, target, incumbent, union, optBudget, progress);
    }

    private V3FrontierPricing.Graph<K> buildImproveGraph(CraftPlannerV3.Budget optBudget, boolean union,
            Map<K, Eligible<K>> alternatives) {
        int entries = solvedRank.size() + (union ? alternatives.size() : 0);
        if (!optBudget.spend(Java17Compat.ceilDiv(entries, 8))) return null;
        var optScan = new SlotScan(optBudget);
        var keys = new ArrayList<K>(solvedRank.size());
        var keyIds = Maps.<K, Integer>newHashMapWithExpectedSize(solvedRank.size());
        for (K k : solvedRank.keySet()) {
            if ((keys.size() & 255) == 255) PlanningCancellation.check();
            keyIds.put(k, keys.size());
            keys.add(k);
        }
        if (union) {
            for (K key : alternatives.keySet()) {
                PlanningCancellation.check();
                if (keyIds.putIfAbsent(key, keys.size()) == null) keys.add(key);
            }
        }
        int rootId = keyIds.getOrDefault(target, -1);
        if (rootId < 0) return null;

        var pats = new ArrayList<CraftPattern<K>>(keys.size() * 4);
        var seenPats = new IdentityHashMap<CraftPattern<K>, Boolean>();
        long edges = 0;
        for (int ki = 0, n0 = keys.size(); ki < n0; ki++) {
            if ((ki & 63) == 63) PlanningCancellation.check();
            K k = keys.get(ki);
            var ch = chosen.get(k);
            if (ch != null && seenPats.put(ch, Boolean.TRUE) == null) {
                pats.add(ch);
                edges += ch.inputs().size();
            }
            var elig = union ? alternatives.getOrDefault(k, eligibleCache.get(k)) : eligibleCache.get(k);
            if (elig == null) continue;
            var routes = elig.routes;
            if (!optScan.charge(routes.size())) return null;
            for (int ri = 0, rLen = routes.size(); ri < rLen; ri++) {
                var p = routes.get(ri);
                if (seenPats.containsKey(p)) continue;
                var inputs = p.inputs();
                if (edges + inputs.size() > 8L * optBudget.remaining()) continue;
                boolean allIn = true;
                for (int si = 0, sLen = inputs.size(); si < sLen; si++) {
                    if (!optScan.visit(si)) return null;
                    K inKey = inputs.get(si).key();
                    if (!keyIds.containsKey(inKey)) {
                        if ((union || !avoidLeaves.contains(inKey)) && !inKey.equals(target)
                                && graph.ordinaryStock(inKey) >= inputs.get(si).amount()) {
                            keyIds.put(inKey, keys.size());
                            keys.add(inKey);
                        } else {
                            allIn = false;
                            break;
                        }
                    }
                }
                if (allIn) {
                    seenPats.put(p, Boolean.TRUE);
                    pats.add(p);
                    edges += inputs.size();
                }
            }
        }

        int n = keys.size();
        int m = pats.size();
        // Solved keys are already paid for. Bound both adjacency arrays before narrowing.
        long rows = n - solvedRank.size() + (long) m + edges;
        if (m <= chosen.size() || rows > 8L * optBudget.remaining()
                || !optBudget.spend(Java17Compat.ceilDiv((int) rows, 8))) return null;

        long[] stk = new long[n];
        for (int i = 0; i < n; i++) {
            if ((i & 255) == 255) PlanningCancellation.check();
            stk[i] = graph.ordinaryStock(keys.get(i));
        }

        int totalEdges = (int) edges;
        int[] patOut = new int[m];
        int[] inStart = new int[m + 1];
        int[] inKeyId = new int[totalEdges];
        long[] inAmt = new long[totalEdges];
        int[] head = new int[n + 1];
        int edge = 0;
        for (int p = 0; p < m; p++) {
            if ((p & 255) == 255) PlanningCancellation.check();
            var pat = pats.get(p);
            patOut[p] = keyIds.get(pat.output());
            inStart[p] = edge;
            var inputs = pat.inputs();
            for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                if ((edge & 255) == 255) PlanningCancellation.check();
                var slot = inputs.get(s);
                int ik = keyIds.get(slot.key());
                inKeyId[edge] = ik;
                inAmt[edge] = slot.amount();
                head[ik + 1]++;
                edge++;
            }
        }
        inStart[m] = edge;
        for (int k = 0; k < n; k++) head[k + 1] += head[k];
        int[] consumer = new int[head[n]];
        int[] fill = Arrays.copyOf(head, n);
        for (int p = 0; p < m; p++) {
            for (int e = inStart[p], eEnd = inStart[p + 1]; e < eEnd; e++) {
                if ((e & 255) == 255) PlanningCancellation.check();
                consumer[fill[inKeyId[e]]++] = p;
            }
        }
        return new V3FrontierPricing.Graph<>(rootId, stk, pats, patOut, inStart, inKeyId, inAmt, head, consumer);
    }

    private HashMap<K, Double> computeShadowPenalties(List<K> overdrawn, HashMap<K, Long> demand) {
        if (!budget.spend(Java17Compat.ceilDiv(chosen.size() + overdrawn.size(), 16))) return null;
        var shadow = new HashMap<K, Double>();
        for (int i = 0, n = overdrawn.size(); i < n; i++) {
            if ((i & 255) == 255) PlanningCancellation.check();
            K leaf = overdrawn.get(i);
            long stk = Math.max(1L, graph.ordinaryStock(leaf));
            double price = keyPenalty.getOrDefault(leaf, 1.0);
            shadow.put(leaf, V3SupplyPrices.raise(1, price, demand.get(leaf), stk, 0));
        }
        var active = new ArrayList<>(chosen.keySet());
        active.sort(Comparator.comparingInt(k -> solvedRank.getOrDefault(k, 0)));
        for (int i = 0, n = active.size(); i < n; i++) {
            if ((i & 255) == 255) PlanningCancellation.check();
            K k = active.get(i);
            var p = chosen.get(k);
            if (p == null) continue;
            double sum = 0.0;
            var inputs = p.inputs();
            if (!scan.charge(inputs.size())) return null;
            for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                if ((s & 255) == 255) PlanningCancellation.check();
                var slot = inputs.get(s);
                Double child = shadow.get(slot.key());
                if (child != null) sum += child * slot.amount();
            }
            if (sum > 0.0) shadow.put(k, Math.min(Sat.SAT, sum / p.outputAmount()));
        }
        return shadow;
    }

    private void applyShadowPenalties(HashMap<K, Double> shadow) {
        for (var entry : shadow.entrySet()) {
            K k = entry.getKey();
            double next = Math.min(Sat.SAT, keyPenalty.getOrDefault(k, 0.0) + entry.getValue());
            keyPenalty.put(k, next);
        }
    }

    private void invalidateAncestors(List<K> seeds) {
        var dependents = Maps.<K, List<K>>newHashMapWithExpectedSize(chosen.size());
        for (var entry : chosen.entrySet()) {
            K parent = entry.getKey();
            var inputs = entry.getValue().inputs();
            if (!scan.charge(inputs.size())) return;
            for (int i = 0, n = inputs.size(); i < n; i++) {
                if ((i & 255) == 255) PlanningCancellation.check();
                dependents.computeIfAbsent(inputs.get(i).key(), ignored -> new ArrayList<>()).add(parent);
            }
        }
        var queue = new ArrayDeque<K>();
        var invalidated = new HashSet<K>();
        for (int i = 0, n = seeds.size(); i < n; i++) {
            K s = seeds.get(i);
            if (invalidated.add(s)) queue.add(s);
        }
        while (!queue.isEmpty()) {
            PlanningCancellation.check();
            K k = queue.remove();
            solvedRank.remove(k);
            chosen.remove(k);
            var parents = dependents.get(k);
            if (parents == null) continue;
            for (int i = 0, n = parents.size(); i < n; i++) {
                if ((i & 255) == 255) PlanningCancellation.check();
                K p = parents.get(i);
                if (invalidated.add(p)) queue.add(p);
            }
        }
    }
}
