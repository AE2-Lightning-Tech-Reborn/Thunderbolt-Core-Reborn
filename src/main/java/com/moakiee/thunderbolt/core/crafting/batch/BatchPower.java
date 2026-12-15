package com.moakiee.thunderbolt.core.crafting.batch;

import appeng.crafting.execution.CraftingCpuHelper;

/** Energy for an admitted batch. Shared inputs leave the CPU only on the first acceptance. */
record BatchPower(double fixed, double perCopy) {
    static BatchPower of(ParallelBatchCpuHelper.BulkResult inputs) {
        if (!inputs.hasSharedInputs()) {
            return new BatchPower(0,
                    CraftingCpuHelper.calculatePatternPower(inputs.scaledInputs) / inputs.actualCopies);
        }
        return new BatchPower(CraftingCpuHelper.calculatePatternPower(inputs.sharedPerBatch),
                CraftingCpuHelper.calculatePatternPower(inputs.scalablePerCopy));
    }

    double cost(long copies) {
        return copies <= 0 ? 0 : fixed + perCopy * copies;
    }

    long affordable(long requested, double available) {
        if (available >= cost(requested) - 0.01D) return requested;
        if (available < fixed || perCopy <= 0 || !Double.isFinite(available)) return 0;
        return Math.min(requested, (long) Math.floor((available - fixed) / perCopy));
    }
}
