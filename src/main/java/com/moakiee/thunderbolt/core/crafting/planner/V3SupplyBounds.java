package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Necessary whole-batch bounds on the uncut material equations of a replenishment probe.
 * Opposite balances can share a signed batch count. Other counts start nonnegative.
 * In each row, give the item every possible output and subtract only mandatory inputs.
 * The resulting slack bounds both the minimum production and maximum consumption.
 * A candidate from the bounds still needs a physical replay on the original graph.
 */
final class V3SupplyBounds<K> {
    static final int MAX_PATTERNS = 256;
    private static final int MAX_PASSES = 16;
    private final PrimaryInputIndex<K> index;
    private final long[] original, lower, upper;
    private final int[] first, next, producer;
    private final long[] coefficients;
    private int[] reverse;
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

    static <K> V3SupplyBounds<K> compile(CraftGraph<K> graph, PrimaryInputIndex<K> index, long amount) {
        return compile(graph, index, amount, false);
    }

    @SuppressWarnings("deprecation")
    static <K> V3SupplyBounds<K> compile(CraftGraph<K> graph, PrimaryInputIndex<K> index, long amount,
            boolean exactBatches) {
        PlanningCancellation.check();
        if (index == null || index.patternCount > MAX_PATTERNS || index.hasStatefulInputs
                || graph.hasHostFeedbackSeeds() || !graph.seedOnlyKeys().isEmpty()
                || amount <= 0 || amount >= Sat.SAT) return null;
        int terms = index.inputCount + index.patternCount;
        if ((long) terms + index.keys.size() > V3MaterialSearch.MAX_GRAPH_WORK) return null;
        // A catalogue may contain unrelated tags or side outputs. Only the admitted
        // closure determines whether signed, single-output batches are applicable.
        if (graph.hasByproducts() || exactBatches && graph.hasTagConversions()) {
            for (K key : index.keys) {
                PlanningCancellation.check();
                for (var route : graph.patternsFor(key)) {
                    if (exactBatches && (route.executionCost() == 0 || !route.byproducts().isEmpty())) return null;
                    if (route.byproducts().size() > V3MaterialSearch.MAX_GRAPH_WORK - terms) return null;
                    terms += route.byproducts().size();
                }
            }
        }
        var bounds = new V3SupplyBounds<>(index, terms);
        var distinct = new HashMap<Map<Integer, Long>, Integer>();
        for (int k = 0; k < index.keys.size(); k++) {
            PlanningCancellation.check();
            K key = index.keys.get(k);
            long stock = graph.ordinaryStock(key);
            if (stock >= Sat.SAT) return null;
            bounds.original[k] = stock - (k == 0 ? amount : 0);
            int id = index.patternStarts[k];
            for (var pattern : graph.patternsFor(key)) {
                if (!CraftPlannerV3.bounded(pattern.exactOutputAmount(), pattern.outputAmount())
                        || !pattern.executionSlots().isEmpty()) return null;
                // Group identical net changes, including rotations of a co-product recipe.
                // A proportional batch may be relaxed into unit outputs. This enlarges the
                // search space of the bound without changing any real firing or its cost.
                long scale = !exactBatches && pattern.byproducts().isEmpty() ? pattern.outputAmount() : 1;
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
                if (exactBatches) {
                    // Keep each original recipe, even if another route has the same balance
                    // at a different cost. Pair opposite columns one for one.
                    Integer partner = distinct.remove(column);
                    if (partner != null) {
                        if (bounds.reverse == null) {
                            bounds.reverse = new int[index.patternCount];
                            Arrays.fill(bounds.reverse, -1);
                        }
                        bounds.reverse[partner] = id;
                        bounds.reverse[id] = partner;
                        id++;
                        continue;
                    }
                } else if (distinct.put(column, id) != null) {
                    id++;
                    continue;
                }
                for (var term : column.entrySet())
                    if (term.getValue() != 0) bounds.link(id, term.getKey(), term.getValue());
                if (exactBatches) {
                    column.replaceAll((item, value) -> -value);
                    distinct.put(column, id);
                }
                id++;
            }
        }
        return exactBatches && bounds.reverse == null ? null : bounds;
    }

    private void link(int pattern, int item, long coefficient) {
        next[edges] = first[item];
        producer[edges] = pattern;
        coefficients[edges] = coefficient;
        first[item] = ++edges;
    }

    boolean impossible(Map<K, Long> extra) {
        return propagate(extra, null);
    }

    // Each row's maximum slack bounds how much of this supplement can be removed.
    // Later probes only decrease the other supplies, so these minima remain valid.
    Map<K, Long> minimumSupply(Map<K, Long> extra) {
        var minima = new HashMap<K, Long>();
        return propagate(extra, minima) ? Map.of() : minima;
    }

    private boolean propagate(Map<K, Long> extra, Map<K, Long> minima) {
        Arrays.fill(lower, 0L);
        if (reverse != null) {
            for (int p = 0; p < reverse.length; p++) if (reverse[p] > p) lower[p] = -Sat.SAT;
        }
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
                // A single unbounded contribution can only constrain its own count.
                // With two such terms the row cannot tighten either interval yet.
                for (int e = first[k] - 1; e >= 0; e = next[e] - 1) {
                    long c = coefficients[e];
                    int p = producer[e];
                    long count = c > 0 ? upper[p] : -lower[p];
                    long contribution = Sat.mul(Math.abs(c), Math.abs(count));
                    if (count < 0 && contribution == Sat.SAT) {
                        total = Sat.SAT;
                        break;
                    }
                    if (count < 0) contribution = -contribution;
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
                if (minima != null && infinite < 0 && total < supplied)
                    minima.put(index.keys.get(k), supplied - total);
                for (int e = first[k] - 1; e >= 0; e = next[e] - 1) {
                    if (infinite >= 0 && e != infinite) continue;
                    int p = producer[e];
                    long c = coefficients[e];
                    if (c > 0) {
                        long required = infinite < 0 ? upper[p] - total / c : Java17Compat.ceilDiv(-total, c);
                        if (required <= lower[p]) continue;
                        lower[p] = required;
                    } else {
                        long available = infinite < 0 ? lower[p] + total / -c : Math.floorDiv(total, -c);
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

    /** Choose the count nearest zero on every interval. If executable, every paid firing
     * is mandatory: each real pair's forward count minus its reverse lies in this interval. */
    CraftPlan<K> replayMinimum(CraftGraph<K> graph, K target, long amount) {
        if (reverse == null) return null;
        var counts = new IdentityHashMap<CraftPattern<K>, Long>();
        for (int k = 0; k < first.length; k++) {
            PlanningCancellation.check();
            int p = index.patternStarts[k];
            for (var pattern : graph.patternsFor(index.keys.get(k))) {
                long times = reverse[p] >= 0 && reverse[p] < p ? -upper[reverse[p]] : lower[p];
                if (times > 0) counts.put(pattern, times);
                p++;
            }
        }
        return CraftPlannerV3.replay(graph, counts, target, amount);
    }
}
