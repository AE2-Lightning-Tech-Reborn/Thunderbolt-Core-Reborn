package com.moakiee.thunderbolt.core.crafting.algorithm.menu;

import net.minecraft.nbt.CompoundTag;

/** Settings belong to one execution host, including when another algorithm is selected. */
public record AutoLoopSettings(boolean enabled, int multiplier, boolean smart) {
    public static final AutoLoopSettings DEFAULT = new AutoLoopSettings(false, 64, true);
    public static final int MAX = 32767;

    public AutoLoopSettings(boolean enabled, int multiplier) {
        this(enabled, multiplier, false);
    }

    public AutoLoopSettings {
        if (multiplier < 1 || multiplier > MAX) throw new IllegalArgumentException("Invalid seed multiplier");
    }

    public void save(CompoundTag tag) {
        tag.putBoolean("AutoLoop", enabled);
        tag.putBoolean("AutoLoopManual", !smart);
        tag.putInt("AutoLoopMultiplier", multiplier);
    }

    public static AutoLoopSettings load(CompoundTag tag) {
        int limit = tag.getInt("AutoLoopMultiplier");
        if (limit < 1 || limit > MAX) return DEFAULT;
        return new AutoLoopSettings(tag.getBoolean("AutoLoop"), limit, !tag.getBoolean("AutoLoopManual"));
    }

    public interface Host {
        String autoLoopTranslationPrefix();
        AutoLoopSettings autoLoopSettings();
        void setAutoLoopSettings(AutoLoopSettings settings);
    }
}
