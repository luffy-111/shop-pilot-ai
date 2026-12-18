import { expect, test } from '@playwright/test'
import { build, preview } from 'vite'

for (const flag of [undefined, 'false', 'TRUE', 'true']) {
  test(`生产登录页的 Demo 入口开关：${flag ?? '未设置'}`, async ({ page }, info) => {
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

    const server = await preview({ ...config, preview: { host: '127.0.0.1', port: 0, proxy: {} } })
    try {
      await page.goto(new URL('/login', server.resolvedUrls!.local[0]).href)
      await expect(page.getByRole('button', { name: '登录', exact: true })).toBeEnabled()
      await expect(page.locator('.demo-note')).toHaveCount(0)
      const entry = page.getByRole('button', { name: '体验演示账号' })
      if (flag === 'true') {
        await entry.click()
        await expect(page.getByLabel('用户名')).toHaveValue('demo')
        await expect(page.getByText(/历史记录共享/)).toBeVisible()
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
