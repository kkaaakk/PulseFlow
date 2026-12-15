# PulseFlow 主业务架构与部署

统一行为指标基线为 GitHub `main` 的 `b82cc1746d98c7af8b3fc4412b94b971eb02032e`（PR #25）。V9 将发送结果并入 `delivery_task`，V10–V11 为支付和购物车事实提供索引。V12 为每个用户和指标保存一条窗口结果，并记录汇总任务最近完成的业务日期。

此前，事件提交后要先更新 Redis 状态，再执行营销决策。定时圈选直读 MySQL 历史窗口结果，控制台独立维护缓存代际。现在，事件提交后直接进入决策，窗口指标由定时任务和查询回源统一更新。

```mermaid
flowchart LR
    Kafka --> Consumer[EventConsumer]
    Consumer -->|本地事务| Facts[(user_event)]
    Consumer -->|同一事务| Hourly[(user_metric_hourly)]
    Consumer -->|提交后| Event[EVENT 与 DELAYED 决策]
    Hourly --> Daily[DailyMetricJob]
    Daily --> Days[(user_metric_daily)]
    Days --> Window[WindowMetricJob]
    Hourly --> Window
    Facts -->|去重订单| Window
    Window -->|分页事务| Summary[(user_behavior_summary)]
    Summary -->|提交后的批次结果| Cache[(Redis 窗口 Hash)]
    Campaign[定时圈选与预览] -->|批量读| Cache
    Campaign -->|缺失用户批量回源| Summary
```

## 用户行为指标

核心链路使用 `CONTENT_VIEW`、`ADD_CART`、`REMOVE_CART`、`ORDER_PAID`、`CLICK`。HTTP 接入和历史回放继续兼容基线已接受的事件。原始事件、首次小时指标累加、可信点击或支付归因义务在一个 MySQL 事务中写入。重复事件从 `user_event` 加载规范上下文。

时间以 Java 的业务时区及 `effective_event_time` 为准。最近 7 天为 `[今天−6 日 00:00, 明天 00:00)`，最近 30 天为 `[今天−29 日 00:00, 明天 00:00)`。

| 指标 | 计算口径 |
|---|---|
| `active_days_7d` | 前 6 日的日指标和今日小时指标中，浏览或加购正计数的自然日去重数。 |
| `order_count_30d` | 从 `ORDER_PAID` 取已提交支付事实。每用户内的有效稳定 `orderId` 归入保留历史中最早一笔支付所在的窗口，缺少稳定标识时按 `event_id`。稳定标识为截去首尾空格后 1–256 UTF-8 字节的字符串或整数。零金额支付也计入。 |
| `spend_30d` | 前 29 日的支付日桶金额与今日支付小时桶金额求和。不同事件 ID 报告同一订单时，金额仍按事件求和，可能重复累计。 |

`DailyMetricJob` 每日按小时桶覆盖重算最近 29 个已结束的自然日，并清除计算日及之后的日桶。迟到事件在下一次日汇总的补算区间内才进入日指标，随后进入窗口刷新。若有效日即将移出区间或需要提前生效，在 Admin 对 `dailyMetricJob` 执行一次，参数为已结束的业务日期 `yyyy-MM-dd`，随后执行窗口任务。首次日汇总就绪以空参数的完整执行为准。今日行为和原始支付订单计数在下一轮窗口计算生效。

`WindowMetricJob` 固定 `user_profile.id` 高水位，每批最多 500 个账号，集合聚合后批量 UPSERT。窗口过期的值可减少至零，无行为账号也写出三个零值。每个账号的三个值与窗口时间在同一批事务中提交。

日汇总和全量窗口计算以 `user_metric_job_day` 记录各自完成的业务日期。窗口任务在日汇总未记录为当天完成时跳过本轮。窗口完成日期用于运行记录。圈选和预览按账号使用最新的完整结果，允许同时使用不同批次的有效结果。首次部署、缺失或超龄的页面暂停匹配，预览返回提示和空预估数。

### 窗口缓存一致性

MySQL 是权威来源。窗口 Job 在每批提交后用 Redisson `RBatch` 同步三个指标及原始 `calculated_at`。读取按页比较时间戳，最大陈旧时间默认 900 秒，由 `PULSEFLOW_WINDOW_MAX_AGE_SECONDS` 配置。全部命中时跳过摘要表，部分命中时按缺失用户批量查询并回填。MySQL 检查时间戳处于允许范围、窗口边界对应其实际计算日，且三个指标完整并来自同一计算时间。未来时间和字段缺失均视为不可用。查询异常向调用方传播。

