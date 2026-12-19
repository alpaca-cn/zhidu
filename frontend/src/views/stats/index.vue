<script setup lang="ts">
/**
 * 班级学情（教师端）。
 *
 * <p>只做一件事：把「这门课谁学得动、谁卡在哪个知识点」讲清楚。
 *
 * 设计约束与错题本页一致（线上 2Mbps）：
 *   1. 不引 echarts，条形图纯 CSS，零额外体积
 *   2. 只用一次请求（/courses/{id}/stats 已经把学生列表和班级薄弱点一起返回）
 *   3. 不加载图片
 *
 * <b>分数怎么读</b>：后端把「自评 0.3 + 答题正确率 0.5 + 错题密度 0.2」加权成 0–100。
 * 页面必须把这件事写出来——一个说不出算法的分数，老师不会信，也不该信。
 */
import { computed, onMounted, ref, watch } from 'vue'
import AppShell from '@/components/AppShell.vue'
import { errorText } from '@/api/http'
import {
  getCourseStats,
  listCourses,
  type CourseBrief,
  type CourseStats,
  type StudentStats,
  type WeakPoint,
} from '@/api/course'

const courses = ref<CourseBrief[]>([])
const courseId = ref<number | null>(null)
const stats = ref<CourseStats | null>(null)
const loading = ref(false)
const error = ref('')

/** 排序：分数低的排前面——老师最该先看的是进度落后的学生。 */
type SortKey = 'score' | 'name' | 'wrong'
const sortKey = ref<SortKey>('score')

const canView = computed(() => {
  const c = courses.value.find((x) => x.id === courseId.value)
  return c ? c.role === 'TEACHER' : false
})

const students = computed<StudentStats[]>(() => {
  const list = stats.value?.students ? [...stats.value.students] : []
  if (sortKey.value === 'score') {
    // 分数低的排前面，但要排在"没数据"的后面：0 分的新生最该被关注，
    // 而"没数据"（知识点为 0 且没答过题）不是差，是还没开始
    list.sort((a, b) => {
      const aEmpty = a.knowledgePoints === 0 && a.quizTotal === 0
      const bEmpty = b.knowledgePoints === 0 && b.quizTotal === 0
      if (aEmpty !== bEmpty) return aEmpty ? 1 : -1
      return a.score - b.score
    })
  } else if (sortKey.value === 'name') {
    list.sort((a, b) => a.name.localeCompare(b.name, 'zh-Hans-CN'))
  } else {
    list.sort((a, b) => b.wrongTotal - a.wrongTotal)
  }
  return list
})

/** 只有教师角色的课才出现在下拉里（学生看不了学情）。 */
const teacherCourses = computed(() => courses.value.filter((c) => c.role === 'TEACHER'))

async function loadCourses(): Promise<void> {
  try {
    courses.value = await listCourses()
    const saved = Number(localStorage.getItem('zhidu_course_id') || 0)
    const mine = teacherCourses.value
    courseId.value =
      mine.find((c) => c.id === saved)?.id ?? mine[0]?.id ?? null
    if (courseId.value) await loadStats()
  } catch (e) {
    error.value = errorText(e)
  }
}

async function loadStats(): Promise<void> {
  const id = courseId.value
  if (!id) return
  loading.value = true
  error.value = ''
  try {
    stats.value = await getCourseStats(id)
  } catch (e) {
    error.value = errorText(e)
    stats.value = null
  } finally {
    loading.value = false
  }
}

watch(courseId, () => {
  if (courseId.value) {
    localStorage.setItem('zhidu_course_id', String(courseId.value))
    void loadStats()
  }
})

onMounted(loadCourses)

// ---------------- 展示辅助 ----------------

/** 分数着色：<60 红（薄弱）、60–79 黄（跟上）、>=80 绿（扎实）。 */
function scoreTone(v: number | null): 'bad' | 'warn' | 'ok' | 'none' {
  if (v === null) return 'none'
  if (v < 60) return 'bad'
  if (v < 80) return 'warn'
  return 'ok'
}

