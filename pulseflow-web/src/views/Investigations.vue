<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ChatDotRound, Lightning, User } from '@element-plus/icons-vue'
import { cancelInvestigation, confirmDraft, createDraft, followUpInvestigation, getDraft, getInvestigation, proposeCampaign, refreshDraft, startInvestigation, watchInvestigation } from '@/api/investigations'
import { isDemoMode } from '@/api/demo'
import type { CampaignDraft, Investigation, PromotionFact } from '@/types/investigation'
import { businessLabel, formatDateTime, frequencyLabel } from '@/utils/format'
import { draftStatusLabel, isDraftExpired } from '@/utils/status'
import { evidenceSourceLabel, summarizeEvidence } from '@/utils/evidence'
import { conditionText } from '@/utils/audience'

const route = useRoute()
const router = useRouter()
const investigation = ref<Investigation | null>(null)
const question = ref('')
const scope = ref('')
const busy = ref(false)
const error = ref('')
const streamNotice = ref('')
const draft = ref<CampaignDraft | null>(null)
const now = ref(Date.now())
const clock = window.setInterval(() => { now.value = Date.now() }, 30_000)
onBeforeUnmount(() => window.clearInterval(clock))
const canUpdateDraft = computed(() => draft.value && draft.value.current !== false &&
  !draft.value.approvalStatus && draft.value.status !== 'CONFIRMED' && !isDraftExpired(draft.value, now.value))
const proposalDialog = ref(false)
const proposalQuestion = ref('根据当前证据，为调查目标生成一个改进活动方案。')
const offerDescription = ref('')
const offerAmount = ref<number | undefined>()
const campaignId = ref<number | null>(null)
let stream: InstanceType<typeof window.AbortController> | null = null
let refreshTimer: number | null = null
let generation = 0
const running = computed(() => investigation.value?.status === 'RUNNING')
const diagnosis = computed(() => investigation.value?.final_diagnosis)
const evidenceCards = computed(() => investigation.value?.evidence.map(item => ({ item, summary: summarizeEvidence(item) })) ?? [])
const canPropose = computed(() => !isDemoMode && investigation.value?.status === 'COMPLETED' && !busy.value && diagnosis.value?.status === 'DIAGNOSED' && investigation.value?.evidence.some(e => e.scope_version === investigation.value?.scope_version))
const statusLabels: Record<string, string> = { RUNNING: '调查中', COMPLETED: '调查完成', INSUFFICIENT_EVIDENCE: '证据不足', BUDGET_EXHAUSTED: '预算已用尽', FAILED: '调查中断', CANCELLED: '已取消', OPEN: '待验证', SUPPORTED: '证据支持', WEAKENED: '证据削弱', REJECTED: '已排除' }
const investigationTones: Record<string, string> = { RUNNING: 'info', COMPLETED: 'success', INSUFFICIENT_EVIDENCE: 'warning', BUDGET_EXHAUSTED: 'warning', FAILED: 'danger' }
const exampleQuestion = '最近 7 天的召回活动转化下降，主要发生在哪个渠道？'
/**
 * 把证据 UUID 转换为当前列表的一基序号标签，未找到时得到 E0。
 */
const evidenceLabel = (id: string) => `E${(investigation.value?.evidence.findIndex(e => e.id === id) ?? -1) + 1}`
/**
 * 中止现有 SSE 并清除尚未触发的快照刷新定时器，避免页面切换后继续请求。
 */
const stopStream = () => { stream?.abort(); stream = null; if (refreshTimer) window.clearTimeout(refreshTimer); refreshTimer = null }
/**
 * 将 HTTP 状态映射为固定中文业务提示，不直接显示服务端原始异常内容。
 */
const reportError = (cause: unknown) => {
  const status = (cause as { response?: { status?: number } })?.response?.status
  error.value = status === 403 ? '你无权访问这项调查。' : status === 422 ? '输入未通过安全检查，请使用聚合业务问题。' : status === 429 ? '调查服务繁忙，请稍后重试。' : status === 409 ? '当前调查状态不允许此操作，请刷新后重试。' : '服务暂时不可用，请刷新或稍后重试。'
}
/**
 * 重读当前调查快照，借助 generation 忽略旧页面请求结果；终态调查主动关闭 SSE。
 */
