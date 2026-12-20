"""Independently certify ordinary AWR shortages by reachability or exact conservation inequalities."""
import argparse
from collections import Counter, defaultdict, deque
from fractions import Fraction
import hashlib
import json
from itertools import product
from math import gcd, lcm
from pathlib import Path
import struct


def read_recipes(path):
    """Normalized schema 2. Indices in the binary file are zero-based."""
    recipes = defaultdict(list)
    data = path.read_bytes()
    offset = 0

    def take(fmt):
        nonlocal offset
        row = struct.unpack_from(fmt, data, offset)
        offset += struct.calcsize(fmt)
        return row

    magic, version, real, items, count = take(">iiiii")
    if (magic, version) != (-0x415752, 2) or not 0 < real <= items or count < 0:
        raise ValueError("expected AWR normalized schema 2")
    for _ in range(count):
        output, amount, cost, sides = take(">iqii")
        if not 0 <= sides < items or cost < 0:
            raise ValueError("invalid recipe")
        outputs = [(output, amount)] + [take(">iq") for _ in range(sides)]
        slots, = take(">i")
        if not 0 <= slots <= items:
            raise ValueError("invalid slot count")
        inputs = [take(">iq") for _ in range(slots)]
        if any(k < 0 or k >= items or n <= 0 for k, n in inputs + outputs):
            raise ValueError("invalid material")
        # AwrBench can anchor an order on any output of a physical recipe.
        # Keep the whole column so each anchor credits every output.
        route = (inputs, outputs)
        for key in dict.fromkeys(k for k, _ in outputs):
            recipes[key].append(route)
    if offset != len(data):
        raise ValueError("trailing bytes")
    return recipes, hashlib.sha256(data).hexdigest()


def read_stock(path):
    stock = Counter()
    for line in path.read_text(encoding="utf-8").splitlines():
        if line.strip() and not line.startswith("#"):
            key, amount = map(int, line.split("\t")[:2])
            if key < 1 or amount < 0:
                raise ValueError("invalid stock entry")
            stock[key - 1] += amount
    return stock


def reachable(recipes, stock, target):
    return reachable_targets(recipes, stock, [target])


def reachable_targets(recipes, stock, targets):
    """All potentially fireable patterns in the uncut input ancestry.

    Treat a positive supply as infinite. Include all side outputs when enabling consumers.
    Any actually executable order is a subset of this optimistic closure.
    """
    pending = list(targets)
    seen = set(pending)
    selected = set()
    routes = []
    while pending:
        key = pending.pop()
        for route in recipes.get(key, ()):
            if id(route) in selected:
                continue
            selected.add(id(route))
            routes.append(route)
            for ingredient, _ in route[0]:
                if ingredient not in seen:
                    seen.add(ingredient)
                    pending.append(ingredient)
    materials = {k for k, n in stock.items() if n > 0}
    waiting = defaultdict(list)
    unmet = []
    ready = deque()
    for i, (inputs, _) in enumerate(routes):
        required = {k for k, n in inputs if k not in materials}
        unmet.append(len(required))
        for key in required:
            waiting[key].append(i)
        if not required:
            ready.append(i)
    enabled = []
    while ready:
        route = routes[ready.popleft()]
        enabled.append(route)
        for key, _ in route[1]:
            if key in materials:
                continue
            materials.add(key)
            for i in waiting.pop(key, ()):
                unmet[i] -= 1
                if not unmet[i]:
                    ready.append(i)
    return enabled


def value(pairs, weights):
    return sum(weights.get(k, 0) * n for k, n in pairs)


def valid(routes, stock, target, amount, weights):
    """No batch creates positive potential, even after crediting every byproduct."""
    return (all(type(w) is int and w >= 0 for w in weights.values())
            and value(stock.items(), weights) < amount * weights.get(target, 0)
            and all(value(outputs, weights) <= value(inputs, weights) for inputs, outputs in routes))


