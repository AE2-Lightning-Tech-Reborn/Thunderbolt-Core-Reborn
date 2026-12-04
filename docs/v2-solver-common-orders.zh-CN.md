# TB v2 常见合成订单的下一轮性能优化

后续开发方案以 `0dcc277` 为基线，给出首次导图目录规模和中间库存覆盖的实测数据、改动位置与验收条件。[首单目录索引与中间库存](v2-solver-catalog-and-stock-performance.zh-CN.md)

实施状态（2026-12-04）：三个阶段均已完成实施或评估。普通单路线缺料汇总和单候选槽优化已合入；投影跳过因首次完整订单退步撤回；数组复用按返回映射占比主导的停止条件结束。后续物理样板来源和输入槽标志优化见[实施与验收记录](v2-solver-common-orders-progress.zh-CN.md)。以下保留实施前的候选方案及验收口径。

第一项改动建议选**普通单路线缺料订单**。目前同一条 8 层合成链在材料齐全时可以一次汇总完成，少一件原料就会进入完整求解和补料流程。这里既有可复现的耗时、分配差距，也能用“补齐所报材料后可执行”验证结果。第二项针对游戏端每笔订单都经过的计划转换，第三项按同一次计算中数量探测的实测开销决定是否实施。

本文以 Minecraft 1.21.1、NeoForge 21.1.219 的 `1c3480e` 为优化起点，该基线的求解器最近一次改动为 `414b66c`，之后两次提交补充了验收记录。下文保留提出优化时的测量来源与验收方案。本轮已保留阶段 1 的确定性缺料汇总和阶段 2 的单候选槽优化；投影跳过实验已撤回，阶段 3 按返回映射主导分配的停止条件结束数组复用评估。[实施与验收记录](v2-solver-common-orders-progress.zh-CN.md)

## 已有优化与样本覆盖

阶段 1、6 已将普通单路线汇总并入入口扫描，支持共享中间料和跨层无环边，并推迟通用搜索预算的分配。阶段 2、7、8 已分别处理直接原料索引、低宽模板与材料索引、递归输入获取顺序。阶段 3b–5 已减少精确诊断和大数执行认证开销。阶段 3a 检查过修复页的活跃密度，五类结构化样本为 51.8%–100%，工业 S3 的全部修复扫描占该组总耗时约 4.9%。本轮保留顺序页扫描。历史基准可用 `git show 1c3480e:docs/v2-solver-optimization-progress.zh-CN.md` 查阅。

| 同一组短链微测 | 阶段 6 耗时（µs/单） | 线程分配（B/单） |
| --- | ---: | ---: |
| 8 层单路线，原料齐全，新会话 | 2.69 | 2,616 |
| 8 层单路线，差一件原料，新会话 | 118.03 | 197,625 |
| 8 层单路线，同会话重复探测 | 0.45 | 1,240 |

这些数值取自阶段 6 的分组均值。下一轮应在当前基线上重测三组，分别记录一次新会话和一整串数量探测。差一件的历史样本约为齐料样本的 44 倍耗时、76 倍分配，不能把这两个比例直接算成新实现的收益。

本次用冻结 AWR 指纹核对了 `recipes-vanilla` 和 `recipes-small`。用 `awrlib.Graph.prepare()` 建立每种产物的全部生产路线，从无生产者的叶子出发，反复纳入“唯一普通正成本配方、无副产物、所有输入均已纳入”的产物，直到集合稳定。这个计数对应两份 AWR 数据在库存扣减之前的结构准入，分母是有生产者的真实物品。游戏中玩家安装的样板和下单频率会改变命中率。[冻结请求与数据指纹](../scripts/planner-stress/optimization-v1.json) · [入口扫描规则](../src/main/java/com/moakiee/thunderbolt/core/crafting/planner/PrimaryInputIndex.java)

