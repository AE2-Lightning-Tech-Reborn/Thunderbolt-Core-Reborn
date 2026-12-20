"""Check AE2 plans, shortage simulations and CPU execution across two data runs."""
import argparse
from pathlib import Path
from typing import NamedTuple

if not __debug__:
    raise SystemExit("Verification needs Python assertions enabled")

NATIVE, TB = "ae2:vanilla", "tb"
LESS, REPORT = "CRAFT_LESS", "REPORT_MISSING_ITEMS"
LINEAR = [(1, 1), (2, 1), (4, 1), (8, 1), (128, 1), (128, 0), (15, 11), (8, 4)]
RATIOS = ("1-3", "2-1", "3-2", "4-3", "5-4", "6-5", "7-6", "8-7", "8-3", "3-4", "5-5")


class Plan(NamedTuple):
    output: int
    simulation: bool
    bytes: int
    raw_used: int
    raw_missing: int
    side_missing: int
    producer: int
    assembly: int

    def made(self):
        return 0 if self.simulation else self.output


def inspect_weave(probe):
    data = (probe / "run/.mixin.out/class/appeng/crafting/CraftingCalculation.class").read_bytes()
    for method in ("configurePlanning", "craftLess", "runEngineCandidate", "routeCompleteCalculation", "finishCalculation"):
        assert ("thunderbolt$" + method).encode() in data, method
    assert not list((probe / "run").rglob("eula.txt"))


def orders(wide):
    for route in (NATIVE, TB):
        for amount, raw in LINEAR:
            yield route, "linear", amount, raw, LESS
        for recipe in (RATIOS if wide else ("joint",)):
            for amount in range(1, 33 if wide else 17):
                for raw in range(6 if wide else 5):
                    for mode in (LESS, REPORT):
                        yield route, recipe, amount, raw, mode


def ratio(recipe):
    return (4, 3) if recipe == "joint" else tuple(map(int, recipe.split("-")))


def verify_cpu(text, v3):
    # Production pushes, assembly pushes, empty containers accepted, target delivered,
    # then final network counts for raw, intermediate, plain and filled inputs.
    expected = {}
    for route in (NATIVE, TB):
        batches = 2 if v3 and route == TB else 1
        expected[route, "LINEAR"] = (4, 0, 0, 4, 0, 0, 0, 0)
        expected[route, "JOINT"] = (batches, 3 * batches, 0, 3 * batches, 2 - batches, batches, 0, 0)
    expected[TB, "FILLED_FIRST"] = (1, 1, 1, 1, 0, 0, 0, 0)
    expected[TB, "SLOTS"] = (1, 1, 1, 1, 0, 0, 1, 0) if v3 else (1, 0, 0, 0, 0, 1, 0, 1)
    seen = set()
    for line in text.splitlines():
        if not line.startswith("TBCPU "):
            continue
        _, route, order, *counts, ticks, status = line.split()
        key = route, order
        assert key in expected and key not in seen, line
        seen.add(key)
        assert tuple(map(int, counts)) == expected[key], (line, expected[key])
        if key == (TB, "SLOTS") and not v3:
            assert status == "cancelled" and int(ticks) == 64, line
        else:
            assert status == "completed" and 0 < int(ticks) <= 64, line
    assert seen == expected.keys(), expected.keys() - seen


SLOT_OPTIONS = {
    "P": ((1, 0),), "P2": ((2, 0),), "PF": ((1, 0), (0, 1)), "FP": ((0, 1), (1, 0)),
    "PD": ((1, 0), (0, 2)), "DP": ((0, 2), (1, 0)),
}


def slot_orders():
    for count in (1, 2, 32, 33, 50):
        for first in ("PF", "FP", "PD", "DP"):
            unit = 2 if "D" in first else 1
            yield (first, first, 2, (2 * count - 2) * unit, count, True)
            yield (first, first, count, 2 * count * unit, count, True)
            yield (first, "P", count, count * unit, count, False)
            yield (first, "P2", 2 * count, count * unit, count, False)
            yield (first, "P2", 2 * count + 1, count * unit, count, False)
            yield (first, "P", count, 2 * count * unit, count, False)
            yield (first, "P", count, count * unit, count, True)
            yield (first, "P2", 2 * count, count * unit, count, True)
            yield (first, "PF", count, count * unit, count, False)
            yield (first, "PD", count, count * unit, count, False)


