package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV2.MAX_CONVERSION_ORIENTATION_RETRIES;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Orders alternate cycle cuts from a failed replay. Candidate plans never share inventory. */
final class CycleOrientationFrontier<K> {
    private final CraftGraph<K> graph;
    private final K target;
    private final Map<K, Integer> objectiveDistances;
    private final CycleAnalysis<K> cycleAnalysis;
    private final boolean explicitCuts;
    private final Deque<List<K>> frontier = new ArrayDeque<>();
    private final Set<List<K>> seen = new HashSet<>();

    CycleOrientationFrontier(CraftGraph<K> graph, K target, Map<K, Integer> objectiveDistances,
            CycleAnalysis<K> cycleAnalysis, boolean explicitCuts) {
        this.graph = graph;
        this.target = target;
        this.objectiveDistances = objectiveDistances;
        this.cycleAnalysis = cycleAnalysis;
        this.explicitCuts = explicitCuts;
        seen.add(List.of());
    }

    int size() {
        return frontier.size();
    }

    List<K> removeFirst() {
        return frontier.removeFirst();
    }

    /** Retain the live cut order for ties. The prepared graph's immutable set may be unordered. */
    boolean expand(List<K> previous, CraftPlan<K> plan, PreparedGraph<K> prepared, Set<K> cutOutputs) {
        boolean combine = previous.isEmpty() && !explicitCuts;
        var roots = orientationRoots(plan, prepared, cutOutputs,
                combine ? Integer.MAX_VALUE : MAX_CONVERSION_ORIENTATION_RETRIES);
        boolean truncated = enqueueOrientations(previous, roots);
        if (combine) {
            // Both the singleton and combined retries can use this one deficit traversal.
            var combined = combinedOrientationRoots(roots);
            if (!combined.isEmpty() && seen.add(combined)) frontier.addFirst(combined);
        }
        return truncated;
    }

    /** One hint per affected conversion SCC, replayed together against the original stock. */
    private List<K> combinedOrientationRoots(List<K> roots) {
        var selected = new ArrayList<K>();
        var covered = new HashSet<K>();
        for (K root : roots) {
            if (covered.contains(root) || !cycleAnalysis.mayReorient(root)) continue;
            selected.add(root);
            covered.addAll(cycleAnalysis.membersOf(root));
        }
        // Tiny combinations already fit the existing search. A single additional candidate avoids
        // spending one whole-plan retry per independent component on larger graphs.
        return selected.size() >= 3 ? List.copyOf(selected) : List.of();
    }

