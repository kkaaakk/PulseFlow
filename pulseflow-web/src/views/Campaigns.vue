<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref, toRaw } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Filter, Refresh, Search } from '@element-plus/icons-vue'

import {
  decideCampaign,
  listCampaignDrafts,
  listCampaigns,
  refreshCampaignDraftPreview,
  submitCampaignDraft,
  updateCampaignDraft,
} from '@/api/campaigns'
import StatusTag from '@/components/StatusTag.vue'
import { useAuthStore } from '@/stores/auth'
import type { CampaignListItem, PageResponse } from '@/types/api'
import type { CampaignDraft, CampaignDsl } from '@/types/investigation'
import { conditionText } from '@/utils/audience'
import { businessLabel, formatDateTime, frequencyLabel, formatNumber, formatPercent } from '@/utils/format'
import { approvalTone, campaignState, draftStatusLabel, isDraftExpired } from '@/utils/status'

const REMINDERS = [
  '澄露护肤提醒你，欢迎回来看看近期关注的护肤好物。',
  '欢迎回到澄露护肤，探索适合你的日常护理方案。',
]

const router = useRouter()
const auth = useAuthStore()
const isReviewer = computed(() => auth.session?.role === 'ADMIN')

const tab = ref<'campaigns' | 'drafts'>('campaigns')
const loading = ref(false)
const keyword = ref('')
const status = ref('')
const page = ref(1)
const pageSize = ref(10)
const result = ref<PageResponse<CampaignListItem>>({ items: [], page: 1, pageSize: 10, total: 0, totalPages: 0 })

const drafts = ref<CampaignDraft[]>([])
const now = ref(Date.now())
const clock = window.setInterval(() => { now.value = Date.now() }, 30_000)
onUnmounted(() => window.clearInterval(clock))
const draftsLoading = ref(false)
const busyDraftId = ref<number | null>(null)
const draftReviewId = ref<number | null>(null)
const reviewDraft = computed(() => drafts.value.find(item => item.draftId === draftReviewId.value))

const editVisible = ref(false)
const editTarget = ref<CampaignDraft | null>(null)
const editRequestId = ref('')
const editForm = reactive({
  campaignName: '',
  activeDays: 2,
  messageContent: REMINDERS[0],
  sendAt: '',
})
const editableMinimum = computed(() => {
  const conditions = editTarget.value?.dsl.audience.conditions.filter(
    condition => condition.field === 'activeDays7d' && condition.operator === 'GTE'
  )
  return conditions?.length === 1 ? conditions[0] : undefined
})
const hasPromotion = computed(() => Boolean(editTarget.value?.dsl.promotionFacts?.length))

/**
 * 把接口状态映射为固定中文提示，不直接暴露后端内部异常文本。
 */
const reportError = (cause: unknown) => {
  const statusCode = (cause as { response?: { status?: number } })?.response?.status
  if (statusCode === 409) ElMessage.error('方案版本或状态已变化，已刷新列表，请重新确认后操作。')
  else if (statusCode === 403) ElMessage.error('当前账号无权执行该操作。')
  else if (statusCode === 404) ElMessage.error('目标方案不存在或无权访问。')
  else if (statusCode === 400) ElMessage.error('请求内容不符合要求，请检查输入。')
  else ElMessage.error('操作未完成，请稍后重试。')
}

/**
 * 按当前分页、关键词和状态加载活动列表。
 */
const loadCampaigns = async () => {
  loading.value = true
  try {
    result.value = await listCampaigns({ page: page.value, pageSize: pageSize.value, keyword: keyword.value || undefined, status: status.value || undefined })
  } catch (error) {
    reportError(error)
  } finally {
    loading.value = false
  }
}

/**
 * 加载当前账号可见的草稿与审批队列。
 */
const loadDrafts = async () => {
  draftsLoading.value = true
  try {
    drafts.value = await listCampaignDrafts()
  } catch (error) {
    reportError(error)
  } finally {
    draftsLoading.value = false
  }
}

