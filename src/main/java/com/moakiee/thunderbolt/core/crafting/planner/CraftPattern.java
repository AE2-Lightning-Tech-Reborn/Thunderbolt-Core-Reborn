package com.moakiee.thunderbolt.core.crafting.planner;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * A single crafting pattern (recipe) in the planner's view: it produces {@code outputAmount} of
 * {@code output} per firing, consuming the given {@code inputs}.
 *
 * <p>The primary {@code output} is modeled directly; every other item produced per firing is a
 * {@link CraftOutput byproduct}. The v1 closed-form planner ignores byproducts (and its caller
 * declines such patterns), while the v2 planner ({@code CraftPlannerV2}) routes byproducts into a
 * shared pool for opportunistic reuse. {@code source} is an opaque handle back to the original recipe
 * object (e.g. AE2 {@code IPatternDetails}); the planner uses its identity to group concrete fuzzy
 * expansions of one real recipe and as the {@link CraftPlan#firings()} key.
 *
 * @param <K> item key type
 */
public final class CraftPattern<K> {

    private static final BigInteger MAX_LONG = BigInteger.valueOf(Long.MAX_VALUE);
    private static final byte FLAG_STATEFUL_INPUTS = 1 << 0;
    private static final byte FLAG_HOST_FEEDBACK_SEED = 1 << 1;
    private static final byte FLAG_UNBOUNDED_INPUTS = 1 << 2;
    private static final byte FLAG_ORDINARY_BOUNDED = 1 << 3;

    private final K output;
    private final long outputAmount;
    private final BigInteger exactOutputAmount;
    private final List<CraftInput<K>> inputs;
    private final List<CraftOutput<K>> byproducts;
    private final Object source;
    private final List<List<CraftInput<K>>> executionSlots;
    private final int executionCost;
    private final byte flags;

    public CraftPattern(K output, long outputAmount, List<CraftInput<K>> inputs, Object source) {
        this(output, outputAmount, inputs, List.of(), source);
    }

    public CraftPattern(K output, long outputAmount, List<CraftInput<K>> inputs,
                        List<CraftOutput<K>> byproducts, Object source) {
        this(output, BigInteger.valueOf(outputAmount), inputs, byproducts, source);
    }

    public CraftPattern(K output, BigInteger outputAmount, List<CraftInput<K>> inputs,
                        List<CraftOutput<K>> byproducts, Object source) {
        this(output, outputAmount, inputs, byproducts, source, List.of());
    }

    public CraftPattern(K output, BigInteger outputAmount, List<CraftInput<K>> inputs,
                        List<CraftOutput<K>> byproducts, Object source,
                        List<List<CraftInput<K>>> executionSlots) {
        this(output, outputAmount, inputs, byproducts, source, executionSlots, 1, false);
    }

    private CraftPattern(K output, BigInteger outputAmount, List<CraftInput<K>> inputs,
                         List<CraftOutput<K>> byproducts, Object source,
                         List<List<CraftInput<K>>> executionSlots, int executionCost, boolean tagConversion) {
        if (tagConversion ? executionCost != 0 : executionCost <= 0)
            throw new IllegalArgumentException("ordinary executionCost must be positive; only tag conversion is free");
        this.output = Objects.requireNonNull(output, "output");
        if (outputAmount.signum() <= 0) {
            throw new IllegalArgumentException("outputAmount must be > 0, was " + outputAmount);
        }
        this.exactOutputAmount = outputAmount;
        this.outputAmount = outputAmount.bitLength() <= 63
                ? outputAmount.longValue()
                : outputAmount.min(MAX_LONG).longValueExact();
        var snapshot = List.copyOf(inputs);
        boolean stateful = false;
        boolean hostFeedbackSeed = false;
        boolean hasRemainder = false;
        boolean unboundedInputs = false;
        int catalystSlots = 0;
        for (int slot = 0, sLen = snapshot.size(); slot < sLen; slot++) {
            CraftInput<K> input = snapshot.get(slot);
            boolean returned = input.returned();
            boolean hasRem = input.remainder() != null;
            boolean hasReusable = input.reusableStockSource() != null;
            stateful |= returned || hasRem || hasReusable;
            hasRemainder |= hasRem;
            if (!unboundedInputs && !CraftPlannerV3.bounded(input.exactAmount(), input.amount())) {
                unboundedInputs = true;
            }
            if (returned && input.uses() == CraftInput.INFINITE_USES) {
                if (hasReusable) hostFeedbackSeed = true;
                else if (!hasRem) catalystSlots++;
            }
        }
        if (catalystSlots > 1) {
            this.inputs = combineSimultaneousCatalysts(snapshot);
            unboundedInputs = false;
            for (int slot = 0, sLen = this.inputs.size(); slot < sLen; slot++) {
                CraftInput<K> input = this.inputs.get(slot);
                if (!CraftPlannerV3.bounded(input.exactAmount(), input.amount())) {
                    unboundedInputs = true;
                    break;
                }
            }
        } else {
            this.inputs = snapshot;
        }
        this.byproducts = hasRemainder
                ? normalizeByproducts(this.inputs, byproducts)
                : (byproducts.isEmpty() ? List.of() : List.copyOf(byproducts));
        this.source = source;
        this.executionSlots = executionSlots.isEmpty() ? List.of()
                : executionSlots.stream().map(List::copyOf).toList();
        this.executionCost = executionCost;
        boolean ordinaryBounded = !stateful && this.executionSlots.isEmpty() && !unboundedInputs
                && CraftPlannerV3.bounded(this.exactOutputAmount, this.outputAmount);
        if (ordinaryBounded && !this.byproducts.isEmpty()) {
            for (int i = 0, n = this.byproducts.size(); i < n; i++) {
                CraftOutput<K> side = this.byproducts.get(i);
                if (!CraftPlannerV3.bounded(side.exactAmount(), side.amount())) {
                    ordinaryBounded = false;
                    break;
                }
            }
        }
        byte f = 0;
        if (stateful) f |= FLAG_STATEFUL_INPUTS;
        if (hostFeedbackSeed) f |= FLAG_HOST_FEEDBACK_SEED;
        if (unboundedInputs) f |= FLAG_UNBOUNDED_INPUTS;
        if (ordinaryBounded) f |= FLAG_ORDINARY_BOUNDED;
        this.flags = f;
    }

    /** Fast internal constructor for primary-only projections that keep identical normalized inputs. */
    private CraftPattern(CraftPattern<K> original, List<CraftOutput<K>> projectedByproducts) {
        this.output = original.output;
        this.outputAmount = original.outputAmount;
        this.exactOutputAmount = original.exactOutputAmount;
        this.inputs = original.inputs;
        this.byproducts = projectedByproducts;
        this.source = original.source;
        this.executionSlots = original.executionSlots;
        this.executionCost = original.executionCost;
        byte f = (byte) (original.flags & ~FLAG_ORDINARY_BOUNDED);
        if ((f & (FLAG_STATEFUL_INPUTS | FLAG_UNBOUNDED_INPUTS)) == 0
                && this.executionSlots.isEmpty()
                && CraftPlannerV3.bounded(this.exactOutputAmount, this.outputAmount)) {
            f |= FLAG_ORDINARY_BOUNDED;
        }
        this.flags = f;
    }

    private static <K> List<CraftInput<K>> combineSimultaneousCatalysts(List<CraftInput<K>> inputs) {
        var positions = new LinkedHashMap<K, Integer>();
        var result = new ArrayList<CraftInput<K>>(inputs.size());
        for (var input : inputs) {
            if (input.returned() && input.uses() == CraftInput.INFINITE_USES
                    && input.reusableStockSource() == null && input.remainder() == null) {
                Integer position = positions.putIfAbsent(input.key(), result.size());
                if (position != null) {
                    var previous = result.get(position);
                    result.set(position, new CraftInput<>(input.key(), Sat.add(previous.amount(), input.amount()),
                            true, CraftInput.INFINITE_USES, null, null, previous.exactAmount().add(input.exactAmount())));
                    continue;
                }
            }
            result.add(input);
        }
        return result.size() == inputs.size() ? inputs : List.copyOf(result);
    }

    /**
     * A graph export's virtual member-to-tag edge, not a machine operation. The edge still
     * consumes one member and supplies one tag unit, so stock accounting and execution proofs
     * retain it. Exporters must identify tags explicitly; an ordinary 1:1 recipe is not free.
     */
    public static <K> CraftPattern<K> tagConversion(K member, K tag, Object source) {
        return tagConversion(member, 1, tag, source);
    }

    /** One indivisible member bundle supplies one logical input unit, without a machine firing. */
    public static <K> CraftPattern<K> tagConversion(K member, long unitAmount, K tag, Object source) {
        return new CraftPattern<>(tag, BigInteger.ONE, List.of(CraftInput.of(member, unitAmount)),
                List.of(), source, List.of(), 0, true);
    }

    /**
     * An ordinary recipe with an explicit positive execution cost per firing. All outputs belong
     * to that same firing: byproducts do not add another execution charge. Zero remains reserved
     * for the pure member-to-tag factory, never inferred from a recipe's inputs or source.
     */
    public static <K> CraftPattern<K> weighted(K output, long outputAmount, List<CraftInput<K>> inputs,
            List<CraftOutput<K>> byproducts, Object source, int executionCost) {
        return weighted(output, BigInteger.valueOf(outputAmount), inputs, byproducts, source, executionCost);
    }

    public static <K> CraftPattern<K> weighted(K output, BigInteger outputAmount, List<CraftInput<K>> inputs,
            List<CraftOutput<K>> byproducts, Object source, int executionCost) {
        return new CraftPattern<>(output, outputAmount, inputs, byproducts, source, List.of(), executionCost, false);
    }

    /** Cost per firing: one by default, a positive explicit weight, or zero for tag conversion. */
    public int executionCost() {
        return executionCost;
    }

    public boolean hasStatefulInputs() {
        return (flags & FLAG_STATEFUL_INPUTS) != 0;
    }

    boolean hasHostFeedbackSeed() {
        return (flags & FLAG_HOST_FEEDBACK_SEED) != 0;
    }

    boolean hasUnboundedInputs() {
        return (flags & FLAG_UNBOUNDED_INPUTS) != 0;
    }

    boolean isOrdinaryBounded() {
        return (flags & FLAG_ORDINARY_BOUNDED) != 0;
    }

    /** Preserve objective/source metadata when an internal material projection drops side outputs. */
    CraftPattern<K> projectMaterials(List<CraftInput<K>> inputs, List<CraftOutput<K>> byproducts) {
        if (executionCost == 0) {
            if (!this.inputs.equals(inputs) || !byproducts.isEmpty())
                throw new IllegalArgumentException("a tag projection must retain its member bundle edge");
            return this;
        }
        if (inputs == this.inputs && byproducts.isEmpty() && !hasStatefulInputs()) {
            return this.byproducts.isEmpty() ? this : new CraftPattern<>(this, List.of());
        }
        return new CraftPattern<>(output, exactOutputAmount, inputs, byproducts, source,
                executionSlots, executionCost, false);
    }

    /**
     * Canonicalizes a consumed container's remainder into the ordinary byproduct list.
     *
     * <p>Older graph exporters already appended that output explicitly, while direct graph callers
     * often supplied only {@link CraftInput#remainder()}. An explicitly declared output for the same
     * key therefore wins for compatibility; otherwise all remainder amounts for that key are merged
     * and appended once. The input keeps its remainder metadata solely for bootstrap/order proofs.</p>
     */
    private static <K> List<CraftOutput<K>> normalizeByproducts(
            List<CraftInput<K>> inputs, List<CraftOutput<K>> declared) {
        List<CraftOutput<K>> result = new ArrayList<>(declared);
        Set<K> explicitKeys = declared.isEmpty() ? Set.of() : new LinkedHashSet<>(declared.size() * 2);
        for (int i = 0, n = declared.size(); i < n; i++) explicitKeys.add(declared.get(i).key());
        Map<K, BigInteger> inferred = null;
        for (int i = 0, n = inputs.size(); i < n; i++) {
            CraftInput<K> input = inputs.get(i);
            K remainder = input.remainder();
            if (remainder != null && !explicitKeys.contains(remainder)) {
                if (inferred == null) inferred = new LinkedHashMap<>();
                inferred.merge(remainder, input.exactAmount(), BigInteger::add);
            }
        }
        if (inferred != null) {
            inferred.forEach((key, amount) -> result.add(CraftOutput.exact(key, amount)));
        }
        return result.isEmpty() ? List.of() : List.copyOf(result);
    }

    public K output() {
        return output;
    }

    public BigInteger exactOutputAmount() {
        return exactOutputAmount;
    }

    public long outputAmount() {
        return outputAmount;
    }

    public List<CraftInput<K>> inputs() {
        return inputs;
    }

    /** Extra outputs produced per firing besides the primary {@link #output()}. Empty if none. */
    public List<CraftOutput<K>> byproducts() {
        return byproducts;
    }

    /** Opaque handle to the originating recipe; may be {@code null} in tests. */
    public Object source() {
        return source;
    }

    /** Legacy opt-in allocation metadata. Built-in planners no longer populate this field. */
    @Deprecated
    public List<List<CraftInput<K>>> executionSlots() {
        return executionSlots;
    }

    @Override
    public String toString() {
        return "CraftPattern[" + outputAmount + "x" + output + " <- " + inputs + "]";
    }
}
