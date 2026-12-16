# AE2 service probe for the V3 quantity search

From the Thunderbolt checkout, set `JAVA_HOME` to JDK 21 and run with Python 3.9+ on macOS or Linux.

```sh
python3 -B scripts/planner-v3/neo-probe/run.py
```

The runner uses the installed Gradle 8.14 wrapper distribution or an explicit `--gradle /path/to/gradle`.
It runs offline and expects a warm Gradle cache under `GRADLE_USER_HOME` or `~/.gradle`. Required inputs include
the ordinary TB build dependencies, NeoForge 21.1.219 userdev, Minecraft 1.21.1 asset index 17 in NeoForm Runtime,
AE2 19.2.17 (Curse file 7027323) and GuideME 21.1.15. The probe uses the matching userdev run metadata.
No game files or cached binaries belong in this directory.

Every invocation creates a fresh directory under `build/planner-v3-neoforge` or `--work-dir DIR`.
It copies the TB build scripts and main sources, builds the mod there, then launches two separate NeoForge
`forgedatadev` JVMs with `thunderbolt.experimentalPlannerV3=false` and `true`.
The output includes `inputs.sha256`, `jar.log`, `matrix-false.log`, `matrix-true.log` and the exported woven AE2 class.
To inspect the results again, use the printed run directory.

```sh
python3 -B scripts/planner-v3/neo-probe/verify.py build/planner-v3-neoforge/run-XXXXXXXX
```

## What the probe covers

- Real FML, Mixin, AE2 keys and processing pattern encoding, provider installation and removal, TB grid policy,
  `CraftingService.beginCraftingCalculation`, the AE2 worker pool and the selected engine reported to the confirmation UI.
- Each JVM compares the vanilla route and the private `thunderbolt:v2` route. The latter retains its public identifier
  when V3 is enabled. The matrix requires each requested route. The CPU suite also exercises an explicit
  fallback with no spare bucket.
- Data runs skip common setup, so the probe registers the production engine at its normal priority and visibility.
  The grid, storage and node are in memory. The level uses the data run's registries and rejects world access.
  A helper grants time to the registered AE2 job with `simulateFor` in place of server ticks. This uses the
  version-specific private `TickHandler.craftingJobs` queue.
- AE2's vanilla route runs with the TB Mixins installed. The matrix stops at calculation. The separate CPU
  fixtures below submit and dispatch jobs in the same data run. Neither suite starts a server or loads a save.

## CPU execution

[CpuProbe.java](CpuProbe.java) runs six jobs per JVM before the calculation matrix. Each uses a fresh
AE2 `CraftingCPUCluster` with a single 1K storage core, AE2 `CraftingCpuLogic` and the service's mounted
`CraftingServiceStorage`. AE2 discovers the CPU and selects it automatically for submission. The probe checks
the original pattern identities, materials actually withdrawn and dispatched, returned containers, delivery to
the real crafting link, one completion or cancellation callback, final network stock and an empty CPU.
The 50 existing targets remain untouched. Each accepted job also rejects a duplicate submission to the busy CPU.

| Recipe | Route | V3 off | V3 on |
| --- | --- | --- | --- |
| Linear, stock 4, request 8 | Vanilla and TB | Deliver 4 | Deliver 4 |
| Joint 4/3, stock 2, request 8 | Vanilla | Deliver 3, keep 1 R and 1 A | Same |
| Joint 4/3, stock 2, request 8 | TB | Deliver 3, keep 1 R and 1 A | Deliver 6, keep 2 A |
| Filled bucket preferred in slot 1 | TB | Deliver 1 | Deliver 1 |
| Plain item preferred in both slots | TB | Block after one push, cancel at 64 ticks | Deliver 1, keep 1 plain item |

The linear fixtures also remove one raw after planning. AE2 must reject the stale plan and restore the
withdrawal before retry. The joint fixtures check that a full-order simulation missing two C cannot start.

