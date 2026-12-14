# 营销 CLICK 链路与运维说明

## 调用与事务

```text
POST /api/events
  EventController → EventService（服务端认证来源、修正时钟、Kafka broker ACK）
  pulseflow.raw.events → EventConsumer
    EventPersistenceService.persist（单个 MySQL 事务）
      user_event（唯一 event_id，原始行为及处理状态）
      user_metric_hourly（仅首次事件原子累加）
      ClickEventService.recordClick（营销分类与业务校验）
        可信且任务归属一致 → click_event（唯一 source_event_id）+ VALID
        确定无效 → REJECTED + 安全原因码
      ORDER_PAID → attribution_task（同事务，next_retry_at = 宽限到期）
    DecisionEngine（异常写入 data_compensation_task，监听器正常返回）
  compensationJob（XXL-JOB，读取 user_event 规范事件并只重放营销决策）
  AttributionTaskConsumer（每 30s 扫描到期 PENDING → 短事务匹配）
  PerformanceSummaryCalculator / Web / Agent
```

`user_event` 保留统一原始行为；`click_event` 只承载营销事实，保留自增主键；`attribution_record.click_event_id` 保留真实点击和触达任务引用。普通 CLICK 缺少 `properties.taskId` 时不产生营销事实。存在该字段才校验：JSON 正整数且不溢出 Long、来源可信、任务存在且属于同一用户、可选 clickSource 是非空且不超过 64 字符的字符串（缺省采用任务渠道）。

点击有效性**不再依赖发送状态或 `sent_at`**。发送回执与点击可能以任意顺序可见；等待 `SENT` 曾引入 `PENDING` 点击、`MARKETING_CLICK` 补偿、可见性重试与耗尽状态。现在只有终态不可投递任务（`CANCELLED`/`FAILED`，永远不会再发送）仍按 `TASK_NOT_SENT` 拒绝，`PENDING`/`PROCESSING`/`WAIT_RETRY` 不是有效性闸门。

不捕获 MySQL 写入故障并将其当作业务拒绝。仅原始事件 INSERT 的 DuplicateKey 被处理；其他异常抛出事务代理，事件、指标、点击或归因任务整体回滚，由 Kafka 重投。重复事件锁定并加载首次 MySQL 事实，不能通过重报改变用户、任务、事件时间或可信来源，也不重复累计指标。`click_event.source_event_id` 数据库唯一键负责并发兜底，插入采用幂等 upsert。幂等不依赖先查后插。

所有业务时间统一为 `effective_event_time`，精确到毫秒；点击时间直接取该值。保留原有接入时钟偏差算法（`abs(skew).toMinutes() > 5` 时改用接收时间，因此原算法按整分钟截断），不以消费/补偿执行时间代替点击时间。归因范围为 `[purchase_time - 24h, purchase_time)`，购买后 5 分钟宽限，模型仍为 `CLICK_LAST_TOUCH`；同毫秒点击按点击主键倒序确定顺序。

## 可信上报边界

`/api/events` 保持公开。普通浏览器可以伪造 userId/taskId，不能因此升级为可信营销事实。受信**服务端**通过 `X-PulseFlow-Event-Token` 上报，配置 `PULSEFLOW_EVENTS_TRUSTED_SOURCE_TOKEN`，至少 32 字符，最多使用 512 字符的令牌。空配置默认关闭营销提升，错误令牌也只保留原始事件。来源标记由 EventService 从请求头生成，在 Kafka 顶层传递并持久化；客户端 properties 或未知顶层字段不能覆盖它。令牌不进入 Kafka、MySQL、响应或业务日志。

“点击与触达任务关联”的证明链是：受信上游依据自身登录/交易上下文确定真实 userId 与 taskId，服务端令牌证明来源；入库时再要求任务存在、任务 `user_id` 与事件 `user_id` 一致、任务不是 `CANCELLED`/`FAILED`，并由 `uk_click_source_event` 保证同一原始事件只产生一条营销事实。仅凭客户端传入的 taskId 无法获得信任，因为缺少令牌时 `marketingTrusted=0`，点击只会停留在原始事件。

