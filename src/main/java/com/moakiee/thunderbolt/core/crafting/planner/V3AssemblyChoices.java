package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Small, independent sets of recipes competing for a few raw materials.
 * Keep only undominated withdrawal vectors for each part, then join the
 * sets using the remaining raw stock as the state of a shortest path.
 */
final class V3AssemblyChoices<K> {
    static final int MAX_PARTS = 64;
    static final int MAX_PATTERNS = 8;
    static final int MAX_MATERIALS = 4;
    static final int MAX_BATCHES = 64;
    private static final int MAX_OPTIONS = 256;
    private static final int PRICE_LEVELS = 3;

    enum Result { NONE, CANDIDATE, OPTIMAL }

    private record Option(long[] units, long cost, long[] times) {
        boolean covers(long[] other, long price) {
            if (cost > price) return false;
            for (int i = 0; i < units.length; i++) if (units[i] > other[i]) return false;
            return true;
        }
    }

    // Clip only inventory which no suffix of remaining choices could use. Keep
    // independent fields so neither large stacks nor their products can wrap.
    private record Stock(long a, long b, long c, long d) {}

    private static final class Group<K> {
        final List<CraftPattern<K>> patterns = new ArrayList<>();
        final List<Option> options = new ArrayList<>();
        final BitSet slots = new BitSet();
        final Map<Stock, Long> reached = new HashMap<>();
        final BitSet sideOnly = new BitSet();
        long minimum;
        long[] capacity, penalties, minimumOther;

        Stock state(long[] left) {
            return new Stock(available(left, 0), available(left, 1), available(left, 2), available(left, 3));
        }

        private long available(long[] left, int i) {
            return i < left.length ? Math.min(left[i], capacity[i]) : 0;
        }
    }

    private final PrimaryInputIndex<K> index;
    private final CraftPlannerV3.Budget budget;
    private final int reserve;
    private final long[] demand, supply, required;
    private final long[] vector = new long[MAX_PATTERNS];
    private final BitSet produced;
    private final int[] raw;
    private final long[] limits, left;
    private final List<Group<K>> groups = new ArrayList<>();
    private final Option[] path;
    private final long[] perBatch;
    private final long[] direct;
    private long possible, covered;
    private boolean scanning;
    private int upper;
    private Option[] best;
    private long cost = Long.MAX_VALUE;
    private int checks, axis;

    V3AssemblyChoices(CraftGraph<K> graph, PrimaryInputIndex<K> index, BitSet produced,
            long[] reserved, CraftPlannerV3.Budget budget, int allowance, int groupCount, int maxBatches) {
        this.index = index;
        this.produced = produced;
        this.budget = budget;
        reserve = budget.remaining() - allowance;
        int n = index.keys.size();
        supply = new long[n];
        demand = new long[n];
        required = new long[n];
        raw = new int[n - produced.cardinality()];
        limits = new long[raw.length];
        left = new long[raw.length];
        path = new Option[groupCount];
        perBatch = maxBatches > 0 ? new long[n] : null;
        direct = maxBatches > 0 ? new long[raw.length] : null;
        upper = maxBatches;
        int next = 0;
        for (int i = 0; i < n; i++) {
            supply[i] = graph.ordinaryStock(index.keys.get(i));
            if (!produced.get(i)) {
                raw[next] = i;
                if (direct != null) {
                    direct[next] = reserved[i] / maxBatches;
                    if (direct[next] > 0) upper = (int) Math.min(upper, supply[i] / direct[next]);
                }
                limits[next++] = supply[i] - (direct == null ? reserved[i] : 0);
            }
        }
        scanning = maxBatches > 0;
        possible = scanning ? through(upper) : 1;
    }

    private static long through(int batches) {
        return batches <= 0 ? 0 : -1L >>> (Long.SIZE - batches);
    }

    private boolean spend(int amount) {
        return amount <= budget.remaining() - reserve && budget.spend(amount);
    }

