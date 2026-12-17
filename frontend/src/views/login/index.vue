<script setup lang="ts">
/**
 * 登录 / 注册（同页两 Tab）。归属：M1 保底实现。
 *
 * 为什么要有一个页面同时做两件事：
 *   演示时只有一个浏览器窗口，来回跳「登录页 → 注册页」会打断节奏。
 *   两个 Tab 切换，注册完直接登录进首页。
 *
 * 三个刻意的决定：
 *   1. 角色只在注册时选。登录后身份以服务端返回的 role 为准，
 *      前端改 localStorage 改不出教师界面——否则这是最廉价的越权演示。
 *   2. 密码不一致、用户名太短这类校验在前端先拦一次，
 *      但最终以服务端 400 的文案为准（错误提示直接展示后端说的话）。
 *   3. 登录成功后回跳 redirect 参数指定的页面，没有就进 /kb。
 */
import { onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { login, register } from '@/api/auth'
import { errorText } from '@/api/http'

const route = useRoute()
const router = useRouter()

type Tab = 'login' | 'register'
const tab = ref<Tab>('login')

const username = ref('')
const password = ref('')
const realName = ref('')
const confirmPassword = ref('')
const role = ref<'STUDENT' | 'TEACHER'>('STUDENT')

const submitting = ref(false)
const errorMsg = ref('')
const okMsg = ref('')

const ROLE_LABEL: Record<string, string> = {
  STUDENT: '学生',
  TEACHER: '教师',
}

function switchTab(next: Tab): void {
  tab.value = next
  errorMsg.value = ''
  okMsg.value = ''
}

/** 前端只做最粗的校验，其余交给服务端（服务端文案更准确）。 */
function localError(): string {
  const u = username.value.trim()
  const p = password.value
  if (!u) return '请填写用户名'
  if (u.length < 3) return '用户名至少 3 个字符'
  if (!p) return '请填写密码'
  if (p.length < 6) return '密码至少 6 位'
  if (tab.value === 'register') {
    if (!realName.value.trim()) return '请填写真实姓名'
    if (p !== confirmPassword.value) return '两次输入的密码不一致'
  }
  return ''
}

async function submit(): Promise<void> {
  errorMsg.value = ''
  okMsg.value = ''
  const bad = localError()
  if (bad) {
    errorMsg.value = bad
    return
  }

  submitting.value = true
  try {
    if (tab.value === 'register') {
      await register({
        username: username.value.trim(),
        password: password.value,
        realName: realName.value.trim(),
        role: role.value,
      })
      // 注册成功直接登录，少一次操作
      await login(username.value.trim(), password.value)
    } else {
      await login(username.value.trim(), password.value)
    }
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/kb'
    await router.replace(redirect)
  } catch (e) {
    errorMsg.value = errorText(e)
  } finally {
    submitting.value = false
  }
}

onMounted(() => {
  // 已登录的人不该停在登录页
  if (localStorage.getItem('zhidu_token')) {
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/kb'
    router.replace(redirect)
  }
})

/** 演示账号一键填充：只在登录 Tab 用。 */
function fill(name: string): void {
  tab.value = 'login'
  username.value = name
  password.value = '123456'
  errorMsg.value = ''
}
</script>

<template>
  <main class="auth-page">
    <div class="auth-card">
      <header class="brand">
        <h1>知渡</h1>
        <p class="tagline">只认你老师资料、说清每句答案出处、按剩余天数帮你排复习计划的 AI 助教。</p>
      </header>

      <div class="tabs" role="tablist" aria-label="登录或注册">
        <button
          type="button"
          role="tab"
          :aria-selected="tab === 'login'"
          :class="{ active: tab === 'login' }"
          @click="switchTab('login')"
        >
          登录
        </button>
        <button
          type="button"
          role="tab"
          :aria-selected="tab === 'register'"
          :class="{ active: tab === 'register' }"
          @click="switchTab('register')"
        >
          注册
        </button>
      </div>

      <form class="form" @submit.prevent="submit">
        <label class="field">
          <span class="label">用户名</span>
          <input
            v-model="username"
            type="text"
            name="username"
            autocomplete="username"
            placeholder="例如 teacher01"
            :disabled="submitting"
          />
        </label>

        <label v-if="tab === 'register'" class="field">
          <span class="label">真实姓名</span>
          <input
            v-model="realName"
            type="text"
            name="realName"
            autocomplete="name"
            placeholder="用于教师端显示"
            :disabled="submitting"
          />
        </label>

        <label class="field">
          <span class="label">密码</span>
          <input
            v-model="password"
            type="password"
            name="password"
            :autocomplete="tab === 'login' ? 'current-password' : 'new-password'"
            placeholder="至少 6 位"
            :disabled="submitting"
          />
        </label>

        <label v-if="tab === 'register'" class="field">
          <span class="label">确认密码</span>
          <input
            v-model="confirmPassword"
            type="password"
            name="confirmPassword"
            autocomplete="new-password"
            placeholder="再输一次"
            :disabled="submitting"
          />
        </label>

        <fieldset v-if="tab === 'register'" class="roles">
          <legend class="label">身份</legend>
          <div class="role-options">
            <label class="role">
              <input v-model="role" type="radio" name="role" value="STUDENT" :disabled="submitting" />
              <span>
                <strong>学生</strong>
                <small>看资料、问问题、做复习计划</small>
              </span>
            </label>
            <label class="role">
              <input v-model="role" type="radio" name="role" value="TEACHER" :disabled="submitting" />
              <span>
                <strong>教师</strong>
                <small>上传资料、建设课程、看班级学情</small>
              </span>
            </label>
          </div>
        </fieldset>

        <p v-if="errorMsg" class="msg error" role="alert">{{ errorMsg }}</p>
        <p v-if="okMsg" class="msg ok">{{ okMsg }}</p>

        <button class="submit" type="submit" :disabled="submitting">
          {{ submitting ? '处理中…' : tab === 'login' ? '登录' : '注册并登录' }}
        </button>
      </form>

      <footer class="demo-hint">
        <p>演示账号（密码都是 <code>123456</code>）：</p>
        <p>
          <button type="button" class="fill" @click="fill('teacher01')">teacher01 · 张老师</button>
          <button type="button" class="fill" @click="fill('student01')">student01 · 同学A</button>
        </p>
      </footer>
    </div>
  </main>
</template>

<style scoped>
.auth-page {
  min-height: 100vh;
  display: grid;
  place-items: center;
  padding: 32px 20px;
  background: var(--bg);
}

.auth-card {
  width: 100%;
  max-width: 400px;
}

.brand {
  margin-bottom: 28px;
}

.brand h1 {
  font-size: 30px;
  letter-spacing: -0.02em;
  margin: 0 0 8px;
}

.tagline {
  margin: 0;
  font-size: 13px;
  line-height: 1.7;
  color: var(--muted);
}

.tabs {
  display: flex;
  gap: 4px;
  padding: 4px;
  border: 1px solid var(--border);
  border-radius: 10px;
  margin-bottom: 22px;
}

.tabs button {
  flex: 1;
  padding: 9px 0;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--muted);
  font-size: 14px;
  font-weight: 550;
  cursor: pointer;
}

