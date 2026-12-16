# V3 assembly component checks

[JointComponentOracle.java](JointComponentOracle.java) compares three planning paths against an independent minimum-cost dynamic program. Each generated order has an executable witness. The program checks actual withdrawals, integer batches and weighted execution cost on the original pattern objects.

## Reproduce

Use JDK 21 and FastUtil 8.5.12 from the Thunderbolt checkout. The commands below use Bash and a populated Gradle cache.

```bash
fastutil=$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/it.unimi.dsi/fastutil/8.5.12" -name 'fastutil-8.5.12.jar' | head -1)
classes=$(mktemp -d)
javac --release 21 -proc:none -cp "$fastutil" -sourcepath src/main/java -d "$classes" scripts/planner-v3/JointComponentOracle.java
main=com.moakiee.thunderbolt.core.crafting.planner.JointComponentOracle
for engine in joint components v3; do
    java -Xmx512m -XX:ActiveProcessorCount=1 -Dcomponent.engine="$engine" -cp "$classes:$fastutil" "$main"
done
```

The default seed is 20261222. The program samples 4,000 regular and 1,200 wide orders per family. Set `-Dcomponent.limit=100` and `-Dcomponent.wide=50` for a shorter run. `-Dcomponent.engine=components` is the default. Both `joint` and `components` receive 131,072 search work units per request. The `v3` path opens a fresh planner session per request with a default shared limit of 262,144. The flag `-Dcomponent.work=N` sets the limit for any engine. A full V3 session also applies the configured planner ceiling. Use `-Dcomponent.parts=N` to choose a fixed number of parts in every family. With `-Dcomponent.partYield=N`, each part recipe makes a random integer from 1 through N units per firing. The default is one unit.

Each run reports six CSV rows. `matched` counts all plans reaching the independent minimum, including the subset with a solver proof in `proved`. `over` denotes a feasible plan with a higher cost and `miss` denotes no plan. The first five deviations print to standard error. Illegal plans, incorrect proofs and budget violations fail the run. Add `-Dcomponent.strict=true` to fail on any miss or higher cost too.

## Reference model

By default, an order for X needs four to six child products P. Each P consumes two intermediate keys A and B local to its part. Competing R and S recipes produce A with a B co-product. A T recipe can also supply B. All parts draw from the same finite R, S and T inventories. The generator supplies random stocks of P, A and B, selects one feasible batch vector per part and adds a small random raw reserve.

* `EQUAL` gives the R and S recipes equal yields and one-unit raw inputs. `BUNDLES` varies the size of the raw inputs. `MIXED` also varies primary and co-product yields independently.
* With the default part counts, regular graphs have 17–31 registrations and may repeat a pattern object. Wide graphs have 32–40 registrations. Additional recipes are either the same object registered again or more expensive one-unit copies of the R route. Unit output leaves no final-batch allowance, so replacing such a copy with R preserves all resource and demand constraints.
* For each part the reference enumerates P firings from the ceiling of its stock deficit divided by its batch yield through the ceiling of its full demand divided by that yield. It may leave stocked P unused. For each count it enumerates both A recipes and charges the minimum required T firings. A recipe used `x > 0` times with yield `q` requires at least `1 + (x - 1) * q` units of primary demand. Their summed minimum must fit, and actual production plus local stock must cover each input.
* The dynamic program stores the cheapest prefix per exact triple of raw withdrawals, discarding triples above available stock. It reconstructs an optimal witness and independently executes it. The same checker replays the planner vector starting with exactly the reported withdrawals. It checks original recipe identities, positive counts, nonnegative stock at every step, final demand and the sum of weighted firing costs. All generated graphs are layered and admit an order from raw recipes through P to X.

## Results

The default run has 15,600 orders per engine. All three engines matched and proved the minimum on every order. Repeating the same settings for seeds 20261222, 37, 7919, 50021, 177721, 736786 and 20261223 gave the following totals. Peak work measures the highest counter on a single order.

