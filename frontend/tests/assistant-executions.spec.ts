import { expect, test, type Locator, type Page } from '@playwright/test'
import type { ExecutionView } from '../src/types/assistant'

const chat = '**/api/v1/chat/stream'
const statusPath = '**/api/v1/agent-executions/*'
const time = '2026-12-05T07:20:00.000Z'
const executionArea = (page: Page) => page.getByRole('region', { name: '执行信息', exact: true })
const activeArea = (page: Page) => executionArea(page).last()
const details = (area: Locator) => area.locator('.execution-panel')
const fact = (area: Locator, label: string) =>
  details(area).locator('dl > div').filter({ hasText: label }).locator('dd')

async function signIn(page: Page) {
  await page.goto('/assistant')
  await page.getByLabel('用户名').fill('merchant-demo')
  await page.getByLabel('密码', { exact: true }).fill('demo-only')
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page.getByText('历史演示回复', { exact: true })).toBeVisible()
}

async function ask(page: Page) {
  await page.getByRole('textbox', { name: '输入经营问题' }).fill('查看昨天的销售额')
  await page.getByRole('button', { name: '发送', exact: true }).click()
}

function wire(conversationId = '301') {
  let seq = 0
  return (event: string, fields: object) => `event: ${event}\ndata: ${JSON.stringify({
    requestId: '909d3360-e394-45c2-bcb6-e98fc30369fe', execution_id: '807', conversation_id: conversationId,
    seq: ++seq, timestamp: time, ...fields,
  })}\n\n`
}
const accepted = { stage: 'accepted', message: '执行已登记，上游流已建立' }
const failed = { status: 'FAILED', persisted: true, assistant_message_id: null,
  duration_ms: '0', prompt_tokens: null, completion_tokens: null }
const error = { code: 'AGENT_TIMEOUT', message: '助手响应超时。', retryable: true }
function view(overrides: Partial<ExecutionView> = {}): ExecutionView {
  return {
    id: '807', conversation_id: '301', client_request_id: 'mock-status', status: 'RUNNING', started_at: time,
    deadline_at: '2026-12-05T07:23:00.000Z', finished_at: null, duration_ms: null, prompt_tokens: null,
    completion_tokens: null, assistant_message_id: null, error_code: null, error_message: null, ...overrides,
  }
}
function ok(data: ExecutionView) { return { code: 'OK', message: '成功', data } }

test('执行中显示真实收到的阶段，保存后阶段和终态随同回复保留', async ({ page }) => {
  await signIn(page)
  await ask(page)
  const area = activeArea(page)
  await expect(area.locator('.execution-state')).toHaveText('正在生成回答')
  await area.getByRole('button', { name: '执行详情' }).click()
  await expect(details(area).locator('.execution-stages li > span')).toHaveText(['请求已受理', '正在分析问题', '正在生成回答'])
  await expect(area.locator('.execution-state')).toHaveText('执行成功')
  await expect(details(area)).toBeVisible()
  await expect(fact(area, '执行耗时')).toHaveText('690 毫秒')
  await expect(fact(area, '输入 Token')).toHaveText('126')
  await expect(fact(area, '助手消息')).toHaveText('已关联本条回复')
})

test('重复阶段合并，未知阶段使用通用文案，原始消息和工具字段不出现在界面', async ({ page }) => {
  await page.route(chat, (route) => {
    const send = wire()
    const first = send('status', accepted)
    const planning = send('status', { stage: 'planning', message: '测试原始阶段文字' })
    return route.fulfill({ contentType: 'text/event-stream', body: first + planning + planning
      + send('status', { stage: 'planning', message: '测试重复的分析状态' })
      + send('status', { stage: 'future_stage', message: '测试未知阶段文本', tool: 'test_internal_tool' })
      + send('done', { ...failed, persisted: false }) })
  })
  await signIn(page)
  await ask(page)
  const area = activeArea(page)
  await expect(area.locator('.execution-state')).toHaveText('执行结果待确认')
  await area.getByRole('button', { name: '执行详情' }).click()
  await expect(details(area).locator('.execution-stages li > span')).toHaveText(['请求已受理', '正在分析问题', '正在处理请求'])
  await expect(page.getByRole('region', { name: '对话消息' })).not.toContainText(/测试原始阶段文字|测试未知阶段文本|test_internal_tool/)
})

