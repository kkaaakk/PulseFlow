# 营销配置缓存实验

需要 Java 17、Maven、Python 3.11、JMeter 5.6.3 和支持 `!reset`、`!override` 的 Docker Compose。本地镜像使用 `mysql:8.0`、`redis:7.2-alpine`、`apache/kafka:3.7.0` 和 Java 17 运行镜像。可通过 `--image` 指定实验环境已有的 Java 镜像。

## Phase 02.5 最终方案复测

从当前仓库根目录串行执行。`build.ps1` 构建生产 JAR，并用相同依赖编译单独挂载的 Java 测量入口。JMeter JMX、事件生成器、Kafka 与 MySQL 对账复用历史实验的实现。

```powershell
$root = 'testing/reports/campaign-phase-025-rerun'
.\testing\campaign-cache-benchmark\build.ps1 -Output "$root/build"
python -m pip install -r testing/campaign-cache-benchmark/requirements.txt --target "$root/pydeps"
$env:PYTHONPATH = (Resolve-Path "$root/pydeps").Path
$driver = 'testing/campaign-cache-benchmark/retest.py'
$common = @('--build', "$root/build", '--image', 'eclipse-temurin:17-jre-jammy')
python -u $driver java --project pf-phase25-rerun-java --out "$root/java" @common
python -u $driver jmeter --project pf-phase25-rerun-jmeter --out "$root/jmeter" --jmeter-home 'C:/develop/apache-jmeter-5.6.3' @common
```

Java 用 10 个有效活动、每活动 3 条规则、16 线程，测量 5 轮 3 秒热态、3 轮并发首读及 3 轮 66 秒的 5 秒 TTL 持续读。JMeter 正式轮次在 100、200 线程下各执行 3 轮，保持 1,600 条事件、1 秒 Ramp-up 和 50 ms 请求间隔。每轮保留 `rounds.jsonl` 与原始采样。JMeter 还保留 JTL、HTML、broker 记录和业务验收结果。 [JMeter 参数与指标边界](../jmeter/README.md)

每次运行使用新目录和独立 Compose 项目，固定回环端口。编排核对 MySQL 与 Redis 服务身份，运行结束后移除本轮创建的项目资源，原始文件保存在 `--out`。

## Phase 02.4 五组历史对照

历史实验报告、完整矩阵、代表性原始数据及执行脚本固定在 `9e8cd68ebcc19b5e51c34f4a72298cae07784cda`。正式采集时的实验套件提交为 `05e51a10484fd4da18a9042a61cd44d1533fd71e`。 [历史实验与可执行命令](https://github.com/kkaaakk/PulseFlow/tree/9e8cd68ebcc19b5e51c34f4a72298cae07784cda/testing/campaign-cache-benchmark) · [历史报告与数据](../../docs/validation/campaign-config-cache-benchmark-phase-02.md)

可用 Git 归档导出固定版本的业务源码与历史套件，继续用同一分支和工作区。历史编排的 `git_head` 字段读取承载目录的 Git HEAD，导出的业务源码版本以 `source-commit.txt` 为准。

```powershell
$historical = '9e8cd68ebcc19b5e51c34f4a72298cae07784cda'
$historyRoot = Join-Path $PWD 'testing/reports/campaign-phase-024-reproduction'
New-Item -ItemType Directory -Path $historyRoot | Out-Null
git archive --format=zip "--output=$historyRoot/source.zip" $historical pulseflow testing
Expand-Archive -LiteralPath "$historyRoot/source.zip" -DestinationPath "$historyRoot/source"
$historical | Set-Content -LiteralPath "$historyRoot/source-commit.txt" -Encoding ascii
Push-Location "$historyRoot/source"
try {
    .\testing\campaign-cache-benchmark\build.ps1 -Output "$historyRoot/build"
    python -m pip install -r testing/campaign-cache-benchmark/requirements.txt --target "$historyRoot/pydeps"
    $env:PYTHONPATH = "$historyRoot/pydeps"
    $driver = 'testing/campaign-cache-benchmark/suite.py'
    $common = @('--build', "$historyRoot/build", '--image', 'eclipse-temurin:17-jre-jammy')
    python -u $driver java --project pf-phase24-history-hot --out "$historyRoot/java-hot" --profiles hot --hot-seconds 3 @common
    python -u $driver java --project pf-phase24-history-ttl --out "$historyRoot/java-ttl" --profiles equal candidate @common
    python -u $driver jmeter --project pf-phase24-history-jmeter --out "$historyRoot/jmeter" --jmeter-home 'C:/develop/apache-jmeter-5.6.3' @common
    python -u $driver multi --project pf-phase24-history-multi --out "$historyRoot/multi" --repeats 2 @common
    python testing/campaign-cache-benchmark/summarize.py --java "$historyRoot/java-hot" "$historyRoot/java-ttl" `
      --jmeter "$historyRoot/jmeter" --multi "$historyRoot/multi" --out "$historyRoot/summary"
} finally {
    Pop-Location
}
```
