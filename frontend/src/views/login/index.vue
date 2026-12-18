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
 *
 * 视觉：参考「派聪明」的登录页——浅灰页面、居中白色大卡片、
 * 左淡紫品牌面（大标题 + 文档卡插图 + 答案卡）、右白表单、靛蓝主按钮。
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
const remember = ref(true)

// ---------------- 图形验证码 ----------------
const captchaId = ref('')
const captchaImage = ref('')
const captchaCode = ref('')
const captchaLoading = ref(false)
const captchaError = ref('')

/**
 * 领取/刷新验证码。
 *
 * 切 Tab、点图片、提交失败都会调它。失败时给一行小字提示并提供“重试”，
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

const REMEMBER_KEY = 'zhidu_remember_username'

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
    // 记住用户名：下次打开自动填上
    if (remember.value) {
      localStorage.setItem(REMEMBER_KEY, username.value.trim())
    } else {
      localStorage.removeItem(REMEMBER_KEY)
    }
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/kb'
    await router.replace(redirect)
  } catch (e) {
    errorMsg.value = errorText(e)
    // 无论失败原因是什么，这张验证码都已作废（服务端一次性消费）——
    // 不刷新的话用户第二次提交必然报“验证码已失效”，看起来像永远登不上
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
  // 首页「注册账号」直接落到注册 Tab
  if (route.query.tab === 'register') {
    tab.value = 'register'
  }
  // 上次记住的用户名
  const saved = localStorage.getItem(REMEMBER_KEY)
  if (saved) {
    username.value = saved
    remember.value = true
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
    <div class="auth-shell">
      <!-- 顶部品牌条 -->
      <header class="topbar">
        <router-link to="/" class="brand">
          <span class="brand-seal" aria-hidden="true">渡</span>
          <span class="brand-name">知渡</span>
          <span class="brand-divider" aria-hidden="true"></span>
          <span class="brand-sub">教学支持系统</span>
        </router-link>
        <router-link to="/" class="top-link">返回首页</router-link>
      </header>

      <!-- 主卡片：左品牌面 + 右表单 -->
      <section class="auth-card">
        <!-- 左：淡紫品牌面 -->
        <section class="pitch">
          <p class="pitch-kicker"><span class="kicker-dot" aria-hidden="true"></span>与你的课件，重新连接</p>
          <h1 class="pitch-title">你的课件，<br />随问随答。</h1>
          <p class="pitch-lead">
            从散落的 PPT、PDF 与习题，到有据可查的答案。<br />
            让知渡帮你读懂、找到、用好每一份课件。
          </p>

          <!-- 插图：三张文档卡 + 答案卡 -->
          <div class="illus" aria-hidden="true">
            <div class="doc-row">
              <div class="doc-chip c-pptx">
                <span class="doc-badge">PPTX</span>
                <span class="doc-label">课件讲义</span>
              </div>
              <div class="doc-chip c-pdf">
                <span class="doc-badge">PDF</span>
                <span class="doc-label">教材</span>
              </div>
              <div class="doc-chip c-docx">
                <span class="doc-badge">DOCX</span>
                <span class="doc-label">习题</span>
              </div>
            </div>

            <svg class="wires" viewBox="0 0 300 40" preserveAspectRatio="none" aria-hidden="true">
              <path d="M52 0 V16 Q52 24 60 24 H138 Q146 24 146 32 V40" />
              <path d="M150 0 V40" />
              <path d="M248 0 V16 Q248 24 240 24 H162 Q154 24 154 32 V40" />
            </svg>

            <div class="answer-card">
              <p class="answer-title">
                <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
                  <path d="M9.5 7.5H6.2A1.7 1.7 0 0 0 4.5 9.2v4.1A1.7 1.7 0 0 0 6.2 15h2.6V7.5Z" />
                  <path d="M18 7.5h-3.3a1.7 1.7 0 0 0-1.7 1.7v4.1a1.7 1.7 0 0 0 1.7 1.7h2.6V7.5Z" />
                </svg>
                每个答案，都有出处
              </p>
              <div class="answer-cite">
                <span class="cite-index">1</span>
                <span class="cite-text">来自 第3章 处理机调度与死锁.pptx · 第 93 页</span>
                <span class="cite-check">
                  <svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
                    <path d="m5 12.5 4.5 4.5L19 7.5" />
                  </svg>
                </span>
              </div>
            </div>
          </div>

          <p class="pitch-foot">检索溯源 · 智能问答 · 复习规划</p>
        </section>

        <!-- 右：表单 -->
        <section class="panel" :class="{ register: tab === 'register' }">
          <header class="panel-head">
            <p class="panel-eyebrow">欢迎使用知渡</p>
            <h2 class="panel-title">{{ tab === 'login' ? '登录知渡' : '注册账号' }}</h2>
            <p class="panel-sub">{{ tab === 'login' ? '欢迎回来，继续你的知识探索' : '第一次来？创建你的知渡账号' }}</p>
          </header>

          <form class="form" @submit.prevent="submit">
            <label class="field">
              <span class="sr-only">用户名</span>
              <span class="input-wrap">
                <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <circle cx="12" cy="8.2" r="3.4" />
                  <path d="M5 19.4c.7-3 3.5-4.9 7-4.9s6.3 1.9 7 4.9" />
                </svg>
                <input
                  v-model="username"
                  type="text"
                  name="username"
                  autocomplete="username"
                  placeholder="用户名"
                  :disabled="submitting"
                />
              </span>
            </label>

            <label v-if="tab === 'register'" class="field">
              <span class="sr-only">真实姓名</span>
              <span class="input-wrap">
                <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <rect x="3.5" y="5.5" width="17" height="13" rx="2.4" />
                  <path d="M7.5 10h5M7.5 13.4h3.2" />
                  <circle cx="16.4" cy="11.6" r="1.6" />
                </svg>
                <input
                  v-model="realName"
                  type="text"
                  name="realName"
                  autocomplete="name"
                  placeholder="真实姓名（教师端显示）"
                  :disabled="submitting"
                />
              </span>
            </label>

            <label class="field">
              <span class="sr-only">密码</span>
              <span class="input-wrap">
                <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <rect x="4.5" y="10.5" width="15" height="9.5" rx="2.2" />
                  <path d="M8 10.5V8a4 4 0 0 1 8 0v2.5" />
                </svg>
                <input
                  v-model="password"
                  type="password"
                  name="password"
                  :autocomplete="tab === 'login' ? 'current-password' : 'new-password'"
                  placeholder="密码（至少 6 位）"
                  :disabled="submitting"
                />
              </span>
            </label>

            <label v-if="tab === 'register'" class="field">
              <span class="sr-only">确认密码</span>
              <span class="input-wrap">
                <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <rect x="4.5" y="10.5" width="15" height="9.5" rx="2.2" />
                  <path d="M8 10.5V8a4 4 0 0 1 8 0v2.5" />
                  <path d="m9.4 15.2 1.8 1.8 3.4-3.4" />
                </svg>
                <input
                  v-model="confirmPassword"
                  type="password"
                  name="confirmPassword"
                  autocomplete="new-password"
                  placeholder="确认密码"
                  :disabled="submitting"
                />
              </span>
            </label>

            <fieldset v-if="tab === 'register'" class="roles">
              <legend class="sr-only">身份</legend>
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

            <div class="field captcha-field">
              <span class="sr-only">图形验证码</span>
              <div class="captcha-row">
                <div class="input-wrap">
                  <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                    <path d="M12 3.5 5 6.3v5.4c0 4.2 2.8 7.3 7 8.8 4.2-1.5 7-4.6 7-8.8V6.3L12 3.5Z" />
                    <path d="m9 12 2 2 4-4" />
                  </svg>
                  <input
                    id="captchaCode"
                    v-model="captchaCode"
                    type="text"
                    name="captchaCode"
                    inputmode="numeric"
                    autocomplete="off"
                    maxlength="4"
                    placeholder="图形验证码"
                    :disabled="submitting"
                  />
                </div>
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
              <p v-else class="captcha-hint">看不清？点右侧图片换一张</p>
            </div>

            <label v-if="tab === 'login'" class="remember">
              <input v-model="remember" type="checkbox" :disabled="submitting" />
              <span>记住用户名</span>
            </label>

            <p v-if="errorMsg" class="msg error" role="alert">{{ errorMsg }}</p>
            <p v-if="okMsg" class="msg ok">{{ okMsg }}</p>

            <button class="submit" type="submit" :disabled="submitting">
              {{ submitting ? '处理中…' : tab === 'login' ? '登录账号' : '注册并登录' }}
            </button>

            <button
              type="button"
              class="alt-btn"
              :disabled="submitting"
              @click="switchTab(tab === 'login' ? 'register' : 'login')"
            >
              <svg v-if="tab === 'login'" viewBox="0 0 24 24" width="17" height="17" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                <circle cx="10" cy="8.4" r="3.3" />
                <path d="M4 19.2c.7-2.9 3.1-4.7 6-4.7 1.5 0 2.9.4 4 1.2" />
                <path d="M18.2 13.4v4.8M15.8 15.8h4.8" />
              </svg>
              <svg v-else viewBox="0 0 24 24" width="17" height="17" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                <path d="M14.5 4.6h3a1.9 1.9 0 0 1 1.9 1.9v11a1.9 1.9 0 0 1-1.9 1.9h-3" />
                <path d="m10.2 8-4 4 4 4" />
                <path d="M6.6 12h9.4" />
              </svg>
              {{ tab === 'login' ? '注册新账号' : '已有账号？去登录' }}
            </button>
          </form>

          <p class="legal">登录即代表你已了解 · 知渡只使用你上传的课程资料作答</p>

          <footer v-if="tab === 'login'" class="demo-hint">
            <span class="demo-label">演示账号</span>
            <button type="button" class="fill" @click="fill('teacher01')">teacher01 · 张老师</button>
            <button type="button" class="fill" @click="fill('student01')">student01 · 同学A</button>
          </footer>
        </section>
      </section>

      <footer class="auth-foot">知渡 · 让每一份课件都触手可及</footer>
    </div>
  </main>
</template>

<style scoped>
/* ============================================================
 * 登录页：浅灰页面 + 居中白色大卡片 + 左淡紫品牌面 + 右表单
 * 参考「派聪明」的登录页结构（文档卡插图 → 答案卡 → 出处）
 * ============================================================ */
