package com.moakiee.thunderbolt.mixin.ae2.crafting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import appeng.api.config.Actionable;
import appeng.api.networking.IGrid;
import appeng.api.networking.IGridNode;
import appeng.api.networking.crafting.CalculationStrategy;
import appeng.api.networking.crafting.ICraftingCPU;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.networking.security.IActionSource;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.AEKeyType;
import appeng.crafting.CraftingLink;
import appeng.menu.locator.MenuHostLocator;
import appeng.menu.me.crafting.CraftConfirmMenu;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.moakiee.thunderbolt.api.crafting.CraftingAmountMenu;
import com.moakiee.thunderbolt.api.crafting.ExactCraftingBackend;
import com.moakiee.thunderbolt.api.crafting.cpu.ExtendedCraftingCpuCluster;
import com.moakiee.thunderbolt.api.crafting.cpu.ExtendedCraftingCpuClusterProvider;
import com.mojang.serialization.MapCodec;
import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

final class CraftingMixinBehaviorTest {

    private static final class ExtendedCpuServiceProbe extends ExtendedCraftingCpuServiceMixin {
        @Override
        public void addLink(CraftingLink link) {
        }
    }

    private static final class CraftConfirmMenuProbe extends CraftConfirmMenuMixin {
        CraftConfirmMenuProbe(MenuType<?> type, int id, Inventory inventory, Object host) {
            super(type, id, inventory, host);
        }

        @Override
        public appeng.api.storage.ISubMenuHost getHost() {
            return null;
        }

        @Override
        public void clearError() {
        }

        @Override
        public void setPlan(appeng.menu.me.crafting.CraftingPlanSummary plan) {
        }
    }

    @Test
    void extendedCpuServiceInsertIntoCpusComposesAfterOriginalAndShortCircuitsWhenFull() throws Exception {
        var service = new ExtendedCpuServiceProbe();
        var receivedFirst = new AtomicLong();
        var receivedSecond = new AtomicLong();

        var first = clusterProxy(35L, 0L, null, receivedFirst);
        var second = clusterProxy(50L, 0L, null, receivedSecond);
        registerClusters(service, first, second);

        var insert = ExtendedCraftingCpuServiceMixin.class.getDeclaredMethod(
                "thunderbolt$insertIntoExtendedCpuClusters",
                AEKey.class, long.class, Actionable.class, Operation.class);
        insert.setAccessible(true);

        var key = new TestKey("iron_ingot");
        Operation<Long> originalPartial = args -> 40L;
        long total = (long) insert.invoke(service, key, 100L, Actionable.MODULATE, originalPartial);

        assertEquals(100L, total);
        assertEquals(60L, receivedFirst.get() + receivedSecond.get(),
                "extended clusters must consume exactly the remaining 60 items");
        assertTrue(receivedFirst.get() <= 35L);
        assertTrue(receivedSecond.get() <= 50L);

        receivedFirst.set(0L);
        receivedSecond.set(0L);
        Operation<Long> originalFull = args -> 100L;
        long fullTotal = (long) insert.invoke(service, key, 100L, Actionable.MODULATE, originalFull);
        assertEquals(100L, fullTotal);
        assertEquals(0L, receivedFirst.get(), "must short-circuit when original already consumed all items");
        assertEquals(0L, receivedSecond.get());
    }

    @Test
    void extendedCpuServiceGetRequestedAmountAddsToOriginalAndSaturates() throws Exception {
        var service = new ExtendedCpuServiceProbe();
        var first = clusterProxy(0L, 300L, null, null);
        var second = clusterProxy(0L, 200L, null, null);
        registerClusters(service, first, second);

        var getRequested = ExtendedCraftingCpuServiceMixin.class.getDeclaredMethod(
                "thunderbolt$getExtendedRequestedAmount", AEKey.class, Operation.class);
        getRequested.setAccessible(true);

        var key = new TestKey("gold_ingot");
        assertEquals(1000L, (long) getRequested.invoke(service, key, (Operation<Long>) args -> 500L));
        assertEquals(Long.MAX_VALUE,
                (long) getRequested.invoke(service, key, (Operation<Long>) args -> Long.MAX_VALUE - 10L));
    }

    @Test
    void extendedCpuServiceHasCpuChecksOriginalThenExtendedClusters() throws Exception {
        var service = new ExtendedCpuServiceProbe();
        var ownedCpu = dummyCpu();
        var otherCpu = dummyCpu();
        var cluster = clusterProxy(0L, 0L, ownedCpu, null);
        registerClusters(service, cluster);

        var hasCpu = ExtendedCraftingCpuServiceMixin.class.getDeclaredMethod(
                "thunderbolt$hasExtendedCpu", ICraftingCPU.class, Operation.class);
        hasCpu.setAccessible(true);

        assertTrue((boolean) hasCpu.invoke(service, otherCpu, (Operation<Boolean>) args -> true));
        assertTrue((boolean) hasCpu.invoke(service, ownedCpu, (Operation<Boolean>) args -> false));
        assertFalse((boolean) hasCpu.invoke(service, otherCpu, (Operation<Boolean>) args -> false));
    }