.tabs button.active {
  background: var(--fg);
  color: var(--bg);
}

.form {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.field {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.label {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--muted);
  letter-spacing: 0.01em;
}

input[type='text'],
input[type='password'] {
  width: 100%;
  padding: 10px 12px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg);
  color: var(--fg);
  font-size: 14px;
  font-family: inherit;
  transition: border-color 0.15s;
}

input:focus {
  outline: none;
  border-color: var(--fg);
}

input::placeholder {
  color: var(--muted);
  opacity: 0.7;
}

.roles {
  border: 0;
  padding: 0;
  margin: 0;
}

.roles legend {
  padding: 0;
  margin-bottom: 6px;
}

.role-options {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
}

.role {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 11px 12px;
  border: 1px solid var(--border);
  border-radius: 8px;
  cursor: pointer;
  transition: border-color 0.15s;
}

.role:has(input:checked) {
  border-color: var(--fg);
}

.role input {
  margin: 2px 0 0;
  accent-color: var(--fg);
}

.role span {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.role strong {
  font-size: 13.5px;
  font-weight: 600;
}

.role small {
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--muted);
}

.msg {
  margin: 0;
  padding: 10px 12px;
  border-radius: 8px;
  font-size: 13px;
  line-height: 1.5;
}

.msg.error {
  color: #a12b2b;
  background: #fdf2f2;
}

@media (prefers-color-scheme: dark) {
  .msg.error {
    color: #ffb4b4;
    background: rgba(255, 100, 100, 0.12);
  }
}

.msg.ok {
  color: #1c7a45;
  background: #eefaf2;
}

.submit {
  margin-top: 4px;
  padding: 11px 0;
  border: 0;
  border-radius: 8px;
  background: var(--fg);
  color: var(--bg);
  font-size: 14.5px;
  font-weight: 600;
  cursor: pointer;
  transition: opacity 0.15s;
}

.submit:hover:not(:disabled) {
  opacity: 0.86;
}

.submit:disabled {
  opacity: 0.5;
  cursor: default;
}

.demo-hint {
  margin-top: 28px;
  padding-top: 18px;
  border-top: 1px solid var(--border);
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--muted);
}

.demo-hint p {
  margin: 0 0 8px;
}

.demo-hint code {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12px;
  padding: 1px 5px;
  border-radius: 4px;
  background: color-mix(in srgb, var(--fg) 7%, transparent);
  color: var(--fg);
}

.fill {
  margin: 0 6px 6px 0;
  padding: 5px 10px;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: transparent;
  color: var(--fg);
  font-size: 12px;
  cursor: pointer;
}

.fill:hover {
  border-color: var(--fg);
}

@media (max-width: 420px) {
  .role-options {
    grid-template-columns: 1fr;
  }
}
</style>
