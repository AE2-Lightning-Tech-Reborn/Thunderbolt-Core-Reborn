package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;

import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;

/**
 * Build a bounded primary-only projection for a wide choice encountered during expansion.
 * Favor dependencies reached through narrow choices. The offer price does not assume
 * every side output is available to every consumer. Replay restores the exact originals.
 */
final class V3LargePrices<K> {
    static final int MAX_CHOICES = 32;
    private static final int MAX_SIDES = 64;
    private static final int MAX_READY_QUOTA = 4;
    private static final int MAX_READY_EXTRA_WIDTH = 4_096;
    private static final int LIMIT = Math.min(65_536, CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK);

    private final CraftGraph<K> graph;
    private final CraftPlannerV3.Budget budget;
    private final long amount;
    private final int limit;
    private final IdentityHashMap<CraftPattern<K>, CraftPattern<K>> originals = new IdentityHashMap<>();
    private final HashMap<K, List<CraftPattern<K>>> retained = new HashMap<>();
    private final List<CraftPattern<K>> directReturns = new ArrayList<>();
    private Map<K, Long> tagStock;
    private LinkedHashMap<K, List<CraftPattern<K>>> readyExtras;
    private PriorityQueue<Choice<K>> legacyHeapScratch;
    private PriorityQueue<Choice<K>> readyHeapScratch;
    private IdentityHashMap<CraftPattern<K>, Boolean> legacyActiveScratch;
    private IdentityHashMap<CraftPattern<K>, Boolean> readyActiveScratch;
    private final ArrayList<CraftPattern<K>> candidatesScratch = new ArrayList<>(MAX_CHOICES);
    private final ArrayList<Choice<K>> choiceOrderScratch = new ArrayList<>(MAX_CHOICES);
    private K rootTarget;
    private int width = 1, patterns, slots;
    private boolean shortlisted;

    private record Key<K>(K key, int rank, int sequence) {}
    private record Choice<K>(CraftPattern<K> route, double primary, double secondary, int sequence) {}

    V3LargePrices(CraftGraph<K> graph, long amount, CraftPlannerV3.Budget budget) {
        this(graph, amount, budget, LIMIT);
    }

    private V3LargePrices(CraftGraph<K> graph, long amount, CraftPlannerV3.Budget budget, int limit) {
        this.limit = Math.min(limit, LIMIT);
        this.graph = graph;
        this.budget = budget;
        this.amount = amount;
    }

    /**
     * Direct stock or a stocked tag can stop expansion before a cheaper bulk route
     * gets priced. Compare only if a competing final batch could beat the paid route,
     * even before accounting for its ingredients. A single binding needs only a small
     * projection. Split bindings can benefit from following a longer production chain.
     */
    static <K> CraftPlan<K> cheaperStockedBatch(CraftGraph<K> graph, K target, long amount, CraftPlan<K> plan,
            CraftPlannerV3.Budget budget, Function<CraftGraph<K>, CraftPlan<K>> region) {
        var routes = graph.patternsFor(target);
        if (routes.size() < 2 || routes.size() > MAX_CHOICES
                || !budget.spend(2 * routes.size())) return null;
        long need = amount - graph.ordinaryStock(target);
        if (need <= 0) return null;
        for (var route : routes) {
            Long times = plan.firings().get(route);
            if (times == null || route.inputs().size() != 1) continue;
            var members = graph.patternsFor(route.inputs().getFirst().key());
            if (plan.firings().size() > 1 && (members.isEmpty() || members.size() > MAX_CHOICES
                    || members.getFirst().executionCost() != 0)) continue;
            long cost = Sat.mul(times, route.executionCost());
            for (var other : routes) {
                if (Sat.mul(other.executionCost(), Sat.ceilDiv(need, other.outputAmount())) >= cost) continue;
                int width = plan.firings().size() <= 2 ? V3MaterialSearch.MAX_GRAPH_WORK : LIMIT;
                return new V3LargePrices<>(graph, amount, budget, width).tryPlan(target, region);
            }
            return null;
        }
        return null;
    }

    CraftPlan<K> tryPlan(K target, Function<CraftGraph<K>, CraftPlan<K>> region) {
        return tryPlan(target, region, null);
    }