async function refresh() {
  const id = investigation.value?.id || String(route.params.id || '')
  if (!id) return
  const version = generation
  try {
    const item = await getInvestigation(id)
    if (version !== generation) return
    investigation.value = item
    error.value = ''
    if (item.status !== 'RUNNING') stopStream()
  } catch (cause) { if (version === generation) reportError(cause) }
}
/**
 * 仅为真实模式的运行中调查建立 SSE；使用代次和取消信号防止过期回调，连接断开时提示并补读快照。
 */
function connect() {
  stopStream()
  streamNotice.value = ''
  if (!running.value || !investigation.value || isDemoMode) return
  stream = new window.AbortController()
  const current = stream
  const version = generation
  /**
   * 将同一连接的多次状态通知合并为二百毫秒后的单次刷新，忽略已过期或取消的连接。
   */
  const changed = () => {
    if (version !== generation || current.signal.aborted || refreshTimer) return
    refreshTimer = window.setTimeout(() => { refreshTimer = null; void refresh() }, 200)
  }
  void watchInvestigation(investigation.value.id, current.signal, changed).catch(() => {
    if (!current.signal.aborted) { streamNotice.value = '状态连接已断开，可刷新继续查看。'; void refresh() }
  }).then(() => { if (!current.signal.aborted && running.value) streamNotice.value = '状态连接已结束，可刷新继续查看。' })
}
/**
 * 切换调查时递增代次并清空旧快照、草稿与流；仅让当前代次的请求更新页面并建立新连接。
 */
async function load(id: string) {
  generation += 1
  stopStream()
  investigation.value = null
  draft.value = null
  campaignId.value = null
  error.value = ''
  if (!id) return
  busy.value = true
  const version = generation
  try { const item = await getInvestigation(id); if (version === generation) { investigation.value = item; scope.value = item.scope || ''; connect() } }
  catch (cause) { if (version === generation) reportError(cause) }
  finally { if (version === generation) busy.value = false }
}
watch(() => String(route.params.id || ''), id => { void load(id) }, { immediate: true })
onBeforeUnmount(() => { generation += 1; stopStream() })
/**
 * 拒绝空问题和并发提交；根据是否已有调查选择新建或追问，成功后更新路由或重连状态流。
 */
async function submit() {
  if (!question.value.trim() || busy.value || running.value) return
  busy.value = true
  error.value = ''
  try {
    const existing = investigation.value
    const item = existing ? await followUpInvestigation(existing.id, question.value.trim(), scope.value.trim() || undefined) : await startInvestigation(question.value.trim())
    question.value = ''
    investigation.value = item
    if (!existing) await router.replace(`/investigations/${item.id}`)
    else connect()
  } catch (cause) { reportError(cause) }
  finally { busy.value = false }
}
/**
 * 请求停止当前调查，收到服务端状态后关闭状态流，并维护操作中的禁用状态。
 */
async function cancel() {
  if (!investigation.value) return
  busy.value = true
  try { investigation.value = await cancelInvestigation(investigation.value.id); stopStream() }
  catch (cause) { reportError(cause) }
  finally { busy.value = false }
}
/**
 * 填入基于当前证据继续验证的改进问题，再复用正常提交链路。
 */
async function improve() {
  question.value = '基于当前调查证据，提出可验证的改进方案，并说明风险和待验证项。'
  await submit()
}
/**
 * 仅在当前诊断与证据允许时提交提案，将用户填写的促销描述及有限数值金额转换为明确授权事实。
 */
async function propose() {
  if (!canPropose.value || !investigation.value || !proposalQuestion.value.trim()) return
  busy.value = true
  error.value = ''
  try {
    const facts: PromotionFact[] = offerDescription.value.trim() ? [{ type: 'COUPON', description: offerDescription.value.trim(), ...(typeof offerAmount.value === 'number' && Number.isFinite(offerAmount.value) ? { discount: offerAmount.value } : {}) }] : []
    investigation.value = await proposeCampaign(investigation.value.id, proposalQuestion.value.trim(), facts)
    proposalDialog.value = false
  } catch (cause) { reportError(cause) }
  finally { busy.value = false }
}
/**
 * 按提案请求创建 Java 草稿，再加载草稿详情并刷新调查，清除旧 Campaign 确认结果。
 */
