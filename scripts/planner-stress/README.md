# Planner stress workloads

Start a local change with `--profile smoke`. It runs ten requests once across three real corpora, all six S1 structural families and the S1 industrial graph. Use `--dataset NAME` to select a dataset within any profile, or `--exclude-dataset NAME` to exclude one (for example, excluding `industrial-pack-s4-seed20261108` during extended iteration). Repeat either option in manifest order. Each dataset uses its own JVM and the usual inventory, cost and physical replay checks. For fast development smoke loops, `--single-jvm` runs selected datasets sequentially in one JVM (recorded in configuration and flagged by `--compare` as unsuitable for formal separate-JVM timing).

Use `--profile smoke --jobs 4` to run up to four small datasets concurrently. Other profiles apply `--jobs` within each graph JVM, sharing its immutable recipes across independent requests. Output order and per-request deadlines are preserved. Parallel runs record their worker count and flag timing as unsuitable for performance comparisons. Recheck quality changes and measure latency with the default `--jobs 1`.

For planner optimization, `run.py` defaults to the frozen **12-request `optimization` profile**, with one warmup and three measured passes. It includes ATM, NAST, all six structural families and three S3 industrial requests. `--profile extended` retains the original 52-request pressure comparison, including S4 million-item orders and all four real corpora. `--profile full` checks every request once with zero warmups; use `--warmup 1 --repeats 3` for full performance measurement. `--list` validates the selection and prints counts.

Generate deterministic AWR v3 graphs with executable witnesses, resource-cut certificates, and exact batch-cost oracles (`generate.py`), plus shared industrial modpack corpora (`modpack.py`, up to S4 with 970,856 recipes and million-item orders). Run them together with vanilla, small, NAST, and ATM through the existing public-planner AWR harness.

Use `performance.py --results <completed-run>` to inspect scale growth, latency, allocation, slow queries, and phase counters. Its reports are written under `<completed-run>/performance/`.

The stress runner writes performance reports automatically, plus `comparison.md` / `.json` when `--compare` is supplied. Comparison rows flag result/cost/budget changes, unstable samples, timeouts and insufficient timing samples for review. Validated normalized graphs are reused from `build/planner-stress-cache/`; each run builds the current planner and starts fresh dataset JVMs. S4 automatically uses a 6 GiB heap and an 8000000 graph-work budget. Core and extended profiles omit growth ratios because their scales select different requests.

See [the unified workload design, industrial modpack spec, commands, and validation guide](../../docs/planner-complex-workloads.zh-CN.md).
