# PulseFlow — 当前架构与 Agent 接入边界

PulseFlow Java 保存事件和用户行为指标，执行 Campaign 规则、频控、触达、归因，并计算人群与 Campaign 绩效。独立 Python Agent Service 负责 LLM 调查、假设、证据和结构化输出。

```text
未来 Python Agent Service
         │ HTTP Tool Calls
         ▼
PulseFlow Java Business APIs
   ├─ Profile / Metrics
   ├─ Campaign DSL Validation / Audience Preview
   ├─ Campaign Draft / Confirm
   ├─ Campaign Performance
   └─ Attribution
         │
         ▼
   MySQL / Redis / Kafka
```

Java 不直接请求 LLM，也没有 Prompt Runtime 或模型 JSON 解析层。未来提交的 Campaign Proposal 必须经过 Java 的字段、类型、操作符、时间、频控和优惠事实校验；Sa-Token 身份、归属校验和人工确认仍由 Java 执行。

# 三、五条核心确定性业务链路

## 链路 1：行为接入与幂等消费

### 3.1.1 接入流程

```text
POST /api/events
  ↓
校验 eventId / userId / eventType / eventTime 等字段
  ↓
计算 receivedAt / effectiveEventTime / clockSkew
  ↓
以 userId 作为 Kafka Key
  ↓
pulseflow.raw.events
```

同一用户事件以 `userId` 作为 Kafka Key，目的是尽量保证同一用户在同一分区内的事件顺序。

### 3.1.2 EventConsumer 两阶段

```text
Kafka 原始事件
  → EventPersistenceService.persist
      MySQL 事务写入 user_event、user_metric_hourly、可信点击或归因义务
  → 提交后 DecisionEngine.evaluate
      EVENT 规则触发触达任务
      ADD_CART 可触发 DELAYED 队列任务
  → 决策异常写入 data_compensation_task，监听器正常返回
```

### 3.1.3 MySQL 幂等语义

`user_event.event_id` 防止重复写事实。首次成功插入时原子累加对应小时桶。事务失败时事实、小时桶及事务内业务一起回滚。重复消费从 MySQL 读取规范事件后重试决策，触达任务由业务键去重。

### 3.1.4 失败重投与补偿

事件入库和营销决策使用不同的失败契约：

- **入库失败**：异常从监听器抛出，offset 不提交，Kafka 容器按固定间隔重投。重投安全的前提是重复事件只加载 MySQL 规范事实、点击事实有 `source_event_id` 唯一键、触达任务由稳定业务键去重、延迟任务幂等加入。
- **决策失败**：写入 `data_compensation_task`（仅保存 `event_id`、状态、重试次数、到期时间与安全错误码），写入成功后监听器返回并提交 offset。`compensationJob` 定时领取到期任务，按 `event_id` 从 `user_event` 读取规范事件后只重放营销决策，不重复累加指标、不重建点击事实或归因任务。
- **补偿写入失败**：异常继续抛给 Kafka，已提交的事件被重投，不会出现“事件已入库但决策无恢复依据”的空窗。

这样持续失败的营销决策只占用补偿任务，不会阻塞该 Kafka 分区，后续用户行为事件仍可正常入库。

### 3.1.5 转化事件

`ORDER_PAID` 同时提供支付事实和归因目标。事件事务通过 `AttributionService.onTargetEvent(...)` 建立归因等待任务。

---

## 链路 2：用户行为指标

`DailyMetricJob` 每天覆盖重算最近 29 个已结束自然日。`WindowMetricJob` 每 5 分钟按账号主键分页合成历史日指标和今日小时指标，支付订单数用原始支付事实去重。每批用户的三个指标一起提交到 `user_behavior_summary`，成功提交后用 Redisson `RBatch` 写入 Hash 并设置 TTL。