.auth-page {
  min-height: 100vh;
  display: flex;
  justify-content: center;
  padding: 26px 24px 34px;
  background: #f7f8fb;
  color: #34304e;
}

.auth-shell {
  width: 100%;
  max-width: 960px;
  display: flex;
  flex-direction: column;
}

/* ---------- 顶部品牌条 ---------- */
.topbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 4px 6px 20px;
}

.brand {
  display: flex;
  align-items: center;
  gap: 10px;
  text-decoration: none;
  color: inherit;
}

.brand-seal {
  width: 34px;
  height: 34px;
  border-radius: 10px;
  display: grid;
  place-items: center;
  background: #646cff;
  color: #fff;
  font-family: var(--font-serif);
  font-size: 18px;
  font-weight: 700;
  line-height: 1;
  box-shadow: 0 4px 12px rgba(100, 108, 255, 0.3);
}

.brand-name {
  font-size: 17px;
  font-weight: 700;
  letter-spacing: 0.05em;
  color: #2e2a45;
}

.brand-divider {
  width: 1px;
  height: 14px;
  background: #d5d7e3;
}

.brand-sub {
  font-size: 13px;
  letter-spacing: 0.05em;
  color: #6f6c8c;
}

.top-link {
  padding: 6px 10px;
  border-radius: 8px;
  font-size: 13px;
  color: #6f6c8c;
  text-decoration: none;
  transition: color 0.15s, background 0.15s;
}

