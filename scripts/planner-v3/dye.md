# Recoloring cycles and physical replenishment

[Dye.java](Dye.java) checks ordinary V3 requests against a conservation argument. It tests both ways a player might use a shortage preview. Can the original plan run after supplying the indicated items? Can a fresh request discover a plan from that stock?

## Standalone check

Use JDK 21 in the Thunderbolt checkout. FastUtil 8.5.12 is the only external dependency.

```sh
set -eu
fastutil=$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/it.unimi.dsi/fastutil/8.5.12" -name 'fastutil-8.5.12.jar' | head -1)
classes=$(mktemp -d)
javac -J-XX:ActiveProcessorCount=1 --release 21 -proc:none -cp "$fastutil" \
    -sourcepath src/main/java -d "$classes" scripts/planner-v3/Dye.java
main=com.moakiee.thunderbolt.core.crafting.planner.Dye
java -Xmx512m -XX:ActiveProcessorCount=1 -cp "$classes:$fastutil" "$main" quick
java -Xmx512m -XX:ActiveProcessorCount=1 -cp "$classes:$fastutil" "$main"
java -Xmx512m -XX:ActiveProcessorCount=1 -cp "$classes:$fastutil" "$main" mixed
```

Each order requests color 0 directly or a finished product made from one color 0. Each recoloring consumes one item of another color through a tag and one dye of the output color. Styles 0 and 1 accept every other color. Styles 2 and 3 accept the neighbors on a ring. Styles 1 and 3 also allow dyeing a blank directly. Nonzero seeds shuffle tag members. Odd seeds reverse the two recoloring inputs.

For a request of `q` units, every stock profile except `EMPTY` supplies `q` dyes of each color. `DYES` adds nothing else. `COLOR` and `PARTIAL` add `q` and `floor(q/2)` units respectively of color `1 + seed % (colors - 1)`. `BLANK` adds `q` blanks. Each conversion preserves the number of base items. A simple path around the ring always reaches color 0 within the available dyes. Only `COLOR` and `BLANK` with a blank recipe can satisfy the initial request.

The check requires a supported plan, correct feasibility, bounded work matching diagnostics and valid physical withdrawals. The preview must cover the exact base item deficit. For this family the expected preview expands through the dyeing step, so only `EMPTY` needs additional dye, exactly `q` units. This is a regression check on these previews, with no claim of global cost optimality.

The quick and default runs supply the full quantity of each missing tag as one eligible physical member, excluding the requested output. They test the Cartesian product up to 4,096 combinations per order. The optional `mixed` run repeats the initial checks and tests two additional distributions on the 2,016 previews with enough units to use every eligible member of at least one multi-member tag. It divides the quantity as evenly as possible, then tests giving each member one unit and the remainder to the last member. Other tags take their first eligible member.

The original firing counts gain only the selected tag conversions. Replay starts with the reported withdrawals and physical supplies. A separate V3 solve receives the replenished stock and its own plan must replay from its reported withdrawals. Initial successes also have to replay. Replay fires enabled batches in recipe order. A stall or more than one million recipe visits fails the check. A stall alone cannot prove infeasibility.

| Run | Colors | Quantities | Seeds | Orders | Feasible | Missing | Original replays after supply | Fresh replays | Initial execution count |
| --- | --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| `quick` | 2–4 | 1, 7 | 0–2 | 720 | 216 | 504 | 744 | 744 | 4,628 |
| Default | 2–16 | 1, 65,536 | 0–8 | 10,800 | 3,240 | 7,560 | 24,696 | 24,696 | 813,114,168 |
| `mixed` | 2–16 | 1, 65,536 | 0–8 | 10,800 | 3,240 | 7,560 | 4,032 | 4,032 | 813,114,168 |

Work and execution counts include only initial requests. The full run peaked at 214,328 search work units. The totals above describe the tested revision. The check asserts the per-order invariants independently of these totals.