    /** One extra candidate suffices to detect a cutoff when a combined retry is unnecessary. */
    private List<K> orientationRoots(CraftPlan<K> plan, PreparedGraph<K> preparedGraph,
            Set<K> cutOutputs, int rootLimit) {
        // The DFS cut position inside a cycle depends on sibling arrival order, so a bad cut can
        // surface its shortfall on ANOTHER member of the same cycle instead of on the recorded
        // cut output. Attribute missing at member granularity and try the most-starved
        // orientation first, so the bounded retries go to the cuts that actually hurt.
        List<Map.Entry<K, Long>> reorientCandidates = new ArrayList<>();
        Map<K, Long> causalMissing = new HashMap<>(plan.missing());
        // A cut may force an otherwise unnecessary raw route. Its deficit then lives outside the
        // SCC (D -> E), so retain the selected route's causal chain back to the cut output E.
        for (int i = preparedGraph.order.size() - 1; i >= 0; i--) {
            if ((i & 255) == 0) PlanningCancellation.check();
            K output = preparedGraph.order.get(i);
            long shortfall = causalMissing.getOrDefault(output, 0L);
            var routes = preparedGraph.patternsByOutput.getOrDefault(output, List.of());
            for (int p = 0; p < routes.size(); p++) {
                var pattern = routes.get(p);
                if (plan.firings().getOrDefault(pattern, 0L) <= 0L) continue;
                var inputs = pattern.inputs();
                for (int slot = 0; slot < inputs.size(); slot++) {
                    var input = inputs.get(slot);
                    shortfall = Sat.add(shortfall, causalMissing.getOrDefault(input.key(), 0L));
                }
            }
            if (shortfall > 0L) causalMissing.put(output, shortfall);
        }
        Map<K, Long> missingByCycleMember = new HashMap<>();
        for (K cutOutput : cutOutputs) {
            Long attributedMissing = missingByCycleMember.get(cutOutput);
            if (attributedMissing == null) {
                Set<K> members = cycleAnalysis.membersOf(cutOutput);
                attributedMissing = causalMissing.getOrDefault(cutOutput, 0L);
                for (K member : members) {
                    if (!member.equals(cutOutput)) {
                        attributedMissing = Sat.add(
                                attributedMissing, causalMissing.getOrDefault(member, 0L));
                    }
                }
                // Many cut recipes can share one complex SCC. Attribute its deficit once,
                // instead of rescanning every member for each cut (quadratic in SCC size).
                for (K member : members) missingByCycleMember.put(member, attributedMissing);
                missingByCycleMember.put(cutOutput, attributedMissing);
            }
            if (attributedMissing > 0) {
                reorientCandidates.add(Map.entry(cutOutput, attributedMissing));
            }
        }
        // A cut can force a competing acyclic recipe and move the entire deficit outside its SCC.
        // No selected-input attribution then reaches the cut, although repairing it frees that raw
        // route. Probe the structural cuts when this happens, under the same shared retry budget.
        if (reorientCandidates.isEmpty()) {
            for (K output : preparedGraph.order) {
                if (cutOutputs.contains(output)) reorientCandidates.add(Map.entry(output, 0L));
            }
        }
        reorientCandidates.sort((left, right) -> Long.compare(right.getValue(), left.getValue()));
        Set<K> orientationRoots = new LinkedHashSet<>();
        Set<K> affectedCycleMembers = new HashSet<>();
        for (Map.Entry<K, Long> candidate : reorientCandidates) {
            K cutOutput = candidate.getKey();
            if (!affectedCycleMembers.contains(cutOutput)) {
                affectedCycleMembers.addAll(cycleAnalysis.membersOf(cutOutput));
            }
        }

        if (!explicitCuts) {
            for (Map.Entry<K, Long> candidate : reorientCandidates) {
                if (orientationRoots.size() > rootLimit) break;
                if (cycleAnalysis.mayReorient(candidate.getKey())) orientationRoots.add(candidate.getKey());
            }
        }
        // A legacy DFS root cuts its descendants; an explicit cut removes incoming producers at
        // the root itself. Retain the former's input hints and the latter's stocked-boundary hints.
        List<K> stockedOrder = new ArrayList<>(preparedGraph.order);
        if (explicitCuts) stockedOrder.sort(java.util.Comparator.comparingInt(
                (K key) -> -objectiveDistances.getOrDefault(key, 0)));
        for (K stocked : stockedOrder) {
            if (orientationRoots.size() > rootLimit) break;
            if (!affectedCycleMembers.contains(stocked) || graph.stock(stocked) <= 0L) continue;
            if (explicitCuts) orientationRoots.add(stocked);
            else for (CraftPattern<K> pattern : graph.patternsFor(stocked)) {
                for (CraftInput<K> input : pattern.inputs()) {
                    if (orientationRoots.size() > rootLimit) break;
                    if (!input.returned() && input.remainder() == null
                            && cycleAnalysis.membersOf(stocked).contains(input.key())
                            && !input.key().equals(target)) orientationRoots.add(input.key());
                }
            }
        }
        if (explicitCuts) {
            for (Map.Entry<K, Long> candidate : reorientCandidates) {
                if (orientationRoots.size() > rootLimit) break;
                if (affectedCycleMembers.contains(candidate.getKey())) orientationRoots.add(candidate.getKey());
            }
        }
        // The useful cut need not already have stock: an acyclic external producer can supply it.
        for (K member : preparedGraph.order) {
            if (orientationRoots.size() > rootLimit) break;
            if (affectedCycleMembers.contains(member)) orientationRoots.add(member);
        }
        return List.copyOf(orientationRoots);
    }

    /**
     * Depth-first extensions preserve progress in other SCCs instead of restarting every cut alone.
     * Replacing a root in the same SCC is necessary: the first DFS root already fixes its direction.
     * The new root runs first because another component's DFS may also reach this upstream SCC.
     * Only direction hints are combined; shared raw stock, seeds and byproducts are validated anew.
     */
    private boolean enqueueOrientations(List<K> previous, List<K> roots) {
        int count = Math.min(roots.size(), MAX_CONVERSION_ORIENTATION_RETRIES);
        // DFS directions combine repaired components first. Explicit cut sets grow breadth-first,
        // so one bad singleton cannot spend every retry on its supersets before another is tested.
        for (int position = 0; position < count; position++) {
            PlanningCancellation.check();
            int i = explicitCuts ? position : count - 1 - position;
            K root = roots.get(i);
            if (explicitCuts && previous.contains(root)) continue;
            Set<K> members = cycleAnalysis.membersOf(root);
            List<K> combined = new ArrayList<>(previous.size() + 1);
            combined.add(root);
            for (K retained : previous) {
                if (!root.equals(retained) && (explicitCuts || !members.contains(retained))) {
                    combined.add(retained);
                }
            }
            List<K> orientation = explicitCuts ? cycleAnalysis.canonicalCuts(combined) : List.copyOf(combined);
            if (seen.add(orientation)) {
                if (explicitCuts) frontier.addLast(orientation);
                else frontier.addFirst(orientation);
            }
        }
        // The initial run plus at most 16 retries each enqueue at most 16 states. No full product
        // is materialized, even when many components or many roots in one component are eligible.
        return roots.size() > count;
    }
}
