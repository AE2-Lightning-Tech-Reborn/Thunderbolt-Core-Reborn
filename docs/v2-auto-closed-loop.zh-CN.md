# V2 实验性自动闭环与按订单重算

本文记录 Thunderbolt V2 规划器为实验性自动闭环提供的按订单重算、缺料收缩诊断、启动种子库存隔离与宿主配置边界。完整环求解与普通派发的通用边界仍见 [完整环求解与执行顺序的边界](v2-cycle-execution-boundary.zh-CN.md)。

## 宿主配置与接口契约

- **宿主设置（`AutoLoopSettings`）**：自动闭环配置归属单个执行宿主（实现 `AutoLoopSettings.Host`），包含开关 `enabled`、种子倍率 `multiplier`（范围 `1..32767`，默认 `64`）以及智能/手动模式 `smart`（默认 `true`），通过 `AutoLoop`、`AutoLoopManual`、`AutoLoopMultiplier` 持久化到 NBT。
- **界面交互（`CraftingAlgorithmProviderScreen` / `CraftingAlgorithmProviderMenu`）**：宿主实现 `AutoLoopSettings.Host` 并选中雷电规划器时显示自动闭环设置。开启前需确认风险。手动模式下可输入倍率，智能模式下隐藏输入框并保留上次的手动值。
- **按订单回调（`V2LoopFallback`）**：扩展侧通过 `ThunderboltV2PlanningEngine.registerLoopFallback(V2LoopFallback.Factory)` 注册工厂。引擎在 `capture(IGrid, PlanningRequest)` 捕获当次订单的 `V2LoopFallback`，每个候选 `Alternative` 绑定到单个执行宿主，携带该宿主可用的局部闭环样板表 `recipes`、计划校验谓词 `accepts` 以及可用字节容量 `availableBytes`。

## 规划与缺料收缩流程

`FastPlannerEngineSession` 仅在普通 V2 规划出现缺料时才触发闭环回退：

1. **宿主候选发现与复用**：首次遇到缺料计划时调用 `fallback.discover(graph, incomplete)` 获取有序宿主列表，并为每个宿主建立独立 `CalculationSession`。在 `CalculationStrategy.CRAFT_LESS` 二分试探阶段直接复用整单已发现的宿主会话，不再重复发现。
2. **宿主准入与容量选择**：按宿主顺序尝试重算。仅接受通过 `alternative.accepts()` 的计划；若计划无缺料且 `plan.bytes() <= alternative.availableBytes()` 立即采用，否则暂存超容计划以便在所有宿主容量均不足时保留 AE2 的 CPU 容量诊断。
3. **缺料收缩诊断**：当闭环预览仍存在可继续合成的缺料、混用了闭环样板与对应原始成员样板，或进入超大单精确预览（`ExactPlanReports` / `ExactDiagnosticPlanner`）时，切换到 `loopPreview()` 执行全收缩诊断。
4. **排除自举种子路线**：收缩图构建时通过 `ClosedLoopPatternDetails.memberPatterns()` 过滤闭环自身的原始成员样板，防止收缩诊断将闭环成员误用为启动种子配方。
5. **结果择优与回传**：多宿主均缺料时保留宿主优先级，仅当候选在所有缺料项上均不恶化且至少一项更少时替换当前最佳缺料预览。会话 `finish` 阶段将最终缺料计划通过 `fallback.onMissingPlan(plan)` 回传，避免跨宿主重复诊断。

## 启动种子库存隔离

`CraftGraph` 将仅用于启动闭环的催化剂库存记录在 `seedOnlyStock`，与普通可用库存 `ordinaryStock` 分离：

- AE2 输出过滤隐藏的网络催化剂只能用于补足闭环启动需求，不能当作普通成品库存直接消耗或抵扣常规合成需求。
- `LinearPass`、`LowWidthSolver` 与 `MaterialDagReplay` 在普通消耗与回放核算中均只使用普通库存，保持闭环启动与常规库存账目隔离。
