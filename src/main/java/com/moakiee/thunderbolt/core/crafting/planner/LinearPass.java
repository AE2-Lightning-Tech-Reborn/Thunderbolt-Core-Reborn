package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.FixedOrderAllocator.byproductAmount;
import static com.moakiee.thunderbolt.core.crafting.planner.LazyDiagnosticUnitCosts.diagnosticRoute;
import static com.moakiee.thunderbolt.core.crafting.planner.PreparedGraph.lookupId;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

/** Topological demand aggregation for both ordinary and fixed-firing replay. */
final class LinearPass<K> {
    private static final int PAGE_SHIFT = 6;
    private static final int PAGE_SIZE = 1 << PAGE_SHIFT;
    private static final int PAGE_MASK = PAGE_SIZE - 1;

    private final PreparedGraph<K> preparedGraph;
    private final CraftGraph<K> graph;
    private final Map<K, List<CraftPattern<K>>> patternsByOutput;
    private final Map<K, Long> capacity;
    private final Map<CraftPattern<K>, Map<K, Long>> linearContainerBootstrapReserves;
    private final Map<K, Long> bootstrapReserveScratch;
    private CapacityRouteOrder<K> capacityOrderScratch;

    LinearPass(PreparedGraph<K> preparedGraph, Map<K, Long> bootstrapReserveScratch,
            CapacityRouteOrder<K> capacityOrderScratch) {
        this.graph = preparedGraph.graph;
        this.patternsByOutput = preparedGraph.patternsByOutput;
        this.capacity = preparedGraph.capacity;
        this.preparedGraph = preparedGraph;
        this.linearContainerBootstrapReserves = preparedGraph.linearContainerBootstrapReserves;
        this.bootstrapReserveScratch = bootstrapReserveScratch;
        this.capacityOrderScratch = capacityOrderScratch;
    }

    LinearPass(CraftGraph<K> graph, Map<K, List<CraftPattern<K>>> patternsByOutput,
            Map<K, Long> capacity) {
        this.graph = graph;
        this.patternsByOutput = patternsByOutput;
        this.capacity = capacity;
        this.preparedGraph = null;
        this.linearContainerBootstrapReserves = Map.of();
        this.bootstrapReserveScratch = new HashMap<>();
    }

    private boolean mayReuseByproduct(CraftPattern<K> pattern, K key) {
        return preparedGraph == null || preparedGraph.mayReuseByproduct(pattern, key);
    }

    /**
     * Resolves the whole request in a single topological pass (target → leaves). Each item is visited
     * once, its full demand already aggregated, then split across recipes by current remaining
     * capacity. Capacity is reserved with O(1) deduction ({@code need} doubles as the reservation
     * counter), so there is no recompute loop — this is the {@code O(n + E)} clean backbone. If it
     * comes back feasible the plan is exact and contention never bound; otherwise the caller escalates
     * to the bounded search on the contended cone.
     */
    CraftPlan<K> plan(List<K> order, K target, long amount) {
        LinearPassState<K> pass = sweep(order, target, amount, Map.of());
        boolean feasible = pass.miss().isEmpty();
        return new CraftPlan<>(true, feasible, pass.fired(), pass.used(), Map.of(), pass.miss(),
                pass.gross(), pass.done(), false);
    }

    /** Demand, material accounting and fixed-route validation from one sweep. */
    record LinearPassState<K>(
            Map<K, Long> need,
            Map<CraftPattern<K>, Long> fired,
            Map<K, Long> used,
            Map<K, Long> miss,
            Map<K, Long> gross,
            Map<CraftPattern<K>, Long> allocatedUnits,
            int done,
            boolean fixedAllocationFailed) {
    }

    /**
     * One topological aggregation sweep. {@code capUnits} (possibly empty) bounds how many units of
     * its own output each pattern may be allocated; the bound is soft — demand nobody has capacity
     * or cap room for is still pushed down the primary recipe so shortfalls always surface at raw
     * leaves, never as silently dropped demand.
     */
    LinearPassState<K> sweep(
            List<K> order, K target, long amount, Map<CraftPattern<K>, Long> capUnits) {
        return sweep(order, target, amount, capUnits, Map.of(), Set.of());
    }

