# Thunderbolt Core：Minecraft 26.3

本分支以原有 26.1.2 平台适配为基础，对照 1.21.1 `main` 的 `13ddfc3` 同步规划、派发与存储实现。成品版本为 `2.0.3+26.3`，不与旧版 Minecraft 或 AE2 二进制混用。

## 构建与安装

使用 JDK 25 和仓库自带的 Gradle Wrapper：

```powershell
.\gradlew.bat --no-configuration-cache check jar
.\gradlew.bat --no-configuration-cache -PthunderboltFmlTests=true test
```

成品是 `build/libs/thunderbolt-2.0.3+26.3.jar`。若同时构建 AE2LT，将本仓库命名为 `thunderbolt`，放在 `ae2lt` 的同级并先构建。客户端和服务端均安装相同版本；本次环境是 Minecraft 26.3、NeoForge 26.3.0.118、AE2 26.3.2-alpha 和 GuideME 26.3.7-alpha。AE2LT 不是 Thunderbolt 的必需依赖。

## 2026-11-29 验证范围

- 常规套件：1,330 项通过。启用 NeoForge 加载器的独立套件：88 项通过、1 项跳过。两种模式必须分开运行；同一项目的 `test` 输出目录会被后一次运行替换。
- 成品与 AE2LT 的成品 JAR 在无图形客户端的 GameTest 服务端一起加载。用世界中注册的 AE2LT T3 存储方块物品作为 AE2 键，将 `2^150 + 123` 存入 `IndexedStorage`，写入 NBT、读入新实例后完整取回；没有通过 `long` 截断。这是索引存储序列化验证，不等于整份旧世界升级验证。
- 没有测试图形客户端，也没有在 26.3 下验收 AdvancedAE、ExtendedAE Plus 等可选第三方模组的真实组合。这里不沿用 26.1.2 的联动和性能结论。
