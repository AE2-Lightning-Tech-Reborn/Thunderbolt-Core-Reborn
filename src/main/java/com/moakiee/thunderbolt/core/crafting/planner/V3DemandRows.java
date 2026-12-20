package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.List;

/**
 * A primary-demand row prevents firing an extra batch solely for a co-product.
 * In a DAG, excess production may instead be trimmed on a branch with no useful
 * side outputs anywhere upstream. No such simplification is valid on a cycle.
 */
final class V3DemandRows {
    private final int[] row;
    private final int[] order;
    final int size;
    final int auxiliaries;

    V3DemandRows(PrimaryInputIndex<?> index, List<? extends CraftPattern<?>> patterns,
            boolean[] joint, boolean quantity) {
        int keys = index.keys.size();
        order = quantity ? V3MaterialSearch.topologicalOrder(index) : null;
        if (order != null) {
            // If reducing an output can reduce the demand for a joint producer,
            // that output must respect its primary demand too.
            for (int i = order.length - 1; i >= 0; i--) {
                int key = order[i];
                int end = index.inputStarts[index.patternStarts[key + 1]];
                for (int e = index.inputStarts[index.patternStarts[key]]; e < end; e++)
                    joint[key] |= joint[index.inputKeys[e]];
            }
        }
        row = new int[keys];
        int count = 0, extra = 0;
        for (int key = 0; key < keys; key++) {
            if (order != null && !joint[key]) {
                row[key] = -1;
                continue;
            }
            row[key] = count++;
            for (int p = index.patternStarts[key]; p < index.patternStarts[key + 1]; p++)
                if (patterns.get(p).outputAmount() > 1) extra++;
        }
        size = count;
        auxiliaries = extra;
    }

    boolean canTrim(int key) { return row[key] < 0; }

    /** Add co-products to the material rows and account for the inputs of every retained column. */
    <K> void write(long[] table, int width, PrimaryInputIndex<K> index, List<CraftPattern<K>> patterns,
            long amount) {
        int primary = (row.length + 2) * width;
        table[primary] = amount;
        int auxiliary = 0;
        for (int key = 0; key < row.length; key++) {
            if (canTrim(key)) continue;
            int demand = primary + row[key] * width;
            for (int p = index.patternStarts[key]; p < index.patternStarts[key + 1]; p++) {
                var pattern = patterns.get(p);
                int col = p + 1;
                for (var side : pattern.byproducts()) {
                    int output = index.keyId(side.key());
                    if (output < 0) continue;
                    int cell = (output + 2) * width + col;
                    table[cell] = Math.addExact(table[cell], side.amount());
                }
                // For x batches of q units, at least max(x, q*x-q+1) units of
                // primary demand are needed. Use x+z, z >= 0 and z >= (q-1)(x-1).
                table[demand + col] = -1;
                long last = pattern.outputAmount() - 1;
                if (last > 0) {
                    int extra = primary + (size + auxiliary) * width;
                    int z = patterns.size() + ++auxiliary;
                    table[z] = z;
                    table[demand + z] = -1;
                    table[extra] = last;
                    table[extra + col] = -last;
                    table[extra + z] = 1;
                }
                int slot = index.inputStarts[p];
                for (var input : pattern.inputs()) {
                    int ingredient = index.inputKeys[slot++];
                    if (canTrim(ingredient)) continue;
                    int cell = primary + row[ingredient] * width + col;
                    table[cell] = Math.addExact(table[cell], input.amount());
                }
            }
        }
    }

    // Visit consumers before producers. Retain a prefix of whole batches until
    // primary demand is met. Incoming co-products can cover a shortfall, so no
    // rejection or new production is justified here. Original-graph replay decides.
    boolean trim(PrimaryInputIndex<?> index, List<? extends CraftPattern<?>> patterns, long[] stock,
            long amount, long[] counts) {
        if (order == null) return true;
        long[] demand = new long[order.length];
        demand[0] = amount;
        for (int key : order) {
            PlanningCancellation.check();
            long remaining = Math.max(0, demand[key] - stock[key]);
            for (int p = index.patternStarts[key]; p < index.patternStarts[key + 1]; p++) {
                if (counts[p] == 0) continue;
                var pattern = patterns.get(p);
                if (canTrim(key)) {
                    long quantity = pattern.outputAmount();
                    counts[p] = Math.min(counts[p], Sat.ceilDiv(remaining, quantity));
                    remaining = Math.max(0, remaining - Sat.mul(quantity, counts[p]));
                }
                int slot = index.inputStarts[p];
                for (var input : pattern.inputs()) {
                    int item = index.inputKeys[slot++];
                    demand[item] = Sat.add(demand[item], Sat.mul(counts[p], input.amount()));
                    if (demand[item] >= Sat.SAT) return false;
                }
            }
        }
        return true;
    }
}