    LinearPassState<K> sweep(
            List<K> order,
            K target,
            long amount,
            Map<CraftPattern<K>, Long> capUnits,
            Map<CraftPattern<K>, Long> fixedFirings,
            Set<K> fixedItems) {
        if (preparedGraph != null && preparedGraph.itemToId != null && preparedGraph.capacityById != null) {
            if (order == preparedGraph.order) {
                return linearPassStateIndexed(
                        order,
                        preparedGraph.orderItems,
                        preparedGraph.itemToId,
                        preparedGraph.itemToIdPrimitive,
                        preparedGraph.patternsById,
                        null,
                        preparedGraph.capacityById,
                        target,
                        amount,
                        capUnits,
                        fixedFirings,
                        fixedItems);
            }
            if (order == preparedGraph.byproductSchedule.order()) {
                return linearPassStateIndexed(
                        order,
                        preparedGraph.replayItems(),
                        preparedGraph.replayItemToId(),
                        preparedGraph.replayItemToIdPrimitive(),
                        preparedGraph.replayPatternsById(),
                        preparedGraph.replayToOrderId(),
                        preparedGraph.capacityById,
                        target,
                        amount,
                        capUnits,
                        fixedFirings,
                        fixedItems);
            }
        }
        var diagnosticUnitCosts = new LazyDiagnosticUnitCosts<>(order, preparedGraph, patternsByOutput);
        Map<K, Long> need = new HashMap<>();
        Map<K, Long> bp = new HashMap<>();       // byproduct / surplus pool
        Map<K, Long> used = new HashMap<>();
        Map<K, Long> miss = new HashMap<>();
        Map<K, Long> gross = new HashMap<>();
        // One unchanged catalyst can serve every compatible pattern sequentially. Track the largest
        // seed reserve separately so ordinary consumption of the same key is still added on top.
        Map<K, Long> returnedSeedReserve = new HashMap<>();
        Map<CraftPattern<K>, Long> fired = new IdentityHashMap<>();
        Map<CraftPattern<K>, Long> allocatedUnits = new IdentityHashMap<>();
        need.put(target, amount);
        int done = 0;
        boolean fixedAllocationFailed = false;

        for (K x : order) {
            PlanningCancellation.check();
            long d = need.getOrDefault(x, 0L);
            if (d <= 0) {
                continue;
            }
            done++;
            gross.put(x, d);

            long reservedProduction = fixedItems.contains(x)
                    ? FixedPatternAllocation.minimumDemand(patternsByOutput.getOrDefault(x, List.of()), fixedFirings) : 0L;
            long fromBp = Math.min(Math.max(0L, d - reservedProduction), lget(bp, x));
            if (fromBp > 0) {
                bp.put(x, lget(bp, x) - fromBp);
                d -= fromBp;
            }
            // The material order contains each key once; this sweep never revisits its stock.
            long available = graph.seedOnlyKeys().isEmpty() ? graph.stock(x)
                    : graph.stockForDemand(x, returnedSeedReserve.getOrDefault(x, 0L));
            long fromStock = Math.min(Math.max(0L, d - reservedProduction), available);
            if (fromStock > 0) {
                used.merge(x, fromStock, Sat::add);
                d -= fromStock;
            }
            if (d <= 0) {
                continue;
            }

            if (fixedItems.contains(x)) {
                long unmet = allocateFixedLinear(
                        x,
                        d,
                        patternsByOutput.getOrDefault(x, List.of()),
                        need,
                        bp,
                        returnedSeedReserve,
                        fired,
                        allocatedUnits,
                        fixedFirings);
                if (unmet > 0) {
                    miss.merge(x, unmet, Sat::add);
                    fixedAllocationFailed = true;
                }
                continue;
            }

            List<CraftPattern<K>> ps = patternsByOutput.getOrDefault(x, List.of());
            if (ps.isEmpty()) {
                miss.merge(x, d, Sat::add);
                continue;
            }
            allocateLinear(
                    x,
                    d,
                    ps,
                    need,
                    bp,
                    returnedSeedReserve,
                    fired,
                    capUnits,
                    allocatedUnits,
                    diagnosticUnitCosts);
        }

        return new LinearPassState<>(
                need, fired, used, miss, gross, allocatedUnits, done, fixedAllocationFailed);
    }

