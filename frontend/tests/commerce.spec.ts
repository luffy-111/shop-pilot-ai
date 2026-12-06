import { expect, test, type Page } from '@playwright/test'

async function enter(page: Page, path: string) {
  await page.goto(path)
  await page.getByLabel('用户名').fill('merchant-demo')
  await page.getByLabel('密码', { exact: true }).fill('demo-only')
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page).toHaveURL(new RegExp(`${path}$`))
}

function requestFor(page: Page, path: string) {
  return page.waitForRequest((request) => new URL(request.url()).pathname === `/api/v1/${path}`)
}

test('概览使用服务端默认窗口，排行与退款共用实际 UTC 端点', async ({ page }) => {
  const sales = requestFor(page, 'analytics/sales-summary')
  const rank = requestFor(page, 'analytics/top-products')
  const refunds = requestFor(page, 'analytics/refund-summary')
  await enter(page, '/overview')
  expect(Object.fromEntries(new URL((await sales).url()).searchParams)).toEqual({ time_zone: 'Asia/Shanghai' })
  const range = { time_zone: 'Asia/Shanghai', start_time: '2026-11-28T16:00:00.000Z', end_time: '2026-12-05T16:00:00.000Z' }
  expect(Object.fromEntries(new URL((await rank).url()).searchParams)).toEqual({ ...range, top_n: '5' })
  expect(Object.fromEntries(new URL((await refunds).url()).searchParams)).toEqual(range)
  expect((await refunds).headers().authorization).toMatch(/^Bearer /)
  await expect(page.getByText('2026/11/29 至 2026/12/05')).toBeVisible()
  await expect(page.getByRole('article').filter({ has: page.getByText('退款金额', { exact: true }) })).toContainText('¥48.00')
  await expect(page.getByRole('region', { name: '商品销量排行' })).toContainText('雾白陶瓷咖啡杯')
  await expect(page.getByRole('table', { name: '最近订单' }).locator('tbody > tr')).toHaveCount(5)
  const trend = page.getByLabel('每日销售额走势，按左右方向键选择日期')
  await trend.focus()
  await page.keyboard.press('ArrowLeft')
  await expect(page.locator('.trend-reading')).toContainText('2026-12-04')
})

test('概览自定义日期使用上海半开区间，区分空结果与请求失败', async ({ page }) => {
  await enter(page, '/overview')
  await expect(page.getByRole('table', { name: '最近订单' })).toBeVisible()
  await page.getByLabel('统计日期范围').selectOption('custom')
  await page.getByLabel('开始日期', { exact: true }).fill('2027-05-10')
  await page.getByLabel('结束日期', { exact: true }).fill('2027-05-10')
  const query = requestFor(page, 'analytics/sales-summary')
  await page.getByRole('button', { name: '应用日期' }).click()
  expect(Object.fromEntries(new URL((await query).url()).searchParams)).toEqual({
    time_zone: 'Asia/Shanghai', start_time: '2027-05-09T16:00:00.000Z', end_time: '2027-05-10T16:00:00.000Z',
  })
  await expect(page.getByText('所选日期暂无付款记录')).toBeVisible()
  await expect(page.getByText('所选日期暂无商品销量')).toBeVisible()
  await expect(page.getByRole('table', { name: '最近订单' }).locator('tbody > tr')).toHaveCount(5)
})

test('概览销售错误可恢复，其他已取得的订单保持可用', async ({ page }) => {
  await page.route('**/api/v1/analytics/sales-summary?**', (route) => route.fulfill({
    status: 503, json: { code: 'DATA_SERVICE_UNAVAILABLE', message: '数据服务暂不可用', data: null },
  }), { times: 1 })
  await enter(page, '/overview')
  await expect(page.getByText('销售趋势加载失败')).toBeVisible()
  await expect(page.getByRole('table', { name: '最近订单' })).toBeVisible()
  await page.getByRole('region', { name: '销售趋势' }).getByRole('button', { name: '重试' }).click()
  await expect(page.getByLabel('每日销售额走势，按左右方向键选择日期')).toBeVisible()
})

