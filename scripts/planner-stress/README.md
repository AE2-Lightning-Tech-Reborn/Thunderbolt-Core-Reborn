# Planner stress & player-scenario workloads

This suite validates and benchmarks Thunderbolt against player-realistic crafting scenarios (`player_scenarios.py`), four real modpack corpora (`vanilla`, `small`, `nast`, `atm`), six structural stress families (`generate.py`), and the S1–S4 industrial modpack simulation (`modpack.py`), plus unified core/game micro-benchmarks (`run_micro.py`).

## Comparing ordinary planners

After preparing [the frozen inputs](../../docs/planner-complex-workloads.zh-CN.md), run the same profile twice with separate output directories. This example uses Bash and JDK 21 via `JAVA_HOME`.

```sh
args=(--suite build/planner-player-scenarios build/planner-stress-suite build/planner-modpack-universal build/planner-modpack-s4-inputs
      --awrlib build/planner-stress-reader/awrlib.py --corpus-dir recipes
      --baseline-plans build/planner-stress-baseline-plans --profile optimization)
python3 scripts/planner-stress/run.py "${args[@]}" --planner v2 --output build/check-v2
python3 scripts/planner-stress/run.py "${args[@]}" --planner v3 --output build/check-v3 --compare build/check-v2/summary.json
```

`--planner` selects the ordinary solver and defaults to `v2` for comparison. Standalone big-order templates and `run_micro.py` default to TB v3. To use TB v2 for those paths, pass `--jvm-arg=-Dthunderbolt.experimentalPlannerV3=false` to `run.py` or set `JAVA_TOOL_OPTIONS=-Dthunderbolt.experimentalPlannerV3=false` for the microbenchmark process. The V3 summary reports `v3_paths` and `v3_statuses` over measured ordinary samples only. `NO_RESULT` indicates a timeout or error before a path was returned. Raw ordinary rows are in `*.tb-v2.jsonl` or `*.tb-v3.jsonl`. Big orders still use `BigCraftingPlanner` and `*.tb-v2-big.jsonl`. Cross-planner acceptance checks big-order correctness separately and excludes their timings from the performance gates.

Inspect `comparison.json` for `behavior-change` even when feasibility and cost match. The ordinary result fingerprints cover stock draws, missing materials, gross demand, physical firings, budgets and replay. All input, runner and setting checks still apply. Frozen sparse selections require the matching AWR hashes. Use `--profile full` with matching manifests to evaluate another AWR corpus.

## Profiles (v2 tiered manifests)

- `--profile smoke`: 14 ordinary + 1 big request (0 warmup / 1 repeat). Covers all four player scenarios, three real corpora, all six S1 structural families, S1 industrial, and one super-`long` DAG order. Add `--single-jvm` for fast local checks (never for formal timing).
- `--profile player`: 30 ordinary + 5 big requests (1 warmup / 3 repeats). Focuses purely on player-realistic scenarios (`player-*`) and real corpora (`vanilla / small / nast / atm`) with diverse exact `BigInteger` orders.
- `--profile optimization` (default): 24 ordinary + 3 big requests (1 warmup / 3 repeats). Frozen **P0 / P1 / P2** tiered core set for routine A/B/B/A comparisons.
- `--profile extended`: 78 ordinary + 6 big requests (1 warmup / 3 repeats). Full pressure confirmation across player scenarios, real corpora, S3 structural families, and industrial S1/S3/S4.
- `--profile full`: 582 ordinary + 6 big requests (0 warmup / 1 repeat). Full correctness and independent physical replay verification; use `--jobs 4` for parallel screening and `--jobs 1` for formal timing.

Use `--dataset NAME` / `--exclude-dataset NAME` to filter within any profile, and `--list` to validate selection counts before building or running Java.

## Tiered acceptance comparison

Passing `--compare <baseline/summary.json>` writes `comparison.json`, `comparison.md`, and `acceptance.json` with automatic **P0 / P1 / P2** gate verdicts (`PASS`, `REVIEW`, `FAIL`):

- **Correctness red line (all tiers)**: zero `invalid`, `false-positive`, `error`, `replay-inconclusive`, or `replay-failed`; no drop in `solved` count, no new `timeout`, no execution cost regression.
- **P0 (core player scenarios)**: requires measurable net gain and zero regression beyond noise (`+3%` / `0.25 ms` time, `+2%` / `16 KiB` allocation).
- **P1 (complex modpack & mid-scale stress)**: zero regression beyond noise (`+3%` item / `+2%` total time, `+2%` item / `+1.5%` total allocation).
- **P2 (secondary extreme adversarial & S4 guardrails)**: bounded minor slack allowed (`+8%` item / `+5%` total time, `+5%` item / `+3%` total allocation) with zero correctness regression.

## Micro-benchmark runner

Use `run_micro.py --suite all --java-home <JDK21> --output <dir> [--compare <prior/micro-summary.json>]` to run `CommonOrdersBench` and `GamePlanConversionBench` in independent JVMs and evaluate P0/P1 latency and allocation gates. Comparisons write `comparison.json`, `comparison.md`, and `acceptance.json`, as well as the existing `micro-comparison.json` / `.md` names.

On Windows, set `$env:PYTHONUTF8='1'` before invoking the runners so redirected reports can print units such as `µs`.

See [docs/planner-complex-workloads.zh-CN.md](../../docs/planner-complex-workloads.zh-CN.md), [docs/tbv2-optimization-roadmap-and-acceptance.zh-CN.md](../../docs/tbv2-optimization-roadmap-and-acceptance.zh-CN.md), and [docs/tbv2-optimization-final-summary.zh-CN.md](../../docs/tbv2-optimization-final-summary.zh-CN.md).
