package com.moakiee.thunderbolt.core.crafting.planner;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.ToLongFunction;

import appeng.api.crafting.IPatternDetails;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.crafting.CraftingPlan;
import com.moakiee.thunderbolt.ae2.crafting.ExactPlanReport;
import com.moakiee.thunderbolt.ae2.crafting.ExactPlanReports;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;

/** Sole boundary from arbitrary precision planning to AE2's display-only long projection. */
final class ExactPlanPreview {
    private static final BigInteger EXACT_THRESHOLD = BigInteger.valueOf(Sat.SAT);

    private ExactPlanPreview() {}

    static <K> boolean needsExact(CraftPlan<K> plan) {
        if (wide(plan.grossDemand()) || wide(plan.usedStock()) || wide(plan.missing())) {
            return true;
        }
        // With non-negative counts, the sum across all products bounds every per-key
        // total. Most ordinary plans are far below the ceiling and need no output map.
        long total = 0;
        for (var entry : plan.firings().entrySet()) {
            long times = entry.getValue();
            var pattern = entry.getKey();
            if (Sat.isSaturated(times)) return true;
            if (times < 0) return needsExactSigned(plan);
            if (!pattern.isOrdinaryBounded() || !pattern.byproducts().isEmpty()) return needsExactByKey(plan);
            total = Sat.add(total, Sat.mul(times, pattern.outputAmount()));
            if (Sat.isSaturated(total)) return needsExactByKey(plan);
        }
        return false;
    }

    private static <K> boolean needsExactByKey(CraftPlan<K> plan) {
        // Check all counts before an early output-saturation return. Signed external plans
        // can cancel an earlier output and must retain the exact arithmetic fallback.
        for (long count : plan.firings().values()) {
            if (Sat.isSaturated(count)) return true;
            if (count < 0) return needsExactSigned(plan);
        }
        var produced = new Object2LongOpenHashMap<K>(Math.min(16, plan.firings().size()));
        for (var entry : plan.firings().entrySet()) {
            long times = entry.getValue();
            var pattern = entry.getKey();
            for (var input : pattern.inputs()) {
                if (input.exactAmount().compareTo(EXACT_THRESHOLD) >= 0) return true;
            }
            if (accumulate(produced, pattern.output(), times, pattern.exactOutputAmount())) return true;
            for (var output : pattern.byproducts()) {
                if (accumulate(produced, output.key(), times, output.exactAmount())) return true;
            }
        }
        return false;
    }

    private static <K> boolean accumulate(Object2LongOpenHashMap<K> produced, K key,
            long times, BigInteger amount) {
        // The exact field is authoritative: public input/output records can carry a
        // separately clamped long projection. Zero firings still produce nothing.
        if (times == 0) return false;
        if (amount.compareTo(EXACT_THRESHOLD) >= 0) return true;
        long total = Sat.add(produced.getLong(key), Sat.mul(times, amount.longValue()));
        if (Sat.isSaturated(total)) return true;
        produced.put(key, total);
        return false;
    }

    private static <K> boolean needsExactSigned(CraftPlan<K> plan) {
        if (wide(plan.firings())) return true;
        Map<K, BigInteger> produced = new HashMap<>();
        for (var entry : plan.firings().entrySet()) {
            BigInteger times = BigInteger.valueOf(entry.getValue());
            CraftPattern<K> pattern = entry.getKey();
            for (var input : pattern.inputs()) {
                if (input.exactAmount().compareTo(EXACT_THRESHOLD) >= 0) return true;
            }
            produced.merge(pattern.output(), times.multiply(pattern.exactOutputAmount()), BigInteger::add);
            for (var output : pattern.byproducts()) {
                produced.merge(output.key(), times.multiply(output.exactAmount()), BigInteger::add);
            }
        }
        return produced.values().stream().anyMatch(value -> value.compareTo(EXACT_THRESHOLD) >= 0);
    }

    private static boolean wide(Map<?, Long> amounts) {
        for (long amount : amounts.values()) if (Sat.isSaturated(amount)) return true;
        return false;
    }

