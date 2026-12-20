package com.moakiee.thunderbolt.mixin.ae2.crafting;

import java.util.Map;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import appeng.api.crafting.IPatternDetails;
import appeng.crafting.CraftingLink;
import appeng.crafting.execution.ElapsedTimeTracker;
import appeng.crafting.inv.ListCraftingInventory;

@Mixin(targets = "appeng.crafting.execution.ExecutingCraftingJob", remap = false)
public interface ExecutingCraftingJobAccessor {
    @Accessor("waitingFor")
    ListCraftingInventory getWaitingFor();

    @Accessor("timeTracker")
    ElapsedTimeTracker getTimeTracker();

    @Accessor("link")
    CraftingLink getLink();

    @Accessor("tasks")
    Map<IPatternDetails, ?> getTasks();
}
