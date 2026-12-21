package com.moakiee.thunderbolt.mixin.ae2.client;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import org.spongepowered.asm.mixin.Mixin;

import appeng.core.localization.Tooltips;

@Mixin(value = Tooltips.class, remap = false)
public abstract class TooltipsByteAmountMixin {
    private TooltipsByteAmountMixin() {
    }

    @WrapMethod(method = "getByteAmount")
    private static Tooltips.Amount thunderbolt$getInfiniteByteAmount(
            long amount,
            Operation<Tooltips.Amount> original) {
        if (amount == Long.MAX_VALUE) {
            return new Tooltips.Amount("∞", "");
        }
        return original.call(amount);
    }
}
