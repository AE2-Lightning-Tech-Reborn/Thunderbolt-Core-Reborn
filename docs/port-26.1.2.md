# Thunderbolt Core：Minecraft 26.1.2

Minecraft 26.1.2 版本使用 Java 25 和 NeoForge 26.1.2.126。安装 `thunderbolt-2.1.0-alpha.2+26.1.2.jar` 与对应版本的 AE2；AE2 版本范围为 `[26.1.12-beta,26.2)`。

## 构建与安装

在 Core 目录执行：

```powershell
.\gradlew.bat check jar
```

产物位于 `build/libs`。与 AE2 Lightning Tech 一起构建时，先构建 Core，再构建 LT；LT 默认读取同级 Core 目录中对应 Minecraft 版本的 JAR。

## 功能与原生接口

- 快速规划器保留精确数量、缺料诊断、反馈预处理和闭环种子信息，向 AE2 与 LT 提供最终计划和执行提示。
- 批量执行统一处理提供器准入、普通与批量混合路由、未接受输入退款，以及每 tick 的共享派发预算。
- 自动闭环设置、矩阵计算和存储优化使用当前 AE2 的注册、组件、容器及 `ValueInput`／`ValueOutput` 接口。
- AdvancedAE CPU 桥接按其最新 `main` 源码的 `tickCraftingLogic` 与批次提供器签名适配。
- Useless 批量适配器按上游 `1.21` 分支 `e3bb072768f7ecd2c3e1e775980d9ad35bf99602` 的公开注册协议接入全局分派；可选桥接根据运行时提供的模组接口注册。

## 回归入口

常规检查与依赖 FML 的专项测试分别运行：

```powershell
.\gradlew.bat check jar
.\gradlew.bat -PthunderboltFmlTests=true test
```

LT 的原生世界与客户端回归同时加载对应版本的 Core，用于核对规划、批量执行、存储及客户端控件的实际联动。