| 配方库 | 可生产的真实物品 | 目标恰有一条生产路线 | 整个依赖图满足准入 | Extended 中满足准入的请求 |
| --- | ---: | ---: | ---: | ---: |
| vanilla | 840 | 588 | 124（14.8%） | 0 / 4 |
| small | 1,861 | 1,270 | 30（1.6%） | 0 / 4 |

因此需要两组对照。用明确命中的真实配方和短链衡量第一项收益，用现有 8 笔 Extended 请求衡量通用路径的回归。圆石楼梯 `vanilla/random20/247/1` 自身就有两条路线，适合作为后者。

## 1. 在一次拓扑汇总中完成确定性缺料诊断

**改动位置。** `CraftPlannerV2.tryDeterministicOrdinaryDag` 已按拓扑序先汇总同键需求、扣库存，再按批量向上取整。遇到未覆盖的原料叶就返回 `null`。`ConservativeReplenishment.plan` 已有可对照的语义，它记录叶子的净缺口并继续处理其他物料。沿用前者的紧凑索引、取整与饱和检查，只在首次遇到叶子缺口时创建 `missing`，继续扫描到末尾。无配方的目标本身也可能是唯一的缺料叶。[普通求解入口](../src/main/java/com/moakiee/thunderbolt/core/crafting/planner/CraftPlannerV2.java) · [现有补料算法](../src/main/java/com/moakiee/thunderbolt/core/crafting/planner/ConservativeReplenishment.java)

