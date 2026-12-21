# AWR → Thunderbolt benchmark

For the combined vanilla/small/NAST/ATM regression run, generated structural workloads, industrial modpack corpora, and comparisons across planners, see [planner stress workloads and optimization benchmarks](../planner-stress/README.md). That entry point adds witnessed feasible inventories, certified shortages, and exact batch-cost comparisons using this adapter.

This portable entry point runs the current Thunderbolt checkout against `.awr` v1–v3 data and saved benchmark manifests. It imports the selected trusted `awrlib.py` and calls `Graph(path).prepare()`. No Minecraft process or native CP-SAT runtime starts.

`--planner v2` (default) calls `CraftPlannerV2.planDetailed`. `--planner v3` calls `CraftPlannerV3.solve` under the same deadline and writes `<dataset>.tb-v3.jsonl`. Each completed V3 query records the selected path (`v3_path`), outcome (`v3_status`), work charged to the shared counter (`v3_work`), and set of top-level components considered (`v3_attempts`). The [component screen and independence check](../planner-v3/README.md) exercise the underlying primitives directly and can block every V2 whole-order entry point. Both engines report `gross_demand` before stock extraction. The AWR format version is independent of the planner.

## Run

Requirements: Python 3.10+, JDK 21 (`JAVA_HOME` or `--java-home`), and the normal Thunderbolt Gradle build dependencies. Supply an AW checkout or an explicit trusted reader, datasets, and existing `<dataset>.{meta,targets,stock.*}.tsv` manifests. The reader must support the supplied AWR version. The runner validates each manifest's `awr_sha256` and recorded prepared counts; it does not generate a different target sample.

From the Thunderbolt checkout:

```sh
export JAVA_HOME=/path/to/jdk-21
python3 scripts/awr-benchmark/run.py \
  --aw-root /path/to/AW \
  --datasets recipes-vanilla,recipes-small \
  --warmup 1 --repeats 3 --time-limit 40
```

AWR files default to `AW_ROOT/temp`; manifests default to `AW_ROOT/bench/plans`. Override their locations with `--data-dir /path/to/datasets` and `--plan-dir /path/to/plans`. `--out-dir` selects the output directory; the default is `build/awr-benchmark/<timestamp>`. All three saved stock groups (`none`, `leaves`, `random20`) run in each pass. Warmup rows use `type: "warmup"`, a negative `repeat`, and `warmup: true`, so AW's summarizer excludes them. Measured rows use `type: "query"`, `stage: "-"`, and repeats starting at 0.

Use `--awrlib /path/to/awrlib.py` to select an independent reader, including an updated reader supplied with v2/v3 data. This overrides the reader under `--aw-root`; it never silently falls back to the old reader. `--aw-root` becomes optional when `--awrlib`, `--data-dir`, and `--plan-dir` are all supplied. The selected reader is executed as Python code and must be trusted; its absolute path and SHA-256 are recorded even when it is outside the AW checkout.

The command normalizes each graph once, asks Gradle for the current main runtime **and** compile classpaths, builds the checkout, compiles `AwrBench.java`, and starts one JVM per dataset. Commands are printed. No machine-specific classpaths, downloaded benchmark implementations, or hard-coded source revisions are used. The per-query deadline is cooperative, applies to planning, and is separate from import and replay; JVM flags are `-Xmx3g -Xss16m`. Other planner settings retain the checkout's defaults and any inherited `thunderbolt.*` system properties are listed in the header.

## Recipe outputs, costs, tags, and target stock

The adapter retains every positive byproduct from v2/v3 and the prepared recipe's v3 execution cost. A real recipe cost must be in `1..Integer.MAX_VALUE`; larger costs and malformed or unsupported output/effect metadata are rejected rather than truncated. With an older v1 reader that has no `cost` or `byproducts` fields, real cost defaults to 1 and extra outputs default to empty. A current reader supplies the corresponding defaults for v1/v2 itself.

AW indexes every output of a physical recipe as a producer. To preserve that behavior, TB receives one anchor projection per output, with the same complete inputs, the same cost, and all remaining outputs as `CraftOutput` byproducts. All projections share one source object identifying the original prepared recipe. Each selected projection firing is a complete physical execution. The report **sums** projection counts by the original recipe ID; it never deduplicates counts or grants extra output without paying for another execution. Independent validation and replay use the original full output list and these aggregated counts.

Use `--output-anchors first` for a comparison that registers only the serialized first output as a primary. Every incidental output, input, and execution cost is retained. The default `all` retains the AW model. Both modes record `output_anchors` in the result header. The first serialized output may have been reordered by an exporter, so this comparison establishes the chosen primary restriction only. Native AE2 acceptance requires the actual encoded patterns and their declared primary outputs.

The [Wormgate cycle report](../../docs/planner-v3-wormgate.zh-CN.md) compares both modes on a runtime-exported chemical recipe graph, with [import, witness and isolated-JVM reproduction tools](../planner-v3/wormgate/README.md). Its inventories are synthetic and its sorted output order does not recover native encoded primaries.

