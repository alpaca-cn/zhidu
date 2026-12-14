import { createRouter, createWebHistory } from 'vue-router'

/**
 * 路由表。
 *
 * D0 只放一个落地页，用于验证前端能起来。
 * 后续由三人按页面分工添加：
 *   M1: /login  /chat
 *   M2: /kb  /review  /course
 *   M3: /mistake
 */
const router = createRouter({
  history: createWebHistory(),
  routes: [
    {
      path: '/',
      name: 'home',
      component: () => import('@/views/HomeView.vue'),
    },
  ],
})

export default router