持有令牌的上游必须先依据其真实登录/交易上下文确定 userId 和触达任务，不能给浏览器发令牌，也不能提供一个任意转发客户端 userId/taskId 的“可信代理”。生产通过 HTTPS 和受控网络通信，Kafka 生产权限只授予受信服务；本方案没有为 Kafka 增加外部生产者的身份认证。不要复用 Agent 内部令牌。本方案是服务端来源信任，不是面向任意客户端的每用户签名点击 URL，也不能替代上游认证。

原有通用事件与 ORDER_PAID 的接入身份合同保持不变；它们作为原始业务事件的真实性仍由上游负责。需要防止任意客户端伪造购买时，应由业务服务受信上报购买并收紧生产网关的通用事件权限。此次没有将管理控制台 Sa-Token 的 operatorId 冒充业务用户身份。

## 失败重投与恢复

事件入库和营销决策使用两个失败契约，故障隔离在 MySQL 补偿表上：

- **事件入库失败**：`EventConsumer` 不吞异常，offset 不提交，Kafka 容器按 1 秒固定间隔无限重投。重投安全由以下幂等事实保证：
  - `EventPersistenceService` 在 DuplicateKey 后锁定并读取 MySQL 规范事件，不再累加指标；
  - 点击事实由 `source_event_id` 唯一键去重；
  - EVENT 触达任务由 `campaign + user + eventId` 稳定 dedup key 去重；
  - DELAYED 延迟任务由 Lua 检查 processing/pending 后 `ZADD NX` 幂等加入；
  - 归因任务由 `target_event_id` 与 `(user_id, paid_order_id)` 唯一键去重。
- **营销决策失败**：写入 `data_compensation_task(event_id, status, retry_count, next_retry_at, locked_at, last_error)` 后监听器正常返回，Kafka 提交 offset。表只保存事件标识，不保存 payload；重放时按 `event_id` 从 `user_event` 读取规范事实，只执行 `DecisionEngine.evaluate`，不重新累加小时指标、不重建点击事实或归因任务。
- **补偿写入失败**：异常继续抛给 Kafka，事件重投；不会出现事件已提交但决策没有任何恢复依据的情况。

`compensationJob` 每次执行先恢复超过 5 分钟仍处于 `PROCESSING` 的任务、关闭重试耗尽的记录，再用 `FOR UPDATE SKIP LOCKED` 在短事务内领取一条到期任务，业务重放在领取事务之外执行。结束更新带 `id + status + retry_count + locked_at` 围栏，失去所有权的旧执行者无法覆盖新结果。重复决策失败不会重置已有退避；退避依次为 30、60、120、240 秒，第 5 次失败进入 `FAILED`。`DONE`/`FAILED` 记录由 `DataCleanupJob` 在 30 天后清理，`PENDING`/`PROCESSING` 永不清理。

这样持续失败的营销决策只阻塞自身补偿任务，不会阻塞对应 Kafka 分区，后续用户行为事件仍能正常入库。

点击入库的数据库异常同样直接回滚并交给 Kafka，不会被误判为业务拒绝。非法业务点击是正常终态，不会进入重试路径。HTTP 还对事件 ID/类型长度、用户 ID 和 JSON 结构做约束，避免明显永久错误进入 Kafka。可选时长/金额属性非法时保留原文并以零参与对应数值聚合，不让错误扩展属性阻断原始事件和营销点击。

## 归因调度（纯 MySQL）

支付事件在同一事务内写入 `attribution_task`：`status=PENDING`、`grace_until=target_event_time+5min`、`next_retry_at=grace_until`。没有 after-commit Redis 发布，也没有对账。

