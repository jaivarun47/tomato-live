import { defineConfig, loadEnv } from 'vite'
import react from '@vitejs/plugin-react'

export default defineConfig(({ mode }) => {
  const settings = loadEnv(mode, process.cwd(), 'TOMATO_BACKEND_URL')
  const target = settings.TOMATO_BACKEND_URL || 'http://127.0.0.1:8080'
  const proxy = Object.fromEntries(
    ['/api', '/actuator/health', '/docs', '/swagger-ui', '/v3/api-docs'].map((path) => [path, { target }]),
  )
  return {
    plugins: [react()],
    server: { host: '127.0.0.1', strictPort: true, proxy },
    preview: { host: '127.0.0.1', strictPort: true, proxy },
  }
})
