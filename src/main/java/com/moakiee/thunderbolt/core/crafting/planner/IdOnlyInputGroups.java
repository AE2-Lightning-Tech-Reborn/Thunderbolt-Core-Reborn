package com.moakiee.thunderbolt.core.crafting.planner;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import org.jetbrains.annotations.Nullable;

import appeng.api.stacks.AEKey;
import appeng.api.stacks.AEKeyType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

/**
 * Calculation-local input substitution groups (same-id closures and stateless fuzzy tag slots).
 * Each concrete member supplies whole input units through a zero-cost edge. There is no copied
 * group stock: strict and fuzzy consumers still draw from the same physical resource. A real
 * recipe therefore needs one group input per slot, not a Cartesian product of substitutes or
 * integer allocations of a large slot multiplier.
 */
final class IdOnlyInputGroups {
    private @Nullable Map<DemandKey, Group> groups;
    private @Nullable Map<DemandKey, DemandKey> tagGroups;

    AEKey register(List<CraftInput<AEKey>> options, CraftGraph.Builder<AEKey> builder,
            Consumer<AEKey> discover, Runnable chargeWork) {
        CraftInput<AEKey> first = options.getFirst();
        var proposed = DemandKey.idOnly(LateBoundOutputKey.physical(first.key()), first.amount());
        for (var option : options) {
            if (option.returned() || option.remainder() != null || option.reusableStockSource() != null
                    || option.amount() != first.amount()
                    || !option.exactAmount().equals(first.exactAmount())
                    || !LateBoundOutputKey.physical(option.key()).dropSecondary().equals(proposed.identity)) {
                return null;
            }
        }
        if (groups == null) groups = new HashMap<>();
        Group group = groups.computeIfAbsent(proposed, key -> new Group(key, new LinkedHashSet<>()));
        for (var option : options) {
            chargeWork.run();
            if (group.members.add(option.key())) {
                builder.pattern(CraftPattern.tagConversion(
                        option.key(), group.key.unitAmount, group.key, group.key));
                discover.accept(option.key());
            }
        }
        return group.key;
    }

    List<CraftInput<AEKey>> normalizeContainerBundles(List<CraftInput<AEKey>> options, boolean allowGrouping,
            Map<AEKey, Long> availability, CraftGraph.Builder<AEKey> builder,
            Consumer<AEKey> discover, Runnable chargeWork) {
        if (allowGrouping) {
            var group = registerTagGroup(options, 1, builder, discover, chargeWork);
            if (group != null) return List.of(group);
        }
        for (int index = 0; index < options.size(); index++) {
            var input = options.get(index);
            if (input.remainder() == null || input.amount() == 1) continue;
            AEKey bundle = registerMembers(List.of(input.key()), input.amount(), builder, discover, chargeWork);
            options.set(index, CraftInput.consumedReturning(bundle, 1, input.remainder()));
            availability.put(bundle, availability.getOrDefault(input.key(), 0L) / input.amount());
        }
        return options;
    }

    @Nullable CraftInput<AEKey> registerTagGroup(List<CraftInput<AEKey>> options, long units,
            CraftGraph.Builder<AEKey> builder, Consumer<AEKey> discover, Runnable chargeWork) {
        CraftInput<AEKey> first = options.getFirst();
        long unitAmount = first.amount();
        BigInteger exactUnit = first.exactAmount();
        List<AEKey> members = new ArrayList<>(options.size());
        for (int i = 0; i < options.size(); i++) {
            CraftInput<AEKey> option = options.get(i);
            if (option.returned() || !Objects.equals(option.remainder(), first.remainder())
                    || option.reusableStockSource() != null
                    || option.amount() != unitAmount
                    || !option.exactAmount().equals(exactUnit)
                    || option.key() instanceof LateBoundOutputKey) {
                return null;
            }
            members.add(option.key());
        }
        AEKey group = registerMembers(List.copyOf(members), unitAmount, builder, discover, chargeWork);
        return first.remainder() == null ? CraftInput.of(group, units)
                : CraftInput.consumedReturning(group, units, first.remainder());
    }

    /** V3 can bind different physical costs to one logical input unit. */
    @Nullable CraftInput<AEKey> registerMixedTag(List<CraftInput<AEKey>> options, long units,
            CraftGraph.Builder<AEKey> builder, Consumer<AEKey> discover, Runnable chargeWork) {
        var first = options.getFirst();
        boolean mixed = false;
        for (var option : options) {
            if (option.returned() || option.remainder() != null || option.reusableStockSource() != null
                    || option.key() instanceof LateBoundOutputKey
                    || !CraftPlannerV3.bounded(option.exactAmount(), option.amount()))
                return null;
            mixed |= option.amount() != first.amount();
        }
        if (!mixed) return null;
        var proposed = DemandKey.mixedTag(options);
        if (tagGroups == null) tagGroups = new HashMap<>();
        var group = tagGroups.putIfAbsent(proposed, proposed);
        if (group != null) return CraftInput.of(group, units);
        for (var option : options) {
            chargeWork.run();
            builder.pattern(CraftPattern.tagConversion(option.key(), option.amount(), proposed, proposed));
            discover.accept(option.key());
        }
        return CraftInput.of(proposed, units);
    }

    private AEKey registerMembers(List<AEKey> members, long unitAmount, CraftGraph.Builder<AEKey> builder,
            Consumer<AEKey> discover, Runnable chargeWork) {
        DemandKey proposed = DemandKey.tagGroup(members, unitAmount);
        if (tagGroups == null) tagGroups = new HashMap<>();
        DemandKey group = tagGroups.putIfAbsent(proposed, proposed);
        if (group != null) {
            if (members.size() == 1) discover.accept(members.getFirst());
            return group;
        }
        for (AEKey member : members) {
            chargeWork.run();
            builder.pattern(CraftPattern.tagConversion(member, unitAmount, proposed, proposed));
            discover.accept(member);
        }
        return proposed;
    }

