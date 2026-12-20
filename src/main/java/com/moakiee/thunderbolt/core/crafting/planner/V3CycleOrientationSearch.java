package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * V3-owned bounded search over DFS cycle cuts. Each cut produces a primary-input DAG which is
 * solved by V3's route and integer-material modules, then replayed against the uncut graph.
 */
final class V3CycleOrientationSearch {
    static final int MAX_GRAPH_WORK = 65_536;
    private static final int MAX_ORIENTATIONS = 16;
    private static final int MATERIAL_GRAPH_WORK = 4_096;
    private static final int MATERIAL_PATTERN_CHOICES = 512;

    record Result<K>(CraftPlan<K> plan, boolean cutoff, int orientations) {}

    private record Root<K>(K key, int component, long missing, long usedStock, long stock, int distance,
            int stableOrder) {}

    private V3CycleOrientationSearch() {}

    static <K> Result<K> search(CraftGraph<K> graph, K target, long amount, CraftPlan<K> guidance,
            CraftPlannerV3.Budget budget, int orientationLimit) {
        if (amount <= 0 || amount >= Sat.SAT || graph.hasHostFeedbackSeeds() || !graph.seedOnlyKeys().isEmpty())
            return new Result<>(null, false, 0);
        var entry = PrimaryInputIndex.scanReachable(graph, target, MAX_GRAPH_WORK);
        if (entry.work() > MAX_GRAPH_WORK) return new Result<>(null, false, 0);
        PrimaryInputIndex<K> index = entry.index() != null
                ? entry.index()
                : PrimaryInputIndex.build(graph, target);
        return searchAdmitted(graph, target, amount, guidance, budget, orientationLimit, index, entry.work());
    }

    // The caller already scanned this exact graph or a stock overlay of it.
    // Keep the same admission charge as the stand-alone path.
    static <K> Result<K> searchAdmitted(CraftGraph<K> graph, K target, long amount, CraftPlan<K> guidance,
            CraftPlannerV3.Budget budget, int orientationLimit, PrimaryInputIndex<K> index, int work) {
        if (amount <= 0 || amount >= Sat.SAT || work > MAX_GRAPH_WORK || index.hasStatefulInputs
                || graph.hasHostFeedbackSeeds() || !graph.seedOnlyKeys().isEmpty()) return new Result<>(null, false, 0);
        if (!budget.spend(work)) return new Result<>(null, true, 0);

        int[] componentIds = index.cyclicComponentIds();
        boolean hasCycle = false;
        for (int component : componentIds) hasCycle |= component >= 0;
        if (!hasCycle) return new Result<>(null, false, 0);
        var roots = rankedRoots(graph, guidance, index, componentIds);
        if (roots.isEmpty()) return new Result<>(null, false, 0);
        var orientations = orientations(roots, Math.min(MAX_ORIENTATIONS, Math.max(1, orientationLimit)));
        CraftPlan<K> best = null;
        int tried = 0;
        var traversal = new Traversal<>(graph, index, budget);
        for (List<K> priorityRoots : orientations) {
            PlanningCancellation.check();
            if (budget.remaining() <= 0) return new Result<>(best, true, tried);
            CraftGraph<K> oriented = traversal.orient(priorityRoots);
            if (oriented == null) return new Result<>(best, budget.refused, tried);
            if (Boolean.getBoolean("thunderbolt.plannerV3.traceCycleSearch"))
                System.err.println("V3 cycle orientation roots=" + priorityRoots);
            tried++;
            CraftPlan<K> candidate = solveOriented(graph, oriented, target, amount, budget);
            if (candidate != null && (best == null || FeasibleConsumptionOptimizer.improves(best, candidate)))
                best = candidate;
            if (budget.refused) return new Result<>(best, true, tried);
        }
        return new Result<>(best, false, tried);
    }