An AWR recipe is a tag conversion only when its **prepared output ID is at or above `n_real`**. The adapter verifies that every such recipe produces exactly one tag unit from exactly one real member unit, has cost 0, no workstation, and no byproducts or additional effects; otherwise it rejects the dataset. All ordinary recipes—including genuine 1:1 recipes—retain their positive cost. Real byproducts must refer to real items, and output IDs must be unique within one prepared recipe. The imported edges use the explicit APIs:

```java
CraftPattern<Integer> tag = CraftPattern.tagConversion(memberId, tagId, preparedRecipeId);
CraftPattern<Integer> real = CraftPattern.weighted(outputId, outputAmount,
        inputs, byproducts, preparedRecipeSource, executionCost);
// Existing ordinary constructors still default to cost 1.
BigInteger realExecutions = plan.executionCount();
```

Tag edges have execution cost 0 inside TB's objective. They remain in `plan.firings()`, material balances, and replay; their separate total is `tag_exec`. The runner does not flatten tags or enumerate member combinations, so a tag demand can use a mixture of real members. Inputs are validated as positive signed-long quantities with unique item IDs. AWR's workstation list is recipe registry metadata, not an additional consumed input or modeled machine capacity. Formats with extra effects require an explicit adapter and are rejected here.

The default `--target-stock additional` follows AW's **additional production** convention. The complete inventory remains available, including initial target stock, and TB receives:

```java
long effectiveAmount = Math.addExact(requestedAmount, stock.getOrDefault(target, 0L));
```

Balance checks and replay require `effectiveAmount`; rows report both the original `amount` and `effective_amount`. Existing target stock can still serve as an intermediate ingredient. Overflow produces an error row rather than silently changing the request. `--target-stock available` uses TB's ordinary contract: existing target stock may directly satisfy the requested amount. Do not compare these two modes as if their tasks were identical.

## Output and interpretation

The ordinary result file (`<dataset>.tb-v2.jsonl` or `<dataset>.tb-v3.jsonl`) starts with a configuration header containing the TB/AW commits and working-tree status, SHA-256 hashes of the AWR file, metadata, target/stock manifests, normalized graph, AW normalizer, runner sources, and the TB Java/build source tree, plus counts, stock convention, JVM version, timing configuration, and planner property overrides. The normalized input and configuration are saved under `<out-dir>/<dataset>/`; the original manifests are identified by path and hash.

Each query includes planning time, feasibility, missing material, used stock, planner diagnostics, all `[recipe_id, count]` firings, and an independent balance check. `cost` is the exact weighted sum of physical execution counts times each prepared recipe's cost, measured in **underlying Minecraft recipe executions**. `recipe_exec` counts physical prepared-recipe executions without weights and without tag transfers. This matches the older AW harness's unweighted `cost` definition; compare that old field with `recipe_exec`, not TB's weighted `cost`, when v3 costs exceed 1. `tag_exec` counts the separate zero-cost transfers. `cost_consistent` checks the independently reconstructed weighted value against `plan.executionCount()`.

JSON item handles are **1-based**, matching AW manifests; recipe IDs are **0-based in `Graph.prepare()` order**, including recipes that now have multiple TB anchor projections. The versioned binary intermediate uses 0-based item IDs, stores each original recipe once with all outputs and its cost, and retains the prepared order. The Java reader also accepts the earlier unversioned single-output/cost-1 intermediate. The header reports physical recipe and projected pattern counts separately.

The independent validator first checks that every stock draw is nonnegative and within the original inventory, and that every firing uses an original graph projection with a positive count and the correct physical source identity. Replay then starts with only `used_stock`, consumes each enabled physical recipe's inputs once, produces every output once, and checks the final effective target. `pass` is a concrete order witness. `stuck_inconclusive` or `replay_budget` does not prove the plan impossible; another order may work. Invalid stock, firings, weighted cost, or a proved final balance failure mark the row `invalid` and `feasible: false`; `planner_feasible` retains the planner's original declaration. Replay time is separate from `plan_ms`; query rows also contain the `timeout` boolean and `target_name` expected by AW's summarizer. No global optimality claim is made: use the actual costs, feasibility, replay status, and `budget_exhausted` when comparing with AW results from the same normalized inputs and stock convention.

For long replays with at most 256 pending recipes, the validator temporarily
defers downstream recipes whose outputs cannot help a pending cycle. It peels
sinks using the physical inputs and outputs and recomputes the set when a
recipe finishes. This stops final withdrawals from repeatedly draining the
upstream seed. Every skipped withdrawal still has to execute. A repeated block
must fund its worst input prefix before receiving any outputs. The visit limit
remains ten million. This ordering is local to the benchmark and supplies one
executable trace. The planner separately checks dispatch safety.