| Engine | Orders | Matched | Proved | Higher cost | Missed | Peak work |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Whole-graph integer solver (`joint`) | 109,200 | 109,200 | 109,200 | 0 | 0 | 58,447 |
| Components with joint fallback (`components`) | 109,200 | 109,200 | 109,200 | 0 | 0 | 17,335 |
| Full planner (`v3`) | 109,200 | 109,200 | 109,200 | 0 | 0 | 17,335 |

With `-Dcomponent.partYield=4` on the default seed, both `components` and `v3` matched and proved the minimum on 15,600 further orders each. Both peaked at 9,093 work units.

### Wider assemblies

The default generator fits the ordinary joint model's 24-key, 40-pattern limits. Eight parts expose shared-stock conflicts beyond that model. For example, each part needs three A and two B. One R produces two A and one B, while one S produces one A and one B at a higher cost. Each part prefers to spend two R in isolation. With eight R and eight S in total, all parts must instead use one of each. Exchanging recipes only when their outputs agree cannot resolve this case.

After checking the primary DAG and separating parts, the solver can retry these conflicts together. It caps this model at 64 keys, 80 patterns and 8,192 initial dictionary cells including auxiliary variables. The original graph must replay the result at exactly the solver's cost. A feasible incumbent survives an unsuccessful retry. A cost proof still requires the replayed cost to meet a certified lower bound or a complete integer search.

The retry first merges equivalent one-unit recipes by cost. Larger yields retain separate last-batch allowances. For a part with one root slot, a single producer, no co-product supply and no side output, the minimum number of firings is `f = ceil((demand - stock) / yield)`. The model moves the inputs for those firings to a temporary order and keeps residual demand `demand - f * yield` if positive. This permits an extra part firing when it allows a useful co-product. Before replay, the solver restores the original assembly and component firings and verifies the exact weighted cost.

A tighter reduction applies to a pair of inputs A and B whose recipes consume only raw materials. Each A recipe supplies B as its only co-product and no B recipe has co-products. For a positive B deficit `d`, the solver bounds how much A any mix could make while generating at most `d - 1` B. For yields `aᵢ` and `bᵢ`, two valid upper bounds are `floor((d-1) * max(aᵢ/bᵢ))` and `max(aᵢ) * floor((d-1) / min(bᵢ))`. If the required new A exceeds either bound, the model can omit the B demand. Stocked A earns no B. Even if only gross A exceeds the bound, a batch removed because it exceeds the smaller primary allowance still leaves at least gross A, so the model can remove optional P firings while retaining B demand.

For the default seed, set `-Dcomponent.parts=8 -Dcomponent.limit=1000 -Dcomponent.wide=250`. For 12, 14 or 16 parts, set the corresponding part count and use `-Dcomponent.limit=500 -Dcomponent.wide=100`.

| Parts | Engine | Orders | Matched | Proved | Higher cost | Missed | Peak work |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 8 | `components` | 3,750 | 3,750 | 3,750 | 0 | 0 | 14,682 |
| 8 | `v3` | 3,750 | 3,750 | 3,750 | 0 | 0 | 14,682 |
| 12 | `components` | 1,800 | 1,800 | 1,800 | 0 | 0 | 48,023 |
| 12 | `v3` | 1,800 | 1,800 | 1,800 | 0 | 0 | 48,023 |
| 14 | `components` | 1,800 | 1,800 | 1,800 | 0 | 0 | 66,523 |
| 14 | `v3` | 1,800 | 1,800 | 1,800 | 0 | 0 | 66,523 |
| 16 | `components` | 1,800 | 1,800 | 1,798 | 0 | 0 | 71,483 |
| 16 | `v3` | 1,800 | 1,800 | 1,798 | 0 | 0 | 78,869 |

