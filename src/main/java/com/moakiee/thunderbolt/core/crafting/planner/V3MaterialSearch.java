package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Path;
import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Status;

import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Budget;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * One acyclic material closure in consumer-before-producer order. Demand from every sibling,
 * including every duplicate slot, is accumulated before resolving the shared ingredient.
 * Unknowns are whole batches. No artificial stock, guessed cuts or per-item expansion.
 */
final class V3MaterialSearch<K> {
    static final int MAX_GRAPH_WORK = 4096;
    static final int MAX_COST_PATTERNS = 16;
    private static final int MAX_DECISION_DEPTH = 96;
    record Outcome<K>(CraftPlan<K> plan, Path path, Status status) {}

    private final CraftGraph<K> graph;
    private final K target;
    private final PrimaryInputIndex<K> index;
    private final List<CraftPattern<K>> patterns;
    private final int[] order;
    private final long[] availability;

    private V3MaterialSearch(CraftGraph<K> graph, K target, PrimaryInputIndex<K> index,
            List<CraftPattern<K>> patterns, int[] order, long[] availability) {
        this.graph = graph;
        this.target = target;
        this.index = index;
        this.patterns = patterns;
        this.order = order;
        this.availability = availability;
    }

    /** Admission is structural. An unsupported alternative must never be silently removed. */
    @SuppressWarnings("deprecation")
    static <K> V3MaterialSearch<K> compile(CraftGraph<K> graph, K target) {
        if (!graph.seedOnlyKeys().isEmpty()) return null;
        var scan = PrimaryInputIndex.scanReachable(graph, target, MAX_GRAPH_WORK);
        if (scan.work() > MAX_GRAPH_WORK) return null;
        return compileAdmitted(graph, target, scan.index());
    }

    @SuppressWarnings("deprecation")
    static <K> V3MaterialSearch<K> compileAdmitted(CraftGraph<K> graph, K target, PrimaryInputIndex<K> entry) {
        if (!graph.seedOnlyKeys().isEmpty() || graph.hasHostFeedbackSeeds()) return null;
        var index = entry != null ? entry : PrimaryInputIndex.build(graph, target);
        if (index.hasStatefulInputs) return null;
        int n = index.keys.size();
        long[] stock = new long[n];
        var patterns = new ArrayList<CraftPattern<K>>(index.patternCount);
        int decisions = 0;
        for (int key = 0; key < n; key++) {
            PlanningCancellation.check();
            K item = index.keys.get(key);
            stock[key] = graph.ordinaryStock(item);
            if (stock[key] >= Sat.SAT) return null;
            var routes = graph.patternsFor(item);
            if (routes.size() > 1) decisions += routes.size();
            for (var route : routes) {
                if (!route.executionSlots().isEmpty() || route.outputAmount() >= Sat.SAT) return null;
                for (var input : route.inputs()) {
                    if (!CraftPlannerV3.bounded(input.exactAmount(), input.amount())) return null;
                }
                for (var side : route.byproducts()) {
                    // Side outputs outside the entire primary closure cannot cover any demand.
                    if (index.keyId(side.key()) >= 0 || !CraftPlannerV3.bounded(side.exactAmount(), side.amount()))
                        return null;
                }
                patterns.add(route);
            }
        }
        if (decisions > MAX_DECISION_DEPTH) return null;
        int[] order = topologicalOrder(index);
        return order == null ? null : new V3MaterialSearch<>(graph, target, index, patterns, order, stock);
    }

    static int[] topologicalOrder(PrimaryInputIndex<?> index) {
        int n = index.keys.size();
        int[] incoming = new int[n], order = new int[n];
        for (int s = 0; s < index.inputCount; s++) incoming[index.inputKeys[s]]++;
        int tail = 0;
        for (int i = 0; i < n; i++) if (incoming[i] == 0) order[tail++] = i;
        for (int head = 0; head < tail; head++) {
            if ((head & 255) == 0) PlanningCancellation.check();
            int key = order[head];
            for (int s = index.inputStarts[index.patternStarts[key]];
                    s < index.inputStarts[index.patternStarts[key + 1]]; s++) {
                int input = index.inputKeys[s];
                if (--incoming[input] == 0) order[tail++] = input;
            }
        }
        return tail == n ? order : null;
    }

