# 无限存储元件的网络查询

在同一台通电的 ME 驱动器上挂载 10 个无限存储元件，共 40,961 种物品，其中 1 种的总量超出 `long` 上限。整网统计的中位耗时下降 **45.3%**，终端筛选并查询精确数量的中位耗时下降 **95.9%**。

| 服务端操作 | 旧版中位数 / p95（ms） | 优化后中位数 / p95（ms） | 每次调用分配量中位数（字节） |
| --- | ---: | ---: | ---: |
| 整网统计 `getAvailableStacks` | 20.98 / 25.60 | 11.48 / 14.23 | 3,550,072 → 1,575,496 |
| 终端查询 `BigTerminalStock.visibleStock` | 26.05 / 33.00 | 1.08 / 1.30 | 11,173,072 → 6,032 |

两组均使用 AE2 闪电科技 `41054521`，分别加载雷电核心 `2.1.0-alpha.3` 和 `842ebdd`。终端计时从遍历已有的菜单计数器开始，包含查询一个可见条目的精确数量，不含发包和客户端绘制。分配量只统计执行查询的服务端线程。

## 查询与兼容性

**整网统计**时，原生 `DriveWatcher` 挂载的索引元件在未启用内容过滤时可以直接向网络计数器累加，超出范围时计数保持在 `Long.MAX_VALUE`。启用过滤的驱动器、驱动器子类及普通第三方存储仍先写入独立计数器，再合并到网络。两条路径都通过 `@WrapOperation` 调用 `original.call`，保留其他模组对这次调用的包装。

**终端同步**每 20 tick 检查一次菜单中可见且计数为 `Long.MAX_VALUE` 的条目。没有候选条目时跳过精确查询。驱动器按当前操作来源模拟提取，网络汇总各盘的精确数量。只有总量超过上限的条目才需要额外同步，条目隐藏或数量回落时清除旧值。

遇到启用内容过滤的驱动器或不支持按库存键查询的存储时，网络改用**完整快照**，再筛出候选条目。AE2 合成 CPU 的输入端单独按原方式查询。搭配雷电核心 `2.1.0-alpha.3` 时，终端自动调用旧版完整快照接口。

`MEInventoryHandlerAccessor` 只读取 AE2 的 `filterAvailableContents` 字段。升级 AE2 时，应核对该字段及 `NetworkStorage.getAvailableStacks` 中的调用位置，并复跑下列测试。

## 复现

测试环境为 Windows 11、i7-13650HX、16 GiB 内存、Temurin 21.0.11、Minecraft 1.21.1、NeoForge 21.1.220 和 AE2 19.2.17，服务端最大堆为 2 GiB。

[驱动器测试](../../scripts/benchmarks/ae2lt/CellNetworkGameTest.java)在每个元件中放入 4,096 种带 1 KiB 随机标签的铁锭，另在前两个元件各放入 2⁶² 个金锭。测试逐项核对整网计数，检查金锭的精确总量为 2⁶³，并覆盖过滤、禁止提取、卸载、模拟第三方存储和两个不同可见范围的终端缓存。

将两个仓库放在同一父目录下，在雷电核心根目录用 PowerShell 运行。闪电科技的默认依赖应为雷电核心 `2.1.0-alpha.3`。以下命令为每次启动分配独立的测试目录。

```powershell
.\gradlew.bat '-Pneo_version=21.1.220' '-Pmod_version=2.1.0-alpha.4-cell' jar
if ($LASTEXITCODE) { throw 'Core 构建失败' }
$jar = (Resolve-Path 'build/libs/thunderbolt-2.1.0-alpha.4-cell.jar').Path
$probe = (Resolve-Path 'scripts/benchmarks/ae2lt/cell-network.init.gradle').Path
Push-Location ../AE2-Lightning-Tech-Reborn
try {
    foreach ($version in 'new', 'old', 'old', 'new', 'new', 'old') {
        $dir = "build/cell-network/$version-$(New-Guid)"
        $extra = @()
        if ($version -eq 'new') { $extra += "-PcellBenchmarkCore=$jar" }
        .\gradlew.bat --console=plain -I scripts/infinite-cell-test.init.gradle -I $probe `
            "-PcellBenchmarkDirectory=$dir" @extra runGameTestServer
        if ($LASTEXITCODE) { throw "GameTest 失败，目录为 $dir" }
    }
} finally {
    Pop-Location
}
```

每次启动预热 10 次，随后交替计时 20 次。按版本和操作分别汇总三次启动的 60 个样本，p95 取升序第 57 个值。`CELL_GRID` 依次输出操作、轮次、耗时（纳秒）和分配量（字节）。表中使用 `network` 和 `terminal` 两组记录。

查看 `CELL_PATHS` 可核对执行路径。新版每次启动在计时结束时累计直接枚举 300 次、按键查询 30 次、完整快照回退 0 次。随后执行过滤、禁止提取和模拟第三方存储用例，回退计数增加到 3。
