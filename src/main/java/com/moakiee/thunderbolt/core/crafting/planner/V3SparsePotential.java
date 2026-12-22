package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Find a nonnegative inventory valuation that no enabled pattern can increase.
 * Start at the target. A zero-priced output imposes no constraint until some
 * other priced output of that same recipe brings it into the model. Include
 * every primary and side producer of every key given positive weight.
 *
 * The floating-point dictionary only proposes weights. An exact check of all
 * original constraints, including the stock inequality, is the sole proof.
 */
final class V3SparsePotential<K> {
    private static final long UNIT = 1L << 40;
    // Expand tiny prices before rounding. A low price can lead to
    // an expensive upstream ingredient and change the whole valuation.
    private static final double MIN_PRICE = 0x1.0p-46;
    // Leave room in a signed long for slot counts and sums of products.
    private static final long MAX_WEIGHT = 1L << 32;
    private final CraftGraph<K> graph;
    private final CraftPlannerV3.Budget budget;
    private final V3BlockedSupply<K> startup;
    private final List<K> keys = new ArrayList<>();
    private final Map<K, Integer> ids = new HashMap<>();
    private final Set<K> expanded = new HashSet<>();
    private final Set<CraftPattern<K>> seen = new HashSet<>();
    private final Set<Map<Integer, Long>> constraints = new LinkedHashSet<>();
    private final int width, capacity;
    private V3BlockedSupply<K> wideCheck;
    private long largestLot = 1;
    private double[] inputScale;
    private V3SparseDictionary dictionary;
    private final V3ExchangeBound exchange;

    private enum Pricing { STOCK, SPARSE, QUICK, REMAINING }

    static <K> boolean quick(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget) {
        return attempt(graph, target, amount, budget, Pricing.QUICK, true);
    }

    static <K> boolean reprice(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget) {
        return attempt(graph, target, amount, budget, Pricing.REMAINING, false)
                || attempt(graph, target, amount, budget, Pricing.SPARSE, false);
    }

    // The stock bound also applies to growing vector systems. Only the
    // V3 planner can additionally assume its non-growing dispatch contract.
    static <K> boolean proveNonGrowing(CraftGraph<K> graph, K target, long amount,
            CraftPlannerV3.Budget budget, boolean preferSparse, boolean truncated) {
        // A tight allowance on a fully admitted graph can pay for the
        // feedback constraints before a dense valuation. A truncated
        // graph starts with the cheapest rows and defers feedback.
        if (preferSparse && !truncated && attempt(graph, target, amount, budget, Pricing.REMAINING, true))
            return true;
        return prove(graph, target, amount, budget, preferSparse)
                || attempt(graph, target, amount, budget, preferSparse ? Pricing.SPARSE : Pricing.REMAINING, true);
    }

    static <K> boolean prove(CraftGraph<K> graph, K target, long amount,
            CraftPlannerV3.Budget budget, boolean preferSparse) {
        // When the input closure itself did not fit, prefer a certificate
        // with few incident rows. The stock objective can use the balance.
        return preferSparse && attempt(graph, target, amount, budget, Pricing.SPARSE, false)
                || attempt(graph, target, amount, budget, Pricing.STOCK, false);
    }

    private static <K> boolean attempt(CraftGraph<K> graph, K target, long amount,
            CraftPlannerV3.Budget budget, Pricing pricing, boolean feedback) {
        PlanningCancellation.check();
        if (budget.refused || budget.remaining() == 0 || amount >= Sat.SAT || amount <= graph.stock(target)
                || graph.hasHostFeedbackSeeds() || !graph.seedOnlyKeys().isEmpty()) return false;
        try {
            return new V3SparsePotential<>(graph, budget, amount, pricing, feedback).solve(target, amount, pricing);
        } catch (ArithmeticException overflow) {
            // A smaller valuation may still work. Never use a wrapped sum.
            return false;
        }
    }

    private V3SparsePotential(CraftGraph<K> graph, CraftPlannerV3.Budget budget, long amount,
            Pricing pricing, boolean feedback) {
        this.graph = graph;
        this.budget = budget;
        // A short pass can retain even cold recipes. This weakens the
        // bound but avoids searching every producer before the first pivot.
        startup = pricing == Pricing.QUICK ? null : new V3BlockedSupply<>(graph, budget);
        exchange = feedback ? new V3ExchangeBound(budget, amount) : null;
        // The transpose has one variable per material and one row per recipe.
        width = Math.min(V3SupplyColumns.MAX_ROWS, budget.remaining());
        capacity = Math.min(V3SupplyColumns.MAX_COLUMNS, budget.remaining() / 2);
    }

