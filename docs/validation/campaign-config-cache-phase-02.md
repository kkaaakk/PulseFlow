# PulseFlow Phase 02.1～02.3 营销决策配置缓存交付报告

基线是 GitHub `main` 的 `d6fc641816766393d68349b23728589c12a39b62`。开发分支为 `codex/phase-02-campaign-cache`，在原工作区切换。提交和评审状态以 Draft PR 的提交列表为准。

## Phase 02.1 配置读取与 SQL

EVENT 候选、EVENT 启用规则和 DELAYED 候选由 `CampaignConfigService` 提供。五种模式使用同一个 `DecisionEngine` 和同一套规则解析、用户标签匹配及触达资格逻辑。DELAYED 入队读取活动基础配置，消费端仍按任务执行时的活动状态和购物车事实创建触达。SCHEDULED 保持原来的按活动读取启用规则。

EVENT 联合查询按 `ACTIVE`、`EVENT` 和 `FIND_IN_SET(eventType, event_types)` 过滤。MyBatis 用活动 ID 聚合 `LEFT JOIN campaign_rule` 的结果，`enabled = 1` 在 `ON` 条件中，`notNullColumn` 避免给无启用规则的活动生成空规则对象。规则按优先级升序执行，EVENT 的两种 SQL 读取方式都以规则 ID 为同优先级的排序依据。

`ORIGINAL` 保留活动列表查询加逐活动规则查询。未到开始时间或已过结束时间的活动在规则取数前短路。四种候选方案的 EVENT 读取使用联合查询，DELAYED 在所有模式中均为单次活动查询。起止时间在每次决策中按当前时间判断，起止边界包含在活动窗口内。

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