    static CraftingPlan create(AEKey output, long amount, boolean multiplePaths,
            ExactCraftPlan<AEKey> plan, Map<AEKey, DurabilityChain<AEKey>> durability, Set<AEKey> emittable,
            ToLongFunction<AEKey> usableStock) {
        Map<AEKey, BigInteger> used = new HashMap<>();
        Map<AEKey, BigInteger> missing = new HashMap<>();
        Map<AEKey, BigInteger> produced = new HashMap<>();
        Map<AEKey, BigInteger> emitted = new HashMap<>();
        plan.usedStock().forEach((key, value) -> {
            if (emittable.contains(key)) {
                // Match executable plans: virtual stock includes the physical inventory that the
                // requester is allowed to use. Keep the remainder exact even beyond long range.
                BigInteger fromStock = value.min(BigInteger.valueOf(usableStock.applyAsLong(key)));
                if (fromStock.signum() > 0) used.merge(key, fromStock, BigInteger::add);
                BigInteger fromEmitter = value.subtract(fromStock);
                if (fromEmitter.signum() > 0) emitted.merge(key, fromEmitter, BigInteger::add);
            } else if (durability.containsKey(key)) {
                durability.get(key).chargeFromStockExact(value,
                        (actual, count) -> used.merge(actual, count, BigInteger::add));
            } else used.merge(key, value, BigInteger::add);
        });
        plan.missing().forEach((key, value) -> {
            if (emittable.contains(key)) emitted.merge(key, value, BigInteger::add);
            else {
                var chain = durability.get(key);
                missing.merge(LateBoundOutputKey.physical(key), chain == null ? value
                        : ExactDiagnosticPlanner.ceilDiv(value, BigInteger.valueOf(chain.n())), BigInteger::add);
            }
        });
        // A real pattern may have multiple concrete graph routes. Sum their exact firing counts
        // once per real pattern before enumerating its physical outputs (not durability tokens).
        Map<IPatternDetails, BigInteger> firings = new HashMap<>();
        plan.firings().forEach((pattern, count) -> firings.merge(
                (IPatternDetails) pattern.source(), count, BigInteger::add));
        firings.forEach((pattern, count) -> {
            for (var stack : pattern.getOutputs()) {
                produced.merge(stack.what(), BigInteger.valueOf(stack.amount()).multiply(count), BigInteger::add);
            }
        });
        emitted.forEach((key, value) -> {
            used.merge(key, value, BigInteger::add);
            produced.merge(key, value, BigInteger::add);
        });
        Set<AEKey> keys = new java.util.HashSet<>(used.keySet());
        keys.addAll(missing.keySet());
        keys.addAll(produced.keySet());
        Map<AEKey, ExactPlanReport.Amounts> entries = new HashMap<>();
        for (var key : keys) {
            entries.put(key, new ExactPlanReport.Amounts(used.getOrDefault(key, BigInteger.ZERO),
                    missing.getOrDefault(key, BigInteger.ZERO), produced.getOrDefault(key, BigInteger.ZERO)));
        }
        BigInteger bytes = bytes(plan, durability.keySet());
        // No executable pattern counts cross this boundary. simulation=true also blocks native
        // auto-start, and the exact attachment is checked at the server submission boundary.
        var projection = new CraftingPlan(new GenericStack(output, amount), ExactPlanReport.project(bytes),
                true, multiplePaths, project(used), new KeyCounter(), project(missing), Map.of());
        ExactPlanReports.attach(projection, new ExactPlanReport(bytes, entries, plan.incomplete()));
        ExactPlanReports.attachFirings(projection, firings);
        return projection;
    }

    static BigInteger bytes(ExactCraftPlan<AEKey> plan, Set<AEKey> durability) {
        return plan.byteCost(key -> key.getType().getAmountPerByte(), durability);
    }

    private static KeyCounter project(Map<AEKey, BigInteger> exact) {
        var counter = new KeyCounter();
        exact.forEach((key, value) -> counter.set(key, ExactPlanReport.project(value)));
        return counter;
    }
}
