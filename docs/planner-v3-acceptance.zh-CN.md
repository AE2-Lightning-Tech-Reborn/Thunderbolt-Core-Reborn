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

### 第四轮 · 游戏端探测的库存视图

对 GamePlanConversionBench 的 game-chain 组单独开启 JFR，tryAttempt 调用树分配采样权重 14.86 GB，其中约 2.85 GB 经 ChildCraftingSimulationState 构造。每次探测都创建过滤视图，首次导图还总是创建一个未过滤视图。现在由已绑定线程、网络、目标和库存策略的 CalculationSession 持有过滤视图。探测只执行 SIMULATE，沿用 AE2 忽略目标库存和查找模糊变体的语义。只有导图发现正量自种子需求时才读取第二个视图。两版的游戏入口都应用这项优化，缓存活到计算会话结束。

日常 quick 对第二轮 P0 / P1 分配 −15.26% / −5.31%，时间 +84.65% / +129.43%，单独转换基准也慢 90.38%。下表改为逐项相邻运行 00df163 和本轮，V3、固定单核、关闭 JFR、独立 JVM、标准预热及每项 15 批中位数。

| 游戏端场景 | ns/操作 | B/操作 |
|---|---:|---:|
| 七次二分探测 | 7,902 → 6,820 | 55,040 → 36,944 |
| 八级链八次探测 | 18,273 → 16,418 | 80,392 → 59,552 |
| 4,096 项目录复用 | 1,117 → 606 | 5,112 → 2,424 |
| 模糊槽两次探测 | 5,232 → 4,840 | 26,144 → 21,856 |

```powershell
# 各版本先用 run_micro.py --suite all --quick 生成 classpath.txt。$before 和 $after 指向对应输出目录。
(Get-Process -Id $PID).ProcessorAffinity=0x4
$env:JAVA_TOOL_OPTIONS='-Dthunderbolt.experimentalPlannerV3=true'
foreach ($scenario in 'game-craftless-bisect','game-chain8-probes8','game-catalog-4096-probe','game-fuzzy-probes2') {
    foreach ($dir in $before,$after) {
        $cp=(Get-Content "$dir/classpath.txt" -Raw).Trim()
        java -Xms3g -Xmx3g -Xbatch '-XX:ActiveProcessorCount=1' -cp $cp com.moakiee.thunderbolt.core.crafting.planner.GamePlanConversionBench $scenario
    }
}
```

默认和自适应调度各 2,150 通过、5 跳过。build、TestAwrBench、9 个 Python 脚本的 87 项检查、两档独立性与第二轮全部 Oracle 通过。数量 5,312/5,312，补料 246/246 和 253/253。两档 full 普通各解出 416，较起点 V2 降本 48 / 127，涨价 0 / 0。串行复核 48 / 79 单，分类一致，默认 1 笔、放宽 5 笔补料变化，放宽 2 笔 S1 成本更低。

### 正式对照复现

