# 雷电核心开发文档

安装要求和通用配置见[中文说明](../README_zh_CN.md)。本目录对应 Minecraft 1.21.1 和 NeoForge。

## 规划器选择

在 AE2 闪电科技的天枢控制器侧栏打开 **CPU 算法选择**，用左右箭头切换。新设备默认选择 **TB v3**，已有设备按存档中的算法 ID 恢复。切换会自动保存，从下一笔请求生效。

| 菜单名称 | 算法 ID | 算法优先级 | 适用场景 |
| --- | --- | ---: | --- |
| TB v3 | `thunderbolt:v3` | 1001 | 比较库存与批量路线，处理联合产物、循环和“尽量合成”请求 |
| TB v2 | `thunderbolt:v2` | 1000 | 沿用原有求解策略，复查同一库存下的路线、成本和缺料差异 |

两版都需要在线提供器选中才能参与网络规划。多台设备选择不同版本时，先比较玩家设置的优先级，同级再比较算法优先级。同一候选的数量试探和自动闭环重算沿用同一版本。精确大数订单还需要对应的执行后端和可用的 CPU。

## 开发与集成

| 任务 | 参考文档 |
| --- | --- |
| 注册算法、保存选择、解析优先级 | [算法提供器与能力声明](multi-planner-selection-and-capability-standard.zh-CN.md) · [规划器和 AE2LT 的职责](thunderbolt-ae2-planner-boundary.zh-CN.md) |
| 检查 TB v3 的库存分配、缺料证明和 CPU 派发 | [整批补给与派发证明](planner-v3-supply.zh-CN.md) |
| 处理超出 `long` 的请求 | [精确预览](exact-crafting-preview.md) · [大数执行认证与恢复](big-order-recovery.zh-CN.md) |
| 处理循环、种子与缺料 | [自动闭环](v2-auto-closed-loop.zh-CN.md) · [非自增环](non-growing-cycle-solving.zh-CN.md) · [执行顺序](v2-cycle-execution-boundary.zh-CN.md) |
| 适配供应器 | [批量派发](global-batch-provider-adapters.zh-CN.md) · [缓存与执行输入](provider-dispatch-cache.zh-CN.md) |
| 研究其他求解策略 | [TB v2 消耗优化](v2-feasible-consumption-optimization.zh-CN.md) · [CP-SAT 稀疏排名](cpsat-sparse-ranked.zh-CN.md) · [Petri 执行验证](cp-sat-petri-refinement.zh-CN.md) |

## 测试与复现

- [无限存储元件的网络查询](benchmarks/infinite-cell-network-20261226.md)说明整网库存统计、终端精确数量查询和兼容回退，并提供通电驱动器的 GameTest 复现命令。
- [场景与基准套件](planner-complex-workloads.zh-CN.md)列出输入准备步骤和各档命令。快速检查用 `smoke`，比较玩家常见订单用 `player`。
- [能力参考测试](planner-capability-reference-tests.zh-CN.md)检查规划器的材料语义。[NeoForge 探针](../scripts/planner-v3/neo-probe/README.md)通过 AE2 服务验证引擎选择、提交和 CPU 执行。
- [V3 回放工具](../scripts/planner-v3/README.md)提供冻结样本、数量上界与独立性检查的命令。[真实配方与搜索预算](../scripts/planner-v3/search-study.zh-CN.md)比较默认预算、未决订单重试和离线分支排序。
- 复查早期版本时，按[独立求解与尽量合成](planner-v3-independent.zh-CN.md)或[星门循环配方](planner-v3-wormgate.zh-CN.md)指定的图、库存和预算重放。