function fmtScore(v: number | null): string {
  return v === null ? '—' : v.toFixed(1)
}

function fmtPct(v: number | null): string {
  return v === null ? '未测' : `${Math.round(v * 100)}%`
}

/** 掌握度条：0–1 映射到百分比宽度。 */
function barWidth(v: number): string {
  return `${Math.max(2, Math.min(100, Math.round(v * 100)))}%`
}

/**
 * 薄弱点的 tooltip。
 *
 * 自评和展示值不一样时要说清楚，否则老师会疑惑"学生明明说会，怎么只有 60%"——
 * 那个差额正是错题打折，是这条数据最有价值的部分。
 */
function wrongHint(w: WeakPoint): string {
  const parts: string[] = []
  if (w.wrongCount) parts.push(`错过 ${w.wrongCount} 次`)
  if (w.selfMastery !== undefined && Math.abs(w.selfMastery - w.masteryScore) > 0.01) {
    parts.push(`自评 ${Math.round(w.selfMastery * 100)}%，按错题打折后 ${Math.round(w.masteryScore * 100)}%`)
  } else {
    parts.push(`掌握 ${Math.round(w.masteryScore * 100)}%`)
  }
  return parts.join(' · ')
}
</script>

<template>
  <AppShell active="stats">
    <div class="body">
      <header class="head">
        <div>
          <h1>班级学情</h1>
          <p class="sub">
            综合自评、答题正确率与错题密度折算的 0–100 分；分数低不代表笨，代表还没练到位。
          </p>
        </div>
        <div class="head-actions">
          <label v-if="teacherCourses.length > 1" class="select-wrap">
            <span class="sr-only">选择课程</span>
            <select v-model.number="courseId" class="select">
              <option v-for="c in teacherCourses" :key="c.id" :value="c.id">{{ c.name }}</option>
            </select>
          </label>
          <button type="button" class="btn" :disabled="loading || !courseId" @click="loadStats">
            {{ loading ? '刷新中…' : '刷新' }}
          </button>
        </div>
      </header>

      <p v-if="error" class="msg error" role="alert">{{ error }}</p>

      <p v-else-if="!loading && teacherCourses.length === 0" class="empty">
        你没有任教中的课程。学情只对课程教师开放——
        这是别人的学习数据，普通学生看不到全班的。
      </p>

      <template v-else-if="stats">
        <!-- 概览 -->
        <section class="cards">
          <div class="card">
            <span class="card-label">班级均分</span>
            <strong class="card-value" :class="scoreTone(stats.avgScore)">
              {{ fmtScore(stats.avgScore) }}
            </strong>
            <span class="card-hint">
              {{ stats.avgScore === null ? '还没有学情数据' : '只统计有学习记录的学生' }}
            </span>
          </div>
          <div class="card">
            <span class="card-label">学生人数</span>
            <strong class="card-value">{{ stats.studentCount }}</strong>
            <span class="card-hint">不含教师</span>
          </div>
          <div class="card wide">
            <span class="card-label">口径</span>
            <p class="card-note">{{ stats.note }}</p>
          </div>
        </section>

        <!-- 班级薄弱点 -->
        <section v-if="stats.weakPoints.length" class="panel">
          <h2 class="panel-title">班级共性薄弱点</h2>
          <p class="panel-sub">多个人卡在同一个知识点上，说明讲法或练习量需要调整。</p>
          <ul class="weak-list">
            <li v-for="w in stats.weakPoints" :key="w.knowledgePoint" class="weak-row">
              <div class="weak-head">
                <span class="weak-name">{{ w.knowledgePoint }}</span>
                <span class="weak-meta">
                  {{ w.studentCount }} 人卡住 · 平均掌握 {{ Math.round(w.masteryScore * 100) }}%
                </span>
              </div>
              <div class="bar" :title="wrongHint(w)" role="img" :aria-label="`平均掌握度 ${Math.round(w.masteryScore * 100)}%`">
                <span class="bar-fill" :style="{ width: barWidth(w.masteryScore) }" />
              </div>
            </li>
          </ul>
        </section>

        <!-- 学生列表 -->
        <section class="panel">
          <div class="panel-head">
            <div>
              <h2 class="panel-title">学生进度</h2>
              <p class="panel-sub">默认按分数升序——先看进度落后的。</p>
            </div>
            <div class="sort">
              <button
                type="button"
                class="sort-btn"
                :class="{ on: sortKey === 'score' }"
                @click="sortKey = 'score'"
              >
                按分数
              </button>
              <button
                type="button"
                class="sort-btn"
                :class="{ on: sortKey === 'wrong' }"
                @click="sortKey = 'wrong'"
              >
                按错题
              </button>
              <button
                type="button"
                class="sort-btn"
                :class="{ on: sortKey === 'name' }"
                @click="sortKey = 'name'"
              >
                按姓名
              </button>
            </div>
          </div>

          <p v-if="!students.length" class="empty">这门课还没有学生。</p>

          <ul v-else class="stu-list">
            <li v-for="s in students" :key="s.studentId" class="stu-row">
              <div class="stu-main">
                <span class="stu-name">{{ s.name }}</span>
                <span class="stu-meta">
                  知识点 {{ s.reviewedPoints }}/{{ s.knowledgePoints }}
                  · 答题 {{ s.quizTotal }} 题（{{ fmtPct(s.quizAccuracy) }}）
                  · 错 {{ s.wrongTotal }} 次
                </span>
              </div>
              <div class="stu-score" :class="scoreTone(s.score)">
                <strong>{{ fmtScore(s.score) }}</strong>
                <span class="stu-score-unit">分</span>
              </div>
              <div class="stu-weak" v-if="s.weakPoints.length">
                <span
                  class="chip"
                  v-for="w in s.weakPoints.slice(0, 3)"
                  :key="w.knowledgePoint"
                  :title="wrongHint(w)"
                >
                  {{ w.knowledgePoint }}<template v-if="w.wrongCount">（错{{ w.wrongCount }}次）</template>
                </span>
                <span v-if="s.weakPoints.length > 3" class="chip more">
                  +{{ s.weakPoints.length - 3 }}
                </span>
              </div>
              <p v-else class="stu-ok">暂无明显薄弱点</p>
            </li>
          </ul>
        </section>
      </template>

      <p v-else-if="loading" class="empty">正在统计…</p>
    </div>
  </AppShell>
