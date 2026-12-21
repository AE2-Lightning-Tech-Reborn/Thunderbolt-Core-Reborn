package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A simple cycle transfers one item through several states while consuming external feed and
 * emitting useful products. A request owns one initial item and extends a single walk around
 * the cycle in bulk. The external material DAG must fund that item and every unit of feed.
 * No selected outside consumer may take a cycle state. The returned plan contains only original
 * patterns, including a demanded product anchor for the last transition of the walk.
 */
final class V3TokenCycles<K> {
    enum Supply { SKIPPED, ADDED, FAILED }

    private static final int MAX_STATES = 32;
    private static final int MAX_ROUTES = 8;

    private final CraftGraph<K> graph;
    private final V3StockSupport<K> support;
    private final CraftPlannerV3.Budget budget;
    private final Map<K, Cycle<K>> owners = new HashMap<>();
    private final List<Cycle<K>> cycles = new ArrayList<>();
    private final IdentityHashMap<CraftPattern<K>, Boolean> rejected = new IdentityHashMap<>();
    private final IdentityHashMap<CraftPattern<K>, CraftPattern<K>> originalAnchors = new IdentityHashMap<>();
    private Map<K, List<CraftPattern<K>>> stateProducers;
    private List<CraftPattern<K>> macros;

    private static final class Cycle<K> {
        final List<CraftPattern<K>> steps;
        final List<K> states;
        final long[] counts;
        K seed;
        int cursor;
        int last;
        CraftPattern<K> anchor;
        final List<CraftPattern<K>> batches = new ArrayList<>();

        Cycle(List<CraftPattern<K>> steps, List<K> states) {
            this.steps = steps;
            this.states = states;
            counts = new long[steps.size()];
            seed = states.getFirst();
        }
    }

    V3TokenCycles(CraftGraph<K> graph, V3StockSupport<K> support, CraftPlannerV3.Budget budget) {
        this.graph = graph;
        this.support = support;
        this.budget = budget;
    }

    boolean internalSeedRoute(CraftPattern<K> route) {
        var owner = owners.get(route.output());
        if (owner == null) return false;
        for (var input : route.inputs()) if (owners.get(input.key()) == owner) return true;
        return false;
    }

    Supply supplyProduct(K key, long need, Map<K, Long> stock, Map<K, Long> gross, Map<K, Long> next) {
        for (var cycle : cycles) {
            for (var step : cycle.steps) {
                if (!charge(step)) return Supply.FAILED;
                for (var side : step.byproducts()) {
                    if (side.key().equals(key))
                        return supply(key, need, originalAnchors.getOrDefault(step, step), stock, gross, next);
                }
            }
        }
        return Supply.SKIPPED;
    }

