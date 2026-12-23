package com.moakiee.thunderbolt.core.crafting.planner;

import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Budget;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Find a small joint allocation on the uncut graph. Settle the supply depth of
 * each reachable key, then follow only the alternatives needed to cover the order.
 * Capacities guide selection, never acceptance or a negative conclusion.
 */
final class V3SupplyProjection<K> {
    private static final int MAX_DEPTH = 48;
    private static final int UNKNOWN = Integer.MAX_VALUE / 2;
    private static final int MAX_SLOTS = 64;
    private static final int MAX_POOL_SUPPLIERS = 3;

    enum Scope {
        LOCAL(10_240, 3),
        EXPANDED(16_384, 4),
        FRONTIER(20_480, 4);

        private final int width;
        private final int choices;

        Scope(int width, int choices) {
            this.width = width;
            this.choices = choices;
        }
    }

    // FRONTIER uses a one-batch threshold for every quantity. The ranked routes
    // belong to the graph snapshot. Reservations and integer columns do not.
    static final class Index<K> {
        final Budget budget;
        private final CraftGraph<K> graph;
        private final K target;
        private final Map<K, List<CraftPattern<K>>> routes = new LinkedHashMap<>();
        private Map<K, V3SupplyPool<K>> pools = new LinkedHashMap<>();
        private final Map<K, Integer> depth = new HashMap<>();
        private boolean prepared;
        private long failedAllocation;
        private boolean skippedJoint;

        Index(CraftGraph<K> graph, K target, Budget budget) {
            this.graph = graph;
            this.target = target;
            this.budget = budget;
        }

        private void checkOwner(CraftGraph<K> graph, K target) {
            if (this.graph != graph || !this.target.equals(target))
                throw new IllegalArgumentException("supply index belongs to another graph or target");
        }

        boolean canReuse() {
            return prepared && depth.containsKey(target) && !budget.refused && budget.remaining() > 0;
        }
    }

    private final CraftGraph<K> graph;
    private final K target;
    private final long amount;
    private final long threshold;
    private boolean splitDemand;
    private boolean bulkQuote;
    private boolean allocated;
    private boolean skippedJoint;
    private int conflicts;
    private Set<K> reopened;
    private final Budget budget;
    private final Scope scope;
    private final Map<K, List<CraftPattern<K>>> routes;
    private Map<K, V3SupplyPool<K>> pools;
    private final Map<K, Integer> depth;
    private final List<CraftPattern<K>> columns = new ArrayList<>();
    private final Map<K, Long> expanded = new HashMap<>();
    private final Set<K> visiting = new HashSet<>();

    private V3SupplyProjection(CraftGraph<K> graph, K target, long amount, Index<K> index, Scope scope, Budget budget) {
        this.graph = graph;
        this.target = target;
        this.amount = amount;
        this.budget = budget;
        routes = index.routes;
        depth = index.depth;
        pools = new LinkedHashMap<>();
        this.scope = scope;
        // A tiny stack may only fund startup for a bulk order. On a partial
        // closure retain even a one-batch seed: the upstream route may be absent.
        threshold = scope == Scope.FRONTIER ? 1 : Math.max(1, amount / 16);
    }

    /** The two projections share a budget. Broadening a failed slice is useful
     * only where a side output can open a different combination of routes. */
    static <K> CraftPlan<K> recover(CraftGraph<K> graph, K target, long amount, Budget budget, Scope scope) {
        var plan = solve(graph, target, amount, budget, scope);
        if (plan != null || budget.refused || scope != Scope.LOCAL || !graph.hasByproducts()
                || budget.remaining() < Scope.EXPANDED.width) return plan;
        return solve(graph, target, amount, budget, Scope.EXPANDED);
    }

    static <K> CraftPlan<K> solve(CraftGraph<K> graph, K target, long amount, Budget budget, Scope scope) {
        PlanningCancellation.check();
        if (!V3LargeFrontier.admits(graph, target, amount) || budget.remaining() == 0) return null;
        var projection = new V3SupplyProjection<>(graph, target, amount, new Index<>(graph, target, budget), scope, budget);
        return projection.collect() && projection.rank() ? projection.solve() : null;
    }

