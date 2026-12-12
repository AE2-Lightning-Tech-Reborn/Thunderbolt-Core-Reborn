package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV2.preexistingStockCapacityStatic;
import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV2.producibleViaIndexedStatic;

import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV2.DiagnosticsCollector;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV2.FeedbackSeedBootstrap;
import com.moakiee.thunderbolt.core.crafting.planner.LowWidthPartition.LowWidthDecisions;
import com.moakiee.thunderbolt.core.crafting.planner.LowWidthPartition.LowWidthTemplate;
import com.moakiee.thunderbolt.core.crafting.planner.feedback.ConservativeFeedbackAnalysis;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.function.ToLongFunction;

/** Frozen discovery for one orientation, with thread-confined, lazily published lookup tables. */
final class PreparedGraph<K> {
    final CraftGraph<K> graph;
    final List<K> order;
    final Set<K> items;
    final Set<K> cutOutputs;
    final Map<K, List<CraftPattern<K>>> patternsByOutput;
    final Object[] orderItems;
    final Map<K, Integer> itemToId;
    final boolean itemToIdPrimitive;
    final List<CraftPattern<K>>[] patternsById;
    final long[] capacityById;
    final List<CraftPattern<K>>[] capacityOrderById;
    final Map<CraftPattern<K>, Set<K>> uncutPositiveFeedbackOutputs;
    final Map<CraftPattern<K>, Set<K>> suppressedPositiveFeedbackOutputs;
    final Map<CraftPattern<K>, Map<K, Long>> linearContainerBootstrapReserves;
    final Map<CraftPattern<K>, List<FeedbackSeedBootstrap<K>>> feedbackSeedBootstraps;
    final Map<CraftPattern<K>, List<FeedbackSeedBootstrap<K>>> feedbackSeedConverters;
    final List<ConservativeFeedbackAnalysis.Component<K>> conservativeFeedbackComponents;
    final List<ConservativeFeedbackAnalysis.FallbackComponent<K>>
            canonicalFeedbackFallbackComponents;
    final boolean seedOrdered;
    final boolean hasSelfReturnedSeeds;
    final Set<K> seedOrderedDependencyCone;
    final Map<K, Long> capacity;
    final IdentityHashMap<CraftPattern<K>, Long> capacityScoreByPattern;
    final Map<K, List<CraftPattern<K>>> capacityOrderByOutput;
    private final LazyCapacityOrderMap<K> lazyCapacityOrder;
    static final long[] EMPTY_DIAG_COSTS = new long[0];
    Map<CraftPattern<K>, Map<K, Long>> directRawConsumablesByPattern;
    private Map<CraftPattern<K>, Integer> materialFootprintByPattern;
    private boolean materialFootprintsPrimitive;
    /** Lazy per-order-id static feature caches (never trigger materialFootprints eagerly). */
    private byte[] contendedById;
    private List<CraftPattern<K>>[] distinctBranchesById;
    private int[] distinctPrunedById;
    private Object[][] sharedDiagnosticInputsByDistinctId;
    private Object[][] sharedDiagnosticInputsByPatternId;
    /** Cold-path diagnostic cost cache and MissingRefinement rebind origins. */
    private DiagnosticReuseState<K> diagnosticReuse;
    private final boolean replayOrderMatchesOrder;
    private Object[] replayItems;
    private Map<K, Integer> replayItemToId;
    private boolean replayItemToIdPrimitive;
    private List<CraftPattern<K>>[] replayPatternsById;
    private int[] replayToOrderId;
    private RecursiveIndex<K> recursiveIndex;
    LowWidthDecisions<K> lowWidthDecisions;
    LowWidthTemplate<K> coupledLowWidthTemplate;
    LowWidthTemplate<K> relaxedLowWidthTemplate;
    final ByproductSchedule<K> byproductSchedule;
    final int patternCount;
    final int inputCount;
    final int contendedOutputCount;

    @SuppressWarnings("unchecked")
    PreparedGraph(
            CraftGraph<K> graph,
            List<K> order,
            Set<K> items,
            Set<K> cutOutputs,
            Map<K, List<CraftPattern<K>>> patternsByOutput,
            Object[] orderItems,
            Map<K, Integer> itemToId,
            boolean itemToIdPrimitive,
            List<CraftPattern<K>>[] patternsById,
            long[] capacityById,
            List<CraftPattern<K>>[] capacityOrderById,
            Map<CraftPattern<K>, Set<K>> uncutPositiveFeedbackOutputs,
            Map<CraftPattern<K>, Set<K>> suppressedPositiveFeedbackOutputs,
            Map<CraftPattern<K>, Map<K, Long>> linearContainerBootstrapReserves,
            Map<CraftPattern<K>, List<FeedbackSeedBootstrap<K>>> feedbackSeedBootstraps,
            Map<CraftPattern<K>, List<FeedbackSeedBootstrap<K>>> feedbackSeedConverters,
            List<ConservativeFeedbackAnalysis.Component<K>> conservativeFeedbackComponents,
            List<ConservativeFeedbackAnalysis.FallbackComponent<K>>
                    canonicalFeedbackFallbackComponents,
            boolean seedOrdered,
            boolean hasSelfReturnedSeeds,
            Set<K> seedOrderedDependencyCone,
            Map<K, Long> capacity,
            IdentityHashMap<CraftPattern<K>, Long> capacityScoreByPattern,
            Map<K, List<CraftPattern<K>>> capacityOrderByOutput,
            ByproductSchedule<K> byproductSchedule,
            int patternCount,
            int inputCount,
            int contendedOutputCount) {
        this.graph = graph;
        this.order = order;
        this.items = items;
        this.cutOutputs = cutOutputs;
        this.patternsByOutput = patternsByOutput;
        this.orderItems = orderItems;
        this.itemToId = itemToId;
        this.itemToIdPrimitive = itemToIdPrimitive;
        this.patternsById = patternsById;
        this.capacityById = capacityById;
        this.capacityOrderById = capacityOrderById;
        this.uncutPositiveFeedbackOutputs = uncutPositiveFeedbackOutputs;
        this.suppressedPositiveFeedbackOutputs = suppressedPositiveFeedbackOutputs;
        this.linearContainerBootstrapReserves = linearContainerBootstrapReserves;
        this.feedbackSeedBootstraps = feedbackSeedBootstraps;
        this.feedbackSeedConverters = feedbackSeedConverters;
        this.conservativeFeedbackComponents = List.copyOf(conservativeFeedbackComponents);
        this.canonicalFeedbackFallbackComponents =
                List.copyOf(canonicalFeedbackFallbackComponents);
        this.seedOrdered = seedOrdered;
        this.hasSelfReturnedSeeds = hasSelfReturnedSeeds;
        this.seedOrderedDependencyCone = seedOrderedDependencyCone;
        this.capacity = capacity;
        this.capacityScoreByPattern = capacityScoreByPattern;
        this.capacityOrderByOutput = capacityOrderByOutput;
        this.lazyCapacityOrder = capacityOrderByOutput instanceof LazyCapacityOrderMap<?>
                ? (LazyCapacityOrderMap<K>) capacityOrderByOutput : null;
        this.byproductSchedule = byproductSchedule;
        this.patternCount = patternCount;
        this.inputCount = inputCount;
        this.contendedOutputCount = contendedOutputCount;
        List<K> ro = byproductSchedule.order();
        boolean sameOrder = orderItems != null && ro.size() == orderItems.length;
        if (sameOrder) {
            for (int i = 0, len = ro.size(); i < len; i++) {
                if (ro.get(i) != orderItems[i]) {
                    sameOrder = false;
                    break;
                }
            }
        }
        this.replayOrderMatchesOrder = sameOrder;
    }

