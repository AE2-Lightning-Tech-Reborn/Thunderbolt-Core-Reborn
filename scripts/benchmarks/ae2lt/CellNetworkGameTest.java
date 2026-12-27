package com.moakiee.ae2lt.crafting.big;

import java.lang.management.ManagementFactory;
import java.math.BigInteger;
import java.util.*;
import java.util.function.Supplier;

import appeng.api.config.Actionable;
import appeng.api.networking.security.IActionSource;
import appeng.api.stacks.*;
import appeng.api.storage.MEStorage;
import appeng.api.storage.StorageCells;
import appeng.blockentity.storage.DriveBlockEntity;
import appeng.core.definitions.AEBlocks;
import appeng.me.storage.DriveWatcher;
import appeng.me.storage.NetworkStorage;
import com.moakiee.ae2lt.registry.ModItems;
import com.moakiee.thunderbolt.core.storage.big.BigStorageOps;
import com.moakiee.thunderbolt.core.storage.cell.IndexedStorageCellInventory;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

/** Compare live enumeration and terminal stock with the buffered and full-snapshot paths. */
@GameTestHolder("ae2lt_infinite_cell")
@PrefixGameTestTemplate(false)
public final class CellNetworkGameTest {
    private static final IActionSource SOURCE = IActionSource.empty();
    private static final int DISKS = 10, KEYS = 4096;
    private static final long SHARED = Long.MAX_VALUE / 2 + 1;
    private static final com.sun.management.ThreadMXBean BEAN =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

    @GameTest(template = "empty", timeoutTicks = 1200)
    public static void poweredDrive(GameTestHelper helper) {
        var pos = new BlockPos(1, 2, 1);
        helper.setBlock(pos, AEBlocks.DRIVE.block());
        helper.setBlock(pos.east(), AEBlocks.CREATIVE_ENERGY_CELL.block());
        DriveBlockEntity drive = helper.getBlockEntity(pos);
        var fixture = new Fixture(drive);
        helper.startSequence().thenIdle(40).thenExecute(fixture::seed)
                .thenIdle(10).thenExecute(fixture::measure).thenSucceed();
    }

    static void check(boolean ok) {
        if (!ok) throw new AssertionError("Unexpected mount or stock");
    }

    static final class Fixture {
        final DriveBlockEntity drive;
        final List<DriveWatcher> mounted = new ArrayList<>();
        final AEKey shared = AEItemKey.of(Items.GOLD_INGOT);
        final KeyCounter expected = new KeyCounter();
        MEStorage network;

        Fixture(DriveBlockEntity drive) {
            this.drive = drive;
        }

        void seed() {
            check(drive.getMainNode().isOnline());
            var random = new Random(20261226);
            for (int d = 0; d < DISKS; d++) {
                var cell = new ItemStack(ModItems.INFINITE_STORAGE_CELL.get());
                var inv = (IndexedStorageCellInventory) StorageCells.getCellInventory(cell, null);
                for (int i = 0; i < KEYS; i++) {
                    var item = new ItemStack(Items.IRON_INGOT);
                    var data = new CompoundTag();
                    data.putInt("variant", d * KEYS + i);
                    var payload = new byte[1024];
                    random.nextBytes(payload);
                    data.putByteArray("payload", payload);
                    item.set(DataComponents.CUSTOM_DATA, CustomData.of(data));
                    var key = AEItemKey.of(item);
                    check(inv.insert(key, i + 1, Actionable.MODULATE, SOURCE) == i + 1);
                    expected.add(key, i + 1);
                }
                if (d < 2) check(inv.insert(shared, SHARED, Actionable.MODULATE, SOURCE) == SHARED);
                inv.persist();
                check(drive.getInternalInventory().insertItem(d, cell, false).isEmpty());
            }
            expected.set(shared, Long.MAX_VALUE);
        }

        KeyCounter buffered() {
            var result = new KeyCounter();
            for (var storage : mounted) {
                var local = storage.getAvailableStacks();
                for (var entry : local) {
                    var key = entry.getKey();
                    result.set(key, com.google.common.math.LongMath.saturatedAdd(
                            result.get(key), entry.getLongValue()));
                }
            }
            return result;
        }

        BigInteger full() {
            // The fixture has a single menu with all keys visible.
            var candidates = new ArrayList<AEKey>();
            for (var key : expected.keySet())
                if (expected.get(key) == Long.MAX_VALUE) candidates.add(key);
            check(candidates.size() == 1);
            return BigStorageOps.snapshot(network, SOURCE).get(candidates.getFirst());
        }

        BigInteger terminal() {
            return BigTerminalStock.visibleStock(() -> network, SOURCE, expected, key -> true).get(shared);
        }