    private static <K> List<Root<K>> rankedRoots(CraftGraph<K> graph, CraftPlan<K> guidance,
            PrimaryInputIndex<K> index, int[] componentIds) {
        var roots = new ArrayList<Root<K>>();
        for (int id = 0; id < index.keys.size(); id++) {
            int component = componentIds[id];
            if (component < 0) continue;
            K key = index.keys.get(id);
            roots.add(new Root<>(key, component,
                    guidance == null ? 0L : guidance.missing().getOrDefault(key, 0L),
                    guidance == null ? 0L : guidance.usedStock().getOrDefault(key, 0L),
                    graph.stock(key), index.distances[id], id));
        }
        roots.sort((left, right) -> {
            int order = Long.compare(right.missing(), left.missing());
            if (order == 0) order = Long.compare(right.usedStock(), left.usedStock());
            if (order == 0) order = Long.compare(right.stock(), left.stock());
            if (order == 0) order = Integer.compare(right.distance(), left.distance());
            if (order == 0) order = Integer.compare(left.stableOrder(), right.stableOrder());
            return order;
        });
        return List.copyOf(roots);
    }

    private static <K> List<List<K>> orientations(List<Root<K>> roots, int limit) {
        var result = new ArrayList<List<K>>(limit);
        var seen = new HashSet<List<K>>();
        add(result, seen, List.of(), limit);

        var rootByComponent = new LinkedHashMap<Integer, K>();
        for (Root<K> root : roots) rootByComponent.putIfAbsent(root.component(), root.key());
        if (rootByComponent.size() > 1) add(result, seen, List.copyOf(rootByComponent.values()), limit);

        for (Root<K> root : roots) {
            if (result.size() >= limit) break;
            add(result, seen, List.of(root.key()), limit);
        }
        return List.copyOf(result);
    }

    private static <K> void add(List<List<K>> result, Set<List<K>> seen, List<K> roots, int limit) {
        List<K> stable = List.copyOf(roots);
        if (result.size() < limit && seen.add(stable)) result.add(stable);
    }

    static <K> CraftGraph<K> orient(CraftGraph<K> graph, K target, List<K> priorityRoots,
            CraftPlannerV3.Budget budget) {
        var entry = PrimaryInputIndex.scanReachable(graph, target, MAX_GRAPH_WORK);
        if (entry.work() > MAX_GRAPH_WORK) return null;
        var index = entry.index() == null ? PrimaryInputIndex.build(graph, target) : entry.index();
        return new Traversal<>(graph, index, budget).orient(priorityRoots);
    }

    /**
     * One DFS workspace per request. Each output key owns its original range of input slots,
     * so retained slots can be compacted there without changing any sibling's cursor.
     * Repeated children are skipped by color when popped, preserving first-visit order.
     */
    private static final class Traversal<K> {
        private final CraftGraph<K> graph;
        private final PrimaryInputIndex<K> index;
        private final CraftPlannerV3.Budget budget;
        private final byte[] color;
        private final int[] stack, children, cursor, end;
        private final Map<K, List<CraftPattern<K>>> selected;

        Traversal(CraftGraph<K> graph, PrimaryInputIndex<K> index, CraftPlannerV3.Budget budget) {
            this.graph = graph;
            this.index = index;
            this.budget = budget;
            int n = index.keys.size();
            color = new byte[n];
            stack = new int[n];
            cursor = new int[n];
            end = new int[n];
            children = new int[index.inputCount];
            selected = new LinkedHashMap(Math.max(16, (int) ((n) / 0.75f) + 1));
        }

        CraftGraph<K> orient(List<K> priorityRoots) {
            Arrays.fill(color, (byte) 0);
            selected.clear();
            for (K key : priorityRoots) {
                int root = index.keyId(key);
                if (root < 0 || !visit(root)) return null;
            }
            // The primary-input BFS always starts with the target at index zero.
            return visit(0) ? graph.withPatterns(selected) : null;
        }

        private boolean visit(int root) {
            if (color[root] != 0) return true;
            if (!open(root)) return false;
            int depth = 0;
            stack[depth++] = root;
            while (depth > 0) {
                PlanningCancellation.check();
                int node = stack[depth - 1];
                if (cursor[node] == end[node]) {
                    color[node] = 2;
                    depth--;
                } else {
                    int child = children[cursor[node]++];
                    if (color[child] != 0) continue;
                    if (!open(child)) return false;
                    stack[depth++] = child;
                }
            }
            return true;
        }

