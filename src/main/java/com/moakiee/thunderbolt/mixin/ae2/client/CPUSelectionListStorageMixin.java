package com.moakiee.thunderbolt.mixin.ae2.client;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import org.spongepowered.asm.mixin.Mixin;

import appeng.client.gui.widgets.CPUSelectionList;
import appeng.menu.me.crafting.CraftingStatusMenu;

import com.moakiee.thunderbolt.core.storage.InfiniteCpuStorageFormat;

// GTLCore cancels formatStorage at HEAD (priority 1000). Wrapping the method composes around
// GTLCore's compact formatting for finite sizes while restoring ∞ for Long.MAX_VALUE.
@Mixin(value = CPUSelectionList.class, priority = 1100, remap = false)
public abstract class CPUSelectionListStorageMixin {
    // AE2 versions without this formatter use TooltipsByteAmountMixin instead.
    @WrapMethod(method = "formatStorage", require = 0)
    private String thunderbolt$formatInfiniteStorage(
            CraftingStatusMenu.CraftingCpuListEntry cpu,
            Operation<String> original) {
        String formatted = InfiniteCpuStorageFormat.format(cpu.storage());
        return formatted != null ? formatted : original.call(cpu);
    }
}
