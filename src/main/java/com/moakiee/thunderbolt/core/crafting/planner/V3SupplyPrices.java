package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * Reprice the already indexed primary projection after ordinary pricing failed.
 * A unit of stock is more expensive when the request is large relative to that
 * stockpile. Settling only once gives a DAG even when a bulk recipe lowers the
 * unit price. Prices guide selection only, never a proof or a withdrawal.
 */
final class V3SupplyPrices<K> {
    private static final int ROWS_PER_WORK = 32;
    private static final int MAX_POLICY_DEPTH = 64;
    private final ConsumptionIndex<K> index;
    private final Map<CraftPattern<K>, CraftPattern<K>> originals;
    private final CraftGraph<K> graph;
    private final int root;
    private final long amount;
    private final long[] stock;
    private final double[] prices;
    private final int[] waiting, via, order;
    private final boolean[] settled;
    private final V3PriceQueue queue;
    private int size;
    private boolean[] exhausted;
    private long[] lastDemand;
    private double quotedCost;
    private boolean revised;

    private V3SupplyPrices(CraftGraph<K> graph, ConsumptionIndex<K> index, K target, long amount,
            Map<CraftPattern<K>, CraftPattern<K>> originals, long[] inventory) {
        this.index = index;
        this.originals = originals;
        this.graph = graph;
        this.amount = amount;
        root = index.keyId(target);
        int n = index.keys.size();
        stock = inventory;
        prices = new double[n];
        settled = new boolean[n];
        order = new int[n];
        via = new int[n];
        queue = new V3PriceQueue(prices, via);
        waiting = new int[index.patterns.size()];
    }

    static <K> CraftPlan<K> recoverIndexed(CraftGraph<K> graph, ConsumptionIndex<K> index,
            K target, long amount, long[] inventory, CraftPlannerV3.Budget budget) {
        return recover(graph, index, Map.of(), target, amount, null, inventory, null, budget,
                null, Coverage.COMPLETE);
    }

    static <K> CraftPlan<K> recover(CraftGraph<K> graph, ConsumptionIndex<K> index,
            Map<CraftPattern<K>, CraftPattern<K>> originals, K target, long amount, CraftPlan<K> incumbent,
            long[] inventory, BiConsumer<Long, CraftPlan<K>> partial, CraftPlannerV3.Budget budget) {
        return recover(graph, index, originals, target, amount, incumbent, inventory, partial, budget, null);
    }

    static <K> CraftPlan<K> recover(CraftGraph<K> graph, ConsumptionIndex<K> index,
            Map<CraftPattern<K>, CraftPattern<K>> originals, K target, long amount, CraftPlan<K> incumbent,
            long[] inventory, BiConsumer<Long, CraftPlan<K>> partial, CraftPlannerV3.Budget budget, boolean[] supplied) {
        return recover(graph, index, originals, target, amount, incumbent, inventory, partial, budget,
                supplied, Coverage.UNKNOWN);
    }

    // REOPENABLE is a shortlist with a second search ready to use the
    // remaining work. STOCK_ONLY checks a warm index with no autonomous
    // sources, leaving omitted suppliers to the independent wider search.
    enum Coverage { COMPLETE, UNKNOWN, SHORTLISTED, REOPENABLE, STOCK_ONLY }