test('退款单独重试，销售区间和数据保持可用', async ({ page }) => {
  await page.route('**/api/v1/analytics/refund-summary?**', (route) => route.abort('failed'), { times: 1 })
  await enter(page, '/overview')
  await expect(page.getByText('退款统计加载失败。', { exact: false })).toBeVisible()
  await expect(page.getByLabel('每日销售额走势，按左右方向键选择日期')).toBeVisible()
  const retry = requestFor(page, 'analytics/refund-summary')
  await page.getByRole('button', { name: '重试退款统计' }).click()
  expect(new URL((await retry).url()).searchParams.get('start_time')).toBe('2026-11-28T16:00:00.000Z')
  await expect(page.getByText('¥48.00', { exact: true })).toBeVisible()
})

test('商品按名称和状态组合筛选，并用响应中的商品 ID 读取详情', async ({ page }) => {
  await enter(page, '/products')
  const table = page.getByRole('table', { name: '商品列表' })
  await expect(table.locator('tbody > tr')).toHaveCount(10)
  await page.getByRole('searchbox', { name: '商品名称' }).fill('原木')
  await page.getByLabel('商品状态', { exact: true }).selectOption('OFF_SHELF')
  const query = requestFor(page, 'products')
  await page.getByRole('button', { name: '查询', exact: true }).click()
  expect(Object.fromEntries(new URL((await query).url()).searchParams)).toEqual({
    page: '1', page_size: '10', keyword: '原木', status: 'OFF_SHELF',
  })
  await expect(table.locator('tbody > tr')).toHaveCount(1)
  await expect(table).toContainText('原木托盘')
  await expect(table).toContainText('¥63.00')
  const detail = requestFor(page, 'products/303')
  await table.getByRole('button', { name: '查看详情' }).click()
  await detail
  await expect(page.getByRole('dialog')).toContainText('SG-0303')
  await expect(page.getByRole('dialog')).toContainText('已下架')
})

test('商品分页使用后端总数，变更筛选后回到第一页', async ({ page }) => {
  await enter(page, '/products')
  const table = page.getByRole('table', { name: '商品列表' })
  await expect(table.locator('tbody > tr')).toHaveCount(10)
  const next = requestFor(page, 'products')
  await page.getByRole('button', { name: '下一页' }).click()
  expect(new URL((await next).url()).searchParams.get('page')).toBe('2')
  await expect(table.locator('tbody > tr')).toHaveCount(2)
  await expect(page.getByRole('button', { name: '下一页' })).toBeDisabled()
  await page.getByLabel('每页条数').selectOption('20')
  await expect(table.locator('tbody > tr')).toHaveCount(12)
  await expect(page.getByText('第 1 页')).toBeVisible()
  await page.getByRole('searchbox', { name: '商品名称' }).fill('不存在的商品')
  await page.getByRole('button', { name: '查询', exact: true }).click()
  await expect(page.getByText('暂无商品')).toBeVisible()
  await page.getByRole('button', { name: '重置' }).click()
  await expect(table.locator('tbody > tr')).toHaveCount(12)
})

test('商品响应数据缺失显示错误和重试入口', async ({ page }) => {
  await page.route('**/api/v1/products?**', (route) => route.fulfill({
    status: 200, json: { code: 'OK', message: '成功', data: null },
  }), { times: 1 })
  await enter(page, '/products')
  await expect(page.getByText('商品加载失败')).toBeVisible()
  await page.getByRole('button', { name: '重试', exact: true }).click()
  await expect(page.getByRole('table', { name: '商品列表' })).toBeVisible()
})

test('订单按完整编号、状态和上海下单日期筛选，详情展示明细与成功退款', async ({ page }) => {
  await enter(page, '/orders')
  const table = page.getByRole('table', { name: '订单列表' })
  await expect(table.locator('tbody > tr')).toHaveCount(10)
  await page.getByRole('searchbox', { name: '订单编号' }).fill('DD-DEMO-0001')
  await page.getByLabel('订单状态', { exact: true }).selectOption('PAID')
  await page.getByLabel('下单开始日期').fill('2026-12-05')
  await page.getByRole('button', { name: '查询', exact: true }).click()
  await expect(page.getByRole('alert')).toContainText('请选择完整的开始和结束日期')
  await page.getByLabel('下单结束日期').fill('2026-12-05')
  const search = requestFor(page, 'orders')
  await page.getByRole('button', { name: '查询', exact: true }).click()
  expect(Object.fromEntries(new URL((await search).url()).searchParams)).toEqual({
    page: '1', page_size: '10', order_no: 'DD-DEMO-0001', status: 'PAID',
    ordered_start: '2026-12-04T16:00:00.000Z', ordered_end: '2026-12-05T16:00:00.000Z',
  })
  await expect(table.locator('tbody > tr')).toHaveCount(1)
  const detail = requestFor(page, 'orders/701')
  await table.getByRole('button', { name: '查看详情' }).click()
  await detail
  const drawer = page.getByRole('dialog')
  await expect(drawer).toContainText('雾白陶瓷咖啡杯')
  await expect(drawer).toContainText('数量 3')
  await expect(drawer).toContainText('¥144.00')
  await expect(drawer).toContainText('付款时间')
  await expect(drawer.getByRole('region', { name: '退款记录' })).toContainText('已退款')
  await expect(drawer).toContainText('订单接口暂未提供收货信息')
})

