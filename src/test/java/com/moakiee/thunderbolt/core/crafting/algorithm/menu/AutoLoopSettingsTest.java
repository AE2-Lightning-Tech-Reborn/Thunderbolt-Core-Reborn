package com.moakiee.thunderbolt.core.crafting.algorithm.menu;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Test;

class AutoLoopSettingsTest {
    @Test
    void defaultsToDisabledAndInvalidValuesCannotEnableLoops() {
        var tag = new CompoundTag();
        assertEquals(new AutoLoopSettings(false, 64, true), AutoLoopSettings.load(tag));
        tag.putBoolean("AutoLoop", true);
        for (int invalid : new int[] {-1, 0, AutoLoopSettings.MAX + 1, Integer.MAX_VALUE}) {
            tag.putInt("AutoLoopMultiplier", invalid);
            assertEquals(AutoLoopSettings.DEFAULT, AutoLoopSettings.load(tag));
            assertThrows(IllegalArgumentException.class, () -> new AutoLoopSettings(true, invalid));
        }
    }

    @Test
    void modeAndRememberedLimitRoundTripIndependently() {
        var tag = new CompoundTag();
        for (var smart : new boolean[] {true, false}) {
            for (int limit : new int[] {1, 64, 32767}) {
                var settings = new AutoLoopSettings(true, limit, smart);
                settings.save(tag);
                assertEquals(settings, AutoLoopSettings.load(tag));
            }
        }
    }

    @Test
    void hostsPersistIndependentlyEvenWhenDisabled() {
        var first = new CompoundTag();
        var second = new CompoundTag();
        new AutoLoopSettings(true, AutoLoopSettings.MAX).save(first);
        new AutoLoopSettings(false, 1).save(second);
        assertEquals(new AutoLoopSettings(true, AutoLoopSettings.MAX), AutoLoopSettings.load(first));
        assertEquals(new AutoLoopSettings(false, 1), AutoLoopSettings.load(second));
    }
}
