import { effectScope, nextTick, ref } from 'vue'
import { expect, it, vi } from 'vitest'
import { AdminError } from '../api/admin'
import { useCatalogQuery } from './useCatalogQuery'

function setup() {
  const scope = effectScope()
  const key = ref(0)
  const requests: { signal: AbortSignal, resolve: (value: string) => void, reject: (cause: Error) => void }[] = []
  const denied = vi.fn()
  const state = scope.run(() => useCatalogQuery(signal => {
    if (key.value < 0) return
    return new Promise<string>((resolve, reject) => requests.push({ signal, resolve, reject }))
  }, denied))!
  return { scope, key, requests, denied, ...state }
}

it('aborts obsolete reads and ignores late successes and stale access errors even if the transport ignores abort', async () => {
  const { scope, key, requests, denied, data, loading, error } = setup()
  key.value++
  await nextTick()
  key.value++
  await nextTick()
  expect(requests.map(r => r.signal.aborted)).toEqual([true, true, false])
  requests[2]!.resolve('latest')
  await nextTick()
  requests[0]!.resolve('stale')
  requests[1]!.reject(new AdminError(401, 'stale'))
  await nextTick()
  expect(data.value).toBe('latest')
  expect(loading.value).toBe(false)
  expect(error.value).toBe('')
  expect(denied).not.toHaveBeenCalled()
  scope.stop()
  expect(data.value).toBeUndefined()
})

it('drops old data on retry, masks network diagnostics and discards reads after disposal', async () => {
  const { scope, requests, data, loading, error, retry } = setup()
  requests[0]!.reject(new Error('private diagnostic'))
  await nextTick()
  expect(error.value).toContain('重试')
  expect(error.value).not.toContain('private')
  retry()
  await nextTick()
  expect(error.value).toBe('')
  requests[1]!.resolve('current')
  await nextTick()
  expect(data.value).toBe('current')
  retry()
  await nextTick()
  expect(data.value).toBeUndefined()
  expect(loading.value).toBe(true)
  scope.stop()
  expect(requests[2]!.signal.aborted).toBe(true)
  requests[2]!.resolve('late')
  await nextTick()
  expect(data.value).toBeUndefined()
})

it.each([401, 403])('delegates a current HTTP %i to the access boundary', async status => {
  const { scope, requests, data, denied } = setup()
  requests[0]!.reject(new AdminError(status, 'denied'))
  await nextTick()
  expect(denied).toHaveBeenCalledExactlyOnceWith(status)
  expect(data.value).toBeUndefined()
  scope.stop()
})
