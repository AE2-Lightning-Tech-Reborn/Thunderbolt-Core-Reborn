package com.moakiee.thunderbolt.mixin.compat.neoeco;

import appeng.api.networking.IGrid;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.moakiee.thunderbolt.api.crafting.PlanningRequest;
import com.moakiee.thunderbolt.core.crafting.planner.ThunderboltV2PlanningEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/** NeoEco can add capture directly on V2, hiding the inherited loop capture.
 * Run on that merged method when present. Builds without the hook need no injection. */
@Mixin(value = ThunderboltV2PlanningEngine.class, priority = 1100, remap = false)
abstract class NeoEcoV2CaptureMixin {
    @Shadow abstract Object withLoopCapture(Object input, IGrid grid, PlanningRequest request);

    @ModifyReturnValue(method = "capture(Lappeng/api/networking/IGrid;"
            + "Lcom/moakiee/thunderbolt/api/crafting/PlanningRequest;)Ljava/lang/Object;",
            at = @At("RETURN"), require = 0)
    private Object thunderbolt$keepLoopCapture(Object input, IGrid grid, PlanningRequest request) {
        return withLoopCapture(input, grid, request);
    }
}
