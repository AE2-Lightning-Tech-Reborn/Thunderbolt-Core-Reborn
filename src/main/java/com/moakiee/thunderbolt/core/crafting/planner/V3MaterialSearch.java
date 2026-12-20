package com.moakiee.thunderbolt.core.crafting.planner;

import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Path;
import static com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Status;

import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Budget;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * One acyclic material closure in consumer-before-producer order. Demand from every sibling,
 * including every duplicate slot, is accumulated before resolving the shared ingredient.
 * Unknowns are whole batches. No artificial stock, guessed cuts or per-item expansion.
 */
final class V3MaterialSearch<K> {
    static final int MAX_GRAPH_WORK = 4096;
    static final int MAX_COST_PATTERNS = 512;
    private static final int MAX_DECISION_DEPTH = 512;
    record Outcome<K>(CraftPlan<K> plan, Path path, Status status) {}

    private final CraftGraph<K> graph;
    private final K target;
    private final PrimaryInputIndex<K> index;
    private final List<CraftPattern<K>> patterns;
    private final int[] order;
    private final long[] availability;
    private V3MaterialCapacity capacityBounds;
    private boolean capacityInspected;
    // One quantity is retained within this session's immutable graph and stock snapshot.
    // A different quantity releases the old continuation and all of its dictionaries.
    private AdaptiveRun continuation;

    private V3MaterialSearch(CraftGraph<K> graph, K target, PrimaryInputIndex<K> index,
            List<CraftPattern<K>> patterns, int[] order, long[] availability) {
        this.graph = graph;
        this.target = target;
        this.index = index;
        this.patterns = patterns;
        this.order = order;
        this.availability = availability;
    }

    /** Admission is structural. An unsupported alternative must never be silently removed. */
    @SuppressWarnings("deprecation")
    static <K> V3MaterialSearch<K> compile(CraftGraph<K> graph, K target) {
        if (!graph.seedOnlyKeys().isEmpty()) return null;
        var scan = PrimaryInputIndex.scanReachable(graph, target, MAX_GRAPH_WORK);
        if (scan.work() > MAX_GRAPH_WORK) return null;
        return compileAdmitted(graph, target, scan.index());
    }

    @SuppressWarnings("deprecation")
    static <K> V3MaterialSearch<K> compileAdmitted(CraftGraph<K> graph, K target, PrimaryInputIndex<K> entry) {
        if (!graph.seedOnlyKeys().isEmpty() || graph.hasHostFeedbackSeeds()) return null;
        var index = entry != null ? entry : PrimaryInputIndex.build(graph, target);
        if (index.hasStatefulInputs) return null;
        int n = index.keys.size();
        // Count alternatives before allocating a search model or traversing individual slots.
        if (index.patternCount - n > MAX_DECISION_DEPTH) return null;
        int decisions = 0;
        for (int i = 0; i < n; i++) {
            int count = index.patternStarts[i + 1] - index.patternStarts[i];
            if (count > 1 && (decisions += count) > MAX_DECISION_DEPTH) return null;
        }
        long[] stock = new long[n];
        var patterns = new ArrayList<CraftPattern<K>>(index.patternCount);
        for (int key = 0; key < n; key++) {
            PlanningCancellation.check();
            K item = index.keys.get(key);
            stock[key] = graph.ordinaryStock(item);
            if (stock[key] >= Sat.SAT) return null;
            var routes = graph.patternsFor(item);
            for (var route : routes) {
                if (!route.executionSlots().isEmpty() || route.outputAmount() >= Sat.SAT) return null;
                for (var input : route.inputs()) {
                    if (!CraftPlannerV3.bounded(input.exactAmount(), input.amount())) return null;
                }
                for (var side : route.byproducts()) {
                    // Side outputs outside the entire primary closure cannot cover any demand.
                    if (index.keyId(side.key()) >= 0 || !CraftPlannerV3.bounded(side.exactAmount(), side.amount()))
                        return null;
                }
                patterns.add(route);
            }
        }

        int[] order = topologicalOrder(index);
        return order == null ? null : new V3MaterialSearch<>(graph, target, index, patterns, order, stock);
    }

    /** The graph differs only in its positive ordinary stock overlay. */
    V3MaterialSearch<K> withSupply(CraftGraph<K> supplied, Map<K, Long> extra) {
        long[] stock = availability.clone();
        for (var key : extra.keySet()) {
            int id = index.keyId(key);
            if (id < 0) continue;
            stock[id] = supplied.ordinaryStock(key);
            if (stock[id] >= Sat.SAT) return null;
        }
        return new V3MaterialSearch<>(supplied, target, index, patterns, order, stock);
    }

