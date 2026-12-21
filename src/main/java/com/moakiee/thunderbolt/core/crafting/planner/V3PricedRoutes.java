package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.Arrays;
import java.util.IdentityHashMap;

/** Single-producer proposals on a cyclic ordinary closure. Only replayed DAGs escape the search. */
final class V3PricedRoutes<K> {
    private static final int MAX_DEPTH = 96;
    private static final int MAX_ALTERNATIVES = 32;
    private static final int MAX_PASSES = 10;
    private static final int SMALL_ORDER_LIMIT = 64;
    private static final int WIDE_GROUP_SIZE = 256;
    private final CraftGraph<K> graph;
    private final PrimaryInputIndex<K> index;
    private final CraftPlannerV3.Budget budget;
    private final long amount;
    private final CraftPattern<K>[] routes;
    private final int[] outputs, starts, consumers;
    private final long[] stock, need;
    private final int[] policy, queue, seen, order, active;
    private final long[] demand;
    private final int[] choices = new int[MAX_ALTERNATIVES];
    private final double[] scores = new double[MAX_ALTERNATIVES];
    private final boolean[] pending;
    private final double[] price;
    private int head, tail, size, epoch, length;
    private int operations;
    private boolean exhausted;
    private long cap;
    private boolean compareWithPortfolio;
    private boolean improved;
    private CraftPlan<K> best;

    @SuppressWarnings("unchecked")
    private V3PricedRoutes(CraftGraph<K> graph, PrimaryInputIndex<K> index, long amount,
            CraftPlannerV3.Budget budget) {
        this.graph = graph;
        this.index = index;
        this.amount = amount;
        this.budget = budget;
        int n = index.keys.size();
        routes = new CraftPattern[index.patternCount];
        outputs = index.output();
        starts = new int[n + 1];
        consumers = new int[index.inputCount];
        stock = new long[n];
        need = new long[n];
        policy = new int[n];
        queue = new int[n];
        seen = new int[n];
        order = new int[n];
        active = new int[n];
        demand = new long[n];
        pending = new boolean[n];
        price = new double[n];
    }

    record Proposal<K>(CraftPlan<K> plan, boolean compareWithPortfolio) {}

    static <K> Proposal<K> tryPlan(CraftGraph<K> graph, PrimaryInputIndex<K> index, long amount,
            CraftPlannerV3.Budget budget) {
        if (!budget.spend(index.keys.size() + (index.inputCount + index.patternCount) / 16)) return null;
        var search = new V3PricedRoutes<>(graph, index, amount, budget);
        if (!search.compile()) return null;
        search.solve();
        return search.best == null ? null : new Proposal<>(search.best, search.compareWithPortfolio);
    }

    private boolean compile() {
        for (int k = 0; k < stock.length; k++) {
            PlanningCancellation.check();
            K key = index.keys.get(k);
            stock[k] = graph.ordinaryStock(key);
            if (stock[k] >= Sat.SAT) return false;
            int p = index.patternStarts[k];
            var options = graph.patternsFor(key);
            for (int r = 0; r < options.size(); r++) {
                if ((p & 2047) == 0) PlanningCancellation.check();
                var route = options.get(r);
                if (route.outputAmount() >= Sat.SAT || !route.executionSlots().isEmpty()) return false;
                routes[p++] = route;
            }
        }
        for (int i = 0; i < index.inputCount; i++) starts[index.inputKeys[i]]++;
        for (int i = 1; i < stock.length; i++) starts[i] += starts[i - 1];
        starts[stock.length] = index.inputCount;
        for (int p = routes.length - 1; p >= 0; p--) {
            if ((p & 2047) == 0) PlanningCancellation.check();
            // A unit tag edge forwards the queued price. Keep scaled bindings
            // on the general path and preserve the original consumer order.
            var route = routes[p];
            int edge = route.executionCost() == 0 && route.inputs().getFirst().amount() == 1 ? ~p : p;
            for (int s = index.inputStarts[p]; s < index.inputStarts[p + 1]; s++)
                consumers[--starts[index.inputKeys[s]]] = edge;
        }
        return true;
    }

    // UNIT amortizes all output, BATCH rounds each input to its producer's batch.
    // SINGLE pays for a full firing, CAPPED credits only a bounded share of its yield.
    private enum Model { UNIT, BATCH, SINGLE, CAPPED }

