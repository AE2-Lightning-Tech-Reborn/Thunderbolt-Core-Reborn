package com.moakiee.thunderbolt.core.crafting.planner;

import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Budget;
import com.moakiee.thunderbolt.core.crafting.planner.V3BulkMix.JointResult;
import com.moakiee.thunderbolt.core.crafting.planner.flow.BoundedIntegerLinearSolver.WorkBudget;
import com.moakiee.thunderbolt.core.crafting.planner.flow.UnitMaterialFlow;

import java.math.BigInteger;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A unique unstocked assembly with no feedback has a fixed firing count. Split below it
 * only at raw materials. Every feasible plan restricts to a feasible plan in each part
 * when the entire raw inventory is available there. The sum of the local minima, counting
 * the assembly once, is a lower bound. Only original-graph replay can admit the union.
 */
final class V3JointComponents<K> {
    private static final int MAX_LOCAL_PATTERNS = 24;
    private static final int MAX_SHAPES = 32;

    private static final class Part<K> {
        final List<CraftInput<K>> inputs = new ArrayList<>();
        final Map<K, List<CraftPattern<K>>> routes = new LinkedHashMap<>();
        int patterns;
        boolean needed;
    }

    private final CraftGraph<K> graph;
    private final K target;
    private final CraftPattern<K> root;
    private final PrimaryInputIndex<K> index;
    private final long amount, batches;
    private final Budget budget;
    private final BitSet produced;
    private final Map<Integer, Part<K>> parts = new LinkedHashMap<>();
    private final Map<CraftPattern<K>, Long> counts = new IdentityHashMap<>();
    private final long[] rawUsed;
    private long[] outputBalance, primaryDemand, primaryMinimum;
    private final BitSet sideKeys = new BitSet();
    private int work;
    private CraftInput<K> omittedSide;
    private boolean provenInfeasible;

    record QuantityAttempt<K>(JointResult<K> result, boolean provenInfeasible) {}

    private V3JointComponents(CraftGraph<K> graph, K target, long amount, PrimaryInputIndex<K> index, Budget budget) {
        this.graph = graph;
        this.target = target;
        this.amount = amount;
        this.index = index;
        this.budget = budget;
        root = graph.patternsFor(target).getFirst();
        batches = Sat.ceilDiv(amount, root.outputAmount());
        produced = new BitSet(index.keys.size());
        rawUsed = new long[index.keys.size()];
        work = index.keys.size() + index.patternCount + index.inputCount;
    }

    @SuppressWarnings("deprecation")
    static <K> boolean admits(CraftGraph<K> graph, K target, PrimaryInputIndex<K> index) {
        if (index == null
                || (long) index.keys.size() + index.patternCount + index.inputCount > V3MaterialSearch.MAX_GRAPH_WORK
                || index.hasStatefulInputs || !graph.hasByproducts()
                || graph.hasHostFeedbackSeeds() || !graph.seedOnlyKeys().isEmpty()
                || !target.equals(index.keys.getFirst()) || graph.ordinaryStock(target) != 0) return false;
        var roots = graph.patternsFor(target);
        return roots.size() == 1 && roots.getFirst().inputs().size() >= 2
                && roots.getFirst().byproducts().isEmpty() && roots.getFirst().outputAmount() < Sat.SAT;
    }

    static <K> JointResult<K> solve(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, Budget budget) {
        if (amount <= 0 || amount >= Sat.SAT || budget.remaining() < V3BulkMix.MIN_ASSEMBLY_WORK) return null;
        if (!admits(graph, target, index)) return V3BulkMix.tryJointResult(graph, target, amount, index, budget);
        var run = new V3JointComponents<>(graph, target, amount, index, budget);
        if (!run.partition()) return V3BulkMix.tryJointResult(graph, target, amount, index, budget);
        var initial = run.choices();
        if (initial != null && initial.optimal()) return initial;
        // In a short slice reserve one whole search instead of starting several local ones.
        if (!run.parts.isEmpty() && (budget.remaining() < V3BulkMix.MIN_MODEL_WORK
                || budget.remaining() < 2 * V3BulkMix.MIN_MODEL_WORK && V3BulkMix.admitsJoint(index)))
            return prefer(initial, run.together());
        var separate = prefer(initial, run.combine());
        if (separate != null && separate.optimal()) return separate;
        return prefer(separate, run.together());
    }

    /** Find a replayed witness for a lower CRAFT_LESS probe without pricing every route. */
    static <K> JointResult<K> feasible(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, Budget budget) {
        if (amount <= 0 || amount >= Sat.SAT || budget.remaining() < V3BulkMix.MIN_ASSEMBLY_WORK) return null;
        if (!admits(graph, target, index)) return V3BulkMix.tryJointResult(graph, target, amount, index, budget);
        var run = new V3JointComponents<>(graph, target, amount, index, budget);
        if (!run.partition()) return V3BulkMix.tryJointResult(graph, target, amount, index, budget);
        return run.choices();
    }

