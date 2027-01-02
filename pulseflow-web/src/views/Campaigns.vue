<script setup lang="ts">
import { ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Filter, Refresh, Search } from '@element-plus/icons-vue'

import { listCampaigns } from '@/api/campaigns'
import { isDemoMode } from '@/api/demo'
import StatusTag from '@/components/StatusTag.vue'
import type { CampaignListItem, PageResponse } from '@/types/api'
import { formatNumber, formatPercent, formatShanghaiDateTime } from '@/utils/format'

const route = useRoute()
const router = useRouter()
const loading = ref(true)
const errorMessage = ref('')
const keyword = ref('')
const status = ref('')
const page = ref(1)
const pageSize = 10
const result = ref<PageResponse<CampaignListItem>>({ items: [], page: 1, pageSize, total: 0, totalPages: 0 })
const triggerLabels: Record<string, string> = { SCHEDULED: '定时', DELAYED: '延时', EVENT: '事件' }
let latestRequest = 0

async function load() {
  const request = ++latestRequest
  loading.value = true
  errorMessage.value = ''
  try {
    const next = await listCampaigns({
      page: page.value,
      pageSize,
      keyword: typeof route.query.keyword === 'string' ? route.query.keyword : undefined,
      status: status.value || undefined,
    })
    if (request === latestRequest) result.value = next
  } catch (error) {
    if (request === latestRequest) {
      errorMessage.value = error instanceof Error ? error.message : '活动列表加载失败'
    }
  } finally {
    if (request === latestRequest) loading.value = false
  }
}

watch(() => route.query, (query) => {
  if (route.name !== 'campaigns') return
  keyword.value = typeof query.keyword === 'string' ? query.keyword : ''
  status.value = typeof query.status === 'string' ? query.status : ''
  const nextPage = Number(query.page)
  page.value = Number.isSafeInteger(nextPage) && nextPage > 0 ? nextPage : 1
  void load()
}, { immediate: true })

function filter() {
  const query = { keyword: keyword.value.trim() || undefined, status: status.value || undefined }
  if (page.value === 1 && query.keyword === route.query.keyword && query.status === route.query.status) {
    void load()
    return
  }
  void router.replace({ name: 'campaigns', query })
}

function changePage(value: number) {
  void router.replace({ name: 'campaigns', query: { ...route.query, page: value > 1 ? value : undefined } })
}

function campaignLocation(id: number) {
  return { name: 'campaign-detail', params: { id }, query: route.query }
}

function openCampaign(row: CampaignListItem) {
  void router.push(campaignLocation(row.id))
}
</script>