    private void solve() {
        long net = amount - stock[0];
        boolean stocked = false, buffered = false;
        for (int k = 1; k < stock.length; k++) {
            if (stock[k] == 0) continue;
            stocked = true;
            buffered |= index.patternStarts[k] < index.patternStarts[k + 1];
        }
        // Small orders pay for every rounded input. Broad supplier groups can hide
        // a cheaper combination behind a more expensive first substitution.
        if (net <= SMALL_ORDER_LIMIT) {
            search(Model.SINGLE, 1);
            search(Model.BATCH, 1);
            if (!stocked && best != null && widePolicy()) {
                compareWithPortfolio = true;
                cap = 4;
                search(Model.CAPPED, 1);
            }
        } else {
            // Price plentiful inputs first. A stock-free policy still draws partial
            // inventory during evaluation and can supply the remaining deficit.
            if (buffered) {
                search(Model.UNIT, net);
                search(Model.BATCH, net);
                if (best == null) {
                    search(Model.UNIT, 0);
                    // A stock-free policy can miss a cheaper stocked subassembly.
                    // Keep the second search bounded to a compact witness.
                    compareWithPortfolio = best != null && best.firings().size() <= MAX_ALTERNATIVES;
                } else {
                    compareWithPortfolio = best.firings().size() > 2 && !improved;
                }
                if (best != null) return;
            }
            cap = (long) Math.sqrt(net);
            search(Model.CAPPED, Long.MAX_VALUE);
            search(Model.UNIT, Long.MAX_VALUE);
            search(Model.BATCH, Long.MAX_VALUE);
        }
    }

    private boolean widePolicy() {
        for (var route : best.firings().keySet())
            if (graph.patternsFor(route.output()).size() > WIDE_GROUP_SIZE) return true;
        return false;
    }

    private void search(Model model, long threshold) {
        if (exhausted) return;
        Arrays.fill(price, Double.POSITIVE_INFINITY);
        Arrays.fill(policy, -1);
        for (int k = 1; k < stock.length; k++) {
            if (threshold > 0 && stock[k] > 0
                    && (stock[k] >= threshold || index.patternStarts[k] == index.patternStarts[k + 1])) {
                price[k] = 0;
                enqueue(k);
            }
        }
        for (int p = 0; p < routes.length; p++) {
            if ((p & 2047) == 0) PlanningCancellation.check();
            if (index.inputStarts[p] == index.inputStarts[p + 1]) relax(p, model);
        }
        while (size > 0 && !exhausted) {
            int key = queue[head];
            if (++head == queue.length) head = 0;
            size--;
            pending[key] = false;
            if (!charge(1 + starts[key + 1] - starts[key])) return;
            for (int i = starts[key]; i < starts[key + 1] && !exhausted; i++) {
                if ((i & 2047) == 0) PlanningCancellation.check();
                int edge = consumers[i];
                if (edge >= 0) relax(edge, model);
                else {
                    int producer = policy[key];
                    double cost = price[key];
                    if (model == Model.BATCH && producer >= 0) cost *= routes[producer].outputAmount();
                    offer(~edge, cost);
                }
            }
        }
        if (exhausted || policy[0] < 0) return;
        long total = evaluate();
        if (total == Sat.SAT) return;
        improve(total);
    }

    // Charge blocks of primitive adjacency visits, including cycle checks and rejected reroutes.
    private boolean charge(int steps) {
        operations += steps;
        if (operations >= 1024) {
            PlanningCancellation.check();
            if (!budget.spend(operations / 32)) exhausted = true;
            operations %= 32;
        }
        return !exhausted;
    }

    private void enqueue(int key) {
        if (pending[key]) return;
        queue[tail] = key;
        if (++tail == queue.length) tail = 0;
        size++;
        pending[key] = true;
    }

    private double batchCost(int p, Model model) {
        var route = routes[p];
        double cost = route.executionCost();
        int slot = index.inputStarts[p];
        var inputs = route.inputs();
        for (int i = 0; i < inputs.size(); i++) {
            int input = index.inputKeys[slot++];
            if (!Double.isFinite(price[input])) return Double.POSITIVE_INFINITY;
            long quantity = inputs.get(i).amount();
            if (model == Model.BATCH && policy[input] >= 0) {
                long output = routes[policy[input]].outputAmount();
                cost += price[input] * output * Sat.ceilDiv(quantity, output);
            } else cost += price[input] * quantity;
        }
        return cost;
    }

    private void relax(int p, Model model) {
        int key = outputs[p];
        if (price[key] == 0) return;
        double cost = batchCost(p, model);
        if (model == Model.CAPPED) cost /= Math.min(cap, routes[p].outputAmount());
        else if (model != Model.SINGLE) cost /= routes[p].outputAmount();
        offer(p, cost);
    }

    private void offer(int p, double cost) {
        int key = outputs[p];
        if (!(cost < price[key] - 1e-10)) return;
        // Reject self-financing conversions before they propagate a cyclic price.
        int previous = policy[key];
        policy[key] = p;
        if (previous >= 0 && previous != p) {
            epoch++;
            length = 0;
            if (!visit(key, 0)) {
                policy[key] = previous;
                return;
            }
        }
        price[key] = cost;
        enqueue(key);
    }

