<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'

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
const showDefinitions = ref(false)

const kpis = computed(() => {
  if (!summary.value) return []
  return [
    { label: '今日事件', value: formatNumber(summary.value.todayEvents) },
    { label: '今日活跃用户', value: formatNumber(summary.value.activeUsers) },
    { label: '已激活活动', value: formatNumber(summary.value.runningCampaigns) },
    { label: '今日成功发送', value: formatNumber(summary.value.todayDeliveries) },
    { label: '今日有效点击人数', value: formatNumber(summary.value.todayClicks) },
    { label: '今日归因转化人数', value: formatNumber(summary.value.todayConversions) },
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
    <h1>运营总览</h1>
    <router-link class="secondary-button" to="/campaigns">查看全部活动</router-link>
  </div>

  <div v-if="loading" class="panel empty-state">正在加载运营数据…</div>
  <template v-else>
    <div class="panel kpi-grid" aria-label="运营指标">
      <KpiCard v-for="item in kpis" :key="item.label" v-bind="item" />
    </div>

    <div class="dashboard-trends">
      <section class="panel main-trend">
        <div class="panel-header">
          <h2 class="panel-title">事件吞吐</h2>
          <span class="panel-subtitle">近 24 小时 · 事件数</span>
        </div>
        <div class="chart-wrap"><TrendChart :points="trends.events" :area="true" /></div>
      </section>
      <div class="side-trends">
        <section class="panel">
          <div class="panel-header"><h2 class="panel-title">触达趋势</h2><span class="panel-subtitle">近 7 天 · 成功发送任务</span></div>
          <div class="chart-wrap"><TrendChart :points="trends.deliveries" area compact /></div>
          <p class="send-rate">今日发送成功率 <strong>{{ deliveryRateText }}</strong></p>
        </section>
        <section class="panel">
          <div class="panel-header"><h2 class="panel-title">归因记录趋势</h2><span class="panel-subtitle">近 7 天 · 归因记录数</span></div>
          <div class="chart-wrap"><TrendChart :points="trends.conversions" area compact /></div>
        </section>
      </div>
    </div>

    <section class="panel table-panel activity-performance">
      <div class="panel-header">
        <h2 class="panel-title">活动表现</h2>
        <button class="text-button" type="button" @click="showDefinitions = true">指标口径</button>
      </div>
      <div class="table-scroll">
        <table class="metric-table">
          <thead><tr><th scope="col">活动</th><th scope="col">状态</th><th scope="col" class="numeric">尝试任务</th><th scope="col" class="numeric">成功任务</th><th scope="col" class="numeric">点击率</th><th scope="col" class="numeric">点击后归因转化率</th></tr></thead>
          <tbody>
            <tr v-for="campaign in campaigns" :key="campaign.id" @click="router.push(`/campaigns/${campaign.id}`)">
              <td><router-link class="activity-link" :to="`/campaigns/${campaign.id}`" @click.stop>{{ campaign.name }}</router-link></td>
              <td><StatusTag :status="campaignState(campaign)" /></td>
              <td class="numeric">{{ formatNumber(campaign.sent) }}</td>
              <td class="numeric">{{ formatNumber(campaign.delivered) }}</td>
              <td class="numeric">{{ campaign.delivered ? formatPercent(campaign.clickRate, 2) : '—' }}</td>
              <td class="numeric">{{ campaign.clicked ? formatPercent(campaign.conversionRate, 2) : '—' }}</td>
            </tr>
            <tr v-if="!campaigns.length"><td colspan="6"><div class="empty-state">暂无活动数据</div></td></tr>
          </tbody>
        </table>
      </div>
    </section>
    <el-dialog v-model="showDefinitions" title="指标口径" width="min(560px, 94vw)">
      <dl class="metric-definitions">
        <div><dt>发送尝试</dt><dd>有首次发送尝试时间的任务数（含失败）。</dd></div>
        <div><dt>成功发送</dt><dd>状态为 SENT 且已记录发送时间的任务数，用户是否阅读需另行统计。</dd></div>
        <div><dt>点击率</dt><dd>有效点击去重人数 / 成功发送任务数。</dd></div>
        <div><dt>点击后归因转化率</dt><dd>归因转化人数 / 有效点击人数。</dd></div>
        <div><dt>今日发送成功率</dt><dd>今日成功发送 / 今日发送尝试。</dd></div>
        <div><dt>归因结果</dt><dd>采用 Last-Touch 口径，真实增量收益需通过对照实验评估。</dd></div>
      </dl>
    </el-dialog>
  </template>
</template>

<style scoped>
.kpi-grid { display: grid; grid-template-columns: repeat(6, minmax(0, 1fr)); gap: 1px; overflow: hidden; margin-bottom: var(--pf-gap); background: var(--pf-border); }
.kpi-grid > * { background: var(--pf-surface); }
.dashboard-trends { display: grid; grid-template-columns: minmax(0, 2.55fr) minmax(0, 1fr); gap: var(--pf-gap); margin-bottom: var(--pf-gap); }
.dashboard-trends .panel-header { border-bottom: 0; }
.main-trend { display: flex; flex-direction: column; }
.main-trend .chart-wrap { flex: 1; min-height: 254px; }
.side-trends { display: grid; grid-template-rows: 1fr 1fr; gap: var(--pf-gap); }
.side-trends .chart-wrap { height: 84px; padding-top: 0; }
.send-rate { margin: 0; padding: 0 16px 12px; color: var(--pf-muted); }
.send-rate strong { margin-left: 5px; color: var(--pf-ink); font-variant-numeric: tabular-nums; }
.activity-performance .metric-table { min-width: 700px; }
.activity-performance .metric-table tr { min-height: 50px; }
.activity-performance .metric-table td:nth-child(2) { white-space: normal; }
.activity-performance tbody tr { cursor: pointer; }
.activity-link:hover { color: var(--pf-primary); }
.metric-definitions { display: grid; gap: 12px; margin: 0; }
.metric-definitions dt { margin-bottom: 4px; color: var(--pf-ink); font-weight: 650; }
.metric-definitions dd { margin: 0; color: var(--pf-muted); }
@media (max-width: 1200px) { .kpi-grid { grid-template-columns: repeat(3, minmax(0, 1fr)); } }
@media (max-width: 860px) {
  .dashboard-trends { grid-template-columns: minmax(0, 1fr); }
  .side-trends { grid-template: none / repeat(2, minmax(0, 1fr)); }
}
@media (max-width: 540px) { .side-trends { grid-template-columns: minmax(0, 1fr); } }
@media (max-width: 440px) { .kpi-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
</style>
