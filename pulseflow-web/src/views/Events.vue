<script setup lang="ts">
import { businessLabel } from '@/utils/format'
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'

import { listEvents } from '@/api/events'
import JsonDrawer from '@/components/JsonDrawer.vue'
import StatusTag from '@/components/StatusTag.vue'
import type { EventView, PageResponse } from '@/types/api'
import { formatDateTime, formatNumber } from '@/utils/format'

const loading = ref(false)
const eventType = ref('')
const userId = ref('')
const page = ref(1)
const pageSize = ref(20)
const result = ref<PageResponse<EventView>>({ items: [], page: 1, pageSize: 20, total: 0, totalPages: 0 })
const drawerVisible = ref(false)
const selectedEvent = ref<EventView>()

/**
 * 按当前分页、事件类型和用户 ID 查询事件流，集中处理错误并释放加载状态。
 */
const load = async () => {
  loading.value = true
  try { result.value = await listEvents(page.value, pageSize.value, eventType.value || undefined, userId.value ? Number(userId.value) : undefined) } catch (error) { ElMessage.error(error instanceof Error ? error.message : '事件数据加载失败') } finally { loading.value = false }
}
/**
 * 应用事件筛选并重置至第一页。
 */
const filter = () => { page.value = 1; load() }
/**
 * 把选中事件设置为抽屉数据并打开 JSON 详情，无需重复请求已加载记录。
 */
const openEvent = (event: EventView) => { selectedEvent.value = event; drawerVisible.value = true }
/**
 * 更新页码并重新获取当前筛选下的事件列表。
 */
const changePage = (value: number) => { page.value = value; load() }
onMounted(load)
</script>

<template>
  <div class="page-heading"><div><h1>行为事件</h1><p>观察原始行为事件与落盘时间，用于运营核对和工程调试。</p></div><span class="status-tag info">只读观察</span></div>
  <section class="panel table-panel">
    <div class="table-toolbar"><div class="filter-row"><el-input v-model="userId" clearable placeholder="用户编号" style="width:130px" @keyup.enter="filter" @clear="filter" /><el-select v-model="eventType" clearable placeholder="事件类型" style="width:165px" @change="filter"><el-option label="浏览" value="CONTENT_VIEW" /><el-option label="加购" value="ADD_CART" /><el-option label="支付" value="ORDER_PAID" /><el-option label="移出购物车" value="REMOVE_CART" /><el-option label="点击" value="CLICK" /></el-select><button class="secondary-button" @click="filter">筛选</button></div><span class="panel-subtitle">共 {{ formatNumber(result.total) }} 条事件</span></div>
    <div v-loading="loading" class="table-scroll"><el-table v-if="result.items.length" :data="result.items" row-key="eventId" @row-click="openEvent"><el-table-column label="事件编号" min-width="220"><template #default="scope"><span class="rule-code">{{ scope.row.eventId }}</span></template></el-table-column><el-table-column label="用户" width="120"><template #default="scope">#{{ scope.row.userId }}</template></el-table-column><el-table-column label="事件类型" width="170"><template #default="scope">{{ businessLabel(scope.row.eventType) }}</template></el-table-column><el-table-column label="事件时间" width="180"><template #default="scope">{{ formatDateTime(scope.row.eventTime) }}</template></el-table-column><el-table-column label="接收时间" width="180"><template #default="scope">{{ formatDateTime(scope.row.receivedAt) }}</template></el-table-column><el-table-column label="时钟偏差" width="100"><template #default="scope"><StatusTag v-if="scope.row.clockSkew" status="FAILED" label="已修正" /><span v-else class="panel-subtitle">—</span></template></el-table-column><el-table-column label="" width="100"><template #default="scope"><button class="text-button" @click.stop="openEvent(scope.row)">查看属性</button></template></el-table-column></el-table><div v-else class="empty-state">暂无事件数据</div></div>
    <div class="pagination-row"><el-pagination background layout="prev, pager, next" :current-page="page" :page-size="pageSize" :total="result.total" @current-change="changePage" /></div>
  </section>
  <JsonDrawer v-model="drawerVisible" :title="selectedEvent ? `事件 · ${businessLabel(selectedEvent.eventType)}` : '事件属性'" :value="selectedEvent" />
</template>