    Supply supply(K key, long need, CraftPattern<K> route, Map<K, Long> stock,
            Map<K, Long> gross, Map<K, Long> next) {
        if (owners.containsKey(key) || route.source() == null || route.byproducts().isEmpty()) return Supply.SKIPPED;
        if (!charge(route)) return Supply.FAILED;
        long before = stock.getOrDefault(key, graph.ordinaryStock(key));
        Cycle<K> cycle = null;
        int wanted = -1;
        for (var input : route.inputs()) {
            var known = owners.get(input.key());
            if (known == null) continue;
            for (int i = 0; i < known.steps.size(); i++) {
                if (!charge(known.steps.get(i))) return Supply.FAILED;
                if (sameExecution(route, known.steps.get(i))) {
                    cycle = known;
                    wanted = i;
                    break;
                }
            }
            if (cycle != null) break;
        }
        boolean fresh = cycle == null;
        if (fresh) {
            if (rejected.containsKey(route)) return Supply.SKIPPED;
            cycle = find(route);
            if (cycle == null) {
                rejected.put(route, Boolean.TRUE);
                return budget.refused ? Supply.FAILED : Supply.SKIPPED;
            }
            wanted = 0;
            for (K state : cycle.states) if (owners.containsKey(state)) return Supply.SKIPPED;
            cycles.add(cycle);
            for (K state : cycle.states) owners.put(state, cycle);
        }
        long batch = route.output().equals(key) ? route.outputAmount() : 0;
        for (var side : route.byproducts()) if (side.key().equals(key)) batch = side.amount();
        if (batch <= 0) return Supply.FAILED;
        long rounds = Sat.ceilDiv(need, batch);
        int end = (wanted + 1) % cycle.steps.size();
        int prefix = (wanted - cycle.cursor + cycle.steps.size()) % cycle.steps.size() + 1;
        for (int i = 0; i < cycle.steps.size(); i++) {
            var step = cycle.steps.get(i);
            if (!charge(step)) return Supply.FAILED;
            int distance = (i - cycle.cursor + cycle.steps.size()) % cycle.steps.size();
            long added = rounds - 1 + (distance < prefix ? 1 : 0);
            if (added == 0) continue;
            if ((cycle.counts[i] = Sat.add(cycle.counts[i], added)) >= Sat.SAT) return Supply.FAILED;
            for (var input : step.inputs()) {
                if (owners.get(input.key()) == cycle) continue;
                long units = Sat.mul(added, input.amount());
                if (units >= Sat.SAT || gross.merge(input.key(), units, Sat::add) >= Sat.SAT)
                    return Supply.FAILED;
                next.merge(input.key(), units, Sat::add);
            }
            for (var side : step.byproducts()) {
                long units = Sat.mul(added, side.amount());
                long available = stock.getOrDefault(side.key(), graph.ordinaryStock(side.key()));
                if (units >= Sat.SAT || available + units >= Sat.SAT) return Supply.FAILED;
                stock.put(side.key(), available + units);
            }
        }
        if (fresh) {
            if (gross.merge(cycle.seed, 1L, Sat::add) >= Sat.SAT) return Supply.FAILED;
            next.merge(cycle.seed, 1L, Sat::add);
        }
        // The caller already deducted this key's previous availability when computing need.
        stock.put(key, stock.get(key) - before - need);
        cycle.cursor = end;
        cycle.last = wanted;
        cycle.anchor = route;
        return Supply.ADDED;
    }

    /** Find exact unit transfers backwards. Internal state views never leave this class. */
    private Cycle<K> find(CraftPattern<K> product) {
        for (var side : product.byproducts()) {
            if (side.amount() != 1) continue;
            var first = stateAnchor(product, side.key());
            if (first == null) continue;
            for (var input : product.inputs()) {
                if (!budget.spend()) return null;
                if (input.amount() != 1 || input.key().equals(product.output())) continue;
                var returns = path(side.key(), input.key(), false);
                if (returns == null && !budget.refused) returns = path(side.key(), input.key(), true);
                if (returns == null) continue;
                var steps = new ArrayList<CraftPattern<K>>();
                var states = new ArrayList<K>();
                steps.add(first);
                states.add(input.key());
                K state = side.key();
                for (var step : returns) {
                    steps.add(step);
                    states.add(state);
                    state = step.output();
                }
                var shape = new Cycle<>(List.copyOf(steps), List.copyOf(states));
                if (valid(shape, product.output()) && seed(shape)) return shape;
            }
        }
        return null;
    }

    private boolean seed(Cycle<K> cycle) {
        for (int i = 0; i < cycle.states.size(); i++) {
            if (!budget.spend()) return false;
            if (graph.ordinaryStock(cycle.states.get(i)) > 0) {
                cycle.seed = cycle.states.get(i);
                cycle.cursor = i;
                return true;
            }
        }
        int best = Integer.MAX_VALUE;
        for (int i = 0; i < cycle.states.size(); i++) {
            K key = cycle.states.get(i);
            candidate: for (var route : graph.patternsFor(key)) {
                if (!charge(route)) return false;
                if (!ordinary(route)) continue;
                for (var input : route.inputs()) if (cycle.states.contains(input.key())) continue candidate;
                int depth = support.depth(route);
                if (depth >= best) continue;
                best = depth;
                cycle.seed = key;
                cycle.cursor = i;
            }
        }
        // The shallowest externally funded entry cannot itself require a deeper state
        // of this cycle. Unfunded recipes must never hide another manufacturable seed.
        return best != Integer.MAX_VALUE;
    }

    private CraftPattern<K> stateAnchor(CraftPattern<K> product, K state) {
        var choices = graph.patternsFor(state);
        if (choices.size() <= MAX_ROUTES) {
            for (var candidate : choices) {
                if (!charge(candidate)) return null;
                if (candidate.outputAmount() == 1 && ordinary(candidate) && sameExecution(product, candidate))
                    return candidate;
            }
        }
        if (product.output().equals(state)) return product.outputAmount() == 1 ? product : null;
        var sides = new ArrayList<CraftOutput<K>>();
        sides.add(CraftOutput.of(product.output(), product.outputAmount()));
        boolean found = false;
        for (var side : product.byproducts()) {
            if (side.key().equals(state)) {
                if (found || side.amount() != 1) return null;
                found = true;
            } else sides.add(side);
        }
        if (!found) return null;
        var view = CraftPattern.weighted(state, 1, product.inputs(), sides, product.source(), product.executionCost());
        originalAnchors.put(view, product);
        return view;
    }

