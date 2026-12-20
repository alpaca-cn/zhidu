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
import { cachedUser, type SessionUser } from '@/api/auth'
import { errorText, getToken } from '@/api/http'
import { listCourses, previewDocument, type CourseBrief, type DocumentPreview } from '@/api/course'
import { QaSocket, type WsFrame, type WsStatus } from '@/utils/ws'
import { renderMarkdown } from '@/utils/markdown'
import AppShell from '@/components/AppShell.vue'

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

// ---------------- 引用原文预览 ----------------
/** 点开引用卡后，浮层里展示的原文（与资料库预览同一接口、同一套页码）。 */
const citeOpen = ref(false)
const citeData = ref<DocumentPreview | null>(null)
const citeLoading = ref(false)
const citeError = ref('')
/** 引用对应的标题，接口回来之前先用它占位，避免标题闪一下。 */
const citeTitle = ref('')
/** 要滚到哪一页；null 表示这份资料没有页码（如纯文本）。 */
const citeTargetPage = ref<number | null>(null)
const citeBodyEl = ref<HTMLElement | null>(null)
/** 并发保护：连点不同引用时，只认最后一次请求的结果。 */
let citeSeq = 0

/** 正文里高亮命中的那句，方便在整页文字中一眼找到。 */
const citeHighlight = ref('')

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

