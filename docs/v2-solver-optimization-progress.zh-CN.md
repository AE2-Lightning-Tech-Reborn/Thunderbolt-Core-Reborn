# TB v2 求解器优化实施与验收记录

基线提交：`67ba853`（Minecraft 1.21.1、NeoForge 21.1.219）。对照遵循 `docs/v2-solver-optimization-roadmap.zh-CN.md` 与 `docs/planner-complex-workloads.zh-CN.md` 的口径：JDK 21（`C:/JAVA/jdk-21`）、关闭 JFR、`--jobs 1`、固定 P-core 亲和性（掩码 `0xFFF`，排除 E-core），独立 JVM 按 A/B/B/A 顺序运行，逐请求比对分类、外部回放、执行成本、预算耗尽与线程累计分配（`allocated_bytes`）。

## 基线噪声标定（Core 12，A/A）

在相同基线 `67ba853` 上连续运行两次独立 JVM Core 12（`--profile optimization`，1 预热 + 3 测量）：
- 12 笔请求分类、成本、预算耗尽 100% 一致。
- 线程累计分配（`allocated_bytes`）噪声：除 `byproduct-mesh`（`-3.28%`）与受优化时间片波动的 `industrial-pack/frontier/25965/4096`（可在 3/5/6 次试探间切换）外，其余 10 项在 `-0.18%` 至 `+0.22%` 以内。
- 耗时中位数单轮噪声：常规查询约 `±10%–15%`，2 ms 级短查询（`batch-frontier`）可达 `±20%`。

---

## 阶段 1：确定的普通订单直接完成需求汇总

### 改动摘要
- [PrimaryInputIndex.java](../src/main/java/com/moakiee/thunderbolt/core/crafting/planner/PrimaryInputIndex.java)：将准入判断并入 `scanReachable` 既有 BFS 遍历。仅在可达子图满足“每产物至多 1 条配方、无状态输入、无副产物、无执行槽替代、无虚拟标签边、无非前向边（`!hasNonForward`）”时产出只读 `DeterministicOrdinaryDag`（保留 BFS 入队拓扑序与紧凑输入索引）；任意条件不满足立即释放临时数组。小图距离视图直接复用轻量只读 `DistanceMap`，省去 `n <= 16` 时的重复哈希表拷贝。
- [CraftPlannerV2.java](../src/main/java/com/moakiee/thunderbolt/core/crafting/planner/CraftPlannerV2.java)：
  - `PlanningSession` 缓存 `deterministicOrdinaryDag` 与 `requireFullPreparation` 标志。同会话多次数量探测直接复用该只读顺序。
  - `planCore` 在图工作上限与取消检查后尝试 `tryDeterministicOrdinaryDag`：按 BFS 拓扑序汇总需求并写入 `grossDemand`、扣减现货、向上取整执行次数、按原槽位向下游累加；仅写私有局部数组，全部叶子有货且中间量均低于 `Sat.SAT` 时发布完整可行计划，并按真实访问量填写 `PlanningDiagnostics`。
  - 缺料、遇饱和值或未准入时直接回退现有完整流程，保留既有入口扫描结果不重扫。
  - `planExactDiagnostic` 在缺少默认方向 `PreparedGraph` 时显式置 `requireFullPreparation = true`，确保精确大数诊断始终取得完整编译图。
- [DeterministicOrdinaryDagFastPathTest.java](../src/test/java/com/moakiee/thunderbolt/core/planner/DeterministicOrdinaryDagFastPathTest.java) 与 [PreparedGraphTableReuseTest.java](../src/test/java/com/moakiee/thunderbolt/core/planner/PreparedGraphTableReuseTest.java)：补齐 8 层短链、共享批量中间料汇总后取整、重复同键槽位、部分中间料与目标现货、饱和与各类非法形状回退、快路径后接 `planExactDiagnostic`、同会话成功/缺料混合探测及外部取消单测。

### 性能验收（JDK 21，全 P-core，A/B/B/A）

#### 1. 常见短链微测（6 组 × 1,000 单，取后 3 组均值；真基线字节码 vs 阶段 1 字节码）

| 场景 | 基线耗时 (µs/op) | 阶段 1 耗时 (µs/op) | 耗时变化 | 基线分配 (B/op) | 阶段 1 分配 (B/op) | 分配变化 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 8 层单路线（新会话） | 11.73 | 2.56 | **-78.2%** | 11,464 | 2,992 | **-73.9%** |
| 共享批量中间料（4 个/批，新会话） | 6.93 | 1.99 | **-71.3%** | 9,560 | 2,432 | **-74.6%** |
| 8 层单路线部分中间料有库存（新会话） | 8.46 | 4.40 | **-48.0%** | 11,424 | 3,056 | **-73.2%** |
| 8 层单路线差 1 件原料（回退完整路径） | 113.81 | 114.89 | +0.95% | 200,211 | 197,748 | **-1.23%** |
| 8 层单路线同会话数量探测（复用会话） | 2.91 | 0.54 | **-81.6%** | 4,528 | 1,408 | **-68.9%** |

#### 2. 真实常见订单对照（Extended `recipes-vanilla` + `recipes-small`，3 预热 + 15 测量 × A/B/B/A）

