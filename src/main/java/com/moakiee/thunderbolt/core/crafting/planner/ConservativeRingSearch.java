package com.moakiee.thunderbolt.core.crafting.planner;

import com.moakiee.thunderbolt.core.crafting.planner.feedback.UnorderedByproductSafety;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntPredicate;

/** Searches disjoint, stock-backed token rings feeding one assembly recipe. */
final class ConservativeRingSearch {
    static final int MAX_GRAPH_WORK = 32_768;
    private static final int MAX_COMPONENTS = 64;
    private static final int MAX_STATES = 128;
    private static final int MAX_INPUTS = 8;
    private static final int MAX_CHOICES = 4_096;

    private ConservativeRingSearch() {}

    record SearchResult<K>(CraftPlan<K> plan, boolean optimal) {}

    /** A small shape check on original routes. The complete check follows only candidate rings. */
    static <K> CraftPattern<K> candidateAssembly(CraftGraph<K> graph, PrimaryInputIndex<K> index,
            K target, long amount) {
        return candidateAssembly(graph, index, target, amount, false);
    }

    static <K> CraftPattern<K> candidateAssembly(CraftGraph<K> graph, PrimaryInputIndex<K> index,
            K target, long amount, boolean mixed) {
        if (!graph.hasByproducts() || amount <= 0 || amount >= Sat.SAT) return null;
        var routes = graph.patternsFor(target);
        if (routes.size() != 1) return null;
        var assembly = routes.get(0);
        var inputs = assembly.inputs();
        if (assembly.hasStatefulInputs() || !assembly.byproducts().isEmpty()
                || assembly.executionCost() == 0 || inputs.isEmpty() || inputs.size() > MAX_COMPONENTS)
            return null;
        if (graph.stock(target) >= amount || index != null && index.hasStatefulInputs) return null;
        // A mixed bill can begin with an ordinary component. Require a
        // complete ring before allocating the per-component search tables.
        for (var input : inputs) {
            var routesForInput = tokenRoutes(graph.patternsFor(input.key()), mixed);
            if (walkRing(graph, index, routesForInput, null) != null) return assembly;
            if (!mixed) break;
        }
        return null;
    }

    static <K> CraftPlan<K> tryPlan(CraftGraph<K> graph, PrimaryInputIndex<K> index,
            CraftPattern<K> assembly, long amount, IntPredicate work) {
        var result = tryPlanWithCertificate(graph, index, assembly, amount, work);
        return result == null ? null : result.plan();
    }

    static <K> SearchResult<K> tryPlanWithCertificate(CraftGraph<K> graph, PrimaryInputIndex<K> index,
            CraftPattern<K> assembly, long amount, IntPredicate work) {
        return tryPlanWithCertificate(graph, index, assembly, amount, work, false);
    }

    static <K> SearchResult<K> tryPlanWithCertificate(CraftGraph<K> graph, PrimaryInputIndex<K> index,
            CraftPattern<K> assembly, long amount, IntPredicate work, boolean mixed) {
        try {
            return search(graph, index, assembly, amount, work, mixed);
        } catch (ArithmeticException outOfRange) {
            return null;
        }
    }

    private static <K> SearchResult<K> search(CraftGraph<K> graph, PrimaryInputIndex<K> index,
            CraftPattern<K> assembly, long amount, IntPredicate work, boolean mixed) {
        long targetStock = graph.stock(assembly.output());
        long batches = Sat.ceilDiv(amount - targetStock, exact(assembly.exactOutputAmount()));
        var used = new HashMap<K, Long>();
        if (targetStock > 0) used.put(assembly.output(), targetStock);
        var states = new HashSet<K>();
        var rings = discoverRings(graph, index, assembly, batches, used, states, work, mixed);
        if (rings == null) return null;
        var search = new Allocation<>(graph, rings, used, work);
        if (!search.solve()) return null;
        if (rings.stream().anyMatch(Ring::seedAtStart)) {
            var tail = search.expand(assembly, batches, amount, new HashMap<>(used), states);
            if (tail != null) {
                return new SearchResult<>(tail, isTailGloballyOptimal(graph, assembly, batches, amount, search));
            }
        }
        var plan = search.expand(assembly, batches, amount, used, null);
        return plan == null ? null : new SearchResult<>(plan, false);
    }

    private static <K> List<Ring<K>> discoverRings(CraftGraph<K> graph, PrimaryInputIndex<K> index,
            CraftPattern<K> assembly, long batches, Map<K, Long> used, Set<K> states, IntPredicate work, boolean mixed) {
        var components = new HashSet<K>();
        var rings = new ArrayList<Ring<K>>();
        for (var input : assembly.inputs()) {
            K component = input.key();
            if (component.equals(assembly.output()) || !components.add(component)) return null;
            long demand = Math.multiplyExact(batches, exact(input.exactAmount()));
            long fromStock = Math.min(graph.stock(component), demand);
            if (fromStock > 0) used.put(component, fromStock);
            if (fromStock == demand) continue;
            var ring = discoverRing(graph, index, component, demand - fromStock, states, work, mixed);
            if (ring == null) return null;
            rings.add(ring);
        }
        if (states.isEmpty() || states.contains(assembly.output())) return null;
        for (K component : components) if (states.contains(component)) return null;
        return rings;
    }

