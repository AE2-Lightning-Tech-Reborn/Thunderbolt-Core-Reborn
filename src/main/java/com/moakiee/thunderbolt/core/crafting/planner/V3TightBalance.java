package com.moakiee.thunderbolt.core.crafting.planner;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;

/**
 * Try the tight-inventory corner before branching. For example, a player can read the
 * amounts on a handful of competing patterns as simultaneous equations. Exact elimination
 * costs the same number of steps for a batch of one or a million. Surplus is legal, so
 * failure here never proves anything. The caller independently replays even integral answers.
 */
final class V3TightBalance {
    private V3TightBalance() {}

    static <K> long[] solve(PrimaryInputIndex<K> index, List<CraftPattern<K>> patterns,
            int[] order, int position, long[] balance, CraftPlannerV3.Budget budget) {
        int equations = order.length - position;
        if (equations > 128 || budget.remaining() <= 0) return null;
        int variables = 0, slots = 0;
        for (int i = position; i < order.length; i++) {
            int k = order[i];
            int first = index.patternStarts[k], end = index.patternStarts[k + 1];
            variables += end - first;
            slots += index.inputStarts[end] - index.inputStarts[first];
        }
        if (variables < 2 || variables > 24 || variables > equations) return null;
        // Charge the setup and elimination in the same 16-cell blocks as the integer
        // dictionary. Skip an unaffordable shortcut without denying cheaper branches.
        int cells = equations * (variables + 1) + slots;
        for (int c = 0; c < variables; c++) cells += (equations - c - 1) * (variables - c);
        int work = Java17Compat.ceilDiv(cells, 16);
        if (work > budget.remaining() || !budget.spend(work)) return null;
        var rows = new BigInteger[order.length][];
        int[] columns = new int[variables];
        for (int i = position; i < order.length; i++) {
            int k = order[i];
            rows[k] = new BigInteger[variables + 1];
            Arrays.fill(rows[k], BigInteger.ZERO);
            rows[k][variables] = BigInteger.valueOf(-balance[k]);
        }
        int column = 0;
        for (int i = position; i < order.length; i++) {
            int k = order[i];
            for (int p = index.patternStarts[k]; p < index.patternStarts[k + 1]; p++, column++) {
                columns[column] = p;
                var route = patterns.get(p);
                rows[k][column] = route.exactOutputAmount();
                for (int s = 0; s < route.inputs().size(); s++) {
                    var row = rows[index.inputKeys[index.inputStarts[p] + s]];
                    row[column] = row[column].subtract(route.inputs().get(s).exactAmount());
                }
            }
        }
        // Try tight raw materials first, then intermediate and target demand. Extra equations
        // need not hold as equalities: a plan with slack is checked against the actual inequalities.
        var matrix = new BigInteger[order.length - position][];
        for (int i = 0; i < matrix.length; i++) matrix[i] = rows[order[order.length - 1 - i]];
        long[] answer = eliminate(matrix, variables);
        if (answer == null) return null;
        long[] vector = new long[patterns.size()];
        for (int c = 0; c < variables; c++) {
            int p = columns[c];
            if (Sat.mul(answer[c], patterns.get(p).outputAmount()) >= Sat.SAT) return null;
            vector[p] = answer[c];
        }
        return vector;
    }

    // Fraction-free Gaussian elimination with row pivoting (Bareiss).
    private static long[] eliminate(BigInteger[][] a, int n) {
        BigInteger divisor = BigInteger.ONE;
        for (int c = 0; c < n; c++) {
            PlanningCancellation.check();
            int r = c;
            while (r < a.length && a[r][c].signum() == 0) r++;
            if (r == a.length) return null;
            var pivot = a[r];
            a[r] = a[c];
            a[c] = pivot;
            for (int i = c + 1; i < a.length; i++) {
                var row = a[i];
                for (int j = c + 1; j <= n; j++) {
                    row[j] = row[j].multiply(pivot[c]).subtract(row[c].multiply(pivot[j])).divide(divisor);
                }
            }
            divisor = pivot[c];
        }
        long[] x = new long[n];
        for (int i = n - 1; i >= 0; i--) {
            var rhs = a[i][n];
            for (int j = i + 1; j < n; j++) rhs = rhs.subtract(a[i][j].multiply(BigInteger.valueOf(x[j])));
            var qr = rhs.divideAndRemainder(a[i][i]);
            if (qr[1].signum() != 0 || qr[0].signum() < 0 || qr[0].bitLength() > 61) return null;
            x[i] = qr[0].longValueExact();
        }
        return x;
    }
}