    private int id(K key) {
        return ids.computeIfAbsent(key, k -> {
            keys.add(k);
            return keys.size() - 1;
        });
    }

    private boolean expand(K key) {
        var sides = graph.sideProducers(key);
        if (sides == null || !add(graph.patternsFor(key)) || !add(sides)) return false;
        expanded.add(key);
        return true;
    }

    private boolean cannotStart(CraftPattern<K> p) {
        if (startup != null) return startup.cannotStart(p);
        // A single row can fill a whole basis through its side outputs.
        // Spend at most the cost of reading that row on a startup check,
        // shared across its different output orientations.
        int sides = p.byproducts().size();
        if ((long) sides * sides < width) return false;
        if (wideCheck == null) wideCheck = new V3BlockedSupply<>(graph, budget.slice(sides));
        return wideCheck.cannotStart(p);
    }

    private boolean add(List<CraftPattern<K>> producers) {
        for (var p : producers) {
            PlanningCancellation.check();
            if (!budget.spend()) return false;
            if (!seen.add(p)) continue;
            if (!V3StockSupport.ordinary(p) || p.inputs().size() >= budget.remaining()
                    || !budget.spend(1 + p.inputs().size())) return false;
            if (cannotStart(p)) continue;
            if (budget.refused || p.byproducts().size() >= budget.remaining()
                    || !budget.spend(1 + p.byproducts().size())) return false;
            int firstNew = keys.size();
            var row = new LinkedHashMap<Integer, Long>();
            int slots = 0;
            for (var in : p.inputs()) {
                if ((++slots & 255) == 0) PlanningCancellation.check();
                row.merge(id(in.key()), in.amount(), Math::addExact);
            }
            row.merge(id(p.output()), -p.outputAmount(), Math::addExact);
            for (var side : p.byproducts()) {
                if ((++slots & 255) == 0) PlanningCancellation.check();
                row.merge(id(side.key()), -side.amount(), Math::addExact);
            }
            if (keys.size() > width) return false;
            row.values().removeIf(v -> v == 0);
            largestLot = Math.max(largestLot, -row.getOrDefault(0, 0L));
            if (inputScale != null && keys.size() > firstNew) estimateUnits(row, firstNew);
            if (exchange != null) {
                if (reserveSeed(p, row)) continue;
                int from = -1;
                if (p.inputs().size() == 1) {
                    var input = p.inputs().getFirst();
                    int key = ids.get(input.key());
                    if (row.getOrDefault(key, 0L) == input.amount()) from = key;
                    if (from >= 0 && p.byproducts().isEmpty() && exchange.needs(ids.get(p.output()))
                            && graph.patternsFor(p.output()).size() == 1 && !graph.maySupplyAsSide(p.output())) {
                        exchange.require(from, input.amount(), p.outputAmount(), graph.stock(p.output()));
                    }
                }
                if (exchange.defer(from, row)) continue;
                if (budget.refused) return false;
            }
            // Identical orientations and duplicate slots impose one and
            // the same inequality. A pure debit is already nonnegative.
            if (row.values().stream().noneMatch(v -> v < 0) || !constraints.add(row)) continue;
            if (constraints.size() > capacity || !budget.spend() || !dictionary.append(row)) return false;
        }
        return !budget.refused;
    }

    // Raw prices are in different units (e.g. an ingot and a tank of
    // fluid). Estimate how many units of each new input pay for one unit
    // of priced output. The first quote fixes the ranking for this basis.
    // The initial target row has no price yet, so its inputs keep unit scale.
    private void estimateUnits(Map<Integer, Long> row, int firstNew) {
        double credit = 0;
        for (var e : row.entrySet()) {
            int i = e.getKey();
            if (i < firstNew && e.getValue() < 0) credit -= e.getValue() * dictionary.value(i) / UNIT;
        }
        if (!(credit > 0) || !Double.isFinite(credit)) return;
        for (var e : row.entrySet()) {
            if (e.getKey() >= firstNew && e.getValue() > 0) inputScale[e.getKey()] = e.getValue() / credit;
        }
    }

