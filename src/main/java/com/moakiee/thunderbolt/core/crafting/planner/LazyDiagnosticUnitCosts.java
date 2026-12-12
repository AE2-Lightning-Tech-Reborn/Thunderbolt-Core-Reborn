package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.PreparedGraph.lookupId;

import com.google.common.collect.Maps;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** One linear pass shares this cost sweep only after an unresolved route needs its tie-break. */
final class LazyDiagnosticUnitCosts<K> implements Supplier<Map<K, Long>> {
    private final List<K> order;
    private final PreparedGraph<K> preparedGraph;
    private final Map<K, List<CraftPattern<K>>> patternsByOutput;
    private Map<K, Long> costs;
    private long[] costsById;
    private Map<K, Integer> costIdMap;
    private boolean costIdMapPrimitive;
    private Object[] indexedKeys;
    private boolean computed;

    LazyDiagnosticUnitCosts(List<K> order, PreparedGraph<K> preparedGraph,
            Map<K, List<CraftPattern<K>>> patternsByOutput) {
        this.preparedGraph = preparedGraph;
        this.patternsByOutput = patternsByOutput;
        this.order = order;
    }

    private void ensureComputed() {
        if (computed) return;
        int n = order.size();
        long[] arr = new long[n];
        Arrays.fill(arr, Sat.SAT);
        boolean hasAny = false;
        Map<K, Integer> idMap;
        boolean idMapPrimitive = false;
        List<CraftPattern<K>>[] byId = null;
        Object[] keysArr = null;
        if (preparedGraph != null && preparedGraph.itemToId != null) {
            if (order == preparedGraph.order) {
                idMap = preparedGraph.itemToId;
                idMapPrimitive = preparedGraph.itemToIdPrimitive;
                byId = preparedGraph.patternsById;
                keysArr = preparedGraph.orderItems;
            } else if (order == preparedGraph.byproductSchedule.order()) {
                idMap = preparedGraph.replayItemToId();
                idMapPrimitive = preparedGraph.replayItemToIdPrimitive();
                byId = preparedGraph.replayPatternsById();
                keysArr = preparedGraph.replayItems();
            } else {
                idMap = null;
            }
        } else {
            idMap = null;
        }
        if (idMap != null && byId != null && byId.length == n) {
            boolean isOrder = order == preparedGraph.order;
            long[] cachedArr = preparedGraph.cachedDiagnosticUnitCosts(isOrder);
            if (cachedArr != null) {
                this.indexedKeys = keysArr;
                this.costsById = cachedArr.length == 0 ? null : cachedArr;
                this.costIdMap = idMap;
                this.costIdMapPrimitive = idMapPrimitive;
                if (cachedArr.length == 0) this.costs = Map.of();
                this.computed = true;
                return;
            }
            for (int i = n - 1; i >= 0; i--) {
                order.get(i);
                List<CraftPattern<K>> patterns = byId[i];
                int pLen = patterns.size();
                if (pLen == 0) {
                    arr[i] = 1L;
                    hasAny = true;
                    continue;
                }
                if (!hasAny) continue;
                long best = Sat.SAT;
                for (int p = 0; p < pLen; p++) {
                    best = Math.min(best, diagnosticRawCostIndexed(patterns.get(p), 1L, arr, idMap, idMapPrimitive));
                }
                if (best < Sat.SAT) {
                    arr[i] = best;
                }
            }
            preparedGraph.storeDiagnosticUnitCosts(isOrder, hasAny ? arr : PreparedGraph.EMPTY_DIAG_COSTS);
            this.indexedKeys = keysArr;
        } else {
            idMap = Maps.newHashMapWithExpectedSize(n);
            for (int i = n - 1; i >= 0; i--) {
                K item = order.get(i);
                List<CraftPattern<K>> patterns = patternsByOutput.getOrDefault(item, List.of());
                int pLen = patterns.size();
                if (pLen == 0) {
                    arr[i] = 1L;
                    idMap.put(item, i);
                    hasAny = true;
                    continue;
                }
                if (!hasAny) continue;
                long best = Sat.SAT;
                for (int p = 0; p < pLen; p++) {
                    best = Math.min(best, diagnosticRawCostIndexed(patterns.get(p), 1L, arr, idMap, false));
                }
                if (best < Sat.SAT) {
                    arr[i] = best;
                    idMap.put(item, i);
                }
            }
            this.indexedKeys = null;
        }
        this.costsById = hasAny ? arr : null;
        this.costIdMap = idMap;
        this.costIdMapPrimitive = idMapPrimitive;
        if (!hasAny) this.costs = Map.of();
        this.computed = true;
    }