    static int[] topologicalOrder(PrimaryInputIndex<?> index) {
        int n = index.keys.size();
        int[] incoming = new int[n], order = new int[n];
        for (int s = 0; s < index.inputCount; s++) incoming[index.inputKeys[s]]++;
        int tail = 0;
        for (int i = 0; i < n; i++) if (incoming[i] == 0) order[tail++] = i;
        for (int head = 0; head < tail; head++) {
            if ((head & 255) == 0) PlanningCancellation.check();
            int key = order[head];
            for (int s = index.inputStarts[index.patternStarts[key]];
                    s < index.inputStarts[index.patternStarts[key + 1]]; s++) {
                int input = index.inputKeys[s];
                if (--incoming[input] == 0) order[tail++] = input;
            }
        }
        return tail == n ? order : null;
    }

    /** Rank full batches by unit cost, then price the last partial batch at its actual size. */
    Outcome<K> priceBatches(long amount, Budget budget) {
        int work = index.keys.size() + index.patternCount + index.inputCount;
        if (!budget.spend(3 * work)) return null;
        double[] unit = new double[order.length];
        double[] cost = new double[patterns.size()];
        priceRoutes(unit, cost, Map.of());
        var plan = pricedPlan(amount, cost, false);
        if (plan == null) return null;
        if (plan.feasible()) return new Outcome<>(plan, Path.PRICED, Status.FEASIBLE);
        if (budget.spend(work) && InfeasibilityCertificate.proveIndexedShortage(graph, target, amount, plan, index)) {
            // A preview can change its own prices when the player supplies the missing raw
            // materials. Reprice just those leaves and replay against the original stock.
            if (plan.missing().size() > 1 && budget.spend(3 * work)) {
                priceRoutes(unit, cost, plan.missing());
                var alternative = pricedPlan(amount, cost, false);
                if (alternative != null && !alternative.feasible() && !alternative.missing().isEmpty()
                        && alternative.missing().size() < plan.missing().size()
                        && plan.missing().keySet().containsAll(alternative.missing().keySet())
                        && alternative.executionCount().compareTo(plan.executionCount()) <= 0) plan = alternative;
            }
            return new Outcome<>(plan, Path.CAPACITY, Status.PROVEN_INFEASIBLE);
        }
        // A shared leaf can run out after several individually cheap choices. Try the
        // narrower input sets first, leaving those shared materials for fixed consumers.
        if (!budget.spend(2 * work)) return null;
        plan = pricedPlan(amount, cost, true);
        return plan != null && plan.feasible() ? new Outcome<>(plan, Path.PRICED, Status.FEASIBLE) : null;
    }

    private void priceRoutes(double[] unit, double[] cost, Map<K, Long> supplied) {
        for (int i = order.length - 1; i >= 0; i--) {
            PlanningCancellation.check();
            int key = order[i];
            int first = index.patternStarts[key], end = index.patternStarts[key + 1];
            if (first == end) {
                unit[key] = availability[key] > 0 || supplied.containsKey(index.keys.get(key)) ? 0 : MAX_GRAPH_WORK;
                continue;
            }
            unit[key] = Double.POSITIVE_INFINITY;
            for (int p = first; p < end; p++) {
                var route = patterns.get(p);
                double price = route.executionCost();
                int slot = index.inputStarts[p];
                for (var input : route.inputs()) price += unit[index.inputKeys[slot++]] * input.amount();
                cost[p] = price;
                unit[key] = Math.min(unit[key], price / route.outputAmount());
            }
        }
    }

    private CraftPlan<K> pricedPlan(long amount, double[] cost, boolean narrow) {
        long[] need = new long[order.length];
        need[0] = amount;
        var counts = new IdentityHashMap<CraftPattern<K>, Long>();
        for (int key : order) {
            PlanningCancellation.check();
            long remaining = need[key] - availability[key];
            int first = index.patternStarts[key], end = index.patternStarts[key + 1];
            if (remaining <= 0 || first == end) continue;
            if (need[key] >= Sat.SAT) return null;
            for (int pass = 0; remaining > 0; pass++) {
                int chosen = first;
                double best = Double.POSITIVE_INFINITY;
                for (int p = first; p < end; p++) {
                    var route = patterns.get(p);
                    double score = pass == 0 && !narrow ? cost[p] / route.outputAmount()
                            : cost[p] * Sat.ceilDiv(remaining, route.outputAmount());
                    int width = narrow ? Integer.compare(route.inputs().size(), patterns.get(chosen).inputs().size()) : 0;
                    if (width < 0 || width == 0 && score < best) {
                        best = score;
                        chosen = p;
                    }
                }
                var route = patterns.get(chosen);
                long times = pass == 0 && !narrow ? remaining / route.outputAmount()
                        : Sat.ceilDiv(remaining, route.outputAmount());
                if (times == 0) continue;
                counts.merge(route, times, Sat::add);
                remaining -= Sat.mul(times, route.outputAmount());
                int slot = index.inputStarts[chosen];
                for (var input : route.inputs()) {
                    int id = index.inputKeys[slot++];
                    need[id] = Sat.add(need[id], Sat.mul(input.amount(), times));
                }
            }
        }
        return CraftPlannerV3.replay(graph, counts, target, amount, true);
    }