`AttributionTaskConsumer` 每 30 秒按 `(status, next_retry_at)` 索引扫描最多 100 条到期任务；到期比较绑定应用侧时间参数而非 SQL `NOW()`，避免数据库服务器时区与业务时区不一致时任务永久不到期。每条任务在独立短事务中 `SELECT ... FOR UPDATE`，再校验仍为 `PENDING` 且已到期，执行归因匹配、写 `attribution_record`、把任务置为 `MATCHED`/`EXPIRED`。多实例同时扫到同一任务时，行锁与 `status='PENDING'` 条件更新使后来者读到终态并直接返回，不会产生重复结果。

执行失败时业务事务回滚，`recordFailure` 在独立事务内先用 `SELECT ... FOR UPDATE` 锁定任务行，重新校验仍为 `PENDING`、退避已到期且执行轮次未被推进，再写入第 n 次失败与退避时间（30、60、120、240 秒）；第 5 次失败置为 `FAILED` 终态，避免毒任务永久阻塞扫描。多实例同时记录同一轮失败只会推进一次；迟到的旧轮次失败不会污染新轮次；终态任务不会被重试或复活。

运维检查与人工恢复（仅用于审计后确认的基础设施问题）：

```sql
-- 查看持续失败的归因任务及安全错误码
SELECT target_event_id, user_id, retry_count, next_retry_at, last_error
FROM attribution_task WHERE status='FAILED' ORDER BY id DESC LIMIT 50;

-- 单个已审计任务允许再试一次
UPDATE attribution_task
SET status='PENDING', retry_count=0, next_retry_at=NOW(), last_error=NULL
WHERE target_event_id=:audited_event_id AND status='FAILED';
```

## Last-Touch 与指标

`ClickEventMapper` 统一 SQL 有效性条件：原始来源可信且状态 VALID、用户和毫秒事件时间匹配、任务用户匹配。SQL **先过滤有效性，再按点击时间/ID 倒序取一条**。最新无效/无来源历史点击不会遮蔽较早有效点击。发送状态不再参与该口径，但发送成功率类指标（`SENT`/`DELIVERED`/CTR 分母）仍按 `first_send_attempt_at`、`status='SENT'` 与 `sent_at` 计算，业务语义不变。

Campaign、Web 和 Agent 共用该有效点击口径；有效转化还须通过 attribution → click → task 的用户/任务/活动一致性校验。点击人数和转化人数分别按用户去重；CTR=点击人数/成功送达数，转化率=转化人数/点击人数；SENT 仍为发送尝试数，DELIVERED 为成功发送数。四位小数、HALF_UP、零分母语义保持不变。Dashboard 保留营销点击事实次数口径，Delivery 列表只显示有效点击；历史 Attribution 明细保留供追溯，不删除旧结果。

`compute()` 每次从事实重新计算并 upsert，按 Campaign 行锁串行化写快照；定时汇总仍按既定最近 72 小时已结束活动策略运行。Web 和 Agent Campaign performance 走 `readCurrent()`，同一计算逻辑的只读路径，不依赖旧快照；Agent 不写库、不获取写锁，权限、聚合输出和 PII 边界不变。

## V8、V13、历史数据与部署

V8 为 click_event 增加可空 source_event_id 与唯一索引；原始事件新增可信标记、营销处理状态/原因及索引。V8 没有清空或重建表，没有修改 V1–V7 checksum。

V13 是本轮可靠性收敛的迁移：

