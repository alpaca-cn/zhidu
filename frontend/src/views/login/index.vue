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
import { fetchCaptcha, login, register } from '@/api/auth'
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

// ---------------- 图形验证码 ----------------
const captchaId = ref('')
const captchaImage = ref('')
const captchaCode = ref('')
const captchaLoading = ref(false)
const captchaError = ref('')

/**
 * 领取/刷新验证码。
 *
 * 切 Tab、点图片、提交失败都会调它。失败时给一行小字提示并提供"重试"，
 * 不把整个表单锁死——至少用户能看到是验证码服务的问题，不是自己输错了。
 */
async function loadCaptcha(): Promise<void> {
  if (captchaLoading.value) return
  captchaLoading.value = true
  captchaError.value = ''
  captchaCode.value = ''
  try {
    const c = await fetchCaptcha()
    captchaId.value = c.captchaId
    captchaImage.value = c.image
  } catch (e) {
    captchaId.value = ''
    captchaImage.value = ''
    captchaError.value = errorText(e)
  } finally {
    captchaLoading.value = false
  }
}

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
  if (!captchaId.value) void loadCaptcha()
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
  if (!captchaId.value) return '验证码未加载，请点击图片重试'
  if (!captchaCode.value.trim()) return '请填写图形验证码'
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
      await login(username.value.trim(), password.value, captchaId.value, captchaCode.value.trim())
    } else {
      await login(username.value.trim(), password.value, captchaId.value, captchaCode.value.trim())
    }
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/kb'
    await router.replace(redirect)
  } catch (e) {
    errorMsg.value = errorText(e)
    // 无论失败原因是什么，这张验证码都已作废（服务端一次性消费）——
    // 不刷新的话用户第二次提交必然报"验证码已失效"，看起来像永远登不上
    void loadCaptcha()
  } finally {
    submitting.value = false
  }
}