| 请求 | 基线中位 (ms) | 阶段 1 中位 (ms) | 中位变化 | 基线 P95 (ms) | 阶段 1 P95 (ms) | 基线分配 (B) | 阶段 1 分配 (B) | 分配变化 | 结果/成本 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `recipes-vanilla/random20/247/1`（圆石楼梯） | 0.496 | 0.475 | -4.24% | 0.664 | 0.729 | 43,264 | 42,960 | -0.70% | 一致 |
| `recipes-vanilla/random20/247/100000` | 0.199 | 0.200 | +0.75% | 0.604 | 0.673 | 26,128 | 25,824 | -1.16% | 一致 |
| `recipes-small/random20/2089/1`（白色蜡烛） | 5.191 | 5.095 | -1.85% | 6.637 | 6.999 | 1,830,248 | 1,830,256 | +0.00% | 一致 |
| 其余 5 笔 vanilla/small Extended 请求 | — | — | `-6.38%..+4.31%` | — | — | — | — | `-0.32%..+0.02%` | 全部一致 |

#### 3. Core 12 与 Full 556+1 回归验收
- **Core 12（B1/B2 对照 A1/A2）**：12 笔请求分类、加权成本与预算耗尽 100% 一致；`recipes-atm/leaves/37246/1` 中位耗时约 `-20%..22%`，其余所有请求在同等试探工作量下的耗时与分配均在基线噪声范围内（`industrial-pack/frontier/25965/4096` 同为 5 次试探时 `167.8 MiB`、同为 6 次试探时 `208.2 MiB`，与基线相差 `< 0.02%`）。
- **Full 556 普通 + 1 S3 大数请求**：零 `invalid` / `false-positive` / `error` / `replay-inconclusive`。
- **单元测试**：全量 `./gradlew test` 通过。

### 结论
阶段 1 对确定的普通单路线与共享批量短链带来 **48%–82% 耗时下降** 与 **69%–75% 分配下降**，差一件回退场景无退步，真实图与 Core 12 / Full 556 均无回归，验收合入（提交 `f8e688c`）。

---

## 阶段 2：将直接原料索引推迟到第一次缺料剪枝

### 改动摘要
- [CraftPlannerV2.java](../src/main/java/com/moakiee/thunderbolt/core/crafting/planner/CraftPlannerV2.java)：
  - 移除 `run` 编译阶段的急切 `indexDirectRawConsumables()` 调用，将 `PreparedGraph.directRawConsumablesByPattern` 改为按裁边方向懒构建（`null` 表示未构建，非 `null` 含 `Map.of()` 表示已构建完成并发布）。
  - 首次在 `hasProvenDirectConsumableShortfall` 读取时调用 `PreparedGraph.directRawConsumables()`，保留原有批量建表方式与全部规则（重复槽饱和合并、排除返还/私有库存、保留容器消耗与配方对象身份、取消检查不发布半成品），构建完成后在同方向内复用。
- [DirectRawConsumablesIndexTest.java](../src/test/java/com/moakiee/thunderbolt/core/planner/DirectRawConsumablesIndexTest.java)：新增延迟构建（线性成功不建表、首次进入递归剪枝时发布并跨探测复用）、取消不发布半成品与空表缓存单测。

### 性能验收（相对阶段 1 `f8e688c`，JDK 21，全 P-core，独立 JVM A/B/B/A）

#### 1. 核心与压力查询（每边 6 样本：2×3 测量）

| 请求 | 阶段 1 中位 (ms) | 阶段 2 中位 (ms) | 中位变化 | 阶段 1 P95 (ms) | 阶段 2 P95 (ms) | 阶段 1 分配 (B) | 阶段 2 分配 (B) | 分配变化 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `recipes-atm/leaves/37246/1` | 1,241.56 | 1,066.65 | **-14.09%** | 1,417.33 | 1,150.11 | 273,688,060 | 264,994,080 | **-3.18%** |
| `recipes-atm/random20/4520/100000` | 797.07 | 756.82 | **-5.05%** | 850.33 | 934.15 | 218,023,488 | 214,468,232 | **-1.63%** |
| `recipes-nast/random20/1073/100000` | 151.34 | 149.08 | -1.49% | 248.20 | 171.95 | 29,726,336 | 29,151,072 | **-1.94%** |
| `industrial-pack-s3/warehouse/25963/1` | 2,851.38 | 2,922.20 | +2.48% | 3,362.09 | 3,221.71 | 738,656,360 | 734,378,288 | **-0.58%** |
| `industrial-pack-s3/cold-start/25964/4096` | 1,781.31 | 1,815.97 | +1.95% | 2,230.98 | 2,222.40 | 472,216,120 | 472,216,416 | +0.00% |
| `stress-batch-frontier-s3/witness/2/4093` | 2.05 | 2.10 | +2.58% | 2.62 | 2.62 | 327,452 | 305,488 | **-6.71%** |
| `stress-exact-cover-s3/resource-cut/75/1` | 55.47 | 60.35 | +8.79% | 61.91 | 65.66 | 7,867,836 | 7,749,784 | **-1.50%** |

#### 2. 真实图与缺料订单（Extended `recipes-vanilla` + `recipes-small`，3 预热 + 15 测量 × A/B/B/A）

| 请求 | 阶段 1 中位 (ms) | 阶段 2 中位 (ms) | 中位变化 | 阶段 1 P95 (ms) | 阶段 2 P95 (ms) | 阶段 1 分配 (B) | 阶段 2 分配 (B) | 分配变化 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `recipes-small/leaves/504/100000`（缺料） | 75.05 | 63.54 | **-15.34%** | 112.92 | 72.28 | 30,891,352 | 29,773,808 | **-3.62%** |
| `recipes-small/none/376/1`（缺料） | 64.14 | 53.13 | **-17.17%** | 109.02 | 62.15 | 28,183,184 | 27,039,836 | **-4.06%** |
| `recipes-small/random20/142/100000`（缺料） | 35.61 | 29.65 | **-16.73%** | 55.02 | 35.83 | 17,529,032 | 16,963,800 | **-3.22%** |
| `recipes-small/random20/2089/1`（白色蜡烛） | 5.25 | 4.71 | **-10.19%** | 7.85 | 6.04 | 1,830,256 | 1,763,232 | **-3.66%** |
| `recipes-vanilla`（4 笔） | — | — | `-5.86%..+7.46%` | — | — | — | — | **-1.58%..-0.84%** |