Redis 读取异常时可整批回源。同步失败记录起始用户、数量和异常，MySQL 已提交结果可继续读取。缓存过期时刻取写入时间加 TTL 与计算时间加最大陈旧时间的较早值。回填沿用数据库中的计算时间。回填和主动同步并发时可能暂时覆盖较新的缓存，由下次同步或过期修正。

| 正常跨日示例 | 指标与圈选行为 |
|---|---|
| 23:55 | 窗口任务计算并提交当日结果。 |
| 00:00 | 日任务开始。如果日汇总还未完成，窗口任务跳过。圈选继续使用仍在时效范围内的上一轮结果。 |
| 00:05–00:06 | 日汇总已完成时，窗口任务逐批写入新结果，圈选可以读取仍有效的旧批次和已经提交的新批次。 |

调度间隔为 5 分钟，故障恢复时间取决于依赖可用性及任务完成情况。按默认有效期，23:55 计算的结果最迟使用到 00:10，即使缓存被回填。

## 资源清单

### MySQL 行为指标表

| 表 | 主要列和约束 | 职责 |
|---|---|---|
| `user_event` | 主键 `id`，唯一 `event_id`，`user_id`、`event_type`、`target_id`、`event_time`、`received_at`、`effective_event_time`、`clock_skew`、`properties`、创建时间、营销点击字段。V10–V11 生成并索引 `paid_order_id`、`cart_item_id`、`cart_cancelled`。 | 原始行为、支付、购物车变更和可信点击事实。 |
| `user_metric_hourly` | 主键 `id`，唯一 `(user_id, metric_hour, event_type)`，`event_count`、`duration_sum`、`amount_sum DECIMAL(12,2)`、创建与更新时间。 | 事件事务原子累加。 |
| `user_metric_daily` | 主键 `id`，唯一 `(user_id, metric_date, event_type)`，`event_count`、`duration_sum`、`amount_sum DECIMAL(20,2)`、创建与更新时间。 | 已结束自然日的覆盖式汇总。日金额精度覆盖多个合法小时桶的合计。 |
| `user_behavior_summary` | 主键 `id`，唯一 `(user_id, metric_type)`，`metric_value DECIMAL(20,2)`、`calculated_at`、`window_start`、`window_end`。 | 最新窗口结果，供圈选、预览、聚合与控制台读取。 |

`user_metric_job_day` 以 `job_name` 为主键，保存 `business_date`。两条记录分别表示日汇总和窗口任务完成的日期。用户账号与基础数据由 `user_profile` 管理，已保存的标签规则查询 `user_tag` 的最新值。

营销计划由 `campaign`、`campaign_rule`、`campaign_execution` 管理。`delivery_task` 保存触达意图、发布状态与最终发送事实，IN_APP 和 PUSH 以 `in_app_message`、`push_record` 保存渠道回执。可信点击和转化分别由 `click_event`、`attribution_task`、`attribution_record` 保存，活动绩效可汇总到 `campaign_performance_summary`。归因调度与失败重试都由 MySQL 承担；`data_compensation_task` 只承担营销决策失败后的重放，不再承担点击归因职责。

### Redis

| Key | 类型与职责 | 有效期及恢复 |
|---|---|---|
| `user:window:{userId}` | Hash，`active_days_7d`、`order_count_30d`、`spend_30d` 为十进制字符串，`calculated_at` 为业务时区的 ISO 本地时间 | TTL 默认 600 秒，由 `PULSEFLOW_WINDOW_CACHE_TTL_SECONDS` 配置，并受指标最大陈旧时间限制。主动同步和回源均可重建。 |
| `delay:pending:DELAYED_CAMPAIGN`、`delay:processing:DELAYED_CAMPAIGN` | ZSET，分数为到期或领取毫秒 | 无 TTL。Lua 领取及校验领取所有权，超过 5 分钟迁回 pending。 |
| `freq:user:{userId}:{date}` | String 用户日计数 | 24 小时，按日期隔离。 |
| `freq:campaign:{campaignId}:{userId}` | String 活动与用户计数 | 7 天，随新预占刷新。 |
| `freq:reserved:{taskId}` | String 任务重试预占 | 24 小时，重试复用已有预占。 |
| `dnd:user:{userId}`、`unsub:{channel}` | String 免打扰开关和 Set 渠道退订成员 | 无 TTL，依赖 Redis 持久化或配置重建。 |

