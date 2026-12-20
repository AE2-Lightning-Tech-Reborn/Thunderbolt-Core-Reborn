package com.moakiee.thunderbolt.mixin.ae2.client;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import appeng.client.gui.widgets.CPUSelectionList;
import appeng.menu.me.crafting.CraftingStatusMenu;

import com.moakiee.thunderbolt.core.storage.InfiniteCpuStorageFormat;

@Mixin(value = CPUSelectionList.class, remap = false)
public abstract class CPUSelectionListStorageMixin {
    // AE2 19.2.18 uses Tooltips.getByteAmount, already handled by TooltipsByteAmountMixin.
    @ModifyReturnValue(method = "formatStorage", at = @At("RETURN"), require = 0)
    private String thunderbolt$formatInfiniteStorage(
            String original,
            CraftingStatusMenu.CraftingCpuListEntry cpu) {
        String formatted = InfiniteCpuStorageFormat.format(cpu.storage());
        return formatted != null ? formatted : original;
    }
}
