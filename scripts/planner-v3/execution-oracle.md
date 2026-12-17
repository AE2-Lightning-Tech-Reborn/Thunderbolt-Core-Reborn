# Independent V3 execution oracle

[ExecutionOracle.java](ExecutionOracle.java) checks ordinary, small-inventory requests with concrete inputs, batch outputs and byproducts. Each case uses a fresh V3 session. The checker uses the original recipe arrays for inventory search and execution. It calls no production replay, V2 solver or flow solver to establish a verdict. It does not cover reusable stock, tags, large quantities, AE2 integration or plan optimality.

## Run

From the Thunderbolt checkout, use JDK 21 and a local FastUtil 8.5.12 jar. The default run checks 64 requests in each of 20 randomized suites plus four identity controls, for 1,284 requests.

```sh
fastutil=$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/it.unimi.dsi/fastutil/8.5.12" -name 'fastutil-8.5.12.jar' | head -1)
classes=$(mktemp -d)
javac --release 21 -proc:none -cp "$fastutil" -sourcepath src/main/java -d "$classes" scripts/planner-v3/ExecutionOracle.java
main=com.moakiee.thunderbolt.core.crafting.planner.ExecutionOracle
java -Xmx512m -cp "$classes:$fastutil" "$main"
```

Select suites or groups by name. The first three commands below run 270,000 randomized cases in total. The last two replay individual requests.

```sh
java -Xmx512m -Doracle.limit=18000 -cp "$classes:$fastutil" "$main" BASIC
java -Xmx512m -Doracle.limit=12000 -cp "$classes:$fastutil" "$main" EXTENDED
java -Xmx512m -Doracle.limit=12000 -cp "$classes:$fastutil" "$main" REPEATED
java -Xmx512m -Doracle.case=761 -Doracle.seed=20261216 -cp "$classes:$fastutil" "$main" JOINT
java -Xmx512m -Doracle.case=1 -cp "$classes:$fastutil" "$main" IDENTITY
```

| Group | Default seed | Suites and coverage |
| --- | ---: | --- |
| `BASIC` | 20261216 | `DAG`, `JOINT`, `NESTED` exercise competing batches, co-products and intermediate dependencies. `LOOP`, `RETURN`, `UNSEEDED`, `SPLIT` exercise conversion and return of feedback items. |
| `EXTENDED` | 20261217 | `DRAIN`, `SEEDMIX`, `ZEROSEED`, `PAY` vary feedback consumption, stock and paid production. `TARGETSIDE`, `SELFSIDE`, `CO2`, `CHAIN` vary target byproducts, extra primary units, multiple byproducts and chained inputs. |
| `REPEATED` | 20261218 | `REPEAT_DAG`, `REPEAT_JOINT`, `REPEAT_NESTED`, `REPEAT_LOOP` register each original pattern object twice with probability 2/3, otherwise once. |
| `RADIANCE` | 20261218 | One stocked or manufactured seed, three unit-state transfers, shared finite feed, three products and a downstream assembly. Primary declarations and quantities vary. |
| `IDENTITY` | fixed | Indices 0–3 use one registration, two registrations of the same object, two distinct objects sharing a source, and two distinct objects with separate sources. |

Each randomized suite starts its own `java.util.Random`. Override the seed with `-Doracle.seed=731`. The index in each suite starts at zero. `-Doracle.case=N` requires one suite and skips solving earlier cases while preserving all random draws. `-Doracle.limit=N` sets the count per randomized suite. `-Doracle.examples=N` prints up to N examples of each noteworthy verdict per suite, one by default. A single-case run always prints the case. `repeatedMask` bit i marks repeat registration of recipe i. `counts`, `witness` and the firing indices in `order` use the printed recipe order.

## What the checker verifies

