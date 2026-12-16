"""Independently compute and check maximum quantities for QuantityOracle's layered graphs."""

import argparse
from collections import Counter, defaultdict
import csv
from dataclasses import dataclass
from hashlib import sha256
from pathlib import Path
import re
import sys

import z3


@dataclass
class Recipe:
    output: int
    batch: int
    cost: int
    inputs: list[tuple[int, int]]
    sides: list[tuple[int, int]]


@dataclass
class Graph:
    family: int
    sample: int
    requested: int
    stock: list[int]
    recipes: list[Recipe]
    digest: str

    @property
    def key(self):
        return self.family, self.sample


def parse(line):
    def pairs(text):
        return [tuple(map(int, part.split("*"))) for part in text.split(",") if part]

    prefix, family, sample, request, data = line.split()
    if prefix != "G" or family not in ("4", "5", "6", "7") or not data.endswith(";"):
        raise ValueError("unexpected graph row")
    inventory, *rows = data[:-1].split(";")
    stock = [int(n) for n in inventory.rstrip(",").split(",")]
    if not rows or stock[0] != 0 or min(stock) < 0 or int(request) <= 0:
        raise ValueError("invalid graph or inventory")
    recipes = []
    for row in rows:
        head, edges = row.split(":")
        product, cost = head.split("=")
        key, batch = map(int, product.split("*"))
        inputs, sides = map(pairs, edges.split("/"))
        if not inputs or not 0 <= key < len(stock) or batch <= 0 or int(cost) not in (0, 1):
            raise ValueError("invalid pattern")
        if any(not 0 <= k < len(stock) or n <= 0 for k, n in inputs + sides):
            raise ValueError("invalid material")
        if max([key] + [k for k, _ in sides]) >= min(k for k, _ in inputs):
            raise ValueError("expected producer keys below every input key")
        if sides and family != "5":
            raise ValueError("unexpected co-product")
        if int(cost) == 0 and (family != "6" or len(inputs) != 1 or batch != 1 or stock[key]):
            raise ValueError("expected a pure tag binding")
        recipes.append(Recipe(key, batch, int(cost), inputs, sides))
    return Graph(int(family), int(sample), int(request), stock, recipes, sha256(line.encode()).hexdigest())


def graphs(path):
    seen = set()
    for line in path.read_text().splitlines():
        graph = parse(line)
        if graph.key in seen:
            raise ValueError(f"duplicate order {graph.key}")
        seen.add(graph.key)
        yield graph
    if not seen:
        raise ValueError("no graphs")


def constraints(graph):
    amount = z3.Int("amount")
    variables = [z3.Int(f"n{i}") for i in range(len(graph.recipes))]
    rules = [amount >= 0, amount <= graph.requested]
    supply = graph.stock.copy()
    gross = [0] * len(supply)
    gross[0] = amount
    minimum = [0] * len(supply)
    for i, (route, count) in enumerate(zip(graph.recipes, variables)):
        rules.append(count >= 0)
        key, batch = route.output, route.batch
        supply[key] += batch * count
        for k, units in route.inputs:
            gross[k] += units * count
        for k, units in route.sides:
            supply[k] += units * count
        if graph.family == 5 or route.cost == 0:
            if batch == 1:
                minimum[key] += count
            else:
                # The last batch may overshoot by batch - 1, but cannot earn side outputs for free.
                justified = z3.Int(f"primary{i}")
                rules.extend((justified >= count, justified >= batch * count - batch + 1))
                minimum[key] += justified
    for have, need, least in zip(supply, gross, minimum):
        rules.append(have >= need)
        if not isinstance(least, int):
            rules.append(need >= least)
    return amount, variables, rules


