import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import path from 'path'

export default defineConfig({
  plugins: [react()],
  resolve: {
    alias: {
      '@': path.resolve(__dirname, './src'),
    },
  },
  build: {
    rollupOptions: {
      output: {
        // 严禁将 react / react-dom / antd / @ant-design / rc-* / react-markdown 拆到不同 manualChunks！
        // Rollup 会把 CommonJS helper（getDefaultExportFromCjs）打进其中一块，与 vendor-react 形成双向
        // 循环依赖，导致线上首屏报 `Cannot read properties of undefined (reading 'version')` 整站白屏
        // （历史事故：446627b、c28e681）。此处只安全拆分零 React 依赖的纯图形引擎 echarts/zrender，
        // 其余由 Rollup 配合 React.lazy 路由懒加载自动分包，并由 build 末尾的 check-chunk-cycles.mjs 硬门禁守护。
        manualChunks(id) {
          if (!id.includes('node_modules')) return undefined
          if (id.includes('/echarts/') || id.includes('\\echarts\\') || id.includes('zrender')) {
            return 'vendor-echarts'
          }
          return undefined
        },
      },
    },
  },
  server: {
    port: 5173,
    proxy: {
      '/api': {
        target: 'http://localhost:8081',
        changeOrigin: true,
      },
    },
  },
})