    long rawCost(CraftPattern<K> pattern, long demand) {
        ensureComputed();
        if (costsById == null) return Sat.SAT;
        return diagnosticRawCostIndexed(pattern, demand, costsById, costIdMap, costIdMapPrimitive);
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<K, Long> get() {
        if (costs != null) return costs;
        ensureComputed();
        if (costsById == null) {
            costs = Map.of();
            return costs;
        }
        Map<K, Long> materialized = Maps.newHashMapWithExpectedSize(costIdMap.size());
        if (indexedKeys != null) {
            for (int i = 0, len = costsById.length; i < len; i++) {
                long c = costsById[i];
                if (c < Sat.SAT) materialized.put((K) indexedKeys[i], c);
            }
        } else {
            for (Map.Entry<K, Integer> entry : costIdMap.entrySet()) {
                long c = costsById[entry.getValue().intValue()];
                if (c < Sat.SAT) materialized.put(entry.getKey(), c);
            }
        }
        costs = materialized;
        return costs;
    }

    private long diagnosticRawCostIndexed(
            CraftPattern<K> pattern, long demand, long[] costsById, Map<K, Integer> idMap, boolean idMapPrimitive) {
        if (!pattern.byproducts().isEmpty()) {
            return Sat.SAT;
        }
        long firings = Sat.ceilDiv(demand, pattern.outputAmount());
        long total = 0L;
        var inputs = pattern.inputs();
        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
            CraftInput<K> input = inputs.get(s);
            if (input.returned() || input.remainder() != null) {
                return Sat.SAT;
            }
            int id = lookupId(idMap, idMapPrimitive, input.key());
            if (id < 0) {
                return Sat.SAT;
            }
            long unitCost = costsById[id];
            if (unitCost >= Sat.SAT) {
                return Sat.SAT;
            }
            total = Sat.add(total, Sat.mul(input.unitsFor(firings), unitCost));
        }
        return total;
    }


    static <K> CraftPattern<K> diagnosticRoute(
            long demand,
            List<CraftPattern<K>> ordered,
            Supplier<Map<K, Long>> diagnosticUnitCosts) {
        if (ordered.size() <= 1) {
            return ordered.get(0);
        }
        return diagnosticRouteWithShared(
                demand, ordered, PlannerGraphHelpers.computeSharedDiagnosticInputs(ordered), diagnosticUnitCosts);
    }

    static <K> CraftPattern<K> diagnosticRouteWithShared(
            long demand,
            List<CraftPattern<K>> ordered,
            Object[] shared,
            Supplier<Map<K, Long>> diagnosticUnitCosts) {
        if (shared.length == 0 && diagnosticUnitCosts == null) {
            return ordered.get(0);
        }
        CraftPattern<K> best = ordered.get(0);
        for (int i = 1, size = ordered.size(); i < size; i++) {
            CraftPattern<K> candidate = ordered.get(i);
            int sharedComparison = shared.length == 0
                    ? 0
                    : compareSharedInputs(candidate, best, demand, shared);
            if (sharedComparison < 0) {
                best = candidate;
            } else if (sharedComparison == 0 && diagnosticUnitCosts != null) {
                long candCost;
                long bestCost;
                if (diagnosticUnitCosts instanceof LazyDiagnosticUnitCosts<K> lazy) {
                    candCost = lazy.rawCost(candidate, demand);
                    bestCost = lazy.rawCost(best, demand);
                } else {
                    Map<K, Long> costs = diagnosticUnitCosts.get();
                    candCost = diagnosticRawCost(candidate, demand, costs);
                    bestCost = diagnosticRawCost(best, demand, costs);
                }
                if (candCost < bestCost) {
                    best = candidate;
                }
            }
        }
        return best;
    }

    private static <K> long diagnosticRawCost(
            CraftPattern<K> pattern, long demand, Map<K, Long> diagnosticUnitCosts) {
        if (diagnosticUnitCosts.isEmpty() || !pattern.byproducts().isEmpty()) {
            return Sat.SAT;
        }
        long firings = Sat.ceilDiv(demand, pattern.outputAmount());
        long total = 0L;
        var inputs = pattern.inputs();
        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
            CraftInput<K> input = inputs.get(s);
            if (input.returned() || input.remainder() != null) {
                return Sat.SAT;
            }
            Long unitCost = diagnosticUnitCosts.get(input.key());
            if (unitCost == null) {
                return Sat.SAT;
            }
            total = Sat.add(total, Sat.mul(input.unitsFor(firings), unitCost));
        }
        return total;
    }

    /**
     * Compare material draws componentwise. The previous comparison used the pair
     * (max(0, units - available), units), which has exactly the same order as units.
     */
    @SuppressWarnings("unchecked")
    private static <K> int compareSharedInputs(
            CraftPattern<K> candidate,
            CraftPattern<K> current,
            long demand,
            Object[] shared) {
        boolean less = false;
        boolean more = false;
        for (int i = 0, len = shared.length; i < len; i++) {
            K key = (K) shared[i];
            long candidateUnits = routeInputUnits(candidate, key, demand);
            long currentUnits = routeInputUnits(current, key, demand);
            less |= candidateUnits < currentUnits;
            more |= candidateUnits > currentUnits;
            if (less && more) return 0;
        }
        return less ? -1 : more ? 1 : 0;
    }

    private static <K> long routeInputUnits(
            CraftPattern<K> pattern, K key, long outputDemand) {
        long firings = Sat.ceilDiv(outputDemand, pattern.outputAmount());
        long total = 0L;
        var inputs = pattern.inputs();
        for (int slot = 0; slot < inputs.size(); slot++) {
            CraftInput<K> input = inputs.get(slot);
            if (!input.returned() && input.key().equals(key)) {
                total = Sat.add(total, input.unitsFor(firings));
            }
        }
        return total;
    }

}