onMounted(() => {
  // 已登录的人不该停在登录页
  if (localStorage.getItem('zhidu_token')) {
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/kb'
    router.replace(redirect)
    return
  }
  void loadCaptcha()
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
    <!-- 左：品牌面（墨青） -->
    <section class="pitch" aria-hidden="true">
      <div class="pitch-top">
        <span class="seal">渡</span>
        <div class="pitch-brand">
          <span class="pitch-name">知渡</span>
          <span class="pitch-sub">教学支持系统</span>
        </div>
      </div>

      <div class="pitch-mid">
        <p class="pitch-kicker">浙理 AI 校园黑客大赛 · 赛题一</p>
        <h2 class="pitch-title">
          把课件变成<br />会答、会讲出处、<br />会排复习的助教。
        </h2>
        <ul class="pitch-list">
          <li>
            <span class="num">01</span>
            <span><strong>先检索，再回答</strong>每句结论都能点回原文页码。</span>
          </li>
          <li>
            <span class="num">02</span>
            <span><strong>从你的课件里抽考点</strong>按天排成复习计划，答错的次日再练。</span>
          </li>
          <li>
            <span class="num">03</span>
            <span><strong>找不到就直说</strong>资料里没有的内容，不会拿别处硬凑。</span>
          </li>
        </ul>
      </div>

      <p class="pitch-foot">搜索是本地 BM25，措辞交给模型 · 引用可溯源</p>
    </section>

    <!-- 右：表单 -->
    <section class="auth-panel">
      <div class="auth-card">
          <header class="brand">
            <p class="brand-eyebrow">{{ tab === 'login' ? '欢迎回来' : '第一次来？' }}</p>
            <h1>{{ tab === 'login' ? '登录知渡' : '注册账号' }}</h1>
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

        <div class="field">
          <label class="label" for="captchaCode">图形验证码</label>
          <div class="captcha-row">
            <input
              id="captchaCode"
              v-model="captchaCode"
              type="text"
              name="captchaCode"
              inputmode="numeric"
              autocomplete="off"
              maxlength="4"
              placeholder="输入右侧 4 位数字"
              :disabled="submitting"
            />
            <button
              type="button"
              class="captcha-btn"
              :class="{ loading: captchaLoading }"
              :aria-label="captchaLoading ? '正在加载验证码' : '点击刷新验证码'"
              title="点击刷新验证码"
              :disabled="submitting || captchaLoading"
              @click="loadCaptcha"
            >
              <img v-if="captchaImage" :src="captchaImage" alt="图形验证码，点击刷新" />
              <span v-else class="captcha-placeholder">
                {{ captchaLoading ? '加载中…' : '点击加载' }}
              </span>
            </button>
          </div>
          <p v-if="captchaError" class="captcha-hint error">
            {{ captchaError }}
            <button type="button" class="link-btn" @click="loadCaptcha">重试</button>
          </p>
          <p v-else class="captcha-hint">看不清？点图片换一张</p>
        </div>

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
    </section>
  </main>
</template>

<style scoped>
.auth-page {
  min-height: 100vh;
  display: grid;
  grid-template-columns: minmax(0, 1.02fr) minmax(0, 1fr);
  gap: 18px;
  padding: 20px;
  align-items: stretch;
}

/* ============ 左侧品牌面：白底玻璃卡 ============ */
.pitch {
  position: relative;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  gap: 32px;
  padding: 40px 46px;
  border-radius: 28px;
  border: 1px solid var(--glass-edge);
  background:
    linear-gradient(140deg, rgba(255, 255, 255, 0.94) 0%, rgba(236, 250, 247, 0.9) 46%, rgba(238, 246, 254, 0.92) 100%);
  box-shadow: var(--glass-shadow), inset 0 1px 0 rgba(255, 255, 255, 0.95);
  color: var(--text);
  overflow: hidden;
}

/* 右上角一团很淡的青光 + 左下一点蓝，给白面一点色温 */
.pitch::before {
  content: '';
  position: absolute;
  top: -22%;
  right: -12%;
  width: 520px;
  height: 520px;
  background: radial-gradient(
    circle at center,
    rgba(60, 196, 177, 0.28) 0%,
    rgba(60, 196, 177, 0) 64%
  );
  pointer-events: none;
}

/* 底部一条细密横线纹理，像纸边 */
.pitch::after {
  content: '';
  position: absolute;
  inset: auto 0 0 0;
  height: 160px;
  background: repeating-linear-gradient(
    to right,
    rgba(15, 122, 107, 0.07) 0 1px,
    transparent 1px 15px
  );
  pointer-events: none;
}

.pitch > * {
  position: relative;
  z-index: 1;
}

.pitch-top {
  display: flex;
  align-items: center;
  gap: 12px;
}

.seal {
  width: 42px;
  height: 42px;
  flex: 0 0 42px;
  display: grid;
  place-items: center;
  border-radius: 13px;
  background: linear-gradient(140deg, #2fb3a3, #0f7a6b 72%);
  color: #fff;
  font-family: var(--font-serif);
  font-size: 23px;
  font-weight: 700;
  line-height: 1;
  box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.45), 0 7px 18px rgba(15, 122, 107, 0.26);
}

.pitch-brand {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.pitch-name {
  font-family: var(--font-serif);
  font-size: 21px;
  font-weight: 700;
  letter-spacing: 0.1em;
  color: var(--text);
  line-height: 1.2;
}

.pitch-sub {
  font-size: 11px;
  letter-spacing: 0.18em;
  color: var(--text-3);
}

.pitch-mid {
  max-width: 460px;
}

.pitch-kicker {
  margin: 0 0 16px;
  font-size: 11.5px;
  letter-spacing: 0.2em;
  color: var(--accent-700);
  font-weight: 600;
}

.pitch-title {
  margin: 0 0 30px;
  font-family: var(--font-serif);
  font-size: clamp(30px, 3.4vw, 42px);
  font-weight: 700;
  line-height: 1.32;
  letter-spacing: 0.01em;
  color: var(--ink-950);
}

.pitch-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.pitch-list li {
  display: flex;
  gap: 14px;
  align-items: flex-start;
  font-size: 13.5px;
  line-height: 1.65;
  color: var(--text-2);
}

.pitch-list .num {
  flex: 0 0 auto;
  font-family: var(--font-mono);
  font-size: 11px;
  letter-spacing: 0.06em;
  color: var(--accent-600);
  padding-top: 3px;
}

.pitch-list strong {
  display: block;
  color: var(--text);
  font-weight: 650;
  font-size: 14px;
  margin-bottom: 1px;
}

.pitch-foot {
  margin: 0;
  font-size: 11.5px;
  letter-spacing: 0.04em;
  color: var(--text-3);
}

/* ============ 右侧表单 ============ */
.auth-panel {
  display: grid;
  place-items: center;
  padding: 32px;
  border-radius: 28px;
  border: 1px solid var(--line);
  background: rgba(255, 255, 255, 0.86);
  -webkit-backdrop-filter: blur(12px) saturate(1.3);
  backdrop-filter: blur(12px) saturate(1.3);
  box-shadow: var(--glass-shadow-sm), inset 0 1px 0 rgba(255, 255, 255, 0.95);
}

.auth-card {
  width: 100%;
  max-width: 396px;
}

.brand {
  margin-bottom: 24px;
}

.brand-eyebrow {
  margin: 0 0 8px;
  font-size: 11.5px;
  letter-spacing: 0.16em;
  color: var(--accent-700);
  font-weight: 600;
}

.brand h1 {
  font-size: 27px;
  letter-spacing: -0.02em;
  margin: 0 0 10px;
  color: var(--text);
}

.tagline {
  margin: 0;
  font-size: 13px;
  line-height: 1.7;
  color: var(--text-2);
}

.tabs {
  display: flex;
  gap: 4px;
  padding: 4px;
  border: 1px solid var(--line);
  border-radius: 12px;
  background: var(--surface-2);
  margin-bottom: 20px;
}

.tabs button {
  flex: 1;
  padding: 9px 0;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--text-2);
  font-size: 14px;
  font-weight: 550;
  font-family: inherit;
  cursor: pointer;
  transition: background 0.14s, color 0.14s, box-shadow 0.14s;
}

.tabs button.active {
  background: var(--surface);
  color: var(--accent-700);
  box-shadow: var(--shadow-1), inset 0 1px 0 rgba(255, 255, 255, 0.9);
}

.form {
  display: flex;
  flex-direction: column;
  gap: 15px;
}

.field {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.label {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-2);
  letter-spacing: 0.01em;
}

input[type='text'],
input[type='password'] {
  width: 100%;
  padding: 11px 13px;
  border: 1px solid var(--line-strong);
  border-radius: 9px;
  background: var(--surface);
  color: var(--text);
  font-size: 14px;
  font-family: inherit;
  transition: border-color 0.15s, box-shadow 0.15s;
}

input:focus {
  outline: none;
  border-color: var(--accent-500);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--accent-500) 15%, transparent);
}

