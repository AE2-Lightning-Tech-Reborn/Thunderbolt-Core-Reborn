package com.moakiee.thunderbolt.core.crafting.planner;

import com.google.common.collect.Maps;
import com.moakiee.thunderbolt.core.crafting.pattern.ReusableStockSource;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Objects;

/**
 * Immutable snapshot the planner runs against: patterns indexed by their output item, plus a
 * read-only inventory snapshot. The AE2 adapter builds this from {@code ICraftingService} +
 * the network storage snapshot; tests build it directly with {@code String} keys.
 *
 * @param <K> item key type
 */
public final class CraftGraph<K> {

    private final Map<K, List<CraftPattern<K>>> patternsByOutput;
    private final K overrideOutput;
    private final List<CraftPattern<K>> overridePatterns;
    private final Map<K, Long> stock;
    private final Map<K, Long> seedOnlyStock;
    private final Map<K, BigInteger> exactStock;
    private final Map<ReusableStockKey<K>, Long> reusableStock;
    private final Map<ReusableStockRouteKey<K>, List<K>> reusableStockRoutes;
    private final boolean hasByproducts;
    private final Map<K, List<CraftPattern<K>>> sideOutputs;
    private final boolean hasHostFeedbackSeeds;
    private final boolean hasTagConversions;
    private final boolean hasInputFreePattern;

    private CraftGraph(Map<K, List<CraftPattern<K>>> patternsByOutput, Map<K, Long> stock, Map<K, Long> seedOnlyStock,
                       Map<ReusableStockKey<K>, Long> reusableStock,
                       Map<ReusableStockRouteKey<K>, List<K>> reusableStockRoutes, Map<K, BigInteger> exactStock,
                       boolean hasByproducts, boolean hasHostFeedbackSeeds, boolean hasTagConversions,
                       boolean hasInputFreePattern, Map<K, List<CraftPattern<K>>> sideOutputs) {
        this(patternsByOutput, null, null, stock, seedOnlyStock, reusableStock, reusableStockRoutes, exactStock,
                hasByproducts, hasHostFeedbackSeeds, hasTagConversions, hasInputFreePattern, sideOutputs);
    }

    private CraftGraph(Map<K, List<CraftPattern<K>>> patternsByOutput,
                       K overrideOutput, List<CraftPattern<K>> overridePatterns,
                       Map<K, Long> stock, Map<K, Long> seedOnlyStock,
                       Map<ReusableStockKey<K>, Long> reusableStock,
                       Map<ReusableStockRouteKey<K>, List<K>> reusableStockRoutes, Map<K, BigInteger> exactStock,
                       boolean hasByproducts, boolean hasHostFeedbackSeeds, boolean hasTagConversions,
                       boolean hasInputFreePattern, Map<K, List<CraftPattern<K>>> sideOutputs) {
        this.patternsByOutput = patternsByOutput;
        this.overrideOutput = overrideOutput;
        this.overridePatterns = overridePatterns;
        this.stock = stock;
        this.seedOnlyStock = seedOnlyStock;
        this.exactStock = exactStock;
        this.reusableStock = reusableStock;
        this.reusableStockRoutes = reusableStockRoutes;
        this.hasByproducts = hasByproducts;
        this.sideOutputs = sideOutputs;
        this.hasHostFeedbackSeeds = hasHostFeedbackSeeds;
        this.hasTagConversions = hasTagConversions;
        this.hasInputFreePattern = hasInputFreePattern;
    }

    /** Immutable recipe metadata; stock projections cannot introduce a side-output edge. */
    public boolean hasByproducts() { return hasByproducts; }

    /** A converter bootstrap must find a returned, unlimited host-backed seed in some recipe. */
    boolean hasHostFeedbackSeeds() { return hasHostFeedbackSeeds; }

    /** Explicit zero-cost virtual edges invalidate shortcuts that count every firing. */
    boolean hasTagConversions() { return hasTagConversions; }

    /** True if any pattern in this graph has no input slots and can fire from an empty inventory. */
    boolean hasInputFreePattern() { return hasInputFreePattern; }

    private static boolean hasHostFeedbackSeed(CraftPattern<?> pattern) {
        return pattern.hasHostFeedbackSeed();
    }

