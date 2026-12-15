# Phase 02.4 营销配置性能实验

从仓库根目录运行。需要 Java 17、Maven、Python 3.11、JMeter 5.6.3 和 Docker Compose。Compose 需支持 `!reset` 和 `!override`。实验使用本地镜像。首次复现时可先拉取 `mysql:8.0`、`redis:7.2-alpine`、`apache/kafka:3.7.0` 和 `eclipse-temurin:17-jre-jammy`，或通过 `--image` 使用本地已有的 Java 17 运行镜像。

```powershell
$out = 'testing/reports/campaign-phase-024-rerun'
$tools = 'testing/reports/campaign-phase-024-tools'
.\testing\campaign-cache-benchmark\build.ps1 -Output "$tools/build"
python -m pip install -r testing/campaign-cache-benchmark/requirements.txt --target "$tools/pydeps"
$env:PYTHONPATH = (Resolve-Path "$tools/pydeps").Path
$driver = 'testing/campaign-cache-benchmark/suite.py'
$common = @('--build', "$tools/build", '--image', 'eclipse-temurin:17-jre-jammy')
python -u $driver java --project pf-phase24-rerun-java --out "$out/java" @common
python -u $driver jmeter --project pf-phase24-rerun-jmeter --out "$out/jmeter" --jmeter-home 'C:/develop/apache-jmeter-5.6.3' @common
python -u $driver multi --project pf-phase24-rerun-multi --out "$out/multi" @common
```

各阶段串行执行。脚本使用回环端口 `24306`、`26479`、`29192`、`28480` 和 `28481`，检查 MySQL 和 Redis 服务身份。每次使用新目录及新 Compose 项目。切换模式前移除上一组应用，为下一组重建独立的 Redis 进程与 tmpfs。阶段结束后，脚本移除当次项目自建的容器、网络和卷。逐轮结果、执行日志、采样与报告保留在 `--out`。

`build.ps1` 编译生产 JAR，再使用该 JAR 的真实依赖编译独立的 Java 实验入口。实验路由和 Kafka 监听测量仅存在于测试类目录，由实验 Compose 挂载并加载。

## Java 与双实例

```powershell
python -u $driver java --smoke --project pf-phase24-smoke --out "$out/smoke" --modes ORIGINAL MULTI_LEVEL --threads 4 @common
python -u $driver java --project pf-phase24-hot --out "$out/hot" --profiles hot --hot-seconds 30 @common
python -u $driver java --project pf-phase24-ttl --out "$out/ttl" --profiles equal candidate @common
```

Java 读取端通过 `CampaignConfigService` 取得活动和规则，`ORIGINAL` 使用与决策相同的默认事务模板，在读规则之前检查活动窗口。`ADD_CART` 读取 EVENT 与 DELAYED。`signatures.jsonl` 记载对真实配置的规模、规则顺序和跨模式内容校验。规模夹具含 3、10、50 个候选活动。混合窗口夹具含未开始、已结束及无规则活动。每次加载后在计时前做等价性校验。`--hot-seconds` 控制理想热态每轮长度，默认 5 秒。正式运行预热 JVM 12 秒。热态每轮重新预热 Key，TTL 为 180 秒。冷态分别有 1 和 16 个线程同时首读。周期性过期使用统一的 5 秒 TTL 或 L1 5 秒、Redis 30 秒的候选参数，测量窗口为 16 或 66 秒。

双实例的两个真实 JVM 分享中间件。每实例默认 8 线程，同时开始读取。合并真实延迟直方图计算总体百分位。`process-restart` 记录真实 JVM 进程标识变化、启动时间、各时点 Redis 剩余 TTL 和首次加载。`writer-invalidation` 通过 `CampaignConfigWriter` 提交规则变更，再观察实际的 Redis Key、Pub/Sub 和两实例第一次读到新规则的时间。

`rounds.jsonl` 的 Java 延迟采用 `System.nanoTime()`，成功和失败分别保留三位有效数字的 HdrHistogram。冷读按每线程一次记录。`latency_windows` 在持续至少 12 秒的轮次给出每秒 P99 上界，使用每个二倍区间 16 个桶。TPS 为成功操作数除以最早开始到最后完成的测量时间。`samples` 约每秒采集 MySQL 配置计数、JVM、GC 和连接池。`cache` 记录 Micrometer 的 Mapper 调用、L1 命中、Redis 读取结果、Redis 命令计数差值中的配置回填 `SET`、`SETEX`、`PSETEX`。连接池峰值为采样观察值。`hikaricp.connections.acquire` 的计时包括每次申请连接的耗时。

## 汇总

```powershell
python testing/campaign-cache-benchmark/summarize.py --java "$out/java" `
  --jmeter "$out/jmeter" --multi "$out/multi" --out "$out/summary"
```

也可给 `--java` 传入多个包含不同 TTL 组的实验目录。脚本输出逐轮 CSV、按相同条件计算的中位数和范围、百分比收益、分组表、代表性原始数据和带 SHA-256 的本地文件索引。原目录保留全部 JTL、HTML 报告、业务审计及时间采样。JMeter 详细参数见 [JMeter 复现说明](../jmeter/README.md)。
