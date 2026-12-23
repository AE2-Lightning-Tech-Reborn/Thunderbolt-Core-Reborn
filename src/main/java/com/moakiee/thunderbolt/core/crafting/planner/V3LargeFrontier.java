package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * A bounded constructive search when the full alternative closure did not fit. Only visit
 * producers for actual deficits. Freeze shared assembly routes but reprice raw inputs against
 * earlier reservations. The selected graph must itself fit the normal admission guard.
 * Failure here says nothing about other policies. Only an independent replay can succeed.
 */
final class V3LargeFrontier<K> {
    private static final int MAX_LAYERS = 96;
    private static final int MAX_COLUMNS_AND_SLOTS = CraftPlannerV2.MAX_REACHABLE_PLANNING_WORK / 2;
    final CraftGraph<K> graph;
    private final Map<K, List<CraftPattern<K>>> preferred;
    private final boolean quantityTrial;
    final CraftPlannerV3.Budget budget;
    private final Map<K, Long> stock = new HashMap<>();
    private final Map<CraftPattern<K>, Long> counts = new IdentityHashMap<>();
    private final Map<CraftPattern<K>, V3TokenLoop<K>> loops = new IdentityHashMap<>();
    private final Map<K, CraftPattern<K>> assemblies = new HashMap<>();
    final Map<K, CraftPattern<K>> bindings = new HashMap<>();
    private int replayWork;
    private CraftPlan<K> preview;
    private V3LargePrices.Recovery<K> recovery;
    boolean stocked;
    private boolean wide;
    private boolean shortLeaf;
    private boolean primaryFeedback;
    private Map<K, K> unaryInputs;
    private K shortKey;

    private V3LargeFrontier(CraftGraph<K> graph, CraftPlannerV3.Budget budget,
            Map<K, List<CraftPattern<K>>> preferred, boolean quantityTrial) {
        this.graph = graph;
        this.preferred = preferred;
        this.quantityTrial = quantityTrial;
        this.budget = budget;
    }

    static <K> boolean admits(CraftGraph<K> graph, K target, long amount) {
        if (amount <= 0 || amount >= Sat.SAT || graph.hasHostFeedbackSeeds() || !graph.seedOnlyKeys().isEmpty())
            return false;
        var routes = graph.patternsFor(target);
        if (routes.size() != 1) return !routes.isEmpty();
        var only = routes.get(0);
        return 1L + only.inputs().size() + only.byproducts().size() <= MAX_COLUMNS_AND_SLOTS;
    }

    static <K> CraftPlan<K> tryPlan(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget) {
        var plan = planOrPreview(graph, target, amount, budget, ignored -> null);
        return plan != null && plan.feasible() ? plan : null;
    }

    static <K> CraftPlan<K> planOrPreview(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget,
            Function<CraftGraph<K>, CraftPlan<K>> region) {
        return planOrPreview(graph, target, amount, budget, region, () -> false, false);
    }

    static <K> CraftPlan<K> planOrPreview(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget,
            Function<CraftGraph<K>, CraftPlan<K>> region, BooleanSupplier blocked, boolean quantityTrial) {
        return planOrPreview(graph, target, amount, budget, region, blocked, quantityTrial, null);
    }

    static <K> CraftPlan<K> planOrPreview(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget,
            Function<CraftGraph<K>, CraftPlan<K>> region, BooleanSupplier blocked, boolean quantityTrial,
            V3LargePrices.Recovery<K> recovery) {
        PlanningCancellation.check();
        if (!admits(graph, target, amount)) return null;
        var search = new V3LargeFrontier<>(graph, budget, null, quantityTrial);
        search.recovery = recovery;
        var answer = search.run(target, amount, region, blocked);
        return answer == null ? search.preview : answer;
    }

    static <K> CraftPlan<K> retry(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget,
            Map<K, List<CraftPattern<K>>> subset) {
        return new V3LargeFrontier<>(graph, budget, subset, true).run(target, amount, ignored -> null, () -> false);
    }

