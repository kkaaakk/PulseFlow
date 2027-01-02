<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ArrowLeft, Calendar, DataAnalysis, Message, Promotion, User } from '@element-plus/icons-vue'

import { decideCampaign, getCampaign, getCampaignDeliveryTrend } from '@/api/campaigns'
import StatusTag from '@/components/StatusTag.vue'
import TrendChart from '@/components/TrendChart.vue'
import { useAuthStore } from '@/stores/auth'
import type { CampaignDetail as CampaignDetailData, TrendPoint } from '@/types/api'
import { businessLabel, formatDateTime, formatNumber, formatPercent } from '@/utils/format'
import { approvalLabel, approvalTone, campaignState } from '@/utils/status'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const loading = ref(true)
const deciding = ref(false)
const detail = ref<CampaignDetailData>()
const deliveryTrend = ref<TrendPoint[]>([])
const campaignId = computed(() => Number(route.params.id))
const campaign = computed(() => detail.value?.campaign)
const isReviewer = computed(() => auth.session?.role === 'ADMIN')
const canDecide = computed(() => isReviewer.value && campaign.value?.status === 'DRAFT'
  && campaign.value?.approvalStatus === 'PENDING' && campaign.value?.businessVersion != null
  && campaign.value?.approvedVersion == null && campaign.value?.sourceDraftId != null)

/**
 * 并行加载路由中 Campaign 的详情与触达趋势，统一处理错误与加载状态。
 */
const load = async () => {
  const id = campaignId.value
  loading.value = true
  detail.value = undefined
  try {
    const [campaignResult, trendResult] = await Promise.all([getCampaign(id), getCampaignDeliveryTrend(id)])
    if (id !== campaignId.value) return
    detail.value = campaignResult
    deliveryTrend.value = trendResult
  } catch (error) {
    if (id !== campaignId.value) return
    const status = (error as { response?: { status?: number } })?.response?.status
    ElMessage.error(status === 404 ? '活动不存在或无权访问。' : '活动详情加载失败，请稍后重试。')
  } finally {
    if (id === campaignId.value) loading.value = false
  }
}

/**
 * 按规则名称寻找配置并序列化为 JSON；规则或配置不可用时返回缺失占位符。
 */
const configValue = (config: unknown) => {
  return typeof config === 'object' && config !== null ? JSON.stringify(config) : '—'
}

/**
 * 审批人对当前待审业务版本批准或驳回；409 表示版本已变化，提示刷新。
 */
const decide = async (approve: boolean) => {
  const shown = campaign.value
  if (!shown || shown.businessVersion == null || deciding.value) return
  let reason = ''
  if (approve) {
    try {
      await ElMessageBox.confirm('批准后当前版本将立即激活，实际执行以调度记录为准。', '批准并激活', { confirmButtonText: '批准并激活', cancelButtonText: '取消' })
    } catch { return }
  } else {
    try {
      const result = await ElMessageBox.prompt('请填写驳回原因（1-256 字）。', '驳回当前版本', {
        confirmButtonText: '确认驳回',
        cancelButtonText: '取消',
        inputValidator: (value: string) => (value && value.trim().length > 0 && value.trim().length <= 256) || '请填写 1-256 字的驳回原因',
      })
      reason = result.value.trim()
    } catch { return }
  }
  if (shown !== campaign.value || deciding.value) return
  deciding.value = true
  try {
    const result = await decideCampaign(shown.id, shown.businessVersion, approve, approve ? '核对通过' : reason)
    ElMessage.success(result.approvalStatus === 'APPROVED' ? '已批准并激活。' : '已驳回当前版本。')
    await load()
  } catch (error) {
    const status = (error as { response?: { status?: number } })?.response?.status
    if (status === 409) ElMessage.error('审批状态或版本已变化，已重新加载，请核对后再操作。')
    else if (status === 403) ElMessage.error('当前账号无权执行审批。')
    else ElMessage.error('审批操作未完成，请稍后重试。')
    await load()
  } finally {
    deciding.value = false
  }
}

watch(campaignId, load, { immediate: true })
</script>