    Outcome<K> bulk(long amount, Budget budget) {
        if (V3SearchScheduler.enabled()) {
            var outcome = adaptive(amount, budget, false);
            return outcome.plan() == null ? null : outcome;
        }
        var minimum = V3BulkMix.solve(index, patterns, availability, amount, budget);
        if (minimum != null) {
            var replayed = replay(minimum.counts(), amount);
            if (replayed != null && replayed.executionCount().equals(BigInteger.valueOf(minimum.cost())))
                return new Outcome<>(replayed, minimum.optimal() ? Path.BULK : Path.BULK_CANDIDATE, Status.FEASIBLE);
        }
        return null;
    }

    Outcome<K> solve(long amount, Budget budget) {
        if (amount <= 0 || amount >= Sat.SAT) return new Outcome<>(null, Path.SKIPPED, Status.UNRESOLVED);
        PlanningCancellation.check();
        if (V3SearchScheduler.enabled()) return adaptive(amount, budget, true);
        var bulk = bulk(amount, budget);
        if (bulk != null) return bulk;
        // Bound the full uncut closure, not a particular route or the missing-items preview.
        if (InfeasibilityCertificate.isDirectTargetPureRawInfeasible(graph, target, amount, index, null)
                || InfeasibilityCertificate.proveFarkasPotentialInfeasible(graph, target, amount, null, index, null))
            return new Outcome<>(null, Path.CAPACITY, Status.PROVEN_INFEASIBLE);
        var run = new Run(budget, amount);
        run.balance[0] -= amount;
        run.advance(0);
        if (run.found != null) return new Outcome<>(run.found, run.path, Status.FEASIBLE);
        if (run.incomplete || budget.refused) return new Outcome<>(null, Path.CUTOFF, Status.UNRESOLVED);
        return new Outcome<>(null, Path.INTEGER_SEARCH, Status.PROVEN_INFEASIBLE);
    }

    private Outcome<K> adaptive(long amount, Budget budget, boolean allowMaterial) {
        if (amount <= 0 || amount >= Sat.SAT) return new Outcome<>(null, Path.SKIPPED, Status.UNRESOLVED);
        PlanningCancellation.check();
        if (continuation == null || continuation.run.amount != amount)
            continuation = new AdaptiveRun(amount, budget);
        return continuation.resume(budget, allowMaterial);
    }

    /** Both the scheduler and each search retain their positions across quantity-price retries. */
    private final class AdaptiveRun {
        private final Run run;
        private final MaterialTask material;
        private final V3SearchScheduler scheduler;
        private V3IntegerDictionary.Cooperative dictionary;
        private CraftPlan<K> sharedIncumbent;
        private final boolean capacityInfeasible;

        AdaptiveRun(long amount, Budget budget) {
            run = new Run(budget, amount);
            run.trackCost = true;
            run.balance[0] -= amount;
            material = new MaterialTask(run,
                    new V3SolverProfile.Features(graph.hasTagConversions() ? "TAG_COST" : "ORDINARY_COST",
                            patterns.size(), patterns.size(), order.length));
            capacityInfeasible = InfeasibilityCertificate.isDirectTargetPureRawInfeasible(
                    graph, target, amount, index, null)
                    || InfeasibilityCertificate.proveFarkasPotentialInfeasible(
                            graph, target, amount, null, index, null);
            scheduler = new V3SearchScheduler(() -> run.budget.remaining(), this::complete);
            ensureDictionary();
            scheduler.add(material);
        }