        void sample(String name, int round, Supplier<?> action) {
            long allocated = BEAN.getCurrentThreadAllocatedBytes();
            long start = System.nanoTime();
            var result = action.get();
            long elapsed = System.nanoTime() - start;
            allocated = BEAN.getCurrentThreadAllocatedBytes() - allocated;
            if (result instanceof KeyCounter counter) {
                check(counter.size() == expected.size());
                for (var e : expected) check(counter.get(e.getKey()) == e.getLongValue());
            } else check(BigInteger.ONE.shiftLeft(63).equals(result));
            if (round >= 0)
                System.out.printf("CELL_GRID %s %d %d %d%n", name, round, elapsed, allocated);
        }

        void measure() {
            network = drive.getMainNode().getGrid().getStorageService().getInventory();
            drive.mountInventories((storage, priority) -> {
                check(storage instanceof DriveWatcher watcher
                        && watcher.getCell() instanceof IndexedStorageCellInventory);
                mounted.add((DriveWatcher) storage);
            });
            check(mounted.size() == DISKS);
            long selected = reportCounts();
            check(BigTerminalStock.visibleStock(() -> network, SOURCE, expected, key -> false).isEmpty());
            for (int i = -10; i < 20; i++) {
                if ((i & 1) == 0) {
                    sample("network", i, network::getAvailableStacks);
                    sample("buffered", i, this::buffered);
                    sample("snapshot", i, this::full);
                    sample("terminal", i, this::terminal);
                } else {
                    sample("terminal", i, this::terminal);
                    sample("snapshot", i, this::full);
                    sample("buffered", i, this::buffered);
                    sample("network", i, network::getAvailableStacks);
                }
            }
            long after = reportCounts();
            if (selected >= 0) check(after - selected == 30);
            verifyFallbacks();
            check(reportCounts() == after);
            verifyMenuVisibility();
        }

        void verifyMenuVisibility() {
            var allowed = new BigTerminalStock();
            var restricted = new BigTerminalStock();
            var stock = BigTerminalStock.visibleStock(() -> network, SOURCE, expected, k -> true);
            var hidden = BigTerminalStock.visibleStock(() -> {
                throw new AssertionError("Restricted view should not touch the network");
            }, SOURCE, expected, k -> false);
            allowed.apply(allowed.changes(stock));
            restricted.apply(restricted.changes(hidden));
            check(BigInteger.ONE.shiftLeft(63).equals(allowed.get(shared)));
            check(restricted.get(shared) == null);
            check(allowed.changes(stock).isEmpty());
            var clear = allowed.changes(hidden);
            check(clear.equals(Map.of(shared, BigInteger.ZERO)));
            allowed.apply(clear);
            check(allowed.get(shared) == null);
        }

        long reportCounts() {
            try {
                var stats = Class.forName("com.moakiee.thunderbolt.core.storage.big.StorageQueryStats");
                var counts = stats.getMethod("counts").invoke(null);
                System.out.println("CELL_PATHS " + counts);
                return (long) counts.getClass().getMethod("selected").invoke(counts);
            } catch (ClassNotFoundException baseline) {
                System.out.println("CELL_PATHS baseline");
                return -1;
            } catch (ReflectiveOperationException ex) {
                throw new AssertionError(ex);
            }
        }

        void verifyFallbacks() {
            var grid = new NetworkStorage();
            var first = mounted.getFirst();
            var second = mounted.get(1);
            grid.mount(10, first);
            grid.mount(1, second);
            second.setExtractFiltering(true, true);
            try {
                check(grid.getAvailableStacks().get(shared) == Long.MAX_VALUE);
                check(BigInteger.ONE.shiftLeft(63).equals(
                        BigTerminalStock.visibleStock(() -> grid, SOURCE, expected, k -> true).get(shared)));
                second.setAllowExtraction(false);
                check(grid.getAvailableStacks().get(shared) == SHARED);
                check(BigTerminalStock.visibleStock(() -> grid, SOURCE, expected, k -> true).isEmpty());
            } finally {
                second.setAllowExtraction(true);
                second.setExtractFiltering(false, false);
            }
            grid.unmount(second);
            check(grid.getAvailableStacks().get(shared) == SHARED);
            var other = new MEStorage() {
                @Override public void getAvailableStacks(KeyCounter out) { out.add(shared, Long.MAX_VALUE); }
                @Override public long extract(AEKey key, long n, Actionable mode, IActionSource source) {
                    check(mode == Actionable.SIMULATE);
                    return shared.equals(key) ? n : 0;
                }
                @Override public net.minecraft.network.chat.Component getDescription() {
                    return net.minecraft.network.chat.Component.empty();
                }
            };
            grid.mount(0, other);
            check(grid.getAvailableStacks().get(shared) == Long.MAX_VALUE);
            var sum = BigInteger.valueOf(SHARED).add(BigInteger.valueOf(Long.MAX_VALUE));
            check(Map.of(shared, sum).equals(BigTerminalStock.visibleStock(() -> grid, SOURCE, expected, k -> true)));
            var counter = new KeyCounter();
            counter.set(shared, Long.MAX_VALUE - 1);
            check(BigTerminalStock.visibleStock(() -> grid, SOURCE, counter, k -> true).isEmpty());
        }
    }
}
