import { expect, test, type Page } from '@playwright/test'
import type { KnowledgeDocument } from '../src/types/knowledge'

const collection = /\/api\/v1\/knowledge\/documents(?:\?.*)?$/
const firstDetail = '**/api/v1/knowledge/documents/710'
const retryPath = '**/api/v1/knowledge/documents/709/reindex'
const time = '2026-12-05T03:20:00.000Z'
const docName = '演示售后服务规则.pdf'
const failedName = '演示门店标签.md'
const listing = (page: Page) => page.getByRole('table', { name: '文档列表' })
const row = (page: Page, name: string) => listing(page).getByRole('row').filter({ hasText: name })
const detail = (page: Page) => page.getByRole('dialog', { name: '文档详情' })
const uploadPanel = (page: Page) => page.getByRole('dialog', { name: '上传知识文档' })
const ok = (data: unknown) => ({ code: 'OK', message: '成功', data })
const pageOf = (...items: KnowledgeDocument[]) => ok({ items, page: 1, page_size: 10, total: String(items.length) })

function document(overrides: Partial<KnowledgeDocument> = {}): KnowledgeDocument {
  return {
    id: '710', original_filename: docName, file_type: 'PDF', file_size: '1536', index_status: 'READY',
    index_attempt: 1, chunk_count: 3, index_started_at: time,
    index_deadline_at: new Date(Date.now() + 120_000).toISOString(), index_finished_at: time,
    error_code: null, error_message: null, created_at: time, updated_at: time, ...overrides,
  }
}

function processing(overrides: Partial<KnowledgeDocument> = {}) {
  return document({ index_status: 'PROCESSING', chunk_count: null, index_finished_at: null, ...overrides })
}

async function signIn(page: Page) {
  await page.goto('/knowledge')
  await page.getByLabel('用户名').fill('merchant-demo')
  await page.getByLabel('密码', { exact: true }).fill('demo-only')
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page.getByRole('heading', { name: '知识库管理', exact: true })).toBeVisible()
}

async function openDetail(page: Page, name = docName) {
  await row(page, name).getByRole('button', { name: '查看详情' }).click()
  await expect(detail(page).getByRole('heading', { name, exact: true })).toBeVisible()
}

async function selectFile(page: Page, name: string, buffer: Buffer, mimeType = 'text/markdown') {
  await page.getByRole('button', { name: '上传文档', exact: true }).click()
  await uploadPanel(page).getByLabel('选择文件').setInputFiles({ name, mimeType, buffer })
}

function requestGate() {
  let release!: () => void
  const wait = new Promise<void>((resolve) => { release = resolve })
  return { wait, release }
}

test('V18 列表显示服务端字段，页码和条数按服务端分页', async ({ page }) => {
  await signIn(page)
  await expect(row(page, docName)).toContainText('1.5 KiB')
  await expect(row(page, docName)).toContainText('索引就绪')
  await expect(row(page, docName)).toContainText('2026/12/05 11:20')
  await expect(row(page, failedName)).toContainText('索引失败')
  await expect(listing(page).getByRole('row')).toHaveCount(11)
  const next = page.waitForRequest(collection)
  await page.getByRole('button', { name: '下一页' }).click()
  const params = new URL((await next).url()).searchParams
  expect(Object.fromEntries(params)).toEqual({ page: '2', page_size: '10' })
  await expect(listing(page).getByRole('row')).toHaveCount(2)
  await expect(page.getByRole('button', { name: '下一页' })).toBeDisabled()
  await page.getByLabel('每页条数').selectOption('20')
  await expect(listing(page).getByRole('row')).toHaveCount(12)
})

