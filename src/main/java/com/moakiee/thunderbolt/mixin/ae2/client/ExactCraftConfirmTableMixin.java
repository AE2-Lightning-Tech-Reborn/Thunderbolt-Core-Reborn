package com.moakiee.thunderbolt.mixin.ae2.client;

import java.util.List;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import org.spongepowered.asm.mixin.Mixin;

import appeng.client.gui.me.crafting.CraftConfirmTableRenderer;
import appeng.menu.me.crafting.CraftingPlanSummaryEntry;
import net.minecraft.network.chat.Component;

import com.moakiee.thunderbolt.ae2.crafting.ExactPlanPresentation;

@Mixin(value = CraftConfirmTableRenderer.class, remap = false)
public abstract class ExactCraftConfirmTableMixin {
    @WrapMethod(method = "getEntryDescription(Lappeng/menu/me/crafting/CraftingPlanSummaryEntry;)Ljava/util/List;")
    private List<Component> thunderbolt$describe(
            CraftingPlanSummaryEntry entry, Operation<List<Component>> original) {
        var lines = ExactPlanPresentation.describe(entry, false);
        return lines != null ? lines : original.call(entry);
    }

    @WrapMethod(method = "getEntryTooltip(Lappeng/menu/me/crafting/CraftingPlanSummaryEntry;)Ljava/util/List;")
    private List<Component> thunderbolt$tooltip(
            CraftingPlanSummaryEntry entry, Operation<List<Component>> original) {
        var lines = ExactPlanPresentation.describe(entry, true);
        return lines != null ? lines : original.call(entry);
    }
}
