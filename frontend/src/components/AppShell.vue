<script setup lang="ts">
/**
 * 应用外壳：左侧「液态玻璃」侧栏 + 右侧白色内容区。
 *
 * 设计要点：
 *   - 侧栏不是一条实色竖条，而是一块悬浮的玻璃面板：
 *     半透明白 + backdrop-filter 模糊提饱和 + 内侧顶部高光 + 柔影，
 *     页面的青/蓝环境光晕与滚动内容会从玻璃后面透出来。
 *   - 侧栏 position: fixed，内容区用 margin-left 让位——
 *     页面滚动时内容会从玻璃底下经过，模糊才是"真"的（否则只糊背景色）。
 *   - 可折叠成 74px 图标栏，状态记在 localStorage。
 *   - 窄屏（≤900px）自动变成顶部横条，不占满屏宽。
 */
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { cachedUser, logout } from '@/api/auth'

  type NavKey = 'kb' | 'chat' | 'review' | 'mistake' | 'assignment' | 'stats' | 'profile'

const props = defineProps<{
  /** 当前页面对应的导航项 */
  active: NavKey
  /** 内容区是否撑满视口高度（问答页要内部滚动） */
  fill?: boolean
}>()

const router = useRouter()
const me = cachedUser()

  const collapsed = ref(localStorage.getItem('zhidu_sidebar_collapsed') === '1')
  /** 退出登录确认弹窗。 */
  const confirmLogout = ref(false)
  const loggingOut = ref(false)

const roleLabel = computed(() => {
  const r = me?.role
  return r === 'TEACHER' ? '教师' : r === 'ADMIN' ? '管理员' : '学生'
})
const displayName = computed(() => me?.name || me?.username || '未登录')
const initial = computed(() => displayName.value.slice(0, 1))

function toggle(): void {
  collapsed.value = !collapsed.value
  localStorage.setItem('zhidu_sidebar_collapsed', collapsed.value ? '1' : '0')
}

  async function onLogout(): Promise<void> {
    if (loggingOut.value) return
    loggingOut.value = true
    // 先让服务端吊销 token，再跳登录页；logout() 内部无论成败都会清本地
    await logout()
    loggingOut.value = false
    confirmLogout.value = false
    router.push('/login')
  }

  /**
   * 导航项按角色裁剪：教师端不需要「复习」「错题本」——那是学生自己练的，
   * 教师要看的是班级学情与作业。其余（资料库/问答/作业/学情）两端都保留。
   */
  const allNav: { key: NavKey; to: string; label: string; hint: string; studentOnly?: boolean }[] = [
    { key: 'kb', to: '/kb', label: '资料库', hint: '课件、教材与文件夹' },
    { key: 'chat', to: '/chat', label: '问答', hint: '带原文页码的问答' },
    { key: 'review', to: '/review', label: '复习', hint: '考点与逐日计划', studentOnly: true },
    { key: 'mistake', to: '/mistake', label: '错题本', hint: '待攻克知识点', studentOnly: true },
    { key: 'assignment', to: '/assignment', label: '作业', hint: '发布、提交与批改' },
    { key: 'stats', to: '/stats', label: '学情', hint: '班级进度与薄弱点' },
  ]
  const NAV = computed(() => {
    const teacher = me?.role === 'TEACHER' || me?.role === 'ADMIN'
    return allNav.filter((n) => !(teacher && n.studentOnly))
  })
  </script>