    static <K> CraftPlan<K> recover(CraftGraph<K> graph, ConsumptionIndex<K> index,
            Map<CraftPattern<K>, CraftPattern<K>> originals, K target, long amount, CraftPlan<K> incumbent,
            long[] inventory, BiConsumer<Long, CraftPlan<K>> partial, CraftPlannerV3.Budget budget,
            boolean[] supplied, Coverage coverage) {
        boolean completeIndex = coverage == Coverage.COMPLETE;
        boolean stockOnly = coverage == Coverage.STOCK_ONLY;
        int n = index.keys.size();
        if (inventory == null) {
            if (!budget.spend(n)) return incumbent;
            inventory = new long[n];
            for (int k = 0; k < n; k++) {
                if ((k & 255) == 0) PlanningCancellation.check();
                inventory[k] = graph.ordinaryStock(index.keys.get(k));
            }
        }
        boolean quoteStock = V3PriceClosure.covers(index, inventory, target, amount, supplied, budget);
        if (budget.refused || !quoteStock && incumbent != null) return incumbent;
        // Charge flat array scans once per pass. Heap settlement ends at the
        // requested key and pays per visited key, not for the unvisited tail.
        int work = Java17Compat.ceilDiv(n + index.patterns.size() + index.needKey.length, ROWS_PER_WORK);
        if (work > budget.remaining() || !budget.spend(work)) return incumbent;
        var search = new V3SupplyPrices<>(graph, index, target, amount, originals, inventory);
        long need = amount - search.stock[search.root];
        if (need <= 0) return incumbent;
        if (stockOnly && (!search.coversFromStock(budget) || !budget.spend(work))) return incumbent;
        // A shortage in the projected lots does not disqualify a different
        // supplier in the full graph. Skip finite repricing and expand the
        // independently producible routes before dividing the remaining bill.
        if (!quoteStock) return search.extend(target, partial, budget, completeIndex,
                coverage == Coverage.REOPENABLE ? work : 0);
        boolean split = incumbent == null
                && index.producerStart[search.root + 1] - index.producerStart[search.root] > 1;
        // First give competing final batches the chance to share cheap inventory.
        // If exact rounding exhausts it, stop quoting that stock as a complete source.
        // Value a whole stockpile against the cost of serving this request.
        // Until there is a quote, use one execution per outstanding item.
        double weight = incumbent == null ? need : Math.max(need, incumbent.executionCount().doubleValue());
        if (!search.price(weight, budget)) {
            // The complete index already considered every primary producer with stock enabled.
            if (stockOnly || completeIndex || incumbent != null || budget.refused
                    || work > budget.remaining() || !budget.spend(work))
                return incumbent;
            return search.extend(target, partial, budget, false, 0);
        }
        var plan = search.allocate(target, budget);
        // Continue the existing queue only if the first integer bill failed.
        // A successful offer never pays for unrelated, higher-priced options.
        if (plan == null && split && !budget.refused) {
            // Bound the queue tail and local batch model together. Keep work for
            // repricing even when unrelated offers fill a large index.
            var splitBudget = budget.slice(budget.remaining() / 2);
            if (search.settle(true, splitBudget)) plan = search.split(target, splitBudget);
        }
        if (incumbent != null) {
            var best = plan != null && new PlanImprovement<>(incumbent).improvedCost(plan) != null ? plan : incumbent;
            // This is the last comparison for a verified incumbent. Its
            // parent already reserved work for the other supply searches.
            search.size = 0;
            if (budget.spend(Java17Compat.ceilDiv(search.stock.length, ROWS_PER_WORK))
                    && search.revise(search.root, new byte[search.stock.length], budget, 0) && search.revised) {
                var alternative = search.allocate(target, budget);
                if (alternative != null && new PlanImprovement<>(best).improvedCost(alternative) != null)
                    return alternative;
            }
            return best;
        }
        if (plan != null) return plan;
        var scarce = search.exhausted;
        var firstDemand = search.lastDemand;
        if (scarce != null && work <= budget.remaining() && budget.spend(work)
                && search.price(Math.max(search.quotedCost, weight), budget)) plan = search.allocate(target, budget);
        if (stockOnly && plan == null) return null;
        // Only a deliberately truncated frontier is known to have omitted suppliers.
        // Give them a chance before repeatedly raising prices on a lossy projection.
        boolean expandFirst = coverage == Coverage.SHORTLISTED || coverage == Coverage.REOPENABLE;
        if (!expandFirst && plan == null && scarce != null && !budget.refused)
            plan = search.reprice(target, scarce, firstDemand, Math.max(search.quotedCost, weight), work, budget);
        if (plan == null && !budget.refused && work <= budget.remaining() && budget.spend(work))
            plan = search.extend(target, partial, budget, completeIndex, 0);
        if (expandFirst && plan == null && scarce != null && !budget.refused) {
            var rounds = partial == null ? budget : budget.slice(budget.remaining() - n);
            plan = search.reprice(target, scarce, firstDemand, Math.max(search.quotedCost, weight), work, rounds);
        }
        if (plan == null || scarce == null) return plan;
        return search.refine(target, plan, scarce, weight, work, budget.slice(budget.remaining() / 2));
    }

