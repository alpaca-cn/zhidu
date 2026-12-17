<script setup lang="ts">
/**
 * 问答页：流式正文 + 引用卡片 + 工具状态 + 人工确认。归属：M1 保底实现。
 *
 * 交互契约（docs/08 §3.5 + §5）：
 *   1. POST /api/v1/qa-runs  → 202 {runId}
 *   2. 连 ws://host/ws?token=<JWT>&runId=<runId>
 *   3. 帧顺序：run.start → (reasoning | tool.call | tool.result)* →
 *              citation（必须早于 token）→ token* → run.end
 *   4. 写操作工具会发 confirm.required，前端必须弹窗，回 confirm 上行帧
 *
 * 三个容易做错、这里刻意处理了的地方：
 *   - **引用先于正文**：citation 帧到达时就渲染引用卡片，
 *     正文里的 [来源:...] 是模型自己写的，两者都要保留（前者可点，后者可读）。
 *   - **run.end 才解锁输入**：error 帧不代表结束（服务端还会发 run.end），
 *     只认 run.end，否则错误时会永远卡在 loading。
 *   - **断开重连不丢正文**：QaSocket 带 lastSeq 重连，服务端补发，
 *     客户端按 seq 去重。所以正文是「增量拼接」而不是「重连后重来」。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { cachedUser, logout, type SessionUser } from '@/api/auth'
import { errorText, getToken } from '@/api/http'
import { listCourses, type CourseBrief } from '@/api/course'
import { QaSocket, type WsFrame, type WsStatus } from '@/utils/ws'
import { renderMarkdown } from '@/utils/markdown'

const route = useRoute()
const router = useRouter()

const me = ref<SessionUser | null>(cachedUser())

// ---------------- 课程 ----------------
const courses = ref<CourseBrief[]>([])
const courseId = ref<number | null>(null)

// ---------------- 会话状态 ----------------
type Phase = 'idle' | 'running' | 'done' | 'error'
const phase = ref<Phase>('idle')
const question = ref('')
const answer = ref('')
const reasoning = ref('')
const citations = ref<Array<Record<string, unknown>>>([])
const toolCalls = ref<Array<{ callId: string; name: string; display: string; ok?: boolean; summary?: string }>>([])
const errorMsg = ref('')
const fatalMsg = ref('')
const wsStatus = ref<WsStatus>('closed')

/** confirm.required 弹窗状态。 */
const pendingConfirm = ref<{ callId: string; name: string; args: Record<string, unknown>; risk: string } | null>(null)
const confirming = ref(false)

/** 一次运行的开始时间，用来算耗时。 */
const startedAt = ref(0)
const elapsedMs = ref(0)
let elapsedTimer: number | null = null

let socket: QaSocket | null = null
const answerEl = ref<HTMLElement | null>(null)

const busy = computed(() => phase.value === 'running')
const canAsk = computed(() => !busy.value && question.value.trim().length > 0 && courseId.value !== null)

/**
 * 渲染后的回答 HTML。
 *
 * 模型输出的是 Markdown（标题 / 表格 / 加粗 / 列表），直接塞进
 * white-space: pre-wrap 的 div 里会把 `##`、`**` 原样显示出来。
 * 流式过程中每来一个 token 重算一次——文本不长（几百到两千字），
 * 这点开销可接受；真变大了再节流。
 */
const answerHtml = computed(() => renderMarkdown(answer.value))

const SUGGESTIONS = [
  '死锁的四个必要条件是什么？',
  '银行家算法怎么判断系统是否安全？',
  '进程调度的方式有哪些？',
  '页面置换算法有哪几种，各有什么优缺点？',
]

const wsStatusLabel: Record<WsStatus, string> = {
  connecting: '连接中',
  open: '已连接',
  reconnecting: '重连中',
  closed: '未连接',
}

// ================================================================
// 提问
// ================================================================