<template>
  <div class="shell" :class="{ collapsed, fill: props.fill }">
    <!-- 侧栏背后缓慢漂移的光斑：玻璃的"液态"来自背后的东西真的在动 -->
    <div class="ambient" aria-hidden="true">
      <span class="blob blob-a" />
      <span class="blob blob-b" />
      <span class="blob blob-c" />
    </div>

    <aside class="sidebar">
      <div class="brand">
        <span class="seal" aria-hidden="true">渡</span>
        <div class="brand-text">
          <span class="brand-name">知渡</span>
        </div>
        <button
          type="button"
          class="collapse-btn"
          :aria-label="collapsed ? '展开侧栏' : '收起侧栏'"
          :title="collapsed ? '展开侧栏' : '收起侧栏'"
          @click="toggle"
        >
          <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" :class="{ flip: collapsed }">
            <path d="m14 7-5 5 5 5" />
            <path d="m18.5 7-5 5 5 5" />
          </svg>
        </button>
      </div>

      <p class="nav-label">工作台</p>
      <nav class="nav" aria-label="主导航">
        <router-link
          v-for="item in NAV"
          :key="item.key"
          :to="item.to"
          class="nav-item"
          :class="{ active: props.active === item.key }"
          :title="item.hint"
          :aria-current="props.active === item.key ? 'page' : undefined"
        >
          <!-- 资料库：层叠 -->
          <svg v-if="item.key === 'kb'" viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
            <path d="M12 3.2 20 7.6l-8 4.4-8-4.4 8-4.4Z" />
            <path d="m4 12 8 4.4 8-4.4" />
            <path d="m4 16.4 8 4.4 8-4.4" />
          </svg>
          <!-- 问答：对话气泡 -->
          <svg v-else-if="item.key === 'chat'" viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
            <path d="M20 11.5c0 4.14-3.58 7.5-8 7.5-.9 0-1.77-.14-2.58-.4L5 20l1.3-3.5A7.3 7.3 0 0 1 4 11.5C4 7.36 7.58 4 12 4s8 3.36 8 7.5Z" />
            <path d="M9.5 10.2h5" />
            <path d="M9.5 13.4h3.2" />
          </svg>
          <!-- 复习：带勾的日历 -->
          <svg v-else-if="item.key === 'review'" viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
            <rect x="4" y="5.5" width="16" height="14.5" rx="2.6" />
            <path d="M4 10.2h16" />
            <path d="M8.2 3.4v3.4M15.8 3.4v3.4" />
            <path d="m8.9 14.9 2.1 2.1 4-4.1" />
          </svg>
          <!-- 错题本：书签 -->
          <svg v-else viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
            <path d="M7.4 4h9.2A1.6 1.6 0 0 1 18.2 5.6v14.2l-6.2-3.6-6.2 3.6V5.6A1.6 1.6 0 0 1 7.4 4Z" />
            <path d="M12 8v3.4" />
            <path d="M12 14.2v.2" />
          </svg>
          <span class="nav-text">{{ item.label }}</span>
        </router-link>
      </nav>

        <div class="side-foot">
          <router-link to="/profile" class="user" :title="`${displayName} · ${roleLabel}（个人中心）`">
            <span class="avatar" aria-hidden="true">{{ initial }}</span>
            <div class="user-text">
              <span class="user-name">{{ displayName }}</span>
              <span class="user-role">{{ roleLabel }}</span>
            </div>
          </router-link>
          <button type="button" class="logout-btn" aria-label="退出登录" title="退出登录" @click="confirmLogout = true">
            <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <path d="M14.5 4.6h3a1.9 1.9 0 0 1 1.9 1.9v11a1.9 1.9 0 0 1-1.9 1.9h-3" />
              <path d="m10.2 8-4 4 4 4" />
              <path d="M6.6 12h9.4" />
            </svg>
          </button>
        </div>
      </aside>

      <div class="content">
        <slot />
      </div>

      <!-- 退出登录确认弹窗 -->
      <Teleport to="body">
        <div v-if="confirmLogout" class="logout-mask" role="presentation" @click.self="confirmLogout = false">
          <section class="logout-dialog" role="dialog" aria-modal="true" aria-labelledby="logout-title">
            <h2 id="logout-title">提示</h2>
            <p>确认退出登录吗？</p>
            <div class="logout-actions">
              <button type="button" class="logout-cancel" :disabled="loggingOut" @click="confirmLogout = false">取消</button>
              <button type="button" class="logout-ok" :disabled="loggingOut" @click="onLogout">
                {{ loggingOut ? '退出中…' : '确认' }}
              </button>
            </div>
          </section>
        </div>
      </Teleport>
    </div>
  </template>

<style scoped>
.shell {
  position: relative;
  display: flex;
  flex-direction: column;
  min-height: 100vh;
  background: transparent;
}

/* ============ 环境光斑（在玻璃后面） ============ */
.ambient {
  position: fixed;
  inset: 0;
  z-index: 0;
  overflow: hidden;
  pointer-events: none;
}

.blob {
  position: absolute;
  border-radius: 50%;
  filter: blur(60px);
  opacity: 0.55;
  animation: drift 18s ease-in-out infinite alternate;
}

.blob-a {
  top: -12%;
  left: -6%;
  width: 420px;
  height: 420px;
  background: radial-gradient(circle at 40% 40%, rgba(124, 108, 255, 0.5), rgba(124, 108, 255, 0) 68%);
}

