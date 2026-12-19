# V3 分层验收记录

## 从 089e261 开始的本地复测

使用 JDK 21、i7-13650HX 和[冻结语料及门禁](planner-complex-workloads.zh-CN.md)。以下各轮按同一方法筛查。默认 / 放宽分别为 65,536 / 262,144 和 2,000,000 / 2,000,000，显式覆盖 S4。每档 630 普通 + 6 大数，0 预热、1 次采样。并行结果用于正确性和定位，差异集另用单 worker 复核。普通单由 `--planner` 选择，大数和微测由实验属性选择。

```powershell
# 复用套件指南中的 $plannerBenchArgs、$limits 和 $expanded。每版使用新输出目录。
$env:JAVA_HOME='C:/JAVA/jdk-21'
$env:PATH="$env:JAVA_HOME/bin;$env:PATH"
$env:PYTHONUTF8='1'
$env:JAVA_TOOL_OPTIONS=$null
./gradlew.bat test
$run='build/check-r1'
$env:JAVA_TOOL_OPTIONS='-Dthunderbolt.experimentalPlannerV3=true'
python scripts/planner-stress/run.py @plannerBenchArgs --planner v3 --profile smoke --jobs 4 --output "$run/smoke"
python scripts/planner-stress/run.py @plannerBenchArgs --planner v3 --profile full --jobs 4 @limits --output "$run/d"
python scripts/planner-stress/run.py @plannerBenchArgs --planner v3 --profile full --jobs 4 @expanded --output "$run/e"
python scripts/planner-v3/verify_independence.py "$run/d" --jobs 4
# 对照 V2 时清空 JAVA_TOOL_OPTIONS 并改用 --planner v2。串行复核可重复传 --dataset。
python scripts/planner-stress/run.py @plannerBenchArgs --planner v3 --profile full --jobs 1 @expanded --dataset industrial-pack-s1-seed20261108 --output "$run/serial-s1"
```

### 第一轮 · 大数模板和种子回程

固定单核的工业 S3 大数 JFR 中，338 个带规划栈的执行样本有 187 个进入整图诊断，119 个进入旧模板恢复。冷 JVM 的单位构造或回放越过私有 1 秒截止，丢弃已有进度。现在首选前沿与精确重计数共用原有 262,144 工作上限和调用方截止。回程补齐和调度按原始样板身份共用单次认证的物理弧，直接累加净变化，返还工具仍计入前缀需求。发布时从原始步骤独立重建物理弧和库存证明。

下表为单核专项筛查，关闭 JFR，每版独立 JVM，0 预热、6 次测量。耗时中位数包含截止，分配取成功样本中位数。成功样本成本均为 81,910,100,114,643,193,644,841,142，429 种库存用量超过 long。

| 工业 S3 大数 | 回放通过 | 超时 | 耗时 ms | 分配 MiB |
|---|---:|---:|---:|---:|
| 起点放宽 | 4/6 | 2 | 1,493 | 83.67 |
| 本轮放宽 | 6/6 | 0 | 911 | 72.42 |
| 本轮默认 | 6/6 | 0 | 797 | 72.44 |

```powershell
# 在每个版本的 full 输出上执行。切换 d / e 选择预算，JFR 定位另加 -XX:StartFlightRecording=filename=big.jfr,settings=profile。
(Get-Process -Id $PID).ProcessorAffinity=0x4
$dir="$run/e"
$cp=(Get-Content "$dir/classpath.txt" -Raw).Trim()
$cfg=Get-Content "$dir/industrial-pack-s3-seed20261108/big-config.json" -Raw | ConvertFrom-Json
$cfg.repeats=6
$cfg.output_path=[IO.Path]::GetFullPath("$dir/big-six.jsonl")
$cfg | ConvertTo-Json -Depth 64 | Set-Content "$dir/big-six.json" -Encoding utf8
$flags=$cfg.jvm_arguments
java @flags '-XX:ActiveProcessorCount=1' -cp $cp com.moakiee.thunderbolt.core.crafting.planner.AwrBigBench "$dir/big-six.json"
```