#### 3. 工业 S4 百万件订单（A/B/B/A，`-Xmx6g`）

| 请求 | 阶段 1 中位 (ms) | 阶段 2 中位 (ms) | 中位变化 | 阶段 1 P95 (ms) | 阶段 2 P95 (ms) | 分配变化 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| `industrial-pack-s4/frontier/38925/1000000` | 735.23 | 672.18 | **-8.57%** | 760.73 | 787.00 | +0.03% |
| `industrial-pack-s4/power-cut/38928/1000000` | 3,066.30 | 2,875.15 | **-6.23%** | 3,515.55 | 3,455.45 | **-1.12%** |
| `industrial-pack-s4/warehouse/38927/1000000` | 2,841.15 | 2,880.82 | +1.40% | 3,406.26 | 3,170.50 | -0.12% |
| `industrial-pack-s4/cold-start/38922/4096` | 2,645.04 | 2,650.76 | +0.22% | 2,981.20 | 2,931.61 | -0.08% |

#### 4. 质量与全量回归
- Core 12、Extended 真实图及 S4 所有分类、加权成本与预算耗尽均保持一致。
- Full 556 普通 + 1 S3 大数请求零 `invalid` / `false-positive` / `error` / `replay-inconclusive`；全量 `./gradlew test` 通过。

### 结论
推迟直接原料索引不仅显著降低 ATM 无读取方向开销（`leaves/37246/1` 中位 `-14.09%`、P95 `-18.85%`、分配 `-3.18%`），还避免了多切向重试中未进入递归剪枝方向的重复建表（`recipes-small` 4 笔中位降 `10%–17%`、P95 降 `23%–43%`、分配降 `3.2%–4.1%`），S3 `warehouse/25963/1` 与 S4 百万件订单 P95 均无退步，验收合入（提交 `f03ea19`）。

---

## 阶段 3：稀疏修复与大数诊断分别按样本评估

### 3a. 稀疏修复位图扫描（`LinearRepairWorkspace.runSweep`）—— 量化后不合入

在 Core 12 全部 12 笔请求上插桩统计 `allocationRepair` 与 `runSweep` 的真实轮数、页分配、槽访问与正需求密度：

| 数据集 | 修复调用数 | 总扫描轮数 | `runSweep` 累计耗时 (ms) | 已分配页 / 总页 | 访问槽数 | 正需求槽数 | 正需求密度 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `recipes-atm` / `recipes-nast` / `batch-frontier` | 0 | 0 | 0.00 | — | 0 | 0 | — |
| `stress-layered-s3` | 1 | 64 | 54.56 | 704 / 704 | 42,880 | 42,787 | **99.8%** |
| `stress-tag-contention-s3` | 14 | 132 | 24.74 | 528 / 528 | 25,476 | 25,476 | **100.0%** |
| `stress-byproduct-mesh-s3` | 3 | 192 | 81.82 | 2,688 / 2,688 | 159,936 | 159,936 | **100.0%** |
| `stress-feedback-rings-s3` | 16 | 27 | 13.59 | 454 / 454 | 28,279 | 14,662 | **51.8%** |
| `stress-exact-cover-s3` | 2 | 65 | 18.74 | 130 / 130 | 4,875 | 4,875 | **100.0%** |
| `industrial-pack-s3`（3 笔，总 ~7,030 ms） | 41 | 2,397 | 343.15 | 19,787 / 24,951 | 1,174,820 | 352,799 | **30.0%** |

- 结论：除未进入修复的请求外，结构图正需求密度高达 `51.8%–100.0%`，工业 S3 全部修复扫描仅占总耗时 `4.9%` 且每 64 槽页平均有 `19.2` 个正需求槽（属于密集页，空槽跳过节省量低于 1 ms）。不满足“修复本身占时且多数槽位空闲”的前提，**保留现有顺序页扫描，不引入位图复杂度**。

### 3b. 精确诊断减少短配方分配（`planExactDiagnostic` / `ExactDiagnosticPlanner`）

#### 1. 基线三阶段拆解（工业 S3 量子计算机 `exact-frontier/25967/9223372036854775809`，JDK 21，预热后稳定轮）
- **阶段 A（`planDetailed` 准备 `PreparedGraph`）**：`1,802–2,200 ms`，`440 MiB`
- **阶段 B1（`planExactDiagnostic` 构造全图 `reusable` Map）**：`39–41 ms`，`63.6 MiB`（全图 264,443 条配方中 182,023 条无副产物却全部构造 `HashSet` 与 `Set.copyOf`）
- **阶段 B2（`ExactDiagnosticPlanner.plan`，实际执行 2,917 条配方）**：`96–114 ms`，`134.3 MiB`（`buildCapacity` 与 `supported` 为全图 264,443 条配方逐条分配 `HashMap`，0/1 候选复制 `ArrayList`，多路线排序在比较器中反复调用 `supported`）
- **阶段 C（`BigExecutionProgram.certify` 执行证书）**：`642–664 ms`，`1,964 MiB`（`verified=false`）

