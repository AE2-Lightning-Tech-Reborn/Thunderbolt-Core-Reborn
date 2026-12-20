# V3 独立准入、整单计价与精确回放

2026-12-19 至 20 日在 `experiment/planner-v3-acceptance` 上对照 `cb32022`。旧、新 V3 的生产源码指纹前缀分别为 `4b74b95a8e4a` 和 `3ca19f23a1d6`。默认引擎为 V2，两版 V3 均用 `-Dthunderbolt.experimentalPlannerV3=true` 启用，包括大数入口。

## 准入与成本决策

- 旧 V3 构造请求时为兼容恢复补建主输入索引。默认预算工业 S2 的独立 JFR 记录中，131 个执行采样有 85 个经过请求构造器，该栈的分配采样权重约 385 MiB。入口扫描已经知道可达配方是否含状态输入，现在将这个结果随拓扑复用。拒绝整图扫描、库存直取和单路线 DAG 可以直接处理，后续算法按需取索引。游戏端只取计划时省去诊断汇总。
- 五套真实语料 240 单的八组件独立探针中，整单计价拿到 107 个可执行方案，其中 37 个只有该组件解出，104 个成本最低或并列最低。固定分配解出 52 单，在计价失败后还能补 2 单。保留固定分配，删除 `V3CompatibilityRouteRecovery`、独立预留的 4,096 工作量和区域内调用 V2 整单及嵌套优化的两个实验分支。原先走兼容恢复的星门 `random20/4670/1` 现在由 V3 求解，成本由 179 降到 154。
- 大型联合产物图先检查装配供给，再尝试主产物计价和联合路线。直接去掉第二次切环会使放宽档工业 S1 的 4 单成本上升。现在有解且余量够六次线性扫描时再比较可生产顺序，仍缺方案时按剩余预算尝试。中型图的单目标路线成功计价后，以及联合路线已得到可行方案后，局部成本探测最多 4 次。保留多路线目标的批次组合搜索。
- 稀疏替代图的预览会影响补料后的价格排序。仅在原图已有不可行证明时，按缺料清单把对应叶子视为有货，再用原库存回放一次。仅接受缺料键严格减少且加权成本不升的建议。稀疏图 65 件订单从 13 种降到 12 种，成本从 95,738 降到 95,723，补料总件数由 98,305 增至 98,319。这里优先减少补料种类。
- 工业 S3 超长整数订单的主闭包包含大量替代路线。只提前模板搜索时，1 秒的可选阶段会在物料回放或整单重计数期间中止，随后又触发全图诊断。现在用这段时间筛选单位模板，按整单需求重算批次，最后用原始样板和精确库存做可执行前缀认证。认证沿用调用方截止时间和剩余工作量，模板上限仍为 262,144。只有无中间批次浪费时才可尝试重复模板，候选失败后继续精确诊断。

## 全量正确性与成本

每档每版 630 笔普通订单和 6 笔大数订单各运行一次。默认档显式覆盖图与搜索预算为 65,536 / 262,144，放宽档为 2,000,000 / 2,000,000，两档均覆盖 S4 的脚本预设。表内成本为共同可解的普通订单，按新 V3 的 `cost_max` 降低、持平、升高计数。

| 档位 | V2 解出 | 旧 V3 解出 | 新 V3 解出 | 对 V2 成本 ↓ / = / ↑ | 对旧 V3 成本 ↓ / = / ↑ |
|---|---:|---:|---:|---:|---:|
| 默认 | 203 | 416 | 416 | 49 / 154 / 0 | 16 / 400 / 0 |
| 放宽 | 293 | 416 | 416 | 124 / 169 / 0 | 36 / 376 / 4 |

两档各解出 278/278 笔带可行见证的订单。112 笔外部证实不可行的订单和 102 笔可行性未知的订单均返回缺料。原图证明分别覆盖其中的 38 和 80 笔，其余 96 笔标记为未决。12 笔有精确最优值的可行 `batch-frontier` 订单差距均为 0。