For the slot fixtures a synthetic pattern accepts a plain item or water bucket in each slot and produces A.
Only a water bucket in slot 1 returns an empty bucket. The machine returns a bucket only if the actual
dispatched first slot held one. Assembly needs A and that empty bucket. The preferred-bucket control has
one of each input. The plain-first fixture has one plain item and two water buckets. With V3 disabled
the CPU consumes the plain item first and leaves A stranded. Cancellation returns A to the network.
With V3 enabled the plan withdraws both water buckets, so the CPU obtains the container and finishes.
Before this successful submission, the V3 test temporarily removes the spare bucket. It checks that
the engine declines, vanilla reports one missing empty bucket, and the CPU refuses the simulated plan
without withdrawing either input.

The core substitutes node and cluster lookup and suppresses persistence. It uses AE2 19.2.17's internal
cluster assembly methods. The provider simulates a processing machine and offers its outputs to the
mounted storage in simulation and modulation modes after each service tick. The grid, power supply and
network inventory are in memory. The probe advances and restores the private AE2 tick counter.
Tick counts bound progress in this fixture and do not measure server latency. This exercises ordinary
provider dispatch. LT CPUs, batch providers, world interaction and save recovery are outside this run.

## Optional CPU slot matrix

Add `--slots` to both commands to include [SlotOrder.java](SlotOrder.java). It works with either
quantity matrix. The two JVMs run 800 additional calculations, covering 200 orders on both the native
and TB routes. Each successful order is submitted through the same real AE2 CPU. A simulated order
must be rejected without a withdrawal. After 512 manual ticks any pending job is recorded as blocked,
then cancelled. Only completed jobs count towards the quantity result. The verifier also checks any
partial deliveries and container returns from blocked jobs, plus inventory conservation after cancellation.

Slot labels name each choice in priority order. `P` is one plain item, `P2` requires two plain items,
`F` is one water bucket and `D` requires two water buckets. A final `B` means slot one must return an
empty bucket to make the final assembly possible. For example, `PF-PD_33p33f_33` requests 33 copies from
33 plain items and 33 filled buckets. The first slot accepts P or F and the second accepts P or D.
The fixture tests requests for 1, 2, 32, 33 and 50 copies. One group deliberately exhausts its bucket
supply on the last copy, including the 32-to-33 transition.

The independent Python verifier enumerates every bounded initial withdrawal which could improve the
answer. It applies the declared slot order to each copy and checks the largest executable quantity.
For every submitted plan it also replays the actual withdrawal to compare producer, return and delivery
counts against CPU observations. This bound applies to native AE2 extraction for these finite fixtures.
A host which reserves a strict slot before resolving flexible inputs can have a different maximum.
[FastPlannerNativeQuantityTest](../../../src/test/java/com/moakiee/thunderbolt/core/crafting/planner/FastPlannerNativeQuantityTest.java)
covers fourteen representative orders without a NeoForge launch.

| Route | Completed | Simulated | Blocked | Maximum without a stall | Items in completed jobs |
| --- | ---: | ---: | ---: | ---: | ---: |
| AE2 | 147 | 49 | 4 | 175 | 3,215 |
| TB V2 | 91 | 4 | 105 | 95 | 2,012 |
| TB V3 | 169 | 31 | 0 | 200 | 3,803 |

All 91 V2 completions remain executable. Of 105 V2 stalls, 78 become completed jobs and 27 become
shortage simulations. No V3 completion in this matrix holds surplus raw inputs. The 31 simulations have
zero executable output under native slot ordering. This suite deliberately concentrates overlapping
inputs and is unsuitable for estimating the frequency of stalled player orders.

For example, with 33 P and 33 F, `PF-P` consumes two P per native firing and can finish 16 copies.
With the same stock, `PF-PD` consumes 33 P and 32 F to finish 27 copies. With 33 P and 66 F,
`PD-PF` consumes 33 P and 49 F to finish all 33. The `PF-PF_2p64f_33B` fixture can obtain
32 required containers by withdrawing only the 64 water buckets.