For a negative control, before compact tag previews the first quick case `n2-q1-g0-EMPTY-t0-s0` requested tag 7, whose sole member was the requested color 0. Excluding that member left no valid supply. Other old previews admitted members for which a fresh solve succeeded but the original firing counts stalled. This is why both checks run.

## Four AWR corpora

[ReplenishmentProbe.java](ReplenishmentProbe.java) checks ordinary V3 shortage rows from the [stress runner](../planner-stress/README.md). Use Bash and JDK 21 with the frozen inputs described there. Set `suite` to a prepared suite directory, `reader` to the trusted `awrlib.py`, `corpus` to the four AWR files' directory and `plans` to their matching baseline manifests. The filters select only the real corpora. The two JVM overrides restore the ordinary default work limits.

```bash
set -eu
run=build/v3-members
python3 scripts/planner-stress/run.py --suite "$suite" --awrlib "$reader" \
    --corpus-dir "$corpus" --baseline-plans "$plans" --output "$run" \
    --planner v3 --profile full --jobs 1 --warmup 0 --repeats 1 --time-limit 10 \
    --dataset recipes-atm --dataset recipes-nast --dataset recipes-small --dataset recipes-vanilla \
    --jvm-arg=-Dthunderbolt.maxReachablePlanningWork=65536 \
    --jvm-arg=-Dthunderbolt.maxCraftSearchWork=262144
```

Reuse a completed run with the same settings by setting `run` to its output directory. The following command checks every eligible single-member choice per missing tag. Omit the two `-Dreplenishment` options for the [first and last member check](README.md#replenishment-check).

```bash
set -eu
cpref=$(cat "$run/classpath.txt")
classes=$(mktemp -d)
javac --release 21 -proc:none -cp "$cpref" -d "$classes" scripts/planner-v3/ReplenishmentProbe.java
java -Xmx2g -Xss16m -XX:ActiveProcessorCount=1 \
    -Dreplenishment.allMembers=true -Dreplenishment.maxCombinations=4096 \
    -cp "$classes:$cpref" com.moakiee.thunderbolt.core.crafting.planner.ReplenishmentProbe \
    "$run"/recipes-{atm,nast,small,vanilla}/config.json > "$classes/members.csv"
awk -F, '{split($1,a,"/"); n[a[1]]++}
    $3!="pass" || $4!="ok" {print; bad=1}
    END {for (k in n) print k,n[k]; exit (bad || !NR)}' "$classes/members.csv"
```

Each corpus has eight targets, amounts 1 and 100,000 and three stock profiles (`none`, `leaves`, `random20`). All 48 requests use the additional target policy. The observed counts below use the frozen inputs and a single worker. Every sampled row returned `pass,ok`.

| Corpus | AWR SHA-256 prefix | Feasible | Missing | Direct or first/last rows | Direct or all member rows |
| --- | --- | ---: | ---: | ---: | ---: |
| atm | `162637c8e484` | 40 | 8 | 8 | 8 |
| nast | `8ba03047c532` | 34 | 14 | 14 | 14 |
| small | `b9bfe1992f1e` | 5 | 43 | 66 | 2,462 |
| vanilla | `d9697536cda9` | 20 | 28 | 36 | 140 |
| Total | | 99 | 93 | 124 | 2,624 |

The lowest tag handle varies fastest. The probe excludes the requested output and reports `unavailable` when no member remains. A nonpositive limit or a larger product than the configured cap aborts the run. Discard any partial CSV. For example, limit 224 rejects the 15 × 15 choices in `recipes-small/none/505/1`, and 225 admits them. First and last choices can coincide.

The AWR original replay uses all available stock plus replenishment. Fresh successes use their own reported withdrawals. A `stuck_inconclusive` result leaves execution unresolved. The AWR probe keeps each missing tag together. Only the standalone dye check samples mixtures. Neither probe exhausts all possible mixtures or exercises an in-game AE2 network, CPU or tick scheduling.
