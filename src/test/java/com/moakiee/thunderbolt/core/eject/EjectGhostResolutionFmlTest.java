package com.moakiee.thunderbolt.core.eject;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.lang.reflect.Field;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import com.moakiee.thunderbolt.test.MinecraftComponentsTestBase;

final class EjectGhostResolutionFmlTest extends MinecraftComponentsTestBase {
    private static final class DummyBlockEntity extends BlockEntity {
        private DummyBlockEntity() {
            super(null, BlockPos.ZERO, null);
        }
    }

    @Test
    void resolveGhostBlockEntityNeverOverridesRealBlockEntityOrNonServerLevel() throws Exception {
        Field theUnsafe = Unsafe.class.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Unsafe unsafe = (Unsafe) theUnsafe.get(null);
        var realBe = (DummyBlockEntity) unsafe.allocateInstance(DummyBlockEntity.class);

        assertSame(realBe, EjectEndpointIndex.resolveGhostBlockEntity(new Object(), realBe, BlockPos.ZERO));
        assertNull(EjectEndpointIndex.resolveGhostBlockEntity(new Object(), null, BlockPos.ZERO));
    }
}
