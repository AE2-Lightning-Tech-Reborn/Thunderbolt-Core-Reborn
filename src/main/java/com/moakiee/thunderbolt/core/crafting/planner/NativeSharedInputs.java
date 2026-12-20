package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToLongFunction;

import org.jetbrains.annotations.Nullable;

import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;

/**
 * Independent single-slot tasks competing for one raw key. Every other key is private.
 * The shared bundle size must match across tasks unless there are only two of them.
 */
record NativeSharedInputs(AEKey shared, List<Row> rows) {
    record Row(GenericStack[] choices, int common, long units) {
        long bundle() { return choices[common].amount(); }

        private long draw(int first, int end, long demand, ToLongFunction<AEKey> available,
                Map<AEKey, Long> withdrawal) {
            for (int i = first; i < end; i++) {
                var choice = choices[i];
                long units = Math.min(demand, available.applyAsLong(choice.what()) / choice.amount());
                withdrawal.put(choice.what(), units * choice.amount());
                demand -= units;
            }
            return demand;
        }
    }

    boolean accepts(KeyCounter used) {
        return select(used::get, false) != null;
    }

    @Nullable Map<AEKey, Long> repair(ToLongFunction<AEKey> available) {
        return select(available, true);
    }

    private @Nullable Map<AEKey, Long> select(ToLongFunction<AEKey> available, boolean repair) {
        var withdrawal = new HashMap<AEKey, Long>();
        long[] demand = new long[rows.size()];
        long total = 0;
        for (int i = 0; i < rows.size(); i++) {
            PlanningCancellation.check();
            var row = rows.get(i);
            demand[i] = row.draw(0, row.common, row.units, available, withdrawal);
            total = Math.addExact(total, Math.multiplyExact(demand[i], row.bundle()));
        }
        long common = Math.min(total, available.applyAsLong(shared));
        // Prefer an exact private split to reserving spare alternatives for several
        // possible last tasks. A read-only submission check may not withhold anything.
        if (repair && common < total && fill(0, total, demand, available, withdrawal)) return withdrawal;
        long a = rows.get(0).bundle(), b = Java17Compat.last(rows).bundle();
        if (a == b) common -= common % a;
        if (fill(common, total, demand, available, withdrawal)) return withdrawal;
        if (repair && a != b) {
            // Only the smaller task can use a residue left by its competitor.
            // Withhold just enough to skip the last large bundle. Earlier cuts
            // cannot leave more residue or improve the larger task's guarantee.
            long size = Math.max(a, b);
            long cut = common - common % size - 1;
            if (cut > 0 && fill(cut, total, demand, available, withdrawal)) return withdrawal;
        }
        return null;
    }

    // If row i is last, its competitors can take every whole bundle up to their
    // own demand. The remaining quantity is a lower bound for any interleaving.
    // Each row needs its private suffix to cover just this worst-case shortfall.
    private boolean fill(long common, long total, long[] demand, ToLongFunction<AEKey> available,
            Map<AEKey, Long> withdrawal) {
        withdrawal.put(shared, common);
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            long otherBundle = rows.get(i == 0 ? 1 : 0).bundle();
            long others = total - demand[i] * row.bundle();
            long guaranteed = Math.max(common - others, common % otherBundle);
            long needed = Math.max(0, demand[i] - guaranteed / row.bundle());
            if (row.draw(row.common + 1, row.choices.length, needed, available, withdrawal) != 0) return false;
        }
        return true;
    }
}
