# TB v2 and TB v3 comparison

Start with the [workload suite](../planner-stress/README.md) to compare ordinary orders.
The [independent comparison](../../docs/planner-v3-independent.zh-CN.md) covers mixed
batches, startup stock and the real orders below.

| Check | Instructions |
| --- | --- |
| AE2 service routing, submission and CPU execution | [NeoForge probe](neo-probe/README.md) |
| Maximum craftable quantity | [Bounds](quantity-oracle.md) · [Large orders](large-quantity.md) · [Adapter](adapter-quantity.md) · [Adapter oracle](adapter-oracle.md) |
| Joint outputs, tags and physical execution | [Joint components](joint-components.md) · [Tags](tag-oracle.md) · [Execution](execution-oracle.md) |
| Recipe data and inventory | [Dye and replenishment](dye.md) · [Wormgate tools](wormgate/README.md) · [Wormgate results](../../docs/planner-v3-wormgate.zh-CN.md) |
| Work allocation, recipe workloads and offline search ranking | [Coordination](coordination.md) · [Search study and reproduction](search-study.zh-CN.md) |

## Replay the December 19 AWR samples

Use a trusted local [full run](../planner-stress/README.md) with the four matching **AWR v3**
exports and their original stock files. The [sample manifest](../../docs/benchmarks/planner-v3-independent-20261219.json)
records the normalized graph and inventory hashes. The older AWR v1 files used by the frozen
acceptance profiles have different item numbers. The runner rejects mismatched inputs before
starting Java. Use one full run per build, JDK 21 on PATH, Python 3.10+ and fresh output paths.

```sh
src=scripts/planner-v3
run=build/awr-v3-full
for sample in extra validation blind nast; do
  python3 -B "$src/replay_samples.py" "$run" "build/$sample-v3" --sample "$sample" --planner v3
  python3 -B "$src/replay_samples.py" "$run" "build/$sample-v2" --sample "$sample" --planner v2
done
python3 -B "$src/verify_independence.py" build/validation-v3 --compare-results
python3 -B "$src/test_replay_samples.py"
python3 -B "$src/test_replay_samples.py" --run "$run"
```

Each dataset uses a fresh JVM, one worker, all physical output anchors, additional demand, no
warmup, one measurement and a 12 second guard per request. The four samples cover 3,072,
3,072, 3,072 and 768 requests respectively. Timings exclude graph loading and physical replay.
The commands above reproduce a single pass. The report uses A/B/B/A order for each dataset
and compares cost only on jointly feasible requests.

For all 9,984 requests in A/B/B/A order, run the following comparisons in sequence
with no other benchmark active. Each comparison starts 52 JVMs. V2 and V3 can share
one build. To compare two V3 revisions supply a separate baseline build.

```sh
python3 -B "$src/compare_samples.py" "$run" "$run" build/v2-vs-v3
python3 -B "$src/compare_samples.py" build/awr-v3-before "$run" build/v3-vs-v3 --baseline v3
```

The runner checks each order's consumed and configured search work against the
experiment limit. It writes `comparison.json` with input build fingerprints, cost changes,
pooled percentiles, mean total time and allocation per run. The `timing_by_outcome`
section compares the same requests in each nonempty group (both solved, newly
solved, lost, or neither solved) using the first A and B passes to form the groups.
Each pass must have the same orders and starting target stock. A change in feasibility,
cost, physical firings, missing items, withdrawals, status or path between repetitions exits nonzero after
writing the report. The first A and B passes determine counts and costs.
The optional independence check above blocks eight whole-order V2 entry points.
With `--compare-results`, it checks the same seven fields against the original
single-repeat V3 JSONL, ignoring warmups and timing.

### Check a separate set of real targets

Pass `--holdout` to repeat the comparison for one dataset with different targets.
For example, compare the build at `63f68c0` to the build at `87b390c` with the
same AWR v3 inputs and the original full-run target list.

```sh
python3 -B "$src/compare_samples.py" build/awr-v3-before "$run" build/atm-holdout \
  --baseline v3 --holdout recipes-atm
```

The pool contains real item handles appearing in any physical output, including
side outputs. It excludes the frozen targets and the candidate full run's targets.
Handles are sorted by the SHA-256 of the UTF-8 string `dataset/handle` before
selecting 64 per cohort without replacement. The amount lists, stock files and
budgets are unchanged. ATM has three cohorts (2,304 requests). The `holdout`
section of `comparison.json` records the actual handles and input digests.
Keep these results separate from the 9,984 fixed requests.

