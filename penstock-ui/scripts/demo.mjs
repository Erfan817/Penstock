// Local, single-user HTTPS demo only. Never expose a development source tree to the browser.
import { execFileSync, spawn } from 'node:child_process'
import { argon2Sync, createHash, randomBytes, randomUUID, X509Certificate } from 'node:crypto'
import { mkdtempSync, readdirSync, readFileSync, rmSync } from 'node:fs'
import { request } from 'node:http'
import { createServer } from 'node:https'
import { createServer as createTcpServer } from 'node:net'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { once } from 'node:events'
import { stdin, stdout } from 'node:process'
import { setTimeout as delay } from 'node:timers/promises'
import { chromium } from 'playwright'
import { allowAdminRequest, developmentGateway } from './catalog-demo.mjs'

const testing = process.argv.includes('--test')
const emptyCatalog = testing && process.argv.includes('--empty-catalog')
const host = '127.0.0.1'
const jar = '../penstock-bootstrap/target/penstock-bootstrap-0.1.0-SNAPSHOT.jar'
const assets = new Map([['/index.html', readFileSync('dist/index.html')]])
for (const name of readdirSync('dist/assets')) {
  assets.set(`/assets/${name}`, readFileSync(join('dist/assets', name)))
}

// A fresh encrypted PKCS12 per run. Only the isolated browser trusts this public key.
function certificate() {
  const dir = mkdtempSync(join(tmpdir(), 'console-'))
  try {
    const passphrase = randomBytes(32).toString('hex')
    const path = join(dir, 'local.p12')
    const keytool = (...args) => execFileSync('keytool', [...args, '-alias', 'local', '-keystore', path,
      '-storetype', 'PKCS12', '-storepass:env', 'STORE_PASSWORD'],
    { env: { ...process.env, STORE_PASSWORD: passphrase }, stdio: ['ignore', 'pipe', 'pipe'] })
    keytool('-genkeypair', '-keyalg', 'EC', '-groupname', 'secp256r1', '-validity', '1',
      '-dname', `CN=${host}`, '-ext', `SAN=ip:${host}`)
    const cert = new X509Certificate(keytool('-exportcert'))
    const pin = createHash('sha256').update(cert.publicKey.export({ type: 'spki', format: 'der' })).digest('base64')
    return { pfx: readFileSync(path), passphrase, pin }
  } finally {
    rmSync(dir, { recursive: true })
  }
}

function passwordHash(message) {
  const nonce = randomBytes(16)
  const tag = argon2Sync('argon2id', { message, nonce, memory: 19456, passes: 2, parallelism: 1, tagLength: 32 })
  const encode = bytes => bytes.toString('base64').replace(/=+$/, '')
  return `$argon2id$v=19$m=19456,t=2,p=1$${encode(nonce)}$${encode(tag)}`
}

async function password(name) {
  if (testing) return randomBytes(32).toString('hex')
  if (!stdin.isTTY) throw new Error('请在交互式终端中运行演示。')
  stdout.write(`为 ${name} 设置临时密码（不回显，8–128 位可打印 ASCII 字符）：`)
  stdin.setRawMode(true)
  stdin.setEncoding('utf8')
  let value = ''
  try {
    for await (const chunk of stdin.iterator({ destroyOnReturn: false })) {
      for (const char of chunk) {
        if (char === '\u0003') throw new Error('已取消')
        if (char === '\r' || char === '\n') {
          if (value.length < 8 || !value.trim()) throw new Error('密码过短或全为空白')
          return value
        }
        if (char === '\b' || char === '\u007f') value = value.slice(0, -1)
        else if (/^[ -~]$/.test(char) && value.length < 128) value += char
        else throw new Error('不支持的输入或密码过长')
      }
    }
    throw new Error('输入已中断')
  } finally {
    stdin.setRawMode(false)
    stdin.pause()
    stdout.write('\n')
  }
}

