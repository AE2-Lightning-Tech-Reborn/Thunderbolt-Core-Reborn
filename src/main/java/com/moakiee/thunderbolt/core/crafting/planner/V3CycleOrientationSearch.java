package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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

    private static final class Frame<K> {
        final K key;
        final List<K> children;
        int next;

        Frame(K key, List<K> children) {
            this.key = key;
            this.children = children;
        }
    }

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
        if (index.hasStatefulInputs) return new Result<>(null, false, 0);
        if (!budget.spend(entry.work())) return new Result<>(null, true, 0);

        int[] componentIds = index.cyclicComponentIds();
        boolean hasCycle = false;
        for (int component : componentIds) hasCycle |= component >= 0;
        if (!hasCycle) return new Result<>(null, false, 0);
        var roots = rankedRoots(graph, guidance, index, componentIds);
        if (roots.isEmpty()) return new Result<>(null, false, 0);
        var orientations = orientations(roots, Math.min(MAX_ORIENTATIONS, Math.max(1, orientationLimit)));
        CraftPlan<K> best = null;
        int tried = 0;
        for (List<K> priorityRoots : orientations) {
            PlanningCancellation.check();
            if (budget.remaining() <= 0) return new Result<>(best, true, tried);
            CraftGraph<K> oriented = orient(graph, target, priorityRoots, budget);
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
        var colors = new HashMap<K, Byte>();
        var selected = new LinkedHashMap<K, List<CraftPattern<K>>>();
        for (K root : priorityRoots) {
            if (!buildRoot(graph, root, colors, selected, budget)) return null;
        }
        if (!buildRoot(graph, target, colors, selected, budget)) return null;
        return graph.withPatterns(selected);
    }

    /** Iterative copy of the acyclic-view rule: reject a whole route when any input is a DFS back edge. */
    private static <K> boolean buildRoot(CraftGraph<K> graph, K root, Map<K, Byte> colors,
            Map<K, List<CraftPattern<K>>> selected, CraftPlannerV3.Budget budget) {
        if (colors.containsKey(root)) return true;
        colors.put(root, (byte) 1);
        var stack = new ArrayDeque<Frame<K>>();
        stack.push(frame(graph, root, colors, selected, budget));
        if (budget.refused) return false;
        while (!stack.isEmpty()) {
            PlanningCancellation.check();
            Frame<K> frame = stack.peek();
            if (frame.next >= frame.children.size()) {
                colors.put(frame.key, (byte) 2);
                stack.pop();
                continue;
            }
            K child = frame.children.get(frame.next++);
            if (!colors.containsKey(child)) {
                colors.put(child, (byte) 1);
                stack.push(frame(graph, child, colors, selected, budget));
                if (budget.refused) return false;
            }
        }
        return true;
    }

    private static <K> Frame<K> frame(CraftGraph<K> graph, K output, Map<K, Byte> colors,
            Map<K, List<CraftPattern<K>>> selected, CraftPlannerV3.Budget budget) {
        List<CraftPattern<K>> routes = graph.patternsFor(output);
        if (routes.isEmpty()) {
            selected.put(output, List.of());
            return new Frame<>(output, List.of());
        }
        var retained = new ArrayList<CraftPattern<K>>(routes.size());
        var children = new ArrayList<K>();
        var childSet = new LinkedHashSet<K>();
        for (CraftPattern<K> pattern : routes) {
            if (!budget.spend()) return new Frame<>(output, List.of());
            if (!pattern.executionSlots().isEmpty() || pattern.hasStatefulInputs()) {
                budget.refused = true;
                return new Frame<>(output, List.of());
            }
            boolean backEdge = false;
            for (CraftInput<K> input : pattern.inputs()) {
                if (!budget.spend()) return new Frame<>(output, List.of());
                if (colors.get(input.key()) != null && colors.get(input.key()) == 1) backEdge = true;
            }
            if (backEdge) continue;
            retained.add(pattern);
            for (CraftInput<K> input : pattern.inputs()) {
                K key = input.key();
                if (childSet.add(key)) children.add(key);
            }
        }
        selected.put(output, retained.isEmpty() ? List.of() : List.copyOf(retained));
        return new Frame<>(output, children.isEmpty() ? List.of() : List.copyOf(children));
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