The adapter preserves prepared multi-output material columns, execution costs, tags, and target-stock semantics for this entry point. It does not alter AW's existing benchmark scripts or its engine settings, and it does not establish cross-engine agreement on every cyclic graph or replenishment policy.

## Small regression checks

`python3 scripts/awr-benchmark/test_adapter.py --awrlib /path/to/awrlib.py` checks actual v1/v2/v3 miniature files, old-reader defaults, weighted multi-output serialization, and rejection of malformed tags, outputs, and costs. It does not start Java or Gradle.

`TestAwrBench.java` is a standalone Java check compiled alongside `AwrBench.java` with the runner's generated classpath. Its main class is `com.moakiee.thunderbolt.core.crafting.planner.TestAwrBench`. It verifies secondary-output discovery, reuse of both joint outputs, shared source identity, summed anchor counts, weighted costs, explicit tags, legacy binary input, replay with seeds and zero-input recipes, and sparse request selection with exact ordering and rejection of unknown or duplicate requests.

## Common-order microbenchmarks

`CommonOrdersBench.java` measures ordinary stock and shortage orders, shared raw demand, and complete quantity-probe sequences. `GamePlanConversionBench.java` measures first and compiled-graph `FastCraftingPlanner.tryAttempt` calls plus the post-core conversion pipeline using AE2 test objects. Both consume each returned result and emit JSON rows with `scenario`, `batch`, `operations`, `probes`, `ns`, and `bytes`; sequence rows report the whole sequence. Time percentiles are computed from batch means. The [planner optimization benchmark report](../../docs/v2-solver-optimization-benchmark.zh-CN.md) gives warmup, batch sizes, JVM flags and `alpha` comparison results.

Compile these standalone fixtures against a classpath produced by the stress runner. Run each revision in independent JVMs under the same CPU affinity, with JFR disabled and A/A followed by A/B/B/A:

```powershell
$commonOrderCp = Get-Content -Raw build/planner-compare/current/classpath.txt
$commonOrderClasses = 'build/common-order-bench-classes'
New-Item -ItemType Directory -Path $commonOrderClasses -Force | Out-Null
& "$env:JAVA_HOME/bin/javac.exe" --release 21 -proc:none -cp $commonOrderCp -d $commonOrderClasses `
    scripts/awr-benchmark/CommonOrdersBench.java scripts/awr-benchmark/GamePlanConversionBench.java `
    scripts/awr-benchmark/MaterialFootprintBench.java

& "$env:JAVA_HOME/bin/java.exe" -Xmx3g -Xbatch -XX:ActiveProcessorCount=1 `
    -cp "$commonOrderClasses;$commonOrderCp" `
    com.moakiee.thunderbolt.core.crafting.planner.CommonOrdersBench
& "$env:JAVA_HOME/bin/java.exe" -Xms3g -Xmx3g -Xbatch -XX:ActiveProcessorCount=1 `
    -cp "$commonOrderClasses;$commonOrderCp" `
    com.moakiee.thunderbolt.core.crafting.planner.GamePlanConversionBench
```

`CommonOrdersBench` accepts an optional scenario prefix (such as `chain8-` or `midstock-`, with an optional `desc` second argument to reverse `midstock-` depths) to select matching fixtures. `GamePlanConversionBench` also includes two-source, two-candidate fuzzy, intermediate-stock (`game-midstock-`), combination-enumeration (`game-combos-`), byproduct (`game-byproducts-`), and catalog-scaling (`game-catalog`) fixtures, with complete multi-amount sequences; each sequence starts a new calculation session so repeated measurements do not exhaust a shared search budget. An optional scenario prefix, such as `game-alternatives`, `game-fuzzy`, `game-midstock-`, `game-combos-`, `game-byproducts-`, or `game-catalog`, selects matching rows (a second `desc` argument reverses catalog sizes). `GamePlanConversionBench skip-projection` skips projection only in its isolated conversion fixture for the documented experiment; complete `tryAttempt` measurements always execute the supplied revision's production code. Filter JSON scenario rows when the game libraries also write console logging.

`MaterialFootprintBench.java` uses the same classpath and JSON batch format to measure the indexed material-equivalence build. It covers 1, 8, 1,024 and 8,192 outputs with four routes each, with none, half, or all routes excluded by byproducts or container remainders. Before timing, it checks every route's classification and equal ordinary-route signatures, then collects the reused graph so both revisions start with collected objects. Graph construction, validation and that collection are outside the measured build. Batch sizes are 100,000 / 50,000 / 500 / 100 for the four output counts; warmup and sample counts match the game fixtures. An optional prefix such as `footprint-8192-excluded4` selects one case. A positive second argument, such as `4`, multiplies the capacity hint while retaining the same actual routes. Use the public-planner workload suite alongside this isolated measurement; see [the planner optimization benchmark report](../../docs/v2-solver-optimization-benchmark.zh-CN.md).