    private static <K> Ring<K> discoverRing(CraftGraph<K> graph, PrimaryInputIndex<K> index, K component,
            long needed, Set<K> states, IntPredicate work, boolean mixed) {
        var routes = graph.patternsFor(component);
        var backwards = new ArrayList<CraftPattern<K>>();
        var products = tokenRoutes(routes, mixed);
        K start = walkRing(graph, index, products, backwards);
        java.util.Collections.reverse(backwards);
        var steps = backwards;
        K seed = start == null ? null : stockedSeed(graph, start, steps);
        if (seed == null) return mixed ? directComponent(graph, index, routes, needed, work) : null;
        if (!registerStates(start, backwards, states) || !work.test(steps.size() + 1)) return null;
        var first = round(products.get(0), start, seed, steps);
        Round<K> second = null;
        if (products.size() == 2) {
            second = round(products.get(products.size() - 1), start, seed, steps);
        } else if (routes.size() == 2) {
            var other = routes.get(0) == products.get(0) ? routes.get(routes.size() - 1) : routes.get(0);
            if (direct(graph, index, other)) {
                if (!work.test(1 + other.inputs().size())) return null;
                second = round(other, null, null, List.of());
            }
        }
        return ordered(steps, seed, needed, first, second);
    }

    // Remove a possible direct sibling only for token topology discovery.
    // Its raw bill still competes with every selected route in Allocation.
    private static <K> List<CraftPattern<K>> tokenRoutes(List<CraftPattern<K>> routes, boolean mixed) {
        if (!mixed || routes.size() != 2) return routes;
        var first = routes.get(0);
        var second = routes.get(routes.size() - 1);
        if (first.byproducts().isEmpty() == second.byproducts().isEmpty()) return routes;
        return List.of(first.byproducts().isEmpty() ? second : first);
    }

    private static <K> boolean direct(CraftGraph<K> graph, PrimaryInputIndex<K> index, CraftPattern<K> route) {
        if (!route.byproducts().isEmpty() || route.executionCost() <= 0 || !route.isOrdinaryBounded()
                || route.inputs().isEmpty() || route.inputs().size() > MAX_INPUTS) return false;
        for (var input : route.inputs()) if (hasProducer(graph, index, input.key())) return false;
        return true;
    }

    // A direct batch has no token or return path. Its raw withdrawals compete
    // in exactly the same allocation as the productive steps of all rings.
    private static <K> Ring<K> directComponent(CraftGraph<K> graph, PrimaryInputIndex<K> index,
            List<CraftPattern<K>> routes, long needed, IntPredicate work) {
        if (routes.isEmpty() || routes.size() > 2) return null;
        Round<K> first = null, second = null;
        for (var route : routes) {
            if (!direct(graph, index, route)) continue;
            if (!work.test(1 + route.inputs().size())) return null;
            var batch = round(route, null, null, List.of());
            if (first == null) first = batch;
            else second = batch;
        }
        return first == null ? null : ordered(List.of(), null, needed, first, second);
    }

    private static <K> Ring<K> ordered(List<CraftPattern<K>> steps, K seed, long needed, Round<K> first, Round<K> second) {
        if (second != null && second.precedes(first)) {
            return new Ring<>(steps, seed, needed, second, first, minimumInputs(second, first, needed));
        }
        return new Ring<>(steps, seed, needed, first, second, minimumInputs(first, second, needed));
    }

    private static <K> K walkRing(CraftGraph<K> graph, PrimaryInputIndex<K> index,
            List<CraftPattern<K>> routes, List<CraftPattern<K>> backwards) {
        if (routes.isEmpty() || routes.size() > 2) return null;
        var first = routes.get(0);
        K start = productiveInput(graph, index, first);
        if (start == null) return null;
        K successor = first.byproducts().get(0).key();
        if (successor.equals(start) || successor.equals(first.output())) return null;
        if (routes.size() == 2) {
            var second = routes.get(routes.size() - 1);
            if (!start.equals(productiveInput(graph, index, second))
                    || !successor.equals(second.byproducts().get(0).key())) return null;
        }
        K current = start;
        K previous = null;
        for (int length = 1; length < MAX_STATES; length++) {
            PlanningCancellation.check();
            var step = returnStep(graph.patternsFor(current), previous);
            if (step == null) return null;
            if (backwards != null) backwards.add(step);
            K predecessor = step.inputs().get(0).key();
            if (predecessor.equals(start)) return null;
            if (predecessor.equals(successor)) {
                return matchesSuccessorRoutes(graph.patternsFor(successor), current, routes) ? start : null;
            }
            previous = current;
            current = predecessor;
        }
        return null;
    }

    private static boolean productiveShape(CraftPattern<?> route) {
        return !route.hasStatefulInputs() && route.executionCost() > 0
                && route.inputs().size() >= 2 && route.inputs().size() <= MAX_INPUTS
                && route.byproducts().size() == 1 && unit(route.byproducts().get(0).exactAmount());
    }