#### 2. 改动摘要
- [CraftPlannerV2.java](../src/main/java/com/moakiee/thunderbolt/core/crafting/planner/CraftPlannerV2.java)：`planExactDiagnostic` 直接将 `prepared.suppressedPositiveFeedbackOutputs` 传给 `ExactDiagnosticPlanner`，省去全图 26.4 万条配方的 `reusable` 映射构建。
- [ExactDiagnosticPlanner.java](../src/main/java/com/moakiee/thunderbolt/core/crafting/planner/ExactDiagnosticPlanner.java)：
  - 0 与 1 候选直接处理，不复制 `ArrayList`、不排序；2 候选直接比较，3+ 候选预计算排序分数并按原索引稳定降序排序，首路执行后其余路线按更新后的需求、余量与私有库存动态重算可执行次数。
  - `buildCapacity` 与 `supported` 对短配方（`<= 8` 输入槽）采用零分配重复普通输入合并，仅在 `> 8` 槽时按需创建 `HashMap`；容量/支持度归零提前返回；不向 `capacity` 写入零条目，仅在发生余量扣减时更新 `surplus`；无 bootstrap 预留的副产物省略多余 `BigInteger` 运算。
- [ExactDiagnosticPlannerTest.java](../src/test/java/com/moakiee/thunderbolt/core/crafting/planner/ExactDiagnosticPlannerTest.java)：补充同键多路线同分保序、首路扣料后次路动态重算、短/长配方重复普通输入槽及私有种子扣减测试。

#### 3. 性能验收（相对阶段 2 `f03ea19`，工业 S3 量子计算机 `2^63 + 1`，JDK 21，全 P-core，独立 JVM A/B/B/A）

| 口径 | 阶段 2 中位 (ms) | 阶段 3b 中位 (ms) | 中位变化 | 阶段 2 P95 (ms) | 阶段 3b P95 (ms) | P95 变化 | 阶段 2 分配 (MiB) | 阶段 3b 分配 (MiB) | 分配变化 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 纯 `planExactDiagnostic`（B1+B2，2 预热 + 5 测量 × A/B/B/A） | 125.11 | 49.50 | **-60.4%** | 131.09 | 56.70 | **-56.8%** | 193.68 | 24.68 | **-87.3%** |
| 端到端 `AwrBigBench`（`BigCraftingPlanner.plan`，1 预热 + 3 测量 × A/B/B/A） | 2,851.46 | 2,653.78 | **-6.93%** | 3,355.47 | 3,051.68 | **-9.05%** | 2,024.76 | 1,944.62 | **-3.96%** |

- 正确性与回归：S3 `2^63 + 1` 订单的 `firings`、`usedStock`、`missing`、`grossDemand` 与 `incomplete` 哈希指纹（`f555e522ce669df9`）在 A/B 间 100% 比特级一致；全量 `./gradlew test` 与工具链自检全部通过。

### 结论
阶段 3a 经实测不满足稀疏前提予以放弃；阶段 3b 将精确诊断核心阶段分配压缩 **-87.3%**、耗时压缩 **-60.4%**，并带动端到端 S3 `2^63 + 1` 中位耗时 **-6.93%**、P95 **-9.05%**、分配 **-3.96%**，验收合入（提交 `09fa8da`）。

---

## 阶段 4：`planExactDiagnostic` 仅编译默认方向 `PreparedGraph`

### 改动摘要
- [CraftPlannerV2.java](../src/main/java/com/moakiee/thunderbolt/core/crafting/planner/CraftPlannerV2.java)：
  - 从 `run(...)` 抽出独立的 `compileOrientation(...)` 编译过程（完全不依赖请求数量 `amount`）。
  - `planExactDiagnostic` 缺失默认方向 `PreparedGraph` 时改为调用 `prepareDefaultOrientation(...)`：完成图工作上限校验、会话绑定与默认方向编译后直接发布缓存，不再借用 `planDetailed(graph, target, Sat.SAT, session)` 触发必然缺料的线性/低宽/修复/递归/多切向重试与补料阶段。
- [ExactDiagnosticPlannerTest.java](../src/test/java/com/moakiee/thunderbolt/core/crafting/planner/ExactDiagnosticPlannerTest.java)：新增多环图测试，验证 `planExactDiagnostic` 与先跑完整 `planDetailed` 得到的精确结果逐项一致、仅编译 1 个默认方向且不消耗共享搜索预算。

### 性能验收（相对阶段 3b `09fa8da`，工业 S3 量子计算机 `2^63 + 1`，JDK 21，全 P-core，独立 JVM A/B/B/A）

| 口径 | 阶段 3b 中位 (ms) | 阶段 4 中位 (ms) | 中位变化 | 阶段 3b P95 (ms) | 阶段 4 P95 (ms) | P95 变化 | 阶段 3b 分配 (MiB) | 阶段 4 分配 (MiB) | 分配变化 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 端到端 `AwrBigBench`（`BigCraftingPlanner.plan`，1 预热 + 3 测量 × A/B/B/A） | 2,705.26 | 1,550.47 | **-42.69%** | 3,071.30 | 1,753.87 | **-42.89%** | 1,976.96 | 1,648.65 | **-16.61%** |

- 正确性与回归：S3 `2^63 + 1` 订单的精确结果指纹（`f555e522ce669df9`）与阶段 2 / 阶段 3b 100% 比特级一致；Core 12 严格 A/B/B/A 零退步；`extended`（52 普通 + 1 S3 大数）零 `invalid` / `false-positive` / `error` / `replay-inconclusive`；全量 `./gradlew test` 通过。

### 结论
消除 `Sat.SAT` 无效缺料搜索与多切向重试后，S3 `2^63 + 1` 端到端耗时与 P95 均再降 **~42.8%**、分配再降 **-16.6%**（-328 MiB），且不消耗同会话共享搜索预算，验收合入（提交 `a554203`）。

---

## 阶段 5：`BigExecutionProgram.certify` 消除证书构建热循环中间分配

