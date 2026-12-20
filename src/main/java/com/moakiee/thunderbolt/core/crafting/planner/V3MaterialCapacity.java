package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.List;

/**
 * Optimistic residual supply on an ordinary material DAG. Each alternative gets
 * its own copy of every input's available supply. Summing those independent maxima
 * therefore gives a safe upper bound despite shared raw materials and intermediates.
 */
final class V3MaterialCapacity {
    private final PrimaryInputIndex<?> index;
    private final int[] order;
    private final long[] inputs, outputs;
    private final boolean[] manufactured;
    final int work;

    private V3MaterialCapacity(PrimaryInputIndex<?> index, int[] order,
            long[] inputs, long[] outputs, boolean[] manufactured) {
        this.index = index;
        this.order = order;
        this.inputs = inputs;
        this.outputs = outputs;
        this.manufactured = manufactured;
        work = Math.max(1, Java17Compat.ceilDiv(index.keys.size() + index.patternCount + index.inputCount, 16));
    }

    static V3MaterialCapacity compile(PrimaryInputIndex<?> index,
            List<? extends CraftPattern<?>> patterns, int[] order) {
        boolean useful = false;
        var manufactured = new boolean[patterns.size()];
        for (int p = 0; p < patterns.size(); p++) {
            for (int s = index.inputStarts[p]; s < index.inputStarts[p + 1]; s++) {
                int key = index.inputKeys[s];
                if (index.patternStarts[key] < index.patternStarts[key + 1])
                    useful = manufactured[p] = true;
            }
        }
        if (!useful) return null;
        var inputs = new long[index.inputCount];
        var outputs = new long[patterns.size()];
        var totals = new long[index.keys.size()];
        for (int p = 0; p < patterns.size(); p++) {
            if ((p & 255) == 0) PlanningCancellation.check();
            var pattern = patterns.get(p);
            outputs[p] = pattern.outputAmount();
            int start = index.inputStarts[p], end = index.inputStarts[p + 1];
            for (int s = start; s < end; s++) {
                int key = index.inputKeys[s];
                totals[key] = Sat.add(totals[key], pattern.inputs().get(s - start).amount());
            }
            for (int s = start; s < end; s++) {
                int key = index.inputKeys[s];
                inputs[s] = totals[key];
                totals[key] = 0;
            }
        }
        return new V3MaterialCapacity(index, order, inputs, outputs, manufactured);
    }

    boolean useful(int pattern) { return manufactured[pattern]; }

    void update(long[] balance, long[] supply) {
        for (int i = order.length - 1; i >= 0; i--) {
            if ((i & 255) == 0) PlanningCancellation.check();
            int key = order[i];
            long production = 0;
            for (int p = index.patternStarts[key]; p < index.patternStarts[key + 1]; p++) {
                long times = limit(p, supply, Sat.SAT);
                production = Sat.add(production, Sat.mul(times, outputs[p]));
                if (production >= Sat.SAT) break;
            }
            supply[key] = production >= Sat.SAT ? Sat.SAT
                    : Math.min(Sat.SAT, Math.max(0, balance[key] + production));
        }
    }

    long limit(int pattern, long[] supply, long ceiling) {
        long cap = ceiling;
        for (int s = index.inputStarts[pattern]; s < index.inputStarts[pattern + 1]; s++) {
            if (inputs[s] == 0) continue;
            long available = supply[index.inputKeys[s]];
            if (available < Sat.SAT) cap = Math.min(cap, available / inputs[s]);
            if (cap == 0) break;
        }
        return cap;
    }
}