    static boolean isGroup(AEKey key) {
        return key instanceof DemandKey;
    }

    /** Remove logical transfers before CPU tasks, byte accounting, or AE2 serialization. */
    static CraftPlan<AEKey> project(CraftPlan<AEKey> plan) {
        Map<AEKey, Long> missing = new LinkedHashMap<>();
        plan.missing().forEach((key, amount) -> {
            if (key instanceof DemandKey group) {
                missing.merge(group.representative, Sat.mul(amount, group.unitAmount), Sat::add);
            } else missing.merge(key, amount, Sat::add);
        });
        return new CraftPlan<>(plan.supported(), plan.feasible(), realFirings(plan.firings()),
                plan.usedStock(), plan.usedReusableStock(), missing, physicalDemand(plan.grossDemand()),
                plan.itemsProcessed(), plan.budgetExhausted());
    }

    static ExactCraftPlan<AEKey> project(ExactCraftPlan<AEKey> plan) {
        if (!hasGroup(plan)) {
            return plan;
        }
        Map<AEKey, BigInteger> missing = new LinkedHashMap<>();
        plan.missing().forEach((key, amount) -> {
            if (key instanceof DemandKey group) {
                missing.merge(group.representative, amount.multiply(BigInteger.valueOf(group.unitAmount)),
                        BigInteger::add);
            } else missing.merge(key, amount, BigInteger::add);
        });
        return new ExactCraftPlan<>(realFirings(plan.firings()), plan.usedStock(), missing,
                physicalDemand(plan.grossDemand()), plan.incomplete());
    }

    private static boolean hasGroup(ExactCraftPlan<AEKey> plan) {
        for (CraftPattern<AEKey> pattern : plan.firings().keySet()) {
            if (pattern.source() instanceof DemandKey) return true;
        }
        for (AEKey key : plan.missing().keySet()) {
            if (key instanceof DemandKey) return true;
        }
        for (AEKey key : plan.grossDemand().keySet()) {
            if (key instanceof DemandKey) return true;
        }
        return false;
    }

    private static <N> Map<CraftPattern<AEKey>, N> realFirings(Map<CraftPattern<AEKey>, N> firings) {
        Map<CraftPattern<AEKey>, N> result = new LinkedHashMap<>();
        firings.forEach((pattern, amount) -> {
            if (!(pattern.source() instanceof DemandKey)) result.put(pattern, amount);
        });
        return result;
    }

    private static <N> Map<AEKey, N> physicalDemand(Map<AEKey, N> demand) {
        Map<AEKey, N> result = new LinkedHashMap<>();
        demand.forEach((key, amount) -> {
            // Member inputs already record the physical demand, including the template unit size.
            if (!isGroup(key)) result.put(key, amount);
        });
        return result;
    }

    private record Group(DemandKey key, Set<AEKey> members) {}

    private static final class DemandKey extends AEKey {
        private final AEKey representative;
        private final @Nullable AEKey identity;
        // Uniform groups store keys. Mixed groups also include the per-member
        // costs so two slots cannot borrow one another's cheaper binding.
        private final @Nullable List<?> members;
        private final long unitAmount;
        private final int hash;

        private DemandKey(
                AEKey representative,
                @Nullable AEKey identity,
                @Nullable List<?> members,
                long unitAmount,
                int hash) {
            this.representative = representative;
            this.identity = identity;
            this.members = members;
            this.unitAmount = unitAmount;
            this.hash = hash;
        }

        private static DemandKey idOnly(AEKey representative, long unitAmount) {
            AEKey identity = representative.dropSecondary();
            return new DemandKey(representative, identity, null, unitAmount,
                    31 * identity.hashCode() + Long.hashCode(unitAmount));
        }

        private static DemandKey tagGroup(List<AEKey> members, long unitAmount) {
            return new DemandKey(members.getFirst(), null, members, unitAmount,
                    31 * members.hashCode() + Long.hashCode(unitAmount));
        }

        private static DemandKey mixedTag(List<CraftInput<AEKey>> options) {
            var first = options.getFirst();
            return new DemandKey(first.key(), null, List.copyOf(options), first.amount(), options.hashCode());
        }

        @Override public AEKeyType getType() { return representative.getType(); }
        @Override public AEKey dropSecondary() { return this; }
        @Override public Object getPrimaryKey() { return representative.getPrimaryKey(); }
        @Override public ResourceLocation getId() { return representative.getId(); }
        @Override public boolean hasComponents() { return false; }
        @Override protected Component computeDisplayName() { return representative.getDisplayName(); }
        @Override public CompoundTag toTag(HolderLookup.Provider registries) {
            throw new IllegalStateException("planner-only input group escaped into serialization");
        }
        @Override public void writeToPacket(RegistryFriendlyByteBuf data) {
            throw new IllegalStateException("planner-only input group escaped into a packet");
        }
        @Override public void addDrops(long amount, List<ItemStack> drops, Level level, BlockPos pos) {
            throw new IllegalStateException("planner-only input group escaped into the world");
        }
        @Override public boolean equals(Object other) {
            return other instanceof DemandKey group
                    && unitAmount == group.unitAmount
                    && Objects.equals(identity, group.identity)
                    && Objects.equals(members, group.members);
        }
        @Override public int hashCode() { return hash; }
        @Override public String toString() {
            return members == null
                    ? "id-only(" + identity + ", unit=" + unitAmount + ")"
                    : "tag-group(" + members + ", unit=" + unitAmount + ")";
        }
    }
}
