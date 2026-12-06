import { expect, test, type Page } from '@playwright/test'
import type { ExecutionView, Message, MessageHistory } from '../src/types/assistant'
import { RECOVERY_STORAGE_KEY } from '../src/utils/recoveryStorage'

const chat = '**/api/v1/chat/stream'
const status = '**/api/v1/agent-executions/807'
const history = /\/api\/v1\/conversations\/301\/messages\?/
const time = '2026-12-05T07:20:00.000Z'
const question = '断线核验测试问题'
const temporary = '断线前的临时文字'
const answer = '这是已保存的核验答复。'
const source = { document_id: '81', chunk_id: 'fixture-1', original_filename: '测试统计说明.pdf', page: 3, heading: '销售统计' }
const transcript = (page: Page) => page.getByRole('region', { name: '对话消息' })
const recovery = (page: Page) => page.getByRole('region', { name: '执行恢复' })
const query = (page: Page) => recovery(page).getByRole('button', { name: '查询执行结果' })
const composer = (page: Page) => page.getByRole('textbox', { name: '输入经营问题' })
const savedUser: Message = { id: '908', execution_id: '807', seq_no: '9007199254740994', role: 'USER',
  content: question, status: 'COMPLETE', sources: null, created_at: time }
const savedAnswer: Message = { ...savedUser, id: '909', seq_no: '9007199254740995', role: 'ASSISTANT',
  content: answer, sources: [source, source] }

const ok = (data: ExecutionView | MessageHistory) => ({ code: 'OK', message: '成功', data })
const pageOf = (items: Message[], next: string | null = null) => ok({
  items, page_size: 20, has_more: next !== null, next_before_seq_no: next,
})
const storage = (page: Page) => page.evaluate((key) => sessionStorage.getItem(key), RECOVERY_STORAGE_KEY)

async function signIn(page: Page) {
  await page.goto('/assistant')
  await page.getByLabel('用户名').fill('merchant-demo')
  await page.getByLabel('密码', { exact: true }).fill('demo-only')
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page.getByText('历史演示回复', { exact: true })).toBeVisible()
}

async function ask(page: Page) {
  await composer(page).fill(question)
  await page.getByRole('button', { name: '发送', exact: true }).click()
}

function wire(conversation: string) {
  let seq = 0
  return (event: string, fields: object) => `event: ${event}\ndata: ${JSON.stringify({
    requestId: '909d3360-e394-45c2-bcb6-e98fc30369fe', execution_id: '807', conversation_id: conversation,
    seq: ++seq, timestamp: time, ...fields,
  })}\n\n`
}

async function disconnect(page: Page, finish = false) {
  let key = ''
  let posts = 0
  let gets = 0
  let conversation = '301'
  await page.route(chat, (route) => {
    posts++
    const request = route.request().postDataJSON()
    key = request.client_request_id
    conversation = request.conversation_id
    const event = wire(conversation)
    const delta = event('status', { stage: 'accepted', message: '已登记执行' }) + event('delta', { text: temporary })
    const done = finish ? event('done', { status: 'FAILED', persisted: false, assistant_message_id: null,
      duration_ms: null, prompt_tokens: null, completion_tokens: null }) : ''
    return route.fulfill({ contentType: 'text/event-stream', body: delta + done })
  })
  page.on('request', (request) => { if (request.url().endsWith('/agent-executions/807')) gets++ })
  return {
    key: () => key, posts: () => posts, gets: () => gets,
    view: (state: ExecutionView['status'], overrides: Partial<ExecutionView> = {}) => ok({
      id: '807', conversation_id: conversation, client_request_id: key, status: state, started_at: time,
      deadline_at: new Date(Date.now() + 60_000).toISOString(), finished_at: state === 'RUNNING' ? null : time,
      duration_ms: null, prompt_tokens: null, completion_tokens: null,
      assistant_message_id: state === 'SUCCEEDED' || state === 'PARTIAL' ? '909' : null,
      error_code: null, error_message: null, ...overrides,
    }),
  }
}

