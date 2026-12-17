# Large-graph quantity checks

[LargeQuantityProbe.java](LargeQuantityProbe.java) tests V3's shared search budget across the full order and the descending quantity bits used by `CRAFT_LESS`. It uses the ordinary planner in a standalone JVM. The check excludes AE2 conversion, game ticks, CPU capacity and router deadlines.

## Generate the inputs

From the Thunderbolt checkout use Bash, Python 3.10+, JDK 21, FastUtil 8.5.12 and Gson 2.10.1. The commands use jars from the local Gradle cache. Set `reader` to a trusted local copy of [AW's AWR reader](https://github.com/AdUhTkJm/AW/blob/3aea21fdee948cba45ac38008f952319e1861790/bench/awrlib.py). The tested file has SHA-256 `fad9dd9e1cb61cab886882544c79f5df3690e3e88a80708883fc5779904b4ae2`. The twelve datasets take about 620 MiB on disk. Keep the same shell for the next section.

```bash
set -e
reader=/path/to/AW/bench/awrlib.py
samples=$(mktemp -d)
for seed in 17 7919 42683 20261108; do
    python3 -B scripts/planner-stress/modpack.py --output "$samples/$seed" --seed "$seed" --scales 2 3 4
    python3 -B - "$reader" "$samples/$seed" <<'PY'
from pathlib import Path
import sys
sys.path.insert(0, 'scripts/awr-benchmark')
from run import load_reader, normalize
Graph = load_reader(Path(sys.argv[1]).resolve())
for awr in sorted(Path(sys.argv[2]).glob('industrial-pack-*.awr')):
    normalize(Graph, awr, awr.with_suffix('.meta.tsv'), awr.with_suffix('.bin'))
PY
done
```

The generator's default quantities are 1 and 4,096 on S2/S3, and 4,096 and 1,000,000 on S4. These determine the initial warehouse. The probe applies its own request quantities to each of the eight targets. It loads the normalized recipes, warehouse, power-cut stock and target TSV files directly.

## Run

```bash
deps="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
fast=$(find "$deps/it.unimi.dsi/fastutil/8.5.12" -name fastutil-8.5.12.jar | head -1)
gson=$(find "$deps/com.google.code.gson/gson/2.10.1" -name gson-2.10.1.jar | head -1)
classes=$(mktemp -d)
javac --release 21 -proc:none -cp "$fast:$gson" -sourcepath src/main/java -d "$classes" \
  scripts/awr-benchmark/AwrBench.java scripts/planner-v3/LargeQuantityProbe.java
main=com.moakiee.thunderbolt.core.crafting.planner.LargeQuantityProbe
probe=(java -Xmx3g -Xss16m -XX:ActiveProcessorCount=2 -cp "$classes:$fast:$gson")
"${probe[@]}" "$main" "$samples"
"${probe[@]}" -Dprobe.dual=true "$main" "$samples"
"${probe[@]}" -Dprobe.extended=true "$main" "$samples"
"${probe[@]}" -Dprobe.extended=true -Dprobe.dual=true "$main" "$samples"
```

Each run prints one CSV row per dataset. The following results used the default graph guard of 65,536 and the shared search limit of 262,144. The peak is the maximum sum of reported search work for a single order. The two fresh controls per order contribute to the probe and replay counts only.

| Settings | Orders | Probes | Successful physical replays | Peak shared work |
| --- | ---: | ---: | ---: | ---: |
| Default | 352 | 4,768 | 3,040 | 213,275 |
| Dual | 1,056 | 14,304 | 9,120 | 214,146 |
| Extended | 1,152 | 15,776 | 8,320 | 230,556 |
| Extended and dual | 3,456 | 47,328 | 24,960 | 231,555 |

The default ceilings and requests are 17/23, 997/1,031 and 4,093/4,130 on all three scales, plus 65,521/66,518 and 999,983/1,000,300 on S4. Extended mode runs a separate set of twelve quantity pairs per scale, including ceilings of one, two and eleven.

## What establishes the ceiling

1. The warehouse and power-cut inventories differ by the energy cell alone. Starting from power-cut stock, assign a weight of one to that leaf and zero to ordinary materials. Process targets in assembly order. All producers of each target must agree on a positive integral weight per unit, including the charge carried by earlier targets. The check rejects initial target stock, a producer of the leaf or any co-product on these assemblies. Every remaining recipe has zero output weight. Production can therefore never increase total weight.
2. Dual mode adds a second raw input to first-tier end products, updating the original physical recipes for replay. Higher tiers pay for this material through their child assembly. The probe computes separate weights for the two supplies. It runs three inventories with both supplies tight, only the cell tight and only the second material tight. In each case the tight supply bounds output by the selected ceiling.
3. Each order must have a fresh physically executable plan at the ceiling and no positive result one unit above. A new session registers the full request with `preparePartial`, then receives the oversized order followed by one probe per eligible quantity bit, preserving its budget. Every probe at or below the ceiling must succeed. The final quantity and the session's largest certified witness must both equal the ceiling.
4. Each positive plan must stay within available stock and pass [AwrBench's physical replay](../awr-benchmark/AwrBench.java) using only the reported withdrawals. The replay constructs one enabled execution order. A stalled replay fails this check and requires investigation.

The program stops at the first mismatch with dataset, one-based target handle, supplies, requested quantity and failing probe. As a negative control, restricting route reuse to a single missing leaf failed the dual check on S2 seed 17, target 7362. The fresh 997-unit witness replayed, but the shared search for a request of 1,031 returned `UNRESOLVED` at 996. Coverage is limited to these generated industrial graphs and stock profiles.

## Smaller budgets and competing tag members

[V3LargeFrontierTest](../../src/test/java/com/moakiee/thunderbolt/core/crafting/planner/V3LargeFrontierTest.java) exercises the large-graph path with an unused alternative wide enough to exceed the configured graph guard. Run the same tests with the default guard and the 4,096 minimum. The latter also reduces the default search budget to 16,384.

```bash
./gradlew test --tests '*V3LargeFrontierTest'
JAVA_TOOL_OPTIONS=-Dthunderbolt.maxReachablePlanningWork=4096 \
  ./gradlew test --rerun-tasks --tests '*V3LargeFrontierTest'
```

One two-unit order needs four ore. Two batches of A also yield four C, and a B batch uses the other two ore. A and C can then supply the second tag in different bundle sizes. The first joint search needs enough work to find that mix. A separate three-unit order shares its budget across probes for three, two and one units. Both larger probes run short. The remaining work must allow a different tag allocation for the one-unit witness. Each positive result is checked against the original graph.

## Orders with an exhaustive reference

[LargeOrderOracle.java](LargeOrderOracle.java) uses the seven families and independent assignment search in [TagOracle](tag-oracle.md). Each graph gets zero to two units of existing target stock. The same recipe object is registered twice whenever its zero-based index plus the stocks of X and B is divisible by three. Four different extensions force an incomplete scan.

| Extension | Extra route |
| --- | --- |
| WIDE | One alternative has as many input slots as the graph guard. |
| DEEP | An unavailable chain ends in a wide recipe. |
| REPEATED | Five hundred copies of the same alternative lead to a wide recipe. |
| ALTERNATIVES | Four hundred different unavailable inputs compete with the real recipes. The first leads to a wide recipe. |

The new routes have no initial stock and no reachable supply. Duplicate registrations cannot increase production because the original recipes already allow any feasible firing count. The small reference therefore remains exact. Four extensions of one underlying graph are correlated samples. Existing target stock tests the planner’s internal accounting. AE2 normally filters that stock before a request.

Run from the checkout with Bash and JDK 21. These checks use no AWR files. The summaries go to standard error. Per-order rows go to CSV when `oracle.rows` is enabled.

```bash
set -e
deps="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
fast=$(find "$deps/it.unimi.dsi/fastutil/8.5.12" -name fastutil-8.5.12.jar | head -1)
classes=$(mktemp -d)
javac --release 21 -proc:none -cp "$fast" -sourcepath src/main/java -d "$classes" \
  scripts/planner-v3/{TagOracle,LargeOrderOracle}.java
main=com.moakiee.thunderbolt.core.crafting.planner.LargeOrderOracle
run_orders() {
    local output=${4:-$classes}
    nice -n 12 java -Xmx768m -Xss16m -XX:ActiveProcessorCount=1 \
      -Dthunderbolt.maxReachablePlanningWork=4096 -Doracle.rows=true \
      -Doracle.seed="$1" -Doracle.limit="$2" -Doracle.shared="$3" \
      -cp "$output:$classes:$fast" "$main" >"$output/$1.csv"
}
run_orders 19775531 1600 false
run_orders 521314 1000 false
run_orders 7331 1700 true
run_orders 20261219 1200 true
```

The first two runs start four separate sessions per graph, for amounts four through one. Every initial probe must match a fresh ordinary request in feasibility verdict and work. After a failed full order, the shared session receives the descending bits used by `CRAFT_LESS`. An odd partial amount is possible only on the final bit. A cached positive amount must replay at zero extra search work. The reported quantity is the higher of the bit search and the cached witness, compared with the largest feasible amount up to the request. The check enumerates all four amounts independently because co-products can make feasibility non-monotonic.

The other two runs probe two, three, one and two in a single session without a partial-search hint. They record every verdict, including a miss after an earlier success. Their quantity metric is the largest successful probe in the session. The denominator for the upper bound includes only quantities tested in that sequence.

For both modes all positive plans must execute from the reported withdrawals. Any negative proof from the incomplete scan fails the run. The checker also replays a shortage preview after adding exactly the reported supplies. A separate fresh search can still miss that same funded order if the changed stock changes its decisions. Refill counts include the initial probe of each order, or all probes in the fixed sequence, when the preview selected original recipes. Empty fallbacks and previews using only an unavailable extension have separate consistency checks. Ordinary controls, cache recalls and refill searches are excluded from probe counts and the shared work total.

### Compact supplier search

[V3CompactBatches](../../src/main/java/com/moakiee/thunderbolt/core/crafting/planner/V3CompactBatches.java) joins two parts of a small acyclic projection. It enumerates affordable raw batches in a stable order, recording the remaining inventory, co-products and minimum primary demand. The assembly search reserves direct inputs and filters those rows while splitting tag bundles. An optimistic check gives each remaining tag all of the available members independently, then checks the combined minimum consumption against their union. Surviving assignments still need an original-graph replay.

A session can reuse its supplier rows across amounts. Each probe starts with new demand and a fresh selection of rows. Once the table exists, a half slice only has to cover setup, a search step and replay. The previous fixed 2,048-work minimum could skip a feasible final probe even with enough work for those checks. A batch of yield `y` fired `n` times needs at least `(n - 1) * y + 1` primary units of demand. This prevents manufacturing an extra batch just to collect its side output. Different recipes for the same primary key share that allowance.

This path admits at most 32 patterns within the existing 24-key projection. It requires small ordinary quantities, a tag conversion, and useful side outputs confined to raw suppliers. It visits at most 2,048 supply states with at most 32 firings each. A probe spends up to 4,096 work on enumeration and assignment, plus setup and replay. A crowded ordinary projection can first try the existing exact quantity solver. Unsupported shapes and incomplete searches retain the normal fallback. No failure of the projection proves infeasibility on the full graph.

The control uses the same checkout, preview retry, graph guard and shared limit, with the compact supplier search disabled. Run it below in the same shell as the four current runs.

| Measure | Control | With supplier search |
| --- | ---: | ---: |
| Misses among 177,536 feasible standalone requests | 1,463 | 0 |
| Orders below the feasible maximum among 291,200 orders | 2,869 | 0 |
| Units returned | 515,576 | 519,112 |
| Probes across those orders | 469,754 | 467,244 |
| Misses after fresh refill | 71 / 93,581 | 0 / 92,118 |
| Peak shared work per order | 16,384 | 14,291 |
| Misses among 232,664 feasible probes in the fixed sequence | 2,171 | 0 |
| Sessions below the best tested quantity among 81,200 fixed sequences | 1,415 | 0 |
| Misses after fresh refill in the fixed sequence | 42 / 78,293 | 0 / 76,122 |
| Peak shared work per fixed sequence | 15,575 | 14,824 |

Paired by seed, shape, family, index and request, no previously successful probe was lost and no order returned fewer units. Total reported search work fell by 13.70% for the orders and 10.16% for the 324,800 fixed-sequence probes. These are planner counters. They exclude host conversion and delivery and do not measure wall-clock latency. Three further seeds exercise the same checks. Seed 399401 recovered 396 short orders among 36,960 and seed 61337 recovered 960 among 89,600. Seed 120619 recovered 378 feasible probes among 57,344 in the fixed sequence. Two of those probes needed the lower admission threshold for an already built table. No feasible quantity or fresh refill was missed on these three seeds. None of these samples establish completeness on arbitrary graphs.

```bash
control=$(mktemp -d)
python3 - "$control" <<'PY'
from pathlib import Path
import sys
source = Path('src/main/java/com/moakiee/thunderbolt/core/crafting/planner/V3CompactProjection.java')
text = source.read_text()
old = 'batches = V3CompactBatches.compile(graph, index);'
if text.count(old) != 1:
    raise RuntimeError('control no longer matches ' + old)
(Path(sys.argv[1]) / source.name).write_text(text.replace(old, 'batches = null;'))
PY
javac --release 21 -proc:none -cp "$classes:$fast" -d "$control" "$control/V3CompactProjection.java"
run_orders 19775531 1600 false "$control"
run_orders 521314 1000 false "$control"
run_orders 7331 1700 true "$control"
run_orders 20261219 1200 true "$control"
run_orders 399401 330 false
run_orders 399401 330 false "$control"
run_orders 61337 800 false
run_orders 61337 800 false "$control"
run_orders 120619 512 true
run_orders 120619 512 true "$control"
```

Pair the rows to catch individual regressions even when total output rises.

```bash
python3 - "$control" "$classes" <<'PY'
from collections import Counter
from pathlib import Path
import csv, sys
for shared, seeds in [(False, [19775531, 521314]), (True, [7331, 20261219]),
                      (False, [399401]), (False, [61337]), (True, [120619])]:
    changes = Counter()
    for seed in seeds:
        old, new = (Path(folder) / f'{seed}.csv' for folder in sys.argv[1:])
        with old.open() as a, new.open() as b:
            left, right = csv.reader(a), csv.reader(b)
            assert next(left) == next(right)
            for x, y in zip(left, right, strict=True):
                assert x[:5] == y[:5]
                index = 5 if shared else 6
                p, q = x[index] == 'OK', y[index] == 'OK'
                changes.update(solved=int(q and not p), lost=int(p and not q))
                if shared:
                    if x[3] == '0':
                        before = after = 0
                    before, after = max(before, p * int(x[4])), max(after, q * int(y[4]))
                    if x[3] != '3':
                        continue
                else:
                    before, after = int(x[5]), int(y[5])
                changes.update(more=int(after > before), less=int(after < before), units=after-before)
    print('seeds', seeds, 'shared', shared, dict(changes))
    assert changes['lost'] == 0 and changes['less'] == 0
PY
```

### Default search budget

For the normal 65,536 graph guard, omit the guard override. The test below uses the same four extensions and two smaller samples. Leave the previously compiled control, current classes and FastUtil path in scope.

```bash
for classpath in "$control:$classes:$fast" "$classes:$fast"; do
    for sample in "19775531 768" "521314 512"; do
        read -r seed count <<<"$sample"
        nice -n 12 java -Xmx768m -Xss16m -XX:ActiveProcessorCount=1 \
          -Doracle.seed="$seed" -Doracle.limit="$count" -cp "$classpath" "$main"
    done
done
```

Both runs reached the exact feasible maxima on all 143,360 orders, producing 257,512 units each. All positive plans passed replay and all 44,854 fresh refill probes per run succeeded. Enabling the supplier search reduced total reported work by 41.83%, from 430,015,657 to 250,121,438. Peak shared work fell from 205,312 to 30,929 against the unchanged 262,144 limit.

## Oversized industrial requests

[LongIndustrial.java](LongIndustrial.java) tests twelve AWR industrial graphs (four fixed seeds across S2, S3 and S4) with independent production-weight ceilings. Each of eight targets per graph is tested at ceilings 17, 997 and 4,093. Requests include 4,194,303, 2,147,483,647, 2^32, 2^40, 2^50, 2^56, `Sat.SAT` and `Long.MAX_VALUE`. Every ceiling plan and selected maximum is physically replayed from the original normalized recipe IDs. The bound is applied only to ordinary unseeded graphs and does not reject a candidate plan. It may return a weaker bound or none whenever its input assumptions are uncertain.

To run:

```bash
javac --release 21 -proc:none -cp "$classes:$fast:$gson" -d "$classes" scripts/planner-v3/LongIndustrial.java
java -Xmx3g -Xss1m -XX:ActiveProcessorCount=2 -cp "$classes:$fast:$gson" \\
  com.moakiee.thunderbolt.core.crafting.planner.LongIndustrial "$samples" > "$classes/oversized.txt"
awk '$1=="order" {n++; short+=($6<$4); exhausted+=($7>=262144); if($7>peak)peak=$7} \\
  END {print "orders",n,"short",short,"budget-exhausted",exhausted,"peak-work",peak}' "$classes/oversized.txt"
```

The full run covered 2,304 orders. Every order certified the exact planted ceiling with an independently replayed plan, including the long-boundary requests. No quantity probe consumed the shared 262,144-unit budget. Peak work was 43,597. The former implementation missed 228 of 288 requests in the original S2/S4 seed 17 selection, exhausting its budget on unreachable high bits. The new necessary bound counts only inputs common to every target route, discounts byproduct-capable keys, and uses raw inventory to skip quantities above the maximum possible. This cap never establishes feasibility. A plan at the cap must be recovered and replayed before AE2 `CRAFT_LESS` may return a maximum. The existing binary search continues for lower amounts if the cap has no replayable witness.

This is a deterministic synthetic AWR workload with an independently constructed linear supply certificate. It does not establish coverage of all real modpack recipes or live AE2 tick deadlines. Independent random physical-witness checks are also in `V3FrontierLimitTest`.