input::placeholder {
  color: var(--text-3);
}

/* ---------- 图形验证码 ---------- */
.captcha-row {
  display: flex;
  gap: 10px;
  align-items: stretch;
}

.captcha-row input {
  flex: 1;
  min-width: 0;
  letter-spacing: 0.18em;
  font-variant-numeric: tabular-nums;
}

.captcha-btn {
  flex: 0 0 132px;
  height: 44px;
  padding: 0;
  border: 1px solid var(--line-strong);
  border-radius: 9px;
  background: #fff;
  overflow: hidden;
  display: grid;
  place-items: center;
  cursor: pointer;
  transition: border-color 0.14s, box-shadow 0.14s, transform 0.14s;
}

.captcha-btn:hover:not(:disabled) {
  border-color: var(--accent-500);
  box-shadow: 0 4px 12px rgba(15, 122, 107, 0.14);
}

.captcha-btn:active:not(:disabled) {
  transform: scale(0.98);
}

.captcha-btn:disabled {
  cursor: default;
  opacity: 0.75;
}

.captcha-btn img {
  display: block;
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.captcha-placeholder {
  font-size: 12px;
  color: var(--text-3);
}

.captcha-hint {
  margin: 0;
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--text-3);
}

.captcha-hint.error {
  color: var(--danger);
}