    private static <K> K productiveInput(CraftGraph<K> graph, PrimaryInputIndex<K> index, CraftPattern<K> route) {
        if (!productiveShape(route) || route.exactOutputAmount().bitLength() > 61) return null;
        K state = null;
        long raw = 0;
        K successor = route.byproducts().get(0).key();
        var inputs = route.inputs();
        for (int i = 0; i < inputs.size(); i++) {
            var input = inputs.get(i);
            if (input.exactAmount().bitLength() > 61 || successor.equals(input.key())) return null;
            if (hasProducer(graph, index, input.key())) {
                if (state != null || !unit(input.exactAmount())) return null;
                state = input.key();
            } else {
                raw = Sat.add(raw, input.exactAmount().longValue());
            }
        }
        return raw >= route.outputAmount() ? state : null;
    }

    private static <K> boolean hasProducer(CraftGraph<K> graph, PrimaryInputIndex<K> index, K key) {
        if (index == null) return !graph.patternsFor(key).isEmpty();
        int id = index.keyId(key);
        return id >= 0 && index.patternStarts[id] != index.patternStarts[id + 1];
    }

    private static <K> CraftPattern<K> returnStep(List<CraftPattern<K>> routes, K previous) {
        if (routes.size() > 2) return null;
        CraftPattern<K> step = null;
        for (int i = 0; i < routes.size(); i++) {
            var route = routes.get(i);
            if (!pureStep(route)) return null;
            if (route.inputs().get(0).key().equals(previous)) continue;
            if (step != null) return null;
            step = route;
        }
        return step;
    }

    private static <K> boolean matchesSuccessorRoutes(List<CraftPattern<K>> routes, K previous,
            List<CraftPattern<K>> products) {
        if (routes.size() > products.size() + 1) return false;
        for (int i = 0; i < routes.size(); i++) {
            var route = routes.get(i);
            if (pureStep(route) && route.inputs().get(0).key().equals(previous)) continue;
            if (!isProductProjection(route, products)) return false;
        }
        return true;
    }

    private static <K> boolean isProductProjection(CraftPattern<K> route, List<CraftPattern<K>> products) {
        if (!unit(route.exactOutputAmount()) || route.byproducts().size() != 1) return false;
        var component = route.byproducts().get(0);
        for (int i = 0; i < products.size(); i++) {
            var product = products.get(i);
            if (product.source() == route.source() && product.executionCost() == route.executionCost()
                    && product.output().equals(component.key()) && product.exactOutputAmount().equals(component.exactAmount())
                    && product.inputs().equals(route.inputs())) return true;
        }
        return false;
    }

    private static boolean pureStep(CraftPattern<?> route) {
        return !route.hasStatefulInputs() && route.executionCost() > 0 && route.byproducts().isEmpty()
                && route.inputs().size() == 1 && unit(route.inputs().get(0).exactAmount())
                && unit(route.exactOutputAmount());
    }

    private static boolean unit(BigInteger amount) {
        return BigInteger.ONE.equals(amount);
    }

    private static long exact(BigInteger amount) {
        long value = amount.longValueExact();
        if (value >= Sat.SAT) throw new ArithmeticException("ring amount exceeds planner range");
        return value;
    }

    private static <K> boolean registerStates(K start, List<CraftPattern<K>> path, Set<K> states) {
        if (!states.add(start)) return false;
        for (var step : path) if (!states.add(step.inputs().get(0).key())) return false;
        return true;
    }

    private static <K> K stockedSeed(CraftGraph<K> graph, K start, List<CraftPattern<K>> path) {
        if (graph.stock(start) > 0) return start;
        for (var step : path) {
            K state = step.inputs().get(0).key();
            if (graph.stock(state) > 0) return state;
        }
        return null;
    }

    private static <K> Round<K> round(CraftPattern<K> product, K start, K seed, List<CraftPattern<K>> path) {
        var required = new HashMap<K, Long>();
        var delta = new HashMap<K, Long>();
        // The pure return path can start at the stocked state, wrapping at the productive step.
        // Its steps only move the token, so the first raw debit and sole net change are at production.
        if (seed != null) required.put(seed, 1L);
        for (var input : product.inputs()) {
            if (input.key().equals(start)) continue;
            required.merge(input.key(), exact(input.exactAmount()), Math::addExact);
        }
        required.forEach((key, count) -> { if (!key.equals(seed)) delta.put(key, -count); });
        delta.put(product.output(), exact(product.exactOutputAmount()));
        long cost = product.executionCost();
        for (var step : path) cost += step.executionCost();
        return new Round<>(product, Map.copyOf(required), Map.copyOf(delta), cost);
    }

    record Round<K>(CraftPattern<K> product, Map<K, Long> required, Map<K, Long> delta, long cost) {
        long requiredFor(K key, long rounds) {
            if (rounds == 0) return 0;
            long loss = Math.max(0L, -delta.getOrDefault(key, 0L));
            return Math.addExact(required.getOrDefault(key, 0L), Math.multiplyExact(rounds - 1, loss));
        }