    // Charging every inventory pile for the whole order can overprice a
    // cheap route with no contention. Once delivery is secure, reprice only
    // the actually exhausted items. Each rejected allocation removes at
    // least one stock-only offer. A cutoff leaves the incumbent intact.
    private CraftPlan<K> refine(K target, CraftPlan<K> incumbent, boolean[] excluded, double weight,
            int work, CraftPlannerV3.Budget budget) {
        while (work <= budget.remaining() && budget.spend(work)) {
            exhausted = excluded;
            if (!price(weight, budget)) break;
            var candidate = allocate(target, budget);
            if (candidate != null)
                return new PlanImprovement<>(incumbent).improvedCost(candidate) == null ? incumbent : candidate;
            if (exhausted == null || budget.refused) break;
            boolean changed = false;
            for (int k = 0; k < excluded.length; k++) {
                if ((k & 255) == 0) PlanningCancellation.check();
                if (!exhausted[k] || excluded[k]) continue;
                excluded[k] = true;
                changed = true;
            }
            if (!changed) break;
        }
        return incumbent;
    }

    // A high unit price can still yield a cheaper bulk output after its early offer settled.
    // Check the best late offer and its original fallback on the selected subgraph only.
    // Completed dependencies stay closed, even when a sibling rejects a cyclic substitution.
    private boolean revise(int k, byte[] state, CraftPlannerV3.Budget budget, int depth) {
        if (state[k] != 0) return state[k] == 2;
        if (!settled[k] || depth >= MAX_POLICY_DEPTH || budget.refused) return false;
        PlanningCancellation.check();
        state[k] = 1;
        if (via[k] >= 0) {
            int first = index.producerStart[k], last = index.producerStart[k + 1];
            if (!budget.spend(1 + last - first)) return false;
            int pick = via[k];
            double best = Double.POSITIVE_INFINITY;
            for (int i = first; i < last; i++) {
                int p = index.producer[i];
                int slots = index.useStart[p + 1] - index.useStart[p];
                if (slots >= ROWS_PER_WORK && !budget.spend(slots / ROWS_PER_WORK)) return false;
                double cost = index.executionCost[p];
                for (int a = index.useStart[p]; a < index.useStart[p + 1]; a++) {
                    if ((a & 255) == 0) PlanningCancellation.check();
                    int from = index.useKey[a];
                    if (!settled[from] || state[from] == 1) {
                        cost = Double.POSITIVE_INFINITY;
                        break;
                    }
                    cost += index.useAmount[a] * prices[from];
                }
                cost /= Math.min(amount, index.outAmount[p]);
                if (cost < best) {
                    pick = p;
                    best = cost;
                }
            }
            if (pick != via[k] && expand(pick, state, budget, depth)) {
                via[k] = pick;
                revised = true;
            } else if (!expand(via[k], state, budget, depth)) {
                state[k] = 0;
                return false;
            }
        }
        state[k] = 2;
        order[size++] = k;
        return true;
    }

    private boolean expand(int p, byte[] state, CraftPlannerV3.Budget budget, int depth) {
        for (int i = index.useStart[p]; i < index.useStart[p + 1]; i++)
            if (!revise(index.useKey[i], state, budget, depth + 1)) return false;
        return !budget.refused;
    }

    // Penalize relative pressure quadratically. The same bill in different
    // units produces the same multiplier. If an identical draw survives a
    // price increase, double the log premium to bracket the next alternative.
    static double raise(double base, double price, long demand, long stock, long previous) {
        if (stock <= 0 || demand <= stock || !(base > 0) || !Double.isFinite(base)) return price;
        double pressure = 1 + (double) demand / stock;
        double factor = pressure * pressure;
        if (previous == demand) factor = Math.max(factor, price / base);
        double cap = Math.min(Double.MAX_VALUE, base * Sat.SAT);
        return Math.max(price, Math.min(cap, Math.max(price, base) * factor));
    }

