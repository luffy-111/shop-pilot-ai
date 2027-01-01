import { expect, test } from '@playwright/test'
import { build, preview } from 'vite'

for (const flag of [undefined, 'false', 'TRUE', 'true']) {
  test(`生产登录页的 Demo 入口开关：${flag ?? '未设置'}`, async ({ page, baseURL }, info) => {
    test.setTimeout(90_000)
    // 隔离本机环境文件和常规 dist，确保验证的是各自的构建产物。
    const config = {
      envFile: false as const,
      logLevel: 'error' as const,
      build: { outDir: info.outputPath('dist') },
    }
    // Playwright 的全局 Mock 服务会设置开发环境，单独还原生产构建条件。
    const { NODE_ENV, VITE_DEMO_ENABLED } = process.env
    try {
      process.env.NODE_ENV = 'production'
      if (flag === undefined) delete process.env.VITE_DEMO_ENABLED
      else process.env.VITE_DEMO_ENABLED = flag
      await build(config)
    } finally {
      for (const [key, value] of Object.entries({ NODE_ENV, VITE_DEMO_ENABLED })) {
        if (value === undefined) delete process.env[key]
        else process.env[key] = value
      }
    }

    const server = await preview({ ...config, preview: { host: '127.0.0.1', port: 0, proxy: { '/api': baseURL! } } })
    try {
      await page.goto(new URL('/login', server.resolvedUrls!.local[0]).href)
      await expect(page.getByRole('button', { name: '登录', exact: true })).toBeEnabled()
      await expect(page.locator('.demo-note')).toHaveCount(0)
      // 独立公网 Demo 外链始终展示，不依赖 VITE_DEMO_ENABLED，且严格新标签页 noopener noreferrer
      const externalDemo = page.getByRole('link', { name: '在线体验 Demo ↗' })
      await expect(externalDemo).toBeVisible()
      await expect(externalDemo).toHaveAttribute('href', 'https://demo.wgqiang.com/')
      await expect(externalDemo).toHaveAttribute('target', '_blank')
      await expect(externalDemo).toHaveAttribute('rel', 'noopener noreferrer')
      await expect(page.getByText('还没有商家账户？想先体验产品？')).toBeVisible()
      await expect(page.getByText('无需注册 · 独立演示环境 · 使用模拟数据')).toBeVisible()
      const entry = page.getByRole('button', { name: '体验演示账号' })
      if (flag === 'true') {
        await entry.click()
        await expect(page.getByLabel('用户名')).toHaveValue('demo')
        await expect(page.getByText(/历史记录仅本次登录可见/)).toBeVisible()
        // 生产构建只接本地 Mock 后端，验证演示访客不能用回车绕过预览。
        const streams: string[] = []
        page.on('request', request => {
          if (request.url().includes('/chat/stream')) streams.push(request.url())
        })
        await page.getByLabel('密码', { exact: true }).fill('demo-only')
        await page.getByRole('button', { name: '登录', exact: true }).click()
        await page.getByLabel('演示体验指引').getByRole('link', { name: /体验 Agent 经营问答/ }).click()
        const input = page.getByRole('textbox', { name: '输入经营问题' })
        await expect(input).toHaveValue('昨天的销售额是多少？')
        await expect(page.getByRole('button', { name: '发送', exact: true })).toBeDisabled()
        await input.press('Enter')
        await expect(page.getByText('仅供预览 · 真实问答尚未开放')).toBeVisible()
        await expect(input).toHaveValue('昨天的销售额是多少？')
        expect(streams).toEqual([])
      } else {
        await expect(entry).toHaveCount(0)
        await page.getByLabel('用户名').fill('demo')
        await expect(page.locator('.demo-entry')).toHaveCount(0)
      }
    } finally {
      await server.close()
    }
  })
}
