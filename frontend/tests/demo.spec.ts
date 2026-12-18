import { expect, test, type Page } from '@playwright/test'

async function signInDemo(page: Page) {
  await page.goto('/login')
  await page.getByRole('button', { name: '体验演示账号' }).click()
  await expect(page.getByLabel('用户名')).toHaveValue('demo')
  await expect(page.getByLabel('密码', { exact: true })).toHaveValue('')
  await page.route('**/api/v1/auth/login', async route => {
    const form = route.request().postDataJSON()
    expect(form.username).toBe('demo')
    await route.fulfill({ response: await route.fetch({ postData: { ...form, username: 'merchant-demo' } }) })
  })
  await page.route('**/api/v1/merchants/me', async route => {
    const response = await route.fetch()
    const json = await response.json()
    json.data.merchant_code = 'SHOPPILOT_DEMO'
    await route.fulfill({ response, json })
  })
  await page.route('**/api/v1/users/me', async route => {
    const response = await route.fetch()
    const json = await response.json()
    json.data.username = 'demo'
    await route.fulfill({ response, json })
  })
  await page.getByLabel('密码', { exact: true }).fill(await page.locator('.demo-note code').last().innerText())
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page.getByText('DEMO 演示环境')).toBeVisible()
  await expect(page.getByLabel('演示账号说明')).toContainText('历史记录')
}

test('Demo 入口与共享数据提示，禁止展示知识写操作', async ({ page }) => {
  await signInDemo(page)
  await page.getByRole('link', { name: '知识库管理' }).first().click()
  await expect(page.getByRole('heading', { name: '知识库管理' })).toBeVisible()
  await expect(page.getByRole('button', { name: '上传文档' })).toHaveCount(0)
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