// 状态文案要分清"没在用"和"连不上"。
//
// 坑（2026-12-19 用户反馈「问答部分显示未连接」）：WS 是**提问之后**才建的
// （connectSocket 只在 submitQuestion 里调），页面一加载 wsStatus 的初值就是
// 'closed'，于是页脚一直写着「未连接」。用户会以为功能坏了，实际此刻
// 压根不该有连接。这里把 closed 改成「未连接 · 提问后自动连接」，
// 并在 idle 状态下不把它渲染成告警色。
//
// 真正的连接失败走的是 onFatal / reconnecting，仍然会明确报出来，
// 所以放宽文案不会掩盖故障。
const wsStatusLabel: Record<WsStatus, string> = {
  connecting: '连接中',
  open: '已连接',
  reconnecting: '重连中',
  closed: '空闲 · 提问后自动连接',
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

/** 引用是否可点开原文：早期帧可能缺 documentId，那就退化成一个纯展示卡。 */
function citeClickable(c: Record<string, unknown>): boolean {
  return Number(c.documentId) > 0
}

/** 把一段原文按命中句切三份，用于高亮；匹配不到就整段返回。 */
function splitBySnippet(text: string, snippet: string): { pre: string; hit: string; post: string } {
  const needle = snippet.trim()
  if (!needle) return { pre: text, hit: '', post: '' }
  // 原文里的换行、空格常被切片时规整过，所以先试整句，再退回前 24 字
  const candidates = [needle, needle.slice(0, 24)]
  for (const cand of candidates) {
    if (!cand) continue
    const at = text.indexOf(cand)
    if (at >= 0) {
      return { pre: text.slice(0, at), hit: text.slice(at, at + cand.length), post: text.slice(at + cand.length) }
    }
  }
  return { pre: text, hit: '', post: '' }
}

/** 定位页里把命中句切成三段，用于高亮；其它页原样返回一段。 */
function pageSegments(pageNo: number, text: string): Array<{ t: string; hit: boolean }> {
  if (!citeHighlight.value || citeTargetPage.value !== pageNo) return [{ t: text, hit: false }]
  const { pre, hit, post } = splitBySnippet(text, citeHighlight.value)
  const out: Array<{ t: string; hit: boolean }> = []
  if (pre) out.push({ t: pre, hit: false })
  if (hit) out.push({ t: hit, hit: true })
  if (post) out.push({ t: post, hit: false })
  return out.length ? out : [{ t: text, hit: false }]
}

/** 打开引用原文，并记下要定位的页码。 */async function openCitation(c: Record<string, unknown>): Promise<void> {
  const docId = Number(c.documentId)
  if (!Number.isFinite(docId) || docId <= 0) return

  const seq = ++citeSeq
  citeOpen.value = true
  citeTitle.value = citationTitle(c)
  citeData.value = null
  citeError.value = ''
  citeHighlight.value = citationSnippet(c)
  citeTargetPage.value = c.page ? Number(c.page) : null
  citeLoading.value = true

  try {
    const data = await previewDocument(docId)
    if (seq !== citeSeq) return
    citeData.value = data
    await nextTick()
    scrollToCitePage()
  } catch (e) {
    if (seq !== citeSeq) return
    citeError.value = errorText(e)
  } finally {
    if (seq === citeSeq) citeLoading.value = false
  }
}

/** 滚到目标页，并把命中段落居中一点。 */
function scrollToCitePage(): void {
  const box = citeBodyEl.value
  if (!box) return
  const page = citeTargetPage.value
  if (!page) return
  const el = box.querySelector<HTMLElement>(`[data-page="${page}"]`)
  if (!el) return
  el.scrollIntoView({ block: 'start' })
}

function closeCitation(): void {
  citeSeq += 1
  citeOpen.value = false
  citeData.value = null
  citeError.value = ''
  citeLoading.value = false
  citeTitle.value = ''
  citeHighlight.value = ''
  citeTargetPage.value = null
}

function onCiteKey(ev: KeyboardEvent): void {
  if (ev.key === 'Escape' && citeOpen.value) closeCitation()
}

// ================================================================
// 生命周期
// ================================================================

onMounted(async () => {
  window.addEventListener('keydown', onCiteKey)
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
  window.removeEventListener('keydown', onCiteKey)
  stopElapsedTimer()
  socket?.close()
})
</script>

<template>
  <AppShell active="chat" fill>
    <main class="body">
      <div class="head">
        <div>
          <h1>问资料</h1>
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

        <!-- 引用卡片：可点开原文并定位到对应页 -->
        <ul v-if="citations.length" class="cites">
          <li
            v-for="(c, i) in citations"
            :key="String(c.chunkId || i)"
            class="cite"
            :class="{ clickable: citeClickable(c) }"
            :role="citeClickable(c) ? 'button' : undefined"
            :tabindex="citeClickable(c) ? 0 : undefined"
            :title="citeClickable(c) ? '点开原文并定位到这一页' : undefined"
            @click="openCitation(c)"
            @keydown.enter.prevent="openCitation(c)"
            @keydown.space.prevent="openCitation(c)"
          >
            <span class="cite-no">{{ i + 1 }}</span>
            <div class="cite-body">
              <div class="cite-head">
                <span class="cite-title">{{ citationTitle(c) }}</span>
                <span class="cite-page">{{ citationPage(c) }}</span>
              </div>
              <p class="cite-snippet">{{ citationSnippet(c) }}</p>
            </div>
            <span v-if="citeClickable(c)" class="cite-go" aria-hidden="true">
              <svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                <path d="M9 6l6 6-6 6" />
              </svg>
            </span>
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
      </p>
    </main>

  </AppShell>

  <!-- 人工确认弹窗（写操作必须确认） -->
  <Teleport to="body">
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
  </Teleport>

  <!-- 引用原文预览（点引用卡打开，自动定位到引用页） -->
  <Teleport to="body">
    <div v-if="citeOpen" class="cite-mask" role="presentation" @click.self="closeCitation">
      <section class="cite-dialog" role="dialog" aria-modal="true" aria-labelledby="cite-title">
        <header class="cite-dialog-head">
          <div class="cite-dialog-title">
            <h2 id="cite-title">{{ citeData?.name || citeTitle }}</h2>
            <p class="cite-dialog-meta">
              <template v-if="citeData">
                {{ citeData.pageCount }} 页 · {{ citeData.chunkCount }} 个原文切片
                <template v-if="citeTargetPage"> · 已定位到第 {{ citeTargetPage }} 页</template>
              </template>
              <template v-else-if="citeLoading">正在读取原文…</template>
            </p>
          </div>
          <button type="button" class="cite-dialog-close" aria-label="关闭" title="关闭（Esc）" @click="closeCitation">
            <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" aria-hidden="true">
              <path d="M6 6l12 12M18 6 6 18" />
            </svg>
          </button>
        </header>

        <div ref="citeBodyEl" class="cite-dialog-body">
          <p v-if="citeLoading" class="cite-dialog-state">
            <span class="spinner" aria-hidden="true" />
            正在加载原文…
          </p>
          <p v-else-if="citeError" class="msg error cite-dialog-state" role="alert">{{ citeError }}</p>
          <p v-else-if="citeData && !citeData.pages.length" class="cite-dialog-state">
            这份资料还没有可预览的解析文本（可能在解析中或解析失败）。
          </p>
          <template v-else-if="citeData">
            <article
              v-for="p in citeData.pages"
              :key="p.pageNo"
              class="cite-page-block"
              :class="{ focus: citeTargetPage === p.pageNo }"
              :data-page="p.pageNo"
            >
              <header class="cite-page-head">
                <span class="page-no">第 {{ p.pageNo }} 页</span>
                <span v-if="p.truncated" class="page-trunc">本页较长，仅展示前段</span>
              </header>
              <pre class="page-text"><template v-for="(seg, si) in pageSegments(p.pageNo, p.text)" :key="si"><mark v-if="seg.hit" class="hit">{{ seg.t }}</mark><template v-else>{{ seg.t }}</template></template></pre>
            </article>
          </template>
        </div>

        <footer class="cite-dialog-foot">
          原文取自解析切片，页码与上方引用一致
          <button type="button" class="btn tiny" @click="closeCitation">关闭</button>
        </footer>
      </section>
    </div>
  </Teleport>
</template>

<style scoped>
/* ---------- 主体 ---------- */
.body {
  width: 100%;
  /* 版心放宽：字号整体上调后，880px 会让每行只有 30 来个字，读起来很挤 */
  max-width: 980px;
  margin: 0 auto;
  padding: 34px 38px 30px;
  flex: 1;
  min-height: 0;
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
  font-family: var(--font-serif);
  font-size: var(--fs-3xl);
  margin: 0 0 9px;
  letter-spacing: -0.03em;
  color: var(--ink-900);
}

.sub {
  margin: 0;
  max-width: 60ch;
  font-size: 14.5px;
  line-height: 1.65;
  color: var(--text-2);
}

.course-pick select {
  padding: 7px 11px;
  border: 1px solid var(--line-strong);
  border-radius: 8px;
  background: var(--surface);
  color: var(--text);
  font-size: 14px;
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
  /*
   * 这是空的问答页里唯一一句"邀请"，是整页视觉焦点。
   * 原来 16px，和正文几乎一样大，撑不起焦点。
   * 提到 26px + 衬线体：中文衬线在小字号含混，在 26px 以上才显气质，
   * 也把"这是一个可以开始的地方"讲清楚。
   */
  font-family: var(--font-serif);
  font-size: clamp(20px, 2vw, 26px);
  font-weight: 700;
  letter-spacing: -0.015em;
  color: var(--ink-900);
}

.suggestions {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(290px, 1fr));
  gap: 14px;
  width: 100%;
  max-width: 780px;
}

