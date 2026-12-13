package com.moakiee.thunderbolt.core.crafting.algorithm.menu;

import net.minecraft.nbt.CompoundTag;

/** Settings belong to one execution host, including when another algorithm is selected. */
public record AutoLoopSettings(boolean enabled, int multiplier) {
    public static final AutoLoopSettings DEFAULT = new AutoLoopSettings(false, 64);
    public static final int MAX = 32767;

    public AutoLoopSettings {
        if (multiplier < 1 || multiplier > MAX) throw new IllegalArgumentException("Invalid seed multiplier");
    }

    public void save(CompoundTag tag) {
        tag.putBoolean("AutoLoop", enabled);
        tag.putInt("AutoLoopMultiplier", multiplier);
    }

    public static AutoLoopSettings load(CompoundTag tag) {
        int limit = tag.getInt("AutoLoopMultiplier");
        return limit < 1 || limit > MAX ? DEFAULT : new AutoLoopSettings(tag.getBoolean("AutoLoop"), limit);
    }

    public interface Host {
        String autoLoopTranslationPrefix();
        AutoLoopSettings autoLoopSettings();
        void setAutoLoopSettings(AutoLoopSettings settings);
    }
}
