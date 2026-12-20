<script setup lang="ts">
/**
 * 作业：教师发布 + 批改，学生提交 + 看成绩。
 *
 * <h3>这个页面最重要的一条设计约束</h3>
 * <b>学生永远看不到 AI 草稿分。</b>
 *
 * 后端的 {@code submissions} 表刻意把分拆成两列：
 * {@code draft_score}（AI 初批）/ {@code final_score}（教师确认）。
 * 理由是「AI 输出不得直接成为成绩」——给学生看到一个没有人为它负责的分数，
 * 学生申诉时找不到"谁说的"；给教师看到 draft 会锚定判断。
 *
 * 所以：
 *   - 学生视图只渲染 `myFinalScore`，且必须带「教师已确认」的标记
 *   - 教师视图的每行都明确标出「AI 建议 x 分（未确认）」，与最终分视觉区隔
 *   - 「确认」是必须点的一步，不能因为 AI 给了 85 就当 85 分存进去
 *
 * 其余约束与其它页一致：不引第三方图表库，纯 CSS。
 */
import { computed, onMounted, ref, watch } from 'vue'
import AppShell from '@/components/AppShell.vue'
import { errorText } from '@/api/http'
import { listCourses, type CourseBrief } from '@/api/course'
import {
  createAssignment,
  deleteAssignment,
  gradeSubmission,
  listAssignments,
  listSubmissions,
  submitAssignment,
  type AssignmentItem,
  type SubmissionRow,
} from '@/api/assignment'

const courses = ref<CourseBrief[]>([])
const courseId = ref<number | null>(null)
const items = ref<AssignmentItem[]>([])
const loading = ref(false)
const error = ref('')
const notice = ref('')

/** 只看未截止 */
const onlyOpen = ref(false)

/** 当前用户在这门课里是不是教师（后端按课程判断，这里只做展示分流） */
const isTeacher = computed(() => {
  const c = courses.value.find((x) => x.id === courseId.value)
  return c ? c.role === 'TEACHER' : false
})

const shown = computed(() =>
  onlyOpen.value ? items.value.filter((a) => !a.overdue) : items.value,
)

/** 待批改总数：教师一进来就知道有多少活 */
const totalPending = computed(() =>
  items.value.reduce((s, a) => s + (a.pendingCount || 0), 0),
)

// ---------------- 加载 ----------------

async function loadCourses(): Promise<void> {
  try {
    courses.value = await listCourses()
    const saved = Number(localStorage.getItem('zhidu_course_id') || 0)
    courseId.value =
      courses.value.find((c) => c.id === saved)?.id ?? courses.value[0]?.id ?? null
    if (courseId.value) await loadItems()
  } catch (e) {
    error.value = errorText(e)
  }
}

async function loadItems(): Promise<void> {
  const id = courseId.value
  if (!id) return
  loading.value = true
  error.value = ''
  try {
    items.value = await listAssignments(id, 'all')
  } catch (e) {
    error.value = errorText(e)
    items.value = []
  } finally {
    loading.value = false
  }
}

watch(courseId, (v) => {
  if (v) {
    localStorage.setItem('zhidu_course_id', String(v))
    submitting.value = null
    void loadItems()
  }
})

onMounted(loadCourses)

// ---------------- 教师：发布 ----------------

const showForm = ref(false)
const form = ref({ title: '', content: '', dueLocal: '' })
const creating = ref(false)
const formError = ref('')

function openForm(): void {
  showForm.value = true
  form.value = { title: '', content: '', dueLocal: '' }
  formError.value = ''
}

/** datetime-local 给的是 2026-12-25T23:59，正好是后端要的 ISO 格式。 */
function toIso(local: string): string | null {
  return local ? local : null
}

async function submitForm(): Promise<void> {
  if (!courseId.value) return
  const title = form.value.title.trim()
  if (!title) {
    formError.value = '标题不能为空'
    return
  }
  creating.value = true
  formError.value = ''
  try {
    await createAssignment({
      courseId: courseId.value,
      title,
      content: form.value.content.trim() || undefined,
      dueAt: toIso(form.value.dueLocal),
    })
    showForm.value = false
    notice.value = `已发布《${title}》`
    await loadItems()
  } catch (e) {
    formError.value = errorText(e)
  } finally {
    creating.value = false
  }
}