async function generateDraft(proposalId: string) {
  busy.value = true
  error.value = ''
  try {
    const result = await createDraft(proposalId)
    draft.value = await getDraft(result.draftId)
    campaignId.value = null
    await refresh()
  } catch (cause) { reportError(cause) }
  finally { busy.value = false }
}
/**
 * 加载选定草稿并进入审阅状态，清空前次创建的 Campaign ID。
 */
async function review(id: number) {
  busy.value = true
  try { draft.value = await getDraft(id); campaignId.value = null }
  catch (cause) { reportError(cause) }
  finally { busy.value = false }
}
/**
 * 对当前草稿请求重新计算人群预估，用返回快照更新审阅内容。
 */
async function rePreview() {
  if (!draft.value) return
  busy.value = true
  try { draft.value = await refreshDraft(draft.value.draftId) }
  catch (cause) { reportError(cause) }
  finally { busy.value = false }
}
/**
 * 先显示人工确认对话框，通过后调用确认 API 并标记 CONFIRMED；已有错误或已创建 Campaign 时跳过。
 */
async function confirm() {
  if (!draft.value || draft.value.errors.length || campaignId.value) return
  try { await ElMessageBox.confirm('确认将当前版本方案提交主管审批？提交后由有审批权限的人员批准才会激活，实际执行以调度记录为准。', '提交方案审批', { confirmButtonText: '提交审批', cancelButtonText: '返回检查' }) }
  catch { return }
  busy.value = true
  try { campaignId.value = (await confirmDraft(draft.value.draftId)).campaignId; draft.value.status = 'CONFIRMED'; draft.value.approvalStatus = 'PENDING'; ElMessage.success('已提交审批，等待主管处理') }
  catch (cause) { reportError(cause) }
  finally { busy.value = false }
}
</script>

