# PulseFlow

PulseFlow 把事件采集、用户画像、召回策略、人工审批、触达与支付归因连接到同一套 Java 营销系统。运营可以在自有 AI 工作台或 WorkBuddy 里查找表现差异、预估人群、拟定站内信计划，再回到后台核对和送审。结果可按活动追踪，汇总差异不证明营销增量。

[企业案例与业务需求](docs/ai-delivery/01-enterprise-case-and-requirements.md) · [架构、部署与授权](docs/ai-delivery/02-ai-solution-and-integration.md) · [正式验收报告](docs/ai-delivery/03-acceptance-report.md)

## 业务链路

```text
Event API → Kafka → MySQL 原始行为及小时指标 → EVENT 决策与 DELAYED 调度
历史日指标 + 今日小时指标 + 支付事实 → MySQL 窗口指标 → Redis 批量缓存
窗口指标 → SCHEDULED 圈选 → 支付事实复核
三种触发 → 触达任务 → 频控与发送 → 点击、归因及活动绩效
```

`pulseflow-campaign` 还提供 Campaign DSL 校验、字段白名单、规则转换、人群预估、草稿保存/编辑/确认、内容事实校验和绩效计算。草稿确认后创建状态为 `DRAFT` 的 Campaign，后续执行仍由原有规则与触达链路负责。

指标口径、V12 迁移和 XXL-JOB Admin 配置见 [主业务架构与部署](docs/marketing-core-convergence.md)。

## 营销决策配置缓存

