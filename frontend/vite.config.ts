import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { fileURLToPath, URL } from 'node:url'

export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  server: {
    port: 9527,
    proxy: {
      // 开发期把 API 与 WS 转发到 Java 主服务（:8081）
      //
      // 注意：这里原本写的是 8080 / edge-go。但 2026-12-14 的架构变更
      // （docs/03 v3）已经删掉了 Go 边缘层，WebSocket 也并入 Java，
      // 8080 上不会再有服务——留着会让本地联调时所有 /api 请求 502，
      // 而且报错信息看起来像"后端没开"，实际是代理指错了端口。
      '/api': { target: 'http://127.0.0.1:8081', changeOrigin: true },
      '/ws': { target: 'ws://127.0.0.1:8081', ws: true },
    },
  },
  build: {
    // 2Mbps 带宽：不生成 sourcemap
    sourcemap: false,
    // 首屏 gzip ≤ 400KB（见 docs/04 §7.3）
    chunkSizeWarningLimit: 600,
    rollupOptions: {
      output: {
        manualChunks: {
          vendor: ['vue', 'vue-router', 'pinia'],
          ui: ['naive-ui'],
        },
      },
    },
  },
})
