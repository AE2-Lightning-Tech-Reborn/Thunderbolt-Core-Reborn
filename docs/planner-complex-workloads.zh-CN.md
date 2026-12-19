# TB V2 / V3 规划器场景与优化基准套件

本套件用于离线验证和评估 **Thunderbolt V2 / V3** 规划器（调用 `CraftPlannerV2.planDetailed`、`CraftPlannerV3.solve`、精确大数 `BigCraftingPlanner.plan` 与游戏端 `FastCraftingPlanner.tryAttempt` 入口），以 [TB v2 后续整体优化方向、玩家场景与验收标准](tbv2-optimization-roadmap-and-acceptance.zh-CN.md) 中的玩家实际合成场景为核心覆盖基准。文中的 **AWR v1 / AWR v3** 表示 `.awr` 配方数据的文件格式版本，与规划器版本分别记录。

测试入口位于 `scripts/planner-stress/`，复用 `scripts/awr-benchmark/` 的 AWR 适配器与微测夹具（普通离线请求走 `AwrBench.java`，超 `long` 精确请求走 `AwrBigBench.java`，核心与游戏端交互微测走 `run_micro.py` 驱动 `CommonOrdersBench.java` 与 `GamePlanConversionBench.java`）。

完整离线输入由以下四部分组成，共 **630 笔普通请求 + 6 笔大数请求**：
1. **4 类玩家常见场景图（26 普通 + 5 大数请求）**：直接映射 [玩家实际合成场景](tbv2-optimization-roadmap-and-acceptance.zh-CN.md#2-玩家实际游玩中的合成场景) 第 2.1–2.12 节，作为 `P0` 核心优化门禁；
2. **`vanilla / small / nast / atm / wormgate` 五套真实整合包配方图（240 普通请求）**：其中 `recipes-wormgate`（星门归途 1.1.1）为 AWR v3 格式，保留真实多产物副产物、流体与 Mekanism 化学品（11,454 实物材料、11,965 含标签节点、22,343 条规范配方、1,473 个大 SCC 节点）；
3. **S1–S4 大型工业整合包模拟图（256 普通 + 1 笔 S3 大数请求）**；
4. **6 类结构化压力图（108 普通请求）**。

## 运行档位（v2 玩家导向分层清单）

| 档位 | 请求数 | 默认预热 / 测量 | 覆盖范围与用途 |
| --- | ---: | --- | --- |
| `smoke` | 15 + 1 大数 | 0 / 1 | 4 类玩家场景、四套真实图（含 `wormgate`）、6 类 S1 结构图、工业 S1 与 1 笔大数普通 DAG，快速回归 |
| `player` | 34 + 5 大数 | 1 / 3 | 聚焦纯玩家高频场景（`player-*` 16+5）与五套真实图代表（18），日常玩家向专项调优 |
| `optimization`（默认） | 26 + 3 大数 | 1 / 3 | 冻结分级核心集：**P0**（13 普通 + 2 大数）、**P1**（8 普通 + 1 大数）、**P2**（5 护栏），正式受控对照 |
| `extended` | 86 + 6 大数 | 1 / 3 | 覆盖全部 4 类玩家场景（26+5）、五套真实图（32）、6 类 S3 结构图（12）、工业 S1/S3/S4（16+1） |
| `full` | 630 + 6 大数 | 0 / 1 | 全量正确性、成本、库存、余额与独立物理回放验收；性能曲线显式传 `--warmup 1 --repeats 3` |

冻结清单位于 `scripts/planner-stress/smoke-v2.json`、`player-v2.json`、`optimization-core-v2.json` 与 `optimization-v2.json`（保留 `*-v1.json` 供历史基线对照），固定 AWR 指纹、目标 ID、数量、库存、执行顺序与 `tier`（`P0 / P1 / P2`）标注。已知存在 FCO 墙钟双峰波动的 `industrial-pack-s3/warehouse/25963/1` 移出日常 `optimization` 核心计时集，保留在 `extended`（`P2`）与 `full` 中追踪。

## 玩家常见场景套件（26 普通 + 5 大数请求）

由 `scripts/planner-stress/player_scenarios.py` 生成（固定种子 `20261206`），输出标准 AWR v3 并附带独立可执行见证、独立非递增材料势能不可行证明与块级精确大数见证：

| 数据集 | 规模（物品 / 配方） | 对应玩家场景 | 覆盖库存与大数请求 |
| --- | ---: | --- | --- |
| `player-tech-tree-dag` | 1,545 / 1,237 | 第 1、2、3、4、11、12 章：跨层共享科技树、2/4/8 批次不整除、1,200 条无关目录噪声与局部简单单 | `raw-ready`、`mid-partial`（多层部分命中）、`one-short`（差一件缺料）、`empty-preview`（空库存预览）；另含 **4 笔大数**：超 `long` 多层 DAG（`2^63+17`）、中间量超 `long`（目标 `10^18` 上游溢出）、大数部分库存命中、大数精确缺料预览 |
| `player-sparse-alternatives` | 618 / 524 | 第 5、10 章：大型普通 DAG 中仅约 10% 关键节点含 2–4 条新旧机器/替代原料路线 + 400 条无关目录噪声 | `primary-ready`（高速优先路线）、`fallback-mix`（优先路线不足混合回退）、`all-short`（全路线势能不足） |
| `player-compression-dag` | 270 / 228 | 第 7、11.2 章：4 种金属 9:1 多级压缩/解压双向小循环嵌入普通科技树 + 200 条目录噪声 | `scattered-tiers`（跨压缩等级分散库存）、`cycle-no-seed`（循环缺初始材料）；另含 **1 笔大数**：超 `long` 级压缩解压混合转换（`2^63+9`） |
| `player-mixed-byproduct-tag` | 323 / 249 | 第 6、8 章：孤立无消费副产物、兄弟副产物协同复用、主产物部分现货、精确与标签模糊输入竞争 | `coop-stock`（副产物与标签联合满足 + 部分主产物现货）、`tag-short`（联合势能不足） |

## 核心与游戏端交互微测套件（`run_micro.py`）

离线 AWR 图无法直接表达游戏端导图、耐久降级链、容器返还、不消耗模具与 `CRAFT_LESS` 会话连续探测，这部分由统一微测入口 `scripts/planner-stress/run_micro.py` 驱动以下两套微测并输出分层对比报告：

- **`CommonOrdersBench.java`（22 项核心场景）**：保留原有 13 项普通链/缺料/中间库存探测微测，新增跨层菱形共享与批次取整（`diamond-shared-batch-*`）、无消费副产物链（`isolated-byproduct-chain-first`）、不消耗模具链（`reusable-tool-chain-first`）、耐久工具+容器返还链（`durability-container-chain-first`）、2,000 项无关目录局部单（`large-catalog-local-*`）、`CRAFT_LESS` 二分探测串（`craftless-bisect-series`）以及超 `long` 普通共享 DAG（`big-ordinary-dag-first`）。
- **`GamePlanConversionBench.java`（52 项游戏端场景）** 覆盖导图、转换、组合、倍率、模糊输入和副产物，还包括 4,096 项目录简单单与复用探测（`game-catalog-4096-*`）、空库存预览（`game-missing-preview-*`）、二分试探（`game-craftless-bisect`）、容器循环（`game-container-cycle-first`）、多层孤立副产物（`game-isolated-byproduct-chain-first`）、多目标连续下单（`game-multi-target-sequential`）、模糊木板输入（`game-fuzzy-multi-plank-first`）和大数预览（`game-exact-big-preview-*`）。

## 结构化压力图（108 请求）

由 `scripts/planner-stress/generate.py` 生成，固定种子 `20261106`、`20261107`，每类三档规模共 36 张图 × 3 种库存 = 108 请求（S1/S2 划为 `P1`，S3 极端对抗图划为 `P2` 次重要护栏，仅 `byproduct-mesh-s3/witness` 保留在 `P1`）：

| 图族 | S1 / S2 / S3 规模 | 核心压力 |
| --- | --- | --- |
| `layered` | 宽 8/16/32，深 6/12/20，每输出 4/6/8 路 | 跨层共享供应、奇数混合批量需求汇总与余数分配（最大 5,121 条配方） |
| `batch-frontier` | 24/96/256 路，目标量 257/1021/4093 | 离散批量组合与加权执行成本（含允许超产的精确 DP 最优解） |
| `tag-contention` | 8/24/64 个组件 | 零成本标签分流与直接消耗争用共享天然原料，叠加 1/3/5/7 批量路线 |
| `byproduct-mesh` | 宽 8/24/64，深度 3/6/10 | 兄弟副产物耦合、预存主产物时的库存分配与物理执行顺序 |
| `feedback-rings` | 4/12/32 个环，每环 4/16/32 状态 | 令牌守恒反馈环、催化返程与共享原料 1/7 批量竞争（最大 1,024 状态） |
| `exact-cover` | 18/36/72 元素，24/96/384 诱饵路线 | 有限原料下的二层联合产物精确覆盖与诱饵剪枝 |

三种库存：`witness`（按预置执行顺序的最大前缀缺口配料）、`buffered`（`witness` 翻倍）、`resource-cut`（削减原料使库存势能严格低于目标势能，独立证明不可行）。

## 大型工业整合包模拟（256 普通 + 1 大数请求）

由 `scripts/planner-stress/modpack.py` 生成（默认种子 `20261108`），在共享配方库内融合多路批量、联合产物、8 成员标签、9:1 压缩解压、炉渣回收 SCC 与 8 条催化启动生产线（S1–S3 划为 `P1`，超上限 S4 划为 `P2`）：

| 档位 | 工厂 × 材料 × 层级 | 实际物品 | 含标签节点 | 物理配方 | 联合产物配方 | 最大 SCC 节点 | 默认请求量 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | --- |
| S1 | 8 × 12 × 8 | 2,457 | 3,225 | 15,272 | 3,088 | 1,344 | 1, 4096 |
| S2 | 20 × 24 × 12 | 17,817 | 23,577 | 113,864 | 23,056 | 6,720 | 1, 4096 |
| S3 | 40 × 32 × 16 | 62,777 | 83,257 | 404,584 | 81,936 | 17,920 | 1, 4096（另附 `2^63+1` 量子计算机大数单） |
| S4 | 40 × 48 × 16 | 94,137 | 124,857 | 606,824 | 122,896 | 26,880 | 4096, 1000000 |

每档固定 8 个终端产品 × 2 个数量 × 4 种库存（`frontier`、`warehouse`、`cold-start`、`power-cut`）= 64 请求（S1–S4 共 256 请求，192 项已知可行、64 项独立能源势能不可行证明）。

## 准备输入与运行命令

环境要求：Python 3.10+、JDK 21、Gradle 构建依赖，以及可信的 [AW](https://github.com/AdUhTkJm/AW) `bench/awrlib.py` 与 `make_plan.py`（基线提交 `3aea21fdee948cba45ac38008f952319e1861790`）。

### 1. 生成冻结输入与真实基线清单

```powershell
$awrCorpus = 'recipes'
$awBench = 'build/planner-stress-reader'

foreach ($dataset in @('recipes-vanilla', 'recipes-small', 'recipes-nast', 'recipes-atm', 'recipes-wormgate')) {
    python "$awBench/make_plan.py" --dataset $dataset `
        --awr "$awrCorpus/$dataset.awr" --names "$awrCorpus/$dataset.names.tsv" `
        --out-dir build/planner-stress-baseline-plans `
        --seed 20260101 --targets 8 --amounts 1,100000
}

# 如需从星门归途 1.1.1 KubeJS 运行时导出重新生成 recipes-wormgate.{awr,names.tsv}：
# python scripts/planner-v3/wormgate/convert.py --source <kubejs-exported-dir> --awr-out recipes/recipes-wormgate

python scripts/planner-stress/player_scenarios.py --output build/planner-player-scenarios
python scripts/planner-stress/generate.py --output build/planner-stress-suite
python scripts/planner-stress/modpack.py --output build/planner-modpack-universal --scales 1 2 3
python scripts/planner-stress/modpack.py --output build/planner-modpack-s4-inputs --scales 4
```

### 2. 工具链自检、微测与离线基准运行

```powershell
# Gradle 按测试类分配到独立 JVM，默认每 4 个可见处理器分配 1 个进程，最少 1 个、最多 4 个。
.\gradlew.bat test
.\gradlew.bat test --rerun -PtestForks=1
.\gradlew.bat test --rerun -I scripts/planner-v3/adaptive-tests.init.gradle

# Python 工具链自检
python scripts/planner-stress/test_player_scenarios.py --awrlib "$awBench/awrlib.py"
python scripts/planner-stress/test_workloads.py --awrlib "$awBench/awrlib.py"
python scripts/planner-stress/test_performance.py
python scripts/planner-stress/test_profiles.py
python scripts/planner-stress/test_modpack.py --awrlib "$awBench/awrlib.py"
python scripts/planner-stress/test_micro.py
python scripts/awr-benchmark/test_adapter.py --awrlib "$awBench/awrlib.py"
python scripts/planner-v3/test_solver_tools.py
python scripts/planner-v3/wormgate/test_model.py

$plannerBenchArgs = @(
    '--suite', 'build/planner-player-scenarios', 'build/planner-stress-suite', 'build/planner-modpack-universal', 'build/planner-modpack-s4-inputs',
    '--awrlib', "$awBench/awrlib.py",
    '--corpus-dir', $awrCorpus,
    '--baseline-plans', 'build/planner-stress-baseline-plans',
    '--java-home', 'C:/JAVA/jdk-21'
)

# 快速正确性检查，按游戏预算与放宽预算各跑 630+6 笔，显式参数也覆盖 S4。
python scripts/planner-stress/run.py @plannerBenchArgs --planner v3 --profile smoke --jobs 4 --output build/planner-compare/smoke
$limits = @('--jvm-arg=-Dthunderbolt.maxReachablePlanningWork=65536',
            '--jvm-arg=-Dthunderbolt.maxCraftSearchWork=262144')
$expanded = @('--jvm-arg=-Dthunderbolt.maxReachablePlanningWork=2000000',
              '--jvm-arg=-Dthunderbolt.maxCraftSearchWork=2000000')
python scripts/planner-stress/run.py @plannerBenchArgs --planner v3 --profile full --jobs 4 @limits --output build/planner-compare/full-default
python scripts/planner-stress/run.py @plannerBenchArgs --planner v3 --profile full --jobs 4 @expanded --output build/planner-compare/full-expanded

# 严格逐笔核对。放宽档使用 @expanded 和对应的两个结果目录。
python scripts/planner-stress/run.py @plannerBenchArgs --planner v3 --profile full --jobs 1 @limits --output build/planner-compare/serial-default
python scripts/planner-stress/verify_serial.py build/planner-compare/serial-default build/planner-compare/full-default

# 只迭代普通 V3 时，冻结一次 V2，后续每轮指定新的 V3 输出目录。
python scripts/planner-stress/run.py @plannerBenchArgs --profile optimization --planner v2 --skip-big `
    --freeze-v2 --output build/planner-compare/fixed-v2
python scripts/planner-stress/run.py @plannerBenchArgs --profile optimization --planner v3 --skip-big `
    --reuse-v2 build/planner-compare/fixed-v2/summary.json --output build/planner-compare/iteration-1

# 日常普通单交错对照。去掉 --skip-big 即可同时检查共用的大数规划器。
python scripts/planner-stress/run.py @plannerBenchArgs --profile extended --interleave --skip-big --output build/planner-compare/hot
python scripts/planner-stress/run.py --project build/planner-compare/hot/v3/summary.json `
    --compare build/planner-compare/hot/v2/summary.json --output build/planner-compare/hot-reports

# 终版复核，固定 P-core 亲和性后顺序执行。每一侧各保留两组原始采样。
foreach ($side in @('a1', 'b1', 'b2', 'a2')) {
    $planner = if ($side.StartsWith('a')) { 'v2' } else { 'v3' }
    python scripts/planner-stress/run.py @plannerBenchArgs --profile extended --jobs 1 --planner $planner `
        --output "build/planner-compare/$side"
    if ($LASTEXITCODE -ne 0) { throw "检查 $side 的原始结果" }
}
foreach ($pair in @(1, 2)) {
    python scripts/planner-stress/run.py --project "build/planner-compare/b$pair/summary.json" `
        --compare "build/planner-compare/a$pair/summary.json" --output "build/planner-compare/reports-$pair"
}

# 微测，日常快速筛查与标准独立 JVM 对照。
python scripts/planner-stress/run_micro.py --suite all --java-home C:/JAVA/jdk-21 --quick --output build/planner-compare/micro-quick
python scripts/planner-stress/run_micro.py --suite all --java-home C:/JAVA/jdk-21 --output build/planner-compare/micro-before
python scripts/planner-stress/run_micro.py --suite all --java-home C:/JAVA/jdk-21 --output build/planner-compare/micro-after `
    --compare build/planner-compare/micro-before/micro-summary.json
```

- **正确性**。用 `--jobs 4` 让普通单共享请求线程池，按冻结顺序写出每轮结果。相同 JVM 参数的数据集共用进程，配方数达到 10 万的图独占加载和请求执行窗口，S4 单独使用 6 GiB 堆。每笔请求独立创建会话、绑定截止时间、计量线程分配并校验回放。成本或缺料预览有变化时，用相同预算加 `--jobs 1 --dataset <名称>` 复查。可选降本阶段也受墙钟限制。
- **逐笔核对**。`verify_serial.py` 读取同一规划器的两份单轮 `full` 结果，核对输入、源码、夹具、预算、请求顺序、分类及普通和大数 JSONL。只排除计时、分配量、诊断计数和尝试轨迹，保留求解路径、执行向量、库存、缺料、成本、认证、回放和程序分块。发现差异时列出请求及字段，返回非零退出码。
- **固定 V2 基线**。保留同一目录下的 `summary.json` 和成功冻结后生成的 `v2-baseline.json`。复用前校验汇总摘要、请求顺序、图与库存指纹、元数据、校验器、夹具、依赖、JDK、JVM 设置和源码。仅普通单时，源码边界覆盖 Gradle 配置及主 Java 源码中除 `planner/CraftPlannerV3.java` 和 `planner/V3*.java` 以外的文件。带大数时，`BigCraftingPlanner` 会调用 `V3BigTemplate`，因此校验完整源码树。基线出现超时、无效结果或未认证大数时需重新冻结。日常对照在 `comparison.md` 和 `acceptance.json` 标注复用，最高为 `REVIEW`，终版按独立 JVM A/B/B/A 重测。
- **日常对照**。`--interleave` 在同一 JVM 内加载一次图，每轮每笔各跑一次 V2、V3。相邻请求和同一请求的相邻轮次交换先后，至少预热一轮。`v2/`、`v3/` 各有独立 JSONL 和汇总，`pair_position` 记录顺序，根目录保存对比。大数控制单每轮只执行一次，双方引用同一组回放结果。`--skip-big` 默认关闭，显式开启会在汇总和对比中标明缺少大数覆盖。并行、共享 JVM 和跳过大数的运行均保留正确性门禁，最高结论为 `REVIEW`。
- **离线切片**。`--project` 读取完整 `extended` 的 `summary.json`，按冻结清单重新选择库存、请求、Tier 和场景，重算分层、图族、V3 路径与状态。输出目录下的 `player/`、`optimization/`、`extended/` 各含 `summary.json` 和 `summary.md`。加 `--compare` 后各自生成 `comparison.json`、`comparison.md`、`acceptance.json`。双方必须具有相同输入、计时设置和覆盖范围。切片保留原测量的预热顺序与样本统计，`projected_from` 标明来源。`smoke` 的六笔 S1 结构单须独立运行。
- **正式计时**。保留每个数据集独立的 JVM、完整大数单和 A/B/B/A 顺序。两份配对报告分别检查各轮门禁，跨轮统计应逐请求合并原始测量样本后取中位数，再按 Tier 求和。单档复核可以直接使用 `--profile player` 或 `--profile optimization` 和同档 `--compare`。
- **微测**。`--quick` 默认每套一个独立 JVM，两套并发，仍测量 74 个场景，每场景 15 批。核心和游戏端预热均至少 500 ms，分别至少 10、12 批，单批上限分别为 5,000、1,000 次操作。可用 `--runs 2` 增加独立重复。快速结果只与同版快速采样协议比较，最高为 `REVIEW`。标准模式串行运行两套，每套默认两轮，使用原批量，预热后分别额外丢弃 10、12 批，统计后续 15 批。

### 3. 资源额度与准备缓存

- 普通数据集默认使用 `-Xmx3g -Xss16m`，串行计时固定 `-XX:ActiveProcessorCount=1`，并行检查按工作线程数加 2 设置可见处理器数（上限为主机逻辑处理器数），图遍历与搜索预算各 `2,000,000`，单请求协作截止时间 `10` 秒；S4 自动追加 `-Xmx6g` 与 `8,000,000` 图遍历预算。可通过 `--jvm-arg=-Dthunderbolt.<属性>=<值>` 覆盖。
- 超 `long` 执行恢复的模板搜索单独使用 `thunderbolt.maxBigTemplateSearchWork`，默认及上限为 `20,000,000`。[大数执行恢复与验证](big-order-recovery.zh-CN.md)
- 准备缓存位于 `build/planner-stress-cache/`：每轮校验输入、见证和规范化文件内容的 SHA-256。验证逻辑独立于调度与报告。外部依赖类路径、主源码及微测和 AWR 夹具分层缓存，夹具随主源码、依赖或 JDK 变化重新编译。
- 每个规划器实测后输出 `summary.json` / `.md`（含 Tier 与 Family 汇总）、`performance/performance.json` / `.md`。运行根目录的 `timing.json` 记录准备、类路径、普通单、大数单和报告耗时。传入 `--compare` 时额外输出 `comparison.json` / `.md` 与分层验收报告 `acceptance.json`。

### 4. 第二轮实测

Windows、Core i7-13650HX（20 个逻辑处理器）、16 GiB 内存、Temurin 21.0.11。计时从进程启动到退出，分段取自 `timing.json`。除注明的编译和预热外，使用已命中的依赖、主源码与输入缓存。各组按顺序运行。

#### 快速微测

原始全量 `--quick` 墙钟 175.80 秒，两轮核心合计 35.38 秒、游戏端合计 139.90 秒。按原始 JSONL 的 `ns × operations` 还原测量时间合计 17.40 秒，预热时间下限为 74 秒。两套均使用 `-Xms3g -Xmx3g -Xbatch -XX:ActiveProcessorCount=1`。

将新旧进程限制在逻辑处理器 2、4，逐场景取每个 JVM 的 15 批中位数。跨 JVM 变异系数为两次中位数的样本标准差除以均值，批内波动按每轮 15 批的中位绝对偏差除以中位数计算。下表报告各场景的中位值。

| 方案 | 全部 74 项墙钟 s | 跨 JVM 变异系数 | 批内相对偏差 |
| --- | ---: | ---: | ---: |
| 原版两轮串行 | 165.97，含夹具编译 5.46 | 1.90% | 1.38% |
| 200 ms、至少 6 批，两套并发 | 58.62、57.65 | 9.21% | 7.78% |
| 保留 500 ms 和原预热批数，两套并发 | 58.34、64.67 | 5.42% | 1.72% |

保留最后一组。两次单轮的平均墙钟为 61.51 秒，与旧版的场景耗时 Spearman 秩相关系数为 0.970，74 项中有 70 项的分配量中位数偏差在 256 B 内。两套 JVM 同时运行时进程工作集合计峰值约 1.86 GiB，串行时约 1.04 GiB。快速档适合定位明显变化，3% 时间门禁使用标准模式复核。

#### 全量回放与并发度

放宽档使用两个 2,000,000 的预算和 10 秒截止时间。进程树 CPU 秒数除以墙钟得到平均占用逻辑核数。工作集峰值取各 JVM 的 Windows PeakWorkingSet 最大值，GC 暂停取 GC 日志最大值。

| jobs | 墙钟 s | 普通单 s | 大数 s | 平均核数 | 峰值 MiB | 最长 GC 暂停 ms | 对串行有差异的请求数 |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 4 | 83.28 | 73.51 | 7.05 | 5.11 | 2,310 | 101 | 10 |
| 6 | 83.42 | 71.72 | 8.96 | 7.11 | 2,420 | 72 | 12 |
| 8 | 76.69 | 63.52 | 10.18 | 8.24 | 3,712 | 117 | 15 |
| 10 | 71.51 | 56.47 | 11.50 | 9.22 | 3,297 | 71 | 11 |

原版 `full` 默认档、放宽档的 49 个普通 JVM 和 3 个大数 JVM 串行运行分别耗时 68.07、271.27 秒。两档各核对 630+6 笔。默认档原版 4 worker 有 5 笔缺料预览差异及 1 笔大数程序分块差异，S3 大数单在串行和并行均为 `unverified`。放宽档原版 4 worker 有 7 笔缺料预览和 3 笔可行方案差异。例如工业 S1 的 `frontier/1030/4096` 在串行和并行分别完成 32、10 次降本探测，执行成本分别为 1,493,511、1,790,697。补料细化受 100 ms 墙钟限制，降本探测还有 500 ms 停滞限制。逐笔验收以原始结果为准。

放宽档 4 worker 的 S2、S3、S4 加载分别占 0.21、0.51、0.83 秒。大数已合并为一个 JVM，S3 一单求解占 5.76 秒，其余五单合计约 0.1 秒。10 worker 时该单用时 9.97 秒。保留大图排空窗口、S4 独立 6 GiB JVM 和大数串行执行。

沿用原调度的最终 4 worker 复测，默认档墙钟 24.07 → 21.27 秒，放宽档 83.28 → 104.84 秒。与本轮串行基线逐笔核对，两档分类、回放状态和大数认证状态一致。默认档有 5 笔缺料和 1 笔程序分块差异，放宽档有 8 笔缺料、4 笔可行方案成本和 1 笔程序分块差异，严格等价检查未通过。上述时间反映同一调度的运行波动。

#### JUnit 长尾

`gradlew test --rerun` 原版 4、6、8 fork 的墙钟分别为 51.84、46.86、48.03 秒。下表按各自测试报告列出最慢 10 类，单位为秒。

| 顺位 | 4 fork | 6 fork | 8 fork |
| ---: | --- | --- | --- |
| 1 | CpSatPetriRefinementTest 28.31 | CpSatPetriRefinementTest 29.29 | CpSatPetriRefinementTest 28.57 |
| 2 | CraftPlannerV2Test 14.68 | CraftPlannerV2Test 14.85 | CraftPlannerV2Test 15.98 |
| 3 | IndexedCellConservationStressTest 11.04 | IndexedCellConservationStressTest 8.57 | IndexedCellConservationStressTest 12.03 |
| 4 | UnitMaterialFlowTest 7.39 | MaterialDagSupplyTest 7.67 | ThunderboltCraftingPlanSummaryTest 8.11 |
| 5 | ThunderboltCraftingPlanSummaryTest 6.19 | ThunderboltCraftingPlanSummaryTest 6.98 | PlannedInputDispatchTest 7.75 |
| 6 | MaterialDagSupplyTest 4.61 | UnitMaterialFlowTest 6.56 | UnitMaterialFlowTest 7.37 |
| 7 | CommonInputFlowTest 3.29 | CommonInputFlowTest 4.07 | CpSatSparseDagTest 5.48 |
| 8 | WideOrdinaryAllocationTest 2.69 | CpSatSparseDagTest 3.07 | CommonInputFlowTest 4.55 |
| 9 | ReplenishmentContractTest 1.90 | WideOrdinaryAllocationTest 2.50 | MaterialDagSupplyTest 4.15 |
| 10 | MaterialDagReplayCancellationTest 1.76 | MaterialDagReplayTest 2.30 | WideOrdinaryAllocationTest 3.08 |

Petri 小网测试按同一随机序列生成 50 个样本，每个样本独立执行原请求和补料请求，再分别进行穷举回放。工作线程上限为每个 fork 可见处理器数与 4 中的较小值。4 fork 热缓存复测整套 46.01 秒，测试类 9.62 秒。保留原 fork 默认值。计时组均跳过 5 项可选契约，另用 ExtendedAE Plus 1.6.4.1、NeoEcoAE 21.2.17 和 Useless Mod 2.4.6.3 补齐后，2,154 项全部通过，墙钟 52.42 秒。

#### 日常对照与独立校验

| 任务 | 原墙钟 s | 新墙钟 s | 本次输入和核对结果 |
| --- | ---: | ---: | --- |
| `optimization --skip-big` | 105.96 | 60.93 | 26 笔，预热 1 轮、测量 3 轮。原 V2 55.73 秒、V3 50.23 秒。首次另付冻结 V2 的 55.83 秒，复用时含校验和对比，结论 `REVIEW` |
| 独立性校验 | 213.67 | 91.76 | 放宽档 630 笔，1 → 6 worker，8 个 V2 入口受阻，416 笔可行、214 笔缺料 |
| 补料探测 | 92.48 | 31.48 | 同一放宽档串行结果，1 → 4 worker，253 行 CSV 完全一致，表中只计运行，双方单独编译约 1.96 秒 |
| ExecutionOracle | 20.18 | 3.17 | 1,284 笔，旧命令含 17.39 秒编译 |
| TagOracle | 12.01 | 4.65 | 1,792 笔，旧命令含 7.46 秒编译 |
| 上述两套一起运行 | 32.19 | 5.85 | 两套独立 JVM 并行，输出逐字节一致。主源码已缓存、首次编译三套夹具时合计 8.10 秒 |
| QuantityOracle | 7.65 | 2.64 | `emit 0 8` 和 `check` 共 32 笔，旧命令含 6.06 秒编译。两次图文件及 Z3 报告相同，工作计数和轨迹有差异。独立求界约 2 秒另计 |

[独立校验命令与采样范围](../scripts/planner-v3/README.md)

## 分类判定与分层验收口径

| 分类 | 含义 |
| --- | --- |
| `solved` | 返回可行，且库存、配方身份、加权成本、物料余额及独立物理执行回放全部通过 |
| `missed-known-feasible` | 存在可执行见证但规划返回缺料（单独保留 `budget_exhausted` 标记） |
| `certified-shortage` | 外部势能或能源证明不可行，规划亦返回缺料（大数不可行须同时报告非空缺料清单） |
| `missing` | 真实配方图返回缺料（无外部不可行证明） |
| `false-positive` / `invalid` | 违背不可行证明，或出现库存、配方、成本、余额、空缺料清单错误（运行器直接报错退出） |
| `replay-inconclusive` / `replay-failed` | 声称可行但当前独立回放未通过或触及回放上限 |
| `unverified` | 大数规划器未完成验证，该单单独列出并进入复核 |
| `timeout` / `error` | 触发协作截止时间或抛出异常 |

**分层验收与比较规则**（完整策略见 [后续整体优化方向与验收标准](tbv2-optimization-roadmap-and-acceptance.zh-CN.md)）：
1. **全 Tier 正确性零妥协**：零 `invalid` / `false-positive` / `error` / `replay-inconclusive` / `replay-failed`；禁止求解数下降、新增 `timeout` 或执行成本恶化。
2. **P0（核心玩家常见场景）**：须有可测量净收益（耗时或分配改善超过误差带），单项与汇总在误差带（耗时 `±3%` 或 `0.25 ms`、微测 `0.10 µs`；分配 `±2%` 或 `16 KiB`、微测 `256 B`）内**零退步**。
3. **P1（中后期复杂整合包与中等结构图）**：误差带内**无退步**（单项耗时 `≤ +3%`、分配 `≤ +2%`；汇总耗时 `≤ +2%`、分配 `≤ +1.5%`）。
4. **P2（次重要 / 极端人工对抗图与超上限 S4）**：正确性零退步，性能允许少量可控退步（单项耗时 `≤ +8%`、汇总 `≤ +5%`；单项分配 `≤ +5%`、汇总 `≤ +3%`）。
5. 正式性能对照保持 `--jobs 1`、关闭 JFR 且串行执行，使用独立 JVM 的 **A/B/B/A** 顺序并在固定 P-core 亲和性下消除系统波动；`--profile full --jobs 4` 仅用于全量正确性筛查，并行下的分类或成本差异须在 `--jobs 1` 下串行复核。

## 套件文件索引

| 路径 | 用途 |
| --- | --- |
| `scripts/planner-stress/player_scenarios.py` | 4 类玩家常见场景 AWR v3 生成器、独立见证、势能不可行证明与 5 笔多样化大数请求 |
| `scripts/planner-stress/generate.py` | 6 类结构化压力图、AWR v3、见证、势能证明与精确 DP |
| `scripts/planner-stress/modpack.py` | S1–S4 工业整合包共享配方库、见证与能源不足证明 |
| `scripts/planner-stress/run.py` | 多档联合运行、指纹校验、缓存复用、统计、`--compare` 与 P0/P1/P2 分层验收门禁 |
| `scripts/planner-stress/verify_serial.py` | 对照单轮串行与并行全量 JSONL，列出差异请求和字段 |
| `scripts/planner-stress/run_micro.py` | `CommonOrdersBench` 与 `GamePlanConversionBench` 统一运行与分层对比门禁 |
| `scripts/planner-stress/performance.py` | 规模增长、慢查询、线程分配排行与阶段计时报告 |
| `scripts/planner-stress/profiles.py` | 档位定义、v2 分层冻结清单加载、Tier 推断与准备缓存逻辑 |
| `scripts/planner-stress/*-v2.json` | 面向玩家常见场景的 `smoke / player / optimization / extended` v2 分层冻结清单 |
| `scripts/planner-stress/test_*.py` | 玩家场景、结构图、工业库、微测、性能统计与分层门禁单元测试 |
| `scripts/awr-benchmark/AwrBench.java` | 公共规划调用、原图余额校验、物理执行回放与线程分配计量 |
| `scripts/awr-benchmark/AwrBigBench.java` | 超 `long` 精确规划（`BigCraftingPlanner.plan`）独立入口、重复/整单块级见证校验、大数缺料与块序批量物理回放 |
| `scripts/awr-benchmark/CommonOrdersBench.java` | 核心常见订单、菱形共享、孤立副产物、工具/耐久/容器、大目录、CRAFT_LESS 与大数 DAG 微测夹具 |
| `scripts/awr-benchmark/GamePlanConversionBench.java` | 游戏端 `FastCraftingPlanner.tryAttempt`、大目录、缺料预览、CRAFT_LESS、耐久工具与计划转换微测夹具 |
| `scripts/awr-benchmark/MaterialFootprintBench.java` | 材料等价索引（`MaterialFootprintIndex`）独立构建微测夹具 |
| `scripts/awr-benchmark/TestAwrBench.java` | Java 适配器与回放独立测试 |

相关文档：
- [TB v2 后续整体优化方向、玩家场景与验收标准](tbv2-optimization-roadmap-and-acceptance.zh-CN.md)
- [TB v2 规划器优化汇总报告（2026-12-11）](tbv2-optimization-final-summary.zh-CN.md)
- [TB v2 规划器优化对比报告（`alpha` vs 2026-12-05）](v2-solver-optimization-benchmark.zh-CN.md)
