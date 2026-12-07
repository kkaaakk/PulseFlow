# PulseFlow 指标与异步链路专项复现

在 Windows PowerShell 仓库根目录执行。准备 JDK 17、Maven、Python 3.11、k6 和 Docker Desktop Linux 引擎。Compose 需要支持 `!override` 与 `!reset`。本轮使用 Compose 5.6.1 和 k6 2.2.0。

这套脚本只使用独立 Compose 项目的 `pulseflow_test` 数据库和回环端口 23306、26379、28080、29092。每个实验使用新项目名，有同名容器或卷时脚本报错。每次只运行一个项目。项目退出时停止并移除该项目的容器和网络，保留专用卷供复核。测试的故障注入只对当前项目执行。测试栈的 MySQL、Redis、Kafka 镜像沿用 [现有测试 Compose](../docker-compose.test.yml)。

## 构建

PowerShell 从两个 Git 快照分别构建业务 JAR，并从新版 JAR 的依赖编译测试入口。测试入口由 Boot PropertiesLauncher 从独立挂载目录加载。压测 HTTP 使用原始 Spring Boot JAR 的主入口。

```powershell
git fetch --no-tags origin main
$root = Join-Path $PWD 'testing/reports/metrics-rerun'
.\testing\metrics-benchmark\build.ps1 -Output $root
python -m pip install -r .\testing\metrics-benchmark\requirements.txt --target "$root/pydeps"
$env:PYTHONPATH = "$root/pydeps"
$new = "$root/76a0487/source/pulseflow/pulseflow-boot/target/pulseflow-boot-1.0.0-SNAPSHOT.jar"
$old = "$root/b82cc17/source/pulseflow/pulseflow-boot/target/pulseflow-boot-1.0.0-SNAPSHOT.jar"
$driver = '.\testing\metrics-benchmark\suite.py'
$common = @('--harness', "$root/harness")
```

运行前在本机准备 Compose 所需镜像。默认 Java 运行镜像为 `eclipse-temurin:17-jre-jammy`。如需使用同一台机器上的本轮镜像，在 `$common` 追加 `@('--image', 'pulseflow-test-java:latest')`，并对照报告中记录的镜像 ID。镜像准备完成后，测试采用 `--pull never`。

## 实验 04 事件接入、消费与对账

```powershell
python -u $driver ingress --project pf-metrics-rerun-new --commit 76a0487 --jar $new --out "$root/new" @common
python -u $driver ingress --project pf-metrics-rerun-old --commit b82cc17 --jar $old --out "$root/old" @common
```

每个版本新建空卷，从 5 VUs 预热开始。正式组为 20、50、100、200 VUs，每组三轮，每个 VU 160 次单事件请求，请求完成后休眠 50 ms。沿用 [事件生成器和 HTTP/业务成功判定](../performance/event.js)，每个 VU 有独立固定种子。两版本的相同档位和轮次使用同一组事件 ID、用户、类型、目标与属性。事件时间随开压重置，避免超过服务允许的时钟偏差。对账输出包含剔除时间后的数据指纹。

每轮从零 Lag 开始，停压后每约 1.5 秒观测消费位点和落库数量，默认最多等 240 秒再判定本轮是否排空。脚本记录独立的 k6、Kafka 和 MySQL 采样时间。每轮对比全部用户、有效小时和事件类型的计数、时长、金额。重复事件与非法请求在正式压测之后单独验证。

## 实验 01 和 02 聚合与缓存

```powershell
python -u $driver metrics --project pf-metrics-rerun-agg --commit 76a0487 --jar $new --out "$root/metrics" @common
```

固定业务日期后，在 MySQL 中依次生成 1,000 / 10,000 / 50,000 个账号和对应的 10 万 / 100 万 / 500 万条事实，再从同一份事实生成小时桶。已有账号与事实随规模复用。每组 20 个账号中 1 个没有行为，另 1 个有 200 条，其余账号各 100 条。事件覆盖 34 个自然日，采用分时段重复行为并包含支付重报、窗口外首支付和没有稳定订单 ID 的支付。各规模的 A/B 使用同一份数据和一页 500 人的计算参数。合成回放面向指标计算。事件接入吞吐由单独的 k6 实验测量。 [数据生成器](seed.py)

A/B 先分别预热首个 500 人页，再交替先后顺序各执行三次。A 使用原始事件算活跃天数和金额，B 使用已结束日的日桶与当日小时桶。两组均以原始支付事实确定订单首次出现日期并按订单去重。无指标的账号补齐三个显式零。金额沿用当前 `spend_30d` 按支付事件求和的定义。Job 三次计时从调用到返回，包含该 Job 的完整落库及适用的 Redis 同步。

在 10,000 人样本上执行四种读取路径。每个批量单元按组采样 100 次，人工缺失 Key 在计时前准备。半命中把缺失账户均匀分布到各个 500 人页。完整圈选走 `SqlAudiencePreviewService.previewUserIds` 和实际规则判定、支付复查，候选查询和分页一起计时。B 与 D 各重复 20 次，D 从主动刷新开始，在自然重复轮次之间不人工清 Key。半命中和全未命中的整轮圈选各额外执行三次。读取路径使用真实 MySQL 和 Redisson。测试在读方法外记录调用量，并以实际回源人数计算有效缓存命中。

## 实验 03 一致性与恢复

```powershell
python -u $driver reliability --project pf-metrics-rerun-rel --commit 76a0487 --jar $new --out "$root/reliability" @common
.\testing\metrics-benchmark\verify-marketing.ps1 -Snapshot "$root/76a0487/source/pulseflow" -Log "$root/marketing-it.log"
```

Java 测试入口输出逐场景 JSONL。MySQL 提交失败通过在真实事务 upsert 后断开本事务的 MySQL 连接触发。Redis 故障由 Compose 停启该项目的 Redis 容器触发。并发回填通过测试闩锁停在旧快照读出之后，再执行真实窗口刷新并放行旧读取。预先构造快过期时间和自然日边界，避免修改系统时钟。补充营销集成测试使用仓库已有 Testcontainers 测试。

## 汇总

```powershell
python .\testing\metrics-benchmark\summarize.py --new "$root/new" --old "$root/old" `
  --metrics "$root/metrics" --reliability "$root/reliability" --out "$root/summary"
```

原始 k6 汇总、采样序列、场景 SQL digest 及三项统计对账位于各输出目录。汇总脚本读取这些文件生成 `results.json` 和 `ingress-per-run.csv`。跨轮性能对比使用所有完整轮次的中位数，降幅按 `(基线 − 对照) / 基线` 计算。缓存延迟 P95、P99 采用最近秩，P50 为样本中位数。
