# TB v2 规划器复杂场景与优化基准

本套件用于离线验证和评估 **Thunderbolt v2（TB v2）** 规划器（统一调用公共 `CraftPlannerV2.planDetailed` 入口）。文中的 **AWR v1 / AWR v3** 表示 `.awr` 配方数据的文件格式版本，与规划器版本分别记录。

测试入口位于 `scripts/planner-stress/`，复用 `scripts/awr-benchmark/` 的 AWR 适配器（普通请求走 `AwrBench.java`，超 `long` 大数请求走独立入口 `AwrBigBench.java`）。完整输入由 **6 类结构化压力图（108 请求）**、**S1–S4 大型工业整合包模拟图（256 普通请求 + 1 笔 S3 大数请求）** 与 **`vanilla / small / nast / atm` 四套真实配方图（192 请求）** 组成，共 **556 笔普通请求 + 1 笔大数请求**。

## 运行档位

| 档位 | 请求数 | 默认预热 / 测量 | 覆盖范围与用途 |
| --- | ---: | --- | --- |
| `smoke` | 10 | 0 / 1 | 六类 S1 结构图、工业 S1 与 vanilla/small/NAST，快速回归检查 |
| `optimization`（默认） | 12 | 1 / 3 | 冻结核心集：ATM×2、NAST×1、六类 S3 结构图×6、工业 S3×3，日常受控性能对照 |
| `extended` | 52 + 1 大数 | 1 / 3 | 覆盖四套真实图（24）、六类 S3 结构图（12）、工业 S1/S3（12）、S4 百万订单（4）与 S3 `2^63+1` 大数订单（1） |
| `full` | 556 + 1 大数 | 0 / 1 | 全量正确性、成本、库存、余额与独立物理回放验收；性能曲线显式传 `--warmup 1 --repeats 3` |

冻结清单位于 `scripts/planner-stress/smoke-v1.json`、`optimization-core-v1.json` 与 `optimization-v1.json`（`v1` 为清单版本），固定 AWR 指纹、目标 ID、数量、库存与执行顺序。

## 结构化复杂场景（108 请求）

由 `scripts/planner-stress/generate.py` 生成，固定种子 `20261106`、`20261107`，每类三档规模共 36 张图 × 3 种库存 = 108 请求，输出 AWR v3 并附带可执行见证与独立材料势能不可行证明；`batch-frontier` 另附独立 DP 精确最优成本。

| 图族 | S1 / S2 / S3 规模 | 核心压力 |
| --- | --- | --- |
| `layered` | 宽 8/16/32，深 6/12/20，每输出 4/6/8 路 | 跨层共享供应、奇数混合批量需求汇总与余数分配（最大 5,121 条配方） |
| `batch-frontier` | 24/96/256 路，目标量 257/1021/4093 | 离散批量组合与加权执行成本（含允许超产的精确最优解） |
| `tag-contention` | 8/24/64 个组件 | 零成本标签分流与直接消耗争用共享天然原料，叠加 1/3/5/7 批量路线 |
| `byproduct-mesh` | 宽 8/24/64，深度 3/6/10 | 兄弟副产物耦合、预存主产物时的库存分配与物理执行顺序 |
| `feedback-rings` | 4/12/32 个环，每环 4/16/32 状态 | 令牌守恒反馈环、催化返程与共享原料 1/7 批量竞争（最大 1,024 状态） |
| `exact-cover` | 18/36/72 元素，24/96/384 诱饵路线 | 有限原料下的二层联合产物精确覆盖与诱饵剪枝 |

三种库存：`witness`（按预置执行顺序的最大前缀缺口配料，已知可行且提供 `witness_cost` 上界）、`buffered`（`witness` 翻倍，观察宽裕库存下的选路与成本）、`resource-cut`（削减原料使库存势能严格低于目标势能，独立证明不可行）。

## 大型工业整合包模拟（256 请求）

由 `scripts/planner-stress/modpack.py` 生成（默认种子 `20261108`），在共享配方库内融合多路批量（1/2/3/5/7/11/13/17）、联合产物、8 成员标签、9:1 压缩解压、炉渣回收 SCC 与 8 条催化启动生产线。

| 档位 | 工厂 × 材料 × 层级 | 实际物品 | 含标签节点 | 物理配方 | 联合产物配方 | 最大 SCC 节点 | 默认请求量 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | --- |
| S1 | 8 × 12 × 8 | 2,457 | 3,225 | 15,272 | 3,088 | 1,344 | 1, 4096 |
| S2 | 20 × 24 × 12 | 17,817 | 23,577 | 113,864 | 23,056 | 6,720 | 1, 4096 |
| S3 | 40 × 32 × 16 | 62,777 | 83,257 | 404,584 | 81,936 | 17,920 | 1, 4096（另附 `2^63+1` 量子计算机大数单） |
| S4 | 40 × 48 × 16 | 94,137 | 124,857 | 606,824 | 122,896 | 26,880 | 4096, 1000000 |