        boolean precedes(Round<K> other) {
            int cmp = BigInteger.valueOf(cost).multiply(other.product.exactOutputAmount()).compareTo(
                    BigInteger.valueOf(other.cost).multiply(product.exactOutputAmount()));
            return cmp < 0 || cmp == 0 && product.outputAmount() > other.product.outputAmount();
        }

        BigInteger rawPerRound() {
            BigInteger total = BigInteger.ZERO;
            for (long value : delta.values()) {
                if (value < 0) total = total.add(BigInteger.valueOf(-value));
            }
            return total;
        }
    }

    /** The productive variant followed by the ordered return path defines a cycle starting at the seed. */
    private record Ring<K>(List<CraftPattern<K>> steps, K seed, long needed, Round<K> first, Round<K> second,
            Map<K, Long> minimumInputs) {
        boolean seedAtStart() {
            return !steps.isEmpty() && seed.equals(steps.get(steps.size() - 1).output());
        }
    }

    private static <K> Map<K, Long> minimumInputs(Round<K> first, Round<K> second, long needed) {
        var floor = new HashMap<K, Long>();
        for (var entry : first.delta.entrySet()) {
            if (entry.getValue() >= 0) continue;
            K key = entry.getKey();
            var numerator = BigInteger.valueOf(-entry.getValue());
            var denominator = first.product.exactOutputAmount();
            if (second != null) {
                var alternate = BigInteger.valueOf(-second.delta.getOrDefault(key, 0L));
                var units = second.product.exactOutputAmount();
                if (alternate.multiply(denominator).compareTo(numerator.multiply(units)) < 0) {
                    numerator = alternate;
                    denominator = units;
                }
            }
            long minimum = exact(numerator.multiply(BigInteger.valueOf(needed))
                    .add(denominator.subtract(BigInteger.ONE)).divide(denominator));
            if (minimum > 0) floor.put(key, minimum);
        }
        return floor;
    }

    private static final class Allocation<K> {
        final CraftGraph<K> graph;
        final List<Ring<K>> rings;
        final IntPredicate work;
        final Map<K, Long> available = new HashMap<>();
        final Map<K, Long> futureMinimum = new HashMap<>();
        final long[] firstCounts;
        final long[] secondCounts;
        int choices = MAX_CHOICES;

        Allocation(CraftGraph<K> graph, List<Ring<K>> rings, Map<K, Long> reserved, IntPredicate work) {
            this.graph = graph;
            this.rings = rings;
            this.work = work;
            firstCounts = new long[rings.size()];
            secondCounts = new long[rings.size()];
            for (var ring : rings) {
                addRawStock(ring.first);
                if (ring.second != null) addRawStock(ring.second);
                ring.minimumInputs.forEach((key, n) -> futureMinimum.merge(key, n, Math::addExact));
            }
            // Assembly leaves can be shared with both direct and token batches.
            reserved.forEach((key, n) -> available.computeIfPresent(key, (k, stock) -> stock - n));
        }

        private void addRawStock(Round<K> round) {
            round.delta.forEach((key, n) -> { if (n < 0) available.putIfAbsent(key, graph.stock(key)); });
        }

        boolean solve() {
            for (var entry : futureMinimum.entrySet()) {
                if (entry.getValue() > available.get(entry.getKey())) return false;
            }
            return allocate(0);
        }

        private boolean allocate(int i) {
            if (i == rings.size()) return true;
            var ring = rings.get(i);
            changeMinimum(ring, -1);
            long units = ring.first.product.outputAmount();
            long onlyFirst = Sat.ceilDiv(ring.needed, units);
            long lower = ring.second == null ? onlyFirst : 0;
            long upper = Math.min(onlyFirst, affordable(ring.first));
            if (ring.second == null) {
                if (upper >= lower && tryCandidate(i, ring, onlyFirst, onlyFirst, units)) return true;
            } else if (upper >= lower) {
                var interval = projectStock(ring, upper);
                if (!interval.nonempty()) {
                    changeMinimum(ring, 1);
                    return false;
                }
                lower = interval.low.longValueExact();
                upper = interval.high.longValueExact();
                long preferred = Math.max(lower, bestFirstCount(ring, upper));
                if (tryCandidate(i, ring, preferred, onlyFirst, units)) return true;
                for (long count = upper; count >= lower && choices > 0; count--) {
                    if (count != preferred && tryCandidate(i, ring, count, onlyFirst, units)) return true;
                }
            }
            changeMinimum(ring, 1);
            return false;
        }

        // With x and y batches producing u and v units, ux + vy >= demand.
        // Eliminate y from each ax + by <= stock. This is a necessary interval
        // only. Check the rounded second batch count against every debit below.
        private IntegerInterval projectStock(Ring<K> ring, long upper) {
            var range = new IntegerInterval(BigInteger.ZERO, BigInteger.valueOf(upper));
            var u = ring.first.product.exactOutputAmount();
            var v = ring.second.product.exactOutputAmount();
            for (var entry : ring.second.delta.entrySet()) {
                if (entry.getValue() >= 0) continue;
                K key = entry.getKey();
                long stock = available.get(key) - futureMinimum.getOrDefault(key, 0L);
                long a = -ring.first.delta.getOrDefault(key, 0L);
                long b = -entry.getValue();
                var slope = BigInteger.valueOf(a).multiply(v).subtract(BigInteger.valueOf(b).multiply(u));
                var room = BigInteger.valueOf(stock).multiply(v).subtract(weighted(b, ring.needed));
                if (!range.atMost(slope, room)) break;
            }
            return range;
        }