## Optional shared inputs across patterns

Add `--shared` to both commands for [SharedOrder.java](SharedOrder.java). The first group has 204 orders per route.
Each order requests `n` targets, with `n` filled buckets F and `n`, `n + 1` or `2n` plain items P.
The matrix uses `n` of 1, 2, 3, 4, 10 and 33, eliminating duplicate inventories when `n = 1`.
Here F is an ordinary consumable. None of these synthetic patterns returns a container.

| Shape | Patterns with plain first | Guaranteed quantity |
| --- | --- | --- |
| CHAIN | `[P,F] → A`, `A + P → T` | min(n, floor(P/2)) |
| FORK | `[P,F] → A`, `P → C`, `A + C → T` | min(n, floor(P/2)) |
| REVERSE | `P → A`, `A + [P,F] → T` | min(n, ceil(P/2)) |

The quantity must be executable with either priority between the two tasks competing for P.
In CHAIN and FORK all flexible draws may happen first. If any draw has to switch to F, it has
already exhausted P and the strict task cannot finish. In REVERSE the flexible draw requires a new
A per copy. With `2q − 1` plain items and one F, the final P can supply the last A, leaving F for
the last flexible draw. With fewer P, alternating strict and flexible draws can exhaust P too soon.
Reversing the flexible slot to `[F,P]` allows all `n` in all three shapes.

AE2 19.2.17 uses a HashMap for the executing tasks. The fixture assigns distinct hash buckets to
the original pattern objects to exercise both task priorities on JDK 21. It leaves the CPU logic intact.
The provider logs every actual push. Lowercase `p` and `f` record the flexible choice, `S` the strict
task and `T` the final FORK assembly. For example, `FORK_F_PF_1_1` has a flexible task first in the
map, plain preferred, a request of one and one plain item. V2 pushes `p` then stalls. Swapping just
the task priorities yields `SfT` and completes. [verify_shared.py](verify_shared.py) independently
reproduces each trace from the actual withdrawal and replays each completed V3 plan with both priorities.

| Route | Completed | Simulated | Blocked | Items in completed jobs |
| --- | ---: | ---: | ---: | ---: |
| AE2 | 191 | 4 | 9 | 1,582 |
| TB V2 | 162 | 0 | 42 | 1,479 |
| TB V3 | 200 | 4 | 0 | 1,590 |

The two data runs cover 816 calculations. V3 reaches the guaranteed quantity in all 204 cases,
including four with a zero bound. Counting only completed jobs, 39 V2 orders gain 211 items and
20 lose 100. The latter had a favourable task order. The same V2 withdrawal can stall when the
priority changes. This check covers these finite patterns with a single CPU core and prompt returns.

### Two competing flexible tasks

The second `--shared` group adds 136 orders per route. The branches are `[P,F] → A` and `[P,Z] → C`. Each T requires one A and one C. Both tasks prefer P unless the first slot is reversed. F is a filled bucket and Z is flint. Both act as consumables. FLEX has n Z and BUFFER has floor(n/2) Z. Each order has n F and at least n P. The verifier replays every `TBOPTIONS` trace and both possible task priorities on each successful V3 withdrawal.

If both branches prefer P, running the first branch before the second gives the upper bound `min(n, floor((P + Z) / 2))`. To guarantee that result, each branch needs its own fallback when scheduled last. With 33 P, 33 F and 16 Z a request for 33 T can guarantee 24. The CPU receives 33 P, 15 F and 15 Z. Its first branch uses 24 P. Its second branch uses 9 P and 15 of its own fallback. The CPU returns the 15 unused fallback items when it closes the job. If there are enough private inputs to cover both tasks, V3 can instead withhold P entirely. Reversing the first slot to `[F,P]` allows n targets.