<template>
  <section class="investigation-page">
    <div class="page-heading">
      <h1>增长调查</h1>
      <el-button v-if="investigation" type="primary" @click="router.push('/investigations')">新建调查</el-button>
    </div>
    <el-alert v-if="isDemoMode" title="演示模式 · 未连接业务数据，结果仅用于展示调查流程" type="info" :closable="false" />
    <el-alert v-if="error" :title="error" type="error" :closable="false" role="alert" />
    <div class="investigation-grid">
      <section class="workspace-card conversation-card" aria-label="调查对话">
        <div class="card-heading"><h2>调查对话</h2></div>
        <div class="conversation" aria-live="polite">
          <div v-if="!investigation && !busy && !error" class="empty-conversation">
            <span class="empty-mark"><el-icon><ChatDotRound /></el-icon></span>
            <h3>从一个问题开始</h3>
            <button type="button" class="example-question" @click="question = exampleQuestion">{{ exampleQuestion }}</button>
          </div>
          <article v-for="(message, index) in investigation?.messages" :key="index" class="message" :class="{ user: message.role === 'USER' }">
            <span class="message-role" role="img" :aria-label="message.role === 'USER' ? '你' : '增长分析助手'"><el-icon><User v-if="message.role === 'USER'" /><Lightning v-else /></el-icon></span>
            <p>{{ message.content }}</p>
          </article>
          <div v-if="running" class="running-note" role="status">正在收集证据与验证假设…</div>
        </div>
        <div v-if="streamNotice" class="connection-notice" role="status">{{ streamNotice }}</div>
        <form class="question-form" @submit.prevent="submit">
          <details v-if="investigation" class="scope-edit">
            <summary>调整调查范围</summary>
            <label for="scope">调查范围（修改后重新收集证据）</label>
            <input id="scope" v-model="scope" :disabled="busy || running" maxlength="1000" placeholder="全部 / 渠道 / 时间窗口" />
          </details>
          <label for="question">{{ investigation ? '继续追问' : '调查问题' }}</label>
          <textarea id="question" v-model="question" :disabled="busy || running" maxlength="4000" rows="2" placeholder="描述聚合业务问题" aria-describedby="question-hint" />
          <p id="question-hint" class="muted">请勿输入个人信息。</p>
          <div class="form-actions"><el-button v-if="investigation" :disabled="busy" @click="refresh().then(connect)">刷新</el-button><el-button v-if="running" :disabled="busy" @click="cancel">取消调查</el-button><el-button type="primary" native-type="submit" :loading="busy" :disabled="running || !question.trim()" @click.prevent="submit">{{ investigation ? '发送追问' : '开始调查' }}</el-button></div>
        </form>
      </section>
      <aside class="workspace-card investigation-details" aria-label="调查工作区">
        <div class="card-heading">
          <h2>调查详情</h2>
          <span v-if="investigation" class="status-tag" :class="investigationTones[investigation.status] || 'neutral'" aria-live="polite">{{ statusLabels[investigation.status] || investigation.status }}</span>
        </div>
        <p v-if="!investigation" class="investigation-empty">{{ busy ? '正在读取调查…' : '调查结论和证据将在这里显示。' }}</p>
        <section v-if="diagnosis" class="investigation-summary" aria-label="调查诊断">
          <div class="section-heading"><h3>分析结论</h3><span class="muted">置信度 {{ { low: '低', medium: '中', high: '高' }[diagnosis.confidence] }}</span></div>
          <p v-if="running" class="connection-notice">上一轮诊断，当前追问尚未完成。</p>
          <p class="diagnosis-summary">{{ diagnosis.summary }}</p>
          <article v-for="finding in diagnosis.findings" :key="finding.claim" class="finding">
            <p>{{ finding.claim }}</p>
            <a v-for="id in finding.evidence_ids" :key="id" :href="`#evidence-${id}`" class="evidence-link">{{ evidenceLabel(id) }}</a>
          </article>
          <p v-if="diagnosis.recommended_next_action"><strong>建议下一步</strong> {{ diagnosis.recommended_next_action }}</p>
        </section>
        <section v-if="investigation?.evidence.length" class="investigation-evidence" aria-labelledby="investigation-evidence-title">
          <div class="section-heading"><h3 id="investigation-evidence-title">证据</h3><span class="muted">{{ investigation.evidence.length }} 条</span></div>
          <article v-for="({ item, summary }, index) in evidenceCards" :id="`evidence-${item.id}`" :key="item.id" class="evidence-card" tabindex="-1">
            <div class="evidence-heading">
              <strong>E{{ index + 1 }}</strong>
              <h4>{{ summary?.title || evidenceSourceLabel(item.source) }}</h4>
              <el-tag v-if="item.scope_version !== investigation.scope_version" size="small" type="info">历史背景</el-tag>
            </div>
            <dl v-if="summary?.context.length" class="evidence-context">
              <div v-for="entry in summary.context" :key="entry.label"><dt>{{ entry.label }}</dt><dd>{{ entry.text }}</dd></div>
            </dl>
            <p v-if="summary?.context.some(entry => entry.label === '本期' || entry.label === '统计期间')" class="muted">上海时间，含起始时点，截止时点不包含在内。</p>
            <div v-if="summary?.table?.rows.length" class="table-scroll evidence-table-scroll" tabindex="0" :aria-label="`E${index + 1} ${summary.title}结果`">
              <table class="evidence-table" :aria-label="summary.title">
                <thead><tr><th v-for="header in summary.table.headers" :key="header" scope="col">{{ header }}</th></tr></thead>
                <tbody><tr v-for="(cells, row) in summary.table.rows" :key="row"><td v-for="(cell, column) in cells" :key="column">{{ cell }}</td></tr></tbody>
              </table>
            </div>
            <p v-else-if="summary?.table" class="muted">当前查询没有返回聚合数据。</p>
            <p v-else class="muted">这条证据缺少可核验的结果字段，或结果格式暂不支持转换。可展开查看原文。</p>
            <p v-if="summary?.table?.hasZeroDenominator" class="muted">分母为 0 时，比率及相应变化显示为「—」。</p>
            <p v-for="warning in item.warnings" :key="warning" class="connection-notice">{{ warning }}</p>
            <details>
              <summary>来源与查询编号</summary>
              <p>来源 {{ evidenceSourceLabel(item.source) }}<span v-if="evidenceSourceLabel(item.source) !== item.source">（{{ item.source }}）</span></p>
              <p>查询编号 {{ item.java_query_id }}</p>
              <small>版本 {{ item.data_version || '未知' }} · {{ formatDateTime(item.collected_at) }}</small>
            </details>
            <details><summary>原始证据</summary><p class="raw-evidence">{{ item.observation }}</p></details>
          </article>
        </section>
        <details v-if="investigation?.hypotheses.length" class="details-row">
          <summary>待检验假设（{{ investigation.hypotheses.length }}）</summary>
          <article v-for="item in investigation.hypotheses" :key="item.id" class="hypothesis-card">
            <el-tag size="small" :type="item.status === 'SUPPORTED' ? 'success' : 'info'">{{ statusLabels[item.status] }}</el-tag>
            <p>{{ item.statement }}</p><p class="muted">{{ item.reason }}</p>
            <a v-for="id in new Set([...item.supporting_evidence_ids, ...item.contradicting_evidence_ids])" :key="id" :href="`#evidence-${id}`" class="evidence-link">{{ evidenceLabel(id) }}</a>
          </article>
        </details>
        <details v-if="diagnosis?.unresolved_questions.length" class="details-row">
          <summary>待核实问题（{{ diagnosis.unresolved_questions.length }}）</summary>
          <ul><li v-for="item in diagnosis.unresolved_questions" :key="item">{{ item }}</li></ul>
        </details>
        <details v-if="investigation" class="details-row">
          <summary>调查范围 · v{{ investigation.scope_version }}</summary>
          <p><strong>目标</strong> {{ investigation.goal }}</p>
          <p><strong>范围</strong> {{ investigation.scope || '整体业务范围' }}</p>
          <p v-if="investigation.tool_trajectory.length"><strong>已调用工具</strong> {{ investigation.tool_trajectory.join('、') }}</p>
        </details>
        <footer v-if="investigation" class="investigation-actions">
          <p v-if="!canPropose && !running && !busy" class="muted">形成有当前范围证据支持的诊断后，可生成活动方案。</p>
          <div class="form-actions"><el-button :disabled="!diagnosis || running || busy" @click="improve">生成改进方案</el-button><el-button type="primary" :disabled="!canPropose" @click="proposalDialog = true">生成营销方案</el-button></div>
        </footer>
      </aside>
    </div>
    <div v-if="investigation?.proposals.length" class="workspace-card proposal-list"><h3>营销方案</h3><article v-for="item in investigation.proposals" :key="item.id"><h3>{{ item.proposal.campaignName }}</h3><p>{{ item.proposal.rationale }}</p><p>目标 {{ businessLabel(item.proposal.objective) }} · 渠道 {{ businessLabel(item.proposal.channel) }} · 状态 {{ businessLabel(item.status) }}</p><p>计划 {{ formatDateTime(item.proposal.schedule.sendAt) }}（上海） · {{ frequencyLabel(item.proposal.frequencyCap) }}</p><p>目标人群（近期活跃未支付用户）：{{ item.proposal.targetAudience.conditions.map(conditionText).join('、') }}</p><p>触达文案：{{ item.proposal.messageContent || '未填写' }}</p><p>优惠事实：{{ item.proposal.promotionFacts.length ? item.proposal.promotionFacts.map(f => f.description || f.type).join('、') : '无（不编造优惠权益）' }}</p><div><a v-for="id in item.proposal.supportingEvidenceIds" :key="id" :href="`#evidence-${id}`" class="evidence-link">{{ evidenceLabel(id) }}</a></div><span v-if="item.scopeVersion !== investigation.scope_version" class="muted">历史范围方案</span><el-button v-if="item.status === 'GENERATED'" :disabled="busy" type="primary" @click="generateDraft(item.id)">创建草稿</el-button><el-button v-if="item.draftId" :disabled="busy" @click="review(item.draftId)">查看草稿 #{{ item.draftId }}</el-button></article></div>
    <section v-if="draft" class="workspace-card draft-card" aria-label="草稿审核">
      <div class="card-heading"><h2>方案草稿 · #{{ draft.draftId }}<small v-if="draft.revision"> · v{{ draft.revision }}</small></h2><el-tag>{{ draftStatusLabel(draft, now) }}</el-tag></div>
      <h3>{{ draft.dsl.campaignName }}</h3><div class="draft-facts"><p><strong>目标</strong>{{ businessLabel(draft.dsl.objective) }}</p><p><strong>渠道</strong>{{ businessLabel(draft.dsl.channel) }}</p><p><strong>计划</strong>{{ formatDateTime(draft.dsl.schedule.sendAt) }}（上海，单次）</p><p><strong>频控</strong>{{ frequencyLabel(draft.dsl.frequencyCap) }}</p><p><strong>预估人群</strong>{{ draft.estimatedAudienceCount === null ? '暂不可用' : draft.estimatedAudienceCount.toLocaleString() }} · 数据时间 {{ draft.dataVersion || '未知' }}<template v-if="draft.previewAt"> · 预估于 {{ formatDateTime(draft.previewAt) }}</template></p><p><strong>触达文案</strong>{{ draft.dsl.messageContent || '未填写' }}</p></div>
      <h3>目标人群 · 账号启用 · {{ draft.dsl.audience.logic === 'AND' ? '同时满足' : '满足任一' }}</h3><ul><li v-for="(condition, index) in draft.dsl.audience.conditions" :key="index">{{ conditionText(condition) }}</li></ul><h3>优惠事实</h3><p v-if="!draft.dsl.promotionFacts?.length">无优惠承诺</p><p v-for="(fact, index) in draft.dsl.promotionFacts" :key="index">{{ fact.type }} · {{ fact.description }} {{ fact.discount }}</p><el-alert v-for="warning in draft.warnings" :key="warning" :title="warning" type="warning" :closable="false" /><el-alert v-for="item in draft.errors" :key="item" :title="item" type="error" :closable="false" />
      <p class="muted">确认后仅提交审批，不会立即发送；主管批准后活动才会激活。修改方案请前往活动工作台的“我的方案草稿”，修改会产生新版本并需重新审批。</p><div class="form-actions"><el-button :disabled="busy || !canUpdateDraft" @click="rePreview">重新预估人群</el-button><el-button type="primary" :disabled="busy || !canUpdateDraft || !!draft.errors.length || draft.status !== 'VALIDATED'" @click="confirm">提交审批</el-button><router-link v-if="campaignId" :to="`/campaigns/${campaignId}`">查看待审批活动 #{{ campaignId }} →</router-link></div>
    </section>
    <el-dialog v-model="proposalDialog" title="生成活动方案" width="min(560px, 94vw)"><form @submit.prevent="propose"><label for="proposal-question">方案要求</label><textarea id="proposal-question" v-model="proposalQuestion" rows="3" maxlength="4000" /><p class="muted">仅提供已批准的优惠事实；留空表示没有优惠承诺。</p><label for="offer-description">已批准的优惠说明（可选）</label><input id="offer-description" v-model="offerDescription" maxlength="1000" placeholder="如：活动期间可使用的已批准优惠券" /><label for="offer-amount">优惠金额（可选）</label><input id="offer-amount" v-model.number="offerAmount" type="number" min="0" step="0.01" /><div class="form-actions"><el-button :disabled="busy" @click="proposalDialog = false">返回</el-button><el-button type="primary" native-type="submit" :loading="busy" :disabled="!proposalQuestion.trim()" @click.prevent="propose">生成方案</el-button></div></form></el-dialog>
  </section>