    // Multiplicative stock-pressure repricing on the already indexed primary graph.
    // Unlike hard exclusion, finite raised prices keep mandatory low-volume leaves
    // usable while steering high-consumption branches onto alternative stocked routes.
    private CraftPlan<K> reprice(K target, boolean[] scarce, long[] firstDemand, double baseWeight,
            int work, CraftPlannerV3.Budget budget) {
        // A saturated allocation may stop after discovering a shortage
        // but before computing the complete bill.
        if (firstDemand == null || exhausted != null && lastDemand == null) return null;
        double weight = Double.isFinite(baseWeight) && baseWeight > 0 ? baseWeight : Math.max(1.0, amount);
        var stockPrice = new double[stock.length];
        for (int k = 0; k < stock.length; k++) {
            if ((k & 255) == 0) PlanningCancellation.check();
            double base = k != root && stock[k] > 0 ? weight / stock[k] : Double.POSITIVE_INFINITY;
            stockPrice[k] = scarce[k] ? raise(base, base, firstDemand[k], stock[k], 0) : base;
            // A failed hard exclusion can leave the first bill in place. Charge it once.
            if (exhausted != null && exhausted != scarce && exhausted[k]) {
                scarce[k] = true;
                stockPrice[k] = raise(base, stockPrice[k], lastDemand[k], stock[k], firstDemand[k]);
            }
        }
        // A changing bottleneck can cycle through many different bills.
        // Allow one full repricing per doubling of the indexed search space.
        long width = (long) index.patterns.size() + stock.length;
        for (; width > 0 && work <= budget.remaining() && budget.spend(work); width >>>= 1) {
            long[] previous = lastDemand;
            if (!priceCustom(stockPrice, budget)) break;
            var candidate = allocate(target, budget);
            if (candidate != null) return candidate;
            if (exhausted == null || lastDemand == null || budget.refused) break;
            boolean raised = false;
            for (int k = 0; k < exhausted.length; k++) {
                if ((k & 255) == 0) PlanningCancellation.check();
                if (!exhausted[k]) continue;
                scarce[k] = true;
                if (!Double.isFinite(stockPrice[k])) continue;
                double next = raise(weight / stock[k], stockPrice[k], lastDemand[k], stock[k],
                        previous == null ? 0 : previous[k]);
                raised |= next > stockPrice[k];
                stockPrice[k] = next;
            }
            if (!raised) break;
        }
        return null;
    }

    private void offer(int p, double inputCost) {
        int key = index.out[p];
        double denom = key == root ? Math.min(amount, index.outAmount[p]) : index.outAmount[p];
        double price = (index.executionCost[p] + inputCost) / denom;
        queue.offer(key, p, price);
    }

    private int initWaiting(int p) {
        int wait = index.needStart[p + 1] - index.needStart[p];
        if (wait > 0) {
            for (int i = index.useStart[p], end = index.useStart[p + 1]; i < end; i++) {
                int in = index.useKey[i];
                if (index.producerStart[in] == index.producerStart[in + 1] && stock[in] < index.useAmount[i])
                    return -1;
            }
        }
        return wait;
    }

    // Quote all reachable inputs, including those outside the cheapest root
    // policy. The result belongs to one stock snapshot and one probe.
    static <K> V3SupplyPrices<K> quoteInputs(CraftGraph<K> graph, ConsumptionIndex<K> index, K target,
            long amount, long[] stock, double weight, CraftPlannerV3.Budget budget) {
        int width = index.keys.size() + index.patterns.size() + index.needKey.length;
        if (!budget.spend(Java17Compat.ceilDiv(width, ROWS_PER_WORK))) return null;
        var search = new V3SupplyPrices<>(graph, index, target, amount, Map.of(), stock);
        search.price(weight, budget, true);
        return budget.refused ? null : search;
    }

    double unitCost(int key) { return prices[key]; }

    CraftPattern<K> supplier(int key) {
        return !settled[key] || via[key] < 0 ? null : original(via[key]);
    }

    void discountLots(CraftPlannerV3.Budget budget) {
        relax(budget, true);
    }

    private boolean price(double weight, CraftPlannerV3.Budget budget) {
        return price(weight, budget, false);
    }

    private boolean price(double weight, CraftPlannerV3.Budget budget, boolean all) {
        Arrays.fill(settled, false);
        queue.reset();
        size = 0;
        for (int k = 0; k < stock.length; k++) {
            if ((k & 255) == 0) PlanningCancellation.check();
            if (!Double.isFinite(weight) || k == root || exhausted != null && exhausted[k] || stock[k] <= 0) continue;
            queue.offer(k, -1, weight / stock[k]);
        }
        for (int p = 0; p < waiting.length; p++) {
            if ((p & 255) == 0) PlanningCancellation.check();
            int wait = initWaiting(p);
            waiting[p] = wait;
            if (wait == 0) offer(p, 0);
        }
        return settle(all, budget);
    }