    Outcome<K> solve(long amount, Budget budget) {
        if (amount <= 0 || amount >= Sat.SAT) return new Outcome<>(null, Path.SKIPPED, Status.UNRESOLVED);
        PlanningCancellation.check();
        // Bound the full uncut closure, not a particular route or the missing-items preview.
        if (InfeasibilityCertificate.isDirectTargetPureRawInfeasible(graph, target, amount, index, null)
                || InfeasibilityCertificate.proveFarkasPotentialInfeasible(graph, target, amount, null, index, null))
            return new Outcome<>(null, Path.CAPACITY, Status.PROVEN_INFEASIBLE);
        var run = new Run(budget, amount);
        run.balance[0] -= amount;
        run.advance(0);
        if (run.found != null) return new Outcome<>(run.found, run.path, Status.FEASIBLE);
        if (run.incomplete || budget.refused) return new Outcome<>(null, Path.CUTOFF, Status.UNRESOLVED);
        return new Outcome<>(null, Path.INTEGER_SEARCH, Status.PROVEN_INFEASIBLE);
    }

    /** Reuse the rollback search with an execution ceiling. A cutoff keeps the last replayed mix. */
    record CostResult<K>(CraftPlan<K> plan, boolean completed) {}

    CostResult<K> reduceCost(long amount, CraftPlan<K> initial, Budget budget) {
        var cost = initial.executionCount();
        if (patterns.size() > MAX_COST_PATTERNS || cost.bitLength() > 31)
            return new CostResult<>(initial, false);
        var run = new Run(budget, amount);
        run.triedBalance = true;
        run.ceiling = cost.longValueExact();
        run.costOrder = costOrder();
        run.balance[0] -= amount;
        run.advance(0);
        return new CostResult<>(run.found == null ? initial : run.found, !run.incomplete && !budget.refused);
    }

    // Only the optimization pass reorders alternatives. The permutation stays within each
    // output group so counts and all input offsets still refer to the original pattern ids.
    private int[] costOrder() {
        int[] ids = new int[patterns.size()];
        for (int key : order) {
            int first = index.patternStarts[key], end = index.patternStarts[key + 1];
            for (int i = first; i < end; i++) {
                double unit = unitCost(i);
                int j = i;
                while (j > first && unitCost(ids[j - 1]) > unit) {
                    ids[j] = ids[j - 1];
                    j--;
                }
                ids[j] = i;
            }
        }
        return ids;
    }

    private double unitCost(int id) {
        var route = patterns.get(id);
        return (double) route.executionCost() / route.outputAmount();
    }

    /** All mutable inventory, counts and undo information belong to one amount probe. */
    private final class Run {
        private final Budget budget;
        private final long[] balance = availability.clone();
        private final long[] counts = new long[patterns.size()];
        private final int[] trail = new int[counts.length];
        private int top;
        private final long amount;
        private CraftPlan<K> found;
        private Path path = Path.INTEGER_SEARCH;
        // One oversized vector prevents a negative proof, but other mixes may still fit.
        private boolean incomplete;
        private boolean triedBalance;
        // Only the optional minimization pass has a nonnegative ceiling.
        private int[] costOrder;
        private long ceiling = -1;
        private long cost;

        Run(Budget budget, long amount) {
            this.budget = budget;
            this.amount = amount;
        }

        // A deterministic chain is iterative regardless of its depth. Only actual alternatives
        // require recursion. A negative balance at a raw leaf can never be repaired upstream.
        void advance(int position) {
            int mark = top;
            while (position < order.length) {
                int key = order[position++];
                long required = -balance[key];
                if (required <= 0) continue;
                int first = index.patternStarts[key], end = index.patternStarts[key + 1];
                if (first == end) { undo(mark); return; }
                if (end != first + 1) {
                    if (!triedBalance) {
                        triedBalance = true;
                        tryBalance(position - 1);
                        if (found != null) return;
                    }
                    mix(position, first, end, required);
                    undo(mark);
                    return;
                }
                if (!apply(first, Sat.ceilDiv(required, patterns.get(first).outputAmount()))) {
                    undo(mark);
                    return;
                }
            }
            if (!certify(counts)) incomplete = true;
            undo(mark);
        }