    /** Build a bounded missing-items preview without launching pricing on an already proven shortage. */
    static <K> CraftPlan<K> previewOnly(CraftGraph<K> graph, K target, long amount, CraftPlannerV3.Budget budget) {
        PlanningCancellation.check();
        if (!admits(graph, target, amount)) return null;
        var search = new V3LargeFrontier<>(graph, budget, Map.of(), true);
        var answer = search.run(target, amount, ignored -> null, () -> true);
        return answer == null ? search.preview : answer;
    }

    /**
     * Retain routes from a replayed ceiling plan or leaf-only shortage. Recompute counts,
     * stocks and loop startup for each trial. A unit route can serve a new remainder.
     */
    static <K> Map<K, List<CraftPattern<K>>> remember(CraftGraph<K> graph, CraftPlan<K> plan,
            CraftPlannerV3.Budget budget) {
        var missing = plan.missing();
        if (plan.firings().isEmpty() || missing.isEmpty() && !plan.feasible()) return null;
        for (K key : missing.keySet()) {
            if (!budget.spend() || !graph.patternsFor(key).isEmpty()) return null;
        }
        var selected = new HashMap<K, List<CraftPattern<K>>>();
        for (var route : plan.firings().keySet()) {
            if (!budget.spend(1 + route.inputs().size() + route.byproducts().size())) return null;
            selected.computeIfAbsent(route.output(), ignored -> new ArrayList<>()).add(route);
        }
        for (var entry : selected.entrySet()) {
            PlanningCancellation.check();
            var options = graph.patternsFor(entry.getKey());
            boolean batch = false;
            for (var route : entry.getValue()) {
                if (route.outputAmount() <= 1) continue;
                for (var input : route.inputs()) {
                    if (!budget.spend()) return null;
                    if (missing.containsKey(input.key())) {
                        batch = true;
                        break;
                    }
                }
                if (batch) break;
            }
            if (!batch && entry.getValue().size() == 1) continue;
            if (options.size() > V3LargePrices.MAX_CHOICES) return null;
            if (!budget.spend(options.size())) return null;
            var routes = new ArrayList<CraftPattern<K>>();
            for (var route : options)
                if (plan.firings().containsKey(route) || batch && route.outputAmount() == 1 && route.executionCost() > 0
                        && route.byproducts().isEmpty() && !route.hasStatefulInputs()) routes.add(route);
            entry.setValue(routes);
        }
        return selected;
    }

    List<CraftPattern<K>> routes(K key) {
        return preferred == null ? graph.patternsFor(key) : preferred.getOrDefault(key, graph.patternsFor(key));
    }

