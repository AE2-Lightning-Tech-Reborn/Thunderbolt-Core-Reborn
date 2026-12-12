package com.moakiee.thunderbolt.core.crafting.planner.flow;

import com.google.common.collect.Maps;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPattern;
import com.moakiee.thunderbolt.core.crafting.planner.PlanningCancellation;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/** Positive raw-material weights for an ordinary DAG, including fractional costs of batch outputs. */
public final class RawResourcePotential {
    private static final int MAX_BITS = 256;

    /** Exact non-negative rational with a primitive long fast path and transparent BigInteger fallback. */
    private static final class Cost {
        final long numL;
        final long denL;
        final BigInteger numB;
        final BigInteger denB;

        private Cost(long num, long den) {
            if (num == 0L) {
                this.numL = 0L;
                this.denL = 1L;
            } else if (den == 1L) {
                this.numL = num;
                this.denL = 1L;
            } else {
                long g = gcd(num, den);
                this.numL = num / g;
                this.denL = den / g;
            }
            this.numB = null;
            this.denB = null;
        }

        private Cost(BigInteger numerator, BigInteger denominator) {
            if (!denominator.equals(BigInteger.ONE)) {
                BigInteger gcd = numerator.gcd(denominator);
                numerator = numerator.divide(gcd);
                denominator = denominator.divide(gcd);
            }
            if (numerator.bitLength() <= 62 && denominator.bitLength() <= 62) {
                this.numL = numerator.longValue();
                this.denL = denominator.longValue();
                this.numB = null;
                this.denB = null;
            } else {
                this.numL = -1L;
                this.denL = -1L;
                this.numB = numerator;
                this.denB = denominator;
            }
        }

        boolean isSmall() { return numB == null; }
        boolean isZero() { return numB == null ? numL == 0L : numB.signum() == 0; }
        BigInteger numerator() { return numB != null ? numB : BigInteger.valueOf(numL); }
        BigInteger denominator() { return denB != null ? denB : BigInteger.valueOf(denL); }

        Cost add(Cost other, long copies) {
            if (isZero() && copies == 1L) return other;
            if (other.isZero() || copies == 0L) return this;
            if (numB == null && other.numB == null) {
                if (denL == other.denL) {
                    if (Math.multiplyHigh(other.numL, copies) == 0L) {
                        long prod = other.numL * copies;
                        if (prod >= 0L && Long.MAX_VALUE - numL >= prod) {
                            return new Cost(numL + prod, denL);
                        }
                    }
                } else {
                    long g = gcd(denL, other.denL);
                    long d1 = denL / g;
                    long d2 = other.denL / g;
                    if (Math.multiplyHigh(d1, other.denL) == 0L
                            && Math.multiplyHigh(numL, d2) == 0L
                            && Math.multiplyHigh(other.numL, copies) == 0L) {
                        long newDen = d1 * other.denL;
                        long lhs = numL * d2;
                        long oc = other.numL * copies;
                        if (newDen > 0L && lhs >= 0L && oc >= 0L && Math.multiplyHigh(oc, d1) == 0L) {
                            long rhs = oc * d1;
                            if (rhs >= 0L && Long.MAX_VALUE - lhs >= rhs) {
                                return new Cost(lhs + rhs, newDen);
                            }
                        }
                    }
                }
            }
            BigInteger n1 = numerator(), d1 = denominator();
            BigInteger n2 = other.numerator(), d2 = other.denominator();
            if (d1.equals(d2)) {
                return new Cost(n1.add(n2.multiply(BigInteger.valueOf(copies))), d1);
            }
            return new Cost(n1.multiply(d2).add(n2.multiply(BigInteger.valueOf(copies)).multiply(d1)),
                    d1.multiply(d2));
        }

        Cost divide(long divisor) {
            if (divisor == 1L || isZero()) return this;
            if (numB == null) {
                long g = gcd(numL, divisor);
                long n = numL / g;
                long d = divisor / g;
                if (Math.multiplyHigh(denL, d) == 0L) {
                    long newDen = denL * d;
                    if (newDen > 0L) return new Cost(n, newDen);
                }
            }
            return new Cost(numerator(), denominator().multiply(BigInteger.valueOf(divisor)));
        }

        boolean lessThan(Cost other) {
            if (numB == null && other.numB == null) {
                if (denL == other.denL) return numL < other.numL;
                long lh = Math.multiplyHigh(numL, other.denL);
                long rh = Math.multiplyHigh(other.numL, denL);
                if (lh != rh) return lh < rh;
                return Long.compareUnsigned(numL * other.denL, other.numL * denL) < 0;
            }
            BigInteger d1 = denominator(), d2 = other.denominator();
            if (d1.equals(d2)) return numerator().compareTo(other.numerator()) < 0;
            return numerator().multiply(d2).compareTo(other.numerator().multiply(d1)) < 0;
        }