    static <K> CraftPlan<K> frontier(CraftGraph<K> graph, K target, long amount, Index<K> index) {
        PlanningCancellation.check();
        index.checkOwner(graph, target);
        if (index.budget.refused || index.budget.remaining() == 0) return null;
        var projection = new V3SupplyProjection<>(graph, target, amount, index, Scope.FRONTIER, index.budget);
        if (!index.prepared) {
            if (!projection.collect()) return null;
            boolean ranked = projection.rank();
            if (index.budget.refused) return null;
            index.prepared = true;
            if (!ranked) return null;
            // Partition only copies of the compressed stock. The definitions
            // remain valid for every quantity on this snapshot.
            index.pools = projection.pools;
        } else if (!index.depth.containsKey(target)) return null;
        projection.pools = new LinkedHashMap<>(index.pools);
        var plan = projection.solve();
        index.skippedJoint = projection.skippedJoint;
        index.failedAllocation = plan == null && (projection.allocated || projection.conflicts != 0) ? amount : 0;
        return plan;
    }

    /** Reprice a pool allocation or a discarded joint supply. No new
     * graph scan, and no reservations or columns survive the first attempt. */
    static <K> CraftPlan<K> requote(CraftGraph<K> graph, K target, long amount, Index<K> index, Budget budget) {
        return requote(graph, target, amount, index, budget, true);
    }

    static <K> CraftPlan<K> requote(CraftGraph<K> graph, K target, long amount, Index<K> index, Budget budget,
            boolean bulkQuote) {
        PlanningCancellation.check();
        index.checkOwner(graph, target);
        if (amount <= 0 || amount != index.failedAllocation || budget.remaining() <= 0
                || index.pools.isEmpty() && !index.skippedJoint)
            return null;
        index.failedAllocation = 0;
        var projection = new V3SupplyProjection<>(graph, target, amount, index, Scope.FRONTIER, budget);
        projection.pools.putAll(index.pools);
        projection.splitDemand = true;
        projection.skippedJoint = index.skippedJoint;
        projection.bulkQuote = bulkQuote;
        projection.reopened = new HashSet<>();
        return projection.solve();
    }

    /** The index is immutable here. The caller grants a separate slice for
     * quantity selection after ordinary fixed-quantity recovery has failed. */
    static <K> V3QuantitySearch.Batch<K> partial(CraftGraph<K> graph, K target, long amount, Index<K> index,
            Budget budget) {
        PlanningCancellation.check();
        index.checkOwner(graph, target);
        if (!index.canReuse() || budget.remaining() <= 0) return null;
        var projection = new V3SupplyProjection<>(graph, target, amount, index, Scope.FRONTIER, budget);
        projection.pools.putAll(index.pools);
        long offered = Math.min(amount, projection.offer(target, amount));
        if (budget.refused || offered <= graph.ordinaryStock(target)) return null;
        var live = projection.liveColumns();
        if (live.isEmpty()) {
            var plan = projection.restore(Map.of(), offered);
            return plan == null ? null : new V3QuantitySearch.Batch<>(offered, plan);
        }
        return V3CandidateBalance.partialSupply(projection::available, live, target, offered, budget, projection::restore);
    }

    private CraftPlan<K> solve() {
        if (offer(target, amount) < amount || budget.refused) return null;
        var live = liveColumns();
        if (live.isEmpty()) return restore(Map.of(), amount);
        allocated = true;
        return V3CandidateBalance.allocateSupply(this::available, live, target, amount, budget,
                counts -> restore(counts, amount));
    }

    private List<CraftPattern<K>> liveColumns() {
        // A discarded alternative can leave a complete but unused prefix.
        var kept = new HashSet<K>();
        kept.add(target);
        var live = new ArrayList<CraftPattern<K>>();
        for (int idx = columns.size() - 1; idx >= 0; idx--) {
            var p = columns.get(idx);
            PlanningCancellation.check();
            if (!kept.contains(p.output())) continue;
            live.add(p);
            for (var in : p.inputs()) kept.add(in.key());
        }
        if (!pools.isEmpty()) {
            pools.keySet().retainAll(kept);
            V3SupplyPool.reserve(pools, kept, live);
        }
        return live;
    }

