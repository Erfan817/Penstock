import { expect, it } from 'vitest'
import { allowAdminRequest } from './catalog-demo.mjs'

it('allows only the declared auth and catalog operations through the loopback proxy', () => {
  const accept = (method, path) => allowAdminRequest(method, `/admin/api/v1/${path}`)
  for (const path of ['auth/me', 'logical-models', 'logical-models?name=atlas%2Fchat&page=1&size=20',
    'logical-models/abc', 'channels', 'channels?logicalModelId=abc&protocol=OPENAI', 'channels/abc.primary']) {
    expect(accept('GET', path)).toBe(true)
    expect(accept('POST', path)).toBe(false)
    expect(accept('HEAD', path)).toBe(false)
  }
  for (const path of ['auth/login', 'auth/logout']) {
    expect(accept('POST', path)).toBe(true)
    expect(accept('GET', path)).toBe(false)
  }
  for (const path of ['channels/abc.primary/test', 'channels/abc.primary?name=abc', 'channels/..',
    'channels?page=1&page=2', 'channels?name=abc', 'logical-models?protocol=OPENAI',
    'logical-models/%2F', 'logical-models/abc/def', 'logical-models/abc?size=1', 'auth/me?name=x', 'audit']) {
    expect(accept('GET', path)).toBe(false)
  }
  expect(allowAdminRequest('GET', '/v1/models')).toBe(false)
  expect(allowAdminRequest('POST', '/v1/messages')).toBe(false)
  expect(allowAdminRequest('POST', '/v1/chat/completions')).toBe(false)
})