        private void ensureDictionary() {
            if (dictionary != null || capacityInfeasible) return;
            var model = V3BulkMix.ordinaryModel(index, patterns, availability, run.amount, run.budget);
            if (model == null) return;
            material.features = V3SolverProfile.features(
                    model.root(), model.width(), patterns.size(), V3IntegerDictionary.Mode.COST);
            dictionary = new V3IntegerDictionary.Cooperative(model.root(), model.width(), patterns.size(), run.budget,
                    (vector, cost) -> {
                        var candidate = replay(vector, run.amount);
                        if (candidate == null || !candidate.executionCount().equals(BigInteger.valueOf(cost)))
                            return false;
                        if (run.offer(candidate)) run.path = Path.BULK_CANDIDATE;
                        return true;
                    }, index.inputCount + patterns.size() + order.length);
            dictionary.addTo(scheduler);
        }

        private boolean complete() {
            if (capacityInfeasible) return true;
            if (dictionary != null) {
                if (run.found != null && run.found != sharedIncumbent
                        && run.found.executionCount().bitLength() < 63) {
                    var vector = new long[patterns.size()];
                    var firings = new IdentityHashMap<>(run.found.firings());
                    for (int p = 0; p < vector.length; p++) {
                        var count = firings.remove(patterns.get(p));
                        if (count != null) vector[p] = count;
                    }
                    dictionary.incumbent(vector, run.found.executionCount().longValueExact());
                    sharedIncumbent = run.found;
                }
                if (dictionary.provenInfeasible()) return true;
                var solution = dictionary.solution();
                if (solution != null && solution.hasVector() && solution.optimal() && run.found != null
                        && run.found.executionCount().equals(BigInteger.valueOf(solution.cost()))) {
                    run.path = Path.BULK;
                    return true;
                }
                if (run.found != null && run.found.executionCount().equals(BigInteger.valueOf(dictionary.lowerBound()))) {
                    run.path = Path.BULK;
                    return true;
                }
            }
            return material.done;
        }

        Outcome<K> resume(Budget budget, boolean allowMaterial) {
            run.budget = budget;
            material.enabled = allowMaterial;
            material.allocation = material.work + budget.remaining();
            if (!complete()) {
                ensureDictionary();
                if (dictionary != null) dictionary.resume(budget);
                scheduler.run();
            }
            if (material.exhausted && !run.incomplete && run.path == Path.BULK_CANDIDATE)
                run.path = Path.BULK;
            if (dictionary != null) dictionary.report();
            V3SolverStatistics.report(new V3SolverStatistics.Observation(material.features, "MATERIAL",
                    material.allocation, material.work, material.firstVectorWork,
                    material.exhausted && !run.incomplete, run.incomplete, material.bestCost,
                    material.exhausted && !run.incomplete ? material.bestCost : 0));
            if (run.found != null) return new Outcome<>(run.found, run.path, Status.FEASIBLE);
            if (capacityInfeasible) return new Outcome<>(null, Path.CAPACITY, Status.PROVEN_INFEASIBLE);
            return material.exhausted && !run.incomplete || dictionary != null && dictionary.provenInfeasible()
                    ? new Outcome<>(null, Path.INTEGER_SEARCH, Status.PROVEN_INFEASIBLE)
                    : new Outcome<>(null, Path.CUTOFF, Status.UNRESOLVED);
        }
    }

    /** Reuse the rollback search with an execution ceiling. A cutoff keeps the last replayed mix. */
    record CostResult<K>(CraftPlan<K> plan, boolean completed) {}

    CostResult<K> reduceCost(long amount, CraftPlan<K> initial, Budget budget) {
        var cost = initial.executionCount();
        if (patterns.size() > MAX_COST_PATTERNS || cost.bitLength() > 31)
            return new CostResult<>(initial, false);
        var run = new Run(budget, amount);
        run.triedBalance = true;
        run.ceiling = cost.longValueExact();
        run.costOrder = costOrder();
        run.balance[0] -= amount;
        run.advance(0);
        return new CostResult<>(run.found == null ? initial : run.found, !run.incomplete && !budget.refused);
    }

    // Only the optimization pass reorders alternatives. The permutation stays within each
    // output group so counts and all input offsets still refer to the original pattern ids.
    private int[] costOrder() {
        int[] ids = new int[patterns.size()];
        for (int key : order) {
            int first = index.patternStarts[key], end = index.patternStarts[key + 1];
            for (int i = first; i < end; i++) {
                double unit = unitCost(i);
                int j = i;
                while (j > first && unitCost(ids[j - 1]) > unit) {
                    ids[j] = ids[j - 1];
                    j--;
                }
                ids[j] = i;
            }
        }
        return ids;
    }