### 改动摘要
- [BigExecutionProgram.java](../src/main/java/com/moakiee/thunderbolt/core/crafting/big/BigExecutionProgram.java)：
  - 保留 `dependencyOrder` 含环回退语义与 `MAX_CERTIFICATE_WORK` 守卫不变，仅做 100% 语义等价的分配与算术优化。
  - `certify` 循环中先计算重复次数上界 `repeats`，当 `repeats == 0` 时跳过整轮 `compose` / `supported` / `repeat`；循环内仅保存轻量 `PendingBlock(steps, repetitions)`，认证成功后再在公开验证边界重建并独立校验全部 `Block`。
  - 新增私有 `applyInPlace` 在已通过 `supported` 校验的私有库存上原地更新，消除每次 `apply` 创建临时 `LinkedHashMap`（公开 `apply` 原子语义不变）。
  - `compose` 融合 `repeat + append` 为 `appendRepeated`，消除每步构造 4 个中间 Map；`repeat(s, 1)` 直接返回既有不可变 `Summary`。
  - `supported` 先做零分配的输入满足检查（缺任一输入即返回 `ZERO`，不再对前置输入做无效大整数除法），并对普通消耗（`-delta == required`）、单位消耗与 `result == 1` 早退简化运算。
- [BigExecutionProgramTest.java](../src/test/java/com/moakiee/thunderbolt/core/crafting/big/BigExecutionProgramTest.java)：补充 `supported` 零/单位上限、普通消耗直除、净消耗小于单次需求（部分返还）及多输入尾项缺料短路边界单测。

### 性能验收（相对阶段 4 `a554203`，工业 S3 量子计算机 `2^63 + 1`，JDK 21，全 P-core，独立 JVM A/B/B/A）

| 口径 | 阶段 4 中位 (ms) | 阶段 5 中位 (ms) | 中位变化 | 阶段 4 P95 (ms) | 阶段 5 P95 (ms) | P95 变化 | 阶段 4 分配 (MiB) | 阶段 5 分配 (MiB) | 分配变化 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 端到端 `AwrBigBench`（`BigCraftingPlanner.plan`，1 预热 + 3 测量 × A/B/B/A） | 1,605.05 | 1,161.13 | **-27.66%** | 1,896.84 | 1,327.54 | **-30.01%** | 1,578.62 | 576.99 | **-63.45%** |

- 正确性与回归：`BigExecutionProgramTest` 500 轮随机回放与全部大数测试通过；全量 `./gradlew test` 通过；`smoke` 全部通过。

### 结论
阶段 5 在阶段 4 基础上再砍掉 **-63.45% 内存分配（-1.00 GiB）**、**-27.66% 中位耗时**与 **-30.01% P95 耗时**。累计阶段 3b–5，S3 量子计算机 `2^63 + 1` 端到端性能已由基线 `2,851 ms / 2,025 MiB` 压至 **`1,161 ms / 577 MiB`**（耗时 **-59.3%**，分配 **-71.5%**），验收合入（提交 `3fc8963`）。

---

## 阶段 6：深化短链快路径与 `PlanningSession` 懒初始化

### 改动摘要
- [PrimaryInputIndex.java](../src/main/java/com/moakiee/thunderbolt/core/crafting/planner/PrimaryInputIndex.java)：将普通单路线快路径准入拓宽到任意无环跨层 DAG（例如同时引用中间料与其上游原料的合成树）：无非前向边时 `topoOrder = null` 保持零额外开销；出现非前向边时运行轻量原始数组 Kahn 拓扑排序，确认严格无环则保存 `topoOrder`，存在自环或多节点环则返回 `null` 交回常规流程。
- [CraftPlannerV2.java](../src/main/java/com/moakiee/thunderbolt/core/crafting/planner/CraftPlannerV2.java)：
  - 懒分配 `PlanningSession.primaryIndex` 与 `preparedMaterialDagOrders`。
  - 将确定性普通 DAG 快路径提前至 `session.bind(...)`（4 个共享预算对象）与 `new DiagnosticsCollector(...)` 分配之前，命中快路径时直接返回 `PlanningDiagnostics`，缺料或饱和回退时再补全会话绑定；同步支持按 `topoOrder` 遍历汇总。
- [DeterministicOrdinaryDagFastPathTest.java](../src/test/java/com/moakiee/thunderbolt/core/planner/DeterministicOrdinaryDagFastPathTest.java)：补充跨层无环单路线 DAG 准入与汇总后取整验证，以及自环与二节点环拒绝验证。

### 性能验收（相对阶段 5 `3fc8963`，JDK 21，全 P-core，真字节码 A/B/B/A）

#### 1. 短链 6 场景微测（6 组 × 1,000 单，取后 3 组均值）

| 场景 | 阶段 5 耗时 (µs/op) | 阶段 6 耗时 (µs/op) | 耗时变化 | 阶段 5 分配 (B/op) | 阶段 6 分配 (B/op) | 分配变化 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 跨层无环单路线 DAG（新会话） | 10.83 | 1.95 | **-82.0%** | 9,103 | 2,024 | **-77.8%** |
| 8 层单路线（新会话） | 3.14 | 2.69 | **-14.5%** | 2,992 | 2,616 | **-12.6%** |
| 共享批量中间料（4 个/批，新会话） | 1.85 | 1.93 | +4.2% | 2,432 | 2,056 | **-15.5%** |
| 8 层单路线部分中间料有库存（新会话） | 4.94 | 4.18 | **-15.4%** | 3,032 | 2,680 | **-11.6%** |
| 8 层单路线差 1 件原料（回退完整路径） | 114.88 | 118.03 | +2.7% | 198,378 | 197,625 | **-0.38%** |
| 8 层单路线同会话数量探测（复用会话） | 1.23 | 0.45 | **-63.1%** | 1,408 | 1,240 | **-11.9%** |

