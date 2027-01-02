<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ChatDotRound, Lightning, Promotion, Refresh, User } from '@element-plus/icons-vue'
import { cancelInvestigation, confirmDraft, createDraft, followUpInvestigation, getDraft, getInvestigation, proposeCampaign, refreshDraft, startInvestigation, watchInvestigation } from '@/api/investigations'
import { isDemoMode } from '@/api/demo'
import { ApiError } from '@/api/http'
import type { CampaignDraft, Investigation, PromotionFact } from '@/types/investigation'

const route = useRoute()
const router = useRouter()
const investigation = ref<Investigation | null>(null)
const question = ref('')
const scope = ref('')
const busy = ref(false)
const error = ref('')
const streamNotice = ref('')
const draft = ref<CampaignDraft | null>(null)
const draftError = ref('')
const proposalDialog = ref(false)
const proposalQuestion = ref('根据当前证据，为调查目标生成一个改进活动方案。')
const offerDescription = ref('')
const offerAmount = ref<number | undefined>()
const campaignId = ref<number | null>(null)
let stream: InstanceType<typeof window.AbortController> | null = null
let refreshTimer: number | null = null
let generation = 0
const running = computed(() => investigation.value?.status === 'RUNNING')
const opening = computed(() => busy.value && !investigation.value && !!route.params.id)
const diagnosis = computed(() => investigation.value?.final_diagnosis)
const canConfirmDraft = computed(() => draft.value?.status === 'VALIDATED' && !draft.value.errors.length && !campaignId.value)
const canPropose = computed(() => !isDemoMode && investigation.value?.status === 'COMPLETED' && !busy.value && diagnosis.value?.status === 'DIAGNOSED' && investigation.value?.evidence.some(e => e.scope_version === investigation.value?.scope_version))
const exampleQuestion = '最近 7 天的召回活动转化下降，主要发生在哪个渠道？'
const statusLabels: Record<string, string> = { RUNNING: '调查中', COMPLETED: '调查完成', INSUFFICIENT_EVIDENCE: '证据不足', BUDGET_EXHAUSTED: '预算已用尽', FAILED: '调查中断', CANCELLED: '已取消', OPEN: '待验证', SUPPORTED: '证据支持', WEAKENED: '证据削弱', REJECTED: '已排除' }
const statusTones: Record<string, string> = { RUNNING: 'info', COMPLETED: 'success', INSUFFICIENT_EVIDENCE: 'warning', BUDGET_EXHAUSTED: 'warning', FAILED: 'danger', CANCELLED: 'neutral' }
/**
 * 把证据 UUID 转换为当前列表的一基序号标签，未找到时得到 E0。
 */
const evidenceLabel = (id: string) => `E${(investigation.value?.evidence.findIndex(e => e.id === id) ?? -1) + 1}`
/**
 * 中止现有 SSE 并清除尚未触发的快照刷新定时器，避免页面切换后继续请求。
 */
const stopStream = () => { stream?.abort(); stream = null; if (refreshTimer) window.clearTimeout(refreshTimer); refreshTimer = null }
const requestStatus = (cause: unknown) => cause instanceof ApiError ? cause.code : (cause as { response?: { status?: number } })?.response?.status
/**
 * 将 HTTP 状态映射为固定中文业务提示，不直接显示服务端原始异常内容。
 */
const reportError = (cause: unknown) => {
  const status = requestStatus(cause)
  error.value = status === 403 ? '你无权访问这项调查。' : status === 422 ? '输入未通过安全检查，请使用聚合业务问题。' : status === 429 ? '调查服务繁忙，请稍后重试。' : status === 409 ? '当前调查状态不允许此操作，请刷新后重试。' : '服务暂时不可用，请刷新或稍后重试。'
}

