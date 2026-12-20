package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.Arrays;
import java.util.Map;

/**
 * Necessary supply bounds for repeated replenishment probes on one admitted primary closure.
 * The mutable scratch arrays belong to the request. A negative result leaves the probe open.
 */
final class V3CycleSupply<K> {
    private static final int MAX_PASSES = 10;
    private static final int MAX_PRICED_KEYS = 4;
    private static final long PRICE_SCALE = 1L << 24;

    private final PrimaryInputIndex<K> index;
    private final int[] component;
    private final long[] original, stock, available;
    private final long[] initialMass, mass, nextMass;
    private final long[] produced, required;
    private SharedFeed feed;
    private boolean sharedShortage;
    private long targetBatch;
    private long[] prices;

    private V3CycleSupply(PrimaryInputIndex<K> index, int[] component, int count) {
        this.index = index;
        this.component = component;
        int n = index.keys.size();
        original = new long[n];
        stock = new long[n];
        available = new long[n];
        initialMass = new long[count];
        mass = new long[count];
        nextMass = new long[count];
        produced = new long[index.patternCount];
        required = new long[index.inputCount];
    }

    @SuppressWarnings("deprecation")
    static <K> V3CycleSupply<K> compile(CraftGraph<K> graph, PrimaryInputIndex<K> index) {
        PlanningCancellation.check();
        if (index == null || index.hasStatefulInputs || graph.hasByproducts() || graph.hasHostFeedbackSeeds()
                || !graph.seedOnlyKeys().isEmpty()
                || (long) index.keys.size() + index.patternCount + index.inputCount > V3MaterialSearch.MAX_GRAPH_WORK)
            return null;
        int[] component = index.cyclicComponentIds();
        int count = 0;
        for (int id : component) count = Math.max(count, id + 1);
        if (count == 0) return null;
        var bound = new V3CycleSupply<>(index, component, count);
        for (int k = 0; k < component.length; k++) {
            if ((k & 127) == 0) PlanningCancellation.check();
            K item = index.keys.get(k);
            bound.original[k] = graph.stock(item);
            if (bound.original[k] >= Sat.SAT) return null;
            var routes = graph.patternsFor(item);
            int start = index.patternStarts[k];
            if (routes.size() != index.patternStarts[k + 1] - start) return null;
            for (int r = 0; r < routes.size(); r++) {
                int p = start + r;
                if ((p & 255) == 255) PlanningCancellation.check();
                var pattern = routes.get(r);
                if (pattern.hasStatefulInputs() || !pattern.executionSlots().isEmpty()
                        || !pattern.byproducts().isEmpty() || !item.equals(pattern.output())
                        || !CraftPlannerV3.bounded(pattern.exactOutputAmount(), pattern.outputAmount())) return null;
                bound.produced[p] = pattern.outputAmount();
                var inputs = pattern.inputs();
                int first = index.inputStarts[p];
                if (inputs.size() != index.inputStarts[p + 1] - first) return null;
                for (int s = 0; s < inputs.size(); s++) {
                    if ((s & 255) == 255) PlanningCancellation.check();
                    var input = inputs.get(s);
                    if (index.keyId(input.key()) != index.inputKeys[first + s]
                            || !CraftPlannerV3.bounded(input.exactAmount(), input.amount())) return null;
                    bound.required[first + s] = input.amount();
                }
            }
        }
        bound.feed = bound.findSharedFeed();
        return bound;
    }

    private record SharedFeed(int id, long minInput, long maxGain) {}

    /**
     * Find a component that funds every positive net inflow into the target component.
     * Count the whole uncut closure, including alternatives currently out of stock.
     * Unrelated inputs are free in this bound. A missed common input only weakens it.
     */
    private SharedFeed findSharedFeed() {
        int target = component[0];
        if (target < 0 || mass.length < 2) return null;
        int common = -1;
        long minInput = Sat.SAT, maxGain = 0;
        for (int k = 0; k < component.length; k++) {
            if (component[k] != target) continue;
            for (int p = index.patternStarts[k]; p < index.patternStarts[k + 1]; p++) {
                if ((p & 255) == 0) PlanningCancellation.check();
                int source = common;
                long internal = 0, taken = 0;
                for (int s = index.inputStarts[p]; s < index.inputStarts[p + 1]; s++) {
                    if ((s & 255) == 255) PlanningCancellation.check();
                    int other = component[index.inputKeys[s]];
                    if (other == target) internal = Sat.add(internal, required[s]);
                    else if (other >= 0) {
                        if (source < 0) source = other;
                        if (source == other) taken = Sat.add(taken, required[s]);
                    }
                }
                if (produced[p] <= internal) continue;
                if (taken == 0) return null;
                common = source;
                minInput = Math.min(minInput, taken);
                maxGain = Math.max(maxGain, produced[p] - internal);
            }
        }
        return common < 0 ? null : new SharedFeed(common, minInput, maxGain);
    }