五包按 vanilla / small / NAST / ATM / 星门归途 1.1.1 顺序分别解出 20 / 2 / 48 / 48 / 20 单。默认、放宽两档相对 V2 分别有 23/90、53/138 笔共同可解订单降本，其余持平。两档均有 7 笔星门订单优于旧 V3，20 单成本合计从 10,446,386 降至 7,404,602，与 V2 相同。

默认档比旧 V3 多 14 笔原图证明，均来自工业 S1。该组搜索工作量中位数从 257,566 降至 138,025，耗尽预算的订单从 14 笔降至 6 笔。该组 64 单分配合计从 2,425 增至 3,150 MiB。S2 / S3 / S4 各组分别从 541 / 1,335 / 2,009 降至 246 / 397 / 480 MiB。这组单次并行数据用于定位工作量，计时门禁见下表。

放宽档对旧 V3 涨价的订单为工业 S3 `cold-start` 的 `25963/1`、`25965/1` 和 `25967/4096`，以及 S4 `warehouse/38928/4096`。四单可达工作量均超过 35 万，已越过本轮收紧局部探测的 65,536 上限。两版的原始记录显示可选阶段的候选和完成探测数不同。单次并行结果计入涨价，终版四单的独立串行复核待完成。

两档各有 5 笔大数可执行、1 笔缺料列出 8 种原料，工业 S3 的 `exact-frontier` 用到 429 种超过 `long` 范围的库存计数。V2 默认档该单为 `unverified`，放宽档可执行。新 V3 两档各有 421/421 笔可行方案通过独立物理回放，超时、异常、假阳性、无效计划和回放失败均为 0。

## 独立校验

- 常规构建与自适应调度各通过 2,149 项，跳过 5 项可选模组集成测试。强制启用 V3 的大数与准入测试另通过 17 项。Python 9 个脚本共 78 项、`TestAwrBench` 和 `smoke` 15+1 均通过。
- 封锁 V2 的 8 个普通整单入口后，两档各返回 416 笔可行和 214 笔缺料。补料按直接物料、首个标签成员、末个标签成员检查，默认档 182 + 32 + 32，放宽档 175 + 39 + 39。原向量回放和新会话复算均成功。
- `ExecutionOracle` 的 1,284 项包括 418 项可执行、239 项未知、627 项证明未被反例推翻。`TagOracle` 的 1,792 项包括 883 项可执行、763 项证明确认、146 项已知无解但求解器未决。两组均未检出漏解或错误证明。
- `JointComponentOracle` 15,600 项成本与独立最优值一致。`AssemblyQuantityOracle` 400 项中，逐位数量探测漏掉的 3 项均由最终选择补回。`QuantityOracle` 的 5,312 项均达到 Z3 上界，71,448 次探测、39,515 次回放，漏解、复算丢失、回退和未核实证明均为 0。`LargeOrderOracle` 的 7,168 个会话、11,464 次探测和 2,282 次补料均无漏解。

## 串行性能

在 i7-13650HX 上固定亲和性掩码 `0x4`，关闭 JFR，按 V2、旧 V3、新 V3、新 V3、旧 V3、V2 嵌套执行两组 A/B/B/A。离线按数据集隔离 JVM，每侧 2 个 JVM，每个 1 次预热、3 次正式测量。微测每侧 2 个 JVM，每个 15 批。先按场景合并原始样本取中位数，再按层求和。离线计时用脚本预设的放宽预算，S4 图上限为 8,000,000。

单项耗时误差带为 3% 或 0.25 / 0.50 ms，分配为 2% 或 16 KiB，微测耗时为 3% 或 100 / 200 ns，分配为 2% 或 256 B。P2 单项为 8% 或 1 ms、5% 或 32 KiB。汇总耗时与分配上限按 P0、P1、P2 分别为 0% / 0%、2% / 1.5%、5% / 3%。行为、成本、预算截止或状态变化的订单按仓库规则单独复核，跨引擎大数单只参加正确性门禁。表内依次给出可比项数、耗时与分配变化、分层判定。