.top-link:hover {
  color: #646cff;
  background: #efedf9;
}

/* ---------- 主卡片 ---------- */
.auth-card {
  display: grid;
  grid-template-columns: 1.02fr 1fr;
  min-height: 580px;
  background: #fff;
  border-radius: 24px;
  box-shadow: 0 24px 70px rgba(52, 48, 78, 0.1), 0 2px 6px rgba(52, 48, 78, 0.04);
  overflow: hidden;
}

/* ============ 左：淡紫品牌面 ============ */
.pitch {
  position: relative;
  display: flex;
  flex-direction: column;
  padding: 46px 44px 34px;
  background: #efedf9;
  overflow: hidden;
}

/* 右上角一团柔光：让淡紫面不是一块死板的色块 */
.pitch::before {
  content: '';
  position: absolute;
  top: -140px;
  right: -120px;
  width: 420px;
  height: 420px;
  background: radial-gradient(circle at center, rgba(255, 255, 255, 0.85) 0%, transparent 64%);
  pointer-events: none;
}

.pitch > * {
  position: relative;
  z-index: 1;
}

.pitch-kicker {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 0 0 16px;
  font-size: 13px;
  font-weight: 500;
  letter-spacing: 0.03em;
  color: #646cff;
}

.kicker-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: #646cff;
}

