# PulseFlow AI｜企业营销双入口解决方案与接入

面向澄露护肤合成演示域的会员运营和审批主管。业务目标是用同一套口径解释两期表现，预估召回范围，保存可复核的定时站内信草稿，再由后台人员决定是否执行。参见 [业务需求](01-enterprise-case-and-requirements.md) 和 [验收报告](03-acceptance-report.md)。

## 1. 系统与信任边界

```mermaid
flowchart LR
    SOP[marketing.md] --> A[Pydantic AI]
    SOP --> S[生成的 WorkBuddy Skill]
    U[会员运营] --> W[PulseFlow 工作台]
    U --> B[WorkBuddy]
    W -->|登录会话| G[Java 网关]
    G --> A
    A -->|机器凭证与短期范围| T[Agent 内部只读接口]
    T --> R[Java 指标与圈选服务]
    B --> S -->|stdio| M[Python MCP Server]
    M -->|本机受限 HTTP| X[Java MCP 外部接口]
    X -->|逐请求鉴权| C[(MySQL mcp_client)]
    X --> R
    X -->|仅草稿| D[CampaignDraftService]
    G -->|本人建稿与确认| D
    D --> P[待审活动]
    H[独立管理员] -->|Web 业务审批| P
    H -->|Web 管理客户端| C
    P -->|批准激活| J[到期调度与资格复核]
    J --> K[任务与 Kafka 消费]
    K --> F[Redis 频控与模拟站内信]
    F --> L[点击和支付归因]
    L --> R
```

| 入口 | 谁推理、保存什么 | 谁决定能否操作 |
|---|---|---|
| 自有工作台 | Python Pydantic AI 生成调查、证据、诊断和提案，独立 Agent schema 保存。运营点击建稿时 Java 读取已存提案 | Java Sa-Token 网关核对归属。内部 `/internal/v1/agent-tools` 同时验证机器令牌和网关签发的 Redis 只读范围（3 分钟）。模型无写接口 |
| WorkBuddy | 客户端根据 Skill 选工具。官方 MCP SDK 适配 stdio，复用 Python 的 PulseFlowApiClient、WireModel、召回 DSL 和本地 PII 检查。无额外调查或提案 | Java 根据外部凭证查数据库，绑定 CampaignAccess 主体后调用原业务服务。MCP 进程不启动 Agent、模型、SQL 或中间件客户端 |
| 后台管理 | Vue 系统管理页维护客户端。营销活动页负责当前版本确认和审批 | 仅明确的管理员 Web 会话可管理客户端，Web API 拒绝混入外部凭证。授予建稿权不等于批准任何一场活动 |

```mermaid
sequenceDiagram
    participant W as WorkBuddy
    participant M as MCP stdio
    participant J as Java
    participant D as MySQL
    actor A as Web 管理员
    actor O as Web 运营
    W->>M: initialize 与 tools/list
    W->>M: 圈选预估
    M->>J: 外部凭证、traceId、受限参数
    J->>D: 查摘要、主体、状态、有效期和 scope
    J-->>W: 经 MCP 返回聚合人数与时点
    W->>W: 展示方案并等待明确确认
    W->>M: 建稿（固定 requestId）
    M->>J: POST drafts
    J-->>M: 无写权限返回 403
    A->>J: 系统管理授予 draft:write
    J->>D: 按版本更新客户端并提交
    W->>M: 用户确认后按原意图重试
    M->>J: 同一请求号和参数
    J->>D: 重新鉴权、重验 DSL 与预估、幂等写稿
    J-->>W: 经 MCP 返回草稿编号、版本与预估
    O->>J: 本人确认送审
    A->>J: 审批当前版本
    W->>M: get_campaign
    M->>J: GET status
    J-->>W: 返回关联状态与执行事实
```

## 2. 一键启动与接入

在本分支根目录打开 Windows PowerShell。准备 Docker Desktop（Linux 容器，Compose 2.24.4 或更高）、JDK 17、Maven、Node.js 20、npm、Python 3.11、uv。首次构建要求镜像源和依赖仓库可用。全程仅使用合成数据。

```powershell
.\scripts\workbuddy\start-demo.ps1
.\scripts\workbuddy\check-demo.ps1
Get-Content -Raw -Encoding UTF8 .\runtime\workbuddy-demo\summary.json
```