    private boolean indexStateProducers() {
        if (stateProducers != null) return true;
        var index = new HashMap<K, List<CraftPattern<K>>>();
        var crowded = new HashSet<K>();
        for (var routes : support.candidateRoutes()) {
            for (var route : routes) {
                if (!charge(route)) return false;
                if (route.source() == null || !ordinary(route)) continue;
                if (route.outputAmount() == 1 && !index(index, crowded, route.output(), route)) return false;
                for (var side : route.byproducts())
                    if (side.amount() == 1 && !index(index, crowded, side.key(), route)) return false;
            }
        }
        stateProducers = index;
        return true;
    }

    private boolean index(Map<K, List<CraftPattern<K>>> index, HashSet<K> crowded, K key, CraftPattern<K> route) {
        if (crowded.contains(key)) return true;
        var choices = index.computeIfAbsent(key, ignored -> new ArrayList<>());
        for (var previous : choices) {
            if (!charge(previous)) return false;
            if (sameExecution(previous, route)) return true;
        }
        if (choices.size() == MAX_ROUTES) {
            index.remove(key);
            crowded.add(key);
        } else choices.add(route);
        return true;
    }

    private List<CraftPattern<K>> path(K from, K seed, boolean secondary) {
        if (from.equals(seed)) return List.of();
        if (secondary && !indexStateProducers()) return null;
        var next = new HashMap<K, CraftPattern<K>>();
        var queue = new ArrayDeque<K>();
        queue.add(seed);
        while (!queue.isEmpty()) {
            K to = queue.removeFirst();
            var choices = secondary ? stateProducers.getOrDefault(to, List.of()) : graph.patternsFor(to);
            if (choices.size() > MAX_ROUTES) continue;
            for (var original : choices) {
                if (!charge(original)) return null;
                if (!ordinary(original) || original.source() == null) continue;
                var p = secondary ? stateAnchor(original, to) : original.outputAmount() == 1 ? original : null;
                if (p == null) {
                    if (budget.refused) return null;
                    continue;
                }
                for (var slot : p.inputs()) {
                    if (slot.amount() != 1 || slot.key().equals(seed) || next.containsKey(slot.key())) continue;
                    next.put(slot.key(), p);
                    if (slot.key().equals(from)) {
                        var chain = new ArrayList<CraftPattern<K>>();
                        for (K k = from; !k.equals(seed); k = next.get(k).output()) chain.add(next.get(k));
                        return chain;
                    }
                    if (next.size() >= MAX_STATES) return null;
                    queue.addLast(slot.key());
                }
            }
        }
        return null;
    }

    private boolean valid(Cycle<K> cycle, K product) {
        var states = new HashSet<>(cycle.states);
        if (states.size() != cycle.states.size() || states.contains(product)) return false;
        var products = new HashSet<K>();
        var feeds = new HashSet<K>();
        for (int i = 0; i < cycle.steps.size(); i++) {
            var step = cycle.steps.get(i);
            if (!charge(step) || !ordinary(step)) return false;
            if (!step.output().equals(cycle.states.get((i + 1) % cycle.states.size()))) return false;
            int stateInputs = 0;
            for (var input : step.inputs()) {
                if (!states.contains(input.key())) feeds.add(input.key());
                else if (!input.key().equals(cycle.states.get(i)) || input.amount() != 1) return false;
                else stateInputs++;
            }
            if (stateInputs != 1) return false;
            for (var side : step.byproducts())
                if (states.contains(side.key()) || !products.add(side.key())) return false;
        }
        return products.contains(product) && feeds.stream().noneMatch(products::contains);
    }

    @SuppressWarnings("deprecation")
    private boolean ordinary(CraftPattern<K> p) {
        return p.executionCost() > 0 && exactMaterials(p);
    }

