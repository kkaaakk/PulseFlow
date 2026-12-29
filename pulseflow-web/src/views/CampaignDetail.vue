<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ArrowLeft, Calendar, DataAnalysis, Message, Promotion, User } from '@element-plus/icons-vue'

import { decideCampaign, getCampaign, getCampaignDeliveryTrend } from '@/api/campaigns'
import StatusTag from '@/components/StatusTag.vue'
import TrendChart from '@/components/TrendChart.vue'
import { useAuthStore } from '@/stores/auth'
import type { CampaignDetail as CampaignDetailData, TrendPoint } from '@/types/api'
import { formatDateTime, formatNumber, formatPercent } from '@/utils/format'
import { approvalLabel, approvalTone } from '@/utils/status'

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
  loading.value = true
  try {
    const [campaignResult, trendResult] = await Promise.all([getCampaign(campaignId.value), getCampaignDeliveryTrend(campaignId.value)])
    detail.value = campaignResult
    deliveryTrend.value = trendResult
  } catch (error) {
    const status = (error as { response?: { status?: number } })?.response?.status
    ElMessage.error(status === 404 ? '活动不存在或无权访问。' : '活动详情加载失败，请稍后重试。')
  } finally {
    loading.value = false
  }
}

/**
 * 按规则名称寻找配置并序列化为 JSON；规则或配置不可用时返回缺失占位符。
 */
const configValue = (key: string) => {
  const config = detail.value?.rules.find((rule) => rule.name === key)?.config
  return typeof config === 'object' && config !== null ? JSON.stringify(config) : '—'
}

/**
 * 从规则配置中读取阈值，用于展示可读的人群条件；缺失时回退到默认召回条件。
 */
const ruleThreshold = (name: string): number | null => {
  const config = detail.value?.rules.find((rule) => rule.name === name)?.config
  if (typeof config !== 'object' || config === null) return null
  const raw = (config as Record<string, unknown>).threshold
  return typeof raw === 'number' ? raw : null
}
const audienceRuleText = computed(() => {
  const activeDays = ruleThreshold('activeDays7d') ?? 2
  return `账号启用 · 近 7 天活跃至少 ${activeDays} 天 · 近 30 天支付订单为 0`
})

/**
 * 审批人对当前待审业务版本批准或驳回；409 表示版本已变化，提示刷新。
 */