下线的键为 `user:rt:*`、`user:daily:*`、`user:cart:*`、`user:cart-version:*`、`event:processed:*`、`user:window:generation`。缺少 `calculated_at` 的旧 Hash 和旧编码的 `calendar_snapshot` 视为未命中，由回源和任务同步替换。写入以原子批次替换 Hash 并设置绝对过期时刻。停稳旧消费者和执行器后，可在核准的 Redis 实例和逻辑库用 `SCAN` 与有界 `UNLINK` 清理退役命名空间。

### Kafka

| Topic | 生产与消费 | 分区与并发 |
|---|---|---|
| `pulseflow.raw.events` | `EventService` 等待 broker 确认，`EventConsumer` 提交事实后决策。组 `pulseflow-event-group`。 | 按用户分区，4 分区，消费者并发 4。 |
| `pulseflow.delivery` | 任务提交后由发布器通知 `DeliveryConsumer`。组 `pulseflow-delivery-group`。 | 按用户分区，2 分区，消费者并发 2。 |

两个监听器使用 `AckMode.RECORD` 和同步提交。监听器正常返回后提交 offset，基础设施异常按 Kafka 错误处理器的固定 1 秒重试配置重新投递。事件入库异常继续抛给 Kafka；营销决策异常写入 MySQL 补偿表后正常返回，由 `compensationJob` 重放，避免阻塞分区。

### XXL-JOB 与进程内任务

仓库注册九个 Bean Handler。Admin 默认独立部署于 `localhost:8081/xxl-job-admin`，执行器默认 `pulseflow-executor`，端口 9999。任务频率与阻塞策略通过 Admin 持久化。

| Handler | 职责 | 周期 |
|---|---|---|
| `dailyMetricJob` | 空参数重算最近 29 个已结束自然日 | 每天 00:00，`0 0 0 * * ?` |
| `windowMetricJob` | 分批提交窗口指标，再同步 Redis | 每 5 分钟，`0 0/5 * * * ?` |
| `campaignSelectionJob` | 恢复租约、建实例并圈选，每轮最多 10 个待执行实例 | 每分钟，`0 * * * * ?` |
| `dispatchRetryJob` | 每轮重发最多 100 个待发布任务 | 每分钟 |
| `retryCompensationJob` | 历史渠道回执、到期重试和超时恢复，每轮最多 100 条 | 每分钟 |
| `delayTaskRecoveryJob` | 每轮恢复最多 500 条超过 5 分钟的延迟任务 | 每分钟 |
| `campaignPerformanceSummaryJob` | 聚合发送、点击及转化 | 每 5 分钟 |
| `compensationJob` | 恢复超时任务并重放营销决策，每轮一条 | 每分钟 |
| `dataCleanupJob` | 清理旧点击、终态归因任务及 30 天前终态补偿任务 | 每日低峰 |

`DelayedTaskExecutor.executeDue` 每秒领取最多 50 条。`AttributionTaskConsumer` 每 30 秒扫描一次 MySQL 中的到期归因任务。

## 三种营销链路

### EVENT

`POST /api/events` → Kafka → `EventPersistenceService.persist` 提交原始事实、小时桶及关联义务 → `DecisionEngine.evaluate`。决策先在事务外读取 EVENT 和所需的 DELAYED 配置，再使用 `TransactionTemplate` 执行有效时间、规则和触达资格检查，写入即时任务及安排延迟营销。决策事务提交并归还连接后，发布器向 Kafka 投递并更新发布回执。发送去重键包含活动、用户和事件。

决策异常写入 `data_compensation_task`，监听器正常返回并提交 offset，由 `compensationJob` 从 `user_event` 读取规范事件后只重放决策。重放时事件、指标、点击、触达任务与延迟任务全部幂等，因此不会重复累计或重复触达；持续失败的决策也不会阻塞 Kafka 分区。

### 营销配置缓存

各 Java 实例保有独立的 Caffeine 缓存，缓存 Key 由触发类型与事件类型组成。EVENT 未命中时通过 MyBatis `LEFT JOIN` 从 MySQL 取活动和启用规则。DELAYED 读取活动基础配置，SCHEDULED 仍按活动独立查询规则。Caffeine 的 `cache.get(key, mappingFunction)` 合并同实例同 Key 的并发回源，成功的空结果也可缓存。调用方取得活动和规则的防御性拷贝，MySQL 查询异常向决策链路传播。

