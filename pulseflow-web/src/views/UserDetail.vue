<script setup lang="ts">
import { businessLabel } from '@/utils/format'
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { ArrowLeft, View } from '@element-plus/icons-vue'

import { getUser } from '@/api/users'
import JsonDrawer from '@/components/JsonDrawer.vue'
import type { EventView, UserDetail as UserDetailData } from '@/types/api'
import { formatCurrency, formatDateTime, formatNumber } from '@/utils/format'

const route = useRoute()
const router = useRouter()
const loading = ref(true)
const user = ref<UserDetailData>()
const drawerVisible = ref(false)
const selectedEvent = ref<EventView>()
const userId = computed(() => Number(route.params.id))
const profile = computed(() => user.value?.profile)
const initials = computed(() => (profile.value?.nickname || String(profile.value?.userId || 'U')).slice(0, 1))
const windowMetrics = computed(() => user.value?.windowMetrics ?? {})

/**
 * 按路由用户 ID 加载完整画像详情，并维护错误提示与加载状态。
 */
const load = async () => {
  loading.value = true
  try { user.value = await getUser(userId.value) } catch (error) { ElMessage.error(error instanceof Error ? error.message : '用户详情 加载失败') } finally { loading.value = false }
}

/**
 * 将已加载的选中事件放入 JSON 详情抽屉并打开。
 */
const openEvent = (event: EventView) => { selectedEvent.value = event; drawerVisible.value = true }
/**
 * 优先格式化修正后的有效事件时间，缺失时使用原始事件时间。
 */
const eventTime = (event: EventView) => formatDateTime(event.effectiveEventTime || event.eventTime)
onMounted(load)
</script>

<template>
  <div v-if="loading" class="panel empty-state">正在加载 用户详情…</div>
  <template v-else-if="user && profile">
    <div class="page-heading">
      <div><button class="text-button" @click="router.push('/users')"><el-icon><ArrowLeft /></el-icon>返回用户列表</button><div class="profile-summary" style="margin-top:16px"><span class="profile-avatar">{{ initials }}</span><div><h1 class="detail-title">{{ profile.nickname || `用户 #${profile.userId}` }}</h1><div class="profile-id">用户编号 #{{ profile.userId }} · 最近活跃 {{ formatDateTime(user.lastActiveAt) }}</div></div></div></div>
    </div>

    <section class="panel">
      <div class="panel-header"><h2 class="panel-title">今日行为</h2></div>
      <div class="panel-body profile-sections">
        <div class="profile-metric"><div class="profile-metric-label"><el-icon><View /></el-icon> 今日浏览</div><div class="profile-metric-value">{{ formatNumber(user.todayViews) }}</div></div>
      </div>
    </section>

    <section class="panel" style="margin-top:16px">
      <div class="panel-header">
        <h2 class="panel-title">窗口指标</h2>
        <span class="panel-subtitle">自然日窗口，含今天</span>
      </div>
      <div class="panel-body profile-sections">
        <div class="profile-metric">
          <div class="profile-metric-label">近 7 天活跃天数</div>
          <div class="profile-metric-value">{{ windowMetrics.activeDays7d == null ? '—' : `${formatNumber(windowMetrics.activeDays7d)} 天` }}</div>
        </div>
        <div class="profile-metric">
          <div class="profile-metric-label">近 30 天支付订单</div>
          <div class="profile-metric-value">{{ windowMetrics.orderCount30d == null ? '—' : `${formatNumber(windowMetrics.orderCount30d)} 单` }}</div>
        </div>
        <div class="profile-metric">
          <div class="profile-metric-label">近 30 天消费金额</div>
          <div class="profile-metric-value">{{ formatCurrency(windowMetrics.spend30d) }}</div>
        </div>
      </div>
    </section>

    <section class="panel" style="margin-top:16px"><div class="panel-header"><h2 class="panel-title">行为时间线</h2><span class="panel-subtitle">最近 {{ user.recentEvents.items.length }} 条行为</span></div><div class="panel-body"><div v-if="user.recentEvents.items.length" class="timeline"><button v-for="event in user.recentEvents.items" :key="event.eventId" class="timeline-row" style="border:0;border-bottom:1px solid var(--pf-border);background:transparent;text-align:left" @click="openEvent(event)"><span class="timeline-time">{{ eventTime(event) }}</span><span class="timeline-dot" /><span><span class="timeline-type">{{ businessLabel(event.eventType) }}</span><span class="timeline-sub">事件 {{ event.eventId }}<span v-if="event.targetId"> · 目标 {{ event.targetId }}</span></span></span><span class="text-button">查看属性</span></button></div><div v-else class="empty-state">暂无最近行为</div></div></section>
    <JsonDrawer v-model="drawerVisible" :title="selectedEvent ? `事件 · ${businessLabel(selectedEvent.eventType)}` : '事件属性'" :value="selectedEvent" />
  </template>
</template>
