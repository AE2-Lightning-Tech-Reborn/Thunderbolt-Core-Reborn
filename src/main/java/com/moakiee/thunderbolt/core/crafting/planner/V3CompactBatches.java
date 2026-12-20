package com.moakiee.thunderbolt.core.crafting.planner;

import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Budget;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Meet a small assembly DAG and its raw suppliers at the physical tag members. Enumerate each
 * affordable supplier mix once, including its co-products and minimum primary demand. Each
 * quantity probe independently splits the assembly demand and filters the same inventory rows.
 * The projection may omit alternatives. Only a replay against the full graph can answer an order.
 */
final class V3CompactBatches<K> {
    static final int MAX_UNITS = 256;
    private static final int MAX_BATCHES = 32;
    private static final int MAX_STATES = 2_048;
    private static final int MAX_WORK = 4_096;

    record Selection<K>(Map<CraftPattern<K>, Long> counts, boolean exhausted) {}

    private final PrimaryInputIndex<K> index;
    private final ArrayList<CraftPattern<K>> routes = new ArrayList<>();
    private final int[] order, choices, stock, quantity, side;
    private final boolean[] raw, supplied;
    private int groups, firstTag;
    private int members, suppliers;
    private int states, capacity;
    private boolean truncated;
    private int[] parent, source;
    private long[] cost;
    // Stock plus 32 batches of both primary and side output fits a signed short.
    private short[] available, required;

    private V3CompactBatches(PrimaryInputIndex<K> index, int[] order) {
        this.index = index;
        this.order = order;
        int n = index.keys.size();
        stock = new int[n];
        raw = new boolean[n];
        supplied = new boolean[n];
        choices = new int[index.patternCount];
        quantity = new int[index.inputCount];
        side = new int[index.patternCount];
        Arrays.fill(side, -1);
    }

    static <K> V3CompactBatches<K> compile(CraftGraph<K> graph, PrimaryInputIndex<K> index) {
        if (!graph.hasTagConversions() || index.keys.size() > Integer.SIZE || index.patternCount > Integer.SIZE)
            return null;
        var order = V3MaterialSearch.topologicalOrder(index);
        if (order == null) return null;
        var model = new V3CompactBatches<>(index, order);
        return model.read(graph) && model.partition() ? model : null;
    }

    private boolean read(CraftGraph<K> graph) {
        int slot = 0;
        for (int k = 0; k < stock.length; k++) {
            K key = index.keys.get(k);
            long stored = graph.ordinaryStock(key);
            if (stored > MAX_UNITS) return false;
            stock[k] = (int) stored;
            for (var route : graph.patternsFor(key)) {
                int p = routes.size();
                routes.add(route);
                if (route.inputs().isEmpty() || route.outputAmount() > MAX_UNITS || route.byproducts().size() > 1)
                    return false;
                for (var input : route.inputs()) {
                    if (input.amount() > MAX_UNITS || !CraftPlannerV3.bounded(input.exactAmount(), input.amount()))
                        return false;
                    quantity[slot++] = (int) input.amount();
                }
                for (var by : route.byproducts()) {
                    if (by.amount() > MAX_UNITS || !CraftPlannerV3.bounded(by.exactAmount(), by.amount())) return false;
                    side[p] = index.keyId(by.key());
                    if (side[p] >= 0) supplied[side[p]] = true;
                }
            }
        }
        return true;
    }

    private boolean partition() {
        for (int k = 0; k < stock.length; k++)
            raw[k] = !supplied[k] && index.patternStarts[k] == index.patternStarts[k + 1];
        for (int k : order) {
            int first = index.patternStarts[k], end = index.patternStarts[k + 1];
            if (first == end) continue;
            boolean terminal = true;
            for (int p = first; p < end; p++) if (routes.get(p).executionCost() == 0) terminal = false;
            for (int j = index.inputStarts[first]; j < index.inputStarts[end]; j++)
                if (!raw[index.inputKeys[j]]) terminal = false;
            if (terminal) {
                supplied[k] = true;
                for (int p = first; p < end; p++) if (!dominated(p, first, end)) suppliers |= 1 << p;
                continue;
            }
            // The two halves can share raw stock, but the assembly must never feed a supplier.
            if (supplied[k]) return false;
            order[groups++] = k;
            for (int p = first; p < end; p++) {
                if (side[p] >= 0) return false;
                int j = p;
                while (j > first && rank(p) < rank(choices[j - 1])) {
                    choices[j] = choices[j - 1];
                    j--;
                }
                choices[j] = p;
            }
        }
        if (groups == 0 || suppliers == 0) return false;
        firstTag = groups;
        outer: while (firstTag > 0) {
            int k = order[firstTag - 1], ids = 0;
            for (int p = index.patternStarts[k]; p < index.patternStarts[k + 1]; p++) {
                if (routes.get(p).executionCost() != 0) break outer;
                int member = index.inputKeys[index.inputStarts[p]];
                if (!supplied[member] && !raw[member]) break outer;
                ids |= 1 << member;
            }
            members |= ids;
            firstTag--;
        }
        capacity = countStates();
        return true;
    }