function reportDraftError(cause: unknown) {
  const status = requestStatus(cause)
  if (status === 403) draftError.value = '你无权操作这份草稿。'
  else if (status === 409) draftError.value = '草稿可能已过期或状态已变化，请重新检查草稿。'
  else draftError.value = '草稿操作暂时不可用，请稍后重试。'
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
  void watchInvestigation(investigation.value.id, current.signal, changed).then(
    () => { if (!current.signal.aborted && running.value) streamNotice.value = '状态连接已结束，可刷新继续查看。' },
    () => {
      if (!current.signal.aborted) {
        streamNotice.value = '状态连接已断开，可刷新继续查看。'
        void refresh()
      }
    },
  )
}
/**
 * 切换调查时递增代次并清空旧快照、草稿与流；仅让当前代次的请求更新页面并建立新连接。
 */
async function load(id: string) {
  generation += 1
  stopStream()
  investigation.value = null
  draft.value = null
  draftError.value = ''
  campaignId.value = null
  streamNotice.value = ''
  question.value = ''
  scope.value = ''
  proposalDialog.value = false
  offerDescription.value = ''
  offerAmount.value = undefined
  error.value = ''
  busy.value = Boolean(id)
  if (!id) return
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
  draftError.value = ''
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
  draftError.value = ''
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
  draftError.value = ''
  try { draft.value = await refreshDraft(draft.value.draftId) }
  catch (cause) { reportDraftError(cause) }
  finally { busy.value = false }
}
/**
 * 先显示人工确认对话框，通过后调用确认 API 并标记 CONFIRMED；已有错误或已创建 Campaign 时跳过。
 */
async function confirm() {
  if (!draft.value || !canConfirmDraft.value || busy.value) return
  const currentDraft = draft.value
  const version = generation
  busy.value = true
  draftError.value = ''
  try {
    try { await ElMessageBox.confirm('确认以当前目标人群、渠道、计划和频控创建活动草稿？', '确认活动草稿', { confirmButtonText: '确认创建', cancelButtonText: '返回检查' }) }
    catch { return }
    if (version !== generation) return
    const result = await confirmDraft(currentDraft.draftId)
    if (version !== generation) return
    campaignId.value = result.campaignId
    currentDraft.status = 'CONFIRMED'
    ElMessage.success('活动草稿已创建')
  } catch (cause) { if (version === generation) reportDraftError(cause) }
  finally { if (version === generation) busy.value = false }
}
</script>

