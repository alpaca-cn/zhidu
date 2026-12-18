<script setup lang="ts">
/**
 * 应用外壳：左侧墨青侧栏 + 右侧内容区。
 *
 * 为什么抽成共享组件：
 *   原来四个页面各自复制了一份 `.topbar` 的模板和 40 行 CSS，
 *   改一处要改四处，而且四份已经出现细微不一致。
 *   现在导航只有这一份，页面只管自己的内容。
 *
 * 侧栏：
 *   - 墨青色（`--ink-900`），和暖白纸面形成明确分层
 *   - 可折叠成 74px 图标栏，状态记在 localStorage
 *   - 窄屏（≤900px）自动变成顶部横条，不占满屏宽
 */
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { cachedUser, logout } from '@/api/auth'

type NavKey = 'kb' | 'chat' | 'review' | 'mistake'

const props = defineProps<{
  /** 当前页面对应的导航项 */
  active: NavKey
  /** 内容区是否撑满视口高度（问答页要内部滚动） */
  fill?: boolean
}>()

const router = useRouter()
const me = cachedUser()

const collapsed = ref(localStorage.getItem('zhidu_sidebar_collapsed') === '1')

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

function onLogout(): void {
  logout()
  router.push('/login')
}

const NAV: { key: NavKey; to: string; label: string; hint: string }[] = [
  { key: 'kb', to: '/kb', label: '资料库', hint: '课件、教材与文件夹' },
  { key: 'chat', to: '/chat', label: '问答', hint: '带原文页码的问答' },
  { key: 'review', to: '/review', label: '复习', hint: '考点与逐日计划' },
  { key: 'mistake', to: '/mistake', label: '错题本', hint: '待攻克知识点' },
]
</script>

<template>
  <div class="shell" :class="{ collapsed, fill: props.fill }">
    <aside class="sidebar">
      <div class="brand">
        <span class="seal" aria-hidden="true">渡</span>
        <div class="brand-text">
          <span class="brand-name">知渡</span>
          <span class="brand-sub">教学支持系统</span>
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
        <div class="user" :title="`${displayName} · ${roleLabel}`">
          <span class="avatar" aria-hidden="true">{{ initial }}</span>
          <div class="user-text">
            <span class="user-name">{{ displayName }}</span>
            <span class="user-role">{{ roleLabel }}</span>
          </div>
        </div>
        <button type="button" class="logout-btn" aria-label="退出登录" title="退出登录" @click="onLogout">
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
  </div>
</template>

<style scoped>
.shell {
  display: flex;
  min-height: 100vh;
  background: var(--paper);
}

/* ============ 侧栏 ============ */
.sidebar {
  position: sticky;
  top: 0;
  align-self: flex-start;
  height: 100vh;
  width: 244px;
  flex: 0 0 244px;
  display: flex;
  flex-direction: column;
  padding: 18px 14px 14px;
  background: var(--ink-900);
  color: #dbe9e6;
  transition: width 0.18s ease, flex-basis 0.18s ease;
  z-index: 30;
}

/* 侧栏边缘一道很轻的高光，让墨青面不是一块死黑 */
.sidebar::after {
  content: '';
  position: absolute;
  inset: 0 0 0 auto;
  width: 1px;
  background: linear-gradient(
    to bottom,
    transparent,
    color-mix(in srgb, var(--accent-400) 26%, transparent) 30%,
    color-mix(in srgb, var(--accent-400) 12%, transparent) 70%,
    transparent
  );
  pointer-events: none;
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
  border-radius: 11px;
  background: var(--accent-400);
  color: var(--ink-950);
  font-family: var(--font-serif);
  font-size: 21px;
  font-weight: 700;
  line-height: 1;
  box-shadow: inset 0 0 0 1px rgba(255, 255, 255, 0.35), 0 2px 10px rgba(0, 0, 0, 0.28);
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
  color: #f3fbf9;
  line-height: 1.2;
}

.brand-sub {
  font-size: 10.5px;
  letter-spacing: 0.16em;
  color: #7f9c96;
  white-space: nowrap;
}