| Route | Completed | Simulated | Blocked | Items in completed jobs |
| --- | ---: | ---: | ---: | ---: |
| AE2 | 115 | 2 | 19 | 1,029 |
| TB V2 | 114 | 0 | 22 | 1,054 |
| TB V3 | 134 | 2 | 0 | 1,208 |

V3 reached the common maximum in all 136 cases. The two simulations had a zero bound. Of 544 calculations, 21 TB orders delivered more items with V3 and 10 delivered fewer. A favourable V2 priority can succeed on a withdrawal that stalls when the priority reverses. The probe checks network balances after both completion and cancellation.

The production check covers independent single-slot tasks sharing just one raw key, with all other inputs private and no container returns. A pair of tasks may use different shared bundle sizes. Larger groups require equal shared bundle sizes. [NativeSharedInputsTest](../../../src/test/java/com/moakiee/thunderbolt/core/crafting/planner/NativeSharedInputsTest.java) exercises stock-policy limits, priority reversals and smaller bundle withdrawals.

## Optional fixed intermediate and strict final slot

Add `--gates` to both commands for 136 more orders per route. This option works independently
of `--shared`. The CPU must resolve the final pattern in the declared slot order. The intermediate
A arrives through a separate provider push. The plain item P and the filled bucket F are consumables.

| Shape | Producer | Final pattern | Initial P | Other stock |
| --- | --- | --- | --- | --- |
| GATE | C → A | [P,F] + P + A → T | n, n + 1, 2n | n F and n C |
| SUFFIX | P → A | [P,F] + P + A → T | 2n, 2n + 1, 3n | n F |

The matrix uses the same six requests, two task priorities and two flexible-slot preferences
as `--shared`. For `PF`, a successful final operation must have enough P for the strict slot
after the flexible slot. The flexible slot therefore always takes P. GATE can deliver at most
`min(n, floor(P/2))`, and SUFFIX can deliver at most `min(n, floor(P/3))` because A costs another P.
Both limits are attainable. Reversing the flexible slot to `FP` permits all n targets.

The Java fixture checks actual withdrawals, provider inputs, residual A and C, callback count,
delivery and CPU cleanup, including after cancellation at 512 ticks. Each `TBGATES` row records
the strict producer as `S` and the final operation as `p` or `f` according to the flexible draw.
[verify_shared.py](verify_shared.py) replays the observed trace and checks every successful V3
withdrawal under both task priorities. A successful V3 order must select the TB route.

| Route | Completed | Simulated | Blocked | Items in completed jobs |
| --- | ---: | ---: | ---: | ---: |
| AE2 | 132 | 4 | 0 | 1,084 |
| TB V2 | 92 | 0 | 44 | 844 |
| TB V3 | 132 | 4 | 0 | 1,084 |

In 544 calculations, V3 reaches all 136 maxima. TB reports the four zero-output orders as
shortage simulations. Of the 44 stalled V2 jobs, the other 40 now complete. For example,
`SUFFIX_S_PF_10_20` requests 10 T with 20 P and 10 F. V2 withdraws all of both inputs, produces
10 A first, then delivers 5 T before stalling. Giving the final pattern priority delivers 6 T
before the stall. V3 withdraws 18 P and no F, then completes exactly 6 T under either priority.
With F preferred, all 10 T are delivered using 20 P and 10 F.

## Optional mixed CPU routing

Add `--mixed` to both commands for 20 network layouts with and without the empty-bucket requirement.
The two JVMs make 80 submissions through the actual AE2 crafting service. The flags combine freely.

```sh
python3 -B scripts/planner-v3/neo-probe/run.py --wide --slots --mixed --shared --gates
python3 -B scripts/planner-v3/neo-probe/verify.py build/planner-v3-neoforge/run-XXXXXXXX --wide --slots --mixed --shared --gates
```

Each trial asks for 33 targets with 33 plain items and 33 filled buckets. Except for the safe control,
the slots are `PF-P`. A native CPU consumes two plain items per firing. It can make 16 targets directly,
or none when assembly requires the container returned by the first slot. An allocator that reserves
the strict second slot first could make all 33. The [extended pool](MixedPool.java) is a test double.
It records the exact plan accepted for routing, returns a link or an error, and never executes the plan.
Native submissions use the real CPU and the same 512-tick bound as the slot matrix.