test('异常顺序和错会话事件不会写入已收到的阶段', async ({ page }) => {
  await page.route(chat, (route) => {
    const send = wire()
    return route.fulfill({ contentType: 'text/event-stream', body: send('status', accepted)
      + send('status', { stage: 'generating', message: '乱序阶段', seq: 4 })
      + send('status', { stage: 'planning', message: '跨会话阶段', conversation_id: '302' }) })
  })
  await signIn(page)
  await ask(page)
  const area = activeArea(page)
  await expect(area.locator('.execution-state')).toHaveText('执行结果待确认')
  await area.getByRole('button', { name: '执行详情' }).click()
  await expect(details(area).locator('.execution-stages li > span')).toHaveText(['请求已受理'])
})

for (const [status, label] of Object.entries({
  PARTIAL: '部分完成', FAILED: '执行失败', INTERRUPTED: '执行已中断',
})) {
  test(`持久化终帧 ${status} 显示对应结果`, async ({ page }) => {
    await page.route(chat, (route) => {
      const send = wire()
      return route.fulfill({ contentType: 'text/event-stream', body: send('status', accepted)
        + (status === 'PARTIAL' ? send('delta', { text: '已取得的部分结果' }) : '')
        + send('error', error) + send('done', { ...failed, status,
          assistant_message_id: status === 'PARTIAL' ? '908' : null }) })
    })
    await signIn(page)
    await ask(page)
    const area = activeArea(page)
    await expect(area.locator('.execution-state')).toHaveText(label)
    await expect(area).not.toContainText('执行成功')
    await area.getByRole('button', { name: '执行详情' }).click()
    await expect(fact(area, '执行耗时')).toHaveText('0 毫秒')
    await expect(fact(area, '输入 Token')).toHaveText('暂无数据')
    await expect(details(area).getByText('助手响应超时。', { exact: true })).toBeVisible()
    if (status === 'PARTIAL') await expect(page.getByText('已取得的部分结果', { exact: true })).toBeVisible()
  })
}

test('历史回复按需查询 V16，展示关联、时间和用量，历史记录不填造阶段', async ({ page }) => {
  const requests: string[] = []
  page.on('request', (request) => {
    if (request.url().includes('/agent-executions/')) requests.push(request.method())
  })
  await signIn(page)
  const area = activeArea(page)
  expect(requests).toEqual([])
  const sent = page.waitForRequest('**/api/v1/agent-executions/301')
  await area.getByRole('button', { name: '执行详情' }).click()
  expect((await sent).headers().authorization).toMatch(/^Bearer /)
  await expect(fact(area, '开始时间')).toHaveText('2026/12/05 15:20')
  await expect(fact(area, '结束时间')).toHaveText('2026/12/05 15:20')
  await expect(fact(area, '执行耗时')).toHaveText('1.25 秒')
  await expect(fact(area, '输出 Token')).toHaveText('31')
  await expect(fact(area, '助手消息')).toHaveText('已关联本条回复')
  await expect(details(area).getByRole('heading', { name: '已接收的阶段记录' })).toHaveCount(0)
  expect(requests).toEqual(['GET'])
})

test('V16 查询失败不覆盖已确认的成功，商家可单次重试', async ({ page }) => {
  await page.route(statusPath, (route) => route.fulfill({ status: 503, json: {
    code: 'DATA_SERVICE_UNAVAILABLE', message: '数据服务暂时不可用', data: null,
  } }), { times: 1 })
  await signIn(page)
  await ask(page)
  const area = activeArea(page)
  await expect(area.locator('.execution-state')).toHaveText('执行成功')
  await area.getByRole('button', { name: '执行详情' }).click()
  await expect(details(area).getByRole('alert')).toContainText('执行详情查询失败')
  await expect(fact(area, '执行结果')).toHaveText('执行成功')
  await area.getByRole('button', { name: '重试查询' }).click()
  await expect(fact(area, '开始时间')).not.toHaveText('暂无数据')
  await expect(details(area).getByRole('alert')).toHaveCount(0)
})

