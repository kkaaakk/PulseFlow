# PulseFlow Phase 02.1～02.3 营销决策配置缓存交付报告

基线是 GitHub `main` 的 `d6fc641816766393d68349b23728589c12a39b62`。P1、P2 从 `7f4ee034fc3b899eee4395b7348f5f31583919d7` 继续，使用原工作区和开发分支 `codex/phase-02-campaign-cache`。最新提交以 PR 头部为准。 [Draft PR #29](https://github.com/kkaaakk/PulseFlow/pull/29)

## Phase 02.1 配置读取与 SQL

EVENT 候选、EVENT 启用规则和 DELAYED 候选由 `CampaignConfigService` 提供。五种模式使用同一个 `DecisionEngine` 和同一套规则解析、用户标签匹配及触达资格逻辑。DELAYED 入队读取活动基础配置，消费端仍按任务执行时的活动状态和购物车事实创建触达。SCHEDULED 保持原来的按活动读取启用规则。

EVENT 联合查询按 `ACTIVE`、`EVENT` 和 `FIND_IN_SET(eventType, event_types)` 过滤。MyBatis 用活动 ID 聚合 `LEFT JOIN campaign_rule` 的结果，`enabled = 1` 在 `ON` 条件中，`notNullColumn` 避免给无启用规则的活动生成空规则对象。规则按优先级升序执行，EVENT 的两种 SQL 读取方式都以规则 ID 为同优先级的排序依据。

`ORIGINAL` 保留活动列表查询加逐活动规则查询。未到开始时间或已过结束时间的活动在规则取数前短路。四种候选方案的 EVENT 读取使用联合查询，DELAYED 在所有模式中均为单次活动查询。起止时间在每次决策中按当前时间判断，起止边界包含在活动窗口内。

### P1 营销决策事务边界

| 路径 | 配置读取 | 决策与投递 |
| --- | --- | --- |
| 修复前（五种模式） | `DecisionEngine.evaluate` 在读取前开始事务。三种带缓存的模式以 `REQUIRES_NEW` 回源，同线程同时持有决策和回源连接 | EVENT 写入及 DELAYED 入队都在决策事务内，即时触达在提交回调中投递 |
| 修复后 `ORIGINAL` | 在同一个 `TransactionTemplate` 里先查 EVENT 活动，通过时间检查后按活动查规则。处理完 EVENT 后，仅 `ADD_CART` 读取 DELAYED 活动 | 整次决策的 SQL 写入由一个事务提交或回滚。提交并释放连接后统一投递 |
| 修复后 `MYSQL_JOIN`、`REDIS`、`CAFFEINE`、`MULTI_LEVEL` | 在事务外先读 EVENT 活动与规则，仅 `ADD_CART` 同时读取 DELAYED 活动。缓存回源使用独立的自动提交 SELECT | 进入同一决策实现和单次写入事务，在实际匹配时检查窗口、规则和用户资格。事务返回后投递 |

`EventConsumer.consume` 在 `EventPersistenceService.persist` 的事件和指标事务提交后调用决策。Kafka 监听器没有配置事务管理器包裹调用。`CompensationJob.execute` 在 `CompensationClaimService.claimOne` 的认领事务结束后读取规范事件并调用决策。两个入口都没有包围营销决策的父事务。决策入口显式拒绝已有事务或事务同步，四种优化模式的配置读取也检查此条件。已有旧读视图的调用方在事务结束后读取配置。

配置回源删除了 `CampaignConfigQueries.findCommitted` 的 `REQUIRES_NEW`。每个事务外 SELECT 读取该语句开始时的已提交数据，语句结束即归还连接。缓存命中阶段无需申请决策连接。`DeliveryService.insertPendingEventTask` 要求现有决策事务，去重成功的任务由该事务返回后交给原发布器。Spring 的 `afterCommit` 回调执行期间连接仍可能被绑定，移到 `TransactionTemplate` 返回后可让发布回执顺序申请连接。保留 `DeliveryTaskPublisher` 回执更新自身的 `REQUIRES_NEW`、原发布失败重试和独立的 DELAYED、SCHEDULED 执行入口。Redis 延迟队列依靠原有幂等键收敛。 [Spring 事务同步回调](https://docs.spring.io/spring-framework/docs/6.1.21/javadoc-api/org/springframework/transaction/support/TransactionSynchronization.html)

## Phase 02.2 模式、缓存与写入

| 模式 | EVENT 读取链路 | 提交后失效 |
| --- | --- | --- |
| `ORIGINAL`（默认） | MySQL 活动列表及逐活动规则 | 无 |
| `MYSQL_JOIN` | MySQL LEFT JOIN | 无 |
| `REDIS` | Redis → MySQL LEFT JOIN | 删除 Redis 配置 Key |
| `CAFFEINE` | Caffeine → MySQL LEFT JOIN | 清理本地并通知其他实例 |
| `MULTI_LEVEL` | Caffeine → Redis → MySQL LEFT JOIN | 先删除 Redis 配置 Key，再清理本地并通知其他实例 |

| Spring 配置 | 环境变量 | 默认值 |
| --- | --- | --- |
| `pulseflow.campaign.config-mode` | `PULSEFLOW_CAMPAIGN_CONFIG_MODE` | `ORIGINAL` |
| `pulseflow.campaign.local-max-size` | `PULSEFLOW_CAMPAIGN_LOCAL_MAX_SIZE` | `100` |
| `pulseflow.campaign.local-ttl` | `PULSEFLOW_CAMPAIGN_LOCAL_TTL` | `5s` |
| `pulseflow.campaign.redis-ttl` | `PULSEFLOW_CAMPAIGN_REDIS_TTL` | `30s` |

Key 格式为 `campaign:config:<触发类型>:<事件类型>`，例如 `campaign:config:EVENT:CONTENT_VIEW`、`campaign:config:EVENT:ADD_CART` 和 `campaign:config:DELAYED:ADD_CART`。Redis 通过 Redisson `RBucket` 和 `StringCodec` 保存 JSON，顶层字段为 `expiresAtMillis` 和 `configs`，其中 `configs` 是 `{campaign, rules}` 的列表，可为空。Caffeine 存同样形状的 Java 快照。业务拿到活动和规则的浅拷贝，规则 JSON 保留原始解析路径。缓存范围是公共活动与规则配置，逐用户的实时状态随决策读取。

Caffeine 使用 `maximumSize`、`recordStats` 和原子的 `get(key, mappingFunction)`。写后过期使用原生可变时长 `Expiry`，取本地 TTL 与快照原截止时间的较小剩余时长，读命中沿用现有期限。Redis 命中后沿用快照截止时间回填本地。快照截止时间从开始回源计算，Redis 回填时只写剩余 TTL。已经过期的查询结果可以返回给发起查询的调用方，后续调用重新查询。 [Caffeine 过期策略](https://github.com/ben-manes/caffeine/wiki/Eviction)

`CampaignConfigWriter` 在数据库事务内发布配置变更事件，`CampaignConfigCache` 在 `AFTER_COMMIT` 失效。包含 Caffeine 的模式通过 Redisson `RTopic` 在 `campaign:config-invalidation` 广播，写入实例主动清理自己的本地缓存。CAFFEINE 模式通过 Redis 发送和接收该通知，配置值和过期时间由 Caffeine 管理。Redis 读失败回源，回填、删除或广播失败以告警和 TTL 收敛，MySQL 异常继续向原调用链传播。

| 实际入口或写入动作 | 配置失效 |
| --- | --- |
| `POST /api/campaign-drafts/{id}/confirm` → `CampaignDraftService.confirmAndCreate` | 通过 `createCampaign` 同事务新增活动和初始规则，提交后一次清理 |
| `CampaignConfigWriter.updateCampaign`、`deleteCampaign`、`setCampaignStatus(ACTIVE/PAUSED)` | 活动修改、删除、启用和暂停提交后清理。删除同时清理该活动的规则 |
| `CampaignConfigWriter.createRule`、`updateRule`、`deleteRule`、`setRuleEnabled` | 规则新增、修改、删除、启用或禁用提交后清理 |
| 普通草稿创建、编辑、审批转草稿、人群预估刷新 | 仅写草稿数据，配置快照继续有效 |
| `CampaignSelectionJob.createExecutionInstance` | 推进 SCHEDULED 执行时间与调度版本，配置快照继续有效 |
| 演示种子、测试夹具或运维直连 SQL | 绕过应用事件，靠显式清理或 TTL 收敛 |

基线的线上活动及规则写入入口是草稿确认。活动管理和规则管理的其余动作由本轮内部写入服务覆盖并通过真实数据库验证，本轮的 HTTP 路由仍以既有入口为准。

### P2 多实例部署约束

同一业务环境中的所有应用实例，包括任何可能修改营销配置的实例，必须统一设置 `pulseflow.campaign.config-mode`。提交后的失效方式按写入实例的模式执行，混用模式时对端可能只能等待 TTL。部署以统一模式为运行前提。

五组性能实验分别运行。当前实现使用固定 Key 前缀和 Pub/Sub 频道，直接为各组使用独立 Redis。如果实验基础设施提供命名空间隔离，配置 Key 和 Pub/Sub 频道都需要隔离。切换模式应先停止所有旧模式实例，再精确清理 `campaign:config:*` 键，最后以统一的新模式启动。新进程的 Caffeine 初始为空，用户指标、频控和延迟任务在本次清理范围之外。

## Phase 02.3 功能与一致性验证

五个参数化用例使用相同的配置形状、事件输入和用户状态。候选活动、规则内容和顺序、缺失规则、事件类型及状态过滤、起止时间和空候选断言均通过。重复处理同一个 ADD_CART 事件后，各组都只有三条不同活动的触达任务和一条延迟队列成员，执行时间相同。该夹具的首次决策中，`ORIGINAL` 进行两次活动查询及四次规则查询。其余模式从冷状态各执行一次 EVENT JOIN 及一次 DELAYED 活动查询。这些是用例内的查询数断言。

真实依赖用例覆盖正、负结果缓存、L1 与 L2 命中、L2 回填 L1、同 Key 并发合并、同模式双实例 Pub/Sub、事务提交后失效、回滚、活动自然到期、Redis 故障降级和 MySQL 异常。有限连接池用例与 Phase 01 的端到端套件同时使用真实 MySQL、Redis 和 Kafka。各模式在延迟队列故障时会回滚同一次决策中已尝试写入的两条 EVENT 任务，恢复后重放只保留两条即时任务和一个延迟队列成员。

### 陈旧窗口

- Redis 并发定向用例将 TTL 设为 2.5 秒。在真实 SELECT 读出旧值后提交暂停，随后放行回填。暂停提交后约 743 ms 仍观察到旧值，约 2,491 ms 时已观察到新结果。将 SELECT 阻塞到原期限之后时，在途调用返回旧值，Redis 未回填该值。
- Caffeine 定向用例将本地 TTL 设为 2 秒，用 Redis ACL 禁用写入实例的发布命令。暂停已提交且写入实例立即重新读取到新状态。对端在提交后 70 ms 时已用旧值产生一条触达，约 2,019 ms 时观察到对端已读到暂停状态，此后另一事件产生零条触达。
- 外层 MySQL 可重复读事务仍能看见暂停前的活动，此时直接取配置或执行决策会被拒绝，Redis 未回填。退出该事务后首次 SELECT 读到暂停后的已提交状态，并缓存空集合。

该设计提供最终一致性。并发读可以在暂停提交后完成旧值回填，已获得旧快照的决策可以生成一次新的 EVENT 触达任务。最新读取在原快照期限内收敛。优化模式的 EVENT 与 DELAYED 在两次独立读取间可能看到不同的已提交状态，DELAYED 执行阶段仍重新检查活动是否有效。高并发下仍可能因应用共享连接池而排队，触达资格检查和 Redis 延迟入队的等待仍计入业务决策事务。非决策入口的既有投递回调需要各自评估连接占用。跨实例期限使用应用的绝对时间，实验应使用时钟同步的实例。

### 实际命令与数量

在 `pulseflow/` 下使用 Java 17、Maven 3.6.1 和 Docker Desktop 运行。集成套件通过 Testcontainers 启动 MySQL 8.0、Redis 7.2 和 Kafka 3.7。

```powershell
$env:PULSEFLOW_TEST_DOCKER = 'true'
mvn -B -ntp -pl pulseflow-campaign -am test '-Dtest=DecisionEngineTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn -B -ntp -pl pulseflow-boot -am verify '-Dtest=DecisionEngineTest,EventConsumerTest,CompensationJobTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dit.test=CampaignConfigIT' '-Dfailsafe.failIfNoSpecifiedTests=false'

$env:PULSEFLOW_CAMPAIGN_CONFIG_MODE = 'ORIGINAL'
mvn -B -ntp clean verify

$env:PULSEFLOW_CAMPAIGN_CONFIG_MODE = 'MULTI_LEVEL'
mvn -B -ntp -pl pulseflow-boot -am verify '-Dtest=EventConsumerTest,CompensationJobTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dit.test=MarketingClickPipelineIT#decisionFailureIsIsolatedIntoCompensationAndReplayedWithoutBlockingThePartition' '-Dfailsafe.failIfNoSpecifiedTests=false'
```

| 执行 | 测试数 | 通过 | 失败或错误 | 跳过 |
| --- | ---: | ---: | ---: | ---: |
| 决策引擎定向单测 | 8 | 8 | 0 | 0 |
| 决策、Kafka 入口及补偿单测 | 19 | 19 | 0 | 0 |
| `CampaignConfigIT` 定向集成测试 | 49 | 49 | 0 | 0 |
| `clean verify` 单元测试 | 167 | 167 | 0 | 0 |
| `clean verify` 集成测试 | 128 | 128 | 0 | 0 |
| `MULTI_LEVEL` 补偿定向回归（11 项单元，1 项集成） | 12 | 12 | 0 | 0 |

`clean verify` 的集成测试包括 `CampaignConfigIT` 49 项，以及以下原有套件。

| 原有套件 | 通过 | 关键覆盖 |
| --- | ---: | --- |
| `MarketingClickPipelineIT` | 53 | 决策补偿和重放、任务幂等与故障恢复、发送、点击与支付归因、定时及延迟链路 |
| `EventIdempotentConsumptionIT` | 4 | Kafka 消费幂等、事件持久化与指标累加 |
| `DeliveryTaskMigrationIT`、`MarketingClickMigrationIT`、`BusinessRuntimeBootstrapIT` | 18 | 触达、点击与业务库迁移 |
| `AgentMetricQueryIT`、`AgentTelemetryMysqlIT` | 4 | 指标查询与遥测数据验证 |

`MULTI_LEVEL` 的定向端到端用例验证了决策失败写入补偿、同 Kafka 分区的后续事件继续入库、补偿重放只生成一条发送任务，且已累加的指标保持原值。

计划内的功能与后端回归均执行。正式 Java Benchmark、JMeter 压测和最终选型属于 Phase 02.4。

### 有限连接池并发

五种模式分别用 4、20、32 个并发线程调用完整 `DecisionEngine.evaluate()`。每组运行冷、热两轮，线程数相同，每轮有两个线程提交同一个事件，以验证真实 MySQL 和 Redis 的去重。HikariCP 上限均为 20，测试连接等待上限为 4 秒。32 线程的热态轮在首个任务插入前占满 20 个连接，观察后续线程进入等待队列后放行。每轮使用真实 Kafka 投递与 MySQL 发布状态确认。

| 并发线程 | 通过的模式组合 | 各模式占用连接峰值 | 各模式两轮合计的 EVENT 已投递任务 / DELAYED 队列成员 |
| ---: | ---: | --- | --- |
| 4 | 5 | 4 | 6 / 6 |
| 20 | 5 | 8～11 | 38 / 38 |
| 32 | 5 | 20 | 62 / 62 |

上表取自定向测试的观察值。所有组合均观察到零次同线程嵌套借用、零次连接超时，任务完成后活跃连接和等待线程均为零。带缓存的三组在热态配置读取阶段均未申请连接。`CAFFEINE` 和 `MULTI_LEVEL` 每轮冷态的 EVENT 与 DELAYED 同 Key 并发读取各合并为一次回源。无缓存的两组以第二轮重复查询作为对照。

### PR CI

提交 `7f4ee034` 的首次 CI 中，`agent-compose` 在 Docker 构建时下载 Spring Boot 3.2.5 父 POM，Maven Central 返回 HTTP 429，Agent 冒烟步骤未执行。同批的 Java 后端测试通过。重跑后，构建及 Agent 冒烟检查通过。 [首次失败日志](https://github.com/kkaaakk/PulseFlow/actions/runs/49290160791/job/151655216839) · [重跑结果](https://github.com/kkaaakk/PulseFlow/actions/runs/49290160791)

## Phase 02.4 准备

- 固定数据、事件和规则，通过 `config-mode` 分别启动五组。通过配置读取服务的 `eventCandidates` 和 `delayedCandidates` 预热指定 Key，预热无需创建触达任务。
- `ORIGINAL` 保留历史事务内查询和规则短路，其余四组先读取配置再进入决策事务。完整决策计时同时反映 SQL、缓存及事务边界差异，配置读取专项 Benchmark 和 SQL 次数用于区分这些因素。
- 冷态可以在独立实验 Redis 清理 `campaign:config:*` 匹配的键，再发布 `campaign:config-invalidation` 或重启含 Caffeine 的实例。各组使用独立缓存环境，热态和冷态按同样的夹具重置。
- 实验进程可从现有 Micrometer `MeterRegistry` 采集下表，或在实验环境启用 Actuator 的 `metrics` 端点。按 `mode` 查看计数和计时，仅采集固定标签，避免逐事件额外日志。
- 现有 `testing/metrics-benchmark` 聚焦画像与窗口指标，脚本按固定历史提交构建。Phase 02.4 可参考该套件的隔离夹具和冷暖实验方式，正式 Java Benchmark、JMeter 脚本和性能结论留到该阶段。

| 指标 | 口径 |
| --- | --- |
| `pulseflow.campaign.config.mysql.queries` | 配置 Mapper 调用数，`statement` 为 `campaigns`、`rules`、`join` |
| `cache.gets`，`cache=campaign.config` | Caffeine 原生 hit/miss，命中率为 hit 除以 hit 与 miss 之和 |
| `pulseflow.campaign.config.redis.reads` | `result=hit/miss/error`，与 MySQL 计数合看可区分 Redis 命中与回源 |
| `pulseflow.campaign.config.read` | `stage=candidates/rules`，统计候选和规则读取各自用时 |
| `pulseflow.campaign.decision` | EVENT 及 DELAYED 决策的配置读取、匹配和决策事务总用时，包含连接申请和提交。提交后的 Kafka 投递与回执在计时之外 |

## 变更文件

| 文件 | 职责 | 本轮审查修订 |
| --- | --- | --- |
| [Campaign.java](../../pulseflow/pulseflow-common/src/main/java/com/pulseflow/entity/Campaign.java)、[CampaignRule.java](../../pulseflow/pulseflow-common/src/main/java/com/pulseflow/entity/CampaignRule.java) | 增加 Lombok `toBuilder`，复用现有实体进行浅拷贝 | |
| [CampaignMapper.java](../../pulseflow/pulseflow-common/src/main/java/com/pulseflow/mapper/CampaignMapper.java) | 声明 EVENT 联合查询 | |
| [CampaignConfigRow.java](../../pulseflow/pulseflow-common/src/main/java/com/pulseflow/mapper/model/CampaignConfigRow.java) | MyBatis 父记录和规则集合 | |
| [CampaignMapper.xml](../../pulseflow/pulseflow-common/src/main/resources/mapper/CampaignMapper.xml) | 定义 LEFT JOIN、活动及规则 resultMap | |
| [pulseflow-campaign/pom.xml](../../pulseflow/pulseflow-campaign/pom.xml) | 声明 Caffeine 与 Micrometer | |
| [CampaignConfig.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/config/CampaignConfig.java) | 配置与规则列表及快照拷贝 | |
| [CampaignConfigProperties.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/config/CampaignConfigProperties.java) | 模式、容量、TTL 绑定与校验 | |
| [CampaignConfigQueries.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/config/CampaignConfigQueries.java) | 原始与联合 SQL，以事务外 SELECT 回源 | P1 |
| [CampaignConfigService.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/config/CampaignConfigService.java) | 统一候选读取与原始规则延迟取数 | P1 |
| [CampaignConfigCache.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/config/CampaignConfigCache.java) | 加载、回填、过期与失效 | |
| [CampaignConfigMetrics.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/config/CampaignConfigMetrics.java) | 查询、命中及用时指标 | P1 |
| [CampaignConfigWriter.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/config/CampaignConfigWriter.java)、[CampaignConfigChanged.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/config/CampaignConfigChanged.java) | 事务内配置写入及变更事件 | |
| [DecisionEngine.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/decision/DecisionEngine.java) | 统一读取、单次决策事务及连接归还后的投递调用 | P1 |
| [DeliveryService.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/delivery/DeliveryService.java) | 决策事务内写入去重，已提交任务接回原投递流程 | P1 |
| [CampaignDraftService.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/draft/CampaignDraftService.java) | 草稿确认复用配置写入服务 | |
| [DecisionEngineTest.java](../../pulseflow/pulseflow-campaign/src/test/java/com/pulseflow/campaign/decision/DecisionEngineTest.java) | 决策及事务调用测试 | P1 |
| [CampaignDraftServiceTest.java](../../pulseflow/pulseflow-campaign/src/test/java/com/pulseflow/campaign/draft/CampaignDraftServiceTest.java) | 草稿确认测试 | |
| [application.yml](../../pulseflow/pulseflow-boot/src/main/resources/application.yml) | 模式、TTL、容量参数和多实例部署约束 | P2 |
| [CampaignConfigIT.java](../../pulseflow/pulseflow-boot/src/test/java/com/pulseflow/campaign/config/CampaignConfigIT.java) | 真实数据库、Redis、Kafka、有限连接池和双实例一致性验证 | P1 |
| `docs/validation/campaign-config-cache-phase-02.md` | 交付和验证记录 | P1、P2 |
