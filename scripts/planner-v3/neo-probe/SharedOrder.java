package local.tbprobe;

import static local.tbprobe.Probe.check;
import static local.tbprobe.Probe.processing;
import static local.tbprobe.SlotOrder.FILLED;
import static local.tbprobe.SlotOrder.PLAIN;

import java.util.ArrayList;
import java.util.List;

import appeng.api.crafting.IPatternDetails;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import net.minecraft.world.item.Items;

/** Two tasks compete for the same raw stock, including jobs where either task can run first. */
record SharedOrder(Shape shape, boolean strictFirst, boolean preferPlain, int request, int plain) {
    static final AEItemKey EXTRA = AEItemKey.of(Items.FLINT);
    enum Shape { CHAIN, FORK, REVERSE, GATE, SUFFIX, FLEX, BUFFER }

    static List<SharedOrder> matrix() {
        return matrix(List.of(Shape.CHAIN, Shape.FORK, Shape.REVERSE, Shape.FLEX, Shape.BUFFER));
    }

    static List<SharedOrder> gates() {
        return matrix(List.of(Shape.GATE, Shape.SUFFIX));
    }

    boolean gated() { return shape == Shape.GATE || shape == Shape.SUFFIX; }

    boolean competing() { return shape == Shape.FLEX || shape == Shape.BUFFER; }
    int extra() { return shape == Shape.FLEX ? request : request / 2; }

    private static List<SharedOrder> matrix(List<Shape> shapes) {
        var orders = new ArrayList<SharedOrder>();
        for (var shape : shapes) {
            for (boolean strict : List.of(false, true)) {
                for (boolean prefer : List.of(true, false)) {
                    for (int n : List.of(1, 2, 3, 4, 10, 33)) {
                        int minimum = shape == Shape.SUFFIX ? 2 * n : n;
                        orders.add(new SharedOrder(shape, strict, prefer, n, minimum));
                        if (n > 1) orders.add(new SharedOrder(shape, strict, prefer, n, minimum + 1));
                        orders.add(new SharedOrder(shape, strict, prefer, n, minimum + n));
                    }
                }
            }
        }
        return orders;
    }

    String label() {
        return shape + "_" + (strictFirst ? "S" : "F") + "_" + (preferPlain ? "PF" : "FP") + "_"
                + request + "_" + plain;
    }

    private static GenericStack one(AEKey key) { return new GenericStack(key, 1); }

    // AE2 19.2.17 stores the active tasks in a HashMap. Use distinct bins to exercise either order
    // on JDK 21 without relying on identity hashes. The provider records the actual dispatch trace.
    private IPatternDetails pattern(int bin, AEKey output, GenericStack[]... inputs) {
        var declared = new ArrayList<GenericStack>();
        var slots = new IPatternDetails.IInput[inputs.length];
        for (int i = 0; i < inputs.length; i++) {
            var choices = inputs[i];
            slots[i] = new SlotOrder.Slot(choices, false);
            declared.add(choices[0]);
        }
        var encoded = processing(declared, List.of(one(output)));
        return new IPatternDetails() {
            @Override public AEItemKey getDefinition() { return encoded.getDefinition(); }
            @Override public IInput[] getInputs() { return slots; }
            @Override public List<GenericStack> getOutputs() { return encoded.getOutputs(); }
            @Override public int hashCode() { return bin; }
        };
    }

    List<IPatternDetails> patterns(AEKey a, AEKey c, AEKey target) {
        int strict = strictFirst ? 1 : 2;
        int flexible = strictFirst ? 2 : 1;
        var plainOnly = SlotOrder.options("P");
        var choices = SlotOrder.options(preferPlain ? "PF" : "FP");
        var fromA = new GenericStack[] {one(a)};
        return switch (shape) {
            case CHAIN -> List.of(pattern(flexible, a, choices), pattern(strict, target, fromA, plainOnly));
            case FORK -> List.of(pattern(flexible, a, choices), pattern(strict, c, plainOnly),
                    pattern(3, target, fromA, new GenericStack[] {one(c)}));
            case FLEX, BUFFER -> List.of(pattern(flexible, a, choices),
                    pattern(strict, c, new GenericStack[]{one(PLAIN), one(EXTRA)}),
                    pattern(3, target, fromA, new GenericStack[]{one(c)}));
            case REVERSE -> List.of(pattern(strict, a, plainOnly), pattern(flexible, target, fromA, choices));
            case GATE, SUFFIX -> List.of(
                    pattern(strict, a, shape == Shape.GATE ? new GenericStack[]{one(c)} : plainOnly),
                    pattern(flexible, target, choices, plainOnly, fromA));
        };
    }

    void record(IPatternDetails pattern, KeyCounter[] slots, KeyCounter consumed, StringBuilder trace) {
        char action = 'T';
        for (int i = 0; i < slots.length; i++) {
            var choices = pattern.getInputs()[i].getPossibleInputs();
            var slot = slots[i];
            long total = 0;
            for (var entry : slot) {
                check(entry.getLongValue() >= 0, "negative shared slot");
                total = Math.addExact(total, entry.getLongValue());
            }
            check(total == 1, "bad shared slot " + label());
            var first = choices[0].what();
            if (choices.length == 2 && choices[1].what().equals(EXTRA)) {
                check(slot.get(PLAIN) == 1 || slot.get(EXTRA) == 1, "bad second branch " + label());
                action = slot.get(PLAIN) == 1 ? 'P' : 'z';
            } else if (choices.length == 2) {
                check(slot.get(PLAIN) == 1 || slot.get(FILLED) == 1, "bad flexible slot " + label());
                action = slot.get(PLAIN) == 1 ? 'p' : 'f';
            } else {
                check(slot.get(first) == 1, "bad fixed slot " + label());
                if (slots.length == 1 || PLAIN.equals(first) && action == 'T') action = 'S';
            }
            consumed.addAll(slot);
        }
        trace.append(action);
    }
}