EVENT 通过 MyBatis `LEFT JOIN` 加载活动及启用规则，DELAYED 单独读取活动基础配置。各实例用 Caffeine 做 Cache Aside 和同 Key 加载合并，默认容量 100、TTL 5 秒。活动或规则提交后通过 Spring `AFTER_COMMIT` 清理本地缓存，再经 Redis Pub/Sub 通知其他实例，TTL 为失效兜底。决策事务开始前读取配置，提交并归还数据库连接后再投递 Kafka。 [部署与一致性边界](docs/marketing-core-convergence.md#营销配置缓存)

Phase 02.4 的 100 线程短压中，每组 3 轮，每轮 1,600 个事件。下表为中位数，收益包含 JOIN、缓存与事务边界调整。Kafka 消费 TPS 按监听器实际完成业务处理计量。Java 专项的理想热态吞吐衡量配置读取。 [五组实测与限制](docs/validation/campaign-config-cache-benchmark-phase-02.md) · [最终选型、回归与复测](docs/validation/campaign-config-cache-final-phase-02.md)

| 指标 | ORIGINAL | CAFFEINE | 综合收益 |
| --- | ---: | ---: | ---: |
| 营销决策 P95 | 17.45 ms | 8.18 ms | 降低 53.1% |
| Kafka 消费 TPS | 203.43 | 294.15 | 提升 44.6% |
| 完整业务排空 | 6.633 s | 4.576 s | 缩短 31.0% |
| 每轮营销配置 SQL | 17,872 | 12 | 减少 99.93% |

## Agent 接入边界

Python + Pydantic AI Agent Service 已在 Java 服务外建立基础，并通过 [内部业务 Tool API](docs/agent/agent-tool-contract.md) 自主调查、记录 Evidence、Hypothesis、Diagnosis 并持久化 CampaignProposal。[类型化 Campaign Proposal 与人工确认](docs/agent/campaign-proposal-approval.md)由 Java 的登录归属、DSL 校验和草稿服务控制。Agent owns reasoning. Java owns deterministic business writes.

**自有 Pydantic AI 工作台** 支持营销查询、人群预估、结构化提案与复盘，并保存调查证据。运营从提案创建草稿并确认提交，另一位主管批准当前版本后才激活。Java 在调度与发送前复核授权和资格。**WorkBuddy** 通过本机 stdio MCP Server 访问同一套 Java 业务事实与草稿接口，Skill 指导运营交互和指标解释。两个入口共用营销 SOP，管理员在 Java 后台动态管理 WorkBuddy 的 Scope。

演示与评测仅使用合成数据。真实与离线模型共用本地敏感信息规则、嵌套字段禁用清单和工具返回白名单。Java 用机器令牌与短期授权范围限制聚合读取。检测异常会阻断请求，日志与 Trace 排除原文和凭据。自由文本姓名、地址和上下文身份存在漏检风险。详见 [验收证据与限制](docs/ai-delivery/03-acceptance-report.md)。

 评测边界见 [Agent Evaluation](docs/agent/agent-evaluation.md)，运行方法见 [Agent README](pulseflow-agent/README.md)。Java 不包含 LLM Provider、Prompt Runtime、模型输出解析器或 AI Review。PII 要求见 [PII Guardrail Contract](docs/agent/pii-guardrail-contract.md)。

```text
Python Growth Investigation Agent
          │ 已鉴权的只读 HTTP Tool Calls
          ▼
PulseFlow Java Internal Agent Tool API
  ├─ 指标查询 / 对比 / 拆解
  ├─ Campaign Performance Summary
  ├─ Attribution Breakdown
  └─ Campaign DSL Validation / Audience Preview

Agent → 持久化 CampaignProposal → 停止
Java 登录用户 → 生成 Draft → 人工确认草稿 → Campaign / CampaignRule（DRAFT）
```

## WorkBuddy 营销助手

在本分支根目录用 Windows PowerShell 启动。准备 Docker Desktop、Compose v2、JDK 17、Maven、Node.js 20、npm、Python 3.11 和 uv。只使用隔离合成数据，无需启动模型服务。

```powershell
.\scripts\workbuddy\start-demo.ps1
.\scripts\workbuddy\check-demo.ps1
```

1. 打开 [Web 工作台](http://127.0.0.1:18304/campaigns)，在本机查看 `runtime\workbuddy-demo\accounts.json` 获取 operator 和 admin 账号。首次接入时将 `runtime\workbuddy-demo\mcp.json` 中的 pulseflow 节点合并到 WorkBuddy 用户级 MCP 配置。上传并启用 `runtime\skills\pulseflow-marketing.zip`（1.1.1），新建会话核对八个工具。已有配置路径可继续使用，代码升级后重新连接该 MCP 服务以加载新工具说明。测试数据见同一演示目录的 `summary.json`。
2. 问「请对比澄露护肤·会员召回第1期和第2期的尝试、成功、点击与归因，区分事实与假设」，再预估近七天至少活跃两天、近三十天无支付的账号。MCP 复用 Java 规则和同源 SOP，默认演示客户端仅可读取。
3. 管理员打开 [系统管理](http://127.0.0.1:18304/system) → MCP 客户端 → WorkBuddy → 修改授权，按需勾选「创建与修改草稿」。下一请求生效。先让 WorkBuddy 展示方案，明确确认后建稿。在同一页面取消勾选即可撤销，无需重启或重新导入。凭证轮换后用 `.\scripts\workbuddy\update-token.ps1` 隐藏输入新值。
4. 在 [营销活动](http://127.0.0.1:18304/campaigns) 由运营在「我的方案草稿」确认送审，另一位管理员在「草稿与审批」批准。回到 WorkBuddy 查询审批、激活、实际执行及 Java 截止时间，复盘使用已有合成历史。MCP 无权送审、激活、直接发送或导出个人明细。演示不启动 XXL-JOB Admin，实际调度和模拟触达由隔离自动化验证。
5. 执行 `.\scripts\workbuddy\stop-demo.ps1` 停止，保留数据与权限。跨上海自然日重新启动刷新合成画像。脚本不会安装 Skill、修改用户级 MCP 配置或恢复已撤销的权限。

## 模块

| 模块 | 职责 |
|---|---|
| `pulseflow-common` | 公共实体、Mapper、DTO 与工具 |
| `pulseflow-event` | 行为接入、Kafka 消费、幂等持久化 |
| `pulseflow-profile` | 窗口指标缓存与回源、用户标签和触达偏好 |
| `pulseflow-campaign` | Campaign 规划、校验、决策、频控、触达、归因、分析 |
| `pulseflow-job` | 日桶与窗口指标、Campaign 圈选、绩效汇总和恢复任务 |
| `pulseflow-simulator` | 演示数据模拟 |
| `pulseflow-boot` | Spring Boot 启动、Web 查询、鉴权与 Flyway |

## 本地验证

需要 JDK 17、Maven、Node.js。运行中的业务链路需要 MySQL 8、Kafka、Redis，XXL-JOB Admin 独立部署在 8081；应用默认监听 8080。

```powershell
cd pulseflow
mvn clean test
mvn clean verify
```

```powershell
cd pulseflow-web
npm ci
npm run typecheck
npm run test
npm run build
npm run test:e2e:demo
```

`mvn clean verify` 中的 Docker 集成测试在 `PULSEFLOW_TEST_DOCKER=true` 时运行，CI 强制设置该变量。Flyway 历史 V1–V12 保持原样，V6 新增调查归属与 Draft 授权表，V13 收敛点击与归因可靠性并保留精简后的营销决策补偿表；历史 `campaign_ai_draft` 表仍承载 Campaign 草稿，`campaign_performance_summary` 仍承载绩效，旧生成/复盘表只作为历史 schema 保留。

营销 CLICK 的可信上报、事务、Last-Touch 与 V8/V13 迁移见 [营销点击链路说明](docs/marketing-click-pipeline.md)。公开 `/api/events` 保持兼容；营销事实提升要求受信服务端持有 `PULSEFLOW_EVENTS_TRUSTED_SOURCE_TOKEN`，普通客户端不能单凭 userId/taskId 生成可信营销点击。点击有效性不依赖发送状态，归因调度与失败重试完全由 MySQL 承担。事件入库失败仍交给 Kafka 重投；营销决策失败写入 MySQL 补偿表并由 `compensationJob` 重放，避免持续失败阻塞 Kafka 分区。

前端控制台位于 [`pulseflow-web`](pulseflow-web/README.md)。运行设计见 [pulseflow-design.md](pulseflow-design.md)，指标口径见 [Campaign Metrics Glossary](docs/campaign-metrics-glossary.md)，本次迁移见 [Preparation Report](docs/agent/pydantic-ai-preparation-report.md)。

## 调查前端与运行加固

Phase 7 adds the authenticated **Investigations** workspace, safe business SSE, cancellation/recovery,
draft review with human confirmation, bounded runtime controls and an opt-in development Compose
stack. See [the operations guide](docs/agent/production-investigation.md) for startup, limits,
single-process deployment requirements and offline CI coverage.

主业务资源、迁移和恢复边界见 [主业务改造报告](docs/marketing-core-convergence.md)。
