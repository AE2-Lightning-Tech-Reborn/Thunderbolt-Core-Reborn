package com.moakiee.thunderbolt.mixin.platform.eject;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

import com.moakiee.thunderbolt.core.eject.EjectEndpointIndex;

@Mixin(Level.class)
public abstract class EjectGhostBlockEntityMixin {
    @ModifyReturnValue(method = "getBlockEntity", at = @At("RETURN"))
    private BlockEntity thunderbolt$injectGhostBlockEntity(BlockEntity original, BlockPos pos) {
        return EjectEndpointIndex.resolveGhostBlockEntity(this, original, pos);
    }
}
