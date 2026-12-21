package com.moakiee.thunderbolt.mixin.ae2.channel;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.moakiee.thunderbolt.core.channel.BorrowedCapacityCalculator;
import com.moakiee.thunderbolt.api.channel.ChannelSourceRegistry;
import com.moakiee.thunderbolt.core.channel.HighCapacityChannelSupport;
import com.moakiee.thunderbolt.core.channel.HighCapacitySubtreeNode;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import appeng.api.networking.IGridNode;
import appeng.blockentity.networking.ControllerBlockEntity;
import appeng.me.GridNode;
import appeng.me.pathfinding.IPathItem;

// AE2 classes have no obfuscation mappings in the Forge dev environment — remap must be off.
@Mixin(value = GridNode.class, remap = false)
public abstract class GridNodeMaxChannelsMixin implements HighCapacitySubtreeNode {

    @Shadow int usedChannels;

    @Unique
    private boolean thunderbolt$inHighCapacitySubtree;

    @Override
    public boolean thunderbolt$isInHighCapacitySubtree() {
        return thunderbolt$inHighCapacitySubtree;
    }

    @Override
    public void thunderbolt$setUsedChannels(int channels) {
        this.usedChannels = channels;
    }

    /**
     * Propagate the high-capacity-subtree flag down the BFS tree.
     */
    @Inject(method = "setControllerRoute", at = @At("HEAD"))
    private void thunderbolt$propagateSubtreeFlag(IPathItem route, CallbackInfo ci) {
        var parentPathItem = route.getControllerRoute();
        if (!(parentPathItem instanceof GridNode parent)) {
            thunderbolt$inHighCapacitySubtree = false;
            return;
        }

        var parentOwner = parent.getOwner();
        if (parentOwner instanceof ControllerBlockEntity) {
            thunderbolt$inHighCapacitySubtree = ChannelSourceRegistry.isChannelSource(parentOwner);
        } else if (parent instanceof HighCapacitySubtreeNode marker) {
            thunderbolt$inHighCapacitySubtree = marker.thunderbolt$isInHighCapacitySubtree();
        } else {
            thunderbolt$inHighCapacitySubtree = false;
        }
    }

    /**
     * During the DFS pass, return the max-flow value for nodes belonging to the
     * max-flow network; all other nodes follow AE2's normal bottom-up propagation.
     */
    @WrapMethod(method = "propagateChannelsUpwards")
    private int thunderbolt$useFlowForPropagation(boolean consumesChannel, Operation<Integer> original) {
        var networkNodes = BorrowedCapacityCalculator.activeNetworkNodes;
        if (networkNodes != null) {
            var self = (IGridNode) (GridNode) (Object) this;
            if (networkNodes.contains(self)) {
                return BorrowedCapacityCalculator.activeNodeFlow.getInt(self);
            }
        }
        return original.call(consumesChannel);
    }

    @ModifyReturnValue(method = "getMaxChannels", at = @At("RETURN"))
    private int thunderbolt$capacitySourcesChannelCapacity(int original) {
        if (original <= 0 || original == Integer.MAX_VALUE) {
            return original;
        }

        var self = (GridNode) (Object) this;
        var owner = HighCapacityChannelSupport.tryGetOwner(self);
        if (!HighCapacityChannelSupport.is128ChannelOwner(owner)) {
            return original;
        }

        if (ChannelSourceRegistry.isChannelSource(owner) || thunderbolt$inHighCapacitySubtree) {
            return Math.max(original, Integer.MAX_VALUE / 2);
        }

        return original;
    }
}