    private double unitCost(int id) {
        var route = patterns.get(id);
        return (double) route.executionCost() / route.outputAmount();
    }

    private CraftPlan<K> replay(long[] vector, long amount) {
        var fired = new IdentityHashMap<CraftPattern<K>, Long>();
        for (int p = 0; p < vector.length; p++) {
            if (vector[p] > 0 && fired.merge(patterns.get(p), vector[p], Sat::add) >= Sat.SAT) return null;
        }
        return CraftPlannerV3.replay(graph, fired, target, amount);
    }

    /** All mutable inventory, counts and undo information belong to one amount probe. */
    private final class Run {
        private Budget budget;
        private final long[] balance = availability.clone();
        private final long[] counts = new long[patterns.size()];
        private final int[] trail = new int[counts.length];
        private int top;
        private final long amount;
        private CraftPlan<K> found;
        private Path path = Path.INTEGER_SEARCH;
        // One oversized vector prevents a negative proof, but other mixes may still fit.
        private boolean incomplete;
        private boolean triedBalance;
        // Only the optional minimization pass has a nonnegative ceiling.
        private int[] costOrder;
        private long ceiling = -1;
        private long cost;
        private boolean trackCost;
        private BigInteger largeCost;
        private long[] leafAmounts;
        private long[] upperSupply;
        private long balanceVersion, supplyVersion = -1;
        private boolean deferredCapacity;

        Run(Budget budget, long amount) {
            this.budget = budget;
            this.amount = amount;
        }

        // A deterministic chain is iterative regardless of its depth. Only actual alternatives
        // require recursion. A negative balance at a raw leaf can never be repaired upstream.
        void advance(int position) {
            int mark = top;
            while (position < order.length) {
                int key = order[position++];
                long required = -balance[key];
                if (required <= 0) continue;
                int first = index.patternStarts[key], end = index.patternStarts[key + 1];
                if (first == end) { undo(mark); return; }
                if (end != first + 1) {
                    long[] reserved = null;
                    if (!triedBalance) {
                        triedBalance = true;
                        tryBalance(position - 1);
                        if (found != null) return;
                        if (position > 1) reserved = forcedLeafDemand(position);
                    }
                    mix(position, first, end, required, reserved);
                    undo(mark);
                    return;
                }
                if (!apply(first, Sat.ceilDiv(required, patterns.get(first).outputAmount()))) {
                    undo(mark);
                    return;
                }
            }
            if (!certify(counts)) incomplete = true;
            undo(mark);
        }

        // At the first choice only, reserve raw materials owed by unfinished siblings.
        // No admitted side output can cover them. Stop propagation at alternatives
        // and share intermediate stock before rounding the combined deficit to batches.
        // The reservation expires when advance() starts processing the siblings.
        private long[] forcedLeafDemand(int next) {
            long[] forced = null;
            for (int i = next; i < order.length; i++) {
                int key = order[i], p = index.patternStarts[key];
                if (index.patternStarts[key + 1] != p + 1) continue;
                long need = (forced == null ? 0 : forced[key]) - balance[key];
                if (need <= 0) continue;
                if (forced == null) forced = new long[balance.length];
                var pattern = patterns.get(p);
                // A saturated lower bound plus an existing deficit fits in long,
                // but may exceed SAT. Divide the bound before clamping products.
                long times = Java17Compat.ceilDiv(need, pattern.outputAmount());
                int start = index.inputStarts[p];
                for (int j = 0; j < pattern.inputs().size(); j++) {
                    int input = index.inputKeys[start + j];
                    forced[input] = Sat.add(forced[input], Sat.mul(times, pattern.inputs().get(j).amount()));
                }
            }
            return forced;
        }

        void mix(int next, int p, int end, long need, long[] reserved) {
            if (need <= 0) {
                advance(next);
                return;
            }
            if (p == end || budget.refused) return;
            if (!canImprove(p, end, need)) return;
            int id = costOrder == null ? p : costOrder[p];
            long out = patterns.get(id).outputAmount();
            long upper = capacity(id, need, reserved);
            long rest = 0;
            for (int i = p + 1; i < end && rest < need; i++) {
                int other = costOrder == null ? i : costOrder[i];
                rest = Sat.add(rest, Sat.mul(capacity(other, need, reserved), patterns.get(other).outputAmount()));
            }
            long lower = rest >= need ? 0 : Sat.ceilDiv(need - rest, out);
            int mark = top;
            for (long times = upper; times >= lower && !budget.refused && (ceiling >= 0 || found == null); times--) {
                if (!budget.spend()) break;
                if (times == 0 || apply(id, times)) mix(next, p + 1, end, need - times * out, reserved);
                undo(mark);
            }
        }

