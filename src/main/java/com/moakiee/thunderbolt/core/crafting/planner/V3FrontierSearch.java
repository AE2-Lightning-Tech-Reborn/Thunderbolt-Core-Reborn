package com.moakiee.thunderbolt.core.crafting.planner;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV2.SharedCounterBudget;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Budget;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Path;
import com.moakiee.thunderbolt.core.crafting.planner.CraftPlannerV3.Session;

/**
 * One oversized, partially scanned order. Only structural projections, the
 * first scan cost and a certified upper bound survive a change of quantity.
 * Every probe owns its preview, price recovery, conflicts and candidate.
 */
final class V3FrontierSearch<K> {
    @FunctionalInterface
    interface Region<K> {
        CraftPlan<K> solve(CraftGraph<K> reduced, int reserve);
    }

    // FRONTIER and SUPPLY carry verified plans. CAPACITY carries a proven
    // shortage. SKIPPED is an optional preview and makes no negative claim.
    record Result<K>(Path path, CraftPlan<K> plan, boolean cutoff, V3DeepFrontier.Attempt<K> repair,
            V3LargePrices.Recovery<K> prices) {
        Result(Path path, CraftPlan<K> plan, boolean cutoff) { this(path, plan, cutoff, null, null); }
    }

    private final CraftGraph<K> graph;
    private final K target;
    private final Session<K> session;
    private final SharedCounterBudget shared;

    private long upper = Long.MAX_VALUE;
    private Map<K, List<CraftPattern<K>>> retained;
    private V3SupplyProjection.Index<K> supply;
    private V3CompactProjection<K> compact;
    private boolean compactInspected, triedCeilingRoutes, triedQuantity;
    private int firstWork;

    V3FrontierSearch(CraftGraph<K> graph, K target, Session<K> session, SharedCounterBudget shared) {
        this.graph = graph;
        this.target = target;
        this.session = session;
        this.shared = shared;
    }

    boolean withinBound(long amount) { return amount <= upper; }

    Result<K> solve(long amount, boolean reused, Set<Path> attempts, Region<K> region,
            BooleanSupplier ordinary, java.util.function.Predicate<CraftPlan<K>> quickProof) {
        return new Probe(amount, reused, attempts).solve(region, ordinary, quickProof);
    }

    private void retain(CraftPlan<K> plan) {
        retained = V3LargeFrontier.remember(graph, plan, new Budget(shared, Math.min(16_384, shared.remaining / 4)));
    }

    private final class Probe {
        private final long amount;
        private final boolean reused, direct, firstQuantity, smaller;
        private final Set<Path> attempts;
        private final int initial = shared.remaining;
        private CraftPlan<K> preview, best;
        private V3DeepFrontier.Attempt<K> repair;
        private Path path = Path.SKIPPED;
        private boolean checkedBlocked, cutoff;

        Probe(long amount, boolean reused, Set<Path> attempts) {
            this.amount = amount;
            this.reused = reused;
            this.attempts = attempts;
            long requested = session.requestedAmount();
            direct = requested == 0;
            firstQuantity = requested == amount;
            smaller = requested > amount;
        }

