package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Path;
import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Status;

import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Budget;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * One acyclic material closure in consumer-before-producer order. Demand from every sibling,
 * including every duplicate slot, is accumulated before resolving the shared ingredient.
 * Unknowns are whole batches. No artificial stock, guessed cuts or per-item expansion.
 */
final class V3MaterialSearch<K> {
    static final int MAX_GRAPH_WORK = 4096;
    static final int MAX_COST_PATTERNS = 512;
    private static final int MAX_DECISION_DEPTH = 512;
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
        // Count alternatives before allocating a search model or traversing individual slots.
        if (index.patternCount - n > MAX_DECISION_DEPTH) return null;
        int decisions = 0;
        for (int i = 0; i < n; i++) {
            int count = index.patternStarts[i + 1] - index.patternStarts[i];
            if (count > 1 && (decisions += count) > MAX_DECISION_DEPTH) return null;
        }
        long[] stock = new long[n];
        var patterns = new ArrayList<CraftPattern<K>>(index.patternCount);
        for (int key = 0; key < n; key++) {
            PlanningCancellation.check();
            K item = index.keys.get(key);
            stock[key] = graph.ordinaryStock(item);
            if (stock[key] >= Sat.SAT) return null;
            var routes = graph.patternsFor(item);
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

        int[] order = topologicalOrder(index);
        return order == null ? null : new V3MaterialSearch<>(graph, target, index, patterns, order, stock);
    }