下列命令按数据集隔离 JVM，使用 extended 自带的预算（普通 2,000,000 / 2,000,000，S4 图上限 8,000,000）。每侧两轮，单轮预热一次、计时三次。关闭 JFR。微测使用标准双 JVM，每个场景每侧共 30 批。测试自检命令见[套件指南第 2 节](planner-complex-workloads.zh-CN.md)，独立校验另执行上文两档 verify_independence.py 和[准入复现中的 Oracle 命令](planner-v3-admission.zh-CN.md#复现)。

```powershell
./gradlew.bat build
./gradlew.bat test --rerun -I scripts/planner-v3/adaptive-tests.init.gradle
(Get-Process -Id $PID).ProcessorAffinity=0x4
$bench='scripts/planner-stress'
$run='build/v3-acceptance'
$enable='-Dthunderbolt.experimentalPlannerV3=true'
foreach ($name in 'a1','b1','b2','a2') {
    $planner=if ($name.StartsWith('a')) {'v2'} else {'v3'}
    $env:JAVA_TOOL_OPTIONS=if ($planner -eq 'v3') {$enable} else {$null}
    python "$bench/run.py" @plannerBenchArgs --profile extended --jobs 1 --planner $planner --output "$run/$name"
}
$env:JAVA_TOOL_OPTIONS=$null
python "$bench/run_micro.py" --suite all --java-home $env:JAVA_HOME --output "$run/ma"
$env:JAVA_TOOL_OPTIONS=$enable
python "$bench/run_micro.py" --suite all --java-home $env:JAVA_HOME --output "$run/mb" --compare "$run/ma/micro-summary.json"
$env:JAVA_TOOL_OPTIONS=$null
```

合并时只去掉 Java 版本字符串开头的开关提示。对每个请求先合并六个原始样本取中位数，再按层求和。下表门禁列使用脚本的等价请求口径，行为、预算或成本变化进入复核，跨引擎大数作对照。单项噪声与总量门槛使用仓库默认策略。

```powershell
$env:PYTHONPATH=$bench
@'
from collections import Counter, defaultdict
from pathlib import Path
import json, statistics, sys, run
root = Path(sys.argv[1])
for side in 'ab':
    dirs = [root / f'{side}{i}' for i in (1, 2)]
    a, b = [json.loads((d / 'summary.json').read_text()) for d in dirs]
    assert all(a[k] == b[k] for k in ('configuration', 'inputs', 'planner'))
    cfg = a['configuration']
    assert cfg['repeats'] == 3 and cfg['warmup'] == 1
    cfg['repeats'] = 6
    cfg['java_version'] = cfg['java_version'].removeprefix(
        'Picked up JAVA_TOOL_OPTIONS: -Dthunderbolt.experimentalPlannerV3=true' + chr(10))
    samples = defaultdict(list)
    for d in dirs:
        for f in d.glob('*.jsonl'):
            for line in f.read_text(encoding='utf-8').splitlines():
                r = json.loads(line)
                if r['type'] == 'query':
                    samples['/'.join(str(r[k]) for k in ('dataset','stock','target','amount'))].append(r)
    for kind in ('queries','big_queries'):
        assert a[kind].keys() == b[kind].keys()
        for key, row in a[kind].items():
            other = b[kind][key]
            assert len(samples[key]) == 6
            for field in ('classification','v3_paths','v3_statuses'):
                if field in row:
                    row[field] = dict(Counter(row[field]) + Counter(other[field]))
            for field in ('samples','budget_exhausted','behavior_sha256','verified_samples','executable_samples'):
                if field in row:
                    row[field] += other[field]
            for op in (min,max):
                for prefix in ('cost_', 'exceeds_long_stock_items_'):
                    field = prefix + op.__name__
                    if field in row:
                        v = op((int(x[field]) for x in (row,other) if x[field] is not None), default=None)
                        row[field] = str(v) if kind == 'big_queries' and prefix == 'cost_' and v is not None else v
            for metric in row['metrics'].keys() | other['metrics'].keys():
                values = [r.get(metric,r.get('diagnostics',{}).get(metric)) for r in samples[key]]
                values = [v for v in values if v is not None]
                if values:
                    row['metrics'][metric] = dict(median=statistics.median(values),p95=run.percentile(values,.95))
    dest = root / ('pool' + side)
    dest.mkdir()
    run.write_summary(dest,a['planner'],cfg,a['inputs'],a['queries'],a['big_queries'])
'@ | python - $run
python "$bench/run.py" --project "$run/poolb/summary.json" --compare "$run/poola/summary.json" --output "$run/reports"
```

### 第四轮正式结果

与同一源码上的 V2 相比，下表“全量”含变化项和大数，“可比”按脚本过滤。时间单位 ms，分配单位 MiB。各层逐单合并 6 次样本。总判定 player FAIL、optimization REVIEW、extended FAIL。

| 切片 | 层 | 可比/总数 | 全量耗时 V2 → V3 | 全量分配 V2 → V3 | 可比耗时 / 分配变化 | 门禁 |
|---|---|---:|---:|---:|---:|---|
| player | P0 | 10/27 | 5,156 → 1,192 | 414 → 76 | −92.09% / −84.97% | PASS |
| player | P1 | 6/12 | 3,776 → 1,785 | 443 → 81 | −90.14% / −68.54% | FAIL |
| optimization | P0 | 7/15 | 4,133 → 1,096 | 374 → 67 | −93.18% / −86.73% | PASS |
| optimization | P1 | 2/9 | 14,359 → 6,772 | 1,777 → 737 | −88.10% / −73.36% | REVIEW |
| optimization | P2 | 3/5 | 5,565 → 1,098 | 229 → 17 | −96.73% / −98.51% | REVIEW |
| extended | P0 | 17/38 | 6,638 → 1,373 | 519 → 103 | −94.36% / −89.33% | PASS |
| extended | P1 | 15/38 | 31,672 → 20,795 | 3,672 → 1,809 | −44.28% / −62.22% | FAIL |
| extended | P2 | 6/16 | 19,902 → 9,773 | 1,798 → 1,140 | −96.66% / −97.90% | FAIL |

extended 普通 516 次，V2 解出 336 次，V3 解出 372 次。共同可解的 58 单按 cost_max 降本 24、持平 34。两次 V2 进程在 recipes-small/none/376/1 首个正式样本报 OptionalWorkLimit，程序在输出 summary 后返回非零，原样计入对照。V3 大数工业 S3 六次均通过，耗时中位数 7,130 → 764 ms，分配 929.54 → 71.71 MiB。S4 仓储 38927 的成本随可选优化完成度变化。

player 和 extended 的 vanilla/none/97/1 耗时多 1.687 ms。extended 另有星门 leaves/5642/1 多 265 ms、工业 S1 warehouse/1031/1 多 146 ms、batch-frontier S3 buffered 多 1.044 ms。星门首组 V3 每次做 4 个成本探测，三次成本均保持 21。

标准微测 74 项每项 30 批，P0 69 项耗时 −25.09%、分配 −17.52%，P1 5 项 −56.27%、−32.24%，均 PASS。下一轮转向无库存闭包和可逆转换的补料探测。

### 第五轮 · 可逆物料平衡和空库存补料

可逆样板的两个净物料列互为相反数，正反次数之差可用一个带符号的整数区间表示。V3SupplyBounds 在完整普通小图中按原始批次配对，用每行的最大剩余量给出可以删减的补料上限。取各区间最接近零的次数，只有原样板在实际库存上回放成功才直接采用。该向量在每个方向都达到必需次数下界。区间不够紧或回放失败时继续原有规划。空库存第一步证明扩展到小图，保留零输入路线检查。V2 在构造补料下界时也受可选截止保护，超出本次细化时间就返回已有预览。

单核、独立 JVM、1 次预热后 5 次计时的日常专项。

| 场景 | 49c9c3d ms → 本轮 ms | 分配 KiB | 结果 |
|---|---:|---:|---|
| 压缩与解压 4 单 | 58.39 → 23.42 | 1,655 → 678 | 有库存成本仍为 24 和 3,133，工作量 1,213 / 1,326 → 166 / 166 |
| 原版代表 4 单 | 32.92 → 30.23 | 732 → 604 | 空库存地毯从 18.28 降至 9.75 ms，leaves/1227 从 13.59 升至 19.69 ms |

压缩图空库存单数量 1 的补料从 5 种降至 4 种，耗时多 0.67 ms。数量 128 的一项补料从 1,024 降至 718，其他项持平。首次试验只合并正反批次，后者仍探测 24 次，接入剩余量下界后为 5 次。V2 的 recipes-small 单独复核 12 次，3 次可行、9 次缺料，零错误。

```powershell
(Get-Process -Id $PID).ProcessorAffinity=0x4
$env:JAVA_TOOL_OPTIONS=$enable
python "$bench/run.py" @plannerBenchArgs --profile extended --planner v3 --jobs 1 --skip-big --repeats 5 --dataset player-compression-dag-seed20261206 --dataset recipes-vanilla --output "$run/bounds"
$env:JAVA_TOOL_OPTIONS=$null
python "$bench/run.py" @plannerBenchArgs --profile extended --jobs 1 --planner v2 --dataset recipes-small --output "$run/small"
```

Gradle 2,151 通过、5 跳过。两档 full 的分类、降本计数和独立回放与第四轮相同。串行复核 52 / 22 单，分类与成本一致，补料仍有 1 / 6 笔变化。独立性、TestAwrBench、执行、标签、装配、联合组件、大图、5,312 个精确数量上界及 246 / 253 次补料复算通过。下一轮转向星门和工业图的局部成本搜索。

### 第六轮 · 局部改道的供给上界

第五轮的星门两单各预热 1 次、采样 5 次。JFR 中有 144.21 MB 分配采样权重落在成本探测的局部规划，72.74 MB 经过循环定向，68.73 MB 经过固定分配。一次撤去路线的投影含 126 个样板，布尔可达性仍成立，物料供给上界已低于订单量。已有可行方案、存在单批量目标路线且小投影带副产物时，先按原预算检查投影上界。FeasibleConsumptionOptimizer 跳过该次改道，继续其他候选。上界只用于拒绝局部路线，整单仍保留原图回放通过的方案。

复用定向内的索引只把单件分配从 23.35 降至 23.19 MiB。扩大到全部改道后工业 S1 从 2 次探测变为 4 次，分配从 39.03 升至 46.16 MiB。两种尝试均撤销。

日常专项沿用第四轮的单核和 extended 参数。星门和工业 S1 分别以第五轮 / 本轮 / 本轮 / 第五轮的顺序各运行一个 JVM。每次预热 1 遍、测量 5 遍，表中取每侧全部样本的中位数。

| 订单 | 每侧样本 | 耗时 ms | 分配 MiB | 成本 |
|---|---:|---:|---:|---:|
| 星门 leaves/5642/1 | 10 | 366.62 → 328.41 | 23.35 → 9.84 | 21 |
| 星门 leaves/5642/100000 | 10 | 266.03 → 275.38 | 7.66 → 7.69 | 220,576 |
| 工业 S1 warehouse/1031/1 | 10 | 1,480.50 → 1,620.25 | 39.03 → 39.03 | 3,742 |

星门单件节约 13.51 MiB，另两项耗时超出噪声带。工业 S1 两次对照的耗时中位数分别多 256.57 和 22.91 ms。两次的探测次数序列均为 2、2、2、4、4，前 3 次工作量从 439,203 增到 440,364。保留单件的分配收益，计时回退留待正式对照复核。

```powershell
(Get-Process -Id $PID).ProcessorAffinity=0x4
$env:JAVA_TOOL_OPTIONS=$enable
# $dir 指向相应版本的 full 输出，$ext 指向第四轮的 b1，$id 为每次运行的新文件名前缀。
$cp=(Get-Content "$dir/classpath.txt" -Raw).Trim()
$cfg=Get-Content "$ext/recipes-wormgate/config.json" -Raw | ConvertFrom-Json
$cfg.query_selection=@('leaves/5642/1','leaves/5642/100000')
# 工业对照改读 industrial-pack-s1-seed20261108/config.json，改用 @('warehouse/1031/1')。
$cfg.warmup_passes=1
$cfg.repeats=5
$cfg.output_path="$id.jsonl"
$flags=$cfg.jvm_arguments
$cfg | ConvertTo-Json -Depth 64 | Set-Content "$id.json" -Encoding utf8NoBOM
java @flags -cp $cp com.moakiee.thunderbolt.core.crafting.planner.AwrBench "$id.json"
```

Gradle 2,151 通过、5 跳过。试验中有一次监控线程时序断言失败，单独复跑和默认并行全测通过。两档 full 各解出 416 单，416 单独立回放通过。对第五轮，分类与成本一致。串行复核 48 / 18 单，补料有 1 / 5 笔随截止变化。默认档独立性、TestAwrBench、执行、标签、装配、联合组件、大图、5,312 个数量上界及两档 246 / 253 次补料复算通过。真实语料还有 22 单缺料缺少整图证明，下一轮检查已有的闭包信息。

### 第七轮 · 在原图闭包上证明缺料

第六轮两档各有 96 笔缺料仍为 UNRESOLVED，其中真实语料 22 笔。普通单路线 DAG 的需求遍历已合并共享输入、扣除库存、逐层向上取整，并在缺料返回前核对实际使用的输入量。入口已排除能回流的副产物。在无状态、无种子保留的条件下，原料缺口就是所有方案的下界，可直接签发证明。

对带库存的紧凑标签循环，普通整单先检查未裁剪的主输入闭包。每条路线可以独占全部外部供给，环内每种物料至多拥有分量初始总量与正净流入之和。只有逐键供给和分量总量稳定且目标上界仍不足时才证明缺料。未收敛继续规划。复用本次索引和数组进行补料细化，每次从原始库存重置。价格界仅筛查补料候选。新增用例覆盖跨层取整、共享原料、已有中间库存以及标签转换的种子上限。

两档的内部证明均从 118 增至 134，新增星门 8、玩家科技树 6、原版 2。真实语料中 102 笔缺料有 90 笔得到内部证明。测试框架按外部已知证据分类，112 笔 certified-shortage 另计。以下为日常单核专项，默认预算，按第六轮 / 本轮 / 本轮 / 第六轮独立 JVM，每次预热 1 遍、采样 5 遍，每侧 10 个样本。

| 原版 random20 | 工作量中位数 | 耗时 ms | 分配 MiB | 补料种类 |
|---|---:|---:|---:|---:|
| 97/100000 | 22,950 → 17,356 | 144.97 → 219.95 | 2.04 → 1.75 | 2 |
| 840/100000 | 135,899 → 35,402 | 62.42 → 6.45 | 1.25 → 0.85 | 1 |

97 的分配和工作量下降，耗时增加 74.98 ms。其 20 次专项补料总量均为 133,328。该轮保留依据是完整证明覆盖提高。复跑上节 AwrBench 命令时使用各版默认档的 classpath 和同一份默认 full 配置，将配置部分替换为下列内容。

```powershell
$cfg=Get-Content "$dir/recipes-vanilla/config.json" -Raw | ConvertFrom-Json
$cfg.request_workers=1
$cfg.query_selection=@('random20/97/100000','random20/840/100000')
```

### 第七轮终版验收

默认并行和 adaptive 两次 Gradle 全测各 2,153 通过、5 跳过。build、TestAwrBench 通过，9 组 Python 自检的 87 项全部通过。smoke 为 14 笔普通可行、1 笔已知缺料、1 笔大数可行。两档阻断 V2 整单入口后均复现 416 笔可行、214 笔缺料。

严格执行 Oracle 共 1,284 例，418 例找到可行解、660 例证明未被反例推翻、206 例待定。标签 Oracle 的 1,792 个请求中，883 笔可行、763 笔证明吻合、146 笔不可行但缺证明。联合组件 15,600 单全部匹配最优，装配 400 例、大图 7,168 会话零漏解。5,312 个独立数量上界全部匹配，71,448 次探测。补料原向量回放及新会话复算默认 246 次、放宽 253 次全部通过。

同一源码并行 full 后对两个引擎的两个预算档逐一以单 worker 重跑全部 49 个数据集。复用本文开头的参数，$run/d 为并行默认档输出。

```powershell
$datasets=Get-ChildItem "$run/d/*/config.json" | ForEach-Object { '--dataset', $_.Directory.Name }
foreach ($planner in 'v2','v3') {
    $env:JAVA_TOOL_OPTIONS=if ($planner -eq 'v3') {$enable} else {$null}
    python "$bench/run.py" @plannerBenchArgs --profile full --planner $planner --jobs 1 @limits @datasets --output "$run/$planner-serial-d"
    python "$bench/run.py" @plannerBenchArgs --profile full --planner $planner --jobs 1 @expanded @datasets --output "$run/$planner-serial-e"
}
$env:JAVA_TOOL_OPTIONS=$enable
python scripts/planner-v3/verify_independence.py "$run/e" --jobs 4
$env:JAVA_TOOL_OPTIONS=$null
```

每行各 630 笔普通请求，以共同可解的 cost_max 判定执行成本。两档 V3 的 416 笔均通过独立物理回放，batch-frontier 可解的 12 笔均达到精确最优。默认 / 放宽档 V3 分别有 67 / 30 笔标记工作预算耗尽。

| full | 可解 V2 → V3 | 降本 / 持平 / 涨价 | 真实语料降本 / 共同可解 |
|---|---:|---:|---:|
| 默认 4 workers | 203 → 416 | 48 / 155 / 0 | 23 / 90 |
| 默认 1 worker | 203 → 416 | 48 / 155 / 0 | 23 / 90 |
| 放宽 4 workers | 303 → 416 | 129 / 174 / 0 | 53 / 138 |
| 放宽 1 worker | 309 → 416 | 140 / 169 / 0 | 53 / 138 |

真实语料共 240 笔。默认档 ATM 从 0 提高到 48 笔，放宽档 ATM 的 48 笔有 30 笔降本。两档 NAST 均为 48 笔可解、22 笔降本。星门可解的 20 笔成本均持平，原版 20 笔有 1 笔降本，small 的 2 笔持平。

串行复核时 V3 的分类和内部证明逐笔相同，默认 / 放宽各有 3 / 7 笔补料明细变化。放宽档 V2 在工业 S2–S4 有 8 笔分类变化，净增 6 笔。V3 有 6 笔成本变化，S1 降低 5 笔，S3 warehouse/25963/1 从 240 变为 398，V2 为 395,419。放宽档并行对第六轮增加的三笔 S1 成本在串行恢复，分别从 12、13、14 次成本探测增至 32 次。

大数 6 笔，V2 默认档 4 笔可行、1 笔工业 S3 未认证、1 笔已知缺料，放宽档 5 笔可行。两档 V3 均有 5 笔通过验证及物理执行，缺料单列出 8 种材料。工业 S3 放宽档执行成本从 2,269,133,481,221,549,917,517,510,505 降至 81,910,100,114,643,193,644,841,142。

正式对照沿用第四轮的命令和误差带，输出到新目录。按 V2、V3、V3、V2 跑完 4 组，每组 92 单各计时 3 次，4 个进程组退出码均为 0。时间单位 ms，分配单位 MiB。可比列取脚本的同条件请求，全部列包含行为变化和大数。player、optimization、extended 分别有 17、15、48 个复核项，涉及计划、成本、预算或结果变化。

| 切片 | 层 | 可比 / 总数 | 全部耗时 V2 → V3 | 全部分配 V2 → V3 | 可比耗时 / 分配变化 | 门禁 |
|---|---|---:|---:|---:|---:|---|
| player | P0 | 11 / 27 | 5,856.82 → 1,370.63 | 411.67 → 75.42 | −88.66% / −58.89% | PASS |
| player | P1 | 6 / 12 | 3,384.26 → 1,442.33 | 441.96 → 79.05 | −82.74% / −69.39% | REVIEW |
| optimization | P0 | 7 / 15 | 4,645.78 → 1,275.62 | 371.15 → 67.06 | −94.43% / −90.89% | PASS |
| optimization | P1 | 2 / 9 | 14,194.26 → 6,253.09 | 1,756.65 → 741.32 | −84.46% / −73.36% | REVIEW |
| optimization | P2 | 3 / 5 | 5,949.19 → 951.26 | 230.06 → 17.72 | −97.14% / −98.53% | REVIEW |
| extended | P0 | 18 / 38 | 6,856.18 → 1,534.43 | 524.95 → 101.78 | −81.82% / −67.60% | PASS |
| extended | P1 | 15 / 38 | 30,172.87 → 20,795.69 | 3,593.94 → 1,847.45 | −51.70% / −60.34% | FAIL |
| extended | P2 | 6 / 16 | 21,130.88 → 9,421.05 | 1,751.32 → 1,219.59 | −96.96% / −97.91% | FAIL |

每侧 516 次普通测量，V2 解出 338 次、V3 解出 372 次。至少各有一次可行的 58 单按 cost_max 有 23 单降本、35 单持平。星门 random20/4670/1 两侧成本都在 154 和 179 间变化。S3 大数 6 次全部通过，中位耗时 7,026.90 → 771.48 ms，分配 929.42 → 71.71 MiB。第四轮超线的地毯、星门单件和工业 S1 单件此次分别为 21.03 → 10.03、758.40 → 318.49、1,337.52 → 1,189.71 ms。

总判定 player REVIEW、optimization REVIEW、extended FAIL。两笔超线请求各自 6 次均可行且成本相同。

- P1 星门 leaves/5205/100000 多 31.362 ms（+206.41%），成本 260,418。V3 两组测量分别为 80.8、12.8、89.9 和 80.3、12.6、12.8 ms，均走 PRICED。89.9 ms 的样本中有 83.54 ms 用于可选成本优化。分配 3,668.58 → 3,667.73 KiB。
- P2 batch-frontier S3 buffered/2/4093 多 1.088 ms（+29.08%），两侧成本均为精确最优 792。V3 走 BATCH，每次消耗 849 工作量，分配 331.01 → 313.35 KiB。

标准 run_micro.py --suite all 使用每侧两个独立 JVM，每项 30 批。74 项全部 PASS。P0 的 69 项合计耗时 −22.45%、分配 −17.23%，其中核心 21 项为 −18.79% / −11.24%，游戏端 48 项为 −22.94% / −17.92%。P1 的 5 项合计 −55.09% / −31.04%，其中核心 1 项为 −94.83% / −100%，游戏端 4 项为 −54.97% / −30.79%。

终版并行与串行 full 及四组 extended 样本中，超时、错误、假阳性、无效结果、回放失败及回放未决均为零。保留 V2 默认入口，V3 用实验开关启用。实机复核优先在同一存档和库存快照上对照 ATM 大目录首单、NAST 连续 CRAFT_LESS 与星门大型联合样板，记录规划线程耗时、分配和 GC 停顿，核对 AE2 CPU 实际提取、返还与订单完成量。

## 从 171a445 开始的追加五轮

沿用前七轮的 JDK、语料、两档 full、单 worker 复核、独立性及 Oracle 命令。日常专项从各版本默认 full 的配置读原始图和 JVM 参数，固定单核，独立 JVM 按前版 / 本轮 / 本轮 / 前版执行。每个 JVM 预热 1 遍、测量 5 遍，逐请求合并每侧 10 个样本取中位数再求和。定位用的 JFR 单独运行。下列 PowerShell 中的 $dir 指向各版默认 full 输出，$id 使用各次测量独立的绝对路径前缀。

```powershell
(Get-Process -Id $PID).ProcessorAffinity=0x4
$env:JAVA_TOOL_OPTIONS='-Dthunderbolt.experimentalPlannerV3=true'
$cp=(Get-Content "$dir/classpath.txt" -Raw).Trim()
$cfg=Get-Content "$dir/recipes-wormgate/config.json" -Raw | ConvertFrom-Json
$cfg.query_selection=@('leaves/5205/100000','leaves/5453/100000','leaves/7580/100000','leaves/4670/1')
$cfg.request_workers=1
$cfg.warmup_passes=1
$cfg.repeats=5
$cfg.output_path="$id.jsonl"
$flags=$cfg.jvm_arguments
$cfg | ConvertTo-Json -Depth 64 | Set-Content "$id.json" -Encoding utf8NoBOM
java @flags -cp $cp com.moakiee.thunderbolt.core.crafting.planner.AwrBench "$id.json"
```

### 第八轮 · 主产物计价与局部改道共用索引

第七轮超线的星门 5205 涉及 9,690 个样板。四笔星门订单各计时 12 次的 JFR 中，规划栈累计分配采样权重 191.59 MB，ConsumptionIndex.build 占 79.09 MB。V3 在普通闭包中两次遍历相同生产者。首选路线和局部降本现在使用同一份生产者及消费邻接表。主产物策略传播时跳过副产物供给，实际方案仍按原样板检查。带状态的入口另行处理。

上述四笔专项分配 14,400.89 → 11,886.70 KiB（−17.46%），耗时 162.48 → 91.76 ms，工作量均为 110。5205 耗时 21.61 → 18.53 ms，4670 耗时 35.95 → 48.70 ms。四笔样本的执行成本逐笔相同。计时受 7580 的两组高值影响，保留依据为四笔各减少约 628 KiB。

Gradle 2,153 通过、5 跳过。两档各 416 笔可行、134 笔内部缺料证明、80 笔待定。默认 / 放宽串行复核 96 / 136 单，分类及证明逐笔相同，补料明细变化 1 / 8 笔，放宽档 S1 有 1 笔成本降低。默认独立性、TestAwrBench、执行、标签、联合组件、装配、大图、5,312 个数量上界和两档 246 / 253 次补料复算通过。下一轮检查价格更新时复制整张代价表的开销。

### 第九轮 · 计价策略按需复制

首轮直接选出可行生产者时，旧实现仍按键复制两份路线表和一份价格表。现在初始策略只读传播结果，第一次实际失效时才复制并增量更新。环路按发现顺序修复时使用独立路线表。增量更新失败和重新计价共用同一段松弛代码。

按第八轮命令复测同一组订单。分配 11,886.72 → 11,047.80 KiB（−7.06%），四单分别减少 179、214、213、233 KiB。耗时 93.21 → 90.75 ms（−2.64%，在误差带内），其中 4670 从 35.29 升至 48.01 ms。工作量和执行成本逐笔相同。停止调整策略缓存，转向完整目录中隐藏的可逆转换。

Gradle 2,153 通过、5 跳过，含逐次提价与全量重算对照。两档 full 分类、证明、回放、独立性和 Oracle 结果与第八轮一致。串行复核 48 / 88 单，补料变化 1 / 5 笔。放宽档并行有 4 笔工业 S1 成本高于第八轮，串行均恢复，另 1 笔降本。两档与 V2 共同可行的请求零涨价。

### 第十轮 · 按可达样板判定可逆批次

第九轮真实语料还有 12 笔缺料待定。星门 1199 的主输入闭包只有一对互逆样板，目录中其他物品的标签和副产物挡住了批次检查。现在编译时检查闭包内的每条路线，遇到可达的零成本转换、副产物、状态输入或越界数量就放弃精确批次路径。普通整单的正反向整数批次区间矛盾时，与空库存证明共用补料预览。可行向量须经原图回放。新增反例覆盖已有目标库存和可补足缺口的标签旁路。

第八轮命令的 query_selection 换为 none、leaves、random20 各自的 1199/1 和 1199/100000。六单合计 21.42 → 7.10 ms，1,477.61 → 231.62 KiB，工作量 2,346 → 152。random20/1199/100000 从待定变为已证明缺料，工作量 727 → 30，补料仍为单种材料 899,266 件。两笔可行样本成本一致。

Gradle 2,154 通过、5 跳过。两档 full 各 416 单可行且回放通过，内部证明 134 → 135，待定 80 → 79。相对 V2 各降本 48 / 131 单，零涨价。串行复核 96 / 133 单，分类和证明相同，补料变化 1 / 6 笔，放宽档工业 S1 降本 1 笔。默认独立性和第八轮各组 Oracle 均通过。余下待定单中有 48 笔工业大图，下一轮检查大图截断后还能从原图得到哪些必要条件。

### 第十一轮 · 用所有目标路线的共同原料证明大图缺料

第十轮放宽档工业 S2–S4 的 48 笔 power-cut 共花费 40,282,086 工作量，均停在待定。复用 V3FrontierLimit 的必要条件，逐条检查原图的所有目标路线，取共同投入的每单位最低消耗。只向下展开一层零库存中间品，目标、计入的中间品和原料都要排除目录中任何副产供给。补齐投影中最后几条路线的副产键收集，校验精确产量。完整准入的大图在搜索前检查，原图回放得到的纯原料预览可以直接使用。图扫描超限时，在前沿预览之后单独从原图求证。

初版只给独立整单增加前置检查，LargeOrderOracle 检出了它与首次数量探测的工作量差异。超限图改用共同预览出口，已有数量上界或后续探测跳过该步骤。新增测试覆盖已有目标库存、最后一条替代路线、可供给的副产物、预算不足及补料回放。大图 7,168 会话共 11,464 次探测，漏解、少合成和 2,282 次补料后的失败均为零。

两档的 48 单都得到缺料证明。默认档工作量 717,775 → 737,729，分配 94.44 → 94.86 MiB，补料逐单一致。放宽档工作量降至 711,624，分配 9,080.82 → 685.97 MiB，单种补料 40 → 48 单。专项沿用第八轮脚本，$dir 取放宽档，数据集取 industrial-pack-s2-seed20261108，query_selection 为 power-cut 下 7365、7364 各 1 和 4096 件。四单合计 2,722.81 → 88.50 ms，419,677.51 → 18,430.53 KiB，工作量 4,094,456 → 40,925。

Gradle 2,155 通过、5 跳过。两档各 416 单可行且回放通过，内部证明 135 → 183，待定 79 → 31。相对 V2 降本 48 / 128 单，零涨价。串行复核 243 / 271 单，分类、证明一致，补料变化 2 / 4 笔。放宽档 7 笔工业成本变化，其中 2 笔上升。再单独串行跑 S3、S4 共 128 单，这两笔恢复，另有 S3 frontier/25968/4096 从 29,523,873 升至 34,388,787。S3 warehouse/25964/4096 在 FRONTIER 和 JOINT_OUTPUT 间波动，成本分别为 795,534 和 19,215,795,727，V2 未解。保留可选降本时限。默认独立性、其余 Oracle 和两档各 246 次补料复算通过。下一轮按星门 JFR 核查重复库存传播。

### 第十二轮 · 共用只读库存并复用可达性数组

第十一轮星门四单另开 JFR 各测 12 次。规划栈的 45 个执行样本有 22 个经过 propagateStock，分配采样权重 150.61 MB 中它占 60.41 MB。以 5205 为例，首选计价与局部改道各读取同一份 4,571 键库存，随后为 4 个实际提取键重扫全图。原先两次传播的可行方案覆盖检查也重复实现。

先试只缩小库存键集合并复用数组，稳态总耗时 47.69 → 48.52 ms，4670 单件从 13.09 升至 14.06 ms。最终把原图库存按索引顺序编译一次，绑定到当前图与消费索引，完成后才发布。首选计价收窄库存前复制快照。局部改道直接映射实物提取量，按原索引顺序传播，保持同价顺序。替换同一拓扑的结果时复用可达性、生产者、发现顺序和触发队列，单独保留旧策略使用的价格和选择。两条路径共用一次方案覆盖检查。新增测试与独立重算对照，覆盖副产供给清除、旧策略保留、缩单、补料与切回旧图。

按第八轮四单交叉命令，前后工作量均为 110，成本逐笔相同。预热 1 遍测 5 遍时耗时 143.69 → 159.35 ms（+10.90%），5205 从 21.01 升至 28.16 ms。另设 warmup_passes=5、repeats=15，逐单每侧 30 个样本，稳态 51.28 → 34.81 ms（−32.12%），其中 4670 从 13.21 降至 9.94 ms。两种测法分配均为 11,047.80 → 10,519.54 KiB（−4.78%）。相对第八轮前的 14,400.89 KiB，四单累计减少 26.95%。停止调整库存策略，短预热波动留在正式单项报告中。

### 第十二轮终版验收

沿用第七轮的两档并行和串行命令，分别在同一源码用两个引擎跑完 49 个数据集。Gradle 默认并行与 adaptive 各 2,157 通过、5 跳过，build、TestAwrBench、9 组 Python 自检 87 项通过。smoke 有 14 笔普通可行、1 笔缺料、1 笔大数可行。两档独立性检查阻断 V2 整单入口后都得到 416 笔可行和 214 笔缺料。

| full，每档 630 笔普通单 | 可解 V2 → V3 | 共同可解降本 / 持平 / 涨价 | 真实语料降本 / 共同可解 |
|---|---:|---:|---:|
| 默认 4 workers | 203 → 416 | 48 / 155 / 0 | 23 / 90 |
| 默认 1 worker | 203 → 416 | 48 / 155 / 0 | 23 / 90 |
| 放宽 4 workers | 303 → 416 | 135 / 168 / 0 | 53 / 138 |
| 放宽 1 worker | 311 → 416 | 141 / 170 / 0 | 53 / 138 |

每档 V3 可行的 416 笔独立物理回放全部通过，batch-frontier 12 笔可解单均为精确最优。脚本分类另有 112 笔已知缺料和 102 笔缺料。V3 内部证明为 183 笔，待定 31 笔。预算耗尽标记默认 19 笔、放宽 16 笔。真实语料 240 笔中，V3 两档均 138 可行、91 笔证明和 11 笔待定。默认档 ATM 多解 48 笔，放宽档 48 单中 30 单降本。NAST 两档均降本 22/48，原版 1/20，星门和 small 共同可解的 20 和 2 单均持平。

V3 串行复核分类与内部证明逐笔一致，默认 / 放宽档各有 3 / 9 笔补料变化。放宽档 S1 warehouse/1030/4096 的成本从 1,120,443 升至 1,405,143，与串行 V2 持平。S3 cold-start/25968/4096 的成本从 34,388,787 降至 29,523,873，恢复到 171a445 的水平。与第十一轮并行相比，终版并行默认成本一致，放宽 3 笔降本。放宽档 V2 在工业 S2–S4 串行多解 8 笔。

两档 6 笔大数单中，V3 的 5 笔可行方案均通过验证及物理执行，另 1 笔列出 8 种缺料。工业 S3 默认档 V2 未认证，放宽档成本 2,269,133,481,221,549,917,517,510,505，V3 两档均为 81,910,100,114,643,193,644,841,142。

严格执行 Oracle 共 1,284 例，其中 418 可行、660 例证明未被反例推翻、206 待定。标签 Oracle 1,792 例中 883 可行、763 例证明吻合、146 例不可行但缺证明。联合组件 15,600 单匹配最优，装配 400 例和大图 7,168 会话零漏解，数量 5,312 例全部匹配冻结的独立 Z3 参考值，71,448 次探测、39,511 次回放。两档各 246 次补料原向量检查和新会话复算通过。

#### 固定单核正式对照

沿用本文的独立 JVM 命令，亲和性 0x4，关闭 JFR，extended 用单 worker 依次执行 V2、V3、V3、V2。每次预热 1 遍测 3 遍。同一请求每侧合并 6 次原始样本取中位数，再用 --project 切出三档。下表时间为全层合计 ms，分配为全层合计 MiB，可比变化按脚本剔除行为、成本及预算变化项，保留原门禁误差带。

| 档位 | 层级 | 可比 / 全部 | 耗时 V2 → V3 | 分配 V2 → V3 | 可比耗时 / 分配变化 | 门禁 |
|---|---|---:|---:|---:|---:|---|
| player | P0 | 10 / 27 | 5,877.89 → 1,339.84 | 408.44 → 73.48 | −96.01% / −90.21% | PASS |
| player | P1 | 6 / 12 | 4,309.10 → 1,552.36 | 430.91 → 79.49 | −79.76% / −73.20% | REVIEW |
| optimization | P0 | 7 / 15 | 4,727.48 → 1,221.98 | 368.87 → 66.10 | −96.42% / −90.88% | PASS |
| optimization | P1 | 2 / 9 | 15,194.64 → 5,036.17 | 1,772.66 → 381.06 | −77.04% / −73.37% | REVIEW |
| optimization | P2 | 3 / 5 | 4,575.93 → 931.06 | 241.50 → 18.23 | −97.37% / −98.61% | REVIEW |
| extended | P0 | 18 / 38 | 7,075.56 → 1,506.39 | 512.90 → 99.84 | −91.11% / −87.41% | PASS |
| extended | P1 | 14 / 38 | 32,287.33 → 18,638.01 | 3,592.90 → 1,188.94 | −34.96% / −62.25% | FAIL |
| extended | P2 | 6 / 16 | 19,846.65 → 9,173.30 | 1,774.75 → 748.75 | −97.01% / −97.99% | FAIL |

每侧 516 次普通测量，V2 可行 339 次，V3 可行 372 次，独立回放全部通过。按两侧至少各成功一次的 58 单比较 cost_max，23 单降本、35 单持平。工业 S3 大数各 6 次均可行，中位耗时 7,606.03 → 772.54 ms，分配 930.79 → 71.84 MiB。两档 full 和四次 extended 的无效方案、假阳性、错误、超时、回放未决及回放失败均为零。

总评 player REVIEW、optimization REVIEW、extended FAIL。三笔超线单的两侧各 6 次都可行，成本相同。

- P1 星门 leaves/5205/100000 多 18.448 ms（+105.29%），分配 3,393.85 → 2,728.49 KiB，成本 260,418。V3 六次均走 PRICED，分别为 63.3、200.7、8.7、67.8、8.1、8.6 ms。200.7 ms 中可选优化占 194.03 ms。
- P1 工业 S1 warehouse/1031/1 多 732.112 ms（+72.27%），分配 88,859.18 → 48,710.70 KiB，成本 3,742。V3 均走 RANKED，六次在 702.8–2,933.0 ms 之间。
- P2 batch-frontier S3 buffered/2/4093 多 1.207 ms（+32.98%），分配 331.01 → 313.35 KiB，成本均为精确最优 792。V3 六次均走 BATCH，工作量均为 849。

标准 run_micro.py --suite all 按本文命令在两个独立 JVM 中各跑一遍核心和游戏端微测，每项 30 批。74 项全部 PASS。P0 的 69 项耗时 −22.08%、分配 −17.22%，其中核心 21 项为 −19.40% / −11.24%，游戏端 48 项为 −22.45% / −17.91%。P1 的 5 项耗时 −55.22%、分配 −30.33%，其中核心 1 项为 −94.86% / −100%，游戏端 4 项为 −55.10% / −30.08%。

保留 V2 默认入口，使用 `-Dthunderbolt.experimentalPlannerV3=true` 试用 V3。实机验证优先在同一存档、样板和库存快照下重复星门大单、工业单件、ATM 首单与 NAST 连续 CRAFT_LESS，分别记录首单及预热后的规划线程耗时、分配和 GC 停顿，并核对 AE2 CPU 槽位提取、容器返还和产出数量。

## 从 2151b13 开始的合并后复测

Temurin 21.0.11、i7-13650HX。日常用本文开头的 smoke 和两档 full 命令，每版每档 4 workers、0 预热 / 1 测量，默认 65,536 / 262,144，放宽 2,000,000 / 2,000,000，均覆盖 S4。按同档加 `--jobs 1` 和重复的 `--dataset` 复核分类、成本和补料变化。下文成本只比较共同可行单。日常定向计时沿用第八轮 AwrBench 命令，固定 0x4、单 worker、独立 JVM、关闭 JFR，取逐单中位数求和。定位另加 `-XX:StartFlightRecording=filename=probe.jfr,settings=profile`。日常筛查上限 REVIEW。

起点重跑 V2 / V3 默认分别解出 203 / 416，放宽 299 / 416。V3 默认降本 48、涨价 1，放宽降本 125、涨价 0。两档 V3 内部缺料证明 183、待定 31，其中真实包 138 可行、91 证明、11 待定。两档 V3 大数均 5 可行、1 缺料，V2 默认工业 S3 未认证。`run_micro.py --suite all --quick` 每侧 1 JVM/套，500 ms 预热、15 批，P0 耗时 / 分配 −4.85% / −16.98%，16 项耗时超线，P1 −42.11% / −31.82%。

### 第十三轮 · 从已验证的短计价方案开始降本

合并后即使计价已解出短方案，整图定向仍可能先选成本更高的起点。默认工业 S1 warehouse/1029/1 先把 140 降到 100，剩余工作量 492，最后才采用成本 22 的计价方案。现在可在一轮探测内遍历的短方案先进入降本，多个直接输入仅部分有货的装配仍比较库存分配。该单并行与串行均从 22 降到 20，与 V2 持平。

星门放宽档 leaves 的 4670、5642 各 1 件和 5205、5453、7580、5642 各 100000 件，JFR 预热 2 遍测 12 遍，撤去路线的调用树占 287/331 个带规划栈执行样本和 3.36/3.75 GB 分配采样权重。定向另测 4670 单件、5205 和 5642 各 1 和 100000 件，按 V2 / 起点 / 本轮各预热 1 遍测 3 遍。合计耗时 1,731.79 / 6,377.90 / 3,614.69 ms，分配 67.02 / 320.00 / 108.95 MiB，探测 37 / 222 / 78 次，成本中位数逐笔一致。

`./gradlew.bat test --tests '*V3*'` 通过 326 项。smoke 14 普通可行、1 缺料、1 大数可行。两档 full 仍为 416 可行、183 证明、31 待定，大数 5 可行、1 缺料。相对 V2 降本 48 / 128、涨价 0 / 0。单 worker 复核 112 / 137 笔，分类和可行成本一致，1 / 7 笔补料随截止变化。

### 第十四轮 · 限制短方案局部改道的展开宽度

第十三轮星门 5642 的两个数量各探测 32 次。短计价方案超过 8 条样板就从每键 8 条候选扩到 64 条，还会从成本更高的分配重新启动。现在用单轮可遍历的样板数决定是否使用固定分配，较便宜的短区域计价也直接替换原来的固定起点。长方案保留另一种库存提取顺序。

放宽档星门 leaves/4670/100000、5642 的 1 和 100000 件，按 V2 / 第十三轮 / 本轮各预热 1 遍测 3 遍。耗时合计 4,218.13 / 7,105.38 / 3,134.91 ms，分配 43.35 / 129.34 / 40.88 MiB，探测 6 / 80 / 47 次。V3 三单成本稳定为 6,636,667、21、220,576，V2 各有一次 4670 和 5642 单件成本较高。

上轮 Gradle 命令追加 `--tests '*FeasibleConsumption*'`，386 项通过。smoke 和两档 full 分类、证明及回放同上轮。相对 V2 降本 48 / 127，零涨价。单 worker 复核 52 / 137 笔，分类一致，1 / 7 笔补料变化。放宽并行工业 S1 warehouse/1028/1 从 184 升至 215，串行恢复到 184，另 1 笔降本。

### 第十五轮 · 用原图供给上界截断缺料搜索

大标签图从目标开始给物料赋非负权重，逐一核查主产物、旁路和共同产出的总权重。仅在所有生产者都无法增加权重、库存总权重严格不足时签发证明。局部上限 2,048，遇到不支持的槽位、溢出或未收敛就退出。大图启动检查也覆盖首次部分合成探测。原图所有启动路径都被阻断时，后续探测的上界为真实目标库存。合并起点的 LargeOrderOracle 首例整单 / 首探计费 458 / 443，本轮恢复一致。

默认档 random20 各 100000 件，每侧预热 1 遍测 3 遍。V2 / 第十四轮 / 本轮的 small 376、448 耗时 655.46 / 1,905.72 / 47.43 ms，分配 42.01 / 16.01 / 2.06 MiB。星门 5205、5453、5642 耗时 1,776.57 / 1,302.39 / 1,702.46 ms，分配 181.29 / 69.70 / 25.86 MiB。星门耗时高于上轮，工作量从 745,911 降到 204,716。5205、5642 补料从 3 种减至 1 种，5453 的 10597 从 695 减到 463。两档均新增这 5 单的证明。

沿用第十三轮测试命令，330 项通过。smoke 分类同上轮。两档 full 均为 416 可行、188 证明、26 待定，大数 5 可行、1 缺料。相对 V2 降本 48 / 128，零涨价。单 worker 复核 100 / 178 笔，分类和证明一致，补料变化 1 / 2 笔，放宽档另有 1 笔降本。按准入文档运行 TestAwrBench、执行、标签、联合组件、装配和大图 Oracle。大图 7,168 会话、11,464 次探测无漏解或少合成。QuantityOracle 对 5,312 个 Z3 精确上界的严格检查通过，ReplenishmentProbe 两档各 246 次均通过物理回放与补料后重算。

### 第十六轮 · 联合装配缺料证明与最小补料回放

单装配路线按所有输入赋单位权重，重复槽位只扣一次库存，所有共同产出都计入约束。用剩余缺口推导单种原料的补料下界，优先尝试补足后每批能整分的原料。在补料后的原图上用反馈环、精确覆盖或联合路线求出可执行见证才采用该明细。无副产物的宽装配提前检查完整输入闭包，避免搜索先耗尽额度。

默认档种子 20261106 的 byproduct-mesh、feedback-rings、layered 各 S3 和 exact-cover S2，共 12 笔。各预热 1 遍测 3 遍，V2 / 第十五轮 / 本轮耗时 9,280.82 / 4,977.60 / 2,729.69 ms，分配 563.82 / 194.92 / 113.46 MiB。两档 full 各新增 20 笔证明，含网格 6、反馈环 6、精确覆盖 4、分层图 4。网格和反馈环共 12 笔都只需补 1 单位原料。默认网格 S3 两笔此前各列 61 种，反馈环 S2 两笔此前各列 36 和 43 种。

第十三轮 Gradle 命令追加 `--tests '*Infeasibility*' --tests '*JointProductExact*'`，353 项通过。smoke 分类同上轮。两档 full 均为 416 可行、208 证明、6 待定，大数 5 可行、1 缺料。共同可行成本逐笔同上轮，相对 V2 降本 48 / 128，零涨价。单 worker 复核 108 / 69 笔，分类、证明及可行成本一致，补料变化 0 / 2 笔。上轮 Oracle 组合通过，随后对分层图前置检查增加普通槽位准入，重跑了定向测试、smoke、双档 full 和串行复核。

### 第十七轮 · 用整批取整余量筛选同原料路线

放宽档 batch-frontier S3 种子 20261106，JFR 预热 1 遍测 12 遍。分配采样集中在单位成本交叉乘和余数边权的 BigInteger 运算。V3 在校验同一原料等量消耗时同步选出单位成本最低的批次。用其整批成本设置试探上限，筛掉单次超出全部取整余量的路线。保留等成本低消耗的机会。紧库存下候选超过试探上限时恢复全路线求解，新组合必须回到原图回放。整数交叉乘只在库存不超过 Integer.MAX_VALUE 时启用。

同图 witness 和 buffered 两单，独立 JVM 预热 2 遍测 12 遍，V2 / 第十六轮 / 本轮耗时合计 7.754 / 5.696 / 5.324 ms，分配 0.598 / 0.564 / 0.115 MiB，成本均为 792。buffered 的工作量 849 → 633。另用 `--profile extended --dataset stress-batch-frontier-s3-seed20261106 --skip-big --jobs 1`，预热 1 遍测 3 遍。`--freeze-v2` 与 `--reuse-v2` 合计 14.951 → 8.031 ms，`--interleave` 为 16.950 → 5.477 ms。

第十三轮 Gradle 命令追加 `--tests '*WeightedSingleLeaf*' --tests '*BatchOptimization*'`，341 项通过。smoke 及双档 full 分类、证明与上轮一致，12 笔 batch-frontier 可行单均为精确最优。相对 V2 降本 48 / 130，零涨价。单 worker 复核 6 / 118 笔，分类和证明一致，放宽档有 3 笔工业 S1 成本降低和 1 笔补料变化。

### 第十七轮终版验收

使用上述 JDK 和冻结输入，在第十七轮代码 `f4d198b` 上依次跑完双档 full 的并行与串行复核。两侧各用 `--planner v2` 或 `--planner v3`，V3 侧另设 `JAVA_TOOL_OPTIONS=-Dthunderbolt.experimentalPlannerV3=true` 选择大数及游戏端引擎。每档 0 预热、1 测量。表中普通单每侧各 630 笔，执行成本按共同可行单的 cost_max 比较。

| 预算 / workers | 可行 V2 → V3 | 降本 / 持平 / 涨价 | 真实包降本 / 共同可解 |
|---|---:|---:|---:|
| 默认 / 4 | 203 → 416 | 48 / 155 / 0 | 23 / 90 |
| 默认 / 1 | 203 → 416 | 48 / 155 / 0 | 23 / 90 |
| 放宽 / 4 | 306 → 416 | 131 / 175 / 0 | 53 / 138 |
| 放宽 / 1 | 313 → 416 | 144 / 169 / 0 | 53 / 138 |

四次 V3 各有 416 笔通过独立物理回放，112 笔外部已证缺料、102 笔缺料。内部证明从 183 增到 208，待定从 31 降到 6，每次各有 6 笔标记预算耗尽。真实包 240 笔，138 可行、96 证明。ATM 默认多解 48 笔，放宽降本 30/48。NAST 两档各降本 22/48。待定均在 random20 库存，small 为 142 和 2089 各十万件、376 和 448 各单件，星门为 4670 和 7580 各十万件。

按套件指南运行 `verify_serial.py`，四组均报告差异。V3 分类和证明一致。默认档原版 97 十万件补料变化，大数 exact-big-partial 从 2 个执行块变为 1 个，成本相同。放宽档 5 笔补料变化、9 笔工业单串行降本。相对 2151b13 的串行结果，默认 1 笔、放宽 4 笔降本。V2 默认 / 放宽分别有 2 / 30 笔差异，放宽串行在工业 S2 多解 2 笔、S4 多解 5 笔。

每档 6 笔大数中，V3 均有 5 笔通过精确执行，1 笔列出 8 种缺料。工业 S3 默认档 V2 未认证，放宽档成本 2,269,133,481,221,549,917,517,510,505，V3 两档均为 81,910,100,114,643,193,644,841,142。

#### 正确性复核

`./gradlew.bat test` 首次在 PlanningAttemptMonitorTest 第 62 行观察到中断标志尚未发布。`test --rerun`、`test --rerun -I scripts/planner-v3/adaptive-tests.init.gradle` 和 `build` 各通过 2,208 项、跳过 5 项。套件指南中 9 组 Python 自检共 87 项通过。两档 `verify_independence.py <full目录> --jobs 4` 封锁 8 个 V2 整单入口后均复现 416 可行、214 缺料。

按[准入文档](planner-v3-admission.zh-CN.md#复现)运行严格 Oracle。TestAwrBench 通过。执行 Oracle 1,284 例中 418 可行、674 例证明未找到反例、192 待定。标签 1,792 例中 883 可行、763 例证明吻合、146 例待定。联合组件 15,600 例均匹配最优，装配 400 例最终零漏解。大图 7,168 会话、11,464 次探测、2,282 次补料均无漏解或少合成。两档 `ReplenishmentProbe` 设 `-Dreplenishment.workers=4`，各 246 次原向量回放和补料后重算通过。

`QuantityOracle emit 0 304` 与 `emit 1007 1024` 冻结输入，Z3 4.15.4 通过 `verify_quantities.py solve graphs.g --strict` 生成界。单 worker 执行 `QuantityOracle check bounds.tsv`，再用 `verify_quantities.py report graphs.g bounds.tsv orders.tsv --strict` 核对。5,312 个最大可合成量全数匹配，71,449 次探测、39,518 次回放。

#### 单核 A/B/B/A 与三档切片

按第四轮合并脚本和套件指南的正式命令，固定 P-core 0x4，关闭 JFR。每侧用独立 JVM 运行 `--profile extended --jobs 1`，默认放宽档、S4 可达工作上限 8,000,000。每组 86 普通、6 大数，预热 1 遍测 3 遍，按 V2、V3、V3、V2 顺序串行执行。合并时只从 java_version 去掉 V3 启动属性回显，校验其余配置和输入相同。每单每侧合并 6 个原始样本后用 `--project poolb/summary.json --compare poola/summary.json --output reports` 切片。全量列为所有订单中位数求和，门禁采用脚本筛出的可比单。

| 切片 | 层 | 可比 / 总数 | 全量耗时 ms V2 → V3 | 全量分配 MiB V2 → V3 | 可比耗时 / 分配变化 | 门禁 |
|---|---|---:|---:|---:|---:|---|
| player | P0 | 10 / 27 | 4,376.72 → 1,831.35 | 424.08 → 82.85 | −94.62% / −89.30% | PASS |
| player | P1 | 6 / 12 | 4,956.11 → 1,005.67 | 435.61 → 73.45 | −71.13% / −64.10% | FAIL |
| optimization | P0 | 7 / 15 | 3,226.55 → 1,733.87 | 386.13 → 75.62 | −95.03% / −90.02% | PASS |
| optimization | P1 | 2 / 9 | 13,926.65 → 5,225.36 | 1,772.40 → 408.00 | −76.82% / −68.43% | REVIEW |
| optimization | P2 | 3 / 5 | 4,106.09 → 1,150.33 | 238.49 → 19.96 | −89.55% / −97.40% | REVIEW |
| extended | P0 | 18 / 38 | 5,744.44 → 1,983.64 | 527.21 → 108.96 | −92.75% / −86.98% | PASS |
| extended | P1 | 13 / 38 | 29,566.46 → 17,937.99 | 3,646.08 → 1,356.63 | −42.14% / −49.46% | FAIL |
| extended | P2 | 7 / 16 | 16,667.90 → 8,246.96 | 1,798.41 → 815.30 | −90.01% / −95.39% | REVIEW |

总评 player FAIL、optimization REVIEW、extended FAIL。extended 全量耗时 51,978.80 → 28,168.59 ms，分配 5,971.69 → 2,280.89 MiB。普通样本中 V2 / V3 可行 341 / 372 次，双方六次都可行的 56 单有 24 单降本、零涨价。工业 S3 大数 V2 计时超时 1 次，V3 六次均通过，耗时中位数 6,510.61 → 1,063.30 ms。第十二轮的三项超线单中，星门 5205 十万件 72.52 → 18.23 ms，工业 S1 warehouse/1031/1 为 1,395.02 → 1,085.84 ms，batch-frontier S3 buffered 为 3.78 → 3.79 ms、331.02 → 68.55 KiB。日常冻结基线的 buffered 单次对照曾多 1.521 ms。

唯一合并超线项是 small random20/2089/1。V2 / V3 耗时 7.05 / 98.92 ms，分配 1,178.0 / 573.6 KiB，成本均为 2。V3 六次均走 PRICED，工作量均为 14,671，耗时依次为 99.08、3.06、441.46、98.76、203.20、4.76 ms。分组切片均复现，第一组另有混合副产物 coop-stock 超线，第二组另有星门 4670 单件、5642 十万件和工业 S1 cold-start/1032/4096 超线。

用相同 small 四单顺序在起点与终版做定向 A/B/B/A，预热 1 遍测 3 遍，2089 单件中位数 20.64 → 99.58 ms。改为预热 5 遍测 12 遍，V2 / 起点 / 终版为 7.08 / 1.70 / 1.90 ms。另以 `-Xlog:jit+compilation=debug,gc=info,safepoint=info:stdout:uptimemillis` 对齐线程计时，V3 的 99.23 ms 窗口有 23 条编译日志，未见 GC 暂停。短预热尾延迟仍超线。

#### 标准交互微测与星门剖析

固定 0x4 执行 `run_micro.py --suite all`，V3 加 `--compare <V2目录>/micro-summary.json`。每侧每套 2 个独立 JVM，核心 / 游戏端各预热至少 500 ms 和 10 / 12 批，再丢弃 10 / 12 批，每 JVM 计 15 批。标准 74 项全部 PASS。日常 `--quick` 在终版曾有 8 个 P0 耗时超线项。

| 场景 | 项数 | 耗时变化 | 分配变化 |
|---|---:|---:|---:|
| P0 核心 | 21 | −18.24% | −9.93% |
| P0 游戏端 | 48 | −23.88% | −17.96% |
| P1 核心 | 1 | −94.40% | −100.00% |
| P1 游戏端 | 4 | −55.10% | −30.05% |

P0 合计耗时 / 分配 −23.22% / −17.13%，P1 −55.22% / −30.30%。核心 craftless-bisect-series 耗时 −38.13%、分配 −17.06%，游戏端 game-craftless-bisect 为 −11.86% / −12.18%。

按第十三轮星门六单 JFR 命令单独复测，放宽档，固定 0x4，单 worker，预热 2 遍测 12 遍。每侧 72 个计时样本全部回放通过。CPU 用 Windows GetProcessTimes 的用户态和内核态之和，含装载、编译、预热及回放。GC 停顿取 JFR 的 jdk.GarbageCollection.sumOfPauses。规划耗时与分配为逐单中位数之和。

| 引擎 | 进程 CPU 秒 | 规划 ms | 分配 MiB | GC 次数 | 累计 / 最长停顿 ms |
|---|---:|---:|---:|---:|---:|
| V2 | 34.02 | 1,400.28 | 41.15 | 10 | 42.22 / 18.83 |
| V3 起点 | 52.38 | 2,326.30 | 296.68 | 57 | 106.25 / 32.23 |
| V3 第十七轮 | 21.86 | 985.81 | 37.06 | 8 | 42.04 / 18.73 |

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

### 本地 V3 合入复测与混合批次补齐

本地合并提交 `35c3208` 后，默认与放宽预算 `full --jobs 4` 各运行 0 预热 / 1 次测量，V3 使用 `-Dthunderbolt.experimentalPlannerV3=true`。默认预算为 65,536 / 262,144，放宽预算为 2,000,000 / 2,000,000。两档各有 630 普通查询（416 可行、208 已证明缺料、6 待定）及 6 个大数查询（5 可行、1 已证明缺料），对比合并前 V3，分类、可行订单成本及大数结果一致。并行回放中少数补料预览的物品明细有差异，分类与可行性未变。

JFR 定位到放宽 `CRAFT_LESS` 大图时，连续数量位会重复枚举宽路线、重新计算供给深度。会话现在把共享预算内的 FRONTIER 路线与层级索引复用于较小数量探测，每次仍独立计算路线选择、库存预留、候选批次数并对原图精确回放。首次整单及首次部分探测保持原有路径。`V3LargeFrontierTest.mixedBatchesOnAnOversizedGraphStillShareTheFixedInput` 覆盖 4 件整单不确定、连续部分探测返回 3 件并经原图回放，游戏端 `Session.gamePlan` 入口有对应验证。

单核合成大图基准在 512 条替代路线、请求 8,192 件时，逐次重跑 SUPPLY 索引的版本分配 4,633,260 B、平均工作量 61,930。复用 FRONTIER 索引后为 2,820,948 B、31,006，减少 39.1% 分配及 50.0% 工作量。相同宽图、请求 3 件时，部分结果从 2 件提升到可执行回放的 3 件。

完整 Gradle 测试 2,234 通过、5 跳过，自适应调度复跑通过。两档全量回放后阻断 8 个 V2 整单入口，各保持 416 可行、214 缺料。JDK 21 标准 `run_micro.py --suite all` 核心与游戏端 74 项每项 30 样本，P0 总耗时 / 分配变化为 -21.55% / -17.05%，P1 为 -48.91% / -30.53%。首次总报告有一项 P0 小幅波动。`game-catalog-128-first` 单项 A/B/B/A、各 2 轮复测中，V2 耗时中位数均值为 3,857.76 ns，V3 为 3,399.37 ns；分配从 13,192 B 降至 12,136 B。Z3 4.15.4 对 5,312 个数量上界的严格 Oracle 全通过，共 71,449 次探测和 39,518 次回放。

合入分支带来的大图 `LargeOrderOracle` 仍在 `WIDE,SHARED,0` 处失败。该检查要求独立整单与首次 `CRAFT_LESS` 探测的工作量一致。独立整单会进入 SUPPLY，首次部分探测按现有测试约定不运行 SUPPLY，当前工作量为 525 对 458，分类均为 `UNRESOLVED_IMPOSSIBLE`。本次未更改 Oracle 的检查口径。

### 合入 520ba9b 后的首探修复

2026 年 12 月 20 日在 `experiment/planner-v3` 复现上述失败。另一个混合批次图中，独立整单能做 3 件，直接请求 3 件的首次部分探测却漏掉了它。后续按位下降只会尝试更小数量，无法补回整单。`3939a05` 让首次部分探测与独立整单都能尝试供给搜索，保留验收分支的路线、层级和不可达索引复用。只有按当前数量重新预留库存、计算整数批次并回放的结果才能交付。

大图还有两类独立问题。已经证明必要材料的数量上界时，先在原图验证该上界能否实际达到。若不能，只跳过高于上界的数量。剩余大图重搜根据当前二分位和剩余工作量分配，在较低数量已备足中间品时跳过宽路线计价。独立整单仍会比较计价结果。

| 原检查或样本 | `3939a05` 的结果 |
|---|---|
| `LargeOrderOracle` 默认 | 7,168 个会话，11,464 次探测，2,282 次补料，漏解、少交和补料失效均为 0 |
| 同一 Oracle，`-Doracle.shared=true` | 1,792 个会话，7,168 次探测，1,688 次补料，三项均为 0 |
| `LargeQuantityProbe` 四组 | 352、1,056、1,152、3,456 次请求均达到参考上限。四组存在重叠 |
| `LongIndustrial` | 2,304 次请求，0 少交，0 预算耗尽，最高工作量 71,504 |
| 严格数量 Oracle | 5,312 笔均达到上界，71,449 次探测，39,518 次回放，0 个未验证证明 |

例如工业 S4 的 seed 17、目标 38924、请求 66,518 件，原来在探测 65,472 时耗尽工作量，最多找到 65,408 件的计划。修复后能达到上界 65,521 件。标准 Oracle 保持原样。

后续 `63f68c0` 为并列缺料分配启动检查的工作量。上述数量检查复测通过。9,984 笔固定请求中，12 笔从未决变为证明缺料，原可行计划和逐单数量保持不变。对比 `520ba9b`，尽量合成有 105 笔多做，0 笔少做。详见[独立求解验证](planner-v3-independent.zh-CN.md)，其中星门使用本地 1.1.0 导出。
