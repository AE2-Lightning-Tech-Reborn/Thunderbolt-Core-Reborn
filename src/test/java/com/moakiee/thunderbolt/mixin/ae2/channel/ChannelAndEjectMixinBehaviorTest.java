package com.moakiee.thunderbolt.mixin.ae2.channel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import appeng.me.GridNode;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.moakiee.thunderbolt.core.channel.BorrowedCapacityCalculator;
import com.moakiee.thunderbolt.mixin.platform.eject.EjectGhostBlockEntityMixin;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.fml.loading.LoadingModList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

final class ChannelAndEjectMixinBehaviorTest {
    static {
        LoadingModList.of(List.of(), List.of(), List.of(), List.of(), Map.of());
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final class GridConnectionProbe extends GridConnectionMaxChannelsMixin {
    }

    private static final class GridNodeProbe extends GridNodeMaxChannelsMixin {
    }

    private static final class PathingCalcProbe extends PathingCalculationCapMixin {
    }

    private static final class EjectGhostProbe extends EjectGhostBlockEntityMixin {
    }

    @AfterEach
    void tearDown() {
        BorrowedCapacityCalculator.clearActiveData();
    }

    @Test
    void gridConnectionAndNodeMaxChannelsPreserveInfiniteAndZeroCaps() throws Exception {
        var connMethod = GridConnectionMaxChannelsMixin.class.getDeclaredMethod(
                "thunderbolt$use128ChannelsForOwnConnections", int.class);
        connMethod.setAccessible(true);
        var connProbe = new GridConnectionProbe();
        assertEquals(Integer.MAX_VALUE, (int) connMethod.invoke(connProbe, Integer.MAX_VALUE));

        var nodeMethod = GridNodeMaxChannelsMixin.class.getDeclaredMethod(
                "thunderbolt$capacitySourcesChannelCapacity", int.class);
        nodeMethod.setAccessible(true);
        var nodeProbe = new GridNodeProbe();
        assertEquals(0, (int) nodeMethod.invoke(nodeProbe, 0));
        assertEquals(Integer.MAX_VALUE, (int) nodeMethod.invoke(nodeProbe, Integer.MAX_VALUE));
    }

    @Test
    void propagationWrappersDelegateWhenMaxFlowIsInactive() throws Exception {
        BorrowedCapacityCalculator.clearActiveData();

        var connProp = GridConnectionMaxChannelsMixin.class.getDeclaredMethod(
                "thunderbolt$useFlowForConnectionPropagation", Operation.class);
        connProp.setAccessible(true);
        var connCalled = new AtomicBoolean(false);
        assertEquals(7, (int) connProp.invoke(new GridConnectionProbe(), (Operation<Integer>) args -> {
            connCalled.set(true);
            return 7;
        }));
        assertTrue(connCalled.get());

        var nodeProp = GridNodeMaxChannelsMixin.class.getDeclaredMethod(
                "thunderbolt$useFlowForPropagation", boolean.class, Operation.class);
        nodeProp.setAccessible(true);
        var nodeCalled = new AtomicBoolean(false);
        assertEquals(12, (int) nodeProp.invoke(new GridNodeProbe(), true, (Operation<Integer>) args -> {
            nodeCalled.set(true);
            assertEquals(true, args[0]);
            return 12;
        }));
        assertTrue(nodeCalled.get());
    }

    @Test
    void pathingCalculationTryUseChannelAndChannelsInUseComposeCorrectly() throws Exception {
        var probe = new PathingCalcProbe();
        var tryUse = PathingCalculationCapMixin.class.getDeclaredMethod(
                "thunderbolt$skipAllDevices", GridNode.class, Operation.class);
        tryUse.setAccessible(true);
        var channelsInUse = PathingCalculationCapMixin.class.getDeclaredMethod(
                "thunderbolt$overrideChannelsInUse", int.class);
        channelsInUse.setAccessible(true);

        setField(PathingCalculationCapMixin.class, probe, "thunderbolt$useMaxFlow", false);
        var called = new AtomicBoolean(false);
        assertTrue((boolean) tryUse.invoke(probe, null, (Operation<Boolean>) args -> {
            called.set(true);
            return true;
        }));
        assertTrue(called.get());

        setField(PathingCalculationCapMixin.class, probe, "thunderbolt$useMaxFlow", true);
        called.set(false);
        assertFalse((boolean) tryUse.invoke(probe, null, (Operation<Boolean>) args -> {
            called.set(true);
            return true;
        }));
        assertFalse(called.get());

        setField(PathingCalculationCapMixin.class, probe, "thunderbolt$maxFlowChannelsInUse", -1);
        assertEquals(19, (int) channelsInUse.invoke(probe, 19));

        setField(PathingCalculationCapMixin.class, probe, "thunderbolt$maxFlowChannelsInUse", 0);
        assertEquals(0, (int) channelsInUse.invoke(probe, 19));

        setField(PathingCalculationCapMixin.class, probe, "thunderbolt$maxFlowChannelsInUse", 128);
        assertEquals(128, (int) channelsInUse.invoke(probe, 19));
    }

    private static final class DummyBlockEntity extends BlockEntity {
        private DummyBlockEntity() {
            super(null, BlockPos.ZERO, null);
        }
    }

    @Test
    void ejectGhostBlockEntityNeverOverridesRealBlockEntityOrNonServerLevel() throws Exception {
        var method = EjectGhostBlockEntityMixin.class.getDeclaredMethod(
                "thunderbolt$injectGhostBlockEntity", BlockEntity.class, BlockPos.class);
        method.setAccessible(true);

        var probe = new EjectGhostProbe();
        var realBe = allocateUnchecked(DummyBlockEntity.class);
        assertSame(realBe, method.invoke(probe, realBe, BlockPos.ZERO));
        assertNull(method.invoke(probe, null, BlockPos.ZERO));
    }

    private static void setField(Class<?> owner, Object instance, String name, Object value) throws Exception {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(instance, value);
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocateUnchecked(Class<T> type) throws Exception {
        Field theUnsafe = Unsafe.class.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Unsafe unsafe = (Unsafe) theUnsafe.get(null);
        return (T) unsafe.allocateInstance(type);
    }
}