.suggestion {
  /* 卡片放大：原来 12×15 的 padding 让 13.5px 的字几乎顶到边上 */
  padding: 17px 20px;
  border: 1px solid var(--line);
  border-radius: 14px;
  background: rgba(255, 255, 255, 0.82);
  backdrop-filter: blur(10px);
  color: var(--text);
  font-size: var(--fs-base);
  line-height: 1.5;
  font-family: inherit;
  text-align: left;
  cursor: pointer;
  box-shadow: var(--shadow-1);
  transition: border-color var(--dur-fast) var(--ease-out),
    background-color var(--dur-fast) var(--ease-out),
    box-shadow var(--dur-fast) var(--ease-out),
    transform var(--dur-press) var(--ease-out);
}

@media (hover: hover) and (pointer: fine) {
  .suggestion:hover:not(:disabled) {
    border-color: var(--accent-400);
    background: var(--accent-50);
    box-shadow: var(--shadow-2);
    transform: translateY(-2px);
  }
}

.suggestion:disabled {
  opacity: 0.45;
  cursor: default;
}

.empty-note {
  margin: 0;
  font-size: 14.5px;
  color: var(--text-2);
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
  font-size: 14.5px;
  color: var(--text-2);
}

.tool-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--text-3);
  flex-shrink: 0;
  animation: pulse 1.2s ease-in-out infinite;
}