每档固定 8 个终端产品 × 2 个数量 × 4 种库存 = 64 请求（S1–S4 共 256 请求，其中 192 项已知可行、64 项能源不足证明）：
- `frontier`：公共基础原料与催化状态种子，覆盖全部目标见证；
- `warehouse`：在 `frontier` 基础上为约 20% 中间产物加入有限库存；
- `cold-start`：不预存催化状态，需从原矿制造启动种子；
- `power-cut`：移除全部能源单元，以独立能源权重证明不可行。

## 准备输入与运行命令

环境要求：Python 3.10+、JDK 17、Gradle 构建依赖，以及可信的 [AW](https://github.com/AdUhTkJm/AW) `bench/awrlib.py` 与 `make_plan.py`（基线提交 `3aea21fdee948cba45ac38008f952319e1861790`）。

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

python scripts/planner-stress/generate.py --output build/planner-stress-suite
python scripts/planner-stress/modpack.py --output build/planner-modpack-universal --scales 1 2 3
python scripts/planner-stress/modpack.py --output build/planner-modpack-s4-inputs --scales 4
```

### 2. 工具链自检与基准运行

```powershell
python scripts/planner-stress/test_workloads.py --awrlib "$awBench/awrlib.py"
python scripts/planner-stress/test_performance.py
python scripts/planner-stress/test_profiles.py
python scripts/planner-stress/test_modpack.py --awrlib "$awBench/awrlib.py"
python scripts/awr-benchmark/test_adapter.py --awrlib "$awBench/awrlib.py"

$plannerBenchArgs = @(
    '--suite', 'build/planner-stress-suite', 'build/planner-modpack-universal', 'build/planner-modpack-s4-inputs',
    '--awrlib', "$awBench/awrlib.py",
    '--corpus-dir', $awrCorpus,
    '--baseline-plans', 'build/planner-stress-baseline-plans',
    '--java-home', 'C:/JAVA/jdk-17'
)

# 烟测（开发快速回环可加 --single-jvm，不用于正式计时）
python scripts/planner-stress/run.py @plannerBenchArgs --profile smoke --single-jvm --output build/planner-compare/smoke

# 默认 Core 12 受控对照（独立 JVM，1 轮预热 + 3 轮正式测量）
python scripts/planner-stress/run.py @plannerBenchArgs --output build/planner-compare/core-before
python scripts/planner-stress/run.py @plannerBenchArgs --output build/planner-compare/core-after `
    --compare build/planner-compare/core-before/summary.json

# Extended 52 压力确认（可加 --exclude-dataset industrial-pack-s4-seed20261108 先跑非 S4 48 项）
python scripts/planner-stress/run.py @plannerBenchArgs --profile extended --output build/planner-compare/ext-before
python scripts/planner-stress/run.py @plannerBenchArgs --profile extended --output build/planner-compare/ext-after `
    --compare build/planner-compare/ext-before/summary.json

# Full 556 全量正确性与独立回放验收
python scripts/planner-stress/run.py @plannerBenchArgs --profile full --jobs 4 --output build/planner-compare/full-before
python scripts/planner-stress/run.py @plannerBenchArgs --profile full --jobs 4 --output build/planner-compare/full-after `
    --compare build/planner-compare/full-before/summary.json
```

### 3. 资源额度与准备缓存

- 普通数据集默认使用 `-Xmx3g -Xss16m -XX:ActiveProcessorCount=1`，图遍历与搜索预算各 `2,000,000`，单请求协作截止时间 `10` 秒；S4 自动追加 `-Xmx6g` 与 `8,000,000` 图遍历预算。可通过 `--jvm-arg=-Dthunderbolt.<属性>=<值>` 覆盖。
- 超 `long` 执行恢复的模板搜索单独使用 `thunderbolt.maxBigTemplateSearchWork`，默认及上限为 `20,000,000`；图遍历、整个请求的截止时间及取消检查仍使用原设置。[大数执行恢复与验证](big-order-recovery.zh-CN.md)
- 准备缓存位于 `build/planner-stress-cache/`：按输入与工具指纹复用规范化二进制图；外部依赖类路径与 `javac --release 17 -proc:none` 编译结果同样按源码/依赖/JDK 指纹缓存。
- 每次运行自动输出 `summary.json` / `.md`、`performance/performance.json` / `.md`、`timing.json`，传入 `--compare` 时额外生成 `comparison.json` / `.md`。

## 分类判定与验收口径

| 分类 | 含义 |
| --- | --- |
| `solved` | 返回可行，且库存、配方身份、加权成本、物料余额及独立物理执行回放全部通过 |
| `missed-known-feasible` | 存在可执行见证但规划返回缺料（单独保留 `budget_exhausted` 标记） |
| `certified-shortage` | 外部势能或能源证明不可行，规划亦返回缺料 |
| `missing` | 真实配方图返回缺料（无外部不可行证明） |
| `false-positive` / `invalid` | 违背不可行证明，或出现库存、配方、成本、余额错误（运行器直接报错退出） |
| `replay-inconclusive` | 声称可行但当前独立回放顺序未完成或触及回放上限 |
| `timeout` / `error` | 触发协作截止时间或抛出异常 |

**验收与比较规则**：
1. 优先核验零 `invalid` / `false-positive` / `error` / `replay-inconclusive`，再评估已知可行求解率、精确最优差距（`batch-frontier`）与执行成本，最后比较耗时、线程累计分配（`allocated_bytes`）与确定性工作量。
2. 正式性能对照保持 `--jobs 1`、关闭 JFR 且串行执行，使用独立 JVM 的 **A/B/B/A** 顺序并在固定 P-core 亲和性下消除系统波动；`--profile full --jobs 4` 仅用于全量正确性筛查，并行下的分类或成本差异须在 `--jobs 1` 下串行复核。
3. 排查热点时可复制对应数据集的 `config.json` 并在独立输出目录追加 `-XX:StartFlightRecording=settings=profile,filename=<path>/planner.jfr,dumponexit=true -XX:FlightRecorderOptions=stackdepth=128`，JFR 采样结果不替代无录制正式计时。

## 套件文件索引

| 路径 | 用途 |
| --- | --- |
| `scripts/planner-stress/generate.py` | 6 类结构化压力图、AWR v3、见证、势能证明与精确 DP |
| `scripts/planner-stress/modpack.py` | S1–S4 工业整合包共享配方库、见证与能源不足证明 |
| `scripts/planner-stress/run.py` | 多档联合运行、指纹校验、缓存复用、统计与 `--compare` |
| `scripts/planner-stress/performance.py` | 规模增长、慢查询、线程分配排行与阶段计时报告 |
| `scripts/planner-stress/profiles.py` | 档位定义、冻结选择集与准备缓存逻辑 |
| `scripts/planner-stress/test_*.py` | 生成器、工业库、性能统计与档位选择单元测试 |
| `scripts/awr-benchmark/AwrBench.java` | 公共规划调用、原图余额校验、物理执行回放与线程分配计量 |
| `scripts/awr-benchmark/AwrBigBench.java` | 超 `long` 精确规划（`BigCraftingPlanner.plan`）独立入口、重复见证校验与块序批量物理回放 |
| `scripts/awr-benchmark/CommonOrdersBench.java` | 常见普通链、缺料与中间库存核心微测夹具 |
| `scripts/awr-benchmark/GamePlanConversionBench.java` | 游戏端 `FastCraftingPlanner.tryAttempt`、目录规模、组合与计划转换微测夹具 |
| `scripts/awr-benchmark/MaterialFootprintBench.java` | 材料等价索引（`MaterialFootprintIndex`）独立构建微测夹具 |
| `scripts/awr-benchmark/TestAwrBench.java` | Java 适配器与回放独立测试 |

Minecraft 1.21.1 NeoForge 的上游测量见 [`alpha` 规划器优化对比报告](v2-solver-optimization-benchmark.zh-CN.md)。

## Forge 1.20.1 移植验证

在 Java 17、Forge 47.1.3、AE2 15.4.10 下，`smoke` 的 10 笔请求得到 9 笔通过独立执行回放的订单和 1 笔预期的认证缺料。

工业 S3 使用同一份输入、单工作线程、10 秒请求期限及 200 万图与搜索工作上限对照移植前的 `81d5345`。8 笔普通订单中，基线有 2 笔通过回放，移植后有 4 笔通过回放。其余 4 笔中，2 笔达到搜索上限且已有独立可行见证，2 笔由资源切割证书确认缺料。`2^63 + 1` 大数订单在基线超时，移植后通过独立执行回放。

Java 17 上的大图首轮可行性预查按可达工作量分配 150–500 ms，同时受原有共享工作上限和外层截止时间约束。