    static <K> QuantityAttempt<K> quantityFeasibility(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, Budget budget) {
        if (amount <= 0 || amount >= Sat.SAT || budget.remaining() < V3BulkMix.MIN_ASSEMBLY_WORK)
            return new QuantityAttempt<>(null, false);
        if (!admits(graph, target, index)) return new QuantityAttempt<>(
                V3BulkMix.tryJointResult(graph, target, amount, index, budget), false);
        var run = new V3JointComponents<>(graph, target, amount, index, budget);
        if (!run.partition()) return new QuantityAttempt<>(null, false);
        var candidate = run.choices();
        if (candidate != null) return new QuantityAttempt<>(candidate, false);
        if (run.provenInfeasible) return new QuantityAttempt<>(null, true);
        candidate = run.combine();
        if (candidate == null) candidate = run.together();
        return new QuantityAttempt<>(candidate, false);
    }

    static <K> V3QuantitySearch.Batch<K> largest(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, Budget budget) {
        return largest(graph, target, amount, index, budget, null);
    }

    static <K> V3QuantitySearch.Batch<K> largest(CraftGraph<K> graph, K target, long amount,
            PrimaryInputIndex<K> index, Budget budget, V3QuantitySearch.Batch<K> incumbent) {
        if (amount <= 0 || amount >= Sat.SAT || !admits(graph, target, index)) return null;
        var run = new V3JointComponents<>(graph, target, amount, index, budget);
        if (!run.partition()) return null;
        return run.batchRange(incumbent);
    }

    private V3QuantitySearch.Batch<K> batchRange(V3QuantitySearch.Batch<K> incumbent) {
        if (parts.isEmpty() || parts.size() > 256
                || index.keys.size() - produced.cardinality() > V3AssemblyChoices.MAX_MATERIALS) return null;
        for (var part : parts.values()) if (part.patterns > V3AssemblyChoices.MAX_PATTERNS) return null;
        int allowance = budget.remaining() - 2 * work;
        if (allowance <= 0 || !budget.spend(work)) return null;
        var search = new V3AssemblyChoices<>(graph, index, produced, rawUsed, budget, allowance,
                parts.size(), batches, work);
        try {
            for (var part : parts.values()) {
                PlanningCancellation.check();
                if (!search.add(part.routes, part.inputs)) {
                    provenInfeasible = search.provesImpossible();
                    return null;
                }
            }
            if (incumbent != null && incumbent.plan() != null && incumbent.amount() > 0) {
                long incumbentBatches = incumbent.plan().firings().getOrDefault(root, 0L);
                search.seedQuantity(incumbentBatches, incumbent.plan().firings());
            }
            var vector = new IdentityHashMap<CraftPattern<K>, Long>();
            long count = search.largestInto(vector);
            if (count == 0 || !budget.spend(work)) return null;
            vector.put(root, (long) count);
            long filled = Math.min(amount, Sat.mul(count, root.outputAmount()));
            var plan = CraftPlannerV3.replay(graph, vector, target, filled);
            return plan == null ? null : new V3QuantitySearch.Batch<>(filled, plan,
                    filled == amount || search.quantityMaximumProven());
        } catch (ArithmeticException overflow) {
            return null;
        }
    }

    private static <K> JointResult<K> prefer(JointResult<K> current, JointResult<K> candidate) {
        if (candidate == null) return current;
        if (current == null || candidate.optimal()) return candidate;
        return current.plan().executionCount().compareTo(candidate.plan().executionCount()) <= 0 ? current : candidate;
    }