test('未提交的终帧由自动核对确认，RUNNING 的未知字段保留为空态', async ({ page }) => {
  let clientRequestId = ''
  await page.route(chat, (route) => {
    clientRequestId = route.request().postDataJSON().client_request_id
    const send = wire()
    return route.fulfill({ contentType: 'text/event-stream', body: send('status', accepted)
      + send('done', { ...failed, persisted: false, duration_ms: null }) })
  })
  let requests = 0
  await page.route(statusPath, (route) => route.fulfill({ json: ok(view({
    client_request_id: clientRequestId,
    deadline_at: new Date(Date.now() + 60_000).toISOString(),
    ...(requests++ === 0 ? {} : { status: 'SUCCEEDED', finished_at: time, assistant_message_id: '908' }),
  })) }))
  await signIn(page)
  await ask(page)
  const area = activeArea(page)
  await expect(area.locator('.execution-state')).toHaveText('执行中')
  await area.getByRole('button', { name: '执行详情' }).click()
  await expect(fact(area, '执行结果')).toHaveText('执行中')
  for (const label of ['执行耗时', '输入 Token', '输出 Token', '结束时间']) {
    await expect(fact(area, label)).toHaveText('暂无数据')
  }
  expect(requests).toBe(1)
  await expect(details(area).getByRole('button', { name: '正在核对' })).toBeDisabled()
  await expect(fact(area, '执行结果')).toHaveText('执行成功')
  expect(requests).toBe(2)
})

test('V16 返回其他会话的执行信息时拒绝展示', async ({ page }) => {
  await page.route('**/api/v1/agent-executions/301', (route) => route.fulfill({ json: ok(view({
    id: '301', conversation_id: '302', status: 'PARTIAL', prompt_tokens: '12345',
  })) }))
  await signIn(page)
  const area = activeArea(page)
  await area.getByRole('button', { name: '执行详情' }).click()
  await expect(details(area).getByRole('alert')).toContainText('执行详情与当前会话不匹配')
  await expect(fact(area, '输入 Token')).toHaveText('暂无数据')
})

test('已提交的 SSE 来源正确去重，历史恢复时保留名称、页码与章节', async ({ page }) => {
  await signIn(page)
  await expect(page.getByText('演示经营说明.pdf', { exact: true })).toHaveCount(1)
  await expect(page.getByRole('region', { name: '参考来源' })).toContainText('第 4 页')
  await expect(page.getByRole('region', { name: '参考来源' })).toContainText('统计口径')
  await ask(page)
  await expect(page.getByText('这是本地演示回复。', { exact: true })).toBeVisible()
  await expect(page.getByText('演示指标手册.md', { exact: true })).toHaveCount(0)
  await expect(activeArea(page).locator('.execution-state')).toHaveText('执行成功')
  const live = page.getByRole('region', { name: '参考来源' }).filter({ hasText: '演示指标手册.md' })
  await expect(live.locator('li')).toHaveCount(1)
  await expect(live).toContainText('销售数据')
  await expect(live).not.toContainText(/第\s*\d+\s*页/)
  await expect(live.getByRole('link')).toHaveCount(0)
  await page.reload()
  await expect(live.locator('li')).toHaveCount(1)
})

test('旧会话的延迟查询保持在原会话，切换时不显示其状态和引用', async ({ page }) => {
  let release!: () => void
  const blocked = new Promise<void>((resolve) => { release = resolve })
  await page.route('**/api/v1/agent-executions/301', async (route) => {
    await blocked
    await route.continue()
  })
  await signIn(page)
  const nav = page.getByRole('navigation', { name: '会话列表' })
  try {
    const sent = page.waitForRequest('**/api/v1/agent-executions/301')
    await activeArea(page).getByRole('button', { name: '执行详情' }).click()
    await sent
    await nav.getByRole('button', { name: /订单口径演示/ }).click()
    await expect(page.getByText('另一会话的历史说明。')).toBeVisible()
    const received = page.waitForResponse('**/api/v1/agent-executions/301')
    release()
    await received
    await expect(activeArea(page).locator('.execution-state')).toHaveCount(0)
    await expect(page.getByText('演示经营说明.pdf')).toHaveCount(0)
    await nav.getByRole('button', { name: /销售统计演示/ }).click()
    await expect(fact(activeArea(page), '输入 Token')).toHaveText('120')
  } finally {
    release()
  }
})

test('390px 下执行详情可展开和收起，无横向溢出', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await signIn(page)
  const area = activeArea(page)
  const toggle = area.getByRole('button', { name: '执行详情' })
  await expect(details(area)).toBeHidden()
  await toggle.click()
  await expect(fact(area, '执行 ID')).toHaveText('301')
  await expect(details(area)).toBeVisible()
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390)
  expect(await details(area).evaluate((panel) => panel.scrollWidth)).toBeLessThanOrEqual(await details(area).evaluate((panel) => panel.clientWidth))
  await toggle.click()
  await expect(details(area)).toBeHidden()
})