    @Test
    void craftConfirmMenuCpuMatchesReplanAndGoBackComposeCleanly() throws Exception {
        var menu = allocateUnchecked(CraftConfirmMenuProbe.class);
        var cpu = dummyCpu();

        var matchExactCpu = CraftConfirmMenuMixin.class.getDeclaredMethod(
                "thunderbolt$matchExactCpu", ICraftingCPU.class, Operation.class);
        matchExactCpu.setAccessible(true);

        var originalCalled = new AtomicBoolean(false);
        Operation<Boolean> originalMatch = args -> {
            originalCalled.set(true);
            return true;
        };
        assertTrue((boolean) matchExactCpu.invoke(menu, cpu, originalMatch));
        assertTrue(originalCalled.get());

        setField(CraftConfirmMenuMixin.class, menu, "thunderbolt$exactRequest", true);
        setField(CraftConfirmMenuMixin.class, menu, "thunderbolt$exactBackend", null);
        originalCalled.set(false);
        assertFalse((boolean) matchExactCpu.invoke(menu, cpu, originalMatch));
        assertFalse(originalCalled.get());

        var backend = (ExactCraftingBackend) Proxy.newProxyInstance(
                ExactCraftingBackend.class.getClassLoader(),
                new Class<?>[] {ExactCraftingBackend.class},
                (proxy, method, args) -> "matchesCpu".equals(method.getName()) ? args[0] == cpu : null);
        setField(CraftConfirmMenuMixin.class, menu, "thunderbolt$exactBackend", backend);
        assertTrue((boolean) matchExactCpu.invoke(menu, cpu, originalMatch));

        // replan: without requestAmount delegates directly to original.call
        var replan = CraftConfirmMenuMixin.class.getDeclaredMethod(
                "thunderbolt$replanExtendedRequest",
                CraftConfirmMenu.class, AEKey.class, int.class, CalculationStrategy.class, Operation.class);
        replan.setAccessible(true);
        var replanDelegated = new AtomicBoolean(false);
        Operation<Boolean> originalReplan = args -> {
            replanDelegated.set(true);
            return true;
        };
        setField(CraftConfirmMenuMixin.class, menu, "thunderbolt$requestAmount", null);
        assertTrue((boolean) replan.invoke(
                menu, null, new TestKey("stone"), 64, CalculationStrategy.CRAFT_LESS, originalReplan));
        assertTrue(replanDelegated.get());

        // goBack: clamps int argument for CraftAmountMenu.open and restores full BigInteger amount
        var restore = CraftConfirmMenuMixin.class.getDeclaredMethod(
                "thunderbolt$restoreExtendedAmount",
                ServerPlayer.class, MenuHostLocator.class, AEKey.class, int.class, Operation.class);
        restore.setAccessible(true);
        var applyRestored = CraftConfirmMenuMixin.class.getDeclaredMethod(
                "thunderbolt$applyRestoredAmount", Object.class, BigInteger.class);
        applyRestored.setAccessible(true);

        var openedAmount = new AtomicInteger(-1);
        var restoredBig = new AtomicReference<BigInteger>();
        var amountMenu = allocateUnchecked(AmountMenuStub.class);
        amountMenu.sink = restoredBig;

        Operation<Void> openOp = args -> {
            openedAmount.set((int) args[3]);
            return null;
        };

        restore.invoke(menu, null, null, new TestKey("stone"), 42, openOp);
        applyRestored.invoke(null, amountMenu, null);
        assertEquals(42, openedAmount.get());
        assertNull(restoredBig.get());

        BigInteger huge = BigInteger.valueOf(5_000_000_000L);
        setField(CraftConfirmMenuMixin.class, menu, "thunderbolt$requestAmount", huge);
        restore.invoke(menu, null, null, new TestKey("stone"), 42, openOp);
        applyRestored.invoke(null, amountMenu, huge);
        assertEquals(Integer.MAX_VALUE, openedAmount.get());
        assertEquals(huge, restoredBig.get());
    }

    @Test
    void craftingCalculationFinishReturnModifierHandlesNullAndResetsState() throws Exception {
        var calc = new CraftingCalculationProbe();
        setField(CraftingCalculationMixin.class, calc, "thunderbolt$activeVanilla", true);
        var finish = CraftingCalculationMixin.class.getDeclaredMethod(
                "thunderbolt$finishCalculation", ICraftingPlan.class);
        finish.setAccessible(true);

        assertNull(finish.invoke(calc, new Object[] {null}));
        Field activeVanilla = CraftingCalculationMixin.class.getDeclaredField("thunderbolt$activeVanilla");
        activeVanilla.setAccessible(true);
        assertFalse(activeVanilla.getBoolean(calc));
    }