    private boolean priceCustom(double[] stockPrice, CraftPlannerV3.Budget budget) {
        Arrays.fill(settled, false);
        queue.reset();
        size = 0;
        for (int k = 0; k < stock.length; k++) {
            if ((k & 255) == 0) PlanningCancellation.check();
            if (k == root || stock[k] <= 0) continue;
            double p = stockPrice[k];
            if (!Double.isFinite(p)) continue;
            queue.offer(k, -1, p);
        }
        for (int p = 0; p < waiting.length; p++) {
            if ((p & 255) == 0) PlanningCancellation.check();
            int wait = initWaiting(p);
            waiting[p] = wait;
            if (wait == 0) offer(p, 0);
        }
        return settle(false, budget);
    }

    // Specialization of V3PriceClosure.covers for an ordinary, entirely
    // stock-dependent projection. The first propagation already built all
    // consumer edges. Reuse the pricing buffers and settle the largest lots
    // first (negative units in the min-heap). The next price() resets them.
    private boolean coversFromStock(CraftPlannerV3.Budget budget) {
        queue.reset();
        for (int k = 0; k < stock.length; k++) {
            if ((k & 255) == 0) PlanningCancellation.check();
            if (k != root && stock[k] > 0) queue.offer(k, k, -(double) stock[k]);
        }
        for (int p = 0; p < waiting.length; p++) {
            if ((p & 255) == 0) PlanningCancellation.check();
            waiting[p] = index.useStart[p + 1] - index.useStart[p];
        }
        return settle(false, budget, new double[stock.length]);
    }

    private boolean settle(boolean split, CraftPlannerV3.Budget budget) {
        return settle(split, budget, null);
    }

    private boolean settle(boolean split, CraftPlannerV3.Budget budget, double[] bestLot) {
        var topology = index.fullTopology();
        double covered = stock[root];
        int visits = 0;
        while (!queue.isEmpty()) {
            if ((++visits & 255) == 0) PlanningCancellation.check();
            int k = queue.remove();
            if (!budget.spend()) return false;
            settled[k] = true;
            order[size++] = k;
            if (k == root && !split) break;
            for (int a = topology.consumerStart()[k]; a < topology.consumerStart()[k + 1]; a++) {
                if ((++visits & 255) == 0) PlanningCancellation.check();
                int p = topology.patterns()[topology.consumer()[a]];
                if (settled[index.out[p]] || --waiting[p] != 0) continue;
                if (bestLot != null) {
                    covered += offerLot(p, bestLot);
                    if (covered >= amount) return true;
                    continue;
                }
                double cost = 0;
                for (int i = index.useStart[p]; i < index.useStart[p + 1]; i++) {
                    if ((++visits & 255) == 0) PlanningCancellation.check();
                    cost += index.useAmount[i] * prices[index.useKey[i]];
                }
                offer(p, cost);
            }
        }
        return settled[root];
    }

    // A tag and its member can quote the same units. Credit only the
    // strongest conversion per limiting pile at the root. This estimate
    // only schedules a quote. Allocation and replay still check every draw.
    private double offerLot(int p, double[] bestLot) {
        int origin = -1;
        double batches = Double.POSITIVE_INFINITY;
        for (int i = index.useStart[p]; i < index.useStart[p + 1]; i++) {
            if ((i & 255) == 0) PlanningCancellation.check();
            int k = index.useKey[i];
            double capacity = Math.floor(-prices[k] / index.useAmount[i]);
            if (capacity < batches) {
                batches = capacity;
                origin = via[k];
            }
        }
        if (origin < 0 || batches <= 0) return 0;
        int out = index.out[p];
        double units = batches * index.outAmount[p];
        if (out != root) {
            queue.offer(out, origin, -(stock[out] + units));
            return 0;
        }
        double previous = bestLot[origin];
        if (units <= previous) return 0;
        bestLot[origin] = units;
        return units - previous;
    }

    private CraftPattern<K> original(int p) {
        var projection = index.patterns.get(p);
        return originals.getOrDefault(projection, projection);
    }

    private CraftPlan<K> allocate(K target, CraftPlannerV3.Budget budget) {
        var counts = new IdentityHashMap<CraftPattern<K>, Long>();
        var demand = new long[stock.length];
        demand[root] = amount;
        return allocate(target, amount, budget, demand, counts, false);
    }