const decide = async (approve: boolean) => {
  if (!campaign.value || campaign.value.businessVersion == null || deciding.value) return
  let reason = ''
  if (approve) {
    try {
      await ElMessageBox.confirm('批准后活动将立即激活并在计划时间执行；批准绑定当前业务版本。', '批准并激活', { confirmButtonText: '批准并激活', cancelButtonText: '取消' })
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
  deciding.value = true
  try {
    const result = await decideCampaign(campaign.value.id, campaign.value.businessVersion, approve, approve ? '核对通过' : reason)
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

onMounted(load)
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
              <span>创建于 {{ formatDateTime(campaign.createdAt) }}</span>
              <span>创建人 <strong>{{ campaign.createdBy ?? 'Legacy' }}</strong></span>
              <span>渠道 <strong>{{ campaign.channel }}</strong></span>
              <span v-if="campaign.businessVersion != null">业务版本 <strong>v{{ campaign.businessVersion }}</strong></span>
            </div>
          </div>
          <div style="display:flex;gap:8px;align-items:center">
            <span v-if="campaign.approvalStatus" class="status-tag" :class="approvalTone(campaign.approvalStatus)">{{ approvalLabel[campaign.approvalStatus] ?? campaign.approvalStatus }}</span>
            <StatusTag :status="campaign.status" />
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
      <div class="detail-kpi"><div class="detail-kpi-label">发送尝试</div><div class="detail-kpi-value">{{ formatNumber(detail.deliverySummary.sent) }}</div></div>
      <div class="detail-kpi"><div class="detail-kpi-label">成功发送</div><div class="detail-kpi-value">{{ formatNumber(detail.deliverySummary.delivered) }}</div></div>
      <div class="detail-kpi"><div class="detail-kpi-label">有效点击人数</div><div class="detail-kpi-value">{{ formatNumber(detail.deliverySummary.clicked) }}</div></div>
      <div class="detail-kpi"><div class="detail-kpi-label">归因转化人数</div><div class="detail-kpi-value">{{ formatNumber(detail.deliverySummary.converted) }}</div></div>
    </div>

    <div class="detail-grid" style="margin-top: 18px">
      <div class="detail-main">
        <section class="panel">
          <div class="panel-header"><h2 class="panel-title">触达表现</h2><span class="chart-legend">成功发送趋势</span></div>
          <div class="chart-wrap"><TrendChart :points="deliveryTrend" /></div>
          <div style="display:flex;gap:28px;padding:0 18px 18px;color:var(--pf-muted);font-size:12px;flex-wrap:wrap">
            <span>发送成功率 <strong style="color:var(--pf-ink)">{{ formatPercent(detail.deliverySummary.deliveryRate) }}</strong></span>
            <span>点击率 <strong style="color:var(--pf-ink)">{{ formatPercent(detail.deliverySummary.clickRate) }}</strong></span>
            <span>点击后归因转化率 <strong style="color:var(--pf-ink)">{{ formatPercent(detail.deliverySummary.conversionRate) }}</strong></span>
          </div>
          <p class="muted" style="padding:0 18px 16px">发送成功率 = 成功发送 / 发送尝试；点击率 = 有效点击人数 / 成功发送；点击后归因转化率 = 归因转化人数 / 有效点击人数。成功发送不代表用户已阅读。</p>
        </section>
        <section class="panel">
          <div class="panel-header"><h2 class="panel-title">人群规则</h2><span class="panel-subtitle">{{ detail.audience.calculationMode || 'AUTHORITATIVE' }}</span></div>
          <div class="panel-body">
            <p v-if="campaign.triggerType === 'SCHEDULED'" class="panel-subtitle">{{ audienceRuleText }}</p>
            <p v-if="campaign.triggerType === 'DELAYED'" class="panel-subtitle">加购后等待 {{ campaign.delaySeconds ?? '—' }} 秒，到期时商品仍在购物车才触达。</p>
            <div v-if="detail.rules.length" class="rule-list">
              <div v-for="rule in detail.rules" :key="rule.id" class="rule-row">
                <div><div class="rule-code">{{ rule.name }}</div><div class="rule-type">{{ rule.type }} · {{ configValue(rule.name) }}</div></div>
                <StatusTag :status="rule.enabled ? 'VALIDATED' : 'PAUSED'" :label="rule.enabled ? '启用' : '停用'" />
              </div>
            </div>
            <div v-else-if="campaign.triggerType === 'EVENT'" class="empty-state">暂无额外规则</div>
          </div>
        </section>
        <section class="panel">
          <div class="panel-header"><h2 class="panel-title">归因</h2><span class="panel-subtitle">Last-Touch · 归因结果不等同于真实增量</span></div>
          <div class="panel-body" style="display:grid;grid-template-columns:repeat(4,1fr);gap:18px">
            <div><div class="field-label">归因转化人数</div><div class="profile-metric-value">{{ formatNumber(detail.attributionSummary.convertedUsers) }}</div></div>
            <div><div class="field-label">归因记录数</div><div class="profile-metric-value">{{ formatNumber(detail.attributionSummary.attributionRecords) }}</div></div>
            <div><div class="field-label">模型</div><div class="profile-metric-value" style="font-size:15px">{{ detail.attributionSummary.model }}</div></div>
            <div><div class="field-label">窗口</div><div class="profile-metric-value" style="font-size:15px">{{ detail.attributionSummary.windowHours }} 小时</div></div>
          </div>
        </section>
      </div>

      <aside class="detail-side">
        <section class="panel">
          <div class="panel-header"><h2 class="panel-title">活动设置</h2></div>
          <div class="panel-body">
            <div class="setting-row"><span class="field-label"><el-icon><Calendar /></el-icon> 触发</span><strong>{{ campaign.triggerType }}</strong></div>
            <div class="setting-row"><span class="field-label"><el-icon><Message /></el-icon> 渠道</span><strong>{{ campaign.channel }}</strong></div>
            <div class="setting-row"><span class="field-label"><el-icon><User /></el-icon> 日频控</span><strong>{{ campaign.userDailyLimit ?? '—' }} 次 / 用户</strong></div>
            <div class="setting-row"><span class="field-label"><el-icon><Promotion /></el-icon> 周频控</span><strong>{{ campaign.campaignWeeklyLimit ?? '—' }} 次 / 活动</strong></div>
            <div class="setting-row"><span class="field-label"><el-icon><DataAnalysis /></el-icon> 预估数据版本</span><strong>{{ detail.audience.dataVersion || '—' }}</strong></div>
            <div class="setting-row"><span class="field-label">计划执行时间</span><strong>{{ formatDateTime(campaign.startTime) }}</strong></div>
            <div class="setting-row"><span class="field-label">执行截止</span><strong>{{ formatDateTime(campaign.endTime) }}</strong></div>
          </div>
        </section>
        <section v-if="campaign.sourceDraftId != null" class="panel" style="margin-top: 16px">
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
