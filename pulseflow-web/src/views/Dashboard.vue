<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'

import { getDashboardSummary, getDashboardTrends } from '@/api/dashboard'
import { listCampaigns } from '@/api/campaigns'
import { isDemoMode } from '@/api/demo'
import KpiCard from '@/components/KpiCard.vue'
import StatusTag from '@/components/StatusTag.vue'
import TrendChart from '@/components/TrendChart.vue'
import type { CampaignListItem, DashboardSummary, DashboardTrends } from '@/types/api'
import { formatNumber, formatPercent } from '@/utils/format'

const loading = ref(true)
const errorMessage = ref('')
const showDefinitions = ref(false)
const summary = ref<DashboardSummary>()
const trends = ref<DashboardTrends>({ events: [], deliveries: [], conversions: [] })
const campaigns = ref<CampaignListItem[]>([])

const kpis = computed(() => {
  if (!summary.value) return []
  const { todayEvents, activeUsers, runningCampaigns, todayDeliveries, todayClicks, todayAttributions } = summary.value
  return [
    { label: '今日事件', value: formatNumber(todayEvents) },
    { label: '今日活跃用户', value: formatNumber(activeUsers) },
    { label: '运行中活动', value: formatNumber(runningCampaigns) },
    { label: '今日成功发送任务', value: formatNumber(todayDeliveries) },
    { label: '今日有效点击次数', value: formatNumber(todayClicks) },
    { label: '今日归因记录', value: formatNumber(todayAttributions) },
  ]
})

async function load() {
  loading.value = true
  errorMessage.value = ''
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
    errorMessage.value = error instanceof Error ? error.message : '运营数据加载失败'
  } finally {
    loading.value = false
  }
}

onMounted(load)
</script>

<template>
  <section class="dashboard-page">
    <div class="page-heading">
      <h1>运营总览</h1>
      <div class="page-actions">
        <span v-if="isDemoMode" class="status-tag info">演示数据</span>
        <router-link class="secondary-button" to="/campaigns">查看全部活动</router-link>
      </div>
    </div>

    <div v-if="loading" class="panel empty-state" role="status">正在加载运营数据…</div>
    <div v-else-if="errorMessage" class="panel empty-state">
      <p role="alert">{{ errorMessage }}</p>
      <button type="button" class="secondary-button" @click="load">重新加载</button>
    </div>
    <template v-else>
      <div class="panel dashboard-kpis" aria-label="运营指标">
        <KpiCard v-for="item in kpis" :key="item.label" v-bind="item" />
      </div>

      <div class="dashboard-trends">
        <section class="panel main-trend">
          <div class="panel-header"><h2 class="panel-title">事件吞吐</h2><span class="panel-subtitle">近 24 小时 · 事件数</span></div>
          <div v-if="trends.events.length" class="chart-wrap"><TrendChart :points="trends.events" area aria-label="近 24 小时事件数趋势图" /></div>
          <div v-else class="trend-empty">暂无事件数据</div>
        </section>
        <div class="side-trends">
          <section class="panel">
            <div class="panel-header"><h2 class="panel-title">触达趋势</h2><span class="panel-subtitle">近 7 天 · 成功发送任务</span></div>
            <div v-if="trends.deliveries.length" class="chart-wrap"><TrendChart :points="trends.deliveries" area compact aria-label="近 7 天成功发送任务数趋势图" /></div>
            <div v-else class="trend-empty">暂无触达数据</div>
            <div class="send-rate">今日发送成功率 <strong>{{ formatPercent(summary?.deliverySuccessRate) }}</strong></div>
          </section>
          <section class="panel">
            <div class="panel-header"><h2 class="panel-title">归因记录趋势</h2><span class="panel-subtitle">近 7 天 · 记录数</span></div>
            <div v-if="trends.conversions.length" class="chart-wrap"><TrendChart :points="trends.conversions" area compact aria-label="近 7 天归因记录数趋势图" /></div>
            <div v-else class="trend-empty">暂无归因数据</div>
          </section>
        </div>
      </div>

      <section class="panel activity-performance">
        <div class="panel-header">
          <h2 class="panel-title">活动表现</h2>
          <button type="button" class="text-button" @click="showDefinitions = true">指标口径</button>
        </div>
        <div class="table-scroll">
          <table class="metric-table">
            <thead>
              <tr><th scope="col">活动名称</th><th scope="col">状态</th><th scope="col" class="numeric">尝试任务</th><th scope="col" class="numeric">点击人数</th><th scope="col" class="numeric">尝试点击率</th><th scope="col" class="numeric">点击后归因转化率</th></tr>
            </thead>
            <tbody>
              <tr v-for="campaign in campaigns" :key="campaign.id">
                <td><router-link class="text-button" :to="`/campaigns/${campaign.id}`">{{ campaign.name }}</router-link></td>
                <td><StatusTag :status="campaign.status" /></td>
                <td class="numeric">{{ formatNumber(campaign.sent) }}</td>
                <td class="numeric">{{ formatNumber(campaign.clicked) }}</td>
                <td class="numeric">{{ campaign.sent ? formatPercent(campaign.clicked / campaign.sent) : '—' }}</td>
                <td class="numeric">{{ campaign.clicked ? formatPercent(campaign.converted / campaign.clicked) : '—' }}</td>
              </tr>
              <tr v-if="!campaigns.length"><td colspan="6"><div class="empty-state">暂无活动数据</div></td></tr>
            </tbody>
          </table>
        </div>
      </section>
    </template>

    <el-dialog v-model="showDefinitions" title="指标口径" width="min(560px, 94vw)">
      <dl class="metric-definitions">
        <div><dt>今日活跃用户</dt><dd>今日发生内容浏览或加购的去重用户数。</dd></div>
        <div><dt>今日发送成功率</dt><dd>显示总览接口返回值。当前服务端的分子与分母都取已发送任务数，评估实际发送效果请查看活动详情的发送成功率。</dd></div>
        <div><dt>尝试点击率</dt><dd>活动的有效点击人数除以尝试发送任务数，分母包括发送失败的任务。</dd></div>
        <div><dt>点击后归因转化率</dt><dd>活动的归因转化人数除以有效点击人数。分母为零时显示“—”。</dd></div>
        <div><dt>归因记录</dt><dd>按归因规则计入的记录，用于观察活动表现。真实增量需通过对照实验评估。</dd></div>
      </dl>
    </el-dialog>
  </section>