    // Every positive price opens all its producer rows. A pivot on
    // that material can couple each pair of rows. Charge this exposure
    // only in the ranking, in units of net demand per material column.
    private double priceColumn(int id, double exposure) {
        K key = keys.get(id);
        long stock = graph.stock(key);
        var sides = graph.sideProducers(key);
        var primary = graph.patternsFor(key);
        // A raw leaf cannot introduce another row or require a new solve.
        if (primary.isEmpty() && sides != null && sides.isEmpty()) expanded.add(key);
        if (exposure == 0) return Math.max(1.0 / 65_536, stock);
        double degree = (double) primary.size() + (sides == null ? width : sides.size());
        // Side indexes of a wide producer often repeat the same rows
        // under many output keys. Count only still unopened rows in the
        // estimate. Expansion itself always visits the complete index.
        if (wideCheck != null && sides != null && (long) sides.size() * sides.size() >= width) {
            if (!budget.spend(1 + sides.size() / 8)) return 0;
            degree = primary.size();
            int visited = 0;
            for (var route : sides) {
                if ((++visited & 255) == 0) PlanningCancellation.check();
                if (!seen.contains(route)) degree++;
            }
        }
        // A direct stock bound needs whole batches. A conversion cycle may
        // instead carry only a fraction of one input per target.
        double units = inputScale[id];
        if (exchange == null || units <= 0) units = Math.max(1, units);
        return stock + exposure * units * (degree + 1) * degree / 2;
    }

    private boolean solve(K target, long amount, Pricing pricing) {
        long need = amount - graph.stock(target);
        // Estimate the work of an extra column between the two extremes
        // of touching one row and a dense pass. In the short probe, rank
        // alternatives by that estimate relative to the actual allowance.
        double exposure = switch (pricing) {
            case STOCK -> 0;
            case SPARSE -> (double) need / width;
            case QUICK -> need * Math.sqrt(width) / budget.remaining();
            case REMAINING -> (double) need / budget.remaining();
        };
        if (!budget.spend(1 + (width + capacity) / 128)) return false;
        if (exposure != 0) inputScale = new double[width];
        id(target);
        dictionary = V3SparseDictionary.incremental(width, capacity + 1, budget);
        dictionary.supply(0, -UNIT);
        dictionary.add(0, 0, 1);
        var pending = new ArrayList<K>();
        pending.add(target);
        int priced = 1;
        while (!pending.isEmpty()) {
            for (var k : pending) if (!expand(k)) return false;
            pending.clear();
            if (!budget.spend(keys.size() - priced)) return false;
            for (; priced < keys.size(); priced++) {
                if ((priced & 255) == 0) PlanningCancellation.check();
                dictionary.cost(priced, priceColumn(priced, exposure));
            }
            if (budget.refused || !dictionary.solve() || dictionary.value(0) < UNIT - 1) return false;
            double cost = 0;
            for (int j = dictionary.nextRecipe(0); j >= 0; j = dictionary.nextRecipe(j + 1)) {
                if (!budget.spend()) return false;
                double weight = dictionary.value(j) / UNIT;
                if (weight < MIN_PRICE) continue;
                var key = keys.get(j);
                if (j != 0) cost += weight * graph.stock(key);
                if (!expanded.contains(key)) pending.add(key);
            }
            // Keep a near miss open up to the next whole lot. This is
            // only a stopping heuristic. The integer check below uses all
            // actual net changes, including target draws and side outputs.
            if (cost > need && !pending.isEmpty()) {
                var goals = graph.patternsFor(target);
                if (goals.size() != 1 && (exchange != null || largestLot <= need)) return false;
                long lot = goals.size() == 1 ? Math.max(largestLot, goals.getFirst().outputAmount()) : largestLot;
                if (cost > (double) Sat.ceilDiv(need, lot) * lot) return false;
            }
            if (!pending.isEmpty()) continue;
            if (verify(amount)) return true;
            // Rounding can make a near-zero dependency significant. Only
            // reopen it after an unsuccessful integer check. Every retry
            // expands at least one new key in this same dictionary.
            if (exchange != null || budget.refused || !budget.spend(keys.size())) return false;
            for (int j = dictionary.nextRecipe(0); j >= 0; j = dictionary.nextRecipe(j + 1)) {
                if (dictionary.value(j) > 0 && !expanded.contains(keys.get(j))) pending.add(keys.get(j));
            }
        }
        return false;
    }