| 终版套件 | 新 V3 对 V2 | 新 V3 对旧 V3 |
|---|---|---|
| player P0 | 11 · -75.88% / -82.06% · FAIL | 24 · -5.17% / -0.06% · FAIL |
| player P1 | 6 · -81.15% / -66.92% · FAIL | 11 · +66.80% / -0.93% · FAIL |
| optimization P0 | 7 · -88.19% / -86.77% · PASS | 14 · +6.02% / -0.02% · FAIL |
| optimization P1 | 2 · -89.31% / -73.36% · REVIEW | 7 · -3.32% / +0.21% · FAIL |
| optimization P2 | 3 · -98.35% / -98.45% · REVIEW | 5 · -3.55% / -2.08% · PASS |

终版 `player` 的两项对 V2 超线分别是 `mid-partial/1502/257` 增加 1.345 ms 和 vanilla `none/97/1` 增加 1.274 ms。前者新 V3 的六次样本在 0.136–3.199 ms 之间。对旧 V3，星门 `none/4670/1` 缺料预览增加 1,109 ms，占 P1 耗时增量的大部分。全体普通 P0 含方案变化时，V2、旧 V3、新 V3 分别为 6,148 / 2,655 / 1,568 ms，436.02 / 94.24 / 75.12 MiB。

终版 `optimization` 对旧 V3 的 P0 耗时增加 6.02%，其中 ATM `random20/4520/100000` 增加 56.12 ms。P1 的工业 S3 `frontier/25965/4096` 耗时增加 339.85 ms，分配增加 2,566 KiB。`player` 与 `optimization` 的 V2 基线各有一次 small `none/376/1` 抛出 `OptionalWorkLimit`，运行器以非零状态结束并保留了完整样本。该行按异常进入复核。

工业 S3 大数单在 `optimization` 的 6 次正式测量中，三版均有 2 次达到 10 秒截止，另 4 次通过回放。包含超时样本的耗时中位数为 V2 8,590 ms、旧 V3 2,007 ms、新 V3 1,484 ms。成功样本的分配中位数分别为 975.83、284.11、83.73 MiB。两次预热均由新 V3 解出，旧 V3 和 V2 两次均超时。

### 中间版本的筛查结果

以下数据来自本轮中间版本 `0f0cdc5dad91`，终版 `extended` 和 `micro` 整套复测在收尾时尚未执行。

| 套件 | 对 V2 耗时 / 分配 | 对旧 V3 耗时 / 分配 | 两组判定 |
|---|---:|---:|---|
| extended 86+6 P0 | −84.87% / −63.70% | −1.72% / −0.04% | FAIL |
| extended P1 | −23.74% / −39.17% | −7.43% / −5.65% | FAIL |
| extended P2 | −94.65% / −97.16% | +15.35% / −0.92% | FAIL |
| micro 69 项 P0 | −20.99% / −14.62% | −1.32% / −0.02% | FAIL |
| micro 5 项 P1 | −52.90% / −28.89% | +0.26% / 0.00% | PASS |

该版的星门 `leaves/5642` 两种数量在 32 次局部探测后成本均未再下降，分配比 V2 高 127.83% 和 117.38%。试验版收敛至 4 次后，两单保持 21 和 220,576 的成本，终版两档全量结果一致。核心耐久容器场景的分配比 V2 多 2,592 B。独立对照扫描标志复用与按需汇总诊断后，30 批中位数从 13,603 ns、47,960 B 降至 12,823 ns、46,296 B，游戏端容器循环从 19,261 ns、67,860 B 降至 18,581 ns、66,260 B。此处为两项候选对照。