    /** Keep the index and rejected vector local to one full request. */
    static final class Recovery<K> {
        private Map<CraftPattern<K>, Long> counts;
        private ConsumptionIndex<K> index;
        private long[] inventory;
        private Map<CraftPattern<K>, CraftPattern<K>> originals;
        private final BiConsumer<Long, CraftPlan<K>> partial;
        private FeasibleConsumptionOptimizer.PrimaryReachability reach;
        private boolean inputFree;

        Recovery(BiConsumer<Long, CraftPlan<K>> partial) { this.partial = partial; }

        boolean hasAlternative() { return funded() || index != null; }

        boolean funded() { return counts != null; }

        boolean canReprice() { return index != null && inventory != null; }

        // The projection paid for both the topology and the stock snapshot.
        // Keep the executed plan if a new offer fails or costs more.
        CraftPlan<K> improve(CraftGraph<K> graph, K target, long amount, CraftPlan<K> paid,
                CraftPlannerV3.Budget budget) {
            if (!canReprice()) return paid;
            return V3SupplyPrices.recover(graph, index, originals, target, amount, paid, inventory, null, budget);
        }

        // Pricing exhausted the inventory policies on a projection with no
        // autonomous source. An omitted producer may still close the bill.
        boolean stockDependent() {
            return index != null && reach != null && !inputFree && !funded();
        }

        CraftPlan<K> quoteStock(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget) {
            if (!stockDependent() || !reach.withStock() || inventory == null || index.useKey != index.needKey)
                return null;
            return V3SupplyPrices.recover(graph, index, originals, target, amount, null, inventory, null, budget,
                    null, V3SupplyPrices.Coverage.STOCK_ONLY);
        }

        CraftPlan<K> retry(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget) {
            return retry(graph, target, amount, budget, false);
        }

        CraftPlan<K> retry(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget, boolean canWiden) {
            var candidate = counts == null ? null : V3SupplyPrices.replay(graph, counts, target, amount, budget);
            if (budget.refused || index == null || inventory == null) return candidate;
            return V3SupplyPrices.recover(graph, index, originals, target, amount,
                    candidate, inventory, partial, budget, reach == null ? null : reach.restricted(), canWiden
                            ? V3SupplyPrices.Coverage.REOPENABLE : V3SupplyPrices.Coverage.SHORTLISTED);
        }
    }

    CraftPlan<K> tryPlan(K target, Function<CraftGraph<K>, CraftPlan<K>> region, Recovery<K> recovery) {
        PlanningCancellation.check();
        if (!V3LargeFrontier.admits(graph, target, amount)) return null;
        this.rootTarget = target;
        var queue = new PriorityQueue<>(Comparator.<Key<K>>comparingInt(Key::rank).thenComparingInt(Key::sequence));
        // Membership and insertion count determine the frontier. The set
        // is never iterated, so open addressing preserves the search order.
        var seen = new ObjectOpenHashSet<K>();
        var accepted = new ArrayList<CraftPattern<K>>(MAX_CHOICES);
        queue.add(new Key<>(target, 0, 0));
        seen.add(target);
        while (!queue.isEmpty() && width < limit) {
            if (!budget.spend()) return null;
            var current = queue.remove();
            var options = candidates(current.key, false);
            if (budget.refused) return null;
            if (options.isEmpty()) continue;
            int rank = current.rank + Integer.SIZE - Integer.numberOfLeadingZeros(options.size());
            accepted.clear();
            for (int oi = 0, oLen = options.size(); oi < oLen; oi++) {
                var option = options.get(oi);
                var inList = option.inputs();
                int inputs = inList.size();
                long size = 1L + inputs + option.byproducts().size();
                if (size + inputs > limit - width) continue;
                width += (int) size;
                patterns++;
                slots += inputs;
                accepted.add(primary(option));
                for (int si = 0; si < inputs; si++) {
                    if ((si & 255) == 255) PlanningCancellation.check();
                    var slot = inList.get(si);
                    K inKey = slot.key();
                    if (seen.add(inKey)) {
                        if (!graph.patternsFor(inKey).isEmpty())
                            queue.add(new Key<>(inKey, rank, seen.size()));
                        width++;
                    }
                }
            }
            // Freeze once. CraftGraph.withPatterns can share immutable lists.
            if (!accepted.isEmpty()) retained.put(current.key, switch (accepted.size()) {
                case 1 -> List.of(accepted.getFirst());
                case 2 -> List.of(accepted.getFirst(), accepted.getLast());
                default -> List.copyOf(accepted);
            });
        }
        // Append stocked wide-key shortcuts after the BFS cutoff so they never steal frontier
        // width or evict deeper multi-hop bulk chains during expansion.
        if (readyExtras != null) appendReadyExtras(queue, seen);
        // Connect unpopped 0-cost tag keys sitting at the frontier edge directly to their best
        // stocked member so a reached tag does not appear unproducible merely due to width cutoff.
        if (graph.hasTagConversions() && !queue.isEmpty()) closeFrontierTags(queue, seen);
        for (int attempt = 0; attempt < 2; attempt++) {
            if (!budget.spend(width)) return null;
            var projection = graph.withPatterns(retained);
            var index = new FeasibleConsumptionOptimizer.IndexCache<K>(true);
            index.expectSize(projection, target, seen.size(), patterns, slots, 0);
            if (projection.hasByproducts()) return null;
            boolean retain = attempt == 0 && recovery != null && shortlisted;
            var result = FeasibleConsumptionOptimizer.primaryPlan(projection, target, amount, index, budget::spend,
                    retain ? reach -> recovery.reach = reach : null);
            if (retain && index.isCompiled()) {
                recovery.index = index.get(projection, target);
                recovery.inputFree = projection.hasInputFreePattern();
                recovery.inventory = index.ordinaryInventory(recovery.index);
                recovery.originals = originals;
            }
            if (result == null || budget.refused) return null;
            var proposal = result.plan() != null ? result.plan() : region.apply(result.graph());
            if (proposal == null || !proposal.supported()) return null;
            if (!proposal.feasible() && !proposal.missing().isEmpty()) {
                projection = stockedRegion(result.graph());
                if (projection == null) return null;
                proposal = region.apply(projection);
                if (proposal == null || !proposal.feasible()) return null;
            }
            var plan = restore(target, proposal, projection, recovery);
            if (plan != null || attempt != 0 || budget.refused || budget.remaining() < width
                    || !removeReturns(proposal)) return plan;
        }
        return null;
    }