        Result<K> solve(Region<K> region, BooleanSupplier ordinary, java.util.function.Predicate<CraftPlan<K>> quickProof) {
            if (noFirstFiring()) return emptyInventory();
            boolean soughtMaximum = !reused && firstQuantity && amount >= 16_384 && shared.remaining >= 16_384
                    && V3LargeFrontier.admits(graph, target, 1);
            if (soughtMaximum) {
                attempts.add(Path.CAPACITY);
                tryMaximum(V3FrontierLimit.upper(graph, target, amount,
                        new Budget(shared, Math.min(16_384, shared.remaining / 8))));
            }
            if (amount > upper) {
                if (firstQuantity && amount < Sat.SAT) {
                    preview = V3LargeFrontier.planOrPreview(graph, target, amount,
                            new Budget(shared, Math.min(8_192, shared.remaining / 8)), ignored -> null);
                }
                return result();
            }
            if (shared.remaining <= 0 || !V3LargeFrontier.admits(graph, target, amount)) return result();
            attempts.add(Path.FRONTIER);
            int bits = smaller ? 1 + Long.numberOfTrailingZeros(amount) : 1;
            if (reuse(bits)) return result();

            var recovery = scan(region, shared.remaining / bits);
            if (!reused && !soughtMaximum && ordinary.getAsBoolean() && V3FrontierLimit.leafPreview(graph, preview)) {
                long limit = V3FrontierLimit.mandatory(graph, target, amount, shared, attempts);
                if (limit < amount) {
                    if (firstQuantity) tryMaximum(limit);
                    return new Result<>(Path.CAPACITY, preview, cutoff);
                }
            }
            if (preview != null && !preview.feasible() && blocked()) return result();
            compact();
            if (preview != null && !preview.feasible() && !preview.firings().isEmpty() && retained == null)
                retain(preview);
            accept(Path.FRONTIER, preview);
            recovery = compareSupply(recovery);
            // A paid full request needs no further quantity probes. Apply
            // the same cost pass to a successful first probe, but never
            // spend the remaining work of a smaller trial on it.
            if ((direct || firstQuantity) && best != null && recovery != null && recovery.canReprice())
                return new Result<>(path, best, cutoff, null, recovery);
            if (best != null || path == Path.CAPACITY || quickProof.test(preview)) return result();
            expand(recovery);
            return result();
        }

        private Result<K> result() {
            return new Result<>(path, best != null ? best : preview, cutoff, repair, null);
        }

        private void accept(Path source, CraftPlan<K> candidate) {
            if (candidate == null || !candidate.feasible() || !candidate.supported() || !candidate.missing().isEmpty())
                return;
            if (best != null && new PlanImprovement<>(best).improvedCost(candidate) == null) return;
            path = source;
            best = candidate;
        }

        private boolean noFirstFiring() {
            return amount > 0 && amount < Sat.SAT && graph.hasSameOrdinaryStock(Map.of())
                    && graph.seedOnlyKeys().isEmpty() && !graph.hasHostFeedbackSeeds()
                    && graph.reusableStock().isEmpty() && !graph.hasInputFreePattern();
        }

        private Result<K> emptyInventory() {
            attempts.add(Path.CAPACITY);
            upper = 0;
            if (firstQuantity || direct)
                preview = V3LargeFrontier.previewOnly(graph, target, amount,
                        new Budget(shared, Math.min(2_048, shared.remaining / 8)));
            if (preview == null || preview.feasible() || preview.missing().isEmpty() || preview.budgetExhausted())
                preview = new CraftPlan<>(true, false, Map.of(), Map.of(), Map.of(),
                        Map.of(target, amount), Map.of(target, amount), 0, false);
            return new Result<>(Path.CAPACITY, preview, false);
        }

        // A warm projection can price a new bit without spending a cold
        // scan. A failed high bit cannot consume the lower bits' allowance.
        private boolean reuse(int bits) {
            if (smaller && supply != null && quoteSupply()) return true;
            if (amount < session.maximumBelow(session.requestedAmount()) && retained == null && !triedCeilingRoutes) {
                triedCeilingRoutes = true;
                retain(session.witness());
            }
            if (retained != null) {
                preview = V3LargeFrontier.retry(graph, target, amount, new Budget(shared, shared.remaining), retained);
                accept(Path.FRONTIER, preview);
                if (best != null) return true;
            }
            if (bits <= 1 || firstWork <= shared.remaining / bits || amount <= session.witnessedAmount()
                    || supply == null || !supply.canReuse()) return false;
            if (!triedQuantity) {
                triedQuantity = true;
                quantity(new Budget(shared, CraftPlannerV3.quantityAllowance(shared.remaining, bits)));
            }
            return true;
        }