const deletingId = ref<number | null>(null)

async function askDelete(a: AssignmentItem): Promise<void> {
  const extra = a.submittedCount > 0 ? `\n已有 ${a.submittedCount} 人提交，会一并删除。` : ''
  if (!window.confirm(`删除作业《${a.title}》？此操作不可撤销。${extra}`)) return
  deletingId.value = a.id
  try {
    await deleteAssignment(a.id)
    notice.value = `已删除《${a.title}》`
    await loadItems()
  } catch (e) {
    error.value = errorText(e)
  } finally {
    deletingId.value = null
  }
}

// ---------------- 教师：批改 ----------------

const gradingId = ref<number | null>(null)
const gradeRows = ref<SubmissionRow[]>([])
const gradeLoading = ref(false)
const gradeError = ref('')
/** submissionId → 正在编辑的分数（字符串，允许中间态） */
const scoreDraft = ref<Record<number, string>>({})
const savingId = ref<number | null>(null)

async function openGrade(a: AssignmentItem): Promise<void> {
  gradingId.value = a.id
  gradeLoading.value = true
  gradeError.value = ''
  gradeRows.value = []
  try {
    gradeRows.value = await listSubmissions(a.id)
    const init: Record<number, string> = {}
    for (const r of gradeRows.value) {
      // 初值优先用教师已给的分，其次空——**不用 draftScore 预填**。
      // 预填等于让 AI 的分变成默认值，教师多数只会微调，
      // 那就是"AI 在实际打分"了
      init[r.submissionId] = r.finalScore === null ? '' : String(r.finalScore)
    }
    scoreDraft.value = init
  } catch (e) {
    gradeError.value = errorText(e)
  } finally {
    gradeLoading.value = false
  }
}

function closeGrade(): void {
  gradingId.value = null
  gradeRows.value = []
  scoreDraft.value = {}
}

async function save(row: SubmissionRow): Promise<void> {
  const raw = (scoreDraft.value[row.submissionId] ?? '').trim()
  if (!raw) {
    error.value = '请填写分数（0–100）'
    return
  }
  const n = Number(raw)
  if (!Number.isFinite(n) || n < 0 || n > 100) {
    error.value = '分数必须是 0–100 的数字'
    return
  }
  savingId.value = row.submissionId
  error.value = ''
  try {
    await gradeSubmission(row.submissionId, n, row.draftComment || undefined)
    notice.value = `已给 ${row.studentName} 打 ${n} 分`
    if (gradingId.value) await openGrade({ id: gradingId.value } as AssignmentItem)
    await loadItems()
  } catch (e) {
    error.value = errorText(e)
  } finally {
    savingId.value = null
  }
}

async function revoke(row: SubmissionRow): Promise<void> {
  if (!window.confirm(`撤销对 ${row.studentName} 的批改？成绩会退回未批改。`)) return
  savingId.value = row.submissionId
  try {
    await gradeSubmission(row.submissionId, null)
    notice.value = `已撤销 ${row.studentName} 的成绩`
    if (gradingId.value) await openGrade({ id: gradingId.value } as AssignmentItem)
    await loadItems()
  } catch (e) {
    error.value = errorText(e)
  } finally {
    savingId.value = null
  }
}

// ---------------- 学生：提交 ----------------

const submitting = ref<number | null>(null)
const answerText = ref('')

function startSubmit(a: AssignmentItem): void {
  submitting.value = a.id
  answerText.value = ''
  error.value = ''
}

async function doSubmit(a: AssignmentItem): Promise<void> {
  const body = answerText.value.trim()
  if (!body) {
    error.value = '提交内容不能为空'
    return
  }
  try {
    await submitAssignment(a.id, body)
    submitting.value = null
    answerText.value = ''
    notice.value = `已提交《${a.title}》，等老师批改`
    await loadItems()
  } catch (e) {
    error.value = errorText(e)
  }
}

// ---------------- 展示 ----------------

function fmtDue(a: AssignmentItem): string {
  if (!a.hasDue) return '不限时'
  return a.dueAt.replace('T', ' ').slice(0, 16)
}

function statusLabel(a: AssignmentItem): string {
  if (a.teacher) {
    if (a.pendingCount > 0) return `待批 ${a.pendingCount}`
    if (a.submittedCount > 0) return '已批完'
    return '无人提交'
  }
  if (a.myStatus === 'GRADED') return '已批改'
  if (a.myStatus === 'SUBMITTED') return '待批改'
  return a.overdue ? '已截止未交' : '未提交'
}

