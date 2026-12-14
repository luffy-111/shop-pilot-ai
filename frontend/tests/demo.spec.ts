import { expect, test } from '@playwright/test'

test('Demo 入口与共享数据提示，禁止展示知识写操作', async ({ page }) => {
  await page.goto('/login')
  await page.getByRole('button', { name: 'Demo 演示账号' }).click()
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
  await page.getByRole('link', { name: '知识库管理' }).first().click()
  await expect(page.getByRole('heading', { name: '知识库管理' })).toBeVisible()
  await expect(page.getByRole('button', { name: '上传文档' })).toHaveCount(0)
})
