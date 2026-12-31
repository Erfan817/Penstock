import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { getChannel, getModel, listChannels, listModels } from './catalog'

// Inspect requests without manufacturing catalog responses. HTTP behavior is
// covered in the HTTPS journey against the packaged server.
const fetcher = vi.fn<typeof fetch>()
beforeEach(() => {
  vi.stubGlobal('location', { protocol: 'https:' })
  vi.stubGlobal('fetch', fetcher.mockReset().mockRejectedValue(new Error('offline')))
})
afterEach(() => { vi.unstubAllGlobals() })

it('encodes model names once and omits empty filters on paged requests', async () => {
  const { signal } = new AbortController()
  await expect(listModels({ page: 2, size: 20, name: 'a/b+c &?#中文' }, signal)).rejects.toThrow('offline')
  const [path, init] = fetcher.mock.calls[0]!
  const url = new URL(String(path), 'https://localhost')
  expect(url.pathname).toBe('/admin/api/v1/logical-models')
  expect(Object.fromEntries(url.searchParams)).toEqual({ page: '2', size: '20', name: 'a/b+c &?#中文' })
  expect(init).toMatchObject({ method: 'GET', mode: 'same-origin', credentials: 'same-origin', redirect: 'error', cache: 'no-store' })
  expect([...new Headers(init?.headers).keys()]).toEqual(['accept'])
  await expect(listChannels({ page: 1, size: 50, logicalModelId: '' }, signal)).rejects.toThrow('offline')
  expect(fetcher.mock.calls[1]?.[0]).toBe('/admin/api/v1/channels?page=1&size=50')
})

it('uses the opaque catalog ID, including its model part, for channel details', async () => {
  const { signal } = new AbortController()
  for (const id of ['a.primary', 'b.primary']) await expect(getChannel(id, signal)).rejects.toThrow('offline')
  expect(fetcher.mock.calls.map(([url]) => url)).toEqual(['/admin/api/v1/channels/a.primary', '/admin/api/v1/channels/b.primary'])
})

it('never sends malformed identifiers or queries over an insecure connection', async () => {
  const { signal } = new AbortController()
  await expect(getChannel('primary', signal)).rejects.toThrow('目录响应异常')
  await expect(getModel('../auth/me', signal)).rejects.toThrow('目录响应异常')
  vi.stubGlobal('location', { protocol: 'http:' })
  await expect(listModels({}, signal)).rejects.toThrow('HTTPS')
  expect(fetcher).not.toHaveBeenCalled()
})