    @SuppressWarnings("deprecation")
    private boolean exactMaterials(CraftPattern<K> p) {
        if (p.hasStatefulInputs() || !p.executionSlots().isEmpty()
                || !CraftPlannerV3.bounded(p.exactOutputAmount(), p.outputAmount())) return false;
        for (var input : p.inputs()) if (!CraftPlannerV3.bounded(input.exactAmount(), input.amount())) return false;
        for (var side : p.byproducts()) if (!CraftPlannerV3.bounded(side.exactAmount(), side.amount())) return false;
        return true;
    }

    private boolean charge(CraftPattern<K> p) {
        PlanningCancellation.check();
        long work = 1L + p.inputs().size() + p.byproducts().size();
        if (work <= Integer.MAX_VALUE) return budget.spend((int) work);
        budget.refused = true;
        return false;
    }

    static <K> boolean sameExecution(CraftPattern<K> a, CraftPattern<K> b) {
        if (a == b) return true;
        if (a.source() == null || a.source() != b.source() || a.executionCost() != b.executionCost()
                || !a.inputs().equals(b.inputs())) return false;
        var outputs = new HashMap<K, Long>();
        outputs.put(a.output(), a.outputAmount());
        for (var side : a.byproducts()) if (outputs.put(side.key(), side.amount()) != null) return false;
        if (!Long.valueOf(b.outputAmount()).equals(outputs.remove(b.output()))) return false;
        for (var side : b.byproducts()) if (!Long.valueOf(side.amount()).equals(outputs.remove(side.key()))) return false;
        return outputs.isEmpty();
    }

    boolean consumesState(CraftPattern<K> pattern) {
        for (var input : pattern.inputs()) if (owners.containsKey(input.key())) return true;
        return false;
    }

    List<List<CraftPattern<K>>> quotas() {
        return cycles.stream().map(cycle -> List.copyOf(cycle.batches)).toList();
    }

    /** The same fixed walk can expose any of its external products, at most once in total. */
    List<CraftPattern<K>> macros() {
        if (macros != null) return macros;
        var result = new ArrayList<CraftPattern<K>>();
        for (var cycle : cycles) {
            if (!walk(cycle)) return null;
            var feed = new LinkedHashMap<K, Long>();
            var made = new LinkedHashMap<K, Long>();
            feed.put(cycle.seed, 1L);
            for (int i = 0; i < cycle.steps.size(); i++) {
                var step = cycle.steps.get(i);
                if (!charge(step)) return null;
                long times = cycle.counts[i];
                if (times == 0) continue;
                for (var input : step.inputs()) if (owners.get(input.key()) != cycle)
                    feed.merge(input.key(), Sat.mul(times, input.amount()), Sat::add);
                for (var side : step.byproducts()) made.merge(side.key(), Sat.mul(times, side.amount()), Sat::add);
            }
            if (feed.values().stream().anyMatch(n -> n >= Sat.SAT)
                    || made.values().stream().anyMatch(n -> n >= Sat.SAT)) return null;
            var inputs = new ArrayList<CraftInput<K>>();
            feed.forEach((key, units) -> inputs.add(CraftInput.of(key, units)));
            for (var primary : made.entrySet()) {
                if (!budget.spend(1 + made.size() + feed.size())) return null;
                var sides = new ArrayList<CraftOutput<K>>();
                made.forEach((key, units) -> {
                    if (!key.equals(primary.getKey())) sides.add(CraftOutput.of(key, units));
                });
                var batch = new CraftPattern<>(primary.getKey(), primary.getValue(), inputs, sides, null);
                cycle.batches.add(batch);
                result.add(batch);
            }
        }
        macros = List.copyOf(result);
        return macros;
    }

    /** Counts must describe a single contiguous walk starting with the one declared seed. */
    private boolean walk(Cycle<K> cycle) {
        int size = cycle.states.size();
        int start = cycle.states.indexOf(cycle.seed);
        if (start < 0 || cycle.anchor == null || cycle.last < 0 || cycle.last >= size
                || !sameExecution(cycle.anchor, cycle.steps.get(cycle.last))) return false;
        long low = Long.MAX_VALUE;
        for (long count : cycle.counts) {
            if (count < 0 || count >= Sat.SAT) return false;
            low = Math.min(low, count);
        }
        int prefix = 0;
        while (prefix < size && cycle.counts[(start + prefix) % size] == low + 1) prefix++;
        for (int i = prefix; i < size; i++) if (cycle.counts[(start + i) % size] != low) return false;
        return (low > 0 || prefix > 0) && cycle.cursor == (start + prefix) % size
                && cycle.last == (cycle.cursor + size - 1) % size;
    }

