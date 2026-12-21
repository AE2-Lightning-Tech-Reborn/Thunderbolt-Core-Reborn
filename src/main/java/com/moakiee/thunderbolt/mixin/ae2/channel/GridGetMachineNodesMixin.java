package com.moakiee.thunderbolt.mixin.ae2.channel;

import com.google.common.collect.SetMultimap;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import appeng.api.networking.IGridNode;
import appeng.blockentity.networking.ControllerBlockEntity;
import appeng.me.Grid;

import com.moakiee.thunderbolt.core.channel.ControllerMachineNodeLookup;

// AE2 classes have no obfuscation mappings in the Forge dev environment — remap must be off.
@Mixin(value = Grid.class, remap = false)
public abstract class GridGetMachineNodesMixin {

    @Shadow
    @Final
    private SetMultimap<Class<?>, IGridNode> machines;

    @ModifyReturnValue(method = "getMachineClasses", at = @At("RETURN"))
    private Iterable<Class<?>> thunderbolt$normalizeControllerMachineClasses(Iterable<Class<?>> original) {
        if (!ControllerMachineNodeLookup.hasRegisteredSourceNodes(this.machines.asMap())) {
            return original;
        }

        return ControllerMachineNodeLookup.normalizedMachineClasses(original);
    }

    @ModifyReturnValue(method = "getMachineNodes", at = @At("RETURN"))
    private Iterable<IGridNode> thunderbolt$includeOverloadedControllersForControllerQueries(
            Iterable<IGridNode> original, Class<?> machineClass) {
        if (machineClass != ControllerBlockEntity.class) {
            return original;
        }

        var machineMap = this.machines.asMap();
        if (!ControllerMachineNodeLookup.hasRegisteredSourceNodes(machineMap)) {
            return original;
        }

        return ControllerMachineNodeLookup.appendControllerNodes(original, machineMap);
    }
}