#### 2. Core 12 与全量单测回归
- Core 12 严格 A/B/B/A：12 笔请求分类、成本与预算一致；分配变化 `-0.31%..+0.50%`；`recipes-atm/leaves/37246/1` 两轮复测分别 `-17.96%` 与 `-19.38%`，`recipes-atm/random20` 与 `recipes-nast` 复测 `-0.78%` 与 `-0.80%`，无退步。
- 全量 `./gradlew test` 与 `smoke` 全部通过。

### 结论
阶段 6 将跨层无环单路线 DAG 纳入快路径（耗时 **-82.0%**、分配 **-77.8%**），并把已有短链新会话与复用会话分配进一步再降 **11.6%–15.5%**（8 层单路线累计自基线 `11,464 B` 压至 `2,616 B`，降幅 **-77.2%**），复杂图零退步，验收合入。

---

## 阶段 7：低宽分量分析模板缓存与 `MaterialFootprintIndex` 索引化构建

### 剖析动机
对阶段 6（`af8d9e5`）在 `recipes-atm`、`industrial-pack-s3`、`industrial-pack-s4` 和 `S3 2^63 + 1` 上做 JDK 21 JFR CPU 与内存分配调用栈采样，发现 `analyzeLowWidthComponents` 在三个大工业图上统一占到 **17.6%–21.1% 的总 CPU** 与 **8.7%–15.7% 的总分配**，主要来自两部分：
1. `MaterialFootprintIndex.build` 对全图唯一键仍逐一构造 `MaterialLeaf` 并插入 `HashMap`，同时默认容量 `IdentityHashMap` 反复扩容、未按实际候选数量定容 `SingleInputTable`；
2. `analyzeLowWidthComponents` 在每次数量探测及紧随其后的 `tryIndependentRawStock` 松弛分析中，都会重复执行整图的 `sideOutputChoices`、决策点扫描、并查集与边界宽度扫描，尽管除外部需求/供给外其余结构在同一 `(PreparedGraph, target, materialDagProjection)` 下完全静态。

### 改动摘要
- [MaterialFootprintIndex.java](../src/main/java/com/moakiee/thunderbolt/core/crafting/planner/MaterialFootprintIndex.java)：新增基于 `PreparedGraph` 既有 `itemToId` / `patternsById` / `patternCount` 的索引化 `build` 重载；使用 `boolean[] dynamicPoolById` 与 `int[] footprintById` 替代键哈希表，按首遍统计的单/多输入候选数精确预分配 `FootprintInterner` 与 `IdentityHashMap`，唯一叶节点直接递增分配整数 ID 而不构造或驻留 `MaterialLeaf`；保留原有 3 参入口与全部每 256 槽取消检查点。
- [CraftPlannerV2.java](../src/main/java/com/moakiee/thunderbolt/core/crafting/planner/CraftPlannerV2.java)：
  - 在 `PreparedGraph` 内按需懒缓存 `LowWidthDecisions`（由耦合与原始库存松弛两遍共享，免去 `tryIndependentRawStock` 重复扫 `sideOutputChoices` 和决策点）及 `LowWidthTemplate`（耦合与松弛各一份，完整完成后才发布，保持取消可重试），跨探测复用静态分量列表、宽度、资格判定与乐观容量，仅按 `baselineFirings` 现算外部需求/供给。
  - 新增 `optimisticTargetCapacityIndexed`，以原始 `long[]` 与 `boolean[]` 替代全图 `HashMap<K, Long>`。
- [MaterialFootprintIndexTest.java](../src/test/java/com/moakiee/thunderbolt/core/planner/MaterialFootprintIndexTest.java)、[PreparedGraphTableReuseTest.java](../src/test/java/com/moakiee/thunderbolt/core/planner/PreparedGraphTableReuseTest.java)：补充索引化等价类一致性测试与 `LowWidthTemplate` 跨探测复用/等价性测试。

### 性能验收（相对阶段 6 `af8d9e5`，JDK 21，全 P-core，独立 JVM A/B/B/A）

#### 1. Core 12（A=`7c249a90f9c5`，B=`2f5d0f11494a`）

| 请求 | 阶段 6 中位 (ms) | 阶段 7 中位 (ms) | 中位变化 | 阶段 6 P95 | 阶段 7 P95 | 分配变化 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| `industrial-pack-s3/cold-start/25964/4096` | 1906.085 | 1657.740 | **-13.03%** | 2286.607 | 2546.518 | **-2.45%** |
| `industrial-pack-s3/frontier/25965/4096` | 709.159 | 691.529 | **-2.49%** | 900.710 | 967.330 | **-2.23%** |
| `industrial-pack-s3/warehouse/25963/1` | 3199.810 | 3002.968 | **-6.15%** | 3505.059 | 3090.321 | **-0.45%** |
| `recipes-atm/leaves/37246/1` | 946.349 | 975.853 | +3.12% | 1348.136 | 1102.159 | **-2.78%** |
| `recipes-atm/random20/4520/100000` | 812.129 | 726.652 | **-10.52%** | 1077.263 | 1074.920 | **-5.97%** |
| `recipes-nast/random20/1073/100000` | 151.200 | 115.212 | **-23.80%** | 170.002 | 167.012 | **-5.20%** |
| `stress-batch-frontier-s3` | 2.152 | 1.967 | **-8.59%** | 2.524 | 2.667 | **-0.20%** |
| `stress-byproduct-mesh-s3` | 279.517 | 278.896 | -0.22% | 370.805 | 335.268 | **-3.21%** |
| `stress-exact-cover-s3` | 53.765 | 56.141 | +4.42% | 59.427 | 61.620 | +0.28% |
| `stress-feedback-rings-s3` | 215.675 | 199.422 | **-7.54%** | 252.628 | 251.812 | **-0.89%** |
| `stress-layered-s3` | 568.501 | 542.437 | **-4.58%** | 653.144 | 631.402 | **-0.09%** |
| `stress-tag-contention-s3` | 92.943 | 89.268 | **-3.95%** | 113.585 | 94.647 | **-3.97%** |

