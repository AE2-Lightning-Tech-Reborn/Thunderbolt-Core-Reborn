package com.moakiee.thunderbolt.core.crafting.planner;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Wide-number diagnostic sweep over the shared normalized graph and byproduct schedule.
 * Uses the same aggregated demand/stock/recipe-capacity model as its linear backbone.
 * Quantities are never rounded or capped. The result is display-only: bounded route selection
 * and conservative cycle cuts are not a proof that every alternative is infeasible.
 */
final class ExactDiagnosticPlanner<K> {
    private static final BigInteger ZERO = BigInteger.ZERO;
    private static final int SMALL_INPUT_LIMIT = 8;
    private final CraftGraph<K> graph;
    private final List<K> order;
    private final Map<K, List<CraftPattern<K>>> patterns;
    private final Map<CraftPattern<K>, Set<K>> suppressedByproducts;
    private final Map<CraftPattern<K>, Map<K, Long>> bootstrap;
    private final Set<K> emitted;
    private final Map<K, BigInteger> capacity = new HashMap<>();
    private final Set<K> unlimited = new java.util.HashSet<>();
    private final Map<K, BigInteger> need = new HashMap<>();
    private final Map<K, BigInteger> surplus = new HashMap<>();
    private final Map<K, BigInteger> used = new HashMap<>();
    private final Map<K, BigInteger> missing = new HashMap<>();
    private final Map<K, BigInteger> gross = new HashMap<>();
    private final Map<Object, Map<K, BigInteger>> seeds = new HashMap<>();
    private final Map<ReusableStockKey<K>, BigInteger> privateLeft = new HashMap<>();
    private final Map<CraftPattern<K>, BigInteger> fired = new IdentityHashMap<>();

    /** Exact display reuses this calculation's normalization, independent of the routing policy. */
    static <K> ExactCraftPlan<K> planWithSession(CraftGraph<K> graph, K target,
            BigInteger amount, PlannerSession<K> session, Set<K> emitted) {
        if (amount.signum() <= 0) throw new IllegalArgumentException("amount");
        ExactDiagnosticPlanner.checked(amount);
        int reachableWork = session.reachableWork(graph, target);
        PreparedGraph<K> prepared = session.defaultPreparation();
        if (prepared == null) {
            if (reachableWork > PlannerWork.MAX_REACHABLE_PLANNING_WORK) {
                return new ExactCraftPlan<>(Map.of(), Map.of(), Map.of(target, amount),
                        Map.of(target, amount), true);
            }
            var deterministicDag = session.requireFullPreparation ? null : session.deterministicOrdinaryDag;
            if (deterministicDag != null) {
                return planDeterministicOrdinaryDag(graph, amount, deterministicDag, emitted);
            }
            // Exact display needs only the default orientation's normalized graph, without
            // spending search/orientation retries on a saturating long-path shortage probe.
            prepared = FixedOrderAllocator.prepareDefaultOrientation(graph, target, session);
        }
        if (prepared == null) {
            return new ExactCraftPlan<>(Map.of(), Map.of(), Map.of(target, amount),
                    Map.of(target, amount), true);
        }
        return new ExactDiagnosticPlanner<>(graph, prepared.byproductSchedule.order(),
                prepared.patternsByOutput, prepared.suppressedPositiveFeedbackOutputs,
                prepared.linearContainerBootstrapReserves, emitted)
                .plan(target, amount, prepared.seedOrdered || !prepared.cutOutputs.isEmpty()
                        || prepared.contendedOutputCount > 0);
    }