def slot_trace(first, second, plain, filled, request, bucket, stop_at_missing=False):
    producers = containers = used_plain = used_filled = 0
    for _ in range(request):
        for p1, f1 in SLOT_OPTIONS[first]:
            if plain >= p1 and filled >= f1:
                returns = bucket and f1 > 0
                # A completed plan needs a container from every first slot. A stalled plan
                # can still produce later intermediates and return some containers.
                if stop_at_missing and bucket and not returns:
                    return producers, containers, used_plain, used_filled
                break
        else:
            break
        for p2, f2 in SLOT_OPTIONS[second]:
            if plain >= p1 + p2 and filled >= f1 + f2:
                break
        else:
            break
        plain -= p1 + p2
        filled -= f1 + f2
        used_plain += p1 + p2
        used_filled += f1 + f2
        producers += 1
        containers += returns
    return producers, containers, used_plain, used_filled


def slot_label(order):
    first, second, plain, filled, request, bucket = order
    return f"{first}-{second}_{plain}p{filled}f_{request}" + ("B" if bucket else "")


def best_slot_output(order):
    first, second, plain, filled, request, bucket = order
    best = 0
    # A successful withdrawal can use only the bounded network stock and consumes at least two items per copy.
    for p in range(plain, -1, -1):
        for f in range(filled, -1, -1):
            if p + f < 2 * (best + 1):
                break
            made = slot_trace(first, second, p, f, request, bucket, stop_at_missing=True)[0]
            if made == request:
                return made
            best = max(best, made)
    return best


class SlotResult(NamedTuple):
    selected: str
    status: str
    output: int
    plain: int
    filled: int
    producers: int
    containers: int
    delivered: int
    consumed_plain: int
    consumed_filled: int

    def made(self):
        return self.delivered if self.status == "done" else 0


def read_slots(text, orders):
    rows = {}
    for line in text.splitlines():
        if not line.startswith("TBSLOTS "):
            continue
        _, route, selected, label, status, *amounts, elapsed, used_plain, used_filled = line.split()
        key = route, label
        assert key not in rows and label in orders, line
        assert route in (NATIVE, TB) and selected in (NATIVE, route), line
        row = SlotResult(selected, status, *map(int, amounts), int(used_plain), int(used_filled))
        first, second, plain, filled, request, bucket = orders[label]
        assert 0 < row.output <= request and 0 <= row.plain <= plain and 0 <= row.filled <= filled, line
        ticks = int(elapsed)
        if status == "sim":
            assert row.output == request and row.producers == row.containers == row.delivered == ticks == 0, line
            assert row.consumed_plain == row.consumed_filled == 0, line
        else:
            assert 0 <= row.consumed_plain <= row.plain and 0 <= row.consumed_filled <= row.filled, line
            trace = slot_trace(first, second, row.plain, row.filled, row.output, bucket)
            assert trace == (row.producers, row.containers, row.consumed_plain, row.consumed_filled), (line, trace)
            assert row.delivered == (row.containers if bucket else row.producers), line
            if status == "blocked":
                assert row.delivered < row.output and ticks == 512, line
            else:
                assert status == "done" and row.delivered == row.output and 0 < ticks <= 512, line
        rows[key] = row
    expected = {(route, label) for route in (NATIVE, TB) for label in orders}
    assert rows.keys() == expected, rows.keys() ^ expected
    return rows


def verify_slots(base_log, trial_log):
    orders = {slot_label(order): order for order in slot_orders()}
    assert len(orders) == 200
    before, after = read_slots(base_log, orders), read_slots(trial_log, orders)
    outcomes = {}
    misses = []
    for label, order in orders.items():
        native = before[NATIVE, label]
        assert native == after[NATIVE, label], (label, native, after[NATIVE, label])
        v2, v3 = before[TB, label], after[TB, label]
        assert v2.selected == TB, (label, v2)
        if v3.selected == NATIVE:
            assert v3 == native, (label, v3, native)
        elif v3.status == "done":
            assert (v3.consumed_plain, v3.consumed_filled) == (v3.plain, v3.filled), (label, v3)
        best = best_slot_output(order)
        assert v2.made() <= v3.made() <= best and native.made() <= best, (label, native, v2, v3, best)
        if v3.status == "blocked" or v3.made() < best:
            misses.append((label, best, v3))
        pair = v2.status, v3.status
        outcomes[pair] = outcomes.get(pair, 0) + 1
    print(f"800 CPU slot calculations. V2 -> V3 outcomes {outcomes}. "
          f"V3 reached {len(orders) - len(misses)}/{len(orders)} native maxima without a stall.")
    assert not misses, (len(misses), misses[:4])


