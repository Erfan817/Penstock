import type {
  AdminLoginData, AdminLoginResponse, AdminLogoutData, AdminLogoutResponse,
  AdminMeData, AdminMeResponse, Current, Failure,
} from './generated'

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

export class AuthError extends Error {
  constructor(readonly status: number, message: string, readonly retryAfter = 0) {
    super(message)
  }
}

export function describe(error: unknown) {
  return error instanceof AuthError ? error.message : '无法连接管理服务，请检查网络后重试。'
}

async function request<T>(path: typeof me | typeof login | typeof logout, token?: string, body?: Credentials) {
  if (location.protocol !== 'https:') throw new AuthError(0, '请使用 HTTPS 地址访问控制台。')
  const headers = new Headers({ Accept: 'application/json' })
  if (path !== me) {
    if (!token) throw new AuthError(401, '会话已失效。')
    headers.set('X-CSRF-Token', token)
  }
  if (body) headers.set('Content-Type', 'application/json')
  const response = await fetch(path, {
    method: path === me ? 'GET' : 'POST', headers, body: JSON.stringify(body),
    mode: 'same-origin', credentials: 'same-origin', cache: 'no-store', redirect: 'error',
    signal: AbortSignal.timeout(10_000),
  })
  if (!response.ok) {
    const failure: Failure | null = await response.json().catch(() => null)
    const seconds = Number(response.headers.get('Retry-After'))
    const wait = response.status === 429 && Number.isSafeInteger(seconds) && seconds > 0 ? seconds : 0
    // Never display a proxy error body, unrecognised code or server-supplied message.
    if (failure && Object.hasOwn(messages, failure.code)) {
      throw new AuthError(response.status, `${messages[failure.code]} (${failure.code})`, wait)
    }
    throw new AuthError(response.status, `管理服务请求失败，请稍后重试。 (HTTP ${response.status})`, wait)
  }
  const result: T & { code: string } = await response.json()
  if (result.code !== 'OK') throw new AuthError(0, '管理服务响应异常，请刷新页面。')
  return result
}

export function createAuth() {
  // Keep the synchronizer token out of Pinia state, route parameters and storage.
  let csrf: string | undefined
  function accept({ identity, expiresAt, csrfToken }: Current): Session {
    const validRole = identity?.role === 'ADMIN' ? identity.tenantId == null
      : identity?.role === 'TENANT_OWNER' && !!identity.tenantId
    if (!validRole || !identity.username || !csrfToken || !Number.isFinite(Date.parse(expiresAt))) {
      throw new AuthError(0, '会话信息不完整，请刷新页面。')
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
      if (result.data.loggedOut !== true) throw new AuthError(0, '退出未确认，请重试。')
    },
    clear() { csrf = undefined },
  }
}