<template>
  <section class="campaign-page">
    <div class="page-heading">
      <h1>营销活动</h1>
      <span v-if="isDemoMode" class="status-tag info">演示数据</span>
    </div>

    <form class="campaign-toolbar filter-row" aria-label="筛选活动" @submit.prevent="filter">
      <el-input v-model="keyword" class="campaign-search" aria-label="活动名称" clearable placeholder="搜索活动名称" :prefix-icon="Search" @clear="filter" />
      <el-select v-model="status" class="campaign-status" aria-label="活动状态" clearable placeholder="全部状态" @change="filter">
        <el-option label="运行中" value="ACTIVE" />
        <el-option label="草稿" value="DRAFT" />
        <el-option label="已暂停" value="PAUSED" />
        <el-option label="已结束" value="CLOSED" />
      </el-select>
      <button class="secondary-button" type="submit"><el-icon><Filter /></el-icon>筛选</button>
      <button type="button" class="secondary-button campaign-refresh" :disabled="loading" @click="load"><el-icon><Refresh /></el-icon>刷新</button>
    </form>

    <el-alert v-if="errorMessage" :title="errorMessage" type="error" :closable="false" show-icon />
    <div class="campaign-list-meta">
      <span role="status">{{ loading ? '正在加载活动…' : `共 ${formatNumber(result.total)} 个活动` }}</span>
      <span>尝试点击率 = 点击人数 / 尝试任务数</span>
    </div>
    <section class="panel table-panel" aria-label="活动列表">
      <div v-loading="loading" class="table-scroll" :aria-busy="loading">
        <el-table v-if="result.items.length" :data="result.items" row-key="id" @row-click="openCampaign">
          <el-table-column label="活动" min-width="152">
            <template #default="{ row }"><router-link class="campaign-name" :to="campaignLocation(row.id)" @click.stop>{{ row.name }}</router-link></template>
          </el-table-column>
          <el-table-column label="状态" width="72"><template #default="{ row }"><StatusTag :status="row.status" /></template></el-table-column>
          <el-table-column label="触发" width="82"><template #default="{ row }">{{ triggerLabels[row.triggerType] ?? row.triggerType }}</template></el-table-column>
          <el-table-column prop="channel" label="渠道" width="68" />
          <el-table-column label="人群" width="70" align="right"><template #default="{ row }">{{ formatNumber(row.audience) }}</template></el-table-column>
          <el-table-column label="尝试任务" width="72" align="right"><template #default="{ row }">{{ formatNumber(row.sent) }}</template></el-table-column>
          <el-table-column label="点击人数" width="72" align="right"><template #default="{ row }">{{ formatNumber(row.clicked) }}</template></el-table-column>
          <el-table-column label="尝试点击率" width="86" align="right"><template #default="{ row }">{{ row.sent ? formatPercent(row.clicked / row.sent) : '—' }}</template></el-table-column>
          <el-table-column label="归因人数" width="72" align="right"><template #default="{ row }">{{ formatNumber(row.converted) }}</template></el-table-column>
          <el-table-column label="点击后归因转化率" width="128" align="right"><template #default="{ row }">{{ row.clicked ? formatPercent(row.converted / row.clicked) : '—' }}</template></el-table-column>
          <el-table-column label="创建时间（上海）" width="154">
            <template #default="{ row }">{{ formatShanghaiDateTime(row.createdAt) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="54">
            <template #default="{ row }"><router-link class="text-button" :aria-label="`打开 ${row.name}`" :to="campaignLocation(row.id)" @click.stop>打开</router-link></template>
          </el-table-column>
        </el-table>
        <div v-else class="empty-state">
          {{ loading ? '正在加载活动…' : errorMessage ? '加载失败，请刷新重试。' : '暂无符合条件的活动' }}
        </div>
      </div>
      <div v-if="result.totalPages > 1" class="pagination-row">
        <el-pagination background layout="prev, pager, next" :pager-count="5" :current-page="page" :page-size="pageSize" :total="result.total" @current-change="changePage" />
      </div>
    </section>
  </section>
</template>

<style scoped>
.campaign-toolbar { padding: 12px 0; border-top: 1px solid var(--pf-border); }
.campaign-search { width: min(270px, 100%); }
.campaign-status { width: 135px; }
.campaign-refresh { margin-inline-start: auto; }
.campaign-toolbar :deep(.el-input__wrapper), .campaign-toolbar :deep(.el-select__wrapper) { min-height: 36px; }
.campaign-list-meta { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 4px 12px; margin: 4px 0 8px; color: var(--pf-muted); }
.campaign-list-meta span + span { font-size: 12px; }
.el-alert { margin: 4px 0 10px; }
.el-table :deep(.el-table__row) { cursor: pointer; }
.campaign-name { color: var(--pf-ink); }
.campaign-name:hover { color: var(--pf-primary); }
.el-table :deep(.cell) { padding-inline: 8px; }
.el-table :deep(.el-table__cell:first-child .cell) { padding-left: 12px; }
.el-table :deep(.is-right .cell), .el-table :deep(.el-table__cell:nth-last-child(2) .cell) { white-space: nowrap; }
.el-table :deep(.status-tag) { gap: 5px; padding: 0; background: transparent; font-size: 14px; font-weight: 500; white-space: nowrap; }
.el-table :deep(.status-tag.info) { color: var(--pf-warning); }
.el-table :deep(.status-tag)::before { width: 7px; height: 7px; flex: 0 0 7px; border-radius: 50%; background: currentColor; content: ''; }
@media (max-width: 760px) {
  .campaign-search { width: 100%; }
  .campaign-status { width: 120px; }
  .campaign-toolbar .secondary-button { padding-inline: 10px; }
}
</style>
