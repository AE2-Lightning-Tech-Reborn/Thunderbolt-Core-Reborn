package com.moakiee.thunderbolt.core.storage.big;

/** Whether the normal getAvailableStacks call can safely add to a populated counter. */
public interface SaturatingCollector {
    boolean thunderbolt$canAccumulateSaturated();
}