function statusTone(a: AssignmentItem): 'ok' | 'warn' | 'bad' | 'idle' {
  if (a.teacher) {
    if (a.pendingCount > 0) return 'warn'
    if (a.submittedCount > 0) return 'ok'
    return 'idle'
  }
  if (a.myStatus === 'GRADED') return 'ok'
  if (a.myStatus === 'SUBMITTED') return 'warn'
  return a.overdue ? 'bad' : 'idle'
}
</script>

<template>
  <AppShell active="assignment">
    <div class="body">
      <header class="head">
        <div>
          <h1>作业</h1>
        </div>
        <div class="head-actions">
          <label v-if="courses.length > 1" class="select-wrap">
            <span class="sr-only">选择课程</span>
            <select v-model.number="courseId" class="select">
              <option v-for="c in courses" :key="c.id" :value="c.id">{{ c.name }}</option>
            </select>
          </label>
          <button
            v-if="isTeacher"
            type="button"
            class="btn primary"
            @click="showForm ? (showForm = false) : openForm()"
          >
            {{ showForm ? '取消' : '发布作业' }}
          </button>
        </div>
      </header>

      <p v-if="error" class="msg error" role="alert">{{ error }}</p>
      <p v-if="notice" class="msg ok" role="status">{{ notice }}</p>

      <!-- 教师：发布表单 -->
      <section v-if="showForm" class="panel form-panel">
        <h2 class="panel-title">发布新作业</h2>
        <label class="field">
          <span class="field-label">标题</span>
          <input v-model="form.title" type="text" maxlength="255" placeholder="例：实验二 银行家算法实现" />
        </label>
        <label class="field">
          <span class="field-label">要求（可选）</span>
          <textarea v-model="form.content" rows="4" placeholder="写清交付物、格式要求、评分点" />
        </label>
        <label class="field">
          <span class="field-label">截止时间（留空表示不限时）</span>
          <input v-model="form.dueLocal" type="datetime-local" />
        </label>
        <p v-if="formError" class="msg error" role="alert">{{ formError }}</p>
        <div class="form-act">
          <button type="button" class="btn primary" :disabled="creating" @click="submitForm">
            {{ creating ? '发布中…' : '确认发布' }}
          </button>
        </div>
      </section>

      <!-- 教师：待批改提示 -->
      <p v-if="isTeacher && totalPending > 0" class="pending-hint">
        有 <strong>{{ totalPending }}</strong> 份提交待你确认成绩。
      </p>

      <!-- 列表 -->
      <div class="list-head">
        <h2 class="panel-title">作业列表</h2>
        <label class="toggle">
          <input v-model="onlyOpen" type="checkbox" />
          <span>只看未截止</span>
        </label>
      </div>

      <p v-if="loading" class="empty">加载中…</p>
      <p v-else-if="!shown.length" class="empty">
        {{ onlyOpen ? '没有未截止的作业。' : '这门课还没有作业。' }}
        <template v-if="isTeacher">点右上角「发布作业」创建第一份。</template>
      </p>

      <ul v-else class="list">
        <li v-for="a in shown" :key="a.id" class="card">
          <div class="card-top">
            <div class="card-main">
              <h3 class="card-title">{{ a.title }}</h3>
              <p class="card-meta">
                <span :class="['due', { over: a.overdue }]">
                  截止 {{ fmtDue(a) }}
                  <template v-if="a.overdue">（已过）</template>
                </span>
                <template v-if="a.teacher">
                  · {{ a.submittedCount }}/{{ a.studentCount }} 人已交
                </template>
              </p>
            </div>
            <span class="badge" :class="statusTone(a)">{{ statusLabel(a) }}</span>
          </div>

          <p v-if="a.content" class="card-content">{{ a.content }}</p>

          <!-- 学生：成绩（只有教师确认过的才显示） -->
          <div v-if="!a.teacher && a.myStatus === 'GRADED'" class="score-box">
            <span class="score-num">{{ a.myFinalScore }}</span>
            <span class="score-unit">分</span>
            <span class="score-note">教师已确认</span>
          </div>

          <div class="card-act">
            <!-- 学生操作 -->
            <template v-if="!a.teacher">
              <button
                v-if="submitting !== a.id"
                type="button"
                class="btn small"
                :disabled="a.myStatus === 'GRADED'"
                @click="startSubmit(a)"
              >
                {{ a.myStatus === 'TODO' ? '提交作业' : '重新提交' }}
              </button>
            </template>
            <!-- 教师操作 -->
            <template v-else>
              <button
                type="button"
                class="btn small"
                :disabled="a.submittedCount === 0"
                @click="openGrade(a)"
              >
                批改（{{ a.submittedCount }}）
              </button>
              <button
                type="button"
                class="btn small danger"
                :disabled="deletingId === a.id"
                @click="askDelete(a)"
              >
                {{ deletingId === a.id ? '删除中…' : '删除' }}
              </button>
            </template>
          </div>

          <!-- 学生：提交框 -->
          <div v-if="submitting === a.id" class="submit-box">
            <textarea
              v-model="answerText"
              rows="5"
              placeholder="写下你的答案或思路。重新提交会覆盖上一次，旧评分作废。"
            />
            <div class="submit-act">
              <button type="button" class="btn primary small" @click="doSubmit(a)">提交</button>
              <button type="button" class="btn small ghost" @click="submitting = null">取消</button>
            </div>
          </div>
        </li>
      </ul>
    </div>

    <!-- 批改弹层 -->
    <Teleport to="body">
      <div v-if="gradingId" class="mask" role="presentation" @click.self="closeGrade">
        <section class="dialog" role="dialog" aria-modal="true" aria-labelledby="grade-title">
          <header class="dialog-head">
            <h2 id="grade-title">批改</h2>
            <button type="button" class="close" aria-label="关闭" @click="closeGrade">
              <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" aria-hidden="true">
                <path d="M6 6l12 12M18 6 6 18" />
              </svg>
            </button>
          </header>

          <div class="dialog-body">
            <p v-if="gradeLoading" class="empty">加载提交…</p>
            <p v-else-if="gradeError" class="msg error">{{ gradeError }}</p>
            <p v-else-if="!gradeRows.length" class="empty">还没有人提交。</p>

            <article v-for="r in gradeRows" :key="r.submissionId" class="sub-row">
              <header class="sub-head">
                <span class="sub-name">{{ r.studentName }}</span>
                <span class="sub-time">{{ r.submittedAt.replace('T', ' ').slice(0, 16) }}</span>
              </header>

              <pre class="sub-content">{{ r.content }}</pre>

              <!--
                AI 建议分与最终分视觉上必须分开。
                这里用虚线框 + 明确的"AI 建议""未确认"字样，
                不让它看起来像成绩。
              -->
              <div v-if="r.draftScore !== null" class="ai-hint">
                <span class="ai-label">AI 建议</span>
                <strong>{{ r.draftScore }}</strong> 分
                <span class="ai-warn">· 未确认，不是成绩</span>
                <p v-if="r.draftComment" class="ai-comment">{{ r.draftComment }}</p>
              </div>

              <div class="grade-act">
                <label class="grade-input">
                  <span class="sr-only">分数</span>
                  <input
                    v-model="scoreDraft[r.submissionId]"
                    type="number"
                    min="0"
                    max="100"
                    step="0.5"
                    placeholder="0–100"
                  />
                  <span class="grade-unit">分</span>
                </label>
                <button
                  type="button"
                  class="btn small primary"
                  :disabled="savingId === r.submissionId"
                  @click="save(r)"
                >
                  {{ r.teacherConfirmed ? '重新给分' : '确认成绩' }}
                </button>
                <button
                  v-if="r.teacherConfirmed"
                  type="button"
                  class="btn small ghost"
                  :disabled="savingId === r.submissionId"
                  @click="revoke(r)"
                >
                  撤销
                </button>
                <span v-if="r.teacherConfirmed" class="graded-tag">
                  已确认 {{ r.finalScore }} 分
                </span>
              </div>
            </article>
          </div>

          <footer class="dialog-foot">
            学生看到的只有「教师已确认」的分数。AI 建议分仅你可见。
            <button type="button" class="btn small" @click="closeGrade">关闭</button>
          </footer>
        </section>
      </div>
    </Teleport>
  </AppShell>
