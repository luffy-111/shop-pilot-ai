import { expect, test, type Page } from '@playwright/test'

const firstDelta = '这是本地演示回复。'
const serverTime = '2026-12-05T07:20:00.000Z'
const chatPath = '**/api/v1/chat/stream'
const thread = (page: Page) => page.getByRole('region', { name: '对话消息' })
const composer = (page: Page) => page.getByRole('textbox', { name: '输入经营问题' })
async function signIn(page: Page) {
  await page.goto('/assistant')
  await expect(page).toHaveURL(/\/login\?redirect=\/assistant$/)
  await page.getByLabel('用户名').fill('merchant-demo')
  await page.getByLabel('密码', { exact: true }).fill('demo-only')
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page.getByRole('heading', { name: 'AI 智能助手' })).toBeVisible()
}
async function ask(page: Page, question: string) {
  await composer(page).fill(question)
  await page.getByRole('button', { name: '发送', exact: true }).click()
}
function wire(conversation: string) {
  let seq = 0
  return (event: string, fields: object) => `event: ${event}\ndata: ${JSON.stringify({
    conversation_id: conversation, execution_id: '811', requestId: '909d3360-e394-45c2-bcb6-e98fc30369fe',
    timestamp: serverTime, seq: ++seq, ...fields,
  })}\n\n`
}
const accepted = { stage: 'accepted', message: '执行已登记，上游流已建立' }
const unsuccessful = {
  status: 'FAILED', persisted: false, assistant_message_id: null, duration_ms: '3', prompt_tokens: null, completion_tokens: null,
}

test('打开助手，展示会话列表及用户和助手历史', async ({ page }) => {
  await signIn(page)
  const nav = page.getByRole('navigation', { name: '会话列表' })
  await expect(nav.getByRole('button', { name: /销售统计演示/ })).toHaveAttribute('aria-current', 'true')
  await expect(thread(page)).toContainText('最近七天销售额是多少？')
  await expect(thread(page).locator('strong', { hasText: '历史演示回复' })).toBeVisible()
  await nav.getByRole('button', { name: /订单口径演示/ }).click()
  await expect(thread(page)).toContainText('另一会话的历史说明')
  await expect(thread(page)).not.toContainText('历史演示回复')
})

test('新建会话使用 V12 并展示空历史和输入区', async ({ page }) => {
  await signIn(page)
  const request = page.waitForRequest((candidate) => candidate.method() === 'POST'
    && new URL(candidate.url()).pathname === '/api/v1/conversations')
  await page.getByRole('button', { name: '新建会话', exact: true }).click()
  expect((await request).postDataJSON()).toEqual({ title: null })
  await expect(page.getByRole('navigation', { name: '会话列表' }).getByRole('button', { name: /未命名会话/ })).toHaveAttribute('aria-current', 'true')
  await expect(thread(page)).toContainText('从一个经营问题开始')
  await page.getByRole('button', { name: '昨天销售额', exact: true }).click()
  await expect(composer(page)).toHaveValue('昨天的销售额是多少？')
})

test('逐块接收中文，显示阶段性正文，结束后按持久化历史去重', async ({ page }) => {
  await signIn(page)
  await expect(thread(page)).toContainText('历史演示回复')
  const request = page.waitForRequest(chatPath)
  const question = '请显示昨天销售额'
  await ask(page, question)
  expect((await request).headers()).toMatchObject({ accept: 'text/event-stream', authorization: expect.stringMatching(/^Bearer /) })
  expect((await request).postDataJSON()).toEqual({
    conversation_id: '301', client_request_id: expect.stringMatching(/^[0-9a-f]{32}$/), content: question,
  })
  await expect(thread(page).getByText(firstDelta, { exact: true })).toBeVisible()
  await expect(page.getByRole('button', { name: '等待回复' })).toBeDisabled()
  const synced = page.waitForResponse((response) => response.url().includes('/conversations/301/messages'))
  await expect(thread(page).locator('strong', { hasText: '连接已完成。' })).toBeVisible()
  await synced
  await expect(thread(page).getByText(question, { exact: true })).toHaveCount(1)
  await expect(thread(page).locator('strong', { hasText: '连接已完成。' })).toHaveCount(1)
  await expect(composer(page)).toHaveValue('')
})