</template>

<style scoped>
.dashboard-kpis { display: grid; grid-template-columns: repeat(6, minmax(0, 1fr)); gap: 1px; overflow: hidden; margin-bottom: var(--pf-gap); background: var(--pf-border); }
.dashboard-kpis > * { background: var(--pf-surface); }
.dashboard-trends { display: grid; grid-template-columns: minmax(0, 2.55fr) minmax(0, 1fr); gap: var(--pf-gap); margin-bottom: var(--pf-gap); }
.dashboard-trends .panel-header { border-bottom: 0; }
.main-trend { display: flex; flex-direction: column; }
.main-trend .chart-wrap { flex: 1; min-height: 254px; }
.side-trends { display: grid; grid-template-rows: 1fr 1fr; gap: var(--pf-gap); }
.side-trends .chart-wrap { height: 84px; padding-top: 0; }
.trend-empty, .send-rate { padding: 0 16px 10px; color: var(--pf-muted); }
.send-rate { font-size: 12px; }
.send-rate strong { margin-left: 5px; color: var(--pf-ink); font-variant-numeric: tabular-nums; }
.activity-performance .metric-table { min-width: 700px; }
.activity-performance .metric-table tr { height: 50px; }
.activity-performance .metric-table .text-button { justify-content: flex-start; color: var(--pf-ink); }
.activity-performance .metric-table .text-button:hover { color: var(--pf-primary); }
.metric-definitions { display: grid; gap: 12px; margin: 0; }
.metric-definitions dt { margin-bottom: 4px; color: var(--pf-ink); font-weight: 650; }
.metric-definitions dd { margin: 0; color: var(--pf-muted); }
@media (max-width: 1200px) { .dashboard-kpis { grid-template-columns: repeat(3, minmax(0, 1fr)); } }
@media (max-width: 860px) {
  .dashboard-trends { grid-template-columns: minmax(0, 1fr); }
  .side-trends { grid-template: none / repeat(2, minmax(0, 1fr)); }
}
@media (max-width: 540px) { .side-trends { grid-template-columns: minmax(0, 1fr); } }
@media (max-width: 440px) { .dashboard-kpis { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
</style>