默认最大容量为 100 个 Key，由 `PULSEFLOW_CAMPAIGN_LOCAL_MAX_SIZE` 配置。`PULSEFLOW_CAMPAIGN_LOCAL_TTL` 默认 5 秒，从开始回源计时，命中读取沿用原期限。活动起止时间在决策时重新检查。

通过 `CampaignConfigWriter` 生效的活动或规则变更在 MySQL 提交后触发 Spring `AFTER_COMMIT`，清空当前实例缓存并发布到 `campaign:config-invalidation`。其他实例订阅后清空自己的缓存。Redis 在营销配置读写链路中仅提供失效广播，配置快照存在各 JVM。广播失败、通知丢失或失效与旧快照加载交错时，由原期限兜底。配置缓存提供最终一致性，暂停提交时仍可能有决策已取得旧快照并继续执行。直连 MySQL 的运维修改需要显式失效，或等待本地 TTL。

### SCHEDULED

到期活动的首个账号页可用后，`CampaignSelectionJob` 用版本条件推进计划槽，并同事务生成唯一的 `campaign_execution`。领取 PENDING 后按固定账号 ID 上界分页。`DecisionEngine.evaluateBatch` 用窗口指标匹配近 7 天活跃至少两日且近 30 天无支付的账号，再应用活动规则和触达资格。写事务校验并续约执行租约，复核账号，并以执行当天的窗口复核支付。去重键为执行 ID 与用户 ID。

首个账号页不可用时保留待触发的计划槽。执行中发现任一页的账号缺少完整有效指标时，原执行退回 PENDING，保留重试次数并记录原因。下次从第一页恢复，已提交的页由执行与用户去重键保护。全轮完成后进入 DONE。基础设施异常或 10 分钟租约过期继续使用既有失败重试，耗尽三次重试后进入 FAILED。

预览共享窗口读取、时效判断、召回谓词、规则比较及支付事实检查。预览遇到不可用页时返回空预估数和提示。站点基线需要候选指标齐备。实际触达还取决于活动状态、用户偏好与发送频控。支付在最终查询之后提交时仍有竞争窗口，已提交且可见的支付由复核排除。

### DELAYED

`DecisionEngine` 将加购事件有效时间加 `delay_seconds` 作为到期时间，以活动、用户及原始加购事实标识任务。Redis Lua 将到期任务从 pending 原子迁至 processing。`DelayedTaskExecutor` 检查活动与触达资格，`DeliveryTaskMapper.insertIfLatestCartAddition` 在建任务时要求该原始加购仍为最新商品项变更。相同有效时间下移除或支付优先，其余平局按数据库 ID。再次加购会使旧加购的任务失效。任务与触达共用去重键，处理失败保留 processing 并由超时任务恢复。

相同商品项的加购、移除和支付需使用一致的 `cartItemId`。Redis 整库丢失时，尚未生成触达任务的队列依赖原有持久化、补偿义务或 Kafka 重放恢复。支付或移除在最终插入的读视图之后才提交时仍有时间差。

### 统一发送与归因

三种触发创建发送任务，提交后发布到 Kafka，失败由 `dispatchRetryJob` 重发。消费者 CAS 领取任务，核对既有渠道回执、执行 Lua 频控并记录预占，再调用渠道发送。IN_APP 和 PUSH 以唯一渠道业务键写回执，任务状态可从已提交的回执恢复。EMAIL 沿用模拟发送和未知结果处理。

可信点击需来自受信入口，并在入库时校验任务存在、任务归属一致且不是终态不可投递；点击有效性不依赖发送回执可见性。原始支付与归因任务同事务提交。V11 对新任务按稳定订单身份去重。归因消费者在 5 分钟宽限后从 24 小时内选最近有效点击，以 MySQL 行锁和短事务持久化归因与任务完成状态；失败重试同样由 MySQL 退避，不使用 Redis 归因队列或对账。

## 发布操作

### 已保存规则核查

仓库演示和回放夹具的 EVENT 活动使用事件属性规则，SCHEDULED 活动使用窗口规则。V12 上线前应在目标数据库核查已启用规则，特别是手工配置的活动。

