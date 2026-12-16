# AE2 quantity adapter checks

[AdapterQuantityOracle.java](AdapterQuantityOracle.java) runs the configured built-in solver through the untransformed `CraftingCalculationMixin` candidate method using `CraftingCalculationProbe.candidate`. It exercises the candidate's quantity loop, graph conversion, `FastPlannerEngineSession.finish`, and conversion back to `ICraftingPlan`. It shares the graph generator, graph digest and integer replay with [QuantityOracle.java](QuantityOracle.java). [verify_quantities.py](verify_quantities.py) supplies independently certified material ceilings. For flexible slots a second calculation bounds what the native CPU can actually extract.

## Reproduce

Use Bash, JDK 21 and the Python environment from [quantity-oracle.md](quantity-oracle.md). From the repository root, export Gradle's test runtime and compile classpaths. MixinExtras must be present for reflection to resolve the candidate method signatures. The commands explicitly opt into V3. Omit the V3 property for the default V2 control.

```bash
set -e
src=scripts/planner-v3
out=$(mktemp -d)
mkdir "$out/classes"
cat > "$out/adapter.gradle" <<'GRADLE'
allprojects {
    afterEvaluate {
        if (project == rootProject) {
            tasks.register('adapterClasspath') {
                dependsOn tasks.named('testClasses')
                doLast {
                    def cp = sourceSets.test.runtimeClasspath + sourceSets.test.compileClasspath
                    new File(System.getProperty('adapter.cp')).text = cp.asPath
                }
            }
        }
    }
}
GRADLE
./gradlew -I "$out/adapter.gradle" -Dadapter.cp="$out/classpath.txt" adapterClasspath
cpTest=$(cat "$out/classpath.txt")
javac --release 21 -proc:none -cp "$cpTest" -d "$out/classes" \
    "$src/QuantityOracle.java" "$src/AdapterQuantityOracle.java"

pkg=com.moakiee.thunderbolt.core.crafting.planner
probe=(java -ea -Dthunderbolt.experimentalPlannerV3=true -XX:ActiveProcessorCount=1 -Xmx640m -cp "$out/classes:$cpTest")
"${probe[@]}" "$pkg.QuantityOracle" emit 0 8 > "$out/graphs.g"
python3 -B "$src/verify_quantities.py" solve "$out/graphs.g" --strict > "$out/bounds.tsv"
(cd "$out" && "${probe[@]}" "$pkg.AdapterQuantityOracle" bounds.tsv adapter.tsv --strict)
```

For a larger run, use any bounds file from the standalone checker without regenerating its graphs. To focus on individual orders, use the same shell and set `-Dquantity.filter` to a full match for `family,sample`.

```bash
(cd "$out" && "${probe[@]}" -Dquantity.filter='4,0|5,1|6,2|7,3' \
    "$pkg.AdapterQuantityOracle" bounds.tsv focus.tsv)
```

## Native CPU controls

Family 6 uses one paid assembly with overlapping flexible slots and a fixed slot. The graph can assign each slot separately, while AE2 reads the aggregate initial withdrawal and consumes eligible members in declared order. A member needed by a later slot can be used up earlier. The V3 fixture explicitly requests the native extraction policy. The V2 control has no such policy. Both plans are checked against the same native bound.

The reference run used 21,808 family 6 orders. The start and length pairs for `emit` were `0 304`, `1007 1024`, `4096 2048`, `10000 2048`, `25000 2048`, `50000 2048`, `78000 4096` and `310000 8192`. The native limit was lower in 18,400 cases. V3 reached the native limit in all 21,808, with no fresh-report losses. One case had a zero limit. The run included 5,000 independent small-inventory checks.

The following commands use the eight samples per family from the quick run. The last command expects one specific rejected V2 plan. Other failures still fail the check.

```bash
(cd "$out" && "${probe[@]}" -Dquantity.filter='6,.*' -Dquantity.verifyNative=5000 \
    "$pkg.AdapterQuantityOracle" bounds.tsv native.tsv --strict)
(cd "$out" && "${probe[@]}" -Dthunderbolt.experimentalPlannerV3=false -Dquantity.filter='6,6' \
    "$pkg.AdapterQuantityOracle" bounds.tsv positive.tsv --strict)
if (cd "$out" && "${probe[@]}" -Dthunderbolt.experimentalPlannerV3=false -Dquantity.filter='6,0' \
    "$pkg.AdapterQuantityOracle" bounds.tsv negative.tsv --strict > negative.log 2>&1); then
    exit 1
fi
grep -F 'family=6 sample=0 output 624 exceeds execution bound 234' "$out/negative.log"
```

Sample 6 selects 272 units using 5,168 bytes on the V2 control. Sample 0 has material capacity for 624 but native extraction can finish only 234. V3 selects those 234 and the same-quantity report uses 7,100 bytes. These checks exercise AE2's extractor in a JVM fixture. The [NeoForge service and CPU matrices](neo-probe/README.md) cover submission, provider pushes, completion and cleanup separately.

## What is checked

Each order rebuilds the original inventory and registers one physical `IPatternDetails` per paid recipe. Co-products stay on their producer. Family 6 converts each group of zero-cost bindings back into one `IInput` with a multiplier and an array of member stacks. The fixed slot and fuzzy slots share the same physical stock.

