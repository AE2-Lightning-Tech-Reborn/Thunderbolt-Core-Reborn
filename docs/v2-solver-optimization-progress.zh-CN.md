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
阶段 1 对确定的普通单路线与共享批量短链带来 **48%–82% 耗时下降** 与 **69%–75% 分配下降**，差一件回退场景无退步，真实图与 Core 12 / Full 556 均无回归，验收合入。
