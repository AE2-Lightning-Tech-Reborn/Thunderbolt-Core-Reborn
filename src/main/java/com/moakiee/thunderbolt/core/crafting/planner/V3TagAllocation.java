package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Path;
import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Status;

import com.moakiee.thunderbolt.core.crafting.planner.V3MaterialSearch.Outcome;

import java.util.Arrays;
import java.util.IdentityHashMap;

/**
 * A single assembly with interchangeable raw inputs. Each tag has a fixed bundle size,
 * but two tags can claim different numbers of items from the same stack. Move physical
 * items along alternating paths, preserving the whole bundles on every binding.
 */
final class V3TagAllocation<K> {
    private final PrimaryInputIndex<K> index;
    private final CraftPlannerV3.Budget budget;
    // Pattern zero is the assembly. All positive ids are original binding edges.
    private final int[] first, next, member, owner, previous, queue, order;
    private final long[] available, flow, size, quantum, capacity;
    private int tags;
    private boolean shortage;

    private V3TagAllocation(PrimaryInputIndex<K> index, CraftPlannerV3.Budget budget) {
        this.index = index;
        this.budget = budget;
        int n = index.keys.size();
        first = new int[n];
        next = new int[index.patternCount];
        member = new int[next.length];
        owner = new int[next.length];
        previous = new int[n];
        queue = new int[n];
        order = new int[n];
        available = new long[n];
        flow = new long[next.length];
        size = new long[n];
        quantum = new long[n];
        capacity = new long[n];
    }

    @SuppressWarnings("deprecation")
    static <K> Outcome<K> tryPlan(CraftGraph<K> graph, K target, long amount, PrimaryInputIndex<K> index,
            CraftPlannerV3.Budget budget) {
        if (index == null || index.patternStarts[1] != 1 || index.patternCount < 2 || index.hasStatefulInputs
                || graph.hasHostFeedbackSeeds() || !graph.seedOnlyKeys().isEmpty()
                || amount <= 0 || amount >= Sat.SAT || !target.equals(index.keys.getFirst())) return null;
        var assembly = graph.patternsFor(target).getFirst();
        if (!assembly.executionSlots().isEmpty() || !assembly.byproducts().isEmpty()
                || assembly.executionCost() == 0 || assembly.outputAmount() >= Sat.SAT) return null;
        long needed = amount - graph.ordinaryStock(target);
        if (needed <= 0) return null;
        int work = index.patternCount + index.keys.size() + index.inputCount;
        if (work > V3MaterialSearch.MAX_GRAPH_WORK || !budget.spend(work)) return null;
        var allocation = new V3TagAllocation<>(index, budget);
        long times = Sat.ceilDiv(needed, assembly.outputAmount());
        if (!allocation.prepare(graph, assembly, times)) return null;
        if (!allocation.assign()) return allocation.shortage
                ? new Outcome<>(null, Path.CAPACITY, Status.PROVEN_INFEASIBLE) : null;
        if (!budget.spend(work)) return null;
        var counts = new IdentityHashMap<CraftPattern<K>, Long>();
        counts.put(assembly, times);
        for (int p = 1; p < index.patternCount; p++) {
            if (allocation.flow[p] == 0) continue;
            int tag = allocation.owner[p];
            var route = graph.patternsFor(index.keys.get(tag)).get(p - index.patternStarts[tag]);
            counts.merge(route, allocation.flow[p] / allocation.size[tag], Sat::add);
        }
        var plan = CraftPlannerV3.replay(graph, counts, target, amount);
        return plan == null ? null : new Outcome<>(plan, Path.TAG_REPAIR, Status.FEASIBLE);
    }

    // An allocation for a larger amount may not run in the CPU's input order. It
    // still gives a concrete upper limit on every binding for a smaller probe.
    // Restrict the sort in trim to small groups and charge it to the same slice.
    static <K> CraftPlan<K> reduce(CraftGraph<K> graph, K target, long amount, CraftPlan<K> larger,
            int work, CraftPlannerV3.Budget budget) {
        if (larger.firings().isEmpty() || !budget.spend(3 * work)) return null;
        for (var route : larger.firings().keySet()) {
            if (!route.executionSlots().isEmpty() || route.hasStatefulInputs()
                    || !route.byproducts().isEmpty()) return null;
            int choices = graph.patternsFor(route.output()).size();
            if (choices > 1 && (choices > 128 || !budget.spend(choices))) return null;
        }
        var counts = OrdinaryBatchOptimizer.trim(larger.firings(), larger.usedStock(), target, amount, graph);
        return counts == null ? null : CraftPlannerV3.replay(graph, counts, target, amount);
    }