The first candidate uses `CRAFT_LESS`. A positive selection is submitted again with `REPORT_MISSING_ITEMS` and a fresh service, inventory view and calculation session. When the certified ceiling is higher, a third fresh candidate attempts the ceiling. No smaller-quantity plan or solver state is passed into a fresh calculation.

* Every positive result must have the correct target and quantity, no missing or emitted items, valid original pattern identities, positive counts and withdrawals within the supplied stock. The checker replays every successful order from the reported withdrawals, including the last-batch primary-demand rule. A shortage simulation counts as zero made. It must describe the requested amount with nonempty missing items. Its physical execution and byte total are not certified.
* For family 6 the checker visits raw members in the shared preference order. For each member it covers the earliest outstanding units in copy and slot order. A member used in both one- and two-item bundles can have two useful terminal choices. Taking all stock or one less reaches the furthest prefix for either parity. Retain only states whose slot prefixes are not already covered by another state. `quantity.verifyNative` checks this calculation against all withdrawals for tiny random inventories. Every positive result must then pass AE2's actual `CraftingCpuHelper.extractPatternInputs` once per copy and leave no unused raw items.
* Family 6 needs extra verification because AE2 exports the paid assembly and physical withdrawals without the logical binding counts. Each slot accepts a contiguous interval of members, as checked during conversion. For every interval the checker constrains the number of whole pairs reserved for two-item slots and the remaining single items. Hall's condition on intervals suffices because every union of accepted ranges decomposes into disjoint intervals. Shortest paths give integral prefix sums for the pair capacities. In each pool, slots in earliest-ending order take the leftmost available units. The resulting concrete binding vector must replay and consume the reported raw stock exactly.
* Byte accounting is checked against each plan's actual physical demand and paid firings. It includes eight bytes per compact demand node, unused sibling inputs of expanded keys, and the adapter's fuzzy-node accounting. V3 counts the target and each assembly slot once. V2 discounts extra members per slot even when multiple slots include the same members. Logical binding recipes are excluded. Equal quantities can have different byte totals when the routes or withdrawals differ.
* A stale graph digest, unknown bound, duplicate order, invalid reference vector, over-ceiling result, unexecutable selection or byte mismatch fails the run. With `--strict`, the process also fails for any missed ceiling or fresh-report loss after writing the results.

The TSV records `request`, `ceiling`, `gap` and `selected`. The `reportSame` and `reportCeiling` columns give the amounts produced by fresh reports. When the two requested amounts coincide, both columns use the same fresh run. A dash marks an inapplicable zero-quantity request. The three byte and call columns give returned bytes and planning-phase counts for these candidates. `counts` and `used` are the selected plan's integer firing and withdrawal vectors in the original graph order, followed by its digest. The three firing columns count paid pattern firings for the selected order and the two fresh reports. The final `materialCeiling` column is the original integer-program bound. `ceiling` includes native extraction constraints. `restricted` counts orders where these differ. The summary reports the number of short selections, the total unit gap, and fresh losses at the selected amount and ceiling.

This is a JVM integration check using the test key, service and inventory fixtures. It excludes Mixin weaving, engine selection, real providers, CPU acceptance, running ticks and execution on an AE2 network. The context gives no external deadline. Internal optional-work limits still apply.

## Cross-check the tag withdrawals with Z3

The following optional check uses the same shell and files. It replays each exported family 6 witness in Python. Z3 then independently solves for bindings using only the physical withdrawals and the paid assembly count. Removing one withdrawn item must make that fixed assembly infeasible. This negative control relies on family 6 consuming exactly the charged raw stock.

```bash
PYTHONPATH="$src" python3 -B - "$out" <<'PY'
import csv
import sys
from dataclasses import replace
from pathlib import Path

import z3
import verify_quantities as check

root = Path(sys.argv[1])
orders = {g.key: g for g in check.graphs(root / "graphs.g") if g.family == 6}
checked = 0
with (root / "adapter.tsv").open() as stream:
    for row in csv.DictReader(stream, delimiter="\t"):
        if row["family"] != "6" or row["selected"] == "0":
            continue
        graph = orders[6, int(row["sample"])]
        used = list(map(int, row["used"].split(",")))
        counts = list(map(int, row["counts"].split(",")))
        target = int(row["selected"])
        assert graph.digest == row["digest"] and len(used) == len(graph.stock)
        assert all(0 <= n <= have for n, have in zip(used, graph.stock))
        check.replay(replace(graph, stock=used), target, counts)
        reduced = used.copy()
        reduced[next(i for i, n in enumerate(used) if n > 0)] -= 1
        for stock, expected in [(used, z3.sat), (reduced, z3.unsat)]:
            amount, variables, rules = check.constraints(replace(graph, stock=stock))
            solver = z3.SolverFor("QF_LIA")
            solver.add(*rules, amount == target)
            for i, route in enumerate(graph.recipes):
                if route.cost:
                    solver.add(variables[i] == counts[i])
            assert solver.check() == expected, graph.key
        checked += 1
assert checked > 0
print("Verified tag orders", checked)
PY
```