* **Stock and execution.** A feasible plan starts with exactly `usedStock`, bounded by the request's stock. Counts must be positive and refer to the original pattern objects. Every step checks all input quantities before applying the primary output and byproducts. The checker branches on every enabled remaining firing. Every such order must finish all counts and leave at least the requested amount of X. A single stalled branch refutes the plan. For a fixed withdrawal and firing vector, equal remaining counts imply equal inventory, so fully checked states can be reused.
* **Primary demand.** For each key, physical demand is the target quantity plus its total input quantity over all firings. A recipe used `n` times with primary yield `y` requires at least `(n - 1) * y + 1` units of primary demand. Sum these minima per key. Every active primary must also be reachable from X by following active recipes from their primary outputs to their inputs. A byproduct may supply a needed input. It cannot justify an extra batch on its own. Repeated registration of the same object retains a single firing count. Distinct pattern objects retain separate counts even with a shared source.
* **Feedback accounting.** `grossDemand` reports pre-extraction demand for byte accounting. The physical check always uses the actual inputs and returns, including any starting seed. A reservation or net-consumption calculation can change reported gross amounts on feedback keys U, V and W. Differences confined to those keys are flagged separately for inspection and never supply extra inventory.
* **Witness search.** For a request without a feasible result, a forward search starts from the actual stock. A sequence reaching X proposes a count vector. The checker verifies primary demand and all enabled orders again using the smaller of available stock and total physical demand for each key. This withdrawal can leave unused items. The printed sequence is one example. A witness certifies feasibility in this model. Failure to find one cannot establish impossibility.

## Verdicts and limits

| Verdict | Interpretation |
| --- | --- |
| `OK` | The returned feasible plan passed all checks. |
| `MISS` | V3 returned `UNRESOLVED` and the checker found an executable witness. |
| `FALSE_PROOF` | A witness contradicts V3's `PROVEN_INFEASIBLE` result. |
| `UNKNOWN`, `PROOF_UNCHALLENGED` | No witness found for `UNRESOLVED` or `PROVEN_INFEASIBLE`, respectively. Neither verdict independently proves infeasibility. |
| `SEARCH_LIMIT`, `REPLAY_LIMIT` | The checker could not complete witness search or validation of the returned plan within its bounds. |
| `TOKEN_ACCOUNTING`, `TOKEN_PRIMARY` | Only feedback gross amounts differ. In the second case the reported gross supports the batches while physical demand alone does not. Both require review. |
| `INVALID_PLAN`, `STALLED`, `BAD_PRIMARY`, `BAD_GROSS` | Inconsistent status, stock or firing data, a failing execution order, unjustified primary production, or invalid gross accounting, respectively. |

The checker exits with an error for `FALSE_PROOF`, `INVALID_PLAN`, `STALLED`, `BAD_PRIMARY` or `BAD_GROSS`. Add `-Doracle.failOnMiss=true` to fail on `MISS` too. Review the totals even after a zero exit.

A request shares a 40,000-state budget across independent search and replay, adjustable with `-Doracle.states=N`. Witness search explores at most 31 firings per sequence. Returned vectors are limited to 100 total firings and 63 firings per original recipe. Limits affect only the checker. Small generated graphs exercise specific failure modes and do not estimate a player workload's success rate.

## Complete finite radiance walks

`RADIANCE` first checks its generated structure, including the single seed, three unit transfers, absence of alternative state transitions and finite external feed. It then checks every executable walk prefix, with the same independent primary-demand and all-enabled-orders checks as a witness. Finite feed bounds every walk. This avoids spending the generic inventory DFS budget on larger counts that cannot justify their original primary outputs. The complete prefix enumeration applies only to this generated shape. A limit still yields an inconclusive checker verdict.

```sh
for seed in 20261218 20261217 731 88719 329614620; do
  java -Xmx512m -Doracle.failOnMiss=true -Doracle.limit=10000 \
    -Doracle.seed="$seed" -cp "$classes:$fastutil" "$main" RADIANCE
done
```

The December 17 validation produced the following totals with no `MISS`, `FALSE_PROOF`, invalid plan or checker limit.

| Seed | Requests | OK | UNKNOWN | PROOF_UNCHALLENGED |
| ---: | ---: | ---: | ---: | ---: |
| 20261218 | 10,000 | 1,711 | 4,843 | 3,446 |
| 20261217 | 10,000 | 1,736 | 4,888 | 3,376 |
| 731 | 10,000 | 1,789 | 4,823 | 3,388 |
| 88719 | 10,000 | 1,680 | 4,814 | 3,506 |
| 329614620 | 10,000 | 1,715 | 4,901 | 3,384 |
| Total | 50,000 | 8,631 | 24,269 | 17,100 |

The default 1,284-request run returned 418 `OK`, 239 `UNKNOWN` and 627 `PROOF_UNCHALLENGED`. The latter two verdicts do not independently establish infeasibility. These finite generators do not establish general planner completeness, native AE2 chemical-key integration or large-quantity execution. See the [Wormgate report](../../docs/planner-v3-wormgate.zh-CN.md) for the separate runtime-exported model and native small fixtures.