Caffeine 使用 `maximumSize`、`recordStats` 和原子的 `get(key, mappingFunction)`。写后过期使用原生可变时长 `Expiry`，取本地 TTL 与快照原截止时间的较小剩余时长，读命中沿用现有期限。Redis 命中后沿用快照截止时间回填本地。MySQL 回源使用短只读 `REQUIRES_NEW`，避免从外层事务已经建立的读视图回填。快照截止时间从开始回源计算，Redis 回填时只写剩余 TTL。已经过期的查询结果可以返回给发起查询的调用方，后续调用重新查询。 [Caffeine 过期策略](https://github.com/ben-manes/caffeine/wiki/Eviction) · [Spring 事务传播](https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/tx-propagation.html)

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

## Phase 02.3 功能与一致性验证

五个参数化用例使用相同的配置形状、事件输入和用户状态。候选活动、规则内容和顺序、缺失规则、事件类型及状态过滤、起止时间和空候选断言均通过。重复处理同一个 ADD_CART 事件后，各组都只有三条不同活动的触达任务和一条延迟队列成员，执行时间相同。该夹具的首次决策中，`ORIGINAL` 进行两次活动查询及四次规则查询。其余模式从冷状态各执行一次 EVENT JOIN 及一次 DELAYED 活动查询。这些是用例内的查询数断言。

真实依赖用例覆盖正、负结果缓存，L1 或 L2 命中，L2 回填 L1，过期回源，同实例并发加载，跨实例 Pub/Sub，提交与回滚后的状态，活动自然到期，Redis 读写及失效故障和 MySQL 异常。缓存套件对 Kafka 发布器使用替身，实际触达任务使用真实 MySQL 去重，延迟入队使用真实 Redis。Phase 01 的端到端套件使用真实 Kafka。

### 陈旧窗口

- Redis 并发用例将 TTL 设为 2.5 秒。在真实 SELECT 读出旧值后提交暂停，随后放行回填。本次在暂停提交后约 738 ms 仍观察到旧值，约 2,488 ms 时已观察到新结果。将 SELECT 阻塞到原期限之后时，在途调用返回旧值，Redis 未回填该值。
- Caffeine 用例将本地 TTL 设为 2 秒，用 Redis ACL 禁用写入实例的发布命令。暂停已提交且写入实例立即重新读取到新状态。对端在提交后 77 ms 时已用旧值产生一条触达，约 2,045 ms 时观察到对端已读到暂停状态，此后另一事件产生零条触达。
- 外层 MySQL 可重复读事务仍能看见暂停前的活动，缓存回源的独立事务读到暂停后的状态并回填空集合。

该设计提供最终一致性。并发读可以在暂停提交后完成旧值回填，已获得旧快照的决策可以生成一次新的 EVENT 触达任务。最新读取在原快照期限内收敛。DELAYED 执行阶段仍重新检查活动是否有效。独立回源事务在高并发未命中时需要额外的数据库连接，连接池容量会影响冷态实验。跨实例期限使用应用的绝对时间，实验应使用时钟同步的实例。

### 实际命令与数量

在 `pulseflow/` 下使用 Java 17、Maven 3.6.1 和 Docker Desktop 运行。集成套件通过 Testcontainers 启动 MySQL 8.0、Redis 7.2 和 Kafka 3.7。

```powershell
mvn -B -ntp -pl pulseflow-campaign -am test '-Dtest=DecisionEngineTest,CampaignDraftServiceTest' '-Dsurefire.failIfNoSpecifiedTests=false'

$env:PULSEFLOW_TEST_DOCKER = 'true'
$env:PULSEFLOW_CAMPAIGN_CONFIG_MODE = 'ORIGINAL'
mvn -B -ntp clean verify

$env:PULSEFLOW_CAMPAIGN_CONFIG_MODE = 'MULTI_LEVEL'
mvn -B -ntp -pl pulseflow-boot -am verify '-Dtest=EventConsumerTest,CompensationJobTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dit.test=MarketingClickPipelineIT#decisionFailureIsIsolatedIntoCompensationAndReplayedWithoutBlockingThePartition' '-Dfailsafe.failIfNoSpecifiedTests=false'
```

| 执行 | 测试数 | 通过 | 失败或错误 | 跳过 |
| --- | ---: | ---: | ---: | ---: |
| 定向决策与草稿单测 | 15 | 15 | 0 | 0 |
| `clean verify` 单元测试 | 167 | 167 | 0 | 0 |
| `clean verify` 集成测试 | 108 | 108 | 0 | 0 |
| `MULTI_LEVEL` 补偿定向回归（11 项单元，1 项集成） | 12 | 12 | 0 | 0 |

`clean verify` 的 108 项集成测试包括新增的 `CampaignConfigIT` 29 项，以及以下原有套件。

| 原有套件 | 通过 | 关键覆盖 |
| --- | ---: | --- |
| `MarketingClickPipelineIT` | 53 | 决策补偿和重放、任务幂等与故障恢复、发送、点击与支付归因、定时及延迟链路 |
| `EventIdempotentConsumptionIT` | 4 | Kafka 消费幂等、事件持久化与指标累加 |
| `DeliveryTaskMigrationIT`、`MarketingClickMigrationIT`、`BusinessRuntimeBootstrapIT` | 18 | 触达、点击与业务库迁移 |
| `AgentMetricQueryIT`、`AgentTelemetryMysqlIT` | 4 | 指标查询与遥测数据验证 |

`MULTI_LEVEL` 的定向端到端用例验证了决策失败写入补偿、同 Kafka 分区的后续事件继续入库、补偿重放只生成一条发送任务，且已累加的指标保持原值。

计划内的功能与后端回归均执行。正式 Java Benchmark、JMeter 压测和最终选型属于 Phase 02.4。

## Phase 02.4 准备

- 固定数据、事件和规则，通过 `config-mode` 分别启动五组。通过配置读取服务的 `eventCandidates` 和 `delayedCandidates` 预热指定 Key，预热无需创建触达任务。
- 冷态可以在独立实验 Redis 清理 `campaign:config:*` 匹配的键，再发布 `campaign:config-invalidation` 或重启含 Caffeine 的实例。各组使用独立缓存环境，热态和冷态按同样的夹具重置。
- 实验进程可从现有 Micrometer `MeterRegistry` 采集下表，或在实验环境启用 Actuator 的 `metrics` 端点。按 `mode` 查看计数和计时，仅采集固定标签，避免逐事件额外日志。
- 现有 `testing/metrics-benchmark` 聚焦画像与窗口指标，脚本按固定历史提交构建。Phase 02.4 可参考该套件的隔离夹具和冷暖实验方式，正式 Java Benchmark、JMeter 脚本和性能结论留到该阶段。

| 指标 | 口径 |
| --- | --- |
| `pulseflow.campaign.config.mysql.queries` | 配置 Mapper 调用数，`statement` 为 `campaigns`、`rules`、`join` |
| `cache.gets`，`cache=campaign.config` | Caffeine 原生 hit/miss，命中率为 hit 除以 hit 与 miss 之和 |
| `pulseflow.campaign.config.redis.reads` | `result=hit/miss/error`，与 MySQL 计数合看可区分 Redis 命中与回源 |
| `pulseflow.campaign.config.read` | `stage=candidates/rules`，统计候选和规则读取各自用时 |
| `pulseflow.campaign.decision` | EVENT 及 DELAYED 调度决策方法体总用时，数据库提交与提交后投递在计时之外 |

## 变更文件

| 文件 | 职责 |
| --- | --- |
| [Campaign.java](../../pulseflow/pulseflow-common/src/main/java/com/pulseflow/entity/Campaign.java)、[CampaignRule.java](../../pulseflow/pulseflow-common/src/main/java/com/pulseflow/entity/CampaignRule.java) | 增加 Lombok `toBuilder`，复用现有实体进行浅拷贝 |
| [CampaignMapper.java](../../pulseflow/pulseflow-common/src/main/java/com/pulseflow/mapper/CampaignMapper.java) | 声明 EVENT 联合查询 |
| [CampaignConfigRow.java](../../pulseflow/pulseflow-common/src/main/java/com/pulseflow/mapper/model/CampaignConfigRow.java) | MyBatis 父记录和规则集合 |
| [CampaignMapper.xml](../../pulseflow/pulseflow-common/src/main/resources/mapper/CampaignMapper.xml) | 定义 LEFT JOIN、活动及规则 resultMap |
| [pulseflow-campaign/pom.xml](../../pulseflow/pulseflow-campaign/pom.xml) | 声明 Caffeine 与 Micrometer |
| [CampaignConfig.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/config/CampaignConfig.java) | 配置与规则列表及快照拷贝 |
| [CampaignConfigProperties.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/config/CampaignConfigProperties.java) | 模式、容量、TTL 绑定与校验 |
| [CampaignConfigQueries.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/config/CampaignConfigQueries.java) | 原始与联合 SQL，缓存回源事务 |
| [CampaignConfigService.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/config/CampaignConfigService.java) | 统一候选读取与原始规则延迟取数 |
| [CampaignConfigCache.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/config/CampaignConfigCache.java) | 加载、回填、过期与失效 |
| [CampaignConfigMetrics.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/config/CampaignConfigMetrics.java) | 查询、命中及用时指标 |
| [CampaignConfigWriter.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/config/CampaignConfigWriter.java)、[CampaignConfigChanged.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/config/CampaignConfigChanged.java) | 事务内配置写入及变更事件 |
| [DecisionEngine.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/decision/DecisionEngine.java) | 接入统一读取并计量决策方法体 |
| [CampaignDraftService.java](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/draft/CampaignDraftService.java) | 草稿确认复用配置写入服务 |
| [DecisionEngineTest.java](../../pulseflow/pulseflow-campaign/src/test/java/com/pulseflow/campaign/decision/DecisionEngineTest.java)、[CampaignDraftServiceTest.java](../../pulseflow/pulseflow-campaign/src/test/java/com/pulseflow/campaign/draft/CampaignDraftServiceTest.java) | 更新单元测试装配，保留现有决策和草稿断言 |
| [application.yml](../../pulseflow/pulseflow-boot/src/main/resources/application.yml) | 可切换模式和参数，默认 ORIGINAL |
| [CampaignConfigIT.java](../../pulseflow/pulseflow-boot/src/test/java/com/pulseflow/campaign/config/CampaignConfigIT.java) | 真实数据库、Redis 及双实例功能和一致性验证 |
| `docs/validation/campaign-config-cache-phase-02.md` | 交付和验证记录 |