    private record Step<K>(K key, int priority, int serial) {}

    private boolean collect() {
        var queue = new PriorityQueue<>(Comparator.<Step<K>>comparingInt(Step::priority)
                .thenComparingInt(Step::serial));
        var seen = new HashSet<K>();
        int remaining = scope.width;
        queue.add(new Step<>(target, 0, 0));
        seen.add(target);
        while (!queue.isEmpty() && remaining > 0) {
            PlanningCancellation.check();
            var step = queue.remove();
            K key = step.key();
            var all = graph.patternsFor(key);
            if (!budget.spend()) return false;
            if (all.isEmpty() || all.size() > remaining) continue;
            var opts = new ArrayList<CraftPattern<K>>();
            var distinct = all.size() == 1 ? null
                    : Collections.newSetFromMap(new IdentityHashMap<CraftPattern<K>, Boolean>());
            for (var p : all) {
                PlanningCancellation.check();
                long width = 1L + p.inputs().size() + p.byproducts().size();
                if (width > remaining) break;
                remaining -= (int) width;
                // Process a unary conversion in a single visit. It cannot
                // return an input on a side output, nor have another slot.
                if (p.inputs().size() == 1 && p.byproducts().isEmpty()) {
                    if (!budget.spend()) return false;
                    if (key.equals(p.output()) && (distinct == null || distinct.add(p))
                            && V3StockSupport.ordinary(p) && usable(key, p.inputs().get(0))) opts.add(p);
                    continue;
                }
                if (!budget.spend((int) width)) return false;
                if (width <= MAX_SLOTS && key.equals(p.output()) && (distinct == null || distinct.add(p))
                        && usable(p)) opts.add(p);
            }
            var pool = V3SupplyPool.compress(graph, opts, budget);
            if (budget.refused) return false;
            if (pool != null) {
                pools.put(key, pool);
                depth.put(key, 0);
            }
            routes.put(key, opts);
            // On an oversized graph, follow narrow branches before enumerating
            // another layer of the widest alternatives.
            int stepCost = scope == Scope.FRONTIER ? Integer.SIZE - Integer.numberOfLeadingZeros(opts.size()) : 1;
            for (var p : opts) {
                PlanningCancellation.check();
                for (var in : p.inputs()) {
                    if (seen.add(in.key())) queue.add(new Step<>(in.key(), step.priority() + stepCost, seen.size()));
                }
            }
        }
        return true;
    }

    private boolean usable(CraftPattern<K> p) {
        if (!V3StockSupport.ordinary(p)) return false;
        // This module builds a DAG. Feedback requires a separate startup proof.
        for (var in : p.inputs()) if (!usable(p.output(), in)) return false;
        return !V3StockSupport.returnsInput(p);
    }

    private boolean usable(K output, CraftInput<K> in) {
        return !output.equals(in.key()) && (!graph.patternsFor(in.key()).isEmpty()
                || graph.ordinaryStock(in.key()) >= in.amount());
    }

    private boolean stocked(CraftInput<K> input) {
        return graph.ordinaryStock(input.key()) >= Sat.mul(input.amount(), threshold);
    }

