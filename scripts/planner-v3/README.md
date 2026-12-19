# V2 and experimental V3 comparison

See the [cooperative scheduling and December 18 presolve experiments](../../docs/planner-v3-scheduling.zh-CN.md) for the latest measurements and the [December 17 checkpoint and assembly quantity oracle](../../docs/planner-v3-checkpoint.zh-CN.md) for earlier scope and outstanding failures. The [Wormgate cycle report](../../docs/planner-v3-wormgate.zh-CN.md) and [reproduction tools](wormgate/README.md) cover the latest large-quantity cycle validation. See the [earlier results](../../docs/planner-v3-tuning.zh-CN.md) and [component screen](../../docs/planner-v3-portfolio.zh-CN.md) for scope, limitations, and results. For multi-output and cyclic graphs use the [AWR workload runner](../planner-stress/README.md).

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

Each method starts with the same original graph and inventory. Each optional attempt has a cooperative 500 ms cap and up to one million search units. A successful result must replay against the physical recipes. The optional JVM argument `-Dbench.methods='PRICED|JOINT'` limits the screen to matching components. The summed hit counts overlap. A unique hit is one executable answer where every other measured method failed to produce one. The cheapest column includes ties. The screen measures candidate coverage. Methods build different indexes, and cold starts and time cutoffs affect the timings.

The independence check recompiles just the V2 class into a temporary directory with assertions at all eight whole-order overloads. It places that directory first on the classpath, preserves the original JVM arguments, graph and search limits, and replays the ordinary configs once. The default is one worker. `--jobs N` uses the shared AwrBench pool for parallel correctness checks. The script checks the request count and selected order and requires every feasible plan to pass physical replay, inventory, balance and cost checks. Run this against the source revision that produced the cached classes.

## Replenishment check

Run this on the original machine with the ordinary V3 JSONL, normalized inputs and cached classes from a completed single-repeat full run. Keep the original JVM limits for each dataset. The example assumes the expanded settings used in the [tuning report](../../docs/planner-v3-tuning.zh-CN.md).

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
