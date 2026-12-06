import { defineConfig } from '@playwright/test'

export default defineConfig({
  testDir: './tests',
  testMatch: '**/*.spec.ts',
  globalSetup: './tests/setup.ts',
  use: {
    baseURL: 'http://127.0.0.1:4175',
    channel: process.env.SHOPPILOT_BROWSER_CHANNEL,
    viewport: { width: 1366, height: 768 },
  },
})