test('空白和超长提问不发送，Shift+Enter 换行，发送期间阻止重复提交', async ({ page }) => {
  let sent = 0
  page.on('request', (request) => { if (request.url().endsWith('/api/v1/chat/stream')) sent++ })
  await signIn(page)
  await composer(page).fill('   ')
  await composer(page).press('Enter')
  expect(sent).toBe(0)
  await composer(page).fill('销'.repeat(5462))
  await expect(page.getByText(/问题超过 16 KiB/)).toBeVisible()
  await expect(page.getByRole('button', { name: '发送' })).toBeDisabled()
  await composer(page).fill('第一行')
  await composer(page).press('Shift+Enter')
  await composer(page).press('End')
  await composer(page).type('第二行')
  await expect(composer(page)).toHaveValue('第一行\n第二行')
  const request = page.waitForRequest(chatPath)
  await composer(page).press('Enter')
  expect((await request).postDataJSON().content).toBe('第一行\n第二行')
  await expect(page.getByRole('button', { name: '等待回复' })).toBeDisabled()
  await page.keyboard.press('Enter')
  await expect(thread(page)).toContainText('连接已完成')
  expect(sent).toBe(1)
})

test('服务端 error 与失败 done 保留输入，重复序号不会重复追加', async ({ page }) => {
  await page.route(chatPath, (route) => {
    const send = wire(route.request().postDataJSON().conversation_id)
    const status = send('status', accepted)
    const delta = send('delta', { text: '已收到的部分内容。' })
    return route.fulfill({ contentType: 'text/event-stream', body: status + delta + delta
      + send('error', { code: 'AGENT_TIMEOUT', message: '助手响应超时。', retryable: true })
      + send('done', unsuccessful) })
  })
  await signIn(page)
  await ask(page, '失败时保留此问题')
  await expect(page.getByRole('alert')).toContainText('助手响应超时。')
  await expect(thread(page).getByText('已收到的部分内容。', { exact: true })).toHaveCount(1)
  await expect(composer(page)).toHaveValue('失败时保留此问题')
})

test('缺少完整终帧时保留原输入和部分正文，且不自动重发', async ({ page }) => {
  let sent = 0
  await page.route(chatPath, (route) => {
    sent++
    const send = wire(route.request().postDataJSON().conversation_id)
    return route.fulfill({ contentType: 'text/event-stream', body: send('status', accepted)
      + send('delta', { text: '连接断开前的内容' }) + 'event: done\ndata: {' })
  })
  await signIn(page)
  await ask(page, '断线前发出的原问题')
  await expect(page.getByRole('alert')).toContainText('未收到回复结束确认')
  await expect(thread(page)).toContainText('连接断开前的内容')
  await expect(composer(page)).toHaveValue('断线前发出的原问题')
  expect(sent).toBe(1)
})

test('传输错误显示失败并保留草稿', async ({ page }) => {
  await page.route(chatPath, (route) => route.abort('connectionreset'))
  await signIn(page)
  await ask(page, '网络失败的原问题')
  await expect(page.getByRole('alert')).toContainText('暂时无法连接服务')
  await expect(composer(page)).toHaveValue('网络失败的原问题')
})

test('切换会话时旧流上下文仍绑定原会话', async ({ page }) => {
  await signIn(page)
  await ask(page, '只属于会话一的问题')
  await expect(thread(page)).toContainText(firstDelta)
  await page.getByRole('navigation', { name: '会话列表' }).getByRole('button', { name: /订单口径演示/ }).click()
  await expect(thread(page)).toContainText('另一会话的历史说明')
  await expect(thread(page)).not.toContainText(firstDelta)
  await expect(thread(page)).not.toContainText('只属于会话一的问题')
  await page.getByRole('navigation', { name: '会话列表' }).getByRole('button', { name: /销售统计演示/ }).click()
  await expect(thread(page)).toContainText('连接已完成。')
  await expect(thread(page).getByText('只属于会话一的问题', { exact: true })).toHaveCount(1)
})

test('拒绝 SSE 中指向其他会话的事件', async ({ page }) => {
  await page.route(chatPath, (route) => {
    const send = wire('302')
    return route.fulfill({ contentType: 'text/event-stream', body: send('status', accepted) + send('delta', { text: '不应显示' }) })
  })
  await signIn(page)
  await ask(page, '当前会话问题')
  await expect(page.getByRole('alert')).toContainText('收到无法识别的对话事件')
  await expect(thread(page)).not.toContainText('不应显示')
})