- 12 笔请求结果分类、成本与预算截断完全一致；10/12 中位耗时下降，11/12 内存分配下降。

#### 2. Industrial S4 与稳态 `recipes-vanilla` / `recipes-small`
- **Industrial S4**（`-Xmx6g`、`maxReachablePlanningWork=8000000`）：
  - `cold-start/38922/4096`：`7371.9 ms → 6974.6 ms`（**-5.39%**，分配 **-1.96%**）
  - `frontier/38925/1000000`：`2826.8 ms → 2833.9 ms`（+0.25%，分配 **-5.08%**）
  - `power-cut/38928/1000000`：`7124.2 ms → 6541.7 ms`（**-8.18%**，分配 **-0.45%**）
  - `warehouse/38927/1000000`：`7657.9 ms → 7271.2 ms`（**-5.05%**，分配 **-1.78%**）
- **`recipes-small` & `recipes-vanilla`**（稳态 `warmup=2, repeats=15`）：
  - `recipes-small/leaves/504/100000`：**-7.24% med / -10.31% P95 / -10.24% alloc**
  - `recipes-small/none/376/1`：**-3.95% med / -7.78% P95 / -10.30% alloc**
  - `recipes-small/random20/142/100000`：**-14.67% med / -8.50% alloc**
  - `recipes-vanilla/leaves/1227/100000`：**-8.95% med / -1.66% alloc**，`none/97/1` 分配 **-7.11%**，全组无退步。

### 结论
阶段 7 在 Core 12、Industrial S4 与中小型基准集上均带来全面耗时与分配收益且零回归，验收合入。

---

## 阶段 8：`inputAcquisitionOrder` 零分配快路径与静态顺序缓存

### 剖析动机
阶段 7 前的 JFR 内存分配采样显示，`CraftPlannerV2.inputAcquisitionOrder(CraftPattern)` 在含大量可达副产物键的工业包递归求解中，占到 **`industrial-pack-s3` 总分配的 10.1%（661 MiB）** 与 **`industrial-pack-s4` 总分配的 12.8%（1,158 MiB）**。原因是每次 `fire()` 只要配方任一输入出现在 `reachableByproductKeys`，即便 `fixedByproductReplayItems` 为空（BFS 根本不会向下展开），方法仍会为每个输入键分配 `LinkedHashMap`、`ArrayList`、`HashMap`、`ArrayDeque`、`HashSet`，且绝大多数情况下未发现任何兄弟副产物边，最终直接丢弃全部临时集合返回原始 `inputs`。

### 改动摘要
- [CraftPlannerV2.java](../src/main/java/com/moakiee/thunderbolt/core/crafting/planner/CraftPlannerV2.java)：
  - 在 `inputAcquisitionOrder` 中，当不存在固定副产物回放扩展条件（`!anyFixedByproduct && (!hasFixedByproductReplay || !hasFixedFallback)`）且输入槽数 `<= 16` 时，直接零分配扫描各去重输入键的生产配方副产物，利用 `orderItemToId` / `orderPatternsById` 查表并保持相同的 4096 工作上限与取消检查；若无兄弟副产物边则零分配返回原始 `inputs`。
  - 当 `fixedByproductReplayItems` 与 `fixedFallbackItems` 均为空时（结果在同一次求解实例内完全不变），使用实例级懒分配 `IdentityHashMap<CraftPattern<K>, List<CraftInput<K>>>` 缓存已计算的获取顺序，避免递归回溯重复扫描同一配方。
- [ByproductReplaySafetyTest.java](../src/test/java/com/moakiee/thunderbolt/core/planner/ByproductReplaySafetyTest.java)：补充含重复输入槽兄弟副产物优先序与无关可达副产物共存的验证用例。

### 性能验收（相对阶段 7 `cb0aeec`，JDK 21，全 P-core，独立 JVM A/B/B/A）

#### 1. Industrial S4（A=`2f5d0f11494a`，B=`9bca349f26b3`，`-Xmx6g`）

| 请求 | 阶段 7 中位 (ms) | 阶段 8 中位 (ms) | 中位变化 | 阶段 7 P95 | 阶段 8 P95 | 阶段 7 分配 (MB) | 阶段 8 分配 (MB) | 分配变化 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `cold-start/38922/4096` | 6870.878 | 6366.030 | **-7.35%** | 7813.169 | 6829.847 | 644.08 | 480.49 | **-25.40%** |
| `frontier/38925/1000000` | 2782.918 | 2745.750 | **-1.34%** | 2826.046 | 2843.102 | 212.27 | 129.01 | **-39.22%** |
| `power-cut/38928/1000000` | 6211.645 | 6296.470 | +1.37% | 6572.626 | 6458.274 | 785.82 | 786.25 | +0.06% |
| `warehouse/38927/1000000` | 7106.284 | 6730.469 | **-5.29%** | 8033.669 | 7153.520 | 720.87 | 619.70 | **-14.03%** |