    private CraftPlan<K> run(K target, long amount, Function<CraftGraph<K>, CraftPlan<K>> region,
            BooleanSupplier blocked) {
        var pending = new Layer();
        pending.add(target, amount, false);
        boolean priced = preferred != null;
        Map<K, Long> returnedStock = null;
        int returnedRoutes = 0;
        for (int depth = 0; !pending.empty() && depth < MAX_LAYERS; depth++) {
            if (!priced && (wide || shortLeaf && depth > 2)) {
                priced = true;
                if ((wide || !shortInProjection(target, amount))
                        && (preview == null || !blocked.getAsBoolean())) {
                    var plan = new V3LargePrices<>(graph, amount, budget).tryPlan(target, region, recovery);
                    if (plan != null || budget.refused) return plan;
                }
            }
            // Fired primary edges never disappear, even in a contracted token
            // loop. Once the independent price attempt ran, an immediate cycle
            // cannot pass DAG replay. Keep the earlier shopping list.
            if (priced && primaryFeedback) return null;
            var next = new Layer();
            boolean bound = pending.tags.isEmpty() || new V3LargeTags<>(this, pending.material).bind(pending.tags);
            if ((preferred == null || preferred.isEmpty()) && bound && depth == 1 && !counts.isEmpty())
                preview = intermediatePreview(target, amount);
            if (!bound || !pending.expandInto(next)) {
                // A deeper shortage can be caused by an earlier, locally cheap choice.
                // A failed first assembly offers little evidence to justify a full retry.
                if (!priced && (wide || depth > 1) && !budget.refused) {
                    if (preview != null && blocked.getAsBoolean()) return preview;
                    return new V3LargePrices<>(graph, amount, budget).tryPlan(target, region, recovery);
                }
                return null;
            }
            // A chain of assemblies and co-products may ask for the entire
            // original order again. Give it another turn only while inventory
            // or the set of fired routes changes. Abandon just this ordering.
            if (priced && next.tags.isEmpty() && next.material.size() == 1
                    && next.material.getOrDefault(target, 0L) == amount && available(target) == 0) {
                if (!budget.spend(stock.size())) return null;
                if (returnedRoutes == counts.size() && stock.equals(returnedStock)) return null;
                returnedRoutes = counts.size();
                returnedStock = new HashMap<>(stock);
            }
            pending = next;
        }
        if (budget.refused || !budget.spend(replayWork)) return null;
        var plan = pending.empty() ? V3TokenLoop.replay(graph, counts, target, amount, loops, shortLeaf) : null;
        if (!priced && (plan == null || !plan.feasible() && !shortInProjection(target, amount))) {
            if ((plan != null || preview != null) && blocked.getAsBoolean()) return plan;
            var alternative = new V3LargePrices<>(graph, amount, budget).tryPlan(target, region, recovery);
            if (alternative != null) return alternative;
        }
        return plan;
    }

    /**
     * Save a compact physical shopping list before exploring a potentially cyclic supply
     * chain. Tag bindings are already explicit. A completed plan or a real leaf shortage
     * always supersedes this preview. Both replays refer to the original pattern objects.
     */
    private CraftPlan<K> intermediatePreview(K target, long amount) {
        int allowance = Math.min(2_048, budget.remaining() / 8);
        if (!loops.isEmpty() || replayWork > allowance / 2 || !budget.spend(2 * replayWork)) return null;
        var selected = new HashMap<K, List<CraftPattern<K>>>();
        for (var route : counts.keySet())
            selected.computeIfAbsent(route.output(), ignored -> new ArrayList<>()).add(route);
        var candidate = CraftPlannerV3.replay(graph.withPatterns(selected), counts, target, amount, true);
        if (candidate == null || candidate.feasible() || candidate.missing().containsKey(target)) return null;
        allowance -= 2 * replayWork;
        for (K key : candidate.missing().keySet()) {
            var routes = graph.patternsFor(key);
            if (routes.size() > allowance || !routes.isEmpty() && !budget.spend(routes.size())) return null;
            allowance -= routes.size();
            for (var route : routes) if (route.executionCost() == 0) return null;
        }
        // Retain all real routes and only the inventory this vector actually draws. This
        // also avoids copying unrelated warehouse contents on each optional preview.
        var replenished = graph.withStockLimits(candidate.usedStock()).withAdditionalStock(candidate.missing());
        var proof = CraftPlannerV3.replay(replenished, counts, target, amount);
        return proof != null && proof.feasible() ? candidate : null;
    }

    /**
     * A primary-only price projection cannot replenish a raw input from side outputs.
     * Check a mandatory charge through one extra unstocked assembly. Never apply this
     * test to the original material graph, where a real side output could pay the bill.
     */
    private boolean shortInProjection(K target, long amount) {
        long demand = amount - graph.ordinaryStock(target);
        if (shortKey == null || demand <= 0 || replayWork > budget.remaining() / 8
                || !budget.spend(replayWork)) return false;
        K child = null;
        int scanned = 0;
        for (var route : counts.keySet()) {
            if (target.equals(route.output()) || graph.ordinaryStock(route.output()) != 0) continue;
            for (var input : route.inputs()) {
                if ((++scanned & 255) == 0) PlanningCancellation.check();
                if (!shortKey.equals(input.key())) continue;
                if (child != null && !child.equals(route.output())) return false;
                child = route.output();
            }
        }
        long cost = child == null ? 0 : unitCharge(child, null, 0);
        long charge = unitCharge(target, child, cost);
        return charge > 0 && demand > graph.ordinaryStock(shortKey) / charge;
    }

