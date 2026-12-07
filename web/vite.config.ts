import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

const target = process.env.GATEWAY_URL ?? 'http://127.0.0.1:18080'
const proxy = Object.fromEntries(['/api', '/v1', '/swagger-ui', '/v3/api-docs'].map(path => [path, { target }]))
export default defineConfig({
  plugins: [vue()],
  server: { host: '127.0.0.1', proxy },
  preview: { host: '127.0.0.1', proxy }
})