.blob-b {
  bottom: -18%;
  left: 4%;
  width: 460px;
  height: 460px;
  background: radial-gradient(circle at 50% 50%, rgba(122, 168, 255, 0.38), rgba(122, 168, 255, 0) 68%);
  animation-delay: -6s;
  animation-duration: 22s;
}

.blob-c {
  top: 34%;
  left: 16%;
  width: 280px;
  height: 280px;
  background: radial-gradient(circle at 50% 50%, rgba(255, 190, 160, 0.26), rgba(255, 190, 160, 0) 68%);
  animation-delay: -11s;
  animation-duration: 26s;
}

@keyframes drift {
  from {
    transform: translate3d(-16px, -10px, 0) scale(1);
  }
  to {
    transform: translate3d(22px, 18px, 0) scale(1.12);
  }
}

/* ============ 侧栏：悬浮液态玻璃 ============ */
.sidebar {
  position: fixed;
  top: 14px;
  left: 14px;
  bottom: 14px;
  z-index: 40;
  width: 240px;
  display: flex;
  flex-direction: column;
  padding: 18px 14px 14px;
  border-radius: 24px;
  border: 1px solid var(--glass-edge);
  background: var(--glass-bg);
  -webkit-backdrop-filter: var(--glass-blur);
  backdrop-filter: var(--glass-blur);
  box-shadow:
    var(--glass-shadow),
    inset 0 1px 0 rgba(255, 255, 255, 0.95),
    inset 0 -1px 0 rgba(255, 255, 255, 0.4);
  color: var(--text);
  overflow: hidden;
  transition: width 0.2s ease, padding 0.2s ease, border-radius 0.2s ease;
}

/* 顶部内侧的一抹高光 + 底部靛紫折射：玻璃的厚度感 */
.sidebar::before {
  content: '';
  position: absolute;
  inset: 0;
  border-radius: inherit;
  background:
    linear-gradient(118deg, rgba(255, 255, 255, 0.62) 0%, rgba(255, 255, 255, 0) 30%),
    linear-gradient(298deg, rgba(124, 108, 255, 0.18) 0%, rgba(124, 108, 255, 0) 42%);
  pointer-events: none;
  z-index: 0;
}

/* 右侧边缘的一道细折射边，像玻璃的倒角 */
.sidebar::after {
  content: '';
  position: absolute;
  inset: 10px 0 10px auto;
  width: 1px;
  border-radius: 1px;
  background: linear-gradient(
    to bottom,
    transparent,
    rgba(255, 255, 255, 0.95) 22%,
    rgba(124, 108, 255, 0.26) 58%,
    transparent
  );
  pointer-events: none;
  z-index: 0;
}

.sidebar > * {
  position: relative;
  z-index: 1;
}

.brand {
  display: flex;
  align-items: center;
  gap: 11px;
  padding: 2px 6px 18px;
}