    // Only the extra stock offers and a rejected feedback route need edits.
    // A mutable list is owned by this search and copied by withPatterns.
    private List<CraftPattern<K>> editable(K key) {
        var routes = retained.get(key);
        if (routes == null || routes instanceof ArrayList<?>) return routes;
        var copy = new ArrayList<>(routes);
        retained.put(key, copy);
        return copy;
    }

    private void appendReadyExtras(PriorityQueue<Key<K>> queue, Set<K> seen) {
        int extraWidth = 0;
        boolean hasTags = graph.hasTagConversions();
        for (var entry : readyExtras.entrySet()) {
            var existing = editable(entry.getKey());
            if (existing == null) continue;
            var extras = entry.getValue();
            for (int i = 0, n = extras.size(); i < n; i++) {
                var option = extras.get(i);
                var inList = option.inputs();
                int inputs = inList.size();
                long size = 1L + inputs + option.byproducts().size();
                // Leave room to revisit the projected inputs during pricing.
                // Optional shortcuts must not crowd out the bulk routes.
                if (extraWidth + size + inputs > MAX_READY_EXTRA_WIDTH
                        || width + size + inputs >= (budget.remaining() - slots) / 2) return;
                extraWidth += (int) size;
                width += (int) size;
                patterns++;
                slots += inputs;
                existing.add(primary(option));
                for (int si = 0; si < inputs; si++) {
                    K inKey = inList.get(si).key();
                    if (seen.add(inKey)) {
                        extraWidth++;
                        width++;
                    }
                    if (hasTags && !retained.containsKey(inKey)
                            && graph.ordinaryStock(inKey) < inList.get(si).amount()) {
                        var inRoutes = graph.patternsFor(inKey);
                        if (!inRoutes.isEmpty() && inRoutes.getFirst().executionCost() == 0) {
                            queue.add(new Key<>(inKey, Integer.MAX_VALUE, seen.size()));
                        }
                    }
                }
            }
        }
    }