    /** Settle each material at its earliest ready layer. Each occurrence of a
     * repeated input contributes a separate reverse edge and pending count. */
    private boolean rank() {
        var pending = new ArrayDeque<K>();
        var edges = new HashMap<K, List<CraftPattern<K>>>();
        var left = new IdentityHashMap<CraftPattern<K>, Integer>();
        for (var entry : routes.entrySet()) {
            PlanningCancellation.check();
            for (var p : entry.getValue()) {
                PlanningCancellation.check();
                // Stock or a ready route settles this key. Keep all routes for quoting.
                if (depth.containsKey(entry.getKey())) break;
                int missing = 0;
                for (var in : p.inputs()) {
                    if (stocked(in) || pools.containsKey(in.key())) continue;
                    edges.computeIfAbsent(in.key(), k -> new ArrayList<>()).add(p);
                    missing++;
                }
                if (missing != 0) left.put(p, missing);
                else if (depth.putIfAbsent(entry.getKey(), 1) == null) pending.add(entry.getKey());
            }
        }
        while (!pending.isEmpty()) {
            PlanningCancellation.check();
            var key = pending.removeFirst();
            var uses = edges.get(key);
            if (uses == null) continue;
            if (!budget.spend(uses.size())) return false;
            int next = depth.get(key) + 1;
            for (var p : uses) {
                PlanningCancellation.check();
                if (left.merge(p, -1, Integer::sum) == 0 && depth.putIfAbsent(p.output(), next) == null)
                    pending.add(p.output());
            }
        }
        return depth.containsKey(target);
    }

    private record Choice<K>(CraftPattern<K> route, int layer, double units) {
        boolean tiedWith(Choice<K> other) {
            return other != null && layer == other.layer && units == other.units;
        }
    }

    private Choice<K> score(CraftPattern<K> p, long share) {
        long batches = splitDemand ? Sat.ceilDiv(share, p.outputAmount()) : threshold;
        int d = 0;
        double units = 0;
        for (var in : p.inputs()) {
            units += in.amount();
            if (graph.ordinaryStock(in.key()) < Sat.mul(in.amount(), batches))
                d = Math.max(d, depth.getOrDefault(in.key(), UNKNOWN));
        }
        return new Choice<>(p, d + 1, units / p.outputAmount());
    }

    private List<Choice<K>> ordered(List<CraftPattern<K>> routes, long demand) {
        if (routes.isEmpty()) return List.of();
        // A single cheap batch can hide a source for the rest of the order.
        // Price an equal share per route, then let integer allocation decide.
        long share = splitDemand ? Sat.ceilDiv(Math.max(1, demand), routes.size()) : 1;
        if (routes.size() == 1) return List.of(score(routes.get(0), share));
        var options = new ArrayList<Choice<K>>(routes.size());
        for (var p : routes) {
            PlanningCancellation.check();
            options.add(score(p, share));
        }
        options.sort(Comparator.<Choice<K>>comparingInt(Choice::layer).thenComparingDouble(Choice::units));
        return options;
    }

    private long available(K key) {
        long stock = graph.ordinaryStock(key);
        var pool = pools.get(key);
        return pool == null ? stock : Sat.add(stock, pool.available());
    }