    boolean add(Map<K, List<CraftPattern<K>>> routes, List<CraftInput<K>> needs) {
        if (possible == 0) return false;
        var group = new Group<K>();
        // A producer's primary demand and incoming co-products must be known
        // before deciding its counts. Reject an unsupported dependency order.
        for (var patterns : routes.values()) for (var pattern : patterns) {
            if (pattern.inputs().size() + pattern.byproducts().size() > 6) return false;
            for (var side : pattern.byproducts()) {
                if (side.key().equals(pattern.output())) return false;
                int id = index.keyId(side.key());
                if (id >= 0 && !routes.containsKey(side.key())) group.sideOnly.set(id);
            }
        }
        var pending = new ArrayList<>(routes.keySet());
        while (!pending.isEmpty()) {
            int n = pending.size();
            outer: for (int k = 0; k < n; k++) {
                K key = pending.get(k);
                for (K other : pending) if (!key.equals(other)) {
                    for (var p : routes.get(other)) {
                        for (var slot : p.inputs()) if (key.equals(slot.key())) continue outer;
                        for (var side : p.byproducts()) if (key.equals(side.key())) continue outer;
                    }
                }
                group.patterns.addAll(routes.get(key));
                pending.remove(k);
                break;
            }
            if (pending.size() == n) return false;
        }
        for (var input : needs) {
            int key = index.keyId(input.key());
            if (perBatch == null) {
                demand[key] = Sat.add(demand[key], input.amount());
                if (demand[key] >= Sat.SAT) return false;
            } else {
                group.slots.set(key);
                perBatch[key] = Sat.add(perBatch[key], input.amount());
                if (Sat.mul(perBatch[key], upper) >= Sat.SAT) return false;
            }
        }
        if (scanning) {
            // Do not mix Pareto frontiers for different amounts. A part can
            // cover a long range using hundreds of distinct firing vectors.
            covered = 0;
            if (!enumerate(group, 0, 0)) return false;
            possible &= covered;
            upper = Long.SIZE - Long.numberOfLeadingZeros(possible);
            if (possible == 0) return false;
        } else {
            if (!options(group) || group.options.isEmpty()) return false;
            for (var input : needs) demand[index.keyId(input.key())] = 0;
        }
        groups.add(group);
        return true;
    }

    private boolean options(Group<K> group) {
        group.options.clear();
        group.reached.clear();
        group.minimumOther = null;
        if (!enumerate(group, 0, 0)) return false;
        if (group.options.isEmpty()) return true;
        if (!spend(group.options.size())) return false;
        group.options.sort(Comparator.comparingLong(Option::cost));
        return true;
    }

    // Count one budget unit for four bounded transitions. Checking the local
    // Pareto frontier and preparing the suffix bounds are charged separately.
    private boolean step() {
        return (checks++ & 3) != 0 || spend(1);
    }

    private long maximum(int key) {
        return scanning ? Math.addExact(demand[key], perBatch[key] * upper) : demand[key];
    }

    // For a fixed vector each root input admits an interval of assembly
    // firings. Stock and production bound its top. Primary support bounds
    // its bottom. The union over vectors can have gaps.
    private long supported(Group<K> group) {
        long choices = possible;
        for (int key = group.slots.nextSetBit(0); key >= 0; key = group.slots.nextSetBit(key + 1)) {
            long available = supply[key] - demand[key];
            if (available < perBatch[key]) return 0;
            long high = Math.min(upper, available / perBatch[key]);
            long low = Math.max(1, Math.ceilDiv(required[key] - demand[key], perBatch[key]));
            if (low > high) return 0;
            choices &= through((int) high) & ~through((int) low - 1);
        }
        return choices;
    }