</template>

<style scoped>
.body {
  max-width: 980px;
  margin: 0 auto;
  padding: 30px 32px 64px;
}

.head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 18px;
}

.head h1 {
  font-size: 27px;
  margin: 0 0 8px;
  letter-spacing: -0.02em;
  color: var(--text);
}

.sub {
  margin: 0;
  font-size: 14px;
  color: var(--text-3);
  max-width: 62ch;
  line-height: 1.7;
}

.head-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex: 0 0 auto;
}

  .field input,
  .field textarea,
  .submit-box textarea,
  .grade-input input {
    padding: 7px 10px;
    border: 1px solid var(--line);
    border-radius: 8px;
    background: var(--surface);
    color: var(--text);
    font-size: 14px;
    font-family: inherit;
  }

  /* .select 不再参与上面的分组规则：那组用 background 简写会清掉
     main.css 统一 select 的 chevron 箭头。这里只补一个最小宽度。 */
  .select {
    min-width: 124px;
  }

.field textarea,
.submit-box textarea {
  resize: vertical;
  line-height: 1.7;
}

.btn {
  min-height: var(--ctl-h);
  padding: 0 var(--ctl-px);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 7px;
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
  background: var(--surface-2);
}

.btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.btn.primary {
  background: var(--accent, #4a4a8f);
  border-color: var(--accent, #4a4a8f);
  color: #fff;
}

.btn.primary:hover:not(:disabled) {
  filter: brightness(1.08);
}

.btn.small {
  padding: 5px 11px;
  font-size: 14.5px;
}

.btn.ghost {
  border-color: transparent;
  background: transparent;
  color: var(--text-3);
}

.btn.ghost:hover:not(:disabled) {
  color: var(--text);
  background: var(--surface-2);
}

.btn.danger {
  color: var(--danger);
}

.btn.danger:hover:not(:disabled) {
  background: #fdf2f0;
}

/* ---------- 表单 ---------- */
.panel {
  padding: 18px 20px 20px;
  border: 1px solid var(--line);
  border-radius: 12px;
  background: var(--surface);
  margin-bottom: 18px;
}

.panel-title {
  margin: 0 0 14px;
  font-size: 15.5px;
  color: var(--text);
}

.form-panel .panel-title {
  margin-bottom: 16px;
}

.field {
  display: block;
  margin-bottom: 14px;
}

.field-label {
  display: block;
  font-size: 14px;
  color: var(--text-3);
  margin-bottom: 6px;
}

.field input,
.field textarea {
  width: 100%;
  box-sizing: border-box;
}

.form-act {
  display: flex;
  justify-content: flex-end;
}

.pending-hint {
  padding: 10px 14px;
  border-radius: 10px;
  background: #fdf6e8;
  color: #8a5a00;
  font-size: 14px;
  margin: 0 0 16px;
}

.list-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 10px;
}

.list-head .panel-title {
  margin: 0;
}

.toggle {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 14.5px;
  color: var(--text-3);
  cursor: pointer;
}

/* ---------- 列表 ---------- */
.list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.card {
  padding: 16px 18px;
  border: 1px solid var(--line);
  border-radius: 12px;
  background: var(--surface);
}

.card-top {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
}

.card-title {
  margin: 0 0 6px;
  font-size: 15px;
  color: var(--text);
}

.card-meta {
  margin: 0;
  font-size: 14px;
  color: var(--text-3);
}

.due.over {
  color: var(--danger);
}

.badge {
  flex: 0 0 auto;
  padding: 3px 9px;
  border-radius: 11px;
  font-size: 11.5px;
  background: var(--surface-2);
  color: var(--text-3);
  white-space: nowrap;
}

.badge.ok {
  background: #e8f4ec;
  color: #2e7d4f;
}

.badge.warn {
  background: #fdf6e8;
  color: #8a5a00;
}

.badge.bad {
  background: #fdf2f0;
  color: var(--danger);
}

.card-content {
  margin: 10px 0 0;
  font-size: 14px;
  color: var(--text-2);
  line-height: 1.75;
  white-space: pre-wrap;
}

.score-box {
  display: flex;
  align-items: baseline;
  gap: 4px;
  margin-top: 12px;
  padding: 10px 14px;
  border-radius: 10px;
  background: #e8f4ec;
}

.score-num {
  font-size: 22px;
  font-weight: 600;
  color: #2e7d4f;
  font-variant-numeric: tabular-nums;
}

.score-unit {
  font-size: 14px;
  color: #2e7d4f;
}

.score-note {
  margin-left: 8px;
  font-size: 14px;
  color: #2e7d4f;
  opacity: 0.8;
}

.card-act {
  display: flex;
  gap: 8px;
  margin-top: 12px;
}

.submit-box {
  margin-top: 12px;
}

.submit-box textarea {
  width: 100%;
  box-sizing: border-box;
}

.submit-act {
  display: flex;
  gap: 8px;
  margin-top: 8px;
}

/* ---------- 弹层 ---------- */
.mask {
  position: fixed;
  inset: 0;
  background: rgba(20, 18, 32, 0.42);
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  z-index: 60;
}

.dialog {
  width: min(760px, 100%);
  max-height: calc(100vh - 48px);
  display: flex;
  flex-direction: column;
  border-radius: 14px;
  background: var(--surface);
  box-shadow: 0 20px 60px rgba(0, 0, 0, 0.22);
  overflow: hidden;
}

.dialog-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 14px 18px;
  border-bottom: 1px solid var(--line);
}

