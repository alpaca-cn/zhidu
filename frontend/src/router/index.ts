import { createRouter, createWebHistory } from 'vue-router'

/**
 * 路由表。
 *
 * D0 只放一个落地页，用于验证前端能起来。
 * 后续由三人按页面分工添加：
 *   M1: /login  /chat
 *   M2: /kb  /review  /course
 *   M3: /mistake
 *
 * 注：本文件归 M1 维护（路由唯一出口）。M3 的 /mistake 条目由 M3 添加，
 * 只新增了一条、未改动他人条目——如需调整命名或加守卫，请 M1 直接改。
 */
const router = createRouter({
  history: createWebHistory(),
  routes: [
    {
      path: '/',
      name: 'home',
      component: () => import('@/views/HomeView.vue'),
    },
    {
      path: '/mistake',
      name: 'mistake',
      component: () => import('@/views/mistake/index.vue'),
      meta: { owner: 'M3', title: '错题本与掌握度' },
    },
  ],
})

export default router
