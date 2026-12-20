package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.Arrays;
import java.util.function.IntPredicate;

/** Solve one integer objective level using a dual-feasible dictionary. */
final class V3ReducedCostSearch {
    enum Result { FOUND, EXCLUDED, UNKNOWN }

    // On short rows, simply enumerating the feasible costs is cheaper.
    private static final int MIN_INDEXED_COLUMNS = 6;
    // Keep reduced products and their sums below 2^61.
    private static final long MAX_MODULUS = 1L << 30;

    private final long[] table;
    private final int width;
    private final long scale;
    private final long[] counts;
    private final IntPredicate spend;
    private final int[] columns;
    private final long[] uses;
    private final long[] suffix;
    private final long[] period;
    private final long[] basic;
    private final boolean[] canGrow;
    private int priced;
    private int active;
    private boolean unresolved;
    private long[][] rules;
    private long modulus;

    V3ReducedCostSearch(long[] table, int width, long scale, long[] counts, IntPredicate spend) {
        this.table = table;
        this.width = width;
        this.scale = scale;
        this.counts = counts;
        this.spend = spend;
        columns = new int[width - 2];
        uses = new long[columns.length];
        suffix = new long[columns.length + 1];
        period = new long[columns.length];
        basic = new long[table.length / width];
        canGrow = new boolean[basic.length];
    }

    // Cost = (b + sum(price[j] * y[j])) / scale. Positive prices above the residue
    // cannot occur even once. Every remaining combination must also make all basic
    // variables nonnegative integers, including the slack on each material row.
    Result at(long level) {
        if (!spend.test(Java17Compat.ceilDiv(table.length, 16))) return Result.UNKNOWN;
        try {
            long residue = Math.subtractExact(Math.multiplyExact(level, scale), table[width]);
            if (residue < 0) return Result.EXCLUDED;
            unresolved = false;
            priced = 0;
            for (int j = 1; j < width - 1; j++) {
                long price = table[width + j];
                if (price > 0 && price <= residue) columns[priced++] = j;
            }
            if (priced == 0 && residue > 0) return Result.EXCLUDED;
            if (priced > 0) {
                if (!spend.test(priced * priced)) return Result.UNKNOWN;
                order();
                if (residue % suffix[0] != 0) return Result.EXCLUDED;
            }
            prepareFreeColumns();
            Result result = solve(residue);
            return unresolved && result == Result.EXCLUDED ? Result.UNKNOWN : result;
        } catch (ArithmeticException overflow) {
            return Result.UNKNOWN;
        }
    }

    // The remaining sum must be a multiple of its prices' gcd. Trying a large
    // price that leaves a large gcd usually gives the fewest admissible counts.
    // The rank only orders columns. All divisibility checks are exact.
    private void order() {
        suffix[priced] = 0;
        for (int i = 0; i < priced; i++) {
            for (int j = priced - 1; j >= i; j--)
                suffix[j] = gcd(suffix[j + 1], table[width + columns[j]]);
            long prefix = 0;
            double best = -1;
            int pos = i;
            for (int j = i; j < priced; j++) {
                long price = table[width + columns[j]];
                double rank = (double) price * gcd(prefix, suffix[j + 1]);
                if (rank > best) {
                    pos = j;
                    best = rank;
                }
                prefix = gcd(prefix, price);
            }
            int t = columns[pos];
            columns[pos] = columns[i];
            columns[i] = t;
        }
    }

    private static long gcd(long a, long b) {
        while (b > 0) {
            long t = a % b;
            a = b;
            b = t;
        }
        return a;
    }

    // A zero-price column repeats all row residues after one period. Additional
    // periods can only repair a negative row if some free coefficient there is
    // positive. Leave such a combination unresolved unless a witness is found.
    private void prepareFreeColumns() {
        active = priced;
        for (int j = width - 2; j > 0; j--) {
            if (table[width + j] != 0) continue;
            long divisor = scale;
            for (int r = 2 * width; r < table.length; r += width) {
                divisor = gcd(divisor, Math.absExact(table[r + j]));
                if (table[r + j] > 0) canGrow[r / width] = true;
            }
            if (divisor == scale) continue;
            columns[active] = j;
            period[active++] = scale / divisor;
        }
    }

