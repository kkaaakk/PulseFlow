<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { DataAnalysis, Lightning, Message, Promotion, User, TrendCharts } from '@element-plus/icons-vue'

import { getDashboardSummary, getDashboardTrends } from '@/api/dashboard'
import { listCampaigns } from '@/api/campaigns'
import KpiCard from '@/components/KpiCard.vue'
import { campaignState } from '@/utils/status'
import StatusTag from '@/components/StatusTag.vue'
import TrendChart from '@/components/TrendChart.vue'
import type { CampaignListItem, DashboardSummary, DashboardTrends } from '@/types/api'
import { formatNumber, formatPercent } from '@/utils/format'

const router = useRouter()
const loading = ref(true)
const summary = ref<DashboardSummary>()
const trends = ref<DashboardTrends>({ events: [], deliveries: [], conversions: [] })
const campaigns = ref<CampaignListItem[]>([])

const kpis = computed(() => {
  if (!summary.value) return []
  return [
    { label: '今日事件', value: formatNumber(summary.value.todayEvents), icon: Lightning },
    { label: '今日活跃用户', value: formatNumber(summary.value.activeUsers), icon: User },
    { label: '已激活活动', value: formatNumber(summary.value.runningCampaigns), icon: Promotion },
    { label: '今日成功发送', value: formatNumber(summary.value.todayDeliveries), icon: Message },
    { label: '今日有效点击人数', value: formatNumber(summary.value.todayClicks), icon: TrendCharts },
    { label: '今日归因转化人数', value: formatNumber(summary.value.todayConversions), icon: DataAnalysis },
  ]
})
/** 今日发送成功率 = 今日成功发送任务 / 今日发送尝试任务，直接使用服务端计算值。 */
const deliveryRateText = computed(() => {
  if (summary.value?.todayAttempts == null) return '—'
  return summary.value.todayAttempts > 0
    ? formatPercent(summary.value.deliverySuccessRate, 2)
    : '暂无尝试任务'
})

/**
 * 并行获取运营汇总、趋势和前五条 Campaign，成功后统一更新页面状态，失败显示提示并结束加载。
 */
const load = async () => {
  loading.value = true
  try {
    const [nextSummary, nextTrends, nextCampaigns] = await Promise.all([
      getDashboardSummary(),
      getDashboardTrends(),
      listCampaigns({ page: 1, pageSize: 5 }),
    ])
    summary.value = nextSummary
    trends.value = nextTrends
    campaigns.value = nextCampaigns.items
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '运营总览加载失败')
  } finally {
    loading.value = false
  }
}

onMounted(load)
</script>

<template>
  <div class="page-heading">
    <div>
      <h1>运营总览</h1>
      <p>从事件吞吐到 营销活动表现，掌握今天正在发生的用户运营动作。</p>
    </div>
    <div class="page-actions">
      <button class="text-button" @click="router.push('/campaigns')">查看全部</button>
    </div>
  </div>

  <div v-if="loading" class="panel empty-state">正在加载运营数据…</div>
  <template v-else>
    <div class="kpi-grid">
      <KpiCard v-for="item in kpis" :key="item.label" v-bind="item" />
    </div>

    <div class="dashboard-main-grid">
      <section class="panel">
        <div class="panel-header">
          <h2 class="panel-title">事件吞吐</h2>
          <span class="chart-legend">事件数</span>
        </div>
        <div class="chart-wrap"><TrendChart :points="trends.events" :area="true" /></div>
      </section>
      <section class="panel">
        <div class="panel-header">
          <h2 class="panel-title">活动表现</h2>
          <button class="text-button" @click="router.push('/campaigns')">查看全部</button>
        </div>
        <div class="table-scroll">
          <table class="metric-table">
            <thead><tr><th>活动</th><th>状态</th><th>尝试任务</th><th>成功任务</th><th>点击率</th><th>点击后归因转化率</th></tr></thead>
            <tbody>
              <tr v-for="campaign in campaigns" :key="campaign.id" @click="router.push(`/campaigns/${campaign.id}`)">
                <td :title="campaign.name">{{ campaign.name }}</td>
                <td><StatusTag :status="campaignState(campaign)" /></td>
                <td>{{ formatNumber(campaign.sent) }}</td>
                <td>{{ formatNumber(campaign.delivered) }}</td>
                <td>{{ campaign.delivered ? formatPercent(campaign.clickRate, 2) : '—' }}</td>
                <td>{{ campaign.clicked ? formatPercent(campaign.conversionRate, 2) : '—' }}</td>
              </tr>
              <tr v-if="!campaigns.length"><td colspan="6"><div class="empty-state">暂无活动数据</div></td></tr>
            </tbody>
          </table>
        </div>
      </section>
    </div>

    <div class="dashboard-lower-grid">
      <section class="panel">
        <div class="panel-header"><h2 class="panel-title">触达趋势</h2><span class="chart-legend">触达数</span></div>
        <div class="chart-wrap small"><TrendChart :points="trends.deliveries" /></div>
      </section>
      <section class="panel">
        <div class="panel-header"><h2 class="panel-title">归因记录趋势</h2><span class="chart-legend">归因记录数</span></div>
        <div class="chart-wrap small"><TrendChart :points="trends.conversions" /></div>
      </section>
      <section class="panel">
        <div class="panel-header"><h2 class="panel-title">指标口径</h2><span class="panel-subtitle">统一口径</span></div>
        <div class="panel-body" style="display:grid;gap:8px;font-size:12px;color:var(--pf-muted)">
          <span>发送尝试：有首次发送尝试时间的任务数（含失败）。</span>
          <span>成功发送：状态为 SENT 且已记录发送时间的任务数，不代表用户已阅读。</span>
          <span>点击率 = 有效点击去重人数 / 成功发送任务数；点击后归因转化率 = 归因转化人数 / 有效点击人数。</span>
          <span>今日发送成功率：{{ deliveryRateText }}（今日成功发送 / 今日发送尝试）。</span>
          <span>归因结果采用 Last-Touch 口径，不代表营销带来的真实增量收益。</span>
        </div>
      </section>
    </div>
  </template>
</template>