<template>
  <section class="investigation-page">
    <div class="page-heading">
      <h1>增长调查</h1>
      <el-button v-if="route.params.id" type="primary" :disabled="busy" @click="router.push('/investigations')">新建调查</el-button>
    </div>
    <el-alert v-if="isDemoMode" class="workspace-alert" title="演示模式 · 未连接业务数据，结果仅用于展示调查流程" type="info" :closable="false" show-icon />
    <el-alert v-if="error" class="workspace-alert" :title="error" type="error" :closable="false" show-icon role="alert" />

    <div class="investigation-grid">
      <section class="panel workspace-card conversation-card" aria-label="调查对话">
        <header class="card-heading"><h2>调查对话</h2></header>
        <div class="conversation" aria-live="polite">
          <p v-if="opening" class="muted" role="status">正在加载调查…</p>
          <div v-else-if="!investigation && !error" class="empty-conversation">
            <span class="empty-mark"><el-icon><ChatDotRound /></el-icon></span>
            <h3>从一个问题开始</h3>
            <button type="button" class="example-question" :disabled="busy" @click="question = exampleQuestion">{{ exampleQuestion }}</button>
          </div>
          <article v-for="(message, index) in investigation?.messages" :key="index" class="message" :class="{ 'message-user': message.role === 'USER' }">
            <span class="message-avatar" :aria-label="message.role === 'USER' ? '你' : '调查助手'" role="img">
              <el-icon><User v-if="message.role === 'USER'" /><Lightning v-else /></el-icon>
            </span>
            <p>{{ message.content }}</p>
          </article>
          <p v-if="running" class="running-note" role="status">正在收集证据与验证假设…</p>
        </div>
        <form v-if="investigation || !route.params.id" class="question-form" @submit.prevent="submit">
          <details v-if="investigation" class="scope-edit">
            <summary>调整调查范围</summary>
            <label for="scope">调查范围（修改后重新收集证据）</label>
            <input id="scope" v-model="scope" :disabled="busy || running" maxlength="1000" placeholder="全部 / 渠道 / 时间窗口" />
          </details>
          <label for="question">{{ investigation ? '继续追问' : '调查问题' }}</label>
          <textarea id="question" v-model="question" :disabled="busy || running" maxlength="4000" rows="2" placeholder="描述聚合业务问题" aria-describedby="question-hint" />
          <p id="question-hint" class="muted form-hint">请勿输入个人信息。</p>
          <p v-if="streamNotice" class="connection-notice" role="status">{{ streamNotice }}</p>
          <div class="form-actions">
            <el-button v-if="investigation" :icon="Refresh" :disabled="busy" @click="refresh().then(connect)">刷新</el-button>
            <el-button v-if="running" :disabled="busy" @click="cancel">取消调查</el-button>
            <el-button type="primary" :icon="Promotion" native-type="submit" :loading="busy" :disabled="running || !question.trim()">{{ investigation ? '发送追问' : '开始调查' }}</el-button>
          </div>
        </form>
      </section>

      <section class="panel workspace-card investigation-details" aria-label="调查工作区">
        <header class="card-heading">
          <h2>调查详情</h2>
          <span v-if="investigation" class="status-tag" :class="statusTones[investigation.status] || 'neutral'" aria-live="polite">{{ statusLabels[investigation.status] || investigation.status }}</span>
        </header>
        <template v-if="investigation">
          <section v-if="diagnosis" class="detail-section" aria-label="调查诊断">
            <div class="section-heading">
              <h3>调查结论</h3>
              <span class="muted">置信度 {{ { low: '低', medium: '中', high: '高' }[diagnosis.confidence] }}</span>
            </div>
            <p v-if="running" class="connection-notice">上一轮诊断，当前追问尚未完成。</p>
            <p class="diagnosis-summary">{{ diagnosis.summary }}</p>
            <ul v-if="diagnosis.findings.length" class="findings">
              <li v-for="finding in diagnosis.findings" :key="finding.claim">
                <p>{{ finding.claim }}</p>
                <a v-for="id in finding.evidence_ids" :key="id" :href="`#evidence-${id}`" class="evidence-link">{{ evidenceLabel(id) }}</a>
              </li>
            </ul>
            <p v-if="diagnosis.recommended_next_action"><strong>建议下一步</strong> {{ diagnosis.recommended_next_action }}</p>
          </section>

          <section v-if="investigation.evidence.length" class="detail-section" aria-labelledby="evidence-heading">
            <h3 id="evidence-heading">证据</h3>
            <div class="evidence-list">
              <article v-for="(item, index) in investigation.evidence" :id="`evidence-${item.id}`" :key="item.id" class="evidence-card" tabindex="-1">
                <div class="evidence-heading">
                  <strong>E{{ index + 1 }}</strong><span>{{ item.source }}</span>
                  <span v-if="item.scope_version !== investigation.scope_version" class="status-tag neutral">历史背景</span>
                </div>
                <p>{{ item.observation }}</p>
                <p v-for="warning in item.warnings" :key="warning" class="connection-notice">{{ warning }}</p>
                <details>
                  <summary>证据来源</summary>
                  <p>查询编号 {{ item.java_query_id }}</p>
                  <p>版本 {{ item.data_version || '未知' }} · {{ new Date(item.collected_at).toLocaleString() }}</p>
                </details>
              </article>
            </div>
          </section>

          <details v-if="investigation.hypotheses.length" class="details-row">
            <summary>调查假设（{{ investigation.hypotheses.length }}）</summary>
            <div v-for="item in investigation.hypotheses" :key="item.id" class="hypothesis-card">
              <p>{{ item.statement }} <span class="status-tag" :class="item.status === 'SUPPORTED' ? 'success' : 'neutral'">{{ statusLabels[item.status] || item.status }}</span></p>
              <p class="muted">{{ item.reason }}</p>
              <a v-for="id in [...new Set([...item.supporting_evidence_ids, ...item.contradicting_evidence_ids])]" :key="id" :href="`#evidence-${id}`" class="evidence-link">{{ evidenceLabel(id) }}</a>
            </div>
          </details>
          <details v-if="diagnosis?.unresolved_questions.length" class="details-row">
            <summary>未决问题（{{ diagnosis.unresolved_questions.length }}）</summary>
            <ul><li v-for="item in diagnosis.unresolved_questions" :key="item">{{ item }}</li></ul>
          </details>
          <details class="details-row">
            <summary>调查范围 · v{{ investigation.scope_version }}</summary>
            <p><strong>目标</strong> {{ investigation.goal }}</p>
            <p><strong>范围</strong> {{ investigation.scope || '整体业务范围' }}</p>
            <p v-if="investigation.tool_trajectory.length"><strong>已使用工具</strong> {{ investigation.tool_trajectory.join('、') }}</p>
          </details>

          <div v-if="investigation.proposals.length" class="detail-section proposal-list">
            <h3>活动方案</h3>
            <article v-for="item in investigation.proposals" :key="item.id">
              <h4>{{ item.proposal.campaignName }}</h4>
              <p>{{ item.proposal.rationale }}</p>
              <p>目标 {{ item.proposal.objective }} · 渠道 {{ item.proposal.channel }} · 状态 {{ item.status }}</p>
              <p>计划 {{ item.proposal.schedule.sendAt }} · 每 {{ item.proposal.frequencyCap.windowHours }} 小时最多 {{ item.proposal.frequencyCap.maxTimes }} 次</p>
              <p>目标人群 {{ item.proposal.targetAudience.conditions.map(c => `${c.field} ${c.operator} ${c.value}`).join('、') }}</p>
              <p>优惠事实 {{ item.proposal.promotionFacts.length ? item.proposal.promotionFacts.map(f => f.description || f.type).join('、') : '无' }}</p>
              <div>
                <a v-for="id in item.proposal.supportingEvidenceIds" :key="id" :href="`#evidence-${id}`" class="evidence-link">{{ evidenceLabel(id) }}</a>
                <span v-if="item.scopeVersion !== investigation.scope_version" class="status-tag neutral">历史范围方案</span>
              </div>
              <div class="form-actions">
                <el-button v-if="item.status === 'GENERATED'" :disabled="busy" type="primary" @click="generateDraft(item.id)">生成活动草稿</el-button>
                <el-button v-if="item.draftId" :disabled="busy" @click="review(item.draftId)">检查草稿 #{{ item.draftId }}</el-button>
              </div>
            </article>
          </div>

          <footer class="proposal-actions">
            <p v-if="!canPropose && !isDemoMode && !running && !busy" class="muted">当前范围的证据支持结论后，可生成活动方案。</p>
            <div class="form-actions">
              <el-button :disabled="!diagnosis || running || busy" @click="improve">生成改进方案</el-button>
              <el-button type="primary" :disabled="!canPropose" @click="proposalDialog = true">生成活动方案</el-button>
            </div>
          </footer>
        </template>
        <div v-else class="details-empty">{{ opening ? '正在读取证据和结论…' : error ? '未能读取调查详情' : '提交问题后查看调查结论和证据。' }}</div>
      </section>
    </div>

    <section v-if="draft" class="panel workspace-card draft-card" aria-label="草稿审核">
      <header class="card-heading"><h2>草稿审核 · #{{ draft.draftId }}</h2><el-tag>{{ draft.status }}</el-tag></header>
      <h3>{{ draft.dsl.campaignName }}</h3>
      <div class="draft-facts">
        <p><strong>目标</strong>{{ draft.dsl.objective }}</p>
        <p><strong>渠道</strong>{{ draft.dsl.channel }}</p>
        <p><strong>计划</strong>{{ draft.dsl.schedule.type }} {{ draft.dsl.schedule.sendAt }} {{ draft.dsl.schedule.timezone }}</p>
        <p><strong>频控</strong>每 {{ draft.dsl.frequencyCap.windowHours }} 小时最多 {{ draft.dsl.frequencyCap.maxTimes }} 次</p>
        <p><strong>预估人群</strong>{{ draft.estimatedAudienceCount === null ? '暂不可用' : draft.estimatedAudienceCount.toLocaleString() }} · 版本 {{ draft.dataVersion || '未知' }}</p>
      </div>
      <h3>目标人群 · {{ draft.dsl.audience.logic }}</h3>
      <ul><li v-for="(condition, index) in draft.dsl.audience.conditions" :key="index">{{ condition.field }} {{ condition.operator }} {{ condition.value }}</li></ul>
      <h3>优惠事实</h3>
      <p v-if="!draft.dsl.promotionFacts?.length">无优惠承诺</p>
      <p v-for="(fact, index) in draft.dsl.promotionFacts" :key="index">{{ fact.type }} · {{ fact.description }} {{ fact.discount }}</p>
      <el-alert v-for="warning in draft.warnings" :key="warning" class="workspace-alert" :title="warning" type="warning" :closable="false" />
      <el-alert v-for="item in draft.errors" :key="item" class="workspace-alert" :title="item" type="error" :closable="false" />
      <p class="muted">人工确认后创建的活动处于草稿状态，可在营销活动中继续检查。</p>
      <el-alert v-if="draft.status === 'EXPIRED'" title="草稿已过期，请返回调查详情重新生成活动方案。" type="warning" :closable="false" show-icon />
      <el-alert v-if="draftError" :title="draftError" type="error" :closable="false" show-icon role="alert" />
      <div class="form-actions">
        <el-button :disabled="busy || draft.status === 'CONFIRMED' || draft.status === 'EXPIRED'" @click="rePreview">刷新人群预览</el-button>
        <el-button type="primary" :disabled="busy || !canConfirmDraft" @click="confirm">确认创建活动</el-button>
        <router-link v-if="campaignId" class="text-button" :to="`/campaigns/${campaignId}`">查看活动 #{{ campaignId }}</router-link>
      </div>
    </section>

    <el-dialog v-model="proposalDialog" title="生成活动方案" width="min(560px, 94vw)">
      <form @submit.prevent="propose">
        <label for="proposal-question">方案要求</label>
        <textarea id="proposal-question" v-model="proposalQuestion" rows="3" maxlength="4000" />
        <p class="muted">仅提供已批准的优惠事实。留空表示没有优惠承诺。</p>
        <label for="offer-description">已批准的优惠说明（可选）</label>
        <input id="offer-description" v-model="offerDescription" maxlength="1000" placeholder="如：活动期间可使用的已批准优惠券" />
        <label for="offer-amount">优惠金额（可选）</label>
        <input id="offer-amount" v-model.number="offerAmount" type="number" min="0" step="0.01" />
        <div class="form-actions">
          <el-button :disabled="busy" @click="proposalDialog = false">返回</el-button>
          <el-button type="primary" native-type="submit" :loading="busy" :disabled="!proposalQuestion.trim()">生成方案</el-button>
        </div>
      </form>
    </el-dialog>
  </section>
