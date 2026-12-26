package com.moakiee.thunderbolt.mixin.ae2.storage;

import appeng.api.config.Actionable;
import appeng.api.networking.security.IActionSource;
import appeng.api.stacks.AEKey;
import appeng.api.storage.cells.StorageCell;
import appeng.me.storage.DriveWatcher;

import com.moakiee.thunderbolt.api.storage.BigMEStorage;
import com.moakiee.thunderbolt.core.storage.big.BigAmounts;
import com.moakiee.thunderbolt.core.storage.big.BigStorageOps;
import com.moakiee.thunderbolt.core.storage.big.SaturatingCollector;
import com.moakiee.thunderbolt.core.storage.cell.IndexedStorageCellInventory;

import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.*;

import java.math.BigInteger;
import java.util.*;

@Mixin(remap = false, value = DriveWatcher.class)
public abstract class DriveBigStorageMixin implements BigMEStorage, SaturatingCollector, BigStorageOps.Selected {
    @Shadow
    public abstract StorageCell getCell();

    @Shadow @Final private Runnable activityCallback;

    @Override
    public boolean thunderbolt$canAccumulateSaturated() {
        // The filtered AE2 branch uses wrapping KeyCounter.add, even for a saturating delegate.
        return ((Object) this).getClass() == DriveWatcher.class
                && !((MEInventoryHandlerAccessor) this).thunderbolt$filtersAvailableContents()
                && getCell() instanceof IndexedStorageCellInventory;
    }

    @Override
    public @Nullable Map<AEKey, BigInteger> thunderbolt$snapshotSelected(
            IActionSource source, Set<AEKey> keys) {
        if (!thunderbolt$canAccumulateSaturated()) return null;
        var stock = ((IndexedStorageCellInventory) getCell()).thunderbolt$snapshotSelected(source, keys);
        if (stock == null) return null;
        var self = (DriveWatcher) (Object) this;
        var visible = new LinkedHashMap<AEKey, BigInteger>();
        for (var entry : stock.entrySet()) {
            if (self.extract(entry.getKey(), 1, Actionable.SIMULATE, source) > 0)
                visible.put(entry.getKey(), entry.getValue());
        }
        return Map.copyOf(visible);
    }

    @Override
    public BigInteger insertBig(AEKey key, BigInteger n, Actionable mode, IActionSource source) {
        BigAmounts.nonNegative(n);
        var self = (DriveWatcher) (Object) this;
        if (n.signum() == 0 || self.insert(key, 1, Actionable.SIMULATE, source) == 0)
            return BigInteger.ZERO;
        var result = BigStorageOps.insert(getCell(), key, n, mode, source);
        if (mode == Actionable.MODULATE && result.signum() > 0) activityCallback.run();
        return result;
    }

    @Override
    public BigInteger extractBig(AEKey key, BigInteger n, Actionable mode, IActionSource source) {
        BigAmounts.nonNegative(n);
        var self = (DriveWatcher) (Object) this;
        if (n.signum() == 0 || self.extract(key, 1, Actionable.SIMULATE, source) == 0)
            return BigInteger.ZERO;
        var result = BigStorageOps.extract(getCell(), key, n, mode, source);
        if (mode == Actionable.MODULATE && result.signum() > 0) activityCallback.run();
        return result;
    }

    @Override
    public Map<AEKey, BigInteger> snapshotBig(IActionSource source) {
        var self = (DriveWatcher) (Object) this;
        var result = new LinkedHashMap<AEKey, BigInteger>();
        BigStorageOps.snapshot(getCell(), source)
                .forEach(
                        (key, n) -> {
                            if (self.extract(key, 1, Actionable.SIMULATE, source) > 0)
                                result.put(key, n);
                        });
        return Map.copyOf(result);
    }
}