        private V3LargePrices.Recovery<K> scan(Region<K> region, int allowance) {
            int reserve = shared.remaining - allowance;
            int limit = preview == null ? allowance : Math.min(2_048, Math.min(shared.initial / 12, shared.remaining / 4));
            var recovery = smaller ? null : new V3LargePrices.Recovery<K>(firstQuantity ? session::remember : null);
            int available = shared.remaining;
            var alternative = V3LargeFrontier.planOrPreview(graph, target, amount, new Budget(shared, limit),
                    reduced -> region.solve(reduced, reserve), this::blocked, smaller, recovery);
            if (firstQuantity) firstWork = available - shared.remaining;
            if (preview == null || alternative != null && alternative.feasible()) preview = alternative;
            return recovery;
        }

        private boolean blocked() {
            if (path == Path.CAPACITY) return true;
            if (checkedBlocked || reused || shared.remaining < 4_096) return false;
            checkedBlocked = true;
            attempts.add(Path.CAPACITY);
            int limit = V3BlockedSupply.workLimit(graph, target, shared.remaining);
            if (!V3BlockedSupply.prove(graph, target, amount, new Budget(shared, limit))) return false;
            upper = graph.ordinaryStock(target);
            path = Path.CAPACITY;
            return true;
        }

        private void compact() {
            if (preview != null && preview.feasible()
                    || shared.remaining < (compact == null ? 4_096 : compact.minimumWork(amount))) return;
            if (!compactInspected) {
                compactInspected = true;
                compact = V3CompactProjection.compile(graph, target, new Budget(shared, 2_048));
            }
            if (compact == null) return;
            boolean finalBit = smaller && (amount & 1L) != 0;
            boolean retry = retained != null && session.witnessedAmount() == 0;
            var slice = new Budget(shared, compact.searchLimit(amount, shared.remaining, !reused, retry, finalBit));
            var recovered = compact.tryPlan(graph, target, amount, slice);
            if (recovered != null) preview = recovered;
            else if (!reused && preview != null && compact.canRepair(slice))
                accept(Path.FRONTIER, compact.repair(graph, target, amount, preview, new Budget(shared, 8_192)));
        }

        private V3LargePrices.Recovery<K> compareSupply(V3LargePrices.Recovery<K> recovery) {
            // Replay a funded price vector before the second projection, but
            // give the latter a chance to replace expensive free-source chains.
            CraftPlan<K> funded = null;
            if (best == null && recovery != null && recovery.funded()) {
                funded = recovery.retry(graph, target, amount, new Budget(shared, shared.remaining / 2));
                recovery = null;
            }
            if (best == null || !smaller && graph.hasByproducts() && best.firings().size() > 1
                    && best.usedStock().isEmpty() && best.usedReusableStock().isEmpty()
                    && !graph.hasSameOrdinaryStock(Map.of())) quoteSupply();
            accept(Path.FRONTIER, funded);
            return recovery;
        }

        private boolean quoteSupply() {
            if (path == Path.CAPACITY || supply == null && shared.remaining < 8_192 || !attempts.add(Path.SUPPLY))
                return false;
            if (supply == null) {
                int available = smaller ? shared.remaining / 2 : shared.remaining;
                int limit = Math.min(available, CraftPlannerV3.MAX_COST_WORK);
                supply = new V3SupplyProjection.Index<>(graph, target, new Budget(shared, limit));
            }
            var plan = V3SupplyProjection.frontier(graph, target, amount, supply);
            cutoff |= supply.budget.refused;
            accept(Path.SUPPLY, plan);
            return best != null;
        }