async function ask(text?: string): Promise<void> {
  const q = (text ?? question.value).trim()
  if (!q || busy.value || courseId.value === null) return

  // 清理上一轮
  answer.value = ''
  reasoning.value = ''
  citations.value = []
  toolCalls.value = []
  errorMsg.value = ''
  fatalMsg.value = ''
  pendingConfirm.value = null
  phase.value = 'running'
  startedAt.value = Date.now()
  elapsedMs.value = 0
  startElapsedTimer()

  const token = getToken()
  if (!token) {
    phase.value = 'error'
    errorMsg.value = '登录已过期，请重新登录'
    return
  }

  try {
    // 1. 创建 run（返回 runId）
    const res = await fetch('/api/v1/qa-runs', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      body: JSON.stringify({ courseId: courseId.value, question: q }),
    })

    const payload = await res.json().catch(() => null)
    if (!res.ok || !payload || payload.code !== 'OK') {
      const code = payload?.code
      if (res.status === 401) {
        router.replace('/login')
        return
      }
      throw new Error(payload?.message || `创建问答失败（${res.status}）`)
    }

    const runId = String(payload.data.runId)
    question.value = ''

    // 2. 连 WS 拉帧
    connectSocket(runId)
  } catch (e) {
    phase.value = 'error'
    errorMsg.value = errorText(e)
    stopElapsedTimer()
  }
}

function connectSocket(runId: string): void {
  socket?.close()
  socket = new QaSocket({
    token: getToken(),
    runId,
    onFrame: handleFrame,
    onStatus: (s) => {
      wsStatus.value = s
    },
    onFatal: (code, message) => {
      fatalMsg.value = message || '连接已断开，请重新提问'
      if (phase.value === 'running') {
        phase.value = 'error'
        stopElapsedTimer()
      }
      void code
    },
  })
  socket.connect()
}

// ================================================================
// 帧处理
// ================================================================

function handleFrame(f: WsFrame): void {
  const d = f.data || {}
  switch (f.type) {
    case 'run.start':
      wsStatus.value = 'open'
      break

    case 'reasoning': {
      // 推理内容：只保留最近一段，避免占满屏
      const t = String(d.t || '')
      if (t) reasoning.value = (reasoning.value + t).slice(-2000)
      break
    }

    case 'tool.call':
      toolCalls.value.push({
        callId: String(d.callId || ''),
        name: String(d.name || ''),
        display: String(d.display || d.name || ''),
      })
      break

    case 'tool.result': {
      const callId = String(d.callId || '')
      const hit = toolCalls.value.find((c) => c.callId === callId)
      if (hit) {
        hit.ok = Boolean(d.ok)
        hit.summary = String(d.summary || '')
      }
      break
    }

    case 'citation': {
      const list = d.citations
      if (Array.isArray(list)) {
        citations.value = list as Array<Record<string, unknown>>
      }
      break
    }

    case 'token': {
      const t = String(d.t || '')
      if (t) {
        answer.value += t
        scrollToBottom()
      }
      break
    }

    case 'confirm.required':
      pendingConfirm.value = {
        callId: String(d.callId || ''),
        name: String(d.name || ''),
        args: (d.args as Record<string, unknown>) || {},
        risk: String(d.risk || ''),
      }
      break

    case 'error':
      // 不在这里结束——服务端随后还会发 run.end
      errorMsg.value = String(d.message || '生成失败')
      if (phase.value === 'running') phase.value = 'error'
      break

    case 'run.end':
      finishRun(String(d.finishReason || 'stop'))
      break

    default:
      // 未知帧忽略（契约要求向前兼容）
      break
  }
}

function finishRun(reason: string): void {
  stopElapsedTimer()
  elapsedMs.value = Date.now() - startedAt.value
  if (reason === 'cancel') {
    errorMsg.value = ''
    phase.value = answer.value ? 'done' : 'error'
  } else if (errorMsg.value) {
    phase.value = 'error'
  } else {
    phase.value = 'done'
  }
  pendingConfirm.value = null
  socket?.close()
  socket = null
  wsStatus.value = 'closed'
}

// ================================================================
// 用户操作
// ================================================================

function stop(): void {
  socket?.cancel()
}

