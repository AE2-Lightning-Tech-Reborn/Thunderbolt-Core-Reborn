# Independent quantity checks for V3

[QuantityOracle.java](QuantityOracle.java) generates layered `CraftGraph<Integer>` orders, runs both ordinary and `CRAFT_LESS` probes and replays every successful plan. [verify_quantities.py](verify_quantities.py) solves the exported graphs using integer arithmetic in Z3. The objective is the largest attainable quantity up to the requested amount. Multiple witnesses with different execution costs can attain that quantity.

## Reproduce

From a Thunderbolt checkout use Bash, JDK 21, FastUtil 8.5.12 from the Gradle cache and Python 3.10+ with Z3 bindings. The recorded run used Z3 4.15.4. An isolated Python environment can use `python3 -m pip install z3-solver==4.15.4.0`.

```bash
set -e
src=scripts/planner-v3
out=$(mktemp -d)
fastutil=$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/it.unimi.dsi/fastutil/8.5.12" -name 'fastutil-8.5.12.jar' | head -1)
javac -J-XX:ActiveProcessorCount=1 --release 21 -proc:none -cp "$fastutil" \
    -sourcepath src/main/java -d "$out" "$src/QuantityOracle.java"
main=com.moakiee.thunderbolt.core.crafting.planner.QuantityOracle
probe=(java -Xmx512m -XX:ActiveProcessorCount=1 -cp "$out:$fastutil")
"${probe[@]}" "$main" emit 0 304 > "$out/graphs.g"
"${probe[@]}" "$main" emit 1007 1024 >> "$out/graphs.g"
python3 -B "$src/verify_quantities.py" solve "$out/graphs.g" --strict > "$out/bounds.tsv"
"${probe[@]}" "$main" check "$out/bounds.tsv" > "$out/orders.tsv"
python3 -B "$src/verify_quantities.py" report "$out/graphs.g" "$out/bounds.tsv" "$out/orders.tsv"
```

The two ranges use sample IDs 0–303 and 1007–2030 in each family, giving 1,216 and 4,096 orders. The combined graph file with LF endings has SHA-256 `de2ba2f914dc1a1911703c5307a65d1573275c37edad24fc589cad3aee3111a7`. Each order uses `new Random(0x3ad1191L + family * 100007L + sample * 997L)`. Reuse `bounds.tsv` after planner-only changes. Recompile the Java probe before retesting. For a smaller first run use just `emit 0 8`.

To inspect individual orders using the same bounds and compiled classes, keep the previous shell open and run

```bash
"${probe[@]}" -Dquantity.filter='5,1649|6,1624|7,1196' "$main" check "$out/bounds.tsv" > "$out/focus.tsv"
python3 -B "$src/verify_quantities.py" report "$out/graphs.g" "$out/bounds.tsv" "$out/focus.tsv" --subset
```

## Graphs and independent bounds

* Families 4 and 7 have 4–8 levels with 2–5 competing recipes per level. A recipe consumes the next item and a shared raw material. There are 4–8 raw materials and some intermediate stock. Family 7 always requests 65,536 units. Families 4–6 draw a power of two from 128 through 4,096.
* Family 5 assembles A, B and C. Each batch of A also produces B. Separate recipes supply C and sometimes B, competing for the same raw stock. Initial B stock varies.
* Family 6 combines 4–8 overlapping tag inputs and a fixed physical slot. A tag unit consumes a whole bundle of one or two items of a single member from a pool of 10–27 materials. Zero-cost bindings consume real stock.

Each `G` row includes the family, sample, request, stock and original ordered recipes. An entry `k*q=c:inputs/sides` gives primary key, yield, execution cost, consumed slots and co-products. The target is key zero with zero initial stock. Every output key is lower than every input key of its recipe. A producer-first replay is possible on these generated layers, including the co-products consumed by the final assembly.

