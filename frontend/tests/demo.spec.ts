import { expect, test, type Page } from '@playwright/test'

test('演示密码错误后提示本地凭据且不进入工作台', async ({ page }) => {
  await page.goto('/login')
  await page.getByRole('button', { name: '体验演示账号' }).click()
  await page.getByLabel('密码', { exact: true }).fill('wrong')
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page.getByText('请使用下方本地演示密码。')).toBeVisible()
  await expect(page).toHaveURL(/\/login/)
})

async function signInDemo(page: Page) {
  await page.goto('/login')
  await page.getByRole('button', { name: '体验演示账号' }).click()
  await expect(page.getByLabel('用户名')).toHaveValue('demo')
  await expect(page.getByLabel('密码', { exact: true })).toHaveValue('')
  await expect(page.getByLabel('密码', { exact: true })).toBeFocused()
  await page.getByLabel('密码', { exact: true }).fill(await page.locator('.demo-note code').last().innerText())
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page.getByText('DEMO 演示环境')).toBeVisible()
  const banner = page.getByLabel('演示账号说明')
  await expect(banner).toContainText('对话历史仅本次登录可见')
  await expect(banner).toContainText('重新登录不继承')
  await expect(banner).toContainText('本地模拟回答')
  await expect(banner).not.toContainText('历史记录共享')
  await expect(banner).not.toContainText('所有访客共享对话历史')
}

test('Demo 四步体验路径、推荐问法预填与知识库只读保护', async ({ page }) => {
  await signInDemo(page)
  const tour = page.getByLabel('演示体验指引')
  await expect(tour.locator('ol > li')).toHaveCount(4)
  await expect(tour.getByRole('link', { name: /查看经营概览/ })).toHaveAttribute('href', '/overview')
  await expect(tour.getByRole('link', { name: /浏览商品/ })).toHaveAttribute('href', '/products')
  await expect(tour.getByRole('link', { name: /订单与退款/ })).toHaveAttribute('href', '/orders')
  await expect(tour.getByRole('link', { name: /体验 Agent 经营问答/ })).toBeVisible()
  await expect(tour.getByRole('link', { name: /体验 RAG 知识库问答/ })).toBeVisible()

  await tour.getByRole('link', { name: /体验 Agent 经营问答/ }).click()
  await expect(page).toHaveURL(/\/assistant\?sample=sales/)
  await expect(page.getByRole('textbox', { name: '输入经营问题' })).toHaveValue('昨天的销售额是多少？')

  await page.goto('/overview')
  await page.getByLabel('演示体验指引').getByRole('link', { name: /体验 RAG 知识库问答/ }).click()
  await expect(page).toHaveURL(/\/assistant\?sample=knowledge/)
  await expect(page.getByRole('textbox', { name: '输入经营问题' })).toHaveValue('知识库：本店的退货规则是什么？')

  await page.getByRole('link', { name: '知识库管理' }).first().click()
  await expect(page.getByRole('heading', { name: '知识库管理' })).toBeVisible()
  await expect(page.getByRole('button', { name: '上传文档' })).toHaveCount(0)
})

test('普通商家登录不展示 Demo 引导与横幅、不请求共享额度且保留上传能力', async ({ page }) => {
  const quotaRequests: string[] = []
  page.on('request', (request) => {
    if (request.url().includes('/api/v1/demo/quota')) quotaRequests.push(request.url())
  })
  await page.goto('/login')
  await page.getByLabel('用户名').fill('merchant-demo')
  await page.getByLabel('密码', { exact: true }).fill('demo-only')
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page.getByRole('heading', { name: '经营概览' })).toBeVisible()
  await expect(page.getByLabel('演示账号说明')).toHaveCount(0)
  await expect(page.getByLabel('演示体验指引')).toHaveCount(0)
  await expect(page.getByLabel('共享提问额度')).toHaveCount(0)
  await page.getByRole('link', { name: '知识库管理' }).first().click()
  await expect(page.getByRole('button', { name: '上传文档' })).toBeVisible()
  expect(quotaRequests).toEqual([])
})

test('Demo 共享提问额度展示正常、耗尽与不可用重试状态且不硬编码上限', async ({ page }) => {
  let mode: 'normal' | 'exhausted' | 'unavailable' = 'normal'
  await page.route('**/api/v1/demo/quota', async (route) => {
    if (mode === 'unavailable') {
      await route.fulfill({
        status: 503,
        contentType: 'application/json',
        body: JSON.stringify({ code: 'DATA_SERVICE_UNAVAILABLE', message: '业务数据服务暂不可用', data: null }),
      })
      return
    }
    const remaining = mode === 'exhausted' ? 0 : 4
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        code: 'OK',
        message: '成功',
        data: {
          business_date: '2026-12-24',
          time_zone: 'Asia/Shanghai',
          daily_questions_limit: 6,
          used_questions: 6 - remaining,
          remaining_questions: remaining,
          shared: true,
          snapshot_at: '2026-12-24T10:30:00.000Z',
        },
        timestamp: '2026-12-24T10:30:00.000Z',
        requestId: '00000000-0000-0000-0000-000000000001',
      }),
    })
  })

  await signInDemo(page)
  const quota = page.getByLabel('共享提问额度')
  await expect(quota).toContainText('今日共享提问额度：剩余 4 / 6 次')
  await expect(quota).toContainText('全部访客共享')

  mode = 'exhausted'
  await quota.getByRole('button', { name: '刷新额度' }).click()
  await expect(quota).toContainText('今日共享提问额度：剩余 0 / 6 次（今日共享额度已满）')

  mode = 'unavailable'
  await quota.getByRole('button', { name: '刷新额度' }).click()
  await expect(quota).toContainText('今日共享提问额度：暂不可用')
  await expect(quota).not.toContainText('剩余 0')

  mode = 'normal'
  await quota.getByRole('button', { name: '刷新额度' }).click()
  await expect(quota).toContainText('今日共享提问额度：剩余 4 / 6 次')
})

test('Demo 横屏下共享提示与助手输入区可见，发送按钮能命中', async ({ page }) => {
  await signInDemo(page)
  await page.goto('/assistant')
  const input = page.getByRole('textbox', { name: '输入经营问题' })
  const send = page.getByRole('button', { name: '发送', exact: true })
  await input.fill('昨天销售额是多少？')
  await expect(send).toBeEnabled()
  for (const [width, height] of [[568, 320], [640, 360], [667, 375], [568, 481], [390, 500], [390, 844]]) {
    await page.setViewportSize({ width, height })
    const nav = await page.locator('.bottom-nav').boundingBox()
    for (const item of [page.getByLabel('演示账号说明'), input, send, page.locator('#composer-help')]) {
      await expect(item).toBeVisible()
      const rect = await item.boundingBox()
      expect(rect!.y, width + 'px').toBeGreaterThanOrEqual(0)
      expect(rect!.y + rect!.height, width + 'px').toBeLessThanOrEqual(nav?.y ?? height)
    }
    await send.click({ trial: true })
  }
})