    /** Patterns whose primary output is {@code key}, in caller-defined preference order. */
    public List<CraftPattern<K>> patternsFor(K key) {
        if (overrideOutput != null && overrideOutput.equals(key)) {
            return overridePatterns;
        }
        return patternsByOutput.getOrDefault(key, List.of());
    }

    public Set<K> outputKeys() {
        return Collections.unmodifiableSet(patternsByOutput.keySet());
    }

    Iterable<List<CraftPattern<K>>> outputRoutes() {
        if (overrideOutput == null) {
            return patternsByOutput.values();
        }
        var copy = new HashMap<K, List<CraftPattern<K>>>(patternsByOutput);
        if (overridePatterns.isEmpty()) copy.remove(overrideOutput);
        else copy.put(overrideOutput, overridePatterns);
        return copy.values();
    }

    /** Available amount of {@code key} in the snapshot (0 if none). */
    public BigInteger exactStock(K key) {
        Objects.requireNonNull(key);
        return exactStock.getOrDefault(key, BigInteger.ZERO).max(BigInteger.ZERO);
    }

    public long stock(K key) {
        Objects.requireNonNull(key);
        Long v = stock.get(key);
        return v == null ? 0L : Math.max(0L, v);
    }

    /** Network catalysts hidden by AE2's output filter can only fund startup. */
    long seedOnlyStock(K key) {
        return seedOnlyStock.isEmpty() ? 0L : Math.min(stock(key), seedOnlyStock.getOrDefault(key, 0L));
    }

    Set<K> seedOnlyKeys() {
        return seedOnlyStock.keySet();
    }

    long ordinaryStock(K key) {
        return stock(key) - seedOnlyStock(key);
    }

    /** Only unchanged, returned inputs can borrow the startup reserve. */
    long stockForDemand(K key, long returnedUnits) {
        long amount = stock(key);
        if (seedOnlyStock.isEmpty()) return amount;
        long reserved = Math.min(amount, seedOnlyStock.getOrDefault(key, 0L));
        return amount - Math.max(0L, reserved - returnedUnits);
    }

    /** Conservative equality check for an incumbent-limited optimality certificate. */
    boolean hasSameOrdinaryStock(Map<K, Long> limits) {
        return stock.equals(limits);
    }

    /** Host-private stock is invisible to ordinary demands and is addressed by reusable inputs only. */
    public long reusableStock(Object scope, K key) {
        Long value = reusableStock.get(new ReusableStockKey<>(scope, key));
        return value == null ? 0L : Math.max(0L, value);
    }

    /** Total physical stock accepted by this exact pattern route (capacity estimate only). */
    public long reusableStock(ReusableStockSource source, K plannedKey) {
        long total = 0L;
        for (var actual : reusableStockCandidates(source, plannedKey)) {
            PlanningCancellation.check();
            total = Sat.add(total, reusableStock(source.storageScope(), actual));
        }
        return total;
    }

    public List<K> reusableStockCandidates(ReusableStockSource source, K plannedKey) {
        var route = new ReusableStockRouteKey<>(source, plannedKey);
        var candidates = reusableStockRoutes.get(route);
        return candidates != null ? candidates : List.of(plannedKey);
    }

    /**
     * Returns the same immutable pattern/reusable-stock snapshot with ordinary stock added.
     * Reference adapters with host-private stock should rebuild through their host-aware graph
     * factory instead; this method is the safe default for ordinary inventory scenarios.
     */
    public CraftGraph<K> withAdditionalStock(Map<K, Long> additionalStock) {
        var merged = new HashMap<>(stock);
        var exactMerged = new HashMap<>(exactStock);
        additionalStock.forEach((key, amount) -> {
            if (key != null && amount != null && amount > 0) {
                merged.merge(key, amount, Sat::add);
                exactMerged.merge(key, BigInteger.valueOf(amount), BigInteger::add);
            }
        });
        return new CraftGraph<>(patternsByOutput, overrideOutput, overridePatterns,
                merged.isEmpty() ? Map.of() : merged,
                seedOnlyStock, reusableStock, reusableStockRoutes,
                exactMerged.isEmpty() ? Map.of() : exactMerged,
                hasByproducts, hasHostFeedbackSeeds, hasTagConversions, hasInputFreePattern, sideOutputs);
    }

