package com.moakiee.thunderbolt.core.crafting.planner;

import java.lang.reflect.Field;

/** Set deterministic cutoffs at a planning checkpoint without sleeping. */
final class OptionalDeadlineAccess {
    private OptionalDeadlineAccess() {}

    static Long get() {
        return access(null);
    }

    static void set(long cutoff) {
        access(cutoff);
    }

    private static Long access(Long cutoff) {
        try {
            Field current = PlanningCancellation.class.getDeclaredField("CURRENT");
            current.setAccessible(true);
            Object limits = ((ThreadLocal<?>) current.get(null)).get();
            if (limits == null && cutoff == null) return null;
            Field field = limits.getClass().getDeclaredField("optionalDeadline");
            field.setAccessible(true);
            if (cutoff != null) field.set(limits, cutoff);
            return (Long) field.get(limits);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