    /** Certify the original inventory using only the converged physical supply bound. */
    boolean provesShortage(K target, long amount) {
        return reject(target, amount, Map.of(), false);
    }

    /** True only when separate per-route limits missed the shared shortage on the last check. */
    boolean sharedShortage() { return sharedShortage; }

    boolean reject(K target, long amount, Map<K, Long> supplied) {
        return reject(target, amount, supplied, true);
    }

    private boolean reject(K target, long amount, Map<K, Long> supplied, boolean checkPrices) {
        PlanningCancellation.check();
        sharedShortage = false;
        if (amount <= 0 || amount >= Sat.SAT || !index.keys.getFirst().equals(target)
                || supplied.size() > stock.length) return false;
        System.arraycopy(original, 0, stock, 0, stock.length);
        for (var entry : supplied.entrySet()) {
            if (entry.getKey() == null) return false;
            int k = index.keyId(entry.getKey());
            Long extra = entry.getValue();
            if (k < 0 || extra == null || extra < 0 || extra >= Sat.SAT - stock[k]) return false;
            stock[k] += extra;
        }
        if (stock[0] >= amount) return false;
        Arrays.fill(initialMass, 0);
        for (int k = 0; k < stock.length; k++) {
            int c = component[k];
            if (c >= 0) initialMass[c] = Sat.add(initialMass[c], stock[k]);
        }
        System.arraycopy(stock, 0, available, 0, stock.length);
        System.arraycopy(initialMass, 0, mass, 0, mass.length);
        for (int pass = 0; pass < MAX_PASSES; pass++) {
            boolean changed = propagate();
            if (available[0] >= amount) {
                if (component[0] < 0 || amount <= initialMass[component[0]]) return false;
                boolean price = checkPrices && amount > 1 && targetBatch > 1;
                if (feed == null && !price) return false;
                if (changed) continue;
                sharedShortage = exceedsSharedFeed(amount);
                return sharedShortage || price && violatesPriceBound(amount);
            } else if (!changed) {
                return true;
            }
        }
        return false;
    }

    // Every net inflow spends at least minInput from the same upstream SCC. A return
    // path would put that SCC in the target SCC. The total over all routes therefore
    // cannot exceed its converged mass, even when each route can use any member.
    private boolean exceedsSharedFeed(long amount) {
        if (feed == null || mass[feed.id] >= Sat.SAT) return false;
        long batches = mass[feed.id] / feed.minInput;
        return Sat.mul(batches, feed.maxGain) < amount - initialMass[component[0]];
    }

