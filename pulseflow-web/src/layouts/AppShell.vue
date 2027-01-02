<script setup lang="ts">
import { onBeforeUnmount, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  ArrowLeft,
  ArrowRight,
  Bell,
  DataAnalysis,
  Files,
  House,
  Message,
  Aim,
  Setting,
  Lightning,
  User,
} from '@element-plus/icons-vue'

import { useAuthStore } from '@/stores/auth'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const narrowScreen = window.matchMedia('(max-width: 1100px)')
const collapsed = ref(narrowScreen.matches)
const signingOut = ref(false)
const updateNavigation = () => { collapsed.value = narrowScreen.matches }
narrowScreen.addEventListener('change', updateNavigation)
onBeforeUnmount(() => narrowScreen.removeEventListener('change', updateNavigation))

const navItems = [
  { label: '运营总览', to: '/dashboard', icon: House },
  { label: '增长调查', to: '/investigations', icon: DataAnalysis },
  { label: '营销活动', to: '/campaigns', icon: Bell },
  { label: '用户管理', to: '/users', icon: User },
  { label: '行为事件', to: '/events', icon: Files },
  { label: '触达任务', to: '/deliveries', icon: Message },
  { label: '效果归因', to: '/attribution', icon: Aim },
  { label: '系统管理', to: '/system', icon: Setting },
]

function closeNavigationOnMobile() {
  if (window.matchMedia('(max-width: 760px)').matches) collapsed.value = true
}

async function signOut() {
  if (signingOut.value) return
  signingOut.value = true
  try {
    await auth.logout()
  } catch {
    // The store clears the local session even if the server is unavailable.
  } finally {
    await router.replace({ name: 'login' })
    signingOut.value = false
  }
}
</script>

<template>
  <div class="app-shell pf-console" :class="{ 'is-collapsed': collapsed }" @keydown.esc="closeNavigationOnMobile">
    <aside class="sidebar">
      <router-link class="brand" to="/dashboard" aria-label="PulseFlow" @click="closeNavigationOnMobile">
        <span class="brand-mark"><el-icon><Lightning /></el-icon></span>
        <span class="sidebar-label">PulseFlow</span>
      </router-link>
      <nav id="console-navigation" class="nav-list" aria-label="主导航">
        <router-link
          v-for="item in navItems"
          :key="item.to"
          :to="item.to"
          class="nav-item"
          :class="{ 'nav-active': route.path === item.to || route.path.startsWith(item.to + '/') }"
          :aria-label="item.label"
          :title="collapsed ? item.label : undefined"
          @click="closeNavigationOnMobile"
        >
          <el-icon><component :is="item.icon" /></el-icon>
          <span class="sidebar-label">{{ item.label }}</span>
        </router-link>
      </nav>
      <div class="sidebar-footer">
        <el-dropdown trigger="click" placement="top-start" @command="signOut">
          <button type="button" class="operator" aria-label="账号菜单" :title="collapsed ? '账号菜单' : undefined">
            <span class="operator-avatar"><el-icon><User /></el-icon></span>
            <span class="sidebar-label">{{ auth.session?.displayName || '运营员' }}</span>
          </button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item command="logout" :disabled="signingOut">退出登录</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
        <button
          type="button"
          class="collapse-button"
          :aria-label="collapsed ? '展开导航' : '收起导航'"
          :aria-expanded="!collapsed"
          aria-controls="console-navigation"
          @click="collapsed = !collapsed"
        >
          <el-icon><ArrowRight v-if="collapsed" /><ArrowLeft v-else /></el-icon>
        </button>
      </div>
    </aside>
    <div v-if="!collapsed" class="nav-backdrop" aria-hidden="true" @click="closeNavigationOnMobile" />

    <main class="main-column">
      <div class="page-content"><router-view /></div>
    </main>
  </div>
</template>