    /** Sparse paged primitive state for one-shot linear sweeps (linearPass / pinned). */
    private final class PagedLinearState {
        private final int numPages;
        private final Map<K, Integer> idMap;
        private final boolean idMapPrimitive;
        private final int[] toOrderId;
        private final long[] capByOrderId;
        private final long[][] needPages;
        private long[][] bpPages;
        private long[][] seedReservePages;
        private Map<K, Long> extraNeed;
        private Map<K, Long> extraSeedReserve;
        private final Map<CraftPattern<K>, Long> fired;
        private final Map<CraftPattern<K>, Long> allocatedUnits;

        private PagedLinearState(
                int size,
                Map<K, Integer> idMap,
                boolean idMapPrimitive,
                int[] toOrderId,
                long[] capByOrderId,
                boolean trackAllocated) {
            this.numPages = (size + PAGE_MASK) >>> PAGE_SHIFT;
            this.idMap = idMap;
            this.idMapPrimitive = idMapPrimitive;
            this.toOrderId = toOrderId;
            this.capByOrderId = capByOrderId;
            this.needPages = new long[numPages][];
            this.fired = new IdentityHashMap<>();
            this.allocatedUnits = trackAllocated ? new IdentityHashMap<>() : null;
        }

        private void addNeedById(int id, long delta) {
            int p = id >>> PAGE_SHIFT;
            long[] page = needPages[p];
            if (page == null) needPages[p] = page = new long[PAGE_SIZE];
            int o = id & PAGE_MASK;
            page[o] = Sat.add(page[o], delta);
        }

        private void addNeed(K key, long delta) {
            int id = lookupId(idMap, idMapPrimitive, key);
            if (id >= 0) {
                addNeedById(id, delta);
            } else {
                if (extraNeed == null) extraNeed = new HashMap<>();
                extraNeed.merge(key, delta, Sat::add);
            }
        }

        private long getNeed(int id) {
            long[] page = needPages[id >>> PAGE_SHIFT];
            return page == null ? 0L : page[id & PAGE_MASK];
        }

        private void addBpById(int id, long delta) {
            if (bpPages == null) bpPages = new long[numPages][];
            int p = id >>> PAGE_SHIFT;
            long[] page = bpPages[p];
            if (page == null) bpPages[p] = page = new long[PAGE_SIZE];
            int o = id & PAGE_MASK;
            page[o] = Sat.add(page[o], delta);
        }

        private void addBp(K key, long delta) {
            int id = lookupId(idMap, idMapPrimitive, key);
            if (id >= 0) {
                addBpById(id, delta);
            }
        }

        private void reserveSeed(K key, long amt) {
            int id = lookupId(idMap, idMapPrimitive, key);
            if (id >= 0) {
                if (seedReservePages == null) seedReservePages = new long[numPages][];
                int p = id >>> PAGE_SHIFT;
                long[] page = seedReservePages[p];
                if (page == null) seedReservePages[p] = page = new long[PAGE_SIZE];
                int o = id & PAGE_MASK;
                long prev = page[o];
                if (amt > prev) {
                    addNeedById(id, amt - prev);
                    page[o] = amt;
                }
            } else {
                if (extraSeedReserve == null) extraSeedReserve = new HashMap<>();
                long prev = extraSeedReserve.getOrDefault(key, 0L);
                if (amt > prev) {
                    if (extraNeed == null) extraNeed = new HashMap<>();
                    extraNeed.merge(key, amt - prev, Sat::add);
                    extraSeedReserve.put(key, amt);
                }
            }
        }

        private long capRemainingVia(CraftPattern<K> r) {
            long bound = Sat.SAT;
            var inputs = r.inputs();
            for (int slot = 0, sLen = inputs.size(); slot < sLen; slot++) {
                CraftInput<K> in = inputs.get(slot);
                K key = in.key();
                int id = lookupId(idMap, idMapPrimitive, key);
                long cap;
                long reserved;
                if (id >= 0) {
                    int oid = toOrderId == null ? id : toOrderId[id];
                    cap = oid >= 0 ? capByOrderId[oid] : capacity.getOrDefault(key, 0L);
                    reserved = getNeed(id);
                } else {
                    cap = capacity.getOrDefault(key, 0L);
                    reserved = extraNeed == null ? 0L : extraNeed.getOrDefault(key, 0L);
                }
                long cr = Math.max(0L, cap - reserved);
                bound = Math.min(bound, in.firingsFrom(cr));
                if (bound == 0L) return 0L;
            }
            return Sat.mul(bound, r.outputAmount());
        }

