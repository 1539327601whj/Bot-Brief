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
        manualChunks(id) {
          if (!id.includes('node_modules')) return undefined
          if (id.includes('/echarts/') || id.includes('\\echarts\\') || id.includes('zrender')) {
            return 'vendor-echarts'
          }
          if (id.includes('/antd/') || id.includes('\\antd\\') || id.includes('@ant-design') || id.includes('rc-')) {
            return 'vendor-antd'
          }
          if (id.includes('react-markdown') || id.includes('remark') || id.includes('micromark') || id.includes('mdast') || id.includes('unist')) {
            return 'vendor-markdown'
          }
          if (id.includes('/react/') || id.includes('\\react\\') || id.includes('react-dom') || id.includes('react-router')) {
            return 'vendor-react'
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
