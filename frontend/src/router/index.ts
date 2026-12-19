import { createRouter, createWebHistory } from 'vue-router'
import { isLoggedIn } from '@/api/auth'

/**
 * 路由表。
 *
 * 页面归属：
 *   /           落地页（M1）
 *   /login      登录 / 注册（M1）
 *   /kb         资料库：课程 / 文件夹 / 上传（M1 保底）
 *   /chat       流式问答（M1 保底）
 *   /review     复习计划（M2）
 *   /mistake    错题本（M3）
 *
 * 守卫只拦「是否登录」，不做「角色能进哪个页面」：
 * 前端守卫永远不是权限边界，真正的拦截在 M2 的 AuthzService。
 * 两边各写一套口径迟早不一致——所以这里只做最薄的一层。
 */
const router = createRouter({
  history: createWebHistory(),
  routes: [
    {
      path: '/',
      name: 'home',
      component: () => import('@/views/HomeView.vue'),
      meta: { public: true },
    },
    {
      path: '/login',
      name: 'login',
      component: () => import('@/views/login/index.vue'),
      meta: { public: true, title: '登录' },
    },
    {
      path: '/kb',
      name: 'kb',
      component: () => import('@/views/kb/index.vue'),
      meta: { title: '资料库' },
    },
    {
      path: '/chat',
      name: 'chat',
      component: () => import('@/views/chat/index.vue'),
      meta: { title: '问答' },
    },
    {
      path: '/review',
      name: 'review',
      component: () => import('@/views/review/index.vue'),
      meta: { owner: 'M2', title: '复习计划' },
    },
    {
      path: '/mistake',
      name: 'mistake',
      component: () => import('@/views/mistake/index.vue'),
      meta: { owner: 'M3', title: '错题本与掌握度' },
    },
    {
      path: '/assignment',
      name: 'assignment',
      component: () => import('@/views/assignment/index.vue'),
      meta: { title: '作业' },
    },
      {
        path: '/stats',
        name: 'stats',
        component: () => import('@/views/stats/index.vue'),
        // 页面内部按角色决定展示：学生进来会看到"学情只对教师开放"的说明。
        // 不在路由层拦，是因为"是不是教师"要按课程判断，而路由守卫拿不到
        // 课程上下文——真正的拦截在 CourseController.stats（requireCourseTeacher）。
        meta: { title: '班级学情' },
      },
      {
        path: '/profile',
        name: 'profile',
        component: () => import('@/views/profile/index.vue'),
        meta: { title: '个人中心' },
      },
    ],
  })

router.beforeEach((to) => {
  if (to.meta.public) return true
  if (isLoggedIn()) return true
  return { path: '/login', query: { redirect: to.fullPath } }
})

export default router
