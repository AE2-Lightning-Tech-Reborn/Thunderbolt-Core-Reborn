# 规划器测试与基准框架提速实测记录

记录 `experiment/planner-v3-acceptance` 分支（提交 `4076988` 至 `6fc2401`）对测试与基准框架的两轮提速实测与选型边界。套件用法与正式验收口径见 [TB V2 / V3 规划器场景与优化基准套件](planner-complex-workloads.zh-CN.md)。

测试环境：Windows、Core i7-13650HX（20 个逻辑处理器）、16 GiB 内存、Temurin 21.0.11。计时从进程启动到退出，分段取自 `timing.json`。除注明的编译和预热外，均复用已命中的依赖、主源码与输入缓存，各组按顺序运行。

## 1. 快速微测（`run_micro.py --quick`）

原始全量 `--quick` 墙钟 175.80 秒（两轮核心 35.38 秒、游戏端 139.90 秒），其中按原始 JSONL 还原的纯测量时间仅 17.40 秒，预热下限占 74 秒。两套均使用 `-Xms3g -Xmx3g -Xbatch -XX:ActiveProcessorCount=1`。

将新旧进程限制在逻辑处理器 2、4，逐场景取每个 JVM 的 15 批中位数。跨 JVM 变异系数为两次中位数的样本标准差除以均值，批内波动按每轮 15 批的中位绝对偏差除以中位数计算：

| 方案 | 全部 74 项墙钟 s | 跨 JVM 变异系数 | 批内相对偏差 |
| --- | ---: | ---: | ---: |
| 原版两轮串行 | 165.97（含夹具编译 5.46） | 1.90% | 1.38% |
| 200 ms、至少 6 批，两套并发 | 58.62、57.65 | 9.21% | 7.78% |
| 保留 500 ms 和原预热批数，两套并发（采用） | 58.34、64.67 | 5.42% | 1.72% |

最终采用“保留 500 ms 预热 + 单轮两套并发独立 JVM”：两次单轮平均墙钟 **61.51 秒**（约 2.7× 提速），与旧版场景耗时 Spearman 秩相关系数 **0.970**，74 项中有 70 项分配中位数偏差在 256 B 内；两套并发峰值工作集约 1.86 GiB（串行约 1.04 GiB）。快速档适合定位明显变化，3% 时间门禁仍以标准模式为准。

## 2. 全量回放（`full` 630+6）与并发度

放宽档使用 `2,000,000 / 2,000,000` 预算和 10 秒截止时间；平均核数为进程树 CPU 秒数除以墙钟，峰值内存取各 JVM 的 Windows PeakWorkingSet 最大值，GC 暂停取 GC 日志最大值：

| jobs | 墙钟 s | 普通单 s | 大数 s | 平均核数 | 峰值 MiB | 最长 GC 暂停 ms | 对串行有差异的请求数 |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 4 | 83.28 | 73.51 | 7.05 | 5.11 | 2,310 | 101 | 10 |
| 6 | 83.42 | 71.72 | 8.96 | 7.11 | 2,420 | 72 | 12 |
| 8 | 76.69 | 63.52 | 10.18 | 8.24 | 3,712 | 117 | 15 |
| 10 | 71.51 | 56.47 | 11.50 | 9.22 | 3,297 | 71 | 11 |

- **对比原版串行**：原版 49 个普通 JVM + 3 个大数 JVM 串行耗时分别为默认档 **68.07 秒**、放宽档 **271.27 秒**；4 worker 复测为默认档 **21.27 秒**（~3.2×）、放宽档 **83.28–104.84 秒**（~2.6–3.3×）。
- **调度取舍**：4 worker 下 S2/S3/S4 加载仅占 0.21 / 0.51 / 0.83 秒；大数已合并为单个 JVM，其中 S3 单笔占 5.76 秒（10 worker 竞争时升至 9.97 秒），其余五笔合计约 0.1 秒。因此保留大图排空窗口、S4 独立 6 GiB JVM 和大数串行执行。
- **串并行逐笔差异说明**：默认档和放宽档 4 worker 与串行基线的分类、回放状态和大数认证状态完全一致，但因补料细化受 100 ms 墙钟限制、可选降本探测受 500 ms 停滞限制（如工业 S1 `frontier/1030/4096` 串行完成 32 次探测成本 `1,493,511`，并行完成 10 次探测成本 `1,790,697`），严格逐笔比对（`verify_serial.py`）在默认档有 5 笔缺料 + 1 笔大数分块差异，放宽档有 8 笔缺料 + 4 笔成本 + 1 笔分块差异。因此并行 `full` 用于快速正确性筛查，具体成本或差异单据须在 `--jobs 1` 下复核。

