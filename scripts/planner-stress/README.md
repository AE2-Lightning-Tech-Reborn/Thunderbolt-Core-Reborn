# Planner stress & player-scenario workloads

This suite validates and benchmarks Thunderbolt against player-realistic crafting scenarios (`player_scenarios.py`), six real corpora (`vanilla`, `small`, `nast`, `atm`, `wormgate`, `gto-expert`), six structural stress families (`generate.py`), and the S1–S4 industrial modpack simulation (`modpack.py`), plus unified core/game micro-benchmarks (`run_micro.py`).

## Comparing ordinary planners

After preparing [the frozen inputs](../../docs/planner-complex-workloads.zh-CN.md), run the same profile twice with separate output directories. This example uses Bash and JDK 25 via `JAVA_HOME`.

```sh
args=(--suite build/planner-player-scenarios build/planner-stress-suite build/planner-modpack-universal build/planner-modpack-s4-inputs
      --awrlib build/planner-stress-reader/awrlib.py --corpus-dir recipes
      --baseline-plans build/planner-stress-baseline-plans --profile optimization)
python3 scripts/planner-stress/run.py "${args[@]}" --planner v2 --output build/check-v2
python3 scripts/planner-stress/run.py "${args[@]}" --planner v3 --output build/check-v3 --compare build/check-v2/summary.json
```

`--planner` selects the ordinary solver and defaults to `v2` for comparison. Standalone big-order templates and `run_micro.py` default to TB v3. To use TB v2 for those paths, pass `--jvm-arg=-Dthunderbolt.experimentalPlannerV3=false` to `run.py` or set `JAVA_TOOL_OPTIONS=-Dthunderbolt.experimentalPlannerV3=false` for the microbenchmark process. The V3 summary reports `v3_paths` and `v3_statuses` over measured ordinary samples only. `NO_RESULT` indicates a timeout or error before a path was returned. Raw ordinary rows are in `*.tb-v2.jsonl` or `*.tb-v3.jsonl`. Big orders still use `BigCraftingPlanner` and `*.tb-v2-big.jsonl`. Cross-planner acceptance checks big-order correctness separately and excludes their timings from the performance gates.

Inspect `comparison.json` for `behavior-change` even when feasibility and cost match. The ordinary result fingerprints cover stock draws, missing materials, gross demand, physical firings, budgets and replay. All input, runner and setting checks still apply. Frozen sparse selections require the matching AWR hashes. Use `--profile matrix` with matching plans to evaluate another version of a corpus.

## Profiles (v2 tiered manifests)

| Profile | Ordinary + big | Warmup / repeats | Coverage |
| --- | --- | --- | --- |
| `smoke` | 16 + 1 | 0 / 1 | Quick checks across player, real and synthetic graphs |
| `player` | 38 + 5 | 1 / 3 | Player scenarios and six real corpora |
| `optimization` (default) | 29 + 3 | 1 / 3 | Tiered core for routine A/B/B/A comparisons |
| `extended` | 96 + 6 | 1 / 3 | Includes the player and optimization selections for offline projection |
| `industrial-real` | 20 | 1 / 3 | Separate GTO Expert panel with 16 industrial targets and four paired inventory checks |
| `full` | 578 + 6 | 0 / 1 | Routine checks with curated real orders and distinct cold-start witnesses |
| `matrix` | 678 + 6 | 0 / 1 | Original sampled target and stock combinations, including all industrial cold starts |

`full-real-v2.json` selects 24 Vanilla, 16 Small and 36 GTO orders. Small includes eight extra processing orders resolved through `recipes-small.names.tsv`. To cover both panels, run `matrix` and then `full --dataset recipes-small` in separate output directories. The other three corpora keep 48 orders each. Synthetic industrial orders skip a cold start only when its witness matches the frontier witness for that target and amount.

Regenerate legacy player inputs with `player_scenarios.py --output <new-directory>` and point `--suite` at that directory. Each tech-tree shortage order has its own stock, with batch remainders supplied as intermediate items. Adding one ore restores feasibility.

The GTO panel reads `recipes-gto-expert.names.tsv` alongside the AWR graph, reuses the baseline inventories and writes its own target file in the run directory. Pass `--exclude-dataset recipes-gto-expert` to run the standard profiles with an older five-corpus checkout. Regenerate comparison baselines after a selection change.

Use `--dataset NAME` / `--exclude-dataset NAME` to filter within any profile, and `--list` to validate selection counts before building or running Java.

## Tiered acceptance comparison

Passing `--compare <baseline/summary.json>` writes `comparison.json`, `comparison.md`, and `acceptance.json` with automatic **P0 / P1 / P2** gate verdicts (`PASS`, `REVIEW`, `FAIL`):

- **Correctness red line (all tiers)**: zero `invalid`, `false-positive`, `error`, `replay-inconclusive`, or `replay-failed`; no drop in `solved` count, no new `timeout`, no execution cost regression.
- **P0 (core player scenarios)**: requires measurable net gain and zero regression beyond noise (`+3%` / `0.25 ms` time, `+2%` / `16 KiB` allocation).
- **P1 (complex modpack & mid-scale stress)**: zero regression beyond noise (`+3%` item / `+2%` total time, `+2%` item / `+1.5%` total allocation).
- **P2 (secondary extreme adversarial & S4 guardrails)**: bounded minor slack allowed (`+8%` item / `+5%` total time, `+5%` item / `+3%` total allocation) with zero correctness regression.

## Micro-benchmark runner

Use `run_micro.py --suite all --java-home <JDK25> --output <dir> [--compare <prior/micro-summary.json>]` to run `CommonOrdersBench` and `GamePlanConversionBench` in independent JVMs and evaluate P0/P1 latency and allocation gates. Comparisons write `comparison.json`, `comparison.md`, and `acceptance.json`, as well as the existing `micro-comparison.json` / `.md` names.

On Windows, set `$env:PYTHONUTF8='1'` before invoking the runners so redirected reports can print units such as `µs`.

See [docs/planner-complex-workloads.zh-CN.md](../../docs/planner-complex-workloads.zh-CN.md), [docs/tbv2-optimization-roadmap-and-acceptance.zh-CN.md](../../docs/tbv2-optimization-roadmap-and-acceptance.zh-CN.md), and [docs/tbv2-optimization-final-summary.zh-CN.md](../../docs/tbv2-optimization-final-summary.zh-CN.md).