两档普通均解出 416，V2 为 203 / 298。共同可解降本 48 / 127，涨价 0 / 0。大数各 5 笔解出，1 笔列出 8 种缺料。串行复核默认 51、放宽 73 笔，分类与并行一致，补料或成本仍有 2 / 4 笔不同。Gradle 2,149 通过、5 跳过。按[准入报告](planner-v3-admission.zh-CN.md#复现)编译运行 TestAwrBench 和 LargeOrderOracle，7,168 个会话、11,464 次探测和 2,282 次补料均无漏解。封锁 V2 整单入口后 416 可行、214 缺料。大数首单的重复诊断已消除，下一轮检查缺料预览。

### 第二轮 · 空库存证明和补料分区复用

按[组件探针](../scripts/planner-v3/README.md#component-screen-and-independence-check)对五个 recipes-* 的 config.json 增加 `-Dbench.budgets=262144`。8 个组件单独回放并集 114/240，PRICED 命中 112、独有 42、最低或并列最低 109。FIXED 在计价失败后补回 2 单，保留这条路径。星门 JFR 的 121 个规划栈样本有 29 个进入 LowWidthPartition.analyze。空库存时，只要完整普通输入闭包的每条配方都需要正量输入，就没有可执行的第一步。大联合图据此跳过找可行向量的阶段，继续固定分配和补料细化。任何零输入路线都使该证明退出。仅增加原料叶、无自返种子、含有效副产物的探测可复用静态分区，按当次库存和批次重算外部供需。普通模板含库存相关上界，仍需重建。

星门全部 48 单，放宽档、固定单核，独立 JVM 各 0 预热、3 次计时。下表汇总其中 10 笔大型空库存单，按请求取中位数再求和。整组 144 次均为 60 次可行、84 次缺料，48 单分配合计从 525.09 降至 474.90 MiB。补料细化受 100 ms 截止影响。

| 实现 | 耗时 ms | 分配 MiB | 工作量 | 30 次中的补料改进次数 |
|---|---:|---:|---:|---:|
| fbc11f5 | 2,535.57 | 218.82 | 1,727,167 | 6 |
| 加入空库存证明 | 2,235.75 | 204.24 | 1,566,202 | 7 |
| 再复用分区 | 2,034.34 | 178.72 | 1,526,729 | 8 |

```powershell
# 各版复用上文的 $run/e，显式覆盖 JVM 可见处理器数和请求并发。
(Get-Process -Id $PID).ProcessorAffinity=0x4
$cp=(Get-Content "$run/e/classpath.txt" -Raw).Trim()
$cfg=Get-Content "$run/e/recipes-wormgate/config.json" -Raw | ConvertFrom-Json
$cfg.request_workers=1
$cfg.repeats=3
$cfg.output_path=[IO.Path]::GetFullPath("$run/wg.jsonl")
$cfg | ConvertTo-Json -Depth 64 | Set-Content "$run/wg.json" -Encoding utf8
$flags=$cfg.jvm_arguments
java @flags '-XX:ActiveProcessorCount=1' -cp $cp com.moakiee.thunderbolt.core.crafting.planner.AwrBench "$run/wg.json"
python scripts/planner-v3/run_oracles.py --java-home C:/JAVA/jdk-21 --jvm-arg=-Doracle.failOnMiss=true
```

两档 full 的分类和共同可解成本计数与第一轮一致。串行复核 51 / 57 笔，2 / 3 笔补料差异，分类与成本一致。[补料复算](../scripts/planner-v3/README.md#replenishment-check)用 4 个 worker，默认 182+32+32、放宽 175+39+39 次全部通过原向量回放和新会话复算。Gradle、独立性、TestAwrBench、执行 1,284、标签 1,792、联合组件 15,600、装配数量 400、大图 7,168 个会话通过。按[独立数量校验](../scripts/planner-v3/quantity-oracle.md)的两个区间生成 5,312 张图，report 加 --strict，71,448 次探测全部选到 Z3 上界，未核实证明为零。下一轮转向工业图计价的整图缓冲区。

### 第三轮 · 计价索引和前向传播

工业 S3 的 64 笔普通单 JFR 中，3,492 个规划执行样本有 853 个落在 FeasibleConsumptionOptimizer.Search.run 调用树上。分配采样中，传播、整图 long 缓冲和转 double 的权重约为 748、558、604 MiB。V2 和 V3 共用这段实现。现在只在单个样板内用 long 饱和合并重复槽，再一次写入 double 计价表。可触发样板按发现顺序入队，直接复用执行序数组。全部库存、仅原料、无库存三组计价策略依次缩小键集，跳过相同集合。候选仍按原图整数库存重计并回放。

日常交叉测量取 extended 的工业 S1 / S3 / S4 普通单。初筛时其他验证进程也在运行，两个方向分别用 0 和 1 次预热，合并分配 −6.68%、耗时 +6.19%。其中 S3 仓库 25963 在第二组的探测中位数从 8 次变到 30 次。下表单独串行按旧、新、新、旧重跑，统一预热 1 次，每个版本每单共 6 个样本，逐单取中位数再求和。

| 层级 | 单数 | e35dbbc ms → 本轮 ms | 分配 MiB | 工作量 |
|---|---:|---:|---:|---:|
| P1 | 11 | 14,602.41 → 13,667.98 | 1,599.76 → 1,543.47 | 8,762,045.5 → 8,880,888 |
| P2 | 5 | 9,137.72 → 8,447.14 | 1,318.45 → 1,124.25 | 2,373,105 → 2,232,009.5 |

每侧 72 次可行、24 次缺料。总耗时 −6.85%、分配 −8.58%。S4 冷启动 38922 在本轮有 1/6 次只完成 JOINT_OUTPUT，成本 33,470,272,484，其余 5 次及旧版 6 次均由 FRONTIER 达到 12,778,463,801。0 预热的初筛中两版都出现了高值，V2 放宽档未解出该单。

```powershell
(Get-Process -Id $PID).ProcessorAffinity=0x4
$env:JAVA_TOOL_OPTIONS='-Dthunderbolt.experimentalPlannerV3=true'
$industrial=@('--dataset','industrial-pack-s1-seed20261108','--dataset','industrial-pack-s3-seed20261108','--dataset','industrial-pack-s4-seed20261108')
# 每侧使用该版的 classpath，按上述顺序各运行两次，$run 取不同目录。
python scripts/planner-stress/run.py @plannerBenchArgs --planner v3 --profile extended --jobs 1 --skip-big @industrial --output "$run/industrial"
```

两档 full 的分类和相对 V2 的降本笔数与第二轮相同，batch-frontier 各 12 笔共同可解均达精确最优。串行复核 6 / 79 笔，分类一致。放宽并行有两笔 S1 成本高于第二轮，串行均未复现，默认 / 放宽各有 2 / 4 笔补料与本轮并行值不同。Gradle、独立性、TestAwrBench 以及第二轮所列全部 Oracle 和两档补料复算通过。计价探测存在墙钟波动，停止细调策略顺序，下一轮检查游戏端重复创建的 AE2 库存视图。

## 早期验收

最新的[独立准入与整单计价验收](planner-v3-admission.zh-CN.md)覆盖星门归途 1.1.1、两档全量回放和实际启用 V3 的核心微测。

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

## 真实包整单计价与缺料预览

放宽上限后，ATM 的 `random20/4520/100000` 走过 `FRONTIER / RANKED / OPTIMIZED`，NAST 的 `none/1073/100000` 走过 `FIXED / RANKED / BATCH / OPTIMIZED`。两者都能回放，但局部降本后仍比 V2 贵。现在 V3 复用入口索引，按消费者传播原料价格，拒绝形成自依赖的生产路线。每次替换生产者都按拓扑顺序汇总共享需求、扣库存、取整批次，再比较整单执行成本。通过原图回放的候选才参与选优。上述两笔均由 `PRICED` 解出，搜索工作量分别从 869,101 降至 624,730、从 156,161 降至 23,320。

| 真实包 / 库存 / 目标 / 数量 | V2 成本 | 上阶段 V3 成本 | 本阶段 V3 成本 |
|---|---:|---:|---:|
| atm / random20 / 4520 / 100000 | 2,693,594 | 3,503,894 | 2,177,291 |
| atm / leaves / 15302 / 100000 | 110,437 | 309,106 | 59,050 |
| nast / none / 1073 / 100000 | 1,985,974 | 3,698,226 | 1,712,148 |
| nast / none / 1073 / 1 | 29 | 47 | 29 |
| atm / none / 24721 / 1 | 22 | 22 | 20 |
| nast / none / 3891 / 1 | 20 | 20 | 19 |
| nast / leaves / 11686 / 100000 | 700 | 700 | 624 |

两档 `full --jobs 4` 均为 396/582，已知可行 278/278，已知不可行 112/112 获证，余下 74 笔为 `missing`。两版共同解出的真实包请求中，放宽上限下 52 笔降本、66 笔持平，默认上限下 22 笔降本、48 笔持平。成本升高分别从 20 和 8 笔降至 0。两档均无硬失败，并行检查按规则标为 `REVIEW`。大数请求放宽上限后 5 笔解出、1 笔获证缺料，默认上限下工业 S3 的 `exact-frontier` 两版均为 `unverified`。

首轮固定 `0x4` 的 `extended` A/B/B/A 每次预热 1 遍、测量 3 遍。三笔已降本的请求按原始行列出两次独立 JVM 的中位数。成本变化会使门禁跳过对应计时比较。

| 请求 | V2 耗时（ms） | V3 耗时（ms） | V2 → V3 分配（KiB，首组） |
|---|---:|---:|---:|
| atm / none / 24721 / 1 | 475.08、460.63 | 160.93、209.53 | 123,872 → 28,169 |
| nast / none / 3891 / 1 | 54.94、321.10 | 9.97、11.82 | 14,772 → 1,809 |
| nast / leaves / 11686 / 100000 | 25.68、25.84 | 14.49、16.67 | 7,409 → 1,975 |

首轮 `player`、`optimization` 和 `extended` 均有 `FAIL`。除小包预览外，`player` 的科技树 DAG `mid-partial/1502/257` 两组多用 1.62–1.69 ms，`extended` 的 `batch-frontier-s3/buffered/2/4093` 两组多用 1.05–1.20 ms，混合副产物和原版配方也出现单组超线。工业 S3 大数 `exact-frontier` 共用同一大数求解器，按 A/B/B/A 顺序每组三次计时分别有 0、1、1、2 次达到 10 秒超时。

小包的两笔缺料预览先前尝试 `CAPACITY / TAG_REPAIR / PRICED / FIXED / RANKED`。现对预算充足的普通标签闭包提前检查全图缺料证书，获证后只调用一次固定分配生成补料明细。证书限于当前请求量。两档全量检查中两笔明细均与上阶段一致。

修复后按 `extended --dataset recipes-small` 重跑 A/B/B/A。两次 V2 各有一笔触发 `OptionalWorkLimit`。下表各取 V2 三次都正常返回缺料明细的同组对照，V3 两笔合计 12 次计时均正常返回缺料明细。两次 V3 的 `acceptance.json` 均为 `REVIEW`，硬失败为零，复核项为 V2 异常和另一笔 `random20/142/100000` 的预算与行为变化。

| 小包请求 | 对照组 | V2 → V3 耗时（ms） | V2 → V3 分配（B） |
|---|---|---:|---:|
| leaves / 504 / 100000 | A1 → B1 | 167.35 → 103.45 | 1,875,360 → 986,792 |
| none / 376 / 1 | A2 → B2 | 209.77 → 12.18 | 2,274,944 → 868,768 |

Gradle 测试通过，Python 42 项通过、4 项跳过。游戏微测首轮 P0 的 `game-midstock-chain8-probes8` 从 18,982 ns 增至 19,570 ns（+3.10%），P1 通过。沿用同一 V2 基线和参数复跑完整 V3 微测，该项为 17,858 ns。P0 耗时 / 分配下降 26.25% / 15.29%，P1 下降 53.92% / 29.43%，两层均为 `PASS`。三套完整离线计时仍待用缺料修复后的版本重新验收。

```powershell
# 复用上文的 $awr、$limits 和 JDK 21 环境，先在独立终端做并行正确性检查。
foreach ($mode in 'relaxed','default') {
    $extra = @()
    if ($mode -eq 'default') { $extra = $limits }
    python scripts/planner-stress/run.py @awr @extra --profile full --jobs 4 --planner v2 --output "build/check/$mode-a"
    python scripts/planner-stress/run.py @awr @extra --profile full --jobs 4 --planner v3 --output "build/check/$mode-b" --compare "build/check/$mode-a/summary.json"
}

(Get-Process -Id $PID).ProcessorAffinity=0x4
foreach ($group in 'player','optimization','extended','small') {
    $options = @('--profile',$group,'--jobs','1')
    if ($group -eq 'small') { $options = @('--profile','extended','--dataset','recipes-small','--jobs','1') }
    $out = "build/check/$group"
    python scripts/planner-stress/run.py @awr @options --planner v2 --output "$out-a1"
    python scripts/planner-stress/run.py @awr @options --planner v3 --output "$out-b1" --compare "$out-a1/summary.json"
    python scripts/planner-stress/run.py @awr @options --planner v3 --output "$out-b2" --compare "$out-a1/summary.json"
    python scripts/planner-stress/run.py @awr @options --planner v2 --output "$out-a2"
}
```
