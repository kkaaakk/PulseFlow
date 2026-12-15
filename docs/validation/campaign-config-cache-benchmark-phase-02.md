# PulseFlow Phase 02.4 营销决策性能对照实验

## 版本与实验环境

实验在 2026 年 12 月 14 日至 15 日执行，基线为 `codex/phase-02-campaign-cache` 上的 `0e2356e3707f901a3397970e5bd053149d5d7beb`。正式轮次使用实验套件提交 `05e51a10484fd4da18a9042a61cd44d1533fd71e`。各阶段记录了业务源码状态、运行 JAR、Java 实验代码 SHA-256 和 Docker 镜像 ID。 [Draft PR #29](https://github.com/kkaaakk/PulseFlow/pull/29)

| 项目 | 实际配置 |
| --- | --- |
| 主机 | Windows 11 build 26300，AMD Ryzen 7 8845H，8 核 16 线程，15.29 GiB 内存 |
| Docker Desktop | Engine 29.9.2，Compose 5.6.1，WSL2 内核 6.6.87.2，16 个逻辑 CPU，7.40 GiB 内存 |
| Java | 构建和 JMeter 用 Oracle JDK 17.0.2，应用用 Temurin 17.0.20.1，Maven 3.6.1 |
| 应用实例 | 每实例 3 CPU、1,280 MiB，`-Xms256m -Xmx768m -XX:ActiveProcessorCount=3`，时区 `Asia/Shanghai`，应用与框架日志为 WARN |
| MySQL | 8.0.46，3 CPU、1,280 MiB，`REPEATABLE-READ`，`innodb_flush_log_at_trx_commit=1`、`sync_binlog=1` |
| HikariCP | 最大 20，最小空闲 5，连接申请超时 30 秒 |
| Redis / Caffeine | Redis 7.2.16，1 CPU、384 MiB，各模式为独立进程和临时数据目录。Caffeine 容量上限为 100 个配置 Key |
| Kafka | 3.7.0，2 CPU、1,280 MiB，堆 256–512 MiB，单 broker 单副本，原始事件 4 分区 / 4 消费线程，触达 2 分区 / 2 消费线程，按记录同步提交位点 |
| 压测工具 | Apache JMeter 5.6.3 非 GUI，Windows 主机上运行，JVM 堆 256–768 MiB，Python 3.11.9 编排 |

实验栈使用专用 Compose 项目和回环端口。每阶段开始前核对了 MySQL 及 Redis 的服务身份。实验阶段串行执行，编译和 Maven 回归安排在正式计时窗口之外。主机上原已运行的四个小型 MySQL 容器有低水平背景负载，各阶段记录了启动前的 CPU、内存及容器清单。Java 专项和双实例配置读取关闭 Kafka 监听器。JMeter 使用应用的真实监听器、决策及投递入口。

`ORIGINAL` 在同一个事务内先取活动，按有效时间短路后逐活动取规则。其余四组在决策事务前读取配置，使用相同的活动窗口过滤和规则语义。端到端 A/B 包含 LEFT JOIN 和事务边界调整两项收益。当前 `ORIGINAL` 在决策事务返回后投递，Phase 01 历史实现使用事务提交回调投递。 [Phase 02.1～02.3 交付说明](campaign-config-cache-phase-02.md)

## 测量口径

### Java 配置读取

- 使用真实 `CampaignConfigService`。每次计入业务所需的有效 EVENT 活动、规则以及 `ADD_CART` 所需的 DELAYED 活动。缓存命中包含 JSON 编解码路径适用的成本，以及返回对象的防御性拷贝。正式计时前校验活动窗口、规则与顺序、空规则和 DELAYED 结果，生成跨组内容指纹。
- 正式 JVM 预热 12 秒。10 个候选活动测 1、4、16、32 线程，每个热态核心场景 5 轮。16 线程另测 3、50 个候选活动与混合活动窗口。主夹具每种事件的活动数等于场景规模，每个活动有 3 条规则。混合窗口有 6 个有效、2 个未开始、2 个已结束活动，其中一个有效活动的规则列表为空。
- 4 线程的 2 秒冒烟分别完成 893 次 `ORIGINAL` 读取与 993,914 次 `MULTI_LEVEL` 读取。为在本机串行完成全部档位、五次核心重复和长 TTL 轮次，理想热态采用 3 秒一轮，正式热态单轮最少取得 614 个真实成功样本。热态每轮在计时前重建指定 Key，实验 TTL 为 180 秒。冷态在预热过的 JVM 上清理缓存，分别测 `ADD_CART` 单读和 16 线程同时首次读，每线程一次。周期性过期在 16 线程下测试统一 TTL 5 秒（16 秒一轮）和候选 TTL（66 秒一轮），候选参数为 Caffeine 5 秒、Redis 30 秒。
- 延迟用 `System.nanoTime()`，通过三位有效数字的 HdrHistogram 保存成功及失败延迟。TPS 用成功操作数除以公共测量窗口。对相同配置路径，Micrometer 记录实际配置 SELECT 的 Mapper 调用。每次 `ADD_CART` 会读两个配置 Key，所以缓存命中率按缓存访问数计算。Redis 回填按独立配置读环境下的 `SET`、`SETEX`、`PSETEX` 命令差值计数。

### JMeter 营销链路

- 20、50、100、200 线程四档，每档每模式 3 轮。每轮 1,600 个事件，Ramp-up 1 秒，每线程每次取请求前等待 50 ms，使用一个固定种子和相同的逻辑用户。每模式正式轮次前执行 100 条冒烟和 400 条低并发预实验。事件使用独立 ID，比例为 CONTENT_VIEW 62%、ADD_CART 17%、REMOVE_CART 7%、ORDER_PAID 10%、CLICK 4%。CLICK 样本是无历史触达引用的独立行为事件。
- 每轮重建合成用户和必要业务状态，从已预热的 JVM 开始，配置 Key 在每轮施压前清空。使用候选 TTL，统计包含首读和重复读。活动配置固定为 10 个有效 EVENT 候选活动及 1 个 DELAYED 活动。每 4 个用户有 1 个匹配规则，每 10 个用户有 1 个免打扰，单个匹配用户最多产生 1 条即时站内信。每个 ADD_CART 生成 1 条隔日触发的延迟任务安排。任务发送使用真实 `DeliveryConsumer` 及站内信回执，延迟任务验收到已入队及正确的执行时间。
- HTTP QPS 以 JTL 第一个请求开始到最后一个请求结束的窗口计算。真实消费 TPS 以原始事件监听器第一次进入到最后一次正常返回的时间窗口计算，监听器正常返回包含适用的即时任务提交、Kafka 投递和发布回执更新。`pulseflow.campaign.decision` 计入配置读取、匹配、连接申请及事务提交，投递和发布回执有独立验收边界。
- Kafka 最后一次成功写入以 broker 的 `LogAppendTime` 为准，按各分区实际位点范围事后扫描核验。原始消费组排空、触达消费组排空及业务持久化完成均从该时刻起算。采样周期约 250 ms，结果是观察到的完成时间和积压下界。使用 Redis `TIME` 的最小 RTT 样本对齐主机和 broker 时钟。决策百分位取本轮 Micrometer 累计直方图差值中最近秩所在桶的上界，桶间距约 6%。

### 双实例

- REDIS、CAFFEINE、MULTI_LEVEL 分别跑统一 TTL 和候选 TTL。两个独立的 Java 进程共享同一 MySQL 和 Redis，各实例 8 个读取线程。总 TPS 以两实例公共测量窗口为分母，P95 来自合并后的延迟直方图。
- 稳态轮持续 16 秒或 35 秒。并发冷读同时向两实例各发出 8 次 `ADD_CART` 读取。单实例重启测真实启动和首次读取，分别记录启动前、首次读取前后的 Redis PTTL，并另测重启后已加载同 Key 的 16 次读取。规则失效使用实际 `CampaignConfigWriter.setRuleEnabled`，核验 Redis 删除、订阅数、消息和两实例可见性。读取探针记录实际尝试的延迟及写入返回后首次观察到新规则的时间。

## Java 配置读取结果

共完成 220 轮。正式热态 145 轮、冷态 50 轮、周期性过期 25 轮，所有配置指纹及读取失败计数均自检通过。

在 10 个有效候选活动、16 线程的理想热态中，各模式均有 5 轮。方括号为轮间最小值–最大值。缓存组在测量窗口内持续命中，配置回源为零。

| 模式 | P95 ms | 读取 TPS | SQL/op | 命中率 |
| --- | ---: | ---: | ---: | ---: |
| ORIGINAL | 64.487 [64.258–64.913] | 1,441 [1,358–1,473] | 11.333 | — |
| MYSQL_JOIN | 5.628 [5.132–7.148] | 5,073 [5,053–5,201] | 1.333 | — |
| REDIS | 1.615 [1.591–1.649] | 11,484 [10,801–12,029] | 0 | Redis 100% |
| CAFFEINE | 0.00855 [0.00816–0.01261] | 404,970 [365,557–410,374] | 0 | L1 100% |
| MULTI_LEVEL | 0.00817 [0.00794–0.01077] | 427,008 [390,567–435,019] | 0 | L1 100% |

- A 到 B 的 SQL/op 减少 88.2%，P95 降低 91.3%。B 到 C 的 P95 降低 71.3%，B 到 D 降低 99.85%。相同条件下，D 的 P95 为 8.55 µs，C 为 1.61 ms。D 与 E 的多轮波动范围重叠，两组的热态 Redis 配置请求均为零。
- 16 线程、3 到 50 个候选活动时，`ORIGINAL` 的 P95 从 11.08 ms 升到 83.76 ms，SQL/op 从 4.33 升到 51.33。`MYSQL_JOIN` 始终约 1.33 SQL/op，P95 从 3.48 ms 升到 60.06 ms。`CAFFEINE` 的 P95 从 3.72 µs 到 43.46 µs，`MULTI_LEVEL` 从 3.80 µs 到 42.69 µs。两者的延迟包含逐条检查活动窗口、访问规则及防御性拷贝。在同为 10 个候选的混合窗口夹具中，`ORIGINAL` 按时间短路使 SQL/op 降至 7.33。`MYSQL_JOIN` 维持 1.33，SELECT 先加载规则，再过滤到相同的有效配置。
- 16 线程并发首次读取时，`ORIGINAL` 每轮执行 192 条配置 SQL，`MYSQL_JOIN` 固定 32 条，`REDIS` 为 26–32 条，中位数 29 条。两个带 Caffeine 的模式在每轮内把单 JVM 内的 EVENT 和 DELAYED 加载各合并为一次，共 2 条。`MULTI_LEVEL` 与 `CAFFEINE` 的冷读 P95 分别为 7.23 和 3.99 ms，中位数相差约 3.23 ms。

32 线程热态的无缓存组采样到 HikariCP 占用达到 20，`ORIGINAL` 与 `MYSQL_JOIN` 分别观察到最多 13 和 14 个等待线程。HikariCP 的池状态 Gauge 每秒刷新，极短的冷读与紧接预热的首个采样会受刷新边界影响。连接峰值和等待线程数是采样值，连接申请次数、累计申请耗时及超时按计数差值取数。 [HikariCP 5.0.1 池状态实现](https://github.com/brettwooldridge/HikariCP/blob/HikariCP-5.0.1/src/main/java/com/zaxxer/hikari/pool/HikariPool.java#L598-L614)

### 周期性过期

统一 5 秒 TTL 的 16 秒窗口内，`REDIS` 和 `MULTI_LEVEL` 每轮各观察到 12 次配置 Key 过期。每轮有 4 个配置 Key，每个 Key 跨过 3 次过期。`REDIS` 的每轮回源和回填均为 79–179 次。首轮每秒 P99 的最大上界约 46.14 ms，出现在第 0、10、15 秒窗口内。第 10 和 15 秒与 TTL 边界重合，非过期窗口也观察到延迟波动。`CAFFEINE` 和 `MULTI_LEVEL` 每轮均回源 12 次。MULTI_LEVEL 的 L2 命中为每轮 0–1 次，共享快照期限限制了单进程同 TTL 下的额外收益。

候选 TTL 的 66 秒窗口内，`REDIS` 和 `MULTI_LEVEL` 在约第 30 和 60 秒均观测到回源，共跨过两个 Redis TTL 周期。REDIS 服务端 `expired_keys` 分别增加 7 和 8，MULTI_LEVEL 均增加 8。该服务端计数和应用侧的回源、回填分别取数。REDIS 两轮分别执行 123、106 次配置 SQL，且各有同数回填。`CAFFEINE` 每轮回源 52 次，`MULTI_LEVEL` 每轮访问 L2 52 次，命中 44 次，回源及回填各 8 次。相同候选条件下，单进程多级缓存回源比 Caffeine 减少 84.6%，读取 P95 中位数分别为 8.90 和 8.78 µs。 [两套 TTL 的完整分组](campaign-config-cache-benchmark-phase-02/tables.md)

## JMeter 端到端结果

20、50、100、200 线程的 60 个正式轮次均通过。每轮均核对 1,600 个 HTTP 接收 ID、Kafka 可信事件、MySQL 唯一事实、小时桶和成功决策。每轮落库时长合计为 1,783,061 ms、金额合计为 10,127.30。每轮有 320 条即时任务发布且发送成功，320 条对应站内信回执，以及 272 条等待执行的延迟任务。60 轮合计 96,000 个事件、19,200 条即时任务及回执、16,320 条延迟任务，重复任务、补偿、消费异常和 HTTP 错误均为零。两消费组在验收时剩余 Lag 均为零，所有正式轮次的逻辑载荷指纹相同。

100 线程档各模式的 3 轮中位数如下。方括号为轮间最小值–最大值。

| 模式 | HTTP QPS | 决策 P95 ms | Kafka TPS | 业务排空 s | 配置 SQL |
| --- | ---: | ---: | ---: | ---: | ---: |
| ORIGINAL | 1,441 | 17.45 [15.53–17.45] | 203.4 [200.7–211.2] | 6.63 [6.61–7.26] | 17,872 |
| MYSQL_JOIN | 1,449 | 10.95 [10.95–12.30] | 255.1 [247.6–255.6] | 5.30 [5.28–5.44] | 1,872 |
| REDIS | 1,488 | 9.19 [8.67–10.33] | 291.5 [291.2–317.1] | 4.49 [4.11–4.54] | 7 [6–7] |
| CAFFEINE | 1,500 | 8.18 [8.18–9.19] | 294.1 [286.5–325.6] | 4.58 [4.07–4.76] | 12 [6–12] |
| MULTI_LEVEL | 1,521 | 9.19 [8.67–10.33] | 285.9 [254.1–294.2] | 4.79 [4.64–5.26] | 6 |

- 100 线程下，A 到 B 的配置 SQL 减少 89.5%，决策 P95 降低 37.3%，Kafka TPS 提升 25.4%，原始 Kafka 排空从 6.60 s 到 5.29 s，缩短 19.9%。完整业务排空缩短 20.1%。这组决策与消费收益包含配置查询和事务边界两项变化。
- 在同一档位，B 到 C 的 Kafka TPS 提升 14.3%，B 到 D 提升 15.3%。D 与 E 的吞吐波动区间重叠。E 配置回源中位数减少 6 次，并新增 12 次 Redis 配置读取。200 线程时，D 与 E 的决策 P95 中位数均为 8.67 ms，Kafka TPS 分别为 304.7 和 306.7。
- 200 线程档的 HTTP 接收中位数为 1,837–2,228 QPS，原始消费只有 209–307 TPS，各模式采样峰值 Lag 中位数为 1,473–1,511 条。配置读取的提升传递到决策时有所收窄，端到端处理还包含每个事件的事实与指标事务、固定 4 条原始消费线程、同步位点提交及触达链路。采样观察到 HikariCP 活跃连接峰值为 6–7，无等待及超时，当前端到端数据未显示连接池容量用尽。
- 正式轮次的应用堆用量采样峰值为 109–136 MiB。100 线程时，`REDIS` 的 Redis 总命令数中位数为 6,320 次，其中 1,872 次是配置读取。其余模式的 Redis 总命令数中位数约 4,441–4,460 次，包含用户资格、频控、延迟任务和观测命令。

## 双实例缓存结果

两个 TTL 配置、三个模式和四个场景各完成 2 轮，共 48 轮。以下为稳态中位数。两个 Redis 命中率的分母均为实际 Redis 配置读取次数。

| TTL 场景 | 模式 | 总读取 TPS | P95 ms | MySQL 配置查询 | Redis 配置读 | Redis 命中率 |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 统一 5 秒，16 秒窗口 | REDIS | 16,570 | 1.74746 | 173 [164–182] | 353,514 | 99.95% |
| 统一 5 秒，16 秒窗口 | CAFFEINE | 1,068,787 | 0.00676 | 24 | 0 | — |
| 统一 5 秒，16 秒窗口 | MULTI_LEVEL | 970,535 | 0.00800 | 15.5 [15–16] | 24.5 | 36.75% |
| 候选 TTL，35 秒窗口 | REDIS | 16,405 | 1.78176 | 38.5 [37–40] | 765,607 | 99.99% |
| 候选 TTL，35 秒窗口 | CAFFEINE | 1,001,169 | 0.00689 | 56 | 0 | — |
| 候选 TTL，35 秒窗口 | MULTI_LEVEL | 997,707 | 0.00727 | 6 | 56 | 89.29% |

- 同 TTL 下，E 相对 D 的配置 SQL 中位数减少 35.4%。候选 TTL 下减少 89.3%，每轮少 50 次查询，约合每秒 1.43 次，并新增 56 次 Redis 配置读取。候选参数下两组总体读取 TPS 相近，L1 命中率都超过 99.9998%。这组证据支持 Redis 二级缓存作为跨实例回源缓冲，收益体现为较少的 MySQL 查询。
- 共享缓存同时冷却时，`CAFFEINE` 每轮执行 4 条配置 SQL，`MULTI_LEVEL` 执行 3–4 条，`REDIS` 执行 21–31 条。`MULTI_LEVEL` 仍出现跨实例重复回源。其候选 TTL 下并发冷读的 P95 为 9.13–107.87 ms，保留两轮完整样本。
- 进程启动实测需 16.44–21.67 秒。统一 TTL 下 REDIS 与 MULTI_LEVEL 的共享 Key 均在 JVM 就绪前过期，每次首次读取回源 1 次。候选 TTL 下，MULTI_LEVEL 首读时两轮分别剩余 12.57 和 12.24 秒，首次读取都命中 Redis，MySQL 回源从 CAFFEINE 每次 1 条降为 0。MULTI_LEVEL 首读为 156–173 ms，CAFFEINE 为 89–105 ms。重启后的下一批 16 次读取 P95 分别为 8.16–9.45 和 9.24–9.40 ms。
- 规则提交后，REDIS 与 MULTI_LEVEL 的共享配置 Key 均在重新读取前删除。含 Caffeine 的模式观察到 Pub/Sub 通知，REDIS 通过共享 Key 删除失效。所有轮次的两实例都读到了新规则，写入方法返回后 9–17 ms 恢复。本次写入探针在两 JVM 上重新加载同一配置，会在真实并发下产生 2 次 MySQL 查询。该项验证覆盖提交后的失效传播，陈旧窗口仍受原有 TTL 和写入时序约束。

## Phase 02.5 初步建议

以 `MYSQL_JOIN` 作为后续的无缓存性能基线，优先评估 `CAFFEINE`。它在理想热态、200 线程链路和双实例稳态都接近多级缓存，在本次少量配置 Key 下观察到的增量 MySQL 查询压力有限。该模式的配置值存在 JVM 内，配置失效通过 Redis Pub/Sub 广播，业务资格与频控也使用 Redis。若部署重点是多实例扩缩容或过期集中回源，`MULTI_LEVEL` 值得继续验证。候选 TTL 已实测降低双实例回源并保留重启所需的共享快照，同时需要承担 Redis 存储、网络读取、序列化和失效传播成本。短压数据中的决策和端到端吞吐差异不足以单独确定最终模式。

## 复现与原始数据

执行命令、依赖及参数见 [Java 与双实例复现](../../testing/campaign-cache-benchmark/README.md) 和 [JMeter 复现](../../testing/jmeter/README.md)。本轮热态命令额外使用 `--profiles hot --hot-seconds 3`。统一及候选 TTL 由单独的 `--profiles equal candidate` 执行。双实例使用 `--repeats 2`。

本机原始数据位于 `C:\workbuddy-workspace\PulseFlow\testing\reports\campaign-phase-024` 的 `java-hot`、`java-ttl`、`jmeter`、`multi-rerun`。每个 `rounds.jsonl` 对应逐轮记录。`jmeter/formal-<mode>-<threads>-<repeat>/` 下保留 CSV、JTL、`report/index.html`、Kafka 记录、日志、时间采样及 `result.json`。中断的首批双实例记录和容器状态保留在同一目录下的 `multi`。

- 分组表展示各轮中位数与最小值–最大值。逐轮 CSV 包含成功数、细分命中率、JVM、GC、HikariCP 指标及业务验收。 [分组表](campaign-config-cache-benchmark-phase-02/tables.md) · [Java 逐轮](campaign-config-cache-benchmark-phase-02/java-rounds.csv) · [JMeter 逐轮](campaign-config-cache-benchmark-phase-02/jmeter-rounds.csv) · [双实例逐轮](campaign-config-cache-benchmark-phase-02/multi-rounds.csv) · [结构化汇总](campaign-config-cache-benchmark-phase-02/summary.json)
- 降低比例使用 `(基线中位数 − 对照中位数) / 基线中位数`，吞吐提升使用 `(对照中位数 − 基线中位数) / 基线中位数`。收益表对齐活动规模、窗口类型、并发和 TTL，逐项标注两组轮次。基线为零的百分比留空。 [收益计算](campaign-config-cache-benchmark-phase-02/improvements.csv)
- 环境与代表性样本提交在仓库。本机保留 9,473 个正式实验文件，约 287 MiB。原始文件索引列出每个文件的大小和 SHA-256，可用它复核 JTL、HTML 及 JSONL。 [环境](campaign-config-cache-benchmark-phase-02/environment.json) · [代表性原始数据](campaign-config-cache-benchmark-phase-02/representative.zip) · [原始文件索引](campaign-config-cache-benchmark-phase-02/local-artifacts.csv)

## 环境限制与预实验异常

- 本机共享 CPU 和存储，使用单 broker、单 MySQL、少量活动、合成用户和短压模型。试验控制住了触发类别、规则匹配、免打扰及写入量。生产的跨主机网络、热点用户、频繁活动变更、更多缓存 Key 与连接池尺寸会改变命中和排队行为。
- 180 秒热态刻意让指定 Key 持续命中，便于测量返回活动对象的理想读路径。实际运行中的对象分配、GC、TTL 周期和跨实例重启价值由对应专项轮次观察。较长的 Redis TTL 也会扩大通知或删除失败后的陈旧窗口。
- Java 第一轮冒烟中，Spring 报 `No qualifying bean of type 'com.pulseflow.campaign.config.CampaignRead'`。将依赖装配改为实验 Controller 的构造参数后，两个模式的冒烟通过。原失败记录见 `testing/reports/campaign-phase-024-pilot-java/failure.log` 和 `commands.jsonl`。
- JMeter 首次冒烟在容器初始化期间收到 `pymysql.err.OperationalError: (2013, 'Lost connection to MySQL server during query')`。原探针在 MySQL 临时服务器仍处于 `port: 0` 时已通过。改为实际测试库的 TCP `SELECT 1` 后完成两模式冒烟。原失败记录见 `testing/reports/campaign-phase-024-pilot-jmeter/failure.log` 和 `commands.jsonl`。前两项均发生在正式计量之前。
- Apache 下载在两条镜像路径分别达到 120 秒超时。本机已有 JMeter 5.6.3，实际运行验证了版本及非 GUI 启动，使用该版本执行全部脚本。
- 首次双实例运行在第 11 条结果落盘后中断，恢复时五个专用容器均显示 `Exited (255)`。保留该批 JsonLines、最后一个重启命令和 `multi/interrupted-containers.log`。12 月 15 日用新 Compose 项目从头复跑，正式汇总使用复跑的 48 轮。

## 编译与回归

构建脚本完成生产 JAR 和 Java 实验入口编译。JMeter 以 5.6.3 实际运行全部 JMX 样本，Python 脚本通过语法检查。正式读数结束后，在 `pulseflow/` 执行完整后端回归。

```powershell
$env:PULSEFLOW_TEST_DOCKER = 'true'
$env:PULSEFLOW_CAMPAIGN_CONFIG_MODE = 'ORIGINAL'
mvn -o -B -ntp clean verify
```

Maven reactor 通过 167 项单元测试和 128 项真实依赖集成测试，零失败、零跳过。其中 `CampaignConfigIT` 通过 49 项，`MarketingClickPipelineIT` 通过 53 项。本机日志为 `testing/reports/campaign-phase-024/regression.log`，SHA-256 为 `d04a78c0c61013e62adfaee76a612f72ce82df10a1aef90750f8ec93ac22ae8a`。实验和回归的临时容器与卷已清理，全部正式实验矩阵已执行。

## 交付文件

| 目录 | 文件 |
| --- | --- |
| `testing/campaign-cache-benchmark/` | `BenchMain.java`、`CampaignRead.java`、`build.ps1`、`compose.yml`、`fixture.py`、`stack.py`、`suite.py`、`micro.py`、`multi.py`、`e2e.py`、`summarize.py`、`requirements.txt`、`README.md` |
| `testing/jmeter/` | `campaign-load-test.jmx`、`generate.py`、`README.md` |
| `docs/validation/` | `campaign-config-cache-benchmark-phase-02.md` |
| `docs/validation/campaign-config-cache-benchmark-phase-02/` | `tables.md`、`java-rounds.csv`、`jmeter-rounds.csv`、`multi-rounds.csv`、`summary.json`、`improvements.csv`、`environment.json`、`representative.zip`、`local-artifacts.csv` |