    private void closeFrontierTags(PriorityQueue<Key<K>> queue, Set<K> seen) {
        while (!queue.isEmpty() && budget.remaining() > 0) {
            K pending = queue.remove().key;
            if (retained.containsKey(pending)) continue;
            var routes = graph.patternsFor(pending);
            int rLen = routes.size();
            if (rLen == 0 || routes.getFirst().executionCost() != 0) continue;
            if (rLen > budget.remaining() / 8 || !budget.spend(Math.ceilDiv(rLen, 4))) break;
            CraftPattern<K> bestTag = null;
            long bestAvail = 0L;
            for (int i = 0; i < rLen; i++) {
                var conv = routes.get(i);
                if (conv.executionCost() != 0 || conv.outputAmount() != 1 || conv.inputs().size() != 1
                        || !conv.byproducts().isEmpty() || !V3StockSupport.ordinary(conv)) continue;
                var member = conv.inputs().getFirst();
                K mKey = member.key();
                if (pending.equals(mKey)) continue;
                long avail = graph.ordinaryStock(mKey) / member.amount();
                if (avail > bestAvail) {
                    bestAvail = avail;
                    bestTag = conv;
                }
            }
            if (bestTag != null) {
                retained.put(pending, List.of(bestTag));
                if (seen.add(bestTag.inputs().getFirst().key())) width++;
                patterns++;
                slots++;
                width += 2;
            }
        }
    }

    private CraftPattern<K> primary(CraftPattern<K> route) {
        if (route.byproducts().isEmpty()) return route;
        var primary = route.projectMaterials(route.inputs(), List.of());
        originals.put(primary, route);
        if (V3StockSupport.returnsInput(route)) directReturns.add(primary);
        return primary;
    }

    /**
     * When pricing favored intermediate production that ultimately runs out of raw material,
     * offer the reduced region a direct inventory split. Keep the original snapshot and bound
     * the new inputs and side outputs even though only primary outputs enter the allocator.
     */
    private CraftGraph<K> stockedRegion(CraftGraph<K> reduced) {
        var replacement = new HashMap<K, List<CraftPattern<K>>>();
        boolean changed = false;
        int remaining = limit / 2;
        for (K key : reduced.outputKeys()) {
            List<CraftPattern<K>> direct = graph.patternsFor(key).size() > MAX_CHOICES
                    ? candidates(key, true) : List.of();
            if (budget.refused) return null;
            var options = direct.isEmpty() ? reduced.patternsFor(key) : direct;
            var selected = new ArrayList<CraftPattern<K>>(options.size());
            for (var route : options) {
                var source = originals.getOrDefault(route, route);
                long size = 1L + source.inputs().size() + source.byproducts().size();
                if (size > remaining || !budget.spend((int) size)) return null;
                remaining -= (int) size;
                selected.add(primary(route));
            }
            changed |= !direct.isEmpty();
            replacement.put(key, selected);
        }
        return changed ? graph.withPatterns(replacement) : null;
    }

    private CraftPlan<K> restore(K target, CraftPlan<K> proposal, CraftGraph<K> projection, Recovery<K> recovery) {
        if (proposal == null || !proposal.feasible() || !proposal.supported()
                || !proposal.missing().isEmpty() || !proposal.usedReusableStock().isEmpty()) return null;
        var counts = new IdentityHashMap<CraftPattern<K>, Long>();
        for (var entry : proposal.firings().entrySet()) {
            var key = entry.getKey();
            if (!projection.patternsFor(key.output()).contains(key) || entry.getValue() <= 0) return null;
            var original = originals.getOrDefault(key, key);
            if (!budget.spend(1 + original.inputs().size() + original.byproducts().size())) return null;
            if (counts.merge(original, entry.getValue(), Sat::add) >= Sat.SAT) return null;
        }
        var plan = CraftPlannerV3.replay(graph, counts, target, amount);
        if (plan == null && recovery != null && recovery.counts == null) recovery.counts = counts;
        return plan;
    }

