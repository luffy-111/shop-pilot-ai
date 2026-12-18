import { expect, test, type Page } from '@playwright/test'

async function signIn(page: Page, target = '/overview') {
  await page.goto(target)
  await page.getByLabel('用户名').fill('merchant-demo')
  await page.getByLabel('密码', { exact: true }).fill('demo-only')
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await page.waitForURL(url => url.pathname === target)
}

const order = (overrides: Record<string, unknown>) => ({
  id: '801', order_no: 'DD-UX-0001', status: 'CREATED', order_amount: '88.00', paid_amount: null,
  ordered_at: '2026-12-05T03:20:00.000Z', paid_at: null, completed_at: null, cancelled_at: null,
  created_at: '2026-12-05T03:20:00.000Z', updated_at: '2026-12-05T03:20:00.000Z', ...overrides,
})

test('未付款订单显示未支付，已支付零元仍显示真实金额', async ({ page }) => {
  await signIn(page)
  await page.route('**/api/v1/orders?**', (route) => route.fulfill({
    json: {
      code: 'OK', message: '成功', data: {
        items: [
          order({}),
          order({ id: '802', order_no: 'DD-UX-0002', status: 'PAID', order_amount: '0.00',
            paid_amount: '0.00', paid_at: '2026-12-05T03:21:00.000Z' }),
        ],
        page: 1, page_size: 10, total: '2',
      },
    },
  }))
  await page.goto('/orders')
  const unpaid = page.getByRole('row').filter({ hasText: 'DD-UX-0001' })
  const zero = page.getByRole('row').filter({ hasText: 'DD-UX-0002' })
  await expect(unpaid).toContainText('待付款')
  await expect(unpaid).toContainText('未支付')
  await expect(unpaid).not.toContainText('¥0.00')
  await expect(zero).toContainText('¥0.00')
})

test('助手空会话提供知识库示例，点击后先填入输入框', async ({ page }) => {
  await signIn(page, '/assistant')
  await page.locator('.thread-sidebar').getByRole('button', { name: '新建会话', exact: true }).click()
  const thread = page.getByRole('region', { name: '对话消息' })
  await expect(thread).toContainText('查询店铺文档时，请以「知识库：」开头')
  const example = thread.getByRole('button', { name: '退货规则（知识库）', exact: true })
  await expect(example).toBeVisible()
  await example.click()
  await expect(page.getByRole('textbox', { name: '输入经营问题' })).toHaveValue('知识库：本店的退货规则是什么？')
})

test('回答提供复制入口，并复制原始回答文本', async ({ page }) => {
  await page.context().grantPermissions(['clipboard-read', 'clipboard-write'])
  await signIn(page, '/assistant')
  await expect(page.getByText('历史演示回复', { exact: false }).first()).toBeVisible()
  await page.getByRole('button', { name: '复制回答', exact: true }).first().click()
  await expect(page.getByRole('button', { name: '回答已复制', exact: true })).toBeVisible()
  const copied = await page.evaluate(() => navigator.clipboard.readText())
  expect(copied).toContain('历史演示回复')
})

test('知识库上传抽屉说明格式、索引过程和真实状态', async ({ page }) => {
  await signIn(page, '/knowledge')
  await page.getByRole('button', { name: '上传文档', exact: true }).click()
  const drawer = page.getByRole('dialog', { name: '上传知识文档' })
  await expect(drawer).toContainText('索引完成前，文档不会用于问答')
  await expect(drawer).toContainText('支持 PDF 或 UTF-8 Markdown')
  await expect(drawer).toContainText('状态说明')
  await expect(drawer).toContainText('不代表生产 RAG 验收通过')
})

test.describe('移动端工作台', () => {
  test.use({ viewport: { width: 390, height: 844 } })

  test('使用底部导航切换模块，不显示桌面侧栏', async ({ page }) => {
    await signIn(page)
    await expect(page.locator('.side-rail')).toBeHidden()
    const nav = page.getByRole('navigation', { name: '移动端工作台导航' })
    await expect(nav).toBeVisible()
    await nav.getByRole('link', { name: '订单管理', exact: true }).click()
    await expect(page).toHaveURL(/\/orders$/)
    await expect(nav.getByRole('link', { name: '订单管理', exact: true })).toHaveAttribute('aria-current', 'page')
  })

  test('经营助手的发送按钮和输入提示不被底部导航遮挡', async ({ page }) => {
    await signIn(page, '/assistant')
    const help = page.locator('#composer-help')
    const send = page.getByRole('button', { name: '发送', exact: true })
    await expect(help).toBeVisible()
    for (const [width, height] of [[320, 568], [375, 667], [390, 844], [568, 320], [667, 375]]) {
      await page.setViewportSize({ width, height })
      const nav = await page.locator('.bottom-nav').boundingBox()
      for (const element of [send, help]) {
        const bottom = await element.evaluate(node => node.getBoundingClientRect().bottom)
        expect(bottom, width + 'px').toBeLessThanOrEqual(nav?.y ?? height)
      }
    }
  })

  test('自定义日期的键盘焦点按视觉顺序从应用日期移到刷新数据', async ({ page }) => {
    await signIn(page)
    await page.getByLabel('统计日期范围').selectOption('custom')
    const apply = page.getByRole('button', { name: '应用日期' })
    const refresh = page.getByRole('button', { name: '刷新数据' })
    await expect(refresh).toBeEnabled()
    await apply.focus()
    await page.keyboard.press('Tab')
    await expect(refresh).toBeFocused()
    const a = await apply.boundingBox()
    const b = await refresh.boundingBox()
    expect(b!.y > a!.y || (b!.y === a!.y && b!.x > a!.x)).toBe(true)
  })

  test('移动端页面不出现横向溢出', async ({ page }) => {
    await signIn(page)
    for (const path of ['/overview', '/products', '/orders', '/assistant', '/knowledge']) {
      await page.goto(path)
      await page.waitForLoadState('networkidle')
      const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth)
      expect(overflow, `${path} 横向溢出`).toBeLessThanOrEqual(1)
    }
  })
})