test('错误事件之后的矛盾成功终帧不确认回复', async ({ page }) => {
  await page.route(chatPath, (route) => {
    const send = wire(route.request().postDataJSON().conversation_id)
    return route.fulfill({ contentType: 'text/event-stream', body: send('status', accepted)
      + send('error', { code: 'AGENT_TIMEOUT', message: '助手响应超时。', retryable: true })
      + send('done', { ...unsuccessful, status: 'SUCCEEDED', persisted: true, assistant_message_id: '950' }) })
  })
  await signIn(page)
  await ask(page, '校验矛盾的结束事件')
  await expect(page.getByRole('alert')).toContainText('收到无法识别的对话事件')
  await expect(composer(page)).toHaveValue('校验矛盾的结束事件')
})

test('建流前 403 显示权限提示并保留输入', async ({ page }) => {
  await page.route(chatPath, (route) => route.fulfill({ status: 403,
    json: { code: 'MERCHANT_SCOPE_REQUIRED', message: '当前用户没有商家权限', data: null } }))
  await signIn(page)
  await ask(page, '此次权限不足的提问')
  await expect(page.getByRole('alert')).toContainText('当前用户没有商家权限')
  await expect(composer(page)).toHaveValue('此次权限不足的提问')
})

test('建流前 401 清除会话并返回登录', async ({ page }) => {
  await page.route(chatPath, (route) => route.fulfill({ status: 401,
    json: { code: 'AUTH_REQUIRED', message: '请先登录', data: null } }))
  await signIn(page)
  await ask(page, '此次会话已失效')
  await expect(page).toHaveURL(/\/login\?redirect=\/assistant$/)
  expect(await page.evaluate(() => sessionStorage.length)).toBe(0)
})

test('历史以旧页游标加载，始终按序号升序显示', async ({ page }) => {
  await page.route(/\/api\/v1\/conversations\/301\/messages\?/, (route) => {
    const earlier = new URL(route.request().url()).searchParams.get('before_seq_no')
    const item = (seq: string, content: string) => ({ id: seq, seq_no: seq, execution_id: '50',
      role: 'ASSISTANT', content, status: 'COMPLETE', sources: null, created_at: serverTime })
    const data = earlier === '21'
      ? { items: [item('20', '较早的回答')], page_size: 20, has_more: false, next_before_seq_no: null }
      : { items: [item('21', '最近的回答')], page_size: 20, has_more: true, next_before_seq_no: '21' }
    return route.fulfill({ json: { code: 'OK', message: '成功', data } })
  })
  await signIn(page)
  await expect(thread(page)).toContainText('最近的回答')
  await page.getByRole('button', { name: '加载更早消息' }).click()
  await expect(thread(page).locator('.chat-markdown')).toHaveText(['较早的回答', '最近的回答'])
})

test('Markdown 展示代码、表格、列表和数学公式，保留安全链接', async ({ page }) => {
  const markdown = [
    '1. 第一项', '', '| 列一 | 列二 |', '| --- | --- |', '| 金额 | ¥12.00 |', '',
    '```text', '一段示例代码', '```', '', '公式 $x^2$。', '',
    '[说明](https://example.invalid) ![图像替代文本](https://example.invalid/demo.jpg)', '',
    '<b>原始 HTML 文本</b>',
  ].join('\n')
  await page.route(/\/api\/v1\/conversations\/301\/messages\?/, (route) =>
    route.fulfill({ json: { code: 'OK', message: '成功', data: { page_size: 20, has_more: false,
      next_before_seq_no: null, items: [{ id: '1', seq_no: '1', execution_id: '50', role: 'ASSISTANT',
        content: markdown, status: 'COMPLETE', sources: null, created_at: serverTime }] } } }))
  await signIn(page)
  const content = thread(page).locator('.chat-markdown')
  await expect(content.locator('ol')).toContainText('第一项')
  await expect(content.locator('table')).toContainText('¥12.00')
  await expect(content.locator('pre code')).toContainText('一段示例代码')
  await expect(content.locator('math')).toHaveCount(1)
  await expect(content.getByRole('link', { name: '说明' })).toHaveAttribute('rel', 'noopener noreferrer')
  await expect(content.locator('img, b')).toHaveCount(0)
  await expect(content).toContainText('<b>原始 HTML 文本</b>')
})

test('窄屏通过会话抽屉切换，不横向溢出', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await signIn(page)
  await page.getByRole('button', { name: '会话列表', exact: true }).click()
  await page.getByRole('dialog').getByRole('button', { name: /订单口径演示/ }).click()
  await expect(page.getByRole('dialog')).toBeHidden()
  await expect(thread(page)).toContainText('另一会话的历史说明')
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390)
})
