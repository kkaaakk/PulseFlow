# Phase 02.5 营销配置缓存选型与验收

生产方案为 MyBatis `LEFT JOIN`、每实例独立的 Caffeine 缓存及 Redis Pub/Sub 提交后失效通知。收敛前基线为 `9e8cd68ebcc19b5e51c34f4a72298cae07784cda`，实现及复测入口为 `db21654a150926976bdbf2e97ba6b6f7c86dbe6b`，原分支继续用于审查。 [Draft PR #29](https://github.com/kkaaakk/PulseFlow/pull/29)

## 选型依据

- JOIN 将活动和启用规则一次读出。在 Phase 02.4 的 10 活动、16 线程热态对照中，配置读的 SQL 从 11.33 条/次降到 1.33 条/次，包含 `ADD_CART` 的额外 DELAYED 读取。
- 缓存吸收同实例的重复读取和同 Key 并发回源。在上述热态下，`MYSQL_JOIN`、`REDIS` 和 `CAFFEINE` 的配置读取 P95 分别为 5.63 ms、1.61 ms 和 8.55 µs。本地命中避开了配置值的远程读取和 JSON 解码。
- 两实例候选 TTL 下，多级缓存在 35 秒内比 Caffeine 少查 50 次 MySQL，约合每秒 1.43 次。200 线程端到端的决策 P95 中位数均为 8.67 ms，Kafka 消费 TPS 波动范围重叠。当前少量活动和配置 Key 的运行条件下，Caffeine 提供相近的链路表现，省去了共享配置值的存储、序列化和回填失效维护。 [历史五组实测](campaign-config-cache-benchmark-phase-02.md)
- 当前规模为十余个活动、每活动数条规则、两个实例且配置变更低频。活动数、实例数或变更频率出现数量级变化时，回源次数随实例数增长，需要重新测量回源压力并评估共享缓存。

100 线程短压中，`ORIGINAL` 到 `CAFFEINE` 的历史中位数为决策 P95 17.45 → 8.18 ms、Kafka 消费 203.43 → 294.15 TPS、完整业务排空 6.633 → 4.576 s、配置 SQL 17,872 → 12。对应综合收益为降低 53.1%、提升 44.6%、缩短 31.0% 和减少 99.93%，包含 JOIN、缓存与事务边界调整。Kafka 消费 TPS 以监听方法实际完成业务处理计量，Java 专项吞吐衡量配置读取。

## 生产变更与一致性

| 部位 | 最终实现 |
| --- | --- |
| `CampaignConfigService` | 原 `CampaignConfigQueries` 的必要 Mapper 查询并入此处。EVENT 保留 `CampaignMapper.selectEventConfigs` 及启用规则的 JOIN 与排序，DELAYED 保留基础查询，SCHEDULED 保留独立启用规则查询。 |
| `CampaignConfigCache` / `CampaignConfigProperties` | 清除五种运行模式、共享配置值读写和 Redis TTL。默认 100 个 Key、5 秒，可用 `PULSEFLOW_CAMPAIGN_LOCAL_MAX_SIZE` 与 `PULSEFLOW_CAMPAIGN_LOCAL_TTL` 覆盖。Caffeine 保留空集合缓存、并发加载合并和返回对象拷贝。 |
| `CampaignConfigWriter` | 活动或规则的 MySQL 写入成功提交后清理本地缓存，再经 `campaign:config-invalidation` 广播。Redis 仅负责配置失效通知。 |
| `DecisionEngine` | 事务外读取 EVENT 和适用的 DELAYED 配置。`TransactionTemplate` 执行有效时间检查、规则与资格判断、触达意图写入和延迟安排。事务返回且连接归还后投递 Kafka 并更新回执。 |
| `CampaignConfigMetrics` | 保留 JOIN/活动查询次数、候选配置读取与决策计时及 Caffeine 命中指标。移除模式标签、单独规则读取计时和 Redis 配置值指标。 |

保留 `Snapshot` 和自定义 `Expiry`，按单调时钟从开始回源计算绝对截止时刻。慢查询只获得剩余 TTL，已经耗尽 TTL 的结果可供发起查询的在途调用使用，下次读取重新回源。这个期限约束覆盖丢失广播与旧值交错回填。 [Caffeine 3.1.8 加载后计算过期时间](https://github.com/ben-manes/caffeine/blob/v3.1.8/caffeine/src/main/java/com/github/benmanes/caffeine/cache/BoundedLocalCache.java#L2517-L2527)

配置缓存提供最终一致性。暂停提交后，已取得旧快照的决策仍可能完成，带 DELAYED 的决策也可能从两个独立的已提交读视图得到配置。直接 SQL 修改时通过运维显式失效或等待 TTL 收敛。多实例各自回源，配置 Key 或实例数扩大时应重新测量回源压力。 [部署配置](../marketing-core-convergence.md#营销配置缓存)

## 最终复测

复测运行在 `db21654` 的构建产物上，入口为 `retest.py`，事件夹具、JMX、Kafka 与 MySQL 对账复用 Phase 02.4 的实现。Java 结果在 `testing/reports/campaign-phase-025/java/`，JMeter 结果在 `testing/reports/campaign-phase-025/jmeter-rerun/`，两者均保留环境记录、逐轮 `rounds.jsonl` 与原始采样。复测期间主机上同时运行其他项目的容器，本轮没有停止或调整这些进程。

### Java 配置读取

10 个有效活动、每活动 3 条规则、16 线程。热态 5 轮各 3 秒，冷态 3 轮，5 秒 TTL 持续读 3 轮各 66 秒。

| 场景 | 指标 | 本轮中位数 | 02.4 CAFFEINE |
| --- | --- | ---: | ---: |
| 理想热态 | 配置读取 TPS | 444,612 | 404,970 |
| 理想热态 | P95 | 7.9 µs | 8.6 µs |
| 冷态并发首读 | TPS | 2,795 | 3,540 |
| 冷态并发首读 | P95 | 5.21 ms | 3.99 ms |
| 5 秒 TTL 持续读 | TPS | 430,381 | 408,572 |
| 5 秒 TTL 持续读 | P95 | 8.3 µs | 8.8 µs |

热态首轮包含 JIT 预热，为 238,452 TPS、P95 34.8 µs；后四轮为 431,292～459,668 TPS。热态 5 轮均为零 SQL、命中率 100%。5 秒 TTL 持续读每轮 66 秒内 4 个配置 Key 各到期约 13 次，每轮 52 次 SQL、52 次未命中，命中率 99.9999%。冷态每轮 2 次 SQL，16 线程各读活动和延迟两个 Key 共 32 次读取，合并为 2 次回源，命中率 93.75%。

### JMeter 端到端

100 和 200 线程各 3 轮，每轮 1,600 个事件、Ramp-up 1 秒、间隔 50 ms。每轮的 HTTP、Broker 记录、持久化事实、小时指标、决策数量、触达与回执、延迟队列八项对账全部通过。

| 档位 | 指标 | 收敛后（本轮） | 历史实现对照 | 02.4 会话 |
| --- | --- | ---: | ---: | ---: |
| 100 线程 | 决策 P95 | 10.95 ms | 14.68 ms | 8.18 ms |
| 100 线程 | Kafka 消费 TPS | 248.79 | 190.63 | 294.15 |
| 100 线程 | 完整业务排空 | 5.337 s | 6.854 s | 4.576 s |
| 100 线程 | 每轮配置 SQL | 12 | 12 | 12 |
| 200 线程 | 决策 P95 | 17.45 ms | 12.67 ms | 8.67 ms |
| 200 线程 | Kafka 消费 TPS | 195.36 | 213.51 | 304.69 |
| 200 线程 | 完整业务排空 | 7.208 s | 6.323 s | 4.586 s |
| 200 线程 | 每轮配置 SQL | 12 | 12 | 11 |

表中均为中位数。历史实现对照使用固定提交 `9e8cd68`，在同一时段、主机、夹具和压测参数下运行 2 轮，结果在 `testing/reports/campaign-phase-024-control/`。同期历史实现同样出现性能波动，说明主机资源状态可能是重要影响因素。按现有轮次，未发现收敛后代码相对历史实现的系统性性能退化；但轮次有限，不能完全排除代码差异。02.4 的实测结论与数值保持不变。

### 功能回归

本地 `mvn -B clean verify` 在未设置 `PULSEFLOW_TEST_DOCKER` 时通过 167 项单元测试，失败 0、跳过 0；79 项 Docker 集成测试按环境开关跳过，1 项不依赖 Docker 的启动用例执行通过。GitHub Actions 以 `PULSEFLOW_TEST_DOCKER=true` 运行同一命令，通过 167 项单元测试与 94 项真实依赖集成测试，零失败、零跳过。

最终方案覆盖缓存命中与未命中、空集合缓存、TTL 到期回源、同 Key 并发合并、防御性拷贝、活动自然到期、活动及规则写入失效、事务回滚不失效、双实例 Pub/Sub、广播失败 TTL 兜底、并发旧值回填的有限陈旧窗口、MySQL 异常传播，以及 4、20、32 线程下完整决策的连接归还、无嵌套借用、无超时与任务幂等。测试数量比 02.4 少，差异来自五种模式的参数化对照分支被删除，最终方案的覆盖没有降低。

本机执行 Docker 集成测试受两处环境限制：`PATH` 中以 `\\?\` 开头的插件目录会让 Testcontainers 探测 Docker 时抛 `InvalidPath`；剔除后 Docker 探测仍受 `~/.testcontainers.properties` 固定的 Npipe 策略与 Docker Desktop 管道差异影响。两者都与仓库代码无关，CI 环境不受影响。

## 实验资产与复现

五组历史代码与结果固定在 `9e8cd68ebcc19b5e51c34f4a72298cae07784cda`，正式采集套件提交为 `05e51a10484fd4da18a9042a61cd44d1533fd71e`。历史报告保留 220 轮 Java、60 轮正式 JMeter、48 轮双实例及中断与预实验记录。最终复测以 `retest.py` 运行，原始结果写入 `testing/reports/campaign-phase-025/` 的 `java/` 与 `jmeter-rerun/`；环境对照使用 `git archive` 导出的历史源码构建，结果写入 `testing/reports/campaign-phase-024-control/`。 [固定版本复现和当前命令](../../testing/campaign-cache-benchmark/README.md) · [历史报告与原始文件索引](campaign-config-cache-benchmark-phase-02.md)
