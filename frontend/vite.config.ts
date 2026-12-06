import { defineConfig, loadEnv } from 'vite'
import vue from '@vitejs/plugin-vue'
import { mockAuth } from './mocks/auth'

export default defineConfig(({ command, mode, isPreview }) => {
  const mock = command === 'serve' && !isPreview && mode === 'mock'
  const env = loadEnv(mode, import.meta.dirname, 'SHOPPILOT_')
  return {
    plugins: mock ? [mockAuth(), vue()] : [vue()],
    server: {
      host: '127.0.0.1',
      proxy: mock ? undefined : {
        '/api': {
          target: env.SHOPPILOT_API_TARGET || 'http://127.0.0.1:8080',
          changeOrigin: true,
        },
      },
    },
  }
})
