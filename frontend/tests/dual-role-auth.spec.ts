import { expect, test, type Page } from '@playwright/test'

const MERCHANT_TOKEN = 'merchant_token_playwright_batch07_123456789'
const SYSTEM_TOKEN = 'system_token_playwright_batch07_9876543210a'

async function stubDualRoleBackend(page: Page, state: {
  merchantEndpointHits: number
  logoutTokens: string[]
}) {
  await page.route('**/api/v1/auth/login', async (route) => {
    const body = route.request().postDataJSON() as { username?: string; password?: string }
    const username = (body.username ?? '').toLowerCase()
    if (username === 'qiang' && body.password === 'QiangMerch!Playwright#2026') {
      await route.fulfill({
        status: 200,
        json: {
          code: 'OK',
          message: '成功',
          data: {
            access_token: MERCHANT_TOKEN,
            token_type: 'Bearer',
            expires_in: 7200,
            user: {
              id: '101',
              merchant_id: '10',
              username: 'qiang',
              display_name: '强A',
              role: 'MERCHANT_ADMIN',
              status: 'ACTIVE',
            },
          },
        },
      })
      return
    }
    if (username === 'shop-root' && body.password === 'ShopRootSys!Playwright#2026') {
      await route.fulfill({
        status: 200,
        json: {
          code: 'OK',
          message: '成功',
          data: {
            access_token: SYSTEM_TOKEN,
            token_type: 'Bearer',
            expires_in: 7200,
            user: {
              id: '102',
              merchant_id: null,
              username: 'shop-root',
              display_name: 'Shop管理员',
              role: 'SYSTEM_ADMIN',
              status: 'ACTIVE',
            },
          },
        },
      })
      return
    }
    await route.fulfill({
      status: 401,
      json: { code: 'LOGIN_FAILED', message: '账号或密码错误', data: null },
    })
  })

  await page.route('**/api/v1/users/me', async (route) => {
    const auth = route.request().headers().authorization ?? ''
    if (auth === `Bearer ${MERCHANT_TOKEN}`) {
      await route.fulfill({
        status: 200,
        json: {
          code: 'OK',
          message: '成功',
          data: {
            id: '101',
            merchant_id: '10',
            username: 'qiang',
            display_name: '强A',
            role: 'MERCHANT_ADMIN',
            status: 'ACTIVE',
          },
        },
      })
      return
    }
    if (auth === `Bearer ${SYSTEM_TOKEN}`) {
      await route.fulfill({
        status: 200,
        json: {
          code: 'OK',
          message: '成功',
          data: {
            id: '102',
            merchant_id: null,
            username: 'shop-root',
            display_name: 'Shop管理员',
            role: 'SYSTEM_ADMIN',
            status: 'ACTIVE',
          },
        },
      })
      return
    }
    await route.fulfill({
      status: 401,
      json: { code: 'AUTH_REQUIRED', message: '请先登录', data: null },
    })
  })

  await page.route('**/api/v1/merchants/me', async (route) => {
    state.merchantEndpointHits += 1
    const auth = route.request().headers().authorization ?? ''
    if (auth === `Bearer ${MERCHANT_TOKEN}`) {
      await route.fulfill({
        status: 200,
        json: {
          code: 'OK',
          message: '成功',
          data: {
            id: '10',
            merchant_code: 'qiang-shop',
            name: '强A的店铺',
            status: 'ACTIVE',
            created_at: '2026-12-10T00:00:00.000Z',
            updated_at: '2026-12-10T00:00:00.000Z',
          },
        },
      })
      return
    }
    await route.fulfill({
      status: 403,
      json: { code: 'MERCHANT_SCOPE_REQUIRED', message: '当前用户没有商家权限', data: null },
    })
  })

  await page.route('**/api/v1/auth/logout', async (route) => {
    state.logoutTokens.push(route.request().headers().authorization ?? '')
    await route.fulfill({
      status: 200,
      json: { code: 'OK', message: '成功', data: { revoked: true } },
    })
  })

  // 商户概览/业务只读接口：MERCHANT_ADMIN 放行，SYSTEM_ADMIN 严拒 403。
  await page.route('**/api/v1/analytics/**', async (route) => {
    const auth = route.request().headers().authorization ?? ''
    if (auth === `Bearer ${MERCHANT_TOKEN}`) {
      await route.fulfill({
        status: 200,
        json: {
          code: 'OK',
          message: '成功',
          data: {
            interval: { start_date: '2026-12-04', end_date: '2026-12-10', days: 7, timezone: 'Asia/Shanghai' },
            paid_order_count: 0,
            paid_amount_total: '0.00',
            refund_count: 0,
            refund_amount_total: '0.00',
            net_sales_total: '0.00',
            daily: [],
            items: [],
          },
        },
      })
      return
    }
    await route.fulfill({
      status: 403,
      json: { code: 'MERCHANT_SCOPE_REQUIRED', message: '当前用户没有商家权限', data: null },
    })
  })

  await page.route(/\/api\/v1\/(orders|products)(\?|$)/, async (route) => {
    const auth = route.request().headers().authorization ?? ''
    if (auth === `Bearer ${MERCHANT_TOKEN}`) {
      await route.fulfill({
        status: 200,
        json: {
          code: 'OK',
          message: '成功',
          data: { page: 1, page_size: 20, total: 0, items: [] },
        },
      })
      return
    }
    await route.fulfill({
      status: 403,
      json: { code: 'MERCHANT_SCOPE_REQUIRED', message: '当前用户没有商家权限', data: null },
    })
  })
}