.pitch-title {
  margin: 0 0 18px;
  font-size: clamp(30px, 3.2vw, 38px);
  font-weight: 700;
  line-height: 1.36;
  letter-spacing: -0.01em;
  color: #2e2a45;
}

.pitch-lead {
  margin: 0 0 30px;
  font-size: 13.5px;
  line-height: 1.95;
  color: #5d5a7c;
}

/* ---------- 插图 ---------- */
.illus {
  margin-top: 6px;
  max-width: 330px;
}

.doc-row {
  display: flex;
  gap: 12px;
  padding: 0 4px;
}

.doc-chip {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 7px;
  padding: 12px 6px 10px;
  background: #fff;
  border-radius: 13px;
  box-shadow: 0 8px 22px rgba(52, 48, 78, 0.1);
}

.c-pptx {
  transform: rotate(-3deg) translateY(3px);
}

.c-pdf {
  transform: translateY(-2px);
}

.c-docx {
  transform: rotate(3deg) translateY(3px);
}

.doc-badge {
  display: grid;
  place-items: center;
  width: 38px;
  height: 30px;
  border-radius: 8px;
  color: #fff;
  font-size: 9px;
  font-weight: 700;
  letter-spacing: 0.04em;
}

.c-pptx .doc-badge {
  background: #e8734a;
}

.c-pdf .doc-badge {
  background: #e0565b;
}

.c-docx .doc-badge {
  background: #4f7df3;
}

.doc-label {
  font-size: 11px;
  color: #5d5a7c;
  white-space: nowrap;
}

/* 三张卡汇到答案卡的虚线 */
.wires {
  display: block;
  width: 100%;
  height: 38px;
  margin: 2px 0;
}

.wires path {
  fill: none;
  stroke: #b9b5dc;
  stroke-width: 1.4;
  stroke-dasharray: 3 3;
  stroke-linecap: round;
}

.answer-card {
  padding: 14px 15px 15px;
  background: #fff;
  border: 1px solid rgba(100, 108, 255, 0.08);
  border-radius: 14px;
  box-shadow: 0 10px 26px rgba(52, 48, 78, 0.1);
}

.answer-title {
  display: flex;
  align-items: center;
  gap: 7px;
  margin: 0 0 10px;
  font-size: 14px;
  font-weight: 650;
  color: #2e2a45;
}

.answer-title svg {
  color: #646cff;
  flex-shrink: 0;
}

.answer-cite {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 7px 9px;
  background: #f5f4fb;
  border-radius: 9px;
  font-size: 11px;
  color: #5d5a7c;
}

.cite-index {
  flex: 0 0 auto;
  width: 17px;
  height: 17px;
  border-radius: 5px;
  display: grid;
  place-items: center;
  background: #646cff;
  color: #fff;
  font-size: 10px;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
}