let port
const tls = certificate()
const server = createServer(tls, (req, res) => {
  const path = req.url
  res.setHeader('Cache-Control', 'no-store')
  res.setHeader('X-Frame-Options', 'DENY')
  res.setHeader('X-Content-Type-Options', 'nosniff')
  if (req.headers.host !== `${host}:${server.address().port}`) return res.writeHead(400).end()
  if (allowAdminRequest(req.method, path)) {
    if ((req.headers.origin && req.headers.origin !== `https://${req.headers.host}`)
      || (req.headers['sec-fetch-site'] && !['same-origin', 'none'].includes(req.headers['sec-fetch-site']))) {
      return res.writeHead(403).end()
    }
    if (!port) return res.writeHead(503).end()
    const upstream = request({ host, port, path, method: req.method, headers: req.headers, timeout: 11_000 }, reply => {
      res.writeHead(reply.statusCode, reply.headers)
      reply.pipe(res)
    })
    upstream.on('timeout', () => upstream.destroy())
    upstream.on('error', () => { if (!res.headersSent) res.writeHead(502); res.end() })
    req.pipe(upstream)
    return
  }
  if (req.method !== 'GET' || path.startsWith('/admin/') || path.startsWith('/v1/')) return res.writeHead(404).end()
  const file = path.startsWith('/assets/') ? path : '/index.html'
  const data = assets.get(file)
  if (!data) return res.writeHead(404).end()
  res.setHeader('Content-Type', file.endsWith('.js') ? 'text/javascript' : file.endsWith('.css') ? 'text/css' : 'text/html; charset=utf-8')
  res.end(data)
})

async function startJar(origin, accounts, gateway) {
  const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => !/^(PENSTOCK_|SPRING_)/i.test(key)))
  const java = spawn('java', ['-jar', jar, '--spring.config.location=classpath:/application.yml',
    '--server.port=0', '--management.server.port=0',
    `--server.address=${host}`, `--management.server.address=${host}`], {
    env: { ...env, PENSTOCK_ADMIN_ORIGIN: origin, PENSTOCK_ADMIN_ACCOUNTS: JSON.stringify(accounts),
      PENSTOCK_ADMIN_ENABLED: 'true', SPRING_APPLICATION_JSON: JSON.stringify({ penstock: { gateway } }) },
    stdio: ['ignore', 'pipe', 'ignore'],
  })
  process.once('exit', () => java.kill())
  java.once('exit', () => { port = undefined })
  let spawnFailed = false
  java.once('error', () => { spawnFailed = true })
  let log = ''
  java.stdout.setEncoding('utf8').on('data', chunk => {
    // Boot starts the application listener first, then the separate management listener.
    log = (log + chunk).slice(-16384)
    const match = log.match(/Netty started on port (\d+)/)
    if (match && !port) port = Number(match[1])
  })
  for (let i = 0; i < 180; i++) {
    if (spawnFailed || java.exitCode !== null) throw new Error('JAR 启动失败，请检查 JDK 和 Maven 构建产物。')
    if (port) {
      const response = await fetch(`http://${host}:${port}/admin/api/v1/auth/me`, { signal: AbortSignal.timeout(3000) })
      if (response.status === 401 && (await response.json()).code === 'AUTHENTICATION_FAILED') return java
    }
    await delay(250)
  }
  throw new Error('管理服务启动超时。')
}

const admin = await password('demo-admin')
const owner = await password('demo-owner')
if (admin === owner) throw new Error('请为两个角色设置不同的临时密码。')
const tenantId = randomUUID()
// Even a single connection to any configured channel fails the journey.
let connections = 0
const sink = createTcpServer(socket => { connections++; socket.destroy() })
sink.listen(0, host)
await once(sink, 'listening')
server.listen(0, host)
await once(server, 'listening')
const origin = `https://${host}:${server.address().port}`
let java, browser
try {
  java = await startJar(origin, [
    { username: 'demo-admin', role: 'ADMIN', passwordHash: passwordHash(admin) },
    { username: 'demo-owner', role: 'TENANT_OWNER', tenantId, passwordHash: passwordHash(owner) },
  ], emptyCatalog ? { 'development-enabled': false } : developmentGateway(`http://${host}:${sink.address().port}`))
  browser = await chromium.launch({ channel: process.env.PLAYWRIGHT_CHANNEL || undefined, headless: testing,
    args: [`--ignore-certificate-errors-spki-list=${tls.pin}`] })
  const context = await browser.newContext({ baseURL: origin, locale: 'zh-CN', colorScheme: 'light' })
  const page = await context.newPage()
  if (testing) {
    const { run } = await import('./journey.mjs')
    await run(page, { admin, owner, tenantId, emptyCatalog })
  } else {
    console.info('请在独立浏览器窗口登录 demo-admin 或 demo-owner。关闭窗口结束演示。')
    await page.goto('/')
    await page.waitForEvent('close', { timeout: 0 })
  }
} finally {
  await browser?.close()
  server.close()
  java?.kill()
  sink.close()
}
if (connections) throw new Error('目录浏览触发了上游连接。')
console.info('Catalog: 0 upstream connections')