</template>

<style scoped>
.body {
  max-width: 1040px;
  margin: 0 auto;
  padding: 30px 32px 64px;
}

.head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 20px;
}

.head h1 {
  font-size: 27px;
  margin: 0 0 8px;
  letter-spacing: -0.02em;
  color: var(--text);
}

.sub {
  margin: 0;
  font-size: 13px;
  color: var(--text-3);
  max-width: 60ch;
  line-height: 1.7;
}

.head-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex: 0 0 auto;
}

.select {
  padding: 7px 10px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--surface);
  color: var(--text);
  font-size: 13px;
  font-family: inherit;
}

.btn {
  padding: 7px 14px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--surface);
  color: var(--text);
  font-size: 13px;
  font-family: inherit;
  cursor: pointer;
}

.btn:hover:not(:disabled) {
  background: var(--surface-2);
}

.btn:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

/* ---------- 概览卡 ---------- */
.cards {
  display: grid;
  grid-template-columns: 160px 140px 1fr;
  gap: 12px;
  margin-bottom: 20px;
}

.card {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 16px 18px;
  border: 1px solid var(--line);
  border-radius: 12px;
  background: var(--surface);
}

.card-label {
  font-size: 11.5px;
  color: var(--text-3);
  letter-spacing: 0.02em;
}

.card-value {
  font-size: 28px;
  line-height: 1.1;
  font-variant-numeric: tabular-nums;
  color: var(--text);
}

.card-value.bad {
  color: var(--danger);
}
.card-value.warn {
  color: #b06a00;
}
.card-value.ok {
  color: #2e7d4f;
}
.card-value.none {
  color: var(--text-3);
}