        void mix(int next, int p, int end, long need) {
            if (need <= 0) {
                advance(next);
                return;
            }
            if (p == end || budget.refused) return;
            if (ceiling >= 0) {
                // Even unlimited stock cannot beat the cheapest remaining cost per output.
                // Optimistic rounding only prunes the optional improvement search.
                boolean cheaper = false;
                for (int i = p; i < end; i++) {
                    var route = patterns.get(costOrder[i]);
                    long allowance = Sat.mul(ceiling - cost, route.outputAmount());
                    // Saturation can hide a strict inequality. Keep the branch in that case.
                    if (allowance == Sat.SAT || Sat.mul(need, route.executionCost()) < allowance) {
                        cheaper = true;
                        break;
                    }
                }
                if (!cheaper) return;
            }
            int id = costOrder == null ? p : costOrder[p];
            long out = patterns.get(id).outputAmount();
            long upper = capacity(id, need);
            long rest = 0;
            for (int i = p + 1; i < end && rest < need; i++) {
                int other = costOrder == null ? i : costOrder[i];
                rest = Sat.add(rest, Sat.mul(capacity(other, need), patterns.get(other).outputAmount()));
            }
            long lower = rest >= need ? 0 : Sat.ceilDiv(need - rest, out);
            int mark = top;
            for (long times = upper; times >= lower && !budget.refused && (ceiling >= 0 || found == null); times--) {
                if (!budget.spend()) break;
                if (times == 0 || apply(id, times)) mix(next, p + 1, end, need - times * out);
                undo(mark);
            }
        }

        long capacity(int p, long need) {
            var pattern = patterns.get(p);
            long cap = Sat.ceilDiv(need, pattern.outputAmount());
            int start = index.inputStarts[p];
            for (int i = 0; i < pattern.inputs().size(); i++) {
                int key = index.inputKeys[start + i];
                if (leaf(key)) cap = Math.min(cap, Math.max(0, balance[key]) / pattern.inputs().get(i).amount());
            }
            return cap;
        }

        boolean leaf(int key) {
            return index.patternStarts[key] == index.patternStarts[key + 1];
        }

        boolean apply(int p, long times) {
            if (!budget.spend()) return false;
            var route = patterns.get(p);
            if (ceiling >= 0 && Sat.mul(route.executionCost(), times) >= ceiling - cost) return false;
            if (Sat.mul(route.outputAmount(), times) >= Sat.SAT) { incomplete = true; return false; }
            int start = index.inputStarts[p];
            var inputs = route.inputs();
            int i = 0;
            for (; i < inputs.size(); i++) {
                int key = index.inputKeys[start + i];
                long use = Sat.mul(times, inputs.get(i).amount());
                if (use >= Sat.SAT || balance[key] - use <= -Sat.SAT) { incomplete = true; break; }
                if (leaf(key) && use > balance[key]) break;
                balance[key] -= use;
            }
            if (i < inputs.size()) {
                while (--i >= 0) balance[index.inputKeys[start + i]] += times * inputs.get(i).amount();
                return false;
            }
            trail[top++] = p;
            counts[p] = times;
            if (ceiling >= 0) cost += times * route.executionCost();
            return true;
        }

        void undo(int mark) {
            while (top > mark) {
                int p = trail[--top], start = index.inputStarts[p];
                var inputs = patterns.get(p).inputs();
                for (int i = 0; i < inputs.size(); i++)
                    balance[index.inputKeys[start + i]] += counts[p] * inputs.get(i).amount();
                if (ceiling >= 0) cost -= counts[p] * patterns.get(p).executionCost();
                counts[p] = 0;
            }
        }

        boolean certify(long[] vector) {
            var fired = new IdentityHashMap<CraftPattern<K>, Long>();
            for (int p = 0; p < vector.length; p++) {
                if (vector[p] > 0 && fired.merge(patterns.get(p), vector[p], Sat::add) >= Sat.SAT) return false;
            }
            var candidate = CraftPlannerV3.replay(graph, fired, target, amount);
            if (candidate != null) {
                found = candidate;
                if (ceiling >= 0) ceiling = candidate.executionCount().longValueExact();
            }
            return candidate != null;
        }

        void tryBalance(int position) {
            var vector = V3TightBalance.solve(index, patterns, order, position, balance);
            if (vector == null) return;
            for (int i = 0; i < top; i++) vector[trail[i]] = counts[trail[i]];
            certify(vector);
            if (found != null) path = Path.MATERIAL_BALANCE;
        }
    }
}