        boolean tooWide() {
            return numB != null && (numB.bitLength() > MAX_BITS || denB.bitLength() > MAX_BITS);
        }

        private static long gcd(long a, long b) {
            while (b != 0L) {
                long t = a % b;
                a = b;
                b = t;
            }
            return a;
        }
    }

    private static final Cost ZERO_COST = new Cost(0L, 1L);
    private static final Cost UNIT_COST = new Cost(1L, 1L);

    private RawResourcePotential() { }

    /** Empty means the optional bound is unavailable. The order must put consumers before producers. */
    public static <K> Map<K, BigInteger> weights(List<K> order, Map<K, List<CraftPattern<K>>> producers) {
        int n = order.size();
        var costs = Maps.<K, Cost>newHashMapWithExpectedSize(n);
        long scaleL = 1L;
        BigInteger scaleB = null;
        for (int i = n - 1; i >= 0; i--) {
            PlanningCancellation.check();
            K item = order.get(i);
            var routes = producers.getOrDefault(item, List.of());
            Cost best = routes.isEmpty() ? UNIT_COST : null;
            for (int r = 0, rSize = routes.size(); r < rSize; r++) {
                var route = routes.get(r);
                if (!route.byproducts().isEmpty()) return Map.of();
                Cost sum = ZERO_COST;
                var inputs = route.inputs();
                for (int s = 0, sSize = inputs.size(); s < sSize; s++) {
                    var input = inputs.get(s);
                    Cost cost = costs.get(input.key());
                    if (cost == null || input.returned() || input.remainder() != null
                            || input.reusableStockSource() != null) return Map.of();
                    sum = sum.add(cost, input.amount());
                    if (sum.tooWide()) return Map.of();
                }
                sum = sum.divide(route.outputAmount());
                if (sum.tooWide()) return Map.of();
                if (best == null || sum.lessThan(best)) best = sum;
            }
            costs.put(item, best);
            if (best.isSmall()) {
                long den = best.denL;
                if (den != 1L) {
                    if (scaleB == null) {
                        if (scaleL != den) {
                            long step = scaleL / Cost.gcd(scaleL, den);
                            if (Math.multiplyHigh(step, den) == 0L && step * den > 0L) {
                                scaleL = step * den;
                            } else {
                                scaleB = BigInteger.valueOf(step).multiply(BigInteger.valueOf(den));
                            }
                        }
                    } else {
                        BigInteger denB = BigInteger.valueOf(den);
                        if (!scaleB.equals(denB))
                            scaleB = scaleB.divide(scaleB.gcd(denB)).multiply(denB);
                    }
                }
            } else {
                BigInteger denB = best.denB;
                if (!denB.equals(BigInteger.ONE)) {
                    if (scaleB == null) scaleB = BigInteger.valueOf(scaleL);
                    if (!scaleB.equals(denB))
                        scaleB = scaleB.divide(scaleB.gcd(denB)).multiply(denB);
                }
            }
            if (scaleB != null && scaleB.bitLength() > MAX_BITS) return Map.of();
        }
        var weights = Maps.<K, BigInteger>newHashMapWithExpectedSize(n);
        if (scaleB == null) {
            for (int i = 0; i < n; i++) {
                PlanningCancellation.check();
                K item = order.get(i);
                Cost cost = costs.get(item);
                // scaleB == null guarantees every best.denL divides scaleL, hence every cost is small.
                long factor = cost.denL == 1L ? scaleL : scaleL / cost.denL;
                BigInteger weight;
                if (factor == 1L) weight = BigInteger.valueOf(cost.numL);
                else if (cost.numL == 1L) weight = BigInteger.valueOf(factor);
                else if (Math.multiplyHigh(cost.numL, factor) == 0L && cost.numL * factor >= 0L)
                    weight = BigInteger.valueOf(cost.numL * factor);
                else weight = BigInteger.valueOf(cost.numL).multiply(BigInteger.valueOf(factor));
                if (weight.bitLength() > MAX_BITS) return Map.of();
                weights.put(item, weight);
            }
        } else {
            for (int i = 0; i < n; i++) {
                PlanningCancellation.check();
                K item = order.get(i);
                Cost cost = costs.get(item);
                BigInteger den = cost.denominator();
                BigInteger num = cost.numerator();
                BigInteger factor = den.equals(BigInteger.ONE) ? scaleB : scaleB.divide(den);
                BigInteger weight = factor.equals(BigInteger.ONE) ? num
                        : num.equals(BigInteger.ONE) ? factor : num.multiply(factor);
                if (weight.bitLength() > MAX_BITS) return Map.of();
                weights.put(item, weight);
            }
        }
        return Map.copyOf(weights);
    }
}