### Replay the supply experiments

Use the same physical replay adapter for both revisions. The comparison maps
the checked-out adapter's LF and CRLF hashes to its frozen LF hash. Graphs,
stock files and target lists keep their byte-for-byte checks. Set `PLANNER_STRESS_RUN`
to a trusted run directory or pass `--run <dir>` to `test_replay_samples.py` to
include the Java probe in all 17 tests.

The comparison accepts the original manifest digest or the updated
terminal-product replay digest. It
rejects a mixture even if both versions accept every order. For a V3 baseline
at `e6fa9b7`, build its original production sources with the updated benchmark
adapter on the classpath for both runs.

The `--targets` files supply only item handles and per-group TSV digests. The
frozen manifest still controls graph and inventory hashes, quantities, budgets
and JVM arguments. Development and validation each contain 9,984 requests.
Audit uses the last 64 unused vanilla outputs in its first group and skips the
two other vanilla groups, for 8,448 requests. The confirmation set has 7,680
requests from ATM, NAST and Small. Omitted groups stay excluded.

```sh
before=build/awr-v3-before
for cohort in development validation audit confirmation; do
  targets="docs/benchmarks/planner-v3-supply-$cohort-20261221.json"
  python3 -B "$src/compare_samples.py" "$before" "$run" "build/supply-$cohort" \
    --baseline v3 --targets "$targets"
  for sample in extra validation blind nast; do
    dest="build/supply-$cohort-quantity/$sample"
    python3 -B "$src/replay_samples.py" "$before" "$dest-before" \
      --sample "$sample" --targets "$targets" --planner v3 --partial
    python3 -B "$src/replay_samples.py" "$run" "$dest-after" \
      --sample "$sample" --targets "$targets" --planner v3 --partial --compare "$dest-before"
  done
done
```

## Compare CRAFT_LESS quantities

Use two trusted local full runs built from the same AWR v3 exports. Set `before` to a
run built from `520ba9b` and `run` to the candidate. The command compiles
[PartialSampleProbe.java](PartialSampleProbe.java) against the selected classpath.

```sh
before=build/awr-v3-before
for sample in extra validation blind nast; do
  python3 -B "$src/replay_samples.py" "$before" "build/$sample-old" \
    --sample "$sample" --planner v3 --partial
  python3 -B "$src/replay_samples.py" "$run" "build/partial/$sample" \
    --sample "$sample" --planner v3 --partial --compare "build/$sample-old"
done
```

Each order tries the full amount and then the largest certified maximum, or the
descending bits followed by a larger cached witness. Every successful probe must
use original pattern identities, match the weighted execution count and pass
physical replay. The checker rejects any session over budget, a cached plan
that needs additional work, incomplete output, a result below initial stock or
a decrease relative to the same baseline order.
`full` counts orders that meet the requested **additional** demand. `additional`
counts orders delivering more than the starting target stock. `delivered` in
the JSONL includes that stock. Timing and allocation are excluded from this check.
The ordinary replay above uses separate output directories and a wall-clock guard.
The partial walk has only a shared work counter. Neither models a host rejecting a plan.
Each new partial row also records the first probe's status, path, work and, on
success, its independently counted execution cost. Later probes cannot overwrite
those fields.

## Check independent upper bounds on the 9,984 orders

Use a V3 pass from the comparison above. The optional partial directory has one
subfolder per sample. The check uses only the Python standard library and the
same frozen graph and inventory files.

```sh
python3 -B "$src/verify_sample_bounds.py" build/v2-vs-v3/B1 --partial build/partial
python3 -B "$src/verify_sample_bounds.py" build/v2-vs-v3/B1 --partial build/partial --check-first
```

The second command requires partial rows with first-probe data from the same
V3 build. It checks source fingerprints, graph and stock hashes, request lists,
JVM arguments and demand policy. A missed standalone success fails the check.
Differences in path, work, status and cost are reported separately. Only
jointly feasible full orders participate in the cost comparison. Use the first
command for historical partial results.

The [integer weights](sample-bounds-20261219.json) are keyed by dataset and
`stock/target` with one-based handles. Each weight vector is checked against the
original reachable producers, counting every output. Dividing the initial
weighted stock by the target weight bounds production. Round down to an
attainable residue class using the GCD of all net target changes. This bounds
the final inventory before delivery. It does not prove the limit is achievable.
The checker fails if a feasible plan or partial delivery exceeds a bound, or a
V3 infeasibility claim has no independent bound. It reports unresolved orders
with a certificate separately from those still open. `partial_at_bound` includes
both full deliveries and partial deliveries at a proven maximum.