        private long preexistingStockRemainingCapacity(CraftPattern<K> pattern) {
            long bound = Sat.SAT;
            var inputs = pattern.inputs();
            for (int slot = 0, sLen = inputs.size(); slot < sLen; slot++) {
                CraftInput<K> input = inputs.get(slot);
                K key = input.key();
                int id = lookupId(idMap, idMapPrimitive, key);
                long reserved = id >= 0
                        ? getNeed(id)
                        : (extraNeed == null ? 0L : extraNeed.getOrDefault(key, 0L));
                long remaining = Math.max(0L, graph.stock(key) - reserved);
                bound = Math.min(bound, input.firingsFrom(remaining));
                if (bound == 0L) return 0L;
            }
            return Sat.mul(bound, pattern.outputAmount());
        }
    }

    @SuppressWarnings("unchecked")
    private LinearPassState<K> linearPassStateIndexed(
            List<K> order,
            Object[] itemsArr,
            Map<K, Integer> idMap,
            boolean idMapPrimitive,
            List<CraftPattern<K>>[] patternsById,
            int[] toOrderId,
            long[] capByOrderId,
            K target,
            long amount,
            Map<CraftPattern<K>, Long> capUnits,
            Map<CraftPattern<K>, Long> fixedFirings,
            Set<K> fixedItems) {
        var diagnosticUnitCosts = new LazyDiagnosticUnitCosts<>(order, preparedGraph, patternsByOutput);
        int n = itemsArr.length;
        boolean hasCaps = !capUnits.isEmpty();
        boolean hasFixed = !fixedItems.isEmpty();
        PagedLinearState state = new PagedLinearState(n, idMap, idMapPrimitive, toOrderId, capByOrderId, hasCaps);
        Map<K, Long> used = new HashMap<>();
        Map<K, Long> miss = null;
        Map<K, Long> gross = new HashMap<>();
        state.addNeed(target, amount);
        int done = 0;
        boolean fixedAllocationFailed = false;

        int numPages = state.numPages;
        long[][] needPages = state.needPages;
        for (int pIdx = 0; pIdx < numPages; pIdx++) {
            if ((pIdx & 15) == 0) PlanningCancellation.check();
            long[] needPage = needPages[pIdx];
            if (needPage == null) continue;
            int base = pIdx << PAGE_SHIFT;
            int limit = Math.min(PAGE_SIZE, n - base);
            for (int o = 0; o < limit; o++) {
                long d = needPage[o];
                if (d <= 0L) continue;
                if ((done & 63) == 0) PlanningCancellation.check();
                int id = base + o;
                K x = (K) itemsArr[id];
                done++;
                gross.put(x, d);

                List<CraftPattern<K>> ps = patternsById[id];
                boolean isFixed = hasFixed && fixedItems.contains(x);
                long reservedProduction = isFixed ? FixedPatternAllocation.minimumDemand(ps, fixedFirings) : 0L;
                long[][] bpPages = state.bpPages;
                if (bpPages != null) {
                    long[] bpPage = bpPages[pIdx];
                    if (bpPage != null) {
                        long bpAvail = bpPage[o];
                        long fromBp = Math.min(Math.max(0L, d - reservedProduction), bpAvail);
                        if (fromBp > 0L) {
                            bpPage[o] = bpAvail - fromBp;
                            d -= fromBp;
                        }
                    }
                }
                var seedPage = state.seedReservePages == null ? null : state.seedReservePages[pIdx];
                long available = graph.stockForDemand(x, seedPage == null ? 0 : seedPage[o]);
                long fromStock = Math.min(Math.max(0L, d - reservedProduction), available);
                if (fromStock > 0L) {
                    used.merge(x, fromStock, Sat::add);
                    d -= fromStock;
                }
                if (d <= 0L) continue;

                if (isFixed) {
                    long unmet = allocateFixedLinearIndexed(id, ps, d, state, fixedFirings);
                    if (unmet > 0L) {
                        if (miss == null) miss = new HashMap<>();
                        miss.merge(x, unmet, Sat::add);
                        fixedAllocationFailed = true;
                    }
                    continue;
                }

                if (ps.isEmpty()) {
                    if (miss == null) miss = new HashMap<>();
                    miss.merge(x, d, Sat::add);
                    continue;
                }
                allocateLinearIndexed(id, d, ps, state, capUnits, diagnosticUnitCosts);
            }
        }

        return new LinearPassState<>(
                Map.of(),
                state.fired,
                used,
                miss == null ? Map.of() : miss,
                gross,
                state.allocatedUnits == null ? Map.of() : state.allocatedUnits,
                done,
                fixedAllocationFailed);
    }