    /** The graph differs only in its positive ordinary stock overlay. */
    V3MaterialSearch<K> withSupply(CraftGraph<K> supplied, Map<K, Long> extra) {
        long[] stock = availability.clone();
        for (var key : extra.keySet()) {
            int id = index.keyId(key);
            if (id < 0) continue;
            stock[id] = supplied.ordinaryStock(key);
            if (stock[id] >= Sat.SAT) return null;
        }
        return new V3MaterialSearch<>(supplied, target, index, patterns, order, stock);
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

    /** Rank full batches by unit cost, then price the last partial batch at its actual size. */
    Outcome<K> priceBatches(long amount, Budget budget) {
        int work = index.keys.size() + index.patternCount + index.inputCount;
        if (!budget.spend(3 * work)) return null;
        double[] unit = new double[order.length];
        double[] cost = new double[patterns.size()];
        for (int i = order.length - 1; i >= 0; i--) {
            PlanningCancellation.check();
            int key = order[i];
            int first = index.patternStarts[key], end = index.patternStarts[key + 1];
            if (first == end) {
                unit[key] = availability[key] > 0 ? 0 : MAX_GRAPH_WORK;
                continue;
            }
            unit[key] = Double.POSITIVE_INFINITY;
            for (int p = first; p < end; p++) {
                var route = patterns.get(p);
                double price = route.executionCost();
                int slot = index.inputStarts[p];
                for (var input : route.inputs()) price += unit[index.inputKeys[slot++]] * input.amount();
                cost[p] = price;
                unit[key] = Math.min(unit[key], price / route.outputAmount());
            }
        }
        var plan = pricedPlan(amount, cost, false);
        if (plan == null) return null;
        if (plan.feasible()) return new Outcome<>(plan, Path.PRICED, Status.FEASIBLE);
        if (budget.spend(work) && InfeasibilityCertificate.proveIndexedShortage(graph, target, amount, plan, index))
            return new Outcome<>(plan, Path.CAPACITY, Status.PROVEN_INFEASIBLE);
        // A shared leaf can run out after several individually cheap choices. Try the
        // narrower input sets first, leaving those shared materials for fixed consumers.
        if (!budget.spend(2 * work)) return null;
        plan = pricedPlan(amount, cost, true);
        return plan != null && plan.feasible() ? new Outcome<>(plan, Path.PRICED, Status.FEASIBLE) : null;
    }

    private CraftPlan<K> pricedPlan(long amount, double[] cost, boolean narrow) {
        long[] need = new long[order.length];
        need[0] = amount;
        var counts = new IdentityHashMap<CraftPattern<K>, Long>();
        for (int key : order) {
            PlanningCancellation.check();
            long remaining = need[key] - availability[key];
            int first = index.patternStarts[key], end = index.patternStarts[key + 1];
            if (remaining <= 0 || first == end) continue;
            if (need[key] >= Sat.SAT) return null;
            for (int pass = 0; remaining > 0; pass++) {
                int chosen = first;
                double best = Double.POSITIVE_INFINITY;
                for (int p = first; p < end; p++) {
                    var route = patterns.get(p);
                    double score = pass == 0 && !narrow ? cost[p] / route.outputAmount()
                            : cost[p] * Sat.ceilDiv(remaining, route.outputAmount());
                    int width = narrow ? Integer.compare(route.inputs().size(), patterns.get(chosen).inputs().size()) : 0;
                    if (width < 0 || width == 0 && score < best) {
                        best = score;
                        chosen = p;
                    }
                }
                var route = patterns.get(chosen);
                long times = pass == 0 && !narrow ? remaining / route.outputAmount()
                        : Sat.ceilDiv(remaining, route.outputAmount());
                if (times == 0) continue;
                counts.merge(route, times, Sat::add);
                remaining -= Sat.mul(times, route.outputAmount());
                int slot = index.inputStarts[chosen];
                for (var input : route.inputs()) {
                    int id = index.inputKeys[slot++];
                    need[id] = Sat.add(need[id], Sat.mul(input.amount(), times));
                }
            }
        }
        return CraftPlannerV3.replay(graph, counts, target, amount, true);
    }

    Outcome<K> bulk(long amount, Budget budget) {
        var minimum = V3BulkMix.solve(index, patterns, availability, amount, budget);
        if (minimum != null) {
            var replayed = replay(minimum.counts(), amount);
            if (replayed != null && replayed.executionCount().equals(BigInteger.valueOf(minimum.cost())))
                return new Outcome<>(replayed, minimum.optimal() ? Path.BULK : Path.BULK_CANDIDATE, Status.FEASIBLE);
        }
        return null;
    }

    Outcome<K> solve(long amount, Budget budget) {
        if (amount <= 0 || amount >= Sat.SAT) return new Outcome<>(null, Path.SKIPPED, Status.UNRESOLVED);
        PlanningCancellation.check();
        var bulk = bulk(amount, budget);
        if (bulk != null) return bulk;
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

    private CraftPlan<K> replay(long[] vector, long amount) {
        var fired = new IdentityHashMap<CraftPattern<K>, Long>();
        for (int p = 0; p < vector.length; p++) {
            if (vector[p] > 0 && fired.merge(patterns.get(p), vector[p], Sat::add) >= Sat.SAT) return null;
        }
        return CraftPlannerV3.replay(graph, fired, target, amount);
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
        private long[] leafAmounts;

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
                    long[] reserved = null;
                    if (!triedBalance) {
                        triedBalance = true;
                        tryBalance(position - 1);
                        if (found != null) return;
                        if (position > 1) reserved = forcedLeafDemand(position);
                    }
                    mix(position, first, end, required, reserved);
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

        // At the first choice only, reserve raw materials owed by unfinished siblings.
        // No admitted side output can cover them. Stop propagation at alternatives
        // and share intermediate stock before rounding the combined deficit to batches.
        // The reservation expires when advance() starts processing the siblings.
        private long[] forcedLeafDemand(int next) {
            long[] forced = null;
            for (int i = next; i < order.length; i++) {
                int key = order[i], p = index.patternStarts[key];
                if (index.patternStarts[key + 1] != p + 1) continue;
                long need = (forced == null ? 0 : forced[key]) - balance[key];
                if (need <= 0) continue;
                if (forced == null) forced = new long[balance.length];
                var pattern = patterns.get(p);
                // A saturated lower bound plus an existing deficit fits in long,
                // but may exceed SAT. Divide the bound before clamping products.
                long times = Math.ceilDiv(need, pattern.outputAmount());
                int start = index.inputStarts[p];
                for (int j = 0; j < pattern.inputs().size(); j++) {
                    int input = index.inputKeys[start + j];
                    forced[input] = Sat.add(forced[input], Sat.mul(times, pattern.inputs().get(j).amount()));
                }
            }
            return forced;
        }

        void mix(int next, int p, int end, long need, long[] reserved) {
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
            long upper = capacity(id, need, reserved);
            long rest = 0;
            for (int i = p + 1; i < end && rest < need; i++) {
                int other = costOrder == null ? i : costOrder[i];
                rest = Sat.add(rest, Sat.mul(capacity(other, need, reserved), patterns.get(other).outputAmount()));
            }
            long lower = rest >= need ? 0 : Sat.ceilDiv(need - rest, out);
            int mark = top;
            for (long times = upper; times >= lower && !budget.refused && (ceiling >= 0 || found == null); times--) {
                if (!budget.spend()) break;
                if (times == 0 || apply(id, times)) mix(next, p + 1, end, need - times * out, reserved);
                undo(mark);
            }
        }

        private long available(int key, long[] reserved) {
            return Math.max(0, balance[key] - (reserved == null ? 0 : reserved[key]));
        }

        long capacity(int p, long need, long[] reserved) {
            var pattern = patterns.get(p);
            long cap = Sat.ceilDiv(need, pattern.outputAmount());
            int start = index.inputStarts[p], end = index.inputStarts[p + 1];
            if (leafAmounts == null) {
                // Keep ordinary rows allocation-free. A bit collision only triggers exact grouping.
                long seen = 0;
                for (int i = start; i < end; i++) {
                    int key = index.inputKeys[i];
                    if (!leaf(key)) continue;
                    long bit = 1L << key;
                    if ((seen & bit) != 0) {
                        leafAmounts = groupLeafAmounts();
                        break;
                    }
                    seen |= bit;
                    cap = Math.min(cap, available(key, reserved) / pattern.inputs().get(i - start).amount());
                    if (cap == 0) return 0;
                }
                if (leafAmounts == null) return cap;
            }
            for (int i = start; i < end; i++) {
                if (leafAmounts[i] > 0)
                    cap = Math.min(cap, available(index.inputKeys[i], reserved) / leafAmounts[i]);
            }
            return cap;
        }

        // Each leaf's first slot stores its total batch cost. Admitted stock is below SAT,
        // so a saturated sum cannot afford a single batch. Always use the live branch balance.
        private long[] groupLeafAmounts() {
            long[] amounts = new long[index.inputCount];
            long[] totals = new long[balance.length];
            for (int p = 0; p < patterns.size(); p++) {
                int start = index.inputStarts[p], end = index.inputStarts[p + 1];
                var inputs = patterns.get(p).inputs();
                for (int i = start; i < end; i++) {
                    int key = index.inputKeys[i];
                    if (leaf(key)) totals[key] = Sat.add(totals[key], inputs.get(i - start).amount());
                }
                for (int i = start; i < end; i++) {
                    int key = index.inputKeys[i];
                    amounts[i] = totals[key];
                    totals[key] = 0;
                }
            }
            return amounts;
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
            var candidate = replay(vector, amount);
            if (candidate != null) {
                found = candidate;
                if (ceiling >= 0) ceiling = candidate.executionCount().longValueExact();
            }
            return candidate != null;
        }

        void tryBalance(int position) {
            var vector = V3TightBalance.solve(index, patterns, order, position, balance, budget);
            if (vector == null) return;
            for (int i = 0; i < top; i++) vector[trail[i]] = counts[trail[i]];
            certify(vector);
            if (found != null) path = Path.MATERIAL_BALANCE;
        }
    }
}