    /**
     * A side output can close a cycle that was invisible to primary pricing. On a rejected
     * proposal, omit only routes that return one of their own upstream requirements. An
     * unrelated sibling may legitimately need the same side output. Reprice at most once.
     */
    private boolean removeReturns(CraftPlan<K> proposal) {
        var upstream = new HashMap<K, List<K>>();
        for (var route : proposal.firings().keySet()) {
            if (!budget.spend(1 + route.inputs().size())) return false;
            var inputs = upstream.computeIfAbsent(route.output(), ignored -> new ArrayList<>());
            for (var input : route.inputs()) inputs.add(input.key());
        }
        boolean changed = false;
        for (var route : proposal.firings().keySet()) {
            var source = originals.get(route);
            if (source == null) continue;
            if (!budget.spend(source.byproducts().size())) return false;
            if (source.byproducts().stream().noneMatch(side -> proposal.grossDemand().containsKey(side.key())))
                continue;
            var seen = new HashSet<K>();
            var queue = new ArrayDeque<K>();
            for (var input : route.inputs()) queue.add(input.key());
            while (!queue.isEmpty()) {
                K key = queue.remove();
                if (!seen.add(key)) continue;
                var inputs = upstream.getOrDefault(key, List.of());
                if (!budget.spend(1 + inputs.size())) return false;
                queue.addAll(inputs);
            }
            if (source.byproducts().stream().noneMatch(side -> seen.contains(side.key()))) continue;
            var options = editable(route.output());
            if (options == null || !budget.spend(options.size())) return false;
            changed |= options.removeIf(candidate -> originals.get(candidate) == source);
            if (options.isEmpty()) retained.remove(route.output());
        }
        // If the first policy used a direct return, repricing can simply pick
        // the same feedback through a different ingredient. Keep the original
        // shortlist until this point: dropping routes while collecting it
        // changes which other dependencies fit. Only prune this DAG retry.
        if (changed && directReturns.stream().anyMatch(proposal.firings()::containsKey)) {
            for (var invalid : directReturns) {
                PlanningCancellation.check();
                var options = editable(invalid.output());
                if (options == null) continue;
                if (!budget.spend(options.size())) return false;
                options.remove(invalid);
                if (options.isEmpty()) retained.remove(invalid.output());
            }
        }
        return changed;
    }

    private long availableStock(K key) {
        long direct = graph.ordinaryStock(key);
        if (direct > 0 || !graph.hasTagConversions()) return direct;
        var routes = graph.patternsFor(key);
        if (routes.isEmpty() || routes.getFirst().executionCost() != 0) return 0L;
        if (tagStock != null) {
            Long cached = tagStock.get(key);
            if (cached != null) return cached;
        }
        int rLen = routes.size();
        if (rLen > budget.remaining() / 16 || !budget.spend(rLen)) return 0L;
        long total = 0L;
        for (int i = 0; i < rLen; i++) {
            var conv = routes.get(i);
            if (conv.executionCost() != 0 || conv.inputs().size() != 1) continue;
            var member = conv.inputs().getFirst();
            total = Sat.add(total, graph.ordinaryStock(member.key()) / member.amount());
        }
        if (tagStock == null) tagStock = new HashMap<>();
        tagStock.put(key, total);
        return total;
    }

    private static <K> void offerBounded(PriorityQueue<Choice<K>> heap, int maxSize,
            IdentityHashMap<CraftPattern<K>, Boolean> active,
            CraftPattern<K> route, double primary, double secondary, int sequence) {
        if (heap.size() == maxSize) {
            var worst = heap.element();
            if (compareChoice(primary, secondary, sequence, worst) >= 0) return;
            active.remove(heap.remove().route);
        }
        active.put(route, Boolean.TRUE);
        heap.add(new Choice<>(route, primary, secondary, sequence));
    }

    private static <K> int compareChoice(double primary, double secondary, int sequence, Choice<K> b) {
        int c = Double.compare(primary, b.primary);
        if (c != 0) return c;
        c = Double.compare(secondary, b.secondary);
        return c != 0 ? c : Integer.compare(sequence, b.sequence);
    }

    private static <K> int compareChoice(Choice<K> a, Choice<K> b) {
        return compareChoice(a.primary, a.secondary, a.sequence, b);
    }

    /** Retain caller order among shortlisted routes, even when one replaces another. */
    private List<CraftPattern<K>> candidates(K key, boolean directOnly) {
        var all = graph.patternsFor(key);
        int allSize = all.size();
        if (allSize == 0) return List.of();
        return allSize <= MAX_CHOICES
                ? narrowCandidates(key, all, allSize, directOnly)
                : wideCandidates(key, all, allSize, directOnly);
    }