    private long allocateFixedLinearIndexed(
            int outId,
            List<CraftPattern<K>> patterns,
            long demand,
            PagedLinearState state,
            Map<CraftPattern<K>, Long> fixedFirings) {
        List<FixedPatternAllocation<K>> selected =
                FixedPatternAllocation.allocate(demand, patterns, fixedFirings);
        if (selected.isEmpty()) return demand;

        for (int i = 0, n = selected.size(); i < n; i++) {
            FixedPatternAllocation<K> allocation = selected.get(i);
            CraftPattern<K> pattern = allocation.pattern();
            if (state.allocatedUnits != null) {
                state.allocatedUnits.merge(pattern, allocation.allocated(), Sat::add);
            }
            fireLinearIndexed(outId, pattern, allocation.times(), allocation.allocated(), state);
        }
        return 0L;
    }

    private void allocateLinearIndexed(
            int outId,
            long d,
            List<CraftPattern<K>> ps,
            PagedLinearState state,
            Map<CraftPattern<K>, Long> capUnits,
            LazyDiagnosticUnitCosts<K> diagnosticUnitCosts) {
        if (ps.size() == 1) {
            CraftPattern<K> r = ps.get(0);
            long p = state.capRemainingVia(r);
            d = applyLinearRoute(outId, d, r, p, state, capUnits, !capUnits.isEmpty());
            if (d > 0L) {
                long t = Sat.ceilDiv(d, r.outputAmount());
                if (state.allocatedUnits != null) {
                    state.allocatedUnits.merge(r, d, Sat::add);
                }
                fireLinearIndexed(outId, r, t, d, state);
            }
            return;
        }
        allocateMultiRouteLinearIndexed(outId, d, ps, state, capUnits, diagnosticUnitCosts);
    }

    private void allocateMultiRouteLinearIndexed(
            int outId,
            long d,
            List<CraftPattern<K>> ps,
            PagedLinearState state,
            Map<CraftPattern<K>, Long> capUnits,
            LazyDiagnosticUnitCosts<K> diagnosticUnitCosts) {
        int psSize = ps.size();
        boolean hasCaps = !capUnits.isEmpty();
        if (psSize == 2) {
            CraftPattern<K> p0 = ps.get(0);
            CraftPattern<K> p1 = ps.get(1);
            Object s0 = p0.source();
            Object s1 = p1.source();
            if (s0 == null || s1 == null || s0 != s1) {
                long c0 = state.capRemainingVia(p0);
                long c1 = state.capRemainingVia(p1);
                boolean swap = c1 > c0;
                CraftPattern<K> first = swap ? p1 : p0;
                CraftPattern<K> second = swap ? p0 : p1;
                long firstCap = swap ? c1 : c0;
                d = applyLinearRoute(outId, d, first, firstCap, state, capUnits, hasCaps);
                if (d > 0L) {
                    long secondCap = state.capRemainingVia(second);
                    d = applyLinearRoute(outId, d, second, secondCap, state, capUnits, hasCaps);
                }
                if (d > 0L) {
                    List<CraftPattern<K>> ordered = swap ? List.of(p1, p0) : ps;
                    CraftPattern<K> r0 = diagnosticRoute(d, ordered, diagnosticUnitCosts);
                    long t = Sat.ceilDiv(d, r0.outputAmount());
                    if (state.allocatedUnits != null) {
                        state.allocatedUnits.merge(r0, d, Sat::add);
                    }
                    fireLinearIndexed(outId, r0, t, d, state);
                }
                return;
            }
        }
        if (capacityOrderScratch == null) capacityOrderScratch = new CapacityRouteOrder<>();
        boolean alreadyOrdered = capacityOrderScratch.orderPositions(
                ps, state::capRemainingVia, state::preexistingStockRemainingCapacity);
        long precomputedFirstCap = capacityOrderScratch.firstTotalScore();
        for (int i = 0; i < psSize; i++) {
            if (d <= 0L) break;
            CraftPattern<K> r = ps.get(alreadyOrdered ? i : capacityOrderScratch.positionAt(i));
            long p = i == 0 ? precomputedFirstCap : state.capRemainingVia(r);
            d = applyLinearRoute(outId, d, r, p, state, capUnits, hasCaps);
        }
        if (d > 0L) {
            List<CraftPattern<K>> diagOrdered = alreadyOrdered ? ps : capacityOrderScratch.freezeCurrent();
            CraftPattern<K> r0 = diagnosticRoute(d, diagOrdered, diagnosticUnitCosts);
            long t = Sat.ceilDiv(d, r0.outputAmount());
            if (state.allocatedUnits != null) {
                state.allocatedUnits.merge(r0, d, Sat::add);
            }
            fireLinearIndexed(outId, r0, t, d, state);
        }
    }