.seal {
  width: 38px;
  height: 38px;
  flex: 0 0 38px;
  display: grid;
  place-items: center;
  border-radius: 12px;
  background: linear-gradient(140deg, #8b8cff, #646cff 72%);
  color: #fff;
  font-family: var(--font-serif);
  font-size: 21px;
  font-weight: 700;
  line-height: 1;
  box-shadow:
    inset 0 1px 0 rgba(255, 255, 255, 0.45),
    0 6px 16px rgba(100, 108, 255, 0.32);
}

.brand-text {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.brand-name {
  font-family: var(--font-serif);
  font-size: 19px;
  font-weight: 700;
  letter-spacing: 0.08em;
  color: var(--text);
  line-height: 1.2;
}

.collapse-btn {
  margin-left: auto;
  flex: 0 0 28px;
  width: 28px;
  height: 28px;
  display: grid;
  place-items: center;
  border: 1px solid rgba(255, 255, 255, 0.6);
  border-radius: 9px;
  background: rgba(255, 255, 255, 0.42);
  color: var(--text-2);
  cursor: pointer;
  transition: background 0.14s, color 0.14s, box-shadow 0.14s;
}

.collapse-btn:hover {
  background: rgba(255, 255, 255, 0.85);
  color: var(--accent-700);
  box-shadow: 0 2px 8px rgba(37, 30, 78, 0.1);
}

.collapse-btn svg {
  transition: transform 0.18s ease;
}

.collapse-btn svg.flip {
  transform: rotate(180deg);
}

.nav-label {
  margin: 4px 11px 8px;
  font-size: 14px;
  letter-spacing: 0.16em;
  color: var(--text-3);
  font-weight: 600;
}

.nav {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.nav-item {
  display: flex;
  align-items: center;
  gap: 13px;
  /* 导航项加高：原来是 10px 上下内边距，14px 字顶得很紧，
     六个项挤在一起像一张列表而不是"可以点的地方" */
  padding: 12px 14px;
  border-radius: 13px;
  border: 1px solid transparent;
  color: var(--text-2);
  font-size: var(--fs-base);
  font-weight: 550;
  text-decoration: none;
  transition: background-color var(--dur-fast) var(--ease-out),
    color var(--dur-fast) var(--ease-out),
    box-shadow var(--dur-fast) var(--ease-out),
    border-color var(--dur-fast) var(--ease-out),
    transform var(--dur-press) var(--ease-out);
}

/* 按下时轻微内收：配合内容区入场，让"点了确实生效"这件事有触感。
   只动 transform，不动尺寸——改宽高会触发重排，六个导航项一起抖。 */
.nav-item:active {
  transform: scale(var(--press-scale));
}

.nav-item svg {
  flex: 0 0 20px;
  color: var(--text-3);
  transition: color var(--dur-fast) var(--ease-out);
}

/* 只在真有指针的设备上给悬停态：触屏上 :hover 会"粘住"，看起来像坏了 */
@media (hover: hover) and (pointer: fine) {
  .nav-item:hover {
    background: rgba(255, 255, 255, 0.62);
    border-color: rgba(255, 255, 255, 0.75);
    color: var(--text);
    box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.85), 0 2px 8px rgba(37, 30, 78, 0.06);
  }

  .nav-item:hover svg {
    color: var(--accent-600);
  }
}

.nav-item.active {
  background: linear-gradient(135deg, #5961f6, #646cff 58%, #8b8cff);
  border-color: rgba(255, 255, 255, 0.35);
  color: #fff;
  box-shadow:
    0 8px 20px rgba(100, 108, 255, 0.3),
    inset 0 1px 0 rgba(255, 255, 255, 0.3);
  /*
   * 选中项加一道缓慢扫过的光泽（2026-12-20）。
   *
   * 为什么值得加：侧栏切页是"每天几十次"的频率——按 Emil 的门槛，
   * 这个频次不该有明显的位移动效，但一道极慢的光泽扫过属于
   * 「状态指示」，不打断操作，只让选中态显得是"活的"。
   * 周期 6s，慢到不会在快速切页时看到闪烁。
   */
  position: relative;
  overflow: hidden;
  isolation: isolate;
}

.nav-item.active::after {
  content: '';
  position: absolute;
  inset: 0;
  border-radius: inherit;
  background: linear-gradient(
    105deg,
    transparent 32%,
    rgba(255, 255, 255, 0.28) 46%,
    rgba(255, 255, 255, 0.06) 54%,
    transparent 68%
  );
  transform: translateX(-120%);
  animation: nav-sheen 6s var(--ease-in-out) 1.2s infinite;
  pointer-events: none;
  z-index: -1;
}

@keyframes nav-sheen {
  0%, 62% { transform: translateX(-120%); }
  88%, 100% { transform: translateX(120%); }
}

.nav-item.active svg {
  color: #fff;
}

.side-foot {
  margin-top: auto;
  display: flex;
  align-items: center;
  gap: 6px;
  padding-top: 12px;
  border-top: 1px solid rgba(37, 30, 78, 0.09);
}

  .user {
    display: flex;
    align-items: center;
    gap: 10px;
    flex: 1;
    min-width: 0;
    padding: 6px;
    border-radius: 12px;
    text-decoration: none;
    color: inherit;
    transition: background 0.14s;
  }

  .user:hover {
    background: rgba(255, 255, 255, 0.62);
  }

  /* ============ 退出登录确认弹窗 ============ */
  .logout-mask {
    position: fixed;
    inset: 0;
    z-index: 200;
    display: grid;
    place-items: center;
    background: rgba(31, 28, 51, 0.32);
    backdrop-filter: blur(4px);
  }

  .logout-dialog {
    width: min(380px, 92vw);
    padding: 22px 24px 18px;
    border-radius: 18px;
    background: #fff;
    box-shadow: 0 24px 60px rgba(31, 28, 51, 0.22);
    text-align: left;
  }

  .logout-dialog h2 {
    margin: 0 0 8px;
    font-size: 17px;
    font-weight: 700;
    color: var(--text);
  }

  .logout-dialog p {
    margin: 0 0 20px;
    font-size: 14px;
    color: var(--text-2);
    line-height: 1.6;
  }

  .logout-actions {
    display: flex;
    justify-content: flex-end;
    gap: 10px;
  }

  .logout-cancel,
  .logout-ok {
    height: 36px;
    padding: 0 20px;
    border-radius: 10px;
    font-size: 14.5px;
    font-weight: 600;
    cursor: pointer;
    font-family: inherit;
  }

  .logout-cancel {
    border: 1px solid var(--line-strong);
    background: #fff;
    color: var(--text-2);
  }

  .logout-cancel:hover {
    background: var(--surface-2);
  }

  .logout-ok {
    border: 0;
    background: linear-gradient(135deg, #5961f6, #646cff 60%, #8b8cff);
    color: #fff;
    box-shadow: 0 6px 16px rgba(100, 108, 255, 0.32);
  }

  .logout-ok:disabled,
  .logout-cancel:disabled {
    opacity: 0.6;
    cursor: default;
  }

.avatar {
  width: 34px;
  height: 34px;
  flex: 0 0 34px;
  display: grid;
  place-items: center;
  border-radius: 50%;
  background: linear-gradient(140deg, #e4e6ff, #c9ccff);
  border: 1px solid rgba(255, 255, 255, 0.9);
  color: var(--accent-700);
  font-size: 14px;
  font-weight: 700;
  box-shadow: 0 2px 8px rgba(100, 108, 255, 0.18);
}

.user-text {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.user-name {
  font-size: 14px;
  font-weight: 600;
  color: var(--text);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.user-role {
  font-size: 12.5px;
  color: var(--text-3);
}

.logout-btn {
  flex: 0 0 32px;
  width: 32px;
  height: 32px;
  display: grid;
  place-items: center;
  border: 1px solid transparent;
  border-radius: 10px;
  background: transparent;
  color: var(--text-3);
  cursor: pointer;
  transition: background 0.14s, color 0.14s, border-color 0.14s;
}

.logout-btn:hover {
  background: rgba(255, 255, 255, 0.72);
  border-color: rgba(255, 255, 255, 0.8);
  color: var(--danger);
}

/* ============ 内容区 ============ */
.content {
  position: relative;
  z-index: 1;
  flex: 1;
  min-width: 0;
  min-height: 100vh;
  margin-left: 268px;
    /* 页面切换入场：只淡入 + 轻微上浮，不做位移滑动 */
    /* fill-mode 用 backwards 而不是 both：both 会让动画结束后仍保持
       「动画生效」状态，其末帧 transform:none 仍建立一个固定定位包含块，
       导致页面里 position:fixed 的弹窗（自测题面板等）相对整个可滚动
       .content 居中、而不是相对视口居中（实测在长页面上弹窗掉到屏幕外）。
       backwards 只在开始前应用首帧，结束后回到基础样式，无副作用。 */
    animation: content-enter var(--dur-slow) var(--ease-out) backwards;
}

/*
 * 为什么动画放在 .content 而不是路由出口的 <Transition>
 *
 * 每个页面各自渲染一次 <AppShell>（在 views 下每个页面的 index.vue 里
 * 都能搜到），也就是说切换路由时整个外壳都在重建。把 Transition 加在
 * App.vue 的 <router-view> 上，淡出淡入的是**整个 shell**——侧栏会跟着
 * 闪一下，比不加动画更难看。
 *
 * 只让 .content 动，侧栏就是静止的，视觉上"内容换了、框架没动"，
 * 这也是导航类界面该有的感觉。
 *
   * 为什么用 backwards：动画结束后属性回到自然值（opacity:1 / transform:none），
   * 与末帧完全一致，不会回跳；同时动画不再保持"生效"状态，
   * fixed 弹窗才能相对视口定位（both/forwards 会留下包含块，见上）。
 */
@keyframes content-enter {
  from {
    opacity: 0;
    transform: translateY(10px) scale(0.994);
  }
  to {
    opacity: 1;
    transform: none;
  }
}

/*
 * 内容区的孩子依次升起（2026-12-20）。
 *
 * 为什么不用 JS：路由切换时整个 shell 重建，纯 CSS 就能做到"换页有一点点仪式感"，
 * 不必引入任何库。用 animation-delay 让标题、工具条、正文有先后，
 * 比"整块内容一起淡入"更耐看。
 *
 * 只作用于直接子元素，且只动 transform/opacity，走合成层。
 * 延迟压在 40–120ms：再长就会让"换页"变成"等页"。
 */
  .content > * {
    animation: content-child-in var(--dur-slow) var(--ease-out) backwards;
  }

.content > *:nth-child(1) { animation-delay: 40ms; }
.content > *:nth-child(2) { animation-delay: 80ms; }
.content > *:nth-child(3) { animation-delay: 110ms; }

@keyframes content-child-in {
  from {
    opacity: 0;
    transform: translateY(8px);
  }
  to {
    opacity: 1;
    transform: none;
  }
}

/*
 * chat 页是固定高、内部滚动的布局（.shell.fill .content 用了 overflow:hidden），
 * transform 会让它产生新的包含块，滚动容器的高度计算可能出偏差。
 * 所以固定高布局只淡入、不位移。
 *
 * 注意：这条必须和下面 .shell.fill .content 的尺寸规则合在一起看。
 * 分成两条写也合法（CSS 会合并声明），但后来者若只改一条很容易把
 * animation-name 覆盖掉——这里显式指明只覆盖动画名，尺寸规则留在下面。
 */
.shell.fill .content {
  animation-name: content-fade;
}

@keyframes content-fade {
  from {
    opacity: 0;
  }
  to {
    opacity: 1;
  }
}

.shell.fill {
  height: 100vh;
  overflow: hidden;
}

.shell.fill .content {
  height: 100vh;
  min-height: 0;
  overflow: hidden;
  display: flex;
  flex-direction: column;
}

/* ============ 折叠态 ============ */
.collapsed .sidebar {
  width: 74px;
  padding: 16px 10px 12px;
  align-items: center;
}

.collapsed .content {
  margin-left: 102px;
}

.collapsed .brand {
  flex-direction: column;
  gap: 8px;
  padding: 2px 0 14px;
}

.collapsed .brand-text,
.collapsed .nav-label,
.collapsed .nav-text,
.collapsed .user-text {
  display: none;
}

.collapsed .collapse-btn {
  margin: 0;
}

.collapsed .nav {
  width: 100%;
  align-items: stretch;
}

.collapsed .nav-item {
  justify-content: center;
  padding: 11px 0;
}

.collapsed .side-foot {
  flex-direction: column;
  gap: 4px;
  width: 100%;
}

.collapsed .user {
  justify-content: center;
  padding: 4px 0;
}

/* ============ 窄屏：侧栏变顶部玻璃横条 ============ */
@media (max-width: 900px) {
  .sidebar,
  .collapsed .sidebar {
    position: sticky;
    top: 8px;
    left: auto;
    right: auto;
    bottom: auto;
    width: auto;
    height: auto;
    margin: 8px 10px 0;
    flex-direction: row;
    align-items: center;
    gap: 8px;
    padding: 8px 12px;
    border-radius: 18px;
    overflow: visible;
    transition: none;
  }

  .sidebar::after {
    display: none;
  }

  .brand,
  .collapsed .brand {
    flex-direction: row;
    padding: 0;
    gap: 8px;
    flex: none;
  }

  .seal {
    width: 32px;
    height: 32px;
    flex-basis: 32px;
    font-size: 17px;
    border-radius: 10px;
  }

  .brand-text,
  .collapse-btn,
  .nav-label,
  .user,
  .user-text {
    display: none;
  }

  .nav,
  .collapsed .nav {
    flex-direction: row;
    gap: 3px;
    flex: 1;
    min-width: 0;
    overflow-x: auto;
    scrollbar-width: none;
    width: auto;
  }

  .nav::-webkit-scrollbar {
    display: none;
  }

  .nav-item,
  .collapsed .nav-item {
    padding: 8px 11px;
    border-radius: 10px;
    gap: 6px;
    white-space: nowrap;
    font-size: 14.5px;
  }

  .side-foot,
  .collapsed .side-foot {
    margin: 0;
    border: 0;
    padding: 0;
    flex-direction: row;
    width: auto;
    flex: none;
  }

  .content,
  .collapsed .content {
    margin-left: 0;
    min-height: 0;
  }

  .shell.fill .content {
    height: auto;
    flex: 1;
    min-height: 0;
  }
}

/* ============ 减少动效 ============ */
/*
 * 不是"零动效"：换页与选中态都是有助理解的反馈，保留成短促的淡入；
 * 去掉的是位移、光泽扫过这类会晃的动作。
 */
@media (prefers-reduced-motion: reduce) {
  .content,
  .content > * {
    animation: content-fade 200ms ease both;
  }

  .nav-item.active::after {
    animation: none;
    display: none;
  }

  .nav-item:active {
    transform: none;
  }

  .ambient .blob {
    animation: none;
  }
}
</style>
