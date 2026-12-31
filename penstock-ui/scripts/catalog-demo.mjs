import { randomBytes } from 'node:crypto'

// The JAR projects its own startup catalog from this development configuration.
export function developmentGateway(origin) {
  const names = [
    'atlas/chat', 'atlas/code', 'atlas/reason', 'ember/brief', 'ember/chat', 'ember/code',
    'harbor/assist', 'harbor/chat', 'harbor/translate', 'lumen/chat', 'lumen/code', 'lumen/write',
    'nova/brief', 'nova/chat', 'nova/reason', 'orbit/chat', 'orbit/code', 'orbit/translate',
    'river/chat', 'river/write', 'summit/chat', 'summit/code', `zenith/${'x'.repeat(121)}`,
  ]
  const secret = () => randomBytes(32).toString('hex')
  function channel(id, protocol) {
    return { id, protocol, 'base-url': origin, 'physical-model': 'local-only', 'api-key': secret() }
  }
  return {
    'development-enabled': true, 'access-key': secret(),
    models: names.map((name, i) => ({
      name, 'max-output-tokens': 1024 * (2 ** (i % 4)),
      channels: i === names.length - 1 ? [channel('z'.repeat(64), 'OPENAI')]
        : i % 3 === 0 ? [channel('primary', 'OPENAI'), channel('secondary', 'ANTHROPIC')]
          : [channel('primary', i % 3 === 1 ? 'ANTHROPIC' : 'OPENAI')],
    })),
  }
}

export function allowAdminRequest(method, path) {
  if (method === 'POST') return /^\/admin\/api\/v1\/auth\/(login|logout)$/.test(path)
  if (method !== 'GET') return false
  if (path === '/admin/api/v1/auth/me') return true
  const [resource, query] = path.split('?')
  if (query === undefined) {
    return /^\/admin\/api\/v1\/logical-models(\/[A-Za-z0-9_-]{1,512})?$/.test(resource)
      || /^\/admin\/api\/v1\/channels(\/[A-Za-z0-9_-]{1,512}\.[A-Za-z0-9_-]{1,64})?$/.test(resource)
  }
  if (!query || path.includes('?', resource.length + 1)) return false
  const allowed = resource === '/admin/api/v1/logical-models' ? ['page', 'size', 'name']
    : resource === '/admin/api/v1/channels' ? ['page', 'size', 'logicalModelId', 'protocol'] : []
  const params = new URLSearchParams(query)
  return params.size > 0 && [...params.keys()].every(key => allowed.includes(key) && params.getAll(key).length === 1)
}