每个节点先记入扣库存前的 `grossDemand`。有唯一生产者时，根据净需求计算执行次数，各输入槽的需求累加到对应键。无生产者时，把净需求记为缺料。所有消费者都在对应原料之前处理，因此同一中间料只取整一次。按缺口补齐叶子，再按反向拓扑顺序生产，就能执行同一组配方。缺料计划里的 `firings` 包含补齐后所需的全部任务，`usedStock` 只计原库存，`feasible` 由缺口是否为空决定。这借鉴了 HiGHS 对确定结构先做化简、同时保留重建原解所需信息的做法。TB 的批量取整和材料证据仍由自己的整数模型给出。[HiGHS 1.9.0 单非零系数约束的预处理与解恢复记录](https://github.com/ERGO-Code/HiGHS/blob/v1.9.0/src/presolve/HPresolve.cpp)

实现时有三个边界直接影响结果。

- **恢复阶段。** `OptionalPlanningStages.planDetailed` 在缺料时会读取 `session.searchWorkBudget.remaining`。当前快路径位于 `session.bind` 之前，首次缺料时该字段可能为空。把“本次由确定性汇总完整解出”作为本次调用的完成条件，让外层在可选恢复之前返回。只限本次确实完成的结果。同一会话下一笔若遇饱和或主动要求完整编译，仍需正常绑定预算并求解。成功探测沿用现有返回路径。[可选恢复入口](../src/main/java/com/moakiee/thunderbolt/core/crafting/planner/OptionalPlanningStages.java)
- **数值与准入。** 只对原扫描已经证明无环、单路线、无状态输入、无副产物、无执行槽替代、无虚拟标签边的子图签发缺料结果。输入的 `exactAmount` 与 `amount` 可能由调用方分别提供。按现有补料器的 `isExecutableInput` 口径确认二者一致，可把检查放在首次缺料后的验证中，避免给齐料订单新增逐槽大数操作。任何执行次数、乘积或累计需求达到 `Sat.SAT`，都丢弃本次临时结果，走原路径。保留入口工作上限、取消检查和随后调用 `planExactDiagnostic` 的默认方向编译。
- **会话和计数。** 快捷完成本身不花搜索预算，也不重置此前探测已花的预算。物料、配方身份、加权成本和补料后回放是等价性判据。`itemsProcessed` 与 `consumedSearchBudget` 记录实际工作。对混合探测逐笔检查 `budgetExhausted`，把少做的搜索与真正的预算截断分开。已有白盒测试要求“缺料必建 PreparedGraph”，应把这项断言收窄到确实需要回退的输入。[快路径测试](../src/test/java/com/moakiee/thunderbolt/core/planner/DeterministicOrdinaryDagFastPathTest.java) · [补料契约测试](../src/test/java/com/moakiee/thunderbolt/core/planner/ReplenishmentContractTest.java)

**可复现的验收样本。** 取 vanilla 安山岩（handle 25）的已准备配方。1 圆石与 1 闪长岩产 2 安山岩，2 圆石与 2 下界石英产 2 闪长岩，1 下界石英矿石产 1 下界石英。下单 1 个安山岩时，两条支路共需 3 圆石。用这三条原始配方重建子图，在当前求解器字节码上得到以下结果。

| 初始库存 | 可行 | 实际取用 | 缺料 | 执行次数（安山岩／闪长岩／下界石英） | 加权成本 |
| --- | --- | --- | --- | --- | ---: |
| 圆石 2，石英矿石 2 | 否 | 圆石 2，石英矿石 2 | 圆石 1 | 1 / 1 / 2 | 4 |
| 圆石 3，石英矿石 2 | 是 | 圆石 3，石英矿石 2 | 空 | 1 / 1 / 2 | 4 |

两次的总需求均为安山岩 1、闪长岩 1、圆石 3、下界石英 2、石英矿石 2。当前缺料结果的 `itemsProcessed` 为 3，齐料汇总为 5。实施时对照强制完整编译的结果，并独立用原库存加所报缺口回放。再覆盖两种叶子同时不足、共享中间料带余数、重复输入槽、部分中间库存、无配方目标、先缺料再齐料的同会话探测，以及饱和与取消回退。

## 2. 降低游戏端计划转换的固定分配

`FastCraftingPlanner.tryAttempt` 在核心返回后检查精确数量、投影同 ID 的逻辑材料组、计算 AE2 字节数并生成 CPU 计划。AWR 的计时到 `CraftPlannerV2.planDetailed` 返回为止，覆盖不到这段工作。先以 `FastCraftingPlannerPlanConversionTest` 的游戏对象构造普通订单，将首次含图导出的 `tryAttempt`、已编译图上的数量探测、核心返回至 AE2 计划建成的转换分别计时、计分配。[游戏入口及字节计算](../src/main/java/com/moakiee/thunderbolt/core/crafting/planner/FastCraftingPlanner.java) · [计划转换测试](../src/test/java/com/moakiee/thunderbolt/ae2/crafting/FastCraftingPlannerPlanConversionTest.java) · [AWR 计量边界](../scripts/awr-benchmark/AwrBench.java)

| 可单独提交的改动 | 省下的工作 | 等价条件与对照 |
| --- | --- | --- |
| 无逻辑组时直接使用原计划 | `IdOnlyInputGroups.project` 对普通成功单也创建新计划及三张 `LinkedHashMap`，复制配方次数和总需求 | 游戏导出器每个逻辑组通过 `CraftPattern.tagConversion` 注册成员。对于该导出器产出的图，可用现有 `!compiled.graph.hasTagConversions()` 作为跳过投影的充分条件，保留 `needsExact` 的原有计算顺序。普通和精确预览两处都核对。含虚拟边时沿用投影，验证物理成员、单位倍率、缺料合并及 CPU 任务来源。 |
| 单候选输入槽跳过模糊去重 | `fuzzyNodeReduction` 现在为每个槽创建 `HashSet`，再计算命中键数减一 | 单次读取 `getPossibleInputs()`，候选数小于 2 时贡献必为 0。多候选继续按实际在 `grossDemand` 出现的不同键计数，保留同一物理样板只计算一次的身份规则。用重复候选键、多个模糊变体共用样板和普通九槽样板对照最终字节数。 |

先测无逻辑组的 1 层、8 层和同会话多数量订单，再测包含同 ID 替代、发射器、耐久工具及大数预览的订单。逐项核对字节数、CPU 样板及次数、使用／缺少／发射物品和模拟状态。图导出已有会话复用，补料模拟也有已构建结果可复用，测量时记录是否真正调用了求解器。[逻辑组的构造与投影](../src/main/java/com/moakiee/thunderbolt/core/crafting/planner/IdOnlyInputGroups.java) · [同 ID 选料测试](../src/test/java/com/moakiee/thunderbolt/core/planner/FastCraftingPlannerIdOnlyCraftableVariantTest.java)

## 3. 按重复探测的分配决定是否复用工作数组

同一 `PlanningSession` 已复用拓扑。每次数量探测仍会新建 `need`、`fired`，实际取用库存时还会建 `used`，随后独立生成返回计划的映射。先在第一项合入后的基线上拆分临时数组和结果映射各占的 B/单，同时记录每次计算的探测次数和实际访问键数。若分配集中在返回映射，结束数组复用实验。

若重复探测的数组成本显著，先试只在同一计算第二次使用时保留工作数组，短链用 `Arrays.fill` 清零。以首单、同会话 4 次和 8 次探测分别对照。长图只有在实际触及键远少于总键数时，再单独试记录已写入的键。OR-Tools 的 `SparseBitset` 同时提供按触及位置和整段清空两条路径，选择依据是两种清零成本的交点。TB 应以 JVM 上的 `long[]` 实测这个交点。[OR-Tools 9.11 的两种清空方式](https://github.com/google/or-tools/blob/v9.11/ortools/util/bitset.h)

复用限于已绑定图、目标和线程的会话。安排“成功 → 缺料 → 饱和回退 → 成功”序列，另测中途取消后的清理。下一次进入前所有写过的槽都必须归零。保存每笔返回值，在后续探测完成后重新比较其映射。对大图同时记录会话结束前的保留字节，避免以常驻内存换取很小的单次分配差额。

## 性能与合入判据

1. **先做当前基线的 A/A。** JDK 21、同一机器和核心亲和性，独立 JVM、关闭 JFR、`--jobs 1`。按请求记录中位、P95、线程分配 B/单及探测数。微秒级样本批量执行后除以操作数，每组消费结果。P95 标明取自单笔还是批均。历史 Core 12 的单轮耗时噪声约 ±10%–15%，最短请求可达 ±20%，以本轮相同样本的重复波动判断收益。JFR 另跑，只用于定位分配栈。
2. **每个改动单做 A/B/B/A。** 第一项要求差一件样本的时间与分配都在两个方向的比较中下降，齐料首单和不准入的订单保持在 A/A 波动内。第二项以完整 `tryAttempt` 和转换阶段两组数据判断收益。第三项以整串探测的总时间、总分配和会话保留量决定去留。若只改善单个方法且完整订单收益淹没在噪声里，停在该步。与时间窗相关的可行计划优化（FCO）按相同探测次数另表对照，同时保留整笔原始结果。
3. **再跑既有回归。** 先跑 vanilla/small 的 8 笔和 Core 12，再以 Full 556 笔普通单及 1 笔 S3 大数单核对分类、库存、加权成本和独立回放。保留预算截断、已知可行漏解和经证明的缺料各自的记录。验收要求无新增错误可行、无效计划、异常或无法判定的回放，无可复现的成本或覆盖退步。S4 与大数用作回归对照，优化优先级由常见订单决定。

准备输入和 `$plannerBenchArgs` 的定义见现有基准文档。以下命令从仓库根目录运行，用于取得通用路径的对照。每次测量使用独立输出目录。第一项的缺料对照使用上文给出的独立子图，因为冻结的 8 笔均未命中该形状。[基准准备、分档与比较命令](planner-complex-workloads.zh-CN.md)

```powershell
python scripts/planner-stress/run.py @plannerBenchArgs --profile extended `
    --dataset recipes-vanilla --dataset recipes-small --jobs 1 --warmup 3 --repeats 15 `
    --output build/planner-compare/common-orders-a1

.\gradlew.bat test --tests '*DeterministicOrdinaryDagFastPathTest' --tests '*ReplenishmentContractTest'
.\gradlew.bat test --tests '*FastCraftingPlannerPlanConversionTest' --tests '*FastCraftingPlannerIdOnlyCraftableVariantTest'
```
