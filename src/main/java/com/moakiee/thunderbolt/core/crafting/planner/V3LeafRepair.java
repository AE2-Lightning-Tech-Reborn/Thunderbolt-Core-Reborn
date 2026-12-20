package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.HashMap;
import java.util.Map;

/** Reassign a portion of a raw-only recipe to another source without changing its total output. */
final class V3LeafRepair {
    private V3LeafRepair() {}

    @SuppressWarnings("deprecation")
    static <K> boolean cover(CraftGraph<K> graph, Map<K, CraftPattern<K>> selected, Map<K, Long> stock,
            Map<K, Long> gross, Map<CraftPattern<K>, Long> counts, CraftPlannerV3.Budget budget) {
        // A swap never spends an overdrawn material. It repays one or more shortages and
        // preserves all previously promised outputs. The final replay checks the whole plan.
        source: for (var old : selected.values()) {
            if (!budget.spend()) return false;
            long needed = 0;
            for (var slot : old.inputs()) {
                if (!budget.spend()) return false;
                if (!graph.patternsFor(slot.key()).isEmpty()) continue source;
                long deficit = -stock.getOrDefault(slot.key(), 0L);
                if (deficit > 0) needed = Math.max(needed, Sat.ceilDiv(deficit, slot.amount()));
            }
            if (needed == 0) continue;
            for (var by : old.byproducts()) {
                if (!budget.spend()) return false;
                if (gross.containsKey(by.key())) continue source;
            }
            long available = counts.getOrDefault(old, 0L);
            alternate: for (var alt : graph.patternsFor(old.output())) {
                if (!budget.spend()) return false;
                if (alt == old || alt.hasStatefulInputs() || !alt.executionSlots().isEmpty()
                        || !alt.byproducts().isEmpty() || alt.outputAmount() >= Sat.SAT) continue;
                long divisor = gcd(alt.outputAmount(), old.outputAmount());
                long step = alt.outputAmount() / divisor;
                long perStep = old.outputAmount() / divisor;
                long groups = Math.min(Sat.ceilDiv(needed, step), available / step);
                if (groups == 0) continue;
                var perGroup = new HashMap<K, Long>();
                for (var slot : alt.inputs()) {
                    if (!budget.spend()) return false;
                    long units = perGroup.merge(slot.key(), Sat.mul(slot.amount(), perStep), Sat::add);
                    if (!graph.patternsFor(slot.key()).isEmpty() || units >= Sat.SAT
                            || !CraftPlannerV3.bounded(slot.exactAmount(), slot.amount())) continue alternate;
                    long spare = stock.getOrDefault(slot.key(), graph.ordinaryStock(slot.key()));
                    groups = Math.min(groups, spare / units);
                    if (groups <= 0) continue alternate;
                }
                long replace = groups * step;
                long times = Sat.mul(groups, perStep);
                if (Sat.mul(times, alt.outputAmount()) >= Sat.SAT) continue;
                for (var input : perGroup.entrySet()) {
                    K key = input.getKey();
                    stock.put(key, stock.getOrDefault(key, graph.ordinaryStock(key)) - input.getValue() * groups);
                }
                for (var slot : old.inputs()) stock.merge(slot.key(), slot.amount() * replace, Long::sum);
                available -= replace;
                needed -= replace;
                if (available == 0) counts.remove(old);
                else counts.put(old, available);
                if (counts.merge(alt, times, Sat::add) >= Sat.SAT) return false;
                if (needed <= 0 || available == 0) break;
            }
        }
        return true;
    }

    private static long gcd(long a, long b) {
        while (b != 0) {
            long rest = a % b;
            a = b;
            b = rest;
        }
        return a;
    }
}
