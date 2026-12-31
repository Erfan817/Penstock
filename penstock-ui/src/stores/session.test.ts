import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory } from 'vue-router'
import { useSession } from './session'
import { makeRouter } from '../router'
import type { AdminIdentity, Current } from '../api/generated'

const fetcher = vi.fn<typeof fetch>()
const credentials = { username: 'demo', password: 'test-only' }
const identity: AdminIdentity = { username: credentials.username, role: 'ADMIN' }
function ok(data: unknown) {
  return Response.json({ code: 'OK', data })
}
function session(overrides: Partial<Current> = {}) {
  return ok({ identity, csrfToken: 'test-csrf', expiresAt: new Date(Date.now() + 60_000).toISOString(), ...overrides })
}
function denied(status = 401) {
  return Response.json({ code: 'AUTHENTICATION_FAILED', message: 'private diagnostic' }, { status })
}

beforeEach(() => {
  setActivePinia(createPinia())
  vi.useFakeTimers()
  vi.stubGlobal('location', { protocol: 'https:' })
  vi.stubGlobal('fetch', fetcher.mockReset())
})
afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

it('never posts credentials over HTTP', async () => {
  vi.stubGlobal('location', { protocol: 'http:' })
  const store = useSession()
  await store.login(credentials)
  expect(store.error).toContain('HTTPS')
  expect(fetcher).not.toHaveBeenCalled()
})

it('uses the login header once and the in-memory token for logout, never in Pinia state', async () => {
  fetcher.mockResolvedValueOnce(session()).mockResolvedValueOnce(ok({ loggedOut: true }))
  const store = useSession()
  await Promise.all([store.login(credentials), store.login(credentials)])
  expect(fetcher).toHaveBeenCalledTimes(1)
  const [url, init] = fetcher.mock.calls[0]!
  expect(url).toBe('/admin/api/v1/auth/login')
  expect(init).toMatchObject({ method: 'POST', mode: 'same-origin', credentials: 'same-origin', cache: 'no-store', redirect: 'error' })
  expect(new Headers(init?.headers).get('X-CSRF-Token')).toBe('login')
  expect(JSON.parse(String(init?.body))).toEqual(credentials)
  expect(JSON.stringify(store.$state)).not.toMatch(/test-csrf|test-only/)
  await store.logout()
  expect(new Headers(fetcher.mock.calls[1]![1]?.headers).get('X-CSRF-Token')).toBe('test-csrf')
  expect(store.current).toBeUndefined()
  expect(store.notice).toContain('已安全退出')
})

it('deduplicates restoration and clears the identity at absolute expiry', async () => {
  fetcher.mockResolvedValueOnce(session())
  const store = useSession()
  await Promise.all([store.restore(), store.restore()])
  expect(fetcher).toHaveBeenCalledTimes(1)
  expect(store.current?.identity).toEqual(identity)
  vi.advanceTimersByTime(60_000)
  expect(store.current).toBeUndefined()
  expect(store.notice).toContain('过期')
})

it('does not claim logout or replay a write on a network error', async () => {
  fetcher.mockResolvedValueOnce(session()).mockRejectedValueOnce(new Error('private diagnostic')).mockResolvedValueOnce(denied())
  const store = useSession()
  await store.restore()
  await store.logout()
  expect(fetcher).toHaveBeenCalledTimes(2)
  expect(store.error).toContain('未能确认退出')
  expect(store.error).not.toContain('private')
  expect(store.current).toBeDefined()
  await store.logout()
  expect(store.current).toBeUndefined()
  expect(store.notice).toContain('失效')
})

it('does not reflect authentication error bodies or distinguish account existence', async () => {
  fetcher.mockResolvedValueOnce(denied())
  const store = useSession()
  await store.login(credentials)
  expect(store.error).toContain('用户名或密码不正确')
  expect(store.error).not.toContain('private')
})

it('honors Retry-After without automatic retries', async () => {
  fetcher.mockResolvedValueOnce(Response.json({ code: 'RPM_LIMIT_EXCEEDED' }, {
    status: 429, headers: { 'Retry-After': '900' },
  })).mockImplementationOnce(async () => session())
  const store = useSession()
  await store.login(credentials)
  expect(store.retryAt).toBe(Date.now() + 900_000)
  expect(store.error).toContain('RPM_LIMIT_EXCEEDED')
  await store.login(credentials)
  vi.advanceTimersByTime(900_000)
  expect(fetcher).toHaveBeenCalledTimes(1)
  await store.login(credentials)
  expect(store.current).toBeDefined()
})

it('fails closed on malformed sessions or service errors and supports retry', async () => {
  fetcher.mockResolvedValueOnce(session({ identity: { ...identity, role: 'TENANT_OWNER' } }))
    .mockResolvedValueOnce(new Response('private', { status: 503 })).mockResolvedValueOnce(session())
  const store = useSession()
  await store.restore()
  expect(store.current).toBeUndefined()
  expect(store.restoreFailed).toBe(true)
  await store.restore()
  expect(store.current).toBeUndefined()
  expect(store.error).toContain('503')
  await store.restore()
  expect(store.restoreFailed).toBe(false)
  expect(store.current).toBeDefined()
})

it('guards direct navigation, refuses role and redirect parameters and leaves unknown paths to 404', async () => {
  fetcher.mockResolvedValueOnce(denied()).mockResolvedValueOnce(session())
  const router = makeRouter(createMemoryHistory())
  await router.push('/platform?role=ADMIN')
  expect(router.currentRoute.value.fullPath).toBe('/login')
  await useSession().login(credentials)
  await router.push('/login?redirect=https://example.invalid')
  expect(router.currentRoute.value.fullPath).toBe('/session')
  await router.push('/tenant')
  expect(router.currentRoute.value.path).toBe('/403')
  await router.push('/platform')
  expect(router.currentRoute.value.path).toBe('/platform')
  await router.push('/routing')
  expect(router.currentRoute.value.path).toBe('/routing')
  await router.push('/missing')
  expect(router.currentRoute.value.meta.title).toBe('页面不存在')
})

it('guards the catalog against direct tenant navigation, even with an ADMIN query', async () => {
  const store = useSession()
  store.ready = true
  store.current = {
    identity: { role: 'TENANT_OWNER', username: 'tenant', tenantId: crypto.randomUUID() },
    expiresAt: new Date(Date.now() + 60_000).toISOString(),
  }
  const router = makeRouter(createMemoryHistory())
  await router.push('/routing?role=ADMIN')
  expect(router.currentRoute.value.path).toBe('/403')
  expect(fetcher).not.toHaveBeenCalled()
  store.invalidate()
  await router.push('/routing')
  expect(router.currentRoute.value.path).toBe('/login')
})
