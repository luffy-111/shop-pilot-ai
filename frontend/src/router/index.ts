import { createRouter, createWebHistory } from 'vue-router'
import { navigation } from './navigation'
import type { useAuthStore } from '../stores/auth'

export type AppRole = 'MERCHANT_ADMIN' | 'SYSTEM_ADMIN'
export const MERCHANT_ADMIN_HOME = '/overview'
export const SYSTEM_ADMIN_HOME = '/admin'

const pages = {
  dashboard: () => import('../views/dashboard/DashboardView.vue'),
  products: () => import('../views/products/ProductsView.vue'),
  orders: () => import('../views/orders/OrdersView.vue'),
  assistant: () => import('../views/assistant/AssistantView.vue'),
  knowledge: () => import('../views/knowledge/KnowledgeView.vue'),
}

/** 按已核验角色计算安全登录落点，防止跨角色跳转。 */
export function loginDestination(value: unknown, role?: string | null) {
  if (role === 'SYSTEM_ADMIN') {
    return value === SYSTEM_ADMIN_HOME ? SYSTEM_ADMIN_HOME : SYSTEM_ADMIN_HOME
  }
  return typeof value === 'string' && navigation.some((entry) => entry.path === value)
    ? value : MERCHANT_ADMIN_HOME
}

export function createMerchantRouter(auth: ReturnType<typeof useAuthStore>) {
  const router = createRouter({
    history: createWebHistory(),
    routes: [
      { path: '/login', name: 'login', component: () => import('../views/auth/LoginView.vue') },
      {
        path: SYSTEM_ADMIN_HOME,
        name: 'system-admin',
        component: () => import('../views/admin/SystemAdminView.vue'),
        meta: { requiresAuth: true, allowedRole: 'SYSTEM_ADMIN' as AppRole, title: '平台管理入口' },
      },
      {
        path: '/',
        component: () => import('../layouts/MerchantLayout.vue'),
        meta: { requiresAuth: true, allowedRole: 'MERCHANT_ADMIN' as AppRole },
        children: [
          { path: '', redirect: { name: 'dashboard' } },
          ...navigation.map((entry) => ({
            path: entry.path.slice(1),
            name: entry.name,
            component: pages[entry.name],
            meta: { title: entry.label, allowedRole: 'MERCHANT_ADMIN' as AppRole },
          })),
        ],
      },
      { path: '/:pathMatch(.*)*', redirect: { name: 'dashboard' } },
    ],
  })

  router.beforeEach(async (to) => {
    await auth.restore()
    if (to.meta.requiresAuth && !auth.authenticated) {
      return { name: 'login', query: { redirect: to.path } }
    }
    if (to.name === 'login' && auth.authenticated) {
      return loginDestination(to.query.redirect, auth.role)
    }
    if (auth.authenticated) {
      const requiredRole = [...to.matched]
        .reverse()
        .map((record) => record.meta.allowedRole as AppRole | undefined)
        .find((value) => Boolean(value))
      if (requiredRole === 'SYSTEM_ADMIN' && auth.role !== 'SYSTEM_ADMIN') {
        return MERCHANT_ADMIN_HOME
      }
      if (requiredRole === 'MERCHANT_ADMIN' && auth.role !== 'MERCHANT_ADMIN') {
        return SYSTEM_ADMIN_HOME
      }
    }
  })
  router.afterEach((to) => {
    document.title = `${to.meta.title ?? '登录工作台'} · ShopPilot AI`
  })
  return router
}
