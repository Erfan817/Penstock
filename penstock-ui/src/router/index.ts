import { createRouter, type RouterHistory } from 'vue-router'
import type { Session } from '../api/auth'
import { useSession } from '../stores/session'
import LoginView from '../views/LoginView.vue'
import SessionView from '../views/SessionView.vue'
import ScopeView from '../views/ScopeView.vue'
import ErrorView from '../views/ErrorView.vue'

export type Role = Session['identity']['role']
export const roleNames: Record<Role, string> = { ADMIN: '平台管理员', TENANT_OWNER: '租户负责人' }
export const pages = [
  { path: '/session', component: SessionView, meta: { title: '当前会话', icon: 'user', roles: ['ADMIN', 'TENANT_OWNER'] as Role[] } },
  { path: '/platform', component: ScopeView, meta: { title: '平台访问范围', icon: 'layers', roles: ['ADMIN'] as Role[] } },
  { path: '/routing', component: () => import('../views/CatalogView.vue'), meta: { title: '模型与渠道', icon: 'routing', roles: ['ADMIN'] as Role[] } },
  { path: '/tenant', component: ScopeView, meta: { title: '我的租户', icon: 'layers', roles: ['TENANT_OWNER'] as Role[] } },
] as const

export function makeRouter(history: RouterHistory) {
  const router = createRouter({
    history, strict: true, sensitive: true,
    routes: [
      { path: '/', redirect: '/session' },
      { path: '/login', component: LoginView, meta: { title: '登录' } },
      ...pages,
      { path: '/403', component: ErrorView, meta: { title: '无权访问' } },
      { path: '/:pathMatch(.*)*', component: ErrorView, meta: { title: '页面不存在' } },
    ],
  })
  router.beforeEach(async (to) => {
    const session = useSession()
    if (!session.ready) await session.restore()
    session.expire()
    if (!session.current) return to.path === '/login' || '/login'
    if (to.path === '/login') return '/session'
    const roles = to.meta.roles as Role[] | undefined
    if (roles && !roles.includes(session.current.identity.role)) return '/403'
  })
  return router
}
