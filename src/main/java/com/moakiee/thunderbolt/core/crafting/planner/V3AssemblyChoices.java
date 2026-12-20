package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * Small, independent sets of recipes competing for a few raw materials.
 * Keep only undominated withdrawal vectors for each part, then join the
 * sets using the remaining raw stock as the state of a shortest path.
 */
final class V3AssemblyChoices<K> {
    static final int MAX_PARTS = 64;
    static final int MAX_PATTERNS = 8;
    static final int MAX_MATERIALS = 4;
    private static final int MAX_OPTIONS = 256;
    private static final int MAX_QUANTITY_OPTIONS = 16_384;
    private static final int PRICE_LEVELS = 3;
    private static final int[][] TWO_RAW_QUANTITY_WEIGHTS = {
            {1, 0}, {0, 1}, {1, 1}, {1, 2}, {2, 1}, {1, 4}, {4, 1}, {2, 3}, {3, 2}
    };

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
    private record BatchRange(long low, long high) {}
    private record QuantityReach(long low, long high, long cost) {}
    record QuantityOption(long low, long high, long[] units, long[] times, long cost) {}

    /**
     * Sparse union of inclusive batch ranges. The amount search only needs
     * interval union, intersection and descending maximum extraction, so it
     * scales with distinct feasible ranges instead of the request magnitude.
     */
    private static final class BatchRanges {
        private final NavigableMap<Long, Long> ranges = new TreeMap<>();

        boolean isEmpty() { return ranges.isEmpty(); }

        long maximum() { return ranges.lastEntry().getValue(); }

        long maximumBetween(long low, long high) {
            var range = ranges.floorEntry(high);
            return range == null || range.getValue() < low ? 0 : Math.min(high, range.getValue());
        }

        void add(long low, long high) {
            if (low <= 0 || high < low) return;
            var previous = ranges.floorEntry(low);
            if (previous != null && previous.getValue() >= low - 1) {
                low = previous.getKey();
                high = Math.max(high, previous.getValue());
                ranges.remove(previous.getKey());
            }
            var next = ranges.ceilingEntry(low);
            while (next != null && (next.getKey() <= high
                    || high < Long.MAX_VALUE && next.getKey() == high + 1)) {
                high = Math.max(high, next.getValue());
                ranges.remove(next.getKey());
                next = ranges.ceilingEntry(low);
            }
            ranges.put(low, high);
        }

        void intersect(BatchRanges other) {
            var result = new BatchRanges();
            var a = ranges.entrySet().iterator();
            var b = other.ranges.entrySet().iterator();
            var left = a.hasNext() ? a.next() : null;
            var right = b.hasNext() ? b.next() : null;
            while (left != null && right != null) {
                result.add(Math.max(left.getKey(), right.getKey()),
                        Math.min(left.getValue(), right.getValue()));
                if (left.getValue() < right.getValue()) left = a.hasNext() ? a.next() : null;
                else right = b.hasNext() ? b.next() : null;
            }
            ranges.clear();
            ranges.putAll(result.ranges);
        }

        boolean covers(BatchRanges other) {
            for (var range : other.ranges.entrySet()) {
                var covering = ranges.floorEntry(range.getKey());
                if (covering == null || covering.getValue() < range.getValue()) return false;
            }
            return true;
        }

        long removeMaximum() {
            var last = ranges.lastEntry();
            long value = last.getValue();
            long low = last.getKey();
            ranges.remove(low);
            if (low < value) ranges.put(low, value - 1);
            return value;
        }
    }

