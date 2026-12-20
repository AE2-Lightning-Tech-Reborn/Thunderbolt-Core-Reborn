package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV2.byproductAmount;
import static com.moakiee.thunderbolt.core.crafting.planner.LazyDiagnosticUnitCosts.diagnosticRoute;
import static com.moakiee.thunderbolt.core.crafting.planner.LazyDiagnosticUnitCosts.diagnosticRouteWithShared;
import static com.moakiee.thunderbolt.core.crafting.planner.PreparedGraph.lookupId;

import com.google.common.collect.Maps;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV2.DiagnosticsCollector;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV2.SearchBudget;

import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Reusable sparse-paged workspace for {@link #tryRepair}, borrowing read-only
 * {@link PreparedGraph} item indices when {@code order} matches and indexing only touched
 * patterns compactly so large graphs with low active-cone density avoid full-graph allocation.
 */
final class LinearRepairWorkspace<K> {
    private static final int PAGE_SHIFT = 6;
    private static final int PAGE_SIZE = 1 << PAGE_SHIFT;
    private static final int PAGE_MASK = PAGE_SIZE - 1;

    private final PreparedGraph<K> preparedGraph;
    private final Map<K, Long> bootstrapReserveScratch;
    private final List<K> order;
    private final int itemCount;
    private final int numPages;
    private final Object[] items;
    private final Map<K, Integer> itemToId;
    private final boolean itemToIdPrimitive;
    private final List<CraftPattern<K>>[] patternsByItem;
    private final int[] toOrderId;
    private final long[] capByOrderId;
    private final boolean hasFixed;
    private final Set<K> fixedItems;
    private final Map<CraftPattern<K>, Long> fixedFirings;
    private final boolean hasBootstrapReserves;

    // Lazy per-item stock cache (64 items/page, -1L = uncached).
    private final long[][] stockPages;

    // Compact on-demand pattern tables (only patterns actually touched during repair).
    private int activePatternCount;
    private CraftPattern<K>[] allPatterns;
    private int[] patternOutId;
    private boolean[] patContended;
    private final IdentityHashMap<CraftPattern<K>, Integer> patternToId;
    private int[][] patInIds;
    private int[][] patBpIds;
    private long[] fired;
    private long[] allocatedUnits;
    private boolean[] patDirty;
    private long[] caps;
    private boolean[] ineffective;
    private int[] dirtyPats;
    private int dirtyPatCount;
    private int currentAllocItemId = -1;
    private CapacityRouteOrder<K> repairRouteOrder;

    // Per-sweep sparse paged item arrays, cleared in O(dirty) between iterations.
    private final long[][] needPages;
    private long[][] bpPages;
    private final long[][] usedPages;
    private long[][] missPages;
    private final long[][] grossPages;
    private long[][] returnedSeedReservePages;
    private final long[] itemDirtyBits;
    private int[] dirtyItems;
    private int dirtyItemCount;
    private int[] dirtyMiss = new int[16];
    private int dirtyMissCount;
    private Map<K, Long> extraNeed;

    // Reusable sparse CSR consumer graph and paged blame buffers for tightenBlamedRoute.
    private int[][] consDegPages;
    private int[][] consHeadPages;
    private int[][] consPosPages;
    private long[] consItemDirtyBits;
    private int[] dirtyConsItems;
    private int[] consPat = new int[64];
    private long[] consUnits = new long[64];
    private double[][] blamePages;
    private boolean[] blamePageDirty;
    private int[] dirtyBlamePages = new int[16];
    private int dirtyBlamePageCount;

    private int done;
    private boolean fixedAllocationFailed;
    private LazyDiagnosticUnitCosts<K> diagnosticUnitCosts;

    /**
     * Anytime allocation search whose decision variables are ONLY the contended outputs' route
     * allocations. Each iteration is one O(E) aggregation sweep under per-route unit caps; when the
     * sweep is infeasible, the largest raw shortfall is attributed backward through the realized
     * demand flow to the contended route that pulled most of it, that route's cap is tightened by
     * the attributed amount, and the freed demand re-splits across sibling routes on the next sweep.
     * This finds mixed allocations (partially route A, remainder route B) that the all-or-nothing
     * recursive search cannot express, and its cost scales with the number of contended outputs
     * rather than with root-to-leaf path counts. Returns {@code null} when repair gave up — the
     * recursive search then runs unchanged.
     */
    static <K> CraftPlan<K> tryRepair(
            PreparedGraph<K> pg,
            SearchBudget searchBudget,
            DiagnosticsCollector diagnostics,
            Map<K, Long> bootstrapReserveScratch,
            List<K> order,
            K target,
            long amount,
            Map<CraftPattern<K>, Long> fixedFirings,
            Set<K> fixedItems) {
        int orderSize = order.size();
        boolean matchOrder = pg.itemToId != null && order == pg.order;
        boolean matchReplay = !matchOrder && pg.itemToId != null
                && order == pg.byproductSchedule.order();
        if ((matchOrder || matchReplay) && pg.contendedOutputCount == 0) {
            return null;
        }
        boolean hasFixed = !fixedItems.isEmpty();
        int contended = 0;
        if (matchOrder) {
            Object[] itemsArr = pg.orderItems;
            List<CraftPattern<K>>[] patsById = pg.patternsById;
            for (int i = 0; i < orderSize; i++) {
                if (patsById[i].size() < 2) continue;
                if ((!hasFixed || !fixedItems.contains(itemsArr[i]))
                        && pg.isContendedOutputByOrderId(i)) {
                    if (++contended >= 30) break;
                }
            }
        } else if (matchReplay) {
            Object[] itemsArr = pg.replayItems();
            List<CraftPattern<K>>[] patsById = pg.replayPatternsById();
            int[] toOrderId = pg.replayToOrderId();
            for (int i = 0; i < orderSize; i++) {
                if (patsById[i].size() < 2) continue;
                Object key = itemsArr[i];
                if (hasFixed && fixedItems.contains(key)) continue;
                int oid = toOrderId == null ? i : toOrderId[i];
                @SuppressWarnings("unchecked")
                boolean isCont = oid >= 0
                        ? pg.isContendedOutputByOrderId(oid)
                        : pg.isContendedOutput((K) key);
                if (isCont && ++contended >= 30) break;
            }
        } else {
            for (int i = 0; i < orderSize; i++) {
                K output = order.get(i);
                if ((!hasFixed || !fixedItems.contains(output)) && pg.isContendedOutput(output)) {
                    if (++contended >= 30) break;
                }
            }
        }
        if (contended == 0) {
            return null; // nothing to reallocate; the plain pass already had the only answer
        }
        int maxIterations = (int) Math.min(64L, 4L + 2L * contended);
        var workspace = new LinearRepairWorkspace<>(pg, bootstrapReserveScratch,
                order, matchOrder, matchReplay, fixedFirings, fixedItems);
        int targetId = lookupId(workspace.itemToId, workspace.itemToIdPrimitive, target);
        if (targetId < 0) {
            return null;
        }
        for (int i = 0; i < maxIterations; i++) {
            PlanningCancellation.check();
            if (!searchBudget.tryConsume()) {
                return null;
            }
            diagnostics.recordDynamicCapacityEvaluation();
            workspace.runSweep(targetId, amount);
            if (workspace.fixedAllocationFailed) {
                return null;
            }
            if (workspace.dirtyMissCount == 0) {
                return workspace.toFeasiblePlan();
            }
            if (!workspace.tightenBlamedRoute()) {
                return null;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private LinearRepairWorkspace(
            PreparedGraph<K> preparedGraph,
            Map<K, Long> bootstrapReserveScratch,
            List<K> order,
            boolean matchOrder,
            boolean matchReplay,
            Map<CraftPattern<K>, Long> fixedFirings,
            Set<K> fixedItems) {
        this.preparedGraph = preparedGraph;
        this.order = order;
        this.fixedFirings = fixedFirings;
        this.fixedItems = fixedItems;
        this.hasFixed = !fixedItems.isEmpty();
        this.hasBootstrapReserves = !preparedGraph.linearContainerBootstrapReserves.isEmpty();
        this.bootstrapReserveScratch = bootstrapReserveScratch;
        if (matchOrder) {
            PreparedGraph<K> pg = preparedGraph;
            this.items = pg.orderItems;
            this.itemToId = pg.itemToId;
            this.itemToIdPrimitive = pg.itemToIdPrimitive;
            this.patternsByItem = pg.patternsById;
            this.toOrderId = null;
            this.capByOrderId = pg.capacityById;
            this.itemCount = this.items.length;
        } else if (matchReplay) {
            PreparedGraph<K> pg = preparedGraph;
            this.items = pg.replayItems();
            this.itemToId = pg.replayItemToId();
            this.itemToIdPrimitive = pg.replayItemToIdPrimitive();
            this.patternsByItem = pg.replayPatternsById();
            this.toOrderId = pg.replayToOrderId();
            this.capByOrderId = pg.capacityById;
            this.itemCount = this.items.length;
        } else {
            int n = order.size();
            this.itemCount = n;
            this.items = new Object[n];
            this.itemToIdPrimitive = n > PrimitiveMapOps.LARGE_THRESHOLD;
            this.itemToId = this.itemToIdPrimitive ? PrimitiveMapOps.newKeyIdMap(n) : Maps.newHashMapWithExpectedSize(n);
            this.patternsByItem = (List<CraftPattern<K>>[]) new List<?>[n];
            for (int i = 0; i < n; i++) {
                K key = order.get(i);
                this.items[i] = key;
                if (this.itemToIdPrimitive) PrimitiveMapOps.putKeyId(this.itemToId, key, i);
                else this.itemToId.put(key, i);
                this.patternsByItem[i] = preparedGraph.patternsByOutput.getOrDefault(key, List.of());
            }
            this.toOrderId = null;
            this.capByOrderId = null;
        }

        this.numPages = (this.itemCount + PAGE_MASK) >>> PAGE_SHIFT;
        this.stockPages = new long[numPages][];
        this.needPages = new long[numPages][];
        this.usedPages = new long[numPages][];
        this.grossPages = new long[numPages][];
        this.itemDirtyBits = new long[numPages];

        int initItems = Math.min(256, Math.max(64, this.itemCount));
        this.dirtyItems = new int[initItems];
        this.dirtyConsItems = new int[initItems];
        int initPats = Math.min(256, Math.max(64, this.itemCount));
        this.allPatterns = (CraftPattern<K>[]) new CraftPattern<?>[initPats];
        this.patternOutId = new int[initPats];
        this.patContended = new boolean[initPats];
        this.patternToId = new IdentityHashMap<>(initPats);
        this.patInIds = new int[initPats][];
        this.patBpIds = new int[initPats][];
        this.fired = new long[initPats];
        this.allocatedUnits = new long[initPats];
        this.patDirty = new boolean[initPats];
        this.dirtyPats = new int[initPats];
        this.caps = new long[initPats];
        Arrays.fill(this.caps, -1L);
        this.ineffective = new boolean[initPats];
    }

    private void growPatternArrays() {
        int oldLen = allPatterns.length;
        int newLen = oldLen << 1;
        allPatterns = Arrays.copyOf(allPatterns, newLen);
        patternOutId = Arrays.copyOf(patternOutId, newLen);
        patContended = Arrays.copyOf(patContended, newLen);
        patInIds = Arrays.copyOf(patInIds, newLen);
        patBpIds = Arrays.copyOf(patBpIds, newLen);
        fired = Arrays.copyOf(fired, newLen);
        allocatedUnits = Arrays.copyOf(allocatedUnits, newLen);
        patDirty = Arrays.copyOf(patDirty, newLen);
        caps = Arrays.copyOf(caps, newLen);
        Arrays.fill(caps, oldLen, newLen, -1L);
        ineffective = Arrays.copyOf(ineffective, newLen);
    }

    private int ensurePatternId(CraftPattern<K> r, int outId) {
        Integer existing = patternToId.get(r);
        if (existing != null) return existing.intValue();
        int pid = activePatternCount++;
        if (pid == allPatterns.length) growPatternArrays();
        allPatterns[pid] = r;
        patternOutId[pid] = outId;
        patContended[pid] = isContendedItem(outId);
        patternToId.put(r, pid);
        return pid;
    }

    @SuppressWarnings("unchecked")
    private long stockOf(int id) {
        int pIdx = id >>> PAGE_SHIFT;
        int off = id & PAGE_MASK;
        long[] page = stockPages[pIdx];
        if (page == null) {
            page = new long[PAGE_SIZE];
            Arrays.fill(page, -1L);
            stockPages[pIdx] = page;
        }
        long v = page[off];
        if (v < 0L) {
            v = preparedGraph.graph.stock((K) items[id]);
            page[off] = v;
        }
        return v;
    }

    @SuppressWarnings("unchecked")
    private long capOf(int id) {
        if (capByOrderId != null) {
            int oid = toOrderId == null ? id : toOrderId[id];
            if (oid >= 0) return capByOrderId[oid];
        }
        return preparedGraph.capacity.getOrDefault((K) items[id], 0L);
    }

    @SuppressWarnings("unchecked")
    private boolean isContendedItem(int id) {
        if (hasFixed && fixedItems.contains(items[id])) return false;
        if (patternsByItem[id].size() < 2) return false;
        if (capByOrderId != null) {
            int oid = toOrderId == null ? id : toOrderId[id];
            if (oid >= 0) return preparedGraph.isContendedOutputByOrderId(oid);
        }
        return preparedGraph.isContendedOutput((K) items[id]);
    }

    private long getNeed(int id) {
        long[] page = needPages[id >>> PAGE_SHIFT];
        return page == null ? 0L : page[id & PAGE_MASK];
    }

    private void markItemDirty(int id) {
        int pIdx = id >>> PAGE_SHIFT;
        long bit = 1L << (id & PAGE_MASK);
        if ((itemDirtyBits[pIdx] & bit) == 0L) {
            itemDirtyBits[pIdx] |= bit;
            if (dirtyItemCount == dirtyItems.length) {
                dirtyItems = Arrays.copyOf(dirtyItems, dirtyItemCount << 1);
            }
            dirtyItems[dirtyItemCount++] = id;
        }
    }

    private void markPatDirty(int pid) {
        if (!patDirty[pid]) {
            patDirty[pid] = true;
            if (dirtyPatCount == dirtyPats.length) {
                dirtyPats = Arrays.copyOf(dirtyPats, dirtyPatCount << 1);
            }
            dirtyPats[dirtyPatCount++] = pid;
        }
    }

    private void resetSweep() {
        for (int i = 0; i < dirtyItemCount; i++) {
            int id = dirtyItems[i];
            int pIdx = id >>> PAGE_SHIFT;
            int off = id & PAGE_MASK;
            long[] p;
            if ((p = needPages[pIdx]) != null) p[off] = 0L;
            if (bpPages != null && (p = bpPages[pIdx]) != null) p[off] = 0L;
            if ((p = usedPages[pIdx]) != null) p[off] = 0L;
            if (missPages != null && (p = missPages[pIdx]) != null) p[off] = 0L;
            if ((p = grossPages[pIdx]) != null) p[off] = 0L;
            if (returnedSeedReservePages != null && (p = returnedSeedReservePages[pIdx]) != null) {
                p[off] = 0L;
            }
            itemDirtyBits[pIdx] &= ~(1L << off);
        }
        dirtyItemCount = 0;
        dirtyMissCount = 0;
        if (extraNeed != null) extraNeed.clear();
        for (int i = 0; i < dirtyPatCount; i++) {
            int pid = dirtyPats[i];
            fired[pid] = 0L;
            allocatedUnits[pid] = 0L;
            patDirty[pid] = false;
        }
        dirtyPatCount = 0;
        done = 0;
        fixedAllocationFailed = false;
        diagnosticUnitCosts = null;
    }

    private void addNeed(int id, K key, long amt) {
        if (amt <= 0L) return;
        if (id >= 0) {
            markItemDirty(id);
            int pIdx = id >>> PAGE_SHIFT;
            long[] page = needPages[pIdx];
            if (page == null) {
                page = new long[PAGE_SIZE];
                needPages[pIdx] = page;
            }
            int off = id & PAGE_MASK;
            page[off] = Sat.add(page[off], amt);
        } else {
            if (extraNeed == null) extraNeed = new HashMap<>();
            extraNeed.merge(key, amt, Sat::add);
        }
    }

    private void addBp(int id, long amt) {
        if (amt <= 0L || id < 0) return;
        markItemDirty(id);
        if (bpPages == null) bpPages = new long[numPages][];
        int pIdx = id >>> PAGE_SHIFT;
        long[] page = bpPages[pIdx];
        if (page == null) {
            page = new long[PAGE_SIZE];
            bpPages[pIdx] = page;
        }
        int off = id & PAGE_MASK;
        page[off] = Sat.add(page[off], amt);
    }

    private void addMiss(int id, long amt) {
        if (amt <= 0L) return;
        markItemDirty(id);
        if (missPages == null) missPages = new long[numPages][];
        int pIdx = id >>> PAGE_SHIFT;
        long[] page = missPages[pIdx];
        if (page == null) {
            page = new long[PAGE_SIZE];
            missPages[pIdx] = page;
        }
        int off = id & PAGE_MASK;
        if (page[off] == 0L) {
            if (dirtyMissCount == dirtyMiss.length) {
                dirtyMiss = Arrays.copyOf(dirtyMiss, dirtyMissCount << 1);
            }
            dirtyMiss[dirtyMissCount++] = id;
        }
        page[off] = Sat.add(page[off], amt);
    }

    @SuppressWarnings("unchecked")
    private void runSweep(int targetId, long amount) {
        resetSweep();
        addNeed(targetId, null, amount);

        for (int pIdx = 0; pIdx < numPages; pIdx++) {
            PlanningCancellation.check();
            long[] needPage = needPages[pIdx];
            if (needPage == null) continue;
            int base = pIdx << PAGE_SHIFT;
            int limit = Math.min(PAGE_SIZE, itemCount - base);
            for (int o = 0; o < limit; o++) {
                long d = needPage[o];
                if (d <= 0L) continue;
                PlanningCancellation.check();
                int i = base + o;
                done++;
                long[] grossPage = grossPages[pIdx];
                if (grossPage == null) {
                    grossPage = new long[PAGE_SIZE];
                    grossPages[pIdx] = grossPage;
                }
                grossPage[o] = d;
                K x = (K) items[i];
                List<CraftPattern<K>> ps = patternsByItem[i];
                boolean fixed = hasFixed && fixedItems.contains(x);
                long reservedProduction = fixed
                        ? FixedPatternAllocation.minimumDemand(ps, fixedFirings) : 0L;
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
                long available = stockOf(i);
                if (!preparedGraph.graph.seedOnlyKeys().isEmpty()) {
                    var page = returnedSeedReservePages == null ? null : returnedSeedReservePages[pIdx];
                    available = preparedGraph.graph.stockForDemand(x, page == null ? 0 : page[o]);
                }
                long fromStock = Math.min(Math.max(0L, d - reservedProduction), available);
                if (fromStock > 0L) {
                    long[] usedPage = usedPages[pIdx];
                    if (usedPage == null) {
                        usedPage = new long[PAGE_SIZE];
                        usedPages[pIdx] = usedPage;
                    }
                    usedPage[o] = Sat.add(usedPage[o], fromStock);
                    d -= fromStock;
                }
                if (d <= 0L) continue;

                if (fixed) {
                    long unmet = allocateFixed(i, d, ps);
                    if (unmet > 0L) {
                        addMiss(i, unmet);
                        fixedAllocationFailed = true;
                    }
                    continue;
                }
                if (ps.isEmpty()) {
                    addMiss(i, d);
                    continue;
                }
                allocate(i, d, ps);
            }
        }
    }

    private long allocateFixed(int itemId, long demand, List<CraftPattern<K>> patterns) {
        List<FixedPatternAllocation<K>> selected =
                FixedPatternAllocation.allocate(demand, patterns, fixedFirings);
        if (selected.isEmpty()) return demand;
        for (int i = 0, n = selected.size(); i < n; i++) {
            FixedPatternAllocation<K> allocation = selected.get(i);
            int pid = ensurePatternId(allocation.pattern(), itemId);
            markPatDirty(pid);
            allocatedUnits[pid] = Sat.add(allocatedUnits[pid], allocation.allocated());
            fire(itemId, pid, allocation.times(), allocation.allocated());
        }
        return 0L;
    }

    private void allocate(int itemId, long demand, List<CraftPattern<K>> patterns) {
        currentAllocItemId = itemId;
        List<CraftPattern<K>> ordered = patterns.size() < 2
                ? patterns : CapacityRouteOrder.smallOrder(patterns, this::capRemainingViaPattern);
        if (ordered == null) {
            if (repairRouteOrder == null) repairRouteOrder = new CapacityRouteOrder<>();
            ordered = repairRouteOrder.repairOrder(
                    patterns, this::capRemainingViaPattern, this::stockRemainingViaPattern);
        }
        long missing = allocateOrdered(itemId, demand, ordered);
        if (missing > 0L) allocateDiagnosticRoute(itemId, missing, ordered);
    }

    private long allocateOrdered(int itemId, long d, List<CraftPattern<K>> ordered) {
        for (int i = 0, n = ordered.size(); i < n; i++) {
            if (d <= 0L) break;
            CraftPattern<K> r = ordered.get(i);
            int pid = ensurePatternId(r, itemId);
            long p = capRemainingViaPid(pid);
            long cap = caps[pid];
            if (cap >= 0L) {
                p = Math.min(p, Math.max(0L, cap - allocatedUnits[pid]));
            }
            if (p <= 0L) continue;
            long make = Math.min(d, p);
            long t = Sat.ceilDiv(make, r.outputAmount());
            long consumed = Math.min(d, Sat.mul(t, r.outputAmount()));
            markPatDirty(pid);
            allocatedUnits[pid] = Sat.add(allocatedUnits[pid], consumed);
            fire(itemId, pid, t, consumed);
            d -= consumed;
        }
        return d;
    }

    private void allocateDiagnosticRoute(int itemId, long demand, List<CraftPattern<K>> ordered) {
        if (diagnosticUnitCosts == null) diagnosticUnitCosts = new LazyDiagnosticUnitCosts<>(order, preparedGraph, preparedGraph.patternsByOutput);
        int oid = capByOrderId == null ? -1 : (toOrderId == null ? itemId : toOrderId[itemId]);
        CraftPattern<K> route = oid >= 0
                ? diagnosticRouteForOrderId(oid, demand, ordered, diagnosticUnitCosts)
                : diagnosticRoute(demand, ordered, diagnosticUnitCosts);
        int pid = ensurePatternId(route, itemId);
        long runs = Sat.ceilDiv(demand, route.outputAmount());
        markPatDirty(pid);
        allocatedUnits[pid] = Sat.add(allocatedUnits[pid], demand);
        fire(itemId, pid, runs, demand);
    }

    private int[] ensurePatInIds(int pid) {
        int[] inIds = patInIds[pid];
        if (inIds == null) {
            var inputs = allPatterns[pid].inputs();
            int inLen = inputs.size();
            inIds = new int[inLen];
            for (int s = 0; s < inLen; s++) {
                inIds[s] = lookupId(itemToId, itemToIdPrimitive, inputs.get(s).key());
            }
            patInIds[pid] = inIds;
        }
        return inIds;
    }

    private int[] ensurePatBpIds(int pid) {
        int[] bpIds = patBpIds[pid];
        if (bpIds == null) {
            CraftPattern<K> r = allPatterns[pid];
            var byproducts = r.byproducts();
            int bpLen = byproducts.size();
            if (bpLen == 0) return null;
            bpIds = new int[bpLen];
            for (int b = 0; b < bpLen; b++) {
                K bpKey = byproducts.get(b).key();
                if (preparedGraph.mayReuseByproduct(r, bpKey)) {
                    bpIds[b] = lookupId(itemToId, itemToIdPrimitive, bpKey);
                } else {
                    bpIds[b] = -2; // suppressed
                }
            }
            patBpIds[pid] = bpIds;
        }
        return bpIds;
    }

    private void fire(int outId, int pid, long t, long consumedOwn) {
        CraftPattern<K> r = allPatterns[pid];
        long previousFirings = fired[pid];
        markPatDirty(pid);
        fired[pid] = Sat.add(previousFirings, t);

        var inputs = r.inputs();
        int[] inIds = ensurePatInIds(pid);
        boolean hasStateful = r.hasStatefulInputs();
        for (int s = 0, sLen = inIds.length; s < sLen; s++) {
            CraftInput<K> in = inputs.get(s);
            long amt = in.unitsFor(t);
            int inId = inIds[s];
            if (hasStateful
                    && in.returned()
                    && in.uses() == CraftInput.INFINITE_USES
                    && in.reusableStockSource() == null) {
                if (inId >= 0) {
                    if (returnedSeedReservePages == null) {
                        returnedSeedReservePages = new long[numPages][];
                    }
                    int rPageIdx = inId >>> PAGE_SHIFT;
                    long[] rPage = returnedSeedReservePages[rPageIdx];
                    if (rPage == null) {
                        rPage = new long[PAGE_SIZE];
                        returnedSeedReservePages[rPageIdx] = rPage;
                    }
                    int rOff = inId & PAGE_MASK;
                    long prevReserve = rPage[rOff];
                    if (amt > prevReserve) {
                        addNeed(inId, in.key(), amt - prevReserve);
                        rPage[rOff] = amt;
                    }
                } else {
                    addNeed(-1, in.key(), amt);
                }
            } else {
                addNeed(inId, in.key(), amt);
            }
        }

        if (!r.byproducts().isEmpty()) {
            int[] bpIds = ensurePatBpIds(pid);
            Map<K, Long> bootstrapReserves = hasBootstrapReserves
                    ? preparedGraph.linearContainerBootstrapReserves.getOrDefault(r, Map.of()) : Map.of();
            if (!bootstrapReserves.isEmpty()) {
                bootstrapReserveScratch.clear();
                bootstrapReserveScratch.putAll(bootstrapReserves);
                bootstrapReserves = bootstrapReserveScratch;
                bootstrapReserves.replaceAll((key, reserve) -> Math.max(
                        0L, reserve - Math.min(
                                reserve, Sat.mul(byproductAmount(r, key), previousFirings))));
            }
            var byproducts = r.byproducts();
            for (int b = 0, bLen = bpIds.length; b < bLen; b++) {
                int bpId = bpIds[b];
                if (bpId == -2) continue; // suppressed
                CraftOutput<K> out = byproducts.get(b);
                long produced = Sat.mul(out.amount(), t);
                long withheld = bootstrapReserves.isEmpty() ? 0L
                        : Math.min(produced, bootstrapReserves.getOrDefault(out.key(), 0L));
                if (withheld > 0L) {
                    bootstrapReserves.put(out.key(), bootstrapReserves.get(out.key()) - withheld);
                }
                if (produced > withheld && bpId >= 0) {
                    addBp(bpId, produced - withheld);
                }
            }
        }

        long surplus = Sat.mul(t, r.outputAmount()) - consumedOwn;
        if (surplus > 0L) {
            addBp(outId, surplus);
        }
    }

    private long capRemainingViaPattern(CraftPattern<K> pattern) {
        return capRemainingViaPid(ensurePatternId(pattern, currentAllocItemId));
    }

    private long capRemainingViaPid(int pid) {
        CraftPattern<K> r = allPatterns[pid];
        long bound = Sat.SAT;
        var inputs = r.inputs();
        int[] inIds = ensurePatInIds(pid);
        for (int s = 0, sLen = inIds.length; s < sLen; s++) {
            CraftInput<K> in = inputs.get(s);
            int inId = inIds[s];
            long cr;
            if (inId >= 0) {
                cr = Math.max(0L, capOf(inId) - getNeed(inId));
            } else {
                long extra = extraNeed == null ? 0L : extraNeed.getOrDefault(in.key(), 0L);
                cr = Math.max(0L, preparedGraph.capacity.getOrDefault(in.key(), 0L) - extra);
            }
            bound = Math.min(bound, in.firingsFrom(cr));
            if (bound == 0L) return 0L;
        }
        return Sat.mul(bound, r.outputAmount());
    }

    private long stockRemainingViaPattern(CraftPattern<K> pattern) {
        int pid = ensurePatternId(pattern, currentAllocItemId);
        long bound = Sat.SAT;
        var inputs = pattern.inputs();
        int[] inIds = ensurePatInIds(pid);
        for (int s = 0, sLen = inIds.length; s < sLen; s++) {
            CraftInput<K> in = inputs.get(s);
            int inId = inIds[s];
            long remaining;
            if (inId >= 0) {
                remaining = Math.max(0L, stockOf(inId) - getNeed(inId));
            } else {
                long extra = extraNeed == null ? 0L : extraNeed.getOrDefault(in.key(), 0L);
                remaining = Math.max(0L, preparedGraph.graph.stock(in.key()) - extra);
            }
            bound = Math.min(bound, in.firingsFrom(remaining));
            if (bound == 0L) return 0L;
        }
        return Sat.mul(bound, pattern.outputAmount());
    }

    private void ensureBlameTables() {
        if (consDegPages == null) {
            consDegPages = new int[numPages][];
            consHeadPages = new int[numPages][];
            consPosPages = new int[numPages][];
            consItemDirtyBits = new long[numPages];
            blamePages = new double[numPages][];
            blamePageDirty = new boolean[numPages];
        }
    }

    private void addBlame(int id, double share) {
        int pIdx = id >>> PAGE_SHIFT;
        double[] page = blamePages[pIdx];
        if (page == null) {
            page = new double[PAGE_SIZE];
            blamePages[pIdx] = page;
        }
        if (!blamePageDirty[pIdx]) {
            blamePageDirty[pIdx] = true;
            if (dirtyBlamePageCount == dirtyBlamePages.length) {
                dirtyBlamePages = Arrays.copyOf(dirtyBlamePages, dirtyBlamePageCount << 1);
            }
            dirtyBlamePages[dirtyBlamePageCount++] = pIdx;
        }
        page[id & PAGE_MASK] += share;
    }

    private boolean tightenBlamedRoute() {
        int shortLeaf = -1;
        long shortfall = 0L;
        for (int i = 0; i < dirtyMissCount; i++) {
            int id = dirtyMiss[i];
            long m = missPages[id >>> PAGE_SHIFT][id & PAGE_MASK];
            if (m > shortfall) {
                shortLeaf = id;
                shortfall = m;
            }
        }
        if (shortLeaf < 0) return false;

        ensureBlameTables();

        // Build sparse CSR consumers only for items actually demanded by fired patterns this sweep.
        int dirtyConsCount = 0;
        int totalEdges = 0;
        for (int i = 0; i < dirtyPatCount; i++) {
            int pid = dirtyPats[i];
            long times = fired[pid];
            if (times <= 0L) continue;
            var inputs = allPatterns[pid].inputs();
            int[] inIds = patInIds[pid];
            for (int s = 0, sLen = inIds.length; s < sLen; s++) {
                int inId = inIds[s];
                if (inId < 0) continue;
                long units = inputs.get(s).unitsFor(times);
                if (units > 0L) {
                    int pIdx = inId >>> PAGE_SHIFT;
                    int off = inId & PAGE_MASK;
                    long bit = 1L << off;
                    if ((consItemDirtyBits[pIdx] & bit) == 0L) {
                        consItemDirtyBits[pIdx] |= bit;
                        if (dirtyConsCount == dirtyConsItems.length) {
                            dirtyConsItems = Arrays.copyOf(dirtyConsItems, dirtyConsCount << 1);
                        }
                        dirtyConsItems[dirtyConsCount++] = inId;
                    }
                    int[] degPage = consDegPages[pIdx];
                    if (degPage == null) {
                        degPage = new int[PAGE_SIZE];
                        consDegPages[pIdx] = degPage;
                        consHeadPages[pIdx] = new int[PAGE_SIZE];
                        consPosPages[pIdx] = new int[PAGE_SIZE];
                    }
                    degPage[off]++;
                    totalEdges++;
                }
            }
        }
        if (totalEdges == 0) return false;
        if (consPat.length < totalEdges) {
            int newCap = Math.max(totalEdges, consPat.length << 1);
            consPat = new int[newCap];
            consUnits = new long[newCap];
        }
        int offset = 0;
        for (int i = 0; i < dirtyConsCount; i++) {
            int id = dirtyConsItems[i];
            int pIdx = id >>> PAGE_SHIFT;
            int off = id & PAGE_MASK;
            consHeadPages[pIdx][off] = offset;
            consPosPages[pIdx][off] = offset;
            offset += consDegPages[pIdx][off];
        }
        for (int i = 0; i < dirtyPatCount; i++) {
            int pid = dirtyPats[i];
            long times = fired[pid];
            if (times <= 0L) continue;
            var inputs = allPatterns[pid].inputs();
            int[] inIds = patInIds[pid];
            for (int s = 0, sLen = inIds.length; s < sLen; s++) {
                int inId = inIds[s];
                if (inId < 0) continue;
                long units = inputs.get(s).unitsFor(times);
                if (units > 0L) {
                    int pos = consPosPages[inId >>> PAGE_SHIFT][inId & PAGE_MASK]++;
                    consPat[pos] = pid;
                    consUnits[pos] = units;
                }
            }
        }

        // Propagate blame once backward across reverse topological order, skipping empty pages.
        addBlame(shortLeaf, (double) shortfall);
        for (int pIdx = numPages - 1; pIdx >= 0; pIdx--) {
            if (!blamePageDirty[pIdx]) continue;
            int[] degPage = consDegPages[pIdx];
            if (degPage == null) continue;
            long[] needPage = needPages[pIdx];
            if (needPage == null) continue;
            double[] blamePage = blamePages[pIdx];
            int[] headPage = consHeadPages[pIdx];
            int base = pIdx << PAGE_SHIFT;
            int limit = Math.min(PAGE_SIZE, itemCount - base);
            for (int o = limit - 1; o >= 0; o--) {
                double blame = blamePage[o];
                if (blame <= 0.0) continue;
                long demand = needPage[o];
                if (demand <= 0L) continue;
                int deg = degPage[o];
                if (deg == 0) continue;
                double invDemand = blame / (double) demand;
                for (int e = headPage[o], end = e + deg; e < end; e++) {
                    double share = invDemand * (double) consUnits[e];
                    if (share <= 0.0) continue;
                    addBlame(patternOutId[consPat[e]], share);
                }
            }
        }

        // Pick the highest-blame eligible contended route; if its cap does not tighten,
        // mark ineffective and select the next candidate without rebuilding consumers/blame.
        long leafDemand = getNeed(shortLeaf);
        boolean result = false;
        while (true) {
            int blamedPid = -1;
            double blamedShare = 0.0;
            for (int pIdx = numPages - 1; pIdx >= 0; pIdx--) {
                if (!blamePageDirty[pIdx]) continue;
                int[] degPage = consDegPages[pIdx];
                if (degPage == null) continue;
                long[] needPage = needPages[pIdx];
                if (needPage == null) continue;
                double[] blamePage = blamePages[pIdx];
                int[] headPage = consHeadPages[pIdx];
                int base = pIdx << PAGE_SHIFT;
                int limit = Math.min(PAGE_SIZE, itemCount - base);
                for (int o = limit - 1; o >= 0; o--) {
                    double blame = blamePage[o];
                    if (blame <= 0.0) continue;
                    long demand = needPage[o];
                    if (demand <= 0L) continue;
                    int deg = degPage[o];
                    if (deg == 0) continue;
                    double invDemand = blame / (double) demand;
                    for (int e = headPage[o], end = e + deg; e < end; e++) {
                        int pid = consPat[e];
                        if (!patContended[pid] || ineffective[pid]) continue;
                        double share = invDemand * (double) consUnits[e];
                        if (share > blamedShare) {
                            blamedPid = pid;
                            blamedShare = share;
                        }
                    }
                }
            }
            if (blamedPid < 0) {
                result = false;
                break;
            }
            long allocated = allocatedUnits[blamedPid];
            double contribution = blamedShare / (double) shortfall * (double) leafDemand;
            long delta = contribution <= 0.0
                    ? allocated
                    : (long) Math.ceil((double) shortfall * (double) allocated / contribution);
            long newCap = Math.max(0L, allocated - Math.max(1L, delta));
            long existing = caps[blamedPid];
            if (existing >= 0L && existing <= newCap) {
                ineffective[blamedPid] = true;
                continue;
            }
            caps[blamedPid] = newCap;
            result = true;
            break;
        }

        for (int i = 0; i < dirtyConsCount; i++) {
            int id = dirtyConsItems[i];
            int pIdx = id >>> PAGE_SHIFT;
            int off = id & PAGE_MASK;
            consDegPages[pIdx][off] = 0;
            consItemDirtyBits[pIdx] &= ~(1L << off);
        }
        for (int i = 0; i < dirtyBlamePageCount; i++) {
            int pIdx = dirtyBlamePages[i];
            Arrays.fill(blamePages[pIdx], 0.0);
            blamePageDirty[pIdx] = false;
        }
        dirtyBlamePageCount = 0;
        return result;
    }

    @SuppressWarnings("unchecked")
    private CraftPlan<K> toFeasiblePlan() {
        Map<CraftPattern<K>, Long> firedMap = new IdentityHashMap<>(dirtyPatCount);
        for (int i = 0; i < dirtyPatCount; i++) {
            int pid = dirtyPats[i];
            if (fired[pid] > 0L) firedMap.put(allPatterns[pid], fired[pid]);
        }
        Map<K, Long> usedMap = Maps.newHashMapWithExpectedSize(dirtyItemCount);
        Map<K, Long> grossMap = Maps.newHashMapWithExpectedSize(dirtyItemCount);
        for (int i = 0; i < dirtyItemCount; i++) {
            int id = dirtyItems[i];
            int pIdx = id >>> PAGE_SHIFT;
            int off = id & PAGE_MASK;
            K key = (K) items[id];
            long[] usedPage = usedPages[pIdx];
            if (usedPage != null && usedPage[off] > 0L) usedMap.put(key, usedPage[off]);
            long[] grossPage = grossPages[pIdx];
            if (grossPage != null && grossPage[off] > 0L) grossMap.put(key, grossPage[off]);
        }
        return new CraftPlan<>(true, true, firedMap, usedMap, Map.of(), Map.of(),
                grossMap, done, false);
    }

    private CraftPattern<K> diagnosticRouteForOrderId(
            int orderId,
            long demand,
            List<CraftPattern<K>> ordered,
            Supplier<Map<K, Long>> diagnosticUnitCosts) {
        if (ordered.size() <= 1) {
            return ordered.get(0);
        }
        Object[] shared = preparedGraph.sharedDiagnosticInputsForPatterns(orderId, ordered);
        return diagnosticRouteWithShared(demand, ordered, shared, diagnosticUnitCosts);
    }
}