    private long offer(K key, long need) {
        long stock = graph.ordinaryStock(key);
        if (stock >= need || !depth.containsKey(key)) return stock;
        Long known = expanded.get(key);
        if (known != null) return known;
        if (visiting.size() >= MAX_DEPTH || !visiting.add(key)) return 0;
        PlanningCancellation.check();
        int before = conflicts;
        var opts = routes.get(key);
        boolean pooled = pools.containsKey(key);
        stock = available(key);
        long cap = stock;
        int first = UNKNOWN, count = 0;
        Choice<K> last = null;
        Set<K> suppliers = opts.size() > 1 ? new HashSet<>() : Set.of();
        candidate: for (var choice : ordered(opts, need - stock)) {
            PlanningCancellation.check();
            var p = choice.route();
            if (!budget.spend(1 + p.inputs().size() + p.byproducts().size())) return 0;
            int d = choice.layer();
            if (d >= UNKNOWN || columns.size() >= V3CandidateBalance.MAX_PATTERNS) break;
            if (pooled) {
                if (count >= MAX_POOL_SUPPLIERS || d > MAX_DEPTH) break;
            } else if (count >= scope.choices && cap >= need) {
                // The previous allocation failed even though each supplier
                // quoted enough. At a tied boundary let the integer model
                // compare a competing input. Retaining the entire tie can
                // crowd out every sibling on a wide tag.
                if (!bulkQuote || count > scope.choices || !choice.tiedWith(last)) break;
            } else if (d > first + 1 && (cap >= need || first == 1 && cap >= threshold)
                    && !(bulkQuote || splitDemand && skippedJoint)) {
                // Independent short routes may both spend the same stock.
                // If the next layer could supply a previously quoted sibling
                // too, let the retry consider deeper routes with the same
                // column and supplier limits.
                if (scope == Scope.FRONTIER && !splitDemand && !skippedJoint) {
                    for (var side : p.byproducts()) {
                        if (expanded.containsKey(side.key())) {
                            skippedJoint = true;
                            break;
                        }
                    }
                }
                break;
            }
            boolean unary = p.inputs().size() == 1;
            if (unary && cap >= need && p.executionCost() != 0 && suppliers.contains(p.inputs().get(0).key()))
                continue;
            for (var in : p.inputs()) if (visiting.contains(in.key())) {
                conflicts++;
                continue candidate;
            }
            for (var out : p.byproducts()) if (visiting.contains(out.key())) {
                conflicts++;
                continue candidate;
            }
            long times = Sat.ceilDiv(Math.max(1, need - (splitDemand ? cap : stock)), p.outputAmount());
            long batches = Sat.SAT;
            var inputs = p.inputs();
            // A small sibling can otherwise cache a one-batch quote before
            // the bulk consumer reaches the same supplier. Revisit the
            // deepest large demands first on the stock-sensitive pass.
            if (bulkQuote && inputs.size() > 1) {
                inputs = new ArrayList<>(inputs);
                inputs.sort(Comparator.<CraftInput<K>>comparingLong(CraftInput::amount)
                        .thenComparingInt(in -> depth.getOrDefault(in.key(), UNKNOWN)).reversed());
            }
            for (var in : inputs) {
                long available = graph.ordinaryStock(in.key());
                if (!stocked(in) || opts.size() == 1 || cap < need)
                    available = offer(in.key(), Sat.mul(in.amount(), times));
                batches = Math.min(batches, available / in.amount());
                if (budget.refused) return 0;
                if (batches == 0) continue candidate;
            }
            if (columns.size() >= V3CandidateBalance.MAX_PATTERNS) break;
            columns.add(p);
            count++;
            last = choice;
            if (unary && opts.size() > 1) suppliers.add(p.inputs().get(0).key());
            cap = Sat.add(cap, Sat.mul(batches, p.outputAmount()));
            first = Math.min(first, d);
        }
        visiting.remove(key);
        // A back edge can disappear under another parent. On the alternate
        // pass give each affected zero one more expansion, including ancestors
        // that inherited the failure. Positive offers already own columns.
        if (!splitDemand || cap > 0 || before == conflicts || !reopened.add(key)) expanded.put(key, cap);
        return cap;
    }

    private CraftPlan<K> restore(Map<CraftPattern<K>, Long> proposal, long amount) {
        if (pools.isEmpty()) return CraftPlannerV3.replay(graph, proposal, target, amount);
        var counts = new IdentityHashMap<CraftPattern<K>, Long>();
        var demand = new HashMap<K, Long>();
        var made = new HashMap<K, Long>();
        demand.put(target, amount);
        for (var entry : proposal.entrySet()) {
            PlanningCancellation.check();
            var p = entry.getKey();
            long n = entry.getValue();
            counts.put(p, n);
            made.merge(p.output(), Sat.mul(p.outputAmount(), n), Sat::add);
            for (var side : p.byproducts()) made.merge(side.key(), Sat.mul(side.amount(), n), Sat::add);
            for (var in : p.inputs()) demand.merge(in.key(), Sat.mul(in.amount(), n), Sat::add);
        }
        for (var entry : pools.entrySet()) {
            K key = entry.getKey();
            long deficit = Math.max(0, demand.getOrDefault(key, 0L) - graph.ordinaryStock(key));
            long required = deficit - made.getOrDefault(key, 0L);
            if (required > 0 && !entry.getValue().expand(graph, required, counts, budget)) return null;
        }
        return CraftPlannerV3.replay(graph, counts, target, amount);
    }
}