    private int rank(int p) {
        int sum = 0;
        for (int j = index.inputStarts[p]; j < index.inputStarts[p + 1]; j++) sum += quantity[j];
        return (int) (MAX_UNITS * sum / routes.get(p).outputAmount());
    }

    // Identical yields from a single raw stock. Keep distinct equal-price expansions.
    private boolean dominated(int p, int first, int end) {
        var route = routes.get(p);
        if (!route.byproducts().isEmpty() || route.inputs().size() != 1) return false;
        int i = index.inputStarts[p];
        for (int q = first; q < end; q++) {
            var alt = routes.get(q);
            if (alt.outputAmount() != route.outputAmount() || !alt.byproducts().isEmpty()
                    || alt.inputs().size() != 1 || alt.executionCost() > route.executionCost()) continue;
            int j = index.inputStarts[q];
            if (index.inputKeys[i] == index.inputKeys[j] && quantity[j] < quantity[i]) return true;
        }
        return false;
    }

    // Charge each route to its first raw key, combining repeated slots. Ignoring other
    // inputs gives an upper bound on row count, so small inventories need small arrays.
    private int countStates() {
        int total = 1;
        for (int k = 0; k < stock.length; k++) {
            if (!raw[k] || stock[k] == 0) continue;
            int[] ways = new int[stock[k] + 1];
            Arrays.fill(ways, 1);
            for (int bits = suppliers; bits != 0; bits &= bits - 1) {
                int p = Integer.numberOfTrailingZeros(bits);
                int first = index.inputStarts[p];
                if (index.inputKeys[first] != k) continue;
                int units = 0;
                for (int j = first; j < index.inputStarts[p + 1]; j++) if (index.inputKeys[j] == k) units += quantity[j];
                for (int i = units; i <= stock[k]; i++)
                    if ((ways[i] += ways[i - units]) > MAX_STATES / total) return MAX_STATES + 1;
            }
            total *= ways[stock[k]];
        }
        return total;
    }

    boolean hasRows() {
        return states > 0;
    }

    boolean crowded() {
        return capacity > MAX_STATES;
    }

    Selection<K> select(long amount, Budget budget, int reserve) {
        if (amount > MAX_UNITS || budget.remaining() <= reserve) return null;
        var run = new Run(budget, budget.used + Math.min(MAX_WORK, budget.remaining() - reserve));
        if (states == 0) enumerate(run);
        run.demand[0] = (int) amount;
        if (!run.search()) return new Selection<>(Map.of(), !truncated && !run.cut);
        var fired = new IdentityHashMap<CraftPattern<K>, Long>();
        for (int p = 0; p < routes.size(); p++) if (run.count[p] > 0) fired.put(routes.get(p), (long) run.count[p]);
        return new Selection<>(fired, false);
    }

    private void enumerate(Run run) {
        int size = Math.min(MAX_STATES, capacity);
        parent = new int[size];
        source = new int[size];
        cost = new long[size];
        available = new short[size * stock.length];
        required = new short[available.length];
        for (int k = 0; k < stock.length; k++) available[k] = (short) stock[k];
        states = 1;
        truncated = !expand(run, 0, 0, suppliers, stock.clone(), new int[stock.length]);
    }

    // Nondecreasing pattern ids enumerate each multiset once. The first batch needs
    // one unit of primary demand. Each further batch requires another whole yield.
    private boolean expand(Run run, int depth, int previous, int options, int[] left, int[] minimum) {
        if (depth == MAX_BATCHES) return false;
        for (; options != 0; options &= options - 1) {
            int p = Integer.numberOfTrailingZeros(options);
            boolean fits = true;
            for (int j = index.inputStarts[p]; j < index.inputStarts[p + 1]; j++)
                if ((left[index.inputKeys[j]] -= quantity[j]) < 0) fits = false;
            if (fits) {
                if (states == parent.length || !run.spend(1)) return false;
                int id = states++;
                parent[id] = previous;
                source[id] = p;
                var route = routes.get(p);
                cost[id] = cost[previous] + route.executionCost();
                int primary = index.output()[p], other = side[p];
                int out = (int) route.outputAmount();
                int extra = other < 0 ? 0 : (int) route.byproducts().get(0).amount();
                int support = previous != 0 && source[previous] == p ? out : 1;
                minimum[primary] += support;
                left[primary] += out;
                if (other >= 0) left[other] += extra;
                for (int k = 0; k < stock.length; k++) {
                    available[id * stock.length + k] = (short) left[k];
                    required[id * stock.length + k] = (short) minimum[k];
                }
                if (!expand(run, depth + 1, id, options, left, minimum)) return false;
                minimum[primary] -= support;
                left[primary] -= out;
                if (other >= 0) left[other] -= extra;
            }
            for (int j = index.inputStarts[p]; j < index.inputStarts[p + 1]; j++)
                left[index.inputKeys[j]] += quantity[j];
        }
        return true;
    }