    /**
     * At a fixed point available[k] bounds the inventory at every execution prefix plus all
     * units of k already withdrawn by other components. This holds initially by construction.
     * Each external input therefore bounds total firings of a route, even if other routes
     * optimistically spend the same stock. Internal inputs need only be present at startup.
     * A component also bounds each member by its initial total plus positive net inflows.
     * In particular recoloring wool can change its key but cannot create a second unit.
     */
    private boolean propagate() {
        targetBatch = 0;
        System.arraycopy(initialMass, 0, nextMass, 0, mass.length);
        boolean changed = false;
        for (int k = stock.length - 1; k >= 0; k--) {
            if ((k & 127) == 0) PlanningCancellation.check();
            int c = component[k];
            long supply = stock[k];
            for (int p = index.patternStarts[k]; p < index.patternStarts[k + 1]; p++) {
                if ((p & 255) == 255) PlanningCancellation.check();
                long times = Sat.SAT;
                long internal = 0;
                for (int s = index.inputStarts[p]; s < index.inputStarts[p + 1]; s++) {
                    if ((s & 255) == 255) PlanningCancellation.check();
                    int input = index.inputKeys[s];
                    long limit = available[input];
                    if (limit < required[s]) {
                        times = 0;
                        break;
                    }
                    if (c >= 0 && component[input] == c) internal = Sat.add(internal, required[s]);
                    else if (limit < Sat.SAT) times = Math.min(times, limit / required[s]);
                }
                if (times == 0 || c >= 0 && internal > mass[c]) continue;
                supply = Sat.add(supply, Sat.mul(times, produced[p]));
                if (c >= 0 && produced[p] > internal) {
                    nextMass[c] = Sat.add(nextMass[c], Sat.mul(times, produced[p] - internal));
                    if (c == component[0] && targetBatch != 1)
                        targetBatch = gcd(targetBatch, produced[p] - internal);
                }
            }
            if (c >= 0) supply = Math.min(supply, mass[c]);
            changed |= available[k] != supply;
            available[k] = supply;
        }
        for (int c = 0; c < mass.length; c++) {
            changed |= mass[c] != nextMass[c];
            mass[c] = nextMass[c];
        }
        return changed;
    }

    /**
     * A stable nonnegative price vector values each output at no more than its inputs.
     * Price one stocked key at a time, giving the other stock away for free. A batch
     * of three carpets can require two wool even when the request needs just one more
     * carpet. Positive net inflow to the target SCC must be a multiple of targetBatch.
     * Its external inputs cannot be replenished from that SCC, since a path back would
     * put them in it. Thus both the final target and the rounded inflow must fit the
     * same initial stock value. Rounding prices down only weakens the test.
     */
    private boolean violatesPriceBound(long amount) {
        long need = amount - initialMass[component[0]];
        long inflow = Sat.mul(targetBatch, Sat.ceilDiv(need, targetBatch));
        if (prices == null) prices = new long[stock.length];
        int trials = 0;
        for (int paid = 0; paid < stock.length; paid++) {
            if (stock[paid] == 0) continue;
            if (++trials > MAX_PRICED_KEYS) break;
            long value = Sat.mul(stock[paid], PRICE_SCALE);
            if (value >= Sat.SAT) continue;
            for (int k = 0; k < stock.length; k++)
                prices[k] = stock[k] == 0 || k == paid ? PRICE_SCALE : 0;
            for (int pass = 0; pass < MAX_PASSES; pass++) {
                long rate = relaxPrices();
                if (rate < 0) continue;
                if (Sat.mul(amount, prices[0]) > value || Sat.mul(inflow, rate) > value) return true;
                break;
            }
        }
        return false;
    }

    /** Minimum external price per net unit entering the target SCC, or -1 until stable. */
    private long relaxPrices() {
        boolean changed = false;
        long rate = Sat.SAT;
        for (int k = stock.length - 1; k >= 0; k--) {
            if ((k & 127) == 0) PlanningCancellation.check();
            if (available[k] == 0) continue;
            boolean inTarget = component[k] == component[0];
            long old = prices[k];
            route: for (int p = index.patternStarts[k]; p < index.patternStarts[k + 1]; p++) {
                if ((p & 255) == 255) PlanningCancellation.check();
                long total = 0, external = 0, internal = 0;
                for (int s = index.inputStarts[p]; s < index.inputStarts[p + 1]; s++) {
                    if ((s & 255) == 255) PlanningCancellation.check();
                    int input = index.inputKeys[s];
                    if (required[s] > available[input]) continue route;
                    long price = Sat.mul(prices[input], required[s]);
                    total = Sat.add(total, price);
                    if (inTarget && component[input] == component[0]) internal = Sat.add(internal, required[s]);
                    else external = Sat.add(external, price);
                }
                prices[k] = Math.min(prices[k], total / produced[p]);
                if (inTarget && produced[p] > internal)
                    rate = Math.min(rate, external / (produced[p] - internal));
            }
            changed |= old != prices[k];
        }
        return changed ? -1 : rate;
    }

    private static long gcd(long a, long b) {
        while (b != 0) {
            long r = a % b;
            a = b;
            b = r;
        }
        return a;
    }
}