async function serveSaved(page: Page, messages: Message[] = [savedUser, savedAnswer]) {
  await page.route(history, (route) => route.fulfill({ json: pageOf(messages) }))
}

test('断线后 RUNNING 转成功，只用已保存的正文和引用替换临时内容并去重', async ({ page }) => {
  const mock = await disconnect(page)
  let checks = 0
  await page.route(status, (route) => route.fulfill({ json: mock.view(checks++ === 0 ? 'RUNNING' : 'SUCCEEDED') }))
  await signIn(page)
  await serveSaved(page, [savedAnswer, savedUser, savedAnswer])
  await ask(page)
  await expect(recovery(page)).toContainText('任务仍在处理中')
  await expect(transcript(page)).toContainText('临时内容 · 尚未核实')
  await composer(page).press('Enter')
  await expect(recovery(page)).toContainText('已恢复回答')
  await expect(transcript(page)).not.toContainText(temporary)
  await expect(transcript(page).getByText(answer, { exact: true })).toHaveCount(1)
  await expect(transcript(page).getByText(question, { exact: true })).toHaveCount(1)
  const citations = transcript(page).getByRole('region', { name: '参考来源' }).filter({ hasText: source.original_filename })
  await expect(citations.locator('li')).toHaveCount(1)
  await expect(citations).toContainText('第 3 页')
  await expect(citations).toContainText('销售统计')
  expect((await transcript(page).innerText()).indexOf(question)).toBeLessThan((await transcript(page).innerText()).indexOf(answer))
  expect(mock.posts()).toBe(1)
  expect(mock.gets()).toBe(2)
  expect(await storage(page)).toBeNull()
})

for (const [state, label] of [['PARTIAL', '已恢复部分回答'], ['FAILED', '请求执行失败'], ['INTERRUPTED', '执行已中断']] as const) {
  test(`恢复 ${state} 终态，保留公开错误和实际存在的已保存回复`, async ({ page }) => {
    const mock = await disconnect(page)
    await page.route(status, (route) => route.fulfill({ json: mock.view(state, {
      error_message: '本轮公开错误说明。', assistant_message_id: state === 'FAILED' ? null : '909',
    }) }))
    await signIn(page)
    await serveSaved(page, state === 'FAILED' ? [savedUser] : [savedUser, { ...savedAnswer, status: 'PARTIAL' }])
    await ask(page)
    await expect(recovery(page)).toContainText(label)
    await expect(recovery(page)).toContainText('本轮公开错误说明。')
    await expect(transcript(page)).not.toContainText('执行成功')
    await expect(transcript(page).getByText(answer, { exact: true })).toHaveCount(state === 'FAILED' ? 0 : 1)
    expect(mock.posts()).toBe(1)
    expect(await storage(page)).toBeNull()
  })
}

test('首帧丢失在刷新后仍待确认，历史不会按时间或问题正文猜测，也不重发', async ({ page }) => {
  let posts = 0
  let checks = 0
  await page.route(chat, (route) => { posts++; return route.abort('connectionreset') })
  page.on('request', (request) => { if (request.url().includes('/agent-executions/')) checks++ })
  await signIn(page)
  await ask(page)
  await expect(recovery(page)).toContainText('请求执行结果待确认')
  expect(JSON.parse((await storage(page))!).pending[0]).toMatchObject({ executionId: null, connection: 'disconnected' })
  await serveSaved(page)
  await page.reload()
  await expect(recovery(page)).toContainText('请求执行结果待确认')
  await recovery(page).getByRole('button', { name: '刷新会话历史' }).click()
  await expect(transcript(page)).toContainText(answer)
  await expect(recovery(page)).toContainText('请求执行结果待确认')
  await expect(composer(page)).toHaveValue('')
  await composer(page).fill(question)
  await composer(page).press('Enter')
  expect(posts).toBe(1)
  expect(checks).toBe(0)
  await recovery(page).getByRole('button', { name: '结束本次核对' }).click()
  expect(await storage(page)).toBeNull()
  expect(posts).toBe(1)
})