MIXED_NATIVE = {"OFFLINE", "FULL", "TOO_SMALL", "MANUAL_ONLY", "LOW_PRIORITY", "HIGH_PRIORITY",
                "VANISHED", "EXPLICIT_NATIVE", "EXPLICIT_POOL"}
MIXED_OTHER = {"POOL_ONLY", "POOL_FAILURE", "EMPTY", "NATIVE_ADDED", "ADDED_EXPLICIT_NATIVE",
               "ADDED_POOL_LOST", "ADDED_NO_POOL", "ADDED_SAFE",
               "FOREIGN_HANDLED", "FOREIGN_UNCLAIMED", "FOREIGN_SAFE"}


def verify_mixed(text, v3):
    expected = {(scenario, bucket) for scenario in MIXED_NATIVE | MIXED_OTHER for bucket in ("false", "true")}
    seen = set()
    for line in text.splitlines():
        if not line.startswith("TBMIXED "):
            continue
        _, scenario, bucket, route, simulated, output, plain, filled, destination, received = line.split()
        key = scenario, bucket
        assert key in expected and key not in seen, line
        seen.add(key)
        if v3 and scenario in MIXED_NATIVE and bucket == "true":
            assert route == TB and simulated == "true", line
            assert tuple(map(int, (output, plain, filled))) == (33, 33, 0), line
            assert destination == "INCOMPLETE_PLAN" and int(received) == 0, line
            continue
        assert route == TB and simulated == "false", line
        smaller = v3 and scenario in MIXED_NATIVE
        assert tuple(map(int, (output, plain, filled))) == ((16, 32, 0) if smaller else (33, 33, 33)), line
        if scenario in {"HIGH_PRIORITY", "EXPLICIT_POOL", "POOL_ONLY"} or v3 and scenario == "NATIVE_ADDED":
            assert destination == "pool" and int(received) == 0, line
        elif scenario == "POOL_FAILURE":
            assert destination == "CPU_BUSY" and int(received) == 0, line
        elif scenario == "EMPTY":
            expected_error = "CPU_OFFLINE" if v3 else "NO_SUITABLE_CPU_FOUND"
            assert destination == expected_error and int(received) == 0, line
        elif scenario == "FOREIGN_HANDLED":
            assert destination == "foreign" and int(received) == 0, line
        elif scenario in {"ADDED_SAFE", "FOREIGN_SAFE"} or smaller:
            assert destination == "native" and int(received) == int(output), line
        elif v3:
            assert destination == "CPU_OFFLINE" and int(received) == 0, line
        else:
            assert destination == "blocked" and int(received) == (0 if bucket == "true" else 16), line
    assert seen == expected, expected - seen


def matrix_log(log, version):
    text = log.read_text(encoding="utf-8", errors="replace")
    # Only compare corresponding routes after checking the engine ID on each side.
    selected = "thunderbolt:v3" if version == "true" else "thunderbolt:v2"
    other = "thunderbolt:v2" if version == "true" else "thunderbolt:v3"
    for line in text.splitlines():
        if line.startswith("TB"):
            assert other not in line.split(), line
    return text.replace(selected, TB)


def read(log, version, wide):
    text = matrix_log(log, version)
    assert "BUILD SUCCESSFUL" in text and "Launching target 'forgedatadev'" in text, log
    assert f"TBPROBE SUCCESS v3={version}" in text, log
    verify_cpu(text, version == "true")
    rows = {}
    for line in text.splitlines():
        if not line.startswith("TBPROBE ") or line.startswith("TBPROBE SUCCESS"):
            continue
        _, route, recipe, amount, raw, mode, output, sim, *costs = line.split()
        key = route, recipe, int(amount), int(raw), mode
        assert key not in rows and sim in ("true", "false"), line
        rows[key] = Plan(int(output), sim == "true", *map(int, costs))
    expected_keys = set(orders(wide))
    difference = rows.keys() ^ expected_keys
    assert not difference, (log, "check --wide", len(difference), sorted(difference)[:5])
    return rows