    /** Lightweight stock overlay for long-precision feasibility probes where exactStock is unused. */
    CraftGraph<K> withAdditionalOrdinaryStock(Map<K, Long> additionalStock) {
        var merged = new HashMap<>(stock);
        additionalStock.forEach((key, amount) -> {
            if (key != null && amount != null && amount > 0) {
                merged.merge(key, amount, Sat::add);
            }
        });
        return new CraftGraph<>(patternsByOutput, overrideOutput, overridePatterns, merged,
                seedOnlyStock, reusableStock, reusableStockRoutes, exactStock,
                hasByproducts, hasHostFeedbackSeeds, hasTagConversions, hasInputFreePattern, sideOutputs);
    }

    /** Read-only recipe projection over exactly the same inventory snapshot. */
    CraftGraph<K> withPatterns(Map<K, List<CraftPattern<K>>> selected) {
        var frozen = selected.size() > 16
                ? Maps.<K, List<CraftPattern<K>>>newHashMapWithExpectedSize(selected.size())
                : new HashMap<K, List<CraftPattern<K>>>();
        boolean selectedByproducts = false;
        boolean selectedHostFeedbackSeeds = false;
        boolean selectedTagConversions = false;
        boolean selectedInputFree = false;
        Map<K, List<CraftPattern<K>>> sideOutputs = null;
        for (var entry : selected.entrySet()) {
            frozen.put(Objects.requireNonNull(entry.getKey()), List.copyOf(entry.getValue()));
            var patterns = entry.getValue();
            for (int p = 0; p < patterns.size(); p++) {
                var pattern = patterns.get(p);
                selectedByproducts |= !pattern.byproducts().isEmpty();
                if (!pattern.byproducts().isEmpty()) {
                    if (sideOutputs == null) sideOutputs = new HashMap<>();
                    indexSides(sideOutputs, pattern);
                }
                selectedHostFeedbackSeeds |= hasHostFeedbackSeed(pattern);
                selectedTagConversions |= pattern.executionCost() == 0;
                selectedInputFree |= pattern.inputs().isEmpty();
            }
        }
        return new CraftGraph<>(frozen, stock, seedOnlyStock, reusableStock, reusableStockRoutes, exactStock,
                selectedByproducts, selectedHostFeedbackSeeds, selectedTagConversions, selectedInputFree,
                freezeSides(sideOutputs));
    }

    /** O(1) immutable view overriding one output's route list with exact metadata flags. */
    CraftGraph<K> withSinglePatternOverride(
            K outputKey, List<CraftPattern<K>> routes,
            boolean nextByproducts, boolean nextHostFeedbackSeeds, boolean nextTagConversions) {
        if (overrideOutput == null) {
            boolean nextInputFree = hasInputFreePattern;
            if (!nextInputFree) {
                for (int i = 0, n = routes.size(); i < n; i++) {
                    if (routes.get(i).inputs().isEmpty()) {
                        nextInputFree = true;
                        break;
                    }
                }
            }
            return new CraftGraph<>(patternsByOutput, outputKey, routes, stock, seedOnlyStock, reusableStock,
                    reusableStockRoutes, exactStock, nextByproducts, nextHostFeedbackSeeds, nextTagConversions,
                    nextInputFree, nextByproducts ? null : Map.of());
        }
        var copy = new HashMap<K, List<CraftPattern<K>>>(patternsByOutput);
        if (overridePatterns.isEmpty()) copy.remove(overrideOutput);
        else copy.put(overrideOutput, overridePatterns);
        if (routes.isEmpty()) copy.remove(outputKey);
        else copy.put(outputKey, routes);
        return withPatterns(copy);
    }

    /** Recipe projection with explicit ordinary-stock caps, bounded by this snapshot. */
    CraftGraph<K> withStockLimits(Map<K, Long> limits) {
        var limited = new HashMap<K, Long>();
        var exact = new HashMap<K, BigInteger>();
        limits.forEach((key, amount) -> {
            if (amount < 0 || amount > stock(key)) throw new IllegalArgumentException("invalid stock limit");
            if (amount > 0) {
                limited.put(key, amount);
                exact.put(key, BigInteger.valueOf(amount));
            }
        });
        return new CraftGraph<>(patternsByOutput, overrideOutput, overridePatterns,
                limited.isEmpty() ? Map.of() : limited,
                seedOnlyStock, reusableStock, reusableStockRoutes,
                exact.isEmpty() ? Map.of() : exact,
                hasByproducts, hasHostFeedbackSeeds, hasTagConversions, hasInputFreePattern, sideOutputs);
    }

