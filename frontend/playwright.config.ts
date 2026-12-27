import { defineConfig } from '@playwright/test'

const port = process.env.PHASE10_FRONTEND_PORT ?? '5173'
const url = 'http://127.0.0.1:' + port

export default defineConfig({
  testDir: './tests',
  testMatch: '**/*.pw.ts',
  workers: 1,
  timeout: 75_000,
  use: { baseURL: url, channel: 'chrome', viewport: { width: 1440, height: 960 } },
  webServer: {
    command: 'npm run dev -- --strictPort --port ' + port,
    url,
    timeout: 30_000,
    reuseExistingServer: false,
    env: {
      TOMATO_PAYMENT_WEBHOOK_SECRET: '',
      TOMATO_AUTH_JWT_SECRET_BASE64: '',
      POSTGRES_PASSWORD: '',
      PHASE10_ADMIN_TOKEN: '',
      TOMATO_DEMO_ADMISSION_CODE: '',
      TOMATO_DEMO_JWT_SECRET_BASE64: '',
      TOMATO_DEMO_PAYMENT_SECRET: '',
      TOMATO_SUPPORT_AI_API_KEY: '',
    },
  },
})