    private long unitCharge(K output, K child, long perChild) {
        var routes = graph.patternsFor(output);
        if (routes.isEmpty() || routes.size() > V3LargePrices.MAX_CHOICES) return 0;
        long minimum = Sat.SAT;
        int scanned = 0;
        for (var route : routes) {
            if (route.inputs().size() >= budget.remaining() / 8 || !budget.spend(1 + route.inputs().size()))
                return 0;
            long need = 0;
            for (var input : route.inputs()) {
                if ((++scanned & 255) == 0) PlanningCancellation.check();
                if (shortKey.equals(input.key())) need = Sat.add(need, input.amount());
                else if (input.key().equals(child)) need = Sat.add(need, Sat.mul(perChild, input.amount()));
            }
            minimum = Math.min(minimum, need / route.outputAmount());
            if (minimum == 0) return 0;
        }
        return minimum;
    }

    long available(K key) {
        Long amount = stock.get(key);
        return amount == null ? graph.ordinaryStock(key) : amount;
    }

    long withdraw(K key, long amount) {
        long balance = available(key) - amount;
        stock.put(key, Math.max(0, balance));
        return -balance;
    }

    // Each chosen column or slot can introduce at most one additional distinct material key.
    boolean record(CraftPattern<K> route, long times) {
        if (!counts.containsKey(route)) {
            long width = 1L + route.inputs().size() + route.byproducts().size();
            if (width > MAX_COLUMNS_AND_SLOTS - replayWork) return false;
            replayWork += (int) width;
        }
        return counts.merge(route, times, Sat::add) < Sat.SAT;
    }

    private boolean tag(K key) {
        var options = graph.patternsFor(key);
        return !options.isEmpty() && options.get(0).executionCost() == 0;
    }

    private final class Layer {
        final Map<K, Long> material = new LinkedHashMap<>();
        final Map<K, Long> tags = new LinkedHashMap<>();
        final Map<K, Long> tagSupply = new HashMap<>();
        final Map<K, Integer> support = new HashMap<>();

        boolean empty() { return material.isEmpty() && tags.isEmpty(); }

        boolean add(K key, long units, boolean seed) {
            boolean virtual = tag(key);
            // A lone loop bootstrap is not evidence of a warehouse of ready intermediates.
            if (!seed && !virtual && graph.ordinaryStock(key) > 0 && !graph.patternsFor(key).isEmpty())
                stocked = true;
            long pending = (virtual ? tags : material).merge(key, units, Sat::add);
            // Smaller trials only need feasibility. Keep pricing full orders since a
            // different stocked route can still avoid other paid operations.
            if (graph.patternsFor(key).size() > V3LargePrices.MAX_CHOICES
                    && (!quantityTrial || virtual || pending > available(key))) wide = true;
            return pending < Sat.SAT;
        }

        long reserved(K key) {
            return (tag(key) ? tags : material).getOrDefault(key, 0L);
        }