1. 历史 `PENDING` 点击一次性收敛。可信、taskId 合法且任务存在/归属一致/未终态不可投递的行升级为 `VALID` 并补写 `click_event`；其余置为 `REJECTED / LEGACY_PENDING_UNRESOLVED`。不会遗留永久无法处理的 PENDING 状态。
2. `attribution_task` 增加 `retry_count`、`next_retry_at`、`last_error`，状态枚举增加 `FAILED`；PENDING 行回填 `next_retry_at=grace_until`，新增 `(status, next_retry_at)` 索引，删除只服务旧对账的 `(status, id)` 索引。
3. 保留并精简 `data_compensation_task`。删除 `MARKETING_CLICK` 历史行（点击不再需要可见性补偿）；保留全部 `EVENT_REPLAY` 的 `PENDING`/`PROCESSING`/`DONE`/`FAILED` 记录及其重试次数；`PROCESSING` 在升级时重新入队为 `PENDING`，重试预算已耗尽的记录置为 `FAILED`。删除 `task_type`、`payload`、`max_retry` 列，唯一键改为 `event_id`，新增 `created_at`。补偿重放不再依赖 payload，而是按 `event_id` 读取 `user_event`。
4. 删除 `user_event.idx_pending_marketing_click`，状态注释改为 `NONE/VALID/REJECTED`。

迁移 `PENDING` 点击时，`click_source` 取任务渠道；因为历史行已经失去原始 `clickSource` 的可信解释，不据客户端字段再推断。旧 `click_event` 缺少来源、原始 `user_event` 缺少可信证据时，仍按历史未验证数据保留，不计入新有效点击/转化指标。

部署顺序：先停旧消费者，执行 V13，再启动新版本；否则旧实例会继续写入旧 `task_type` 或 `PENDING` 点击。升级后手工清理 Redis 中遗留的归因键（新版本不再读写）：

```bash
redis-cli DEL delay:attribution delay:attribution:processing
```

历史 `DONE`/`FAILED` 补偿记录在升级后保留，由 `DataCleanupJob` 在 30 天后清理；`PENDING`/`PROCESSING` 记录不会清理。V13 直接修改了尚未进入正式部署基线的本轮迁移，未新增后续补偿迁移，也未修改 V1–V12 的历史文件。

V13 为 Java 迁移，MySQL DDL 不能整体回滚：中途失败须停止应用，检查实际字段/索引与备份，补齐缺失 DDL 后再审计并 `flyway repair`。V13 的列/索引操作用 `information_schema` 守卫，可在修复后重跑。

## 已知边界与性能

持续入库失败会阻塞单个分区，依赖根因修复而非自动丢弃；营销决策失败已隔离到补偿表，不再阻塞分区。补偿任务连续失败 5 次后进入 `FAILED`，需要按 `last_error` 审计后人工重投事件或重置任务。令牌未配置时营销提升按设计关闭；来源令牌和 Kafka ACL/网关属于生产部署前置条件。

现有 `DataCleanupJob` 在 90 天后删除点击明细与终态归因任务；实时事实计算反映**当前保留的数据**，不能从已删除明细重建全历史去重人数。超出明细保留期的长期报表应使用单独归档的已审核快照。

归因扫描使用 `(status, next_retry_at)` 索引与 100 条批量上限；`selectLastValid` 使用用户/点击时间及任务索引。多实例下的行锁竞争只发生在同一任务上，单任务执行时间是有界的短事务。此次没有改变指标定义来换取性能，也未重新开展大规模压测。

## 复现

```powershell
cd pulseflow
$env:PULSEFLOW_TEST_DOCKER='true'
mvn clean verify
```

需要 Docker。MarketingClickPipelineIT 启动真实 MySQL 8.0、Kafka 3.7.0、Redis 7.2，使用随机端口和独立数据库；只禁用外部 XXL 调度器注册，业务服务、Kafka 消费、Redis、MySQL 与 Agent Tool HTTP 均为真实实现。临时 SQL trigger 注入数据库故障；不预置有效 click_event。迁移测试 `MarketingClickMigrationIT` 覆盖 V7→V8 与 V12→V13（PENDING 点击收敛、历史补偿任务保留与精简、归因调度字段）；`MarketingClickPipelineIT` 额外覆盖决策失败补偿、Kafka 分区不被阻塞、补偿重放、多实例领取、超时恢复、迟到执行者围栏与重试耗尽终态。

V9 后发送结果只读 delivery_task；[合并设计和指标兼容](delivery-task-consolidation.md)规定原始发送时间恢复、历史迁移及停机切换。