        private boolean tryCandidate(int i, Ring<K> ring, long count, long onlyFirst, long units) {
            if (choices <= 0) return false;
            PlanningCancellation.check();
            if (!work.test(1)) {
                choices = 0;
                return false;
            }
            choices--;
            long rest = count == onlyFirst ? 0 : ring.needed - count * units;
            long other = rest == 0 ? 0 : Sat.ceilDiv(rest, ring.second.product.outputAmount());
            return tryChoice(i, ring, count, other);
        }

        private void changeMinimum(Ring<K> ring, long sign) {
            for (var entry : ring.minimumInputs.entrySet()) {
                K key = entry.getKey();
                futureMinimum.put(key, futureMinimum.get(key) + sign * entry.getValue());
            }
        }

        private boolean tryChoice(int i, Ring<K> ring, long first, long second) {
            debit(ring.first, first, -1);
            if (second == 0 || second <= affordable(ring.second)) {
                debit(ring.second, second, -1);
                if (allocate(i + 1)) {
                    firstCounts[i] = first;
                    secondCounts[i] = second;
                    return true;
                }
                debit(ring.second, second, 1);
            }
            debit(ring.first, first, 1);
            return false;
        }

        private long affordable(Round<K> round) {
            long maximum = Long.MAX_VALUE;
            for (var entry : round.required.entrySet()) {
                K key = entry.getKey();
                long loss = -round.delta.getOrDefault(key, 0L);
                long stock = loss > 0 ? available.get(key) - futureMinimum.getOrDefault(key, 0L) : graph.stock(key);
                long start = entry.getValue();
                if (stock < start) return 0;
                if (loss > 0) maximum = Math.min(maximum, 1 + (stock - start) / loss);
            }
            return maximum;
        }

        private void debit(Round<K> round, long count, long sign) {
            if (count == 0) return;
            for (var entry : round.delta.entrySet()) {
                K key = entry.getKey();
                if (entry.getValue() < 0) available.put(key, available.get(key) + sign * round.requiredFor(key, count));
            }
        }

        CraftPlan<K> expand(CraftPattern<K> assembly, long batches, long amount,
                Map<K, Long> used, Set<K> tailStates) {
            var counts = new IdentityHashMap<CraftPattern<K>, Long>();
            counts.put(assembly, batches);
            BigInteger cost = weighted(assembly.executionCost(), batches);
            for (int i = 0; i < rings.size(); i++) {
                cost = cost.add(expandRing(i, counts, used, tailStates != null));
            }
            available.forEach((key, left) -> {
                long consumed = graph.stock(key) - left;
                if (consumed > 0) used.put(key, consumed);
            });
            if (!work.test(counts.size())) return null;
            // The cheapest split may use only the direct alternatives.
            // With no active token, use the ordinary DAG certificate.
            if (counts.keySet().stream().allMatch(p -> p.byproducts().isEmpty()))
                return MaterialDagReplay.tryPlan(graph, counts, assembly.output(), amount);
            var safe = tailStates == null
                    ? UnorderedByproductSafety.protectTokenRings(graph, counts, used, assembly, amount)
                    : UnorderedByproductSafety.protectTokenRingTails(graph, counts, used, assembly, amount, tailStates);
            return safe != null && safe.executionCount().equals(cost) ? safe : null;
        }

        private BigInteger expandRing(int i, Map<CraftPattern<K>, Long> counts, Map<K, Long> used,
                boolean allowTail) {
            var ring = rings.get(i);
            long first = firstCounts[i], second = secondCounts[i];
            BigInteger cost = expandProduct(ring.first, first, counts).add(expandProduct(ring.second, second, counts));
            if (ring.steps.isEmpty()) return cost;
            long tokenBatches = ring.first.product.byproducts().isEmpty() ? 0 : first;
            if (second > 0 && !ring.second.product.byproducts().isEmpty())
                tokenBatches = Math.addExact(tokenBatches, second);
            if (tokenBatches == 0) return cost;
            boolean tail = allowTail && ring.seedAtStart();
            long returns = tokenBatches - (tail ? 1L : 0L);
            long savedCost = 0L;
            for (var step : ring.steps) {
                if (returns > 0L) counts.put(step, returns);
                if (tail) savedCost += step.executionCost();
            }
            used.put(ring.seed, 1L);
            return cost.subtract(BigInteger.valueOf(savedCost));
        }

        private BigInteger expandProduct(Round<K> round, long count, Map<CraftPattern<K>, Long> counts) {
            if (count == 0) return BigInteger.ZERO;
            counts.put(round.product, count);
            return weighted(round.cost, count);
        }
    }

    private static BigInteger weighted(long unit, long count) {
        return BigInteger.valueOf(unit).multiply(BigInteger.valueOf(count));
    }

