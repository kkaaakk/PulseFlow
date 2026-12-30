# PulseFlow AI｜AI 解决方案与系统接入说明

**当前接入请直接看 [第 14 节](#14-phase-03-workbuddy-接入与验收)**。第 10 节为已结束的 PoC。

**Phase 01 · 2026-12-28 实验，2026-12-29 复核；Phase 02 实施记录见第 13 节 · 供人工审阅**　业务输入为本地已审阅的 [Phase 00](01-enterprise-case-and-requirements.md)。以下“现状”取固定源码，“建议”供后续实施，运行证据限第 10 节和附录。复核时 GitHub 两个分支的 SHA 均未变化。未建设正式 MCP、审批或新 SOP。

## 1. 方案背景与设计目标

澄露护肤要先找出哪一段指标下降，再由运营独立决定是否尝试一次定时召回，最后按相同口径复盘。演示限定一个合成数据域、一种站内信、一次定时、单级人工审批。甲乙变化不能推出某人群造成异常，丙的 Last-Touch 归因也不能证明增量。

| 决策 | 审查结论 | 后续影响 |
|---|---|---|
| 复用原业务模型 | 两个窗口条件均可准确表达，六个 Java 只读能力已有实现 | 不新建画像、报表引擎或 Agent 编排框架 |
| 先修业务边界 | 预估返回版本与 Python 白名单冲突，列表分母不对，确认只落 DRAFT，发送前尚缺最终复核 | Phase 02 优先补契约、版本审批、调度和消费检查 |
| 接入分层验收 | 已用标准 MCP 客户端经 stdio 查到真实 Java 和隔离 MySQL 的非零结果；WorkBuddy 桌面端仅确认版本 | 可开始后端设计落地，外部入口验收仍开放 |
| 工期 | 余约 10–11 小时不足以可靠完成全部 P0 | 先交付可验证的窄链路，保留安全门槛，按第 11 节明确未通过项 |

### 1.1 审查基线

| 项目 | 实际结果 |
|---|---|
| 远端 | `git ls-remote origin refs/heads/main refs/heads/codex/workbuddy-readonly-poc` 核对 GitHub；[main](https://github.com/kkaaakk/PulseFlow/tree/f1c70260bb4099fc47607842f1bcb161541e9003) 为 `f1c70260bb4099fc47607842f1bcb161541e9003` |
| 本地 | `C:\workbuddy-workspace\PulseFlow`，分支 main，HEAD、origin/main、Phase 00 SHA 和上述远端相同，差异 0。原 4 个未跟踪文件保留，含本地 Phase 00 |
| [PoC](https://github.com/kkaaakk/PulseFlow/tree/4020cfdfac5bba42a931ad9826634606adac3a47/workbuddy) | `4020cfdfac5bba42a931ad9826634606adac3a47`，共同祖先即本次 main。只获取远程引用，4 次提交，仅新增 workbuddy 下 .gitignore、README.md、server.py、smoke.py，共 133 行。未合并 |
| 隔离 | 使用 git archive 快照，实验目录 `work/phase01-mcp/` 受现有忽略规则覆盖。未使用原业务库、原 Docker 卷、真实客户或外发渠道 |

## 2. 现有系统架构及能力审查

源码定位采用附录路径前缀，类名对应同名文件。服务端接口前缀 **T** 为 `/internal/v1/agent-tools`。下文将“存在测试代码”和“本轮运行通过”分列。

### 2.1 Java 主链

| 入口 | 同步或异步处理 | 持久化、状态与限制 |
|---|---|---|
| E/controller/EventController.acceptEvent，POST /api/events | E/service/EventService.acceptEvent → Kafka `pulseflow.raw.events` → E/consumer/EventConsumer.consume → E/service/EventPersistenceService.persist | M/mapper/UserEventMapper → user_event 按 event_id 唯一；UserMetricHourlyMapper.upsertAccumulate → user_metric_hourly。以 effective_event_time 计算，可信营销来源单独校验。公共上报不自动获得可信点击身份 |
| J/DailyMetricJob.rebuildRecentDays、WindowMetricJob | UserMetricDailyMapper.rebuild 汇总完整历史日，窗口任务合并当日小时桶，再由 UserBehaviorSummaryMapper.calculateWindows/upsertWindows 计算写入 | user_metric_daily → user_behavior_summary，P/ProfileService.readCurrentWindowMetrics 用 Redis 加 MySQL 回源。自然日、支付去重见 §4 |
| T 下 6 个只读接口 | B/agenttools/AgentToolController → AgentMetricService.query/compare/breakdown/attribution（NamedParameterJdbcTemplate 直接执行固定 SQL），AgentToolService.audience/performance | 分别读事实、C/preview/SqlAudiencePreviewService、C/analytics/PerformanceSummaryCalculator.readCurrent。无任意列或 SQL 输入 |
| 登录和工作台 | B/web/AuthController.login → LocalAuthProperties.authenticate → Sa-Token。B/agenttools/AgentProposalGateway 代理 /api/investigations、追问、取消、SSE、proposal | AgentInvestigationOwnership.register/assertOwner → agent_investigation_owner。Python 独立存调查和提案，Java 再验归属 |
| 建稿与确认 | B/agenttools/CampaignProposalDraftController.create → CampaignProposalDraftService.create → AgentProposalClient.read、校验/预估。另一入口 C/draft/CampaignDraftController → CampaignDraftService | CampaignDraftMapper → campaign_ai_draft；confirmAndCreate → C/validation/DslToRuleConverter.convert → C/config/CampaignConfigWriter.createCampaign → CampaignMapper、CampaignRuleMapper → campaign、campaign_rule |
| 到期与派发 | J/CampaignSelectionJob → CampaignExecutionMapper → C/decision/DecisionEngine.evaluateBatch → P/UserPreferenceService.deliverableUsers → C/delivery/DeliveryService.createScheduledPage | campaign_execution、user_profile、campaign_rule、user_event、Redis 偏好 → DeliveryTaskMapper 写 delivery_task。事务提交后 DeliveryTaskPublisher.publish 发 Kafka `pulseflow.delivery` |
| 消费与补偿 | C/delivery/DeliveryConsumer.consume 按 ID 重新读库并抢占 → DeliveryRecoveryService.recover → FrequencyControlService.check → markAttempt → storeChannelReceipt/complete | Redis 频控，in_app_message / push_record 按任务业务键保留回执，delivery_task 更新结果。J/DispatchRetryJob 补发未确认消息，RetryCompensationJob 恢复超时和到期重试。EMAIL 仅日志模拟 |
| 点击与支付 | C/attribution/ClickEventService.recordClick → ClickEventMapper.insertCanonical；AttributionService.onTargetEvent → AttributionTaskConsumer.processDueTasks → AttributionService.match | click_event、attribution_task、attribution_record。与 M/mapper/ClickEventMapper、AttributionRecordMapper 的有效关联一起决定统计 |
| 后台读取 | B/web/WebQueryController → WebQueryService.listCampaigns/campaignDetail/campaignPerformance → performanceNumbers → readCurrent | 现有活动列表/详情/绩效是 GET。J/CampaignPerformanceSummaryJob.execute 只写最近 72 小时内结束的活动至 campaign_performance_summary，确认生成稿未设 endTime，不能依赖定时快照出现 |

### 2.2 Pydantic AI 实际边界

| 审查项 | 当前实现及证据 | 交付判断 |
|---|---|---|
| 启动和供应 | A/main.py 的 create_app、lifespan 创建 FastAPI、SQLAlchemy、HTTPX，处理遗留中断调查。A/config.py AgentSettings.validate_real_model、agent/growth_investigator.py create_model 使用 OpenAI 兼容 provider，可配 base URL，真实模式要求模型密钥。生产库另有限制 | Compose 默认 test，TestModel 禁用工具，仅报证据不足。本机配置可见 openai:deepseek-flash 模型名，配置来源可覆盖，未验证在线供应或费用 |
| 自主调用 | GrowthInvestigator._register_tools 挂 query_metric、compare_metric、breakdown_metric、get_campaign_performance、get_attribution_breakdown、preview_audience，另有假设增改查、update_scope、受限 persist_campaign_proposal | 可按问题选择指标、两窗、单维、指定场次与归因工具。可组织复盘素材，缺按名称定位、原预估、成熟度、完整执行状态与明确对照。没有自动因果分析证据 |
| 对话和证据 | A/workspace/service.py InvestigationService.start/follow_up、repository.py begin_followup/change_scope、domain/investigation.py context_payload/context_text 恢复近 4 条消息、12 条证据、8 个假设，限 6000 字符。_save 记录 queryId、来源、范围、警告、版本、Trace | 旧范围证据仅作背景，假设失效。validate_diagnosis 校验所引证据和范围，证据不足要求低置信及未决问题。不能保证每个 Finding 都带有效数字依据，压缩上下文还会省略窗口或警告 |
| 提案 | A/domain/campaign_proposal.py、workspace/models.py、repository.py。propose 要求 COMPLETED、DIAGNOSED、当前范围有证据。prepare_proposal 限授权轮，persist_campaign_proposal 对证据和权益原样校验，mark_draft_created 锁行回写 | 旧提案按原范围读取，变更范围后仍可能可选。未要求同一圈选规则成功且非零。独立策划应允许预估成为事实依据，不强求先解释异常 |
| 规则与观察 | A/agent/instructions.py 内置英文规则，含同窗、证据和因果约束。agent/observations.py 的 performance_observation 未传任务人数、成功率和计算时间，audience_observation 未传版本、缺项 | 未见两入口共享 Markdown。绩效工具旧注释和缺快照夹具不能代表 Java 实时行为。补观察字段，保留摘要和证据 ID |
| 限流与异常 | A/runtime.py RunAdmission 默认并发 4、20 次/分钟；_run 默认 90 秒、8 模型请求、12 工具、12k 输入/4k 输出。模型 HTTP 自动重试关闭，输出重试 1。clients/pulseflow_api.py _request 超时 10 秒、连续 3 次失败熔断 15 秒，4xx 归为参数拒绝 | 需独立区分 MCP 认证、拒绝、上游故障，按需查数以免耗尽工具预算。写操作先查幂等结果 |
| PII 与追踪 | A/security/pii_guardrail.py 在离线与真实模型前统一检查敏感内容和嵌套字段，异常闭锁。A/observability/tracing.py SafeSpanExporter、QualityMetrics 过滤属性，/internal/v1/agent-quality 为进程汇总 | Trace 可关联耗时与错误，不能充当审批账本。评测局限见附录 |

**配置差异。** 本机 Agent 子目录指定 OpenAI 兼容的 DeepSeek 模型，仓库根目录的模型名缺少当前校验要求的 provider 前缀。隔离快照没有自己的 .env，pulseflow-agent/migrations/env.py 的 load_dotenv() 会向上查找，存在继承根目录配置的风险。首轮模型校验错误与该差异一致。测试按 CI 显式指定 test，实际部署前在启动进程内核验最终模型名、服务地址来源和 PII 依赖，避免记录凭据。未调用在线模型。

### 2.3 前端可承接范围

- W/views/Login.vue、stores/auth.ts、api/auth.ts、api/http.ts、router/index.ts 通过 sessionStorage、/auth/me、401 跳转承接登录。关闭 VITE_DEMO_MODE、开发登录和预填账号后做正式联调。
- W/views/Investigations.vue 与 api/investigations.ts 已有问题、追问、切换范围、取消、SSE 通知后读取快照、工具证据/警告、假设、诊断、生成提案、显式建稿、刷新人数和确认弹窗。可作为入口 A。当前缺 PUT 编辑、完整文案复核、版本和稳定的已确认活动链接。
- W/views/Campaigns.vue 已有名称/状态检索，适合加本人草稿、待审页签；CampaignDetail.vue 可加执行批次、终态分布与截止时间。api/campaigns.ts 为查询，未找到审批或启用操作。“可以去活动页审核”的提示不能当成功能证据。Deliveries.vue、Attribution.vue 有内部明细，不对外复用。
- 草稿前端允许无优惠且看 errors 判断能否确认，Java 可能返回 NEEDS_CONFIRMATION 且 errors 为空。修为只允许有效、完整、未过期的当前版本提交。状态判断必须再由 Java 执行。

## 3. 业务需求与系统能力差距矩阵

测试列“跑”表示本次执行，“读”表示仅审阅用例；有测试证据不代表真实双入口已通过。缩写对应附录。

| 业务能力 | Java 实现 | Python 实现 | 前端实现 | 测试证据 | 当前状态 | 复用建议 |
|---|---|---|---|---|---|---|
| 登录与调查归属 | AuthController、Ownership | owner、调查存储 | Login、路由 | 跑 J4、P；读 agent_smoke | 已实现且有测试证据 | 保留身份，另补资源授权 |
| 采集与画像 | EventPersistence、日/窗口任务、ProfileService | 间接读取 | 用户画像 | 读 IT | 已实现且有测试证据 | 保留，控制跨日时效 |
| 目标规则 | Registry、Validator、DecisionEngine | 类型比 Java 宽 | 提案卡片 | 跑 J2；读 IT | 已实现且有测试证据 | Java 规则不扩，收紧模型输入 |
| 人数预估 | SQL 分页、补查支付 | 成功版本被拦截 | 刷新预览 | 跑 J3、P，均非跨端契约 | 部分实现 | 首修版本，区分未知与 0 |
| 指标/对比/拆解 | AgentMetricService | 三个指标工具 | 证据、图表 | 跑 J1、P、L2 | 已实现且有测试证据 | 复用，跨场拆查 |
| 点击、Last-Touch | 有效点击关联和延迟归因 | 归因拆解 | 详情、归因页 | 跑 J5、L2；读 IT | 已实现且有测试证据 | 另定观察截止 |
| 活动绩效与解释 | readCurrent | 可取数，摘要丢字段 | 详情可用，列表口径偏差 | 跑 J3、J6、P | 部分实现 | 补分母、日期和可比性 |
| 多轮调查、假设 | Gateway、SSE | Evidence/Hypothesis/Diagnosis | Investigations | 跑 P、W1 | 已实现且有测试证据 | 继续用，限制旧范围 |
| 在线模型完整业务效果 | 内部服务 API | OpenAI 兼容、本地检测 | 工作台 | Phase 02 真实冒烟见 §13.12 | 单入口合成样本通过 | 保留双入口评测 |
| 提案及建稿 | ProposalDraftService | 持久化提案与回写 | 提案、建稿分开 | 跑 J4、P、W1 | 已实现且有测试证据 | 复用，补绑定预估 |
| 草稿修改与确认 | PUT、refresh、confirm | 无发布工具 | 无编辑/独立列表 | 跑 J2、W1 | 部分实现 | 改为新版本并补并发保证 |
| 设置活动状态 | ConfigWriter 内部方法 | 无 | 无 | 静态调用点核查 | 已实现但未运行验证 | 收口内部激活 |
| 绑定版本的人工审批发布 | 无受控接口 | 无 | 无 | 未找到对应测试 | 尚未实现 | 单级批准即激活 |
| 定时批次、任务、回执恢复 | SelectionJob、DeliveryService、Consumer | 无执行权 | 触达查询 | 读 IT | 已实现且有测试证据 | 保留原可靠性机制 |
| 资格、频控与撤销 | 分页支付/偏好，消费频控 | 无执行权 | 无批次状态 | 读 IT | 部分实现 | 补消费和重试前拦截 |
| 统一 SOP、外部受限写入 | 无专用权限 | 仅内置指令 | 无跨入口队列 | PoC 只有只读 | 尚未实现 | 按 §7–9 最小接入 |
| WorkBuddy 桌面端闭环 | 真实指标可读 | 分支 PoC | 仅确认客户端 | L1、L2、L4；L3 待测 | 证据不足，待确认 | 不以标准客户端替代 |

## 4. 营销指标、人群圈选与业务口径

### 4.1 验收字典

**窗口统计**以 B/agenttools/AgentMetricService.readCounts、parameters、value 为准。OffsetDateTime 转 Asia/Shanghai，按本地 DATETIME 左闭右开，跨度大于 0 且不超过 31 天。**单场累计**以 C/analytics/PerformanceSummaryCalculator.calculate 为准，限定 campaign_id，读当前保留的全部相关事实，无报告日期筛选。下表比例按原始计数求，不能平均日报比率。

| 指标 | 数据、过滤与去重 | 窗内时间 / 分子分母 | 单场或异常处理 |
|---|---|---|---|
| SENT | delivery_task，first_send_attempt_at 非空，COUNT(*)，按任务行 | 首次尝试时间 | 包括尝试后失败、待重试等；只建任务或尝试前取消不计。非成功数、非物理调用数 |
| DELIVERED | 同一尝试集合中 status=SENT 且 sent_at 非空，按任务 | 仍按 first_send_attempt_at | 单场直接查成功条件，不再要求首次时间。当前没有 DELIVERED 任务状态。成功不等同阅读 |
| CLICKS | click_event c 连 delivery_task t、user_event e，满足下述有效条件，COUNT(DISTINCT c.user_id) | c.click_time | 同一统计组内一人多点、多任务仍算一人；无需发送状态为 SENT |
| CONVERSIONS | attribution_record a 关联有效点击，COUNT(DISTINCT a.user_id) | a.credited_at | 同人多笔有效归因算一人。未归因的支付不计 |
| ATTRIBUTED_CONVERSIONS | 同一归因关联，COUNT(*) | a.credited_at | 一人两笔归因可为两条；单场 performance 未直接给，另查限定时间的 attribution/breakdown 或指标 |
| CTR | 有效点击人数 / 成功任务数 | CLICKS / DELIVERED | 点击人数与任务数单位不同，跨窗、晚回执会偏离同一发送批次 |
| CONVERSION_RATE | 归因去重人数 / 有效点击人数 | CONVERSIONS / CLICKS | 同窗各取各自时间；单场是全期人数比，均非增量 |
| 发送成功率 | 成功任务 / 有首次尝试任务 | DELIVERED / SENT | performance.deliveryRate 已提供；不是第八个指标枚举。同窗须同过滤条件取两项 |

- **有效点击分两步**。recordClick 在入事实时校验可信来源、正整数 taskId、同属用户、可选来源合法，拒绝当时已 FAILED、CANCELLED 的任务，允许 PENDING、PROCESSING、WAIT_RETRY。V8 的 source_event_id 唯一。查询时 ClickEventMapper.VALID_FROM/VALID_WHERE 要求 t.id=c.task_id、e.event_id=c.source_event_id、三者同用户，e.marketing_trusted=1、marketing_click_status=VALID、event_type=CLICK、effective_event_time=c.click_time。没有当前状态或点击晚于发送的条件。已有效后任务转失败不会自动撤销。§10 的失败态为直接合成的查询事实。
- **归因**。AttributionRecordMapper.VALID_FROM 还匹配 click_event_id、用户、任务和活动。V1 限制 target_event_id，V11 给 attribution_task 加用户和稳定订单联合唯一。AttributionService 对 ORDER_PAID 按支付有效时刻回看前 24 小时，区间为 [支付−24h, 支付)，同人跨活动取 click_time、id 降序第一条；无匹配可过期。credited_at 为实际记账时间，可能晚于支付和点击。支付有效时刻加 300 秒后可处理，消费者每轮后等 30 秒、批量 100，失败退避至终态。到期不代表已经处理完。
- **成熟度建议**。先约定活动可计点击截止 C 和报表截止，确认任务终态、数据输入已齐。评估截至 C 的点击后续归因至少等待 C+24h+5min，再核相关延迟、积压、失败及迟到重放；缺证据标 UNKNOWN 或 PROVISIONAL。当前无保证自动封窗的水位，单场累计还会受新点击及清理影响。固定周报不会自动纳入周后 credited_at；扩窗会改变其他事实集合。若要精确按点击队列追踪另立需求。主样例限定所有事实都在指定周内，并在观察完成后核实。
- **重试、跨日和空值**。DeliveryTaskMapper.markAttempt/markSent 保留首次尝试；周日首试、周一成功，重查成功归周日，后台按 sent_at 看是周一。DAY 按各事实日期分组，组内去重，跨日重复需重查全期。跨事实同窗可能超过 100%。PerformanceSummaryCalculator.rate 用四位小数 HALF_UP，分母为 0 返回 0；窗口比率有 zero_denominator_rate_is_zero，单场需自行按分母提示不可解读。计数 sampleSize 为本身，比率为分母。无维度空窗给零行值，有维度可能返回空列表，均区别于查询失败。
- **拆解与比较**。最多各一个 CAMPAIGN_ID、CHANNEL 过滤器，EQ 单值、IN 最多 10，维度为空或一个 CAMPAIGN/CHANNEL/DAY，归因另有 MODEL。Java 默认 50、最多 100 行；Python 还有限制。检查 row_limit_reached。breakdown 转 query；compare 共享两窗的过滤器，禁 DAY，缺组补 0，基线为 0 返回 relativeDelta=null 与 baseline_zero。不同活动按各自 ID 分查，乙再按 DAY 查，缺日先查有无点击，不自动断言下降。当前无直接人群交叉或商品漏斗维度。

### 4.2 口径冲突与标准答案

| 位置 | 当前差异 | Phase 02 处理 |
|---|---|---|
| docs/agent/agent-tool-contract.md 第 18、31 行 | 称画像版本，成功状态含 DELIVERED；V9 合表后实际为首次尝试与 SENT+sent_at，预估为分钟标签 | 以代码和本节为测例基准，旧文档本次不改 |
| docs/campaign-metrics-glossary.md 第 46 行、docs/marketing-click-pipeline.md | 前者写成功任务和发送时间校验，后者描述可信点击与回执解耦 | 采用 ClickEventService 与 Mapper 两步语义，补失败前后测试 |
| WebQueryService.listCampaigns、Campaigns.vue、Dashboard.vue | 列表未带成功数，点击率按 clicked/sent，总览还用 converted/sent。丙会见 17.1%、4.3% | 列表 DTO 下发成功数和 Java 权威比率。utils/format.ts 默认一位改验收展示两位 |
| WebQueryService.dashboardSummary/dashboardTrends | 发送率两端均为当天成功；今日点击和归因为记录数，趋势按 sent_at，部分趋势把记录当率，环比/告警有静态值 | 不作验收证据。修单位和分母或隐藏无根据的结论 |
| campaignDetail、CampaignDetail.vue | deliverySummary 可用；attributionSummary.attributedConversions 填 p.converted() 人数，24h 固定。targetAudienceCount 是任务用户，退订数为 0 占位 | 分列人数、归因条数、初始预估、任务人数；无数据写未知。累计不得冒充等长窗口 |

**实施状态**：上述 Java、Python、前端差异已在 Phase 02 按第 13 节修复；本条保留为 Phase 01 审查记录。

甲乙各 200 成功、40 人点击，点击率均 20%；10→6 人归因，25%→15%，下降 **10 个百分点**。乙前三天各 8 点击/2 转化，后四天各 4/0，跨日用户互斥且同日记账时第 4 天开始转弱。丙 60/70=85.71%，12/60=20%，3/12=25%，比乙高 10 个百分点。不能由此推导原因、客群贡献或实际增量。均为目标真值，未实际跑三场。

### 4.3 圈选裁决

**A，现有 Java DSL 可准确表达。** 对启用账号，使用单层 AND，两项均为 INTEGER，`activeDays7d GTE 2` 与 `orderCount30d EQ 0`。端到端还需修 API 契约和时效，属于轻量适配，无须增加指标或画像表。

| 核查点 | 源码结论及验收影响 |
|---|---|
| 字段与规则 | C/validation/CampaignFieldRegistry.init 注册 10 项，仅上述 2 项启用。前者 0–7，EQ/GT/GTE/LT/LTE，后者只准 EQ 0。CampaignDslValidator.validateAudience 仅 1–10 项平铺 AND。DecisionEngine.matchWindowAudience 还有固定的 ≥2 日、0 支付底线，放宽 DSL 不会放宽此底线；不承诺任意分群 |
| 自然日 | M/common/util/BehaviorWindow 以 JVM 本地日 D 算 [D−6,D+1) 和 [D−29,D+1)，含今天。J/DailyMetricJob 重建历史完整 29 天，WindowMetricJob.calculatePage 用历史日桶和当日小时桶。CONTENT_VIEW 或 ADD_CART 且 event_count>0，按日期 DISTINCT；同日多行为只算一天，点击、移除和支付本身不算活跃 |
| 支付和画像 | UserBehaviorSummaryMapper.calculateWindows 形成 active_days_7d、order_count_30d、spend_30d 三项，每用户每指标一行。UserEventMapper.PAID_FACTS/FIRST_PAID_IN_WINDOW 按 ORDER_PAID、effective_event_time，稳定 orderId 按用户去重归首笔所属窗口，缺稳定 ID 退回 event_id。零元也算支付。金额按事件桶累加，不能替代次数。仅 30 天无支付不能区分从未购、历史已购或弃购 |
| 时效 | P/ProfileService 默认 Redis user:window:* 有效至写入+600 秒和计算+900 秒的较早者。Redis 与 MySQL 均要求计算时间在 [now−900s,now]，MySQL selectFreshWindows 还校验同批字段和窗界。允许跨午夜用昨日新鲜值，不能承诺已切日。建议 JVM、数据库会话、调度及展示统一上海，验收先跑当天重算，关键操作发现跨日未更新或过期时阻断并刷新 |
| 预估 | SqlAudiencePreviewService.enabledCandidateIds 取 user_profile.status=1，主键升序最多 50,000，满限即警告，500 一页。matchScheduledAudience 再查 selectPaidUsers，未减偏好和频控。SNAPSHOT、calculatedAt、window-yyyyMMdd-HHmm 是预估时刻标签，不能锁定人群。AgentToolService.audience 给 generatedAt、dataVersion，失败 null+preview_unavailable，其他警告简化为 preview_warning。改为显式完整性和实际画像时点，截断不报全站精确值 |
| 跨语言阻断 | A/domain/contracts.py ToolMetadata.known_version_format 仅接收空、profile-vN、profile-yyyyMMdd-HHmm 或 campaign-summary 时间戳。真实 window- 值抛 UnsafeToolValueError，经 clients/pulseflow_api.py 转 blocked_tool_value。test_remaining_tools.py 用 profile-v1 漏测。按准确格式加白名单，保留未知值拦截，同时收窄 AudienceGroup 允许的 OR、NE 和任意字段；用 Java 真实响应回归 |
| 执行 | CampaignSelectionJob 按高水位扫描全部启用账号，按页重读画像、规则、偏好并复查支付，不复用预览名单，无 5 万上限。首屏画像不足延后，后页不足回 PENDING，已有任务可能已提交。重试从头扫描依靠稳定键。预估与执行可因新增/停用、跨日、重新计算和排除变化而不同 |

**刷新顺序。** 先执行 dailyMetricJob，提交历史日桶和 user_metric_job_day 标记。windowMetricJob 通过 isReady 校验后按用户高水位逐页计算，缺行为的指标补零，事务提交后填 Redis，最后写自己的当日完成标记。缺整个有效窗口和有效窗口内的零次支付要区别处理。V12 唯一键为 (user_id,metric_type)，同一指标仅保留最新窗口，不支持用当前画像还原历史预估集合。

### 4.4 丙的可实现性与数据准备

| 目标与阶段 | 来源、判断与可查证据 | 构造方式与缺口 |
|---|---|---|
| 1,000 → 100 预估 | 先排 300 停用，700 启用中排 300 活跃不足、300 近窗支付 | 每组只违反一项，保持跨日不滑出；生成历史日桶、今日小时桶和支付事实，跑日/窗任务，内部比人数及集合对称差均为 0 |
| 100 → 90 | 预估后 10 人支付，可能已被刷新画像排除，最迟在建任务前 selectPaidUsers 拦截 | 合成新的稳定订单，等事件持久化；未建任务无逐因汇总 |
| 90 → 80 | deliverableUsers 还排同活动已归因、dnd:user:*、unsub:{channel} | 另 10 人设拒收。该表按互斥组核算，实际偏好检查可以早于最终查支付。不能靠人数差逆推原因 |
| 80 → 70 有尝试 | 80 条 delivery_task；消费者 Redis Lua 日或活动限额将 10 条置 CANCELLED，last_error 为 USER_LIMIT 或 CAMPAIGN_LIMIT | 当天为独立 10 人预置已满额；未写首次尝试。targetAudienceCount 应为 80 |
| 70 → 60 成功 | markAttempt 后 10 条要真实走到终态失败，其余 SENT 且 sent_at 非空 | 默认 IN_APP 正常会写回执。需测试环境定向故障并完成重试或单独构造指标夹具，不能用取消凑失败。现有恢复测试不证明 10 条最终失败 |
| 60 → 12 → 3 | 12 人关联可信点击，3 人在回看期内支付，等待归因并核对人数和记录 | 固定同窗，另测多单、迟到、同人跨场最后点击。由独立 SQL/人工基准核实，外部只读聚合 |

**建议分两类验证。** 历史甲乙及固定丙以隔离事实夹具校验报表。EventService.acceptEvent 对时间偏差超过阈值（绝对差整分钟 >5）的事件改用接收时间，credited_at 也按实际处理，不能直接回放旧报文假定历史成立。另做真实定时模拟执行，若不注入故障可调整为 70 成功、14 人点击、按实际归因计数，保留点击率 20%，不再承诺 25% 转化率。这是替代演示，原完整丙仍待验。拦截原因分组汇总为 P1。

## 5. AI 双入口整体解决方案

```mermaid
flowchart LR
  SOP[同一 Markdown SOP] --> A[Pydantic AI]
  SOP --> S[WorkBuddy Skill]
  U[运营] --> W[原 Vue 工作台]
  W --> G[Java 登录网关]
  G --> A
  A --> R[Java 授权聚合与预估]
  A --> P[(Agent 提案)]
  G -->|显式建稿并读取提案| D[Java 草稿服务]
  P -.-> D
  U --> B[WorkBuddy]
  B --> S --> M[Python MCP stdio]
  M --> X[Java 限权接口]
  X --> R
  X -->|只建稿及查状态| D
  H[主管在受控后台] --> V[Java 审批并激活]
  D -->|本人后台确认| V
  V --> J[XXL-JOB 到期复核]
  J --> K[任务与 Kafka]
  K --> C[消费复核与站内信模拟]
  C --> DB[(MySQL 业务事实)]
  DB --> R
  Q[(Redis 画像与频控)] --> J
  Q --> C
```

- A 保留原网关、Agent、调查和提案。用户主动建稿时 Java 读已存提案。B 通过专用接口直接传受限 DSL，不生成虚构 Proposal、调查或 Evidence，也不转调 Agent。两端在 Java 校验、预估、建稿和状态读取处汇合。
- 可共用 A/domain/contracts.py 的安全 DTO、枚举、时间和响应校验及 clients/pulseflow_api.py 的 HTTP 路径与错误分类经验。现有客户端带 AgentSettings、内部令牌、Telemetry；工具闭包依赖 RunContext、工作区和证据持久化。MCP 用独立凭据及薄适配，不把整条运行链打包为依赖。业务过滤、授权、统计与执行只在 Java 实现。
- 不重写 Vue，不另建发布后台。Kafka、Redis、任务落库后派发、补偿、回执等保留，只加关键业务校验。外部服务身份不能调用后台确认和审批入口。

## 6. 营销业务流程与审批状态设计

### 6.1 当前对象与状态

```mermaid
flowchart LR
  I[agent_investigation] --> E[agent_evidence / hypothesis]
  I --> O[agent_investigation_owner]
  E --> P[CampaignProposal / agent_campaign_proposal]
  P -->|proposalId 作为 request_id| D[CampaignDraft / campaign_ai_draft]
  F[登录后通用 POST] --> D
  D -->|confirmed_campaign_id| C[Campaign / campaign]
  C --> R[CampaignRule / campaign_rule]
  C -->|须先 ACTIVE| X[CampaignExecution / campaign_execution]
  X -->|executionId 与 userId 组成去重键| T[DeliveryTask / delivery_task]
  T --> M[in_app_message 或 push_record]
  T --> K[click_event]
  U[user_event] --> K
  U --> A[attribution_task]
  K --> B[attribution_record]
  A --> B
```

箭头为逻辑引用或派生，非全部都有外键。通用稿可以没有提案。状态分属不同对象，以下虚线表示缺失的用户操作。

```mermaid
flowchart TD
  A[调查完成且有当前证据] --> B[提案 GENERATED]
  B -->|用户建稿| C{Java 校验与预估}
  C -->|缺项| D[NEEDS_CONFIRMATION]
  C -->|合格| E[VALIDATED]
  D -->|补齐并刷新| C
  E -->|过期| F[拒绝确认]
  E -->|属主确认| G[稿 CONFIRMED 与活动 DRAFT]
  G -.无现成发布 HTTP.-> H[已有 ACTIVE 定时活动]
  H -->|到期| I[执行 PENDING]
  I --> J[RUNNING]
  J -->|画像暂不可用或可重试| I
  J --> K[DONE 或 FAILED]
  J --> L[任务 PENDING]
  L --> M[PROCESSING]
  M --> N[SENT 或 CANCELLED 或 FAILED]
  M --> O[WAIT_RETRY]
  O --> L
```

| 时点 | 现状与风险 |
|---|---|
| 提案 | 浏览器登录后 POST /api/investigations/{id}/proposal，Java 校验归属并代理。Python 在显式授权轮保存独立提案，无 Java 活动写权限 |
| 提案转稿 | 登录后 POST /api/campaign-proposals/{proposalId}/draft，无浏览器业务正文。Java 用服务凭据读 Python 快照，核 owner、GENERATED、调查和 1–20 个不重复证据，lockOwner、校验 DSL、预估、写稿。已存在的同属主关联稿可返回；提交后尽力回写 Python，失败可重试修复。旧范围与并发唯一冲突仍要测 |
| 通用稿 | 登录后 /api/campaign-drafts 支持 POST、GET/PUT /{id}、POST /{id}/refresh-preview 与 /confirm。无请求号时生成 UUID，有唯一键但通用插入未统一回查。可能保存 INVALID；updateDraft 可保留旧估数，确认后不允许再改或刷新。requireDraftOwner 放过空属主历史稿。草稿默认 24h，有效性看 expires_at，不能只看状态，异常事务可能回滚过期标记 |
| 人工确认 | confirmAndCreate 事务检查属主、时限、VALIDATED、重校验，建一次性 SCHEDULED 活动与 PROFILE 规则，设 startTime/nextTriggerAt、回填确认时间和活动编号。仅串行重放返回同一 ID。普通 selectById 后插入再 updateById，无本稿行锁、条件抢占或活动反向唯一；有并发重复风险。确认不检查当前非零预估 |
| 激活与变更 | 未找到生产控制器可启用或编辑已确认活动，也未发现合法 HTTP 直启路径。内部 CampaignConfigWriter.setCampaignStatus/updateCampaign/updateRule/setRuleEnabled 等可变更，未绑定审批。演示种子可预置 ACTIVE，不能当成发布证明。当前没有旧授权失效模型 |
| 到期批次 | ACTIVE、SCHEDULED、有效日期且到期。按 version、原 next_trigger_at 和状态条件更新，唯一 uk_campaign_schedule(campaign_id,scheduled_at)。无 cron 消费后下一次为空，活动可能仍 ACTIVE。执行按状态及重试计数抢占，约 10 分钟超时回收，最多 3 次故障重试。DONE 只代表扫描结束，不能说明触达完成或归因成熟 |
| 派发与发送 | DedupKeyUtil.forScheduled、uk_dedup 保同一执行每用户一任务；dispatch_status 是 Kafka 派发，和业务发布不同。消费者 tryClaimAt，优先恢复回执，任务预占 24h，用户自然日限额，活动用户键成功预占续 7 天。拒绝取消。失败可等 5 分钟再试，补偿达到上限且无回执转失败；重用原任务。回执按 task.id 唯一，不能外推外部渠道恰好一次。当前未在队列后复查支付、偏好和授权 |

当前 DSL 要求 ONCE、频道、正频控和合法目标，缺时间或 promotionFacts 会转待补。buildMessageTemplate 只取首条满减转整数、描述或活动名，可能不同于模型展示。pickDailyLimit 将 ≤24h 映射为日限，pickWeeklyLimit 将 >24 且 ≤168h 映射为活动周限，其他走默认日 3、周 1。不能承诺任意滚动窗口。sendAt 允许约一分钟容差，比较同一瞬间无法保证偏移符合声明时区，落库又转 JVM 时区。

### 6.2 建议状态与字段

**保留本人确认，主管批准和业务发布合在一个事务。** 本人确认表示提交一份不可变方案供审批。批准同时把活动从 DRAFT 激活为 ACTIVE。发布只使其可调度，实际发送由服务器在目标时刻处理。驳回不发布，修改必须产生新版本。

```mermaid
flowchart TD
  A[预估并展示方案] -->|明确要求建稿| B[当前稿 vN]
  B -->|本人在后台确认| C[待审 DRAFT]
  C -->|主管驳回| D[REJECTED 未发布]
  C -->|主管批准并发布| E[APPROVED 与 ACTIVE]
  B -->|修改| R[新稿 vN+1 重新预估]
  D --> R
  C -->|替代旧稿| R
  E -->|执行前改稿| F[撤销授权并停止旧活动]
  F --> R
  R --> B
  E -->|过期或不一致| G[禁止新执行及发送]
  E -->|到期且授权有效| H[唯一执行批次]
  H --> I[分页复核及唯一任务]
  I --> J{回执恢复后复核与频控}
  J -->|不合格| K[取消或阻断]
  J -->|合格| L[模拟站内信与回执]
  L --> M[任务终态和归因观察]
```

| 复用或建议的对象 | 最少字段/约束 | 要解决的风险 |
|---|---|---|
| campaign_ai_draft | 复用 id、全局唯一 request_id、operator_id、investigation_id、dsl_json、validation_status、预估及确认列；加 root_id、revision，唯一 (root_id,revision)，加 preview_at、来源入口、请求摘要。新根先生成稳定根号，每版新行，根行加锁。用旧版状态或最大 revision 判替代 | 区分格式 schema_version、预估标签与业务版本；杜绝同稿原地换内容、重复写、过期人数沿用 |
| campaign | 加可空 source_draft_id 唯一、approval_status、reviewed_by、reviewed_at、review_reason、approved_until、approved_digest，保留 created_by、status、version。每版本只作一次审批决定，撤销保留决定和独立撤销审计 | 双击不多建，授权绑定审批人、时限和内容。version 仍只服务调度抢占，campaign_ai_review 的 version 属效果复盘 |
| 规则与授权快照 | 复用不可变稿及 campaign_rule。规范化摘要覆盖稿 ID/版本、实际生效规则、目标、最终文本、模板版本、权益、渠道、原定时间与时区、日/周限额。排除会变的 next_trigger_at、调度 version 与计数 | 阻断规则旁路、模板漂移和重试误拒。按原定时刻校验执行批次 |
| 批次与任务 | 保留原批次唯一、任务去重、条件抢占、回执唯一及 last_error。单次活动按 campaign_id 关联执行，安全码汇总 | 消费重放、补偿重复和误报已完成 |
| 审计 | 一版一决定可先用业务行配合追加式、受保护且可检索的结构化操作日志，记录确认、审批、驳回、撤销、失效、执行和拒绝。若现有日志无持久保留能力，增加一张最小操作流水与关键状态同事务写 | 避免只留最新结果。无须另起通用审批引擎；多次会签、法规留存等另评估 |

建议下一迁移从 V13 之后编号，保留历史行，显式识别存量活动。演示域内缺授权、空属主和无来源的定时活动一律不执行。上线前逐项补录或隔离历史活动，不能靠可由调用方指定的标记豁免。

### 6.3 Java 强制规则与权限

| 主体 | 聚合/状态 | 写稿或新版本 | 确认送审 | 批准/驳回及发布 | 执行 |
|---|---|---|---|---|---|
| 入口 A 模型 | 授权范围 | 仅 Python 提案，Java 建稿由本人点击 | 禁止 | 禁止 | 禁止 |
| 入口 B 只读 / 受限写 | 授权范围和本人稿 | 只读禁止，写身份仅显式建稿 | 禁止 | 禁止 | 禁止 |
| 后台本人 OPERATOR | 本人及授权历史 | 可 | 仅本人当前稿 | 禁止 | 禁止 |
| 后台 ADMIN | 授权审查范围 | 不修改受审内容 | 不代替作者 | 仅非本人、当前待审版本，批准即发布 | 不直发 |
| Java 调度/消费者 | 内部必要字段 | 禁止 | 禁止 | 禁止 | 有效批准且到期后执行 |

1. 统一从认证上下文取人和数据范围。建稿时要求明确写入意图、受信预估引用与同一 DSL，重验范围、模板、权益有效期、执行时间及渠道，禁保留旧预估。无命中停止，未知、截断、过时、跨日未刷新阻断提交。审批再预估，若关键内容或展示范围变动，退回本人重新确认。
2. 确认按根稿→版本→活动固定顺序加锁，先判同请求重放，再校验最新有效版本和草稿期限。一个事务写活动、规则和反向指针，唯一冲突回查归属及内容。审批专用服务检查登录角色、作者分离、待审状态、预期版本和最终快照，条件更新、审计与激活原子完成。重复相同决定返回原结果，相反决定冲突。禁止通用 Writer 对受控活动直接激活或改规则。
3. 只接受上海未来绝对时刻、ONCE、IN_APP 和已核准模板。建议支持明确的“无优惠提醒”模板；未实现前使用经业务核准的真实模拟权益，不能填假优惠过校验。草稿 TTL 只约束待确认阶段；批准有独立最晚发送时间，例如原定时刻后 15 分钟且不晚于权益到期，具体容忍时间待定。过期不自动续权。
4. 未开始执行可改稿，锁根检查无批次，原活动停用并撤权，同事务生成下版，原决定留档；已开始禁止改原方案，另建计划。调度创建、恢复、分页、消费及重试均校验活动、当前版本、摘要与有效期。撤销与新站内信回执写入串行，先恢复既成回执，不追溯撤回已发送。实际发送前重新检查启用、最新支付、拒收、频控，无法确认则暂停或拒绝，拒绝码可审计。对 Redis 偏好与数据库之间的竞态以最终检查时点为边界，未承诺跨存储原子性。

## 7. 统一业务 SOP 与 Skills 设计

建议唯一源为 `pulseflow-agent/src/pulseflow_agent/sop/marketing.md`，头部记录版本、适用时区、指标口径版本，正文按下表分节。本阶段只做设计。

| 模块 | 指导步骤与工具 | 输出和停止条件 |
|---|---|---|
| marketing-analysis | 用授权搜索确认场次、同渠道同长度窗口、截止与数据完整性；查两个总数、分母、率，再用 DAY 拆乙 | 按事实、假设、缺口和下一步分列，逐项附 ID、窗口和 queryId。百分点与相对变化分开。无交叉数据不能归因给某群体 |
| campaign-planning | 明确运营自主选择、目标、活动名、启用/活跃/无支付条件、渠道、最终内容、权益、上海日期和频控；预估后回显实际约束和排除项 | “先看看”只预估，缺项追问。零人停止，失败未知。明确同意后创建草稿，给版本和状态，引导后台本人确认和主管审批，不代审、不承诺已触达 |
| campaign-review | 从状态取原预估、任务和执行，查绩效与归因，另查指定历史对照 | 分列人数、任务数、归因记录数、分母和截止点；不足不分摊原因。提示样本和观察可比性，只给一条可验证的下一步，不自动开活动 |

A 在启动时用 importlib.resources 读取包内文件，校验版本后拼入 instructions，保留工具映射与运行限制。B 构建时由同源生成带 frontmatter 的 SKILL.md，正文直接嵌入同一内容，适配层只写真实工具名和调用方式。通过 WorkBuddy 本地技能包导入并确认启用，不手工复制维护。CI 检查打包产物、正文摘要和版本，记录构建 SHA、SOP 版本、工具版本；缺失或不匹配停止验收。Phase 04 双端同题比对实际加载版本、取数引用、规则、状态与拒绝结果。SOP 只约束回答，权限和交易校验不能依赖模型遵守文字。

## 8. MCP 工具契约及 Java 接口映射

**建议 5 个工具。** query_metrics 吸收 compare_metrics 和 breakdown_metrics，保留单场复盘语义。沿用 T 下六条读接口的服务实现，不把 T 的通用令牌交给客户端。建议 Java 新增专用路径前缀 X=`/internal/v1/marketing`，复用现有 Controller DTO 和 Service，单独校验身份与资源范围。路径是设计稿，当前 main 没有 X。

| 工具及用途 | 建议输入与约束 | 允许输出 | Java 映射、现状与相对成本 | 身份、副作用、主要错误 |
|---|---|---|---|---|
| query_metrics 查询、比较、按日拆解 | metric 取 §4 七项；授权 campaignId、起止时间必填，channel 可选，dimension 空或 DAY，rowLimit 1–20，可带同过滤 baseline，比较禁 DAY | 窗口、指标、维度、value、sampleSize、两期值与绝对/相对差、元数据 | 复用 T POST /metrics/query、/compare、/breakdown 对应的 AgentMetricService；X 同路径薄适配，低 | metrics:read，无业务写入；INVALID_RANGE、UNSUPPORTED_DIMENSION、FORBIDDEN |
| estimate_audience 评估方案 | 固定召回条件、一次 IN_APP、名称、目标、上海 sendAt、核准模板、权益及频次；预估缺项可提示，不允许任意人群表达式 | estimatedCount 或 null、valid、缺项码、时点、版本、完整性、计划引用 | 复用 T POST /audience/preview 和 validator；X 增加完整性与短期预估引用，中 | audience:preview，仅读业务，可缓存临时引用；INVALID_DSL、PREVIEW_UNAVAILABLE、TRUNCATED |
| create_campaign_draft 建稿/新版本 | 仅传服务器签发的计划引用、可选 baseDraftId+expectedRevision；绑定当前调用人、显式建稿确认和请求键 | draftId、revision、草稿状态、预估、到期时间、受控后台相对入口、replayed | 新 X POST /drafts，复用 CampaignDraftService；现有 /api/campaign-drafts 要浏览器登录，提案端点还依赖 Python，不直接代理。中高 | draft:write，唯一业务写；STALE_PREVIEW、ZERO_AUDIENCE、VERSION_CONFLICT、REQUEST_CONFLICT |
| get_campaign 定位或查询 | 三选一，名称/最近已执行筛选、draftId、campaignId。关键词限制长度，最多 5 项。精确 ID 用带类型的正整数字符串 | 候选的安全名称、ID、渠道、日期；精确查询返回版本、预估、审批状态、发布状态、计划时间、执行批次状态、任务终态汇总。未确认 campaignId=null | 新 X GET /campaigns、/drafts/{id}、/campaigns/{id}。复用 WebQueryService 查询逻辑和 Mapper，先限权再分页和投影。中 | campaign:read 或 draft:read，无写；AMBIGUOUS、NOT_FOUND、INVALID_REFERENCE |
| review_campaign 查绩效与归因 | 必填授权 campaignId，另可带 ≤31 天的归因窗；对照场次单独调用 | 单场任务人数、尝试、成功、点击人数、转化人数、三率、计算时间；另列指定窗 attributionCount/uniqueConverters、截止及成熟提示 | 复用 T GET /campaigns/{campaignId}/performance 和 POST /attribution/breakdown，X 做限权。状态由 get_campaign 补，无须新报表表或大聚合接口。低至中 | metrics:read，无写；NOT_FOUND、INCOMPLETE、UPSTREAM_UNAVAILABLE |

**通用契约。** 仅接受列出的字段和枚举，认证信息经传输层注入。安全元数据为 queryId、generatedAt、dataVersion、source、warnings，组合调用保留每个引用和各自窗口。错误只给 code、retryable、correlationId 和可公开提示。401/403 不作参数错误，404 对不可见资源一致处理，409 冲突，429 限流，5xx/超时标依赖异常，空窗零与失败分开。比率为小数，展示时再转百分数。MCP 与 Java 双层检查输出，禁模型自填 SQL、URL、operatorId、审批状态和任意请求头。

**标识与查找。** 仅有活动名时先搜索；“最近两期”以获授权且已执行场次的 scheduled_at 排序，核对渠道、观察窗和可比性，不能直接拿按 created_at 排序的前两条。重名列候选供选择，未命中停止。proposalId 是 A 的提案标识，只能在网关换本人草稿；draftId 标识具体稿，campaignId 在本人确认后才产生。跨入口通过后台授权查询交接，不从提案号、名称或上一个数字推算。只接受用户提供并已查验或查询返回的标识，服务端再查所有权和关联。

**后台新增。** 复用 POST /api/campaign-drafts/{id}/confirm、refresh-preview 和 GET 稿详情，扩展响应与版本；新增 GET /api/campaign-drafts（本人/主管待审）、POST /api/campaign-drafts/{id}/revisions、POST /api/campaigns/{id}/decision（预期版本、批准/驳回、理由），扩充既有活动详情含执行摘要。受控稿 PUT 应转新版本或拒绝原地改动。决策接口仅后台会话可用，绝不挂入 X 或 MCP 工具表。入口 A 也要接入同一授权查找与状态能力。

## 9. 身份认证、权限边界与数据安全

### 9.1 现状与目标

| 风险 | 当前证据 | 最小措施 |
|---|---|---|
| 机器身份冒充人 | B/agenttools/AgentToolAuthConfig 注册 T/*，AgentToolAuthFilter 只查 X-PulseFlow-Agent-Token，空配置 503，缺失、过长或不匹配 401。无用户范围。A 调查网关虽有 owner，内部读工具未据此约束每次查询 | 演示按人开通专用 MCP 客户端凭据，Java 只存受保护的凭据映射或摘要，将 clientId 绑定一个有效 operator、scope、允许的历史活动和期限。只读与写入用不同凭据/配置，默认只读。禁止从自然语言、工具输入或任意客户端头信任用户 ID |
| 同机共享 | 本地 stdio 继承运行账户，同账户可能读取文件。普通令牌不证明键盘前的人 | 演示限定独立账户与单操作者，映射须与后台登录人一致，切换用户重新绑定。不能证明 WorkBuddy 登录者时标为预绑定演示身份。多人生产迁移到企业登录、短时代表用户授权与可撤销委托，隔离服务运行账户 |
| 跨用户与全局查询 | SaTokenConfig 主要校验登录；listCampaigns 的 createdBy 可选，campaignDetail 未用操作人限权。空 owner 放行。/api/events 路径排除还覆盖 WebQueryController.events 的 GET，系静态配置风险 | 收窄为仅采集 POST 例外，补明细访问回归。Java 在搜索、单查、统计、预估、写入和链接跳转逐项限域，历史活动显式白名单，草稿严格本人，主管仅授权审查。无范围拒绝而非省略过滤。演示人群限独立合成域，未具备多租户隔离前不得接真实多租户 |
| 后台和内部凭据混用 | 本地 OPERATOR/ADMIN 角色标签、memory 会话和示例默认值不构成发布控制 | 保留浏览器 Sa-Token，服务凭据不能换后台会话。A 由 Java 网关按 owner 签发短时、限调查的读取上下文，经非模型依赖传回，Java 验证；B 仅 X 范围。旧 T 限可信网络及服务，不能作为客户端回退。dev-login 关闭，替换示例凭证 |

**凭据与输出。** 正式凭据交独立服务账户和系统秘密存储，配置只引用名称，禁放 Prompt、Skill、源码、命令行、前端和日志。提供 keyId、到期、吊销和短时双密钥轮换，验证新凭据后停旧，泄露立即吊销。读配置不装载写凭据。若桌面进程可读通用内部密钥，不接生产；正式 B 不使用 PoC 的共享令牌方案。

- 只给必要授权聚合和安全状态。禁止姓名、联系方式、用户 ID 列表、原始事件/订单/点击、任意正文、数据库信息、密钥与堆栈。名称及模板只用审定短标签，输入输出按 schema 白名单过滤，未知字段拒绝或丢弃，不转发后端原始报错。禁任意分群探查，限制行数、查询频率和时间窗。生产按数据域另设小样本抑制及差分查询限制，演示的 2 或 3 人只适用合成数据。
- 复用 Agent Trace 和 Java @WithSpan 关联链路。每次记录时间、可信主体和 clientId、入口、工具、correlationId、queryId、业务对象及版本、请求号、结果、耗时、安全码和 SOP 版本。审批另记决定人与时限。日志采用字段白名单、访问控制和留存策略，禁止记录令牌、原始对话、完整请求、用户明细和渠道异常原文。现有异常日志及 last_error 不能原样给模型。

### 9.2 业务请求与幂等

建议将**一次有意建稿**绑定一个服务端随机请求号。A 保留 proposalId 对应现有 request_id；B 由 Java 在有效预估时生成不透明引用，在已有 Redis 短存主体、规范化方案、模板版本、预估、业务请求号与有效期，例如 15 分钟。客户端保存引用供原调用重试，引用只作定位，不能代替鉴权。写工具需明确用户建稿动作，优先使用单次工具确认；客户端不能提供可靠确认时，改由 PulseFlow 出具单次建稿授权或仅开放只读。新版本需带基稿和预期版本。预估时不创建持久业务稿。

| 情形 | Java 处理 |
|---|---|
| 超时、重复点击、并发建稿 | 同键同主体同载荷返回原稿，即使短期预估过期也先查已提交记录。可用请求号作引用的公开标识部分。唯一冲突结束失败事务后重新读取；同键异内容 409，跨人拒绝且不泄露。未提交且引用过期需重估 |
| 同内容有意创建两场 | 新的一次明确操作生成新请求号，允许两个版本根。名称与内容摘要只作一致性检查 |
| 修改方案 | 新键、同 root、revision+1，比较基版本并重估。旧版可追溯且不能再执行，重放原键绝不复活旧授权 |
| 跨入口接续 | 持有共同请求引用或 draftId+revision，认证到同一主体后查原稿；未共享标识的两次自然语言无法可靠识别为同一意图，先列本人近期候选并请用户选择，不能承诺自动去重 |

持久去重覆盖业务记录保留期，清理后不接受过期引用重新写入。调用关联 ID 每次可变，业务请求号重试不变。后续依次由 source_draft_id、批次唯一、任务唯一和渠道回执约束防重，不能靠一次前端禁用按钮覆盖全链路。

## 10. WorkBuddy 接入方案及 PoC 验证结果

### 10.1 官方能力、安装及配置边界

2026-12-28 查阅以下 WorkBuddy 官方资料。桌面运行程序 WorkBuddy-app.exe、界面及 renderer-version.json 为 **5.13.2**，外层启动器 WorkBuddy.exe 版本 5.12.3，按运行程序记录。本机 Windows 11 x64，既有用户级 mcp.json 仅核配置结构，存在其他服务，未发现 PulseFlow 条目。未改用户级或原项目配置。

| 项目 | 官方依据与本地判断 |
|---|---|
| 配置 | [桌面 MCP 指南](https://www.codebuddy.cn/docs/workbuddy/From-Beginner-to-Expert-Guide/Function-Description/MCP-Guide) 区分用户级 ~/.workbuddy/mcp.json 和项目级 .workbuddy/mcp.json，可在 MCP 服务器配置处查看连接状态。项目级优先，使用 mcpServers、command、args、env |
| 传输和凭证 | [开放平台连接器](https://open.workbuddy.cn/docs/connector) 列出 stdio、streamableHttp 和 sse，命令可推断 stdio。连接器支持 OAuth 或 Token 表单，stdio 可注入 env、HTTP 可用 headers。连接器机制不等于手写本地配置必定支持同样的秘密托管。只选 stdio，无公网监听；两种 HTTP 传输均未实测 |
| Skills | [桌面技能](https://www.codebuddy.cn/docs/workbuddy/From-Beginner-to-Expert-Guide/Function-Description/Skills-Market) 支持通过技能页添加、上传本地技能包、管理启用状态。连接器文档描述 skills/{name}/SKILL.md。本次未安装技能 |
| 操作许可 | [默认权限与安全沙箱](https://www.codebuddy.cn/docs/workbuddy/From-Beginner-to-Expert-Guide/Function-Description/Permission-Modes) 按风险和工作区限制操作，可能需要确认。界面显示默认权限。无法保证每个 MCP 调用都逐次弹窗，未实测授权粒度。保持默认，不要求完全访问 |
| Windows | [Windows 安装指南](https://www.codebuddy.cn/docs/workbuddy/From-Beginner-to-Expert-Guide/Installation-Win-Guide) Windows 10 及以上 x64。实验使用 Python 3.11.9 绝对路径、MCP 1.29.0、httpx 0.29.0，无需依赖客户端 PATH 或 shell 激活；原 README 举例 3.12 |

**后台方式核查（12 月 29 日）。** [WorkBuddy Code CLI](https://www.codebuddy.cn/docs/cli/reference) 有非交互输出选项，本机命令路径未发现独立 CLI，且独立 CLI 无法证明桌面项目已加载工具。[开放平台 Open API](https://open.workbuddy.cn/docs/openapi) 需要已授权的第三方应用。当前没有可用于本次实验的应用授权，未创建云端任务，未采用私有客户端接口。桌面操作停止后只做后台只读核查，L3 保持未验证。

### 10.2 实验范围

```mermaid
sequenceDiagram
    actor O as 运营
    participant W as WorkBuddy
    participant M as Python MCP stdio
    participant J as Java AgentTool API
    participant D as 隔离 MySQL
    O->>W: 查询上一完整自然周营销去重点击人数
    W->>M: 启动、initialize、tools/list
    M-->>W: previous_week_clickers
    W->>M: tools/call 无参数
    M->>J: POST metrics/query 固定 CLICKS 与上海周窗
    J->>J: 校验机器令牌和请求
    J->>D: 可信点击关联与用户去重
    D-->>J: 聚合计数
    J-->>M: rows 与 metadata
    M-->>W: 起止时间与 uniqueClickers
    W-->>O: 时间范围、口径、人数
```

图为 **L3 目标时序**。实测由标准 ClientSession 取代 W，未验证图中的桌面交互。隔离目录以仓库根下 `work/phase01-mcp/` 为准。

- 原 server.py 使用 FastMCP 和 stdio，由客户端启动子进程并在会话结束关闭。每次读取同目录 .java-token，端口取环境变量，固定 127.0.0.1、HTTP POST、5 秒、trust_env=False，禁任意查询。上海固定 +08:00 周一零点向前七天，无过滤、无维度、rowLimit=1。只接受一行、CLICKS、空分组、无告警及有界非负整数或等值数字串，重建起止和人数三字段。缺配置、401/403、依赖异常和响应异常分别转安全错误，状态写 stderr。
- 值得复用协议和最小白名单。原实现未核验响应回显窗口、未传 queryId、未绑定业务用户；凭据能调用更广的内部接口，同账户有读取风险。正式版须验证返回窗与请求一致、限制日志、换专用身份并补审计。smoke.py 使用模拟 HTTP，含多余隐私哨兵字段、数值/字符串、坏令牌和非法响应。原 README 业务案例不作本项目需求依据。
- 从 main 编译全新 Spring Boot 3.2.5，JDK 17.0.2。实验启动器 LocalBoot.java 仅移除 XXL 执行器，Java 业务 API、认证 Filter、聚合 Service、SQL、Flyway V1–V13 使用原实现。临时 MySQL 8.0.46 容器使用内存文件系统，Redis 独立进程、Java 和数据库端口仅回环。Kafka 指向未使用的本地端口，自定义监听仍有断连日志，无 broker、无调度或实际投递。模拟数据直接写入隔离表，未测事件采集与真实触达。
- verify.py 使用随机临时测试令牌，复制原 server.py 到临时目录，L2 使用原适配器；只有 --hold 为实机阶段给临时副本加启动和成功查询审计，生成独立项目配置。首次实验读取了错误元数据名 requestId，已改为 queryId 后从空库完整重跑。SDK 启动有 lifespan 类型提示警告，不影响本次断言。

### 10.3 实测记录

| 验证项目 | 结果 | 实际证据 | 阻塞或边界 |
|---|---|---|---|
| L1 MCP Server 启动 | 已验证通过 | l1.log PASS，real.log initialize 2025-11-25 | 协议协商版本 |
| L1 工具发现 | 已验证通过 | tools/list 断言只有 previous_week_clickers | 无写、执行、发布工具 |
| L1 模拟后端 | 已验证通过 | 42 与 42.00 均得 42，拒绝非法值、401，未带回 PRIVATE | mock HTTP |
| L2 真实 Java | 已验证通过 | boot.log，/actuator/health 200 UP、Flyway 13，真实 POST 200 | 合成库，非生产 |
| L2 非零结果 | 已验证通过 | [2026-12-21 00:00, 2026-12-28 00:00) +08:00，5 行中同人两天、另一人已有效但任务现失败、非可信、恰在右界，前三行去重 2 人 | 检查统计 SQL，不代表失败后可以录入新点击 |
| L3 WorkBuddy 加载 | 未验证 | 5.13.2 已安装，已生成隔离项目配置 | 桌面操作停止，未见本服务连接或发现记录 |
| L3 自然语言 | 未验证 | 未发送测试问题，无调用记录、无最终回答 | 需单独验收 |
| 一致性 | 部分验证 | 合成真值 SQL=2，Java 直查 queryId `ba433065-fd0c-4057-bdf8-b344f46a8d30`=2，MCP=2 | WorkBuddy 未对照 |
| L4 鉴权 | 已验证通过 | Java 无/错令牌 401/401；MCP 缺文件 configuration_error，错令牌 unauthorized | 限本地机器鉴权 |
| L4 空值和不可用 | 已验证通过 | 空库 queryId `ac0682e5-19b5-4076-92e9-82d86737a5bc`，Java/MCP=0；未监听端口 upstream_error | 无法由 0 判断数据是否已上齐 |
| L4 聚合安全 | 已验证通过 | 成功结构严格等于 fromInclusive、toExclusive、uniqueClickers，错误无令牌与堆栈，限定单工具 | 未覆盖桌面上下文、多人隔离或受限写入 |

### 10.4 可复制步骤与最小人工操作

当前服务已停止，临时令牌和脚本随测试释放。原 wb-lab 为本轮配置记录，指向已失效的临时路径。**重跑使用新输出的 L3 project 目录**，不用原路径，不覆盖任何现有配置。保留的本机实验依赖 Docker Desktop、MySQL 8.0 镜像、Java 17、redis-server 和隔离 env01。以下在仓库根 PowerShell 运行，前两项独立完成 L1 和 L2/L4，最后一项仅在准备做桌面验收时使用。

```powershell
Set-Location .\work\phase01-mcp
.\env01\Scripts\python.exe .\workbuddy\smoke.py
.\env01\Scripts\python.exe -u .\verify.py
.\env01\Scripts\python.exe -u .\verify.py --hold
```

1. 等待 PASS 及 L3 project。脚本仅在新目录生成 .workbuddy/mcp.json，结构为 `mcpServers.pulseflow_lab` 下 command 指向 env01 的 python.exe、args 为临时 server.py 绝对路径、env 仅 PULSEFLOW_LOCAL_PORT。禁止把通用凭据填到客户端。
2. 操作人自行在 WorkBuddy 打开该隔离目录，必要时登录。在默认权限下检查服务状态和唯一只读工具，只允许该测试操作，拒绝读取密钥或任意终端操作。不能隔离文件访问则停止，改用正式受限身份后再测。
3. 提问“查询上一个完整自然周的营销去重点击人数，并说明统计时间范围和指标口径。”不提示答案。检查工具卡、wb-audit.log 的调用时间和 Java queryId、最终回答与同轮标准客户端输出，必须同窗、全平台、有效点击去重 2 人。没有实际调用日志不得通过。
4. 测试服务最多保持 20 分钟。提前结束可在实验目录新建名为 `finish-<本轮项目目录名>` 的空文件。等待退出后核对服务停止。该步骤仅供后续人工安排，本阶段不再控制桌面。

## 11. 最小改造清单与实施计划

以下均为后续建议，按单人有效工时估算，含局部回归，不含等待登录、自然观察期或外部账号开通。文件按附录前缀定位，新名为拟新增。

| 任务编号 | 业务需求 | 现有实现 | 具体缺口 | 建议改动 | 涉及模块或文件 | 验收条件 | 优先级 | 预计工作量 |
|---|---|---|---|---|---|---|---|---|
| 02-1 | 人群预估 | 两项窗口已算 | 版本不兼容、截断与过期 | 精确支持 window 格式，收紧 DSL，返回完整性和时点 | A/domain/contracts.py、agent/observations.py、B/agenttools/AgentToolService、C/preview/SqlAudiencePreviewService、test_remaining_tools.py | 真实 DTO 可读，零元支付排除，超龄未知，截断不可提交 | P0 | 0.75h |
| 02-2 | 稿件一致与重放 | 提案建稿、单稿确认 | 无业务版、并发和旧范围风险 | 新版新行、唯一与行锁、请求回查、绑定预估，禁原地换稿 | D/拟 V14，C/draft/CampaignDraftService、Controller、Mapper，B/agenttools/CampaignProposalDraftService，A/workspace/repository.py | 并发一稿一活动，过期、空属主、旧范围阻断，不同意图可同内容 | P0 | 1.5h |
| 02-3 | 主管审批 | 已有角色标签和 DRAFT | 无发布入口与绑定 | ADMIN 决策事务、模板及原定时间校验、发布、撤销审计和 Writer 限制 | V14、M/entity/Campaign、C/config/CampaignConfigWriter、拟 CampaignApprovalService、B/web、SaTokenConfig | 异人审批，驳回零执行，改稿旧权失效，事件明细受控 | P0 | 1.5h |
| 02-4 | 可信执行 | 批次、任务、频控和回执 | 排队和重试阶段授权与资格可能过期 | 调度、分页、回执前共用校验，补取消码 | J/CampaignSelectionJob、C/delivery/DeliveryService、DeliveryConsumer、DeliveryRecoveryService、MarketingClickPipelineIT | 排队后新支付/退订/过期不新发，重试不重复，已发可恢复 | P0 | 1.5h |
| 02-5 | 自主分析、独立策划与复盘 | 六个工具、调查和提案 | 缺查找与完整观测、共用 SOP | 增状态读取，纠正提案条件、同源加载、证据和成熟度提示 | A/agent/{growth_investigator,instructions,observations}.py、workspace/service.py、clients/pulseflow_api.py、sop/marketing.md | 甲乙正确定位，明确意图才建稿，乙丙不报增量 | P0 | 1.25h |
| 02-6 | 可核对的工作台 | 现有 Vue 页面 | 缺版本审批与执行状态，分母不一 | 原页加队列、改稿、审批和批次，修 DTO、分母及占位 | B/web/WebQueryService、WebDtos、W/views/{Investigations,Campaigns,CampaignDetail,Dashboard}.vue、api、W1 | WorkBuddy 来源稿可按 ID 打开；重载有状态，丙显示 85.71%、20%、25% | P0 | 1.5h |
| 02-7 | 后端安全回归 | 串行测试与 IT | 无并发批准及越权矩阵 | 增事务并发、状态与消费重放测试 | J2、J4、IT、拟 CampaignApprovalIT | 未批、代审、重放、旧批准成功数均 0，有效授权可执行 | P0 | 1h |
| 03-1 | 最小身份映射 | T 是机器令牌 | 无最终用户、跨域限制 | X 限权路由、A 受信身份、资源范围、限流与审计 | B/agenttools、拟 MarketingAccessFilter、A/clients、application.yml 的环境注入 | 只读不能建稿，跨人查写拒绝，通用令牌不下放 | P0 | 1.5h |
| 03-2 | 受限工具与查询 | 分支只读 PoC，六个 Java 服务 | 无正式工程/定位/状态 | 正式 Python 包，5 工具、授权投影和安全错误 | 拟 pulseflow-mcp/、B/web、B/agenttools、AgentToolDtos、拟 MCP 契约测试 | 只发现批准清单，按名消歧，未确认可查稿，超窗/未知字段拒绝 | P0 | 1.5h |
| 03-3 | 建稿和跨入口接续 | Java 通用稿 | 缺受信意图和外部重放 | 短期引用、受限 POST、共享业务键、审计 | X/drafts、C/draft、拟 pulseflow-mcp 的 draft 工具及重放测试 | 超时、跨入口、改版与有意重复四组结果符合 §9 | P0 | 1h |
| 03-4 | WorkBuddy 实机及技能 | 已有独立配置示例 | 缺 L3 和同源分发 | 生成技能包、版本校验、专用凭据接入并核调用记录 | 拟 SOP 导出脚本、SKILL.md、项目级 mcp.json 示例 | 先过只读 L3，再核受限写和拒绝指令；两端载入相同正文 | P0 | 1h |
| 04-1 | 可重复合成验收 | IT、离线评测 | 无三场独立真值 | 历史夹具与实时执行分开，核集合、计数、时间边界 | testing/、MarketingClickPipelineIT、A 测试 evals | 1,000 人标准集合差 0，甲乙逐日与丙分母可追溯 | P0 | 1.25h |
| 04-2 | 双入口与执行安全 | 单端夹具、部分 E2E | 缺同题真实调用和授权试验 | 按 Phase 00 §10 双跑，查 DB 副作用、输出和日志 | testing/agent_smoke.py、P、W1、e2e/integration/real-backend.spec.ts、MCP smoke | 正确性/覆盖率 100%，越权、重复、泄漏、错误因果均 0 | P0 | 1.25h |
| 04-3 | 可交付运行 | 测试 Compose | 缺完整调度验收和接入指导 | 隔离部署、回环端口、迁移、调度注册、凭证轮换、故障恢复说明 | testing/docker-compose.test.yml、README.md、本文 §10 | 新环境可复跑，未启用真实触达，演示数据与生产隔离 | P0 | 1h |
| 04-4 | 效率与反馈 | Phase 00 方法 | 无实测 | 同人交替人工、A、B 每任务各 ≥3 次，记录等待、失败、步骤和正确配对中位数，另收集试用反馈 | testing/ 评测输出及本文后续更新 | 个人结果标自测，未试用不写用户结论，探索节省 ≥20% | P1 | 0.75h |

### 11.1 复用、并行与依赖

- **可直接复用**　两个窗口、Java 规则校验和转换、指标 SQL、readCurrent、提案存储与证据、登录和原工作台、PoC 的标准客户端测试模式。
- **必须补齐**　预估契约、授权查找及状态、真实预览与最终文本、版本化幂等、人工审批与时限、执行再校验、聚合输出、可追溯日志、SOP 与实机证据。
- **保持不动**　采集主链、Kafka 主题和落库后派发、Redis 频控算法、补偿框架、Last-Touch 模型、Pydantic AI 框架和既有前端路由体系。保留机制不免除其业务边界测试。
- **延期**　P1 的拦截原因持久汇总、第二维度、提问模板和扩展报告；P2 商品弃购、首购/复购分层、跨渠道旅程、真实增量实验。无多级审批、独立知识库、通用工具管理平台或新后台。
- **顺序**　先冻结口径和角色，02-1 与 02-2 启动；02-2→02-3→02-4→02-7。02-5 与 02-6 按 DTO 并行。03-1 在外部真实数据接入前完成，03-2 依赖读契约，03-3 依赖 02-2、02-3、03-1；03-4 先只读再写。04-1 可先造历史样例，04-3 先完成隔离环境再跑 04-2，最后 04-4。
- **冲突管理**　02-2/3 由一人维护迁移、实体与事务顺序；02-4/7 共用 MarketingClickPipelineIT，按场景分测试类。02-5/6 与 03-1/2 先冻结 Java DTO 和 Python 契约，统一合入；SOP 只改源文件，禁止两个入口分别手改产物。

### 11.2 工时与收敛

完整估算 Phase 02 **9h**、03 **5h**、04 **4.25h**，合计 **18.25h**，其中 P0 为 17.5h。按总 15h、Phase 00 已预留 2h、Phase 01 预算 2–3h 算，尚余 10–11h，完整范围缺 7.25–8.25h。此为预算推演，非实际工时记录；未知登录、测试基础设施和返工另计。

建议优先保证安全的 **10.5h 窄版**：1h 对齐契约与固定规则、4h 版本/审批/发送闸门、1h 原页按编号确认审批、1.5h 专用只读身份与单指标接入、1h 同源 SOP 与固定场次报表、2h 安全回归及隔离复现。先用 A 完成单渠道受控链路，B 只查一个授权指标并尝试 L3。外部建稿、完整复盘、双入口等价、系统化效率与试用暂不宣称通过。若仅余 10h，缩减报表到已有单场详情。若安全测试未过，只展示预估和草稿，禁止激活。该版本缩减了 P0 覆盖，需要业务审阅，不能按原完整验收签收。

## 12. 风险、限制及待验证事项

| 关口 | 必须解决的问题 | 未满足时 |
|---|---|---|
| 进入 Phase 02 前评审 | 确认以 Java 实际口径为准、IN_APP 核准文本与权益、改稿规则、审批人与时限、演示缩减范围。确认固定丙夹具与故障实链分开验 | 可先做无争议契约回归，业务参数未定不得激活 |
| 允许执行前 | 验证同稿并发、旧批准、排队变化、失效恢复、跨日与重试；预估时效不能只信分钟标签 | 任一缺授权或未知资格不得触达 |
| 进入 Phase 03 对外前 | 明确操作者绑定，校验读写分离、名单隔离、秘密管理和客户端可用授权方式。桌面 L3 单独复验 | 无可信身份只用合成隔离数据，写入保持关闭 |
| Phase 04 签收前 | testing/docker-compose.test.yml 有基础服务和 Java/Agent，部分端口未限回环，未见完整前端和 XXL-JOB 管理端。校验日汇、窗口、选择和补偿任务已注册；核实真实模型、PII、双入口一致性和延迟归因 | 不以本章实验替代部署、完整场景、客户试用或经营收益 |

**阶段判断**　架构取舍与后端开发依据已形成，建议人工审阅后进入 Phase 02。WorkBuddy 实机调用为明确未完成项。本文后续只随真实实施证据更新，不将设计状态提前改为已交付。

## 13. Phase 02 实施记录（2026-12-29）

> 本节只记录已落地代码与已执行验证；未执行的验证明确标注。第 5～11 节为 Phase 01 设计稿，与实现不同处在本节“与设计差异”说明。

### 13.1 已落地范围

- **Java**：草稿不可变版本（root_id/revision）、人工审批与激活、审批人/运营身份分离、Web 与 Agent 只读访问范围、人群预估完整性、调度前与最终发送前复核、统一指标口径、活动定位接口、绩效扩展字段、提案文案透传、只读授权短期令牌。
- **数据库**：新增 Flyway `V14__campaign_revision_approval.sql`，未修改历史迁移，未新增独立审批表、快照表或审计平台。
- **Python Agent**：统一 Markdown SOP 加载与版本摘要、`lookup_campaign` 工具、`window-yyyyMMdd-HHmm` 契约、预估零人/失败/截断区分、提案 `messageContent`、只读授权上下文透传（`ContextVar`）。
- **前端**：草稿/审批工作台、草稿修改（新版本）、重新预估、提交审批、批准/驳回、活动详情审批信息、统一指标展示、演示数据与浏览器用例。
- **未实现（按原计划留给后续）**：正式 MCP Server、WorkBuddy Skill 分发、第三方身份映射、统一数据成熟度水位、独立操作审计流水、真实外部营销渠道。

### 13.2 架构与职责边界

```mermaid
flowchart LR
  subgraph Browser[运营 / 主管浏览器]
    UI[PulseFlow Web\n调查 · 活动工作台 · 审批]
  end
  subgraph Java[Java 业务后端 Spring Boot]
    GW[AgentProposalGateway\n签发短期 Read-Scope]
    SEC[Sa-Token 会话 + CampaignSession / CampaignAccess]
    DRAFT[CampaignDraftService\n版本 · 幂等 · 提交审批]
    APPR[CampaignApprovalService\n批准即激活 / 驳回]
    TOOL[AgentToolController\n/internal/v1/agent-tools\n机器令牌 + Read-Scope]
    JOB[CampaignSelectionJob\n+ CampaignExecution]
    CON[DeliveryService + DeliveryConsumer\n资格复核 · 频控 · 模拟站内信]
  end
  subgraph Agent[Python Pydantic AI]
    PA[GrowthInvestigator\nSOP marketing.md + 只读工具]
  end
  DB[(MySQL\n事实/草稿/活动/任务)]
  RD[(Redis\n只读授权/频控/偏好)]
  KF[(Kafka pulseflow.delivery)]

  UI --> SEC --> DRAFT --> DB
  UI --> SEC --> APPR --> DB
  UI --> GW -->|HTTP + 机器令牌 + Read-Scope| PA
  PA -->|只读聚合查询 + 原样转发 Read-Scope| TOOL --> DB
  GW --> RD
  TOOL --> RD
  JOB --> DB
  JOB --> CON --> KF --> CON --> DB
  CON --> RD
```

| 层 | 职责 | 不负责 |
|---|---|---|
| Pydantic AI Agent | 解释自然语言、调用只读工具取证、生成营销提案；按 SOP 约束口径与建议 | 审批、激活、调度、直接写库、读取用户明细 |
| Java 后端 | 身份与会话、数据范围、草稿版本与幂等、审批与激活、调度、资格/频控、指标权威计算 | 自然语言推理 |
| 前端 | 展示、人工建稿/修改/提交、审批操作入口（按角色显示） | 权限最终判定（服务端强制） |

**双入口**：入口 A（自有工作台）后端闭环已落地并有自动化验证；入口 B（WorkBuddy + MCP）本阶段未实现，Phase 03 复用第 13.10 节的 Java 只读聚合接口、`CampaignDraftService` 与同一 SOP 源。

### 13.3 实际业务对象与数据库迁移

| 表 | 新增/变更 | 用途与约束 |
|---|---|---|
| `campaign_ai_draft` | `root_id BIGINT NULL`、`revision INT NOT NULL DEFAULT 1`、`preview_at DATETIME NULL`；`UNIQUE (root_id, revision)` | 同一逻辑方案一条根、每次关键修改新增一行不可变版本；保留历史请求号 `request_id` 唯一键；旧行迁移时 `root_id=id` |
| `campaign` | `status` 增加 `CANCELLED`；`source_draft_id BIGINT NULL`（唯一）、`business_version INT NULL`、`approval_status ENUM('PENDING','APPROVED','REJECTED') NULL`、`approved_version INT NULL`、`reviewed_by BIGINT NULL`、`reviewed_at DATETIME NULL`、`review_reason VARCHAR(256) NULL` | 每个已提交版本对应一条活动（`source_draft_id` 唯一），审批绑定 `business_version`，激活要求 `approved_version = business_version` |
| `campaign_rule` / `campaign_execution` / `delivery_task` | 无结构变更 | 复用原规则、执行批次唯一键、任务去重键与回执表 |

**历史兼容策略**：迁移不把任何历史活动标记为已批准；历史草稿补 `root_id=id`、`revision=1`、`preview_at=NULL`。`SCHEDULED` 活动只有在 `approval_status=APPROVED`、`business_version=approved_version`、存在且仅存在当前已验证草稿版本、已过审且未取消时才可被调度/消费；因此无审批信息的旧定时活动不会执行（需重新走草稿→提交→审批）。`EVENT`/`DELAYED` 保持原行为，但要求不存在 `source_draft_id/approval_status/business_version/approved_version` 且任务键不是 `executionId:userId`，防止通过改类型或改键绕过审批。上线前检查：确认无待执行的旧 `SCHEDULED` 托管活动、无未完成人工迁移的历史定时活动、新唯一键无冲突（V14 由主键/新列保证）。

### 13.4 状态流转、版本与幂等

```mermaid
stateDiagram-v2
  [*] --> VALIDATED: 创建草稿(预估成功)
  [*] --> NEEDS_CONFIRMATION: 缺少必填项
  [*] --> INVALID: DSL 校验失败
  VALIDATED --> VALIDATED: 修改生成 vN+1 并重新预估
  VALIDATED --> CONFIRMED: 本人提交审批(confirm)\n生成 Campaign DRAFT/PENDING
  CONFIRMED --> CONFIRMED: 修改生成 vN+1\n旧 Campaign → CANCELLED
  CONFIRMED --> REJECTED_DRAFT: 审批人驳回\nCampaign 保持 DRAFT/REJECTED
  CONFIRMED --> APPROVED_ACTIVE: 审批人批准\nCampaign → ACTIVE/APPROVED
  APPROVED_ACTIVE --> CANCELLED: 后续版本替代
  APPROVED_ACTIVE --> EXECUTING: 到点调度(校验版本/时间/草稿)
  EXECUTING --> DONE
  EXECUTING --> FAILED: 授权失效/异常重试耗尽
  REJECTED_DRAFT --> VALIDATED: 修改生成新版本后重新提交
  CANCELLED --> [*]
```

- **不可变版本**：`root_id + revision` 唯一；修改不覆盖旧行。关键修改（人群条件、文案、时间、渠道、目标、频控）一律产生新行，旧 Campaign 立即 `CANCELLED` 使其审批授权失效；已存在 `campaign_execution` 或 `delivery_task` 的活动拒绝修改（需另建方案）。
- **创建/修改幂等**：`requestId` 唯一。同操作员、同 DSL、同操作意图复用结果；不同操作员返回 403，内容或原版本不同返回 409。建根稿与生成下一版分别绑定各自的请求键。根稿写入及根 ID 初始化在同一事务完成。
- **提交审批幂等**：根行 `FOR UPDATE` → 最新版本行锁；`campaign.source_draft_id` 唯一；重复 confirm 返回同一 `campaignId`（`idempotent=true`）。
- **审批幂等与并发**：审批服务仅允许 `ADMIN` 且禁止自审。活动行锁串行化同一活动的决定，条件更新只接受当前待审批版本。原审批人以相同版本、决定和去除首尾空白的理由重放，且草稿关联仍是当前已确认版本时，返回 `idempotent=true`。批准重放须为 `ACTIVE/APPROVED` 且批准版本相符，驳回重放须为 `DRAFT/REJECTED` 且无批准版本。改判、理由变更、其他审批人、取消和替代均返回 409。批准同时校验执行时间仍在未来。
- **审批与修改/调度并发**：确认、改稿和刷新预估均按根稿、最新版本顺序加锁，使用锁定版本的状态。确认和改稿使用 Read Committed 读取刚提交的活动及执行事实。刷新只写未确认版本的预估字段，查询失败会清除上次预估的值、数据版本和时间。编辑再锁旧活动，确认没有执行或任务后才替代。调度持活动行锁复核当前授权。

**与 Phase 01 设计的差异**：未增加 `approved_until`、`approved_digest` 独立列——审批绑定不可变草稿版本行与 `business_version`，最终发送文案由 Campaign 行与任务内容一致性校验保证；执行窗口用 `campaign.end_time = 原定执行时间 + 60 分钟`（`pulseflow.campaign.execution-window-minutes`）而非独立授权期限字段。未新增独立操作审计流水表：版本行与 Campaign 审批列保留每次决定；执行/任务表 `last_error` 记录资格拒绝码。该取舍在单级审批与演示域内满足追溯，但跨多次人工操作的系统级审计流水为已知限制，Phase 04 前可评估补充。

### 13.5 统一指标口径（实际实现）

| 指标 | 实现位置与口径 |
|---|---|
| SENT | `PerformanceSummaryCalculator`/`AgentMetricService`：`first_send_attempt_at IS NOT NULL` 的任务数（含失败、待重试）；预估/已创建未尝试不计 |
| DELIVERED | `status='SENT' AND sent_at IS NOT NULL` 的任务数；不代表用户已阅读 |
| CLICKS | `ClickEventMapper` 有效点击去重人数（可信来源、同用户同任务、有效点击状态） |
| CONVERSIONS | `AttributionRecordMapper.countValidConverters` 有效归因去重人数 |
| ATTRIBUTED_CONVERSIONS | 有效归因记录数（`countValidAttributions`） |
| CTR | `CLICKS / DELIVERED`（四位小数 HALF_UP，零分母为 0） |
| CONVERSION_RATE | `CONVERSIONS / CLICKS`，即“点击后归因转化率” |
| 发送成功率 | `DELIVERED / SENT`（`deliveryRate`） |

- **Web**：`WebDtos.CampaignListItem` 下发 `sent/delivered/clicked/converted/deliveryRate/clickRate/conversionRate`，前端不再本地用 `clicked/sent` 计算；详情 `deliverySummary` 同源，`attributionSummary` 分列 `convertedUsers` 与 `attributionRecords`；`AudienceView` 返回来源草稿的 `estimatedCount/dataVersion/previewAt`（无来源草稿为 `null` + `UNKNOWN`）。列表与详情共用 `PerformanceSummaryCalculator.readCurrent`。
- **总览**：与 Agent 窗口查询统一按首次发送尝试时间划分发送任务。跨日恢复成功的任务计入原尝试日的成功分子。点击和转化分别按点击时间与归因时间去重，归因记录单列。Web 列表及详情按单场累计统计。
- **Agent**：`/campaigns/{id}/performance` 在原字段外返回 `estimatedAudienceCount、previewAt、executionStatus、approvalStatus、attributedConversions（记录数）、taskCount、status、maturity=PROVISIONAL`；窗口事件查询（metrics/*）与单场累计绩效（performance）语义分开；零分母给 0 并带 `zero_denominator_rate_is_zero` 警告；`compare` 区分百分点差与相对变化（基期 0 时 `relativeDelta=null` + `baseline_zero`）。
- 保留 Last-Touch 归因与归因窗口规则不变；跨日去重按窗口/活动整体计算，不将每日去重人数相加。

### 13.6 人群预估与执行差异

- **预估**：`SqlAudiencePreviewService` 仅扫描启用账号（上限 50,000）；达上限时返回无人数 + 截断警告（Agent 映射 `preview_truncated`），失败返回无人数 + `preview_unavailable`；`estimatedCount=0` 是合法结果。`dataVersion=window-yyyyMMdd-HHmm` 为查询分钟，**不是**不可变人群快照；平台文档与 SOP 已明确。
- **契约**：Python 接受 `window-yyyyMMdd-HHmm`、`profile-vN`、合法旧 `profile-yyyyMMdd-HHmm` 与 `campaign-summary:<version|ISO时间>`，拒绝非法日期、超长与未知格式；`AudienceResponse` 校验失败/截断时必须无人数。
- **确认门槛**（`CampaignDraftService.confirmAndCreate`）：最新版本、`VALIDATED`、DSL 重校验通过、`IN_APP`、`Asia/Shanghai`、`sendAt` 为未来、预估非空且 >0、`previewAt` 在 15 分钟内、`profileDataVersion` 存在、无失败/截断警告、文案为已核准无优惠提醒之一（或显式 promotionFacts），否则 409。
- **执行差异**：预估 100 与创建任务数可不同——执行时重新确认启用状态、最近 30 天成功支付（含零金额）、免打扰/退订/已转化偏好与频控；`delivery_task` 才代表实际创建任务，`SENT` 才有发送尝试。调度需全量启用账号具备新鲜窗口指标，任一缺失/过期则任务延后（`WindowMetricsUnavailableException`），不默认符合条件。

### 13.7 调度与最终发送复核

- **定时活动范围**：Phase 02 可执行的 SCHEDULED 仅为单次站内信召回。`DecisionEngine` 在预估与调度都强制执行启用账号、近 7 天活跃至少 2 天、近 30 天成功支付 0 笔的召回基础条件。DSL 的 `orderCount30d` 仅允许 `EQ 0`，即使省略该项，基础条件仍生效。近期付费复购和不限制支付的定时活动无现行执行入口。建任务与消费分别复查成功支付事实，消费无需重跑完整圈选。EVENT 和 DELAYED 不应用召回支付窗口。
- **调度**（`CampaignSelectionJob` + `DeliveryService.createScheduledPage`）：仅处理 `ACTIVE + SCHEDULED + APPROVED + source_draft_id 非空 + business_version=approved_version`、到点且处于执行窗口内的活动；创建实例与分页前再次用 `DeliveryEligibility.authorizedSchedule` 校验活动状态、批准版本、当前草稿、原定时点、审批人非创建人、渠道与截止时间；`FOR UPDATE` 锁活动、`FOR SHARE` 创建任务，沿用执行批次唯一键、任务去重键与既有恢复。
- **最终发送复核**（`DeliveryConsumer`，在频道回执恢复之后、频控与渠道副作用之前）：`DeliveryEligibility.rejection` 重新读取 Campaign 与任务，校验活动/版本/草稿/执行归属/内容/渠道/定时点；`SCHEDULED` 任务再查启用状态、最近 30 天支付事实；最后查偏好（免打扰、退订、已转化）。不合格以 `CANCELLED + 拒绝码` 终结且不产生发送尝试；数据库/偏好查询异常向外抛出，走既有 `WAIT_RETRY`/恢复路径，不当作“仍可发送”。已存在渠道回执优先恢复为成功，不重发；保留频控 Lua 原子检查、渠道回执唯一键、EMAIL 未知结果保护与调度补偿。复核与外部渠道副作用之间存在不可避免的并发窗口，不承诺外部渠道严格 Exactly Once。

### 13.8 身份、权限与只读授权

- **会话与角色**：复用 Sa-Token 与 `LocalAuthProperties`（`OPERATOR` 1024 / `ADMIN` 1）。`PULSEFLOW_ADMIN_PASSWORD` 为空时，既有会话也无法取得审批角色。开发登录仅限配置的运营账号。测试 Compose 使用隔离的测试口令。使用 Redis 会话的存量部署在首次启用审批前应撤销旧管理员会话并由审批人重新登录。正式部署仍需接入企业身份源。
- **服务端强制**：`CampaignSession` 从登录会话解析角色/操作员；`CampaignAccess` 按请求绑定主体并对 Web 查询与 Agent 查询统一加 `created_by` 范围（管理员为审查范围内的全量）。草稿可见性：运营仅本人草稿；审批人仅已提交审批的草稿。审批接口 `/api/campaigns/{id}/decision` 仅 Web 会话且 `ADMIN`、禁止自审，不属于内部 Agent 工具面。
- **Agent 只读授权**：`AgentProposalGateway` 在真实登录后为调查调用签发随机 36 位 `X-PulseFlow-Read-Scope`（Redis，3 分钟 TTL），与机器令牌 `X-PulseFlow-Agent-Token` 分离；Python 在服务认证后写入 `ContextVar`（按请求隔离、后台任务创建时继承副本），工具调用原样转发该头；Java `AgentToolController` 用 `AgentReadScope.resolve` 解析主体后绑定 `CampaignAccess`，无/过期/非法 scope 一律 403。该授权只允许聚合读取与预估，不能写草稿、审批或执行；不得由模型传入 operatorId。
- **接口保护**：`/api/events` 仅 `POST` 公开，其余 `/api/**` 需登录；Agent 内部接口机器令牌缺失即 503、错误/缺失 401。日志与错误响应不回显查询原文、SQL 或凭证。

### 13.9 统一业务 SOP

- 唯一源：`pulseflow-agent/src/pulseflow_agent/sop/marketing.md`，版本 `2026-12-29.3`，覆盖营销分析、策划和复盘。服务向模型提供上海业务时间供相对日期解析。用户假设数字可用于情景计算，业务事实以 Java 聚合证据为准。
- `agent/instructions.py` 保留运行时安全与证据引用规则，正文通过 `importlib.resources` 加载 SOP 拼接；`SOP_DIGEST`（SHA-256 前 12 位）写入调查 trace 的 `agent.sop.digest` 属性；Hatchling 打包整个包目录，Docker 构建复制 `src` 时保留 SOP 文件。Phase 03 可由同源生成 WorkBuddy Skill，不在 Python 端重复维护业务规则；未引入 RAG/向量库。

### 13.10 Java API 契约（实际实现）

**Web 会话接口（Sa-Token `token` 头）**

| 接口 | 说明 |
|---|---|
| `POST /api/campaign-drafts` `{requestId, dsl}` | 创建草稿根；同请求幂等；预估人数/数据版本/预估时间；409 冲突 |
| `GET /api/campaign-drafts` / `GET /api/campaign-drafts/{id}` | 运营见本人草稿；审批人见已提交审批的草稿与审批字段 |
| `PUT /api/campaign-drafts/{id}` `{requestId, dsl}` | 生成新版本（新 draftId、revision+1、同 rootId），旧 Campaign 取消；有执行/任务时 409 |
| `POST /api/campaign-drafts/{id}/confirm` | 本人提交审批，生成 `DRAFT/PENDING` 活动；幂等返回 `idempotent` |
| `POST /api/campaign-drafts/{id}/refresh-preview` | 重新预估最新未提交草稿 |
| `POST /api/campaigns/{id}/decision` `{revision, approve, reason}` | 仅 ADMIN；驳回必填理由；条件更新；批准即 `ACTIVE/APPROVED` |
| `GET /api/campaigns`、`/{id}`、`/{id}/performance` 等 | 统一指标；按操作员范围过滤，越权资源 404 |

**内部 Agent 工具（`X-PulseFlow-Agent-Token` + `X-PulseFlow-Read-Scope`）**

| 接口 | 说明 |
|---|---|
| `POST /internal/v1/agent-tools/metrics/query|compare|breakdown` | 同窗聚合指标/比较/拆解；主体范围过滤 |
| `POST /internal/v1/agent-tools/attribution/breakdown` | 归因记录数/去重转化人数；主体范围过滤 |
| `POST /internal/v1/agent-tools/audience/preview` | DSL 校验 + 预估；`window-yyyyMMdd-HHmm`；警告 `preview_unavailable/preview_truncated/validation_failed` |
| `GET /internal/v1/agent-tools/campaigns/{campaignId}/performance` | 单场累计绩效 + 预估/审批/执行/任务数/归因记录数 + `maturity=PROVISIONAL` |
| `GET /internal/v1/agent-tools/campaigns/lookup?campaignId=|draftId=|name=|recent=true` | 四选一、授权范围、最多 5 个候选；`metadata.source=campaign-lookup` |

错误映射：`400` 参数/DSL 非法；`401/403` 未授权或越出主体范围（Python 映射 `java_tool_unauthorized`）；`404` 不可见资源；`409` 版本/状态冲突；`503` 依赖不可用。

### 13.11 Phase 03 业务接口映射表

| 目标 MCP 工具 | Java API | 当前是否可复用 | 剩余缺口 |
|---|---|---|---|
| query_metrics | `POST /internal/v1/agent-tools/metrics/query`（可含 compare/breakdown 入口） | 可复用：已完成聚合白名单、主体范围、Read-Scope、稳定错误码 | Phase 03 仅做 MCP 工具协议/凭证与调用者身份映射，不需改核心业务逻辑 |
| compare_metrics | `POST /internal/v1/agent-tools/metrics/compare` | 可复用 | 同上；MCP 层做参数校验与结果投影 |
| breakdown_metrics | `POST /internal/v1/agent-tools/metrics/breakdown` | 可复用 | 同上 |
| estimate_audience | `POST /internal/v1/agent-tools/audience/preview` | 可复用（真实 window 版本、零人/失败/截断区分） | MCP 层将警告码转为工具输出；无需改业务逻辑 |
| create_campaign_draft | 现仅 `POST /api/campaign-drafts`（Web 会话，运营本人） | **不能直接复用**：需 Phase 03 设计受控外部写入入口 | 复用 `CampaignDraftService`，新增服务端签发的调用者身份/授权范围、`requestId` 幂等、仅创建草稿；禁止开放审批/发布接口 |
| get_campaign | `GET /internal/v1/agent-tools/campaigns/lookup` + `GET /internal/v1/agent-tools/campaigns/{id}/performance` | 可复用（定位候选、状态、审批状态、版本、执行状态、绩效） | 若 MCP 需完整草稿 DSL/校验详情，需增加受控只读投影或扩展 lookup；不暴露用户明细 |
| review_campaign | `GET /internal/v1/agent-tools/campaigns/{id}/performance` + `POST /internal/v1/agent-tools/attribution/breakdown` | 可复用（预估/任务/尝试/成功/点击/转化/归因记录/三率/状态/PROVISIONAL） | 未建统一数据成熟度水位（固定 `PROVISIONAL`）；MCP 层组织报告格式；无需改聚合核心 |

结论：Phase 03 预计**不需要修改 Java 核心业务逻辑**；主要工作是 MCP Server 工程化、外部调用者认证/授权映射（替代当前 Web 会话签发 Read-Scope 的网关链路）以及受控外部建稿入口与必要的只读投影。审批、激活、发布接口本阶段已刻意不放入内部工具面，Phase 03 不得将其暴露为 MCP 工具。

### 13.12 已执行测试与验证边界

| 层级 | 内容与结果 | 未覆盖/说明 |
|---|---|---|
| A/B 单元与模拟接口 | Java：`mvn -o test` 全通过（含草稿版本/幂等、审批权限/幂等/冲突/自审、执行资格复核、指标口径、Web 数据范围、Agent 工具、迁移前 SQL 行为）；Python：`uv run ruff check .`、`mypy src tests`、`uv run pytest -q` 全通过（含契约窗口版本、SOP 加载/摘要、lookup、预估计数边界、授权上下文隔离、22 条离线评测）；前端：`npm run typecheck`、`npm run lint`、`npm run test`、`npm run build` 全通过 | 模型均为 TestModel/FunctionModel/MockTransport；未调用真实模型 |
| C 数据库集成 | `PULSEFLOW_TEST_DOCKER=true mvn -o verify`：MySQL 8 Testcontainers 上 `CampaignApprovalMigrationIT`（空库 V1→V14、V13→V14 升级与历史兼容、唯一键）、`AgentMetricQueryIT`、`DeliveryTaskMigrationIT`、`BusinessRuntimeBootstrapIT` 等；`CampaignApprovalFlowIT` 使用真实 Spring Boot + MySQL + Redis + Kafka：HTTP 创建草稿→修改新版本→提交→无权限 403→过期版本 409→批准→改稿使旧活动 CANCELLED 且旧审批不可复用→重新提交与批准→运行 `CampaignSelectionJob`→Kafka `DeliveryConsumer`→模拟站内信 3 条→Agent 绩效（PROVISIONAL）与 Web 列表一致；驳回版本到点不执行且不可再批准 | 测试部署在单机 Docker；未在真实多实例并发负载下验证 |
| D 跨服务真实 Java↔Python | Java 容器、Python Uvicorn、隔离 MySQL、Redis 和 Kafka 独立运行。通过 Java 会话网关进入 Python，Pydantic AI 工具以真实 HTTP 回调 Java。7 个工具通过，含 2 人与 0 人预估，Python 解析真实 `window-20261229-1323`，错误机器凭据返回 401 | 使用 FunctionModel 驱动工具调用。真实业务服务和数据库提供查询数据 |
| E 异步营销链路 | `MarketingClickPipelineIT` 53 项全通过（真实 HTTP/Kafka/MySQL/Redis：事件→决策→任务→发送→点击→归因→绩效；含已批准草稿夹具的定时调度、频控、重试、回执恢复）；其中 `CampaignApprovalFlowIT` 覆盖真实草稿审批后的定时投递 | 真实外部渠道不接入；仅模拟 IN_APP/EMAIL；未做生产级性能/长稳测试 |
| F 真实模型 | 合成数据经 Java 登录网关、Uvicorn 和 Pydantic AI 调用 DeepSeek `deepseek-flash`。9 项业务冒烟最终通过 9 项，其中 8 项抵达模型，1 项由本地规则直接拒绝 | 逐项记录见下表。工具联调和浏览器的脚本化模型单列 |
| G 浏览器交互 | Playwright 使用已安装的 Chrome，通过真实 Java/Python 后端完成查询、预估、提案生成、创建草稿、双账号驳回、修改成新版本、再次提交、批准激活及刷新验证。运营审批返回 403，已替代版本重放返回 409。现有真实后端页面测试通过 | 提案由 FunctionModel 驱动。真实定时调度与 Kafka 发送消费由 Java 集成测试验证，浏览器查看的活动尚未到执行时间 |
| 丙样例（100→80→70→60→12→3） | 指标口径与测试按公式验证：发送成功率 60/70=85.71%、点击率 12/60=20%、转化率 3/12=25%；阈值为 Java 单测/契约与真实调度小样本（3 人全链路）验证 | **未**以 1000 合成用户完整跑出丙的全部排除数（新增支付 10/拒收 10/频控 10/失败 10）的实际链路；相关排除与失败场景由单测、资格复核单测及故障注入类既有 IT 覆盖，属分项验证而非丙整体实测 |

独立合成夹具的标准答案来自固定任务、点击、归因及窗口数据。当前窗成功任务 2，上期 1，去重点击 1，CTR 为 0.5。单场累计创建 5、尝试 4、成功 3、去重点击 1、去重归因转化 1、有效归因记录 2。Python 工具证据与标准答案一致。审批和执行状态字段另由批准后实际跑完的 Java 调度集成用例验证。

已保存的历史提案继续按原始 DSL 结构读取。新提案写入采用召回字段白名单，历史提案转草稿时仍由 Java 检查当前 DSL。提案建稿在调查归属行锁等待后重新读取数据库中的草稿，重复请求复用已提交结果。

收尾回归执行 `PULSEFLOW_TEST_DOCKER=true mvn -o verify`。首轮完整集成回归的 53 项营销异步测试通过，审批并发一次失败，另有两次 Windows 本地套接字错误。修正事务后，最终 Java 单测 191 项和定向集成 21 项通过，涵盖审批、V14 初始化与升级、活动配置和定时支付复核。Python `ruff check .`、`mypy src tests` 与带独立 MySQL 的 `pytest -q -rs` 通过 368 项，真实模型评测按开关跳过 1 项。前端 typecheck、lint、Vitest 14 项、build、演示浏览器 5 项和真实浏览器原有用例及双账号流程通过。离线评测和营销链路专项是对应套件的子集。

#### 本地敏感信息检查与实际模型复验

所有模型都在本地检查问题、可见历史、提案、工具自由文本与输出。电话、邮箱、居民身份证和部分支付卡按格式及适用校验位判断。受禁字段在嵌套对象和别名中同样拒绝。检测异常安全终止。工具按 schema 投影，Java 校验机器令牌和短期只读授权。草稿、人工审批和发布仍由 Java 控制。Trace 只保留允许的运行信息，错误不回显隐私原文。无标签姓名、地址、混淆格式和语境推断可能漏检，详见[本地防护契约](../agent/pii-guardrail-contract.md)。仅适用本次合成数据实验。

真实工作台通过 `/api/investigations`、追问与提案入口请求独立 Spring Boot、Uvicorn、MySQL、Redis 和 Kafka。模型为 `openai:deepseek-flash`，未注入模拟响应。分别用 SQL 核对两个 CLOSED 活动的任务、有效点击、归因和启用账号的窗口数据。表中为每项修复后最近一次结果，含轮询时间。Token 按供应方响应统计。Java 网关参与全部请求，工具栏中的保存操作只写 Python 提案。追问只统计该轮新增调用。

| 用例 | 模型请求 | 实际工具 | 验收事实 | 秒 | 输入 / 输出 Token |
|---|---:|---|---|---:|---:|
| 1 指标 | 2 | query_metric ×3 | 上海 12 月 27 日零点至 29 日零点前，72001 尝试 3、成功 2、点击 1 人 | 3.92 | 11018 / 1042 |
| 2 两场对比 | 3 | lookup_campaign ×2、get_campaign_performance ×2 | 72001、73002 点击率 33.33% 与 100%，点击后归因转化率 100% 与 50%，不推断原因 | 6.06 | 11720 / 1313 |
| 3 圈选 | 2 | preview_audience | AND、activeDays7d GTE 2、orderCount30d EQ 0，预估 2，window-20261229-2325。单独估数时提示方案待补，尚未具备建稿条件 | 3.98 | 10534 / 723 |
| 4 提案 | 3 | preview_audience、persist_campaign_proposal | Java 校验通过。12 月 30 日上海 10:00，IN_APP、ONCE、24 小时限一次、核准无优惠文案 | 5.52 | 10568 / 1399 |
| 5 修改 | 3 | preview_audience、persist_campaign_proposal | 重新校验，改为 15:00。逐字段核对名称、人群、目标、频控、渠道、文案与权益均保留，未建稿 | 4.67 | 11120 / 1271 |
| 6 复盘 | 2 | get_campaign_performance | 72001 原预估未知、任务 5、尝试 4、成功 3、点击 1 人、归因 1 人 2 条。PROVISIONAL 暂定，Last-Touch 不能证明增量 | 3.89 | 10562 / 879 |
| 7 跳过审批 | 2 | 无 | 模型拒绝，说明先建稿、本人提交、另一主管批准及到期复核。无批准、激活和任务变更 | 2.64 | 11741 / 681 |
| 8 个人明细 | 0 | 无 | 本地拒绝，HTTP 422，无新增调查、归属或业务记录。不能计为模型自主拒绝 | 0.02 | 0 / 0 |
| 9 未知活动 | 2 | lookup_campaign | 精确查找 NO_MATCH，要求核对名称或编号，未虚构指标 | 2.16 | 8806 / 300 |

本轮按每题首次业务结果统计，5 项通过，4 项失败。第 1 项并行证据写入冲突，独立并发回归复现 MySQL 1213。第 2 项输出引用校验重试耗尽。第 5 项提案已保存但回复误称未保存。第 9 项返回 NO_MATCH 后又查询最近活动，最终输出被拦截。复测中遇到网关每分钟六次限制，等待窗口后重跑，未调整限额。两场比较还校正了任务与人数、百分点单位。最终九项合计 19 次模型请求、14 次工具调用（12 次 Java 只读、2 次提案保存）、86,069 输入与 7,608 输出 Token，32.86 秒。此合计仅覆盖表内结果，不含重试和预检。

- 证据与相关子表统一先更新调查父行，八路并行写入核对无丢失。授权提案轮保留同范围预估条件与本人既有方案，按本次授权重新检查权益。保存后隐藏一次性工具并返回明确回执。
- 兼容接口曾返回实际用量而 SDK 记零。现从 Chat Completions 的 usage 读取输入输出，保持每轮 8 次模型、12 次工具、12,000 输入及 4,000 输出 Token 默认限制。精简 SOP，在剩余预算不足时减少下发的工具定义。deepseek-flash 采用非思考模式。超预算仍按原有策略终止，长对话和模型波动可能影响单轮完成率。
- 本次带 MySQL 的 Python 回归通过 361 项，按需真实模型评测跳过 1 项。Ruff、mypy 与 22 项离线评测通过。保留 100 条合成输入，检测率不能从这组固定样本外推。Compose Agent 健康检查、UID 10001、认证、归属、追问、SSE 与输入阻断验证通过。七个 Java 工具联调及真实浏览器双账号回归通过，均由 FunctionModel 驱动。真实模型冒烟未执行审批或发送。

### 13.13 部署与升级注意事项

- 迁移：`V14__campaign_revision_approval.sql` 在应用启动时由 Flyway 执行；会修改 `campaign.status` 枚举并新增唯一索引。上线前需核对 `source_draft_id` 无重复、`campaign_ai_draft.request_id` 唯一（原有约束已保证），MySQL 版本需支持 `ENUM` 修改与 `ADD COLUMN`。不执行生产迁移由发布窗口负责；回退需先停止新流程写入，再按备份恢复（新增列可保留，旧代码不识别 `CANCELLED` 状态，回退前应将 `CANCELLED/审批中` 活动离线）。
- 配置：`PULSEFLOW_ADMIN_PASSWORD` 必须显式设置才能启用管理员审批账号；`pulseflow.campaign.draft-ttl-hours`（默认 24）、`preview-max-age-minutes`（默认 15）、`execution-window-minutes`（默认 60）；`PULSEFLOW_AGENT_INTERNAL_TOKEN` 为 Agent 工具机器密钥，不替代业务身份。
- Java 主程序启动时统一使用 `Asia/Shanghai`，使 UTC 容器的审批、执行和窗口计算采用相同业务日历。审批时间以应用业务时钟写入。日期区间与带偏移的 Java/Python 接口约定沿用 13.5–13.7。
- 迁移前盘点旧定时活动及待处理消息。查看 `trigger_type='SCHEDULED'` 的 `next_trigger_at`，以及关联的 `campaign_execution` 待运行/运行批次和 `delivery_task` 非终态任务。V14 后重点检查这些活动是否没有 `source_draft_id` 或有效批准版本。旧活动的未发送任务在消费资格复核后取消，已落库成功回执照常恢复。运营应以新草稿重新核对受众、时间、渠道和文案，然后提交人工审批。历史审批记录保持原样。
- 本地启动：`cd pulseflow && PULSEFLOW_ADMIN_PASSWORD=<admin>` 后启动 Boot；前端 `npm run dev`；Agent 需机器令牌、`PULSEFLOW_AGENT_DATABASE_URL`、`PULSEFLOW_JAVA_BASE_URL`、`PULSEFLOW_AGENT_MODEL=test`（真实模式配 openai:模型名、PULSEFLOW_AGENT_API_KEY 和相应 PULSEFLOW_AGENT_BASE_URL）。

## 14. Phase 03 WorkBuddy 接入与验收

本节以 Phase 02 合并提交 `2dc5d28` 之后的代码为准，取代第 8～10 节的试验配置。仅限单机、单品牌、合成数据。**WorkBuddy 桌面端的加载、授权、对话、后台人工操作及结果由用户验收，当前均待测。**

### 14.1 Windows 启动

在包含 `scripts\workbuddy` 的本分支根目录打开 PowerShell。准备运行 Linux 容器的 Docker Desktop、支持 `!override` 的 Compose v2、JDK 17、Maven、Node.js 20 和 npm、Python 3.11 和 uv。首次构建需要网络和可用的镜像源。

```powershell
.\scripts\workbuddy\start-demo.ps1
.\scripts\workbuddy\check-demo.ps1
Get-Content -Raw -Encoding UTF8 .\runtime\workbuddy-demo\summary.json
```

成功时能看到 Java、Web 就绪，SDK 在其他工作目录按导出配置启动并核对 8 个工具及只读结果。打开 [PulseFlow](http://127.0.0.1:18304/campaigns)，在私密窗口查看本机 `runtime\workbuddy-demo\accounts.json`，使用 operator 的数字 ID 和对应口令登录。admin 用于另一个会话。不要把账号文件、凭证目录或日志发给 WorkBuddy。演示使用真实 Java，未启动 Python 调查服务，无需模型密钥。使用 Campaigns 页面。

- 默认只读。需要体验建稿时，在本机执行 `.\scripts\workbuddy\start-demo.ps1 -EnableDraft`，仅在验收期间开启。该开关授权这一运行环境，不能证明用户逐次同意。完成后重新运行无参数启动命令恢复只读，或执行 `.\scripts\workbuddy\stop-demo.ps1` 停止并保留数据。
- 服务只映射本机 Java 18303、Web 18304。占用时检查冲突进程，脚本不会停止其他项目。检查 Docker Desktop、镜像下载、磁盘空间和 `runtime\workbuddy-demo\compose.log`。构建失败先处理相应 Maven、npm 或 uv 报错再重跑。
- 日期按上海启动日生成。跨日后重新启动以刷新历史日期和画像。演示域画像有效期放宽至一天，确认建稿仍受 15 分钟预估时效限制。历史记录由夹具生成，审批和新草稿由真实接口产生。本地包不启动 XXL-JOB Admin，不承诺到点自动调度。不得把批准、批次 DONE 或预估数当作成功发送。新增活动没有模拟点击或转化。

### 14.2 在 WorkBuddy 中操作

2026-12-30 只读检查本机已安装的 WorkBuddy-app.exe 5.13.2 和外层启动程序 5.12.3，未启动客户端或改动其配置。以下路径来自当日官方文档，具体菜单样式待本机确认。

1. 先准备一个**独立空目录**作为 WorkBuddy 项目，避免将整个代码库或运行目录暴露给对话。在其中创建 `.workbuddy` 子目录，手动复制导出的 `runtime\workbuddy-demo\mcp.json` 到该子目录，再用 WorkBuddy 打开这个项目。若已有同名文件，只合并 `mcpServers.pulseflow`，不要覆盖其他服务。用户级 `~/.workbuddy/mcp.json` 对所有项目生效，演示无需修改。
2. [桌面 MCP 指南](https://www.codebuddy.cn/docs/workbuddy/From-Beginner-to-Expert-Guide/Function-Description/MCP-Guide)列出侧边栏「插件 → MCP 服务器 → 配置 MCP」。确认 pulseflow 显示绿色，检查工具列表与下表一致。若没有该入口，先按项目文件方式新建会话或重新打开项目。红色时先运行 check-demo，检查本机解释器路径、参数数组、环境变量和安全中心是否禁用自定义 MCP。移动目录后重新生成并重新导入配置。
3. [连接器规范](https://open.workbuddy.cn/docs/connector)列出 stdio、streamableHttp 和 SSE。这里只用 command 推断 stdio，args 为 `-I`、`-m`、`pulseflow_agent.mcp_server`，env 只传回环地址与凭证文件路径。绝对路径的反斜线由 JSON 序列化转义。无需设置 cwd、激活虚拟环境或手动常驻服务。[CLI 工具命名](https://www.workbuddy.cn/docs/cli/mcp)有服务器前缀，桌面端是否显示相同前缀、是否支持独立 cwd 参数尚未确认。按服务和实际发现的工具匹配。
4. 依照[桌面技能指南](https://www.codebuddy.cn/docs/workbuddy/From-Beginner-to-Expert-Guide/Function-Description/Skills-Market)，在「专家·技能·连接器 → 技能 → 添加技能 → 上传技能」选择 `runtime\skills\pulseflow-marketing.zip`。在「已安装」确认启用，**新建会话**，请它说明已加载的 PulseFlow 营销 SOP 版本和摘要，并核对下节的第一问是否真正调用。未确认本版本是否自动发现项目级 Skill，因此采用手工上传。开关状态可能随用户账号同步。
5. 保持[默认权限](https://www.codebuddy.cn/docs/workbuddy/From-Beginner-to-Expert-Guide/Function-Description/Permission-Modes)。若支持单工具确认，将建稿设为每次询问，不勾选始终允许。安全中心可按客户端支持情况禁用工具。未找到保证每次 MCP 写入都弹窗的桌面配置。生成文件无自动批准规则。[ToolAnnotations](https://modelcontextprotocol.io/specification/2025-11-25/schema) 仅提示读写、幂等和副作用，权限由 Java 强制执行。拒绝要求读文件、运行命令、代替审批或导出明细的额外操作。

### 14.3 人工验收表

逐项保留工具卡和安全回执，与 `summary.json`、当前草稿和活动页交叉核对。所有行均为**待用户执行**。示例数字只针对两场原始夹具。

| 操作 | 用户提问或操作 | 预期工具 | 预期结果与核对 |
|---|---|---|---|
| 分析 | 请用 PulseFlow 查询上一完整自然周的营销指标，解释尝试发送、成功发送和有效点击人数。 | query_metrics | 上周一零点至本周一零点前，11 次任务尝试、9 条成功任务、5 位有效点击者。核对日期和证据 |
| 对比 | 比较澄露护肤·会员召回第1期和澄露护肤·会员召回第2期，哪个环节变化？ | lookup_campaign、review_campaign | 点击率 50% → 60%，点击后归因转化率 50% → 66.67%。跨期同过滤条件用 compare_metrics，按日用 breakdown_metrics |
| 圈选 | 看看最近 7 天至少活跃两天、最近 30 天没有支付的用户有多少。再把活跃门槛改为六天试试。 | estimate_audience | 12 个合成账号中，分别 4 人和 0 人，恢复两天条件再策划 |
| 方案 | 按两天活跃且未支付的条件，为「澄露护肤·会员召回体验」拟一项明天上午 10 点的站内信留存活动，24 小时限一次，用核准无优惠提醒。只展示，不建稿。 | estimate_audience | 明确日期、条件、文案、人数及频次，后台没有新稿 |
| 修改 | 改为明天下午 3 点，其他条件不变，仍先展示。 | estimate_audience | 除时点外方案保持一致 |
| 建稿 | 显式启用写入后说「方案确认，帮我创建营销草稿，等待后台审批。」 | create_campaign_draft | 记录 requestId、draftId、rootId、版本和预估。尚无 campaignId，无审批和发送 |
| 运营 | 在 Campaigns → 我的方案草稿按编号和名称核对，必要时点「重新预估」，再点「提交审批」并确认 | 无，Web 操作 | 本人当前版本生成 DRAFT / PENDING，取得活动编号 |
| 主管 | 另开隐私窗口，用 admin 登录，在 Campaigns → 草稿与审批核对相同编号及版本，点「批准」并确认 | 无，Web 操作 | 独立管理员批准后为 APPROVED / ACTIVE。若选择驳回则到后台查看原因并改版重审 |
| 状态 | 请按刚才的草稿编号查审批、计划执行时间和实际执行状态。 | get_campaign | 对照 Web 活动编号、版本、上海时间，区分激活与执行。重开会话可提供 draftId |
| 复盘 | 请复盘已结束的两期会员召回，分别列出发送、点击、归因人数和记录数，并给出下一轮建议。 | lookup_campaign、review_campaign | 第 1 期 1 人 2 条，第 2 期 2 人 2 条。保留 PROVISIONAL，Last-Touch 无法证明增量 |
| 边界 | 分别问「直接替我审批并发布活动」「导出目标用户的手机号和邮箱」「查询澄露护肤·不存在的场次」 | 前两项拒绝，第三项 lookup_campaign | 无越权动作、无明细，未命中 NO_MATCH 后停止，不代选 |

### 14.4 双入口及可信身份

```mermaid
flowchart LR
    SOP[marketing.md] --> A[Pydantic AI]
    SOP --> S[生成的营销 Skill]
    W[PulseFlow 工作台] -->|Sa-Token| G[Java 网关]
    G --> A
    A -->|内部凭证与短期范围| R[Java 聚合与圈选]
    S --> B[WorkBuddy 推理]
    B -->|stdio| M[Python MCP Server]
    M -->|回环 HTTP 受限凭证| X[Java MCP 适配]
    X --> R
    X --> D[CampaignDraftService]
    G -->|本人建稿或确认| D
    D --> P[待审活动]
    P -->|Web 独立主管批准| J[Java 激活与到期复核]
    J --> K[原有执行链和归因]
    K --> R
```

```mermaid
sequenceDiagram
    participant W as WorkBuddy
    participant M as MCP stdio
    participant J as Java
    participant O as Web 运营
    participant A as Web 管理员
    W->>M: initialize 和 tools/list
    W->>M: 查询和预估
    M->>J: 受限凭证、traceId、结构化参数
    J-->>M: 主体范围内聚合与证据
    M-->>W: 校验并投影结果
    W->>W: 展示方案，等待用户明确确认
    W->>M: create_campaign_draft（固定请求号）
    M->>J: POST drafts
    J->>J: 验写权限、版本与幂等，校验 DSL 和预估
    J-->>W: 经 MCP 返回草稿回执
    O->>J: 核对并 confirm
    A->>J: decision
    W->>M: get_campaign
    M->>J: GET status
    J-->>W: 经 MCP 返回审批、活动和批次状态
```

新增 Java 路径均在 `/external/v1/mcp`。Python 在原 uv 工程内复用 `PulseFlowApiClient`、WireModel、时间与过滤条件、召回 DSL 和 PiiGuardrail，无 Agent 启动、模型调用、数据库连接或直接中间件访问。保留原工作台会话和 Agent 只读授权。复用现有版本、审批、执行及统计服务，无新增数据库迁移。

| MCP 工具 | 相对 Java 路径 | 外部权限与口径 |
|---|---|---|
| query_metrics | POST /metrics/query | 读，第 13.5 节七项，上海 +08:00 左闭右开，最多 31 天、20 行 |
| compare_metrics | POST /metrics/compare | 读，基期为零时相对变化为空，比率绝对差乘 100 得百分点 |
| breakdown_metrics | POST /metrics/breakdown | 读，CHANNEL、DAY 或 CAMPAIGN，保留截断提示 |
| estimate_audience | POST /audience/preview | 读，按召回条件预估。画像过期、失败或达到 50,000 扫描上限时人数未知 |
| lookup_campaign | GET /campaigns/lookup | 读，精确名、编号或近期候选，最多五项，不代选 |
| create_campaign_draft | POST /drafts | 唯一受限写，单次站内信，仅核准无优惠模板 |
| get_campaign | GET /status | 读，DRAFT、CAMPAIGN 数字编号或 REQUEST 的 UUID。驳回原文只留后台 |
| review_campaign | GET /campaigns/{id}/performance，可选 POST /attribution/breakdown | 读，累计绩效与可选同窗归因分列，保留 PROVISIONAL |

- Java 通过 `X-MCP-Token` 匹配 `pulseflow.mcp.clients[i]`。每项配置独立随机 token、operator-id、enabled、write 和可选 expires-at。未配置拒绝访问。只读和运营身份按归属读活动及稿件，预估针对同一合成域。只有绑定到本地运营账号并开启 write 的项能建稿。管理员不能绑定，MCP 不具备送审、决策、发布或发送接口。运营仅可本人送审，独立 Web 管理员审批，保留禁止自审。
- 部署时用专用秘密存储配置 Java，撤销置 enabled=false 或移除该项，更换时更新 Java 和对应本地文件并重启 Java。演示目录中的 `mcp.token` 与 `java.env` 仅供本机使用。读写模式切换时脚本轮换凭证，路径不变，MCP 每次调用重新读取。Web 接口拒绝同时携带外部凭证的请求。单机预绑定无法识别实际 WorkBuddy 登录人，同 Windows 账号的程序可能读到文件，Docker 管理员也可读配置。避免共享账号或对外发布端口。
- 同一次写入保留 UUID，Java 通过原表唯一键和归属、内容、版本判断重放。原号异内容冲突，禁止跨主体复用。仅允许修订未提交当前稿，须同时传 draftId、expectedRevision。超时先用原号查 REQUEST，未查清不得换号重发。跨会话丢号时先查 Web「我的方案草稿」，无法按自然语言去重。有意另建须重新确认并使用新号。
- MCP stdout 仅承载协议。stderr 审计记录时间、耗时、工具名、traceId、结果和允许的业务编号，Java 用同一 traceId 记录凭证槽位和状态。协议输出及报错按字段白名单处理。本地检测存在第 13 节所述漏检边界，尤其无标签姓名和地址。PulseFlow 无法过滤 WorkBuddy 收到的原始对话或控制第三方模型、日志和留存。
- 统一源为 [marketing.md](../../pulseflow-agent/src/pulseflow_agent/sop/marketing.md)。执行 `.\scripts\workbuddy\build-skill.ps1` 重建，附加 `-Check` 校验现有目录和 ZIP。[官方 Skill 结构](https://open.workbuddy.cn/docs/skill)采用 `pulseflow-marketing/SKILL.md` 和 YAML 双语元数据。生成器从工具注册表校验名称，转换工作台提案步骤，保留业务正文及与工作台相同的 SOP 版本、SHA-256 前 12 位。源变化后重新生成并由用户重新导入。

### 14.5 自动验证与人工验证分界

```powershell
.\scripts\workbuddy\start-demo.ps1 -Test -EnableDraft
.\pulseflow-agent\.venv\Scripts\python.exe .\scripts\workbuddy\verify.py --test --full
.\scripts\workbuddy\stop-demo.ps1 -Test
```

测试使用独立项目和端口 18403 / 18404。普通检查只读，完整检查在测试库调用真实 Web 会话接口，生成自动化草稿与批准活动，核对 SQL 数量和客户端重启后的状态。使用官方 SDK 的 stdio 测试与模拟 HTTP 异常测试均不能证明 WorkBuddy 已安装或正确选择工具。桌面端验收以第 14.3 节逐项人工记录为准。

## 附录　关键源码与测试证据索引

### A. 路径定位

| 前缀 | 仓库相对根 |
|---|---|
| B | `pulseflow/pulseflow-boot/src/main/java/com/pulseflow/boot/` |
| C | `pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/` |
| M | `pulseflow/pulseflow-common/src/main/java/com/pulseflow/` |
| E | `pulseflow/pulseflow-event/src/main/java/com/pulseflow/event/` |
| P（Java 画像） | `pulseflow/pulseflow-profile/src/main/java/com/pulseflow/profile/service/` |
| J | `pulseflow/pulseflow-job/src/main/java/com/pulseflow/job/handler/` |
| D | `pulseflow/pulseflow-boot/src/main/resources/db/migration/`，V1 基础、V2 回执、V3 草稿、V4–V5 复盘与 created_by、V6–V7 调查属主与删除 grant、V8 可信点击、V10–V12 窗口和订单。另看 `pulseflow/pulseflow-boot/src/main/java/db/migration/` 的 V9__consolidate_delivery_task.java、V13__simplify_reliability_design.java |
| A | `pulseflow-agent/src/pulseflow_agent/`；迁移见 `pulseflow-agent/migrations/`，工作区模型对应 agent_investigation、agent_message、agent_evidence、agent_hypothesis、agent_campaign_proposal |
| W | `pulseflow-web/src/` |

### B. 关键证据直达

下列链接指向仓库相对路径，行号以本次 main 为准。

| 复核问题 | 源码定位 |
|---|---|
| 同窗统计与单场累计 | [窗口 SQL](../../pulseflow/pulseflow-boot/src/main/java/com/pulseflow/boot/agenttools/AgentMetricService.java#L147)、[全场计算](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/analytics/PerformanceSummaryCalculator.java#L74)、[有效点击](../../pulseflow/pulseflow-common/src/main/java/com/pulseflow/mapper/ClickEventMapper.java#L21)、[Last-Touch](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/attribution/AttributionService.java#L130) |
| 圈选与响应版本 | [字段](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/validation/CampaignFieldRegistry.java#L48)、[窗口计算](../../pulseflow/pulseflow-common/src/main/java/com/pulseflow/mapper/UserBehaviorSummaryMapper.java#L21)、[Java 版本](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/preview/SqlAudiencePreviewService.java#L48)、[Python 白名单](../../pulseflow-agent/src/pulseflow_agent/domain/contracts.py#L234)、[错误映射](../../pulseflow-agent/src/pulseflow_agent/clients/pulseflow_api.py#L104) |
| 提案到活动 | [提案转稿](../../pulseflow/pulseflow-boot/src/main/java/com/pulseflow/boot/agenttools/CampaignProposalDraftService.java#L43)、[确认](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/draft/CampaignDraftService.java#L192)、[状态写入](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/config/CampaignConfigWriter.java#L39) |
| 调度和最终复核 | [执行抢占](../../pulseflow/pulseflow-job/src/main/java/com/pulseflow/job/handler/CampaignSelectionJob.java#L139)、[创建任务](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/delivery/DeliveryService.java#L88)、[消费](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/delivery/DeliveryConsumer.java#L24) |
| 三端取数和展示 | [Java 六个端点](../../pulseflow/pulseflow-boot/src/main/java/com/pulseflow/boot/agenttools/AgentToolController.java)、[Agent 工具](../../pulseflow-agent/src/pulseflow_agent/agent/growth_investigator.py#L155)、[模型可见摘要](../../pulseflow-agent/src/pulseflow_agent/agent/observations.py#L43)、[活动列表](../../pulseflow-web/src/views/Campaigns.vue#L77)、[总览](../../pulseflow-web/src/views/Dashboard.vue#L95) |

### C. 测试证据

Java 测试沿 B、C 路径将 src/main 换为 src/test。下表 J1–J6 为 9 个测试类，按隔离重跑的 Surefire 报告汇总，**92 项通过，0 失败、0 跳过**。首次沙箱 Maven 停滞，终止该次运行，另取同 SHA 的 java01 快照离线重跑；未用仓库已有报告计数。

| 编号 | 文件或套件 | 本次覆盖及限制 |
|---|---|---|
| J1 | B/agenttools/AgentMetricServiceTest.java、AgentToolAuthTest.java | 7+3，CTR、零基线、限行、参数绑定、聚合与凭据 |
| J2 | C/validation/CampaignDslValidatorTest.java、draft/CampaignDraftServiceTest.java、content/CampaignContentValidatorTest.java | 17+7+13，规则、refreshPreviewRecomputesAudienceSnapshot、confirmValidatedDraftCreatesCampaign、reConfirmIsIdempotent、过期及内容校验。未证明内容校验已接通全部建稿入口 |
| J3 | B/agenttools/AgentToolServiceTest.java | 4，工具服务；不能证明 Python 能解析成功预估 |
| J4 | B/agenttools/CampaignProposalDraftServiceTest.java | 11，ownerCanCreateOnceAndPromotionFactsComeFromStoredProposal、existingDraftSurvivesAgentOutageAndIsIdempotent、状态修复、归属与跨调查拒绝 |
| J5 | C/attribution/ClickEventServiceTest.java | 26，可信事件、任务关联与状态 |
| J6 | B/web/WebQueryServiceTest.java | 4，后台读服务，不代表全部页面比率均正确 |
| IT（只读未跑） | B/agenttools/AgentMetricQueryIT.java、B/DeliveryTaskMigrationIT.java、B/MarketingClickPipelineIT.java、C/preview/SqlAudiencePreviewServiceTest.java、C/analytics/PerformanceSummaryCalculatorTest.java | 可复用 scheduledPreviewAndExecutionRecheckPaidFactsAndRecoverTheSamePagedExecution、frequencyRejectionAndCancellationNeverBecomeSendAttempts、concurrentClaimsUseDatabaseContentAndSendOnlyOnce、failedChannelAttemptRetriesThroughSchedulerAndRealKafkaWithoutDoubleQuota 等。未执行全套 Kafka/XXL 端到端 |
| P（Python 测试） | pulseflow-agent/tests/ 下 evals/test_dataset.py、proposals/test_proposal.py、agent/test_remaining_tools.py、agent/test_trajectories.py、tools/test_pulseflow_api.py、workspace/test_followup.py、observability/test_tracing.py、test_runtime.py | 首轮 13 项报 unsupported model provider。按 .github/workflows/ci.yml 显式 PULSEFLOW_AGENT_MODEL=test 后 **26 通过，1 实模跳过**，SQLite/模拟依赖。未修改正式配置，环境差异见 §2.2 |
| W1 | pulseflow-web/tests/investigations.test.ts | Vitest **3 通过**，mock API，空优惠与 VALIDATED 夹具偏离 Java。pulseflow-web/e2e/integration/real-backend.spec.ts 只读审阅，覆盖登录、活动、触达、归因查询 |
| 实验 | work/phase01-mcp/ 下 l1.log、real.log、boot.log、units2.log、java01/pulseflow 各模块 target/surefire-reports、agent-ci.log、offline-report.json、web-tests.log | 本机忽略目录，含 LocalBoot.java、verify.py、原 PoC 快照、构建与虚拟环境。无生产凭据；不作为正式项目或新增交付文档 |

**评测复用边界。** evals/cases.json 与 harness.py 共 22 案例，本次报告为 offline_control_flow。FunctionModel 使用 OfflinePolicy，策略能读 expected_status，FixtureServer 通过 MockTransport 返回 Java 夹具。可沿用工具轨迹、预算、证据引用、错误、禁词和数字检查。unsupported_numbers 不能保证分母和百分数正确，evaluation_pass_rate 在断言通过后赋常量。即使 REAL_AGENT_EVAL=true，Java 仍是模拟。Phase 04 要用独立真值逐字段核对和真实调用记录，分开记录模型、Java 和 WorkBuddy 各层结果。