    private CraftPlan<K> allocate(K target, long quantity, CraftPlannerV3.Budget budget, long[] demand,
            IdentityHashMap<CraftPattern<K>, Long> counts, boolean bindAvailable) {
        exhausted = null;
        lastDemand = null;
        quotedCost = 0;
        for (int i = size - 1; i >= 0; i--) {
            if ((i & 255) == 0) PlanningCancellation.check();
            int k = order[i];
            if (demand[k] <= stock[k]) continue;
            if (via[k] < 0) {
                if (exhausted == null) exhausted = new boolean[stock.length];
                exhausted[k] = true;
                continue;
            }
            var route = original(via[k]);
            long need = demand[k] - stock[k];
            if (bindAvailable && route.executionCost() == 0) {
                need = bindStock(k, need, counts, demand, budget);
                if (budget.refused) return null;
                if (need == 0) continue;
            }
            long times = Sat.ceilDiv(need, route.outputAmount());
            if (counts.merge(route, times, Sat::add) >= Sat.SAT) return null;
            quotedCost += (double) times * route.executionCost();
            var inputs = route.inputs();
            for (int s = 0, nSlots = inputs.size(); s < nSlots; s++) {
                if ((s & 255) == 255) PlanningCancellation.check();
                var slot = inputs.get(s);
                int input = index.keyId(slot.key());
                demand[input] = Sat.add(demand[input], Sat.mul(slot.amount(), times));
                if (demand[input] >= Sat.SAT) return null;
            }
        }
        if (exhausted != null) {
            lastDemand = demand;
            return null;
        }
        return replay(graph, counts, target, quantity, budget);
    }

    // A sufficient condition for an input to need inventory in the
    // stock-free projection. Grow a set containing one prerequisite of
    // every route into the set. Even with every outside input available
    // there is no first firing. Failure to find a set says nothing.
    private boolean needsStock(K target, CraftPlannerV3.Budget budget) {
        route: for (var p : graph.patternsFor(target)) {
            PlanningCancellation.check();
            if (!budget.spend(1 + p.inputs().size())) return false;
            // A single closed input suffices to block an unlimited lot.
            // Test short supplier lists first, as in the recursive closure.
            // A wide sibling can otherwise spend this pass by itself.
            var inputs = p.inputs();
            if (inputs.size() > 1) {
                int levels = Integer.SIZE - Integer.numberOfLeadingZeros(inputs.size() - 1);
                if (!budget.spend((int) Java17Compat.ceilDiv((long) inputs.size() * levels, ROWS_PER_WORK))) return false;
                inputs = new ArrayList<>(inputs);
                inputs.sort(Comparator.comparingInt(in -> graph.patternsFor(in.key()).size()));
            }
            for (var in : inputs) {
                int id = index.keyId(in.key());
                if (id >= 0 && settled[id]) continue;
                if (closed(in.key(), target, budget)) continue route;
                if (budget.refused) return false;
            }
            return false;
        }
        return true;
    }

    private boolean closed(K key, K target, CraftPlannerV3.Budget budget) {
        var seen = new HashSet<K>();
        var keys = new ArrayList<K>();
        seen.add(target);
        seen.add(key);
        keys.add(key);
        for (int at = 0; at < keys.size(); at++) {
            PlanningCancellation.check();
            var routes = graph.patternsFor(keys.get(at));
            if (!budget.spend(1 + routes.size())) return false;
            for (var p : routes) {
                if (!budget.spend(p.inputs().size())) return false;
                K dependency = null;
                int fewest = Integer.MAX_VALUE;
                for (var in : p.inputs()) {
                    K input = in.key();
                    if (seen.contains(input)) {
                        dependency = input;
                        break;
                    }
                    int id = index.keyId(input);
                    if (id >= 0 && settled[id]) continue;
                    int degree = graph.patternsFor(input).size();
                    if (degree < fewest) {
                        fewest = degree;
                        dependency = input;
                    }
                }
                if (dependency == null) return false;
                if (seen.add(dependency)) keys.add(dependency);
            }
        }
        return true;
    }