def trim_chain(graph, amount, counts):
    """Remove redundant batches of side-free routes. Visit consumers before their suppliers."""
    gross = [0] * len(graph.stock)
    gross[0] = amount
    for i in sorted(range(len(counts)), key=lambda j: graph.recipes[j].output):
        route = graph.recipes[i]
        key = route.output
        deficit = max(0, gross[key] - graph.stock[key])
        counts[i] = min(counts[i], (deficit + route.batch - 1) // route.batch)
        gross[key] -= counts[i] * route.batch
        for child, units in route.inputs:
            gross[child] += counts[i] * units


def replay(graph, amount, counts):
    """Use concrete integer inventory and the original recipe order within each DAG level."""
    if not 0 <= amount <= graph.requested or len(counts) != len(graph.recipes) or min(counts) < 0:
        raise ValueError(f"invalid vector {graph.key}")
    inventory = graph.stock.copy()
    gross = [0] * len(inventory)
    gross[0] = amount
    minimum = [0] * len(inventory)
    for i in sorted(range(len(counts)), key=lambda j: -graph.recipes[j].output):
        route, count = graph.recipes[i], counts[i]
        if not count:
            continue
        for key, units in route.inputs:
            gross[key] += count * units
            inventory[key] -= count * units
            if inventory[key] < 0:
                raise ValueError(f"reference overdraw {graph.key} recipe {i} item {key}")
        inventory[route.output] += count * route.batch
        minimum[route.output] += 1 + (count - 1) * route.batch
        for key, units in route.sides:
            inventory[key] += count * units
    if inventory[0] < amount or any(n > d for n, d in zip(minimum, gross)):
        raise ValueError(f"invalid target or primary quota {graph.key}")


def optimum(graph, timeout):
    amount, variables, rules = constraints(graph)
    opt = z3.Optimize()
    opt.set(timeout=timeout)
    opt.add(*rules)
    goal = opt.maximize(amount)
    outcome = opt.check()
    if outcome == z3.unsat:
        raise ValueError(f"even the zero vector was rejected {graph.key}")
    if outcome != z3.sat or not z3.eq(goal.lower(), goal.upper()):
        return None
    model = opt.model()
    result = model.eval(amount).as_long()
    if goal.lower().as_long() != result:
        return None
    counts = [model.eval(v).as_long() for v in variables]
    # A capped request can leave the tag assembly overproducing the target.
    # Trim that paid batch and its bindings together, just like side-free chains.
    if graph.family != 5:
        trim_chain(graph, result, counts)
    replay(graph, result, counts)
    # Independently reject every larger quantity, including disconnected feasible intervals.
    if result < graph.requested:
        solver = z3.SolverFor("QF_LIA")
        solver.set(timeout=timeout)
        solver.add(*rules, amount > result)
        outcome = solver.check()
        if outcome == z3.sat:
            raise ValueError(f"larger feasible amount than optimizer bound {graph.key}")
        if outcome != z3.unsat:
            return None
    return result, counts


def solve(args):
    totals = Counter()
    for graph in graphs(args.graphs):
        result = optimum(graph, args.timeout)
        if result is None:
            value, vector = "?", "-"
            totals["unknown"] += 1
            print("unknown", *graph.key, file=sys.stderr)
        else:
            value, counts = result
            vector = ",".join(map(str, counts))
            totals["certified"] += 1
        print(*graph.key, value, graph.digest, vector, sep="\t", flush=True)
    print(dict(totals), file=sys.stderr)
    if args.strict and totals["unknown"]:
        raise SystemExit("uncertified maxima")


def read_references(path):
    rows = {}
    for row in path.read_text().splitlines():
        family, sample, value, digest, witness = row.split("\t")
        key = int(family), int(sample)
        if key in rows:
            raise ValueError(f"duplicate reference {key}")
        rows[key] = value, digest, witness
    return rows


def parse_trace(text, graph, ceiling, budget):
    probes = []
    if not text:
        return probes
    for token in text.split(","):
        match = re.fullmatch(r"([0-9]+)([+?-])([A-Z0-9_]+):([0-9]+)", token)
        if not match:
            raise ValueError(f"bad trace {graph.key} {token}")
        n, status, path, work = match.groups()
        n, work = int(n), int(work)
        if not 0 < n <= graph.requested or status == "+" and ceiling is not None and n > ceiling:
            raise ValueError(f"out-of-range probe {graph.key} {token}")
        probes.append((n, status, path, work))
    if sum(probe[3] for probe in probes) > budget:
        raise ValueError(f"shared budget exceeded {graph.key}")
    return probes


def check_walk(graph, row, probes, partial):
    """Reconstruct each decision from the trace. A failed probe never sets a bit."""
    label = "partial" if partial else "control"
    expected = (int(row[label + "Probes"]), int(row[label + "Pass"]), int(row[label + "Work"]))
    actual = len(probes), sum(status == "+" for _, status, _, _ in probes), sum(p[3] for p in probes)
    if actual != expected or not probes or probes[0][0] != graph.requested:
        raise ValueError(f"bad {label} counts or initial request {graph.key}")
    pos = 1
    made = 0
    if probes[0][1] == "+":
        made = graph.requested
    else:
        for shift in reversed(range(graph.requested.bit_length())):
            n = made + (1 << shift)
            if n >= graph.requested:
                continue
            if pos >= len(probes) or probes[pos][0] != n:
                raise ValueError(f"unexpected {label} bit probe {graph.key} at {n}")
            if probes[pos][1] == "+":
                made = n
            pos += 1
    if made != int(row["walk" if partial else "control"]):
        raise ValueError(f"incorrect {label} walk {graph.key}")
    if partial:
        remembered = int(row["remembered"])
        if not 0 <= remembered < graph.requested or int(row["selected"]) != max(made, remembered):
            raise ValueError(f"incorrect final quantity {graph.key}")
        if remembered > made:
            if pos >= len(probes) or probes[pos] != (remembered, "+", "REUSED", 0):
                raise ValueError(f"unverified larger witness {graph.key}")
            pos += 1
    if pos != len(probes):
        raise ValueError(f"unexpected extra {label} probes {graph.key}")


def check_claims(graph, ceiling, claims, timeout):
    """A smaller amount can still be infeasible. Check any disputed quantity directly."""
    unknown = 0
    for value in claims:
        if ceiling is not None and value > ceiling:
            continue
        amount, variables, rules = constraints(graph)
        solver = z3.SolverFor("QF_LIA")
        solver.set(timeout=timeout)
        solver.add(*rules, amount == value)
        outcome = solver.check()
        if outcome == z3.sat:
            model = solver.model()
            counts = [model.eval(v).as_long() for v in variables]
            if graph.family != 5:
                trim_chain(graph, value, counts)
            replay(graph, value, counts)
            raise ValueError(f"false infeasibility claim {graph.key} at {value}")
        if outcome != z3.unsat:
            unknown += 1
    return unknown


def inspect(graph, row, reference, timeout):
    value, digest, witness = reference
    if (row["digest"] != digest or graph.digest != digest or row["ceiling"] != value
            or int(row["request"]) != graph.requested):
        raise ValueError(f"reference mismatch {graph.key}")
    ceiling = None if value == "?" else int(value)
    if ceiling is not None:
        replay(graph, ceiling, list(map(int, witness.split(","))))
    elif witness != "-":
        raise ValueError(f"unexpected witness on unknown reference {graph.key}")
    budget = int(row["budget"])
    if budget <= 0:
        raise ValueError("invalid work budget")
    traces = [parse_trace(row[k + "Trace"], graph, ceiling, budget)
              for k in ("control", "partial", "freshCeiling", "freshSelected")]
    for i in (0, 1):
        check_walk(graph, row, traces[i], bool(i))
    selected = int(row["selected"])
    for label, n, probes in zip(("freshCeiling", "freshSelected"), (ceiling, selected), traces[2:]):
        if n:
            if len(probes) != 1 or probes[0][0] != n or row[label] != ("yes" if probes[0][1] == "+" else "no"):
                raise ValueError(f"invalid fresh probe {graph.key} at {n}")
        elif probes or row[label] != "-":
            raise ValueError(f"unexpected fresh probe {graph.key}")
    fresh = traces[2] + traces[3]
    if int(row["freshProbes"]) != len(fresh) or int(row["freshPass"]) != sum(p[1] == "+" for p in fresh):
        raise ValueError(f"bad fresh counts {graph.key}")
    attempts = traces[0] + traces[1] + fresh
    passed = {n for n, status, _, _ in attempts if status == "+"}
    claims = {n for n, status, _, _ in attempts if status == "-"}
    if claims & passed or claims != {int(n) for n in row["claims"].split(",") if n}:
        raise ValueError(f"inconsistent negative proof {graph.key}")
    control, walk = int(row["control"]), int(row["walk"])
    counts = Counter(orders=1, probes=len(attempts), replayed=sum(p[1] == "+" for p in attempts),
                     unverifiedProofs=check_claims(graph, ceiling, claims, timeout),
                     movedUp=selected > walk, gained=selected > control, regressed=selected < control,
                     sameLost=row["freshSelected"] == "no", unknown=ceiling is None)
    if ceiling is not None:
        counts.update(full=graph.requested == ceiling, freshLost=row["freshCeiling"] == "no",
                      control=control == ceiling, walk=walk == ceiling, final=selected == ceiling,
                      short=selected < ceiling, gap=ceiling - selected)
    return counts


def report(args):
    refs = read_references(args.bounds)
    rows = {}
    with args.results.open(newline="") as source:
        for row in csv.DictReader(source, delimiter="\t"):
            key = int(row["family"]), int(row["sample"])
            if key in rows:
                raise ValueError(f"duplicate result {key}")
            rows[key] = row
    totals, peaks = defaultdict(Counter), defaultdict(int)
    examples = 0
    for graph in graphs(args.graphs):
        if args.subset and graph.key not in rows:
            refs.pop(graph.key, None)
            continue
        if graph.key not in rows or graph.key not in refs:
            raise ValueError(f"missing reference or result {graph.key}")
        row = rows.pop(graph.key)
        values = inspect(graph, row, refs.pop(graph.key), args.timeout)
        for group in (graph.family, "all"):
            totals[group].update(values)
            peaks[group] = max(peaks[group], int(row["partialWork"]))
        if any(values[k] for k in ("unknown", "short", "regressed", "freshLost", "sameLost", "unverifiedProofs")):
            if examples < args.examples:
                detail = " ".join(f"{k}={row[k]}" for k in
                                  ("request", "ceiling", "control", "walk", "selected", "freshCeiling", "freshSelected"))
                print(*graph.key, detail, file=sys.stderr)
            examples += 1
    if rows or refs or "all" not in totals:
        raise ValueError("empty results or entries outside the graph file")
    columns = ("orders", "unknown", "full", "control", "walk", "final", "short", "gap", "movedUp", "gained",
               "regressed", "freshLost", "sameLost", "probes", "replayed", "unverifiedProofs")
    print("family", *columns, "partialPeak", sep="\t")
    for key in sorted(totals, key=str):
        print(key, *(int(totals[key][field]) for field in columns), peaks[key], sep="\t")
    if args.strict and examples:
        raise SystemExit(f"{examples} deviations or unknown cases")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(required=True)
    for name, fn in (("solve", solve), ("report", report)):
        command = commands.add_parser(name)
        command.set_defaults(fn=fn)
        command.add_argument("graphs", type=Path)
        command.add_argument("--timeout", type=int, default=30_000, help="Z3 timeout per query in milliseconds")
        command.add_argument("--strict", action="store_true", help="fail on unknowns, lower quantities or losses")
        if name == "report":
            command.add_argument("bounds", type=Path)
            command.add_argument("results", type=Path)
            command.add_argument("--subset", action="store_true", help="allow filtered Java output")
            command.add_argument("--examples", type=int, default=12)
    args = parser.parse_args()
    if args.timeout <= 0:
        parser.error("expected positive timeout")
    args.fn(args)


if __name__ == "__main__":
    main()
