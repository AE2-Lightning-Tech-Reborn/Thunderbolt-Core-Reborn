package com.moakiee.thunderbolt.core.storage.big;

import java.util.concurrent.atomic.LongAdder;

/** Opt-in diagnostics for comparing mounted inventory paths in a test server. */
public final class StorageQueryStats {
    private static final boolean ENABLED = Boolean.getBoolean("thunderbolt.cellQueryStats");
    private static final LongAdder DIRECT = new LongAdder();
    private static final LongAdder BUFFERED = new LongAdder();
    private static final LongAdder SELECTED = new LongAdder();
    private static final LongAdder FULL = new LongAdder();
    private static volatile String lastUnsupported = "";

    private StorageQueryStats() {}

    public static void enumeration(boolean direct) {
        if (ENABLED) (direct ? DIRECT : BUFFERED).increment();
    }

    public static void unsupported(Object storage) {
        if (ENABLED) lastUnsupported = storage.getClass().getName();
    }

    static void query(boolean selected) {
        if (ENABLED) (selected ? SELECTED : FULL).increment();
    }

    public record Counts(long direct, long buffered, long selected, long full, String lastUnsupported) {}

    public static Counts counts() {
        return new Counts(DIRECT.sum(), BUFFERED.sum(), SELECTED.sum(), FULL.sum(), lastUnsupported);
    }
}
