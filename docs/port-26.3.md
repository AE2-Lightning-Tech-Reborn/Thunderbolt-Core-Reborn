# Thunderbolt Core：Minecraft 26.3

Minecraft 26.3 版本使用 Java 25 和 NeoForge 26.3.0.119，提供 alpha 最终状态的规划器、精确诊断、自动闭环设置、批量派发和索引存储实现。

## 构建与安装

使用仓库自带的 Gradle Wrapper，分别执行常规检查与加载 NeoForge 的测试：

```powershell
.\gradlew.bat check jar
.\gradlew.bat -PthunderboltFmlTests=true test
```

成品是 `build/libs/thunderbolt-2.1.0-alpha.2+26.3.jar`。客户端与服务端安装此 JAR，以及 AE2 26.3.3-alpha 和 GuideME 26.3.7-alpha。与 LT 一同构建时，两个仓库放在同一父目录，先构建 Core，再构建 LT；LT 默认读取本仓库的 `build/libs`。

## 原生接口与测试入口

- 原生库存适配使用事务资源能力；规划、精确数量和批量路由保留各自的数量边界。
- 方块实体保存与读取使用 `ValueInput`、`ValueOutput`。AE2 扩展 Mixin 按当前方法签名注入。
- 常规检查覆盖规划与纯逻辑；`thunderboltFmlTests` 覆盖实际注册环境、AE2 库存与原生事务。两种模式分别运行并保存各自结果，因为它们共用 `build/test-results/test`。
- 成品与 LT 的原生世界回归由 LT 的 AlphaPort、AlphaSync 测试入口加载；客户端界面扩展由 LT 的 Fumo 渲染与目录探针加载。