        boolean expandInto(Layer next) {
            var choices = new HashMap<K, List<Offer<K>>>();
            var leaves = new HashMap<K, Long>();
            for (var entry : material.entrySet()) {
                if (!budget.spend()) return false;
                K key = entry.getKey();
                if (graph.patternsFor(key).isEmpty()) {
                    leaves.put(key, entry.getValue());
                    continue;
                }
                long need = entry.getValue() - available(key);
                if (need <= 0 || assemblies.containsKey(key)) continue;
                var pinned = preferred == null ? null : preferred.get(key);
                if (pinned != null && pinned.size() == 1) {
                    // The remembered column passed ordinary replay. Its counts are never reused.
                    assemblies.put(key, pinned.get(0));
                    continue;
                }
                var options = collect(key, need, next);
                if (options == null) return false;
                choices.put(key, options);
            }
            for (var entry : material.entrySet()) {
                if (!budget.spend()) return false;
                K key = entry.getKey();
                if (leaves.containsKey(key)) continue;
                long need = withdraw(key, entry.getValue());
                if (need <= 0) continue;
                var route = assemblies.get(key);
                if (route == null) {
                    var selected = select(choices.get(key), need, next);
                    if (selected == null) return false;
                    if (selected.raw && overdrawn(selected.route, need, next)) {
                        var retry = collect(key, need, next);
                        if (retry == null) return false;
                        selected = Java17Compat.last(retry);
                    }
                    route = selected.route;
                    if (!selected.raw && route.inputs().size() > 1) assemblies.put(key, route);
                    if (selected.raw && route.outputAmount() == 1 && route.byproducts().isEmpty()
                            && need > 1 && !batch(route, need)) return false;
                }
                if (!fire(route, need, material, next)) return false;
            }
            // Continue the other branches on a shortage. A deeper co-product can still cover
            // it. Only the completed original vector may identify real leaves to replenish.
            for (var entry : leaves.entrySet()) {
                if (!budget.spend()) return false;
                if (withdraw(entry.getKey(), entry.getValue()) > 0) {
                    shortLeaf = true;
                    shortKey = entry.getKey();
                }
            }
            return true;
        }

        private boolean overdrawn(CraftPattern<K> route, long need, Layer next) {
            long times = Sat.ceilDiv(need, route.outputAmount());
            for (var slot : route.inputs()) {
                if (!budget.spend()) return true;
                if (graph.patternsFor(slot.key()).isEmpty()
                        && available(slot.key()) - next.reserved(slot.key()) < Sat.mul(times, slot.amount()))
                    return true;
            }
            return false;
        }

        // Tag supply is an optimistic ranking signal. Actual bindings always reserve each
        // physical member again after subtracting direct demand and earlier tag allocations.
        private long tagCapacity(K key) {
            var cached = tagSupply.get(key);
            if (cached != null) return cached;
            long total = 0;
            for (var conversion : routes(key)) {
                if (!budget.spend(2)) return 0;
                if (conversion.executionCost() != 0) continue;
                var member = conversion.inputs().get(0);
                total = Sat.add(total, available(member.key()) / member.amount());
            }
            tagSupply.put(key, total);
            return total;
        }