.collapse-btn {
  margin-left: auto;
  flex: 0 0 28px;
  width: 28px;
  height: 28px;
  display: grid;
  place-items: center;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: #8ea9a4;
  cursor: pointer;
  transition: background 0.14s, color 0.14s;
}

.collapse-btn:hover {
  background: rgba(255, 255, 255, 0.08);
  color: #f2fbf9;
}

.collapse-btn svg {
  transition: transform 0.18s ease;
}

.collapse-btn svg.flip {
  transform: rotate(180deg);
}

.nav-label {
  margin: 4px 11px 8px;
  font-size: 10.5px;
  letter-spacing: 0.16em;
  color: #6d8a84;
}

.nav {
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.nav-item {
  display: flex;
  align-items: center;
  gap: 11px;
  padding: 10px 11px;
  border-radius: 9px;
  color: #a9c0bb;
  font-size: 14px;
  font-weight: 500;
  text-decoration: none;
  transition: background 0.14s, color 0.14s;
}

.nav-item svg {
  flex: 0 0 20px;
  opacity: 0.9;
}

.nav-item:hover {
  background: rgba(255, 255, 255, 0.06);
  color: #ecf6f4;
}

.nav-item.active {
  background: color-mix(in srgb, var(--accent-400) 17%, transparent);
  color: #f4fcfa;
}

.nav-item.active svg {
  color: var(--accent-400);
  opacity: 1;
}

.side-foot {
  margin-top: auto;
  display: flex;
  align-items: center;
  gap: 6px;
  padding-top: 12px;
  border-top: 1px solid rgba(255, 255, 255, 0.09);
}

.user {
  display: flex;
  align-items: center;
  gap: 10px;
  flex: 1;
  min-width: 0;
  padding: 6px;
  border-radius: 10px;
}

.avatar {
  width: 34px;
  height: 34px;
  flex: 0 0 34px;
  display: grid;
  place-items: center;
  border-radius: 50%;
  background: color-mix(in srgb, var(--accent-400) 26%, var(--ink-800));
  border: 1px solid rgba(255, 255, 255, 0.18);
  color: #ecfaf7;
  font-size: 14px;
  font-weight: 700;
}

.user-text {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.user-name {
  font-size: 13px;
  font-weight: 600;
  color: #eef7f5;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.user-role {
  font-size: 11px;
  color: #8ea9a4;
}

.logout-btn {
  flex: 0 0 32px;
  width: 32px;
  height: 32px;
  display: grid;
  place-items: center;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: #9db6b1;
  cursor: pointer;
  transition: background 0.14s, color 0.14s;
}

.logout-btn:hover {
  background: rgba(255, 255, 255, 0.08);
  color: #fff;
}

/* ============ 内容区 ============ */
.content {
  flex: 1;
  min-width: 0;
  min-height: 100vh;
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
  flex-basis: 74px;
  padding: 16px 10px 12px;
  align-items: center;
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

/* ============ 窄屏：侧栏变顶部横条 ============ */
@media (max-width: 900px) {
  .shell {
    flex-direction: column;
  }

  .sidebar,
  .collapsed .sidebar {
    position: sticky;
    top: 0;
    align-self: auto;
    height: auto;
    width: 100%;
    flex: none;
    flex-direction: row;
    align-items: center;
    gap: 8px;
    padding: 8px 12px;
    transition: none;
  }

  .sidebar::after {
    inset: auto 0 0 0;
    width: auto;
    height: 1px;
    background: rgba(255, 255, 255, 0.1);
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
    border-radius: 9px;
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
    gap: 2px;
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
    padding: 8px 10px;
    gap: 6px;
    white-space: nowrap;
    font-size: 13.5px;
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

  .content {
    min-height: 0;
  }

  .shell.fill {
    height: 100dvh;
    overflow: hidden;
  }

  .shell.fill .content {
    height: auto;
    flex: 1;
    min-height: 0;
  }
}
</style>