test('文件名与索引状态合并查询，清除筛选返回列表', async ({ page }) => {
  await signIn(page)
  await page.getByLabel('文件名称').fill(' 门店标签 ')
  await page.getByLabel('索引状态').selectOption('FAILED')
  const requested = page.waitForRequest(collection)
  await page.getByRole('button', { name: '查询', exact: true }).click()
  const params = new URL((await requested).url()).searchParams
  expect(Object.fromEntries(params)).toEqual({ page: '1', page_size: '10', keyword: '门店标签', index_status: 'FAILED' })
  await expect(row(page, failedName)).toHaveCount(1)
  await expect(row(page, docName)).toHaveCount(0)
  await page.getByRole('button', { name: '重置' }).click()
  await expect(row(page, docName)).toBeVisible()
})

for (const [name, mime, contents] of [
  ['测试门店规则.PDF', 'application/pdf', '%PDF-1.7\n测试'],
  ['测试活动说明.md', 'text/markdown', '# 测试活动说明\n'],
] as const) {
  test(`以真实浏览器 multipart 协议上传 ${name}`, async ({ page }) => {
    await signIn(page)
    await selectFile(page, name, Buffer.from(contents), mime)
    const posted = page.waitForRequest((request) => request.method() === 'POST' && collection.test(request.url()))
    const response = page.waitForResponse((result) => result.request().method() === 'POST' && collection.test(result.url()))
    await uploadPanel(page).getByRole('button', { name: '确认上传' }).click()
    const request = await posted
    const boundary = request.headers()['content-type']
    expect(boundary).toMatch(/^multipart\/form-data; boundary=/)
    expect(request.headers().authorization).toMatch(/^Bearer /)
    const saved = await response
    expect(saved.status()).toBe(201)
    expect(await saved.json()).toMatchObject({ data: {
      original_filename: name, file_size: String(Buffer.byteLength(contents)),
      file_type: mime === 'application/pdf' ? 'PDF' : 'MARKDOWN',
    } })
    await expect(page.getByText('文件已保存，索引就绪。')).toBeVisible()
    await expect(row(page, name)).toContainText('索引就绪')
  })
}

test('拦截非法扩展名、空文件和超过 10 MiB 的文件', async ({ page }) => {
  let posts = 0
  page.on('request', (request) => { if (request.method() === 'POST' && collection.test(request.url())) posts++ })
  await signIn(page)
  await selectFile(page, '非法.txt', Buffer.from('内容'))
  const input = uploadPanel(page).getByLabel('选择文件')
  await expect(uploadPanel(page).getByRole('alert')).toContainText('请选择 PDF 或 Markdown')
  await input.setInputFiles({ name: '空文件.md', mimeType: 'text/markdown', buffer: Buffer.alloc(0) })
  await expect(uploadPanel(page).getByRole('alert')).toContainText('文件为空')
  await input.setInputFiles({ name: '过大.pdf', mimeType: 'application/pdf', buffer: Buffer.alloc(10 * 1024 * 1024 + 1) })
  await expect(uploadPanel(page).getByRole('alert')).toContainText('10 MiB')
  await expect(uploadPanel(page).getByRole('button', { name: '确认上传' })).toBeDisabled()
  expect(posts).toBe(0)
})

test('上传期间防止重复提交，已保存的索引失败可从响应打开详情', async ({ page }) => {
  const gate = requestGate()
  let posts = 0
  await page.route(collection, async (route) => {
    if (route.request().method() !== 'POST') return route.fallback()
    posts++
    await gate.wait
    await route.fulfill({ status: 503, json: { code: 'INDEX_CONFIG_UNAVAILABLE', message: '/internal/private',
      data: { document_id: '709', index_status: 'FAILED', index_attempt: 1 } } })
  })
  await signIn(page)
  await selectFile(page, '测试等待.md', Buffer.from('内容'))
  try {
    await uploadPanel(page).getByRole('button', { name: '确认上传' }).dblclick()
    await expect(uploadPanel(page).getByRole('status')).toContainText('等待索引结果')
    await expect(uploadPanel(page).getByRole('button', { name: '正在处理请求' })).toBeDisabled()
    gate.release()
    await expect(page.getByRole('alert')).toContainText('文件已保存。知识库索引配置暂不可用')
    await expect(page.getByText('/internal/private')).toHaveCount(0)
    await page.getByRole('button', { name: '查看文档', exact: true }).click()
    await expect(detail(page).getByRole('heading', { name: failedName })).toBeVisible()
    expect(posts).toBe(1)
  } finally { gate.release() }
})