/**
 * 切换标签页时刷新对应数据集。
 */
const switchTab = (name: string | number) => {
  tab.value = name === 'drafts' ? 'drafts' : 'campaigns'
  void (tab.value === 'drafts' ? loadDrafts() : loadCampaigns())
}

/**
 * 提交筛选时重置至第一页，再加载符合条件的活动。
 */
const filter = () => { page.value = 1; void loadCampaigns() }
/**
 * 切换页码并保留当前筛选条件重新查询。
 */
const changePage = (value: number) => { page.value = value; void loadCampaigns() }
/**
 * 跳转到指定数值 ID 的活动详情页。
 */
const openCampaign = (id: number) => router.push(`/campaigns/${id}`)
/**
 * 从表格行提取活动 ID，复用统一的详情跳转方法。
 */
const openCampaignRow = (row: CampaignListItem) => openCampaign(row.id)

/**
 * 将 DSL 条件转换为运营可读的业务描述。
 */
const audienceText = (dsl: CampaignDsl) => ['账号启用', ...dsl.audience.conditions.map(conditionText)].join(' · ')

/**
 * 把 datetime-local 输入按 Asia/Shanghai（+08:00）转换为带偏移的时间文本。
 */
const toSendAt = (value: string) => (/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/.test(value) ? `${value}:00+08:00` : value)
/**
 * 把后端 sendAt 转换为 datetime-local 可编辑的本地格式。
 */
const toLocalInput = (value?: string) => {
  if (!value) return ''
  const instant = Date.parse(value)
  return Number.isFinite(instant) ? new Date(instant + 8 * 60 * 60 * 1000).toISOString().slice(0, 16) : ''
}

/**
 * 打开编辑对话框并生成本次修改意图的幂等请求号。
 */
const openEdit = (item: CampaignDraft) => {
  editTarget.value = item
  editRequestId.value = globalThis.crypto.randomUUID()
  const activeDays = editableMinimum.value?.value
  editForm.campaignName = item.dsl.campaignName
  editForm.activeDays = typeof activeDays === 'number' ? activeDays : 2
  editForm.messageContent = item.dsl.messageContent || REMINDERS[0]
  editForm.sendAt = toLocalInput(item.dsl.schedule.sendAt)
  editVisible.value = true
}

/**
 * 以当前表单组装受控 DSL 并提交为新版本；关键内容修改由服务端使旧审批失效。
 */
const saveEdit = async () => {
  if (!editTarget.value || !editForm.campaignName.trim() || !editForm.sendAt) {
    ElMessage.warning('请填写方案名称与执行时间。')
    return
  }
  if (!hasPromotion.value && !REMINDERS.includes(editForm.messageContent)) {
    ElMessage.warning('触达文案只能从已核准的无优惠提醒中选择。')
    return
  }
  const original = toRaw(editTarget.value.dsl)
  const minimum = toRaw(editableMinimum.value)
  const activeDays = Math.min(7, Math.max(2, Math.round(Number(editForm.activeDays) || 2)))
  const dsl: CampaignDsl = {
    ...original,
    campaignName: editForm.campaignName.trim(),
    audience: {
      ...original.audience,
      conditions: original.audience.conditions.map(condition => condition === minimum
        ? { ...condition, value: activeDays }
        : condition),
    },
    messageContent: hasPromotion.value ? original.messageContent : editForm.messageContent,
    schedule: {
      ...original.schedule,
      sendAt: editForm.sendAt === toLocalInput(original.schedule.sendAt)
        ? original.schedule.sendAt
        : toSendAt(editForm.sendAt),
    },
  }
  busyDraftId.value = editTarget.value.draftId
  try {
    const saved = await updateCampaignDraft(editTarget.value.draftId, editRequestId.value, dsl)
    editVisible.value = false
    ElMessage.success(`已生成新版本 v${saved.revision ?? ''}，原审批授权已失效，请重新提交审批。`)
    await loadDrafts()
  } catch (error) {
    reportError(error)
    await loadDrafts()
  } finally {
    busyDraftId.value = null
  }
}

