# V3 分层验收记录

起点为 `f2fe3f6`，JDK 21.0.11，i7-13650HX。离线输入及工作量上限见[冻结清单与门禁](planner-complex-workloads.zh-CN.md)。本机 `recipes` 为 AWR v1。

## 游戏端首单与数量探测

原夹具的首单重载及手工构造的会话均固定使用 V2。现在夹具按游戏引擎使用的属性显式创建会话，启动时打印实际求解器。转换单测沿用同一个预制计划，按游戏路径投影。首次切到真实 V3 后，目录复用探测额外分配约 496 B，末槽二选一的首单额外分配约 21 KiB。

单路线 DAG 直接返回需求扫描结果，同会话只保留最近一笔 DAG 结果及精确预览的不可变数据。每次调用重新生成 AE2 计数器。单选加工槽保留库存和可合成变体的发现顺序，有替代项时再展开。等产量等成本路线可直接按整批扣减库存。只有单个普通样板、各槽主键互斥、整组扣料精确匹配且无返还时，才用计数校验完成原生提取检查。竞争槽继续做原生回放。

固定亲和性掩码 `0x4`，每版 2 个独立 JVM，每项 30 个计时批次。P0 的 48 项耗时中位数之和下降 23.44%，分配下降 15.25%。P1 的 4 项分别下降 57.54% 和 29.26%。两层均为 `PASS`，Gradle 测试通过。

| 场景 | V2 → V3 耗时（ns） | V2 → V3 分配（B） |
|---|---:|---:|
| game-missing-preview-first | 7,040 → 6,489 | 30,184 → 25,832 |
| game-chain8-probes8 | 21,020 → 18,338 | 91,480 → 80,824 |
| game-combos-last-two-first | 17,647 → 11,360 | 54,564 → 41,552 |
| game-catalog-4096-probe | 767 → 617 | 6,504 → 5,584 |

```powershell
$env:JAVA_HOME='C:/JAVA/jdk-21'
$env:PYTHONUTF8='1'
(Get-Process -Id $PID).ProcessorAffinity=0x4
$micro=@('--suite','game','--java-home',$env:JAVA_HOME)
$env:JAVA_TOOL_OPTIONS=$null
python scripts/planner-stress/run_micro.py @micro --output build/check/game-a
$env:JAVA_TOOL_OPTIONS='-Dthunderbolt.experimentalPlannerV3=true'
python scripts/planner-stress/run_micro.py @micro --output build/check/game-b --compare build/check/game-a/micro-summary.json
$env:JAVA_TOOL_OPTIONS=$null
```