def find_weights(routes, stock, target, amount):
    # Z3 only proposes a rational witness. Verification below is plain integer arithmetic.
    import z3

    keys = {target}
    for inputs, outputs in routes:
        keys.update(k for k, _ in inputs + outputs)
    variables = {k: z3.Real(f"w{k}") for k in sorted(keys)}
    solver = z3.SolverFor("QF_LRA")
    solver.set(timeout=30_000)
    solver.add([w >= 0 for w in variables.values()])
    solver.add([value(outputs, variables) <= value(inputs, variables) for inputs, outputs in routes])
    solver.add(value(stock.items(), variables) < amount * variables[target])
    if solver.check() != z3.sat:
        return {}
    model = solver.model()
    solution = {k: Fraction(str(model.eval(w, model_completion=True))) for k, w in variables.items()}
    scale = lcm(*(v.denominator for v in solution.values()))
    scaled = {k: int(v * scale) for k, v in solution.items() if v}
    divisor = gcd(*scaled.values())
    return {k: v // divisor for k, v in scaled.items()}


def conditional_bound(routes, stock, target, amount, entry):
    """Assume opposite directions of a direct growing pair cannot both fire.

    For each listed intermediate require two distinct, unary physical routes.
    Dropping either direction covers every plan satisfying this policy. Other
    routes, including all side outputs, remain in every branch.
    """
    via = entry["via"]
    branches = entry["branches"]
    if (not 1 <= len(via) <= 10 or len(set(via)) != len(via) or len(branches) != 2 ** len(via)
            or any(type(k) is not int or k < 1 or k - 1 == target for k in via)):
        raise ValueError("invalid growing-pair split")

    def directions(source, dest):
        return [(i, ins[0][1], outs[0][1]) for i, (ins, outs) in enumerate(routes)
                if len(ins) == 1 and ins[0][0] == source and outs[0][0] == dest]

    pairs = []
    for key in via:
        # A pack can also have neutral recipes for the same two materials.
        # They are never dropped. Require one unambiguous growing pair.
        returning = directions(key - 1, target)
        growing = [(i, j) for i, take, made in directions(target, key - 1)
                   for j, used, returned in returning if made * returned > take * used]
        if len(growing) != 1:
            raise ValueError("missing or ambiguous strictly growing pair")
        pairs.append(growing[0])

    upper = 0
    for omitted, raw in zip(product(*pairs), branches, strict=True):
        weights = {int(k) - 1: w for k, w in raw.items()}
        remaining = (route for i, route in enumerate(routes) if i not in omitted)
        if not valid(remaining, stock, target, amount, weights):
            raise ValueError("invalid conditional conservation certificate")
        upper = max(upper, value(stock.items(), weights) // weights[target])
    return upper


def check(run, proofs, generate, non_growing=False):
    summary = Counter()
    by_request = {}
    for path in sorted(run.glob("*/config.json")):
        config = json.loads(path.read_text(encoding="utf-8"))
        rows = [row for line in Path(config["output_path"]).read_text(encoding="utf-8").splitlines()
                if (row := json.loads(line)).get("type") == "query" and not row.get("warmup")
                and row["status"] == "missing"]
        if not rows:
            continue
        recipes, digest = read_recipes(Path(config["input_path"]))
        stocks = {name: read_stock(Path(p)) for name, p in config["stock_paths"].items()}
        # Reachability only depends on the inventory. Search the union of input
        # closures once per stock, keeping initial stock distinct from production.
        # Integer certificates still use each target's own physical recipes.
        targets = defaultdict(set)
        for row in rows:
            targets[row["stock"]].add(row["target"] - 1)
        produced = {
            name: {k for _, outs in reachable_targets(recipes, stocks[name], keys) for k, _ in outs}
            for name, keys in targets.items()
        }
        for row in rows:
            stock = stocks[row["stock"]]
            target = row["target"] - 1
            amount = row["amount"]
            policy = config["target_stock_policy"]
            if policy == "additional":
                amount += stock[target]
            elif policy != "available":
                raise ValueError("unknown stock policy")
            if amount != row["effective_amount"]:
                raise ValueError("request amount does not match inventory")
            key = "/".join(str(row[k]) for k in ("dataset", "stock", "target", "amount"))
            if stock[target] < amount and target not in produced[row["stock"]]:
                label = "unreachable"
            elif not generate and key not in proofs:
                label = "unresolved"
            else:
                routes = reachable(recipes, stock, target)
                if generate:
                    weights = find_weights(routes, stock, target, amount)
                    if weights:
                        proofs[key] = dict(graph=digest, weights={str(k + 1): w for k, w in weights.items()})
                entry = proofs.get(key, {})
                label = "unresolved"
                if entry and entry.get("graph") != digest:
                    raise ValueError(f"graph mismatch for {key}")
                if "branches" in entry:
                    if non_growing:
                        upper = conditional_bound(routes, stock, target, amount, entry)
                        print(f"{key} excluding direct gain cycles, upper bound {upper}")
                        label = "conditional_non_growing"
                elif entry:
                    weights = {int(k) - 1: w for k, w in entry["weights"].items()}
                    if not valid(routes, stock, target, amount, weights):
                        raise ValueError(f"invalid certificate for {key}")
                    label = "conservation"
            by_request[key] = label
    summary.update(by_request.values())
    print(f"distinct ordinary shortages={len(by_request)} {dict(summary)}")
    if not by_request:
        raise ValueError("no ordinary shortages found")
    return by_request


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run", type=Path, help="completed AWR full run")
    parser.add_argument("certificates", type=Path, help="JSON map of integer weights by request")
    parser.add_argument("--generate", action="store_true", help="find weights with z3-solver and write a new file")
    parser.add_argument("--report", type=Path, help="write per-request classifications")
    parser.add_argument("--supplement", type=Path, help="extra certificates for another dataset")
    parser.add_argument("--non-growing", action="store_true",
                        help="also check conditional bounds that exclude firing both sides of a direct gain cycle")
    args = parser.parse_args()
    if args.generate and (args.supplement or args.non_growing):
        parser.error("generation only supports unconditional certificates")
    proofs = {} if args.generate else json.loads(args.certificates.read_text(encoding="utf-8"))
    if args.supplement:
        extra = json.loads(args.supplement.read_text(encoding="utf-8"))
        if proofs.keys() & extra.keys():
            parser.error("duplicate request in supplement")
        proofs.update(extra)
    result = check(args.run, proofs, args.generate, args.non_growing)
    if args.generate:
        with args.certificates.open("x", encoding="utf-8") as output:
            json.dump(proofs, output, sort_keys=True, indent=2)
            output.write("\n")
    if args.report:
        args.report.write_text(json.dumps(result, sort_keys=True, indent=2) + "\n", encoding="utf-8")
    if "unresolved" in result.values():
        raise SystemExit("at least one shortage has no proof")


if __name__ == "__main__":
    main()