The frozen-order checker also derives `whole_batches` limits directly from the
original graph. It starts with stock at leaves and propagates integer capacities
through materials having a single physical producer. Each ingredient limits
whole batches by integer division. A second producer, including a side output,
prevents this inference. Shared stock can be credited in full to each consumer
for an optimistic bound. An unknown input remains unbounded. A stricter
derived limit can reduce the maximum partial delivery without changing the
classification of an order already excluded by conservation.

## Verify ordinary shortages

For the **full** AWR v3 workload including the Wormgate **1.1.0** export, use the matching
supplement. It is independent of the extra target samples above. Without the supplement,
the original four-corpus run still uses only `shortages.json`.

```sh
python3 -B "$src/verify_shortages.py" "$run" "$src/shortages.json" \
  --supplement "$src/shortages-wormgate-1.1.0.json" --non-growing --report build/shortage-report.json
```

By default, the checker exits nonzero when an order has no unconditional proof. On this
five-corpus input that leaves one birch-plank request. The explicit `--non-growing` option
also checks the assumption that the two directions of a strictly growing direct conversion
may not both fire. For every listed one-based intermediate, it identifies the pair on the
uncut graph, removes either the forward or reverse recipe, and verifies integer conservation
in every combination, crediting all outputs. These bounds have their own
`conditional_non_growing` label. They do not establish physical infeasibility if gain cycles
are permitted. Verification needs only the Python standard library. The reachability
pass shares an optimistic material closure across targets with the same stock.
Each conservation proof is still checked against that target's own input ancestry.

## Ordinary planner comparison

Run from the Thunderbolt checkout with JDK 21 and a local FastUtil 8.5.12 jar. These fixtures use the ordinary Java planner with fresh sessions. They measure offline planning, excluding graph construction, oracle work, validation, AE2 and the game.

```sh
fastutil=$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/it.unimi.dsi/fastutil/8.5.12" -name 'fastutil-8.5.12.jar' | head -1)
classes=$(mktemp -d)
javac --release 21 -proc:none -cp "$fastutil" -sourcepath src/main/java -d "$classes" scripts/planner-v3/PlannerComparison.java
main=com.moakiee.thunderbolt.core.crafting.planner.PlannerComparison
java -Xms1g -Xmx1g -cp "$classes:$fastutil" "$main"
java -Xms1g -Xmx1g -Dbench.reverse=true -cp "$classes:$fastutil" "$main"
```

For a short check, pass `-Dbench.limit=100 -Dbench.warmup=20` before the main class and e.g. `FIVE IMPOSSIBLE` after it. Each suite starts its own `java.util.Random` with `-Dbench.seed=20261215` by default. The reported case IDs start at zero. To replay case 107, select `FIVE` with `-Dbench.limit=108`.

| Suite | Requests | Feasibility witness or control |
| --- | ---: | --- |
| MIXED | 5,000 | 2–4 raw materials and 2–4 recipes for X, matching the original random draw order |
| FIVE | 1,000 | Fixed 5×5, skipping both dimension draws and preserving the random count bound |
| MAXIMUM | 1,000 | FIVE with the largest achievable X from exhaustive integer enumeration |
| IMPOSSIBLE | 1,000 | Same graphs, one X above each exact maximum |
| EIGHT / TWELVE | 500 / 200 | Fixed 8×8 and 12×12 |
| MILLION | 500 | FIVE with both stock and goal multiplied by one million |
| SPLIT | 500 | Six shared materials and six recipes split between P and Q, both needed for X |
| CHAIN | 1,000 | 128 deterministic 1:1 steps with stock exactly covering the request |

Every planted mixture has a known positive firing count for each recipe. Their aggregate costs and outputs define the stock and demand. Other mixtures may produce more. Only MAXIMUM and IMPOSSIBLE compute an exact production ceiling. These deliberately tight inventories do not represent a player request distribution.

Each pair runs V2 and V3 against the same immutable graph. The order alternates by case, and `bench.reverse` swaps the first engine in each pair. The last `min(500, n)` cases warm up both paths before measurement by default. Times are nearest-rank percentiles over individual calls in microseconds. Allocations are bytes on the calling thread from the JVM's `ThreadMXBean`. Repeat in fresh JVMs and check both orders for timing variability.

