# Wormgate Homeward cycle reproduction

These tools import deterministic recipes from a Wormgate Homeward 1.1.0 runtime export, generate explicit external inventories with physical execution witnesses, and compare V2 and V3 in isolated JVMs. Read the [Chinese results and validation limits](../../../docs/planner-v3-wormgate.zh-CN.md) before interpreting the measurements.

V2 remains the default production planner. These scripts select the ordinary V2 or V3 solver explicitly. They do not start Minecraft, alter a player's save, install a modpack, or exercise machine throughput.

## External inputs

Use Python 3 and JDK 21. Set `JAVA_HOME` and put its `bin` directory on `PATH`. Gradle resolves the checkout's development dependencies when the comparison builds its classpath.

The modpack and full runtime export are external inputs and are excluded from this repository. Obtain the following files from the same loaded modpack runtime. This directory does not include the exporter or infer missing registry data.

| File | Required contents |
| --- | --- |
| `tb-recipe-export.json` | An array of objects with recipe `id` and serialized recipe `data`. |
| `tb-tag-members.json` | `members` maps item tag IDs to item IDs. `errors` must be empty. |
| `tb-registry-tags.json` | `chemical` and `fluid` map tags to members. `errors` must be empty. The validated export also includes `materials` with item, chemical and fluid IDs, `item_remainders`, and `active_recipe_ids` from the runtime RecipeManager. |

The checked-in [measurement JSON](../../../docs/benchmarks/planner-v3-wormgate-20261217.json) records the original source fingerprints. `tb-tag-probe.json` was an extra diagnostic file in that export and is fingerprinted when present, without affecting graph construction.

`convert.py` rejects unsupported recipe types, uncertain quantities, probabilistic outputs, components, unknown effects, unresolved tags and unmodeled per-tick chemical consumption. Inspect `model.json` for exclusions. The resulting model covers accepted material transformations only. Its output order is deterministic and sorted by material key, with no native AE2 primary declaration.

## Reproduce

Run from the Thunderbolt checkout. Replace the export path with the directory containing the external files above. Keep generated outputs under `build/`.

```sh
export JAVA_HOME=/path/to/jdk-21
export PATH="$JAVA_HOME/bin:$PATH"
data=build/wormgate/model
python3 -B scripts/planner-v3/wormgate/convert.py \
  --source /path/to/kubejs/exported --out "$data"
python3 -B scripts/planner-v3/wormgate/witness.py \
  --model "$data/model.json" --out "$data"
python3 -B scripts/planner-v3/wormgate/compare.py \
  --data "$data" --out build/wormgate/comparison
```

The default target is `item:mekanism_extras:infinite_control_circuit`. The witness generator is specific to this target's radiance cycle and chosen seed route. Changing the import target alone does not make that witness generator general-purpose.

The generator creates `stock-N.tsv`, `target-N.tsv` and `witness-N.json` for quantities 1, 1,000, 10,000 and 1,000,000. Inventories use explicit external boundaries and are generated separately for each quantity. No initial cycle state or product is supplied, the seed is manufactured once, and glowstone comes from the mystical-agriculture essence recipe. A repeated block is checked using the minimum availability over every execution prefix, computed from its affine endpoints.

These are synthetic inventories derived from one independent executable witness. They are not exports of player inventories. The witness establishes an execution order within this material model and does not establish optimality or native AE2 acceptance.

The comparison runs A/B/B/A in fresh JVMs, one warmup and three formal requests per JVM, one worker, and a cooperative 15-second request deadline. It records raw JSONL, logs, configs, a local classpath and a compact `summary.json`. Every feasible result must pass physical replay, balance, cost, stock and original-pattern checks. An inconclusive replay fails the comparison.

The `all` mode registers a full physical projection for every output, following the AW model. The `first` mode only registers the first serialized output as primary and retains all byproducts. The sorted export cannot recover a player's encoded primary, so neither mode by itself verifies that save.

For a four-JVM smoke check, choose a fresh output directory.

```sh
python3 -B scripts/planner-v3/wormgate/compare.py \
  --data "$data" --out build/wormgate/smoke \
  --amounts 1 --rounds a1 b1
```

To use different quantities, generate them explicitly before comparison.

```sh
python3 -B scripts/planner-v3/wormgate/witness.py \
  --model "$data/model.json" --out "$data" --amounts 1,33
python3 -B scripts/planner-v3/wormgate/compare.py \
  --data "$data" --out build/wormgate/quantity-33 --amounts 33
```

Keep unrelated CPU-heavy benchmarks separate when comparing time and allocation. The checked-in result includes source, graph and inventory fingerprints and excludes absolute local paths. Timing excludes graph loading and result validation. It cannot be converted into server TPS or game completion time.

## Tool checks

The importer and independent witness checks run without the modpack or Java dependencies.

```sh
python3 -B -m unittest discover \
  -s scripts/planner-v3/wormgate -p test_model.py -v
```

For Java adapter regressions, use the classpath produced by a completed comparison. Include `AwrBigBench.java`, which the adapter tests also exercise.

```sh
classpath=$(cat build/wormgate/smoke/classpath.txt)
classes=build/wormgate/adapter-tests
mkdir -p "$classes"
javac --release 21 -proc:none -cp "$classpath" -d "$classes" \
  scripts/awr-benchmark/AwrBench.java \
  scripts/awr-benchmark/AwrBigBench.java \
  scripts/awr-benchmark/TestAwrBench.java
java -ea -Xmx1g -cp "$classes:$classpath" \
  com.moakiee.thunderbolt.core.crafting.planner.TestAwrBench
```