test('未持久化的 done 必须重新核对，V16 短暂 503 后可恢复', async ({ page }) => {
  const mock = await disconnect(page, true)
  await page.route(status, (route) => route.fulfill({ json: mock.view('SUCCEEDED') }))
  await page.route(status, (route) => route.fulfill({ status: 503, json: {
    code: 'DATA_SERVICE_UNAVAILABLE', message: '数据服务暂时不可用', data: null,
  } }), { times: 1 })
  await signIn(page)
  await serveSaved(page)
  await ask(page)
  await expect(recovery(page)).toContainText('暂时无法获取执行状态，正在重试')
  await expect(recovery(page)).toContainText('已恢复回答')
  expect(mock.gets()).toBe(2)
  expect(mock.posts()).toBe(1)
})

test('V14 保留终态，手动核对必须在 BIGINT 分页中找到精确关联', async ({ page }) => {
  const mock = await disconnect(page)
  await page.route(status, (route) => route.fulfill({ json: mock.view('SUCCEEDED') }))
  await signIn(page)
  let available = false
  const older = '9007199254740996'
  const cursors: (string | null)[] = []
  await page.route(history, (route) => {
    const cursor = new URL(route.request().url()).searchParams.get('before_seq_no')
    cursors.push(cursor)
    if (cursor) return route.fulfill({ json: pageOf([savedAnswer, savedUser]) })
    return route.fulfill({ json: pageOf([
      { ...savedAnswer, execution_id: '808', content: '执行不匹配的回复' },
      { ...savedAnswer, id: '910', content: '消息号不匹配的回复' },
    ], available ? older : null) })
  })
  await ask(page)
  await expect(recovery(page)).toContainText('执行终态已确认，回复同步待确认')
  await expect(transcript(page)).toContainText('执行成功')
  await expect(transcript(page)).not.toContainText('不匹配的回复')
  available = true
  await query(page).click()
  await expect(recovery(page)).toContainText('已恢复回答')
  await expect(transcript(page)).toContainText(answer)
  expect(cursors).toEqual([null, null, older])
})

test('有限轮询达到六次仍显示处理中，手动查询可确认结果', async ({ page }) => {
  await page.clock.install()
  const mock = await disconnect(page)
  let complete = false
  await page.route(status, (route) => route.fulfill({ json: mock.view(complete ? 'SUCCEEDED' : 'RUNNING') }))
  await signIn(page)
  await serveSaved(page)
  await ask(page)
  await expect(recovery(page)).toContainText('任务仍在处理中')
  for (const [index, delay] of [1000, 2000, 3000, 5000, 8000].entries()) {
    await page.clock.runFor(delay + 100)
    await expect.poll(mock.gets).toBe(index + 2)
    await page.waitForFunction(() => document.querySelector('.execution-state')?.textContent === '执行中')
  }
  await expect(recovery(page)).toContainText('自动查询已暂停')
  await page.clock.runFor(10_000)
  expect(mock.gets()).toBe(6)
  complete = true
  await query(page).click()
  await expect(recovery(page)).toContainText('已恢复回答')
  expect(mock.gets()).toBe(7)
})

test('超过公开 deadline 的缓冲窗口时停止自动查询，403 后也不重试', async ({ page }) => {
  const mock = await disconnect(page)
  await page.route(status, (route) => mock.gets() === 1
    ? route.fulfill({ json: mock.view('RUNNING', { deadline_at: time }) })
    : route.fulfill({ status: 403, json: { code: 'MERCHANT_SCOPE_REQUIRED', message: '无权读取执行', data: null } }))
  await signIn(page)
  await ask(page)
  await expect(recovery(page)).toContainText('自动查询已暂停')
  expect(mock.gets()).toBe(1)
  await query(page).click()
  await expect(recovery(page)).toContainText('暂时无法获取执行状态')
  await expect(query(page)).toBeEnabled()
  expect(mock.gets()).toBe(2)
})

