import type { Failure, MissingResource } from './generated'

type Messages = Partial<Record<Failure['code'] | MissingResource['code'], string>>

export class AdminError extends Error {
  constructor(readonly status: number, message: string, readonly retryAfter = 0) {
    super(message)
  }
}

export function describe(error: unknown) {
  return error instanceof AdminError ? error.message : '无法连接管理服务，请检查网络后重试。'
}

export async function adminRequest<T>(path: string, messages: Messages, init: Pick<RequestInit, 'method' | 'headers' | 'body' | 'signal'> = {}) {
  if (location.protocol !== 'https:') throw new AdminError(0, '请使用 HTTPS 地址访问控制台。')
  const headers = new Headers(init.headers)
  headers.set('Accept', 'application/json')
  const timeout = AbortSignal.timeout(10_000)
  const response = await fetch(path, {
    method: init.method ?? 'GET', headers, body: init.body,
    mode: 'same-origin', credentials: 'same-origin', cache: 'no-store', redirect: 'error',
    signal: init.signal ? AbortSignal.any([init.signal, timeout]) : timeout,
  })
  if (!response.ok) {
    const failure: Failure | MissingResource | null = await response.json().catch(() => null)
    const seconds = Number(response.headers.get('Retry-After'))
    const wait = response.status === 429 && Number.isSafeInteger(seconds) && seconds > 0 ? seconds : 0
    // Never display a proxy error body, unrecognised code or server-supplied message.
    if (typeof failure?.code === 'string' && Object.hasOwn(messages, failure.code)) {
      throw new AdminError(response.status, `${messages[failure.code]} (${failure.code})`, wait)
    }
    throw new AdminError(response.status, `管理服务请求失败，请稍后重试。 (HTTP ${response.status})`, wait)
  }
  const result: T & { code: string } = await response.json()
  if (result.code !== 'OK') throw new AdminError(0, '管理服务响应异常，请刷新页面。')
  return result
}