Any invalid feasible result or false proof raises an error. Validation checks original pattern identities, positive counts, actual stock, gross demand, primary batch support and exact material balances. These suffice on the generated acyclic graphs without secondary outputs. V2's NO_PLAN describes a failed attempt. V3 reports its own proof or uncertainty. A miss means no plan on a known feasible request. Execution costs compare only requests solved by both engines. The JUnit `V3OracleTest` separately enumerates reachable inventories and executes returned plans one firing at a time.

## Cached execution, tag and quantity checks

Set `JAVA_HOME` to JDK 21 or pass `--java-home`. The first invocation resolves the Gradle dependency classpath and compiles the project and three oracle classes into separate layers under `build/planner-stress-cache`. Later invocations reuse those layers and always execute the requested checks. The default command runs ExecutionOracle and TagOracle in independent JVMs and prints their results in that order. Each tag graph keeps its complete probe sequence in one session.

```sh
python3 -B scripts/planner-v3/run_oracles.py
python3 -B scripts/planner-v3/run_oracles.py --jvm-arg=-Doracle.failOnMiss=true tag WIDE
python3 -B scripts/planner-v3/run_oracles.py --jvm-arg=-Doracle.case=1 execution IDENTITY

# Use new output paths. The quantity reference step requires the Z3 Python bindings.
python3 -B scripts/planner-v3/run_oracles.py --output graphs.g quantity emit 0 8
python3 -B scripts/planner-v3/verify_quantities.py solve graphs.g --strict > bounds.tsv
python3 -B scripts/planner-v3/run_oracles.py --output orders.tsv quantity check bounds.tsv
python3 -B scripts/planner-v3/verify_quantities.py report graphs.g bounds.tsv orders.tsv --strict
```

See [execution](execution-oracle.md), [tag allocation](tag-oracle.md) and [quantity checks](quantity-oracle.md) for seed ranges, case selection and verdicts. The quantity JVM uses one visible processor. Use `--output` for data files so Gradle console output stays separate.

## Component screen and independence check

Use a completed ordinary V3 output directory from the [stress runner](../planner-stress/README.md) and its original cached classes and normalized data. For example, with the expanded full profile in `build/v3-bench/chosen-b` run the following from this checkout.

```sh
run=build/v3-bench/chosen-b
cpref=$(cat "$run/classpath.txt")
classes=$(mktemp -d)
javac --release 21 -proc:none -cp "$cpref" -d "$classes" scripts/planner-v3/ComponentProbe.java
java -Xmx5g -Xss16m -XX:ActiveProcessorCount=2 -Dthunderbolt.maxReachablePlanningWork=8000000 \
  -cp "$classes:$cpref" com.moakiee.thunderbolt.core.crafting.planner.ComponentProbe \
  "$run"/*/config.json >"$classes/components.csv"
python3 -B scripts/planner-v3/screen.py "$classes/components.csv"
python3 -B scripts/planner-v3/verify_independence.py "$run" --jobs 6
```

For the five real packs, enable the three extra methods explicitly. Keep the scan
limit and the two search checkpoints distinct. A rejected entry scan still allows
frontier methods to read the original graph. The component screen builds an index
for admitted small graphs and deterministic DAGs outside the timed section.
Previous versions marked those graphs as unsupported when the scan returned
only distances. The graph group uses tag and co-product routes in the target's
input closure, excluding unrelated recipes. Compare runs made with the same probe version.

```sh
java -Xmx3g -Xss16m -XX:ActiveProcessorCount=2 -Dbench.scanWork=65536 \
  -Dbench.budgets=65536,262144 -Dbench.methods='DAG|JOINT|PRICED|FIXED|FRONTIER|SUPPLY|FRONTIER_SUPPLY' \
  -cp "$classes:$cpref" com.moakiee.thunderbolt.core.crafting.planner.ComponentProbe \
  "$run"/recipes-*/config.json >"$classes/supply.csv"
python3 -B scripts/planner-v3/screen.py "$classes/supply.csv" --json "$classes/supply.json"
```

`FRONTIER` tests the original large-graph route selection without regional repair.
`SUPPLY` runs the local supply projection and eligible expanded retry. `FRONTIER_SUPPLY`
builds a new supply index with the frontier scope on each attempt. No method inherits
another's plan or budget. The default set of eight methods remains unchanged.

`DEEP` and `WIDEN` also run on the original producers. Enable them with
`-Dbench.methods='DEEP|WIDEN'`. The optional `-Dbench.entryFeatures=true` adds
pre-search features for the [offline ranking experiment](search-study.zh-CN.md).
The branch probe compiles temporary copies of the search and probe classes. Use
the same revision for the source, classpath and control run. Only the offline
ranking scripts need NumPy.