        private boolean canImprove(int first, int end, long need) {
            if (ceiling < 0) return true;
            long spent = largeCost == null ? cost : Long.MAX_VALUE;
            if (spent >= ceiling) return false;
            // This is an optimistic cost bound. Saturation keeps the branch alive.
            for (int i = first; i < end; i++) {
                var route = patterns.get(costOrder == null ? i : costOrder[i]);
                long allowance = Sat.mul(ceiling - spent, route.outputAmount());
                if (allowance == Sat.SAT || Sat.mul(need, route.executionCost()) < allowance) return true;
            }
            return false;
        }

        private long available(int key, long[] reserved) {
            return Math.max(0, balance[key] - (reserved == null ? 0 : reserved[key]));
        }

        long capacity(int p, long need, long[] reserved) {
            long cap = rawCapacity(p, need, reserved);
            if (cap == 0) return 0;
            if (!capacityInspected) {
                capacityBounds = V3MaterialCapacity.compile(index, patterns, order);
                capacityInspected = true;
            }
            if (capacityBounds == null || !capacityBounds.useful(p)) return cap;
            if (supplyVersion != balanceVersion) {
                // An optional bound must leave work for the actual branch. A short
                // continuation can keep its original raw-material capacity instead.
                if (budget.remaining() < 2 * capacityBounds.work || !budget.spend(capacityBounds.work)) {
                    deferredCapacity = true;
                    return cap;
                }
                if (upperSupply == null) upperSupply = new long[balance.length];
                capacityBounds.update(balance, upperSupply);
                supplyVersion = balanceVersion;
            }
            return capacityBounds.limit(p, upperSupply, cap);
        }

        private long rawCapacity(int p, long need, long[] reserved) {
            var pattern = patterns.get(p);
            long cap = Sat.ceilDiv(need, pattern.outputAmount());
            int start = index.inputStarts[p], end = index.inputStarts[p + 1];
            if (leafAmounts == null) {
                // Keep ordinary rows allocation-free. A bit collision only triggers exact grouping.
                long seen = 0;
                for (int i = start; i < end; i++) {
                    int key = index.inputKeys[i];
                    if (!leaf(key)) continue;
                    long bit = 1L << key;
                    if ((seen & bit) != 0) {
                        leafAmounts = groupLeafAmounts();
                        break;
                    }
                    seen |= bit;
                    cap = Math.min(cap, available(key, reserved) / pattern.inputs().get(i - start).amount());
                    if (cap == 0) return 0;
                }
                if (leafAmounts == null) return cap;
            }
            for (int i = start; i < end; i++) {
                if (leafAmounts[i] > 0)
                    cap = Math.min(cap, available(index.inputKeys[i], reserved) / leafAmounts[i]);
            }
            return cap;
        }

        // Each leaf's first slot stores its total batch cost. Admitted stock is below SAT,
        // so a saturated sum cannot afford a single batch. Always use the live branch balance.
        private long[] groupLeafAmounts() {
            long[] amounts = new long[index.inputCount];
            long[] totals = new long[balance.length];
            for (int p = 0; p < patterns.size(); p++) {
                int start = index.inputStarts[p], end = index.inputStarts[p + 1];
                var inputs = patterns.get(p).inputs();
                for (int i = start; i < end; i++) {
                    int key = index.inputKeys[i];
                    if (leaf(key)) totals[key] = Sat.add(totals[key], inputs.get(i - start).amount());
                }
                for (int i = start; i < end; i++) {
                    int key = index.inputKeys[i];
                    amounts[i] = totals[key];
                    totals[key] = 0;
                }
            }
            return amounts;
        }

        boolean leaf(int key) {
            return index.patternStarts[key] == index.patternStarts[key + 1];
        }

        boolean apply(int p, long times) {
            if (!budget.spend()) return false;
            var route = patterns.get(p);
            if (ceiling >= 0 && (largeCost != null
                    || Sat.mul(route.executionCost(), times) >= ceiling - cost)) return false;
            if (Sat.mul(route.outputAmount(), times) >= Sat.SAT) { incomplete = true; return false; }
            int start = index.inputStarts[p];
            var inputs = route.inputs();
            int i = 0;
            for (; i < inputs.size(); i++) {
                int key = index.inputKeys[start + i];
                long use = Sat.mul(times, inputs.get(i).amount());
                if (use >= Sat.SAT || balance[key] - use <= -Sat.SAT) { incomplete = true; break; }
                if (leaf(key) && use > balance[key]) break;
                balance[key] -= use;
            }
            if (i < inputs.size()) {
                while (--i >= 0) balance[index.inputKeys[start + i]] += times * inputs.get(i).amount();
                return false;
            }
            trail[top++] = p;
            counts[p] = times;
            balanceVersion++;
            if (ceiling >= 0 || trackCost) changeCost(route.executionCost(), times, true);
            return true;
        }