```sql
WITH enabled_rules AS (
    SELECT c.id AS campaign_id, c.name, c.status, c.trigger_type,
           r.id AS rule_id, r.rule_type, r.rule_config,
           JSON_UNQUOTE(JSON_EXTRACT(r.rule_config, '$.metricType')) AS metric_type,
           JSON_CONTAINS_PATH(r.rule_config, 'one', '$.metricType') AS has_metric,
           JSON_CONTAINS_PATH(r.rule_config, 'one', '$.tagName') AS has_tag
    FROM campaign c JOIN campaign_rule r ON r.campaign_id = c.id
    WHERE c.status IN ('ACTIVE', 'PAUSED', 'DRAFT') AND r.enabled = 1
)
SELECT * FROM enabled_rules
WHERE trigger_type IN ('EVENT', 'SCHEDULED') AND (
    rule_type NOT IN ('EVENT', 'PROFILE', 'FREQUENCY')
    OR (trigger_type = 'EVENT' AND rule_type IN ('PROFILE', 'FREQUENCY')
        AND (has_metric = 1 OR has_tag = 0 OR rule_type = 'FREQUENCY'))
    OR (trigger_type = 'SCHEDULED' AND (
        rule_type = 'EVENT' OR
        (rule_type IN ('PROFILE', 'FREQUENCY') AND (has_metric = 1 OR has_tag = 0 OR rule_type = 'FREQUENCY')
         AND (has_tag = 1 OR COALESCE(metric_type, '') NOT IN (
             'activeDays7d', 'active_7d', 'active_days_7d', 'orderCount30d', 'order_count_30d', 'spend30d', 'spend_30d'
         )))
    ))
)
ORDER BY campaign_id, rule_id;
```

EVENT 的指标规则在运行时返回不匹配。运营确认后，可将规则改为等价的当前事件属性条件，或单独建立使用现有窗口指标的 SCHEDULED 活动。无法等价迁移的活动可整体暂停，以保留原 AND 条件及审计记录，避免移除单条规则放宽匹配范围。SCHEDULED 仅从当前窗口读取上述三个指标及其别名。退役事实指标应按同样方式重审。DSL 草稿继续支持 `activeDays7d` 和 `orderCount30d` 的 AND 条件。

### V12 备份与核验

1. 停稳旧应用、旧指标任务和定时圈选。核查外部消费者是否使用窗口结果的多版本历史。仓库中的决策、控制台、Agent 人群聚合和回放校验均使用最新值。对历史业务先保留可用归档并完成切换。
2. 从实际业务库备份 `user_behavior_summary`、`user_metric_daily` 和本次将调整的活动配置。示例使用 MySQL 8 客户端，按环境填写主机、库名和备份路径。

   ```sh
   mysqldump --single-transaction --set-gtid-purged=OFF -h DB_HOST -u DB_USER -p PULSEFLOW_DB user_behavior_summary user_metric_daily campaign campaign_rule --result-file=pulseflow-before-v12.sql
   ```

3. 记录迁移前的不同用户指标对数量。执行 Flyway 到 V12，核查行数等于迁移前不同指标对数量，抽样比较保留值和窗口边界。有效自然日记录优先，随后按 `calculated_at` 和 ID 降序取一条。缺乏有效窗口的指标保留最新记录用于备查。MySQL DDL 会隐式提交，失败后先核对实际表结构及 Flyway 历史，再依据备份恢复。

   ```sql
   SELECT COUNT(*) AS rows_total, COUNT(DISTINCT user_id, metric_type) AS metric_pairs
   FROM user_behavior_summary;
   SHOW INDEX FROM user_behavior_summary WHERE Key_name = 'uk_user_metric';
   SELECT version, success FROM flyway_schema_history WHERE version = '12';
   ```

4. 按下节配置任务后，手动执行空参数 `dailyMetricJob`，成功后执行 `windowMetricJob`。核查当天两条完成记录、真实零值及 Redis TTL，再启动定时圈选。切换 User 360 时同步发布前端，用户详情新增 `lastActiveAt` 和 `todayViews`，移除原画像字段。仍有窗口未计算时，列表和详情显示缺失。

   ```sql
   SELECT job_name, business_date FROM user_metric_job_day ORDER BY job_name;
   SELECT user_id, metric_type, metric_value, calculated_at, window_start, window_end
   FROM user_behavior_summary WHERE user_id = 1024 ORDER BY metric_type;
   ```

   ```sh
   redis-cli HGETALL user:window:1024
   redis-cli TTL user:window:1024
   ```

### XXL-JOB Admin 配置

