# Independent V3 execution oracle

[ExecutionOracle.java](ExecutionOracle.java) checks ordinary, small-inventory requests with concrete inputs, batch outputs and byproducts. Each case uses a fresh V3 session. The checker uses the original recipe arrays for inventory search and execution. It calls no production replay, V2 solver or flow solver to establish a verdict. It does not cover reusable stock, tags, large quantities, AE2 integration or plan optimality.

## Run

From the Thunderbolt checkout, use JDK 21 and a local FastUtil 8.5.12 jar. The default run checks 64 requests in each of 19 randomized suites plus four identity controls, for 1,220 requests.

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