普通 DAG 的 30 次补测中，`mid-partial/1502/257` 在 V2 与中间版本上分别为 0.126 和 0.133 ms，差距落在绝对误差带内，停止追加专用路径。P2 保留原预算和回放约束。下一步优先核查工业 S3 首轮截止、星门缺料预览的尾延迟，再在整合包实机核对连续数量探测和原生槽位提取。

## 复现

用 PowerShell 7、Temurin 21.0.11、Python 3 和 Z3 4.15.4。在仓库根目录按[冻结套件](planner-complex-workloads.zh-CN.md)准备数据。旧版只取生产源码、构建元数据和脚本，两版共用修正后的核心微测夹具。普通 AWR 请求由 `--planner` 选择引擎，核心和游戏端微测均打印实际引擎。

```powershell
$env:JAVA_HOME = 'C:/JAVA/jdk-21'
$env:PATH = "$env:JAVA_HOME/bin;$env:PATH"
$env:PYTHONUTF8 = '1'
$env:PYTHONDONTWRITEBYTECODE = '1'
$env:JAVA_TOOL_OPTIONS = $null
$run = "build/admission-$(Get-Date -Format yyyyMMdd-HHmmss)"
New-Item -Type Directory -Path "$run/old","$run/oracle" | Out-Null
$cache = [IO.Path]::GetFullPath('build/planner-stress-cache')
$bench = @('--suite','build/planner-player-scenarios','build/planner-stress-suite',
    'build/planner-modpack-universal','build/planner-modpack-s4-inputs',
    '--awrlib','build/planner-stress-reader/awrlib.py','--corpus-dir','recipes',
    '--baseline-plans','build/planner-stress-baseline-plans','--cache-dir',$cache,
    '--java-home',$env:JAVA_HOME)
$limits = @('--jvm-arg=-Dthunderbolt.maxReachablePlanningWork=65536',
            '--jvm-arg=-Dthunderbolt.maxCraftSearchWork=262144')
$expanded = @('--jvm-arg=-Dthunderbolt.maxReachablePlanningWork=2000000',
              '--jvm-arg=-Dthunderbolt.maxCraftSearchWork=2000000')
$flag = '-Dthunderbolt.experimentalPlannerV3=true'
./gradlew.bat --no-daemon build --max-workers=2
./gradlew.bat --no-daemon -I scripts/planner-v3/adaptive-tests.init.gradle test --max-workers=2
foreach ($test in Get-ChildItem 'scripts/planner-stress/test_*.py','scripts/awr-benchmark/test_adapter.py',
    'scripts/planner-v3/test_solver_tools.py','scripts/planner-v3/wormgate/test_model.py') {
    $options = @()
    if (Select-String -LiteralPath $test.FullName -SimpleMatch 'add_argument("--awrlib' -Quiet) {
        $options = @('--awrlib','build/planner-stress-reader/awrlib.py')
    }
    python $test.FullName @options
}
$env:JAVA_TOOL_OPTIONS = $flag
./gradlew.bat --no-daemon test --tests '*V3Big*' --tests '*V3AdmissionTest' --rerun-tasks --max-workers=2
python scripts/planner-stress/run.py @bench --planner v3 --profile smoke --single-jvm --output "$run/smoke"
# 先由当前仓库填充依赖缓存，再从旧版目录调用同一运行器。
git archive --format=zip --output="$run/base.zip" cb32022 src/main/java scripts build.gradle gradle.properties settings.gradle
Expand-Archive "$run/base.zip" "$run/old"
Copy-Item scripts/awr-benchmark/CommonOrdersBench.java "$run/old/scripts/awr-benchmark/CommonOrdersBench.java" -Force
function Measure-Orders($group, $label, $options) {
    $runner = 'scripts/planner-stress'
    $planner = 'v3'
    $env:JAVA_TOOL_OPTIONS = $flag
    if ($label.StartsWith('c') -or ($group.StartsWith('full-') -and $label -eq 'a')) {
        $runner = "$run/old/$runner"
    }
    if ($label.StartsWith('a')) {
        $planner = 'v2'
        $env:JAVA_TOOL_OPTIONS = $null
    }
    $dest = "$run/$group-$label"
    if ($group -eq 'micro') {
        python "$runner/run_micro.py" --suite all --runs 1 --cache-dir $cache --java-home $env:JAVA_HOME --output $dest
    } else {
        python "$runner/run.py" @bench @options --planner $planner --output $dest
    }
}
foreach ($side in 'a','c','b') {
    $jobs = if ($side -eq 'b') { '3' } else { '4' }
    Measure-Orders full-default $side (@('--profile','full','--jobs',$jobs) + $limits)
    $jobs = if ($side -eq 'c') { '3' } else { '4' }
    Measure-Orders full-expanded $side (@('--profile','full','--jobs',$jobs) + $expanded)
}
$env:JAVA_TOOL_OPTIONS = $flag
$cp = (Get-Content "$run/full-default-b/classpath.txt" -Raw).Trim()
$src = 'scripts/planner-v3'
$pkg = 'com.moakiee.thunderbolt.core.crafting.planner'
$checks = 'ExecutionOracle','TagOracle','JointComponentOracle','AssemblyQuantityOracle','LargeOrderOracle'
$files = ($checks + @('QuantityOracle','ReplenishmentProbe','ComponentProbe')) | ForEach-Object { "$src/$_.java" }
javac --release 21 -proc:none -cp $cp -d "$run/oracle" @files scripts/awr-benchmark/TestAwrBench.java
$jvm = @('-Xmx2g','-Xss16m','-XX:ActiveProcessorCount=2','-cp',"$run/oracle;$cp")
$strict = @('-Dcomponent.engine=v3','-Dcomponent.strict=true','-Dassembly.strict=true','-Doracle.failOnMiss=true')
foreach ($check in @('TestAwrBench') + $checks) {
    java @jvm @strict "$pkg.$check"
}
foreach ($mode in 'default','expanded') {
    $dir = "$run/full-$mode-b"
    python "$src/verify_independence.py" $dir
    $groups = Get-ChildItem "$dir/*/config.json" | Group-Object {
        (Get-Content $_.FullName -Raw | ConvertFrom-Json).jvm_arguments -join ' '
    }
    foreach ($group in $groups) {
        $flags = $group.Name.Split(' ')
        $cfg = $group.Group.FullName
        java @flags -cp "$run/oracle;$cp" "$pkg.ReplenishmentProbe" @cfg >> "$dir/supply.csv"
    }
}
$packs = Get-ChildItem "$run/full-default-c/recipes-*/config.json" | ForEach-Object FullName
$oldCP = (Get-Content "$run/full-default-c/classpath.txt" -Raw).Trim()
java -Xmx5g -Xss16m '-Dbench.budgets=262144' -cp "$run/oracle;$oldCP" "$pkg.ComponentProbe" @packs > "$run/screen.csv"
python "$src/screen.py" "$run/screen.csv"
$s2 = Get-Content "$run/full-default-c/industrial-pack-s2-seed20261108/config.json" -Raw | ConvertFrom-Json
$s2.request_workers = 1
$s2.output_path = [IO.Path]::GetFullPath("$run/s2.jsonl")
$s2 | ConvertTo-Json -Depth 64 | Set-Content "$run/s2.json"
$flags = $s2.jvm_arguments
java @flags "-XX:StartFlightRecording=filename=$run/s2.jfr,settings=profile" -cp $oldCP "$pkg.AwrBench" "$run/s2.json"
jfr print --json --stack-depth 64 --events jdk.ExecutionSample,jdk.ObjectAllocationSample "$run/s2.jfr" > "$run/s2.json.trace"
$env:JAVA_TOOL_OPTIONS = $null
(Get-Process -Id $PID).ProcessorAffinity = 0x4
# 终版实际运行至 optimization。其余组为继续验收的命令。
foreach ($group in 'player','optimization','extended','default','micro') {
    $order = 'a1','c1','b1','b2','c2','a2'
    $options = @('--profile',$group,'--jobs','1','--warmup','1','--repeats','3')
    if ($group -eq 'default') {
        $order = 'c1','b1','b2','c2'
        $options[1] = 'extended'
        $options += $limits + @('--dataset','industrial-pack-s3-seed20261108','--dataset','industrial-pack-s4-seed20261108')
    }
    foreach ($label in $order) { Measure-Orders $group $label $options }
}
```