test('订单详情失败可独立重试，未付款订单明确显示未支付', async ({ page }) => {
  await enter(page, '/orders')
  await page.route('**/api/v1/orders/703', (route) => route.fulfill({
    status: 503, json: { code: 'DATA_SERVICE_UNAVAILABLE', message: '数据服务暂不可用', data: null },
  }), { times: 1 })
  const row = page.getByRole('row').filter({ hasText: 'DD-DEMO-0003' })
  await expect(row).toContainText('未支付')
  await row.getByRole('button', { name: '查看详情' }).click()
  const drawer = page.getByRole('dialog')
  await expect(drawer.getByText('无法读取详情')).toBeVisible()
  await drawer.getByRole('button', { name: '重试', exact: true }).click()
  await expect(drawer).toContainText('DD-DEMO-0003')
  await expect(drawer).toContainText('暂无退款记录')
})

test('业务接口 403 显示权限错误，401 清除会话并回到登录页', async ({ page }) => {
  await page.route('**/api/v1/products?**', (route) => route.fulfill({
    status: 403, json: { code: 'MERCHANT_SCOPE_REQUIRED', message: '当前用户没有商家权限', data: null },
  }), { times: 1 })
  await enter(page, '/products')
  await expect(page.getByRole('alert')).toContainText('当前用户没有商家权限')
  await expect(page).toHaveURL(/\/products$/)
  await page.route('**/api/v1/products?**', (route) => route.fulfill({
    status: 401, json: { code: 'AUTH_REQUIRED', message: '请先登录', data: null },
  }))
  await page.getByRole('button', { name: '重试', exact: true }).click()
  await expect(page).toHaveURL(/\/login\?redirect=\/products$/)
  expect(await page.evaluate(() => sessionStorage.length)).toBe(0)
})

test('未登录不能打开三个业务页面，守卫不会发送业务查询', async ({ page }) => {
  let calls = 0
  page.on('request', (request) => {
    if (/\/api\/v1\/(analytics|orders|products)/.test(request.url())) calls++
  })
  for (const path of ['overview', 'products', 'orders']) {
    await page.goto(`/${path}`)
    await expect(page).toHaveURL(new RegExp(`/login\\?redirect=/${path}$`))
    await expect(page.getByRole('heading', { name: '登录商家工作台' })).toBeVisible()
  }
  expect(calls).toBe(0)
})

for (const width of [1440, 1366, 1024, 390]) {
  test(`${width}px 下可操作看板、商品详情和订单详情，无页面横向溢出`, async ({ page }) => {
    await page.setViewportSize({ width, height: 820 })
    await enter(page, '/overview')
    await expect(page.getByLabel('每日销售额走势，按左右方向键选择日期')).toBeVisible()
    const noOverflow = async () => expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width)
    await noOverflow()
    const nav = page.getByRole('navigation', { name: width <= 640 ? '移动端工作台导航' : '商家工作台导航' })
    for (const [title, tableName] of [['商品管理', '商品列表'], ['订单管理', '订单列表']]) {
      await nav.getByRole('link', { name: title, exact: true }).click()
      const table = page.getByRole('table', { name: tableName })
      await table.getByRole('button', { name: '查看详情' }).first().click()
      await expect(page.getByRole('dialog')).toBeVisible()
      await noOverflow()
      await page.keyboard.press('Escape')
      await expect(page.getByRole('dialog')).toBeHidden()
      await noOverflow()
    }
  })
}