1. 在 **执行器管理** 将上述三个任务绑定到只含一个固定实例地址的执行器组。单实例环境可使用 `pulseflow-executor`。多副本环境可为指标和圈选单独配置一个手动注册的执行器组，这三个 Handler 指向同一固定执行器地址，其他调度按原组管理。Admin 和 Java 执行器采用同一业务时区并同步时钟。
2. 在 **任务管理** 查找三个 Bean Handler，各保留一条启用配置。先停止旧调度并等任务退出。调度类型选 **CRON** 并填写上表表达式，路由选 **FIRST**，阻塞处理选 **单机串行**（`SERIAL_EXECUTION`）。定时参数留空。建议使用以下失败重试和错过调度配置，首轮手工校验后再启动。

   | Handler | 失败重试次数 | 错过调度 |
   |---|---|---|
   | `dailyMetricJob` | 2 | 立即执行一次（`FIRE_ONCE_NOW`） |
   | `windowMetricJob` | 1 | 忽略（`DO_NOTHING`），等待下一轮 |
   | `campaignSelectionJob` | 1 | 忽略（`DO_NOTHING`），下一轮处理到期计划槽 |

3. 单机串行作用于接收实例中同一 Job ID 的任务队列，FIRST 路由取地址列表的首项。固定路由和单地址是这三项任务避免重叠的部署前提。切换地址前停止触发并等旧实例退出。多实例自动注册、多个活动 Job ID 或向不同节点手动触发会绕过此前提。 [XXL-JOB 阻塞策略](https://github.com/xuxueli/xxl-job/blob/2.4.1/xxl-job-core/src/main/java/com/xxl/job/core/enums/ExecutorBlockStrategyEnum.java) [FIRST 路由实现](https://github.com/xuxueli/xxl-job/blob/2.4.1/xxl-job-admin/src/main/java/com/xxl/job/admin/core/route/strategy/ExecutorRouteFirst.java)
4. 在 Admin 配置 SMTP（`spring.mail.*`），为三个任务填写值班告警邮箱，并在测试环境验证失败日志和邮件。Admin 可在重试期间发送失败告警。日指标未就绪导致的窗口跳过和指标超龄导致的圈选暂停属于业务等待，可通过执行日志、`user_metric_job_day` 和抽样的 `calculated_at` 核验。 [失败监控实现](https://github.com/xuxueli/xxl-job/blob/2.4.1/xxl-job-admin/src/main/java/com/xxl/job/admin/core/thread/JobFailMonitorHelper.java) [邮件告警实现](https://github.com/xuxueli/xxl-job/blob/2.4.1/xxl-job-admin/src/main/java/com/xxl/job/admin/core/alarm/impl/EmailJobAlarm.java)
5. 重试耗尽时，先在 **任务日志** 查看调度和执行错误并修复依赖。日汇总失败时，以空参数执行一次 `dailyMetricJob`，确认业务日期更新后执行 `windowMetricJob`。窗口任务单独失败时，日汇总就绪后补跑窗口任务即可。确认样本窗口有完整且未超龄的三个指标后，等待下一分钟或手动执行一次 `campaignSelectionJob`。逐活动的 PENDING 实例由原执行机制恢复。人工补跑沿用同一 Job ID 和固定地址。
6. 在 Admin 的独立数据库核查每个 Handler 只有一条启用记录且地址列表只有一个目标。若仍有历史 `tagRecalcJob`，继续使用原下线说明。 [历史任务下线 SQL](operations/retire-tag-recalc-xxl.sql)

   ```sql
   SELECT j.id, g.app_name, g.address_type, g.address_list, j.executor_handler,
          j.schedule_type, j.schedule_conf, j.executor_param, j.executor_route_strategy,
          j.executor_block_strategy, j.misfire_strategy, j.executor_fail_retry_count,
          j.alarm_email, j.trigger_status
   FROM xxl_job_info j JOIN xxl_job_group g ON g.id = j.job_group
   WHERE j.glue_type = 'BEAN'
     AND j.executor_handler IN ('dailyMetricJob', 'windowMetricJob', 'campaignSelectionJob')
   ORDER BY j.executor_handler, j.id;
   ```

## 验证范围

时效调整通过 Java 多模块构建、31 项定向单测、11 项 MySQL、Redis、Kafka 集成用例和 9 项 Functional 离线用例。覆盖日汇总就绪检查、跨日读取、Redis 与 MySQL 时效一致性、回填期限、后续分页暂停恢复以及支付复核、补偿和延迟触达。V12 及原链路的验证见 [PR #26 记录](https://github.com/kkaaakk/PulseFlow/pull/26)。

目标 Admin 配置、SMTP 告警和规模化窗口刷新仍需在目标环境核验。本地验证采用定向用例，完整 Functional Replay 和容量压测未执行。上一轮营销主链路的历史验收见 [PR #25 合并评审](validation/pr25-final-review.md)。