    boolean canRebindStock() {
        return orderItems != null && itemToId != null && patternsById != null && lazyCapacityOrder != null;
    }

    @SuppressWarnings("unchecked")
    PreparedGraph<K> rebindStock(CraftGraph<K> nextGraph, Map<K, Long> supplied) {
        boolean rawLeavesOnly = true;
        for (var entry : supplied.entrySet()) {
            if (entry.getValue() != null && entry.getValue() > 0L
                    && !patternsByOutput.getOrDefault(entry.getKey(), List.of()).isEmpty()) {
                rawLeavesOnly = false;
                break;
            }
        }
        int n = orderItems.length;
        long[] capArr = new long[n];
        if (!feedbackSeedBootstraps.isEmpty()) {
            Arrays.fill(capArr, -1L);
        }
        IndexedLongMap<K> nextCap = new IndexedLongMap<>(orderItems, itemToId, itemToIdPrimitive, capArr);
        for (int i = n - 1; i >= 0; i--) {
            if ((i & 511) == 0) PlanningCancellation.check();
            K x = (K) orderItems[i];
            long best = 0L;
            List<CraftPattern<K>> patterns = patternsById[i];
            for (int pIndex = 0, pLen = patterns.size(); pIndex < pLen; pIndex++) {
                best = Math.max(best, producibleViaIndexedStatic(
                        patterns.get(pIndex), nextGraph, capArr, itemToId, itemToIdPrimitive,
                        nextCap, patternsById, patternsByOutput, feedbackSeedBootstraps, null));
                if (Sat.isSaturated(best)) break;
            }
            capArr[i] = Sat.add(nextGraph.stock(x), best);
        }
        List<CraftPattern<K>>[] capOrderByIdArr = (List<CraftPattern<K>>[]) new List<?>[n];
        LazyCapacityOrderMap<K> lazyMap = new LazyCapacityOrderMap<>(
                nextGraph, orderItems, itemToId, itemToIdPrimitive, patternsById,
                capArr, nextCap, feedbackSeedBootstraps, capOrderByIdArr, contendedOutputCount);
        PreparedGraph<K> copy = new PreparedGraph<>(
                nextGraph, order, items, cutOutputs, patternsByOutput,
                orderItems, itemToId, itemToIdPrimitive, patternsById,
                capArr, capOrderByIdArr, uncutPositiveFeedbackOutputs,
                suppressedPositiveFeedbackOutputs, linearContainerBootstrapReserves,
                feedbackSeedBootstraps, feedbackSeedConverters,
                conservativeFeedbackComponents, canonicalFeedbackFallbackComponents,
                seedOrdered, hasSelfReturnedSeeds, seedOrderedDependencyCone,
                nextCap, new IdentityHashMap<>(), lazyMap,
                byproductSchedule, patternCount, inputCount, contendedOutputCount);
        PreparedGraph<K> rootTopo = this.topologyOrigin() != null ? this.topologyOrigin() : this;
        PreparedGraph<K> rootFp = rawLeavesOnly
                ? (this.footprintOrigin() != null ? this.footprintOrigin() : this) : null;
        copy.diagnosticReuse = new DiagnosticReuseState<>(rootTopo, rootFp);
        copy.directRawConsumablesByPattern = rootTopo.directRawConsumablesByPattern;
        copy.sharedDiagnosticInputsByPatternId = rootTopo.sharedDiagnosticInputsByPatternId;
        copy.replayItems = rootTopo.replayItems;
        copy.replayItemToId = rootTopo.replayItemToId;
        copy.replayItemToIdPrimitive = rootTopo.replayItemToIdPrimitive;
        copy.replayPatternsById = rootTopo.replayPatternsById;
        copy.replayToOrderId = rootTopo.replayToOrderId;
        if (rootFp != null) {
            copy.materialFootprintByPattern = rootFp.materialFootprintByPattern;
            copy.materialFootprintsPrimitive = rootFp.materialFootprintsPrimitive;
            copy.contendedById = rootFp.contendedById;
        }
        return copy;
    }

    private PreparedGraph<K> topologyOrigin() {
        return diagnosticReuse != null ? diagnosticReuse.topologyOrigin : null;
    }