Use `rank_branches.py --pairwise` to learn from comparisons with different
outcomes. Evaluation still counts every order and charges both searches
when a branch is retried. `study_sample.py` draws extra physical outputs
without replacement. Its `--retry-from` option checks a complete default run
and selects only unresolved orders for a new `--search-work` limit.

Each method starts with the same original graph and inventory. Each optional attempt has a cooperative 500 ms cap and up to one million search units. A successful result must replay against the physical recipes. The optional JVM argument `-Dbench.methods='PRICED|JOINT'` limits the screen to matching components. The summed hit counts overlap. A unique hit is one executable answer where every other measured method failed to produce one. The cheapest column includes ties. The screen measures candidate coverage. Methods build different indexes, and cold starts and time cutoffs affect the timings.

The independence check recompiles just the V2 class into a temporary directory with assertions at all eight whole-order overloads. It places that directory first on the classpath, preserves the original JVM arguments, graph and search limits, and replays the ordinary configs once. The default is one worker. `--jobs N` uses the shared AwrBench pool for parallel correctness checks. The script checks the request count and selected order and requires every feasible plan to pass physical replay, inventory, balance and cost checks. Run this against the source revision that produced the cached classes.

## Replenishment check

Run this on the original machine with the ordinary V3 JSONL, normalized inputs and cached classes from a completed single-repeat full run. Keep the original JVM limits for each dataset. The example assumes the expanded settings used in the [workload guide](../../docs/planner-complex-workloads.zh-CN.md).

```sh
run=build/v3-bench/measured
cpref=$(cat "$run/classpath.txt")
classes=$(mktemp -d)
javac --release 21 -proc:none -cp "$cpref" -d "$classes" scripts/planner-v3/ReplenishmentProbe.java
python3 - "$run" "$classes:$cpref" > "$classes/replenishment.csv" <<'PY'
import collections, json, subprocess, sys
from pathlib import Path
groups = collections.defaultdict(list)
for config in sorted(Path(sys.argv[1]).glob("*/config.json")):
    groups[tuple(json.loads(config.read_text())["jvm_arguments"])].append(config)
for flags, configs in groups.items():
    subprocess.run(["java", *flags, "-Dreplenishment.workers=4", "-cp", sys.argv[2],
                    "com.moakiee.thunderbolt.core.crafting.planner.ReplenishmentProbe", *configs], check=True)
PY
```

The default is one worker. `-Dreplenishment.workers=4` checks four independent requests at a time within one graph. Each worker runs all supply choices for its request. CSV output follows the original request order and the next dataset loads after all checks finish.

Each output row contains the request ID, supply choice, original physical replay result and fresh V3 status. A direct supply adds the missing quantity to existing inventory. For a tag the probe chooses the first or last real member in normalized recipe order, excluding the goal, adds that member and includes its conversion in the original vector. Choices can coincide. A missing suggestion that would supply the goal itself or has no physical member is marked `unavailable`.

For exhaustive member choices on a single dataset, use the same variables and compiled classes. The following example takes the default graph limits. Add the dataset’s original JVM overrides if applicable.

```sh
java -Xmx2g -Xss16m -XX:ActiveProcessorCount=1 \
    -Dreplenishment.allMembers=true -Dreplenishment.maxCombinations=4096 \
    -cp "$classes:$cpref" com.moakiee.thunderbolt.core.crafting.planner.ReplenishmentProbe \
    "$run/recipes-small/config.json" > "$classes/members.csv"
awk -F, '{n[$3 "," $4]++} END {for (k in n) print k, n[k]}' "$classes/members.csv"
```

This mode chooses one real member per missing tag and tests their Cartesian product. `members-0` uses every first eligible member. The lowest tag handle varies fastest in normalized recipe order. Each tag’s quantity stays together. Splits across members are outside this check. The per-order limit defaults to 4,096 combinations. A larger product stops the run before testing that order and prints its ID. Discard any partial output when the command fails. Setting a higher positive limit increases the number of fresh planner runs. The default first and last mode is unchanged.

The original replay uses all available inventory. A greedy replay that gets stuck is inconclusive. The fresh V3 run receives the replenished inventory and the original request, without access to any previous plan. Each new success must pass the ordinary adapter's independent physical replay using its own reported withdrawals. A row with `pass,missing` has a concrete feasible schedule that the new search missed.