    // A one-unit rounding debt on a tight conversion can circle indefinitely.
    // Approximate fractional quotes by continued fractions and align the
    // scale to a common denominator while it fits. This only selects a
    // candidate. The integer inequalities remain the entire certificate.
    private long alignedScale(long limit) {
        if (limit <= 1) return limit;
        long unit = 1;
        for (int j = dictionary.nextRecipe(0); j >= 0; j = dictionary.nextRecipe(j + 1)) {
            PlanningCancellation.check();
            double price = dictionary.value(j) / UNIT;
            double fraction = price - Math.floor(price);
            long previous = 0, denominator = 1;
            while (fraction > MIN_PRICE) {
                if (!budget.spend()) return 0;
                double inverse = 1 / fraction;
                long quotient = (long) inverse;
                if (quotient > (limit - previous) / denominator) break;
                long next = previous + quotient * denominator;
                if (Math.abs(price - Math.rint(price * next) / next) <= MIN_PRICE * Math.max(1, price)) {
                    long factor = next / V3BatchPresolve.gcd(unit, next);
                    if (factor <= limit / unit) unit *= factor;
                    break;
                }
                previous = denominator;
                denominator = next;
                fraction = inverse - quotient;
            }
        }
        return limit - limit % unit;
    }

    private boolean verify(long amount) {
        if (!budget.spend(keys.size())) return false;
        long[] weights = new long[keys.size()];
        double max = 1;
        for (int j = 0; j < weights.length; j++) max = Math.max(max, dictionary.value(j) / UNIT);
        long scale = alignedScale((long) Math.min(Sat.SAT / amount, MAX_WEIGHT / max));
        if (scale <= 0) return false;
        for (int j = 0; j < weights.length; j++) {
            if (expanded.contains(keys.get(j))) weights[j] = Math.round(dictionary.value(j) / UNIT * scale);
        }
        // Rounding can underpay one side of an exchange. Raise only already
        // expanded inputs, then recheck every constraint affected by the raise.
        boolean changed;
        do {
            changed = false;
            for (var row : constraints) {
                PlanningCancellation.check();
                if (!budget.spend(1 + row.size())) return false;
                long paid = 0;
                for (var e : row.entrySet())
                    paid = Math.addExact(paid, Math.multiplyExact(e.getValue(), weights[e.getKey()]));
                if (paid >= 0) continue;
                if (!raise(row, weights, Math.negateExact(paid))) return false;
                changed = true;
            }
        } while (changed);
        long cost = 0;
        for (int i = 1; i < weights.length; i++)
            cost = Sat.add(cost, Sat.mul(graph.stock(keys.get(i)), weights[i]));
        if (weights[0] <= 0 || cost >= Sat.SAT) return false;
        long need = amount - graph.stock(keys.getFirst());
        // A deferred column was not included in the divisibility calculation.
        if (exchange != null) return cost / weights[0] < need && exchange.verify(weights);
        if (cost / weights[0] < need) return true;
        return indivisible(weights, need) || largestLot > need && disconnected(weights, need, cost);
    }

    // A sole refill consumes the seed itself, makes more of the same key
    // and has no other product. Single-input withdrawals no larger than
    // the seed can always be dispatched first. If their bill exceeds the
    // stock, the next withdrawal and the refill both stall. Other outlets
    // are given the seed for free by the exchange proof.
    private boolean reserveSeed(CraftPattern<K> p, Map<Integer, Long> row) {
        K key = p.output();
        int out = ids.get(key);
        long gain = -row.getOrDefault(out, 0L);
        if (gain <= 0 || gain >= p.outputAmount() || !p.byproducts().isEmpty()
                || graph.patternsFor(key).size() != 1 || graph.sideProducers(key) == null
                || !graph.sideProducers(key).isEmpty()) return false;
        long seed = p.outputAmount() - gain;
        if (out != 0) {
            exchange.reserveSeed(out, seed);
            return true;
        }
        return isolatedSeed(p, seed);
    }

