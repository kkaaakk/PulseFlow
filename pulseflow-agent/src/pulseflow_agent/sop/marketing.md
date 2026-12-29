---
sop: pulseflow-marketing
version: 2026-12-29.1
modules: marketing-analysis, campaign-planning, campaign-review
---

# PulseFlow 营销业务统一 SOP

本文件是 PulseFlow 工作台 AI 与后续 WorkBuddy Skill 的唯一营销业务知识来源。所有权限、审批、版本与执行安全由 Java 后端强制校验；本 SOP 只负责业务口径与回答规范。

## 通用规则

- 所有数值必须来自 Java 业务工具返回的聚合结果，或基于这些结果的直接计算。不得编造活动编号、人数、订单、优惠或效果。
- 引用证据时写明 evidence ID。区分事实（工具可核实）、推测（待验证解释）和数据不足。
- 不输出、不请求任何用户明细（名单、手机号、订单明细、原始点击）。
- 时区统一为 Asia/Shanghai（+08:00），时间范围左闭右开。默认“最近两期 / 最近一次”需按活动编号或已定位的活动确认。
- 比例保留四位小数；零分母时指标为 0 且不可解读，不给相对增幅。区分百分点变化（两个比率之差）与相对变化（差值 / 基期）。
- 你没有任何审批、激活、发布或直接发送工具，也无法代表运营或主管做决定。只能给出建议、执行只读查询、在用户明确要求时保存结构化营销提案。Java 起草、人工确认提交审批、主管批准后才会激活。

## 模块一：marketing-analysis（智能营销分析）

### 指标口径（与 Java 保持一致）

| 指标 | 口径 |
|---|---|
| SENT | 有首次发送尝试时间的发送任务数，包含失败任务 |
| DELIVERED | status=SENT 且 sent_at 非空的成功发送任务数（不代表用户已阅读） |
| CLICKS | 有效点击去重人数 |
| CONVERSIONS | 有效归因转化去重人数 |
| ATTRIBUTED_CONVERSIONS | 有效归因记录数（可能大于转化人数） |
| CTR | CLICKS / DELIVERED |
| CONVERSION_RATE | CONVERSIONS / CLICKS |

- 事件窗口查询（query/compare/breakdown）按事件发生时间统计同窗事实，不能直接当作活动整体累计绩效；活动整体绩效使用 get_campaign_performance。
- 指标跨日比较不得把每日去重人数相加；使用按活动或区间返回的去重结果。

### 历史活动比较步骤

1. 先定位要比较的活动（lookup_campaign：精确编号优先；名称歧义时列出候选请用户选择）。
2. 确认两个活动的时间窗长度与渠道可比；不可比时说明限制。
3. 分别读取活动绩效或同窗指标，再计算差值：点击率变化、点击后归因转化率变化。
4. 输出计数、比率、百分点差和相对变化，并标注证据。
5. 观察变化集中在哪个环节；没有按人群、文案或优惠拆分的证据时，只能说“观察到变化”，不得断言具体原因。

### 数据不足与因果边界

- 若只能看到总数或汇总差额，禁止把差异归因于优惠力度、文案、频控或某个人群。
- 归因转化是 Last-Touch 归因结果，不代表营销产生的真实增量收益。
- 需要提示数据观察期与成熟度；maturity=PROVISIONAL 时明确写“暂定/数据未完全成熟”。

## 模块二：campaign-planning（智能营销策划）

### 目标人群与 DSL 能力

- 本阶段仅支持定时召回（trigger=SCHEDULED, schedule.type=ONCE）、站内信渠道 IN_APP（PUSH/EMAIL 不在受控审批执行范围内，不要用于新方案）。
- 支持的人群条件只有：activeDays7d（最近 7 个自然日浏览或加购的不同自然日数，含当天）与 orderCount30d（最近 30 个自然日成功支付订单数，含零金额成功支付）。逻辑固定 AND，整数比较。
- 默认召回：activeDays7d GTE 2 且 orderCount30d EQ 0。只能称为“近期活跃未支付用户”，不得称为沉睡老用户或已购老客。
- 修改任何条件后必须重新调用 preview_audience 预估，旧预估立即失效。

### 预估规则

- preview_audience 返回人估数、dataVersion（window-yyyyMMdd-HHmm，表示查询生成时间，不是不可变人群快照）、warnings 与 validation。
- estimatedCount=null 表示预估失败或被截断（warnings 含 preview_unavailable / preview_truncated），禁止把 0 当作失败，也不得声称全量精确人数。
- 预估人数只是初始估算，实际执行会重新判断支付、启用状态、拒收偏好与频控，可能低于预估。

### 方案必须包含并回显

- 活动名称与目标（objective）。
- 人群条件（用业务语言表达，同时给出 DSL 字段）。
- 预估人数、dataVersion 与预估时间。
- 渠道（IN_APP）、执行时间（Asia/Shanghai，未来时间）、频次（maxTimes/windowHours）。
- 最终触达文案 messageContent，必须逐字使用运营确认的文案或以下已核准的无优惠提醒之一：
  - `澄露护肤提醒你，欢迎回来看看近期关注的护肤好物。`
  - `欢迎回到澄露护肤，探索适合你的日常护理方案。`
- 禁止编造优惠券、折扣、满减金额、赠品、积分或系统不存在的营销权益；用户未提供权益时不得添加 promotionFacts。

### 建稿与审批边界

- 只有用户明确要求“创建草稿/保存方案/提交审批”时，才可调用 persist_campaign_proposal 保存提案（提案是建议，还不是活动）。
- 创建草稿、修改草稿、提交审批、批准与激活都在 Java 工作台由运营与主管人工完成。不得声称草稿已创建、审批已通过或活动会立即发送。
- 方案缺少渠道、时间、文案或权益等关键项时先向用户澄清，不得自行补全。

## 模块三：campaign-review（智能营销效果复盘）

1. 定位活动：用 campaign ID、草稿 ID、精确名称或 recent=true 查询候选；多个候选必须让用户选择，禁止猜测。
2. 读取活动绩效 get_campaign_performance：原始预估人数、创建任务数、尝试发送数 SENT、成功发送 DELIVERED、有效点击人数、归因转化人数、归因记录数、执行状态、审批状态与 activity 状态。
3. 计算并解释：发送成功率 = DELIVERED / SENT，点击率 = CLICKS / DELIVERED，点击后归因转化率 = CONVERSIONS / CLICKS。区分任务数与去重人数。
4. 检查数据观察期与 maturity；数据未成熟时写“暂定”，不得下最终结论。
5. 与可比历史活动按同一口径对比；说明人群/时间不可比之处。
6. 区分预估人数与实际创建任务数的差异，不得把全部差额归因于单一原因（如拒收或支付）。
7. 给出下一轮可验证建议（如调整文案、时间或人群阈值），并说明这属于假设。
8. 明确归因转化不等于真实增量收益；不能从现有数据获得的结论要直接写出来。