## 3. Gradle JUnit 并行与长尾测试类

`gradlew test --rerun` 在原版 4、6、8 fork 下的墙钟分别为 51.84、46.86、48.03 秒，前 10 个最慢测试类（单位：秒）：

| 顺位 | 4 fork | 6 fork | 8 fork |
| ---: | --- | --- | --- |
| 1 | `CpSatPetriRefinementTest` 28.31 | `CpSatPetriRefinementTest` 29.29 | `CpSatPetriRefinementTest` 28.57 |
| 2 | `CraftPlannerV2Test` 14.68 | `CraftPlannerV2Test` 14.85 | `CraftPlannerV2Test` 15.98 |
| 3 | `IndexedCellConservationStressTest` 11.04 | `IndexedCellConservationStressTest` 8.57 | `IndexedCellConservationStressTest` 12.03 |
| 4 | `UnitMaterialFlowTest` 7.39 | `MaterialDagSupplyTest` 7.67 | `ThunderboltCraftingPlanSummaryTest` 8.11 |
| 5 | `ThunderboltCraftingPlanSummaryTest` 6.19 | `ThunderboltCraftingPlanSummaryTest` 6.98 | `PlannedInputDispatchTest` 7.75 |
| 6 | `MaterialDagSupplyTest` 4.61 | `UnitMaterialFlowTest` 6.56 | `UnitMaterialFlowTest` 7.37 |
| 7 | `CommonInputFlowTest` 3.29 | `CommonInputFlowTest` 4.07 | `CpSatSparseDagTest` 5.48 |
| 8 | `WideOrdinaryAllocationTest` 2.69 | `CpSatSparseDagTest` 3.07 | `CommonInputFlowTest` 4.55 |
| 9 | `ReplenishmentContractTest` 1.90 | `WideOrdinaryAllocationTest` 2.50 | `MaterialDagSupplyTest` 4.15 |
| 10 | `MaterialDagReplayCancellationTest` 1.76 | `MaterialDagReplayTest` 2.30 | `WideOrdinaryAllocationTest` 3.08 |

将 `CpSatPetriRefinementTest` 改为按固定随机序列生成 50 个样本并在每个 fork 内受控并发核验（上限 `min(可见处理器数, 4)`）后，该类从 **28.31 秒降至 9.62 秒**，4 fork 热缓存全套复测 **46.01 秒**；补齐 ExtendedAE Plus 1.6.4.1、NeoEcoAE 21.2.17、Useless Mod 2.4.6.3 后 2,154 项全部通过（52.42 秒）。保留默认最多 4 fork。

## 4. 日常对照与独立校验提速

| 任务 | 原墙钟 s | 新墙钟 s | 说明与核对结果 |
| --- | ---: | ---: | --- |
| `optimization --skip-big` | 105.96 | **60.93** | 26 笔（1 预热 + 3 测量）；原 V2 55.73s + V3 50.23s，首次冻结 V2 55.83s 后，每轮复用 V2 含校验和对比 60.93s，结论 `REVIEW` |
| 独立性校验（`verify_independence.py`） | 213.67 | **91.76** | 放宽档 630 笔，1 → 6 worker，8 个 V2 入口受阻，416 笔可行、214 笔缺料 |
| 补料探测（`ReplenishmentProbe`） | 92.48 | **31.48** | 同一放宽档串行结果，1 → 4 worker，253 行 CSV 逐行一致（仅计运行，编译约 1.96s） |
| `ExecutionOracle` | 20.18 | **3.17** | 1,284 笔（旧命令含 17.39s 编译） |
| `TagOracle` | 12.01 | **4.65** | 1,792 笔（旧命令含 7.46s 编译） |
| `ExecutionOracle` + `TagOracle` 并行 | 32.19 | **5.85** | 两套独立 JVM 并行，输出逐字节一致（主源码已缓存、首次编三套夹具共 8.10s） |
| `QuantityOracle` | 7.65 | **2.64** | `emit 0 8` + `check` 共 32 笔（旧命令含 6.06s 编译）；图与 Z3 报告一致 |

完整独立校验命令与采样范围见 [scripts/planner-v3/README.md](../scripts/planner-v3/README.md)。