        void undo(int mark) {
            if (top > mark) balanceVersion++;
            while (top > mark) {
                int p = trail[--top], start = index.inputStarts[p];
                var inputs = patterns.get(p).inputs();
                for (int i = 0; i < inputs.size(); i++)
                    balance[index.inputKeys[start + i]] += counts[p] * inputs.get(i).amount();
                if (ceiling >= 0 || trackCost) changeCost(patterns.get(p).executionCost(), counts[p], false);
                counts[p] = 0;
            }
        }

        boolean certify(long[] vector) {
            var candidate = replay(vector, amount);
            if (candidate != null) offer(candidate);
            return candidate != null;
        }

        private boolean offer(CraftPlan<K> candidate) {
            var value = candidate.executionCount();
            if (found != null && found.executionCount().compareTo(value) <= 0) return false;
            found = candidate;
            if (ceiling >= 0 || trackCost && patterns.size() <= MAX_COST_PATTERNS && value.bitLength() <= 31)
                ceiling = value.longValueExact();
            return true;
        }

        private void changeCost(int weight, long times, boolean add) {
            if (weight == 0) return;
            if (largeCost == null) {
                try {
                    long delta = Math.multiplyExact(times, weight);
                    cost = add ? Math.addExact(cost, delta) : Math.subtractExact(cost, delta);
                    return;
                } catch (ArithmeticException overflow) {
                    largeCost = BigInteger.valueOf(cost);
                }
            }
            var delta = BigInteger.valueOf(times).multiply(BigInteger.valueOf(weight));
            largeCost = add ? largeCost.add(delta) : largeCost.subtract(delta);
            if (largeCost.bitLength() < 63) {
                cost = largeCost.longValueExact();
                largeCost = null;
            }
        }

        void tryBalance(int position) {
            var vector = V3TightBalance.solve(index, patterns, order, position, balance, budget);
            if (vector == null) return;
            for (int i = 0; i < top; i++) vector[trail[i]] = counts[trail[i]];
            var previous = found;
            certify(vector);
            if (found != previous) path = Path.MATERIAL_BALANCE;
        }
    }

    /** Consumer-before-producer rollback with a persistent inventory and undo trail. */
    private final class MaterialTask implements V3SearchScheduler.Task {
        private final Run run;
        private V3SolverProfile.Features features;
        private int allocation;
        private final MaterialFrame[] stack = new MaterialFrame[2 * patterns.size() + 2];
        private int depth = -1;
        private boolean done;
        private boolean exhausted;
        private boolean enabled = true;
        private int work, sliceStart, nextMinimum, firstVectorWork = -1;
        private long bestCost = Long.MAX_VALUE;

        MaterialTask(Run run, V3SolverProfile.Features features) {
            this.run = run;
            this.features = features;
            this.allocation = run.budget.remaining();
            push(true, 0, 0, 0, 0, null);
        }

        @Override public int minimumWork() { return nextMinimum; }
        @Override public boolean enabled() { return enabled; }

        @Override public double prior(int spent) {
            return V3SolverProfile.weight(features, "MATERIAL", spent, run.found != null);
        }

        @Override public V3SearchScheduler.Step advance(int quantum) {
            int before = run.budget.used;
            sliceStart = before;
            var previous = run.found;
            int transitions = 0;
            while (!done) {
                if ((transitions++ & 255) == 0) PlanningCancellation.check();
                var frame = stack[depth];
                boolean paid = run.budget.remaining() > 0 && run.budget.used - before < quantum;
                if (!(frame.advance ? advance(frame, paid) : mix(frame, paid))) {
                    nextMinimum = 1;
                    break;
                }
            }
            int charged = run.budget.used - before;
            work += charged;
            return new V3SearchScheduler.Step(charged, done, run.found != previous);
        }

