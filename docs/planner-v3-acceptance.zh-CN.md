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

## 离线稀疏替代与宽装配

稀疏 DAG 先按单位成本选整批，再按余量重算末批。共享原料不足时尝试输入种类较少的路线。缺料结论需要全图证书，批次向量按原图回放。宽图的单位流已耗尽可达库存时省去第二次固定分配，有余量时仍比较两者。联合产物覆盖沿用节点、操作数和共享预算，V3 使用请求截止时间，消除独立 100 ms 计时器导致的冷启动漏解。装配下界给出缺料量时，先在补足该量的库存上验证覆盖。

固定 `0x4` 的 `extended` 子集共 10 笔，每笔预热 1 次、计时 3 次。V3 的 21 个可行样本全部解出，9 个缺料样本全部获证。分层比较为 P0 `PASS`、P2 `REVIEW`，硬失败为零。V2 覆盖单三次解出两次，V3 三次成本均为 25。下表按原始行取中位数，含行为变化导致门禁跳过计时比较的单据。

| 场景 | V2 → V3 耗时（ms） | V2 → V3 分配（KiB） | V2 → V3 执行成本 |
|---|---:|---:|---:|
| sparse / primary-ready / 65 | 272.19 → 8.85 | 8,360 → 197 | 103,903 → 95,723 |
| sparse / fallback-mix / 65 | 303.36 → 5.21 | 5,377 → 372 | 55,550 → 55,550 |
| sparse / all-short / 1 | 15.69 → 0.88 | 8,424 → 182 | 缺料 |
| sparse / all-short / 65 | 16.02 → 1.12 | 8,133 → 205 | 缺料 |
| layered S3 / witness | 1,171.28 → 47.18 | 36,681 → 1,502 | 35,842,624,248 → 35,842,624,248 |
| layered S3 / buffered | 890.00 → 104.54 | 73,937 → 1,893 | 18,213,604,576 → 18,213,604,576 |
| exact-cover S3 / witness | 995.50 → 24.27 | 7,623 → 1,317 | 25 → 25 |

`full --jobs 4` 放宽与默认上限均为 396/582，已知可行 278/278，已知不可行 112/112 获证。真实包成本升高分别为 20 和 8 笔。默认上限下两版的工业 S3 大数 `exact-frontier` 均为 `unverified`，放宽后通过。Gradle 通过。Python 共 42 项通过、4 项跳过。游戏微测 P0 耗时 / 分配下降 20.02% / 15.29%，P1 下降 52.17% / 28.60%，两层均为 `PASS`。

```powershell
$awr=@('--suite','build/planner-player-scenarios','build/planner-stress-suite','build/planner-modpack-universal','build/planner-modpack-s4-inputs',
       '--awrlib','build/planner-stress-reader/awrlib.py','--corpus-dir','recipes','--baseline-plans','build/planner-stress-baseline-plans')
$limits=@('--jvm-arg=-Dthunderbolt.maxReachablePlanningWork=65536','--jvm-arg=-Dthunderbolt.maxCraftSearchWork=262144')
$focus=@('--profile','extended','--dataset','player-sparse-alternatives-seed20261206','--dataset','stress-layered-s3-seed20261106','--dataset','stress-exact-cover-s3-seed20261106')
(Get-Process -Id $PID).ProcessorAffinity=0x4
python scripts/planner-stress/run.py @awr @focus --planner v2 --output build/check/focus-a
python scripts/planner-stress/run.py @awr @focus --planner v3 --output build/check/focus-b --compare build/check/focus-a/summary.json
```