def feasible(amount, raw, a, c):
    # A producer may only fire when its primary output is needed. Starting an extra
    # batch solely for side outputs would change AE2's crafting semantics.
    return any(a * (b - 1) < amount <= a * b and amount <= c * b for b in range(1, raw + 1))


def maximum(amount, raw, a, c):
    return max((q for q in range(1, amount + 1) if feasible(q, raw, a, c)), default=0)


def expected(key, v3):
    route, recipe, amount, raw, mode = key
    if recipe == "linear":
        q = min(amount, raw) or amount
        return Plan(q, raw == 0, 16 + 3 * q, min(q, raw), max(0, q - raw), 0, q, 0)
    a, c = ratio(recipe)
    if mode == REPORT or feasible(amount, raw, a, c):
        q = amount
    elif v3 and route == TB:
        q = maximum(amount, raw, a, c) or amount
    else:
        # AE2's descending bit walk can skip a feasible quantity above a gap.
        q = 0
        for bit in reversed(range(amount.bit_length())):
            trial = q + (1 << bit)
            if trial < amount and feasible(trial, raw, a, c):
                q = trial
        q = q or amount
    batches = (q + a - 1) // a
    return Plan(q, not feasible(q, raw, a, c), 32 + 4 * q + 2 * batches, min(batches, raw),
                max(0, batches - raw), max(0, q - c * batches), batches, q)


def compare(directory, wide, slots=False, mixed=False, shared=False, gates=False):
    base, trial = (read(directory / f"matrix-{version}.log", version, wide) for version in ("false", "true"))
    if slots or mixed or shared or gates:
        logs = [matrix_log(directory / f"matrix-{version}.log", version) for version in ("false", "true")]
        if slots:
            verify_slots(*logs)
        if shared:
            from verify_shared import verify_shared
            verify_shared(*logs, NATIVE, TB)
        if gates:
            from verify_shared import verify_shared
            verify_shared(*logs, NATIVE, TB, gates=True)
        if mixed:
            for text, v3 in zip(logs, (False, True)):
                verify_mixed(text, v3)
            print("80 mixed CPU routing checks verified, including late third-party acceptance and fallback.")
    print("12 CPU jobs verified. Joint deliveries 3 -> 6. Competing slots cancelled -> completed.")
    count = improved = items = at_maximum = empty = 0
    for key in orders(wide):
        route, recipe, amount, raw, mode = key
        before, after = base[key], trial[key]
        assert before == expected(key, False), (key, before, expected(key, False))
        assert after == expected(key, True), (key, after, expected(key, True))
        assert before == base[NATIVE, recipe, amount, raw, mode], (key, before)
        if route == NATIVE or recipe == "linear" or mode == REPORT:
            assert before == after, (key, before, after)
            continue
        a, c = ratio(recipe)
        assert before.made() <= after.made() == maximum(amount, raw, a, c), (key, before, after)
        if after.made() > 0:
            direct = trial[TB, recipe, after.made(), raw, REPORT]
            assert after == direct, (key, after, direct)
        else:
            empty += 1
        count += 1
        improved += after.made() > before.made()
        items += after.made() - before.made()
        at_maximum += before.made() == after.made()
        if (a, c) == (4, 3) and (amount, raw) in ((8, 2), (16, 4)):
            print(f"{amount} requested, {raw} raw: {before} -> {after}")
    print(f"{len(base) + len(trial)} matrix calls verified. Joint CRAFT_LESS at maximum "
          f"V2 {at_maximum}/{count}, V3 {count}/{count}, including {empty} empty. "
          f"Improved {improved}, extra items {items}.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--wide", action="store_true")
    parser.add_argument("--slots", action="store_true")
    parser.add_argument("--mixed", action="store_true")
    parser.add_argument("--shared", action="store_true")
    parser.add_argument("--gates", action="store_true")
    args = parser.parse_args()
    inspect_weave(args.output / "probe")
    compare(args.output, args.wide, args.slots, args.mixed, args.shared, args.gates)