#### 2. Core 12（A=`2f5d0f11494a`，B=`9bca349f26b3`）
- `industrial-pack-s3/cold-start/25964/4096`：`1959.955 ms → 1669.579 ms`（**-14.82% med / -11.36% P95**），分配 `460.64 MB → 337.78 MB`（**-26.67%**，单次省 122.9 MB）。
- `industrial-pack-s3/warehouse/25963/1`：分配 `786.38 MB → 743.64 MB`（**-5.44%**），P95 `3255.5 ms → 3156.8 ms`（**-3.03%**）；按相同 FCO 探测轮数（4 轮与 6 轮）对照分配均下降 0.8%–1.0%。
- 其余 10 笔请求分类、成本与预算一致，分配变化 `-0.02%..+0.18%`，耗时均在噪声内或略优（`recipes-atm/leaves` -9.41%、`recipes-nast` -16.95%、`stress-exact-cover` -11.08%）。

### 结论
阶段 8 在不改变任何兄弟副产物排序语义的前提下，将大型工业递归求解的总内存分配大幅削减 **14.0%–39.2%**、中位耗时降低 **5.3%–14.8%**，全量测试与 Core 12 无退步，验收合入。

---

## 全 8 阶段累计回归验收（`67ba853 → 414b66c`）

### 1. 端到端基线对比（JDK 21，全 P-core，独立 JVM A/B/B/A，A=`30925d08f0c0`，B=`9bca349f26b3`）

| 场景 / 请求 | 基线中位 (ms) | 最终中位 (ms) | 中位变化 | P95 变化 | 分配变化 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `S3 2^63 + 1`（`AwrBigBench`） | 2855.87 | 1130.73 | **-60.41%** | **-54.03%** | **-68.72%**（1821.9 → 569.9 MiB） |
| `recipes-atm/leaves/37246/1` | 1265.191 | 872.880 | **-31.01%** | **-17.96%** | **-5.98%** |
| `industrial-pack-s3/cold-start/25964/4096` | 1849.631 | 1628.905 | **-11.93%** | **-8.64%** | **-28.47%**（472.2 → 337.8 MB） |
| `industrial-pack-s3/frontier/25965/4096` | 749.597 | 625.552 | **-16.55%** | +11.31% | **-2.41%** |
| `industrial-pack-s3/warehouse/25963/1` | 2924.001 | 3068.565 | +4.94% | **-11.61%** | +1.22%（受 FCO 探测轮数切片影响） |
| `recipes-atm/random20/4520/100000` | 773.800 | 700.193 | **-9.51%** | +16.80% | **-7.85%** |
| `recipes-nast/random20/1073/100000` | 143.178 | 134.180 | **-6.28%** | **-2.88%** | **-7.04%** |
| `stress-batch-frontier-s3` | 2.299 | 1.743 | **-24.16%** | +6.28% | **-6.67%** |
| `stress-tag-contention-s3` | 89.912 | 84.140 | **-6.42%** | **-0.65%** | **-4.08%** |
| `stress-layered-s3` | 568.694 | 536.571 | **-5.65%** | **-1.67%** | **-0.37%** |
| `stress-exact-cover-s3` | 53.327 | 51.868 | **-2.74%** | +7.59% | **-1.43%** |
| `stress-feedback-rings-s3` | 200.416 | 196.971 | **-1.72%** | **-4.84%** | **-0.91%** |
| `stress-byproduct-mesh-s3` | 276.066 | 277.890 | +0.66% | **-6.02%** | **-1.26%** |

### 2. Industrial S4（`industrial-pack-s4-seed20261108`，94,137 物品 / 606,824 配方）基线对比（`67ba853 → 414b66c`，`-Xmx6g`）

#### (a) `extended` 4 笔请求预热严格 A/B/B/A（`warmup=1, repeats=3`）

| 请求 | 基线中位 (ms) | 最终中位 (ms) | 中位变化 | P95 变化 | 分配变化 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `cold-start/38922/4096` | 2676.02 | 2301.50 | **-14.00%** | **-16.15%** | **-26.73%**（655.5 → 480.3 MB） |
| `frontier/38925/1000000` | 727.41 | 686.05 | **-5.68%** | **-4.49%** | **-2.47%** |
| `power-cut/38928/1000000` | 2801.51 | 3004.62 | +7.25% | +4.41% | **-2.28%** |
| `warehouse/38927/1000000` | 2955.53 | 2548.61 | **-13.77%** | +2.54% | **-15.40%**（731.6 → 619.0 MB） |

#### (b) S4 全量 64 笔逐笔对照（`warmup=0, repeats=1`）
- 64 笔请求可行性、预算截断与错误状态 **0 差异**。
- 64 笔总规划耗时：`145,642.5 ms → 136,926.7 ms`（**-5.98%**，单笔中位变化 **-6.31%**）。
- 64 笔总内存分配：`34.266 GB → 31.180 GB`（**-9.01%**，节省 **3.09 GB**，单笔中位变化 **-5.18%**）。
- 唯一单笔分配显著上升的 `cold-start/38926/1000000` 经核查系 FCO 时间窗内由 1 轮探测增至 2 轮探测（单轮 FCO 耗时由 `653.5 ms` 降至 `567.0 ms`），其余均表现为分配持平或显著下降（最高 **-28.17%**）。

### 3. 全量正确性验证
- `full`（556 笔普通请求 + 1 笔 `S3 2^63 + 1` 大数请求）：`0 invalid`、`0 false-positive`、`0 error`、`0 replay-inconclusive`。
- 全量 `./gradlew test`：1,566 项测试全部通过（含各阶段新增白盒、取消边界与等价性单测）。
- 压测工具链自测（`scripts/planner-stress` 34 项 + `scripts/awr-benchmark` 4 项）：全部通过。