function onConfirm(decision: 'approve' | 'reject'): void {
  if (!pendingConfirm.value || confirming.value) return
  confirming.value = true
  socket?.confirm(pendingConfirm.value.callId, decision)
  pendingConfirm.value = null
  confirming.value = false
}

function newQuestion(): void {
  socket?.close()
  socket = null
  phase.value = 'idle'
  answer.value = ''
  reasoning.value = ''
  citations.value = []
  toolCalls.value = []
  errorMsg.value = ''
  fatalMsg.value = ''
  elapsedMs.value = 0
  stopElapsedTimer()
}

function useSuggestion(s: string): void {
  question.value = s
  void ask(s)
}

// ================================================================
// 小工具
// ================================================================

function startElapsedTimer(): void {
  stopElapsedTimer()
  elapsedTimer = window.setInterval(() => {
    elapsedMs.value = Date.now() - startedAt.value
  }, 200)
}

function stopElapsedTimer(): void {
  if (elapsedTimer !== null) {
    window.clearInterval(elapsedTimer)
    elapsedTimer = null
  }
}

function scrollToBottom(): void {
  void nextTick(() => {
    if (answerEl.value) answerEl.value.scrollTop = answerEl.value.scrollHeight
  })
}

function fmtElapsed(ms: number): string {
  if (ms < 1000) return `${ms}ms`
  return `${(ms / 1000).toFixed(1)}s`
}

function citationPage(c: Record<string, unknown>): string {
  return c.page ? `第 ${c.page} 页` : ''
}

function citationTitle(c: Record<string, unknown>): string {
  return String(c.title || '未知文件')
}

function citationSnippet(c: Record<string, unknown>): string {
  return String(c.snippet || '')
}

function onLogout(): void {
  logout()
  router.push('/login')
}

// ================================================================
// 生命周期
// ================================================================

onMounted(async () => {
  try {
    courses.value = await listCourses()
    const fromQuery = Number(route.query.courseId)
    if (Number.isFinite(fromQuery) && courses.value.some((c) => c.id === fromQuery)) {
      courseId.value = fromQuery
    } else if (courses.value.length) {
      const saved = Number(localStorage.getItem('zhidu_course_id'))
      courseId.value = courses.value.some((c) => c.id === saved) ? saved : courses.value[0].id
    }
  } catch (e) {
    errorMsg.value = errorText(e)
  }
})

onBeforeUnmount(() => {
  stopElapsedTimer()
  socket?.close()
})
</script>