    @SuppressWarnings("unchecked")
    static <K> ExactCraftPlan<K> planDeterministicOrdinaryDag(
            CraftGraph<K> graph,
            BigInteger amount,
            PrimaryInputIndex.DeterministicOrdinaryDag<K> dag,
            Set<K> emitted) {
        PlanningCancellation.check();
        Object[] keys = dag.keys;
        CraftPattern<K>[] patterns = dag.patterns;
        int[] inputStarts = dag.inputStarts;
        int[] inputKeyIds = dag.inputKeyIds;
        int[] topoOrder = dag.topoOrder;
        boolean hasSimpleCatalysts = dag.hasSimpleCatalysts();
        int n = keys.length;
        BigInteger[] need = new BigInteger[n];
        need[0] = amount;

        boolean hasEmitted = emitted != null && !emitted.isEmpty();
        Map<CraftPattern<K>, BigInteger> fired = new IdentityHashMap<>();
        Map<K, BigInteger> used = new HashMap<>();
        Map<K, BigInteger> missing = new HashMap<>();
        Map<K, BigInteger> gross = new HashMap<>();

        for (int step = 0; step < n; step++) {
            if ((step & 255) == 0 && step > 0) PlanningCancellation.check();
            int i = topoOrder == null ? step : topoOrder[step];
            BigInteger requested = need[i];
            if (requested == null || requested.signum() == 0) continue;
            K key = (K) keys[i];
            gross.put(key, requested);
            BigInteger remaining = requested;
            BigInteger available = graph.exactStock(key);
            long reserved = graph.seedOnlyStock(key);
            if (reserved > 0) available = available.subtract(BigInteger.valueOf(reserved)).max(BigInteger.ZERO);
            BigInteger fromStock = (hasEmitted && emitted.contains(key)) ? remaining : remaining.min(available);
            if (fromStock.signum() > 0) {
                used.put(key, fromStock);
                remaining = remaining.subtract(fromStock);
            }
            if (remaining.signum() == 0) continue;
            CraftPattern<K> pattern = i < patterns.length ? patterns[i] : null;
            if (pattern == null) {
                missing.put(key, remaining);
                continue;
            }
            BigInteger times = ExactDiagnosticPlanner.checked(
                    ExactDiagnosticPlanner.ceilDiv(remaining, pattern.exactOutputAmount()));
            fired.put(pattern, times);
            List<CraftInput<K>> inputs = pattern.inputs();
            int inStart = inputStarts[i];
            for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                if ((s & 4095) == 0 && s > 0) PlanningCancellation.check();
                CraftInput<K> input = inputs.get(s);
                int inId = inputKeyIds[inStart + s];
                BigInteger prev = need[inId];
                if (hasSimpleCatalysts && input.returned()) {
                    BigInteger req = ExactDiagnosticPlanner.checked(input.exactAmount());
                    need[inId] = prev == null ? req : prev.max(req);
                } else {
                    BigInteger req = ExactDiagnosticPlanner.checked(input.exactAmount().multiply(times));
                    need[inId] = prev == null ? req : ExactDiagnosticPlanner.checked(prev.add(req));
                }
            }
        }
        return new ExactCraftPlan<>(fired, used, missing, gross, false);
    }

    ExactDiagnosticPlanner(CraftGraph<K> graph, List<K> order,
            Map<K, List<CraftPattern<K>>> patterns,
            Map<CraftPattern<K>, Set<K>> suppressedByproducts,
            Map<CraftPattern<K>, Map<K, Long>> bootstrap, Set<K> emitted) {
        this.graph = graph;
        this.order = order;
        this.patterns = patterns;
        this.suppressedByproducts = suppressedByproducts;
        this.bootstrap = bootstrap;
        this.emitted = emitted;
        graph.reusableStock().forEach((key, value) -> privateLeft.put(key, BigInteger.valueOf(value)));
    }

    ExactCraftPlan<K> plan(K target, BigInteger amount, boolean incomplete) {
        buildCapacity();
        need.put(target, amount);
        for (int idx = 0, orderLen = order.size(); idx < orderLen; idx++) {
            PlanningCancellation.check();
            K key = order.get(idx);
            BigInteger requested = need.get(key);
            if (requested == null || requested.signum() == 0) continue;
            gross.put(key, requested);
            BigInteger remaining = requested;
            if (!surplus.isEmpty()) {
                BigInteger availSurplus = surplus.get(key);
                if (availSurplus != null && availSurplus.signum() > 0) {
                    BigInteger fromSurplus = remaining.min(availSurplus);
                    BigInteger left = availSurplus.subtract(fromSurplus);
                    if (left.signum() == 0) surplus.remove(key);
                    else surplus.put(key, left);
                    remaining = remaining.subtract(fromSurplus);
                }
            }
            if (remaining.signum() > 0) {
                BigInteger usable = graph.exactStock(key).subtract(selfSeedReserve(key)).max(ZERO);
                BigInteger fromStock = emitted.contains(key) ? remaining : remaining.min(usable);
                if (fromStock.signum() > 0) {
                    used.put(key, fromStock);
                    remaining = remaining.subtract(fromStock);
                }
            }
            if (remaining.signum() == 0) continue;
            List<CraftPattern<K>> rawCandidates = patterns.get(key);
            if (rawCandidates == null || rawCandidates.isEmpty()) {
                missing.put(key, remaining);
                continue;
            }
            int candCount = rawCandidates.size();
            if (candCount == 1) {
                CraftPattern<K> only = rawCandidates.get(0);
                BigInteger times = supported(only, remaining, true);
                if (times.signum() > 0) {
                    BigInteger allocated = times.multiply(only.exactOutputAmount()).min(remaining);
                    fire(only, times, allocated);
                    remaining = remaining.subtract(allocated);
                }
                if (remaining.signum() > 0) {
                    fire(only, ceilDiv(remaining, only.exactOutputAmount()), remaining);
                }
                continue;
            }
            if (candCount == 2) {
                CraftPattern<K> p0 = rawCandidates.get(0);
                CraftPattern<K> p1 = rawCandidates.get(1);
                BigInteger s0 = supported(p0, remaining, true);
                BigInteger s1 = supported(p1, remaining, true);
                CraftPattern<K> first, second;
                BigInteger firstScore, secondScore;
                if (s0.compareTo(s1) >= 0) {
                    first = p0; firstScore = s0;
                    second = p1; secondScore = s1;
                } else {
                    first = p1; firstScore = s1;
                    second = p0; secondScore = s0;
                }
                if (firstScore.signum() > 0) {
                    BigInteger allocated = firstScore.multiply(first.exactOutputAmount()).min(remaining);
                    fire(first, firstScore, allocated);
                    remaining = remaining.subtract(allocated);
                    if (remaining.signum() > 0) {
                        BigInteger times = supported(second, remaining, true);
                        if (times.signum() > 0) {
                            BigInteger alloc2 = times.multiply(second.exactOutputAmount()).min(remaining);
                            fire(second, times, alloc2);
                            remaining = remaining.subtract(alloc2);
                        }
                    }
                }
                if (remaining.signum() > 0) {
                    fire(first, ceilDiv(remaining, first.exactOutputAmount()), remaining);
                    if (key.equals(target)) ExactRecipeMix.reduceShortage(graph, rawCandidates, emitted, fired, need);
                }
                continue;
            }
            BigInteger[] scores = new BigInteger[candCount];
            Integer[] indices = new Integer[candCount];
            for (int i = 0; i < candCount; i++) {
                scores[i] = supported(rawCandidates.get(i), remaining, true);
                indices[i] = i;
            }
            Arrays.sort(indices, (ia, ib) -> scores[ib].compareTo(scores[ia]));
            int firstIdx = indices[0];
            if (scores[firstIdx].signum() > 0) {
                boolean stateChanged = false;
                for (int i = 0; i < candCount; i++) {
                    if (remaining.signum() == 0) break;
                    int idxCand = indices[i];
                    CraftPattern<K> pattern = rawCandidates.get(idxCand);
                    BigInteger times = stateChanged ? supported(pattern, remaining, true) : scores[idxCand];
                    if (times.signum() == 0) continue;
                    BigInteger allocated = times.multiply(pattern.exactOutputAmount()).min(remaining);
                    fire(pattern, times, allocated);
                    remaining = remaining.subtract(allocated);
                    stateChanged = true;
                }
            }
            if (remaining.signum() > 0) {
                CraftPattern<K> route = rawCandidates.get(firstIdx);
                fire(route, ceilDiv(remaining, route.exactOutputAmount()), remaining);
                if (key.equals(target)) ExactRecipeMix.reduceShortage(graph, rawCandidates, emitted, fired, need);
            }
        }
        // A normalized cycle/bootstrap may refer to a key outside the acyclic sweep.
        // Keep that unresolved demand visible instead of silently dropping it, funding
        // startup reserves from any remaining network stock before reporting a shortage.
        for (var entry : need.entrySet()) {
            K key = entry.getKey();
            BigInteger unresolved = entry.getValue().subtract(get(gross, key)).max(ZERO);
            if (unresolved.signum() > 0) {
                gross.put(key, entry.getValue());
                BigInteger remainingStock = graph.exactStock(key).subtract(get(used, key)).max(ZERO);
                BigInteger fromStock = emitted.contains(key) ? unresolved : unresolved.min(remainingStock);
                if (fromStock.signum() > 0) {
                    add(used, key, fromStock);
                    unresolved = unresolved.subtract(fromStock);
                }
                if (unresolved.signum() > 0) {
                    add(missing, key, unresolved);
                    incomplete = true;
                }
            }
        }
        return new ExactCraftPlan<>(fired, used, missing, gross, incomplete);
    }

    private BigInteger selfSeedReserve(K key) {
        BigInteger reserve = BigInteger.valueOf(graph.seedOnlyStock(key));
        List<CraftPattern<K>> keyPatterns = patterns.get(key);
        if (keyPatterns != null) {
            for (int i = 0, len = keyPatterns.size(); i < len; i++) {
                List<CraftInput<K>> inputs = keyPatterns.get(i).inputs();
                for (int j = 0, inLen = inputs.size(); j < inLen; j++) {
                    CraftInput<K> input = inputs.get(j);
                    if (input.returned() && input.uses() == CraftInput.INFINITE_USES && input.key().equals(key)) {
                        reserve = reserve.max(input.exactAmount());
                    }
                }
            }
        }
        return reserve;
    }

    private void buildCapacity() {
        for (int i = order.size() - 1; i >= 0; i--) {
            PlanningCancellation.check();
            K key = order.get(i);
            if (emitted.contains(key)) {
                unlimited.add(key);
                continue;
            }
            BigInteger total = graph.exactStock(key);
            List<CraftPattern<K>> keyPatterns = patterns.get(key);
            if (keyPatterns != null) {
                boolean becameUnlimited = false;
                for (int p = 0, pLen = keyPatterns.size(); p < pLen; p++) {
                    CraftPattern<K> pattern = keyPatterns.get(p);
                    BigInteger bound = patternCapacityBound(pattern);
                    if (bound == null) {
                        unlimited.add(key);
                        becameUnlimited = true;
                        break;
                    }
                    if (bound.signum() > 0) {
                        total = checked(total.add(bound.multiply(pattern.exactOutputAmount())));
                    }
                }
                if (becameUnlimited) continue;
            }
            if (total.signum() > 0) {
                capacity.put(key, total);
            }
        }
    }

    private BigInteger patternCapacityBound(CraftPattern<K> pattern) {
        List<CraftInput<K>> inputs = pattern.inputs();
        int sLen = inputs.size();
        BigInteger bound = null; // Explicit infinity, never a large finite sentinel.
        Map<K, BigInteger> perFiring = null;
        for (int s = 0; s < sLen; s++) {
            CraftInput<K> input = inputs.get(s);
            K inKey = input.key();
            if (unlimited.contains(inKey)) continue;
            BigInteger available = get(capacity, inKey);
            if (input.reusableStockSource() != null) {
                for (K actual : graph.reusableStockCandidates(input.reusableStockSource(), inKey)) {
                    available = available.add(BigInteger.valueOf(graph.reusableStock(
                            input.reusableStockSource().storageScope(), actual)));
                }
            }
            if (!input.returned()) {
                if (available.signum() == 0) {
                    return ZERO;
                }
                BigInteger perUnit;
                if (sLen <= SMALL_INPUT_LIMIT) {
                    perUnit = cumulativeNormalAmount(inputs, s, inKey, input.exactAmount());
                } else {
                    if (perFiring == null) perFiring = new HashMap<>();
                    perUnit = perFiring.merge(inKey, input.exactAmount(), BigInteger::add);
                }
                BigInteger candidate = available.divide(perUnit);
                if (candidate.signum() == 0) return ZERO;
                bound = bound == null ? candidate : bound.min(candidate);
            } else if (input.uses() == CraftInput.INFINITE_USES) {
                if (available.compareTo(input.exactAmount()) < 0) return ZERO;
            } else {
                if (available.signum() == 0) return ZERO;
                BigInteger candidate = available.divide(input.exactAmount())
                        .multiply(BigInteger.valueOf(input.uses()));
                if (candidate.signum() == 0) return ZERO;
                bound = bound == null ? candidate : bound.min(candidate);
            }
        }
        return bound;
    }

    private BigInteger supported(CraftPattern<K> pattern, BigInteger demand, boolean reserved) {
        BigInteger limit = ceilDiv(demand, pattern.exactOutputAmount());
        if (limit.signum() == 0) return ZERO;
        List<CraftInput<K>> inputs = pattern.inputs();
        int sLen = inputs.size();
        Map<K, BigInteger> perFiring = null;
        for (int s = 0; s < sLen; s++) {
            CraftInput<K> input = inputs.get(s);
            K inKey = input.key();
            if (unlimited.contains(inKey)) continue;
            // Earlier selected recipes can supply a substitute solely as a byproduct. Its
            // standalone capacity is zero, but the live surplus must still win over a missing
            // encoded template when choosing a same-id conversion route.
            BigInteger available = get(capacity, inKey);
            if (!surplus.isEmpty()) {
                BigInteger sup = surplus.get(inKey);
                if (sup != null && sup.signum() > 0) available = available.add(sup);
            }
            if (reserved) {
                BigInteger req = need.get(inKey);
                if (req != null && req.signum() > 0) {
                    available = available.subtract(req);
                    if (available.signum() <= 0) available = ZERO;
                }
            }
            if (input.reusableStockSource() != null) {
                for (K actual : graph.reusableStockCandidates(input.reusableStockSource(), inKey)) {
                    BigInteger priv = privateLeft.get(new ReusableStockKey<>(
                            input.reusableStockSource().storageScope(), actual));
                    if (priv != null && priv.signum() > 0) available = available.add(priv);
                }
            }
            if (!input.returned()) {
                if (available.signum() == 0) return ZERO;
                BigInteger perUnit;
                if (sLen <= SMALL_INPUT_LIMIT) {
                    perUnit = cumulativeNormalAmount(inputs, s, inKey, input.exactAmount());
                } else {
                    if (perFiring == null) perFiring = new HashMap<>();
                    perUnit = perFiring.merge(inKey, input.exactAmount(), BigInteger::add);
                }
                BigInteger cap = available.divide(perUnit);
                if (cap.signum() == 0) return ZERO;
                limit = limit.min(cap);
            } else if (input.uses() == CraftInput.INFINITE_USES) {
                if (available.compareTo(input.exactAmount()) < 0) return ZERO;
            } else {
                if (available.signum() == 0) return ZERO;
                BigInteger cap = available.divide(input.exactAmount())
                        .multiply(BigInteger.valueOf(input.uses()));
                if (cap.signum() == 0) return ZERO;
                limit = limit.min(cap);
            }
        }
        return limit;
    }

    /** Zero-allocation cumulative per-firing normal amount for short patterns ({@code <= 8} slots). */
    private static <K> BigInteger cumulativeNormalAmount(
            List<CraftInput<K>> inputs, int slot, K key, BigInteger currentAmount) {
        BigInteger total = currentAmount;
        for (int prev = 0; prev < slot; prev++) {
            CraftInput<K> earlier = inputs.get(prev);
            if (!earlier.returned() && earlier.key().equals(key)) {
                total = total.add(earlier.exactAmount());
            }
        }
        return total;
    }

    private void fire(CraftPattern<K> pattern, BigInteger times, BigInteger allocated) {
        BigInteger previous = fired.getOrDefault(pattern, ZERO);
        BigInteger total = checked(previous.add(times));
        fired.put(pattern, total);
        List<CraftInput<K>> inputs = pattern.inputs();
        for (int i = 0, len = inputs.size(); i < len; i++) {
            CraftInput<K> input = inputs.get(i);
            BigInteger required = input.unitsForExact(total).subtract(input.unitsForExact(previous));
            if (input.returned() && input.uses() == CraftInput.INFINITE_USES) {
                Object scope = input.reusableStockSource() == null ? this : input.reusableStockSource().poolScope();
                Map<K, BigInteger> pool = seeds.computeIfAbsent(scope, ignored -> new HashMap<>());
                BigInteger old = get(pool, input.key());
                required = input.exactAmount().subtract(old).max(ZERO);
                pool.put(input.key(), old.max(input.exactAmount()));
                if (input.reusableStockSource() != null) {
                    for (K actual : graph.reusableStockCandidates(input.reusableStockSource(), input.key())) {
                        var privateKey = new ReusableStockKey<>(input.reusableStockSource().storageScope(), actual);
                        BigInteger have = privateLeft.getOrDefault(privateKey, ZERO);
                        BigInteger take = required.min(have);
                        privateLeft.put(privateKey, have.subtract(take));
                        required = required.subtract(take);
                    }
                }
            }
            if (required.signum() > 0) add(need, input.key(), required);
        }
        List<CraftOutput<K>> byproducts = pattern.byproducts();
        if (!byproducts.isEmpty()) {
            Set<K> suppressed = suppressedByproducts.get(pattern);
            Map<K, Long> reserves = bootstrap.get(pattern);
            for (int i = 0, len = byproducts.size(); i < len; i++) {
                CraftOutput<K> output = byproducts.get(i);
                if (suppressed != null && suppressed.contains(output.key())) continue;
                long reserveLong = reserves == null ? 0L : reserves.getOrDefault(output.key(), 0L);
                BigInteger supply;
                if (reserveLong == 0L) {
                    supply = output.exactAmount().multiply(times);
                } else {
                    BigInteger reserve = BigInteger.valueOf(reserveLong);
                    BigInteger withheld = reserve.subtract(output.exactAmount().multiply(previous)).max(ZERO);
                    supply = output.exactAmount().multiply(times).subtract(withheld).max(ZERO);
                }
                add(surplus, output.key(), supply);
            }
        }
        BigInteger extra = pattern.exactOutputAmount().multiply(times).subtract(allocated);
        if (extra.signum() > 0) add(surplus, pattern.output(), extra);
    }

    static BigInteger ceilDiv(BigInteger value, BigInteger divisor) {
        if (value.signum() == 0) return ZERO;
        return checked(value.subtract(BigInteger.ONE).divide(divisor).add(BigInteger.ONE));
    }

    /** Bound representation cost, not numeric magnitude at the old machine-integer boundary. */
    static BigInteger checked(BigInteger amount) {
        if (amount.bitLength() > 32_768) {
            throw new IllegalArgumentException("Exact crafting quantity exceeds the 32768-bit calculation limit");
        }
        return amount;
    }

    private static <K> BigInteger get(Map<K, BigInteger> values, K key) {
        return values.getOrDefault(key, ZERO);
    }

    private static <K> void add(Map<K, BigInteger> values, K key, BigInteger value) {
        if (value.signum() > 0) values.put(key, checked(get(values, key).add(value)));
    }
}
