package local.tbprobe;

import static local.tbprobe.Probe.check;
import static local.tbprobe.Probe.processing;

import java.util.ArrayList;
import java.util.List;

import appeng.api.crafting.IPatternDetails;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;

/** P = one plain item, F = one filled bucket, D = two filled buckets. Only slot one can return a bucket. */
record SlotOrder(String first, String second, int plain, int filled, int request, boolean bucket) {
    static final AEItemKey PLAIN = AEItemKey.of(Items.STICK);
    static final AEItemKey FILLED = AEItemKey.of(Items.WATER_BUCKET);
    static final AEItemKey EMPTY = AEItemKey.of(Items.BUCKET);

    static List<SlotOrder> matrix() {
        var all = new ArrayList<SlotOrder>();
        for (int n : List.of(1, 2, 32, 33, 50)) {
            for (var a : List.of("PF", "FP", "PD", "DP")) {
                int unit = a.contains("D") ? 2 : 1;
                // Filled-first can run n-1 times before running out of containers. Include the 32 -> 33 boundary.
                all.add(new SlotOrder(a, a, 2, (2 * n - 2) * unit, n, true));
                all.add(new SlotOrder(a, a, n, 2 * n * unit, n, true));
                all.add(new SlotOrder(a, "P", n, n * unit, n, false));
                all.add(new SlotOrder(a, "P2", 2 * n, n * unit, n, false));
                all.add(new SlotOrder(a, "P2", 2 * n + 1, n * unit, n, false));
                all.add(new SlotOrder(a, "P", n, 2 * n * unit, n, false));
                all.add(new SlotOrder(a, "P", n, n * unit, n, true));
                all.add(new SlotOrder(a, "P2", 2 * n, n * unit, n, true));
                all.add(new SlotOrder(a, "PF", n, n * unit, n, false));
                all.add(new SlotOrder(a, "PD", n, n * unit, n, false));
            }
        }
        return all;
    }

    String label() {
        return first + "-" + second + "_" + plain + "p" + filled + "f_" + request + (bucket ? "B" : "");
    }

    static GenericStack[] options(String name) {
        var p = new GenericStack(PLAIN, 1);
        var f = new GenericStack(FILLED, 1);
        var d = new GenericStack(FILLED, 2);
        return switch (name) {
            case "P" -> new GenericStack[] {p};
            case "P2" -> new GenericStack[] {new GenericStack(PLAIN, 2)};
            case "PF" -> new GenericStack[] {p, f};
            case "FP" -> new GenericStack[] {f, p};
            case "PD" -> new GenericStack[] {p, d};
            case "DP" -> new GenericStack[] {d, p};
            default -> throw new AssertionError(name);
        };
    }

    record Slot(GenericStack[] choices, boolean returnsBucket) implements IPatternDetails.IInput {
        @Override public GenericStack[] getPossibleInputs() { return choices; }
        @Override public long getMultiplier() { return 1; }
        @Override public boolean isValid(AEKey key, Level level) {
            for (var option : choices) if (option.what().equals(key)) return true;
            return false;
        }
        @Override public AEKey getRemainingKey(AEKey key) { return returnsBucket && FILLED.equals(key) ? EMPTY : null; }
    }

    IPatternDetails producer(AEKey output) {
        var encoding = processing(List.of(new GenericStack(PLAIN, 1), new GenericStack(FILLED, 1)),
                List.of(new GenericStack(output, 1)));
        return new IPatternDetails() {
            private final IInput[] inputs = {new Slot(options(first), bucket), new Slot(options(second), false)};
            @Override public AEItemKey getDefinition() { return encoding.getDefinition(); }
            @Override public IInput[] getInputs() { return inputs; }
            @Override public List<GenericStack> getOutputs() { return encoding.getOutputs(); }
        };
    }

    void recordInputs(KeyCounter[] input, KeyCounter consumed) {
        for (int slot = 0; slot < 2; slot++) {
            var actual = input[slot];
            // AE2 can leave a zero entry for an earlier option which could not supply a whole unit.
            long total = 0;
            for (var entry : actual) {
                check(entry.getLongValue() >= 0, "negative slot input");
                total = Math.addExact(total, entry.getLongValue());
            }
            boolean matched = false;
            for (var allowed : options(slot == 0 ? first : second)) {
                if (actual.get(allowed.what()) == allowed.amount() && total == allowed.amount()) matched = true;
            }
            check(matched, label() + " unexpected slot " + slot);
            consumed.addAll(actual);
        }
    }
}