    /** Residual ordinary stock for a prefix plan; committed draws cannot be spent a second time. */
    CraftGraph<K> withoutStock(Map<K, Long> withdrawn) {
        var remaining = new HashMap<>(stock);
        var exactRemaining = new HashMap<>(exactStock);
        withdrawn.forEach((key, amount) -> {
            if (amount < 0 || amount > stock(key)) throw new IllegalArgumentException("invalid stock draw");
            remaining.put(key, stock(key) - amount);
            exactRemaining.put(key, exactStock(key).subtract(BigInteger.valueOf(amount)));
        });
        return new CraftGraph<>(patternsByOutput, overrideOutput, overridePatterns,
                remaining.isEmpty() ? Map.of() : remaining,
                seedOnlyStock, reusableStock, reusableStockRoutes,
                exactRemaining.isEmpty() ? Map.of() : exactRemaining,
                hasByproducts, hasHostFeedbackSeeds, hasTagConversions, hasInputFreePattern, sideOutputs);
    }

    /** Inventory misses are common; large open-addressed Map.copyOf tables can probe whole clusters. */
    Map<ReusableStockKey<K>, Long> reusableStock() {
        return reusableStock;
    }

    public static <K> Builder<K> builder() {
        return new Builder<>();
    }

    public static final class Builder<K> {
        private final Map<K, List<CraftPattern<K>>> patterns = new HashMap<>();
        private Map<K, Long> seedOnlyStock;
        private final Map<K, Long> stock = new HashMap<>();
        private final Map<K, BigInteger> exactStock = new HashMap<>();
        private Map<ReusableStockKey<K>, Long> reusableStock;
        private Map<ReusableStockRouteKey<K>, LinkedHashSet<K>> reusableStockRoutes;
        private boolean hasByproducts;
        private Map<K, List<CraftPattern<K>>> sideOutputs;
        private boolean hasHostFeedbackSeeds;
        private boolean hasTagConversions;
        private boolean hasInputFreePattern;

        /** Adds a pattern; patterns for the same output keep insertion order (= preference order). */
        public Builder<K> pattern(CraftPattern<K> pattern) {
            patterns.computeIfAbsent(pattern.output(), k -> new ArrayList<>()).add(pattern);
            hasByproducts |= !pattern.byproducts().isEmpty();
            if (!pattern.byproducts().isEmpty()) {
                if (sideOutputs == null) sideOutputs = new HashMap<>();
                indexSides(sideOutputs, pattern);
            }
            if (!hasHostFeedbackSeeds) hasHostFeedbackSeeds = hasHostFeedbackSeed(pattern);
            hasTagConversions |= pattern.executionCost() == 0;
            hasInputFreePattern |= pattern.inputs().isEmpty();
            return this;
        }

        public Builder<K> pattern(K output, long outAmount, List<CraftInput<K>> inputs) {
            return pattern(new CraftPattern<>(output, outAmount, inputs, null));
        }

        public Builder<K> pattern(K output, long outAmount, List<CraftInput<K>> inputs,
                                  List<CraftOutput<K>> byproducts) {
            return pattern(new CraftPattern<>(output, outAmount, inputs, byproducts, null));
        }

        public Builder<K> stock(K key, long amount) {
            // Saturating: a durability carrier's aggregate uses can already sit at the saturation
            // cap; a plain Long::sum could overflow negative and stock() would clamp it to zero,
            // turning a huge supply into a false shortfall.
            exactStock.merge(key, BigInteger.valueOf(amount), BigInteger::add);
            stock.merge(key, amount, Sat::add);
            return this;
        }

        /** Each route sees the same network snapshot. Publish the largest required reserve once. */
        public Builder<K> selfSeedStock(K key, long amount) {
            long previous = seedOnlyStock == null ? 0L : seedOnlyStock.getOrDefault(key, 0L);
            if (amount > previous) {
                stock(key, amount - previous);
                if (seedOnlyStock == null) seedOnlyStock = new HashMap<>();
                seedOnlyStock.put(key, amount);
            }
            return this;
        }

        public Builder<K> stockExact(K key, BigInteger amount) {
            if (amount.signum() < 0) throw new IllegalArgumentException("negative stock");
            ExactDiagnosticPlanner.checked(amount);
            exactStock.merge(key, amount, BigInteger::add);
            stock.merge(key, amount.min(BigInteger.valueOf(Sat.SAT)).longValueExact(), Sat::add);
            return this;
        }