<template>
  <div class="chat">
    <header class="topbar">
      <div class="brand">
        <span class="logo">知渡</span>
        <span v-if="me" class="who">
          {{ me.name || me.username }}
          <small>{{ me.role === 'TEACHER' ? '教师' : me.role === 'ADMIN' ? '管理员' : '学生' }}</small>
        </span>
      </div>
      <nav class="nav">
        <button type="button" class="nav-item" @click="router.push('/kb')">资料库</button>
        <button type="button" class="nav-item active">问答</button>
        <button type="button" class="nav-item" @click="router.push('/review')">复习</button>
        <button type="button" class="nav-item" @click="router.push('/mistake')">错题本</button>
        <button type="button" class="nav-item ghost" @click="onLogout">退出</button>
      </nav>
    </header>

    <main class="body">
      <div class="head">
        <div>
          <h1>问资料</h1>
          <p class="sub">
            只从本课程已入库的资料里找答案，每句结论都带原文页码。找不到会直说，不会编。
          </p>
        </div>
        <label v-if="courses.length" class="course-pick">
          <span class="sr-only">选择课程</span>
          <select v-model="courseId" :disabled="busy">
            <option v-for="c in courses" :key="c.id" :value="c.id">{{ c.name }}</option>
          </select>
        </label>
      </div>

      <!-- 对话区 -->
      <section ref="answerEl" class="thread" :class="{ empty: phase === 'idle' && !answer }">
        <!-- 空状态：建议问题 -->
        <template v-if="phase === 'idle' && !answer">
          <p class="empty-title">想从哪份资料开始？</p>
          <div class="suggestions">
            <button
              v-for="s in SUGGESTIONS"
              :key="s"
              type="button"
              class="suggestion"
              :disabled="courseId === null"
              @click="useSuggestion(s)"
            >
              {{ s }}
            </button>
          </div>
          <p v-if="!courses.length" class="empty-note">你还没有加入课程，先去「资料库」看看。</p>
        </template>

        <!-- 工具调用状态 -->
        <ul v-if="toolCalls.length" class="tools">
          <li v-for="t in toolCalls" :key="t.callId" class="tool" :class="{ done: t.ok !== undefined }">
            <span class="tool-dot" :class="{ ok: t.ok === true, bad: t.ok === false }" />
            <span class="tool-name">{{ t.display || t.name }}</span>
            <span v-if="t.summary" class="tool-summary">{{ t.summary }}</span>
          </li>
        </ul>

        <!-- 引用卡片 -->
        <ul v-if="citations.length" class="cites">
          <li v-for="(c, i) in citations" :key="String(c.chunkId || i)" class="cite">
            <span class="cite-no">{{ i + 1 }}</span>
            <div class="cite-body">
              <div class="cite-head">
                <span class="cite-title">{{ citationTitle(c) }}</span>
                <span class="cite-page">{{ citationPage(c) }}</span>
              </div>
              <p class="cite-snippet">{{ citationSnippet(c) }}</p>
            </div>
          </li>
        </ul>

        <!-- 推理过程（折叠态只显示一行） -->
        <details v-if="reasoning && phase === 'running'" class="thinking">
          <summary>思考中…</summary>
          <p>{{ reasoning }}</p>
        </details>

        <!-- 正文 -->
        <article v-if="answer || phase === 'running'" class="answer">
          <div v-if="answer" class="answer-text" v-html="answerHtml" />
          <div v-else class="waiting">
            <span class="spinner" aria-hidden="true" />
            <span>正在检索资料并组织答案…</span>
          </div>
          <span v-if="phase === 'running'" class="caret" aria-hidden="true" />
        </article>

        <p v-if="fatalMsg" class="msg error" role="alert">{{ fatalMsg }}</p>
        <p v-else-if="errorMsg" class="msg error" role="alert">{{ errorMsg }}</p>

        <!-- 结束后的操作条 -->
        <div v-if="phase === 'done' || phase === 'error'" class="after">
          <span class="meta">
            {{ phase === 'done' ? '回答完成' : '已停止' }}
            <template v-if="elapsedMs"> · 耗时 {{ fmtElapsed(elapsedMs) }}</template>
            <template v-if="citations.length"> · {{ citations.length }} 条引用</template>
          </span>
          <button type="button" class="link" @click="newQuestion">问下一个</button>
        </div>
      </section>

      <!-- 输入区 -->
      <form class="composer" @submit.prevent="ask()">
        <textarea
          v-model="question"
          class="input"
          rows="2"
          placeholder="问一个关于本课程资料的问题，例如：死锁的四个必要条件是什么？"
          :disabled="busy"
          @keydown.enter.exact.prevent="ask()"
        />
        <div class="composer-side">
          <button v-if="busy" type="button" class="btn stop" @click="stop">停止</button>
          <button v-else type="submit" class="btn primary" :disabled="!canAsk">发送</button>
        </div>
      </form>

      <p class="foot">
        <span class="ws-state" :class="wsStatus">{{ wsStatusLabel[wsStatus] }}</span>
        <span>Enter 发送 · Shift+Enter 换行</span>
      </p>
    </main>

    <!-- 人工确认弹窗（写操作必须确认） -->
    <div v-if="pendingConfirm" class="modal-mask" role="dialog" aria-modal="true" aria-labelledby="confirm-title">
      <div class="modal">
        <h2 id="confirm-title">需要你确认</h2>
        <p class="modal-desc">
          智能体准备执行写操作：<strong>{{ pendingConfirm.name }}</strong>
        </p>
        <pre v-if="pendingConfirm.risk" class="modal-risk">{{ pendingConfirm.risk }}</pre>
        <pre class="modal-args">{{ JSON.stringify(pendingConfirm.args, null, 2) }}</pre>
        <div class="modal-actions">
          <button type="button" class="btn" :disabled="confirming" @click="onConfirm('reject')">拒绝</button>
          <button type="button" class="btn primary" :disabled="confirming" @click="onConfirm('approve')">
            同意执行
          </button>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.chat {
  min-height: 100vh;
  display: flex;
  flex-direction: column;
  background: var(--bg);
}

