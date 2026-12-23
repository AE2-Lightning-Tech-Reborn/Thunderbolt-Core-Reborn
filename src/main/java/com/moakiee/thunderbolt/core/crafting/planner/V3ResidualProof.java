package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Certifies a fixed ordinary vector without expanding its batches. At a stall with r
 * firings still outstanding, stock is F + inputs(r) - outputs(r), where F is the
 * final stock (including the order). Every unfinished recipe must lack an input.
 * Over-approximating these states is safe: only exclusion of every nonzero r passes.
 */
final class V3ResidualProof {
    // The general residual and potential solvers admit 64 patterns. The linear
    // circuit certificate only needs the bound on total material slots.
    static final int MAX_RECIPES = 64;
    static final int MAX_SLOTS = V3CandidateBalance.MAX_KEYS;

    // Include the primary output and saturate before narrowing to a budget charge.
    static int slots(CraftPattern<?> p) {
        return (int) Math.min(MAX_SLOTS + 1L, 1L + p.inputs().size() + p.byproducts().size());
    }

    record Term(int id, long amount) {}

    static final class Row {
        final List<Term> consumed = new ArrayList<>();
        final List<Term> produced = new ArrayList<>();
        long end;
    }

    final Row[] items;
    final Term[][] inputs;
    private final int[][] outputs;
    private final Term[][] blockers;
    final long[] total;
    final int passWork;
    final CraftPlannerV3.Budget budget;

    private V3ResidualProof(int n, int slots, CraftPlannerV3.Budget budget) {
        this.inputs = new Term[n][];
        this.outputs = new int[n][];
        this.blockers = new Term[n][];
        this.items = new Row[slots];
        this.total = new long[n];
        this.passWork = 1 + Java17Compat.ceilDiv(slots, 8);
        this.budget = budget;
    }

    static <K> boolean certify(Map<CraftPattern<K>, Long> counts, CraftPlan<K> plan,
            int slots, CraftPlannerV3.Budget budget) {
        if (!budget.spend(slots)) return false;
        var proof = new V3ResidualProof(counts.size(), slots, budget);
        var ids = new LinkedHashMap<K, Integer>();
        var patterns = new ArrayList<>(counts.keySet());
        // MaterialDagReplay checked gross demand, total production and exact slots
        // against SAT before entry. Sums of these two margins and stock fit a long.
        for (int j = 0; j < patterns.size(); j++) {
            var p = patterns.get(j);
            proof.total[j] = counts.get(p);
            var in = V3BatchPresolve.bill(p);
            var row = new Term[in.size()];
            int u = 0;
            for (var e : in.entrySet()) {
                int i = proof.index(ids, e.getKey());
                row[u++] = new Term(i, e.getValue());
                proof.items[i].consumed.add(new Term(j, e.getValue()));
                proof.items[i].end -= e.getValue() * proof.total[j];
            }
            proof.inputs[j] = row;
            // A repeated output slot increases the yield of this one
            // supplier. Counting it as two suppliers obscures simple cycles.
            if (p.byproducts().isEmpty()) {
                proof.outputs[j] = new int[] { proof.produce(proof.index(ids, p.output()), j, p.outputAmount()) };
            } else {
                var made = new LinkedHashMap<K, Long>();
                made.put(p.output(), p.outputAmount());
                for (var side : p.byproducts()) made.merge(side.key(), side.amount(), Math::addExact);
                var out = new int[made.size()];
                int v = 0;
                for (var entry : made.entrySet())
                    out[v++] = proof.produce(proof.index(ids, entry.getKey()), j, entry.getValue());
                proof.outputs[j] = out;
            }
        }
        for (var e : ids.entrySet()) {
            var item = proof.items[e.getValue()];
            item.end += plan.usedStock().getOrDefault(e.getKey(), 0L);
            if (item.end < 0) return false;
        }
        long[] upper = proof.total.clone();
        int width = ids.size();
        if (proof.simpleCircuits(width, slots)) return true;
        if (patterns.size() > MAX_RECIPES || !proof.findBlockers(upper, width)) return false;
        if (!proof.exclude(upper, width) && (budget.refused
                || !V3ResidualPeriod.prove(proof, upper, width)
                && (budget.refused || !V3ResidualBounds.prove(proof, upper, width)))) return false;
        // Never infer admissibility of a selected SCC from material balance or dispatch alone.
        return budget.spend(patterns.size() * ids.size())
                && SmallConservativeSearch.conservative(new ArrayList<>(ids.keySet()), counts);
    }

