package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

/**
 * Necessary whole-batch bounds on the uncut material equations of a replenishment probe.
 * For each stock vector, begin with [0, infinity] batches per distinct material balance.
 * In each row, give the item every possible output and subtract only mandatory inputs.
 * The resulting slack bounds both the minimum production and maximum consumption.
 * These inequalities can reject a proposed reduction, never authorize a plan.
 */
final class V3SupplyBounds<K> {
    private static final int MAX_PATTERNS = 256;
    private static final int MAX_PASSES = 16;
    private final PrimaryInputIndex<K> index;
    private final long[] original, lower, upper;
    private final int[] first, next, producer;
    private final long[] coefficients;
    private int edges;

    private V3SupplyBounds(PrimaryInputIndex<K> index, int capacity) {
        this.index = index;
        first = new int[index.keys.size()];
        original = new long[first.length];
        lower = new long[index.patternCount];
        upper = new long[index.patternCount];
        next = new int[capacity];
        producer = new int[capacity];
        coefficients = new long[capacity];
    }

    @SuppressWarnings("deprecation")
    static <K> V3SupplyBounds<K> compile(CraftGraph<K> graph, PrimaryInputIndex<K> index, long amount) {
        PlanningCancellation.check();
        if (index == null || index.patternCount > MAX_PATTERNS || index.hasStatefulInputs
                || graph.hasHostFeedbackSeeds() || !graph.seedOnlyKeys().isEmpty()
                || amount <= 0 || amount >= Sat.SAT) return null;
        int terms = index.inputCount + index.patternCount;
        if ((long) terms + index.keys.size() > V3MaterialSearch.MAX_GRAPH_WORK) return null;
        if (graph.hasByproducts()) {
            for (K key : index.keys) {
                PlanningCancellation.check();
                for (var route : graph.patternsFor(key)) {
                    if (route.byproducts().size() > V3MaterialSearch.MAX_GRAPH_WORK - terms) return null;
                    terms += route.byproducts().size();
                }
            }
        }
        var bounds = new V3SupplyBounds<>(index, terms);
        var distinct = new HashSet<Map<Integer, Long>>();
        for (int k = 0; k < index.keys.size(); k++) {
            PlanningCancellation.check();
            K key = index.keys.get(k);
            long stock = graph.ordinaryStock(key);
            if (stock >= Sat.SAT) return null;
            bounds.original[k] = stock - (k == 0 ? amount : 0);
            int id = index.patternStarts[k];
            for (var pattern : graph.patternsFor(key)) {
                if (pattern.outputAmount() >= Sat.SAT || !pattern.executionSlots().isEmpty()) return null;
                // Group identical net changes, including rotations of a co-product recipe.
                // A proportional batch may be relaxed into unit outputs. This enlarges the
                // search space of the bound without changing any real firing or its cost.
                long scale = pattern.byproducts().isEmpty() ? pattern.outputAmount() : 1;
                if (scale > 1) {
                    for (var input : pattern.inputs()) {
                        if (input.amount() % scale != 0) {
                            scale = 1;
                            break;
                        }
                    }
                }
                var column = new HashMap<Integer, Long>();
                column.put(k, pattern.outputAmount() / scale);
                int slot = index.inputStarts[id];
                for (var input : pattern.inputs()) {
                    if (!CraftPlannerV3.bounded(input.exactAmount(), input.amount())) return null;
                    long total = column.merge(index.inputKeys[slot++], -input.amount() / scale, Long::sum);
                    if (total <= -Sat.SAT) return null;
                }
                for (var side : pattern.byproducts()) {
                    int item = index.keyId(side.key());
                    if (item < 0) continue;
                    if (!CraftPlannerV3.bounded(side.exactAmount(), side.amount())) return null;
                    if (column.merge(item, side.amount(), Long::sum) >= Sat.SAT) return null;
                }
                if (distinct.add(column)) {
                    for (var term : column.entrySet())
                        if (term.getValue() != 0) bounds.link(id, term.getKey(), term.getValue());
                }
                id++;
            }
        }
        return bounds;
    }

    private void link(int pattern, int item, long coefficient) {
        next[edges] = first[item];
        producer[edges] = pattern;
        coefficients[edges] = coefficient;
        first[item] = ++edges;
    }

    boolean impossible(Map<K, Long> extra) {
        Arrays.fill(lower, 0L);
        Arrays.fill(upper, Sat.SAT);
        for (int pass = 0; pass < MAX_PASSES; pass++) {
            PlanningCancellation.check();
            boolean changed = false;
            for (int j = 0; j < first.length; j++) {
                int k = (pass & 1) == 0 ? j : first.length - j - 1;
                long supplied = extra.getOrDefault(index.keys.get(k), 0L);
                if (supplied < 0 || supplied >= Sat.SAT) return false;
                long total = original[k] + supplied;
                if (total >= Sat.SAT) continue;
                int infinite = -1;
                // An unbounded producer can only constrain itself. If there are two,
                // neither has to contribute anything yet. Never subtract from infinity.
                for (int e = first[k] - 1; e >= 0; e = next[e] - 1) {
                    long c = coefficients[e];
                    int p = producer[e];
                    long contribution = c > 0 ? Sat.mul(c, upper[p]) : -Sat.mul(-c, lower[p]);
                    if (contribution == Sat.SAT) {
                        if (infinite < 0) {
                            infinite = e;
                            continue;
                        }
                        total = Sat.SAT;
                        break;
                    }
                    total += contribution;
                    if (total >= Sat.SAT || total <= -Sat.SAT) break;
                }
                if (total >= Sat.SAT || total <= -Sat.SAT) continue;
                if (infinite < 0 && total < 0) return true;
                for (int e = first[k] - 1; e >= 0; e = next[e] - 1) {
                    if (infinite >= 0 && e != infinite) continue;
                    int p = producer[e];
                    long c = coefficients[e];
                    if (c > 0) {
                        // A finite positive contribution was checked for saturation above.
                        long shortfall = infinite < 0 ? c * upper[p] - total : -total;
                        if (shortfall <= 0) continue;
                        long required = Sat.ceilDiv(shortfall, c);
                        if (required <= lower[p]) continue;
                        lower[p] = required;
                    } else {
                        long available = lower[p] + total / -c;
                        if (available >= upper[p]) continue;
                        upper[p] = available;
                    }
                    if (lower[p] > upper[p]) return true;
                    changed = true;
                }
            }
            if (!changed) break;
        }
        return false;
    }
}