    // Separate unlimited production from inventory. A failed offer can mean
    // either that a producer was left out or that several finite lots must mix.
    private CraftPlan<K> extend(K target, BiConsumer<Long, CraftPlan<K>> partial, CraftPlannerV3.Budget budget,
            boolean completeIndex, int checkWork) {
        if (price(Double.POSITIVE_INFINITY, budget)) return allocate(target, budget);
        if (budget.refused) return null;
        // Do not spend the last stock scan chasing missing suppliers when
        // the host also accepts a reduced order. Unused work stays shared.
        int reserve = partial == null ? 0 : Math.min(stock.length, budget.remaining() / 2);
        var connection = reserve == 0 ? budget : budget.slice(budget.remaining() - reserve);
        // If every final route needs finite stock, extra suppliers can
        // still help the mix, but cannot close the entire order. Limit
        // exploration to one more pass over the indexed materials.
        if (checkWork > 0 && needsStock(target, budget.slice(checkWork)))
            connection = budget.slice(stock.length);
        var added = completeIndex ? new LinkedHashMap<K, CraftPattern<K>>() : V3PriceClosure.connect(graph, target, key -> {
            int i = index.keyId(key);
            return i >= 0 && settled[i] ? prices[i] : Double.POSITIVE_INFINITY;
        }, connection);
        if (added == null) return null;

        long quantity = amount;
        var counts = new IdentityHashMap<CraftPattern<K>, Long>();
        var outside = new HashMap<K, Long>();
        boolean mixed = !added.containsKey(target);
        if (mixed) {
            var residual = V3PriceClosure.distribute(graph, target, amount, key -> {
                int i = index.keyId(key);
                return i >= 0 && settled[i] || added.containsKey(key);
            }, budget);
            if (residual == null || residual.amount() < amount && partial == null) return null;
            quantity = residual.amount();
            counts = residual.counts();
        } else outside.put(target, amount);

        // Charge each common input once, including demand that was removed
        // from the finite model. Keep its reservations ahead of optional tags.
        long[] demand = new long[stock.length];
        for (var entry : counts.entrySet()) bill(entry.getKey(), entry.getValue(), demand, outside);
        var addedValues = new ArrayList<>(added.values());
        for (int idx = addedValues.size() - 1; idx >= 0; idx--) {
            var p = addedValues.get(idx);
            PlanningCancellation.check();
            long need = outside.getOrDefault(p.output(), 0L);
            if (need >= Sat.SAT) return null;
            need -= graph.ordinaryStock(p.output());
            if (need <= 0) continue;
            long times = Sat.ceilDiv(need, p.outputAmount());
            counts.put(p, times);
            bill(p, times, demand, outside);
        }
        if (mixed) {
            // Bulk discounts may become visible only after the original
            // settlement. Rebuild the order on the demanded sources alone.
            if (!budget.spend(Java17Compat.ceilDiv(stock.length, ROWS_PER_WORK))) return null;
            relax(budget.slice(budget.remaining() / 2), false);
            size = 0;
            var state = new byte[stock.length];
            for (int k = 0; k < demand.length; k++) {
                if ((k & 255) == 0) PlanningCancellation.check();
                if (settled[k] && demand[k] > 0 && !revise(k, state, budget, 0)) return null;
            }
        }
        var plan = allocate(target, quantity, budget, demand, counts, mixed);
        if (quantity == amount) return plan;
        if (plan != null) partial.accept(quantity, plan);
        return null;
    }

    private void bill(CraftPattern<K> p, long times, long[] demand, Map<K, Long> outside) {
        int slots = 0;
        for (var slot : p.inputs()) {
            if ((++slots & 255) == 0) PlanningCancellation.check();
            int k = index.keyId(slot.key());
            long units = Sat.mul(times, slot.amount());
            if (k >= 0) demand[k] = Sat.add(demand[k], units);
            if (k < 0 || !settled[k]) outside.merge(slot.key(), units, Sat::add);
        }
    }

    // A more expensive ingredient can enable a cheaper bulk conversion after
    // settlement. Propagate a discount only to its consumers. Ignore improvements
    // worth less than one execution on the order. No price authorizes a cycle.
    private void relax(CraftPlannerV3.Budget budget, boolean keepRoutes) {
        var topology = index.fullTopology();
        var dirty = new BitSet(waiting.length);
        var later = new BitSet(waiting.length);
        dirty.set(0, waiting.length);
        int visits = 0;
        while (!dirty.isEmpty()) {
            PlanningCancellation.check();
            for (int p = dirty.length() - 1; p >= 0; p = dirty.previousSetBit(p - 1)) {
                if ((visits++ % ROWS_PER_WORK) == 0 && !budget.spend()) return;
                int k = index.out[p];
                if (!settled[k]) continue;
                double value = index.executionCost[p];
                for (int i = index.useStart[p]; i < index.useStart[p + 1]; i++) {
                    if ((visits++ % ROWS_PER_WORK) == 0 && !budget.spend()) return;
                    value += index.useAmount[i] * prices[index.useKey[i]];
                }
                value /= index.outAmount[p];
                if ((prices[k] - value) * amount < 1) continue;
                prices[k] = value;
                if (keepRoutes) via[k] = p;
                for (int i = topology.consumerStart()[k]; i < topology.consumerStart()[k + 1]; i++) {
                    if ((visits++ % ROWS_PER_WORK) == 0 && !budget.spend()) return;
                    int next = topology.patterns()[topology.consumer()[i]];
                    (next < p ? dirty : later).set(next);
                }
            }
            var done = dirty;
            dirty = later;
            later = done;
            later.clear();
        }
    }