- [Web 工作台](http://127.0.0.1:18304/campaigns) 和 Java 18303 仅绑定回环。测试项目加 `-Test`，使用 18404 / 18403 和独立卷。此包不启动 Agent 或 XXL-JOB Admin。已激活的活动不会由此包自动调度。
- 仅在本机私下查看 `runtime\workbuddy-demo\accounts.json`。运营填 operator.id 和 operator.password；审批管理员填 admin.id 和 admin.password。建议分开浏览器会话，登录页不预填口令。不要把文件或口令发给助手。
- 生成的 `runtime\workbuddy-demo\mcp.json` 只含绝对路径、参数和环境变量。命令为虚拟环境 Python，参数为 `-I -m pulseflow_agent.mcp_server`，`PULSEFLOW_MCP_URL` 指向回环 Java，`PULSEFLOW_MCP_TOKEN_FILE` 指向受限的本地 `mcp.token`。无需手工常驻、激活虚拟环境、工作目录参数或模型密钥。
- **WorkBuddy 5.13.2 在本机以用户级配置验收成功。** 在 [MCP 配置入口](https://www.codebuddy.cn/docs/workbuddy/From-Beginner-to-Expert-Guide/Function-Description/MCP-Guide) 将导出的 `mcpServers.pulseflow` 合并到用户级 `~/.workbuddy/mcp.json`，保留其他服务。检查服务绿色、8/8 启用，新会话用 ToolSearch 核对。用户级配置跨项目，保持默认权限并限制不相关工作区的工具。官方还介绍项目级 `.workbuddy/mcp.json`，本次会话未识别，不能据此推广到其他版本。仅需使用一种加载方式。
- [技能页](https://www.codebuddy.cn/docs/workbuddy/From-Beginner-to-Expert-Guide/Function-Description/Skills-Market) → 添加技能 → 上传技能，选择 `runtime\skills\pulseflow-marketing.zip`，核对版本 1.1.1 并启用，新建会话。若同名版本不能更新，仅在自行备份后替换旧包。保持[默认权限](https://www.codebuddy.cn/docs/workbuddy/From-Beginner-to-Expert-Guide/Function-Description/Permission-Modes)，支持逐次询问时开启建稿确认。工具 annotations 仅作提示，无法证明每次写入都已取得人工同意。
- 用户级配置路径未变时升级后无需重导。若 WorkBuddy 持有旧 stdio 子进程，升级代码后重连该服务一次。日常授权变更不需要重连。移动仓库或更换解释器后再导出并合并新路径。脚本从不写 WorkBuddy 配置目录。
- 停止用 `.\scripts\workbuddy\stop-demo.ps1`。保留卷、账号和客户端授权。跨上海自然日重跑启动脚本，按上一个完整自然周刷新保留的两期合成历史和合成画像，不修改用户创建的稿件、审批或执行时点。预估用当日合成窗口，包内画像最大年龄放宽到一天，确认时仍须在 15 分钟内重新预估有效人数。到期的未提交稿可能需要重新策划。
- 启动失败查 `runtime\workbuddy-demo\compose.log`、端口和 Docker Desktop。健康检查包含三个读取权限下的实际工具调用。若主动撤掉读取权限、禁用或轮换后未更新文件，检查会告警。此时先核对管理员设置，不自动恢复权限。

## 3. 数据库授权与生命周期

[Flyway V15](../../pulseflow/pulseflow-boot/src/main/resources/db/migration/V15__mcp_client.sql) 新增一张 `mcp_client`，历史迁移不变。唯一名称和数字 id 识别客户端，operator_id 绑定运营人员，token_hash 唯一，credential_version 标记轮换代次，scopes 保存经过白名单检查的权限，enabled 与 expires_at 控制有效性，created_by / updated_by 和时间记录最近管理信息，version 防止旧页面覆盖新授权。

1. **首次部署**。生产迁移不初始化客户端。演示脚本只在空授权表内初始化只读 WorkBuddy，使用受保护文件中的原 256 位随机凭证或首次生成的凭证，仅导入 SHA-256 摘要。旧环境的写开关不会迁移。非空表不会重授、补写、轮换或重置。原 Web 账号文件保持不变。
2. **创建**。管理员打开 [系统管理](http://127.0.0.1:18304/system) → MCP 客户端 → 创建客户端。填写名称、运营账号、所需权限和上海到期时间。新建默认不勾选权限，时间留空为长期有效。Java SecureRandom 生成 32 字节随机数，返回 64 位十六进制文本，仅创建或轮换成功时显示一次。数据库只存该文本的 SHA-256 摘要。列表使用客户端 ID 和凭证版本识别，不展示凭证或摘要。
3. **动态授权**。在 WorkBuddy 行点「修改授权」，保留读取权限，勾选「创建与修改草稿」并保存。下一请求读取数据库。撤销同理，禁用会拒绝全部请求。已完成的草稿或已批准活动不会被追溯撤销，已进入处理的请求不保证中止。
4. **轮换**。确认后旧凭证立即失效。安全保存一次性回执，执行 `.\scripts\workbuddy\update-token.ps1`，按隐藏输入提示粘贴，不要把凭证写到命令行。更新后清理剪贴板。文件路径不变，MCP 下次调用重读。文件遗失只可再轮换。脚本针对本机演示文件，其他工作站应由管理员安全分发到各自受限文件，不能共享。
5. **授权来源**。每次请求用 `X-MCP-Token` 摘要匹配唯一记录，校验启用、到期、绑定账号可用性及方法所需权限。存储错误、未知权限、缺失记录或未绑定接口拒绝访问。外部不能声明 operatorId。当前 LocalAuthProperties 仅配置一位可登录运营人员和独立管理员，不把历史 ID 的默认角色当成有效账号。多个客户端可绑定同一运营人员并共享其可见对象。更换主体须禁用旧客户端、另建并分发新凭证。多人部署需先接入能核验各账号状态的企业目录，再按人和设备分发独立客户端。预绑定不能识别 WorkBuddy 登录人。
6. **管理 API**。管理员通过 Web 会话 token 请求 `/api/system/mcp-clients` 的 GET 和 POST、`PUT /{id}` 和 `POST /{id}/rotate`。修改和轮换必须传当前 version。旧版本冲突后刷新。权限范围不含送审、审批、发布、发送、任意 SQL、明细或授权管理。保护凭证文件、Docker 管理权限和备份；同 Windows 身份拥有的其他进程可能读取文件。真实部署须隔离服务和内网接口并保护传输，禁止公网暴露本地演示。

## 4. 工具与证据

Java 外部前缀为 `/external/v1/mcp`，与内部只读 API 分开。权限之间没有隐含继承。仅建稿也会由服务内部校验并预估，但没有直接预估或状态查询权。建议交互式客户端先开三个只读权限，再按需增加写入。

| 工具 | 最小权限 | Java 路径和用途 |
|---|---|---|
| query_metrics | metrics:read | POST /metrics/query，七项同窗聚合 |
| compare_metrics | metrics:read | POST /metrics/compare，同过滤两窗，禁按 DAY 对齐 |
| breakdown_metrics | metrics:read | POST /metrics/breakdown，按 CHANNEL、CAMPAIGN 或 DAY 拆解 |
| estimate_audience | audience:estimate | POST /audience/preview，只给校验结果与预估 |
| lookup_campaign | campaign:read | GET /campaigns/lookup，按编号、精确名称或最近场次，最多五个候选。重名需选择，NO_MATCH 停止 |
| get_campaign | campaign:read | GET /status，按 DRAFT、CAMPAIGN 或 REQUEST 查看当前关联版本、审批、计划、权威截止时间和批次 |
| review_campaign | campaign:read | GET /campaigns/{id}/performance 单场累计，可选 POST /attribution/breakdown 按同一活动和模型读取指定窗归因 |
| create_campaign_draft | draft:write | POST /drafts，仅未送审的合规新稿或修订稿 |

**查询口径**。上海带偏移的左闭右开区间，最多 31 天、每次最多 20 行。仅支持活动、渠道过滤。以首次尝试时间落窗的任务数为 SENT，重试不重复计；其中已为 SENT 状态且 sent_at 有值的成功任务为 DELIVERED。有效点击按点击时刻、有效归因按记账时刻分别按账号去重（CLICKS、CONVERSIONS），ATTRIBUTED_CONVERSIONS 计记录。绩效 taskCount 包括尚未尝试的任务。成功率、CTR 和 CONVERSION_RATE 依次为成功/尝试、点击人数/成功任务、转化人数/点击人数。零分母的 0 不解读，失败或缺值标未知，空行及截断单独提示。比例差乘 100 得百分点；相对变化用百分比，基期为零不计算。

单场绩效读取当前全部有效事实，不随可选归因窗口裁剪。表格和正文均区分尝试任务、成功任务、去重账号和归因记录。六个任务全部尝试时，仍以实际成功任务计发送成功。汇总无法确认受众交集，各日或各组去重人数不可相加，也不能以任务数减人数推算流失。点击和归因事实通过可信事件、用户及任务关系核对。支付按有效时刻回看 24 小时取最近有效点击，记账可能延迟。PROVISIONAL 表示数据尚未成熟。小样本、观察期不同、各环节数值同时变化均不足以证明个体路径、营销增量或原因。

| 引用 | 来源与留存 | 可以核实的内容 |
|---|---|---|
| queryId | Java AgentMetricService / AgentToolService 在生成 metadata 时给每次聚合、定位或预估分配 UUID。没有独立查询快照表 | 对照工具回执和日志。同次复盘的绩效和可选归因有不同查询号。状态与写入不产生这类查询号 |
| traceId | Python MCP 每次工具调用生成，传 X-MCP-Trace-Id。Java 在缺失或不合法时另发 | 关联 stdio stderr 和 Java 日志。同一次工具可对应多个 HTTP 请求，失败也能排查。不能凭此证明调用人身份 |
| requestId | 建稿方为一次明确意图保留的 UUID，Java 按客户端 ID 和请求号组成持久唯一键 | 超时先查询 REQUEST。与活动号、草稿号、链路号无关 |
| dataVersion | Java 返回的业务版本标签。人群 window-yyyyMMdd-HHmm 是预估分钟 | 仅表示计算时点，不保证能够还原历史名单 |
| evidence_id | 自有工作台在调查中生成，agent_evidence 单独存储 java_query_id 和安全观察 | 关联调查和诊断。WorkBuddy 不创建该表记录 |
| draftId / rootId / revision | 每版独立稿件、同一方案根、递增业务版本 | 识别替代关系。campaignId 只在本人提交后生成，executionId 只在有执行实例时生成 |

普通回答列来源、名称、业务编号、查询时间和窗口，排障时按需展示实际可见的技术编号。日志含操作时间、客户端安全标识、内部操作者编号、操作、授权结果、HTTP 状态、耗时及可用的查询号和业务编号。管理操作以管理员、版本和变更后的授权状态关联。原始对话、整包请求、凭证及其摘要不得进入日志。没有独立审计平台，日志会随保留期或容器重建丢失，不支持完整回放。严格限制日志读取及留存。

## 5. 从方案到执行

- [统一 SOP](../../pulseflow-agent/src/pulseflow_agent/sop/marketing.md) 由工作台加载，版本 2027-01-01.1。执行 `.\scripts\workbuddy\build-skill.ps1` 后，从同源生成 Skill 1.1.1 的 SKILL.md 和 ZIP。加 `-Check` 验证内容、工具名、版本及摘要，改源后重建并重新导入。修改先展示差异，重新取得用户确认。
- Java 预估只扫描启用账号。近七个自然日（含当天）浏览或加购活跃至少两天且近三十个自然日无成功支付，零元支付也排除。条件只能收窄。零人停止，画像过期、失败或扫描达到 50,000 时人数未知。预估未扣除全部拒收及频控，不代表最终送达。
- 只允许 SCHEDULED、ONCE、IN_APP、未来上海时间及核准的无优惠提醒。单次写入携带 requestId 和受限 DSL，修改另传当前 draftId 与 expectedRevision。Java 使用原 CampaignDraftService、归属校验、事务锁和唯一约束。重放原内容返回既有结果，异内容冲突。不同客户端的新请求号空间独立，轮换同一客户端凭证不改变命名空间。旧版仅含 UUID 的键由原运营主体恢复。超时先查原号，丢号先核对 Web 草稿，不能自动换号重试。
- [营销活动](http://127.0.0.1:18304/campaigns) → 我的方案草稿 → 必要时重新预估 → 提交审批。主管在草稿与审批中批准或驳回，禁止自审。批准绑定不可变版本并激活。MCP 不能改送审稿；Web 在无执行和任务时改版会取消旧活动，新稿须重新提交。驳回原文只在后台查看。
- ACTIVE 表示已激活。草稿确认时，Java 按计划时点加 `pulseflow.campaign.execution-window-minutes`（默认 60，最少 1 分钟）写入活动 `end_time`。调度和发送资格在计划时间及截止时间两端均含边界。Web 使用该截止值和批次、任务事实。MCP 的 get_campaign 和工作台的 lookup_campaign 携带 Java 的 `executionDeadline`、`executionWindowState`。已批准且激活的定时活动在没有批次时，区分尚未到时、窗口内和过窗。过窗为只读判断。已有实例独立显示其实际状态，DONE 仅说明圈选结束，已取消和已关闭按数据库状态展示。调度仍复核版本、批准、资格和时点，Kafka 消费时复核回执、启用、支付、偏好和频控。

### 频控的实际含义

[CampaignDraftService](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/draft/CampaignDraftService.java) 将 DSL 映射为两个限额，[FrequencyControlService](../../pulseflow/pulseflow-campaign/src/main/java/com/pulseflow/campaign/delivery/FrequencyControlService.java) 在发送前以 Redis Lua 同时判断并预占。预占不等于发送成功。

| Redis 键 | 规则 |
|---|---|
| `freq:user:{userId}:{yyyyMMdd}` | 上海自然日内该账号跨活动共享计数，以**当前待发送活动**的日限判断；86400 秒过期用于清理，跨零点换键 |
| `freq:campaign:{campaignId}:{userId}` | 同活动同账号计数，每次新预占续期 604800 秒。没有自然周重置或逐笔滑动淘汰 |
| `freq:reserved:{taskId}` | 预占后 86400 秒内相同任务重试不再扣额 |

外部 DSL 只接受 windowHours=24 或 168。前者日限 maxTimes、活动限 1，后者日限 3、活动限 maxTimes。底层已有转换分别覆盖 ≤24、>24 且 ≤168，其他正值走默认 3/1。方案、回执、修改、详情和复盘统一使用上海自然日口径。24、1 的回执写「同一账号在上海自然日内跨活动最多一次」。若 10 点和 15 点的两场均为此配置，且首场当天已为同一账号预占，后场在消费时可能受 USER_LIMIT 拦截。仅凭计划和预估无法判断重叠人数或实际拦截。

## 6. 升级、排障和回退

升级前备份演示卷和受限文件，记录稿件版本、活动关联与审批状态。在原分支目录运行启动脚本，由 Flyway 在同一业务库执行 V15。不要用测试项目覆盖用户数据。脚本不会替用户安装 Skill。核对服务器版本、只读客户端及 [验收记录](03-acceptance-report.md)。旧 Python 适配器会按严格契约拒绝新增窗口字段。自有 Agent 与 Java 同步切换。若分步部署，先升级 Python Agent 并确认就绪，再升级 Java。演示启动期间停用旧 WorkBuddy MCP 会话，启动完成后重连本地 stdio 以加载新契约。Web 窗口标签基于页面读取时点，跨越执行时点后可重新读取状态。若需回退，先禁用外部接入并保存当前数据。旧服务不会识别动态撤权，应隔离外部接口和旧凭证。

自有入口部署仍遵循 [Agent 运行说明](../agent/production-investigation.md)，内部 API 须隔离。MCP 仅提供结构化业务事实，不提供个人名单、订单、原始事件和任意字段查询。本地规则结合强类型白名单，仍有无标签姓名、地址及小样本推断风险。WorkBuddy 直接收到的用户输入、外部模型和日志留存不受 PulseFlow 控制。

[Phase 01 原始审查、PoC 及 Phase 02 实施记录](https://github.com/kkaaakk/PulseFlow/blob/2dc5d28560f6afb68838281fb154ea3e8e725c53/docs/ai-delivery/02-ai-solution-and-integration.md) 按合并提交保留。历史试验配置不用于当前部署。