</template>

<style scoped>
.investigation-page { display: grid; gap: var(--pf-gap); }
.investigation-page > .page-heading { margin-bottom: 0; }
.investigation-grid { display: grid; grid-template-columns: minmax(0, .85fr) minmax(0, 1.15fr); gap: var(--pf-gap); }
.workspace-card { min-width: 0; padding: 16px; border: 1px solid var(--pf-border); border-radius: var(--pf-radius); background: var(--pf-surface); }
.conversation-card, .investigation-details { display: flex; flex-direction: column; min-height: min(620px, calc(100dvh - 132px)); }
.card-heading, .section-heading { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; }
.card-heading { min-height: 28px; margin-bottom: 14px; }
h2, h3 { margin: 0; font-size: 16px; line-height: 24px; font-weight: 650; }
p { margin: 6px 0; line-height: 1.6; overflow-wrap: anywhere; }
small, .muted { color: var(--pf-muted); }
.conversation { flex: 1; min-height: 160px; max-height: 510px; overflow-y: auto; padding: 4px 0 12px; }
.empty-conversation, .investigation-empty { display: grid; justify-items: center; place-content: center; gap: 10px; text-align: center; padding: 20px 12px; }
.empty-conversation { min-height: 185px; }
.investigation-empty { flex: 1; color: var(--pf-muted); }
.empty-mark { display: grid; width: 40px; height: 40px; place-items: center; color: var(--pf-primary); border-radius: 8px; background: var(--pf-primary-soft); font-size: 21px; }
.example-question { padding: 6px 10px; border: 1px solid var(--pf-border); border-radius: 6px; color: var(--pf-primary); background: var(--pf-surface); }
.example-question:hover { border-color: var(--pf-primary); background: var(--pf-primary-soft); }
.message { display: flex; align-items: flex-start; gap: 8px; margin-bottom: 12px; }
.message-role { display: grid; flex: 0 0 30px; height: 30px; place-items: center; color: var(--pf-primary); border-radius: 50%; background: var(--pf-primary-soft); font-size: 16px; }
.message p { max-width: calc(100% - 38px); margin: 0; padding: 8px 12px; border-radius: 8px; background: var(--pf-primary-soft); white-space: pre-wrap; }
.message.user :is(.message-role, p) { color: var(--pf-ink); background: #eef0f2; }
.running-note { padding: 8px 0; color: var(--pf-primary); }
.connection-notice { margin: 6px 0; color: var(--pf-warning); overflow-wrap: anywhere; }
.question-form { margin-top: auto; padding-top: 10px; border-top: 1px solid var(--pf-border); }
label { display: block; margin: 6px 0; font-weight: 600; }
textarea, input { display: block; width: 100%; min-height: 36px; border: 1px solid var(--pf-border); border-radius: 6px; padding: 8px 10px; color: var(--pf-ink); background: var(--pf-surface); }
textarea { resize: vertical; }
textarea:disabled, input:disabled { background: var(--pf-canvas); }
.form-actions { display: flex; flex-wrap: wrap; justify-content: flex-end; align-items: center; gap: 8px; margin-top: 10px; }
.form-actions .el-button { margin-left: 0; }
.investigation-summary, .investigation-evidence { margin-bottom: 12px; }
.diagnosis-summary { font-weight: 650; }
.finding { margin: 8px 0; padding-left: 12px; border-left: 2px solid var(--pf-border); }
.evidence-card { margin-top: 8px; padding: 10px 12px; border: 1px solid var(--pf-border); border-radius: 6px; scroll-margin-top: 16px; }
.evidence-heading { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.evidence-heading h4 { margin: 0; font-size: 14px; overflow-wrap: anywhere; }
.evidence-context { margin: 6px 0 0; }
.evidence-context > div { display: flex; flex-wrap: wrap; gap: 0 8px; }
.evidence-context dt { color: var(--pf-muted); }
.evidence-context dd { margin: 0; overflow-wrap: anywhere; }
.evidence-table-scroll { margin: 8px 0; border: 1px solid var(--pf-border); border-radius: 6px; }
.evidence-table { width: 100%; border-collapse: collapse; white-space: nowrap; font-size: 13px; font-variant-numeric: tabular-nums; }
.evidence-table :is(th, td) { padding: 6px 8px; text-align: right; }
.evidence-table :is(th, td):first-child { text-align: left; }
.evidence-table th { background: var(--pf-canvas); }
.evidence-table td { border-top: 1px solid var(--pf-border); }
.evidence-card details + details { margin-top: 4px; }
.raw-evidence { white-space: pre-wrap; }
summary { width: fit-content; color: var(--pf-ink); cursor: pointer; font-weight: 600; }
summary:hover { color: var(--pf-primary); }
.details-row { padding: 8px 0; border-top: 1px solid var(--pf-border); }
.hypothesis-card { padding: 8px 0; }
.evidence-link { display: inline-block; margin: 2px 6px 2px 0; padding: 1px 7px; color: var(--pf-primary); background: var(--pf-primary-soft); border-radius: 4px; }
ul { padding-left: 20px; }
.investigation-actions { margin-top: auto; padding-top: 10px; border-top: 1px solid var(--pf-border); }
.draft-facts { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px; margin: 8px 0 12px; }
.draft-facts strong { display: block; color: var(--pf-muted); }
.draft-card .el-alert + .el-alert { margin-top: 8px; }
.proposal-list article { border-top: 1px solid var(--pf-border); padding: 10px 0; }
@media (max-width: 900px) {
  .investigation-grid { grid-template-columns: minmax(0, 1fr); }
  .conversation-card, .investigation-details { min-height: 0; }
}
@media (max-width: 600px) {
  .workspace-card { padding: 12px; }
  .draft-facts { grid-template-columns: minmax(0, 1fr); }
  .form-actions { justify-content: flex-start; }
}
</style>