.tool.done .tool-dot {
  animation: none;
  background: var(--text-3);
}

.tool-dot.ok {
  background: var(--ok);
}

.tool-dot.bad {
  background: var(--amber-600);
}

@keyframes pulse {
  50% {
    opacity: 0.3;
  }
}

.tool-name {
  color: var(--text);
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
  border: 1px solid var(--line);
  border-left: 2.5px solid var(--accent-400);
  border-radius: var(--r-md);
  background: var(--surface);
  transition: border-color 0.15s, background 0.15s, box-shadow 0.15s;
}

.cite.clickable {
  cursor: pointer;
}

.cite.clickable:hover {
  border-color: var(--accent-400);
  background: var(--accent-50, var(--surface-2));
  box-shadow: var(--shadow-1);
}

.cite.clickable:focus-visible {
  outline: 2px solid var(--accent-400);
  outline-offset: 2px;
}

.cite-go {
  align-self: center;
  color: var(--accent-600);
  opacity: 0.55;
  flex-shrink: 0;
  transition: opacity var(--dur-fast) var(--ease-out),
    transform var(--dur-fast) var(--ease-out);
}

@media (hover: hover) and (pointer: fine) {
  .cite.clickable:hover .cite-go {
    opacity: 1;
    transform: translateX(2px);
  }
}

.cite-no {
  display: inline-grid;
  place-items: center;
  width: 19px;
  height: 19px;
  border-radius: 5px;
  background: var(--accent-100);
  color: var(--accent-700);
  font-size: 12.5px;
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
  font-size: var(--fs-sm);
  font-weight: 600;
}

.cite-page {
  font-size: var(--fs-xs);
  color: var(--accent-700);
  font-weight: 550;
  font-variant-numeric: tabular-nums;
}

.cite-snippet {
  margin: 0;
  font-size: var(--fs-sm);
  line-height: 1.68;
  color: var(--text-2);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

/* 思考过程 */
.thinking {
  font-size: 14.5px;
  color: var(--text-2);
}

.thinking summary {
  cursor: pointer;
  user-select: none;
}

.thinking p {
  margin: 6px 0 0;
  padding: 9px 11px;
  border-radius: 8px;
  background: var(--surface-2);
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
  /* 正文提到 16px：中文在 14.5px 下长时间阅读会累 */
  font-size: var(--fs-md);
  line-height: 1.88;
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
  font-size: 20px;
}

.answer-text :deep(h3) {
  font-size: 18px;
}

.answer-text :deep(h4) {
  font-size: 16px;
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
  border-top: 1px solid var(--line);
}

.answer-text :deep(blockquote) {
  margin: 0 0 10px;
  padding: 9px 12px;
  border-left: 2px solid var(--accent-400);
  background: var(--accent-50);
  color: var(--text-2);
  font-size: 14.5px;
  line-height: 1.75;
}

.answer-text :deep(code) {
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--surface-2);
  font-family: var(--font-mono);
  font-size: 14.5px;
}

.answer-text :deep(.md-table-wrap) {
  margin: 0 0 12px;
  overflow-x: auto;
}

.answer-text :deep(table) {
  border-collapse: collapse;
  width: 100%;
  font-size: 14px;
  line-height: 1.65;
}

.answer-text :deep(th),
.answer-text :deep(td) {
  padding: 8px 10px;
  border: 1px solid var(--line);
  text-align: left;
  vertical-align: top;
}

.answer-text :deep(th) {
  background: var(--surface-2);
  font-weight: 600;
  white-space: nowrap;
}

.waiting {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 14.5px;
  color: var(--text-2);
}