The model uses one nonnegative integer per recipe and a target amount bounded by the request. Supply from initial stock, primary outputs and co-products must cover all slot consumption and the target. In family 5 each route used `n > 0` times with yield `q` needs at least `1 + (n - 1) * q` units of primary demand. The sum of those minima must fit the gross demand for that primary. This prevents gratuitous batches solely to harvest co-products. Family 6 requires the number of bindings to equal tag demand.

For the side-free chains in families 4 and 7 the optimizer can use the simpler balance inequalities. Starting at the target and moving towards raw inputs, reduce each route to the batches still needed after stock and previous routes. This preserves supply, can only decrease upstream consumption and leaves at most one partially needed final batch per key. The resulting vector must replay with the same demand and primary constraints as any other witness.

A bound is certified only if the optimizer's lower and upper bounds agree with its model and the integer vector executes successfully. Below the request, a separate satisfiability query must reject **all** larger amounts. This avoids assuming monotonicity for co-products. `bounds.tsv` contains family, sample, ceiling, SHA-256 of the original graph row and the firing vector. An undecided query produces `?` and no vector. Use `--timeout 120000` to raise the per-query limit from 30,000 ms. `solve --strict` exits unsuccessfully if any bound remains unknown.

## Planner checks

For each order the control session probes the full request and then the descending bits of smaller quantities. Only a successful probe sets a bit. A separate session calls `preparePartial(requested)` before the same walk. If `certifiedAmountBelow(requested)` returns a larger witness, the same session must reproduce it with zero additional search work. Two fresh ordinary sessions separately request the certified ceiling and the final selected quantity when positive.

Every successful plan must use the original recipe objects and fit its reported withdrawals. The checker executes integer firings from suppliers to consumers and verifies gross demand, primary allowances, final stock and weighted cost. Each session has one shared search limit across all its probes. Every probe's work must match the diagnostics. The default limit is 262,144. Trace entries such as `127+REUSED:0` record amount, status, path and work. A plus denotes a replayed witness, a minus a proof of infeasibility and a question mark an unresolved search. Negative claims outside the certified upper exclusion are checked directly at the claimed quantity.

The report reconstructs both walks from their traces. `full` counts requests whose certified ceiling is the full amount. `control`, `walk` and `final` count orders reaching the ceiling before preparation, after preparation and after selection. `short` counts missed ceilings and `gap` sums missing units. `movedUp` counts improvements over the prepared walk. `gained` and `regressed` compare selection with the control. `freshLost` and `sameLost` count fresh ordinary failures at the ceiling and selected amount. `report --strict` rejects these losses, lower quantities, regressions, unknown bounds and unverified negative proofs. Malformed data, false proofs and budget violations fail even without strict mode.

## Results

| Family | Orders | Full feasible | Control at maximum | Prepared walk at maximum | Final at maximum | Fresh losses |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 4 | 1,328 | 1,022 | 1,275 | 1,312 | 1,328 | 0 |
| 5 | 1,328 | 909 | 1,316 | 1,317 | 1,328 | 1 |
| 6 | 1,328 | 2 | 1,125 | 1,265 | 1,328 | 1 |
| 7 | 1,328 | 975 | 1,172 | 1,291 | 1,328 | 1 |
| Total | 5,312 | 2,908 | 4,888 | 5,185 | 5,312 | 3 |

Across 71,489 probes the checker replayed 39,229 successful plans. Peak partial-session work was 262,144. All bounds and negative proofs were verified. Selecting the larger cached witness recovered 127 maxima after the prepared walk. The three focused samples above still failed in a fresh ordinary session at the same quantity. Family 5 sample 1649 needed 256, family 6 sample 1624 needed 1,557 and family 7 sample 1196 needed 65,536. Each returned an unresolved status, so this snapshot fails `report --strict`.

These are standalone graph results. The patterns use the same general families as the adapter stress tests, with their own key ordering and explicit tag bindings. Their sample IDs do not imply identical adapter graph rows. The checks exclude AE2 graph conversion, host and CPU acceptance, simulation fallbacks, execution in a live network and deadlines that can stop optional work.