    /**
     * A large plan can have a tiny feedback core. Work on the selected bipartite
     * graph, including every side output. In a source component of unfinished
     * work all external suppliers have finished. Nonnegative final balances
     * therefore cover all external inputs, even if downstream consumers ran first.
     *
     * Each internal step consumes one bundle, producing at most one bundle
     * for the next step. Weight a material by the reciprocal of its withdrawal
     * size. This is a positive non-increasing potential. If j needs a units
     * from h producing b <= a, a stall implies F + a*r_j - b*r_h < a, where
     * F is final stock and r is the residual firing vector. Hence r_j <= r_h,
     * strictly if F >= b. One such strict edge rules out a stall anywhere on
     * that circuit, regardless of the total number of firings.
     */
    private boolean simpleCircuits(int width, int slots) {
        if (!budget.spend(3 * passWork)) return false;
        int n = width + inputs.length;
        int[] starts = new int[n + 1];
        int[] to = new int[slots];
        int size = 0;
        for (int i = 0; i < width; i++) {
            for (var use : items[i].consumed) to[size++] = width + use.id;
            starts[i + 1] = size;
        }
        for (int j = 0; j < inputs.length; j++) {
            for (int i : outputs[j]) to[size++] = i;
            starts[width + j + 1] = size;
        }
        int[] component = PlannerGraphHelpers.tarjanScc(n, starts, to);
        boolean[] funded = new boolean[n];
        int[] incoming = new int[inputs.length];
        int[] outgoing = new int[inputs.length];
        for (int i = 0; i < width; i++) {
            int c = component[i];
            Term draw = null, supply = null;
            for (var use : items[i].consumed) {
                if (component[width + use.id] != c) continue;
                if (draw != null || ++incoming[use.id] != 1) return false;
                draw = use;
            }
            if (draw == null) continue;
            for (var make : items[i].produced) {
                if (component[width + make.id] != c) continue;
                if (supply != null || ++outgoing[make.id] != 1) return false;
                supply = make;
            }
            if (supply == null || supply.amount > draw.amount) return false;
            if (items[i].end >= supply.amount) funded[c] = true;
        }
        for (int j = 0; j < inputs.length; j++) {
            if (incoming[j] > 0 && !funded[component[width + j]]) return false;
        }
        return true;
    }

    private <K> int index(Map<K, Integer> ids, K key) {
        return ids.computeIfAbsent(key, ignored -> {
            items[ids.size()] = new Row();
            return ids.size();
        });
    }

    private int produce(int i, int j, long amount) {
        items[i].produced.add(new Term(j, amount));
        items[i].end += amount * total[j];
        return i;
    }

    // With a nonnegative final balance, every unmet input has a pending
    // supplier. Peel the acyclic prefix before looking for unique suppliers
    // in the feedback core. Completed startup purchases still contribute to F.
    private boolean findBlockers(long[] upper, int width) {
        if (!budget.spend(3 * passWork)) return false;
        int[] suppliers = new int[width];
        for (int i = 0; i < width; i++) suppliers[i] = items[i].produced.size();
        int[] waiting = new int[inputs.length];
        int[] done = new int[inputs.length];
        int count = 0;
        for (int j = 0; j < inputs.length; j++) {
            for (var slot : inputs[j]) if (suppliers[slot.id] > 0) waiting[j]++;
            if (waiting[j] == 0) done[count++] = j;
        }
        for (int head = 0; head < count; head++) {
            PlanningCancellation.check();
            int j = done[head];
            upper[j] = 0;
            for (int i : outputs[j]) {
                if (--suppliers[i] > 0) continue;
                for (var use : items[i].consumed)
                    if (--waiting[use.id] == 0) done[count++] = use.id;
            }
        }

        var sole = new Term[width];
        for (int i = 0; i < width; i++) {
            if (suppliers[i] == 1) {
                for (var t : items[i].produced) if (upper[t.id] > 0) sole[i] = t;
            }
        }
        for (int j = 0; j < inputs.length; j++) {
            PlanningCancellation.check();
            if (upper[j] == 0) continue;
            var possible = new ArrayList<Term>();
            for (var input : inputs[j]) {
                if (suppliers[input.id] == 0) continue;
                if (sole[input.id] == null || !covered(j, input, sole[input.id], upper)) possible.add(input);
                if (budget.refused) return false;
            }
            blockers[j] = possible.toArray(Term[]::new);
        }
        return true;
    }

