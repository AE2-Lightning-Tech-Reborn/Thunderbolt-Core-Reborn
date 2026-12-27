# Thunderbolt Core 变更日志

## 2.1.0 — NeoForge 1.21.1

### 中文

相较于 `2.1.0-alpha.3`，本次正式版主要提升了大量使用无限存储元件时的 ME 网络查询速度。

- ME 网络统计库存时减少了重复计算和临时内存分配。启用内容过滤的驱动器和第三方存储仍按原有规则统计。
- 搭配 AE2 闪电科技 `3.0.0-pre-alpha.1`，终端只对当前可见且达到常规计数上限的条目查询精确数量。

在挂载 10 个无限存储元件、存有 40,961 种物品的测试网络中，服务端整网统计的中位耗时从 20.98 毫秒降至 11.48 毫秒，终端查询单个超大库存条目的中位耗时从 26.05 毫秒降至 1.08 毫秒。

### English

Compared with `2.1.0-alpha.3`, this stable release speeds up inventory queries on ME networks with large collections of items in Infinite Storage Cells.

- Counting items across the network now requires less repeated work and fewer temporary allocations. Drives with content filters and third-party storage retain their existing counting rules.
- When paired with AE2 Lightning Tech `3.0.0-pre-alpha.1`, terminals request exact quantities only for visible entries that reach the standard count limit.

On a test network with 10 Infinite Storage Cells holding 40,961 item types, the median server time to count inventory across the network fell from 20.98 ms to 11.48 ms. The median time for a terminal to look up the exact count of one item above the standard limit fell from 26.05 ms to 1.08 ms.

## 2.1.0-alpha.3 — NeoForge 1.21.1

对比版本：`2.1.0-alpha.2`

- TB v3 规划器改进整批协作补给、循环回流供料与缺料判定，进一步提升复杂多步合成与部分交付下的规划质量与性能。
- 优化可重复返还环与混合返还环的结算速度，减少大规模自动合成规划的耗时与内存占用。
- 修复存在部分中间库存时，无环大数合成计划可能被意外拆块的问题。
- 修复部分环境下合成确认界面可能触发的加载崩溃问题。

配套 AE2 Lightning Tech `2.2.0-alpha.3`（NeoForge 1.21.1）。

## 2.1.0-alpha.2 — NeoForge 1.21.1

对比版本：`2.1.0-alpha`

- 新增 TB v3 规划器并设为新设备默认选项，可在天枢“CPU 算法选择”中随时与 TB v2 切换，旧存档保留原有设置，切换从下一笔合成请求生效。
- 两版规划器均保留自动闭环与精确大数订单支持。
- TB v3 改进联合产物、共享原料、循环路线、标签替代和大批量订单的库存与路线计算，“尽量合成”下更高效地复用已验证结果，整体规划性能进一步提升。
- 修复重复配方、复杂反馈循环和大额拆单中的若干边界问题，改善与其他模组的兼容性。

配套 AE2 Lightning Tech `2.2.0-alpha.2`（NeoForge 1.21.1）。

## 2.0.3

对比版本：2.0.3-beta3（2026-10-20 发布）

- 统一普通数量与精确大数请求的处理，保留玩家选择的规划算法和目标后端能力边界。
- 完善精确字节成本及合成报告数量统计，避免大数乘加溢出；改善数量标签和深层大数链认证。
- 修复同 ID 过载副产物的规划衔接，以及循环任务可重复使用种子信息丢失的问题。
- 优化供应器调度、共享输入扫描、计划预览和撤销记录，减少重复计算与内存分配。
- 优化小额精确存储传输，修复无限盘容量、类型上限及跨字长进位、借位边界。
- 配套 AE2 Lightning Tech 2.1.2 正式版。

## 2.0.3-beta3

对比版本：`2.0.3-beta2`

**本次改进复杂配方的路线规划与库存利用，支持精确数量订单安全分批派发，完善 ECO FastPath 交接，并优化无限盘存取与保存。**

### 新增

- **精确数量订单支持普通供应器**：将大数任务拆成普通 long 供应器可接受的有界批次，供天枢混合供应器合成使用。
- 补充 ECO FX 显式精确批次准备与取消通知接口适配。

### 改进

- **优先利用已有库存**：改进多路线选择、补料预算、循环种子预留与主产物候选，减少不必要的重复加工。
- 改进复杂配方与反馈循环的预处理、稀疏需求遍历和成本计算，减少重复扫描与临时分配。
- 优化无限盘的快照、容量维护、存取和异步保存，保留现有存档格式。

### 修复

- 修复 ECO FastPath 普通回退及后续单份派发丢失任务 UUID，导致工作单元产物脱离原 CPU 的问题。
- 修复循环路线剪枝时遗漏可生产路线，以及普通库存与私有种子预留不协调的问题。
- 修复多输出路线、补料预算和规划库存刷新中的边界，改进计划反馈与可执行性判断。

### 调整

- 配套 AE2 Lightning Tech `2.1.2-beta4`；ECO 互通建议配套 NeoECOAE `21.2.9`。
- 普通供应器继续使用直接调用和 long 分批；目标具备精确协议且数量超限时，才启用大数交接。

## 2.0.3-beta2

- 修复 Useless 样板总成批量任务停滞、机器恢复后无法继续派发的问题。
- 修复 Useless 智能倍增包装样板丢失倍率、万象合金炉批量加工只产出一份的问题。
- 改善批量派发的原料与机器容量检查，避免超额扣料，并在整批无法接收时恢复单份加工。
- 改善合成路线选择和库存利用，减少重复加工。
- 改善复杂配方、循环合成和大批量任务的计算效率。
- 修复部分同 ID 不同数据物品误报缺料的问题。
- 修复万象合金炉批量任务反复降速、缩减为单份加工的问题。

## 2.0.3-beta

- 改善合成路线选择和库存利用，减少重复加工。
- 改善复杂配方、循环合成和大批量任务的计算效率。
- 修复部分同 ID 不同数据物品误报缺料的问题。
- 修复万象合金炉批量任务反复降速、缩减为单份加工的问题。

## 2.0.1

- 优化可行消费规划器，改善复杂配方和循环依赖下的安全恢复与消费选择。
- 统一全局批处理提供者适配器，改进跨提供者批量输入与输出处理。
- 修复批处理重试、未知回执、确认插入补偿和组合合成输入重复回收问题。
- 保留精确虚拟输出回执，增强失败刷新和取消路径的状态恢复。
- 修复客户端缺少 AE2 CPU 存储格式化器时的兼容性问题。