For the three foreign targets the probe installs [a test CPU add-on](ForeignCpuMixin.java) in the data run.
Its hook can claim an explicit `ICraftingCPU` immediately before AE2 submits to its selected cluster.
AE2 also picks a native cluster if the add-on leaves the job unclaimed. The probe checks that the
add-on saw the original plan exactly once and Thunderbolt did not send that explicit target to its pool.

| State | Expected V3 behaviour |
| --- | --- |
| Native visible at calculation, pool offline, full, too small, manual only, lower priority or gone at submission | Native CPU delivers 16. TB reports a shortage of 33 P and 33 empty buckets for the bucket case. AE2 rejects that simulation as incomplete. |
| Native visible, higher priority pool or explicit pool target | Pool receives the same 16-unit plan. The bucket simulation cannot enter the pool. |
| Native visible, explicit native target despite a higher priority pool | Native CPU delivers 16 or rejects the bucket simulation. |
| Only the pool visible | The pool receives the 33-unit plan. A busy response propagates unchanged. |
| Native CPU added after planning, pool still online | Automatic selection sends all 33 to the pool. Explicit native submission returns `CPU_OFFLINE`. |
| Initially empty, or pool disappears as native comes online | A plan requiring special slot allocation returns `CPU_OFFLINE`, including when no CPU ever appears. |
| Safe `FP-P` order with the pool replaced by native after planning | Native CPU completes all 33 with either container requirement. |
| Foreign target accepted after AE2 selects a fallback | The third-party link is returned unchanged. |
| Foreign target left unclaimed, native CPU added after planning | The restricted `PF-P` order returns `CPU_OFFLINE` before withdrawal. |
| Foreign target left unclaimed, safe `FP-P` order | Native CPU completes all 33. |

Every refusal and every submission to the test pool must leave all stock intact, with zero withdrawals,
no energy consumed, no callbacks and an idle native CPU. Before each submission the fixture checks the
visible CPU set again. The V2 control stalls on 24 of 40 trials. V3 has no stalls. A successful pool
submission only confirms routing. See the separate LT extractor checks below for slot allocation.

## Matrix and interpretation

Each route gets eight linear `R → T` controls plus both `CRAFT_LESS` and `REPORT_MISSING_ITEMS` on
`R → 4A + 3C`, `A + C → T`, for stocks of 0–4 R and requests of 1–16 T. Every fixture also holds 50 T.
Existing T must remain untouched. The verifier checks all 672 results by order, including simulated shortages,
pattern counts, actual raw usage, plan bytes, and the same-size direct request for every successful V3 partial plan.

A quantity `q` can use `b` batches only when `4(b−1) < q ≤ 4b`, `q ≤ 3b` and `b ≤ stock`. A new batch
requires primary demand. The verifier exhaustively checks smaller quantities and separately models AE2's descending
bit walk. In this fixture, 52/80 vanilla and V2 requests reach the maximum, including 16 with no stock.
V3 reaches 80/80, increasing 28 results by 126 items in total. At 8 requested and 2 raw the answer rises from 3
to 6. At 16 requested and 4 raw it rises from 3 to 9. These numbers apply to this deliberately non-monotone recipe.

## Wider matrix

Add `--wide` to both commands to replace the joint fixture with 11 primary/side ratios. Each
`R → aA + cC` producer still feeds `A + C → T`. The wider run covers `a/c` pairs
`1/3, 2/1, 3/2, 4/3, 5/4, 6/5, 7/6, 8/7, 8/3, 3/4, 5/5`, stocks of 0–5 R and requests of 1–32 T.
It checks 16,928 service calls across both JVMs. In the 2,112 joint quantity cases, vanilla and V2 reach
the maximum 1,914 times and V3 reaches it 2,112 times, including 352 empty inventories. The 198 increases
sum to 1,476 extra items across four ratios. The linear controls and full-order shortage reports agree.