        // A cut can be reopened only when its ordering lost alternatives.
        // In a quantity walk keep an already funded prefix and its remaining probes.
        private V3DeepFrontier.Attempt<K> shortlist() {
            if (smaller || shared.remaining < (direct ? 4_096 : 32_768)) return null;
            int limit = direct ? shared.remaining : Math.min(shared.remaining / 3, CraftPlannerV3.MAX_COST_WORK);
            boolean mayWiden = direct || session.witness() == null && preview != null && preview.usedStock().isEmpty();
            var alternative = mayWiden ? V3DeepFrontier.Alternative.WIDEN : V3DeepFrontier.Alternative.QUANTITY;
            var attempt = V3DeepFrontier.shortlist(graph, target, amount, new Budget(shared, limit), alternative);
            accept(Path.FRONTIER, attempt.plan());
            return mayWiden && attempt.truncated() && (direct || attempt.flexibleFinish()) ? attempt : null;
        }

        private void expand(V3LargePrices.Recovery<K> recovery) {
            boolean retry = recovery != null && recovery.hasAlternative();
            var cut = shortlist();
            // A projection that already reached the target with finite stock
            // can quote its indexed lots without opening any new suppliers.
            // Compare it with the wider DAG before resuming the old shortlist.
            boolean widenFirst = retry && direct && cut != null && cut.canResume() && recovery.stockDependent();
            var offer = widenFirst ? recovery.quoteStock(graph, target, amount, new Budget(shared, shared.remaining))
                    : null;
            if (best == null && retry && !widenFirst && shared.remaining > 0)
                accept(Path.FRONTIER, recovery.retry(graph, target, amount,
                        new Budget(shared, shared.remaining), cut != null));
            // Actual allocation conflicts can often be fixed on the existing
            // index, independently of the price projection's reachability.
            if (best == null && !smaller && supply != null) {
                int reserve = direct ? 0 : supply.budget.remaining();
                if (shared.remaining > reserve)
                    accept(Path.SUPPLY, V3SupplyProjection.requote(graph, target, amount, supply,
                            new Budget(shared, shared.remaining - reserve), direct));
            }
            if (best == null && cut != null && shared.remaining > 0) {
                var budget = new Budget(shared, shared.remaining - (direct ? 0 : shared.remaining / 4));
                accept(Path.FRONTIER, direct ? cut.widen(budget) : cut.widenForQuantity(budget));
            }
            if (offer != null) accept(Path.FRONTIER, offer);
            // Resume an interrupted shortlist as a last recovery. When
            // already funded, let ordinary cost improvements go first.
            if (direct && cut != null && cut.canResume()) {
                if (best == null) accept(Path.FRONTIER, cut.resume());
                else repair = cut;
            }
            if (best == null && widenFirst && shared.remaining > 0)
                accept(Path.FRONTIER, recovery.retry(graph, target, amount, new Budget(shared, shared.remaining)));
            if (best == null && firstQuantity && session.witness() == null
                    && supply != null && shared.remaining <= supply.budget.remaining())
                quantity(supply.budget);
        }

        private void quantity(Budget budget) {
            var batch = V3SupplyProjection.partial(graph, target, amount, supply, budget);
            if (batch == null) return;
            if (batch.amount() == amount) accept(Path.SUPPLY, batch.plan());
            else session.remember(batch.amount(), batch.plan());
        }

        private void tryMaximum(long bound) {
            if (bound >= amount) return;
            upper = bound;
            if (bound <= 0 || bound >= Sat.SAT) return;
            if (preview != null) {
                int bits = Long.SIZE - Long.numberOfLeadingZeros(bound);
                if (initial - shared.remaining <= shared.remaining / bits) return;
                retain(preview);
            }
            attempts.add(Path.FRONTIER);
            var budget = new Budget(shared, shared.remaining / 3);
            var plan = retained == null ? V3LargeFrontier.tryPlan(graph, target, bound, budget)
                    : V3LargeFrontier.retry(graph, target, bound, budget, retained);
            if (plan != null && plan.feasible()) session.rememberMaximum(bound, plan);
        }
    }
}