        /** Save binary alternatives for sharing across siblings, plus the best local choice. */
        @SuppressWarnings("deprecation")
        private List<Offer<K>> collect(K key, long need, Layer next) {
            var choices = new ArrayList<Offer<K>>();
            Offer<K> best = null;
            boolean firstLayer = counts.isEmpty() && routes(key).size() <= V3LargePrices.MAX_CHOICES;
            for (var route : routes(key)) {
                if (!budget.spend()) return null;
                if (1L + route.inputs().size() + route.byproducts().size() > MAX_COLUMNS_AND_SLOTS
                        || route.hasStatefulInputs() || !route.executionSlots().isEmpty()
                        || route.outputAmount() >= Sat.SAT || !key.equals(route.output())) continue;
                long times = Sat.ceilDiv(need, route.outputAmount());
                boolean joint = false;
                var byproducts = route.byproducts();
                for (int bi = 0, bLen = byproducts.size(); bi < bLen; bi++) {
                    if (!budget.spend()) return null;
                    K byKey = byproducts.get(bi).key();
                    if (material.getOrDefault(byKey, 0L) > available(byKey)) joint = true;
                }
                // Avoid chasing reverse conversions or unwanted co-products once a productive
                // assembly is available. Stocked chains can instead benefit from unpacking.
                var inputs = route.inputs();
                int iLen = inputs.size();
                boolean unary = iLen == 1;
                if (!stocked && !joint && best != null && best.productive()
                        && !(firstLayer && unary && best.readyConversionAlternative())
                        && (unary || !byproducts.isEmpty())) continue;

                double pressure = 0, fraction = 0;
                boolean ready = true, raw = false, blocked = false, reverse = false;
                for (int si = 0; si < iLen; si++) {
                    if (!budget.spend()) return null;
                    var slot = inputs.get(si);
                    K input = slot.key();
                    long units = Sat.mul(times, slot.amount());
                    boolean leaf = graph.patternsFor(input).isEmpty();
                    raw |= leaf;
                    if (unary && (stock.containsKey(input) || material.containsKey(input))) reverse = true;
                    long spare = Math.max(0, available(input) - next.reserved(input));
                    // The first conversion may be the only way into a stocked tag.
                    // No intermediate has been visited yet to set stocked.
                    if (spare < units && tag(input) && (stocked
                            || firstLayer && unary && routes(input).size() <= V3LargePrices.MAX_CHOICES)) {
                        spare = Sat.add(spare, tagCapacity(input));
                        if (budget.refused) return null;
                    }
                    if (units > spare) {
                        ready = false;
                        blocked |= leaf;
                        pressure += units - spare;
                    }
                    if (ready && leaf) fraction += (double) units / spare;
                }
                // Favor an exact batch when rounding a mixed assembly would also take
                // scarce raw inputs. Scores only order candidates, never certify them.
                boolean excess = raw && !ready && times * route.outputAmount() != need;
                var state = ready && !reverse ? Supply.READY : unary ? Supply.CONVERSION
                        : Supply.ASSEMBLY;
                double score = pressure + 0.25 * ((double) times * route.executionCost() + need * fraction);
                // A wide return fan-out can feed the same tag the route consumed.
                if (!joint && !ready) score += 0.25 * times * route.byproducts().size();
                var offer = new Offer<>(route, state, score, raw, blocked, joint, excess);
                int rank = best == null ? 1 : offer.compare(best);
                if (rank < 0) continue;
                if (!stocked && !ready && !raw && route.inputs().size() == 2 && route.byproducts().isEmpty()) {
                    choices.add(offer);
                    support.merge(route.inputs().get(0).key(), 1, Integer::sum);
                    support.merge(Java17Compat.last(route.inputs()).key(), 1, Integer::sum);
                }
                if (rank > 0 || score < best.score) best = offer;
            }
            if (best == null) return null;
            choices.add(best);
            return choices;
        }

        private Offer<K> select(List<Offer<K>> choices, long need, Layer next) {
            var best = Java17Compat.last(choices);
            double minimum = best.score;
            for (int i = 0; i < choices.size() - 1; i++) {
                if (!budget.spend()) return null;
                var offer = choices.get(i);
                if (offer.compare(best) != 0) continue;
                var inputs = offer.route.inputs();
                double benefit = sharing(inputs.get(0).key(), next) + sharing(Java17Compat.last(inputs).key(), next);
                double score = offer.score - need * benefit;
                if (score < minimum) {
                    minimum = score;
                    best = offer;
                }
            }
            return best;
        }

        // Direct materials can absorb both physical and tag demands, while a tag can only
        // absorb tag demands. Prefer an already selected batch over potential future sharing.
        private double sharing(K key, Layer next) {
            return (tag(key) ? 1 : 2) * (1.0 - 1.0 / support.get(key)) + (next.reserved(key) > 0 ? 1 : 0);
        }
    }

    private enum Supply { CONVERSION, ASSEMBLY, READY }

    private record Offer<K>(CraftPattern<K> route, Supply supply, double score, boolean raw,
            boolean blocked, boolean joint, boolean excess) {
        boolean productive() {
            return !blocked && (joint || supply == Supply.READY || supply != Supply.CONVERSION && !excess);
        }

        boolean readyConversionAlternative() {
            return !joint && supply == Supply.READY;
        }

        // Never trade an unpaid leaf for a better score. Compare joint
        // production, then readiness, then batch rounding, in that order.
        int compare(Offer<K> other) {
            if (blocked != other.blocked) return blocked ? -1 : 1;
            if (joint != other.joint) return joint ? 1 : -1;
            int rank = supply.compareTo(other.supply);
            return rank != 0 ? rank : Boolean.compare(other.excess, excess);
        }
    }

