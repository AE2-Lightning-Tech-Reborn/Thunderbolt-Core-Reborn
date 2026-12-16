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
        var index = scan.index() != null ? scan.index() : PrimaryInputIndex.build(graph, target);
        if (index.hasStatefulInputs) return null;
        int n = index.keys.size();
        int[] incoming = new int[n], order = new int[n];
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
        for (int s = 0; s < index.inputCount; s++) incoming[index.inputKeys[s]]++;
        int tail = 0;
        for (int i = 0; i < n; i++) if (incoming[i] == 0) order[tail++] = i;
        for (int head = 0; head < tail; head++) {
            int key = order[head];
            for (int s = index.inputStarts[index.patternStarts[key]];
                    s < index.inputStarts[index.patternStarts[key + 1]]; s++) {
                int input = index.inputKeys[s];
                if (--incoming[input] == 0) order[tail++] = input;
            }
        }
        if (tail != n) return null;
        return new V3MaterialSearch<>(graph, target, index, patterns, order, stock);
    }

    Outcome<K> solve(long amount, Budget budget) {
        if (amount <= 0 || amount >= Sat.SAT) return new Outcome<>(null, Path.V2, Status.UNRESOLVED);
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
            certify(counts);
            if (found == null) incomplete = true;
            undo(mark);
        }

        void mix(int next, int p, int end, long need) {
            if (need <= 0) {
                advance(next);
                return;
            }
            if (p == end || budget.refused) return;
            long out = patterns.get(p).outputAmount();
            long upper = capacity(p, need);
            long rest = 0;
            for (int i = p + 1; i < end && rest < need; i++)
                rest = Sat.add(rest, Sat.mul(capacity(i, need), patterns.get(i).outputAmount()));
            long lower = rest >= need ? 0 : Sat.ceilDiv(need - rest, out);
            int mark = top;
            for (long times = upper; times >= lower && !budget.refused && found == null; times--) {
                if (!budget.spend()) break;
                if (times == 0 || apply(p, times)) mix(next, p + 1, end, need - times * out);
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
            return true;
        }

        void undo(int mark) {
            while (top > mark) {
                int p = trail[--top], start = index.inputStarts[p];
                var inputs = patterns.get(p).inputs();
                for (int i = 0; i < inputs.size(); i++)
                    balance[index.inputKeys[start + i]] += counts[p] * inputs.get(i).amount();
                counts[p] = 0;
            }
        }

        void certify(long[] vector) {
            var fired = new IdentityHashMap<CraftPattern<K>, Long>();
            for (int p = 0; p < vector.length; p++) {
                if (vector[p] > 0 && fired.merge(patterns.get(p), vector[p], Sat::add) >= Sat.SAT) return;
            }
            found = CraftPlannerV3.replay(graph, fired, target, amount);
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