Before the wider retry, the same eight-part sweep missed 318 orders in `components` and 225 in `v3`. Before reducing equivalent one-unit routes, fixed firings and covered co-products, the 14- and 16-part component runs missed 1 and 53 orders and returned 8 and 14 higher-cost plans, respectively. Larger assemblies can still exceed the model or search limits. Two 16-part plans reached the independent minimum without an optimality proof from the solver.

### Restricted budgets

Set `-Dcomponent.work=4096 -Dcomponent.limit=2000 -Dcomponent.wide=500` or `-Dcomponent.work=512 -Dcomponent.limit=500 -Dcomponent.wide=200` with the default seed and part counts. The direct components entry receives the entire specified budget. Full V3 shares its budget across several planning stages. At 512 units, the components stage declines the request before spending any work.

| Limit | Engine | Orders | Matched | Proved | Higher cost | Missed | Peak work |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 4,096 | `components` | 7,500 | 7,491 | 7,488 | 4 | 5 | 4,090 |
| 4,096 | `v3` | 7,500 | 7,303 | 7,256 | 83 | 114 | 4,095 |
| 512 | `components` | 2,100 | 0 | 0 | 0 | 2,100 | 0 |
| 512 | `v3` | 2,100 | 447 | 0 | 1,373 | 280 | 512 |

On the 4,096-unit sweep, the reductions cut component misses from 545 to 5 and higher-cost plans from 33 to 4. For full V3, misses fell from 921 to 114 and higher-cost plans from 2,134 to 83. All of these requests have witnesses. A miss means the engine returned no feasible plan in that run. No miss was reported as proven infeasible. [V3JointComponentsTest](../../src/test/java/com/moakiee/thunderbolt/core/crafting/planner/V3JointComponentsTest.java) also checks cross-part co-products, residual reassignment, saturated quantities, overflowing cost penalties and 240 parts with a trillion assembly batches. These synthetic checks exclude game ticks, AE2 conversion and host-specific execution.

## Replenishment for joint outputs

For a mandatory assembly, V3 can prove a shortage when the combined inventory of a part and its raw material falls below demand and each unit produced consumes at least one unit of that raw. The check counts primary and secondary outputs and rules out alternative sources of the raw material or target. The deficit bounds replenishment of that raw alone. The extra probe accepts a smaller preview only after the exact-cover solver verifies a firing vector against the proposed stock and the withdrawals match. Failure leaves the usual refinement available. Partial orders skip this probe.

Use Bash with JDK 21 and the trusted reader from the [stress setup](../planner-stress/README.md). The default generator covers S1–S3 and seeds 20261106 and 20261107. Use new output directories for each build.

```bash
out=$(mktemp -d)
args=(--planner v3 --profile full --synthetic-only --awrlib build/planner-stress-reader/awrlib.py)
python3 scripts/planner-stress/generate.py --output "$out/cover" --families exact-cover
python3 scripts/planner-stress/run.py "${args[@]}" --suite "$out/cover" --output "$out/joint" --warmup 2 --repeats 5
```

Run the [replenishment check](README.md#replenishment-check) with `run="$out/joint"`. Across 18 requests repeated five times, all 60 feasible samples retained their cost, withdrawals and firing vectors. All 30 resource cuts needed one more raw unit and returned `direct,pass,ok` after replenishment. Before the extra probe the S2 previews requested 10 or 11 units and S3 requested 24. The corresponding firing costs fell from 22 or 23 to 13 on S2 and from 48 to 25 on S3. The [component tests](../../src/test/java/com/moakiee/thunderbolt/core/crafting/planner/V3JointComponentsTest.java) also exercise a split pair where the lower bound alone cannot cover the order.

### Single-output control

```bash
python3 scripts/planner-stress/generate.py --output "$out/single" --families batch-frontier layered tag-contention
python3 scripts/planner-stress/run.py "${args[@]}" --suite "$out/single" --output "$out/control" --warmup 1 --repeats 1
```

With and without the replenishment probe, 36 requests succeeded with physical replay and 18 reported shortages. All 54 matched on cost, withdrawals, missing items, gross demand, firing vectors and search work.