        private boolean advance(MaterialFrame frame, boolean paid) {
            if (frame.state != 0) { pop(); return true; }
            while (frame.position < order.length) {
                int key = order[frame.position];
                long need = -run.balance[key];
                if (need <= 0) { frame.position++; continue; }
                int first = index.patternStarts[key], end = index.patternStarts[key + 1];
                if (first == end) { pop(); return true; }
                if (end > first + 1) {
                    long[] reserved = null;
                    if (!run.triedBalance) {
                        if (!paid) return false;
                        run.triedBalance = true;
                        var previous = run.found;
                        run.tryBalance(frame.position);
                        noteCandidate(previous);
                        if (frame.position > 0) reserved = run.forcedLeafDemand(frame.position + 1);
                    }
                    frame.state = 1;
                    push(false, frame.position + 1, first, end, need, reserved);
                    return true;
                }
                if (!paid) return false;
                frame.position++;
                if (!run.apply(first, Sat.ceilDiv(need, patterns.get(first).outputAmount()))) pop();
                return true;
            }
            var previous = run.found;
            if (!run.certify(run.counts)) run.incomplete = true;
            else {
                if (run.found != previous) run.path = Path.INTEGER_SEARCH;
                noteCandidate(previous);
                if (run.ceiling < 0) { done = true; return true; }
            }
            pop();
            return true;
        }

        private void noteCandidate(CraftPlan<K> previous) {
            if (run.found == previous) return;
            if (firstVectorWork < 0) firstVectorWork = work + run.budget.used - sliceStart;
            if (run.found.executionCount().bitLength() < 63)
                bestCost = Math.min(bestCost, run.found.executionCount().longValueExact());
        }

        private boolean mix(MaterialFrame frame, boolean paid) {
            if (frame.state == 0) {
                if (frame.need <= 0) {
                    frame.state = 4;
                    push(true, frame.position, 0, 0, 0, null);
                    return true;
                }
                if (frame.pattern == frame.end || !run.canImprove(frame.pattern, frame.end, frame.need)) {
                    pop();
                    return true;
                }
                bound(frame, true);
                frame.state = 1;
            }
            if (frame.state == 4) { pop(); return true; }
            if (frame.state == 3) {
                run.undo(frame.mark);
                frame.times--;
                frame.state = 1;
            }
            if (frame.state == 1) {
                // A tiny earlier slice may have deferred propagation. Once more
                // work is available, tighten this frame before enumerating the
                // remaining counts. Its parent inventory has been restored here.
                if (paid && frame.deferredCapacity && capacityBounds != null
                        && run.budget.remaining() >= 2 * capacityBounds.work)
                    bound(frame, false);
                if (frame.times < frame.lower || !run.canImprove(frame.pattern, frame.end, frame.need)) {
                    pop();
                    return true;
                }
                if (!paid || !run.budget.spend()) return false;
                frame.state = 2;
                return true;
            }
            if (frame.times > 0 && !paid) return false;
            if (frame.times == 0 || run.apply(frame.pattern, frame.times)) {
                frame.state = 3;
                push(false, frame.position, frame.pattern + 1, frame.end,
                        frame.need - frame.times * patterns.get(frame.pattern).outputAmount(), frame.reserved);
            } else {
                frame.times--;
                frame.state = 1;
            }
            return true;
        }

        private void bound(MaterialFrame frame, boolean initial) {
            run.deferredCapacity = false;
            long upper = run.capacity(frame.pattern, frame.need, frame.reserved);
            frame.times = initial ? upper : Math.min(frame.times, upper);
            long rest = 0;
            for (int p = frame.pattern + 1; p < frame.end && rest < frame.need; p++)
                rest = Sat.add(rest, Sat.mul(run.capacity(p, frame.need, frame.reserved), patterns.get(p).outputAmount()));
            long lower = rest >= frame.need ? 0
                    : Sat.ceilDiv(frame.need - rest, patterns.get(frame.pattern).outputAmount());
            frame.lower = initial ? lower : Math.max(frame.lower, lower);
            frame.deferredCapacity = run.deferredCapacity;
        }

        private void push(boolean advance, int position, int pattern, int end, long need, long[] reserved) {
            var frame = stack[++depth];
            if (frame == null) frame = stack[depth] = new MaterialFrame();
            frame.advance = advance;
            frame.position = position;
            frame.pattern = pattern;
            frame.end = end;
            frame.need = need;
            frame.reserved = reserved;
            frame.mark = run.top;
            frame.state = 0;
        }

        private void pop() {
            run.undo(stack[depth].mark);
            if (--depth < 0) exhausted = done = true;
        }
    }

    private static final class MaterialFrame {
        boolean advance, deferredCapacity;
        int position, pattern, end, mark, state;
        long need, times, lower;
        long[] reserved;
    }
}