test('刷新恢复已知执行且存储只有元数据，正文和引用来自 V14', async ({ page }) => {
  const mock = await disconnect(page)
  let complete = false
  await page.route(status, (route) => route.fulfill({ json: mock.view(complete ? 'SUCCEEDED' : 'RUNNING') }))
  await signIn(page)
  await ask(page)
  await expect(recovery(page)).toContainText('任务仍在处理中')
  const metadata = (await storage(page))!
  expect(JSON.parse(metadata).pending).toEqual([{
    conversationId: '301', executionId: '807', clientRequestId: mock.key(),
    startedAt: expect.any(Number), connection: 'disconnected', lastStatus: 'RUNNING',
  }])
  for (const text of [question, temporary, answer, source.original_filename]) expect(metadata).not.toContain(text)
  await serveSaved(page)
  complete = true
  await page.reload()
  await expect(recovery(page)).toContainText('已恢复回答')
  await expect(transcript(page).getByText(answer, { exact: true })).toHaveCount(1)
  expect(mock.posts()).toBe(1)
})

test('切换会话时迟到的恢复结果只回原会话，重复切换不重复查询', async ({ page }) => {
  const mock = await disconnect(page)
  let resolve!: () => void
  const gate = new Promise<void>((done) => { resolve = done })
  await page.route(status, async (route) => {
    await gate
    await route.fulfill({ json: mock.view('SUCCEEDED') })
  })
  await signIn(page)
  await serveSaved(page)
  const sent = page.waitForRequest(status)
  await ask(page)
  await sent
  const threads = page.getByRole('navigation', { name: '会话列表' })
  const chooseB = () => threads.getByRole('button', { name: /订单口径演示/ }).click()
  const chooseA = () => threads.getByRole('button', { name: /销售统计演示/ }).click()
  try {
    await chooseB()
    const read = page.waitForResponse(history)
    resolve()
    await read
    await expect(transcript(page)).toContainText('另一会话的历史说明')
    await expect(transcript(page)).not.toContainText(answer)
    await expect(recovery(page)).toHaveCount(0)
    await chooseA()
    await expect(recovery(page)).toContainText('已恢复回答')
    await expect(transcript(page).getByText(answer, { exact: true })).toHaveCount(1)
    expect(mock.gets()).toBe(1)
  } finally { resolve() }
})

test('迟到的 RUNNING 查询不能改变已确认的成功终态', async ({ page }) => {
  const mock = await disconnect(page)
  let checks = 0
  await page.route(status, (route) => route.fulfill({ json: mock.view(checks++ === 0 ? 'SUCCEEDED' : 'RUNNING') }))
  await signIn(page)
  await ask(page)
  await expect(recovery(page)).toContainText('执行终态已确认')
  await query(page).click()
  await expect(recovery(page)).toContainText('本次查询与已确认的执行结果不一致')
  await expect(transcript(page)).toContainText('执行成功')
  await expect(recovery(page)).not.toContainText('任务仍在处理中')
})

test('退出后清除恢复元数据并停止后续查询', async ({ page }) => {
  await page.clock.install()
  const mock = await disconnect(page)
  await page.route(status, (route) => route.fulfill({ json: mock.view('RUNNING') }))
  await signIn(page)
  await ask(page)
  await expect(recovery(page)).toContainText('任务仍在处理中')
  await page.getByRole('button', { name: '用户菜单' }).click()
  await page.getByRole('menuitem', { name: '退出登录' }).click()
  await expect(page).toHaveURL(/\/login/)
  await page.clock.runFor(20_000)
  expect(await storage(page)).toBeNull()
  expect(mock.gets()).toBe(1)
})

test('V16 返回 401 时清理登录与待恢复信息', async ({ page }) => {
  const mock = await disconnect(page)
  await page.route(status, (route) => route.fulfill({ status: 401, json: {
    code: 'AUTH_REQUIRED', message: '请先登录', data: null,
  } }))
  await signIn(page)
  await ask(page)
  await expect(page).toHaveURL(/\/login\?redirect=\/assistant$/)
  expect(await storage(page)).toBeNull()
  expect(mock.gets()).toBe(1)
})