        private boolean open(int node) {
            color[node] = 1;
            K output = index.keys.get(node);
            var routes = graph.patternsFor(output);
            int first = index.patternStarts[node];
            int next = index.inputStarts[first];
            cursor[node] = next;
            List<CraftPattern<K>> retained = null;
            for (int i = 0; i < routes.size(); i++) {
                if (!budget.spend()) return false;
                var pattern = routes.get(i);
                if (!pattern.executionSlots().isEmpty() || pattern.hasStatefulInputs()) {
                    budget.refused = true;
                    return false;
                }
                boolean cut = false;
                int start = index.inputStarts[first + i], stop = index.inputStarts[first + i + 1];
                for (int slot = start; slot < stop; slot++) {
                    if ((slot & 1023) == 0) PlanningCancellation.check();
                    if (!budget.spend()) return false;
                    if (color[index.inputKeys[slot]] == 1) cut = true;
                }
                if (cut) {
                    // Drop the entire recipe on a back edge, including its other slots.
                    if (retained == null) retained = new ArrayList<>(routes.subList(0, i));
                } else {
                    if (retained != null) retained.add(pattern);
                    System.arraycopy(index.inputKeys, start, children, next, stop - start);
                    next += stop - start;
                }
            }
            end[node] = next;
            selected.put(output, retained == null ? routes : retained);
            return true;
        }
    }

    private static <K> CraftPlan<K> solveOriented(CraftGraph<K> original, CraftGraph<K> oriented,
            K target, long amount, CraftPlannerV3.Budget budget) {
        CraftPlan<K> best = null;
        var linear = V3OrientedDagPlanner.tryPlan(oriented, target, amount, budget);
        if (Boolean.getBoolean("thunderbolt.plannerV3.traceCycleSearch"))
            System.err.println("V3 cycle linear feasible=" + (linear != null && linear.feasible())
                    + " missing=" + (linear == null ? "null" : linear.missing())
                    + " firings=" + (linear == null ? 0 : linear.firings().size()));
        best = replay(original, target, amount, linear);
        if (budget.refused) return best;
        if (oriented.hasByproducts() && budget.remaining() > 0) {
            int routeLimit = Math.min(4_096, Math.max(1, budget.remaining() / 2));
            var route = V3RoutePolicy.tryPlan(oriented, target, amount, budget.slice(routeLimit));
            best = retainBetter(best, replay(original, target, amount, route));
        }
        if (budget.remaining() <= 0) return best;
        var scan = PrimaryInputIndex.scanReachable(oriented, target, MATERIAL_GRAPH_WORK);
        if (scan.index() == null || scan.work() > MATERIAL_GRAPH_WORK
                || scan.index().patternCount - scan.index().keys.size() > MATERIAL_PATTERN_CHOICES)
            return best;
        if (!budget.spend(scan.work())) return best;
        PrimaryInputIndex<K> orientedIndex = scan.index() != null
                ? scan.index()
                : PrimaryInputIndex.build(oriented, target);
        var material = V3MaterialSearch.compileAdmitted(oriented, target, orientedIndex);
        if (material == null) return best;
        var result = material.solve(amount, budget);
        CraftPlan<K> replayed = replay(original, target, amount, result.plan());
        if (replayed != null && (best == null || FeasibleConsumptionOptimizer.improves(best, replayed)))
            best = replayed;
        return best;
    }

    static <K> CraftPlan<K> retainBetter(CraftPlan<K> best, CraftPlan<K> candidate) {
        if (candidate != null && (best == null || FeasibleConsumptionOptimizer.improves(best, candidate)))
            return candidate;
        return best;
    }

    private static <K> CraftPlan<K> replay(CraftGraph<K> original, K target, long amount,
            CraftPlan<K> candidate) {
        if (candidate == null || !candidate.feasible() || !candidate.missing().isEmpty()) return null;
        CraftPlan<K> replayed = CraftPlannerV3.replay(original, candidate.firings(), target, amount);
        return replayed != null && replayed.feasible() && replayed.missing().isEmpty() ? replayed : null;
    }
}