.dialog-head h2 {
  margin: 0;
  font-size: 16px;
  color: var(--text);
}

.close {
  border: none;
  background: transparent;
  color: var(--text-3);
  cursor: pointer;
  padding: 4px;
  line-height: 0;
}

.close:hover {
  color: var(--text);
}

.dialog-body {
  padding: 16px 18px;
  overflow-y: auto;
  flex: 1 1 auto;
}

.dialog-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 11px 18px;
  border-top: 1px solid var(--line);
  font-size: 14px;
  color: var(--text-3);
}

.sub-row {
  padding: 14px 0;
  border-top: 1px solid var(--line);
}

.sub-row:first-child {
  border-top: none;
  padding-top: 0;
}

.sub-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  margin-bottom: 8px;
}

.sub-name {
  font-size: 14.5px;
  color: var(--text);
}

.sub-time {
  font-size: 14px;
  color: var(--text-3);
}

.sub-content {
  margin: 0 0 10px;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--surface-2);
  font-family: inherit;
  font-size: 14px;
  line-height: 1.75;
  color: var(--text);
  white-space: pre-wrap;
  word-break: break-word;
}

/* AI 建议分：虚线框 + 警示色，绝不与成绩混淆 */
.ai-hint {
  margin-bottom: 10px;
  padding: 9px 12px;
  border: 1px dashed #d9b26a;
  border-radius: 8px;
  background: #fffbf0;
  font-size: 14.5px;
  color: #8a5a00;
}