    private boolean isolatedSeed(CraftPattern<K> product, long seed) {
        K key = product.output();
        // A growing self-loop needs a return path from the goal to at
        // least one other input. Only ancestors of those inputs can form
        // that path. With exactly one seed, an immediately enabled unary
        // outlet could run first and prevent every refill.
        var reached = new HashSet<K>();
        var ancestors = new ArrayList<K>();
        for (var in : product.inputs()) {
            PlanningCancellation.check();
            if (!key.equals(in.key()) && reached.add(in.key())) ancestors.add(in.key());
        }
        for (int i = 0; i < ancestors.size(); i++) {
            PlanningCancellation.check();
            K next = ancestors.get(i);
            var sides = graph.sideProducers(next);
            if (sides == null || !budget.spend()) return false;
            for (var routes : List.of(graph.patternsFor(next), sides)) {
                for (var route : routes) {
                    PlanningCancellation.check();
                    if (!budget.spend(1 + route.inputs().size()) || !V3StockSupport.ordinary(route)) return false;
                    int slots = 0;
                    for (var in : route.inputs()) {
                        if ((++slots & 255) == 0) PlanningCancellation.check();
                        if (key.equals(in.key())) {
                            if (graph.stock(key) != seed || route.inputs().size() != 1 || in.amount() > seed)
                                return false;
                        } else if (reached.add(in.key())) {
                            ancestors.add(in.key());
                        }
                    }
                }
            }
        }
        return true;
    }

    // Outside the retained rows, no priced material can increase. Omitting
    // those pure debits only helps. In the remaining system each net change
    // is a multiple of the gcd of its coefficients, including target draws.
    // Fractional leftovers cannot fund even one more such change.
    private boolean indivisible(long[] weights, long need) {
        if (!budget.spend(weights.length)) return false;
        long[] units = new long[weights.length];
        for (var row : constraints) {
            PlanningCancellation.check();
            if (!budget.spend(1 + 2 * row.size())) return false;
            boolean credits = false;
            for (var e : row.entrySet()) {
                if (e.getValue() < 0 && weights[e.getKey()] > 0) {
                    credits = true;
                    break;
                }
            }
            if (!credits) continue;
            for (var e : row.entrySet()) {
                int i = e.getKey();
                units[i] = V3BatchPresolve.gcd(units[i], Math.absExact(e.getValue()));
            }
        }
        long available = 0;
        for (int i = 1; i < weights.length; i++) {
            long stock = graph.stock(keys.get(i));
            if (units[i] > 1) stock -= stock % units[i];
            available = Sat.add(available, Sat.mul(stock, weights[i]));
        }
        long step = Math.max(1, units[0]);
        return available < Sat.SAT && available / weights[0] / step < Math.ceilDiv(need, step);
    }

    // No firing can raise the total valuation. A row whose net debits
    // exceed the entire initial inventory can never fire, even once.
    // Join all priced materials touched by each remaining row. Stock
    // outside the goal's component cannot contribute to this order.
    private boolean disconnected(long[] weights, long need, long cost) {
        long initial = Sat.add(cost, Sat.mul(weights[0], graph.stock(keys.getFirst())));
        if (initial >= Sat.SAT || !budget.spend(weights.length)) return false;
        int[] component = new int[weights.length];
        for (int i = 0; i < component.length; i++) component[i] = i;
        for (var row : constraints) {
            PlanningCancellation.check();
            if (!budget.spend(1 + 2 * row.size())) return false;
            long debit = 0;
            for (var entry : row.entrySet()) {
                if (entry.getValue() > 0)
                    debit = Sat.add(debit, Sat.mul(entry.getValue(), weights[entry.getKey()]));
            }
            if (debit > initial) continue;
            int root = -1;
            for (int k : row.keySet()) {
                if (weights[k] == 0) continue;
                if (root < 0) root = find(component, k);
                else component[find(component, k)] = root;
            }
        }
        long available = 0;
        int goal = find(component, 0);
        for (int i = 1; i < weights.length; i++) {
            if (find(component, i) == goal)
                available = Sat.add(available, Sat.mul(weights[i], graph.stock(keys.get(i))));
        }
        return available / weights[0] < need;
    }

    private static int find(int[] parent, int k) {
        while (parent[k] != k) {
            parent[k] = parent[parent[k]];
            k = parent[k];
        }
        return k;
    }

    private boolean raise(Map<Integer, Long> row, long[] weights, long deficit) {
        if (!budget.spend(row.size())) return false;
        int choice = -1;
        double largest = 0;
        for (var entry : row.entrySet()) {
            int id = entry.getKey();
            double hint = entry.getValue() * dictionary.value(id);
            if (hint > largest && expanded.contains(keys.get(id))) {
                choice = id;
                largest = hint;
            }
        }
        if (choice < 0) return false;
        long extra = Sat.ceilDiv(deficit, row.get(choice));
        weights[choice] = Math.addExact(weights[choice], extra);
        return weights[choice] < Sat.SAT;
    }
}