    private long applyLinearRoute(
            int outId,
            long d,
            CraftPattern<K> r,
            long p,
            PagedLinearState state,
            Map<CraftPattern<K>, Long> capUnits,
            boolean hasCaps) {
        if (hasCaps) {
            Long cap = capUnits.get(r);
            if (cap != null) {
                p = Math.min(p, Math.max(0L, cap.longValue() - state.allocatedUnits.getOrDefault(r, 0L)));
            }
        }
        if (p <= 0L) return d;
        long make = Math.min(d, p);
        long t = Sat.ceilDiv(make, r.outputAmount());
        long consumed = Math.min(d, Sat.mul(t, r.outputAmount()));
        if (state.allocatedUnits != null) {
            state.allocatedUnits.merge(r, consumed, Sat::add);
        }
        fireLinearIndexed(outId, r, t, consumed, state);
        return d - consumed;
    }

    private void fireLinearIndexed(
            int outId, CraftPattern<K> r, long t, long consumedOwn, PagedLinearState state) {
        Long prevObj = state.fired.get(r);
        long previousFirings = prevObj == null ? 0L : prevObj.longValue();
        state.fired.put(r, Sat.add(previousFirings, t));
        var inputs = r.inputs();
        boolean hasStateful = r.hasStatefulInputs();
        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
            CraftInput<K> in = inputs.get(s);
            long amt = in.unitsFor(t);
            if (hasStateful
                    && in.returned()
                    && in.uses() == CraftInput.INFINITE_USES
                    && in.reusableStockSource() == null) {
                state.reserveSeed(in.key(), amt);
            } else {
                state.addNeed(in.key(), amt);
            }
        }
        var byproducts = r.byproducts();
        int bLen = byproducts.size();
        if (bLen > 0) {
            Map<K, Long> bootstrapReserves = linearContainerBootstrapReserves.isEmpty()
                    ? Map.of() : linearContainerBootstrapReserves.getOrDefault(r, Map.of());
            if (!bootstrapReserves.isEmpty()) {
                bootstrapReserveScratch.clear();
                bootstrapReserveScratch.putAll(bootstrapReserves);
                bootstrapReserves = bootstrapReserveScratch;
                bootstrapReserves.replaceAll((key, reserve) -> Math.max(
                        0L, reserve - Math.min(
                                reserve, Sat.mul(byproductAmount(r, key), previousFirings))));
            }
            for (int b = 0; b < bLen; b++) {
                CraftOutput<K> out = byproducts.get(b);
                K outKey = out.key();
                if (mayReuseByproduct(r, outKey)) {
                    long produced = Sat.mul(out.amount(), t);
                    long withheld = bootstrapReserves.isEmpty() ? 0L
                            : Math.min(produced, bootstrapReserves.getOrDefault(outKey, 0L));
                    if (withheld > 0L) {
                        bootstrapReserves.put(outKey, bootstrapReserves.get(outKey) - withheld);
                    }
                    if (produced > withheld) {
                        state.addBp(outKey, produced - withheld);
                    }
                }
            }
        }
        long surplus = Sat.mul(t, r.outputAmount()) - consumedOwn;
        if (surplus > 0L) {
            state.addBpById(outId, surplus);
        }
    }

    /** Replays one solved component's integer firing vector without reopening its route choices. */
    private long allocateFixedLinear(
            K output,
            long demand,
            List<CraftPattern<K>> patterns,
            Map<K, Long> need,
            Map<K, Long> bp,
            Map<K, Long> returnedSeedReserve,
            Map<CraftPattern<K>, Long> fired,
            Map<CraftPattern<K>, Long> allocatedUnits,
            Map<CraftPattern<K>, Long> fixedFirings) {
        List<FixedPatternAllocation<K>> selected =
                FixedPatternAllocation.allocate(demand, patterns, fixedFirings);
        if (selected.isEmpty()) return demand;

        for (int i = 0, n = selected.size(); i < n; i++) {
            FixedPatternAllocation<K> allocation = selected.get(i);
            CraftPattern<K> pattern = allocation.pattern();
            allocatedUnits.merge(pattern, allocation.allocated(), Sat::add);
            fireLinear(
                    output,
                    pattern,
                    allocation.times(),
                    allocation.allocated(),
                    need,
                    bp,
                    returnedSeedReserve,
                    fired);
        }
        return 0L;
    }

    /** Split {@code d} of {@code x} across recipes by current remaining capacity (dynamic balance). */
    private void allocateLinear(K x, long d, List<CraftPattern<K>> ps,
                                Map<K, Long> need, Map<K, Long> bp,
                                Map<K, Long> returnedSeedReserve,
                                Map<CraftPattern<K>, Long> fired,
                                Map<CraftPattern<K>, Long> capUnits,
                                Map<CraftPattern<K>, Long> allocatedUnits,
                                Supplier<Map<K, Long>> diagnosticUnitCosts) {
        List<CraftPattern<K>> ordered = ps.size() < 2 ? ps : groupedCapacityOrder(
                ps,
                pattern -> capRemainingVia(pattern, need),
                pattern -> preexistingStockRemainingCapacity(pattern, need));

        for (int i = 0, n = ordered.size(); i < n; i++) {
            if (d <= 0) {
                break;
            }
            CraftPattern<K> r = ordered.get(i);
            long p = capRemainingVia(r, need);
            Long cap = capUnits.get(r);
            if (cap != null) {
                p = Math.min(p, Math.max(0L, cap - allocatedUnits.getOrDefault(r, 0L)));
            }
            if (p <= 0) {
                continue;
            }
            long make = Math.min(d, p);
            long t = Sat.ceilDiv(make, r.outputAmount());
            long consumed = Math.min(d, Sat.mul(t, r.outputAmount()));
            allocatedUnits.merge(r, consumed, Sat::add);
            fireLinear(x, r, t, consumed, need, bp, returnedSeedReserve, fired);
            d -= consumed;
        }
        // Leftover nobody had capacity for: push demand down one concrete recipe so the deficit
        // surfaces at raw leaves. Prefer a route component-wise no worse on shared constrained inputs,
        // then use the ordinary downstream raw cost to avoid an arbitrarily inflated missing report.
        if (d > 0) {
            CraftPattern<K> r0 = diagnosticRoute(d, ordered, diagnosticUnitCosts);
            long t = Sat.ceilDiv(d, r0.outputAmount());
            allocatedUnits.merge(r0, d, Sat::add);
            fireLinear(x, r0, t, d, need, bp, returnedSeedReserve, fired);
        }
    }

    private void fireLinear(K x, CraftPattern<K> r, long t, long consumedOwn,
                            Map<K, Long> need, Map<K, Long> bp,
                            Map<K, Long> returnedSeedReserve,
                            Map<CraftPattern<K>, Long> fired) {
        long previousFirings = fired.getOrDefault(r, 0L);
        fired.merge(r, t, Sat::add);
        var inputs = r.inputs();
        for (int s = 0, sLen = inputs.size(); s < sLen; s++) {
            CraftInput<K> in = inputs.get(s);
            long amt = in.unitsFor(t); // closed form: normal=amount·t, catalyst=amount, finite-use=amount·ceil(t/uses)
            if (in.returned()
                    && in.uses() == CraftInput.INFINITE_USES
                    && in.reusableStockSource() == null) {
                long previousReserve = returnedSeedReserve.getOrDefault(in.key(), 0L);
                if (amt > previousReserve) {
                    need.merge(in.key(), amt - previousReserve, Sat::add);
                    returnedSeedReserve.put(in.key(), amt);
                }
            } else {
                need.merge(in.key(), amt, Sat::add);
            }
        }
        Map<K, Long> bootstrapReserves = linearContainerBootstrapReserves.isEmpty()
                ? Map.of() : linearContainerBootstrapReserves.getOrDefault(r, Map.of());
        if (!bootstrapReserves.isEmpty()) {
            bootstrapReserveScratch.clear();
            bootstrapReserveScratch.putAll(bootstrapReserves);
            bootstrapReserves = bootstrapReserveScratch;
            bootstrapReserves.replaceAll((key, reserve) -> Math.max(
                    0L, reserve - Math.min(
                            reserve, Sat.mul(byproductAmount(r, key), previousFirings))));
        }
        var byproducts = r.byproducts();
        for (int b = 0, bLen = byproducts.size(); b < bLen; b++) {
            CraftOutput<K> out = byproducts.get(b);
            if (mayReuseByproduct(r, out.key())) {
                long produced = Sat.mul(out.amount(), t);
                long withheld = bootstrapReserves.isEmpty() ? 0L
                        : Math.min(produced, bootstrapReserves.getOrDefault(out.key(), 0L));
                if (withheld > 0) {
                    bootstrapReserves.put(out.key(), bootstrapReserves.get(out.key()) - withheld);
                }
                if (produced > withheld) {
                    bp.merge(out.key(), produced - withheld, Sat::add);
                }
            }
        }
        long surplus = Sat.mul(t, r.outputAmount()) - consumedOwn;
        if (surplus > 0) {
            bp.merge(x, surplus, Sat::add);
        }
    }

    /** capRemaining(input) = static capacity − already-reserved demand; combined over a recipe's inputs. */
    private long capRemainingVia(CraftPattern<K> r, Map<K, Long> need) {
        long bound = Sat.SAT;
        var inputs = r.inputs();
        for (int slot = 0; slot < inputs.size(); slot++) {
            CraftInput<K> in = inputs.get(slot);
            long cr = Math.max(0L, capacity.getOrDefault(in.key(), 0L) - need.getOrDefault(in.key(), 0L));
            bound = Math.min(bound, in.firingsFrom(cr));
            if (bound == 0) {
                return 0;
            }
        }
        return Sat.mul(bound, r.outputAmount());
    }

    private long preexistingStockRemainingCapacity(
            CraftPattern<K> pattern, Map<K, Long> need) {
        long bound = Sat.SAT;
        var inputs = pattern.inputs();
        for (int slot = 0; slot < inputs.size(); slot++) {
            CraftInput<K> input = inputs.get(slot);
            long remaining = Math.max(
                    0L, graph.stock(input.key()) - need.getOrDefault(input.key(), 0L));
            bound = Math.min(bound, input.firingsFrom(remaining));
            if (bound == 0) return 0L;
        }
        return Sat.mul(bound, pattern.outputAmount());
    }

    private List<CraftPattern<K>> groupedCapacityOrder(
            List<CraftPattern<K>> patterns,
            ToLongFunction<CraftPattern<K>> totalCapacity,
            ToLongFunction<CraftPattern<K>> directStockCapacity) {
        var small = CapacityRouteOrder.smallOrder(patterns, totalCapacity);
        if (small != null) return small;
        if (capacityOrderScratch == null) capacityOrderScratch = new CapacityRouteOrder<>();
        return capacityOrderScratch.freeze(patterns, totalCapacity, directStockCapacity);
    }

    private long lget(Map<K, Long> m, K k) {
        Long v = m.get(k);
        return v == null ? 0L : v;
    }
}