    private static <K> long bestFirstCount(Ring<K> ring, long maxFirst) {
        return bestFirstCount(ring, ring.needed, maxFirst);
    }

    private static <K> long bestFirstCount(Ring<K> ring, long needed, long maxFirst) {
        if (maxFirst <= 0 || ring.second == null) return Math.max(0L, maxFirst);
        long u1 = ring.first.product.outputAmount();
        long u2 = ring.second.product.outputAmount();
        long c1 = ring.first.cost;
        long c2 = ring.second.cost;
        BigInteger r1 = ring.first.rawPerRound();
        BigInteger r2 = ring.second.rawPerRound();
        long onlyFirst = Sat.ceilDiv(needed, u1);
        long bestX = -1;
        BigInteger bestCost = null;
        BigInteger bestRaw = null;
        long floor = needed / u1;
        long m2 = Math.min(maxFirst, floor);
        if (maxFirst >= onlyFirst) {
            bestX = onlyFirst;
            bestCost = weighted(c1, onlyFirst);
            bestRaw = r1.multiply(BigInteger.valueOf(onlyFirst));
        }
        if (m2 == 0) {
            long y0 = Sat.ceilDiv(needed, u2);
            BigInteger c0 = weighted(c2, y0);
            BigInteger raw0 = r2.multiply(BigInteger.valueOf(y0));
            return bestX < 0 || betterScore(c0, raw0, bestCost, bestRaw) ? 0L : bestX;
        }
        long rem = needed - m2 * u1;
        long kOpt = minHullK(
                BigInteger.valueOf(m2), BigInteger.valueOf(u1), BigInteger.valueOf(u2), BigInteger.valueOf(rem),
                BigInteger.valueOf(-c1), r1.negate(), BigInteger.valueOf(c2), r2).longValueExact();
        long candX = m2 - kOpt;
        long candY = Sat.ceilDiv(needed - candX * u1, u2);
        BigInteger candCost = weighted(c1, candX).add(weighted(c2, candY));
        BigInteger candRaw = r1.multiply(BigInteger.valueOf(candX)).add(r2.multiply(BigInteger.valueOf(candY)));
        return bestX < 0 || betterScore(candCost, candRaw, bestCost, bestRaw) ? candX : bestX;
    }

    private static BigInteger minHullK(
            BigInteger kLimit, BigInteger u1, BigInteger u2, BigInteger rem,
            BigInteger acK, BigInteger arK, BigInteger acY, BigInteger arY) {
        if (kLimit.signum() <= 0) return BigInteger.ZERO;
        BigInteger[] qr = u1.divideAndRemainder(u2);
        BigInteger q = qr[0], u1p = qr[1];
        BigInteger nacK = acK.add(q.multiply(acY));
        BigInteger narK = arK.add(q.multiply(arY));
        int cmpK = nacK.signum();
        if (cmpK > 0 || (cmpK == 0 && narK.signum() >= 0)) return BigInteger.ZERO;
        if (u1p.signum() == 0) return kLimit;
        BigInteger ypMin = ceilDivBig(rem, u2);
        BigInteger ypMax = ceilDivBig(rem.add(kLimit.multiply(u1p)), u2);
        if (ypMin.compareTo(ypMax) >= 0) return kLimit;
        BigInteger tMax = ypMax.subtract(BigInteger.ONE).subtract(ypMin);
        BigInteger rp = u2.multiply(ypMin).subtract(rem);
        BigInteger s = rp.add(tMax.multiply(u2)).divide(u1p).add(BigInteger.ONE);
        BigInteger r2 = s.multiply(u1p).subtract(rp).subtract(tMax.multiply(u2));
        BigInteger tpBest = minHullK(tMax, u2, u1p, r2, acY.negate(), arY.negate(), nacK.negate(), narK.negate());
        BigInteger tBest = tMax.subtract(tpBest);
        BigInteger kCand = rp.add(tBest.multiply(u2)).divide(u1p);
        BigInteger yCand = ceilDivBig(rem.add(kCand.multiply(u1)), u2);
        BigInteger yEnd = ceilDivBig(rem.add(kLimit.multiply(u1)), u2);
        BigInteger cCand = acK.multiply(kCand).add(acY.multiply(yCand));
        BigInteger rCand = arK.multiply(kCand).add(arY.multiply(yCand));
        BigInteger cEnd = acK.multiply(kLimit).add(acY.multiply(yEnd));
        BigInteger rEnd = arK.multiply(kLimit).add(arY.multiply(yEnd));
        return betterScore(cCand, rCand, cEnd, rEnd) ? kCand : kLimit;
    }

    private static BigInteger ceilDivBig(BigInteger numerator, BigInteger denominator) {
        if (numerator.signum() <= 0) return BigInteger.ZERO;
        return numerator.add(denominator).subtract(BigInteger.ONE).divide(denominator);
    }

    private static boolean betterScore(BigInteger costA, BigInteger rawA, BigInteger costB, BigInteger rawB) {
        int cmp = costA.compareTo(costB);
        return cmp < 0 || cmp == 0 && rawA.compareTo(rawB) < 0;
    }