async function submitLogin(page: Page, username: string, password: string) {
  await page.getByLabel('用户名').fill(username)
  await page.getByLabel('密码', { exact: true }).fill(password)
  await page.getByRole('button', { name: '登录', exact: true }).click()
}

test('qiang (MERCHANT_ADMIN) logs into merchant workbench, cannot enter /admin, and logs out cleanly', async ({ page }) => {
  const state = { merchantEndpointHits: 0, logoutTokens: [] as string[] }
  await stubDualRoleBackend(page, state)

  await page.goto('/login')
  await submitLogin(page, 'qiang', 'QiangMerch!Playwright#2026')
  await expect(page).toHaveURL(/\/overview$/)
  await expect(page.getByText('强A的店铺', { exact: true }).first()).toBeVisible()
  expect(state.merchantEndpointHits).toBeGreaterThanOrEqual(1)

  // 商户管理员尝试访问平台管理员专属路由时，重定向回商户工作台。
  await page.goto('/admin')
  await expect(page).toHaveURL(/\/overview$/)

  // 退出登录后清除会话并回到登录页。
  await page.getByRole('button', { name: '用户菜单' }).click()
  await page.getByRole('menuitem', { name: '退出登录' }).click()
  await expect(page).toHaveURL(/\/login/)
  expect(await page.evaluate(() => sessionStorage.length)).toBe(0)
  expect(state.logoutTokens).toContain(`Bearer ${MERCHANT_TOKEN}`)
})

test('shop-root (SYSTEM_ADMIN) logs into /admin without calling /merchants/me, stays isolated from merchant routes, and logs out cleanly', async ({ page }) => {
  const state = { merchantEndpointHits: 0, logoutTokens: [] as string[] }
  await stubDualRoleBackend(page, state)

  await page.goto('/login')
  await submitLogin(page, 'shop-root', 'ShopRootSys!Playwright#2026')
  await expect(page).toHaveURL(/\/admin$/)
  await expect(page.getByRole('heading', { name: '平台管理入口' })).toBeVisible()
  await expect(page.getByText('Shop管理员', { exact: true })).toBeVisible()
  await expect(page.getByText('SYSTEM_ADMIN', { exact: true })).toBeVisible()
  expect(state.merchantEndpointHits).toBe(0)

  // 刷新页面后保持 SYSTEM_ADMIN 会话，不会被错误重定向到 /login，也不调用 /merchants/me。
  await page.reload()
  await expect(page).toHaveURL(/\/admin$/)
  await expect(page.getByRole('heading', { name: '平台管理入口' })).toBeVisible()
  expect(state.merchantEndpointHits).toBe(0)

  // SYSTEM_ADMIN 尝试访问商户工作台路由时被隔离并重定向回 /admin，且不调用 /merchants/me。
  for (const merchantPath of ['/overview', '/orders', '/products', '/knowledge']) {
    await page.goto(merchantPath)
    await expect(page).toHaveURL(/\/admin$/)
  }
  expect(state.merchantEndpointHits).toBe(0)

  // 退出登录后清除会话并回到登录页。
  await page.getByRole('button', { name: '退出登录' }).click()
  await expect(page).toHaveURL(/\/login/)
  expect(await page.evaluate(() => sessionStorage.length)).toBe(0)
  expect(state.logoutTokens).toContain(`Bearer ${SYSTEM_TOKEN}`)
})
