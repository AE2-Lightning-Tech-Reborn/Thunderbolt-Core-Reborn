package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Integer bound propagation for a small projected bill. A proposal still needs exact verification. */
final class V3BatchPresolve {
    private V3BatchPresolve() {}

    static long gcd(long a, long b) {
        while (b != 0) {
            long remainder = a % b;
            a = b;
            b = remainder;
        }
        return a;
    }

    static <K> Map<K, Long> bill(CraftPattern<K> p) {
        var amounts = new LinkedHashMap<K, Long>();
        for (var slot : p.inputs()) amounts.merge(slot.key(), slot.amount(), Sat::add);
        return amounts;
    }

    /** A band on net supply, in the same units on both sides of a conversion. */
    record Band<K>(CraftPattern<K> supplier, long gain, CraftPattern<K> consumer, long loss, long min, long max) {
        static <K> Band<K> batch(CraftPattern<K> p, long n) {
            return new Band<>(p, 1, null, 0, n, n);
        }

        boolean write(double[] lower, double[] upper, Map<CraftPattern<K>, Integer> columns) {
            Integer source = columns.get(supplier);
            Integer sink = consumer == null ? null : columns.get(consumer);
            if (source == null || consumer != null && sink == null || supplier == consumer
                    || min < 0 || max < min || max > V3CandidateBalance.MAX_INPUT
                    || gain <= 0 || gain > V3CandidateBalance.MAX_INPUT
                    || loss < 0 || loss > V3CandidateBalance.MAX_INPUT || consumer == null && loss != 0) return false;
            lower[0] = -min;
            upper[0] = max;
            lower[source] = gain;
            upper[source] = -gain;
            if (sink != null) {
                lower[sink] = -loss;
                upper[sink] = loss;
            }
            return true;
        }
    }

    /** An optional startup estimate for mixed lots. Only replay can establish actual funding. */
    record Funding<K>(long stock, Map<CraftPattern<K>, Double> net, CraftPattern<K> remainder,
            List<CraftPattern<K>> outlets) {
        int rows() { return outlets.isEmpty() ? 1 : 2; }

        boolean write(double[][] table, int start, Map<CraftPattern<K>, Integer> columns,
                CraftPlannerV3.Budget budget) {
            if (!budget.spend(net.size() + outlets.size())) return false;
            if (stock < 0 || stock > V3CandidateBalance.MAX_INPUT) return false;
            var row = table[start];
            row[0] = stock;
            for (var term : net.entrySet()) {
                var id = columns.get(term.getKey());
                if (id == null || !(Math.abs(term.getValue()) <= V3CandidateBalance.MAX_INPUT)) return false;
                row[id] = term.getValue();
            }
            // Keep a link to the other stock replenishment that made
            // the first solution work, without fixing its lot count.
            if (!outlets.isEmpty()) {
                var active = table[start + 1];
                active[0] = -1;
                for (var p : outlets) {
                    var id = columns.get(p);
                    if (id == null) return false;
                    active[id] = 1;
                }
            }
            return true;
        }

        int priority(CraftPattern<K> p) {
            if (p.byproducts().isEmpty()) return 0;
            return net.getOrDefault(p, 0.0) < 0 ? 2 : 1;
        }
    }

    /**
     * For b+A*x >= 0, maximize every term except one over its current interval.
     * The remaining term gives a necessary integer bound. When both bounds meet,
     * substitute the constant and keep the original pattern for replay.
     */
    static <K> boolean reduce(double[][] table, List<CraftPattern<K>> patterns,
            Map<CraftPattern<K>, Long> fixed, CraftPlannerV3.Budget budget) {
        int n = table[0].length;
        var low = new double[n];
        var high = new double[n];
        Arrays.fill(high, Double.POSITIVE_INFINITY);
        for (int pass = 0; pass < n; pass++) {
            PlanningCancellation.check();
            if (!budget.spend(Java17Compat.ceilDiv(n * table.length, 128))) return false;
            boolean changed = false;
            for (int r = 1; r < table.length; r++) {
                var row = table[r];
                double slack = row[0];
                int open = 0;
                for (int k = 1; k < n; k++) {
                    double a = row[k];
                    if (a < 0) slack += a * low[k];
                    else if (a > 0) {
                        if (Double.isInfinite(high[k])) {
                            if (open != 0) {
                                open = -1;
                                break;
                            }
                            open = k;
                        } else slack += a * high[k];
                    }
                }
                if (open < 0) continue;
                if (!Double.isFinite(slack) || open == 0 && slack < 0) return false;
                int first = open == 0 ? 1 : open;
                int limit = open == 0 ? n : open + 1;
                for (int k = first; k < limit; k++) {
                    double a = row[k];
                    if (a > 0) {
                        double bound = Math.ceil((open == 0 ? high[k] : 0) - slack / a);
                        if (bound > low[k]) {
                            low[k] = bound;
                            changed = true;
                        }
                    } else if (a < 0) {
                        double bound = Math.floor(low[k] - slack / a);
                        if (bound < high[k]) {
                            high[k] = bound;
                            changed = true;
                        }
                    }
                    if (low[k] > high[k] || low[k] > V3CandidateBalance.MAX_INPUT) return false;
                }
            }
            if (!changed) break;
        }
        for (int k = 1; k < n; k++) {
            if (low[k] != high[k]) continue;
            for (int r = 1; r < table.length; r++) {
                table[r][0] += low[k] * table[r][k];
                table[r][k] = 0;
            }
            if (k <= patterns.size()) fixed.put(patterns.get(k - 1), (long) low[k]);
        }
        return true;
    }
}