    // The only free edge is a virtual tag conversion. It has one indivisible
    // member bundle and no other inputs or outputs. Score it in the route visit.
    private double tagScore(CraftPattern<K> p, K key, boolean directOnly) {
        if (!key.equals(p.output()) || !V3StockSupport.ordinary(p)
                || (directOnly ? 2 > limit / 2 : 3 > limit - width)) return Double.NaN;
        var slot = p.inputs().getFirst();
        K member = slot.key();
        if (key.equals(member)) return Double.NaN;
        long stock = graph.ordinaryStock(member);
        if (stock >= Sat.mul(amount, slot.amount())) return Double.NEGATIVE_INFINITY;
        int producers = graph.patternsFor(member).size();
        if ((directOnly || producers == 0) && stock < slot.amount()) return Double.NaN;
        return -producers;
    }

    @SuppressWarnings("deprecation")
    private List<CraftPattern<K>> narrowCandidates(K key, List<CraftPattern<K>> all, int allSize, boolean directOnly) {
        var result = candidatesScratch;
        result.clear();
        candidate: for (int pi = 0; pi < allSize; pi++) {
            if (!budget.spend()) return List.of();
            var p = all.get(pi);
            if (p.executionCost() == 0) {
                if (!Double.isNaN(tagScore(p, key, directOnly))) result.add(p);
                continue;
            }
            var inList = p.inputs();
            int inSize = inList.size();
            int bySize = p.byproducts().size();
            if (p.hasStatefulInputs() || !p.executionSlots().isEmpty() || bySize > MAX_SIDES
                    || p.outputAmount() >= Sat.SAT || !key.equals(p.output())) continue;
            long size = 1L + inSize + bySize;
            if (directOnly ? size > limit / 2 : size + inSize > limit - width) continue;
            boolean unbounded = p.hasUnboundedInputs();
            for (int si = 0; si < inSize; si++) {
                if (!budget.spend()) return List.of();
                var slot = inList.get(si);
                K inKey = slot.key();
                if (key.equals(inKey) || (unbounded && !CraftPlannerV3.bounded(slot.exactAmount(), slot.amount()))
                        || (directOnly || graph.patternsFor(inKey).isEmpty())
                            && graph.ordinaryStock(inKey) < slot.amount())
                    continue candidate;
            }
            result.add(p);
        }
        return result;
    }