/* ---------- 顶栏（与资料库页一致） ---------- */
.topbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 0 24px;
  height: 54px;
  border-bottom: 1px solid var(--border);
}

.brand {
  display: flex;
  align-items: center;
  gap: 12px;
}

.logo {
  font-size: 16px;
  font-weight: 700;
  letter-spacing: 0.02em;
}

.who {
  font-size: 12.5px;
  color: var(--muted);
}

.who small {
  margin-left: 4px;
  padding: 1px 6px;
  border-radius: 4px;
  background: color-mix(in srgb, var(--fg) 8%, transparent);
  font-size: 11px;
  color: var(--fg);
}

.nav {
  display: flex;
  align-items: center;
  gap: 4px;
}

.nav-item {
  padding: 6px 11px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--muted);
  font-size: 13.5px;
  cursor: pointer;
}

.nav-item:hover {
  color: var(--fg);
}

.nav-item.active {
  color: var(--fg);
  font-weight: 600;
  background: color-mix(in srgb, var(--fg) 7%, transparent);
}

.nav-item.ghost {
  margin-left: 8px;
  border: 1px solid var(--border);
  color: var(--muted);
}

/* ---------- 主体 ---------- */
.body {
  width: 100%;
  max-width: 820px;
  margin: 0 auto;
  padding: 26px 24px 32px;
  flex: 1;
  display: flex;
  flex-direction: column;
}

.head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 18px;
}

.head h1 {
  font-size: 24px;
  margin: 0 0 8px;
  letter-spacing: -0.01em;
}

.sub {
  margin: 0;
  max-width: 56ch;
  font-size: 13.5px;
  line-height: 1.7;
  color: var(--muted);
}

.course-pick select {
  padding: 7px 10px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg);
  color: var(--fg);
  font-size: 13px;
  font-weight: 550;
  font-family: inherit;
  cursor: pointer;
}

/* ---------- 对话区 ---------- */
.thread {
  flex: 1;
  min-height: 320px;
  overflow-y: auto;
  padding: 4px 2px 8px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.thread.empty {
  justify-content: center;
  align-items: center;
  gap: 18px;
  min-height: 340px;
}

.empty-title {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
}

.suggestions {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(240px, 1fr));
  gap: 9px;
  width: 100%;
  max-width: 620px;
}

.suggestion {
  padding: 11px 14px;
  border: 1px solid var(--border);
  border-radius: 9px;
  background: transparent;
  color: var(--fg);
  font-size: 13.5px;
  font-family: inherit;
  text-align: left;
  cursor: pointer;
  transition: border-color 0.15s, background 0.15s;
}

.suggestion:hover:not(:disabled) {
  border-color: var(--fg);
  background: color-mix(in srgb, var(--fg) 3%, transparent);
}

.suggestion:disabled {
  opacity: 0.45;
  cursor: default;
}

.empty-note {
  margin: 0;
  font-size: 12.5px;
  color: var(--muted);
}

/* 工具状态条 */
.tools {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.tool {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 12.5px;
  color: var(--muted);
}

.tool-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--muted);
  flex-shrink: 0;
  animation: pulse 1.2s ease-in-out infinite;
}

.tool.done .tool-dot {
  animation: none;
  background: var(--muted);
}

.tool-dot.ok {
  background: #2fa36b;
}

.tool-dot.bad {
  background: #d9822b;
}

@keyframes pulse {
  50% {
    opacity: 0.3;
  }
}

.tool-name {
  color: var(--fg);
  font-weight: 500;
}