    private JointResult<K> choices() {
        if (parts.isEmpty() || parts.size() > V3AssemblyChoices.MAX_PARTS
                || index.keys.size() - produced.cardinality() > V3AssemblyChoices.MAX_MATERIALS) return null;
        for (var part : parts.values()) if (part.patterns > V3AssemblyChoices.MAX_PATTERNS) return null;

        // Keep a replay in reserve even if the final search stops before proving optimality.
        int allowance = Math.min(32_768, budget.remaining() - 2 * work);
        if (allowance <= 0 || !budget.spend(work)) return null;
        var search = new V3AssemblyChoices<>(graph, index, produced, rawUsed, budget, allowance,
                parts.size(), 0, 0);
        var vector = new IdentityHashMap<CraftPattern<K>, Long>();
        vector.put(root, batches);
        try {
            for (var part : parts.values()) {
                PlanningCancellation.check();
                var needs = new ArrayList<CraftInput<K>>();
                fold(part, needs, vector);
                if (!search.add(part.routes, needs)) return null;
            }
            var complete = search.mergeInto(vector);
            if (complete == V3AssemblyChoices.Result.NONE) {
                provenInfeasible = search.provesImpossible();
                return null;
            }
            if (!budget.spend(work)) return null;
            var replay = CraftPlannerV3.replay(graph, vector, target, amount);
            return replay == null ? null : new JointResult<>(replay, complete == V3AssemblyChoices.Result.OPTIMAL);
        } catch (ArithmeticException overflow) {
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private boolean markProducers() {
        if (!budget.spend(work)) return false;
        boolean relevantSide = false;
        for (int k = 0; k < index.keys.size(); k++) {
            PlanningCancellation.check();
            K key = index.keys.get(k);
            if (graph.ordinaryStock(key) >= Sat.SAT) return false;
            if (index.patternStarts[k] != index.patternStarts[k + 1]) produced.set(k);
            for (var pattern : graph.patternsFor(key)) {
                // An unrelated virtual binding elsewhere in the network cannot affect this order.
                if (pattern.executionCost() == 0 || !pattern.executionSlots().isEmpty()
                        || pattern.outputAmount() >= Sat.SAT) return false;
                for (var input : pattern.inputs())
                    if (!CraftPlannerV3.bounded(input.exactAmount(), input.amount())) return false;
                int sides = pattern.byproducts().size();
                if (sides > V3MaterialSearch.MAX_GRAPH_WORK - work || sides > 0 && !budget.spend(sides)) return false;
                work += sides;
                for (var side : pattern.byproducts()) {
                    if (!CraftPlannerV3.bounded(side.exactAmount(), side.amount())) return false;
                    int id = index.keyId(side.key());
                    if (id == 0) return false;
                    if (id > 0) {
                        relevantSide = true;
                        sideKeys.set(id);
                        produced.set(id);
                    }
                }
            }
        }
        return relevantSide && V3MaterialSearch.topologicalOrder(index) != null;
    }

    private boolean partition() {
        if (!markProducers() || !budget.spend(2 * work)) return false;
        int[] parent = new int[index.keys.size()];
        for (int k = 0; k < parent.length; k++) parent[k] = k;
        for (int k = 1; k < parent.length; k++) {
            PlanningCancellation.check();
            for (int i = index.inputStarts[index.patternStarts[k]];
                    i < index.inputStarts[index.patternStarts[k + 1]]; i++) {
                int input = index.inputKeys[i];
                if (produced.get(input)) join(parent, k, input);
            }
            for (var route : graph.patternsFor(index.keys.get(k))) for (var side : route.byproducts()) {
                int id = index.keyId(side.key());
                if (id > 0) join(parent, k, id);
            }
        }

        // A fully stocked part can cost zero and cannot help any other part. Sum duplicate
        // slots first. Direct raw inputs of the assembly also draw on the shared inventory.
        var demand = new long[parent.length];
        for (var input : root.inputs()) {
            int id = index.keyId(input.key());
            demand[id] = Sat.add(demand[id], Sat.mul(batches, input.amount()));
            if (demand[id] >= Sat.SAT) return false;
            if (!produced.get(id)) {
                rawUsed[id] = demand[id];
                continue;
            }
            var part = parts.computeIfAbsent(find(parent, id), ignored -> new Part<>());
            part.inputs.add(input);
            part.needed |= demand[id] > graph.ordinaryStock(input.key());
        }
        if (parts.size() < 2) return false;
        for (int k = 1; k < parent.length; k++) {
            if (index.patternStarts[k] == index.patternStarts[k + 1]) continue;
            var part = parts.get(find(parent, k));
            if (part == null) return false;
            if (!part.needed) continue;
            K key = index.keys.get(k);
            var routes = distinctRoutes(graph.patternsFor(key));
            part.patterns += routes.size();
            if (part.patterns >= MAX_LOCAL_PATTERNS) return false;
            // Equivalent lanes often register batches in a different order.
            if (parts.size() >= 8 && routes.size() > 1) {
                routes = new ArrayList<>(routes);
                routes.sort(Comparator.comparingLong(CraftPattern<K>::outputAmount)
                        .thenComparingInt(CraftPattern<K>::executionCost));
            }
            part.routes.put(key, routes);
        }
        parts.values().removeIf(part -> !part.needed);
        return true;
    }

    private static int find(int[] parent, int k) {
        while (parent[k] != k) {
            parent[k] = parent[parent[k]];
            k = parent[k];
        }
        return k;
    }

    private static void join(int[] parent, int a, int b) {
        parent[find(parent, a)] = find(parent, b);
    }

    private record UnitRoute<K>(List<CraftInput<K>> inputs, List<CraftOutput<K>> sides) {}

    // Only single-unit output has no last-batch allowance. Equivalent material
    // routes for larger batches may each contribute a separate rounding margin.
    private static <K> List<CraftPattern<K>> distinctRoutes(List<CraftPattern<K>> routes) {
        var unique = FixedPatternAllocation.distinctRoutes(routes);
        if (unique.size() < 2 || unique.size() >= MAX_LOCAL_PATTERNS) return unique;
        int units = 0;
        for (var route : unique) if (route.outputAmount() == 1) units++;
        if (units < 2) return unique;
        var cheapest = new HashMap<UnitRoute<K>, CraftPattern<K>>();
        boolean duplicate = false;
        for (var r : unique) {
            if (r.outputAmount() != 1) continue;
            var key = new UnitRoute<>(r.inputs(), r.byproducts());
            var old = cheapest.putIfAbsent(key, r);
            if (old == null) continue;
            duplicate = true;
            if (r.executionCost() < old.executionCost()) cheapest.put(key, r);
        }
        if (!duplicate) return unique;
        var kept = new ArrayList<>(unique);
        kept.removeIf(r -> r.outputAmount() == 1 && cheapest.get(new UnitRoute<>(r.inputs(), r.byproducts())) != r);
        return kept;
    }

    // A single root slot in a primary DAG is the only consumer in its part.
    // For one such private input, every order needs at least f batches
    // after stock. Move their material inputs into a single whole-order root.
    // The residual primary demand D - f*q still permits exactly ceil(D/q)-f
    // additional batches if making more parts unlocks a useful co-product.
    private void fold(Part<K> part, List<CraftInput<K>> needs, Map<CraftPattern<K>, Long> fixed) {
        for (var slot : part.inputs) {
            long demand = Sat.mul(slot.amount(), batches);
            var choices = part.routes.get(slot.key());
            if (part.inputs.size() == 1 && choices != null && choices.size() == 1
                    && !sideKeys.get(index.keyId(slot.key())) && choices.getFirst().byproducts().isEmpty()) {
                var producer = choices.getFirst();
                long forced = Sat.ceilDiv(demand - graph.ordinaryStock(slot.key()), producer.outputAmount());
                fixed.put(producer, forced);
                demand -= Sat.mul(forced, producer.outputAmount());
                if (foldCoProductPair(part, producer, forced, needs)) {
                    demand = 0;
                } else {
                    for (var in : producer.inputs())
                        needs.add(CraftInput.of(in.key(), Sat.mul(in.amount(), forced)));
                }
            }
            if (demand > 0) needs.add(CraftInput.of(slot.key(), demand));
        }
    }

    // Two raw-fed inputs A and B, with B also supplied by each A route.
    // If every way to fill A's stock shortage supplies B, B costs nothing.
    // Otherwise a weaker bound can still rule out making extra parts. When
    // an A batch must be dropped for exceeding its primary allowance, the
    // remaining output still covers the entire gross A demand. If that much
    // A guarantees B too, no dropped batch can force extra raw consumption.
    private boolean foldCoProductPair(Part<K> part, CraftPattern<K> producer, long forced,
            List<CraftInput<K>> needs) {
        if (producer.inputs().size() != 2) return false;
        var a = producer.inputs().getFirst();
        var b = producer.inputs().getLast();
        if (sideKeys.get(index.keyId(a.key()))) {
            a = b;
            b = producer.inputs().getFirst();
        }
        if (sideKeys.get(index.keyId(a.key())) || !sideKeys.get(index.keyId(b.key()))) return false;
        var alternatives = part.routes.get(a.key());
        if (alternatives == null) return false;
        long units = Sat.mul(a.amount(), forced), owed = Sat.mul(b.amount(), forced);
        if (units >= Sat.SAT || owed >= Sat.SAT) return false;
        for (var route : part.routes.getOrDefault(b.key(), List.of())) {
            if (!route.byproducts().isEmpty()) return false;
            for (var in : route.inputs()) if (produced.get(index.keyId(in.key()))) return false;
        }
        long deficit = owed - graph.ordinaryStock(b.key());
        // Bound the most A that could be produced while supplying at most
        // deficit - 1 B. One bound uses the worst A/B ratio, the other uses
        // the maximum number of whole batches. Exceeding either guarantees B.
        long threshold = 0, maxBatch = 0, minSide = Sat.SAT;
        for (var route : alternatives) {
            for (var in : route.inputs()) if (produced.get(index.keyId(in.key()))) return false;
            if (route.byproducts().size() != 1 || !b.key().equals(route.byproducts().getFirst().key())) return false;
            if (deficit <= 0) continue;
            long bound = Sat.mul(route.outputAmount(), deficit - 1);
            if (bound >= Sat.SAT) return false;
            long yield = route.byproducts().getFirst().amount();
            threshold = Math.max(threshold, bound / yield + 1);
            maxBatch = Math.max(maxBatch, route.outputAmount());
            minSide = Math.min(minSide, yield);
        }
        if (deficit > 0) {
            long batches = (deficit - 1) / minSide;
            threshold = Math.min(threshold, Sat.add(1, Sat.mul(maxBatch, batches)));
        }
        if (units < threshold) return false;
        needs.add(CraftInput.of(a.key(), units));
        var side = CraftInput.of(b.key(), owed);
        if (threshold == 0 || units - graph.ordinaryStock(a.key()) >= threshold) omittedSide = side;
        else needs.add(side);
        return true;
    }

    private JointResult<K> together() {
        // Reserve original-graph replay before handing the remaining slice to the dictionary.
        if (budget.remaining() < V3BulkMix.MIN_ASSEMBLY_WORK + 3 * work || !budget.spend(3 * work))
            return null;
        var routes = new HashMap<K, List<CraftPattern<K>>>();
        var fixed = new IdentityHashMap<CraftPattern<K>, Long>();
        var needs = new ArrayList<CraftInput<K>>();
        for (var part : parts.values()) {
            PlanningCancellation.check();
            routes.putAll(part.routes);
            fold(part, needs, fixed);
        }
        var assembly = root;
        if (!fixed.isEmpty()) {
            for (var slot : root.inputs()) {
                if (!produced.get(index.keyId(slot.key())))
                    needs.add(CraftInput.of(slot.key(), Sat.mul(slot.amount(), batches)));
            }
            // Keep one relevant co-product when all could be omitted. The joint
            // solver only admits graphs with at least one useful side output.
            if (omittedSide != null && needs.stream().noneMatch(slot -> sideKeys.get(index.keyId(slot.key()))))
                needs.add(omittedSide);
            assembly = new CraftPattern<>(target, 1, needs, null);
        }
        routes.put(target, List.of(assembly));
        var compact = graph.withPatterns(routes);
        if (!compact.hasByproducts()) return V3BulkMix.tryAssembly(graph, target, amount, index, budget);
        var result = V3BulkMix.tryAssembly(compact, target, assembly == root ? amount : 1,
                PrimaryInputIndex.build(compact, target), budget);
        if (result == null) return null;
        var expected = result.plan().executionCount();
        if (assembly != root) {
            fixed.put(root, batches);
            expected = expected.subtract(BigInteger.ONE);
            for (var e : fixed.entrySet()) {
                var price = BigInteger.valueOf(e.getKey().executionCost());
                expected = expected.add(price.multiply(BigInteger.valueOf(e.getValue())));
            }
        }
        result.plan().firings().forEach((r, n) -> fixed.merge(r, n, Sat::add));
        if (assembly != root && !Long.valueOf(1).equals(fixed.remove(assembly))) return null;
        var replay = CraftPlannerV3.replaySmall(graph, fixed, target, amount);
        if (replay == null || !replay.executionCount().equals(expected)) return null;
        return new JointResult<>(replay, result.optimal());
    }

    private JointResult<K> combine() {
        if (!budget.spend(2 * work)) return null;
        counts.put(root, batches);
        var cache = parts.size() >= 4 ? new HashMap<LongBuffer, long[]>() : null;
        for (var part : parts.values()) {
            PlanningCancellation.check();
            var assembly = root.projectMaterials(part.inputs, List.of());
            part.routes.put(target, List.of(assembly));
            var local = graph.withPatterns(part.routes);
            var order = PrimaryInputIndex.build(local, target);
            if (!V3BulkMix.admitsJoint(order)) return null;
            var shape = cache == null ? null : signature(local, order);
            var vector = cache == null ? null : cache.get(shape);
            if (vector == null) {
                var plan = minimum(local, order);
                if (plan == null) return null;
                vector = new long[order.patternCount];
                int i = 0;
                for (K key : order.keys) for (var route : local.patternsFor(key))
                    vector[i++] = plan.firings().getOrDefault(route, 0L);
                if (cache != null && cache.size() < MAX_SHAPES) cache.put(shape, vector);
            }
            if (!merge(local, order, vector)) return null;
        }
        return reconcile();
    }

    private CraftPlan<K> minimum(CraftGraph<K> local, PrimaryInputIndex<K> order) {
        if (local.hasByproducts()) {
            var result = V3BulkMix.tryJointResult(local, target, amount, order, budget);
            return result != null && result.optimal() ? result.plan() : null;
        }
        if (budget.remaining() < V3BulkMix.MIN_MODEL_WORK) return null;
        var material = V3MaterialSearch.compileAdmitted(local, target, order);
        if (material == null) return null;
        var result = material.solve(amount, budget);
        return result.path() == CraftPlannerV3.Path.BULK ? result.plan() : null;
    }

    // The cache belongs to one order. Compare entire rows, including stock, local key ids
    // and slot multiplicities. Remap only counts, never pattern objects or stock allocations.
    private LongBuffer signature(CraftGraph<K> local, PrimaryInputIndex<K> order) {
        int size = 1 + 2 * order.keys.size() + 4 * order.patternCount + 2 * order.inputCount;
        for (K key : order.keys) for (var r : local.patternsFor(key)) size += 2 * r.byproducts().size();
        var data = LongBuffer.allocate(size).put(order.keys.size());
        for (K key : order.keys) {
            data.put(local.ordinaryStock(key)).put(local.patternsFor(key).size());
            for (var r : local.patternsFor(key)) {
                data.put(r.executionCost()).put(r.outputAmount()).put(r.inputs().size()).put(r.byproducts().size());
                for (var in : r.inputs()) data.put(order.keyId(in.key())).put(in.amount());
                for (var side : r.byproducts()) data.put(order.keyId(side.key())).put(side.amount());
            }
        }
        return data.flip().asReadOnlyBuffer();
    }

    private boolean merge(CraftGraph<K> local, PrimaryInputIndex<K> order, long[] vector) {
        if (vector[0] != batches) return false;
        int i = 1;
        for (int k = 1; k < order.keys.size(); k++) for (var route : local.patternsFor(order.keys.get(k))) {
            long count = vector[i++];
            if (count == 0) continue;
            if (counts.put(route, count) != null) return false;
            for (var input : route.inputs()) {
                int id = index.keyId(input.key());
                if (!produced.get(id)) rawUsed[id] = Sat.add(rawUsed[id], Sat.mul(input.amount(), count));
            }
        }
        return true;
    }

    private JointResult<K> reconcile() {
        int tight = -1, marginal = 0, paid = 0;
        for (int k = 1; k < rawUsed.length; k++) {
            if (rawUsed[k] == 0) continue;
            long excess = rawUsed[k] - graph.ordinaryStock(index.keys.get(k));
            if (excess <= 0) continue;
            if (rawUsed[k] >= Sat.SAT || !budget.spend(work)) return null;
            int price = substitute(k, excess);
            if (price < 0) return budget.refused || V3BulkMix.admitsJoint(index) ? null : reassign();
            if (price > 0) {
                tight = k;
                marginal = price;
                paid++;
            }
        }
        if (!budget.spend(work)) return null;
        var plan = CraftPlannerV3.replay(graph, counts, target, amount);
        if (plan == null) return null;
        boolean optimal = paid == 0 || paid == 1 && budget.spend(2 * work) && certify(tight, marginal);
        return new JointResult<>(plan, optimal);
    }

    private record Move<K>(CraftPattern<K> from, CraftPattern<K> to, int other, int delta, int released) {}

    // Rank by additional cost per unit of scarce stock and move whole batches. In the
    // adaptive experiment a lower-yield route may consume existing surplus. Its primary
    // demand and final-batch allowance must still fit before the original-graph replay.
    private int substitute(int shortage, long excess) {
        var moves = new ArrayList<Move<K>>();
        K key = index.keys.get(shortage);
        for (var part : parts.values()) for (var routes : part.routes.values()) {
            PlanningCancellation.check();
            if (routes.size() < 2) continue;
            for (var from : routes) {
                if (!counts.containsKey(from) || from.inputs().size() != 1) continue;
                var input = from.inputs().getFirst();
                if (!key.equals(input.key()) || input.amount() > Integer.MAX_VALUE) continue;
                for (var to : routes) {
                    if (!budget.spend(1 + to.byproducts().size())) return -1;
                    if (to == from || to.inputs().size() != 1
                            || from.outputAmount() != to.outputAmount()
                                    && (!V3SearchScheduler.enabled() || to.outputAmount() > from.outputAmount())
                            || !from.byproducts().equals(to.byproducts())) continue;
                    K other = to.inputs().getFirst().key();
                    int id = index.keyId(other);
                    if (produced.get(id) || rawUsed[id] >= graph.ordinaryStock(other)) continue;
                    int delta = to.executionCost() - from.executionCost();
                    if (delta >= 0) moves.add(new Move<>(from, to, id, delta, (int) input.amount()));
                }
            }
        }
        if (moves.isEmpty() || !budget.spend(moves.size() * (32 - Integer.numberOfLeadingZeros(moves.size()))))
            return -1;
        moves.sort((a, b) -> Long.compare((long) a.delta * b.released, (long) b.delta * a.released));
        for (var move : moves) {
            PlanningCancellation.check();
            long old = counts.getOrDefault(move.from, 0L);
            long units = move.to.inputs().getFirst().amount();
            long available = graph.ordinaryStock(index.keys.get(move.other)) - rawUsed[move.other];
            long times = Math.min(old, Math.min(Sat.ceilDiv(excess, move.released), available / units));
            int output = index.keyId(move.from.output());
            long previousTo = counts.getOrDefault(move.to, 0L);
            if (move.from.outputAmount() != move.to.outputAmount()) {
                if (!ensureOutputBalances()) return -1;
                long loss = move.from.outputAmount() - move.to.outputAmount();
                times = Math.min(times, Math.max(0, outputBalance[output]) / loss);
            }
            if (outputBalance != null && times > 0
                    && minimumAfter(move, old, previousTo, times, output) > primaryDemand[output]) {
                // Removing the final firing of a route also removes its rounding allowance.
                // All smaller moves retain that allowance and have a nonincreasing minimum.
                if (times != old) continue;
                times--;
            }
            if (times <= 0) continue;
            if (outputBalance != null) {
                primaryMinimum[output] = minimumAfter(move, old, previousTo, times, output);
                long loss = Math.subtractExact(move.from.outputAmount(), move.to.outputAmount());
                outputBalance[output] = Math.subtractExact(outputBalance[output], Math.multiplyExact(times, loss));
            }
            if (times == old) counts.remove(move.from);
            else counts.put(move.from, old - times);
            if (counts.merge(move.to, times, Sat::add) >= Sat.SAT) return -1;
            rawUsed[move.other] += times * units;
            rawUsed[shortage] -= times * move.released;
            excess -= times * move.released;
            if (excess <= 0) return Math.ceilDiv(move.delta, move.released);
        }
        return -1;
    }

    private long minimumAfter(Move<K> move, long from, long to, long times, int output) {
        try {
            return primaryMinimum[output] - primaryMinimum(move.from, from) - primaryMinimum(move.to, to)
                    + primaryMinimum(move.from, from - times) + primaryMinimum(move.to, to + times);
        } catch (ArithmeticException overflow) {
            // This mix cannot be certified in signed-long accounting. Leave it for
            // another substitution or the original-graph joint solver to investigate.
            return Long.MAX_VALUE;
        }
    }

    private static long primaryMinimum(CraftPattern<?> route, long times) {
        return times == 0 ? 0 : Math.addExact(Math.multiplyExact(route.outputAmount(), times - 1), 1);
    }

    private boolean ensureOutputBalances() {
        if (outputBalance != null) return true;
        if (!budget.spend(work)) return false;
        var balance = new long[index.keys.size()];
        var demand = new long[balance.length];
        var minimum = new long[balance.length];
        demand[0] = amount;
        try {
            for (var entry : counts.entrySet()) {
                PlanningCancellation.check();
                var route = entry.getKey();
                long times = entry.getValue();
                int output = index.keyId(route.output());
                balance[output] = Math.addExact(balance[output], Math.multiplyExact(route.outputAmount(), times));
                minimum[output] = Math.addExact(minimum[output], primaryMinimum(route, times));
                for (var side : route.byproducts()) {
                    int key = index.keyId(side.key());
                    if (key >= 0) balance[key] = Math.addExact(balance[key], Math.multiplyExact(side.amount(), times));
                }
                for (var input : route.inputs()) {
                    int key = index.keyId(input.key());
                    demand[key] = Math.addExact(demand[key], Math.multiplyExact(input.amount(), times));
                }
            }
            for (int key = 0; key < balance.length; key++)
                balance[key] = Math.subtractExact(Math.addExact(balance[key],
                        graph.ordinaryStock(index.keys.get(key))), demand[key]);
        } catch (ArithmeticException overflow) {
            return false;
        }
        outputBalance = balance;
        primaryDemand = demand;
        primaryMinimum = minimum;
        return true;
    }

    // A flexible batch may have taken the only material usable by a later batch. Give
    // every movable firing a unit demand and allow the residual network to displace
    // earlier assignments. Fixed slots, including the root, retain their stock first.
    private JointResult<K> reassign() {
        if (!budget.spend(2 * work)) return null;
        var fixed = rawUsed.clone();
        var demand = new LinkedHashMap<Integer, Long>();
        var supply = new LinkedHashMap<Integer, Long>();
        var edges = new ArrayList<CraftPattern<Integer>>();
        var original = new IdentityHashMap<CraftPattern<Integer>, CraftPattern<K>>();
        for (var part : parts.values()) for (var routes : part.routes.values()) {
            PlanningCancellation.check();
            if (routes.size() < 2) continue;
            for (var from : routes) {
                long count = counts.getOrDefault(from, 0L);
                if (count == 0 || from.inputs().size() != 1) continue;
                var input = from.inputs().getFirst();
                int id = index.keyId(input.key());
                if (produced.get(id) || fixed[id] >= Sat.SAT) continue;
                var alternatives = new ArrayList<CraftPattern<K>>();
                for (var to : routes) {
                    if (!budget.spend(1 + to.byproducts().size())) return null;
                    if (to.inputs().size() == 1 && !produced.get(index.keyId(to.inputs().getFirst().key()))
                            && from.outputAmount() == to.outputAmount() && from.byproducts().equals(to.byproducts()))
                        alternatives.add(to);
                }
                if (alternatives.size() < 2) continue;
                // Negative ids are firing demands. Positive ids keep the original raw key.
                int job = -1 - demand.size();
                for (var to : alternatives) {
                    var other = to.inputs().getFirst();
                    int raw = index.keyId(other.key());
                    var edge = new CraftPattern<>(job, 1, List.of(CraftInput.of(raw, other.amount())), null);
                    original.put(edge, to);
                    supply.putIfAbsent(raw, 0L);
                    edges.add(edge);
                }
                fixed[id] -= count * input.amount();
                demand.put(job, count);
                counts.remove(from);
            }
        }
        if (edges.isEmpty()) return null;
        for (int id = 1; id < fixed.length; id++) {
            long available = graph.ordinaryStock(index.keys.get(id)) - fixed[id];
            if (available < 0) return null;
            if (supply.containsKey(id)) supply.put(id, available);
        }
        var items = new ArrayList<>(supply.keySet());
        items.addAll(demand.keySet());
        // Charge the flow solver's complete slice up front. Its own counter also caps
        // repeated residual scans, even when a full assignment proves impossible.
        int allowance = Math.min(budget.remaining() / 2, 64 * (items.size() + edges.size()));
        if (allowance <= 0 || !budget.spend(allowance)) return null;
        var flow = UnitMaterialFlow.trySolve(CraftGraph.<Integer>builder().build(), items, edges, demand, supply,
                WorkBudget.bounded(Long.MAX_VALUE, allowance, Long.MAX_VALUE));
        if (flow == null || flow.firings() == null || !budget.spend(work)) return null;
        for (var entry : flow.firings().entrySet())
            if (counts.merge(original.get(entry.getKey()), entry.getValue(), Sat::add) >= Sat.SAT) return null;
        var replay = CraftPlannerV3.replay(graph, counts, target, amount);
        return replay == null ? null : new JointResult<>(replay, false);
    }

    // Try a nonnegative penalty only on exhausted leaves. If each part is optimal at
    // these prices, no feasible competitor can cost less at the real prices, since it
    // cannot pay more total penalty. A failed price guess never rules out a plan.
    private boolean certify(int tight, int marginal) {
        try {
            for (var part : parts.values()) {
                PlanningCancellation.check();
                long cost = Math.multiplyExact(batches, root.executionCost());
                var rows = new HashMap<K, List<CraftPattern<K>>>();
                rows.put(target, part.routes.get(target));
                for (var entry : part.routes.entrySet()) {
                    if (entry.getKey().equals(target)) continue;
                    var weighted = new ArrayList<CraftPattern<K>>();
                    for (var route : entry.getValue()) {
                        int price = route.executionCost();
                        for (var slot : route.inputs()) {
                            int id = index.keyId(slot.key());
                            if (rawUsed[id] == 0 || rawUsed[id] != graph.ordinaryStock(slot.key())) continue;
                            int penalty = id == tight ? Math.multiplyExact(2, marginal) : marginal;
                            price = Math.addExact(price, Math.multiplyExact(penalty, Math.toIntExact(slot.amount())));
                        }
                        cost = Math.addExact(cost, Math.multiplyExact(price, counts.getOrDefault(route, 0L)));
                        weighted.add(price == route.executionCost() ? route : CraftPattern.weighted(route.output(),
                                route.outputAmount(), route.inputs(), route.byproducts(), route.source(), price));
                    }
                    rows.put(entry.getKey(), weighted);
                }
                var local = graph.withPatterns(rows);
                var optimum = minimum(local, PrimaryInputIndex.build(local, target));
                if (optimum == null || optimum.executionCount().longValueExact() != cost) return false;
            }
            return true;
        } catch (ArithmeticException overflow) {
            return false;
        }
    }
}