数量验证使用[独立数量校验命令](../scripts/planner-v3/quantity-oracle.md)，在 `report` 末尾加 `--strict`。以下代码合并两次 JVM 的原始样本，调用仓库门禁。比较前仅去掉 Java 版本串中的开关提示行，检查配置和输入指纹一致。

```powershell
$env:JAVA_TOOL_OPTIONS = $null
$env:PYTHONPATH = 'scripts/planner-stress'
@'
from collections import Counter, defaultdict
from pathlib import Path
import json, statistics, sys
import run, run_micro

root = Path(sys.argv[1])

def pool(group, side):
    dirs = [root / f'{group}-{side}{i}' for i in (1, 2)]
    rows = [json.loads(line) for d in dirs for f in d.glob('*.jsonl')
            for line in f.read_text().splitlines() if line.startswith('{')]
    name = 'micro-summary.json' if group == 'micro' else 'summary.json'
    first, second = [json.loads((d / name).read_text()) for d in dirs]
    assert first['configuration'] == second['configuration']
    cfg = first['configuration']
    banner = 'Picked up JAVA_TOOL_OPTIONS: -Dthunderbolt.experimentalPlannerV3=true' + chr(10)
    cfg['java_version'] = cfg['java_version'].removeprefix(banner)
    if group == 'micro':
        summary = run_micro.summarize_micro(rows, cfg)
        assert first['scenarios'].keys() == second['scenarios'].keys() == summary['scenarios'].keys()
        assert all(s['samples'] == 30 for s in summary['scenarios'].values())
        return summary
    assert first['inputs'] == second['inputs'] and first['planner'] == second['planner']
    assert cfg['warmup'] == 1 and cfg['repeats'] == 3 and cfg.get('jobs', 1) == 1 and not cfg.get('single_jvm')
    queries = defaultdict(list)
    for r in rows:
        if r['type'] == 'query':
            key = '/'.join(str(r[k]) for k in ('dataset', 'stock', 'target', 'amount'))
            queries[key].append(r)
    for kind in ('queries', 'big_queries'):
        assert first[kind].keys() == second[kind].keys()
        for key, entry in first[kind].items():
            other = second[kind][key]
            assert len(queries[key]) == 6
            entry['samples'] = 6
            entry['classification'] = dict(Counter(entry['classification']) + Counter(other['classification']))
            if kind == 'queries':
                entry['budget_exhausted'] += other['budget_exhausted']
                entry['behavior_sha256'] += other['behavior_sha256']
            for agg in (min, max):
                field = 'cost_' + agg.__name__
                entry[field] = agg((int(v[field]) for v in (entry, other) if v[field] is not None), default=None)
            entry['metrics'] = {m: {'median': statistics.median(r[m] for r in queries[key] if m in r)}
                                for m in ('plan_ms', 'allocated_bytes') if any(m in r for r in queries[key])}
    return first

for group in sys.argv[2:]:
    current = pool(group, 'b')
    for side in ('c',) if group == 'default' else ('a', 'c'):
        baseline = pool(group, side)
        if group == 'micro':
            assert baseline['configuration'] == current['configuration']
            gate = run_micro.compare_micro(baseline, current)
        else:
            gate = run.evaluate_acceptance(run.compare(baseline, current))
        print(group, side, gate['verdict'], gate['tiers'], gate['hard_failures'])
'@ | python - $run player optimization extended default micro
```