`ProfileService` 批量读取 Redis，将缺失、不完整或超龄的用户一起回源 MySQL，并按原始 `calculated_at` 回填。零值显式保存。窗口结果默认在计算后 15 分钟内有效，可以跨业务零点。Redis 同时受自身 TTL 和计算时间限制。窗口计算等待当天日汇总完成，定时圈选按各页的指标时效推进。指标、迁移与调度见 [主业务架构与部署](docs/marketing-core-convergence.md)。

---

## 链路 3：Campaign 决策与三种触发模式

Campaign 有三种触发模式：

```text
EVENT
DELAYED
SCHEDULED
```

### 3.3.1 EVENT：事件即时触发

```text
EventConsumer 已提交事件
  ↓
DecisionEngine.evaluate(event)
  ↓
事务外读取 EVENT 与所需的 DELAYED 配置
Caffeine 未命中时从 MySQL 加载，EVENT 使用 MyBatis LEFT JOIN
  ↓
TransactionTemplate 开启决策事务并检查活动有效期
  ↓
读取当前事件属性与仍适用的标签条件
  ↓
规则全部匹配
  ↓
UserPreferenceService 快速预过滤
  ↓
生成 dedup_key
  ↓
DeliveryService.insertPendingEventTask(...)
  ↓
事务提交并归还连接 → Kafka 投递 → 更新发布回执
```

预过滤包括免打扰、退订、已转化等不应该继续创建触达任务的场景。