test('上传被拒绝时提示服务端约束，连接丢失时不自动重传', async ({ page }) => {
  let posts = 0
  await page.route(collection, (route) => {
    if (route.request().method() !== 'POST') return route.fallback()
    return ++posts === 1
      ? route.fulfill({ status: 415, json: { code: 'FILE_TYPE_UNSUPPORTED', message: 'ignored by frontend', data: null } })
      : route.abort('connectionreset')
  })
  await signIn(page)
  for (const message of ['请选择 PDF 或 Markdown', '暂时无法确认操作结果']) {
    await selectFile(page, '被拒绝的文档.pdf', Buffer.from('内容'), 'application/pdf')
    await uploadPanel(page).getByRole('button', { name: '确认上传' }).click()
    await expect(page.getByRole('alert')).toContainText(message)
  }
  expect(posts).toBe(2)
})

test('轮询和详情共用当前文档查询，网络异常不改变服务端处理状态', async ({ page }) => {
  await page.clock.install()
  const gate = requestGate()
  let calls = 0
  await page.route(collection, (route) => route.fulfill({ json: pageOf(processing()) }))
  await page.route(firstDetail, async (route) => {
    if (++calls === 1) {
      await gate.wait
      return route.abort('connectionreset')
    }
    return route.fulfill({ json: ok(document()) })
  })
  await signIn(page)
  await expect(row(page, docName)).toContainText('正在处理')
  await page.clock.runFor(2100)
  await expect.poll(() => calls).toBe(1)
  try {
    await row(page, docName).getByRole('button', { name: '查看详情' }).click()
    await expect(detail(page).getByText('正在读取详情')).toBeVisible()
    expect(calls).toBe(1)
    gate.release()
    await expect(detail(page).getByText('无法读取详情')).toBeVisible()
    await expect(row(page, docName)).toContainText('正在处理')
    await page.clock.runFor(4100)
    await expect(row(page, docName)).toContainText('索引就绪')
    await expect(detail(page)).toContainText('索引就绪')
    expect(calls).toBe(2)
    await page.clock.runFor(18_000)
    expect(calls).toBe(2)
  } finally { gate.release() }
})

test('五次自动查询后暂停，手动查询可确认索引就绪', async ({ page }) => {
  await page.clock.install()
  let calls = 0
  let ready = false
  await page.route(collection, (route) => route.fulfill({ json: pageOf(processing()) }))
  await page.route(firstDetail, (route) => {
    calls++
    return route.fulfill({ json: ok(ready ? document() : processing()) })
  })
  await signIn(page)
  await expect(row(page, docName)).toContainText('正在处理')
  for (const [index, delay] of [2000, 4000, 8000, 12000, 16000].entries()) {
    const response = page.waitForResponse(firstDetail)
    await page.clock.runFor(delay + 100)
    await response
    expect(calls).toBe(index + 1)
  }
  await expect(row(page, docName)).toContainText('自动查询已暂停')
  await page.clock.runFor(10_000)
  expect(calls).toBe(5)
  await openDetail(page)
  ready = true
  await detail(page).getByRole('button', { name: '刷新状态' }).click()
  await expect(detail(page)).toContainText('索引就绪')
  expect(calls).toBe(7)
})

test('服务端处理期限已过时仍显示 PROCESSING，手动详情可查询', async ({ page }) => {
  const expired = processing({ index_deadline_at: new Date(Date.now() - 10_000).toISOString() })
  let requests = 0
  await page.route(collection, (route) => route.fulfill({ json: pageOf(expired) }))
  await page.route(firstDetail, (route) => { requests++; return route.fulfill({ json: ok(expired) }) })
  await signIn(page)
  await expect(row(page, docName)).toContainText('自动查询已暂停')
  await expect(row(page, docName)).toContainText('正在处理')
  expect(requests).toBe(0)
  await openDetail(page)
  await expect(detail(page)).toContainText('可手动刷新状态')
  expect(requests).toBe(1)
})