.ai-label {
  font-weight: 600;
  margin-right: 4px;
}

.ai-warn {
  color: #b06a00;
  opacity: 0.85;
}

.ai-comment {
  margin: 6px 0 0;
  font-size: 14px;
  line-height: 1.7;
  opacity: 0.9;
}

.grade-act {
  display: flex;
  align-items: center;
  gap: 8px;
}

.grade-input {
  display: flex;
  align-items: center;
  gap: 4px;
}

.grade-input input {
  width: 88px;
  box-sizing: border-box;
}

.grade-unit {
  font-size: 14px;
  color: var(--text-3);
}

.graded-tag {
  margin-left: auto;
  font-size: 14px;
  color: #2e7d4f;
}

/* ---------- 状态 ---------- */
.empty {
  padding: 34px 22px;
  border: 1.5px dashed var(--line-strong);
  border-radius: 16px;
  background: linear-gradient(180deg, rgba(255, 255, 255, 0.86), rgba(246, 244, 253, 0.6));
  text-align: center;
  font-size: 14.5px;
  color: var(--text-2);
  line-height: 1.8;
}

.msg {
  padding: 9px 13px;
  border-radius: 8px;
  font-size: 14px;
  margin: 0 0 14px;
}

.msg.error {
  background: #fdf2f0;
  color: var(--danger);
}

.msg.ok {
  background: #e8f4ec;
  color: #2e7d4f;
}

.sr-only {
  position: absolute;
  width: 1px;
  height: 1px;
  overflow: hidden;
  clip: rect(0, 0, 0, 0);
  white-space: nowrap;
}

@media (max-width: 820px) {
  .body {
    padding: 20px 16px 48px;
  }
}
</style>
