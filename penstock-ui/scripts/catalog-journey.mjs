import assert from 'node:assert/strict'

const root = '/admin/api/v1'
const models = `${root}/logical-models`
const channels = `${root}/channels`

export async function checkCatalog(page, { screenshot, button, visible, link }) {
  const rows = page.locator('tbody tr')
  const row = name => rows.filter({ hasText: name })
  const detail = name => row(name).getByRole('button', { name: '详情' })
  const dialog = page.getByRole('dialog')
  const input = page.getByRole('searchbox', { name: '模型名称' })
  const filter = name => page.getByRole('combobox', { name })
  const search = async value => { await input.fill(value); await input.press('Enter') }
  const fits = async () => assert.ok(await page.evaluate(() =>
    globalThis.document.documentElement.scrollWidth <= globalThis.innerWidth
    && [...globalThis.document.querySelectorAll('dialog, tbody, td')].every(el => el.scrollWidth <= el.clientWidth + 1)))
  const get = async (suffix, action, status = 200) => {
    const response = page.waitForResponse(r => r.url().endsWith(suffix) && r.request().method() === 'GET')
    await action()
    const reply = await response
    assert.equal(reply.status(), status)
    assert.equal(reply.headers()['cache-control'], 'no-store')
    return (await reply.json()).data
  }

  const first = await get(`${models}?page=1&size=20`, () => link('模型与渠道').click())
  await visible('atlas/chat')
  assert.equal(first.total, 23)
  assert.equal(await rows.count(), 20)
  await fits()
  await screenshot('catalog-models')
  await page.reload()
  await visible('atlas/chat')
  await get(`${models}?page=2&size=20`, () => button('下一页').click())
  await visible('summit/chat')
  assert.equal(await rows.count(), 3)
  await get(`${models}?page=1&size=50`, () => filter('每页条数').selectOption({ label: '50 条 / 页' }))
  await visible('atlas/chat')
  assert.equal(await rows.count(), 23)
  await get(`${models}?page=1&size=20`, () => filter('每页条数').selectOption({ label: '20 条 / 页' }))

  // Hold a request, then release it after the replacement has rendered. No response fixtures.
  const held = Promise.withResolvers()
  await page.route('**/logical-models?*name=ember', route => { held.resolve(route) }, { times: 1 })
  await search('ember')
  await visible('正在读取目录…')
  await get(`${models}?page=1&size=20&name=atlas%2Fchat`, () => search('atlas/chat'))
  await visible('atlas/chat')
  await (await held.promise).continue()
  const modelId = first.items[0].id
  const openModel = detail('atlas/chat')
  await openModel.focus()
  await get(`${models}/${modelId}`, () => page.keyboard.press('Enter'))
  await dialog.getByText(modelId, { exact: true }).waitFor()
  await screenshot('catalog-model-detail')
  await page.keyboard.press('Escape')
  await dialog.waitFor({ state: 'hidden' })
  assert.ok(await openModel.evaluate(el => globalThis.document.activeElement === el))
  assert.equal(await rows.count(), 1)

  // A missing ID goes through the real proxy and the JAR's 404 handler.
  await page.route(`**${models}/${modelId}`, route => route.continue({
    url: new URL(`${models}/missing`, route.request().url()).href,
  }), { times: 1 })
  await openModel.click()
  await dialog.getByText(/RESOURCE_NOT_FOUND/).waitFor()
  await button('重试').click()
  await dialog.getByText(modelId, { exact: true }).waitFor()
  const filtered = await get(`${channels}?page=1&size=20&logicalModelId=${modelId}`,
    () => dialog.getByRole('button', { name: '查看渠道' }).click())
  await visible('secondary')
  assert.equal(filtered.total, 2)
  await get(`${channels}?page=1&size=20&logicalModelId=${modelId}&protocol=ANTHROPIC`,
    () => filter('协议').selectOption('ANTHROPIC'))
  await visible('共 1 条渠道')
  assert.equal(await rows.count(), 1)
  await filter('所属模型').selectOption({ label: 'atlas/reason' })
  await visible('没有匹配的渠道，请调整筛选条件。')
  const all = await get(`${channels}?page=1&size=20`, () => button('清除筛选').click())
  await visible('共 31 条渠道')
  await screenshot('catalog-channels')
  for (const name of ['atlas/chat', 'atlas/code']) {
    const record = all.items.find(item => item.channelId === 'primary' && item.logicalModelName === name)
    await get(`${channels}/${record.id}`, () => row(name).filter({ hasText: 'primary' }).getByRole('button').click())
    await dialog.getByText(record.id, { exact: true }).waitFor()
    await dialog.getByText(name, { exact: true }).waitFor()
    await button('关闭详情').click()
  }
  await get(`${channels}?page=2&size=20`, () => button('下一页').click())
  await visible('2 / 2')
  assert.equal(await rows.count(), 11)
  await page.setViewportSize({ width: 375, height: 812 })
  await button('切换深色主题').click()
  await filter('所属模型').selectOption({ label: 'atlas/chat' })
  await visible('共 2 条渠道')
  await fits()
  await screenshot('catalog-mobile-channels')
  await filter('所属模型').selectOption({ label: `zenith/${'x'.repeat(121)}` })
  await visible('共 1 条渠道')
  await fits()
  await detail('zenith/').click()
  await dialog.getByText('渠道目录 ID').waitFor()
  await fits()
  await screenshot('catalog-mobile-long')
  await page.keyboard.press('Escape')
  await button('模型').click()
  await search('ATLAS')
  await visible('没有匹配的模型，请调整筛选条件。')
  await fits()
  await screenshot('catalog-mobile-empty')
  await page.route('**/logical-models?*', route => route.abort(), { times: 1 })
  await button('清除筛选').click()
  await visible('无法连接管理服务，请检查网络后重试。')
  await button('重试').click()
  await visible('atlas/chat')
  await fits()
  await button('切换浅色主题').click()
  await page.setViewportSize({ width: 1280, height: 720 })
  await row('atlas/code').getByRole('button', { name: '查看渠道' }).click()
  await visible('共 1 条渠道')
  assert.equal(await filter('所属模型').inputValue(), first.items[1].id)
  assert.ok(await page.evaluate(() => Object.keys(globalThis.localStorage).every(key => key === 'theme')
    && !globalThis.sessionStorage.length && !globalThis.document.cookie))
  const denied = await page.evaluate(async base => Promise.all([
    ['/v1/models', 'GET'], ['/v1/chat/completions', 'POST'], ['/v1/messages', 'POST'],
    [`${base}/channels`, 'POST'], [`${base}/channels/unknown/test`, 'GET'],
    [`${base}/logical-models?unknown=1`, 'GET'],
  ].map(async ([path, method]) => (await fetch(path, { method })).status)), root)
  assert.ok(denied.every(status => status === 404))
  console.info('Catalog: lists, details, filtering, pagination, keyboard, 375px, retry, 404 and proxy boundaries passed')
}