    /**
     * The contracted material DAG is an all-enabled-orders certificate. At a stall consider
     * its earliest unfinished node. Every external supplier has finished, so conservation leaves
     * enough feed for this node's remaining withdrawals, regardless of other consumers' order.
     * Within a selected macro each state has one incoming and one outgoing transition. A single
     * contiguous walk cannot stall before its final transition while its token and remaining feed
     * are available. No other selected recipe consumes a state, and cycles have disjoint states.
     * Thus expanding a macro preserves the certificate. Its returned state is deliberately absent
     * from the contracted outputs, so it can never fund an external consumer or another seed.
     */
    CraftPlan<K> expand(CraftPlan<K> plan, K target, long amount) {
        if (plan == null || cycles.isEmpty()) return plan;
        var counts = new IdentityHashMap<>(plan.firings());
        for (var cycle : cycles) {
            boolean selected = false;
            for (var batch : cycle.batches) {
                var count = counts.remove(batch);
                if (count == null) continue;
                if (selected || count != 1L) return null;
                selected = true;
            }
            if (!selected) continue;
            if (!walk(cycle)) return null;
            for (K state : cycle.states)
                if (plan.grossDemand().getOrDefault(state, 0L) != (state.equals(cycle.seed) ? 1L : 0L)) return null;
            for (int i = 0; i < cycle.steps.size(); i++) {
                long times = cycle.counts[i] - (i == cycle.last ? 1 : 0);
                var step = cycle.steps.get(i);
                if (times > 0) counts.merge(originalAnchors.getOrDefault(step, step), times, Sat::add);
            }
            counts.merge(cycle.anchor, 1L, Sat::add);
        }
        var gross = new HashMap<K, Long>();
        var primary = new HashMap<K, Long>();
        var produced = new HashMap<K, Long>();
        var producers = new HashMap<K, List<CraftPattern<K>>>();
        gross.put(target, amount);
        for (var entry : counts.entrySet()) {
            var p = entry.getKey();
            long n = entry.getValue();
            if (!charge(p) || n <= 0 || n >= Sat.SAT || !exactMaterials(p) || !registered(p)) return null;
            for (var input : p.inputs())
                if (gross.merge(input.key(), Sat.mul(n, input.amount()), Sat::add) >= Sat.SAT) return null;
            if (produced.merge(p.output(), Sat.mul(n, p.outputAmount()), Sat::add) >= Sat.SAT) return null;
            for (var side : p.byproducts())
                if (produced.merge(side.key(), Sat.mul(n, side.amount()), Sat::add) >= Sat.SAT) return null;
            long minimum = Sat.add(Sat.mul(n - 1, p.outputAmount()), 1);
            if (primary.merge(p.output(), minimum, Sat::add) >= Sat.SAT) return null;
            producers.computeIfAbsent(p.output(), ignored -> new ArrayList<>()).add(p);
        }
        for (var entry : plan.usedStock().entrySet())
            if (entry.getValue() < 0 || entry.getValue() > graph.ordinaryStock(entry.getKey())) return null;
        for (var entry : gross.entrySet())
            if (entry.getValue() - produced.getOrDefault(entry.getKey(), 0L)
                    > plan.usedStock().getOrDefault(entry.getKey(), 0L)) return null;
        for (var entry : primary.entrySet()) if (entry.getValue() > gross.getOrDefault(entry.getKey(), 0L)) return null;
        var queue = new ArrayDeque<K>();
        var seen = new HashSet<K>();
        queue.add(target);
        seen.add(target);
        int visited = 0;
        while (!queue.isEmpty()) {
            K key = queue.removeFirst();
            for (var p : producers.getOrDefault(key, List.of())) {
                if (!charge(p)) return null;
                visited++;
                for (var input : p.inputs()) if (seen.add(input.key())) queue.addLast(input.key());
            }
        }
        if (visited != counts.size()) return null;
        return new CraftPlan<>(true, plan.feasible(), Map.copyOf(counts), plan.usedStock(), Map.of(), plan.missing(),
                Map.copyOf(gross), gross.size(), false);
    }

    private boolean registered(CraftPattern<K> pattern) {
        for (var route : graph.patternsFor(pattern.output())) {
            if (!budget.spend()) return false;
            if (route == pattern) return true;
        }
        return false;
    }
}