    private PreparedGraph<K> footprintOrigin() {
        return diagnosticReuse != null ? diagnosticReuse.footprintOrigin : null;
    }

    private DiagnosticReuseState<K> ensureDiagnosticReuse() {
        DiagnosticReuseState<K> state = diagnosticReuse;
        if (state == null) {
            state = new DiagnosticReuseState<>(null, null);
            diagnosticReuse = state;
        }
        return state;
    }

    long[] cachedDiagnosticUnitCosts(boolean isOrder) {
        DiagnosticReuseState<K> state = diagnosticReuse;
        if (state == null) return null;
        long[] local = isOrder ? state.orderDiagnosticCosts : state.replayDiagnosticCosts;
        if (local != null) return local;
        PreparedGraph<K> topo = state.topologyOrigin;
        if (topo == null || topo.diagnosticReuse == null) return null;
        return isOrder ? topo.diagnosticReuse.orderDiagnosticCosts : topo.diagnosticReuse.replayDiagnosticCosts;
    }

    void storeDiagnosticUnitCosts(boolean isOrder, long[] arr) {
        DiagnosticReuseState<K> state = ensureDiagnosticReuse();
        if (isOrder) {
            state.orderDiagnosticCosts = arr;
            if (state.topologyOrigin != null) {
                state.topologyOrigin.ensureDiagnosticReuse().orderDiagnosticCosts = arr;
            }
        } else {
            state.replayDiagnosticCosts = arr;
            if (state.topologyOrigin != null) {
                state.topologyOrigin.ensureDiagnosticReuse().replayDiagnosticCosts = arr;
            }
        }
    }

    List<CraftPattern<K>> capacityOrderForId(int orderId) {
        if (lazyCapacityOrder != null) {
            return lazyCapacityOrder.orderForId(orderId);
        }
        return capacityOrderById != null ? capacityOrderById[orderId] : patternsById[orderId];
    }

    @SuppressWarnings("unchecked")
    List<CraftPattern<K>> replayCapacityOrderForId(int replayId) {
        if (replayOrderMatchesOrder) return capacityOrderForId(replayId);
        ensureReplayIndex();
        int oid = replayToOrderId[replayId];
        if (oid >= 0) return capacityOrderForId(oid);
        List<CraftPattern<K>> ps = replayPatternsById[replayId];
        return ps.size() < 2 ? ps : capacityOrderByOutput.getOrDefault((K) replayItems[replayId], ps);
    }

    @SuppressWarnings("unchecked")
    private void ensureReplayIndex() {
        if (replayOrderMatchesOrder || replayItemToId != null) return;
        List<K> ro = byproductSchedule.order();
        int len = ro.size();
        Object[] rItems = new Object[len];
        boolean primitive = len > PrimitiveMapOps.LARGE_THRESHOLD;
        Map<K, Integer> rIds = primitive ? PrimitiveMapOps.newKeyIdMap(len) : Maps.newHashMapWithExpectedSize(len);
        List<CraftPattern<K>>[] rPatterns = (List<CraftPattern<K>>[]) new List<?>[len];
        int[] toOrder = new int[len];
        for (int i = 0; i < len; i++) {
            K key = ro.get(i);
            rItems[i] = key;
            if (primitive) PrimitiveMapOps.putKeyId(rIds, key, i);
            else rIds.put(key, i);
            int idx = itemToId != null ? lookupId(itemToId, itemToIdPrimitive, key) : -1;
            if (idx >= 0) {
                toOrder[i] = idx;
                rPatterns[i] = patternsById[idx];
            } else {
                toOrder[i] = -1;
                rPatterns[i] = patternsByOutput.getOrDefault(key, List.of());
            }
        }
        this.replayItems = rItems;
        this.replayItemToId = rIds;
        this.replayItemToIdPrimitive = primitive;
        this.replayPatternsById = rPatterns;
        this.replayToOrderId = toOrder;
    }

    Object[] replayItems() {
        if (replayOrderMatchesOrder) return orderItems;
        ensureReplayIndex();
        return replayItems;
    }

    Map<K, Integer> replayItemToId() {
        if (replayOrderMatchesOrder) return itemToId;
        ensureReplayIndex();
        return replayItemToId;
    }

    boolean replayItemToIdPrimitive() {
        if (replayOrderMatchesOrder) return itemToIdPrimitive;
        ensureReplayIndex();
        return replayItemToIdPrimitive;
    }

    List<CraftPattern<K>>[] replayPatternsById() {
        if (replayOrderMatchesOrder) return patternsById;
        ensureReplayIndex();
        return replayPatternsById;
    }

    int[] replayToOrderId() {
        if (replayOrderMatchesOrder) return null;
        ensureReplayIndex();
        return replayToOrderId;
    }

    boolean isContendedOutputByOrderId(int orderId) {
        List<CraftPattern<K>> ps = patternsById[orderId];
        if (ps.size() < 2) return false;
        byte[] cache = contendedById;
        if (cache != null) {
            byte cached = cache[orderId];
            if (cached != 0) return cached == 2;
        }
        Map<CraftPattern<K>, Integer> footprints = materialFootprints();
        if (footprints.isEmpty()) return true;
        boolean contended = false;
        if (materialFootprintsPrimitive) {
            int first = PrimitiveMapOps.getFootprintId(footprints, ps.get(0));
            if (first == 0) {
                contended = true;
            } else {
                for (int i = 1, size = ps.size(); i < size; i++) {
                    int fp = PrimitiveMapOps.getFootprintId(footprints, ps.get(i));
                    if (fp == 0 || first != fp) {
                        contended = true;
                        break;
                    }
                }
            }
        } else {
            Integer first = footprints.get(ps.get(0));
            if (first == null) {
                contended = true;
            } else {
                for (int i = 1, size = ps.size(); i < size; i++) {
                    Integer fp = footprints.get(ps.get(i));
                    if (fp == null || !first.equals(fp)) {
                        contended = true;
                        break;
                    }
                }
            }
        }
        if (cache == null) {
            PreparedGraph<K> fpOrigin = footprintOrigin();
            if (fpOrigin != null && fpOrigin.contendedById != null) {
                cache = fpOrigin.contendedById;
            } else {
                cache = new byte[patternsById.length];
                if (fpOrigin != null) fpOrigin.contendedById = cache;
            }
            contendedById = cache;
        }
        cache[orderId] = (byte) (contended ? 2 : 1);
        return contended;
    }

