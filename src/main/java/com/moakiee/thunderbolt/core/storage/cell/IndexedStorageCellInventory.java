package com.moakiee.thunderbolt.core.storage.cell;

import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.jetbrains.annotations.Nullable;

import appeng.api.config.Actionable;
import appeng.api.networking.security.IActionSource;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.KeyCounter;
import appeng.api.storage.cells.CellState;
import appeng.api.storage.cells.ISaveProvider;
import appeng.api.storage.cells.StorageCell;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.neoforged.neoforge.server.ServerLifecycleHooks;

import com.moakiee.thunderbolt.api.storage.BigMEStorage;
import com.moakiee.thunderbolt.core.storage.big.BigAmounts;
import com.moakiee.thunderbolt.core.storage.big.BigStorageOps;
import com.moakiee.thunderbolt.core.storage.big.SaturatingCollector;

/** Shared AE2 {@link StorageCell} wrapper for every {@link IIndexedStorageCellItem}. */
public final class IndexedStorageCellInventory implements StorageCell, BigMEStorage,
        SaturatingCollector, BigStorageOps.Selected {
    private final ItemStack stack;
    private final IIndexedStorageCellItem definition;
    private final @Nullable HolderLookup.Provider explicitRegistries;
    private final @Nullable ISaveProvider saveProvider;
    private final Identifier storageType;
    private final String cellIdTag;
    private final IndexedStorage storage;
    private final ByteTracker byteTracker;
    private final long[] rebuildDivBuf = new long[2];

    private @Nullable UUID cellId;
    private @Nullable IndexedCellStorageSavedData.StorageKey storageKey;
    private long lastSyncModCount = -1;
    private int lastWrittenTypes = -1;
    private long lastWrittenBytes = -1;

    public IndexedStorageCellInventory(
            ItemStack stack,
            IIndexedStorageCellItem definition,
            @Nullable HolderLookup.Provider registries,
            @Nullable ISaveProvider saveProvider) {
        this.stack = stack;
        this.definition = definition;
        this.explicitRegistries = registries;
        this.saveProvider = saveProvider;
        this.storageType = definition.storageType(stack);
        this.cellIdTag = definition.cellIdTag(stack);
        this.cellId = readCellId();

        var savedData = IndexedCellStorageSavedData.getOrNull();
        this.storage = cellId != null && savedData != null
                ? savedData.getOrCreateStorage(storageType, cellId, resolveRegistries())
                : new IndexedStorage();
        if (cellId != null) this.storageKey = new IndexedCellStorageSavedData.StorageKey(storageType, cellId);
        if (definition.supportsBigAmounts(stack)) storage.enableArbitraryPrecision();
        this.byteTracker = definition.createByteTracker(stack, storage);
        syncByteTracker();
    }

    @Override
    public long insert(AEKey key, long amount, Actionable mode, IActionSource source) {
        if (amount <= 0 || !definition.accepts(stack, key, source)) return 0;
        boolean unlimited = definition.supportsBigAmounts(stack);
        if (unlimited && mode == Actionable.SIMULATE) {
            // Only the engine's exact quantity boundary can reject an unlimited insertion.
            // Simulation must not resynchronize byte state or touch the item summary.
            return storage.insert(key, amount, mode);
        }
        ensureSync();
        int typesBefore = storage.getTotalTypes();
        long accepted = unlimited ? amount
                : Math.min(amount, byteTracker.computeMaxInsertable(key.getType(), !storage.containsKey(key)));
        if (accepted <= 0) return 0;
        if (mode == Actionable.SIMULATE) return storage.insert(key, accepted, mode);

        boolean projectedTotal = storage.isTypeTotalSaturated(key.getType());
        accepted = storage.insert(key, accepted, Actionable.MODULATE);
        if (accepted <= 0) return 0;
        recordTransfer(key, accepted, typesBefore, projectedTotal);
        return accepted;
    }

    @Override
    public long extract(AEKey key, long amount, Actionable mode, IActionSource source) {
        if (amount <= 0) return 0;
        if (mode == Actionable.SIMULATE) {
            return storage.extract(key, amount, Actionable.SIMULATE);
        }
        ensureSync();
        int typesBefore = storage.getTotalTypes();
        boolean projectedTotal = storage.isTypeTotalSaturated(key.getType());
        long extracted = storage.extract(key, amount, Actionable.MODULATE);
        if (extracted > 0) {
            recordTransfer(key, -extracted, typesBefore, projectedTotal);
        }
        return extracted;
    }

    @Override public void getAvailableStacks(KeyCounter out) { storage.getAvailableStacks(out); }

    @Override public boolean thunderbolt$canAccumulateSaturated() { return true; }

    @Override
    public @Nullable Map<AEKey, BigInteger> thunderbolt$snapshotSelected(
            IActionSource source, Set<AEKey> keys) {
        if (!definition.supportsBigAmounts(stack)) return null;
        var result = new LinkedHashMap<AEKey, BigInteger>();
        for (var key : keys) {
            var amount = storage.getAmountExact(key);
            if (amount.signum() > 0) result.put(key, amount);
        }
        return Map.copyOf(result);
    }

    @Override
    public boolean isPreferredStorageFor(AEKey key, IActionSource source) {
        return definition.isPreferred(stack, key, storage, source);
    }

    @Override public Component getDescription() { return stack.getHoverName(); }

    @Override
    public CellState getStatus() {
        ensureSync();
        if (storage.getTotalTypes() == 0) return CellState.EMPTY;
        if (definition.supportsBigAmounts(stack)) return CellState.NOT_EMPTY;
        if (byteTracker.isFull()) return CellState.FULL;
        if (byteTracker.isTypeFull()) return CellState.TYPES_FULL;
        return CellState.NOT_EMPTY;
    }

    @Override public double getIdleDrain() { return definition.idleDrain(stack); }

    @Override
    public boolean canFitInsideCell() {
        ensureSync();
        return storage.getTotalTypes() == 0;
    }

    @Override
    public void persist() {
        ensureSync();
        syncSummary();
        var savedData = IndexedCellStorageSavedData.getOrNull();
        if (savedData == null) return;
        if (storage.getTotalTypes() == 0) {
            if (storage.needsPersist()) storage.persist(null, resolveRegistries());
            if (cellId != null) {
                savedData.removeCell(storageType, cellId);
                clearCellId();
                cellId = null;
                storageKey = null;
            }
            syncSummary();
            return;
        }
        if (!storage.needsPersist()) return;
        ensureCellId();
        savedData.persistStorage(storageType, cellId, storage, resolveRegistries());
        ensureSync();
        syncSummary();
    }

    @Override
    public BigInteger insertBig(AEKey key, BigInteger amount, Actionable mode, IActionSource source) {
        BigAmounts.nonNegative(amount);
        if (!definition.supportsBigAmounts(stack)) {
            return BigInteger.valueOf(insert(key, BigAmounts.project(amount), mode, source));
        }
        if (!definition.accepts(stack, key, source)) return BigInteger.ZERO;
        if (mode == Actionable.SIMULATE) return storage.insertExact(key, amount, mode);
        int typesBefore = storage.getTotalTypes();
        boolean projected = storage.isTypeTotalSaturated(key.getType());
        var accepted = storage.insertExact(key, amount, mode);
        if (accepted.signum() > 0) recordExactTransfer(key, accepted, true, typesBefore, projected);
        return accepted;
    }

    @Override
    public BigInteger extractBig(AEKey key, BigInteger amount, Actionable mode, IActionSource source) {
        BigAmounts.nonNegative(amount);
        if (!definition.supportsBigAmounts(stack)) {
            return BigInteger.valueOf(extract(key, BigAmounts.project(amount), mode, source));
        }
        if (mode == Actionable.SIMULATE) return storage.extractExact(key, amount, mode);
        int typesBefore = storage.getTotalTypes();
        boolean projected = storage.isTypeTotalSaturated(key.getType());
        var taken = storage.extractExact(key, amount, mode);
        if (taken.signum() > 0) recordExactTransfer(key, taken, false, typesBefore, projected);
        return taken;
    }

    private void recordExactTransfer(AEKey key, BigInteger amount, boolean insert, int typesBefore, boolean projected) {
        // The engine may be shared by multiple wrappers. A delta is safe only if this was the
        // sole change since our last sync and the byte units have not been reconfigured.
        if (!projected && amount.bitLength() <= 63 && lastSyncModCount + 1 == storage.getModCount()
                && byteTracker.hasCurrentUnits()) {
            recordTransfer(key, insert ? amount.longValue() : -amount.longValue(), typesBefore, false);
        } else {
            syncByteTracker();
            syncSummary();
            markChanged();
        }
    }

    private void recordTransfer(AEKey key, long delta, int typesBefore, boolean projected) {
        var type = key.getType();
        if (projected || (delta > 0 && storage.isTypeTotalSaturated(type))) {
            syncByteTracker();
        } else if (delta > 0) {
            byteTracker.onInsert(type, delta, storage.getTotalTypes() > typesBefore);
        } else {
            byteTracker.onExtract(type, -delta, storage.getTotalTypes() < typesBefore);
        }
        lastSyncModCount = storage.getModCount();
        syncSummary();
        markChanged();
    }

    @Override
    public Map<AEKey, BigInteger> snapshotBig(IActionSource source) {
        if (definition.supportsBigAmounts(stack)) return storage.snapshotExact();
        // The non-opted-in bridge can extract only one long chunk per endpoint.
        // Do not promise its larger legacy ledger as atomically available to an exact plan.
        var result = new LinkedHashMap<AEKey, BigInteger>();
        storage.snapshotExact().forEach((key, amount) -> {
            long available = extract(key,
                    BigAmounts.project(amount),
                    Actionable.SIMULATE, source);
            if (available > 0) result.put(key, java.math.BigInteger.valueOf(available));
        });
        return Map.copyOf(result);
    }

    public IndexedStorage storage() { return storage; }

    public long usedBytes() {
        ensureSync();
        return byteTracker.getUsedBytes();
    }

    private void markChanged() {
        if (storage.getTotalTypes() == 0) {
            persist();
        } else {
            var savedData = IndexedCellStorageSavedData.getOrNull();
            if (savedData != null) {
                ensureCellId();
                if (storageKey != null) savedData.markStorageDirty(storageKey, storage);
                else savedData.markStorageDirty(storageType, cellId, storage);
            }
        }
        if (saveProvider != null) saveProvider.saveChanges();
    }

    private void ensureSync() {
        if (storage.getModCount() != lastSyncModCount || !byteTracker.hasCurrentUnits()) syncByteTracker();
    }

    private void syncByteTracker() {
        byteTracker.rebuild(storage, rebuildDivBuf);
        lastSyncModCount = storage.getModCount();
    }

    private void syncSummary() {
        int types = storage.getTotalTypes();
        long bytes = byteTracker.getUsedBytes();
        if (types == lastWrittenTypes && bytes == lastWrittenBytes) return;
        lastWrittenTypes = types;
        lastWrittenBytes = bytes;
        definition.writeSummary(stack, new IndexedCellSummary(types, bytes));
    }

    private @Nullable UUID readCellId() {
        CompoundTag tag = stack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag();
        return tag.read(cellIdTag, net.minecraft.core.UUIDUtil.CODEC).orElse(null);
    }

    private void ensureCellId() {
        if (cellId != null) return;
        cellId = UUID.randomUUID();
        UUID id = cellId;
        storageKey = new IndexedCellStorageSavedData.StorageKey(storageType, id);
        CustomData.update(DataComponents.CUSTOM_DATA, stack,
                tag -> tag.store(cellIdTag, net.minecraft.core.UUIDUtil.CODEC, id));
    }

    private void clearCellId() {
        CustomData.update(DataComponents.CUSTOM_DATA, stack, tag -> tag.remove(cellIdTag));
    }

    private HolderLookup.Provider resolveRegistries() {
        if (explicitRegistries != null) return explicitRegistries;
        var server = ServerLifecycleHooks.getCurrentServer();
        if (server != null) return server.registryAccess();
        throw new IllegalStateException("No registries available for indexed cell persistence");
    }
}