.card-hint {
  font-size: 11.5px;
  color: var(--text-3);
}

.card-note {
  margin: 0;
  font-size: 12.5px;
  color: var(--text-2);
  line-height: 1.65;
}

/* ---------- 面板 ---------- */
.panel {
  padding: 18px 20px 20px;
  border: 1px solid var(--line);
  border-radius: 12px;
  background: var(--surface);
  margin-bottom: 18px;
}

.panel-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 6px;
}

.panel-title {
  margin: 0 0 5px;
  font-size: 15.5px;
  color: var(--text);
}

.panel-sub {
  margin: 0 0 14px;
  font-size: 12px;
  color: var(--text-3);
}

.sort {
  display: flex;
  gap: 4px;
  flex: 0 0 auto;
}

.sort-btn {
  padding: 4px 10px;
  border: 1px solid transparent;
  border-radius: 14px;
  background: transparent;
  color: var(--text-3);
  font-size: 12px;
  font-family: inherit;
  cursor: pointer;
}

.sort-btn:hover {
  color: var(--text);
}

.sort-btn.on {
  border-color: var(--line);
  background: var(--surface-2);
  color: var(--text);
}

/* ---------- 薄弱点 ---------- */
.weak-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.weak-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 5px;
}

.weak-name {
  font-size: 13px;
  color: var(--text);
}

.weak-meta {
  font-size: 11.5px;
  color: var(--text-3);
  flex: 0 0 auto;
}

.bar {
  height: 6px;
  border-radius: 3px;
  background: var(--surface-3);
  overflow: hidden;
}

.bar-fill {
  display: block;
  height: 100%;
  border-radius: 3px;
  background: linear-gradient(90deg, #c4562f, #d99a3c);
}

/* ---------- 学生列表 ---------- */
.stu-list {
  list-style: none;
  margin: 0;
  padding: 0;
}

.stu-row {
  display: grid;
  grid-template-columns: 1fr auto;
  gap: 6px 16px;
  padding: 13px 0;
  border-top: 1px solid var(--line);
  align-items: baseline;
}

.stu-row:first-child {
  border-top: none;
}

.stu-name {
  font-size: 13.5px;
  color: var(--text);
  margin-right: 8px;
}

.stu-meta {
  font-size: 11.5px;
  color: var(--text-3);
}

.stu-score {
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.stu-score strong {
  font-size: 18px;
}

.stu-score.bad strong {
  color: var(--danger);
}
.stu-score.warn strong {
  color: #b06a00;
}
.stu-score.ok strong {
  color: #2e7d4f;
}

.stu-score-unit {
  font-size: 11px;
  color: var(--text-3);
  margin-left: 2px;
}

.stu-weak {
  grid-column: 1 / -1;
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.chip {
  padding: 2px 8px;
  border-radius: 10px;
  background: var(--surface-2);
  color: var(--text-2);
  font-size: 11.5px;
}

.chip.more {
  color: var(--text-3);
}

.stu-ok {
  grid-column: 1 / -1;
  margin: 0;
  font-size: 11.5px;
  color: var(--text-3);
}

/* ---------- 状态 ---------- */
.empty {
  padding: 28px 20px;
  border: 1px dashed var(--line);
  border-radius: 12px;
  text-align: center;
  font-size: 13px;
  color: var(--text-3);
  line-height: 1.8;
}

.msg.error {
  padding: 10px 14px;
  border-radius: 8px;
  background: #fdf2f0;
  color: var(--danger);
  font-size: 13px;
}

.sr-only {
  position: absolute;
  width: 1px;
  height: 1px;
  overflow: hidden;
  clip: rect(0, 0, 0, 0);
  white-space: nowrap;
}

@media (max-width: 860px) {
  .body {
    padding: 20px 16px 48px;
  }
  .cards {
    grid-template-columns: 1fr 1fr;
  }
  .card.wide {
    grid-column: 1 / -1;
  }
}
</style>