test('V19 详情显示公开文档字段，FAILED 按当前尝试号重新索引', async ({ page }) => {
  await signIn(page)
  await openDetail(page, failedName)
  await expect(detail(page)).toContainText('索引尝试号')
  await expect(detail(page)).toContainText('处理期限')
  await expect(detail(page)).toContainText('文档索引处理失败')
  await expect(detail(page).getByRole('button', { name: /下载|删除|预览/ })).toHaveCount(0)
  const posted = page.waitForRequest(retryPath)
  await detail(page).getByRole('button', { name: '重新索引' }).click()
  expect((await posted).postDataJSON()).toEqual({ expected_index_attempt: 1 })
  await expect(detail(page)).toContainText('索引就绪')
  await expect(detail(page).locator('.record-facts').getByText('2', { exact: true })).toBeVisible()
  await expect(row(page, failedName)).toContainText('索引就绪')
  await expect(detail(page).getByRole('button', { name: '重新索引' })).toHaveCount(0)
})

test('重索引尝试号冲突后核对 V19，下一次手动请求使用最新尝试号', async ({ page }) => {
  const base = document({ id: '709', original_filename: failedName, file_type: 'MARKDOWN', index_status: 'FAILED' })
  let attempt = 1
  const posts: number[] = []
  await page.route('**/api/v1/knowledge/documents/709', (route) => route.fulfill({ json: ok({
    ...base, index_attempt: attempt, index_status: attempt === 3 ? 'READY' : 'FAILED',
  }) }))
  await page.route(retryPath, (route) => {
    posts.push(route.request().postDataJSON().expected_index_attempt)
    if (++attempt === 2) return route.fulfill({ status: 409, json: {
      code: 'INDEX_ATTEMPT_CONFLICT', message: '索引尝试号不匹配', data: null,
    } })
    return route.fulfill({ json: ok({ ...base, index_attempt: attempt, index_status: 'READY' }) })
  })
  await signIn(page)
  await openDetail(page, failedName)
  const button = detail(page).getByRole('button', { name: '重新索引', exact: true })
  await button.click()
  await expect(detail(page)).toContainText('索引尝试号已变化')
  await expect(detail(page).locator('.record-facts').getByText('2', { exact: true })).toBeVisible()
  expect(posts).toEqual([1])
  await button.click()
  await expect(detail(page)).toContainText('索引就绪')
  expect(posts).toEqual([1, 2])
})

test('迟到的详情和列表不会用较旧的尝试覆盖重索引结果', async ({ page }) => {
  const base = document({ id: '709', original_filename: failedName, file_type: 'MARKDOWN', index_status: 'FAILED' })
  const gate = requestGate()
  let details = 0
  await page.route('**/api/v1/knowledge/documents/709', async (route) => {
    if (++details > 1) await gate.wait
    await route.fulfill({ json: ok(base) })
  })
  await page.route(retryPath, (route) => route.fulfill({ json: ok({ ...base, index_status: 'READY', index_attempt: 2 }) }))
  await signIn(page)
  await openDetail(page, failedName)
  try {
    await detail(page).getByRole('button', { name: '刷新状态' }).click()
    await expect.poll(() => details).toBe(2)
    await detail(page).getByRole('button', { name: '重新索引' }).click()
    await expect(detail(page)).toContainText('索引就绪')
    gate.release()
    await expect(detail(page)).toContainText('本次索引状态为「索引就绪」')
    await expect(row(page, failedName)).toContainText('索引就绪')
  } finally { gate.release() }
})

