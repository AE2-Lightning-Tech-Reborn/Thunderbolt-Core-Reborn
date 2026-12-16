# Independent tag allocation oracle

[TagOracle.java](TagOracle.java) compares ordinary V3 requests with exhaustive integer assignments on layered graphs. It uses original recipe quantities and stock for the reference. The only production solver call is the V3 request being checked. The reference tests physical feasibility. The separate `V3BulkMixTest` also checks minimum cost on a two-tag family.

The [large-graph checks](large-quantity.md#compact-supplier-search) embed the same seven families behind oversized alternatives. They also test shared budgets across quantity probes and fresh orders after replenishment.

## Run

Use JDK 21 from the Thunderbolt checkout with FastUtil 8.5.12 in the local Gradle cache.

```sh
fastutil=$(find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/it.unimi.dsi/fastutil/8.5.12" -name 'fastutil-8.5.12.jar' | head -1)
classes=$(mktemp -d)
javac --release 21 -proc:none -cp "$fastutil" -sourcepath src/main/java -d "$classes" scripts/planner-v3/TagOracle.java
main=com.moakiee.thunderbolt.core.crafting.planner.TagOracle
java -Xmx512m -cp "$classes:$fastutil" "$main"
```

The default checks 64 graphs in each of seven families. Each graph receives four requests in one shared V3 session, for 1,792 requests. Each family starts a separate `java.util.Random` with seed 20261219. The first command below replays a single graph. The loop runs 73,500 graphs and 294,000 requests in total.

```sh
java -Xmx512m -Doracle.case=0 -cp "$classes:$fastutil" "$main" COMPLEX
(
  for seed in 20261219 7461 870212; do
    java -Xmx512m -Doracle.seed="$seed" -Doracle.limit=3500 -Doracle.failOnMiss=true \
      -cp "$classes:$fastutil" "$main" || exit 1
  done
)
```

Select one or more family names after the class. `-Doracle.case=N` requires exactly one family and regenerates the same zero-based index without solving earlier graphs. Keep the original `-Doracle.goals=2,3,1,2` sequence when reproducing a session issue. Replacing it with `-Doracle.goals=2` gives a fresh first request. A goal must be between one and four. `-Doracle.examples=N` controls the number of examples printed per finding per family, one by default. Single-case mode prints every probe.

| Family | Generated graph |
| --- | --- |
| `SHARED` | Two overlapping tags compete with a direct physical input. Each binding consumes one member. |
| `BUNDLE` | One logical unit consumes an indivisible bundle of one to three members. |
| `PART` | Two recipes for an intermediate compete for physical members and a tag. |
| `SOURCE` | Limited stock of each member can be replenished from shared raw stock. |
| `SIDE` | Member suppliers may also yield competing members as byproducts. |
| `COMPLEX` | Three tags, four members, two intermediate recipes and eight suppliers with possible byproducts. |
| `WIDE` | The same wide shape with primary outputs only. |

In printed recipes `=>` consumes a member bundle for one tag unit. `->` denotes a machine recipe with its primary output first. `split=true` divides ordinary quantities above one into two slots. The reference retains the original combined demand. `counts` and `witness` follow the printed recipe order. Map indices follow `X P T U V A B C D R S` starting at zero. `X` is the target, `P` the intermediate, `T/U/V` the tags, `A/B/C/D` the members and `R/S` the raw materials.

## Interpretation

The reference assigns consumer counts before supplier counts. A recipe fired `n` times with primary yield `y` needs at least `(n - 1) * y + 1` units of primary demand. All active suppliers of a key share this allowance. This gives a finite upper bound per recipe. Optimistic raw supply bounds discard branches that cannot cover demand even with the most generous remaining yields. Once tags and parts are settled, identical physical member demands share the same remaining problem.

Each witness is executed one firing at a time from actual stock. Returned plans start with exactly their reported withdrawals. The check validates pattern identities, positive counts, primary support, gross demand, simultaneous slot availability and final output. All byproducts come from raw-consuming suppliers. For these layered DAGs reverse recipe order is a valid execution order, and every enabled prefix leaves enough total supply for the remaining demand. The first remaining supplier in production order must be enabled. This argument does not extend to arbitrary feedback graphs. Use the [execution oracle](execution-oracle.md) for small feedback cases.

| Verdict | Meaning |
| --- | --- |
| `OK` | V3 returned an independently checked feasible plan. |
| `MISS` | V3 returned unresolved despite an executable witness. |
| `FALSE_PROOF` | An executable witness contradicts a V3 infeasibility proof. |
| `PROOF_CONFIRMED` | Exhaustive enumeration agrees with V3's infeasibility proof. |
| `UNRESOLVED_IMPOSSIBLE` | V3 remained unresolved. Exhaustive enumeration ruled out feasible assignments for this generated DAG. |
| `INVALID_PLAN` or `ORACLE_DISAGREEMENT` | The plan failed validation or an executable plan disagreed with the enumerator. |

Invalid plans, oracle disagreements and false proofs fail the run. `-Doracle.failOnMiss=true` also fails on misses. The results concern only the generated families and order sequences. They give no general completeness guarantee or estimate of the player workload.
