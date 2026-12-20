package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.List;

/** Java 17 compatibility helpers matching JDK 18-21 library semantics. */
public final class Java17Compat {
    private Java17Compat() {}

    public static int ceilDiv(int x, int y) {
        final int r = x / y;
        if ((x ^ y) >= 0 && (r * y != x)) {
            return r + 1;
        }
        return r;
    }

    public static long ceilDiv(long x, int y) {
        return ceilDiv(x, (long) y);
    }

    public static long ceilDiv(long x, long y) {
        final long r = x / y;
        if ((x ^ y) >= 0 && (r * y != x)) {
            return r + 1;
        }
        return r;
    }

    public static int clamp(long value, int min, int max) {
        if (min > max) throw new IllegalArgumentException(min + " > " + max);
        return (int) Math.min(max, Math.max(value, min));
    }

    public static double clamp(double value, double min, double max) {
        if (!(min < max)) {
            if (Double.isNaN(min)) throw new IllegalArgumentException("min is NaN");
            if (Double.isNaN(max)) throw new IllegalArgumentException("max is NaN");
            if (Double.compare(min, max) > 0) throw new IllegalArgumentException(min + " > " + max);
        }
        return Math.min(max, Math.max(value, min));
    }

    public static <T> T first(List<T> list) {
        return list.get(0);
    }

    public static <T> T last(List<T> list) {
        return list.get(list.size() - 1);
    }
}