test('离开助手会暂停查询，再进入后用原请求键恢复', async ({ page }) => {
  await page.clock.install()
  const mock = await disconnect(page)
  let complete = false
  await page.route(status, (route) => route.fulfill({ json: mock.view(complete ? 'SUCCEEDED' : 'RUNNING') }))
  await signIn(page)
  await ask(page)
  await expect(recovery(page)).toContainText('任务仍在处理中')
  const navigation = page.getByRole('navigation', { name: '商家工作台导航' })
  await navigation.getByRole('link', { name: '经营概览' }).click()
  await expect(page).toHaveURL(/\/overview$/)
  await page.clock.runFor(15_000)
  expect(mock.gets()).toBe(1)
  await serveSaved(page)
  complete = true
  await navigation.getByRole('link', { name: 'AI 智能助手' }).click()
  await expect(recovery(page)).toContainText('已恢复回答')
  expect(mock.gets()).toBe(2)
  expect(mock.posts()).toBe(1)
})

for (const field of ['userId', 'merchantId'] as const) {
  test(`身份核验清除其他 ${field === 'userId' ? '用户' : '商家'} 的恢复数据`, async ({ page }) => {
    const mock = await disconnect(page)
    await page.route(status, (route) => route.fulfill({ json: mock.view('RUNNING') }))
    await signIn(page)
    await ask(page)
    await expect(recovery(page)).toContainText('任务仍在处理中')
    await page.evaluate(({ key, field }) => {
      const state = JSON.parse(sessionStorage.getItem(key)!)
      state.owner[field] = '99999'
      sessionStorage.setItem(key, JSON.stringify(state))
    }, { key: RECOVERY_STORAGE_KEY, field })
    await page.reload()
    await expect(page.getByText('历史演示回复', { exact: true })).toBeVisible()
    await expect(recovery(page)).toHaveCount(0)
    expect(await storage(page)).toBeNull()
    expect(mock.gets()).toBe(1)
  })
}

test('CONVERSATION_BUSY 不认领已有执行，保留草稿并准确提示会话保护', async ({ page }) => {
  let checks = 0
  page.on('request', (request) => { if (request.url().includes('/agent-executions/')) checks++ })
  await page.route(chat, (route) => route.fulfill({ status: 409, json: {
    code: 'CONVERSATION_BUSY', message: '当前会话存在运行中的执行', data: { execution_id: '807' },
  } }))
  await signIn(page)
  await ask(page)
  await expect(transcript(page).getByRole('alert')).toContainText('会话保护尚未释放')
  await expect(composer(page)).toHaveValue(question)
  await expect(recovery(page)).toHaveCount(0)
  expect(await storage(page)).toBeNull()
  expect(checks).toBe(0)
})

test('建流前返回原执行 ID 时仍须核对请求键，拒绝其他请求的已完成记录', async ({ page }) => {
  const mock = await disconnect(page)
  await page.route(chat, (route) => route.fulfill({ status: 409, json: {
    code: 'EXECUTION_ALREADY_EXISTS', message: '此请求已登记', data: { execution_id: '807' },
  } }))
  await page.route(status, (route) => route.fulfill({ json: mock.view('SUCCEEDED', { client_request_id: 'different-request' }) }))
  await signIn(page)
  await serveSaved(page)
  await ask(page)
  await expect(recovery(page)).toContainText('执行记录与原请求不匹配')
  await expect(transcript(page)).not.toContainText(answer)
  expect(mock.gets()).toBe(1)
})

test('390px 下首帧恢复提示和手动操作可用且无横向溢出', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await page.route(chat, (route) => route.abort())
  await signIn(page)
  await ask(page)
  await expect(recovery(page)).toContainText('请求执行结果待确认')
  await expect(recovery(page).getByRole('button', { name: '刷新会话历史' })).toBeEnabled()
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390)
  expect(await recovery(page).evaluate((element) => element.scrollWidth <= element.clientWidth)).toBe(true)
})
