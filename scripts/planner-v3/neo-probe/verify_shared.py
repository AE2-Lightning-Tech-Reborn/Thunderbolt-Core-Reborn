"""Independently replay finite raw-stock conflicts under both AE2 task orders."""
from collections import Counter
from typing import NamedTuple


class Order(NamedTuple):
    shape: str
    first: str
    prefer: str
    request: int
    stock: int

    def extra(self):
        if self.shape == "FLEX":
            return self.request
        return self.request // 2 if self.shape == "BUFFER" else 0

    def maximum(self):
        # All orders can withdraw one F per target. For PF, the last flexible draw can
        # switch to F safely only if the strict stage already made the last A (REVERSE).
        if self.prefer == "FP":
            return self.request
        if self.shape in ("FLEX", "BUFFER"):
            # Schedule the PF task first. Only P beyond its demand plus the
            # private Z inventory can then pay the PZ task.
            return min(self.request, (self.stock + self.extra()) // 2)
        # For a gated final task the strict suffix needs one P even after the flexible
        # draw. A successful PF execution must therefore spend two P on the final task.
        per_target = 3 if self.shape == "SUFFIX" else 2
        return min(self.request, (self.stock + (self.shape == "REVERSE")) // per_target)


def orders(shapes):
    for shape in shapes:
        for first in ("F", "S"):
            for prefer in ("PF", "FP"):
                for n in (1, 2, 3, 4, 10, 33):
                    minimum = 2 * n if shape == "SUFFIX" else n
                    for stock in sorted({minimum, minimum + 1, minimum + n}):
                        yield Order(shape, first, prefer, n, stock)


class Outcome(NamedTuple):
    selected: str
    status: str
    amount: int
    plain: int
    filled: int
    extra: int
    delivered: int
    trace: str


def replay(order, amount, plain, filled, extra):
    flex = strict = made = 0
    trace = []
    competing = order.shape in ("FLEX", "BUFFER")
    gated = order.shape in ("GATE", "SUFFIX")
    while made < amount:
        takes_plain = bool(plain) and (order.prefer == "PF" or not filled)
        has_gate = order.shape not in ("GATE", "SUFFIX", "REVERSE") or strict > flex
        pays_suffix = not gated or plain >= 1 + int(takes_plain)
        can_flex = flex < amount and (plain or filled) and has_gate and pays_suffix
        can_strict = (strict < amount and (plain or extra or order.shape == "GATE")
                      and (order.shape != "CHAIN" or flex > strict))
        if can_flex and (order.first == "F" or not can_strict):
            if takes_plain:
                plain -= 1
                trace.append("p")
            else:
                filled -= 1
                trace.append("f")
            flex += 1
            if gated:
                plain -= 1
            if order.shape == "REVERSE" or gated:
                made += 1
        elif can_strict:
            strict += 1
            if competing and not plain:
                extra -= 1
                trace.append("z")
            else:
                if order.shape != "GATE":
                    plain -= 1
                trace.append("P" if competing else "S")
            if order.shape == "CHAIN":
                made += 1
        elif (order.shape == "FORK" or competing) and min(flex, strict) > made:
            made += 1
            trace.append("T")
        else:
            break
    return made, "".join(trace) or "-"


def read(text, matrix, native, tb, marker="TBSHARED "):
    rows = {}
    for line in text.splitlines():
        if not line.startswith(marker):
            continue
        fields = line.split()
        extra = int(fields.pop(8)) if marker == "TBOPTIONS " else 0
        _, route, selected, label, status, amount, plain, filled, made, ticks, trace = fields
        amount, plain, filled, made, ticks = map(int, (amount, plain, filled, made, ticks))
        key = route, label
        assert route in (native, tb) and selected in (native, route) and key not in rows, line
        order = matrix[label]
        assert 0 <= extra <= order.extra(), line
        assert 0 < amount <= order.request and 0 <= plain <= order.stock and 0 <= filled <= order.request, line
        if status == "sim":
            assert amount == order.request and ticks == made == 0 and trace == "-", line
        else:
            expected = replay(order, amount, plain, filled, extra)
            assert (made, trace) == expected, (line, expected)
            assert 0 < ticks <= 512 and status == ("done" if made == amount else "blocked"), line
            assert status != "blocked" or ticks == 512, line
        rows[key] = Outcome(selected, status, amount, plain, filled, extra, made, trace)
    expected = {(route, label) for route in (native, tb) for label in matrix}
    assert rows.keys() == expected, sorted(rows.keys() ^ expected)[:4]
    return rows


def verify_shared(before, after, native, tb, gates=False):
    if gates:
        verify_family(before, after, native, tb, "TBGATES ", "fixed-intermediate", ("GATE", "SUFFIX"))
    else:
        verify_family(before, after, native, tb, "TBSHARED ", "shared-input", ("CHAIN", "FORK", "REVERSE"))
        verify_family(before, after, native, tb, "TBOPTIONS ", "competing-branch", ("FLEX", "BUFFER"))


def verify_family(before, after, native, tb, marker, suite, shapes):
    matrix = {"_".join(map(str, order)): order for order in orders(shapes)}
    assert len(matrix) == 68 * len(shapes)
    old, new = (read(text, matrix, native, tb, marker) for text in (before, after))
    counts = Counter()
    changed = Counter()
    misses = []
    for label, order in matrix.items():
        vanilla = old[native, label]
        assert vanilla == new[native, label], label
        v2, v3 = old[tb, label], new[tb, label]
        assert v2.selected == tb, (label, v2)
        if v3.selected == native:
            assert v3 == vanilla, (label, v3, vanilla)
        for name, row in (("native", vanilla), ("V2", v2), ("V3", v3)):
            counts[name, row.status] += 1
            if row.status == "done":
                counts[name, "items"] += row.delivered
        if v3.status == "done":
            if marker != "TBSHARED ":
                assert v3.selected == tb, (label, v3)
            per_target = 3 if order.shape == "SUFFIX" else 2
            reserved = v3.plain + v3.filled + v3.extra - per_target * v3.delivered
            if marker == "TBOPTIONS " and order.prefer == "PF" and v3.amount > order.extra():
                # The two possible last tasks need their own private fallback.
                assert reserved == max(0, 2 * v3.amount - order.stock), (label, v3)
            else:
                assert reserved == 0, (label, v3)
            for first in ("F", "S"):
                made, _ = replay(order._replace(first=first), v3.amount, v3.plain, v3.filled, v3.extra)
                assert made == v3.amount, (label, first, v3)
        previous = v2.delivered if v2.status == "done" else 0
        current = v3.delivered if v3.status == "done" else 0
        if current != previous:
            changed["more" if current > previous else "less"] += 1
        wanted = order.maximum()
        if v3.status == "blocked" or v3.delivered != wanted:
            misses.append((label, wanted, v3))
    print(f"{len(matrix) * 4} {suite} calculations. V3 reached {len(matrix) - len(misses)}/{len(matrix)} "
          "maxima across both task orders.")
    for name in ("native", "V2", "V3"):
        print(f"{name} completed {counts[name, 'done']}, simulated {counts[name, 'sim']}, "
              f"blocked {counts[name, 'blocked']}. Items in completed jobs {counts[name, 'items']}.")
    print(f"V3 vs V2, completed quantities rose in {changed['more']} cases and fell in {changed['less']}.")
    assert not misses, (len(misses), misses[:4])