    private static <K> boolean isTailGloballyOptimal(CraftGraph<K> graph, CraftPattern<K> assembly,
            long batches, long amount, Allocation<K> search) {
        if (!canCertifyAssembly(graph, assembly, batches, amount)) return false;
        int ringIdx = 0;
        for (var input : assembly.inputs()) {
            K component = input.key();
            long demand = Math.multiplyExact(batches, exact(input.exactAmount()));
            long fromStock = Math.min(graph.stock(component), demand);
            if (fromStock > 0 && search.available.containsKey(component)) return false;
            if (fromStock == demand) {
                if (!graph.patternsFor(component).isEmpty()) return false;
                continue;
            }
            if (ringIdx >= search.rings.size()) return false;
            var ring = search.rings.get(ringIdx);
            if (!ring.first.product.output().equals(component)) return false;
            if (!isRingGloballyOptimal(graph, ring, search.firstCounts[ringIdx],
                    search.secondCounts[ringIdx], fromStock)) {
                return false;
            }
            ringIdx++;
        }
        return ringIdx == search.rings.size() && hasClosedSupply(graph, assembly, search);
    }

    private static <K> boolean canCertifyAssembly(CraftGraph<K> graph, CraftPattern<K> assembly,
            long batches, long amount) {
        if (graph.hasTagConversions() || graph.hasHostFeedbackSeeds()
                || graph.patternsFor(assembly.output()).size() != 1) return false;
        long targetStock = graph.stock(assembly.output());
        BigInteger targetTotal = assembly.exactOutputAmount().multiply(BigInteger.valueOf(batches))
                .add(BigInteger.valueOf(targetStock));
        return targetStock == 0 || targetTotal.compareTo(BigInteger.valueOf(amount)) <= 0;
    }

    private static <K> boolean hasClosedSupply(CraftGraph<K> graph, CraftPattern<K> assembly, Allocation<K> search) {
        var protectedKeys = new HashSet<>(search.available.keySet());
        for (K raw : protectedKeys) if (!graph.patternsFor(raw).isEmpty()) return false;
        protectedKeys.add(assembly.output());
        for (var input : assembly.inputs()) protectedKeys.add(input.key());
        var sideProducers = java.util.Collections.newSetFromMap(new IdentityHashMap<CraftPattern<K>, Boolean>());
        for (var ring : search.rings) {
            collectRingSupply(graph, ring, protectedKeys, sideProducers);
        }
        return hasOnlyKnownSideProducers(graph, protectedKeys, sideProducers);
    }

    private static <K> void collectRingSupply(CraftGraph<K> graph, Ring<K> ring, Set<K> protectedKeys,
            Set<CraftPattern<K>> sideProducers) {
        sideProducers.add(ring.first.product);
        if (ring.second != null) sideProducers.add(ring.second.product);
        K successor = ring.first.product.byproducts().get(0).key();
        protectedKeys.add(successor);
        for (var step : ring.steps) protectedKeys.add(step.output());
        for (var route : graph.patternsFor(successor))
            if (isProductProjection(route, graph.patternsFor(ring.first.product.output()))) sideProducers.add(route);
    }

    private static <K> boolean hasOnlyKnownSideProducers(CraftGraph<K> graph, Set<K> keys,
            Set<CraftPattern<K>> sideProducers) {
        int remaining = MAX_GRAPH_WORK;
        for (var routes : graph.outputRoutes()) {
            for (var route : routes) {
                PlanningCancellation.check();
                remaining -= 1 + route.inputs().size() + route.byproducts().size();
                if (remaining < 0) return false;
                if (!sideProducers.contains(route))
                    for (var output : route.byproducts()) if (keys.contains(output.key())) return false;
                if (route.hasStatefulInputs()) {
                    for (var input : route.inputs()) {
                        if (input.remainder() != null && keys.contains(input.remainder())) return false;
                    }
                }
            }
        }
        return true;
    }

    private static <K> boolean isRingGloballyOptimal(CraftGraph<K> graph, Ring<K> ring,
            long firstCount, long secondCount, long fromStock) {
        // With one starting token, every production after the first pays for a return.
        // The closed-round minimizer still applies because the open tail removes one fixed return.
        if (!hasSingleTokenAndShortestReturn(graph, ring)) return false;
        long u1 = ring.first.product.outputAmount();
        long onlyFirst = Sat.ceilDiv(ring.needed, u1);
        BigInteger produced = BigInteger.valueOf(u1).multiply(BigInteger.valueOf(firstCount));
        if (ring.second == null) {
            if (firstCount != onlyFirst || secondCount != 0) return false;
            if (fromStock > 0 && !produced.equals(BigInteger.valueOf(ring.needed))) return false;
            return true;
        }
        return isTwoRouteMinimum(ring, firstCount, secondCount, fromStock, produced);
    }