<template>
  <div v-if="loading" class="panel empty-state">正在加载活动详情…</div>
  <template v-else-if="campaign && detail">
    <div class="page-heading">
      <div>
        <button class="text-button" @click="router.push('/campaigns')"><el-icon><ArrowLeft /></el-icon>返回活动工作台</button>
        <div class="detail-header" style="margin-top: 16px">
          <div>
            <h1 class="detail-title">{{ campaign.name }}</h1>
            <div class="detail-meta">
              <span>活动 #{{ campaign.id }}</span><span>创建于 {{ formatDateTime(campaign.createdAt) }}</span>
              <span>创建人 <strong>{{ campaign.createdBy ?? '历史记录' }}</strong></span>
              <span>渠道 <strong>{{ businessLabel(campaign.channel) }}</strong></span>
              <span v-if="campaign.businessVersion != null">业务版本 <strong>v{{ campaign.businessVersion }}</strong></span>
            </div>
          </div>
          <div class="detail-statuses">
            <span v-if="campaign.approvalStatus" class="status-tag" :class="approvalTone(campaign.approvalStatus)">{{ approvalLabel[campaign.approvalStatus] ?? campaign.approvalStatus }}</span>
            <StatusTag :status="campaignState(campaign)" />
          </div>
        </div>
      </div>
      <div class="page-actions">
        <button v-if="canDecide" class="primary-button" :disabled="deciding" @click="decide(true)">批准并激活</button>
        <button v-if="canDecide" class="secondary-button" :disabled="deciding" @click="decide(false)">驳回</button>
        <button class="secondary-button" @click="router.push(`/deliveries?campaignId=${campaign.id}`)">查看触达</button>
      </div>
    </div>

    <div class="detail-kpis">
      <div class="detail-kpi"><div class="detail-kpi-label">初始预估人数</div><div class="detail-kpi-value">{{ detail.audience.estimatedCount === null ? '未知' : formatNumber(detail.audience.estimatedCount) }}</div><div class="muted">预估时间 {{ formatDateTime(detail.audience.previewAt) }}</div></div>
      <div class="detail-kpi"><div class="detail-kpi-label">发送尝试任务数</div><div class="detail-kpi-value">{{ formatNumber(detail.deliverySummary.sent) }}</div></div>
      <div class="detail-kpi"><div class="detail-kpi-label">成功发送任务数</div><div class="detail-kpi-value">{{ formatNumber(detail.deliverySummary.delivered) }}</div></div>
      <div class="detail-kpi"><div class="detail-kpi-label">有效点击人数</div><div class="detail-kpi-value">{{ formatNumber(detail.deliverySummary.clicked) }}</div></div>
      <div class="detail-kpi"><div class="detail-kpi-label">归因转化人数</div><div class="detail-kpi-value">{{ formatNumber(detail.deliverySummary.converted) }}</div></div>
    </div>

    <div class="detail-grid campaign-detail-grid">
      <div class="detail-main">
        <section class="panel">
          <div class="panel-header"><h2 class="panel-title">触达表现</h2><span class="chart-legend">成功发送趋势</span></div>
          <div class="chart-wrap"><TrendChart :points="deliveryTrend" /></div>
          <div class="delivery-rates">
            <span>发送成功率 <strong style="color:var(--pf-ink)">{{ detail.deliverySummary.sent ? formatPercent(detail.deliverySummary.deliveryRate, 2) : '—' }}</strong></span>
            <span>点击率 <strong style="color:var(--pf-ink)">{{ detail.deliverySummary.delivered ? formatPercent(detail.deliverySummary.clickRate, 2) : '—' }}</strong></span>
            <span>点击后归因转化率 <strong style="color:var(--pf-ink)">{{ detail.deliverySummary.clicked ? formatPercent(detail.deliverySummary.conversionRate, 2) : '—' }}</strong></span>
          </div>
          <p class="muted" style="padding:0 18px 16px">发送成功率 = 成功发送 / 发送尝试；点击率 = 有效点击人数 / 成功发送；点击后归因转化率 = 归因转化人数 / 有效点击人数。成功发送不代表用户已阅读。分母为零时不解读比率，未执行的活动不评价效果。</p>
        </section>
        <section class="panel">
          <div class="panel-header"><h2 class="panel-title">人群规则</h2><span class="panel-subtitle">{{ businessLabel(detail.audience.calculationMode) }}</span></div>
          <div class="panel-body">
            <p v-if="campaign.triggerType === 'SCHEDULED'" class="panel-subtitle">定时召回基础条件：账号启用 · 近 7 天活跃至少 2 天 · 近 30 天支付订单为 0。另需满足下列启用规则。</p>
            <p v-if="campaign.triggerType === 'DELAYED'" class="panel-subtitle">加购后等待 {{ campaign.delaySeconds ?? '—' }} 秒，到期时商品仍在购物车才触达。</p>
            <div v-if="detail.rules.length" class="rule-list">
              <div v-for="rule in detail.rules" :key="rule.id" class="rule-row">
                <div><div class="rule-code">{{ rule.name }}</div><div class="rule-type">{{ businessLabel(rule.type) }} · {{ configValue(rule.config) }}</div></div>
                <StatusTag :status="rule.enabled ? 'VALIDATED' : 'PAUSED'" :label="rule.enabled ? '启用' : '停用'" />
              </div>
            </div>
            <div v-else-if="campaign.triggerType === 'EVENT'" class="empty-state">暂无额外规则</div>
          </div>
        </section>
        <section class="panel">
          <div class="panel-header"><h2 class="panel-title">归因</h2><span class="panel-subtitle">Last-Touch · 归因结果不等同于真实增量</span></div>
          <div class="panel-body attribution-metrics">
            <div><div class="field-label">归因转化人数</div><div class="profile-metric-value">{{ formatNumber(detail.attributionSummary.convertedUsers) }}</div></div>
            <div><div class="field-label">归因记录数</div><div class="profile-metric-value">{{ formatNumber(detail.attributionSummary.attributionRecords) }}</div></div>
            <div><div class="field-label">模型</div><div class="profile-metric-value" style="font-size:15px">{{ businessLabel(detail.attributionSummary.model) }}</div></div>
            <div><div class="field-label">窗口</div><div class="profile-metric-value" style="font-size:15px">{{ detail.attributionSummary.windowHours }} 小时</div></div>
          </div>
        </section>
      </div>

      <aside class="detail-side">
        <section class="panel">
          <div class="panel-header"><h2 class="panel-title">活动设置</h2></div>
          <div class="panel-body">
            <div class="setting-row"><span class="field-label"><el-icon><Calendar /></el-icon> 触发</span><strong>{{ businessLabel(campaign.triggerType) }}</strong></div>
            <div class="setting-row"><span class="field-label"><el-icon><Message /></el-icon> 渠道</span><strong>{{ businessLabel(campaign.channel) }}</strong></div>
            <div class="setting-row"><span class="field-label">触达文案</span><strong>{{ campaign.messageTemplate || '—' }}</strong></div>
            <div class="setting-row"><span class="field-label"><el-icon><User /></el-icon> 上海自然日跨活动上限</span><strong>{{ campaign.userDailyLimit ?? '—' }} 次 / 账号</strong></div>
            <div class="setting-row"><span class="field-label"><el-icon><Promotion /></el-icon> 活动上限</span><strong>{{ campaign.campaignWeeklyLimit ?? '—' }} 次 / 账号</strong></div>
            <p class="panel-subtitle">日计数按上海自然日跨活动共享，以当前活动门槛判断。活动计数按账号独立计算，每次新预占后续期 7 天。预占不等于发送成功。</p>
            <div class="setting-row"><span class="field-label"><el-icon><DataAnalysis /></el-icon> 预估数据版本</span><strong>{{ detail.audience.dataVersion || '—' }}</strong></div>
            <div class="setting-row"><span class="field-label">计划执行（上海）</span><strong>{{ formatDateTime(campaign.startTime) }}</strong></div>
            <div class="setting-row"><span class="field-label">执行截止（上海）</span><strong>{{ formatDateTime(campaign.endTime) }}</strong></div>
          </div>
        </section>
        <section v-if="campaign.progress" class="panel">
          <div class="panel-header"><h2 class="panel-title">执行情况</h2></div>
          <div class="panel-body">
            <div class="setting-row"><span class="field-label">最近批次</span><strong>{{ businessLabel(campaign.progress.executionStatus) }}</strong></div>
            <div class="setting-row"><span class="field-label">已创建任务</span><strong>{{ campaign.progress.taskCount }}</strong></div>
            <div class="setting-row"><span class="field-label">未完成任务</span><strong>{{ campaign.progress.openTaskCount }}</strong></div>
          </div>
        </section>
        <section v-if="campaign.sourceDraftId != null" class="panel">
          <div class="panel-header"><h2 class="panel-title">审批信息</h2><span class="status-tag" :class="approvalTone(campaign.approvalStatus)">{{ campaign.approvalStatus ? (approvalLabel[campaign.approvalStatus] ?? campaign.approvalStatus) : '未提交' }}</span></div>
          <div class="panel-body">
            <div class="setting-row"><span class="field-label">业务版本</span><strong>v{{ campaign.businessVersion ?? '—' }}</strong></div>
            <div class="setting-row"><span class="field-label">已批准版本</span><strong>{{ campaign.approvedVersion != null ? `v${campaign.approvedVersion}` : '尚未批准' }}</strong></div>
            <div class="setting-row"><span class="field-label">审批人</span><strong>{{ campaign.reviewedBy ?? '—' }}</strong></div>
            <div class="setting-row"><span class="field-label">审批时间</span><strong>{{ formatDateTime(campaign.reviewedAt) }}</strong></div>
            <div class="setting-row"><span class="field-label">审批说明</span><strong>{{ campaign.reviewReason || '—' }}</strong></div>
            <p v-if="campaign.approvalStatus === 'PENDING'" class="muted">待审批版本尚未授权执行，需由有审批权限的人员在后台批准后才会激活。</p>
            <p v-else-if="campaign.approvalStatus === 'REJECTED'" class="muted">该版本已驳回，不会执行；请修改方案生成新版本并重新提交审批。</p>
          </div>
        </section>
      </aside>
    </div>
  </template>
</template>

<style scoped>
.detail-statuses, .delivery-rates { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 16px; }
.campaign-detail-grid { margin-top: var(--pf-gap); }
.delivery-rates { padding: 0 16px 12px; color: var(--pf-muted); }
.attribution-metrics { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 12px; }
@media (max-width: 760px) { .attribution-metrics { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
</style>