    private boolean enumerate(Group<K> group, int pos, long cost) {
        if (pos == group.patterns.size()) {
            // These materials have no primary route whose last batch would
            // enforce coverage. Check them before discarding costlier choices.
            for (int i = group.sideOnly.nextSetBit(0); i >= 0; i = group.sideOnly.nextSetBit(i + 1))
                if (supply[i] < demand[i]) return true;
            for (int i = 0; i < raw.length; i++) if (demand[raw[i]] > limits[i]) return true;
            if (scanning) {
                covered |= supported(group);
                return true;
            }
            if (!spend(1 + group.options.size() / 8)) return false;
            long[] units = new long[raw.length];
            for (int i = 0; i < raw.length; i++) units[i] = demand[raw[i]];
            for (var option : group.options) if (option.covers(units, cost)) return true;
            var choice = new Option(units, cost, vector.clone());
            group.options.removeIf(old -> choice.covers(old.units, old.cost));
            if (group.options.size() >= MAX_OPTIONS) return false;
            group.options.add(choice);
            return true;
        }
        var p = group.patterns.get(pos);
        int key = index.keyId(p.output());
        boolean last = pos + 1 == group.patterns.size()
                || !p.output().equals(group.patterns.get(pos + 1).output());
        long needed = scanning ? Math.addExact(demand[key], perBatch[key]) : demand[key];
        long low = last ? Math.ceilDiv(Math.max(0, needed - supply[key]), p.outputAmount()) : 0;
        long high = Math.ceilDiv(maximum(key) - required[key], p.outputAmount());
        // Removing a raw-fed firing cannot strand an upstream producer. Once
        // all its outputs cover their deficits, an extra firing only costs
        // stock. A side output with a later consumer still needs its full range.
        if (rawOnly(p)) {
            long limit = Math.ceilDiv(Math.max(0, maximum(key) - supply[key]), p.outputAmount());
            for (var side : p.byproducts()) {
                int id = index.keyId(side.key());
                if (id < 0) continue;
                for (int i = pos + 1; i < group.patterns.size(); i++)
                    for (var slot : group.patterns.get(i).inputs())
                        if (slot.key().equals(side.key())) limit = high;
                limit = Math.max(limit, Math.ceilDiv(Math.max(0, maximum(id) - supply[id]), side.amount()));
            }
            high = Math.min(high, limit);
            for (var input : p.inputs()) {
                int id = index.keyId(input.key());
                high = Math.min(high, (supply[id] - demand[id]) / input.amount());
            }
        }
        // All counts in this range must be visited for an optimality proof.
        // A large forced count can still have a very short range.
        if (high - low > 4L * (budget.remaining() - reserve) + 3) return false;
        for (long count = low; count <= high; count++) {
            if (!step()) return false;
            vector[pos] = count;
            if (count != 0) apply(p, key, count, 1);
            if (!enumerate(group, pos + 1, Math.addExact(cost, Math.multiplyExact(count, p.executionCost())))) return false;
            if (count != 0) apply(p, key, count, -1);
            if (scanning && covered == possible) break;
        }
        return true;
    }

    private boolean rawOnly(CraftPattern<K> p) {
        for (var in : p.inputs()) if (produced.get(index.keyId(in.key()))) return false;
        return true;
    }

    private void apply(CraftPattern<K> p, int key, long count, int sign) {
        long output = Math.multiplyExact(count, p.outputAmount());
        required[key] = Math.addExact(required[key], sign * (output - p.outputAmount() + 1));
        supply[key] = Math.addExact(supply[key], sign * output);
        for (var side : p.byproducts()) {
            int id = index.keyId(side.key());
            if (id >= 0) supply[id] = Math.addExact(supply[id], sign * Math.multiplyExact(count, side.amount()));
        }
        for (var input : p.inputs()) {
            int id = index.keyId(input.key());
            demand[id] = Math.addExact(demand[id], sign * Math.multiplyExact(count, input.amount()));
        }
    }

    // Each bit represents one whole assembly count. Probe the intersection
    // from high to low, retaining the raw stock shared by all components.
    int largestInto(Map<CraftPattern<K>, Long> counts) {
        scanning = false;
        var stock = limits.clone();
        probe: while (possible != 0) {
            long bit = Long.highestOneBit(possible);
            possible ^= bit;
            int batches = Long.numberOfTrailingZeros(bit) + 1;
            for (int i = 0; i < limits.length; i++) limits[i] = stock[i] - direct[i] * batches;
            for (var group : groups) {
                for (int key = group.slots.nextSetBit(0); key >= 0; key = group.slots.nextSetBit(key + 1))
                    demand[key] = perBatch[key] * batches;
                if (!options(group)) return 0;
                if (group.options.isEmpty()) continue probe;
            }
            if (mergeInto(counts) != Result.NONE) return batches;
        }
        return 0;
    }