    // Only bind complete physical bundles that are still unclaimed. Leave
    // the remaining demand on the production route, with no synthetic stock.
    private long bindStock(int key, long need, IdentityHashMap<CraftPattern<K>, Long> counts,
            long[] demand, CraftPlannerV3.Budget budget) {
        int first = index.producerStart[key], last = index.producerStart[key + 1];
        if (!budget.spend(1 + last - first)) return need;
        for (int a = first; a < last && need > 0; a++) {
            if ((a & 255) == 0) PlanningCancellation.check();
            var route = original(index.producer[a]);
            if (route.executionCost() != 0 || route.inputs().size() != 1
                    || route.outputAmount() != 1 || !route.byproducts().isEmpty()) continue;
            var slot = route.inputs().get(0);
            int input = index.keyId(slot.key());
            if (input < 0 || input == key || input == root || stock[input] <= demand[input]) continue;
            long taken = Math.min(need, (stock[input] - demand[input]) / slot.amount());
            if (taken <= 0) continue;
            counts.merge(route, taken, Sat::add);
            need -= taken;
            demand[input] += taken * slot.amount();
        }
        return need;
    }

    static <K> CraftPlan<K> replay(CraftGraph<K> graph, Map<CraftPattern<K>, Long> counts,
            K target, long amount, CraftPlannerV3.Budget budget) {
        for (var route : counts.keySet()) {
            if (!budget.spend(1 + route.inputs().size() + route.byproducts().size())) {
                // A replay needs every slot. If the slice stops partway
                // through one route, bill the visited prefix up to the
                // limit independently of identity-map iteration order.
                int rest = budget.remaining();
                if (rest > 0) budget.spend(rest);
                return null;
            }
            if (!V3StockSupport.ordinary(route)) return null;
        }
        if (!CraftPlannerV3.boundedOutputs(counts)) return null;
        var plan = MaterialDagReplay.tryPrimaryPlan(graph, counts, target, amount);
        if (plan == null) return null;
        for (long demand : plan.grossDemand().values()) if (demand >= Sat.SAT) return null;
        return plan;
    }

    /** Mix final batches and stocked tag members. Keep one settled route everywhere else. */
    private CraftPlan<K> split(K target, CraftPlannerV3.Budget budget) {
        var items = new ArrayList<Integer>();
        items.add(root);
        var seen = new BitSet();
        seen.set(root);
        var mixed = new ArrayList<CraftPattern<K>>();
        for (int h = 0; h < items.size(); h++) {
            int k = items.get(h);
            // Only tags can add alternative inputs below the final batches.
            boolean fixed = k != root && !graph.hasTagConversions();
            if (fixed && via[k] < 0) continue;
            int first = fixed ? 0 : index.producerStart[k];
            int last = fixed ? 1 : index.producerStart[k + 1];
            candidate: for (int i = first; i < last; i++) {
                if (!budget.spend()) return null;
                int p = fixed ? via[k] : index.producer[i];
                boolean extra = k != root && p != via[k];
                if (extra && index.executionCost[p] != 0) continue;
                var route = original(p);
                if (!budget.spend(1 + route.inputs().size() + route.byproducts().size())) return null;
                for (int a = index.useStart[p]; a < index.useStart[p + 1]; a++) {
                    int from = index.useKey[a];
                    if (!settled[from] || from == root || extra && stock[from] == 0) continue candidate;
                }
                if (mixed.size() >= V3CandidateBalance.MAX_PATTERNS || !V3StockSupport.ordinary(route)) return null;
                mixed.add(route);
                for (int a = index.useStart[p]; a < index.useStart[p + 1]; a++) {
                    int id = index.useKey[a];
                    if (!seen.get(id)) {
                        if (items.size() >= V3CandidateBalance.MAX_KEYS) return null;
                        seen.set(id);
                        items.add(id);
                    }
                }
            }
        }
        return V3CandidateBalance.allocateBatches(graph, mixed, target, amount, budget, true);
    }
}