    private boolean visit(int key, int depth) {
        if (seen[key] == epoch) return true;
        if (seen[key] == -epoch || depth >= MAX_DEPTH) return false;
        seen[key] = -epoch;
        int p = policy[key];
        if (p >= 0) {
            if (!charge(1 + index.inputStarts[p + 1] - index.inputStarts[p])) return false;
            for (int s = index.inputStarts[p]; s < index.inputStarts[p + 1]; s++)
                if (!visit(index.inputKeys[s], depth + 1)) return false;
        }
        seen[key] = epoch;
        need[key] = 0;
        order[length++] = key;
        return true;
    }

    /** Recompute sibling demand before rounding. A substitution can remove a whole branch. */
    private long evaluate() {
        length = 0;
        epoch++;
        if (!visit(0, 0)) return Sat.SAT;
        need[0] = amount;
        long cost = 0;
        for (int i = length - 1; i >= 0; i--) {
            int key = order[i];
            if (need[key] >= Sat.SAT) return Sat.SAT;
            long deficit = need[key] - stock[key];
            if (deficit <= 0) continue;
            int p = policy[key];
            if (p < 0) return Sat.SAT;
            var route = routes[p];
            long batches = Sat.ceilDiv(deficit, route.outputAmount());
            cost = Sat.add(cost, Sat.mul(batches, route.executionCost()));
            int slot = index.inputStarts[p];
            var inputs = route.inputs();
            for (int j = 0; j < inputs.size(); j++) {
                int input = index.inputKeys[slot++];
                need[input] = Sat.add(need[input], Sat.mul(batches, inputs.get(j).amount()));
            }
        }
        return cost;
    }

    private void improve(long total) {
        for (int pass = 0; pass < MAX_PASSES; pass++) {
            if (total >= Sat.SAT || exhausted) return;
            int count = length;
            for (int i = 0; i < count; i++) {
                active[i] = order[i];
                demand[i] = need[order[i]] - stock[order[i]];
            }
            int replace = -1;
            for (int i = count - 1; i >= 0 && !exhausted; i--) {
                int key = active[i];
                if (demand[i] <= 0 || index.patternStarts[key + 1] - index.patternStarts[key] <= 1) continue;
                int current = policy[key];
                int candidates = rank(key, demand[i]);
                for (int j = 0; j < candidates && !exhausted; j++) {
                    policy[key] = choices[j];
                    long cost = evaluate();
                    if (cost < total) {
                        replace = choices[j];
                        total = cost;
                    }
                }
                policy[key] = current;
            }
            if (replace >= 0) policy[outputs[replace]] = replace;
            improved |= replace >= 0;
            if (evaluate() >= Sat.SAT) return;
            if (replace < 0 || pass + 1 == MAX_PASSES) {
                publish();
                return;
            }
        }
    }

    private int rank(int key, long deficit) {
        int count = 0;
        if (!charge(index.patternStarts[key + 1] - index.patternStarts[key])) return 0;
        for (int p = index.patternStarts[key]; p < index.patternStarts[key + 1]; p++) {
            if ((p & 2047) == 0) PlanningCancellation.check();
            if (p == policy[key]) continue;
            long batches = Sat.ceilDiv(deficit, routes[p].outputAmount());
            double score = routes[p].executionCost() * (double) batches;
            int inputSlot = index.inputStarts[p];
            for (var input : routes[p].inputs()) {
                int id = index.inputKeys[inputSlot++];
                long missing = Sat.mul(input.amount(), batches) - stock[id];
                if (missing > 0) score += price[id] * missing;
            }
            if (!Double.isFinite(score)) continue;
            int slot = count;
            while (slot > 0 && scores[slot - 1] > score) slot--;
            if (slot == choices.length) continue;
            count = Math.min(choices.length, count + 1);
            for (int i = count - 1; i > slot; i--) {
                choices[i] = choices[i - 1];
                scores[i] = scores[i - 1];
            }
            scores[slot] = score;
            choices[slot] = p;
        }
        return count;
    }

    private void publish() {
        var counts = new IdentityHashMap<CraftPattern<K>, Long>();
        for (int i = 0; i < length; i++) {
            int key = order[i];
            long deficit = need[key] - stock[key];
            if (deficit <= 0) continue;
            var route = routes[policy[key]];
            counts.put(route, Sat.ceilDiv(deficit, route.outputAmount()));
        }
        var proposal = CraftPlannerV3.replay(graph, counts, index.keys.getFirst(), amount);
        if (proposal != null && (best == null || new PlanImprovement<>(best).improvedCost(proposal) != null))
            best = proposal;
    }
}
