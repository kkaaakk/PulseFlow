<script setup lang="ts">
import { computed, markRaw, ref } from 'vue'
import { useRoute } from 'vue-router'
import {
  ArrowLeft,
  ArrowRight,
  Bell,
  DataAnalysis,
  DataLine,
  MessageBox,
  Operation,
  Promotion,
  Setting,
  Lightning,
  User,
} from '@element-plus/icons-vue'

import { useAuthStore } from '@/stores/auth'

const route = useRoute()
const auth = useAuthStore()
const collapsed = ref(false)

const navItems = [
  { label: '运营总览', to: '/dashboard', icon: markRaw(DataAnalysis) },
  { label: '增长调查', to: '/investigations', icon: markRaw(DataLine) },
  { label: '营销活动', to: '/campaigns', icon: markRaw(Promotion) },
  { label: '用户管理', to: '/users', icon: markRaw(User) },
  { label: '行为事件', to: '/events', icon: markRaw(Lightning) },
  { label: '触达任务', to: '/deliveries', icon: markRaw(MessageBox) },
  { label: '效果归因', to: '/attribution', icon: markRaw(DataLine) },
  { label: '系统管理', to: '/system', icon: markRaw(Setting) },
]

const pageTitle = computed(() => String(route.meta.title ?? '运营总览'))
const operatorInitials = computed(() => (auth.session?.displayName || 'OP').slice(0, 2).toUpperCase())
const today = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit' }).format(new Date())
</script>

<template>
  <div class="app-shell" :class="{ 'is-collapsed': collapsed, 'investigation-shell': route.name === 'investigations' }">
    <aside class="sidebar" :class="{ collapsed }">
      <div class="brand">
        <span class="brand-mark"><el-icon><Lightning /></el-icon></span>
        <span v-if="!collapsed">PulseFlow</span>
      </div>
      <nav class="nav-list" aria-label="主导航">
        <router-link v-for="item in navItems" :key="item.to" :to="item.to" class="nav-item">
          <el-icon><component :is="item.icon" /></el-icon>
          <span v-if="!collapsed">{{ item.label }}</span>
        </router-link>
      </nav>
      <div class="sidebar-footer">
        <button class="collapse-button" :aria-label="collapsed ? '展开导航' : '收起导航'" @click="collapsed = !collapsed">
          <el-icon><ArrowRight v-if="collapsed" /><ArrowLeft v-else /></el-icon>
        </button>
      </div>
    </aside>

    <section class="main-column">
      <header class="topbar">
        <div class="topbar-title">{{ pageTitle }}</div>
        <div class="topbar-actions">
          <span class="topbar-date">{{ today }}</span>
          <router-link to="/system" class="topbar-status">服务状态</router-link>
          <el-icon class="topbar-bell"><Bell /></el-icon>
          <div class="operator">
            <span class="operator-avatar">{{ operatorInitials }}</span>
            <span>{{ auth.session?.role === 'ADMIN' ? '管理员' : '运营人员' }}</span>
            <el-icon><Operation /></el-icon>
          </div>
        </div>
      </header>
      <main class="page-content">
        <router-view />
      </main>
    </section>
  </div>
</template>