test('列表网络异常可重试并显示空数据', async ({ page }) => {
  await page.route(collection, (route) => route.fulfill({ json: pageOf() }))
  await page.route(collection, (route) => route.abort('connectionreset'), { times: 1 })
  await signIn(page)
  await expect(page.getByText('文档加载失败')).toBeVisible()
  await page.getByRole('button', { name: '重试', exact: true }).click()
  await expect(page.getByText('暂无文档')).toBeVisible()
})

for (const [status, code, message] of [
  [403, 'MERCHANT_SCOPE_REQUIRED', '当前账号无权访问知识库'],
  [404, 'RESOURCE_NOT_FOUND', '当前环境的知识库文档管理尚未开放'],
  [503, 'INDEX_CONFIG_UNAVAILABLE', '知识库索引配置暂不可用'],
] as const) {
  test(`正确呈现 HTTP ${status} 门控或配置故障`, async ({ page }) => {
    await page.route(collection, (route) => route.fulfill({ status, json: { code, message: '/server/secret-location', data: null } }))
    await signIn(page)
    await expect(page.getByText(message, { exact: false })).toBeVisible()
    await expect(page.getByRole('button', { name: '上传文档' })).toBeDisabled()
    await expect(page.getByText('/server/secret-location')).toHaveCount(0)
    await expect(listing(page)).toHaveCount(0)
  })
}

test('知识库请求返回 401 时沿用认证失效处理', async ({ page }) => {
  await page.route(collection, (route) => route.fulfill({ status: 401, json: {
    code: 'AUTH_REQUIRED', message: '请先登录', data: null,
  } }))
  await page.goto('/knowledge')
  await page.getByLabel('用户名').fill('merchant-demo')
  await page.getByLabel('密码', { exact: true }).fill('demo-only')
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page.getByText('登录已失效，请重新登录。')).toBeVisible()
  await expect(page).toHaveURL(/\/login\?redirect=\/knowledge$/)
  expect(await page.evaluate(() => sessionStorage.length)).toBe(0)
})

for (const exit of ['切换页面', '退出登录'] as const) {
  test(`${exit}后取消在途查询及计时器`, async ({ page }) => {
    await page.clock.install()
    const gate = requestGate()
    let calls = 0
    await page.route(collection, (route) => route.fulfill({ json: pageOf(processing()) }))
    await page.route(firstDetail, async (route) => {
      calls++
      await gate.wait
      await route.fulfill({ json: ok(processing()) }).catch(() => undefined)
    })
    await signIn(page)
    await expect(row(page, docName)).toBeVisible()
    const sent = page.waitForRequest(firstDetail)
    await page.clock.runFor(2100)
    await sent
    const cancelled = page.waitForEvent('requestfailed', { predicate: (req) => req.url().endsWith('/documents/710') })
    try {
      if (exit === '退出登录') {
        await page.getByRole('button', { name: '用户菜单' }).click()
        await page.getByText('退出登录', { exact: true }).click()
        await expect(page).toHaveURL(/\/login/)
      } else {
        await page.getByRole('navigation', { name: '商家工作台导航' }).getByRole('link', { name: '经营概览' }).click()
        await expect(page).toHaveURL(/\/overview$/)
      }
      await cancelled
      await page.clock.runFor(17_000)
      expect(calls).toBe(1)
    } finally { gate.release() }
  })
}

for (const width of [1440, 1366, 1024, 390]) {
  test(`${width}px 下可使用文档列表与详情，页面无横向溢出`, async ({ page }) => {
    await page.setViewportSize({ width, height: 860 })
    await signIn(page)
    await expect(row(page, docName)).toBeVisible()
    expect(await page.evaluate(() => window.document.documentElement.scrollWidth)).toBeLessThanOrEqual(width)
    await openDetail(page)
    await expect(detail(page)).toContainText('索引就绪')
    expect(await detail(page).evaluate((panel) => panel.scrollWidth)).toBeLessThanOrEqual(width)
    await expect(detail(page).getByRole('button', { name: '重新索引' })).toHaveCount(0)
  })
}