.link-btn {
  margin-left: 4px;
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--accent-700);
  font-size: inherit;
  font-family: inherit;
  text-decoration: underline;
  text-underline-offset: 2px;
  cursor: pointer;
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
  border: 1px solid var(--line);
  border-radius: 10px;
  background: var(--surface);
  cursor: pointer;
  transition: border-color 0.15s, background 0.15s, box-shadow 0.15s;
}

.role:has(input:checked) {
  border-color: color-mix(in srgb, var(--accent-500) 55%, transparent);
  background: var(--accent-50);
  box-shadow: 0 2px 8px rgba(15, 122, 107, 0.08);
}

.role input {
  margin: 2px 0 0;
  accent-color: var(--accent-600);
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
  color: var(--text-2);
}

.msg {
  margin: 0;
  padding: 10px 12px;
  border-radius: 9px;
  font-size: 13px;
  line-height: 1.5;
}

.msg.error {
  color: var(--danger);
  background: var(--danger-bg);
  border: 1px solid color-mix(in srgb, var(--danger) 22%, transparent);
}

.msg.ok {
  color: var(--ok);
  background: var(--ok-bg);
  border: 1px solid color-mix(in srgb, var(--ok) 22%, transparent);
}

.submit {
  margin-top: 4px;
  padding: 12px 0;
  border: 0;
  border-radius: 10px;
  background: linear-gradient(135deg, #128475, #16968a 60%, #22a898);
  color: #fff;
  font-size: 14.5px;
  font-weight: 600;
  font-family: inherit;
  cursor: pointer;
  box-shadow: 0 8px 20px rgba(15, 122, 107, 0.24), inset 0 1px 0 rgba(255, 255, 255, 0.26);
  transition: box-shadow 0.15s, transform 0.15s, filter 0.15s;
}

.submit:hover:not(:disabled) {
  transform: translateY(-1px);
  box-shadow: 0 12px 26px rgba(15, 122, 107, 0.3), inset 0 1px 0 rgba(255, 255, 255, 0.26);
}

.submit:disabled {
  opacity: 0.55;
  cursor: default;
  transform: none;
}

.demo-hint {
  margin-top: 24px;
  padding-top: 16px;
  border-top: 1px solid var(--line);
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--text-2);
}

.demo-hint p {
  margin: 0 0 8px;
}

.demo-hint code {
  font-family: var(--font-mono);
  font-size: 12px;
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--surface-2);
  color: var(--text);
}

.fill {
  margin: 0 6px 6px 0;
  padding: 6px 10px;
  border: 1px solid var(--line-strong);
  border-radius: 7px;
  background: var(--surface);
  color: var(--text);
  font-size: 12px;
  font-family: inherit;
  cursor: pointer;
  transition: border-color 0.12s, background 0.12s, box-shadow 0.12s;
}

.fill:hover {
  border-color: var(--accent-500);
  background: var(--accent-50);
  box-shadow: 0 2px 8px rgba(15, 122, 107, 0.08);
}

/* 窄屏：品牌面收成一条，表单占满 */
@media (max-width: 860px) {
  .auth-page {
    grid-template-columns: 1fr;
    gap: 12px;
    padding: 12px;
  }

  .pitch {
    padding: 22px 22px 20px;
    gap: 16px;
    border-radius: 22px;
  }

  .pitch-mid {
    max-width: none;
  }

  .pitch-kicker {
    margin-bottom: 10px;
  }

  .pitch-title {
    margin: 0 0 16px;
    font-size: 24px;
    line-height: 1.3;
  }

  .pitch-list {
    display: none;
  }

  .pitch-foot {
    display: none;
  }

  .auth-panel {
    place-items: start center;
    padding: 24px 18px 32px;
    border-radius: 22px;
  }
}

@media (max-width: 420px) {
  .role-options {
    grid-template-columns: 1fr;
  }
}
</style>
