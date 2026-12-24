# TB v3 真实配方回放与搜索预算

[回放结果](#回放结果) · [搜索预算](#搜索预算) · [性能回退](#性能回退) · [离线排序](#离线排序) · [复现方法](#复现方法)

本次离线比较使用 `c2bf8ba` 的规划器和 `60e28fd` 的实验脚本，基线为 `2bff41a`。在七张配方图的 16,704 笔扩展订单中，V3 保留了基线的全部可行解，新增 253 笔可执行订单和 34 笔不可行证明。双方都解出的订单中，816 笔成本下降，26 笔上升。

游戏沿用默认预算。提高预算对未决订单有帮助，但整批提高会增加延迟，也可能改变已有解的成本。分支排序模型仅用于离线实验。

## 回放结果

使用 GraalVM Java 21、AWR 导出图和生成的库存，图遍历上限为 65,536，搜索上限为 262,144。允许以任一实物产物为目标。订单按净增量计算，例如已有 10 件、请求 3 件，完成后至少应有 13 件。

可行计划须在原配方上通过库存、批次、物料余额和执行成本检查。执行成本按样板的加权执行次数计算。只有规划器返回 `PROVEN_INFEASIBLE` 才计入在线证明。预算耗尽或搜索未找到方案计为未决，另列离线证明。

| 样本 | 订单数 | 可行 | 在线证明不可行 | 未决 |
| --- | ---: | ---: | ---: | ---: |
| `full` 普通单 | 578 | 424 | 153 | 1 |
| 六图普通单、GTL Enhanced 和 GTO 工业专项 | 288 | 226 | 60 | 2 |
| [五组冻结订单](README.md#replay-the-supply-experiments) | 46,080 | 22,353 | 23,710 | 17 |
| 七图扩展订单 | 16,704 | 12,156 | 4,115 | 433 |

各组存在重叠。`full` 另有 6 笔大数订单，其中 5 笔可行，1 笔确认缺料。屏蔽 V2 的八个整单入口后，578 笔普通订单仍能独立完成。规划器的库存分配与回放规则见[整批补给与派发证明](../../docs/planner-v3-supply.zh-CN.md)。

### 冻结订单

- 整单状态逐笔不变，2,616 笔 ATM 订单成本降低，降幅中位数为 28.54%，其余订单成本不变。另对 101 笔可行订单重排样板、槽位与材料编号，1,515 次回放均通过。
- 17 笔未决中有 16 笔可由离线证明排除。剩余的 `small-random20-1182-1000000` 已验证能净交付 551,872 件，最大值仍未知。
- “尽量合成”首探交足 22,353 笔。最终有 16 笔交付提高，共多交付 23,349 件，无交付减少。44,333 笔达到已知上界。整单与尽量合成的搜索工作量分别增加约 0.01% 和 0.43%。
- 两笔 ATM 订单的成本随运行顺序或进程变化。`atm-leaves-16243-1000000` 为 743,017 或 8,371,279，`atm-leaves-43305-1234567` 为 8,101,566 或 11,615,656。两种结果都能回放。

### 七图扩展订单

| 配方图 | 订单 | 基线可行 | 可行 | 证明不可行 | 未决 | 成本降 / 升 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| ATM | 1,728 | 1,706 | 1,706 | 15 | 7 | 477 / 0 |
| GTL Enhanced | 1,728 | 1,235 | 1,359 | 123 | 246 | 186 / 6 |
| GTO Expert | 1,728 | 1,348 | 1,464 | 126 | 138 | 153 / 20 |
| NAST | 1,728 | 1,614 | 1,615 | 96 | 17 | 0 / 0 |
| Small | 1,728 | 527 | 530 | 1,191 | 7 | 0 / 0 |
| Vanilla | 1,728 | 1,012 | 1,012 | 716 | 0 | 0 / 0 |
| 星门归途 | 6,336 | 4,461 | 4,470 | 1,848 | 18 | 0 / 0 |
| 总计 | 16,704 | 11,903 | 12,156 | 4,115 | 433 | 816 / 26 |

扩展集与 288 笔真实配方订单没有重复键。搜索工作量从 1,569,459,115 降至 1,456,226,522，降幅为 7.21%。成本上升的订单全部来自 GTL 和 GTO，增幅最大的是 `gtl-enhanced/random20/1696/50000`，从 342,790 增至 435,633。

两次独立运行的状态、路径、回放结果及可行解的成本、批次和用料一致。136 笔工作量不同。补料改良有 100 ms 时限。已证明不可行的 `vanilla/leaves/94/100000` 两次缺料预览成本分别为 11,149,100 和 11,080,151。

## 搜索预算

图遍历上限固定为 65,536。对 288 笔真实配方订单，将搜索预算提高到两倍或四倍都没有增加可行解，耗时 P99 从 55.37 ms 升至 90.76 ms 和 94.33 ms。两笔未决订单为 `recipes-gto-expert/leaves/6998/100000` 和 `recipes-gtl-enhanced/leaves/9495/100000`。

下表对扩展集在默认预算下未决的 433 笔订单分别从头搜索。

| 初始未决 433 笔 | 每单搜索上限 | 解出 | 证明不可行 | 仍未决 | 子集实际工作量 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 默认 | 262,144 | 0 | 0 | 433 | 111,941,320 |
| 2 倍 | 524,288 | 21 | 4 | 408 | 219,013,469 |
| 4 倍 | 1,048,576 | 38 | 157 | 238 | 353,029,508 |
| 8 倍 | 2,097,152 | 44 | 186 | 203 | 515,956,359 |

四倍预算覆盖了两倍预算下的全部结论。八倍预算找回了四倍预算下的全部可行解，但有 8 笔已证明不可行的订单退回未决。保留各轮结论后，共 44 笔可行、194 笔不可行、195 笔待定。

对全部 16,704 笔订单直接使用四倍预算，工作量增加 49.63%，共同解中 196 笔成本下降、130 笔上升。按逐单记录估算，先跑默认预算，再仅对未决订单复查一次四倍预算，工作量增加 24.24%，并保留已有方案。游戏端未启用这种自动复试。

## 性能回退

在同一台机器上串行运行独立 JVM，顺序为 A/B/B/A。每单合并同版的测量后取中位数，再汇总耗时和线程分配量。`extended` 每进程预热 1 次、测 3 次，单独运行的 `player` 和 `industrial-real` 每进程预热 2 次、测 5 次。

| 测试集 | 订单数 | 耗时合计 ms，基线 → 新版 | P99 ms | 分配量合计 MiB |
| --- | ---: | ---: | ---: | ---: |
| `extended` | 102 | 1,446.65 → 1,364.35 | 112.91 → 114.22 | 648.82 → 577.45 |
| 其中 `optimization` | 32 | 458.56 → 457.97 | 86.42 → 83.95 | 221.09 → 209.48 |
| `player` | 43 | 340.38 → 307.19 | 79.73 → 75.05 | 144.22 → 113.98 |
| `industrial-real` | 20 | 199.53 → 191.96 | 34.64 → 34.11 | 76.55 → 72.36 |

`extended` 总耗时下降 5.69%，分配量下降 11.00%，P99 增加 1.31 ms。**两轮逐单性能验收均为 `FAIL`**。`extended`、`player`、`optimization` 三个切片分别有 12 / 8、9 / 5、7 / 4 项耗时超限。另测的 74 项微基准通过。

对两轮都超限的 5 笔订单逐单复测，每版每单 100 次。星门归途 4670 耗时下降 3.67%，ATM 4520 增加 7.76%，GTO 7421 和 2055 的三笔订单增加 2.46% 至 6.67%。长测的预热次数和请求顺序与标准验收不同。

## 离线排序

按整合包轮流留出测试数据，训练集和辅助集均排除同包订单。首批 364 笔，冻结辅助集 1,824 笔，第二批去重后 4,027 笔。模型使用搜索前特征，复试时可加入首轮结果。下列范围取五个种子的最小值和最大值。复试时计入两次搜索的工作量，排除训练与推理耗时。

- **选择模块**　13 个模块各有 65,536 单位工作量。第二批按训练集成功率选择 `WIDEN` 和 `DEEP`，首选解出 2,917 笔，前两项合计解出 2,957 笔。神经网络首选解出 2,733 至 2,855 笔，前两项合计解出 2,908 至 2,937 笔。
- **选择分支**　直接用网络替换 `WIDEN` 首选会丢失至多 1 笔旧解，185 至 206 笔成本上升。保留首选、仅失败后重试第二支时，可解出 2,926 笔。成对模型只用结果有差异的分支对训练，评估保留全部订单，五次运行各解出 2,926 至 2,929 笔。
- **单独复查未决订单**　对 433 笔未决订单，每支给 262,144 单位工作量。固定第二支解出 19 笔，加入辅助数据的成对网络解出 18 至 19 笔。每单最多试四支，共找到 20 笔可回放解。

四支探针找到的订单中，以下 3 笔在完整规划器八倍预算下仍未解出。合并各档预算和探针结果后，433 笔中有 47 笔可行、194 笔不可行、192 笔待定。

| GTL Enhanced 目标 | 库存与净需求 | 首选位置（从 1 开始） | 单支搜索工作量 | 执行成本 |
| --- | --- | ---: | ---: | ---: |
| 16337 | random20 × 100,000 | 1 | 106,261 | 30,484,619 |
| 16447 | random20 × 100,000 | 2 | 38,888 | 146,354,615 |
| 18179 | random20 × 50,000 | 2 | 17,460 | 29,879,433 |

## 复现方法

### 准备配方和回放环境

按[工作负载指南](../../docs/planner-complex-workloads.zh-CN.md#准备输入与运行指南)准备六张真实图、四个生成目录和基准文件。另将 GTL Enhanced 的 `recipes-gtl-enhanced.awr` 和同名 `.names.tsv` 放入 `recipes`，按相同参数生成该图的基准文件。

以下命令使用 Linux 或 macOS 的 Bash 和 Java 类路径分隔符。请从仓库根目录在同一个会话中运行，`JAVA_HOME` 指向 JDK 21，`root` 使用新目录。比较不同版本时分别生成类路径与结果，保持配方导出、库存和目标清单一致。

```bash
export PATH="$JAVA_HOME/bin:$PATH"
src=scripts/planner-v3
root="$PWD/build/search-study"
full="$root/full"
gtl="$root/gtl"
study="$root/additional"
plans=build/planner-stress-baseline-plans
args=(--planner v3 --jobs 1 --java-home "$JAVA_HOME"
      --suite build/planner-player-scenarios build/planner-stress-suite
              build/planner-modpack-universal build/planner-modpack-s4-inputs
      --awrlib build/planner-stress-reader/awrlib.py --corpus-dir recipes --baseline-plans "$plans"
      --jvm-arg=-Dthunderbolt.maxReachablePlanningWork=65536
      --jvm-arg=-Dthunderbolt.maxCraftSearchWork=262144)
for profile in full matrix industrial-real; do
    python3 -B scripts/planner-stress/run.py "${args[@]}" \
        --profile "$profile" --output "$root/$profile"
done
PYTHONPATH=scripts/planner-stress python3 -B -c \
    'import run; run.BASELINES=(*run.BASELINES, "recipes-gtl-enhanced"); run.main()' \
    "${args[@]}" --profile matrix --dataset recipes-gtl-enhanced --output "$gtl"
python3 -B "$src/verify_independence.py" "$full" --jobs 1 --compare-results
```

`BASELINES` 仅在 GTL 进程中扩充。性能对照另按[完整验证与性能对照](../../docs/planner-complex-workloads.zh-CN.md#完整验证与性能对照)运行，使用上面的图遍历和搜索上限，按[性能回退](#性能回退)指定的预热与测量次数设置 `--warmup` 和 `--repeats`。

### 生成扩展订单并复试

`study_sample.py` 从实物产物中不放回抽样，包含副产物，排除虚拟标签、原始目标、工业专项及同图前面各组已选的目标。每个目标都测 `leaves` 和 `random20` 两种库存。省略 `--java` 只生成配置，复试前需要完成默认预算回放。

```bash
python3 -B "$src/study_sample.py" "$full" "$gtl" --plans "$plans" \
    --output "$study" --java "$JAVA_HOME/bin/java"
```

| 种子 | 图与每图目标数 | 每个目标的数量 | 订单数 |
| --- | --- | --- | ---: |
| 202612231、202612232 | 各 7 图 × 96 | 1、64、100,000 | 各 4,032 |
| 202612233 | 星门归途 × 768 | 1、97、100,000 | 4,608 |
| 202612234 | 7 图 × 96 | 1、127、50,000 | 4,032 |

`--retry-from` 从默认预算的完整结果中选取未决订单，本次为 433 笔。若要对全部订单提高预算，另选输出目录并去掉该参数。

```bash
for factor in 2 4 8; do
    python3 -B "$src/study_sample.py" "$full" "$gtl" --plans "$plans" \
        --output "$root/retry-$factor" --java "$JAVA_HOME/bin/java" \
        --retry-from "$study" --search-work "$((factor * 262144))"
done
```

### 生成排序探针数据

使用与 `full/classpath.txt` 同一版本的源代码。将以下两组配置副本分别存成 `$root/external-configs/*.json` 和 `$root/frozen-configs/*.json`。每份配置使用独立文件名，保留原始输入路径，只调整 `query_selection`。

| 目录 | 选择规则 | 订单数 |
| --- | --- | ---: |
| `external-configs` | 取 `matrix` 的六张真实图、`gtl`、`full` 中额外的 8 笔 Small 订单和 `industrial-real` 的 20 笔订单 | 364 |
| `frozen-configs` | 按 `fixed`、`development`、`validation`、`audit`、`confirmation` 遍历[五组冻结样本](README.md#replay-the-december-19-awr-samples)，每组按文件名排序，每图抽取最多 96 笔 | 1,824 |

冻结组沿用对应的 AWR v3 导出和库存。对每图的查询列表 `queries` 使用 `sorted(random.Random(group + dataset).sample(queries, min(96, len(queries))))`，`dataset` 保留 `recipes-` 前缀。探针和控制组使用相同的预算，超时数据会被评分脚本拒绝。

```bash
cpref="$(cat "$full/classpath.txt")"
mkdir -p "$root/classes"
javac --release 21 -proc:none -encoding UTF-8 -cp "$cpref" -d "$root/classes" "$src/ComponentProbe.java"
run_component_probe() {
    java -Xmx4g -Xss16m -XX:ActiveProcessorCount=2 \
        -Dthunderbolt.maxReachablePlanningWork=65536 -Dthunderbolt.maxCraftSearchWork=262144 \
        -Dbench.scanWork=65536 -Dbench.entryFeatures=true -Dbench.seconds=30 \
        "-Dbench.budgets=$1" "-Dbench.methods=$2" -cp "$root/classes:$cpref" \
        com.moakiee.thunderbolt.core.crafting.planner.ComponentProbe "${configs[@]}"
}
run_probe_group() {
    local name="$1"
    local configs=("$root/$name-configs"/*.json)
    run_component_probe 65536 'FIXED|RANKED|PRICED|FRONTIER|SUPPLY|FRONTIER_SUPPLY|DEEP|WIDEN|JOINT|MIX|DAG|RING|COVER' > "$root/$name.csv"
    run_component_probe 16384,65536 WIDEN > "$root/control-$name.csv"
    run_component_probe 32768,131072 WIDEN > "$root/long-$name.csv"
    python3 -B "$src/probe_branches.py" "$full/classpath.txt" "${configs[@]}" > "$root/probe-$name.csv"
}
run_probe_group external
run_probe_group frozen
```

读取刚生成的 `external.csv` 和 `frozen.csv`，按图名、库存、目标和数量排除第二批的 5 笔重复订单，再对余下的 4,027 笔运行相同探针。

```bash
python3 -B - "$root" "$study" <<'PY'
import csv
import json
from pathlib import Path
import sys

root, study = map(Path, sys.argv[1:])
seen = set()
for name in ("external", "frozen"):
    with (root / (name + ".csv")).open(encoding="utf-8", newline="") as stream:
        seen.update(row["request"] for row in csv.DictReader(stream))
output = root / "hold-configs"
output.mkdir()
count = 0
for path in sorted((study / "202612232").glob("recipes-*/config.json")):
    cfg = json.loads(path.read_bytes())
    cfg["query_selection"] = [key for key in cfg["query_selection"]
                              if cfg["dataset"] + "/" + key not in seen]
    count += len(cfg["query_selection"])
    (output / (cfg["dataset"] + ".json")).write_text(json.dumps(cfg), encoding="utf-8")
assert count == 4027, count
PY
run_probe_group hold
```

### 评估离线排序

需要 NumPy。首批评估用 `external` 测试、`frozen` 辅助。以下命令评估第二批，先将两份辅助数据合并为仅有一个表头的 CSV。模块评分按种子分别执行。分支评分加 `--pairwise` 训练成对模型。

```bash
for kind in probe control; do
    awk 'FNR == 1 && NR != 1 {next} {print}' "$root/$kind-external.csv" \
        "$root/$kind-frozen.csv" > "$root/$kind-aux.csv"
done
for seed in 37861 67203 99381 428103 20261223; do
    python3 -B "$src/rank_components.py" "$root/hold.csv" "$root/external.csv" "$root/frozen.csv" --seed "$seed"
done
python3 -B "$src/rank_branches.py" "$root/probe-hold.csv" "$root/control-hold.csv" \
    --training "$root/probe-aux.csv" "$root/control-aux.csv" --seeds 37861 67203 99381 428103 20261223
python3 -B "$src/test_rank_components.py"
python3 -B "$src/test_replay_samples.py" --run "$full"
```

### 单独评估未决订单

从 `retry-4` 的配置读取默认预算下未决的订单。探针单独指定两档搜索上限。去掉 117 笔重复订单后，分别评估只用难例训练和加入 6,098 笔辅助数据的结果。示例中的样本数断言对应本文的输入和版本。

```bash
configs=("$root"/retry-4/*/recipes-*/config.json)
run_component_probe 65536,262144 WIDEN > "$root/control-pending.csv"
python3 -B "$src/probe_branches.py" "$full/classpath.txt" "${configs[@]}" \
    --budgets 65536,262144 > "$root/probe-pending.csv"
PYTHONPATH="$src" python3 -B - "$root" <<'PY'
import json
from pathlib import Path
import sys
from rank_branches import pairwise, read, score

root = Path(sys.argv[1])
def load_orders(name):
    return read(root / f"probe-{name}.csv", root / f"control-{name}.csv")

pending = load_orders("pending")
assert len(pending[65536]) == 433
for limit, test in pending.items():
    print(limit, score(test, {}))
    print(sum(any(v["status"] == "pass" for v in rows) for rows in test.values()),
          sum(int(v["consumed_work"]) for rows in test.values() for v in rows))
test = pending[65536]
aux = load_orders("hold")[65536] | load_orders("aux")[65536]
training = {key: rows for key, rows in aux.items() if key not in test}
assert len(training) == 6098
for limit, test in pending.items():
    second = {k: 1 for k, rows in test.items() if len(rows) > 1 and rows[0]["status"] != "pass"}
    print(limit, score(test, second, retry=True))
    for extra in ({}, training):
        print(json.dumps(pairwise(test, extra, [37861, 67203, 99381, 428103, 20261223])))
PY
```
