<script setup lang="ts">
import { businessLabel } from '@/utils/format'
import { onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'

import { getDelivery, listDeliveries } from '@/api/deliveries'
import { getStatusLabel } from '@/utils/status'
import StatusTag from '@/components/StatusTag.vue'
import type { DeliveryDetail, DeliveryListItem, PageResponse } from '@/types/api'
import { formatDateTime, formatNumber } from '@/utils/format'

const loading = ref(false)
const route = useRoute()
const campaignId = ref('')
const userId = ref('')
const status = ref('')
const page = ref(1)
const pageSize = ref(20)
const result = ref<PageResponse<DeliveryListItem>>({ items: [], page: 1, pageSize: 20, total: 0, totalPages: 0 })
const drawerVisible = ref(false)
const detail = ref<DeliveryDetail>()

/**
 * 按页码、Campaign、用户和状态筛选触达任务，保证请求结束后恢复加载状态。
 */
const load = async () => { loading.value = true; try { result.value = await listDeliveries(page.value, pageSize.value, campaignId.value ? Number(campaignId.value) : undefined, userId.value || undefined, status.value || undefined) } catch (error) { ElMessage.error(error instanceof Error ? error.message : '触达数据加载失败') } finally { loading.value = false } }
/**
 * 重置至第一页并应用当前触达筛选条件。
 */
const filter = () => { page.value = 1; load() }
/**
 * 先请求 taskId 对应详情，成功后打开抽屉；失败时仅显示错误。
 */
const openDelivery = async (taskId: number) => { try { detail.value = await getDelivery(taskId); drawerVisible.value = true } catch (error) { ElMessage.error(error instanceof Error ? error.message : '触达详情加载失败') } }
/**
 * 从触达列表行提取 taskId，再复用详情加载方法。
 */
const openDeliveryRow = (row: DeliveryListItem) => openDelivery(row.taskId)
/**
 * 更新页码并重新加载当前筛选下的触达记录。
 */
const changePage = (value: number) => { page.value = value; load() }
onMounted(() => { campaignId.value = typeof route.query.campaignId === 'string' ? route.query.campaignId : ''; load() })
</script>

<template>
  <div class="page-heading"><div><h1>触达任务</h1><p>追踪触达任务从频控、派发到发送结果的完整状态。</p></div><span class="status-tag info">运营观察 · 工程调试</span></div>
  <section class="panel table-panel"><div class="table-toolbar"><div class="filter-row"><el-input v-model="campaignId" clearable placeholder="活动编号" style="width:135px" @keyup.enter="filter" @clear="filter" /><el-input v-model="userId" clearable placeholder="用户编号" style="width:125px" @keyup.enter="filter" @clear="filter" /><el-select v-model="status" clearable placeholder="触达状态" style="width:145px" @change="filter"><el-option label="已发送" value="SENT" /><el-option label="处理中" value="PROCESSING" /><el-option label="等待重试" value="WAIT_RETRY" /><el-option label="失败" value="FAILED" /></el-select><button class="secondary-button" @click="filter">筛选</button></div><span class="panel-subtitle">共 {{ formatNumber(result.total) }} 条任务</span></div><div v-loading="loading" class="table-scroll"><el-table v-if="result.items.length" :data="result.items" row-key="taskId" @row-click="openDeliveryRow"><el-table-column label="任务编号" width="120"><template #default="scope"><span class="rule-code">#{{ scope.row.taskId }}</span></template></el-table-column><el-table-column prop="campaignName" label="活动" min-width="220" /><el-table-column label="用户" width="110"><template #default="scope">#{{ scope.row.userId }}</template></el-table-column><el-table-column label="渠道" width="110"><template #default="scope">{{ businessLabel(scope.row.channel) }}</template></el-table-column><el-table-column label="状态" width="125"><template #default="scope"><StatusTag :status="scope.row.status" /></template></el-table-column><el-table-column label="重试" width="80"><template #default="scope">{{ scope.row.retryCount }}</template></el-table-column><el-table-column label="创建时间" width="170"><template #default="scope">{{ formatDateTime(scope.row.createdAt) }}</template></el-table-column><el-table-column label="发送时间" width="170"><template #default="scope">{{ formatDateTime(scope.row.sentAt) }}</template></el-table-column><el-table-column label="" width="90"><template #default="scope"><button class="text-button" @click.stop="openDelivery(scope.row.taskId)">查看详情</button></template></el-table-column></el-table><div v-else class="empty-state">暂无触达任务</div></div><div class="pagination-row"><el-pagination background layout="prev, pager, next" :current-page="page" :page-size="pageSize" :total="result.total" @current-change="changePage" /></div></section>
  <el-drawer v-model="drawerVisible" title="触达任务详情" size="520px"><template v-if="detail"><div class="detail-meta" style="margin:0 0 20px"><span>任务 <strong>#{{ detail.task.taskId }}</strong></span><StatusTag :status="detail.task.status" /><span>{{ businessLabel(detail.task.channel) }}</span></div><div class="panel" style="box-shadow:none"><div class="panel-body"><div class="setting-row"><span class="field-label">活动</span><strong>{{ detail.task.campaignName }}</strong></div><div class="setting-row"><span class="field-label">用户</span><strong>#{{ detail.task.userId }}</strong></div><div class="setting-row"><span class="field-label">派发</span><strong>{{ detail.task.dispatchStatus ? getStatusLabel(detail.task.dispatchStatus) : '—' }}</strong></div><div class="setting-row"><span class="field-label">发送结果</span><strong>{{ detail.record?.status ? getStatusLabel(detail.record.status) : '暂无' }}</strong></div></div></div><h3 class="panel-title" style="margin:24px 0 12px">点击（{{ detail.clicks.length }}）</h3><div v-if="detail.clicks.length" class="review-list"><div v-for="click in detail.clicks" :key="click.id" class="review-item"><strong>{{ formatDateTime(click.clickTime) }}</strong><p>{{ click.clickSource || '—' }} · 点击 #{{ click.id }}</p></div></div><div v-else class="panel-subtitle">暂无点击</div><h3 class="panel-title" style="margin:24px 0 12px">归因（{{ detail.attributions.length }}）</h3><div v-if="detail.attributions.length" class="review-list"><div v-for="item in detail.attributions" :key="item.id" class="review-item"><strong>{{ businessLabel(item.attributionModel) }}</strong><p>{{ item.targetEventId }} · {{ formatDateTime(item.creditedAt) }}</p></div></div><div v-else class="panel-subtitle">暂无归因</div></template></el-drawer>
</template>
