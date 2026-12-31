import type {
  AdminLoginData, AdminLoginResponse, AdminLogoutData, AdminLogoutResponse,
  AdminMeData, AdminMeResponse, Current, Failure,
} from './generated'
import { AdminError, adminRequest } from './admin'

const login: AdminLoginData['url'] = '/admin/api/v1/auth/login'
const me: AdminMeData['url'] = '/admin/api/v1/auth/me'
const logout: AdminLogoutData['url'] = '/admin/api/v1/auth/logout'
export type Credentials = AdminLoginData['body']
export type Session = Omit<Current, 'csrfToken'>

const messages: Partial<Record<Failure['code'], string>> = {
  AUTHENTICATION_FAILED: '用户名或密码不正确，请重新输入。',
  INVALID_REQUEST: '请检查用户名与密码格式。',
  PAYLOAD_TOO_LARGE: '提交内容过长，请检查输入。',
  PERMISSION_DENIED: '请求被拒绝，请刷新页面并确认使用正确的控制台地址。',
  DEPENDENCY_UNAVAILABLE: '服务繁忙，请稍后再试。',
  RPM_LIMIT_EXCEEDED: '登录过于频繁，请稍后再试。',
}

async function request<T>(path: typeof me | typeof login | typeof logout, token?: string, body?: Credentials) {
  const headers = new Headers()
  if (path !== me) {
    if (!token) throw new AdminError(401, '会话已失效。')
    headers.set('X-CSRF-Token', token)
  }
  if (body) headers.set('Content-Type', 'application/json')
  return adminRequest<T>(path, messages, {
    method: path === me ? 'GET' : 'POST', headers, body: JSON.stringify(body),
  })
}

export function createAuth() {
  // Keep the synchronizer token out of Pinia state, route parameters and storage.
  let csrf: string | undefined
  function accept({ identity, expiresAt, csrfToken }: Current): Session {
    const validRole = identity?.role === 'ADMIN' ? identity.tenantId == null
      : identity?.role === 'TENANT_OWNER' && !!identity.tenantId
    if (!validRole || !identity.username || !csrfToken || !Number.isFinite(Date.parse(expiresAt))) {
      throw new AdminError(0, '会话信息不完整，请刷新页面。')
    }
    csrf = csrfToken
    return { identity, expiresAt }
  }
  return {
    async login(credentials: Credentials) {
      const token: AdminLoginData['headers']['X-CSRF-Token'] = 'login'
      return accept((await request<AdminLoginResponse>(login, token, credentials)).data)
    },
    async me() {
      return accept((await request<AdminMeResponse>(me)).data)
    },
    async logout() {
      const result = await request<AdminLogoutResponse>(logout, csrf)
      if (result.data.loggedOut !== true) throw new AdminError(0, '退出未确认，请重试。')
    },
    clear() { csrf = undefined },
  }
}