## Optional slot extraction cross-check

[SlotReplayProbe.java](SlotReplayProbe.java) is a separate JVM check. Use Bash and the `cpTest` and
`out` variables from the classpath setup in [adapter-oracle.md](../adapter-oracle.md).
Set `LT_CHECKOUT` to an AE2-Lightning-Tech-Reborn checkout containing the time-wheel allocator.
The reference run used LT commit `0000b07ff`. Only this standalone check compiles LT sources.

```bash
alloc="$LT_CHECKOUT/src/main/java/com/moakiee/ae2lt/crafting/timewheel/allocation"
mkdir -p "$out/slots"
javac --release 21 -proc:none -cp "$cpTest" -d "$out/slots" \
    scripts/planner-v3/neo-probe/SlotReplayProbe.java "$alloc"/*.java
(cd "$out" && java -ea -Xmx640m -XX:ActiveProcessorCount=2 -cp "$out/slots:$cpTest" \
    com.moakiee.thunderbolt.core.crafting.planner.SlotReplayProbe)
```

The check runs AE2 single extraction, TB batch extraction, LT single extraction and LT batch extraction
against the same original patterns. It supplies each completed task's outputs and returns immediately.
It uses test keys and an in-memory inventory. Provider behaviour, asynchronous output arrival, CPU selection,
live time-wheel scheduling, seed reservations and server ticks are outside this cross-check.

* The 48 shared-input checks use the CHAIN shape with `n` or `2n` plain and exactly enough F for
  all flexible slots. Both LT extraction paths run with and without inventory and task-change notifications.
  With only `n` P and `[P,F]` the LT allocator saves P for the assembly and completes all six orders.
  AE2 and TB batch extraction both stall. When a single P competes with a bundle of two F, LT's
  equal-unit allocator leaves the choice to native order. All four paths stall on these six orders.
  All paths complete with `2n` P or when the flexible slot prefers F.
* The strict-slot cross-check takes the full-request withdrawals for the 30 `PF-P` and `PF-P2` orders.
  The strict slot needs the plain item that the flexible first slot also prefers. An extra bucket on
  the network stays there, so two different orders can produce the same withdrawal. Native AE2 single
  and TB batch extraction block on 29 orders. LT single and batch extraction finish all 30 using the
  actual LT allocator. Reversing the first slot to `FP` allows every path to finish all 30. These results
  describe a fixed withdrawal. They do not require the planner to submit it to a host that cannot use it.
* The 64 adapter requests vary option order, unit size, raw stock, strict versus competing slots and whether
  the next task needs a returned container. Each V3 export must execute on at least one tested path. A V3
  decline fails the check if the V2 export runs on any tested path. On the reference run, four requests gained
  a working withdrawal, ten declined and six depended on a particular host. A decline hands the request back
  to the engine router. It makes no claim about alternative recipes.
* The rejection check uses 153,600 two-slot and 48,000 three- to six-slot samples with synthetic initial
  withdrawals, including impossible inventories. It tests the guard directly with no spare stock. Of 128,388
  samples that failed on all four paths, the guard rejected 78,991. No rejection removed a working path.
  One multi-slot sample had different LT single and batch outcomes. Such samples must remain eligible.
  These sample counts measure a conservative rejection rule. They do not estimate a player order failure rate.

The V3 check is limited to 512 indexed entries. It groups consecutive extractions with the same
draws until one choice runs out. It skips unknown variant identities, special execution wrappers
and unsupported raw-input dependencies. The shared and gated matrices above cover specific supported dependencies.
[NativeSlotReplayTest](../../../src/test/java/com/moakiee/thunderbolt/core/crafting/planner/NativeSlotReplayTest.java)
also checks policy-limited spare stock, physical byte accounting and cancellation without an LT dependency.