    // The last priced count is fixed by the remaining cost. Substituting it in
    // each basic row leaves a system of congruences in the earlier counts.
    // With prices divided by their gcd, last price p, last coefficient a and
    // residue R, we need p*(b + A*x) + a*(R - prices*x) == 0 mod (scale*p).
    private Result solve(long residue) {
        rules = null;
        // A free column with nontrivial period may change these congruences.
        if (priced < MIN_INDEXED_COLUMNS || active != priced || scale == 1) return visit(0, residue);
        int last = columns[priced - 1];
        long p = table[width + last] / suffix[0];
        if (!spend.test(Java17Compat.ceilDiv(table.length, 4))) return Result.UNKNOWN;
        long[][] rows = new long[table.length / width + priced][];
        int n = 0;
        long divisor;
        try {
            modulus = Math.multiplyExact(scale, p);
            divisor = modulus;
            for (int r = 2 * width; r < table.length; r += width) {
                long[] row = rows[n++] = new long[priced];
                for (int j = 0; j < priced; j++) {
                    int col = j == 0 ? 0 : columns[j - 1];
                    long cost = j == 0 ? -residue : table[width + col];
                    row[j] = Math.floorMod(Math.subtractExact(Math.multiplyExact(p, table[r + col]),
                            Math.multiplyExact(table[r + last], cost / suffix[0])), modulus);
                    divisor = gcd(divisor, row[j]);
                }
            }
            modulus /= divisor;
        } catch (ArithmeticException overflow) {
            return visit(0, residue); // Skip the optional index. Full vectors are still checked.
        }
        if (modulus == 1 || modulus > MAX_MODULUS) return visit(0, residue);
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < priced; j++) rows[i][j] /= divisor;
        }
        return eliminate(rows, n, residue);
    }

    // Start with the trivial congruence modulus*x == 0 and eliminate each
    // column from all other rows by the Euclidean algorithm. The pivot g is
    // the gcd of that column and the modulus. For g*x + b == 0 (mod modulus),
    // the earlier counts must make b divisible by g. Pass that condition on
    // as (modulus/g)*b == 0 before processing the next column.
    private Result eliminate(long[][] rows, int n, long residue) {
        rules = new long[priced - 1][];
        for (int j = priced - 1; j > 0; j--) {
            if (!spend.test(Java17Compat.ceilDiv(n + j, 8))) return Result.UNKNOWN;
            long[] pivot = new long[j + 1];
            pivot[j] = modulus;
            for (int i = 0; i < n; i++) {
                long[] row = rows[i];
                while (row[j] != 0) {
                    if (!spend.test(Java17Compat.ceilDiv(j + 1, 8))) return Result.UNKNOWN;
                    long q = pivot[j] / row[j];
                    pivot[j] %= row[j];
                    for (int k = 0; k < j; k++) {
                        pivot[k] = Math.floorMod(pivot[k] - q * row[k], modulus);
                    }
                    rows[i] = pivot;
                    pivot = row;
                    row = rows[i];
                }
            }
            if (pivot[j] == modulus) continue;
            rules[j - 1] = pivot;
            if (pivot[j] > 1) {
                long[] carry = new long[j];
                boolean nonzero = false;
                for (int k = 0; k < j; k++) {
                    carry[k] = (pivot[k] % pivot[j]) * (modulus / pivot[j]);
                    nonzero |= carry[k] != 0;
                }
                if (nonzero) rows[n++] = carry;
            }
        }
        // All variable coefficients are now zero. A nonzero constant
        // witnesses inconsistent congruences, irrespective of the amounts.
        for (int i = 0; i < n; i++) if (rows[i][0] != 0) return Result.EXCLUDED;
        return visit(0, residue);
    }

    private Result visit(int i, long residue) {
        if (i == active) return check();
        long price = table[width + columns[i]];
        if (i == priced - 1) {
            uses[i] = residue / price; // Already a multiple of suffix[i] = price.
            return visit(i + 1, 0);
        }
        long limit = price == 0 ? period[i] - 1 : residue / price;
        long start = 0, step = 1;
        if (rules != null && rules[i] != null) {
            if (!spend.test(Java17Compat.ceilDiv(i + 1, 8))) return Result.UNKNOWN;
            long[] row = rules[i];
            long b = row[0];
            for (int j = 0; j < i; j++) b = (b + row[j + 1] * (uses[j] % modulus)) % modulus;
            long g = row[i + 1];
            if (b % g != 0) return Result.EXCLUDED;
            step = modulus / g;
            start = Math.floorMod(-b / g, step);
        }
        // With a congruence system try small counts first, leaving room
        // for the constrained suffix. Count down to avoid overflow at MAX_VALUE.
        for (long left = limit - start; left >= 0; left -= step) {
            if (!spend.test(1)) return Result.UNKNOWN;
            long pick = rules != null || price == 0 ? limit - left : left;
            long rest = residue - pick * price;
            if (i + 1 < priced && rest % suffix[i + 1] != 0) continue;
            uses[i] = pick;
            Result result = visit(i + 1, rest);
            if (result != Result.EXCLUDED) return result;
        }
        return Result.EXCLUDED;
    }

    private Result check() {
        boolean negative = false;
        int charge = Java17Compat.ceilDiv(active + 1, 16);
        for (int r = 2 * width; r < table.length; r += width) {
            if (!spend.test(charge)) return Result.UNKNOWN;
            long value = table[r];
            for (int j = 0; j < active; j++)
                value = Math.addExact(value, Math.multiplyExact(table[r + columns[j]], uses[j]));
            if (value % scale != 0) return Result.EXCLUDED;
            if (value < 0) {
                if (!canGrow[r / width]) return Result.EXCLUDED;
                negative = true;
            }
            basic[r / width] = value / scale;
        }
        if (negative) {
            unresolved = true;
            return Result.EXCLUDED;
        }
        Arrays.fill(counts, 0);
        for (int j = 0; j < active; j++) {
            int id = (int) table[columns[j]];
            if (id <= counts.length) counts[id - 1] = uses[j];
        }
        for (int r = 2 * width; r < table.length; r += width) {
            int id = (int) table[r + width - 1];
            if (id <= counts.length) counts[id - 1] = basic[r / width];
        }
        return Result.FOUND;
    }
}