    @SuppressWarnings("deprecation")
    private List<CraftPattern<K>> wideCandidates(K key, List<CraftPattern<K>> all, int allSize, boolean directOnly) {
        // Wide shortlist: keep the exact legacy ranking during BFS while collecting top ready
        // shortcuts into readyExtras so they can be appended post-BFS without stealing frontier width.
        boolean tagKey = all.getFirst().executionCost() == 0;
        if (legacyHeapScratch == null) {
            Comparator<Choice<K>> worstFirst = (a, b) -> compareChoice(b, a);
            legacyHeapScratch = new PriorityQueue<>(MAX_CHOICES, worstFirst);
            legacyActiveScratch = new IdentityHashMap<>(MAX_CHOICES);
        } else {
            legacyHeapScratch.clear();
            legacyActiveScratch.clear();
        }
        var legacyHeap = legacyHeapScratch;
        var legacyActive = legacyActiveScratch;
        PriorityQueue<Choice<K>> readyHeap = null;
        IdentityHashMap<CraftPattern<K>, Boolean> readyActive = null;
        if (!tagKey && !directOnly) {
            if (readyHeapScratch == null) {
                Comparator<Choice<K>> worstFirst = (a, b) -> compareChoice(b, a);
                readyHeapScratch = new PriorityQueue<>(MAX_READY_QUOTA, worstFirst);
                readyActiveScratch = new IdentityHashMap<>(MAX_READY_QUOTA);
            } else {
                readyHeapScratch.clear();
                readyActiveScratch.clear();
            }
            readyHeap = readyHeapScratch;
            readyActive = readyActiveScratch;
        }
        boolean isRoot = key.equals(rootTarget);
        int sequence = 0;
        candidate: for (int pi = 0; pi < allSize; pi++) {
            if (!budget.spend()) return List.of();
            var p = all.get(pi);
            // One visit evaluates both heaps. A later registration has the same scores
            // and a worse tie-break, even if only one heap retained this identity.
            if (legacyActive.containsKey(p) || readyActive != null && readyActive.containsKey(p)) continue;
            if (p.executionCost() == 0) {
                double primary = tagScore(p, key, directOnly);
                if (Double.isNaN(primary)) continue;
                if (legacyHeap.size() == MAX_CHOICES) shortlisted = true;
                offerBounded(legacyHeap, MAX_CHOICES, legacyActive, p, primary, 0.0, sequence++);
                continue;
            }
            var inList = p.inputs();
            int inSize = inList.size();
            int bySize = p.byproducts().size();
            if (p.hasStatefulInputs() || !p.executionSlots().isEmpty() || bySize > MAX_SIDES
                    || p.outputAmount() >= Sat.SAT || !key.equals(p.output())) continue;
            long size = 1L + inSize + bySize;
            if (directOnly ? size > limit / 2 : size + inSize > limit - width) continue;
            boolean unbounded = p.hasUnboundedInputs();
            boolean allStocked = readyHeap != null && inSize > 0;
            double maxFrac = 0.0;
            double legacyScore = p.executionCost();
            // A root quote knows its exact lot count. The same intermediate
            // may be drawn by several branches. Require at least one lot of
            // headroom per doubling of the request before adding a shortcut.
            long batches = Sat.ceilDiv(amount, p.outputAmount());
            if (!isRoot) batches = Math.max(batches, Long.SIZE - Long.numberOfLeadingZeros(amount));
            for (int si = 0; si < inSize; si++) {
                if (!budget.spend()) return List.of();
                var slot = inList.get(si);
                K inKey = slot.key();
                if (key.equals(inKey) || (unbounded && !CraftPlannerV3.bounded(slot.exactAmount(), slot.amount())))
                    continue candidate;
                var routes = graph.patternsFor(inKey);
                long direct = -1L;
                if (directOnly || routes.isEmpty()) {
                    direct = graph.ordinaryStock(inKey);
                    if (direct < slot.amount()) continue candidate;
                }
                legacyScore += slot.amount() + 1.0 / (1.0 + routes.size());
                if (allStocked) {
                    if (direct < 0L) direct = graph.ordinaryStock(inKey);
                    long needed = Sat.mul(batches, slot.amount());
                    long avail = direct >= needed ? direct : availableStock(inKey);
                    if (budget.refused) return List.of();
                    if (avail >= needed) {
                        double frac = (double) slot.amount() / avail;
                        if (frac > maxFrac) maxFrac = frac;
                    } else {
                        allStocked = false;
                    }
                }
            }
            int seq = sequence++;
            double legacyPrimary = legacyScore / Math.min(amount, p.outputAmount());
            if (legacyHeap.size() == MAX_CHOICES) shortlisted = true;
            offerBounded(legacyHeap, MAX_CHOICES, legacyActive, p, legacyPrimary, 0.0, seq);
            if (allStocked && (batches == 1 || leadingOutput(p))) {
                long denom = isRoot ? Math.min(amount, p.outputAmount()) : p.outputAmount();
                double unitExec = (double) p.executionCost() / Math.max(1L, denom);
                offerBounded(readyHeap, MAX_READY_QUOTA, readyActive, p, unitExec, maxFrac, seq);
            }
        }
        var result = candidatesScratch;
        result.clear();
        var ordered = choiceOrderScratch;
        ordered.clear();
        ordered.addAll(legacyHeap);
        ordered.sort(Comparator.comparingInt(Choice::sequence));
        for (int i = 0, n = ordered.size(); i < n; i++) result.add(ordered.get(i).route);
        if (readyHeap != null && !readyHeap.isEmpty()) {
            ordered.clear();
            ordered.addAll(readyHeap);
            ordered.sort(V3LargePrices::compareChoice);
            List<CraftPattern<K>> extras = null;
            for (int i = 0, n = ordered.size(); i < n; i++) {
                var r = ordered.get(i).route;
                if (legacyActive.containsKey(r)) continue;
                if (extras == null) extras = new ArrayList<>(n - i);
                extras.add(r);
            }
            if (extras != null) {
                if (readyExtras == null) readyExtras = new LinkedHashMap<>();
                readyExtras.put(key, extras);
                shortlisted = true;
            }
        }
        return result;
    }

    // Only the extra stocked shortlist favours leading yields. Keep both
    // orientations of a pair: a single co-product gives no consensus on a
    // minor outlet. The normal candidate heap still sees every anchor.
    private static boolean leadingOutput(CraftPattern<?> p) {
        if (p.byproducts().size() < 2) return true;
        int larger = 0;
        for (var side : p.byproducts()) if (side.amount() > p.outputAmount()) larger++;
        return larger <= p.byproducts().size() / 2;
    }
}
