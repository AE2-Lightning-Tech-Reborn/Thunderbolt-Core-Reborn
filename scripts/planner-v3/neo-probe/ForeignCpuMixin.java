package local.tbprobe.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import appeng.api.networking.crafting.ICraftingCPU;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.networking.crafting.ICraftingRequester;
import appeng.api.networking.crafting.ICraftingSubmitResult;
import appeng.api.networking.security.IActionSource;
import appeng.me.service.CraftingService;
import local.tbprobe.MixedPool;

/** A CPU add-on may accept its own explicit target after AE2 has picked a fallback. */
@Mixin(value = CraftingService.class, remap = false, priority = 900)
abstract class ForeignCpuMixin {
    @Inject(method = "submitJob", cancellable = true, at = @At(value = "INVOKE",
            target = "Lappeng/me/cluster/implementations/CraftingCPUCluster;submitJob"
                    + "(Lappeng/api/networking/IGrid;Lappeng/api/networking/crafting/ICraftingPlan;"
                    + "Lappeng/api/networking/security/IActionSource;Lappeng/api/networking/crafting/ICraftingRequester;)"
                    + "Lappeng/api/networking/crafting/ICraftingSubmitResult;"))
    private void tbprobe$claimForeignJob(ICraftingPlan job, ICraftingRequester requester, ICraftingCPU target,
            boolean prioritizePower, IActionSource source, CallbackInfoReturnable<ICraftingSubmitResult> cir) {
        if (target instanceof MixedPool.ForeignCpu foreign) {
            var result = foreign.claim(job);
            if (result != null) cir.setReturnValue(result);
        }
    }
}