    private static final class AmountMenuStub extends AbstractContainerMenu implements CraftingAmountMenu {
        AtomicReference<BigInteger> sink;

        protected AmountMenuStub(MenuType<?> menuType, int containerId) {
            super(menuType, containerId);
        }

        @Override
        public net.minecraft.world.item.ItemStack quickMoveStack(
                net.minecraft.world.entity.player.Player player, int index) {
            return net.minecraft.world.item.ItemStack.EMPTY;
        }

        @Override
        public boolean stillValid(net.minecraft.world.entity.player.Player player) {
            return true;
        }

        @Override
        public void thunderbolt$setInitialAmount(BigInteger amount) {
            sink.set(amount);
        }
    }

    private static void registerClusters(ExtendedCpuServiceProbe service, ExtendedCraftingCpuCluster... clusters)
            throws Exception {
        var onAdd = ExtendedCraftingCpuServiceMixin.class.getDeclaredMethod(
                "thunderbolt$onAddNode", IGridNode.class, net.minecraft.nbt.CompoundTag.class,
                org.spongepowered.asm.mixin.injection.callback.CallbackInfo.class);
        onAdd.setAccessible(true);

        for (var cluster : clusters) {
            ExtendedCraftingCpuClusterProvider provider = () -> cluster;
            var node = (IGridNode) Proxy.newProxyInstance(
                    IGridNode.class.getClassLoader(),
                    new Class<?>[] {IGridNode.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getService" -> args[0] == ExtendedCraftingCpuClusterProvider.class ? provider : null;
                        case "getOwner" -> provider;
                        default -> null;
                    });
            onAdd.invoke(service, node, null, null);
        }
    }

    private static ExtendedCraftingCpuCluster clusterProxy(
            long insertCap, long requestedAmount, ICraftingCPU ownedCpu, AtomicLong receivedCounter) {
        return (ExtendedCraftingCpuCluster) Proxy.newProxyInstance(
                ExtendedCraftingCpuCluster.class.getClassLoader(),
                new Class<?>[] {ExtendedCraftingCpuCluster.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "prepareForCraftingService", "restoreCraftingLinks" -> null;
                    case "insert" -> {
                        long amt = (long) args[1];
                        long accepted = Math.min(amt, insertCap);
                        if (receivedCounter != null) receivedCounter.addAndGet(accepted);
                        yield accepted;
                    }
                    case "getRequestedAmount" -> requestedAmount;
                    case "containsCpu" -> ownedCpu != null && args[0] == ownedCpu;
                    case "isActive" -> true;
                    case "isBusy" -> false;
                    case "getVisibleCpus" -> new ArrayList<ICraftingCPU>();
                    case "getAvailableStorage" -> 0L;
                    case "getCoProcessors" -> 0;
                    case "getCpuPriority" -> 0;
                    case "isPreferredFor", "canHandle", "canBeAutoSelectedFor", "consumeCpuListChanged" -> false;
                    case "tickCraftingLogic" -> 0L;
                    case "addWaitingKeys" -> null;
                    case "submitJob" -> null;
                    default -> null;
                });
    }

    private static ICraftingCPU dummyCpu() {
        return (ICraftingCPU) Proxy.newProxyInstance(
                ICraftingCPU.class.getClassLoader(),
                new Class<?>[] {ICraftingCPU.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isBusy" -> false;
                    case "getAvailableStorage" -> 1024L;
                    case "getCoProcessors" -> 1;
                    default -> null;
                });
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

    private static final class TestKey extends AEKey {
        private static final TestKeyType TYPE = new TestKeyType();
        private final String id;

        private TestKey(String id) {
            this.id = id;
        }

        @Override public AEKeyType getType() { return TYPE; }
        @Override public AEKey dropSecondary() { return this; }
        @Override public void toTag(net.minecraft.world.level.storage.ValueOutput output) { output.putString("id", id); }
        @Override public Object getPrimaryKey() { return id; }
        @Override public Identifier getId() { return Identifier.fromNamespaceAndPath("thunderbolt_test", id); }
        @Override public void writeToPacket(RegistryFriendlyByteBuf data) {}
        @Override protected Component computeDisplayName() { return Component.literal(id); }
        @Override public void addDrops(long amount, List<ItemStack> drops, Level level, BlockPos pos) {}
        @Override public boolean hasComponents() { return false; }
        @Override public boolean equals(Object obj) { return obj instanceof TestKey other && id.equals(other.id); }
        @Override public int hashCode() { return id.hashCode(); }
    }

    private static final class TestKeyType extends AEKeyType {
        private TestKeyType() {
            super(Identifier.fromNamespaceAndPath("thunderbolt_test", "crafting_mixin_key"),
                    TestKey.class, Component.literal("crafting mixin key"));
        }

        @Override public MapCodec<? extends AEKey> codec() { return null; }
        @Override public AEKey readFromPacket(RegistryFriendlyByteBuf input) { return null; }
    }
}