.spinner {
  width: 13px;
  height: 13px;
  border: 2px solid var(--accent-100);
  border-top-color: var(--accent-600);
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
  background: var(--accent-600);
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
  font-size: 14px;
  line-height: 1.6;
}

.msg.error {
  color: var(--danger);
  background: var(--danger-bg);
  border: 1px solid color-mix(in srgb, var(--danger) 20%, transparent);
}

.after {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding-top: 6px;
  border-top: 1px solid var(--line);
  font-size: 14.5px;
  color: var(--text-2);
}

.link {
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--accent-700);
  font-size: inherit;
  font-family: inherit;
  font-weight: 600;
  text-decoration: underline;
  text-underline-offset: 3px;
  cursor: pointer;
}

/* ---------- 输入区 ---------- */
.composer {
  display: flex;
  align-items: flex-end;
  gap: 12px;
  padding: 14px 16px;
  margin-top: 16px;
  border: 1px solid var(--line-strong);
  border-radius: 18px;
  background: rgba(255, 255, 255, 0.92);
  backdrop-filter: blur(14px);
  box-shadow: var(--shadow-lift);
  transition: border-color var(--dur-fast) var(--ease-out),
    box-shadow var(--dur-base) var(--ease-out);
}

.composer:focus-within {
  border-color: var(--accent-500);
  /* 聚焦时给一圈柔和的外发光，代替原来那条硬描边 */
  box-shadow:
    0 0 0 4px color-mix(in srgb, var(--accent-500) 13%, transparent),
    var(--shadow-lift);
}

.input {
  flex: 1;
  min-width: 0;
  padding: 4px 2px;
  border: 0;
  outline: none;
  resize: none;
  background: transparent;
  color: var(--text);
  font-size: var(--fs-md);
  line-height: 1.65;
  font-family: inherit;
}

.input::placeholder {
  color: var(--text-3);
}

.composer-side {
  flex-shrink: 0;
}

.btn {
  min-height: var(--ctl-h);
  padding: 0 var(--ctl-px);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: 1px solid var(--line-strong);
  border-radius: 12px;
  background: #fff;
  color: var(--text);
  font-size: var(--fs-base);
  font-weight: 600;
  font-family: inherit;
  cursor: pointer;
  box-shadow: var(--shadow-1);
  transition: background-color var(--dur-fast) var(--ease-out),
    border-color var(--dur-fast) var(--ease-out),
    box-shadow var(--dur-fast) var(--ease-out),
    transform var(--dur-press) var(--ease-out);
}

.btn:hover:not(:disabled) {
  border-color: var(--text-3);
  background: var(--surface-2);
}

.btn.primary {
  background: var(--accent-600);
  border-color: var(--accent-600);
  color: #fff;
  box-shadow: 0 1px 2px rgba(74, 82, 217, 0.28);
}

.btn.primary:hover:not(:disabled) {
  background: var(--accent-700);
  border-color: var(--accent-700);
}

.btn:disabled {
  opacity: 0.4;
  cursor: default;
}

.btn.stop {
  border-color: color-mix(in srgb, var(--amber-600) 40%, var(--line));
  color: var(--amber-700);
  background: var(--warn-bg);
}

.foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin: 9px 2px 0;
  font-size: 14px;
  color: var(--text-3);
}

.ws-state::before {
  content: '';
  display: inline-block;
  width: 6px;
  height: 6px;
  margin-right: 5px;
  border-radius: 50%;
  background: var(--text-3);
  vertical-align: middle;
}

.ws-state.open::before {
  background: var(--ok);
}

.ws-state.reconnecting::before {
  background: var(--amber-600);
}

/* ---------- 确认弹窗 ---------- */
.modal-mask {
  position: fixed;
  inset: 0;
  display: grid;
  place-items: center;
  padding: 20px;
  background: rgba(28, 24, 52, 0.42);
  backdrop-filter: blur(2px);
  z-index: 100;
}

.modal {
  width: 100%;
  max-width: 460px;
  padding: 24px;
  border-radius: var(--r-xl);
  background: var(--surface);
  box-shadow: var(--shadow-3);
}

