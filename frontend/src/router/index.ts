import { createRouter, createWebHistory } from 'vue-router'
import { navigation } from './navigation'
import type { useAuthStore } from '../stores/auth'

const pages = {
  dashboard: () => import('../views/dashboard/DashboardView.vue'),
  products: () => import('../views/products/ProductsView.vue'),
  orders: () => import('../views/orders/OrdersView.vue'),
  assistant: () => import('../views/assistant/AssistantView.vue'),
  knowledge: () => import('../views/knowledge/KnowledgeView.vue'),
}

export function loginDestination(value: unknown) {
  return typeof value === 'string' && navigation.some((entry) => entry.path === value)
    ? value : '/overview'
}

export function createMerchantRouter(auth: ReturnType<typeof useAuthStore>) {
  const router = createRouter({
    history: createWebHistory(),
    routes: [
      { path: '/login', name: 'login', component: () => import('../views/auth/LoginView.vue') },
      {
        path: '/',
        component: () => import('../layouts/MerchantLayout.vue'),
        meta: { requiresAuth: true },
        children: [
          { path: '', redirect: { name: 'dashboard' } },
          ...navigation.map((entry) => ({
            path: entry.path.slice(1),
            name: entry.name,
            component: pages[entry.name],
            meta: { title: entry.label },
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
    if (to.name === 'login' && auth.authenticated) return loginDestination(to.query.redirect)
  })
  router.afterEach((to) => {
    document.title = `${to.meta.title ?? '登录商家工作台'} · ShopPilot AI`
  })
  return router
}