/**
 * 重新计算最新草稿的人群预估并刷新展示。
 */
const rePreview = async (item: CampaignDraft) => {
  if (busyDraftId.value !== null) return
  busyDraftId.value = item.draftId
  try {
    const updated = await refreshCampaignDraftPreview(item.draftId)
    ElMessage.success(updated.estimatedAudienceCount === null ? '预估暂不可用，请稍后重试。' : '已重新预估当前版本人群。')
    await loadDrafts()
  } catch (error) {
    reportError(error)
    await loadDrafts()
  } finally {
    busyDraftId.value = null
  }
}

/**
 * 提交当前版本供主管审批；重复点击由 busy 状态与服务端幂等共同保护。
 */
const submitDraft = async (item: CampaignDraft) => {
  if (busyDraftId.value !== null) return
  try {
    await ElMessageBox.confirm(
      '提交后当前版本将进入主管审批，审批通过前不会执行；再次修改会生成新版本并使本次提交失效。',
      '提交审批',
      { confirmButtonText: '提交审批', cancelButtonText: '返回检查' },
    )
  } catch { return }
  busyDraftId.value = item.draftId
  try {
    await submitCampaignDraft(item.draftId)
    ElMessage.success(item.approvalStatus === 'PENDING' ? '该版本已在审批中。' : '已提交审批，等待主管处理。')
    await loadDrafts()
  } catch (error) {
    reportError(error)
    await loadDrafts()
  } finally {
    busyDraftId.value = null
  }
}

/**
 * 审批人批准当前业务版本；批准与激活由 Java 在同一事务内完成。
 */
const approveDraft = async (item: CampaignDraft) => {
  if (!item.campaignId || busyDraftId.value !== null) return
  try {
    await ElMessageBox.confirm('批准后当前版本将立即激活，实际执行以调度记录为准。', '批准并激活', { confirmButtonText: '批准并激活', cancelButtonText: '取消' })
  } catch { return }
  busyDraftId.value = item.draftId
  try {
    await decideCampaign(item.campaignId, item.revision ?? 1, true, '核对通过')
    ElMessage.success('已批准并激活，等待计划时间执行。')
    await loadDrafts()
  } catch (error) {
    reportError(error)
    await loadDrafts()
  } finally {
    busyDraftId.value = null
  }
}

/**
 * 审批人驳回当前版本，必须填写驳回原因；驳回后该版本不能再次批准，需修改生成新版本。
 */
const rejectDraft = async (item: CampaignDraft) => {
  if (!item.campaignId || busyDraftId.value !== null) return
  let reason = ''
  try {
    const result = await ElMessageBox.prompt('请填写驳回原因，运营需修改方案后重新提交审批。', '驳回方案', {
      confirmButtonText: '确认驳回',
      cancelButtonText: '取消',
      inputValidator: (value: string) => (value && value.trim().length > 0 && value.trim().length <= 256) || '请填写 1-256 字的驳回原因',
    })
    reason = result.value.trim()
  } catch { return }
  busyDraftId.value = item.draftId
  try {
    await decideCampaign(item.campaignId, item.revision ?? 1, false, reason)
    ElMessage.success('已驳回当前版本。')
    await loadDrafts()
  } catch (error) {
    reportError(error)
    await loadDrafts()
  } finally {
    busyDraftId.value = null
  }
}

/**
 * 让审批人打开已提交方案所属活动的详情继续查看。
 */
const openDraftCampaign = (item: CampaignDraft) => {
  if (item.campaignId) router.push(`/campaigns/${item.campaignId}`)
}

onMounted(() => { void loadCampaigns() })
</script>

