import { createRouter, createWebHistory } from 'vue-router'

import { useAuthStore } from '@/stores/auth'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/login', name: 'login', /** 在路由首次需要时动态导入对应页面或布局，由构建工具按模块拆分加载。 */ component: () => import('@/views/Login.vue'), meta: { public: true } },
    {
      path: '/',
      /**
       * 在路由首次需要时动态导入对应页面或布局，由构建工具按模块拆分加载。
       */
      component: () => import('@/layouts/AppShell.vue'),
      children: [
        { path: '', redirect: '/dashboard' },
        { path: 'dashboard', name: 'dashboard', /** 在路由首次需要时动态导入对应页面或布局，由构建工具按模块拆分加载。 */ component: () => import('@/views/Dashboard.vue'), meta: { title: '运营总览' } },
        { path: 'investigations/:id?', name: 'investigations', /** 在路由首次需要时动态导入对应页面或布局，由构建工具按模块拆分加载。 */ component: () => import('@/views/Investigations.vue'), meta: { title: '增长调查' } },
        { path: 'campaigns', name: 'campaigns', /** 在路由首次需要时动态导入对应页面或布局，由构建工具按模块拆分加载。 */ component: () => import('@/views/Campaigns.vue'), meta: { title: '营销活动' } },
        { path: 'campaigns/:id', name: 'campaign-detail', /** 在路由首次需要时动态导入对应页面或布局，由构建工具按模块拆分加载。 */ component: () => import('@/views/CampaignDetail.vue'), meta: { title: '活动详情' } },
        { path: 'users', name: 'users', /** 在路由首次需要时动态导入对应页面或布局，由构建工具按模块拆分加载。 */ component: () => import('@/views/Users.vue'), meta: { title: '用户管理' } },
        { path: 'users/:id', name: 'user-detail', /** 在路由首次需要时动态导入对应页面或布局，由构建工具按模块拆分加载。 */ component: () => import('@/views/UserDetail.vue'), meta: { title: '用户详情' } },
        { path: 'events', name: 'events', /** 在路由首次需要时动态导入对应页面或布局，由构建工具按模块拆分加载。 */ component: () => import('@/views/Events.vue'), meta: { title: '行为事件' } },
        { path: 'deliveries', name: 'deliveries', /** 在路由首次需要时动态导入对应页面或布局，由构建工具按模块拆分加载。 */ component: () => import('@/views/Deliveries.vue'), meta: { title: '触达任务' } },
        { path: 'attribution', name: 'attribution', /** 在路由首次需要时动态导入对应页面或布局，由构建工具按模块拆分加载。 */ component: () => import('@/views/Attribution.vue'), meta: { title: '效果归因' } },
        { path: 'system', name: 'system', /** 在路由首次需要时动态导入对应页面或布局，由构建工具按模块拆分加载。 */ component: () => import('@/views/System.vue'), meta: { title: '系统管理' } },
      ],
    },
  ],
})

// 导航前恢复当前会话：已登录用户离开登录页，未登录用户保留目标路径并转到登录页。
router.beforeEach(async (to) => {
  const auth = useAuthStore()
  if (to.name === 'login') {
    await auth.restore()
    if (auth.isAuthenticated) return { name: 'dashboard' }
    return true
  }
  await auth.restore()
  if (!auth.isAuthenticated) {
    return { name: 'login', query: { redirect: to.fullPath } }
  }
  return true
})

export default router