    private static final class Group<K> {
        final List<CraftPattern<K>> patterns = new ArrayList<>();
        final List<Option> options = new ArrayList<>();
        final List<QuantityOption> quantityOptions = new ArrayList<>();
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
    private int reserve;
    private final int finalReserve;
    private final long[] demand, supply, required;
    private final long[] vector = new long[MAX_PATTERNS];
    private final BitSet produced;
    private final int[] raw;
    private final long[] limits, left;
    private final List<Group<K>> groups = new ArrayList<>();
    private final Option[] path;
    private final long[] perBatch;
    private final long[] direct;
    private final BatchRanges possible = new BatchRanges();
    private BatchRanges covered;
    private boolean scanning;
    private boolean quantityIncomplete;
    private long fixedBatches;
    private long upper;
    private Option[] best;
    private long cost = Long.MAX_VALUE;
    private int checks, axis;
    private boolean mergeComplete;
    private boolean impossible;
    private long quantityBest;
    private QuantityOption[] quantityBestPath;
    private Map<CraftPattern<K>, Long> quantitySeedCounts;
    private boolean quantityMaximumProven;

    V3AssemblyChoices(CraftGraph<K> graph, PrimaryInputIndex<K> index, BitSet produced,
            long[] reserved, CraftPlannerV3.Budget budget, int allowance, int groupCount, long maxBatches,
            int finalReserve) {
        this.index = index;
        this.produced = produced;
        this.budget = budget;
        reserve = budget.remaining() - allowance;
        this.finalReserve = finalReserve;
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
                    if (direct[next] > 0) upper = Math.min(upper, supply[i] / direct[next]);
                }
                limits[next++] = supply[i] - (direct == null ? reserved[i] : 0);
            }
        }
        scanning = maxBatches > 0;
        possible.add(1, scanning ? upper : 1);
    }

    private boolean spend(int amount) {
        return amount <= budget.remaining() - reserve && budget.spend(amount);
    }

    boolean add(Map<K, List<CraftPattern<K>>> routes, List<CraftInput<K>> needs) {
        if (possible.isEmpty()) return false;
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
        if (scanning && upper <= 256 && raw.length <= 2) {
            // For a small raw-material dimension and a bounded quantity range,
            // fixed-count recovery is cheaper than generating every interval.
            quantityIncomplete = true;
            groups.add(group);
            return true;
        }
        if (scanning) {
            // Do not mix Pareto frontiers for different amounts. A part can
            // cover a long range using hundreds of distinct firing vectors.
            covered = new BatchRanges();
            boolean complete = enumerate(group, 0, 0);
            if (!complete) {
                quantityIncomplete = true;
            } else {
                if (group.quantityOptions.isEmpty() || covered.isEmpty()) return false;
                possible.intersect(covered);
                if (possible.isEmpty()) return false;
                upper = possible.maximum();
            }
        } else {
            if (!options(group)) return false;
            if (group.options.isEmpty()) {
                impossible = true;
                return false;
            }
            for (var input : needs) demand[index.keyId(input.key())] = 0;
        }
        groups.add(group);
        return true;
    }

    void seedQuantity(long batches, Map<CraftPattern<K>, Long> firings) {
        if (!scanning || batches <= 0 || batches > upper || firings.isEmpty()) return;
        quantityBest = batches;
        quantitySeedCounts = new IdentityHashMap<>();
        firings.forEach((pattern, count) -> {
            if (count != null && count > 0) quantitySeedCounts.put(pattern, count);
        });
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
        return scanning ? Math.addExact(demand[key], perBatch[key] * (fixedBatches > 0 ? fixedBatches : upper))
                : demand[key];
    }

    // For a fixed vector each root input admits an interval of assembly
    // firings. Stock and production bound its top. Primary support bounds
    // its bottom. The union over vectors can have gaps.
    private BatchRange support(Group<K> group) {
        long low = 1;
        long high = fixedBatches > 0 ? fixedBatches : upper;
        for (int key = group.slots.nextSetBit(0); key >= 0; key = group.slots.nextSetBit(key + 1)) {
            long available = supply[key] - demand[key];
            if (available < perBatch[key]) return null;
            high = Math.min(high, available / perBatch[key]);
            low = Math.max(low, Java17Compat.ceilDiv(required[key] - demand[key], perBatch[key]));
            if (low > high) return null;
        }
        covered.add(low, high);
        return new BatchRange(low, high);
    }

    private boolean quantityOption(Group<K> group, BatchRange range, long cost) {
        var units = new long[raw.length];
        for (int i = 0; i < raw.length; i++) units[i] = demand[raw[i]];
        for (var old : group.quantityOptions) {
            if (dominates(old, range, units, cost)) return true;
        }
        for (int i = group.quantityOptions.size() - 1; i >= 0; i--) {
            var old = group.quantityOptions.get(i);
            if (dominates(range, units, cost, old)) group.quantityOptions.remove(i);
        }
        if (group.quantityOptions.size() >= MAX_QUANTITY_OPTIONS) return false;
        group.quantityOptions.add(new QuantityOption(range.low, range.high, units, vector.clone(), cost));
        return true;
    }

    private static boolean dominates(QuantityOption left, BatchRange rightRange, long[] rightUnits,
            long rightCost) {
        if (left.low > rightRange.low || left.high < rightRange.high) return false;
        for (int i = 0; i < rightUnits.length; i++) if (left.units[i] > rightUnits[i]) return false;
        return true;
    }

    private static boolean dominates(BatchRange leftRange, long[] leftUnits, long leftCost,
            QuantityOption right) {
        if (leftRange.low > right.low || leftRange.high < right.high) return false;
        for (int i = 0; i < leftUnits.length; i++) if (leftUnits[i] > right.units[i]) return false;
        return true;
    }

    private boolean enumerate(Group<K> group, int pos, long cost) {
        if (pos == group.patterns.size()) {
            // These materials have no primary route whose last batch would
            // enforce coverage. Check them before discarding costlier choices.
            for (int i = group.sideOnly.nextSetBit(0); i >= 0; i = group.sideOnly.nextSetBit(i + 1))
                if (supply[i] < demand[i]) return true;
            for (int i = 0; i < raw.length; i++)
                if (demand[raw[i]] > (scanning ? supply[raw[i]] : limits[i])) return true;
            if (scanning) {
                var range = support(group);
                if (range != null && !quantityOption(group, range, cost)) return false;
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
        long needed = scanning ? Math.addExact(demand[key], perBatch[key] * (fixedBatches > 0 ? fixedBatches : 1))
                : demand[key];
        long low = last ? Java17Compat.ceilDiv(Math.max(0, needed - supply[key]), p.outputAmount()) : 0;
        long high = Java17Compat.ceilDiv(maximum(key) - required[key], p.outputAmount());
        // Removing a raw-fed firing cannot strand an upstream producer. Once
        // all its outputs cover their deficits, an extra firing only costs
        // stock. A side output with a later consumer still needs its full range.
        if (rawOnly(p)) {
            long limit = Java17Compat.ceilDiv(Math.max(0, maximum(key) - supply[key]), p.outputAmount());
            for (var side : p.byproducts()) {
                int id = index.keyId(side.key());
                if (id < 0) continue;
                for (int i = pos + 1; i < group.patterns.size(); i++)
                    for (var slot : group.patterns.get(i).inputs())
                        if (slot.key().equals(side.key())) limit = high;
                limit = Math.max(limit, Java17Compat.ceilDiv(Math.max(0, maximum(id) - supply[id]), side.amount()));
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
            boolean complete = enumerate(group, pos + 1,
                    Math.addExact(cost, Math.multiplyExact(count, p.executionCost())));
            if (count != 0) apply(p, key, count, -1);
            if (!complete) return false;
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

    // Probe feasible assembly counts from high to low, retaining the raw
    // stock shared by all components.
    long largestInto(Map<CraftPattern<K>, Long> counts) {
        if (scanning) return largestQuantityInto(counts);
        scanning = false;
        var stock = limits.clone();
        probe: while (!possible.isEmpty()) {
            long batches = possible.removeMaximum();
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

    boolean quantityMaximumProven() { return quantityMaximumProven; }

    private long largestQuantityInto(Map<CraftPattern<K>, Long> counts) {
        // The construction scan may stop early to leave a separate slice for
        // fixed-quantity recovery. From here on, retain only the replay reserve.
        reserve = finalReserve;
        var ordered = new ArrayList<>(groups);
        ordered.sort(Comparator.comparingInt(group -> group.quantityOptions.size()));
        for (var group : ordered) {
            if (group.quantityOptions.isEmpty() && !quantityIncomplete) return 0;
            group.quantityOptions.sort(Comparator.comparingLong(QuantityOption::high).reversed()
                    .thenComparingLong(QuantityOption::cost));
        }
        if (quantitySeedCounts == null) quantityBest = 0;
        quantityBestPath = null;
        var selected = new QuantityOption[ordered.size()];
        var reached = new ArrayList<Map<Stock, List<QuantityReach>>>(ordered.size());
        var memoEntries = new int[ordered.size()];
        for (int i = 0; i < ordered.size(); i++) reached.add(new HashMap<>());
        var suffixRanges = quantityIncomplete ? null : quantitySuffixRanges(ordered);
        boolean boundedJoinProven = false;
        if (suffixRanges != null && upper <= 256 && (raw.length == 1 || raw.length == 2)) {
            var weighted = quantityWeightBound(ordered);
            if (weighted != null && (quantityBest == 0 || weighted.maximumBetween(quantityBest, quantityBest) > 0)) {
                for (var ranges : suffixRanges) ranges.intersect(weighted);
            }
        }
        if (upper <= 256 && raw.length <= 2) {
            if (quantityIncomplete) boundedJoinProven = searchIncompleteQuantities(ordered);
            else if (suffixRanges != null) boundedJoinProven = searchBoundedQuantities(ordered, suffixRanges[0]);
        }
        boolean complete = boundedJoinProven || searchQuantity(ordered, 0, 1, upper, new long[raw.length], selected,
                0, suffixRanges, reached, memoEntries);
        quantityMaximumProven = boundedJoinProven || complete && !quantityIncomplete;
        if (quantityBest == 0) return 0;
        if (quantityBestPath == null) {
            if (quantitySeedCounts == null) return 0;
            counts.putAll(quantitySeedCounts);
            return quantityBest;
        }
        for (int i = 0; i < ordered.size(); i++) {
            var group = ordered.get(i);
            var option = quantityBestPath[i];
            for (int j = 0; j < group.patterns.size(); j++) {
                long n = option.times[j];
                if (n > 0) counts.merge(group.patterns.get(j), n, Sat::add);
            }
        }
        return quantityBest;
    }

    /**
     * Try exact batch counts from the strongest necessary bound downward.
     * For each count, a two-material Pareto join collapses equivalent partial
     * firing vectors instead of walking their Cartesian product. Exhausting the
     * bounded candidates proves maximality when local option generation was complete.
     */
    private boolean searchBoundedQuantities(List<Group<K>> ordered, BatchRanges candidates) {
        long high = upper;
        while (true) {
            long batches = candidates.maximumBetween(quantityBest + 1, high);
            if (batches <= quantityBest) return true;
            var capacity = new long[raw.length];
            for (int i = 0; i < raw.length; i++) {
                long reserved = Sat.mul(direct[i], batches);
                if (reserved > supply[raw[i]]) {
                    capacity[i] = -1;
                    break;
                }
                capacity[i] = supply[raw[i]] - reserved;
            }
            var groupsOptions = new ArrayList<List<QuantityOption>>(ordered.size());
            for (var group : ordered) groupsOptions.add(group.quantityOptions);
            var result = V3QuantityJoin.find(groupsOptions, batches, capacity, () -> spend(1));
            if (!result.complete()) return false;
            if (result.choices() != null) {
                quantityBest = batches;
                quantityBestPath = result.choices().toArray(QuantityOption[]::new);
                return true;
            }
            high = batches - 1;
        }
    }

    /** Recover an exact candidate when at least one full interval frontier hit its work cap. */
    private boolean searchIncompleteQuantities(List<Group<K>> ordered) {
        var saved = new ArrayList<List<QuantityOption>>(ordered.size());
        for (var group : ordered) saved.add(new ArrayList<>(group.quantityOptions));
        try {
            for (long batches = upper; batches > quantityBest; batches--) {
                fixedBatches = batches;
                var candidateOptions = new ArrayList<List<QuantityOption>>(ordered.size());
                boolean optionsComplete = true;
                boolean impossible = false;
                for (var group : ordered) {
                    group.quantityOptions.clear();
                    covered = new BatchRanges();
                    boolean complete = enumerate(group, 0, 0);
                    optionsComplete &= complete;
                    var options = new ArrayList<>(group.quantityOptions);
                    candidateOptions.add(options);
                    if (complete && options.isEmpty()) {
                        impossible = true;
                        break;
                    }
                    if (!complete && options.isEmpty()) break;
                }
                fixedBatches = 0;
                if (impossible) continue;
                if (candidateOptions.size() != ordered.size()) return false;
                long[] capacity = new long[raw.length];
                for (int i = 0; i < raw.length; i++) {
                    long reserved = Sat.mul(direct[i], batches);
                    if (reserved > supply[raw[i]]) {
                        impossible = true;
                        break;
                    }
                    capacity[i] = supply[raw[i]] - reserved;
                }
                if (impossible) continue;
                if (optionsComplete && quantityWeightCut(candidateOptions, capacity)) continue;
                var result = V3QuantityJoin.find(candidateOptions, batches, capacity, () -> spend(1));
                if (!result.complete()) return false;
                if (result.choices() != null) {
                    quantityBest = batches;
                    quantityBestPath = result.choices().toArray(QuantityOption[]::new);
                    return true;
                }
                // Partial local frontiers can provide witnesses, but cannot
                // establish that this quantity is impossible.
                if (!optionsComplete) return false;
            }
            return true;
        } finally {
            fixedBatches = 0;
            for (int i = 0; i < ordered.size(); i++) {
                ordered.get(i).quantityOptions.clear();
                ordered.get(i).quantityOptions.addAll(saved.get(i));
            }
        }
    }

    /** Cheap necessary price tests can reject a fixed quantity before its integer join. */
    private boolean quantityWeightCut(List<List<QuantityOption>> candidateOptions, long[] capacity) {
        var weights = raw.length == 1 ? new int[][]{{1}} : TWO_RAW_QUANTITY_WEIGHTS;
        int optionCount = 0;
        for (var options : candidateOptions) optionCount += options.size();
        long estimated = Java17Compat.ceilDiv((long) optionCount * weights.length, 64);
        if (estimated > budget.remaining() - reserve || !spend((int) estimated)) return false;
        for (var weight : weights) {
            long bound = 0;
            long available = 0;
            for (int i = 0; i < raw.length; i++)
                available = Sat.add(available, Sat.mul(weight[i], capacity[i]));
            for (var options : candidateOptions) {
                long minimum = Sat.SAT;
                for (var option : options) {
                    long value = 0;
                    for (int i = 0; i < raw.length; i++)
                        value = Sat.add(value, Sat.mul(weight[i], option.units[i]));
                    minimum = Math.min(minimum, value);
                }
                bound = Sat.add(bound, minimum);
            }
            if (bound > available) return true;
        }
        return false;
    }

    private BatchRanges[] quantitySuffixRanges(List<Group<K>> ordered) {
        int optionCount = 0;
        for (var group : ordered) optionCount += group.quantityOptions.size();
        if (!spend(Java17Compat.ceilDiv(optionCount, 16))) return null;
        var suffix = new BatchRanges[ordered.size() + 1];
        suffix[ordered.size()] = new BatchRanges();
        suffix[ordered.size()].add(1, upper);
        for (int i = ordered.size() - 1; i >= 0; i--) {
            var ranges = new BatchRanges();
            for (var option : ordered.get(i).quantityOptions) ranges.add(option.low, option.high);
            ranges.intersect(suffix[i + 1]);
            suffix[i] = ranges;
        }
        return suffix;
    }

    private BatchRanges quantityWeightBound(List<Group<K>> ordered) {
        var weights = raw.length == 1 ? new int[][]{{1}} : TWO_RAW_QUANTITY_WEIGHTS;
        long totalSpan = 0;
        for (var group : ordered) for (var option : group.quantityOptions) {
            long low = Math.max(1, option.low);
            long high = Math.min(upper, option.high);
            if (high >= low) totalSpan += high - low + 1;
        }
        long estimate = (totalSpan * weights.length + 63) / 64;
        if (estimate > budget.remaining() - reserve || !spend((int) estimate)) return null;

        var feasible = new BatchRanges();
        feasible.add(1, upper);
        for (var weight : weights) {
            long capacity = 0, directPerBatch = 0;
            for (int i = 0; i < raw.length; i++) {
                capacity = Sat.add(capacity, Sat.mul(weight[i], supply[raw[i]]));
                directPerBatch = Sat.add(directPerBatch, Sat.mul(weight[i], direct[i]));
            }
            var minimumTotal = new long[(int) upper + 1];
            var coveredEveryGroup = new boolean[(int) upper + 1];
            java.util.Arrays.fill(coveredEveryGroup, true);
            for (var group : ordered) {
                var minimum = new long[(int) upper + 1];
                var covered = new boolean[(int) upper + 1];
                java.util.Arrays.fill(minimum, Sat.SAT);
                for (var option : group.quantityOptions) {
                    int low = (int) Math.max(1, option.low);
                    int high = (int) Math.min(upper, option.high);
                    if (high < low) continue;
                    long cost = 0;
                    for (int i = 0; i < raw.length; i++)
                        cost = Sat.add(cost, Sat.mul(weight[i], option.units[i]));
                    for (int batch = low; batch <= high; batch++) {
                        if (!covered[batch] || cost < minimum[batch]) minimum[batch] = cost;
                        covered[batch] = true;
                    }
                }
                for (int batch = 1; batch <= upper; batch++) {
                    if (!covered[batch]) coveredEveryGroup[batch] = false;
                    else minimumTotal[batch] = Sat.add(minimumTotal[batch], minimum[batch]);
                }
            }
            var allowed = new BatchRanges();
            for (int batch = 1; batch <= upper; batch++) {
                if (!coveredEveryGroup[batch]) continue;
                long required = Sat.add(minimumTotal[batch], Sat.mul(directPerBatch, batch));
                if (required <= capacity) allowed.add(batch, batch);
            }
            feasible.intersect(allowed);
            if (feasible.isEmpty()) return feasible;
        }
        return feasible;
    }

    private boolean searchQuantity(List<Group<K>> ordered, int depth, long low, long high,
            long[] used, QuantityOption[] selected, long price,
            BatchRanges[] suffixRanges, List<Map<Stock, List<QuantityReach>>> reached, int[] memoEntries) {
        long[] minimum = new long[raw.length];
        long possibleHigh = optimisticHigh(ordered, depth, low, high, used, minimum, suffixRanges);
        if (possibleHigh < low || possibleHigh <= quantityBest) return true;
        if (depth < ordered.size()) {
            var memo = reached.get(depth);
            var key = new Stock(
                    used.length > 0 ? used[0] : 0,
                    used.length > 1 ? used[1] : 0,
                    used.length > 2 ? used[2] : 0,
                    used.length > 3 ? used[3] : 0);
            var ranges = memo.computeIfAbsent(key, ignored -> new ArrayList<>());
            for (var range : ranges) {
                if (range.low <= low && range.high >= high && range.cost <= price) return true;
            }
            for (int i = ranges.size() - 1; i >= 0; i--) {
                var range = ranges.get(i);
                if (low <= range.low && high >= range.high && price <= range.cost) {
                    ranges.remove(i);
                    memoEntries[depth]--;
                }
            }
            if (memoEntries[depth] >= 65_536) return false;
            if (!spend(1)) return false;
            ranges.add(new QuantityReach(low, high, price));
            memoEntries[depth]++;
        }
        if (depth == ordered.size()) {
            if (possibleHigh > quantityBest) {
                quantityBest = possibleHigh;
                quantityBestPath = selected.clone();
            }
            return true;
        }
        var group = ordered.get(depth);
        for (var option : group.quantityOptions) {
            if (option.low > high || option.high < low) continue;
            if (!step()) return false;
            long nextLow = Math.max(low, option.low);
            long nextHigh = Math.min(high, option.high);
            if (nextLow > nextHigh) continue;
            boolean fits = true;
            for (int i = 0; i < raw.length; i++) {
                used[i] = Math.addExact(used[i], option.units[i]);
                if (used[i] > supply[raw[i]]) fits = false;
            }
            if (fits) {
                selected[depth] = option;
                if (!searchQuantity(ordered, depth + 1, nextLow, nextHigh, used, selected,
                        Math.addExact(price, option.cost), suffixRanges, reached, memoEntries)) {
                    for (int i = 0; i < raw.length; i++) used[i] -= option.units[i];
                    return false;
                }
            }
            for (int i = 0; i < raw.length; i++) used[i] -= option.units[i];
        }
        return true;
    }

    private long optimisticHigh(List<Group<K>> ordered, int depth, long low, long high,
            long[] used, long[] minimum, BatchRanges[] suffixRanges) {
        long possibleHigh = high;
        if (suffixRanges != null) {
            possibleHigh = suffixRanges[depth].maximumBetween(low, high);
            if (possibleHigh < low) return 0;
        }
        for (int i = 0; i < raw.length; i++) minimum[i] = 0;
        for (int g = depth; g < ordered.size(); g++) {
            long[] local = new long[raw.length];
            java.util.Arrays.fill(local, Long.MAX_VALUE);
            var group = ordered.get(g);
            for (var option : group.quantityOptions) {
                if (option.low > possibleHigh || option.high < low) continue;
                for (int i = 0; i < raw.length; i++) local[i] = Math.min(local[i], option.units[i]);
            }
            for (int i = 0; i < raw.length; i++) {
                if (local[i] == Long.MAX_VALUE) return 0;
                minimum[i] = Sat.add(minimum[i], local[i]);
            }
        }
        for (int i = 0; i < raw.length; i++) {
            long remaining = supply[raw[i]] - used[i] - minimum[i];
            if (remaining < 0) return 0;
            if (direct[i] > 0) possibleHigh = Math.min(possibleHigh, remaining / direct[i]);
        }
        return possibleHigh;
    }

    private long directCapacity(long[] used) {
        long cap = upper;
        for (int i = 0; i < raw.length; i++) {
            long available = supply[raw[i]] - used[i];
            if (available < 0) return 0;
            if (direct[i] > 0) cap = Math.min(cap, available / direct[i]);
        }
        return cap;
    }

    Result mergeInto(Map<CraftPattern<K>, Long> counts) {
        groups.sort(Comparator.comparingInt(group -> group.options.size()));
        long total = 0;
        long[] capacity = new long[raw.length];
        long[] penalties = new long[raw.length * PRICE_LEVELS];
        for (int n = groups.size() - 1; n >= 0; n--) {
            var group = groups.get(n);
            group.minimum = total;
            total = Math.addExact(total, group.options.get(0).cost);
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
        mergeComplete = complete;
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

    boolean mergeComplete() { return mergeComplete; }

    boolean provesImpossible() { return impossible || mergeComplete && best == null; }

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
            int charge = Java17Compat.ceilDiv(size * group.options.size(), 8);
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
