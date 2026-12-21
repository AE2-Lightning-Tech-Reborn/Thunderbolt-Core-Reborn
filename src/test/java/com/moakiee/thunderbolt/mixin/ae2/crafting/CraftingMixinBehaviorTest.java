package com.moakiee.thunderbolt.mixin.ae2.crafting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import appeng.api.config.Actionable;
import appeng.api.networking.IGridNode;
import appeng.api.networking.crafting.CalculationStrategy;
import appeng.api.networking.crafting.ICraftingCPU;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.crafting.CraftingLink;
import appeng.menu.locator.MenuLocator;
import appeng.menu.me.crafting.CraftConfirmMenu;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.moakiee.thunderbolt.api.crafting.CraftingAmountMenu;
import com.moakiee.thunderbolt.api.crafting.ExactCraftingBackend;
import com.moakiee.thunderbolt.api.crafting.cpu.ExtendedCraftingCpuCluster;
import com.moakiee.thunderbolt.api.crafting.cpu.ExtendedCraftingCpuClusterProvider;
import com.moakiee.thunderbolt.test.MinecraftTestBootstrap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

final class CraftingMixinBehaviorTest {
    static {
        MinecraftTestBootstrap.ensureInitialized();
    }

    private static final class ExtendedCpuServiceProbe extends ExtendedCraftingCpuServiceMixin {
        @Override
        public void addLink(CraftingLink link) {
        }
    }

    private static final class ExtendedCpuInsertProbe extends ExtendedCraftingCpuInsertMixin {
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
    void extendedCpuInsertBridgeComposesAfterOriginalAndShortCircuitsWhenFull() throws Exception {
        var service = new ExtendedCpuServiceProbe();
        var receivedFirst = new AtomicLong();
        var receivedSecond = new AtomicLong();

        var first = clusterProxy(35L, 0L, null, receivedFirst);
        var second = clusterProxy(50L, 0L, null, receivedSecond);
        registerClusters(service, first, second);

        var key = AEItemKey.of(Items.IRON_INGOT);
        long extendedOnly = service.thunderbolt$insertIntoExtendedCpus(key, 60L, Actionable.MODULATE);
        assertEquals(60L, extendedOnly);
        assertEquals(60L, receivedFirst.get() + receivedSecond.get(),
                "extended clusters must consume exactly the remaining 60 items");
        assertTrue(receivedFirst.get() <= 35L);
        assertTrue(receivedSecond.get() <= 50L);

        var insertWrapper = ExtendedCraftingCpuInsertMixin.class.getDeclaredMethod(
                "thunderbolt$insertIntoAllCpuFamilies",
                appeng.me.service.CraftingService.class,
                AEKey.class,
                long.class,
                Actionable.class,
                Operation.class);
        insertWrapper.setAccessible(true);
        var insertProbe = new ExtendedCpuInsertProbe();

        Operation<Long> originalFull = args -> 100L;
        long fullTotal = (long) insertWrapper.invoke(
                insertProbe, null, key, 100L, Actionable.MODULATE, originalFull);
        assertEquals(100L, fullTotal);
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

        var key = AEItemKey.of(Items.GOLD_INGOT);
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
                menu, null, AEItemKey.of(Items.STONE), 64, CalculationStrategy.CRAFT_LESS, originalReplan));
        assertTrue(replanDelegated.get());

        // goBack: clamps int argument for CraftAmountMenu.open and restores full BigInteger amount
        var restore = CraftConfirmMenuMixin.class.getDeclaredMethod(
                "thunderbolt$restoreExtendedAmount",
                ServerPlayer.class, MenuLocator.class, AEKey.class, int.class, Operation.class);
        restore.setAccessible(true);

        var openedAmount = new AtomicInteger(-1);
        var restoredBig = new AtomicReference<BigInteger>();
        var player = allocateUnchecked(ServerPlayer.class);
        var amountMenu = allocateUnchecked(AmountMenuStub.class);
        amountMenu.sink = restoredBig;
        player.containerMenu = amountMenu;

        Operation<Void> openOp = args -> {
            openedAmount.set((int) args[3]);
            return null;
        };

        restore.invoke(menu, player, null, AEItemKey.of(Items.STONE), 42, openOp);
        assertEquals(42, openedAmount.get());
        assertNull(restoredBig.get());

        BigInteger huge = BigInteger.valueOf(5_000_000_000L);
        setField(CraftConfirmMenuMixin.class, menu, "thunderbolt$requestAmount", huge);
        restore.invoke(menu, player, null, AEItemKey.of(Items.STONE), 42, openOp);
        assertEquals(Integer.MAX_VALUE, openedAmount.get());
        assertEquals(huge, restoredBig.get());
    }

    @Test
    void craftingCalculationFinishHandlesNullAndResetsState() throws Exception {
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
}