    // Suppose pending consumer x needs a units from a single supplier y
    // yielding b. For this input to block, b*y >= F + a*(x-1) + 1. But
    // y must itself be blocked on some input of c units. If x is its only
    // producer (yield d), then c*y <= c-1-G+d*x. Eliminate y and check the
    // two endpoints of the linear inequality on 1 <= x <= total. This also
    // handles several independent refunds without expanding one batch.
    private boolean covered(int consumer, Term input, Term supplier, long[] upper) {
        long end = items[input.id].end;
        for (var in : inputs[supplier.id]) {
            var upstream = items[in.id];
            if (!budget.spend(1 + upstream.produced.size())) return false;
            long amount = 0;
            for (var t : upstream.produced) {
                if (upper[t.id] == 0) continue;
                if (t.id != consumer) return false;
                amount += t.amount;
            }
            try {
                long left = Math.multiplyExact(end + 1, in.amount);
                long right = Math.multiplyExact(in.amount - 1 - upstream.end + amount, supplier.amount);
                if (left <= right) return false;
                long slope = Math.subtractExact(Math.multiplyExact(in.amount, input.amount),
                        Math.multiplyExact(supplier.amount, amount));
                if (slope < 0 && Math.addExact(left, Math.multiplyExact(slope, total[consumer] - 1)) <= right)
                    return false;
            } catch (ArithmeticException overflow) {
                return false;
            }
        }
        return true;
    }

    // Compare propagation with the cost of fixing each remaining count by
    // bisection. A slow linear contraction must not consume a batch-sized
    // number of passes before the symbolic cycle checks get a chance.
    static int propagationLimit(long[] low, long[] high) {
        int decisions = 0;
        for (int j = 0; j < high.length; j++) {
            long range = high[j] - (low == null ? 0 : low[j]);
            decisions += Long.SIZE - Long.numberOfLeadingZeros(range);
        }
        return Math.max(high.length, decisions);
    }

    /**
     * For a blocking input i of recipe j, F_i + a_ij r_j - outputs_i(r) < a_ij.
     * Replace outputs by an upper bound and take the weakest bound across inputs.
     * Iterate synchronously so the budget is independent of map traversal order.
     */
    boolean exclude(long[] upper, int n) {
        long[] deficit = new long[n];
        int limit = propagationLimit(null, upper);
        for (int step = 0; step < limit; step++) {
            PlanningCancellation.check();
            if (!budget.spend(passWork)) return false;
            for (int i = 0; i < n; i++) {
                long value = -items[i].end;
                for (var t : items[i].produced) value += t.amount * upper[t.id];
                deficit[i] = Math.max(0, value);
            }
            boolean changed = false;
            boolean done = true;
            for (int j = 0; j < upper.length; j++) {
                if (upper[j] == 0) continue;
                long high = 0;
                for (var slot : blockers[j])
                    high = Math.max(high, Sat.ceilDiv(deficit[slot.id], slot.amount));
                if (high < upper[j]) {
                    upper[j] = high;
                    changed = true;
                }
                if (upper[j] != 0) done = false;
            }
            if (done) return true;
            if (!changed) return false;
        }
        return false;
    }
}
