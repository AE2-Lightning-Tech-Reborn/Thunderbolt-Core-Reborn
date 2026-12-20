# TB v2 和 TB v3 规划器测试套件

用 `smoke` 快速检查求解和回放，用 `player` 比较常见合成订单的成功率、成本和耗时。首次运行请先[准备输入](#准备输入与运行指南)，已有数据可直接使用[抽测命令](#抽测命令)。

| 使用场景 | 选择方式 | 默认值 |
| --- | --- | --- |
| 游戏内的天枢控制器 | [CPU 算法选择](README.md#规划器选择) | 新设备选 TB v3，已有设备读取存档 |
| `run.py` 普通请求 | `--planner v2` 或 `--planner v3` | TB v2 对照组 |
| `run.py` 超出 `long` 的大数请求 | `--jvm-arg=-Dthunderbolt.experimentalPlannerV3=false` 可关闭 V3 大数模板 | 开启 V3 模板 |
| `run_micro.py` 核心和游戏端微测 | 为测试进程设置 `JAVA_TOOL_OPTIONS=-Dthunderbolt.experimentalPlannerV3=false` 可测 TB v2 | TB v3 |

`--planner` 仅选择普通请求的求解器。对照两版时，大数请求默认共用同一设置。AWR v1 和 AWR v3 指配方文件格式。

完整离线输入由以下四部分组成，共 **630 笔普通请求 + 6 笔大数请求**：
1. **4 类玩家常见场景图（26 普通 + 5 大数请求）**：直接映射 [玩家实际合成场景](tbv2-optimization-roadmap-and-acceptance.zh-CN.md#2-玩家实际游玩中的合成场景) 第 2.1–2.12 节，作为 `P0` 核心优化门禁；
2. **`vanilla / small / nast / atm / wormgate` 五套真实整合包配方图（240 普通请求）**：其中 `recipes-wormgate`（星门归途 1.1.1）为 AWR v3 格式，保留真实多产物副产物、流体与 Mekanism 化学品（11,454 实物材料、11,965 含标签节点、22,343 条规范配方、1,473 个大 SCC 节点）；
3. **S1–S4 大型工业整合包模拟图（256 普通 + 1 笔 S3 大数请求）**；
4. **6 类结构化压力图（108 普通请求）**。

## 运行档位

| 档位 | 请求数 | 默认预热 / 测量 | 覆盖范围与用途 |
| --- | ---: | --- | --- |
| `smoke` | 15 + 1 大数 | 0 / 1 | 4 类玩家场景、四套真实图（含 `wormgate`）、6 类 S1 结构图、工业 S1 与 1 笔大数普通 DAG，快速回归 |
| `player` | 34 + 5 大数 | 1 / 3 | 聚焦纯玩家高频场景（`player-*` 16+5）与五套真实图代表（18），日常玩家向专项调优 |
| `optimization`（默认） | 26 + 3 大数 | 1 / 3 | 冻结分级核心集：**P0**（13 普通 + 2 大数）、**P1**（8 普通 + 1 大数）、**P2**（5 护栏），正式受控对照 |
| `extended` | 86 + 6 大数 | 1 / 3 | 覆盖全部 4 类玩家场景（26+5）、五套真实图（32）、6 类 S3 结构图（12）、工业 S1/S3/S4（16+1） |
| `full` | 630 + 6 大数 | 0 / 1 | 全量正确性、成本、库存、余额与独立物理回放验收；性能曲线显式传 `--warmup 1 --repeats 3` |

冻结清单位于 `scripts/planner-stress/smoke-v2.json`、`player-v2.json`、`optimization-core-v2.json` 与 `optimization-v2.json`（保留 `*-v1.json` 供历史基线对照），固定 AWR 指纹、目标 ID、数量、库存、执行顺序与 `tier`（`P0 / P1 / P2`）标注。`player` 与 `optimization` 均为 `extended` 的真子集，可通过 `--project` 从单次 `extended` 测量直接离线切片。已知存在 FCO 墙钟双峰波动的 `industrial-pack-s3/warehouse/25963/1` 移出日常 `optimization` 核心计时集，保留在 `extended`（`P2`）与 `full` 中追踪。

## 数据集构成

### 1. 玩家常见场景套件（26 普通 + 5 大数请求）

由 `scripts/planner-stress/player_scenarios.py` 生成（固定种子 `20261206`），输出标准 AWR v3 并附带独立可执行见证、独立非递增材料势能不可行证明与块级精确大数见证：

| 数据集 | 规模（物品 / 配方） | 对应玩家场景 | 覆盖库存与大数请求 |
| --- | ---: | --- | --- |
| `player-tech-tree-dag` | 1,545 / 1,237 | 第 1、2、3、4、11、12 章：跨层共享科技树、2/4/8 批次不整除、1,200 条无关目录噪声与局部简单单 | `raw-ready`、`mid-partial`（多层部分命中）、`one-short`（差一件缺料）、`empty-preview`（空库存预览）；另含 **4 笔大数**：超 `long` 多层 DAG（`2^63+17`）、中间量超 `long`（目标 `10^18` 上游溢出）、大数部分库存命中、大数精确缺料预览 |
| `player-sparse-alternatives` | 618 / 524 | 第 5、10 章：大型普通 DAG 中仅约 10% 关键节点含 2–4 条新旧机器/替代原料路线 + 400 条无关目录噪声 | `primary-ready`（高速优先路线）、`fallback-mix`（优先路线不足混合回退）、`all-short`（全路线势能不足） |
| `player-compression-dag` | 270 / 228 | 第 7、11.2 章：4 种金属 9:1 多级压缩/解压双向小循环嵌入普通科技树 + 200 条目录噪声 | `scattered-tiers`（跨压缩等级分散库存）、`cycle-no-seed`（循环缺初始材料）；另含 **1 笔大数**：超 `long` 级压缩解压混合转换（`2^63+9`） |
| `player-mixed-byproduct-tag` | 323 / 249 | 第 6、8 章：孤立无消费副产物、兄弟副产物协同复用、主产物部分现货、精确与标签模糊输入竞争 | `coop-stock`（副产物与标签联合满足 + 部分主产物现货）、`tag-short`（联合势能不足） |

### 2. 核心与游戏端交互微测套件（`run_micro.py`，共 74 项）

离线 AWR 图无法直接表达游戏端导图、耐久降级链、容器返还、不消耗模具与 `CRAFT_LESS` 会话连续探测，由统一入口 `scripts/planner-stress/run_micro.py` 驱动以下两套微测并输出分层对比报告：

- **`CommonOrdersBench.java`（22 项核心场景）**：13 项基础普通链/缺料/中间库存探测微测 + 跨层菱形共享与批次取整（`diamond-shared-batch-*`）、无消费副产物链（`isolated-byproduct-chain-first`）、不消耗模具链（`reusable-tool-chain-first`）、耐久工具+容器返还链（`durability-container-chain-first`）、2,000 项无关目录局部单（`large-catalog-local-*`）、`CRAFT_LESS` 二分探测串（`craftless-bisect-series`）以及超 `long` 普通共享 DAG（`big-ordinary-dag-first`）。
- **`GamePlanConversionBench.java`（52 项游戏端场景）**：覆盖导图、转换、组合、倍率、模糊输入和副产物，以及 4,096 项目录简单单与复用探测（`game-catalog-4096-*`）、空库存预览（`game-missing-preview-*`）、二分试探（`game-craftless-bisect`）、容器循环（`game-container-cycle-first`）、多层孤立副产物（`game-isolated-byproduct-chain-first`）、多目标连续下单（`game-multi-target-sequential`）、模糊木板输入（`game-fuzzy-multi-plank-first`）和大数预览（`game-exact-big-preview-*`）。

### 3. 结构化压力图（108 请求）

由 `scripts/planner-stress/generate.py` 生成（固定种子 `20261106`、`20261107`，36 张图 × 3 种库存 = 108 请求；S1/S2 为 `P1`，S3 为 `P2` 护栏，仅 `byproduct-mesh-s3/witness` 保留为 `P1`）：

| 图族 | S1 / S2 / S3 规模 | 核心压力 |
| --- | --- | --- |
| `layered` | 宽 8/16/32，深 6/12/20，每输出 4/6/8 路 | 跨层共享供应、奇数混合批量需求汇总与余数分配（最大 5,121 条配方） |
| `batch-frontier` | 24/96/256 路，目标量 257/1021/4093 | 离散批量组合与加权执行成本（含允许超产的精确 DP 最优解） |
| `tag-contention` | 8/24/64 个组件 | 零成本标签分流与直接消耗争用共享天然原料，叠加 1/3/5/7 批量路线 |
| `byproduct-mesh` | 宽 8/24/64，深度 3/6/10 | 兄弟副产物耦合、预存主产物时的库存分配与物理执行顺序 |
| `feedback-rings` | 4/12/32 个环，每环 4/16/32 状态 | 令牌守恒反馈环、催化返程与共享原料 1/7 批量竞争（最大 1,024 状态） |
| `exact-cover` | 18/36/72 元素，24/96/384 诱饵路线 | 有限原料下的二层联合产物精确覆盖与诱饵剪枝 |

三种库存：`witness`（按预置执行顺序的最大前缀缺口配料）、`buffered`（`witness` 翻倍）、`resource-cut`（削减原料使库存势能严格低于目标势能，独立证明不可行）。

### 4. 大型工业整合包模拟（256 普通 + 1 大数请求）

由 `scripts/planner-stress/modpack.py` 生成（默认种子 `20261108`），融合多路批量、联合产物、8 成员标签、9:1 压缩解压、炉渣回收 SCC 与 8 条催化启动生产线（S1–S3 为 `P1`，超上限 S4 为 `P2`）：

| 档位 | 工厂 × 材料 × 层级 | 实际物品 | 含标签节点 | 物理配方 | 联合产物配方 | 最大 SCC 节点 | 默认请求量 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | --- |
| S1 | 8 × 12 × 8 | 2,457 | 3,225 | 15,272 | 3,088 | 1,344 | 1, 4096 |
| S2 | 20 × 24 × 12 | 17,817 | 23,577 | 113,864 | 23,056 | 6,720 | 1, 4096 |
| S3 | 40 × 32 × 16 | 62,777 | 83,257 | 404,584 | 81,936 | 17,920 | 1, 4096（另附 `2^63+1` 量子计算机大数单） |
| S4 | 40 × 48 × 16 | 94,137 | 124,857 | 606,824 | 122,896 | 26,880 | 4096, 1000000 |

每档固定 8 个终端产品 × 2 个数量 × 4 种库存（`frontier`、`warehouse`、`cold-start`、`power-cut`）= 64 请求（S1–S4 共 256 请求，192 项已知可行、64 项独立能源势能不可行证明）。

## 准备输入与运行指南

环境要求：Python 3.10+、JDK 17、Gradle 构建依赖，以及可信的 [AW](https://github.com/AdUhTkJm/AW) `bench/awrlib.py` 与 `make_plan.py`（基线提交 `3aea21fdee948cba45ac38008f952319e1861790`）。

### 1. 准备冻结输入与真实基线清单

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

### 2. 单元测试与工具链自检

```powershell
# Gradle JUnit（按测试类分配到独立 JVM，默认最多 4 fork；-PtestForks=1 回退串行）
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
```

### 3. 离线基准与微测常用运行模式

| 模式 | 典型命令参数 | 用途 | 门禁上限 |
| --- | --- | --- | --- |
| 快速回归 / 正确性筛查 | `--profile smoke/full --jobs 4` | 共享请求线程池快速跑通 15+1 或 630+6 正确性与回放（S4 仍独占 6 GiB JVM） | `REVIEW`（差异单须 `--jobs 1` 复核） |
| 复用固定 V2 基线 | `--freeze-v2` / `--reuse-v2`（可配 `--skip-big`） | 连续多轮迭代 V3 时冻结一次 V2 基线，自动校验源码边界/输入/配置一致 | `REVIEW` |
| 日常热交错对照 | `--profile extended --interleave`（可配 `--skip-big`） | 单热 JVM 内加载一次图，相邻请求/轮次交换 V2/V3 顺序并校验 `pair_position` | `REVIEW` |
| 三档离线切片 | `--project <extended/summary.json> [--compare ...]` | 从一次完整 `extended` 测量直接切出 `player / optimization / extended` 三份独立报告 | 继承源测量口径 |
| 快速微测 | `run_micro.py --quick` | 默认两套并发独立 JVM（各 1 轮，保留 500 ms 预热），仅限同协议快速对比 | `REVIEW` |
| **正式验收门禁** | `--jobs 1` 独立 JVM A/B/B/A + 标准 `run_micro.py` | 固定 P-core 亲和性、关闭 JFR、完整大数单与独立 JVM 隔离 | **`PASS`** |

### 抽测命令

将 `JAVA_HOME` 指向 JDK 21。如果输入文件已经生成，直接从仓库根目录在同一个 PowerShell 窗口中运行下面两段命令。

```powershell
$awrCorpus = 'recipes'
$awBench = 'build/planner-stress-reader'
$plannerBenchArgs = @(
    '--suite', 'build/planner-player-scenarios', 'build/planner-stress-suite', 'build/planner-modpack-universal', 'build/planner-modpack-s4-inputs',
    '--awrlib', "$awBench/awrlib.py",
    '--corpus-dir', $awrCorpus,
    '--baseline-plans', 'build/planner-stress-baseline-plans',
    '--java-home', $env:JAVA_HOME
)
$limits = @('--jvm-arg=-Dthunderbolt.maxReachablePlanningWork=65536',
            '--jvm-arg=-Dthunderbolt.maxCraftSearchWork=262144')
$expanded = @('--jvm-arg=-Dthunderbolt.maxReachablePlanningWork=2000000',
              '--jvm-arg=-Dthunderbolt.maxCraftSearchWork=2000000')
```

`smoke` 交错运行两版。`player` 用独立进程先跑 TB v2，再用 TB v3 对照。两组命令均采用游戏默认的图遍历和搜索上限。

```powershell
python scripts/planner-stress/run.py @plannerBenchArgs @limits --profile smoke --interleave --repeats 3 `
    --output build/planner-compare/smoke
python scripts/planner-stress/run.py @plannerBenchArgs @limits --profile player --planner v2 `
    --output build/planner-compare/player-v2
python scripts/planner-stress/run.py @plannerBenchArgs @limits --profile player --planner v3 `
    --compare build/planner-compare/player-v2/summary.json --output build/planner-compare/player-v3
```

查看 `player-v3/comparison.md` 中的逐单变化。先核对已有可行单是否丢失、成本是否上升以及回放是否通过，再检查 P0 耗时与分配回退。遇到星门等单项回退时，用 `--dataset recipes-wormgate --jobs 1` 在同一预算下复测两版。

### 完整验证与性能对照

```powershell
# A. 两档工作量上限下的完整正确性检查
python scripts/planner-stress/run.py @plannerBenchArgs --planner v3 --profile full --jobs 4 @limits --output build/planner-compare/full-default
python scripts/planner-stress/run.py @plannerBenchArgs --planner v3 --profile full --jobs 4 @expanded --output build/planner-compare/full-expanded

# 串并行逐笔核对（发现差异时列出请求与字段并返回非零退出码）
python scripts/planner-stress/run.py @plannerBenchArgs --planner v3 --profile full --jobs 1 @limits --output build/planner-compare/serial-default
python scripts/planner-stress/verify_serial.py build/planner-compare/serial-default build/planner-compare/full-default

# B. 日常迭代：冻结一次 V2 基线，后续每轮只跑 V3
python scripts/planner-stress/run.py @plannerBenchArgs --profile optimization --planner v2 --skip-big `
    --freeze-v2 --output build/planner-compare/fixed-v2
python scripts/planner-stress/run.py @plannerBenchArgs --profile optimization --planner v3 --skip-big `
    --reuse-v2 build/planner-compare/fixed-v2/summary.json --output build/planner-compare/iteration-1

# 日常热交错对照并离线切出三档报告（去掉 --skip-big 可同时检查共用大数单）
python scripts/planner-stress/run.py @plannerBenchArgs --profile extended --interleave --skip-big --output build/planner-compare/hot
python scripts/planner-stress/run.py --project build/planner-compare/hot/v3/summary.json `
    --compare build/planner-compare/hot/v2/summary.json --output build/planner-compare/hot-reports

# C. 正式终版验收：固定 P-core 亲和性，独立 JVM 按 A/B/B/A 顺序运行 extended 并切片三档
(Get-Process -Id $PID).ProcessorAffinity = 0x4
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

# D. 微测：日常快速筛查与标准独立 JVM 对照
python scripts/planner-stress/run_micro.py --suite all --java-home $env:JAVA_HOME --quick --output build/planner-compare/micro-quick
python scripts/planner-stress/run_micro.py --suite all --java-home $env:JAVA_HOME --output build/planner-compare/micro-before
python scripts/planner-stress/run_micro.py --suite all --java-home $env:JAVA_HOME --output build/planner-compare/micro-after `
    --compare build/planner-compare/micro-before/micro-summary.json
```

**关键机制说明**：
- **并行与大图隔离**：`--jobs N` 下相同 JVM 参数的小图共用进程与请求池，配方数 `≥ 100,000` 的大图排空小图后独占加载与执行窗口，S4 独立使用 6 GiB 堆。因补料细化（100 ms）和可选降本（500 ms）含墙钟停滞限制，并行下若出现成本或缺料预览差异，需用 `--jobs 1 --dataset <名称>` 复查。
- **固定 V2 基线校验**：`--freeze-v2` 生成同目录 `v2-baseline.json`，复用前校验汇总摘要、请求顺序、图/库存指纹、校验器、夹具、依赖、JDK、JVM 设置及源码边界（仅普通单时覆盖除 `planner/CraftPlannerV3.java` 与 `planner/V3*.java` 外的全部主源码；含大数时校验完整源码树）。
- **离线切片边界**：`--project` 保留原测量的预热顺序与样本统计，按目标冻结清单重选请求并刷新 `tier` / `scenarios` / `families` / `v3_paths`，`projected_from` 标明来源；`smoke` 的 6 笔 S1 结构单不在 `extended` 中，须独立运行。跨轮 A/B/B/A 汇总时应逐请求合并原始测量样本取中位数再按 Tier 求和。
- **独立校验工具**：V3 独立性检查（`verify_independence.py`）、补料探测（`ReplenishmentProbe`）及编译缓存加速的 Oracle 入口（`run_oracles.py`）见 [scripts/planner-v3/README.md](../scripts/planner-v3/README.md)。

### 4. 资源额度与准备缓存

- 普通数据集默认 `-Xmx3g -Xss16m`，串行计时固定 `-XX:ActiveProcessorCount=1`，并行检查按 `jobs + 2` 设置可见处理器数（上限为主机逻辑处理器数），图遍历与搜索预算各 `2,000,000`，单请求协作截止时间 `10` 秒；S4 自动追加 `-Xmx6g` 与 `8,000,000` 图遍历预算。可通过 `--jvm-arg=-Dthunderbolt.<属性>=<值>` 覆盖。
- 超 `long` 执行恢复的模板搜索单独使用 `thunderbolt.maxBigTemplateSearchWork`，默认及上限为 `20,000,000`。[大数执行恢复与验证](big-order-recovery.zh-CN.md)
- 准备缓存位于 `build/planner-stress-cache/`：每轮校验输入、见证和规范化文件内容的 SHA-256；外部依赖类路径、主源码及微测/AWR 夹具分层缓存，夹具随主源码、依赖或 JDK 变化自动重编。
- 运行结束后输出 `summary.json` / `.md`、`performance/performance.json` / `.md` 与 `timing.json`；传入 `--compare` 时额外输出 `comparison.json` / `.md` 与 `acceptance.json`。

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
| `scripts/planner-stress/run.py` | 多档联合运行、缓存复用、固定 V2 基线、热交错、三档离线切片、`--compare` 与分层门禁 |
| `scripts/planner-stress/verify_serial.py` | 对照单轮串行与并行全量 JSONL，列出差异请求和字段 |
| `scripts/planner-stress/run_micro.py` | `CommonOrdersBench` 与 `GamePlanConversionBench` 统一运行（标准 / `--quick`）与分层对比门禁 |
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
| `scripts/planner-v3/run_oracles.py` | 复用分层编译缓存的 V3 独立 Oracle 并行运行入口 |

## 相关文档

相关文档（含 Minecraft 1.21.1 NeoForge 上游测量）：

- [独立求解与尽量合成的对照结果](planner-v3-independent.zh-CN.md)
- [星门归途 1.1.0 循环配方验证](planner-v3-wormgate.zh-CN.md)
- [NeoForge 下的 AE2 下单和 CPU 执行探针](../scripts/planner-v3/neo-probe/README.md)
- [V3 独立校验与 Oracle 使用说明](../scripts/planner-v3/README.md)
- [TB v2 后续整体优化方向、玩家场景与验收标准](tbv2-optimization-roadmap-and-acceptance.zh-CN.md)
- [TB v2 规划器优化汇总报告（2026-12-11）](tbv2-optimization-final-summary.zh-CN.md)
- [TB v2 规划器优化对比报告（`alpha` vs 2026-12-05）](v2-solver-optimization-benchmark.zh-CN.md)

## Forge 1.20.1 移植验证

在 Java 17、Forge 47.1.3、AE2 15.4.10 下，`smoke` 的 10 笔请求得到 9 笔通过独立执行回放的订单和 1 笔预期的认证缺料。

工业 S3 使用同一份输入、单工作线程、10 秒请求期限及 200 万图与搜索工作上限对照移植前的 `81d5345`。8 笔普通订单中，基线有 2 笔通过回放，移植后有 4 笔通过回放。其余 4 笔中，2 笔达到搜索上限且已有独立可行见证，2 笔由资源切割证书确认缺料。`2^63 + 1` 大数订单在基线超时，移植后通过独立执行回放。

Java 17 上的大图首轮可行性预查按可达工作量分配 150–500 ms，同时受原有共享工作上限和外层截止时间约束。