.cite-text {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.cite-check {
  margin-left: auto;
  flex: 0 0 auto;
  display: inline-flex;
  color: #22a06b;
}

.pitch-foot {
  margin: auto 0 0;
  padding-top: 24px;
  font-size: 12px;
  letter-spacing: 0.06em;
  color: #8b88a8;
}

/* ============ 右：表单 ============ */
.panel {
  display: flex;
  flex-direction: column;
  justify-content: center;
  padding: 46px 52px 36px;
  background: #fff;
}

.panel-head {
  margin-bottom: 24px;
}

.panel-eyebrow {
  margin: 0 0 8px;
  font-size: 13px;
  color: #8b88a8;
  letter-spacing: 0.02em;
}

.panel-title {
  margin: 0 0 8px;
  font-size: 28px;
  font-weight: 700;
  letter-spacing: -0.01em;
  color: #2e2a45;
}

.panel-sub {
  margin: 0;
  font-size: 13.5px;
  color: #6f6c8c;
}

.form {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.field {
  display: block;
}

.input-wrap {
  position: relative;
  display: block;
}

.input-wrap > svg {
  position: absolute;
  left: 14px;
  top: 50%;
  transform: translateY(-50%);
  color: #9a97b5;
  pointer-events: none;
  transition: color 0.15s;
}

.input-wrap:focus-within > svg {
  color: #646cff;
}

.input-wrap input {
  width: 100%;
  height: 46px;
  padding: 0 14px 0 42px;
  border: 1px solid #e4e5ee;
  border-radius: 10px;
  background: #fff;
  color: #2e2a45;
  font-size: 14px;
  font-family: inherit;
  transition: border-color 0.15s, box-shadow 0.15s;
}

.input-wrap input:hover {
  border-color: #cfd0e2;
}

.input-wrap input:focus {
  outline: none;
  border-color: #646cff;
  box-shadow: 0 0 0 3px rgba(100, 108, 255, 0.14);
}

.input-wrap input::placeholder {
  color: #a5a2bd;
}

.input-wrap input:disabled {
  background: #f7f8fb;
  cursor: not-allowed;
}

/* ---------- 图形验证码 ---------- */
.captcha-row {
  display: flex;
  align-items: stretch;
  gap: 10px;
}

.captcha-row .input-wrap {
  flex: 1;
  min-width: 0;
}

.captcha-row input {
  letter-spacing: 0.12em;
  font-variant-numeric: tabular-nums;
}

.captcha-btn {
  flex: 0 0 132px;
  height: 46px;
  padding: 0;
  border: 1px solid #e4e5ee;
  border-radius: 10px;
  background: #fff;
  overflow: hidden;
  display: grid;
  place-items: center;
  cursor: pointer;
  transition: border-color 0.15s, box-shadow 0.15s, transform 0.1s;
}

.captcha-btn:hover:not(:disabled) {
  border-color: #646cff;
  box-shadow: 0 4px 12px rgba(100, 108, 255, 0.16);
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
  color: #9a97b5;
}

.captcha-hint {
  margin: 6px 0 0;
  font-size: 11.5px;
  line-height: 1.5;
  color: #9a97b5;
}

.captcha-hint.error {
  color: #b0342a;
}

.link-btn {
  margin-left: 4px;
  padding: 0;
  border: 0;
  background: transparent;
  color: #646cff;
  font-size: inherit;
  font-family: inherit;
  text-decoration: underline;
  text-underline-offset: 2px;
  cursor: pointer;
}

/* ---------- 记住用户名 ---------- */
.remember {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 2px 0 2px;
  font-size: 12.5px;
  color: #6f6c8c;
  cursor: pointer;
  user-select: none;
}

.remember input {
  width: 15px;
  height: 15px;
  margin: 0;
  accent-color: #646cff;
  cursor: pointer;
}

/* ---------- 注册：身份选择 ---------- */
.roles {
  border: 0;
  padding: 0;
  margin: 0;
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
  padding: 10px 12px;
  border: 1px solid #e4e5ee;
  border-radius: 10px;
  background: #fff;
  cursor: pointer;
  transition: border-color 0.15s, background 0.15s, box-shadow 0.15s;
}

.role:has(input:checked) {
  border-color: #646cff;
  background: #f5f4ff;
  box-shadow: 0 0 0 3px rgba(100, 108, 255, 0.1);
}

.role input {
  margin: 2px 0 0;
  accent-color: #646cff;
}

.role span {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.role strong {
  font-size: 13px;
  font-weight: 600;
  color: #2e2a45;
}

.role small {
  font-size: 11px;
  line-height: 1.5;
  color: #8b88a8;
}

/* ---------- 提示 ---------- */
.msg {
  margin: 0;
  padding: 10px 12px;
  border-radius: 9px;
  font-size: 13px;
  line-height: 1.5;
}

.msg.error {
  color: #b0342a;
  background: #fbeae7;
  border: 1px solid rgba(176, 52, 42, 0.18);
}

.msg.ok {
  color: #1b7346;
  background: #e4f4ea;
  border: 1px solid rgba(27, 115, 70, 0.18);
}

/* ---------- 按钮 ---------- */
.submit {
  height: 46px;
  margin-top: 2px;
  border: 0;
  border-radius: 10px;
  background: #646cff;
  color: #fff;
  font-size: 14.5px;
  font-weight: 600;
  font-family: inherit;
  cursor: pointer;
  box-shadow: 0 8px 20px rgba(100, 108, 255, 0.28);
  transition: background 0.15s, box-shadow 0.15s, transform 0.1s;
}

.submit:hover:not(:disabled) {
  background: #5560f5;
  box-shadow: 0 10px 24px rgba(100, 108, 255, 0.34);
}

.submit:active:not(:disabled) {
  transform: translateY(1px);
}

.submit:disabled {
  opacity: 0.55;
  cursor: default;
}

.alt-btn {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  height: 44px;
  border: 1px solid #e4e5ee;
  border-radius: 10px;
  background: #fff;
  color: #4d4a65;
  font-size: 13.5px;
  font-weight: 550;
  font-family: inherit;
  cursor: pointer;
  transition: border-color 0.15s, color 0.15s, background 0.15s;
}

.alt-btn:hover:not(:disabled) {
  border-color: #c9c6e4;
  color: #646cff;
  background: #fafaff;
}

.alt-btn:disabled {
  opacity: 0.55;
  cursor: default;
}

.legal {
  margin: 16px 0 0;
  font-size: 11.5px;
  line-height: 1.7;
  text-align: center;
  color: #9a97b5;
}

/* ---------- 演示账号 ---------- */
.demo-hint {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-top: 18px;
  padding-top: 14px;
  border-top: 1px dashed #e8e8f0;
}

.demo-label {
  font-size: 12px;
  color: #8b88a8;
}

.fill {
  padding: 5px 10px;
  border: 1px solid transparent;
  border-radius: 999px;
  background: #f5f4fb;
  color: #5d5a7c;
  font-size: 12px;
  font-family: inherit;
  cursor: pointer;
  transition: background 0.15s, color 0.15s;
}

.fill:hover {
  background: #efedf9;
  color: #646cff;
}

.auth-foot {
  margin-top: 22px;
  text-align: center;
  font-size: 12px;
  letter-spacing: 0.04em;
  color: #a5a2bd;
}

.sr-only {
  position: absolute;
  width: 1px;
  height: 1px;
  padding: 0;
  margin: -1px;
  overflow: hidden;
  clip: rect(0, 0, 0, 0);
  white-space: nowrap;
  border: 0;
}

/* ---------- 注册 Tab：压缩一点纵向空间 ---------- */
.panel.register {
  padding-top: 34px;
  padding-bottom: 28px;
}

.panel.register .panel-head {
  margin-bottom: 18px;
}

.panel.register .form {
  gap: 11px;
}

.panel.register .panel-title {
  font-size: 25px;
}

/* ---------- 窄屏：卡片堆叠，插图收起 ---------- */
@media (max-width: 900px) {
  .auth-page {
    padding: 16px 14px 26px;
  }

  .topbar {
    padding: 2px 4px 14px;
  }

  .auth-card {
    grid-template-columns: 1fr;
    min-height: 0;
    border-radius: 20px;
  }

  .pitch {
    padding: 26px 26px 22px;
  }

  .pitch-title {
    font-size: 26px;
    margin-bottom: 10px;
  }

  .pitch-lead {
    margin-bottom: 0;
    font-size: 13px;
  }

  .illus,
  .pitch-foot {
    display: none;
  }

  .panel,
  .panel.register {
    padding: 26px 24px 28px;
  }

  .panel-title {
    font-size: 23px;
  }

  .auth-foot {
    margin-top: 16px;
  }
}

@media (max-width: 420px) {
  .role-options {
    grid-template-columns: 1fr;
  }

  .brand-sub,
  .brand-divider {
    display: none;
  }
}
</style>
