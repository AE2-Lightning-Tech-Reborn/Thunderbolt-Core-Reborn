package com.moakiee.thunderbolt.mixin.ae2.crafting;

import appeng.api.networking.crafting.ICraftingCPU;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.networking.crafting.ICraftingRequester;
import appeng.api.networking.crafting.ICraftingSubmitResult;
import appeng.api.networking.security.IActionSource;
import appeng.crafting.execution.CraftingSubmitResult;
import appeng.me.cluster.implementations.CraftingCPUCluster;
import appeng.me.service.CraftingService;
import com.llamalad7.mixinextras.sugar.Local;
import com.moakiee.thunderbolt.core.crafting.planner.PlanningMetadataStore;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Mixin 0.8.5 on Forge 1.20.1 does not support {@code @Inject(order = ...)}.
 * Use a dedicated priority-1500 mixin so owning third-party add-ons claim explicit targets first.
 */
@Mixin(value = CraftingService.class, priority = 1500, remap = false)
public abstract class NativeCraftingSubmitGuardMixin {
    @Inject(
            method = "submitJob",
            at = @At(value = "INVOKE",
                    target = "Lappeng/me/cluster/implementations/CraftingCPUCluster;submitJob"
                            + "(Lappeng/api/networking/IGrid;Lappeng/api/networking/crafting/ICraftingPlan;"
                            + "Lappeng/api/networking/security/IActionSource;"
                            + "Lappeng/api/networking/crafting/ICraftingRequester;)"
                            + "Lappeng/api/networking/crafting/ICraftingSubmitResult;"),
            cancellable = true)
    private void thunderbolt$guardNativeSubmission(ICraftingPlan job, ICraftingRequester requester,
            ICraftingCPU target, boolean prioritizePower, IActionSource source,
            CallbackInfoReturnable<ICraftingSubmitResult> cir, @Local CraftingCPUCluster selected) {
        if (target != null && selected.getClass() == CraftingCPUCluster.class && PlanningMetadataStore.blocksNative(job)) {
            cir.setReturnValue(CraftingSubmitResult.CPU_OFFLINE);
        }
    }
}