    @SuppressWarnings("unchecked")
    List<CraftPattern<K>> distinctMaterialBranchesByOrderId(
            int orderId, DiagnosticsCollector diagnostics) {
        List<CraftPattern<K>> ordered = capacityOrderForId(orderId);
        int size = ordered.size();
        if (size < 2) return ordered;
        List<CraftPattern<K>>[] cache = distinctBranchesById;
        if (cache != null) {
            List<CraftPattern<K>> cached = cache[orderId];
            if (cached != null) {
                diagnostics.recordEquivalentRoutesPruned(distinctPrunedById[orderId]);
                return cached;
            }
        }
        Map<CraftPattern<K>, Integer> footprints = materialFootprints();
        if (footprints.isEmpty()) return ordered;
        boolean primitiveFp = materialFootprintsPrimitive;
        List<CraftPattern<K>> distinct;
        if (size <= 16) {
            int[] seen = new int[size];
            int seenCount = 0;
            List<CraftPattern<K>> filtered = null;
            for (int i = 0; i < size; i++) {
                CraftPattern<K> pattern = ordered.get(i);
                int fp;
                if (primitiveFp) {
                    fp = PrimitiveMapOps.getFootprintId(footprints, pattern);
                } else {
                    Integer fpObj = footprints.get(pattern);
                    fp = fpObj == null ? 0 : fpObj.intValue();
                }
                boolean keep;
                if (fp == 0) {
                    keep = true;
                } else {
                    keep = true;
                    for (int j = 0; j < seenCount; j++) {
                        if (seen[j] == fp) {
                            keep = false;
                            break;
                        }
                    }
                    if (keep) seen[seenCount++] = fp;
                }
                if (keep) {
                    if (filtered != null) filtered.add(pattern);
                } else if (filtered == null) {
                    filtered = new ArrayList<>(size - 1);
                    for (int k = 0; k < i; k++) filtered.add(ordered.get(k));
                }
            }
            distinct = filtered == null ? ordered : List.copyOf(filtered);
        } else {
            Set<Integer> seen = Sets.newHashSetWithExpectedSize(size);
            List<CraftPattern<K>> filtered = new ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                CraftPattern<K> pattern = ordered.get(i);
                Integer fp = footprints.get(pattern);
                if (fp == null || seen.add(fp)) {
                    filtered.add(pattern);
                }
            }
            distinct = filtered.size() == size ? ordered : List.copyOf(filtered);
        }
        int pruned = size - distinct.size();
        if (cache == null) {
            cache = (List<CraftPattern<K>>[]) new List<?>[patternsById.length];
            distinctBranchesById = cache;
            distinctPrunedById = new int[patternsById.length];
        }
        cache[orderId] = distinct;
        distinctPrunedById[orderId] = pruned;
        diagnostics.recordEquivalentRoutesPruned(pruned);
        return distinct;
    }

    Object[] sharedDiagnosticInputsForDistinct(int orderId, List<CraftPattern<K>> routes) {
        Object[][] cache = sharedDiagnosticInputsByDistinctId;
        if (cache != null) {
            Object[] cached = cache[orderId];
            if (cached != null) return cached;
        }
        Object[] computed = PlannerGraphHelpers.computeSharedDiagnosticInputs(routes);
        if (cache == null) {
            cache = new Object[patternsById.length][];
            sharedDiagnosticInputsByDistinctId = cache;
        }
        cache[orderId] = computed;
        return computed;
    }

    Object[] sharedDiagnosticInputsForPatterns(int orderId, List<CraftPattern<K>> routes) {
        Object[][] cache = sharedDiagnosticInputsByPatternId;
        if (cache != null) {
            Object[] cached = cache[orderId];
            if (cached != null) return cached;
        }
        Object[] computed = PlannerGraphHelpers.computeSharedDiagnosticInputs(routes);
        if (cache == null) {
            cache = new Object[patternsById.length][];
            sharedDiagnosticInputsByPatternId = cache;
        }
        cache[orderId] = computed;
        return computed;
    }

    RecursiveIndex<K> recursiveIndex(List<K> replayOrder) {
        RecursiveIndex<K> cached = recursiveIndex;
        if (cached == null || cached.replayOrder != replayOrder) {
            Map<K, Integer> baseIds = null;
            boolean baseIdsPrimitive = false;
            Object[] baseIt = null;
            List<CraftPattern<K>>[] basePats = null;
            PreparedGraph<K> capOwner = null;
            boolean matchesOrder = false;
            if (replayOrder == order && itemToId != null) {
                baseIds = itemToId;
                baseIdsPrimitive = itemToIdPrimitive;
                baseIt = orderItems;
                basePats = patternsById;
                capOwner = this;
                matchesOrder = true;
            } else if (replayOrder == byproductSchedule.order() && itemToId != null) {
                baseIds = replayItemToId();
                baseIdsPrimitive = replayItemToIdPrimitive();
                baseIt = replayItems();
                basePats = replayPatternsById();
                capOwner = this;
                matchesOrder = replayOrderMatchesOrder;
            }
            cached = new RecursiveIndex<>(
                    replayOrder, items, patternsByOutput, capacityOrderByOutput, patternCount,
                    baseIds, baseIdsPrimitive, baseIt, basePats, capOwner, matchesOrder);
            recursiveIndex = cached;
        }
        return cached;
    }

    Map<CraftPattern<K>, Map<K, Long>> directRawConsumables() {
        Map<CraftPattern<K>, Map<K, Long>> cached = directRawConsumablesByPattern;
        PreparedGraph<K> topoOrigin = topologyOrigin();
        if (cached == null && topoOrigin != null) {
            cached = topoOrigin.directRawConsumablesByPattern;
            directRawConsumablesByPattern = cached;
        }
        if (cached == null) {
            // Defer direct raw-consumable indexing until recursive pruning first reads it;
            // publish only after the full orientation scan completes so cancellation stays retryable.
            cached = PlannerGraphHelpers.buildDirectRawConsumables(patternsById, itemToId, itemToIdPrimitive, patternsByOutput);
            directRawConsumablesByPattern = cached;
            if (topoOrigin != null) topoOrigin.directRawConsumablesByPattern = cached;
        }
        return cached;
    }

    Map<CraftPattern<K>, Integer> materialFootprints() {
        PreparedGraph<K> fpOrigin = footprintOrigin();
        if (materialFootprintByPattern == null && fpOrigin != null
                && fpOrigin.materialFootprintByPattern != null) {
            materialFootprintByPattern = fpOrigin.materialFootprintByPattern;
            materialFootprintsPrimitive = fpOrigin.materialFootprintsPrimitive;
        }
        if (materialFootprintByPattern == null) {
            // Linear plans need no equivalence proof. Publish only a completed immutable
            // index; a cancelled build remains retryable on this exact stock/orientation.
            materialFootprintByPattern = MaterialFootprintIndex.build(
                    graph, order, patternsByOutput, itemToId, patternsById, patternCount);
            materialFootprintsPrimitive = patternCount > PrimitiveMapOps.LARGE_THRESHOLD
                    && PrimitiveMapOps.isPrimitivePatternMap(materialFootprintByPattern);
            if (fpOrigin != null) {
                fpOrigin.materialFootprintByPattern = materialFootprintByPattern;
                fpOrigin.materialFootprintsPrimitive = materialFootprintsPrimitive;
            }
        }
        return materialFootprintByPattern;
    }

    static <K> int lookupId(Map<K, Integer> map, boolean primitive, Object key) {
        if (primitive) return PrimitiveMapOps.getKeyId(map, key);
        Integer id = map.get(key);
        return id == null ? -1 : id.intValue();
    }

    boolean mayReuseByproduct(CraftPattern<K> pattern, K key) {
        return !suppressedPositiveFeedbackOutputs.getOrDefault(pattern, Set.of()).contains(key);
    }

    boolean isContendedOutput(K output) {
        if (itemToId != null) {
            int id = lookupId(itemToId, itemToIdPrimitive, output);
            if (id >= 0) return isContendedOutputByOrderId(id);
        }
        List<CraftPattern<K>> ps = patternsByOutput.getOrDefault(output, List.of());
        if (ps.size() < 2) return false;
        var footprints = materialFootprints();
        if (footprints.isEmpty()) return true;
        Integer first = footprints.get(ps.get(0));
        if (first == null) return true;
        for (int i = 1, size = ps.size(); i < size; i++) {
            Integer fp = footprints.get(ps.get(i));
            if (fp == null || !first.equals(fp)) return true;
        }
        return false;
    }

    boolean isContendedOutputByOrderId(int orderId, K output) {
        if (orderId >= 0) {
            return isContendedOutputByOrderId(orderId);
        }
        return isContendedOutput(output);
    }

    /** Lazily allocated cold-path diagnostic cost cache and rebind write-back origins. */
    private static final class DiagnosticReuseState<K> {
        final PreparedGraph<K> topologyOrigin;
        final PreparedGraph<K> footprintOrigin;
        long[] orderDiagnosticCosts;
        long[] replayDiagnosticCosts;

        DiagnosticReuseState(PreparedGraph<K> topologyOrigin, PreparedGraph<K> footprintOrigin) {
            this.topologyOrigin = topologyOrigin;
            this.footprintOrigin = footprintOrigin;
        }
    }

    /** Read-only Map view over a dense primitive long[] table aligned with {@code orderItems}. */
    static final class IndexedLongMap<K> extends AbstractMap<K, Long> {
        private final Object[] orderItems;
        private final Map<K, Integer> itemToId;
        private final boolean itemToIdPrimitive;
        private final long[] values;

        IndexedLongMap(
                Object[] orderItems, Map<K, Integer> itemToId, boolean itemToIdPrimitive, long[] values) {
            this.orderItems = orderItems;
            this.itemToId = itemToId;
            this.itemToIdPrimitive = itemToIdPrimitive;
            this.values = values;
        }

        @Override public int size() { return orderItems.length; }
        @Override public boolean isEmpty() { return orderItems.length == 0; }
        @Override public Long put(K key, Long value) { throw new UnsupportedOperationException(); }
        @Override public Long remove(Object key) { throw new UnsupportedOperationException(); }
        @Override public void putAll(Map<? extends K, ? extends Long> m) { throw new UnsupportedOperationException(); }
        @Override public void clear() { throw new UnsupportedOperationException(); }

        @Override
        public boolean containsKey(Object key) {
            int id = lookupId(itemToId, itemToIdPrimitive, key);
            return id >= 0 && values[id] >= 0L;
        }

        @Override
        public Long get(Object key) {
            int id = lookupId(itemToId, itemToIdPrimitive, key);
            if (id < 0) return null;
            long v = values[id];
            return v < 0L ? null : Long.valueOf(v);
        }

        @Override
        public Long getOrDefault(Object key, Long defaultValue) {
            int id = lookupId(itemToId, itemToIdPrimitive, key);
            if (id < 0) return defaultValue;
            long v = values[id];
            return v < 0L ? defaultValue : Long.valueOf(v);
        }

        @Override
        public Set<Entry<K, Long>> entrySet() {
            return new AbstractSet<>() {
                @Override public int size() { return orderItems.length; }

                @Override
                public Iterator<Entry<K, Long>> iterator() {
                    return new Iterator<>() {
                        private int index;

                        @Override public boolean hasNext() { return index < orderItems.length; }

                        @Override
                        @SuppressWarnings("unchecked")
                        public Entry<K, Long> next() {
                            if (index >= orderItems.length) throw new NoSuchElementException();
                            int i = index++;
                            return new SimpleImmutableEntry<>((K) orderItems[i], values[i]);
                        }
                    };
                }
            };
        }
    }

    /**
     * Read-only lazy Map view computing per-node capacity-sorted route lists on first access.
     * Avoids sorting thousands of unvisited multi-route outputs during orientation compilation while
     * preserving exact immutability, keySet membership, and sharing semantics across replays.
     */
    static final class LazyCapacityOrderMap<K> extends AbstractMap<K, List<CraftPattern<K>>> {
        private final CraftGraph<K> graph;
        private final Object[] orderItems;
        private final Map<K, Integer> itemToId;
        private final boolean itemToIdPrimitive;
        private final List<CraftPattern<K>>[] patternsById;
        private final long[] capacityById;
        private final Map<K, Long> capacity;
        private final Map<CraftPattern<K>, List<FeedbackSeedBootstrap<K>>> bootstrapsByPattern;
        private final List<CraftPattern<K>>[] cacheById;
        private final int multiRouteCount;
        private final ToLongFunction<CraftPattern<K>> unmemoizedScoreFn;
        private final ToLongFunction<CraftPattern<K>> directStockFn;
        private CapacityRouteOrder<K> scratch;

        LazyCapacityOrderMap(
                CraftGraph<K> graph,
                Object[] orderItems,
                Map<K, Integer> itemToId,
                boolean itemToIdPrimitive,
                List<CraftPattern<K>>[] patternsById,
                long[] capacityById,
                Map<K, Long> capacity,
                Map<CraftPattern<K>, List<FeedbackSeedBootstrap<K>>> bootstrapsByPattern,
                List<CraftPattern<K>>[] cacheById,
                int multiRouteCount) {
            this.graph = graph;
            this.orderItems = orderItems;
            this.itemToId = itemToId;
            this.itemToIdPrimitive = itemToIdPrimitive;
            this.patternsById = patternsById;
            this.capacityById = capacityById;
            this.capacity = capacity;
            this.bootstrapsByPattern = bootstrapsByPattern;
            this.cacheById = cacheById;
            this.multiRouteCount = multiRouteCount;
            this.unmemoizedScoreFn = pattern -> producibleViaIndexedStatic(
                    pattern, graph, capacityById, itemToId, itemToIdPrimitive, capacity, patternsById, null,
                    bootstrapsByPattern, null);
            this.directStockFn = p -> preexistingStockCapacityStatic(graph, p);
        }

        List<CraftPattern<K>> orderForId(int id) {
            List<CraftPattern<K>> cached = cacheById[id];
            if (cached != null) return cached;
            List<CraftPattern<K>> ps = patternsById[id];
            if (ps.size() < 2) {
                cacheById[id] = ps;
                return ps;
            }
            List<CraftPattern<K>> ordered = CapacityRouteOrder.smallOrder(ps, unmemoizedScoreFn);
            if (ordered == null) {
                Map<CraftPattern<K>, Long> localMemo = new IdentityHashMap<>(ps.size());
                ToLongFunction<CraftPattern<K>> scoreFn = pattern -> producibleViaIndexedStatic(
                        pattern, graph, capacityById, itemToId, itemToIdPrimitive, capacity, patternsById, null,
                        bootstrapsByPattern, localMemo);
                if (scratch == null) scratch = new CapacityRouteOrder<>();
                ordered = scratch.freeze(ps, scoreFn, directStockFn);
            }
            List<CraftPattern<K>> frozen = List.copyOf(ordered);
            cacheById[id] = frozen;
            return frozen;
        }

        @Override public int size() { return multiRouteCount; }
        @Override public boolean isEmpty() { return multiRouteCount == 0; }
        @Override public List<CraftPattern<K>> put(K key, List<CraftPattern<K>> value) { throw new UnsupportedOperationException(); }
        @Override public List<CraftPattern<K>> remove(Object key) { throw new UnsupportedOperationException(); }
        @Override public void putAll(Map<? extends K, ? extends List<CraftPattern<K>>> m) { throw new UnsupportedOperationException(); }
        @Override public void clear() { throw new UnsupportedOperationException(); }

        @Override
        public boolean containsKey(Object key) {
            int id = lookupId(itemToId, itemToIdPrimitive, key);
            return id >= 0 && patternsById[id].size() > 1;
        }

        @Override
        public List<CraftPattern<K>> get(Object key) {
            int id = lookupId(itemToId, itemToIdPrimitive, key);
            if (id < 0 || patternsById[id].size() < 2) return null;
            return orderForId(id);
        }

        @Override
        public Set<Entry<K, List<CraftPattern<K>>>> entrySet() {
            return new AbstractSet<>() {
                @Override public int size() { return multiRouteCount; }

                @Override
                public Iterator<Entry<K, List<CraftPattern<K>>>> iterator() {
                    return new Iterator<>() {
                        private int cursor = advance(0);

                        private int advance(int from) {
                            while (from < patternsById.length && patternsById[from].size() < 2) from++;
                            return from;
                        }

                        @Override public boolean hasNext() { return cursor < patternsById.length; }

                        @Override
                        @SuppressWarnings("unchecked")
                        public Entry<K, List<CraftPattern<K>>> next() {
                            if (cursor >= patternsById.length) throw new NoSuchElementException();
                            int id = cursor;
                            cursor = advance(id + 1);
                            return new SimpleImmutableEntry<>((K) orderItems[id], orderForId(id));
                        }
                    };
                }
            };
        }
    }

    /** Compact integer index for recursive fallback state, built lazily per replay order. */
    static final class RecursiveIndex<K> {
        final List<K> replayOrder;
        final Object[] items;
        final Map<K, Integer> itemToId;
        final boolean itemToIdPrimitive;
        final List<CraftPattern<K>>[] patternsByItemId;
        final CraftPattern<K>[] patterns;
        final IdentityHashMap<CraftPattern<K>, Integer> patternToId;
        private final int[] defaultPatternIdByItem;
        private final PreparedGraph<K> capacityOwner;
        private final boolean replayMatchesOwnerOrder;
        private final Map<K, List<CraftPattern<K>>> capacityOrderFallback;
        final int[][] patternInputRanks;
        static final int PAGE_SHIFT = 8;
        private static final int PAGE_SIZE = 1 << PAGE_SHIFT;
        static final int PAGE_MASK = PAGE_SIZE - 1;
        private static final int[] EMPTY_PIDS = new int[0];
        private int[][][] patternIdsByItemPages;
        private int[][][] patternInputIdPages;
        long[][][] patternInputAmtPages;
        long[][] patternOutputAmtPages;

        @SuppressWarnings("unchecked")
        private RecursiveIndex(
                List<K> replayOrder,
                Set<K> allItems,
                Map<K, List<CraftPattern<K>>> patternsByOutput,
                Map<K, List<CraftPattern<K>>> capacityOrderByOutput,
                int expectedPatternCount,
                Map<K, Integer> baseItemToId,
                boolean baseItemToIdPrimitive,
                Object[] baseItems,
                List<CraftPattern<K>>[] basePatternsById,
                PreparedGraph<K> capacityOwner,
                boolean replayMatchesOwnerOrder) {
            this.replayOrder = replayOrder;
            this.capacityOwner = capacityOwner;
            this.replayMatchesOwnerOrder = replayMatchesOwnerOrder;
            this.capacityOrderFallback = capacityOrderByOutput;
            int orderSize = replayOrder.size();
            boolean reuseBase = baseItemToId != null && baseItems != null
                    && basePatternsById != null
                    && baseItems.length == orderSize;
            Map<K, Integer> itemMap;
            boolean primitiveMap;
            ArrayList<K> extraItems = null;
            ArrayList<K> itemList = null;
            if (reuseBase) {
                itemMap = baseItemToId;
                primitiveMap = baseItemToIdPrimitive;
                if (allItems.size() > orderSize) {
                    for (K key : allItems) {
                        if (!itemMap.containsKey(key)) {
                            if (extraItems == null) {
                                itemMap = primitiveMap
                                        ? PrimitiveMapOps.copyKeyIdMap(baseItemToId)
                                        : new HashMap<>(baseItemToId);
                                extraItems = new ArrayList<>();
                            }
                            int nextId = orderSize + extraItems.size();
                            if (primitiveMap) PrimitiveMapOps.putKeyId(itemMap, key, nextId);
                            else itemMap.put(key, nextId);
                            extraItems.add(key);
                        }
                    }
                }
            } else {
                int cap = Math.max(orderSize, allItems.size());
                itemList = new ArrayList<>(cap);
                primitiveMap = cap > PrimitiveMapOps.LARGE_THRESHOLD;
                itemMap = primitiveMap ? PrimitiveMapOps.newKeyIdMap(cap) : Maps.newHashMapWithExpectedSize(cap);
                for (int i = 0; i < orderSize; i++) {
                    K key = replayOrder.get(i);
                    if (primitiveMap) PrimitiveMapOps.putKeyId(itemMap, key, i);
                    else itemMap.put(key, i);
                    itemList.add(key);
                }
                if (allItems.size() > orderSize) {
                    for (K key : allItems) {
                        if (!itemMap.containsKey(key)) {
                            int nextId = itemList.size();
                            if (primitiveMap) PrimitiveMapOps.putKeyId(itemMap, key, nextId);
                            else itemMap.put(key, nextId);
                            itemList.add(key);
                        }
                    }
                }
            }
            IdentityHashMap<CraftPattern<K>, Integer> patMap =
                    new IdentityHashMap<>(Math.max(16, expectedPatternCount));
            ArrayList<CraftPattern<K>> patList = new ArrayList<>(Math.max(16, expectedPatternCount));
            if (reuseBase) {
                for (int i = 0; i < orderSize; i++) {
                    List<CraftPattern<K>> ps = basePatternsById[i];
                    for (int p = 0, pLen = ps.size(); p < pLen; p++) {
                        CraftPattern<K> pattern = ps.get(p);
                        if (!patMap.containsKey(pattern)) {
                            patMap.put(pattern, patList.size());
                            patList.add(pattern);
                        }
                        var inputs = pattern.inputs();
                        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                            K key = inputs.get(s).key();
                            if (!itemMap.containsKey(key)) {
                                if (extraItems == null) {
                                    itemMap = primitiveMap
                                            ? PrimitiveMapOps.copyKeyIdMap(baseItemToId)
                                            : new HashMap<>(baseItemToId);
                                    extraItems = new ArrayList<>();
                                }
                                int nextId = orderSize + extraItems.size();
                                if (primitiveMap) PrimitiveMapOps.putKeyId(itemMap, key, nextId);
                                else itemMap.put(key, nextId);
                                extraItems.add(key);
                            }
                        }
                        var byproducts = pattern.byproducts();
                        for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
                            K key = byproducts.get(b).key();
                            if (!itemMap.containsKey(key)) {
                                if (extraItems == null) {
                                    itemMap = primitiveMap
                                            ? PrimitiveMapOps.copyKeyIdMap(baseItemToId)
                                            : new HashMap<>(baseItemToId);
                                    extraItems = new ArrayList<>();
                                }
                                int nextId = orderSize + extraItems.size();
                                if (primitiveMap) PrimitiveMapOps.putKeyId(itemMap, key, nextId);
                                else itemMap.put(key, nextId);
                                extraItems.add(key);
                            }
                        }
                    }
                }
                if (extraItems == null) {
                    this.items = baseItems;
                } else {
                    Object[] merged = Arrays.copyOf(baseItems, orderSize + extraItems.size());
                    for (int e = 0, eLen = extraItems.size(); e < eLen; e++) {
                        merged[orderSize + e] = extraItems.get(e);
                    }
                    this.items = merged;
                }
            } else {
                for (List<CraftPattern<K>> ps : patternsByOutput.values()) {
                    for (int p = 0, pLen = ps.size(); p < pLen; p++) {
                        CraftPattern<K> pattern = ps.get(p);
                        if (!patMap.containsKey(pattern)) {
                            patMap.put(pattern, patList.size());
                            patList.add(pattern);
                        }
                        var inputs = pattern.inputs();
                        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
                            K key = inputs.get(s).key();
                            if (!itemMap.containsKey(key)) {
                                int nextId = itemList.size();
                                if (primitiveMap) PrimitiveMapOps.putKeyId(itemMap, key, nextId);
                                else itemMap.put(key, nextId);
                                itemList.add(key);
                            }
                        }
                        var byproducts = pattern.byproducts();
                        for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
                            K key = byproducts.get(b).key();
                            if (!itemMap.containsKey(key)) {
                                int nextId = itemList.size();
                                if (primitiveMap) PrimitiveMapOps.putKeyId(itemMap, key, nextId);
                                else itemMap.put(key, nextId);
                                itemList.add(key);
                            }
                        }
                    }
                }
                this.items = itemList.toArray();
            }
            this.itemToId = itemMap;
            this.itemToIdPrimitive = primitiveMap;
            if (reuseBase) {
                this.patternsByItemId = basePatternsById;
            } else {
                List<CraftPattern<K>>[] byId = (List<CraftPattern<K>>[]) new List<?>[orderSize];
                for (int i = 0; i < orderSize; i++) {
                    byId[i] = patternsByOutput.getOrDefault(replayOrder.get(i), List.of());
                }
                this.patternsByItemId = byId;
            }
            this.patterns = patList.toArray((CraftPattern<K>[]) new CraftPattern<?>[patList.size()]);
            this.patternToId = patMap;
            int[] defaultPid = new int[orderSize];
            Arrays.fill(defaultPid, -2);
            this.defaultPatternIdByItem = defaultPid;
            this.patternInputRanks = new int[this.patterns.length][];
        }

        int defaultPatternId(int rank) {
            int pid = defaultPatternIdByItem[rank];
            if (pid != -2) return pid;
            List<CraftPattern<K>> ps = patternsByItemId[rank];
            if (ps.isEmpty()) {
                pid = -1;
            } else {
                CraftPattern<K> chosen;
                if (ps.size() == 1) {
                    chosen = ps.get(0);
                } else if (capacityOwner != null) {
                    List<CraftPattern<K>> ordered = replayMatchesOwnerOrder
                            ? capacityOwner.capacityOrderForId(rank)
                            : capacityOwner.replayCapacityOrderForId(rank);
                    chosen = ordered.get(0);
                } else {
                    @SuppressWarnings("unchecked")
                    K key = (K) items[rank];
                    chosen = capacityOrderFallback.getOrDefault(key, ps).get(0);
                }
                pid = patternToId.get(chosen).intValue();
            }
            defaultPatternIdByItem[rank] = pid;
            return pid;
        }

        int[] patternIdsForItem(int itemId) {
            int[][][] pages = patternIdsByItemPages;
            if (pages == null) {
                pages = new int[(patternsByItemId.length + PAGE_MASK) >>> PAGE_SHIFT][][];
                patternIdsByItemPages = pages;
            }
            int p = itemId >>> PAGE_SHIFT;
            int[][] page = pages[p];
            if (page == null) {
                page = new int[PAGE_SIZE][];
                pages[p] = page;
            }
            int o = itemId & PAGE_MASK;
            int[] pids = page[o];
            if (pids != null) return pids;
            List<CraftPattern<K>> ps = patternsByItemId[itemId];
            int len = ps.size();
            if (len == 0) {
                page[o] = EMPTY_PIDS;
                return EMPTY_PIDS;
            }
            pids = new int[len];
            for (int i = 0; i < len; i++) {
                pids[i] = patternToId.get(ps.get(i)).intValue();
            }
            page[o] = pids;
            return pids;
        }

        int[] patternInputItemIds(int pid) {
            int[][][] idPages = patternInputIdPages;
            if (idPages == null) {
                int numPages = (patterns.length + PAGE_MASK) >>> PAGE_SHIFT;
                idPages = new int[numPages][][];
                patternInputIdPages = idPages;
                patternInputAmtPages = new long[numPages][][];
                patternOutputAmtPages = new long[numPages][];
            }
            int p = pid >>> PAGE_SHIFT;
            int[][] idPage = idPages[p];
            if (idPage == null) {
                idPage = new int[PAGE_SIZE][];
                idPages[p] = idPage;
                patternInputAmtPages[p] = new long[PAGE_SIZE][];
                patternOutputAmtPages[p] = new long[PAGE_SIZE];
            }
            int o = pid & PAGE_MASK;
            int[] inIds = idPage[o];
            if (inIds != null) return inIds;
            CraftPattern<K> pattern = patterns[pid];
            List<CraftInput<K>> inputs = pattern.inputs();
            int len = inputs.size();
            inIds = new int[len];
            long[] inAmts = new long[len];
            for (int s = 0; s < len; s++) {
                CraftInput<K> input = inputs.get(s);
                if (input.returned() || input.reusableStockSource() != null) {
                    inIds[s] = -1;
                    inAmts[s] = -1L;
                } else {
                    inIds[s] = lookupId(itemToId, itemToIdPrimitive, input.key());
                    inAmts[s] = input.amount();
                }
            }
            patternOutputAmtPages[p][o] = pattern.outputAmount();
            patternInputAmtPages[p][o] = inAmts;
            idPage[o] = inIds;
            return inIds;
        }
    }
}