每实例使用 Caffeine Cache Aside 合并同 Key 加载。活动和规则提交后清理本地缓存，并用 Redis Pub/Sub 通知其他实例。 [配置与一致性边界](docs/marketing-core-convergence.md#营销配置缓存)

### 3.3.2 DELAYED：延迟触发

典型场景：加购后一定时间仍未购买。

```text
ADD_CART
  ↓
DecisionEngine 匹配 DELAYED Campaign
  ↓
生成 delayed task id
  ↓
Redis ZSET pending
  ↓
到期后 Lua 原子 pending → processing
  ↓
DelayedTaskExecutor 再检查条件
  ↓
条件仍满足 → 创建 delivery_task
条件已失效 → 取消
```

延迟任务由 Redis ZSET 排序和恢复。到期后由 MySQL 条件插入核对原始加购与该商品最近一次变更。相同有效时间下移除或支付优先。Redis 全量丢失时，未生成发送任务的延迟队列缺少自动对账来源。

### 3.3.3 SCHEDULED：定时圈选

定时 Campaign 不会给每个活动动态创建一个 XXL-JOB。

系统使用统一：

```text
CampaignSelectionJob
```

流程：

```text
扫描到期 ACTIVE + SCHEDULED Campaign，检查首个账号页的窗口时效
  ↓
同事务推进 next_trigger_at + version 并创建 campaign_execution(PENDING)
  ↓
CAS：PENDING → RUNNING
  ↓
分页扫描账号启用的用户
  ↓
Redis 批量读窗口指标，缺失账号批量回源 MySQL
  ↓
DecisionEngine.evaluateBatch(...) 匹配同一套窗口规则与触达资格
  ↓
批量复核 MySQL 支付事实 → delivery_task
  ↓
execution DONE
```

`campaign_execution` 把“一次 Campaign 调度”实体化，使某一轮定时圈选具备独立状态和 dedup 语义。

定时 Campaign 的去重键为：

```text
{campaignExecutionId}:{userId}
```

因此同一天允许有不同 execution，不会被简单“按日期去重”误伤。

### 3.3.4 决策异常传播约定

当前 `DecisionEngine` 区分：

```text
条件未通过或触达键已经存在
  → 跳过

基础设施异常（DB / Redis / Kafka 等）
  → 向上抛
```

事件触发场景由 `EventConsumer` 将**入库**异常直接抛给 Kafka 重投；**决策**异常写入补偿表，由 `compensationJob` 重放，避免阻塞分区。定时场景由 `CampaignSelectionJob` 将 execution 置为待重试状态。若发现窗口页缺失或超龄，则保留原执行为 PENDING 并等待窗口恢复，重试次数保留原值。

---

## 链路 4：触达执行与频控

这是旧文档里容易被 AI 新链路遮掉的一条关键核心链路。

### 3.4.1 DeliveryTask 创建

DecisionEngine 不直接发消息，只创建：

```text
delivery_task
```

并生成业务去重键：

| 类型 | dedup_key |
|---|---|
| EVENT | `{campaignId}:{userId}:{eventId}` |
| DELAYED | `{campaignId}:{userId}:{cartItemId}:{addCartEventId}` |
| SCHEDULED | `{campaignExecutionId}:{userId}` |

`delivery_task.uk_dedup` 保证同一个业务动作不会重复创建任务。

### 3.4.2 轻量 Outbox 投递

`DeliveryService`：

```text
INSERT delivery_task
  status = PENDING
  dispatch_status = PENDING
  ↓
发送 Kafka pulseflow.delivery
  ↓
Broker ACK 成功
  ↓
dispatch_status = PUBLISHED
```

如果 Kafka 投递失败，数据库中的任务仍保留为 `dispatch_status=PENDING`，由 `DispatchRetryJob` 后续重发。

### 3.4.3 DeliveryConsumer 抢占

消费者拿到任务后不会直接发送，而是先：

```text
UPDATE delivery_task
SET status = PROCESSING
WHERE id = ? AND status = PENDING
```

只有影响行数为 1 的消费者实例继续执行。

这解决重复 Kafka 消息或多消费者并发情况下的重复处理问题。

### 3.4.4 Lua 原子频控

发送前调用 `FrequencyControlService`。

使用三个 Redis Key：

```text
freq:user:{userId}:{date}
freq:campaign:{campaignId}:{userId}
freq:reserved:{taskId}
```

Lua 在一次原子操作内完成：

```text
检查 task 是否已经占过额度
  ↓
检查用户日频控
  ↓
检查 Campaign 周频控
  ↓
INCR 两级计数
  ↓
写 freq:reserved:{taskId}
```

因此两个并发实例不会同时“检查通过后一起加一”。

`freq:reserved:{taskId}` 还保证同一个 delivery task 在失败重试时只消耗一次频控额度。

### 3.4.5 渠道幂等

当前支持：

```text
IN_APP
PUSH
EMAIL（MVP 模拟）
```

站内信：

```text
in_app_message.business_key = taskId
UNIQUE KEY
```

模拟 Push：

```text
push_record.business_key = taskId
UNIQUE KEY
```

因此如果“渠道写入成功，但 delivery_task 状态更新前进程宕机”，重试时命中业务唯一键，不会生成第二条站内信/Push。

EMAIL 当前仍属于 MVP 模拟路径。真实外部 SMTP 无法仅依赖本地数据库做到绝对 exactly-once，未来接真实邮件服务时需要结合供应商业务幂等能力进一步加强。

### 3.4.6 失败与恢复

```text
渠道发送失败
  ↓
delivery_task = WAIT_RETRY
retry_count + 1
next_retry_at = backoff time
```

`RetryCompensationJob` 负责恢复：

```text
WAIT_RETRY 到期
  ↓
PENDING + dispatch_status=PENDING
  ↓
DispatchRetryJob 再投 Kafka
```

同时会处理长时间卡在 `PROCESSING` 的任务，超过最大重试次数后进入 `FAILED`。

---

## 链路 5：点击与转化归因

### 3.5.1 当前归因模型

```text
CLICK_LAST_TOUCH
```

目标：一个转化事件只归因给归因窗口内最近一次有效点击。

### 3.5.2 完整流程

```text
消息发送（发送状态与回执可见性不参与点击有效性）
  ↓
用户点击
  ↓
click_event（可信来源 + 任务归属 + 唯一 source_event_id）
  ↓
ORDER_PAID 等目标事件进入 EventConsumer
  ↓
attribution_task（PENDING，next_retry_at=宽限到期）
  ↓
AttributionTaskConsumer 扫描 MySQL 到期任务
  ↓
短事务行锁 + 24h 内有效 click_event
  ↓
过滤 click_time < target_event_time
  ↓
选择最近一条 click
  ↓
attribution_record
```

### 3.5.3 防重复归因

```text
attribution_record.uk_target_event_id
```

保证同一个目标转化事件最多生成一条归因记录。

### 3.5.4 为什么有宽限窗口

Kafka userId 分区只能减少同一来源事件乱序，不能完全消灭客户端网络延迟、跨来源到达时间差等问题。

因此目标转化事件到达后不会立刻最终归因，而是先进入等待队列，给稍晚到达的点击事件一个短暂宽限时间。

### 3.5.5 失败重试与并发

执行失败后，`recordFailure` 在独立事务内先用 `SELECT ... FOR UPDATE` 锁定任务行，再重新校验状态与到期时间：

- 已进入 `MATCHED`/`EXPIRED`/`FAILED` 的任务不会被旧失败处理修改或重新激活；
- 其他实例已经安排下一轮退避时，重复失败直接跳过；
- 执行失败携带加锁时观察到的重试轮次，行内轮次已经推进的迟到失败同样跳过。

退避依次为 30、60、120、240 秒；第 5 次失败直接进入 `FAILED`，不存在第 5 次失败后的 480 秒退避。

---


# 四、Campaign 规划与分析

`com.pulseflow.campaign.dsl` 定义 Campaign DSL。`CampaignDslValidator`、`CampaignFieldRegistry` 和 `DslToRuleConverter` 将合法条件转为 `CampaignRule`。`SqlAudiencePreviewService` 复用定时圈选的窗口条件和支付事实复核，生成 `estimatedCount`、`dataVersion` 和 warnings。`CampaignDraftService` 管理草稿编辑、过期、预估刷新、归属和幂等确认，REST 路径为 `/api/campaign-drafts`。`CampaignContentValidator` 检查长度、禁词、PII 模式与优惠事实。

`AudienceMetricsAggregator` 计算聚合人群指标。`PerformanceSummaryCalculator` 读取 Delivery、Click 和 Attribution，持久化 `campaign_performance_summary`。`CampaignPerformanceSummaryJob` 仅调用该确定性计算器。指标公式、精度、空值和基线定义见 [指标口径字典](docs/campaign-metrics-glossary.md)。

# 五、依赖与持久化

Maven 模块为 `common`、`event`、`profile`、`campaign`、`job`、`simulator`、`boot`。Campaign 可以读取 Profile 和公共 Mapper；Profile 不依赖 Campaign，因此没有循环依赖。Job 依赖 Campaign，Boot 汇总各业务模块。仓库不再包含 Java AI 模块。

Flyway V1–V5 为不可变历史。`campaign_ai_draft` 仍承载草稿，`campaign_performance_summary` 仍承载绩效摘要；`ai_generation_record`、`campaign_ai_review` 和 `campaign_content_variant` 暂时只保留表结构，不再有 Java runtime 读写。后续 schema 清理由独立 migration 完成。

# 六、可靠性与验证

事件 `eventId` 幂等、Kafka at-least-once、Redis 补偿、Campaign 规则决策、频控 Lua 原子配额、Delivery 去重和 Last-Touch 归因的业务语义保持不变。测试与 CI 流程见 [工程验证](docs/engineering-verification.md)，本轮移动与删除明细见 [Preparation Report](docs/agent/pydantic-ai-preparation-report.md)。


## Delivery V9 数据模型精简

任务与发送结果统一到 delivery_task；历史结果迁移和完整字段、恢复、指标与停机部署规则见 [合并设计](docs/delivery-task-consolidation.md)。delivery_record 已移除，不再进行双写。