</template>

<style scoped>
.investigation-grid { display: grid; grid-template-columns: minmax(0, .85fr) minmax(0, 1.15fr); gap: var(--pf-gap); }
.workspace-card { min-width: 0; padding: 16px; }
.conversation-card, .investigation-details { display: flex; min-height: min(620px, calc(100dvh - 140px)); flex-direction: column; }
.card-heading, .section-heading { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; }
.card-heading { min-height: 28px; margin-bottom: 14px; }
h2, h3, h4 { margin: 0; font-weight: 650; }
h2, h3 { font-size: 16px; line-height: 24px; }
h4 { font-size: 14px; }
p { margin: 6px 0; overflow-wrap: anywhere; white-space: pre-line; }
.muted { color: var(--pf-muted); }
.section-heading .muted { font-size: 12px; }
.workspace-alert { margin-bottom: 12px; }

.conversation { flex: 1; min-height: 175px; max-height: 510px; overflow-y: auto; padding: 4px 0 12px; }
.empty-conversation, .details-empty { display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 10px; padding: 22px 12px; text-align: center; }
.empty-conversation { min-height: 190px; }
.details-empty { flex: 1; color: var(--pf-muted); }
.empty-mark { display: grid; width: 40px; height: 40px; place-items: center; color: var(--pf-primary); border-radius: 8px; background: var(--pf-primary-soft); font-size: 21px; }
.example-question { max-width: 100%; padding: 7px 10px; border: 1px solid var(--pf-border); border-radius: 6px; color: var(--pf-primary); background: var(--pf-surface); }
.example-question:hover { border-color: var(--pf-primary); background: var(--pf-primary-soft); }
.message { display: flex; align-items: flex-start; gap: 8px; margin: 0 0 12px; }
.message-avatar { display: grid; flex: 0 0 30px; height: 30px; place-items: center; color: var(--pf-primary); border-radius: 50%; background: var(--pf-primary-soft); font-size: 16px; }
.message p { max-width: calc(100% - 38px); margin: 0; padding: 8px 12px; border-radius: 8px; background: var(--pf-primary-soft); white-space: pre-wrap; }
.message-user :is(.message-avatar, p) { color: var(--pf-ink); background: #eef0f2; }
.running-note { color: var(--pf-primary); padding: 6px 0 6px 38px; }
.connection-notice { color: var(--pf-warning); }
.question-form { margin-top: auto; padding-top: 10px; border-top: 1px solid var(--pf-border); }
.scope-edit { margin-bottom: 10px; }
label { display: block; margin: 6px 0; font-weight: 600; }
textarea, input { display: block; width: 100%; min-height: 36px; border: 1px solid var(--pf-border); border-radius: 6px; padding: 8px 10px; color: var(--pf-ink); background: var(--pf-surface); }
textarea { resize: vertical; }
:is(input, textarea):disabled { background: var(--pf-canvas); }
:is(input, textarea):focus-visible { outline: 2px solid var(--pf-primary); outline-offset: 1px; }
.form-hint { font-size: 12px; }
.form-actions { display: flex; flex-wrap: wrap; justify-content: flex-end; align-items: center; gap: 8px; margin-top: 10px; }
.form-actions .el-button { margin-left: 0; }

.detail-section { margin-bottom: 14px; }
.diagnosis-summary { font-weight: 600; }
.findings { margin: 6px 0; }
.evidence-list { overflow: hidden; margin-top: 8px; border: 1px solid var(--pf-border); border-radius: 6px; }
.evidence-card { padding: 10px 12px; scroll-margin-top: 16px; }
.evidence-card:focus-visible { outline-offset: -2px; }
.evidence-card + .evidence-card, .hypothesis-card + .hypothesis-card { border-top: 1px solid var(--pf-border); }
.evidence-heading { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; color: var(--pf-muted); overflow-wrap: anywhere; }
.evidence-heading strong { color: var(--pf-ink); }
details { color: var(--pf-muted); }
summary { width: fit-content; max-width: 100%; color: var(--pf-ink); cursor: pointer; font-weight: 600; overflow-wrap: anywhere; }
summary:hover { color: var(--pf-primary); }
.details-row { padding: 8px 0; border-top: 1px solid var(--pf-border); }
.hypothesis-card { padding: 6px 0; }
.evidence-link { display: inline-block; margin: 2px 6px 2px 0; padding: 1px 7px; color: var(--pf-primary); background: var(--pf-primary-soft); border-radius: 4px; }
ul { padding-left: 20px; }
.proposal-actions { margin-top: auto; padding-top: 10px; border-top: 1px solid var(--pf-border); }
.proposal-list { margin: 8px 0; }
.proposal-list article { padding: 10px 0; border-bottom: 1px solid var(--pf-border); }
.draft-card { margin-top: var(--pf-gap); }
.draft-facts { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px; margin: 8px 0 12px; }
.draft-facts strong { display: block; color: var(--pf-muted); }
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
