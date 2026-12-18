import { expect, test, type Page } from '@playwright/test'

async function signIn(page: Page, password = 'demo-only') {
  await page.getByLabel('用户名').fill('merchant-demo')
  await page.getByLabel('密码', { exact: true }).fill(password)
  await page.getByRole('button', { name: '登录', exact: true }).click()
}

test('requires sign-in and returns to the intended module', async ({ page }) => {
  await page.goto('/orders')
  await expect(page).toHaveURL(/\/login\?redirect=\/orders$/)
  await signIn(page)
  await expect(page).toHaveURL(/\/orders$/)
  await expect(page.getByRole('heading', { name: '订单管理' })).toBeVisible()
  await expect(page.getByRole('table', { name: '订单列表' })).toBeVisible()
})

test('loads a verified identity and revalidates it on refresh', async ({ page }) => {
  await page.goto('/login')
  const identityPaths = new Set<string>()
  const unauthorizedPaths = new Set<string>()
  page.on('request', (request) => {
    const path = new URL(request.url()).pathname
    if (path === '/api/v1/users/me' || path === '/api/v1/merchants/me') {
      identityPaths.add(path)
      if (!request.headers().authorization?.startsWith('Bearer ')) unauthorizedPaths.add(path)
    }
  })
  await signIn(page)
  await expect(page.getByRole('heading', { name: '经营概览' })).toBeVisible()
  await expect(page.getByRole('button', { name: '用户菜单' })).toContainText('陈晓')
  await expect(page.getByText('拾光生活馆', { exact: true }).first()).toBeVisible()
  expect(identityPaths.size).toBe(2)
  expect(unauthorizedPaths.size).toBe(0)
  identityPaths.clear()
  await page.reload()
  await expect(page.getByRole('heading', { name: '经营概览' })).toBeVisible()
  await expect(page.getByRole('button', { name: '用户菜单' })).toContainText('陈晓')
  expect(identityPaths.size).toBe(2)
  const storage = await page.evaluate(() => ({
    hasSession: sessionStorage.getItem('shoppilot.merchant.session') !== null,
    localItems: localStorage.length,
    leakedPassword: JSON.stringify(sessionStorage).includes('demo-only'),
  }))
  expect(storage).toEqual({ hasSession: true, localItems: 0, leakedPassword: false })
})

test('uses the unified error message for invalid credentials and can retry', async ({ page }) => {
  await page.goto('/login')
  await signIn(page, 'incorrect')
  await expect(page.getByRole('alert')).toContainText('账号或密码错误')
  await expect(page.getByLabel('密码', { exact: true })).toHaveValue('')
  await signIn(page)
  await expect(page).toHaveURL(/\/overview$/)
})

test('clears an expired session and preserves the intended destination', async ({ page }) => {
  await page.goto('/login')
  await signIn(page)
  await expect(page).toHaveURL(/\/overview$/)
  await page.route('**/api/v1/users/me', (route) => route.fulfill({
    status: 401, json: { code: 'AUTH_REQUIRED', message: '请先登录', data: null },
  }))
  await page.reload()
  await expect(page).toHaveURL(/\/login\?redirect=\/overview$/)
  await expect(page.getByRole('alert')).toContainText('登录已失效')
  expect(await page.evaluate(() => sessionStorage.length)).toBe(0)
})

test('denies an account without merchant access', async ({ page }) => {
  await page.goto('/login')
  await page.route('**/api/v1/merchants/me', (route) => route.fulfill({
    status: 403, json: { code: 'MERCHANT_SCOPE_REQUIRED', message: '当前用户没有商家权限', data: null },
  }))
  await signIn(page)
  await expect(page.getByRole('alert')).toContainText('当前用户没有商家权限')
  await expect(page).toHaveURL(/\/login$/)
  expect(await page.evaluate(() => sessionStorage.length)).toBe(0)
})

test('keeps a session during a transient verification failure and retries', async ({ page }) => {
  await page.goto('/login')
  await signIn(page)
  await expect(page).toHaveURL(/\/overview$/)
  await page.route('**/api/v1/merchants/me', (route) => route.abort('failed'), { times: 1 })
  await page.reload()
  await expect(page.getByRole('alert')).toContainText('暂时无法连接服务')
  await page.getByRole('button', { name: '重试核验' }).click()
  await expect(page).toHaveURL(/\/overview$/)
  await expect(page.getByRole('heading', { name: '经营概览' })).toBeVisible()
  await expect(page.getByRole('button', { name: '用户菜单' })).toContainText('陈晓')
})

test('switches between all modules and signs out locally and at the server', async ({ page }) => {
  await page.goto('/login')
  await signIn(page)
  const nav = page.getByRole('navigation', { name: '商家工作台导航' })
  for (const name of ['商品管理', '订单管理', '经营助手', '知识库管理', '经营概览']) {
    await nav.getByRole('link', { name, exact: true }).click()
    await expect(page.getByRole('heading', { name, exact: true })).toBeVisible()
    await expect(nav.getByRole('link', { name, exact: true })).toHaveAttribute('aria-current', 'page')
  }
  await page.getByRole('button', { name: '用户菜单' }).click()
  const revoked = page.waitForResponse((response) => response.url().endsWith('/api/v1/auth/logout'))
  await page.getByText('退出登录', { exact: true }).click()
  expect((await revoked).ok()).toBe(true)
  await expect(page).toHaveURL(/\/login/)
  expect(await page.evaluate(() => sessionStorage.length)).toBe(0)
  await page.goto('/knowledge')
  await expect(page).toHaveURL(/\/login\?redirect=\/knowledge$/)
})

test('keeps login and the dashboard within common desktop and narrow widths', async ({ page }) => {
  await page.goto('/login')
  await expect(page.getByRole('heading', { name: '登录商家工作台' })).toBeVisible()
  await signIn(page)
  await expect(page.getByRole('heading', { name: '经营概览' })).toBeVisible()
  for (const width of [1440, 1366, 1024, 390]) {
    await page.setViewportSize({ width, height: 768 })
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width)
  }
})