        /**
         * Publishes one snapshot of a physical host inventory. Repeated patterns from the same host
         * report the same inventory, so snapshots merge by maximum rather than being double-counted.
         */
        public Builder<K> reusableStock(Object scope, K key, long amount) {
            if (amount > 0) {
                if (reusableStock == null) reusableStock = new HashMap<>();
                reusableStock.merge(new ReusableStockKey<>(scope, key), amount, Math::max);
            }
            return this;
        }

        /** Registers the concrete physical variants accepted by one pattern-specific seed route. */
        public Builder<K> reusableStockRoute(
                ReusableStockSource source, K plannedKey, Iterable<? extends K> actualVariants) {
            if (reusableStockRoutes == null) reusableStockRoutes = new HashMap<>();
            var route = new ReusableStockRouteKey<>(source, plannedKey);
            var accepted = reusableStockRoutes.computeIfAbsent(route, ignored -> new LinkedHashSet<>());
            for (var actual : actualVariants) {
                PlanningCancellation.check();
                if (actual != null) accepted.add(actual);
            }
            return this;
        }

        public CraftGraph<K> build() {
            if (stock.containsKey(null) || exactStock.containsKey(null)) {
                throw new NullPointerException("stock key");
            }
            Map<K, List<CraftPattern<K>>> frozen = patterns.isEmpty() ? Map.of() : Maps.newHashMapWithExpectedSize(patterns.size());
            var frozenSideOutputs = freezeSides(sideOutputs);
            for (var entry : patterns.entrySet()) {
                PlanningCancellation.check();
                frozen.put(entry.getKey(), List.copyOf(entry.getValue()));
            }
            Map<ReusableStockRouteKey<K>, List<K>> frozenRoutes;
            if (reusableStockRoutes == null || reusableStockRoutes.isEmpty()) {
                frozenRoutes = Map.of();
            } else {
                frozenRoutes = Maps.newHashMapWithExpectedSize(reusableStockRoutes.size());
                for (var entry : reusableStockRoutes.entrySet()) {
                    PlanningCancellation.check();
                    frozenRoutes.put(entry.getKey(), List.copyOf(entry.getValue()));
                }
            }
            Map<K, Long> frozenStock = stock.isEmpty() ? Map.of() : new HashMap<>(stock);
            Map<K, Long> frozenSeedOnly = seedOnlyStock == null || seedOnlyStock.isEmpty()
                    ? Map.of() : new HashMap<>(seedOnlyStock);
            Map<ReusableStockKey<K>, Long> frozenReusable = reusableStock == null || reusableStock.isEmpty()
                    ? Map.of() : new HashMap<>(reusableStock);
            Map<K, BigInteger> frozenExact = exactStock.isEmpty() ? Map.of() : new HashMap<>(exactStock);
            return new CraftGraph<>(frozen, frozenStock, frozenSeedOnly,
                    frozenReusable, frozenRoutes, frozenExact,
                    hasByproducts, hasHostFeedbackSeeds, hasTagConversions, hasInputFreePattern, frozenSideOutputs);
        }
    }

    private static <K> void indexSides(Map<K, List<CraftPattern<K>>> index, CraftPattern<K> route) {
        var byproducts = route.byproducts();
        for (int i = 0, n = byproducts.size(); i < n; i++) {
            index.computeIfAbsent(byproducts.get(i).key(), ignored -> new ArrayList<>()).add(route);
        }
    }

    private static <K> Map<K, List<CraftPattern<K>>> freezeSides(Map<K, List<CraftPattern<K>>> index) {
        if (index == null || index.isEmpty()) return Map.of();
        var frozen = Maps.<K, List<CraftPattern<K>>>newHashMapWithExpectedSize(index.size());
        index.forEach((key, routes) -> frozen.put(key, List.copyOf(routes)));
        return frozen;
    }

    /** null denotes an override without a complete side index. Never infer absence in that case. */
    List<CraftPattern<K>> sideProducers(K key) {
        return sideOutputs == null ? null : sideOutputs.getOrDefault(key, List.of());
    }

    /** A side-output input cannot be counted as a mandatory draw from its own inventory. */
    boolean maySupplyAsSide(K key) {
        return hasByproducts && (sideOutputs == null || sideOutputs.containsKey(key));
    }
}
