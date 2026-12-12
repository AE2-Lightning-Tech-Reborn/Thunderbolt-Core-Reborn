# TB v2 规划器场景与优化基准套件

本套件用于离线验证和评估 **Thunderbolt v2（TB v2）** 规划器（统一调用公共 `CraftPlannerV2.planDetailed`、精确大数 `BigCraftingPlanner.plan` 与游戏端 `FastCraftingPlanner.tryAttempt` 入口），以 [TB v2 后续整体优化方向、玩家场景与验收标准](tbv2-optimization-roadmap-and-acceptance.zh-CN.md) 中的玩家实际合成场景为核心覆盖基准。文中的 **AWR v1 / AWR v3** 表示 `.awr` 配方数据的文件格式版本，与规划器版本分别记录。

测试入口位于 `scripts/planner-stress/`，复用 `scripts/awr-benchmark/` 的 AWR 适配器与微测夹具（普通离线请求走 `AwrBench.java`，超 `long` 精确请求走 `AwrBigBench.java`，核心与游戏端交互微测走 `run_micro.py` 驱动 `CommonOrdersBench.java` 与 `GamePlanConversionBench.java`）。

完整离线输入由以下四部分组成，共 **582 笔普通请求 + 6 笔大数请求**：
1. **4 类玩家常见场景图（26 普通 + 5 大数请求）**：直接映射 [玩家实际合成场景](tbv2-optimization-roadmap-and-acceptance.zh-CN.md#2-玩家实际游玩中的合成场景) 第 2.1–2.12 节，作为 `P0` 核心优化门禁；
2. **`vanilla / small / nast / atm` 四套真实整合包配方图（192 普通请求）**；
3. **S1–S4 大型工业整合包模拟图（256 普通 + 1 笔 S3 大数请求）**；
4. **6 类结构化压力图（108 普通请求）**。

## 运行档位（v2 玩家导向分层清单）

| 档位 | 请求数 | 默认预热 / 测量 | 覆盖范围与用途 |
| --- | ---: | --- | --- |
| `smoke` | 14 + 1 大数 | 0 / 1 | 4 类玩家场景、四套中小型真实图、6 类 S1 结构图、工业 S1 与 1 笔大数普通 DAG，快速回归 |
| `player` | 30 + 5 大数 | 1 / 3 | 聚焦纯玩家高频场景（`player-*` 16+5）与四套真实图代表（14），日常玩家向专项调优 |
| `optimization`（默认） | 24 + 3 大数 | 1 / 3 | 冻结分级核心集：**P0**（12 普通 + 2 大数）、**P1**（7 普通 + 1 大数）、**P2**（5 护栏），正式受控对照 |
| `extended` | 78 + 6 大数 | 1 / 3 | 覆盖全部 4 类玩家场景（26+5）、四套真实图（24）、6 类 S3 结构图（12）、工业 S1/S3/S4（16+1） |
| `full` | 582 + 6 大数 | 0 / 1 | 全量正确性、成本、库存、余额与独立物理回放验收；性能曲线显式传 `--warmup 1 --repeats 3` |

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

foreach ($dataset in @('recipes-vanilla', 'recipes-small', 'recipes-nast', 'recipes-atm')) {
    python "$awBench/make_plan.py" --dataset $dataset `
        --awr "$awrCorpus/$dataset.awr" --names "$awrCorpus/$dataset.names.tsv" `
        --out-dir build/planner-stress-baseline-plans `
        --seed 20260101 --targets 8 --amounts 1,100000
}

python scripts/planner-stress/player_scenarios.py --output build/planner-player-scenarios
python scripts/planner-stress/generate.py --output build/planner-stress-suite
python scripts/planner-stress/modpack.py --output build/planner-modpack-universal --scales 1 2 3
python scripts/planner-stress/modpack.py --output build/planner-modpack-s4-inputs --scales 4
```

### 2. 工具链自检、微测与离线基准运行

```powershell
# 单元测试自检
python scripts/planner-stress/test_player_scenarios.py --awrlib "$awBench/awrlib.py"
python scripts/planner-stress/test_workloads.py --awrlib "$awBench/awrlib.py"
python scripts/planner-stress/test_performance.py
python scripts/planner-stress/test_profiles.py
python scripts/planner-stress/test_modpack.py --awrlib "$awBench/awrlib.py"
python scripts/planner-stress/test_micro.py
python scripts/awr-benchmark/test_adapter.py --awrlib "$awBench/awrlib.py"

$plannerBenchArgs = @(
    '--suite', 'build/planner-player-scenarios', 'build/planner-stress-suite', 'build/planner-modpack-universal', 'build/planner-modpack-s4-inputs',
    '--awrlib', "$awBench/awrlib.py",
    '--corpus-dir', $awrCorpus,
    '--baseline-plans', 'build/planner-stress-baseline-plans',
    '--java-home', 'C:/JAVA/jdk-21'
)

# 烟测（开发快速回环可加 --single-jvm，不用于正式计时）
python scripts/planner-stress/run.py @plannerBenchArgs --profile smoke --single-jvm --output build/planner-compare/smoke

# 玩家高频与真实图专项对照（30+5，独立 JVM，1 预热 + 3 测量）
python scripts/planner-stress/run.py @plannerBenchArgs --profile player --output build/planner-compare/player-before
python scripts/planner-stress/run.py @plannerBenchArgs --profile player --output build/planner-compare/player-after `
    --compare build/planner-compare/player-before/summary.json

# 默认分级核心对照（24+3，P0/P1/P2 自动验收门禁）
python scripts/planner-stress/run.py @plannerBenchArgs --output build/planner-compare/core-before
python scripts/planner-stress/run.py @plannerBenchArgs --output build/planner-compare/core-after `
    --compare build/planner-compare/core-before/summary.json

# 核心与游戏端交互微测对照（独立 JVM，默认每项 2 轮独立 JVM）
python scripts/planner-stress/run_micro.py --suite all --java-home C:/JAVA/jdk-21 --output build/planner-compare/micro-before
python scripts/planner-stress/run_micro.py --suite all --java-home C:/JAVA/jdk-21 --output build/planner-compare/micro-after `
    --compare build/planner-compare/micro-before/micro-summary.json

# Extended 78+6 压力确认（可加 --exclude-dataset industrial-pack-s4-seed20261108 跳过 S4）
python scripts/planner-stress/run.py @plannerBenchArgs --profile extended --output build/planner-compare/ext-before
python scripts/planner-stress/run.py @plannerBenchArgs --profile extended --output build/planner-compare/ext-after `
    --compare build/planner-compare/ext-before/summary.json

# Full 582+6 全量正确性与独立回放验收
python scripts/planner-stress/run.py @plannerBenchArgs --profile full --jobs 4 --output build/planner-compare/full-before
python scripts/planner-stress/run.py @plannerBenchArgs --profile full --jobs 4 --output build/planner-compare/full-after `
    --compare build/planner-compare/full-before/summary.json
```

### 3. 资源额度与准备缓存

- 普通数据集默认使用 `-Xmx3g -Xss16m -XX:ActiveProcessorCount=1`，图遍历与搜索预算各 `2,000,000`，单请求协作截止时间 `10` 秒；S4 自动追加 `-Xmx6g` 与 `8,000,000` 图遍历预算。可通过 `--jvm-arg=-Dthunderbolt.<属性>=<值>` 覆盖。
- 超 `long` 执行恢复的模板搜索单独使用 `thunderbolt.maxBigTemplateSearchWork`，默认及上限为 `20,000,000`。[大数执行恢复与验证](big-order-recovery.zh-CN.md)
- 准备缓存位于 `build/planner-stress-cache/`：按输入与工具指纹（含 `player_scenarios.py`）复用规范化二进制图；外部依赖类路径与 `javac --release 21 -proc:none` 编译结果同样按源码/依赖/JDK 指纹缓存。
- 每次离线运行自动输出 `summary.json` / `.md`（含 Tier 与 Family 汇总）、`performance/performance.json` / `.md`、`timing.json`；传入 `--compare` 时额外输出 `comparison.json` / `.md` 与分层验收报告 `acceptance.json`。

## 分类判定与分层验收口径

| 分类 | 含义 |
| --- | --- |
| `solved` | 返回可行，且库存、配方身份、加权成本、物料余额及独立物理执行回放全部通过 |
| `missed-known-feasible` | 存在可执行见证但规划返回缺料（单独保留 `budget_exhausted` 标记） |
| `certified-shortage` | 外部势能或能源证明不可行，规划亦返回缺料（大数不可行须同时报告非空缺料清单） |
| `missing` | 真实配方图返回缺料（无外部不可行证明） |
| `false-positive` / `invalid` | 违背不可行证明，或出现库存、配方、成本、余额、空缺料清单错误（运行器直接报错退出） |
| `replay-inconclusive` / `replay-failed` | 声称可行但当前独立回放未通过或触及回放上限 |
| `timeout` / `error` | 触发协作截止时间或抛出异常 |

**分层验收与比较规则**（完整策略见 [后续整体优化方向与验收标准](tbv2-optimization-roadmap-and-acceptance.zh-CN.md)）：
1. **全 Tier 正确性零妥协**：零 `invalid` / `false-positive` / `error` / `replay-inconclusive` / `replay-failed`；禁止求解数下降、新增 `timeout` 或执行成本恶化。
2. **P0（核心玩家常见场景）**：须有可测量净收益（耗时或分配改善超过误差带），单项与汇总在误差带（耗时 `±3%` 或 `0.25 ms`、微测 `0.10 µs`；分配 `±2%` 或 `16 KiB`、微测 `256 B`）内**零退步**。
3. **P1（中后期复杂整合包与中等结构图）**：误差带内**无退步**（单项耗时 `≤ +3%`、分配 `≤ +2%`；汇总耗时 `≤ +2%`、分配 `≤ +1.5%`）。
4. **P2（次重要 / 极端人工对抗图与超上限 S4）**：正确性零退步，性能允许少量可控退步（单项耗时 `≤ +8%`、汇总 `≤ +5%`；单项分配 `≤ +5%`、汇总 `≤ +3%`）。
5. 正式性能对照保持 `--jobs 1`、关闭 JFR 且串行执行，使用独立 JVM 的 **A/B/B/A** 顺序并在固定 P-core 亲和性下消除系统波动；`--profile full --jobs 4` 仅用于全量正确性筛查，并行下的分类或成本差异须在 `--jobs 1` 下串行复核。

## 2026-12-12 样板来源与 FCO 索引优化对照

对照 `3f99da3` 与 `208b4b4`（含 `197e57c`）。游戏端只为有多个物理样板来源的输出保留来源集合。FCO 按主输出复用生产者区间，超过 32 条路线时按需建立身份索引，生产者顺序与遍历顺序一致时共享数组。库存和模糊候选仍按订单捕获。网络级缓存沿用物品目录，未扩大到依赖库存与样板解释的目标图。

在 i7-13650HX、JDK 21.0.11 上按 A/B/B/A 串行运行。离线档固定亲和性 `0xFFF`，每侧每单合并 2 个独立 JVM 各 3 次测量。微测固定 `0x1`，每侧每项合并 30 批。表中百分比按各项中位数之和计算，分配为规划线程累计分配量。

| 档位 | 耗时变化 | 分配变化 | 默认门禁 |
| --- | ---: | ---: | --- |
| 玩家 35 笔 | -8.23% | -2.27% | FAIL，6 笔耗时超线 |
| 核心 27 笔 | -0.61% | -1.08% | FAIL，5 笔耗时超线 |
| 核心中的 P0 14 笔 | -7.78% | -2.29% | 2 笔耗时超线 |
| 微测 74 项 | -3.53% | -2.98% | PASS |

玩家档 ATM 4 笔的累计分配从 629.90 降至 613.99 MiB，耗时下降 10.38%。NAST 4 笔的分配下降 2.00%，耗时下降 3.60%。游戏端 8 层链新订单从 37,904 降至 33,888 B，4,096 项目录新订单从 16,256 降至 15,592 B。后者耗时变化为 -0.24%，在误差带内。

**超线复核**沿用同一组目标、库存和预算，保留上表的默认门禁结果。稀疏替代路线在 5 次预热、9 次测量后均回到误差带内。工业 S3 在 2 次预热、5 次测量后，3 笔普通请求和 1 笔大数请求合计耗时下降 5.99%。压缩图、NAST、small 和副产物网格另以 20 次预热、21 次测量复核，未复现超线回退。其中核心档 NAST `random20/1073/100000` 从 +3.35% 变为 -1.07%，副产物网格 S3 从 +5.16% 变为 -1.67%。

**全量正确性**使用 `full --jobs 4` 对照 588 笔。优化后 282 笔求解并通过回放、113 笔证明缺料、74 笔真实图缺料、119 笔已知可行但未解出，无错误计划、回放失败或超时。工业包 14 笔分类或成本变化中有 2 笔新增漏解、2 笔成本升高。按原配置筛出这 14 笔，用单线程 AwrBench 每侧预热 2 次、测量 3 次，未复现新增漏解或成本升高。S4 `frontier/38926/4096` 串行基线 3 次均未解出，优化后解出 2 次，仍受时间预算影响。

## 套件文件索引

| 路径 | 用途 |
| --- | --- |
| `scripts/planner-stress/player_scenarios.py` | 4 类玩家常见场景 AWR v3 生成器、独立见证、势能不可行证明与 5 笔多样化大数请求 |
| `scripts/planner-stress/generate.py` | 6 类结构化压力图、AWR v3、见证、势能证明与精确 DP |
| `scripts/planner-stress/modpack.py` | S1–S4 工业整合包共享配方库、见证与能源不足证明 |
| `scripts/planner-stress/run.py` | 多档联合运行、指纹校验、缓存复用、统计、`--compare` 与 P0/P1/P2 分层验收门禁 |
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