    private final class Run {
        private final Budget budget;
        private final int limit;
        private final int[] count = new int[routes.size()];
        private final int[] demand = new int[stock.length];
        private int[] viable;
        private boolean cut;

        Run(Budget budget, int limit) {
            this.budget = budget;
            this.limit = limit;
        }

        boolean spend(int work) {
            if (cut || work > limit - budget.used || !budget.spend(work)) cut = true;
            return !cut;
        }

        boolean search() {
            viable = new int[states];
            for (int i = 0; i < states; i++) viable[i] = i;
            return assign(0, states);
        }

        boolean assign(int group, int size) {
            while (group < groups) {
                int k = order[group++];
                int need = demand[k] - stock[k];
                if (need > 0) return split(group, index.patternStarts[k], index.patternStarts[k + 1], need, size);
            }
            int best = -1;
            outer: for (int i = 0; i < size; i++) {
                if ((i & 15) == 0 && !spend(1)) break;
                int id = viable[i];
                if (best >= 0 && cost[id] >= cost[best]) continue;
                for (int k = 0; k < stock.length; k++) if (required[id * stock.length + k] > demand[k]) continue outer;
                best = id;
                if (best == 0) break;
            }
            for (int id = best; id > 0; id = parent[id]) count[source[id]]++;
            return best >= 0;
        }

        boolean split(int group, int first, int end, int need, int size) {
            if (group > firstTag) {
                if (!spend(Java17Compat.ceilDiv(size, 16))) return false;
                for (int i = 0; i < size;) {
                    if (affordable(viable[i], group, first, need)) i++;
                    else remove(i, --size);
                }
                if (size == 0) return false;
            }
            int p = choices[first];
            int out = (int) routes.get(p).outputAmount();
            int max = Java17Compat.ceilDiv(need, out);
            if (max > MAX_UNITS) {
                cut = true;
                return false;
            }
            for (int n = max; n >= (first + 1 == end ? max : 0); n--) {
                if (!spend(1)) return false;
                int next = reserve(p, n, size);
                count[p] = n;
                if (next > 0 && (n * out >= need ? assign(group, next)
                        : split(group, first + 1, end, need - n * out, next))) return true;
                reserve(p, -n, 0);
                count[p] = 0;
            }
            return false;
        }

        // Keep surviving rows in a prefix. A child only permutes its own prefix, so
        // restoring the parent's length restores every sibling choice without copying.
        int reserve(int p, int n, int size) {
            for (int j = index.inputStarts[p]; j < index.inputStarts[p + 1]; j++) {
                int k = index.inputKeys[j];
                demand[k] += n * quantity[j];
                if (n <= 0 || !raw[k] && (!supplied[k] || demand[k] <= stock[k])) continue;
                if (size > 64 && !spend(size / 64)) size = 0;
                for (int i = 0; i < size;) {
                    if (available[viable[i] * stock.length + k] >= demand[k]) i++;
                    else remove(i, --size);
                }
            }
            return size;
        }

        private void remove(int index, int last) {
            int old = viable[index];
            viable[index] = viable[last];
            viable[last] = old;
        }

        // Remaining tags have only physical inputs. Give each tag all spare stock
        // independently, smallest bundles first. Even that optimistic total must fit
        // in the union of its members, counted once across competing tags.
        boolean affordable(int id, int group, int from, int need) {
            int base = id * stock.length;
            int units = 0;
            for (int g = group - 1; g < groups; g++) {
                int key = order[g];
                int n = g == group - 1 ? need : demand[key] - stock[key];
                if (n <= 0) continue;
                int first = g == group - 1 ? from : index.patternStarts[key];
                for (int j = first; j < index.patternStarts[key + 1] && n > 0; j++) {
                    int slot = index.inputStarts[choices[j]], k = index.inputKeys[slot];
                    int used = Math.min(n, (available[base + k] - demand[k]) / quantity[slot]);
                    units += used * quantity[slot];
                    n -= used;
                }
                if (n > 0) return false;
            }
            for (int bits = members; bits != 0; bits &= bits - 1) {
                int k = Integer.numberOfTrailingZeros(bits);
                units -= available[base + k] - demand[k];
            }
            return units <= 0;
        }
    }
}