<template>
  <div class="page-heading">
    <h1>营销活动</h1>
  </div>

  <el-radio-group class="campaign-tabs" aria-label="活动工作台" :model-value="tab" @update:model-value="switchTab">
    <el-radio-button value="campaigns">活动列表</el-radio-button>
    <el-radio-button value="drafts">{{ isReviewer ? '草稿与审批' : '我的方案草稿' }}</el-radio-button>
  </el-radio-group>

  <div v-if="tab === 'campaigns'" class="campaign-toolbar filter-row">
    <el-input v-model="keyword" class="campaign-search" aria-label="活动名称" clearable placeholder="搜索活动名称" :prefix-icon="Search" @keyup.enter="filter" @clear="filter" />
    <el-select v-model="status" class="campaign-filter" aria-label="活动状态" clearable placeholder="全部状态" @change="filter">
      <el-option label="已激活" value="ACTIVE" /><el-option label="未激活" value="DRAFT" /><el-option label="已暂停" value="PAUSED" /><el-option label="已结束" value="CLOSED" /><el-option label="已取消" value="CANCELLED" />
    </el-select>
    <button class="secondary-button" @click="filter"><el-icon><Filter /></el-icon>筛选</button>
    <button class="secondary-button campaign-refresh" :disabled="loading" @click="loadCampaigns"><el-icon><Refresh /></el-icon>刷新</button>
    <span class="campaign-count" role="status">共 {{ formatNumber(result.total) }} 个活动</span>
  </div>
  <div v-else class="campaign-toolbar draft-toolbar">
    <p class="muted">修改关键配置会生成新版本并使旧审批失效。已开始执行的活动需复制为新方案。</p>
    <button class="secondary-button" :disabled="draftsLoading" @click="loadDrafts"><el-icon><Refresh /></el-icon>刷新</button>
  </div>

  <section class="panel table-panel">
    <template v-if="tab === 'campaigns'">
      <div v-loading="loading" class="table-scroll">
        <el-table v-if="result.items.length" class="campaign-table" :data="result.items" row-key="id" @row-click="openCampaignRow">
          <el-table-column label="活动" min-width="190">
            <template #default="{ row }"><strong class="campaign-name">{{ row.name }}</strong><small class="row-note">#{{ row.id }} · {{ businessLabel(row.triggerType) }} · {{ businessLabel(row.channel) }}</small></template>
          </el-table-column>
          <el-table-column label="状态" width="165"><template #default="scope"><StatusTag :status="campaignState(scope.row, now)" /></template></el-table-column>
          <el-table-column label="计划执行（上海）" width="152"><template #default="{ row }">{{ row.triggerType === 'SCHEDULED' ? formatDateTime(row.startTime) : '—' }}</template></el-table-column>
          <el-table-column label="发送尝试任务" width="104" align="right"><template #default="scope">{{ formatNumber(scope.row.sent) }}</template></el-table-column>
          <el-table-column label="成功发送任务" width="104" align="right"><template #default="scope">{{ formatNumber(scope.row.delivered) }}</template></el-table-column>
          <el-table-column label="点击人数" width="82" align="right"><template #default="scope">{{ formatNumber(scope.row.clicked) }}</template></el-table-column>
          <el-table-column label="点击率" width="78" align="right"><template #default="scope">{{ scope.row.delivered ? formatPercent(scope.row.clickRate, 2) : '—' }}</template></el-table-column>
          <el-table-column label="点击后归因转化率" width="132" align="right"><template #default="scope">{{ scope.row.clicked ? formatPercent(scope.row.conversionRate, 2) : '—' }}</template></el-table-column>
          <el-table-column label="操作" width="52"><template #default="scope"><button class="text-button" :aria-label="`打开 ${scope.row.name}`" @click.stop="openCampaign(scope.row.id)">打开</button></template></el-table-column>
        </el-table>
        <div v-else class="empty-state"><span>暂无符合条件的活动</span></div>
      </div>
      <div class="pagination-row"><el-pagination background layout="prev, pager, next" :current-page="page" :page-size="pageSize" :total="result.total" @current-change="changePage" /></div>
    </template>

    <template v-else>
      <div v-loading="draftsLoading" class="table-scroll">
        <el-table v-if="drafts.length" class="draft-table" :data="drafts" row-key="draftId">
          <el-table-column label="方案" min-width="208">
            <template #default="{ row }">
              <button type="button" class="text-button draft-name" :aria-label="`方案详情：${row.dsl.campaignName}`" @click="draftReviewId = row.draftId">{{ row.dsl.campaignName }}</button>
            </template>
          </el-table-column>
          <el-table-column label="版本" width="64"><template #default="{ row }">v{{ row.revision ?? 1 }}</template></el-table-column>
          <el-table-column label="审批状态" width="105">
            <template #default="scope">
              <span class="status-tag" :class="scope.row.current === false ? 'neutral' : approvalTone(scope.row.approvalStatus)">{{ draftStatusLabel(scope.row, now) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="预估人数" width="94" align="right">
            <template #default="{ row }">{{ row.estimatedAudienceCount == null ? '未知' : formatNumber(row.estimatedAudienceCount) }}</template>
          </el-table-column>
          <el-table-column label="计划执行（上海）" width="154">
            <template #default="{ row }">{{ formatDateTime(row.dsl.schedule.sendAt) }}</template>
          </el-table-column>
          <el-table-column label="渠道" width="80"><template #default="{ row }">{{ businessLabel(row.dsl.channel) }}</template></el-table-column>
          <el-table-column label="操作" width="240">
            <template #default="scope">
              <div class="draft-actions">
                <template v-if="!isReviewer">
                  <button v-if="scope.row.own && scope.row.current !== false && !isDraftExpired(scope.row, now) && !scope.row.approvalStatus" class="text-button" :disabled="busyDraftId === scope.row.draftId" @click="openEdit(scope.row)">修改方案</button>
                  <button v-if="scope.row.own && scope.row.current !== false && !isDraftExpired(scope.row, now) && !scope.row.approvalStatus" class="text-button" :disabled="busyDraftId === scope.row.draftId" @click="rePreview(scope.row)">重新预估</button>
                  <button v-if="scope.row.own && scope.row.current !== false && !isDraftExpired(scope.row, now) && !scope.row.approvalStatus && scope.row.status === 'VALIDATED' && !scope.row.campaignId" class="primary-button" :disabled="busyDraftId === scope.row.draftId" @click="submitDraft(scope.row)">提交审批</button>
                  <button v-if="scope.row.own && scope.row.current !== false && !isDraftExpired(scope.row, now) && (scope.row.campaignId || scope.row.approvalStatus === 'REJECTED' || scope.row.approvalStatus === 'APPROVED' || scope.row.approvalStatus === 'PENDING')" class="text-button" :disabled="busyDraftId === scope.row.draftId" @click="openEdit(scope.row)">修改并生成新版本</button>
                  <button v-if="scope.row.campaignId" class="text-button" @click="openDraftCampaign(scope.row)">查看活动</button>
                </template>
                <template v-else>
                  <button v-if="scope.row.approvalStatus === 'PENDING' && scope.row.current !== false && scope.row.campaignStatus === 'DRAFT'" class="primary-button" :disabled="busyDraftId === scope.row.draftId" @click="approveDraft(scope.row)">批准</button>
                  <button v-if="scope.row.approvalStatus === 'PENDING' && scope.row.current !== false && scope.row.campaignStatus === 'DRAFT'" class="text-button" :disabled="busyDraftId === scope.row.draftId" @click="rejectDraft(scope.row)">驳回</button>
                  <button v-if="scope.row.campaignId" class="text-button" @click="openDraftCampaign(scope.row)">查看活动</button>
                </template>
              </div>
            </template>
          </el-table-column>
        </el-table>
        <div v-else class="empty-state"><span>{{ isReviewer ? '暂无待审批或已提交的方案' : '暂无方案草稿，可在增长调查中生成方案后创建草稿' }}</span></div>
      </div>
    </template>
  </section>

  <el-drawer :model-value="draftReviewId !== null" title="方案详情" size="min(540px, 100vw)" @close="draftReviewId = null">
    <div v-if="reviewDraft" class="draft-review">
      <header class="draft-review-heading">
        <h2>{{ reviewDraft.dsl.campaignName }}</h2>
        <span class="status-tag" :class="reviewDraft.current === false ? 'neutral' : approvalTone(reviewDraft.approvalStatus)">{{ draftStatusLabel(reviewDraft, now) }}</span>
      </header>
      <dl class="draft-review-facts">
        <div><dt>草稿编号</dt><dd>#{{ reviewDraft.draftId }} · v{{ reviewDraft.revision ?? 1 }}</dd></div>
        <div><dt>关联活动</dt><dd>{{ reviewDraft.campaignId ? `#${reviewDraft.campaignId}` : '未关联' }}</dd></div>
        <div><dt>方案目标</dt><dd>{{ businessLabel(reviewDraft.dsl.objective) }}</dd></div>
        <div><dt>触达渠道</dt><dd>{{ businessLabel(reviewDraft.dsl.channel) }}</dd></div>
        <div><dt>计划执行（上海）</dt><dd>{{ formatDateTime(reviewDraft.dsl.schedule.sendAt) }}</dd></div>
        <div><dt>草稿有效期（上海）</dt><dd>{{ formatDateTime(reviewDraft.expiresAt) }}</dd></div>
        <div><dt>预估人数</dt><dd>{{ reviewDraft.estimatedAudienceCount == null ? '未知' : formatNumber(reviewDraft.estimatedAudienceCount) }}</dd></div>
        <div><dt>预估时间（上海）</dt><dd>{{ formatDateTime(reviewDraft.previewAt) }}</dd></div>
        <div><dt>预估数据版本</dt><dd>{{ reviewDraft.dataVersion || '未知' }}</dd></div>
      </dl>
      <section>
        <h3>目标人群</h3>
        <p>账号启用 · {{ reviewDraft.dsl.audience.logic === 'AND' ? '同时满足以下条件' : '满足以下任一条件' }}</p>
        <ul><li v-for="(condition, index) in reviewDraft.dsl.audience.conditions" :key="index">{{ conditionText(condition) }}</li></ul>
      </section>
      <section><h3>触达文案</h3><p>{{ reviewDraft.dsl.messageContent || (reviewDraft.campaignId ? '见活动详情' : '未填写') }}</p></section>
      <section><h3>频控</h3><p>{{ frequencyLabel(reviewDraft.dsl.frequencyCap) }}</p></section>
      <section>
        <h3>优惠事实</h3>
        <p v-if="!reviewDraft.dsl.promotionFacts?.length">无优惠承诺</p>
        <ul v-else>
          <li v-for="(fact, index) in reviewDraft.dsl.promotionFacts" :key="index">
            {{ fact.description || fact.type }}<template v-if="fact.threshold != null"> · 门槛 {{ fact.threshold }}</template><template v-if="fact.discount != null"> · 优惠 {{ fact.discount }}</template>
          </li>
        </ul>
      </section>
      <section v-if="reviewDraft.reviewReason"><h3>审批说明</h3><p>{{ reviewDraft.reviewReason }}</p></section>
      <el-alert v-for="warning in reviewDraft.warnings" :key="warning" :title="warning" type="warning" :closable="false" show-icon />
      <el-alert v-for="error in reviewDraft.errors" :key="error" :title="error" type="error" :closable="false" show-icon />
    </div>
    <p v-else>该版本已不在当前列表，请刷新后再查看。</p>
  </el-drawer>

  <el-dialog v-model="editVisible" title="修改方案（生成新版本）" width="min(560px, 94vw)">
    <form class="edit-draft" @submit.prevent="saveEdit">
      <label for="draft-name">方案名称</label>
      <input id="draft-name" v-model="editForm.campaignName" maxlength="128" placeholder="例如：澄露护肤定时召回" />
      <template v-if="editableMinimum">
        <label for="draft-active-days">近 7 天最少活跃天数（2-7）</label>
        <input id="draft-active-days" v-model.number="editForm.activeDays" type="number" min="2" max="7" step="1" />
      </template>
      <p v-if="editTarget" class="muted">原人群条件 {{ audienceText(editTarget.dsl) }} · 渠道 {{ businessLabel(editTarget.dsl.channel) }}</p>
      <template v-if="!hasPromotion">
        <label for="draft-message">触达文案（仅限已核准的无优惠提醒）</label>
        <select id="draft-message" v-model="editForm.messageContent">
          <option v-for="text in REMINDERS" :key="text" :value="text">{{ text }}</option>
        </select>
      </template>
      <label for="draft-send-at">计划执行时间（上海）</label>
      <input id="draft-send-at" v-model="editForm.sendAt" type="datetime-local" />
      <p class="muted">修改后将重新校验并预估人群，原版本审批授权立即失效，需要重新提交审批。</p>
      <div class="form-actions">
        <button type="button" class="secondary-button" :disabled="busyDraftId !== null" @click="editVisible = false">返回</button>
        <button type="submit" class="primary-button" :disabled="busyDraftId !== null">保存为新版本</button>
      </div>
    </form>
  </el-dialog>
</template>

<style scoped>
.campaign-tabs { display: flex; width: 100%; gap: 14px; border-bottom: 1px solid var(--pf-border); }
.campaign-tabs :deep(.el-radio-button .el-radio-button__inner) { padding: 10px 8px; color: var(--pf-muted); border: 0; border-bottom: 2px solid transparent; border-radius: 0; background: transparent; }
.campaign-tabs :deep(.el-radio-button.is-active .el-radio-button__inner) { color: var(--pf-primary); border-color: var(--pf-primary); background: transparent; box-shadow: none; font-weight: 650; }
.campaign-toolbar { padding: 12px 0; }
.campaign-search { width: min(260px, 100%); }
.campaign-filter { width: 138px; }
.campaign-toolbar :deep(.el-input__wrapper), .campaign-toolbar :deep(.el-select__wrapper) { min-height: 36px; }
.campaign-refresh { margin-inline-start: auto; }
.campaign-count { color: var(--pf-muted); }
.draft-toolbar { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 8px 16px; }
.draft-toolbar p { margin: 0; font-size: 14px; }
.campaign-table :deep(.cell), .draft-table :deep(.cell) { padding-inline: 8px; }
.campaign-table :deep(.el-table__row) { cursor: pointer; }
.campaign-table :deep(.status-tag) { gap: 5px; padding: 0; background: transparent; line-height: 1.5; }
.campaign-table :deep(.status-tag)::before { width: 7px; height: 7px; flex: 0 0 7px; border-radius: 50%; background: currentColor; content: ''; }
.draft-name { justify-content: flex-start; min-height: 28px; text-align: left; overflow-wrap: anywhere; }
.draft-actions { gap: 4px 12px; }
.draft-review { display: grid; gap: 14px; }
.draft-review-heading { display: flex; flex-wrap: wrap; gap: 6px 10px; align-items: center; }
.draft-review h2, .draft-review h3 { margin: 0; overflow-wrap: anywhere; }
.draft-review h2 { font-size: 18px; }
.draft-review h3 { font-size: 14px; }
.draft-review p, .draft-review ul { margin: 3px 0 0; overflow-wrap: anywhere; }
.draft-review ul { padding-left: 20px; }
.draft-review section { padding-top: 10px; border-top: 1px solid var(--pf-border); }
.draft-review-facts { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px 12px; margin: 0; }
.draft-review-facts dt { color: var(--pf-muted); }
.draft-review-facts dd { margin: 0; overflow-wrap: anywhere; }
.edit-draft .form-actions { flex-wrap: wrap; }
@media (max-width: 760px) {
  .campaign-search { width: 100%; }
  .campaign-filter { width: 118px; }
  .campaign-toolbar .secondary-button { padding-inline: 8px; }
  .campaign-count { width: 100%; }
}
</style>