    private final Map<CraftPattern<K>, CraftPattern<K>> batches = new IdentityHashMap<>();

    /**
     * A larger, cheaper copy of the same unit operation can cover whole batches. Account
     * inputs just once using the unit recipe, then publish both actual firing counts.
     */
    @SuppressWarnings("deprecation")
    private boolean batch(CraftPattern<K> unit, long need) {
        double lowest = (double) unit.executionCost() * need;
        candidate: for (var batch : routes(unit.output())) {
            if (!budget.spend()) return false;
            long size = batch.outputAmount();
            if (size <= 1 || size > need || batch.hasStatefulInputs() || !batch.executionSlots().isEmpty()
                    || !batch.byproducts().isEmpty() || batch.inputs().size() != unit.inputs().size()) continue;
            double cost = (double) (need / size) * batch.executionCost() + (double) (need % size) * unit.executionCost();
            if (cost >= lowest) continue;
            for (int i = 0; i < unit.inputs().size(); i++) {
                if (!budget.spend()) return false;
                var a = unit.inputs().get(i);
                var b = batch.inputs().get(i);
                if (!a.key().equals(b.key()) || Sat.mul(a.amount(), size) != b.amount()
                        || !CraftPlannerV3.bounded(b.exactAmount(), b.amount())) continue candidate;
            }
            lowest = cost;
            batches.put(unit, batch);
        }
        return true;
    }

    private boolean fire(CraftPattern<K> route, long need, Map<K, Long> pending, Layer next) {
        long times = Sat.ceilDiv(need, route.outputAmount());
        long made = Sat.mul(times, route.outputAmount());
        if (made >= Sat.SAT) return false;
        boolean first = !counts.containsKey(route);
        var batch = batches.get(route);
        long plain = times;
        if (batch != null && times >= batch.outputAmount()) {
            if (!record(batch, times / batch.outputAmount())) return false;
            plain = times % batch.outputAmount();
        }
        if (plain > 0 && !record(route, plain)) return false;
        stock.put(route.output(), made - need);
        var loop = loops.get(route);
        if (first && route.byproducts().size() == 1 && !pending.containsKey(route.byproducts().get(0).key())) {
            loop = V3TokenLoop.find(graph, route, times, budget);
            if (budget.refused) return false;
            if (loop != null) {
                loops.put(route, loop);
                replayWork += 2 * loop.returns().size();
                if (replayWork > MAX_COLUMNS_AND_SLOTS) return false;
            }
        }
        for (var by : route.byproducts()) {
            if (loop != null) break;
            if (!budget.spend() || !CraftPlannerV3.bounded(by.exactAmount(), by.amount())) return false;
            long units = Sat.add(available(by.key()), Sat.mul(times, by.amount()));
            if (units >= Sat.SAT) return false;
            stock.put(by.key(), units);
        }
        for (var slot : route.inputs()) {
            if (!budget.spend() || !CraftPlannerV3.bounded(slot.exactAmount(), slot.amount())) return false;
            long units = Sat.mul(times, slot.amount());
            if (first && !primaryFeedback) {
                if (slot.key().equals(route.output())
                        || unaryInputs != null && route.output().equals(unaryInputs.get(slot.key())))
                    primaryFeedback = true;
                if (route.inputs().size() == 1) {
                    if (unaryInputs == null) unaryInputs = new HashMap<>();
                    unaryInputs.put(route.output(), slot.key());
                }
            }
            boolean seed = loop != null && slot.key().equals(loop.seed());
            if (seed && !first) continue;
            if (!next.add(slot.key(), seed ? 1 : units, seed)) return false;
        }
        return true;
    }
}
