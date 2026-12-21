package com.moakiee.thunderbolt.mixin.ae2.channel;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.moakiee.thunderbolt.core.channel.BorrowedCapacityCalculator;
import com.moakiee.thunderbolt.core.channel.HighCapacityChannelSupport;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import appeng.me.GridConnection;

// AE2 classes have no obfuscation mappings in the Forge dev environment — remap must be off.
@Mixin(value = GridConnection.class, remap = false)
public abstract class GridConnectionMaxChannelsMixin {

    @ModifyReturnValue(method = "getMaxChannels", at = @At("RETURN"))
    private int thunderbolt$use128ChannelsForOwnConnections(int original) {
        if (original == Integer.MAX_VALUE) {
            return original;
        }

        var self = (GridConnection) (Object) this;
        var ownerA = HighCapacityChannelSupport.tryGetOwner(self.a());
        var ownerB = HighCapacityChannelSupport.tryGetOwner(self.b());

        if (!HighCapacityChannelSupport.is128ChannelConnection(ownerA, ownerB)) {
            return original;
        }

        return Math.max(original, Integer.MAX_VALUE / 2);
    }

    /**
     * During the DFS pass, return the exact per-connection flow from Dinic's max-flow result
     * for connections belonging to the max-flow network; all other connections follow AE2's
     * normal propagation path.
     */
    @WrapMethod(method = "propagateChannelsUpwards()I")
    private int thunderbolt$useFlowForConnectionPropagation(Operation<Integer> original) {
        var connFlow = BorrowedCapacityCalculator.activeConnectionFlow;
        var networkNodes = BorrowedCapacityCalculator.activeNetworkNodes;
        if (connFlow != null && networkNodes != null) {
            var self = (GridConnection) (Object) this;
            if (networkNodes.contains(self.a()) || networkNodes.contains(self.b())) {
                return connFlow.getInt(self);
            }
        }
        return original.call();
    }
}