    Result mergeInto(Map<CraftPattern<K>, Long> counts) {
        groups.sort(Comparator.comparingInt(group -> group.options.size()));
        long total = 0;
        long[] capacity = new long[raw.length];
        long[] penalties = new long[raw.length * PRICE_LEVELS];
        for (int n = groups.size() - 1; n >= 0; n--) {
            var group = groups.get(n);
            group.minimum = total;
            total = Math.addExact(total, group.options.getFirst().cost);
            for (int i = 0; i < limits.length; i++) {
                long min = Long.MAX_VALUE;
                for (var option : group.options) min = Math.min(min, option.units[i]);
                if (min > limits[i]) return Result.NONE;
                limits[i] -= min;
                long maximum = 0;
                for (var option : group.options) maximum = Math.max(maximum, option.units[i] -= min);
                capacity[i] = Sat.add(capacity[i], maximum);
                // For a nonnegative price p on one raw, sum(min(cost + p * use))
                // minus p * remaining stock is a lower bound for any feasible suffix.
                // Each price is independent. Never add the resulting bounds together.
                for (int level = 0; level < PRICE_LEVELS; level++) {
                    long lo = Sat.SAT;
                    for (var option : group.options)
                        lo = Math.min(lo, Sat.add(option.cost, Sat.mul(option.units[i], 1L << level)));
                    int r = PRICE_LEVELS * i + level;
                    penalties[r] = Sat.add(penalties[r], lo);
                }
            }
            group.capacity = capacity.clone();
            group.penalties = penalties.clone();
        }
        if (raw.length == 2) pairedBounds();
        System.arraycopy(limits, 0, left, 0, left.length);
        boolean complete = search(0, 0);
        if (best == null) return Result.NONE;
        for (int i = 0; i < groups.size(); i++) {
            var patterns = groups.get(i).patterns;
            for (int j = 0; j < patterns.size(); j++) {
                long n = best[i].times[j];
                if (n > 0) counts.merge(patterns.get(j), n, Sat::add);
            }
        }
        return complete ? Result.OPTIMAL : Result.CANDIDATE;
    }

    // With two shared materials the cheapest prefix may leave the wrong
    // mix for the remaining parts. For each available quantity of the
    // narrower material store the least of the other that the suffix needs.
    // Only build complete suffixes. Large domains keep the price bounds.
    private void pairedBounds() {
        axis = limits[0] <= limits[1] ? 0 : 1;
        if (limits[axis] > 2_048) return;
        int reserve = this.reserve + (budget.remaining() - this.reserve) / 2;
        long[] suffix = {0};
        for (int n = groups.size() - 1; n >= 0; n--) {
            var group = groups.get(n);
            int size = 1 + (int) Math.min(limits[axis], group.capacity[axis]);
            int charge = Math.ceilDiv(size * group.options.size(), 8);
            if (charge > budget.remaining() - reserve || !spend(charge)) return;
            long[] row = new long[size];
            for (int available = 0; available < size; available++) {
                if ((available & 63) == 0) PlanningCancellation.check();
                long need = Sat.SAT;
                for (var option : group.options) {
                    long next = available - option.units[axis];
                    if (next < 0) continue;
                    long remaining = suffix[(int) Math.min(next, suffix.length - 1)];
                    need = Math.min(need, Sat.add(remaining, option.units[1 - axis]));
                }
                row[available] = need;
            }
            group.minimumOther = suffix = row;
        }
    }

    private boolean search(int depth, long price) {
        if (depth == groups.size()) {
            best = path.clone();
            cost = price;
            return true;
        }
        var group = groups.get(depth);
        if (group.minimumOther != null
                && left[1 - axis] < group.minimumOther[(int) Math.min(left[axis], group.minimumOther.length - 1)])
            return true;
        for (int i = 0; i < left.length; i++) {
            for (int p = 0; p < PRICE_LEVELS; p++)
                if (group.penalties[PRICE_LEVELS * i + p] - Sat.mul(left[i], 1L << p) >= cost - price)
                    return true;
        }
        var key = group.state(left);
        var old = group.reached.get(key);
        if (old != null && old <= price) return true;
        group.reached.put(key, price);
        for (var option : group.options) {
            if (!step()) return false;
            long next = Math.addExact(price, option.cost);
            if (Math.addExact(next, group.minimum) >= cost) break;
            if (!option.covers(left, Long.MAX_VALUE)) continue;
            path[depth] = option;
            for (int i = 0; i < left.length; i++) left[i] -= option.units[i];
            if (!search(depth + 1, next)) return false;
            for (int i = 0; i < left.length; i++) left[i] += option.units[i];
        }
        return true;
    }
}