    private boolean prepare(CraftGraph<K> graph, CraftPattern<K> assembly, long times) {
        for (int k = 1; k < first.length; k++) {
            available[k] = graph.ordinaryStock(index.keys.get(k));
            if (available[k] >= Sat.SAT) return false;
        }
        int i = 0;
        for (var input : assembly.inputs()) {
            int key = index.inputKeys[i++];
            long required = Sat.mul(times, input.amount());
            if (key == 0 || required >= Sat.SAT || !CraftPlannerV3.bounded(input.exactAmount(), input.amount())
                    || (available[key] -= required) <= -Sat.SAT) return false;
        }
        // A direct physical slot is mandatory even if the same key belongs to a tag.
        // Check all reachable producers before allowing a negative conclusion.
        for (int k = 1; k < first.length; k++) {
            int p = index.patternStarts[k];
            if (p == index.patternStarts[k + 1]) {
                if (available[k] < 0) shortage = true;
                continue;
            }
            for (var route : graph.patternsFor(index.keys.get(k))) {
                if (route.executionCost() != 0) return false;
                int raw = index.inputKeys[index.inputStarts[p]];
                if (index.patternStarts[raw] != index.patternStarts[raw + 1]) return false;
                long q = route.inputs().getFirst().amount();
                if (q >= Sat.SAT || size[k] != 0 && size[k] != q) return false;
                size[k] = q;
                owner[p] = k;
                member[p] = raw;
                next[p] = first[raw];
                first[raw] = p++;
            }
            if (available[k] >= 0) continue;
            int j = tags++;
            while (j > 0 && comesFirst(k, order[j - 1])) {
                if (!budget.spend()) return false;
                order[j] = order[j - 1];
                j--;
            }
            order[j] = k;
        }
        return true;
    }

    private boolean comesFirst(int a, int b) {
        return size[a] != size[b] ? size[a] > size[b] : choices(a) < choices(b);
    }

    private int choices(int key) {
        return index.patternStarts[key + 1] - index.patternStarts[key];
    }

    private boolean assign() {
        if (shortage) return false;
        for (int j = 0; j < tags; j++) {
            int tag = order[j];
            long demand = Sat.mul(-available[tag], size[tag]);
            if (demand >= Sat.SAT) return false;
            for (int p = index.patternStarts[tag]; p < index.patternStarts[tag + 1] && demand > 0; p++) {
                int raw = member[p];
                long take = Math.min(demand, available[raw] / size[tag] * size[tag]);
                flow[p] += take;
                available[raw] -= take;
                demand -= take;
            }
            while (demand > 0) {
                long moved = augment(tag, demand);
                if (moved == 0) return false;
                demand -= moved;
            }
        }
        return true;
    }

    private long augment(int tag, long need) {
        if (!budget.spend(first.length)) return 0;
        Arrays.fill(previous, 0);
        previous[tag] = -1;
        capacity[tag] = Sat.SAT;
        quantum[tag] = size[tag];
        queue[0] = tag;
        int tail = 1;
        for (int h = 0; h < tail; h++) {
            int k = queue[h];
            if (size[k] > 0) {
                if (!budget.spend(choices(k))) return 0;
                for (int p = index.patternStarts[k]; p < index.patternStarts[k + 1]; p++) {
                    int raw = member[p];
                    if (previous[raw] != 0) continue;
                    previous[raw] = p;
                    long step = quantum[k];
                    long room = Math.min(capacity[k], available[raw]);
                    if (room >= step) {
                        return transfer(raw, Math.min(room / step, Sat.ceilDiv(need, step)) * step, need);
                    }
                    queue[tail++] = raw;
                    capacity[raw] = capacity[k];
                    quantum[raw] = step;
                }
            } else {
                for (int p = first[k]; p != 0; p = next[p]) {
                    if (!budget.spend()) return 0;
                    int old = owner[p];
                    if (previous[old] != 0 || flow[p] == 0) continue;
                    long step = Math.max(quantum[k], size[old]);
                    if (step % Math.min(quantum[k], size[old]) != 0 || step > flow[p] || step > capacity[k]) continue;
                    previous[old] = p;
                    queue[tail++] = old;
                    quantum[old] = step;
                    capacity[old] = Math.min(capacity[k], flow[p]);
                }
            }
        }
        shortage = insufficient(need, tail);
        return 0;
    }

    private long transfer(int raw, long take, long need) {
        available[raw] -= take;
        while (true) {
            int in = previous[raw];
            int out = previous[owner[in]];
            // A pair can move to another stack to free just one single. The other
            // item remains available to subsequent slots on the original stack.
            if (out < 0 && take > need) {
                available[raw] += take - need;
                take = need;
            }
            flow[in] += take;
            if (out < 0) return take;
            flow[out] -= take;
            raw = member[out];
        }
    }

    // A failed transfer alone proves nothing. For the reached tags check the union
    // of ALL their members. Their own bindings cancel from both sides. Even freeing
    // every outside binding must leave enough physical items to fill the deficit.
    private boolean insufficient(long need, int tail) {
        if (!budget.spend(tail + next.length)) return false;
        for (int i = 0; i < tail; i++) {
            int raw = queue[i];
            if (size[raw] != 0) continue;
            long spare = available[raw];
            for (int p = first[raw]; p != 0; p = next[p]) {
                if (previous[owner[p]] == 0) spare += flow[p];
            }
            if (spare >= need) return false;
            need -= spare;
        }
        return true;
    }
}