.tool-summary {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 引用卡片 */
.cites {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.cite {
  display: flex;
  gap: 9px;
  padding: 10px 12px;
  border: 1px solid var(--border);
  border-radius: 9px;
}

.cite-no {
  display: inline-grid;
  place-items: center;
  width: 19px;
  height: 19px;
  border-radius: 5px;
  background: color-mix(in srgb, var(--fg) 8%, transparent);
  color: var(--muted);
  font-size: 11px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  flex-shrink: 0;
}

.cite-body {
  min-width: 0;
}

.cite-head {
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 3px;
}

.cite-title {
  font-size: 12.5px;
  font-weight: 600;
}

.cite-page {
  font-size: 12px;
  color: var(--muted);
  font-variant-numeric: tabular-nums;
}

.cite-snippet {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.65;
  color: var(--muted);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

/* 思考过程 */
.thinking {
  font-size: 12.5px;
  color: var(--muted);
}

.thinking summary {
  cursor: pointer;
  user-select: none;
}

.thinking p {
  margin: 6px 0 0;
  padding: 9px 11px;
  border-radius: 8px;
  background: color-mix(in srgb, var(--fg) 4%, transparent);
  line-height: 1.65;
  white-space: pre-wrap;
  max-height: 160px;
  overflow-y: auto;
}

/* 正文 */
.answer {
  position: relative;
}

.answer-text {
  font-size: 14.5px;
  line-height: 1.85;
  word-break: break-word;
}

/* 渲染后的 markdown。用 :deep 是因为内容来自 v-html，不在 scoped 作用域内。 */
.answer-text :deep(h2),
.answer-text :deep(h3),
.answer-text :deep(h4) {
  margin: 18px 0 8px;
  line-height: 1.4;
  letter-spacing: -0.01em;
}

.answer-text :deep(h2) {
  font-size: 17px;
}

.answer-text :deep(h3) {
  font-size: 15.5px;
}

.answer-text :deep(h4) {
  font-size: 14.5px;
}

.answer-text :deep(p) {
  margin: 0 0 10px;
}

.answer-text :deep(ul),
.answer-text :deep(ol) {
  margin: 0 0 10px;
  padding-left: 22px;
}

.answer-text :deep(li) {
  margin-bottom: 4px;
}

.answer-text :deep(strong) {
  font-weight: 650;
}

.answer-text :deep(hr) {
  margin: 16px 0;
  border: 0;
  border-top: 1px solid var(--border);
}

.answer-text :deep(blockquote) {
  margin: 0 0 10px;
  padding: 9px 12px;
  border-left: 2px solid var(--border);
  color: var(--muted);
  font-size: 13.5px;
  line-height: 1.75;
}

.answer-text :deep(code) {
  padding: 1px 5px;
  border-radius: 4px;
  background: color-mix(in srgb, var(--fg) 7%, transparent);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12.5px;
}

.answer-text :deep(.md-table-wrap) {
  margin: 0 0 12px;
  overflow-x: auto;
}

.answer-text :deep(table) {
  border-collapse: collapse;
  width: 100%;
  font-size: 13px;
  line-height: 1.65;
}

.answer-text :deep(th),
.answer-text :deep(td) {
  padding: 8px 10px;
  border: 1px solid var(--border);
  text-align: left;
  vertical-align: top;
}

.answer-text :deep(th) {
  background: color-mix(in srgb, var(--fg) 4%, transparent);
  font-weight: 600;
  white-space: nowrap;
}

.waiting {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13.5px;
  color: var(--muted);
}

.spinner {
  width: 13px;
  height: 13px;
  border: 2px solid var(--border);
  border-top-color: var(--fg);
  border-radius: 50%;
  animation: spin 0.7s linear infinite;
}

@keyframes spin {
  to {
    transform: rotate(360deg);
  }
}

.caret {
  display: inline-block;
  width: 7px;
  height: 15px;
  margin-left: 2px;
  background: var(--fg);
  vertical-align: text-bottom;
  animation: blink 1s steps(2, start) infinite;
}

@keyframes blink {
  50% {
    opacity: 0;
  }
}

/* 消息 */
.msg {
  margin: 0;
  padding: 10px 13px;
  border-radius: 8px;
  font-size: 13px;
  line-height: 1.6;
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

.after {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding-top: 6px;
  border-top: 1px solid var(--border);
  font-size: 12.5px;
  color: var(--muted);
}

.link {
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--fg);
  font-size: inherit;
  font-family: inherit;
  text-decoration: underline;
  text-underline-offset: 3px;
  cursor: pointer;
}

/* ---------- 输入区 ---------- */
.composer {
  display: flex;
  align-items: flex-end;
  gap: 10px;
  padding: 10px;
  margin-top: 14px;
  border: 1px solid var(--border);
  border-radius: 12px;
  transition: border-color 0.15s;
}

.composer:focus-within {
  border-color: var(--fg);
}

.input {
  flex: 1;
  min-width: 0;
  padding: 4px 2px;
  border: 0;
  outline: none;
  resize: none;
  background: transparent;
  color: var(--fg);
  font-size: 14px;
  line-height: 1.6;
  font-family: inherit;
}

.input::placeholder {
  color: var(--muted);
  opacity: 0.75;
}

.composer-side {
  flex-shrink: 0;
}

.btn {
  padding: 8px 15px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg);
  color: var(--fg);
  font-size: 13px;
  font-weight: 550;
  font-family: inherit;
  cursor: pointer;
}

.btn:hover:not(:disabled) {
  border-color: var(--fg);
}

.btn.primary {
  background: var(--fg);
  border-color: var(--fg);
  color: var(--bg);
}

.btn.primary:hover:not(:disabled) {
  opacity: 0.86;
}

.btn:disabled {
  opacity: 0.4;
  cursor: default;
}

.btn.stop {
  border-color: #d9822b;
  color: #a55e12;
}

.foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin: 9px 2px 0;
  font-size: 11.5px;
  color: var(--muted);
}

.ws-state::before {
  content: '';
  display: inline-block;
  width: 6px;
  height: 6px;
  margin-right: 5px;
  border-radius: 50%;
  background: var(--muted);
  vertical-align: middle;
}

.ws-state.open::before {
  background: #2fa36b;
}

.ws-state.reconnecting::before {
  background: #d9822b;
}

/* ---------- 确认弹窗 ---------- */
.modal-mask {
  position: fixed;
  inset: 0;
  display: grid;
  place-items: center;
  padding: 20px;
  background: rgba(0, 0, 0, 0.35);
  z-index: 50;
}

.modal {
  width: 100%;
  max-width: 460px;
  padding: 22px;
  border-radius: 12px;
  background: var(--bg);
  box-shadow: 0 12px 40px rgba(0, 0, 0, 0.18);
}

.modal h2 {
  font-size: 16px;
  margin: 0 0 8px;
}

.modal-desc {
  margin: 0 0 12px;
  font-size: 13.5px;
  line-height: 1.65;
  color: var(--muted);
}

.modal-risk {
  margin: 0 0 10px;
  padding: 9px 11px;
  border-radius: 7px;
  background: #fdf6e8;
  color: #8a5a12;
  font-size: 12.5px;
  line-height: 1.6;
  white-space: pre-wrap;
}

.modal-args {
  margin: 0 0 16px;
  padding: 10px 11px;
  border-radius: 7px;
  background: color-mix(in srgb, var(--fg) 5%, transparent);
  font-size: 12px;
  line-height: 1.6;
  max-height: 160px;
  overflow: auto;
  white-space: pre-wrap;
  word-break: break-all;
}

.modal-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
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

@media (prefers-color-scheme: dark) {
  .modal-risk {
    background: rgba(220, 160, 60, 0.14);
    color: #e8c27a;
  }
  .btn.stop {
    border-color: #b0712a;
    color: #e8b877;
  }
}

@media (max-width: 640px) {
  .body {
    padding: 18px 14px 24px;
  }
  .head {
    flex-direction: column;
  }
  .topbar {
    padding: 0 14px;
  }
  .who {
    display: none;
  }
}
</style>