.modal h2 {
  font-size: 16px;
  margin: 0 0 8px;
}

.modal-desc {
  margin: 0 0 12px;
  font-size: 14.5px;
  line-height: 1.65;
  color: var(--text-2);
}

.modal-risk {
  margin: 0 0 10px;
  padding: 9px 11px;
  border-radius: 7px;
  background: var(--warn-bg);
  border: 1px solid color-mix(in srgb, var(--warn) 18%, transparent);
  color: var(--amber-700);
  font-size: 14.5px;
  line-height: 1.6;
  white-space: pre-wrap;
}

.modal-args {
  margin: 0 0 16px;
  padding: 10px 11px;
  border-radius: 7px;
  background: var(--surface-2);
  color: var(--text);
  font-size: 14px;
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

/* ---------- 引用原文预览 ---------- */
.cite-mask {
  position: fixed;
  inset: 0;
  display: grid;
  place-items: center;
  padding: 24px;
  background: rgba(28, 24, 52, 0.42);
  backdrop-filter: blur(2px);
  z-index: 110;
}

.cite-dialog {
  display: flex;
  flex-direction: column;
  width: min(880px, 100%);
  max-height: min(86vh, 900px);
  border-radius: var(--r-xl);
  background: var(--surface);
  box-shadow: var(--shadow-3);
  overflow: hidden;
}

.cite-dialog-head {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 16px 18px 13px;
  border-bottom: 1px solid var(--line);
}

.cite-dialog-title {
  min-width: 0;
  flex: 1;
}

.cite-dialog-title h2 {
  margin: 0 0 3px;
  font-size: 15px;
  font-weight: 650;
  line-height: 1.4;
  overflow-wrap: anywhere;
}

.cite-dialog-meta {
  margin: 0;
  font-size: 14px;
  color: var(--text-3, var(--text-2));
  font-variant-numeric: tabular-nums;
}

.cite-dialog-close {
  display: grid;
  place-items: center;
  width: 30px;
  height: 30px;
  flex-shrink: 0;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--surface);
  color: var(--text-2);
  cursor: pointer;
  transition: background 0.15s, color 0.15s;
}

.cite-dialog-close:hover {
  background: var(--surface-2);
  color: var(--text);
}

.cite-dialog-body {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: 14px 18px;
  scroll-behavior: smooth;
}

.cite-dialog-state {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 24px 0;
  font-size: 14px;
  color: var(--text-2);
  justify-content: center;
}

.cite-page-block {
  padding: 11px 13px;
  border: 1px solid var(--line);
  border-radius: var(--r-md);
  background: var(--surface);
}

.cite-page-block + .cite-page-block {
  margin-top: 10px;
}

.cite-page-block.focus {
  border-color: var(--accent-400);
  background: var(--accent-50);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--accent-500) 12%, transparent);
}

.cite-page-head {
  display: flex;
  align-items: baseline;
  gap: 8px;
  margin-bottom: 6px;
}

.page-no {
  font-size: 14px;
  font-weight: 600;
  color: var(--accent-700);
  font-variant-numeric: tabular-nums;
}

.page-trunc {
  font-size: 14px;
  color: var(--text-3, var(--text-2));
}

.page-text {
  margin: 0;
  font-family: inherit;
  font-size: 14px;
  line-height: 1.75;
  color: var(--text);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.page-text .hit {
  padding: 1px 2px;
  border-radius: 3px;
  background: color-mix(in srgb, var(--accent-500) 26%, transparent);
  color: inherit;
}

.cite-dialog-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 11px 18px;
  border-top: 1px solid var(--line);
  background: var(--surface-2);
  font-size: 14px;
  color: var(--text-2);
}

@media (max-width: 720px) {
  .body {
    padding: 18px 14px 24px;
  }
  .head {
    flex-direction: column;
  }
  .cite-mask {
    padding: 0;
  }
  .cite-dialog {
    width: 100%;
    max-height: 100vh;
    height: 100%;
    border-radius: 0;
  }
}
</style>