    private static <K> boolean isTwoRouteMinimum(Ring<K> ring, long first, long second, long fromStock,
            BigInteger producedByFirst) {
        long u1 = ring.first.product.outputAmount();
        long u2 = ring.second.product.outputAmount();
        long onlyFirst = Sat.ceilDiv(ring.needed, u1);
        long optFirst = bestFirstCount(ring, ring.needed, onlyFirst);
        long optSecond = optFirst == onlyFirst ? 0L : Sat.ceilDiv(ring.needed - optFirst * u1, u2);
        BigInteger chosenCost = ringCost(ring, first, second);
        if (!chosenCost.equals(ringCost(ring, optFirst, optSecond))
                || !ringRaw(ring, first, second).equals(ringRaw(ring, optFirst, optSecond))) return false;
        if (fromStock == 0L) return true;
        BigInteger produced = producedByFirst.add(weighted(u2, second));
        return produced.equals(BigInteger.valueOf(ring.needed)) && costsMoreWithExtraOutput(ring, u1, u2, chosenCost);
    }

    private static BigInteger ringCost(Ring<?> ring, long first, long second) {
        return weighted(ring.first.cost, first).add(weighted(ring.second.cost, second));
    }

    private static BigInteger ringRaw(Ring<?> ring, long first, long second) {
        return ring.first.rawPerRound().multiply(BigInteger.valueOf(first))
                .add(ring.second.rawPerRound().multiply(BigInteger.valueOf(second)));
    }

    private static <K> boolean costsMoreWithExtraOutput(Ring<K> ring, long u1, long u2, BigInteger chosenCost) {
        long nextNeed = ring.needed + 1L;
        if (nextNeed >= Sat.SAT) return false;
        long onlyFirst = Sat.ceilDiv(nextNeed, u1);
        long first = bestFirstCount(ring, nextNeed, onlyFirst);
        long second = first == onlyFirst ? 0L : Sat.ceilDiv(nextNeed - first * u1, u2);
        return ringCost(ring, first, second).compareTo(chosenCost) > 0;
    }

    private static <K> boolean hasSingleTokenAndShortestReturn(CraftGraph<K> graph, Ring<K> ring) {
        if (!ring.seedAtStart() || graph.stock(ring.seed) != 1L) return false;
        // A direct alternative may avoid the return cost entirely.
        if (graph.patternsFor(ring.first.product.output()).size() != (ring.second == null ? 1 : 2)
                || ring.first.product.byproducts().isEmpty()
                || ring.second != null && ring.second.product.byproducts().isEmpty()) return false;
        int stepsCount = ring.steps.size();
        if (stepsCount == 0) return false;
        K successor = ring.first.product.byproducts().get(0).key();
        var stateIds = new HashMap<K, Integer>(stepsCount * 2);
        stateIds.put(successor, 0);
        long stepsCost = 0L;
        for (int i = 0; i < stepsCount; i++) {
            var step = ring.steps.get(i);
            stepsCost = Math.addExact(stepsCost, step.executionCost());
            stateIds.put(step.output(), i + 1);
        }
        if (stateIds.size() != stepsCount + 1) return false;

        for (K state : stateIds.keySet()) {
            if (!state.equals(ring.seed) && graph.stock(state) != 0L) return false;
        }

        var componentRoutes = graph.patternsFor(ring.first.product.output());
        int nodeCount = stepsCount + 1;
        var edgesFrom = new ArrayList<Integer>();
        var edgesTo = new ArrayList<Integer>();
        var edgesCost = new ArrayList<Long>();
        if (!collectStateSubgraphEdges(graph, stateIds, componentRoutes, edgesFrom, edgesTo, edgesCost)) {
            return false;
        }
        return shortestStatePath(nodeCount, edgesFrom, edgesTo, edgesCost) == stepsCost;
    }

    private static <K> boolean collectStateSubgraphEdges(CraftGraph<K> graph, Map<K, Integer> stateIds,
            List<CraftPattern<K>> componentRoutes, List<Integer> edgesFrom, List<Integer> edgesTo,
            List<Long> edgesCost) {
        for (var entry : stateIds.entrySet()) {
            int to = entry.getValue();
            for (var route : graph.patternsFor(entry.getKey())) {
                if (pureStep(route)) {
                    Integer from = stateIds.get(route.inputs().get(0).key());
                    if (from == null) return false;
                    edgesFrom.add(from);
                    edgesTo.add(to);
                    edgesCost.add((long) route.executionCost());
                } else if (to != 0 || !isProductProjection(route, componentRoutes)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static long shortestStatePath(int nodeCount, List<Integer> edgesFrom,
            List<Integer> edgesTo, List<Long> edgesCost) {
        long[] dist = new long[nodeCount];
        Arrays.fill(dist, Long.MAX_VALUE);
        dist[0] = 0L;
        for (int pass = 0; pass < nodeCount; pass++) {
            boolean changed = false;
            for (int e = 0; e < edgesFrom.size(); e++) {
                int u = edgesFrom.get(e);
                if (dist[u] == Long.MAX_VALUE) continue;
                int v = edgesTo.get(e);
                long nd = Sat.add(dist[u], edgesCost.get(e));
                if (nd < dist[v]) {
                    dist[v] = nd;
                    changed = true;
                }
            }
            if (!changed) break;
        }
        return dist[nodeCount - 1];
    }
}
