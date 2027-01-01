<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'

import { getSystemStatus } from '@/api/system'
import McpClients from '@/components/McpClients.vue'
import { useAuthStore } from '@/stores/auth'
import type { SystemStatus } from '@/types/api'

const loading = ref(false)
const auth = useAuthStore()
const status = ref<SystemStatus>()
const services = [
  { key: 'backend', label: '后端接口', note: 'Spring Boot API' },
  { key: 'mysql', label: 'MySQL', note: '事实数据与查询' },
  { key: 'redis', label: 'Redis', note: '实时画像与频控' },
  { key: 'kafka', label: 'Kafka', note: '事件与触达消息' },
] as const

/**
 * 把 UP、MOCK、REAL 映射为成功色，DEGRADED 为警告，DOWN 为危险，其余为信息色。
 */
const tone = (value?: string) => ['UP', 'MOCK', 'REAL'].includes(value || '') ? 'success' : value === 'DEGRADED' ? 'warning' : value === 'DOWN' ? 'danger' : 'info'
/**
 * 读取系统状态并处理错误提示，无论成功失败均恢复加载状态。
 */
const load = async () => { loading.value = true; try { status.value = await getSystemStatus() } catch (error) { ElMessage.error(error instanceof Error ? error.message : '系统状态加载失败') } finally { loading.value = false } }
onMounted(load)
</script>

<template>
  <div class="page-heading"><div><h1>系统管理</h1><p>查看服务状态与接入信息。</p></div><button class="secondary-button" :disabled="loading" @click="load">{{ loading ? '刷新中…' : '刷新状态' }}</button></div>
  <McpClients v-if="auth.session?.role === 'ADMIN'" />
  <section class="panel"><div class="panel-header"><h2 class="panel-title">运行状态</h2><span class="panel-subtitle">仅显示运行信息</span></div><div v-if="status" class="panel-body system-grid"><div v-for="service in services" :key="service.key" class="system-card"><div><div class="system-card-label">{{ service.label }}</div><div class="system-card-value">{{ service.note }}</div></div><span class="status-tag" :class="tone(status[service.key])">{{ status[service.key] }}</span></div></div><div v-else class="empty-state">正在读取系统状态…</div></section>
  <section class="panel" style="margin-top:16px"><div class="panel-header"><h2 class="panel-title">链路说明</h2></div><div class="panel-body"><div class="review-list"><div class="review-item"><strong>事件 → 画像</strong><p>事件写入 Kafka，用户行为落盘 MySQL，实时画像由 Redis 提供；Redis 不可用时用户详情从 MySQL 读取。</p></div><div class="review-item"><strong>活动 → 触达 → 归因</strong><p>规则引擎决定触达，触达和点击记录形成 Last-Touch 归因，绩效汇总由后端计算。</p></div></div></div></section>
</template>
