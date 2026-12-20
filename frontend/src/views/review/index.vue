<script setup lang="ts">
/**
 * 复习计划。归属：M2（何家劲）。
 *
 * 页面要回答四个问题，按这个顺序排：
 *   1. 我有哪些复习计划？（列表 + 新建）
 *   2. 这个计划怎么排的？（详情：按天，看得出哪天是回顾日）
 *   3. 今天该复习什么？（今日视图）
 *   4. 这条考点我掌握到什么程度？（改掌握度 / 跳过）
 *
 * 三个关键取舍，都写在代码里了：
 *
 * 1. **创建后必须轮询**。后端 POST 只落一条 GENERATING 记录就返回，
 *    抽取 + 排期在 task_queue 后台跑。不轮询页面就永远停在「生成中」。
 *
 * 2. **回顾日看后端字段，不自己按日期推算**。排期算法每 3 天插一个回顾日，
 *    但这是算法细节，前端按 dayIndex % 3 猜的话，算法一改就错。
 *
 * 3. **今日无安排不是错误**。接口返回 day: null —— 计划结束了、
 *    或今天落在空档期，都是正常状态。显示成"今天没有安排"而不是报错。
 */
import { computed, onMounted, onBeforeUnmount, ref } from 'vue'
import {
  createReviewPlan,
  deleteReviewPlan,
  getQuiz,
  getReviewPlan,
  listMistakes,
  listReviewPlans,
  regenerateQuiz,
  skipItem,
  submitAttempt,
  updateMastery,
  type AttemptResult,
  type PlanDetail,
  type PlanStatus,
  type QuizQuestion,
  type ReviewDay,
  type ReviewItem,
  type ReviewPlan,
} from '@/api/review'
import { listCourses, type CourseBrief } from '@/api/course'
import { errorText } from '@/api/http'
import AppShell from '@/components/AppShell.vue'

// ---------------- 课程 ----------------
const courses = ref<CourseBrief[]>([])
const courseId = ref<number | null>(null)

// ---------------- 计划列表 ----------------
const plans = ref<ReviewPlan[]>([])
const loadingPlans = ref(false)

// ---------------- 新建计划 ----------------
const showCreate = ref(false)
const form = ref({
  title: '',
  days: 6,
  dailyMinutes: 60,
  scopeText: '',
})
const creating = ref(false)
const createError = ref('')

/**
 * 生成中的计划 id 集合。
 *
 * 用 Set 而不是单个 ref：可能同时创建两个计划，
 * 也可能一个计划在轮询时用户又点了一次新建。
 */
const generatingIds = ref<Set<number>>(new Set())

// ---------------- 当前选中的计划 ----------------
const currentPlanId = ref<number | null>(null)
const detail = ref<PlanDetail | null>(null)
const loadingDetail = ref(false)
const detailError = ref('')

/** 展开的日期（默认展开今天那天） */
const expandedDayId = ref<number | null>(null)

// ---------------- 今日视图 ----------------
const todayView = ref(false)

// ---------------- 操作状态 ----------------
const savingItemId = ref<number | null>(null)
const actionError = ref('')
const notice = ref('')

// ---------------- 错题 ------------
const mistakeCount = ref(0)

// ---------------- 自测做题 ----------------
/**
 * 做题面板。
 *
 * 这是 2026-12-19 补的：错题本空态一直写着「去今日复习做几道题」，
 * 但复习页此前只能改掌握度，一道题都做不了——闭环断了。
 *
 * 两条设计取舍：
 *   1. **答案只来自提交响应**。取题接口不下发 answer，
 *      前端也不去猜，选完点提交才拿到对错与解析。
 *   2. **做完不立刻刷新掌握度**。学生可能连选几题，每题都刷新列表会跳。
 *      改成"交卷后汇总提示"，让学生自己决定要不要调掌握度。
 */
const quizOpen = ref(false)
/** 当前做题范围：null = 整个计划，数字 = 某一天 */
const quizDayId = ref<number | null>(null)
const quizQuestions = ref<QuizQuestion[]>([])
const quizLoading = ref(false)
const quizError = ref('')
const quizNote = ref('')
/** 每题已选的选项下标；未答为 null */
const quizPicked = ref<Record<number, number | null>>({})
/** 已提交的判分结果，key = questionId */
const quizResults = ref<Record<number, AttemptResult>>({})
const quizSubmitting = ref<number | null>(null)
/** 交卷后的汇总 */
const quizSummary = ref('')

/** 当前这道题的下标（从 0 开始）。做题是串行的，一题一题来。 */
const quizIndex = ref(0)

const currentQuestion = computed<QuizQuestion | null>(
  () => quizQuestions.value[quizIndex.value] ?? null,
)

const currentResult = computed<AttemptResult | null>(() => {
  const q = currentQuestion.value
  return q ? quizResults.value[q.id] ?? null : null
})

const currentPick = computed<number | null>(() => {
  const q = currentQuestion.value
  return q ? quizPicked.value[q.id] ?? null : null
})

/** 已答对几道 */
const quizCorrectCount = computed(
  () => Object.values(quizResults.value).filter((r) => r.correct).length,
)

let pollTimer: number | null = null
/** 轮询次数上限。2 分钟还没好就判超时，让用户自己重试。 */
let pollTicks = 0
const POLL_INTERVAL_MS = 2000
const POLL_MAX_TICKS = 60

// ================================================================
// 加载
// ================================================================

async function loadCourses(): Promise<void> {
  courses.value = await listCourses()
  if (!courseId.value && courses.value.length) {
    courseId.value = courses.value[0].id
  }
}

async function loadPlans(): Promise<void> {
  if (!courseId.value) return
  loadingPlans.value = true
  try {
    plans.value = await listReviewPlans(courseId.value)
    // 列表里如果有 GENERATING 的，说明是上次没轮询完或刷新了页面
    // —— 恢复轮询，否则那条计划会一直卡在生成中
    const pending = plans.value.filter((p) => p.status === 'GENERATING')
    if (pending.length) {
      for (const p of pending) generatingIds.value.add(p.id)
      schedulePoll(pending[0].id)
    }

    // 自动选中第一个可用计划。
    //
    // 不这么做的话，进页面只看到一排计划卡片、右侧详情区一片空白，
    // 用户得先点一下才知道有内容——多一步没必要的操作。
    // 优先选 READY 的第一个（正在生成或失败的没有内容可看）。
    if (!currentPlanId.value && plans.value.length) {
      const first = plans.value.find((p) => p.status === 'READY') ?? plans.value[0]
      await openPlan(first.id)
    }
  } catch (e) {
    actionError.value = errorText(e)
  } finally {
    loadingPlans.value = false
  }
}

async function loadDetail(planId: number): Promise<void> {
  loadingDetail.value = true
  detailError.value = ''
  try {
    detail.value = await getReviewPlan(planId)
    // 默认展开今天那天；今天没安排就展开第一天
    if (expandedDayId.value == null && detail.value.dayList.length) {
      const today = new Date().toISOString().slice(0, 10)
      const hit = detail.value.dayList.find((d) => d.studyDate === today)
      expandedDayId.value = (hit ?? detail.value.dayList[0]).dayId
    }
  } catch (e) {
    detailError.value = errorText(e)
  } finally {
    loadingDetail.value = false
  }
}

  async function loadMistakeCount(): Promise<void> {
  if (!courseId.value) return
  try {
    const list = await listMistakes(courseId.value)
    mistakeCount.value = list.length
  } catch {
    // 错题数只是附加信息，取不到不影响主流程
    mistakeCount.value = 0
    }
  }

  /**
   * 切换课程：先把上一门课的残留状态清干净再加载新课程的计划。
   *
   * 原来这里只调了 loadPlans()：旧计划的详情（currentPlanId / detail）、
   * 生成中轮询、错题计数都还是上一门课的——列表换成了新课程，右边却
   * 还挂着旧课程的考点，看起来像"切了没生效 / 串课了"。
   */
    async function onCourseChange(): Promise<void> {
      stopPoll()
      generatingIds.value.clear()
      currentPlanId.value = null
      detail.value = null
      expandedDayId.value = null
      quizOpen.value = false
      quizDayId.value = null
      quizQuestions.value = []
      quizPicked.value = {}
      quizResults.value = {}
      quizSummary.value = ''
      quizIndex.value = 0
      plans.value = []
      mistakeCount.value = 0
      await Promise.all([loadPlans(), loadMistakeCount()])
    }

// ================================================================
// 轮询生成状态
// ================================================================

/**
 * 轮询某个计划，直到 READY 或 FAILED。
 *
 * 只轮询「当前正在生成」的计划，且同一时间只有一个定时器——
 * 否则多点几次新建会起多个定时器，把后端打爆。
 */
function schedulePoll(planId: number): void {
  stopPoll()
  pollTicks = 0
  tick(planId)
}

function tick(planId: number): void {
  pollTimer = window.setTimeout(async () => {
    pollTicks += 1
    try {
      const p = await getReviewPlan(planId)
      // 同步更新列表里的那条，省得整页刷新
      const idx = plans.value.findIndex((x) => x.id === planId)
      if (idx >= 0) {
        plans.value[idx] = {
          ...plans.value[idx],
          status: p.status,
          errorMsg: p.errorMsg,
        }
      }

      if (p.status === 'READY') {
        generatingIds.value.delete(planId)
        stopPoll()
        notice.value = `「${p.title}」已生成完毕`
        // 如果用户正停在这个计划上，顺手刷新详情
        if (currentPlanId.value === planId) {
          await loadDetail(planId)
        }
        return
      }

      if (p.status === 'FAILED') {
        generatingIds.value.delete(planId)
        stopPoll()
        actionError.value = `生成失败：${p.errorMsg || '未知原因'}`
        return
      }

      // 还在 GENERATING
      if (pollTicks >= POLL_MAX_TICKS) {
        generatingIds.value.delete(planId)
        stopPoll()
        actionError.value = '生成超时（2 分钟）。可能是资料不足或后台任务积压，可以删掉重建。'
        return
      }
      tick(planId)
    } catch {
      // 轮询失败不打扰用户，下一次再试；超过上限才报错
      if (pollTicks >= POLL_MAX_TICKS) {
        generatingIds.value.delete(planId)
        stopPoll()
      } else {
        tick(planId)
      }
    }
  }, POLL_INTERVAL_MS)
}

function stopPoll(): void {
  if (pollTimer !== null) {
    window.clearTimeout(pollTimer)
    pollTimer = null
  }
}

// ================================================================
// 新建计划
// ================================================================

  async function submitCreate(): Promise<void> {
    // 没有课程时不能静默 return——用户点了「开始生成」却什么都没发生，
    // 会以为按钮坏了。明确告诉他为什么。
    if (!courseId.value) {
      createError.value = '还没有选择课程：请先到「知识库」加入或创建一门课程，或等待公共资料库加载完成。'
      return
    }
    createError.value = ''
    creating.value = true
  try {
    const scope = form.value.scopeText
      .split(/[,，\n]/)
      .map((s) => s.trim())
      .filter(Boolean)

    const r = await createReviewPlan({
      courseId: courseId.value,
      days: form.value.days,
      dailyMinutes: form.value.dailyMinutes,
      title: form.value.title.trim() || undefined,
      scope: scope.length ? scope : undefined,
    })

    // 立刻把这条占位放进列表，让用户看到"正在生成"
    plans.value.unshift({
      id: r.planId,
      courseId: courseId.value,
      title: form.value.title.trim() || `复习计划 · ${form.value.days} 天`,
      startDate: new Date().toISOString().slice(0, 10),
      days: form.value.days,
      dailyMinutes: form.value.dailyMinutes,
      status: r.status,
      errorMsg: null,
      createdAt: new Date().toISOString(),
    })

    generatingIds.value.add(r.planId)
    showCreate.value = false
    form.value = { title: '', days: 6, dailyMinutes: 60, scopeText: '' }
    currentPlanId.value = r.planId

    // 关键：立刻开始轮询
    schedulePoll(r.planId)
  } catch (e) {
    createError.value = errorText(e)
  } finally {
    creating.value = false
  }
}

// ================================================================
// 打开 / 删除计划
// ================================================================

async function openPlan(planId: number): Promise<void> {
  currentPlanId.value = planId
  todayView.value = false
  expandedDayId.value = null
  await loadDetail(planId)
}

async function removePlan(plan: ReviewPlan): Promise<void> {
  if (!confirm(`删除「${plan.title}」？复习记录会一起删掉，不可恢复。`)) return
  try {
    await deleteReviewPlan(plan.id)
    plans.value = plans.value.filter((p) => p.id !== plan.id)
    if (currentPlanId.value === plan.id) {
      currentPlanId.value = null
      detail.value = null
    }
    notice.value = '已删除'
  } catch (e) {
    actionError.value = errorText(e)
  }
}

// ================================================================
// 复习项操作
// ================================================================

async function setMastery(item: ReviewItem, mastery: number): Promise<void> {
  savingItemId.value = item.itemId
  actionError.value = ''
  try {
    await updateMastery(item.itemId, mastery)
    // 本地就地更新，不整页重拉——重拉会让滚动的列表跳回顶部
    item.mastery = mastery
    if (mastery > 0) item.status = 'DONE'
  } catch (e) {
    actionError.value = errorText(e)
  } finally {
    savingItemId.value = null
  }
}

async function doSkip(item: ReviewItem): Promise<void> {
  savingItemId.value = item.itemId
  actionError.value = ''
  try {
    await skipItem(item.itemId)
    item.status = 'SKIPPED'
  } catch (e) {
    actionError.value = errorText(e)
  } finally {
    savingItemId.value = null
  }
}

// ================================================================
// 自测做题
// ================================================================

/**
 * 打开做题面板并取题。
 *
 * @param dayId 只做某一天的题；不传做整个计划的
 */
async function openQuiz(dayId: number | null = null): Promise<void> {
  quizOpen.value = true
  quizDayId.value = dayId
  quizQuestions.value = []
  quizPicked.value = {}
  quizResults.value = {}
  quizSummary.value = ''
  quizIndex.value = 0
  quizError.value = ''
  quizNote.value = ''
  await loadQuiz()
}

async function loadQuiz(): Promise<void> {
  if (!currentPlanId.value) return
  quizLoading.value = true
  quizError.value = ''
  try {
    const set = await getQuiz(currentPlanId.value, quizDayId.value ?? undefined, 10)
    quizQuestions.value = set.questions || []
    quizNote.value = set.note || ''
    if (!quizQuestions.value.length) {
      quizIndex.value = 0
    }
  } catch (e) {
    quizError.value = errorText(e)
  } finally {
    quizLoading.value = false
  }
}

/** 换一批：后端会再补一道同类题（每考点封顶 5 道），已做的判分清空重来。 */
async function doRegenerate(): Promise<void> {
  if (!currentPlanId.value) return
  quizLoading.value = true
  quizError.value = ''
  try {
    const set = await regenerateQuiz(currentPlanId.value, quizDayId.value ?? undefined)
    quizQuestions.value = set.questions || []
    quizNote.value = set.note || ''
    quizPicked.value = {}
    quizResults.value = {}
    quizSummary.value = ''
    quizIndex.value = 0
  } catch (e) {
    quizError.value = errorText(e)
  } finally {
    quizLoading.value = false
  }
}

function pickOption(q: QuizQuestion, idx: number): void {
  // 已提交的题不能再改答案——判分已写库，改选项会让界面和库里不一致
  if (quizResults.value[q.id]) return
  quizPicked.value[q.id] = idx
}

async function submitCurrent(): Promise<void> {
  const q = currentQuestion.value
  const picked = currentPick.value
  if (!q || picked === null || picked === undefined) return

  quizSubmitting.value = q.id
  quizError.value = ''
  try {
    const r = await submitAttempt(q.id, picked)
    quizResults.value[q.id] = r

    // 答错会进错题本：本地把计数 +1，让顶部的提示立刻反映，
    // 不必为了一个数字整页刷新
    if (!r.correct) mistakeCount.value += 1
  } catch (e) {
    quizError.value = errorText(e)
  } finally {
    quizSubmitting.value = null
  }
}

/** 下一题 / 交卷。最后一题提交后给汇总。 */
function nextQuestion(): void {
  if (quizIndex.value < quizQuestions.value.length - 1) {
    quizIndex.value += 1
    return
  }
  // 最后一题：统计已答与答对
  const answered = quizQuestions.value.filter((q) => quizResults.value[q.id]).length
  if (answered === 0) {
    quizSummary.value = '还没答任何一题'
    return
  }
  quizSummary.value = `本轮做完 ${answered} 道，答对 ${quizCorrectCount.value} 道。`
  if (answered < quizQuestions.value.length) {
    quizSummary.value += ` 还有 ${quizQuestions.value.length - answered} 道没做。`
  }
}

function closeQuiz(): void {
  quizOpen.value = false
  quizQuestions.value = []
  quizPicked.value = {}
  quizResults.value = {}
  quizSummary.value = ''
  quizIndex.value = 0
}

/** 选项前缀：A. B. C. D. */
function optionLabel(idx: number): string {
  return String.fromCharCode(65 + idx)
}

// ================================================================
// 派生数据
// ================================================================

/** 今日那天（用字符串比较，避开时区问题） */
function todayStr(): string {
  const d = new Date()
  const m = String(d.getMonth() + 1).padStart(2, '0')
  const day = String(d.getDate()).padStart(2, '0')
  return `${d.getFullYear()}-${m}-${day}`
}

const todayDay = computed<ReviewDay | null>(() => {
  if (!detail.value) return null
  const t = todayStr()
  return detail.value.dayList.find((d) => d.studyDate === t) ?? null
})

/** 有几天已完成（当天所有考点都 DONE 或 SKIPPED） */
function dayDone(day: ReviewDay): boolean {
  if (!day.items.length) return false
  return day.items.every((i) => i.status === 'DONE' || i.status === 'SKIPPED')
}

/** 当天完成进度（已处理 / 总数） */
function dayProgress(day: ReviewDay): { done: number; total: number } {
  return {
    done: day.items.filter((i) => i.status === 'DONE' || i.status === 'SKIPPED').length,
    total: day.items.length,
  }
}

const planProgress = computed(() => {
  if (!detail.value) return { doneDays: 0, totalDays: 0 }
  const total = detail.value.dayList.length
  const done = detail.value.dayList.filter(dayDone).length
  return { doneDays: done, totalDays: total }
})

const statusText: Record<PlanStatus, string> = {
  GENERATING: '生成中',
  READY: '可用',
  FAILED: '生成失败',
}

const masteryLabel = ['未掌握', '模糊', '大概懂', '熟练']

function fmtDate(s: string): string {
  // yyyy-MM-dd → M月D日
  const [, m, d] = s.split('-')
  return `${Number(m)}月${Number(d)}日`
}

function weekday(s: string): string {
  const names = ['周日', '周一', '周二', '周三', '周四', '周五', '周六']
  const [y, m, d] = s.split('-').map(Number)
  return names[new Date(y, m - 1, d).getDay()]
}

// ================================================================
// 生命周期
// ================================================================

onMounted(async () => {
  try {
    await loadCourses()
    if (courseId.value) {
      await Promise.all([loadPlans(), loadMistakeCount()])
    }
  } catch (e) {
    actionError.value = errorText(e)
  }
})

onBeforeUnmount(stopPoll)
</script>

<template>
  <AppShell active="review">
    <main class="body">
      <!-- 课程选择 -->
      <div class="course-bar" v-if="courses.length">
        <label>课程</label>
          <select v-model.number="courseId" @change="onCourseChange()">
          <option v-for="c in courses" :key="c.id" :value="c.id">{{ c.name }}</option>
        </select>
        <span class="hint" v-if="mistakeCount > 0">
          错题本有 {{ mistakeCount }} 条
        </span>
      </div>

      <div class="head">
        <div>
          <h1>复习计划</h1>
        </div>
        <div class="head-actions">
          <button class="btn primary" @click="showCreate = !showCreate">
            {{ showCreate ? '取消' : '+ 新建计划' }}
          </button>
        </div>
      </div>

      <!-- 提示区 -->
      <div class="banner error" v-if="actionError">
        {{ actionError }}
        <button class="banner-close" @click="actionError = ''">×</button>
      </div>
      <div class="banner ok" v-if="notice">
        {{ notice }}
        <button class="banner-close" @click="notice = ''">×</button>
      </div>

      <!-- 新建表单 -->
      <section class="card form" v-if="showCreate">
        <h2>新建复习计划</h2>
        <div class="field-row">
          <div class="field">
            <label>标题（可空，自动生成）</label>
            <input v-model="form.title" placeholder="期末冲刺" />
          </div>
          <div class="field narrow">
            <label>天数</label>
            <input v-model.number="form.days" type="number" min="1" max="30" />
          </div>
          <div class="field narrow">
            <label>每天分钟</label>
            <input v-model.number="form.dailyMinutes" type="number" min="10" max="240" step="10" />
          </div>
        </div>
        <div class="field">
          <label>限定章节（可空，逗号或换行分隔）</label>
          <textarea
            v-model="form.scopeText"
            rows="2"
            placeholder="第3章, 第4章&#10;留空则从整门课的考点里抽"
          ></textarea>
        </div>
        <div class="form-foot">
          <span class="form-error" v-if="createError">{{ createError }}</span>
          <button class="btn primary" :disabled="creating" @click="submitCreate">
            {{ creating ? '提交中…' : '开始生成' }}
          </button>
        </div>
      </section>

        <!-- 计划列表 -->
        <section class="plans">
          <p class="empty" v-if="!courses.length && !loadingPlans">
            你还没有加入任何课程。请先到「知识库」加入课程（或使用公共资料库），再来创建复习计划。
          </p>
          <p class="empty" v-else-if="loadingPlans">加载中…</p>
          <p class="empty" v-else-if="!plans.length">
            还没有复习计划。点右上角「新建计划」开始。
          </p>
        <article
          v-for="p in plans"
          :key="p.id"
          class="plan"
          :class="{ active: currentPlanId === p.id }"
          @click="openPlan(p.id)"
        >
          <div class="plan-main">
            <div class="plan-title">
              {{ p.title }}
              <span class="badge" :class="p.status.toLowerCase()">{{ statusText[p.status] }}</span>
            </div>
            <div class="plan-meta">
              {{ p.days }} 天 · 每天 {{ p.dailyMinutes }} 分钟 · 起始 {{ fmtDate(p.startDate) }}
            </div>
            <div class="plan-err" v-if="p.status === 'FAILED' && p.errorMsg">
              {{ p.errorMsg }}
            </div>
          </div>
          <div class="plan-actions">
            <span class="spinner" v-if="generatingIds.has(p.id)"></span>
            <button class="btn tiny danger" @click.stop="removePlan(p)">删除</button>
          </div>
        </article>
      </section>

      <!-- 计划详情 -->
      <section class="detail" v-if="currentPlanId && detail">
        <div class="detail-head">
          <div>
            <h2>
              {{ detail.title }}
              <span class="badge" :class="detail.status.toLowerCase()">
                {{ statusText[detail.status] }}
              </span>
            </h2>
            <p class="detail-sub">
              共 {{ detail.dayCount }} 天 · 每天 {{ detail.dailyMinutes }} 分钟 · 已完成
              {{ planProgress.doneDays }}/{{ planProgress.totalDays }} 天
            </p>
          </div>
          <div class="view-switch">
            <button
              class="btn tiny"
              :class="{ on: !todayView }"
              @click="todayView = false"
            >
              全部
            </button>
            <button
              class="btn tiny"
              :class="{ on: todayView }"
              @click="todayView = true"
            >
              今天
            </button>
            <!-- 做题入口：只有计划可用时才给点，生成中没题可做 -->
            <button
              class="btn tiny primary"
              v-if="detail.status === 'READY'"
              @click="openQuiz(todayView && todayDay ? todayDay.dayId : null)"
            >
              做自测题
            </button>
          </div>
        </div>

        <p class="empty" v-if="loadingDetail">加载中…</p>
        <p class="empty error-text" v-else-if="detailError">{{ detailError }}</p>

        <!-- 仍在生成 -->
        <div class="generating-box" v-else-if="detail.status === 'GENERATING'">
          <span class="spinner big"></span>
          <div>
            <p>正在抽取考点并排期…</p>
            <p class="muted">完成后会自动显示安排，不用手动刷新。</p>
          </div>
        </div>

        <!-- 生成失败 -->
        <div class="banner error" v-else-if="detail.status === 'FAILED'">
          生成失败：{{ detail.errorMsg || '未知原因' }}。可以删掉后重建，
          或检查这门课是否有已向量化的资料。
        </div>

        <!-- 今日视图 -->
        <template v-else-if="todayView">
          <p class="empty" v-if="!todayDay">
            今天没有安排 —— 计划可能已经结束，或今天落在回顾日之外的间隔期。
            这不是错误。
          </p>
          <article class="day" v-else>
            <header class="day-head">
              <div>
                <span class="day-index">第 {{ todayDay.dayIndex }} 天</span>
                <span class="day-date">{{ fmtDate(todayDay.studyDate) }} {{ weekday(todayDay.studyDate) }}</span>
                <span class="tag review" v-if="todayDay.reviewDay">回顾日</span>
              </div>
              <span class="day-min">{{ todayDay.totalMinutes }} 分钟</span>
            </header>
            <p class="day-goal" v-if="todayDay.goal">{{ todayDay.goal }}</p>
            <ul class="items">
              <li v-for="it in todayDay.items" :key="it.itemId" class="item">
                <div class="item-main">
                  <div class="item-kp">
                    {{ it.knowledgePoint }}
                    <span class="tag done" v-if="it.status === 'DONE'">已掌握</span>
                    <span class="tag skip" v-else-if="it.status === 'SKIPPED'">已跳过</span>
                  </div>
                  <p class="item-sum" v-if="it.summary">{{ it.summary }}</p>
                  <p class="item-evi" v-if="it.evidence">出处：{{ it.evidence }}</p>
                </div>
                <div class="item-actions">
                  <span class="item-est">{{ it.estMinutes }} 分钟</span>
                  <div class="mastery">
                    <button
                      v-for="(label, lv) in masteryLabel"
                      :key="lv"
                      class="m-btn"
                      :class="{ on: it.mastery === lv }"
                      :disabled="savingItemId === it.itemId"
                      :title="label"
                      @click="setMastery(it, lv)"
                    >
                      {{ lv }}
                    </button>
                  </div>
                  <button
                    class="btn tiny"
                    :disabled="savingItemId === it.itemId"
                    @click="doSkip(it)"
                  >
                    跳过
                  </button>
                </div>
              </li>
            </ul>
          </article>
        </template>

        <!-- 全部视图 -->
        <template v-else>
          <article
            v-for="day in detail.dayList"
            :key="day.dayId"
            class="day"
            :class="{ collapsed: expandedDayId !== day.dayId }"
          >
            <header class="day-head clickable" @click="expandedDayId = expandedDayId === day.dayId ? null : day.dayId">
              <div>
                <span class="chev">{{ expandedDayId === day.dayId ? '▾' : '▸' }}</span>
                <span class="day-index">第 {{ day.dayIndex }} 天</span>
                <span class="day-date">{{ fmtDate(day.studyDate) }} {{ weekday(day.studyDate) }}</span>
                <span class="tag review" v-if="day.reviewDay">回顾日</span>
                <span class="tag done" v-if="dayDone(day)">已完成</span>
              </div>
              <div class="day-right">
                <span class="day-prog">{{ dayProgress(day).done }}/{{ dayProgress(day).total }}</span>
                <span class="day-min">{{ day.totalMinutes }} 分钟</span>
              </div>
            </header>

            <template v-if="expandedDayId === day.dayId">
              <p class="day-goal" v-if="day.goal">{{ day.goal }}</p>
              <p class="empty small" v-if="!day.items.length">这一天没有安排考点。</p>
              <ul class="items">
                <li v-for="it in day.items" :key="it.itemId" class="item">
                  <div class="item-main">
                    <div class="item-kp">
                      {{ it.knowledgePoint }}
                      <span class="tag done" v-if="it.status === 'DONE'">已掌握</span>
                      <span class="tag skip" v-else-if="it.status === 'SKIPPED'">已跳过</span>
                    </div>
                    <p class="item-sum" v-if="it.summary">{{ it.summary }}</p>
                    <p class="item-evi" v-if="it.evidence">出处：{{ it.evidence }}</p>
                  </div>
                  <div class="item-actions">
                    <span class="item-est">{{ it.estMinutes }} 分钟</span>
                    <div class="mastery">
                      <button
                        v-for="(label, lv) in masteryLabel"
                        :key="lv"
                        class="m-btn"
                        :class="{ on: it.mastery === lv }"
                        :disabled="savingItemId === it.itemId"
                        :title="label"
                        @click="setMastery(it, lv)"
                      >
                        {{ lv }}
                      </button>
                    </div>
                    <button
                      class="btn tiny"
                      :disabled="savingItemId === it.itemId"
                      @click="doSkip(it)"
                    >
                      跳过
                    </button>
                  </div>
                </li>
              </ul>
            </template>
          </article>
        </template>
      </section>
    </main>

    <!-- ============ 自测做题面板 ============ -->
    <div v-if="quizOpen" class="quiz-mask" @click.self="closeQuiz">
      <section class="quiz-dialog" role="dialog" aria-labelledby="quiz-title">
        <header class="quiz-head">
          <div>
            <h2 id="quiz-title">自测</h2>
            <p class="quiz-sub">
              <template v-if="quizQuestions.length">
                第 {{ quizIndex + 1 }} / {{ quizQuestions.length }} 题
                <template v-if="quizCorrectCount"> · 已答对 {{ quizCorrectCount }}</template>
              </template>
              <template v-else>题目从你的复习考点里生成</template>
            </p>
          </div>
          <button class="quiz-close" @click="closeQuiz" aria-label="关闭">×</button>
        </header>

        <div class="quiz-body">
          <p class="empty" v-if="quizLoading">正在取题…</p>

          <div class="banner error" v-else-if="quizError">
            {{ quizError }}
            <button class="banner-close" @click="quizError = ''">×</button>
          </div>

          <!-- 没题 -->
          <div class="quiz-empty" v-else-if="!quizQuestions.length">
            <p class="empty">这套计划暂时出不了题。</p>
            <p class="quiz-note" v-if="quizNote">{{ quizNote }}</p>
            <div class="quiz-foot">
              <button class="btn tiny" @click="doRegenerate">再试一次</button>
            </div>
          </div>

          <!-- 有题：一次一题 -->
          <template v-else>
            <article class="q-card" v-if="currentQuestion">
              <div class="q-meta">
                <span class="tag kp">{{ currentQuestion.knowledgePoint || '考点' }}</span>
                <span class="q-diff" v-if="currentQuestion.difficulty === 'HARD'">较难</span>
                <span class="q-diff" v-else-if="currentQuestion.difficulty === 'EASY'">简单</span>
              </div>

              <p class="q-stem">{{ currentQuestion.stem }}</p>

              <ul class="q-options">
                <li v-for="(opt, i) in currentQuestion.options" :key="i">
                  <button
                    class="q-opt"
                    :class="{
                      picked: currentPick === i,
                      right: currentResult && currentResult.answer === i,
                      wrong:
                        currentResult && currentResult.chosen === i && !currentResult.correct,
                    }"
                    :disabled="!!currentResult"
                    @click="pickOption(currentQuestion, i)"
                  >
                    <span class="q-opt-label">{{ optionLabel(i) }}</span>
                    <span class="q-opt-text">{{ opt }}</span>
                  </button>
                </li>
              </ul>

              <!-- 判分反馈 -->
              <div class="q-feedback" v-if="currentResult" :class="{ ok: currentResult.correct }">
                <p class="q-verdict">
                  {{ currentResult.correct ? '答对了' : '答错了' }}
                  <span class="q-answer">
                    正确答案：{{ optionLabel(currentResult.answer) }}.
                    {{ currentResult.options[currentResult.answer] }}
                  </span>
                </p>
                <p class="q-expl" v-if="currentResult.explanation">{{ currentResult.explanation }}</p>
                <p class="q-hint" v-if="currentResult.hint">{{ currentResult.hint }}</p>
              </div>

              <div class="quiz-foot">
                <span class="quiz-note" v-if="quizNote && quizIndex === 0">{{ quizNote }}</span>
                <button
                  v-if="!currentResult"
                  class="btn primary"
                  :disabled="currentPick === null || quizSubmitting === currentQuestion.id"
                  @click="submitCurrent"
                >
                  {{ quizSubmitting === currentQuestion.id ? '判分中…' : '提交答案' }}
                </button>
                <button
                  v-else
                  class="btn primary"
                  @click="nextQuestion"
                >
                  {{ quizIndex < quizQuestions.length - 1 ? '下一题' : '看结果' }}
                </button>
              </div>

              <p class="quiz-summary" v-if="quizSummary">{{ quizSummary }}</p>
            </article>
          </template>
        </div>
      </section>
    </div>
  </AppShell>
</template>

<style scoped>
/* ---------- 主体 ---------- */
.body {
  max-width: 1040px;
  margin: 0 auto;
  padding: 30px 32px 64px;
}

.course-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 18px;
  font-size: 14px;
  color: var(--text-2);
}

  /* 使用 main.css 的统一 select 样式（带 chevron）。原来这里的
     background 简写会把全局箭头 background-image 清掉，看起来像没有下拉。 */
  .course-bar select {
    min-width: 132px;
  }

.course-bar .hint {
  padding: 3px 9px;
  border-radius: 20px;
  background: var(--warn-bg);
  color: var(--amber-700);
  font-size: 14px;
  font-weight: 550;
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
  margin: 0 0 9px;
  letter-spacing: -0.02em;
  color: var(--text);
}

.sub {
  margin: 0;
  max-width: 62ch;
  font-size: 14.5px;
  line-height: 1.65;
  color: var(--text-2);
}

.head-actions {
  display: flex;
  gap: 8px;
  flex-shrink: 0;
}

/* ---------- 按钮 ---------- */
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
  border-color: var(--text-3);
}

.btn:disabled {
  opacity: 0.5;
  cursor: default;
}

.btn.primary {
  background: var(--accent-600);
  color: #fff;
  border-color: var(--accent-600);
  font-weight: 550;
  box-shadow: 0 1px 2px rgba(74, 82, 217, 0.26);
}

.btn.primary:hover:not(:disabled) {
  background: var(--accent-700);
  border-color: var(--accent-700);
}

.btn.tiny {
  padding: 3px 9px;
  font-size: 14.5px;
}

.btn.tiny.on {
  background: var(--accent-600);
  color: #fff;
  border-color: var(--accent-600);
}

.btn.tiny.danger {
  color: var(--danger);
  border-color: color-mix(in srgb, var(--danger) 30%, var(--line));
  background: var(--surface);
}

/* ---------- 提示条 ---------- */
.banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 14px;
  margin-bottom: 16px;
  border-radius: 7px;
  font-size: 14.5px;
  line-height: 1.6;
}

.banner.error {
  background: var(--danger-bg);
  color: var(--danger);
  border: 1px solid color-mix(in srgb, var(--danger) 22%, transparent);
}

.banner.ok {
  background: var(--ok-bg);
  color: var(--ok);
  border: 1px solid color-mix(in srgb, var(--ok) 22%, transparent);
}

.banner-close {
  border: 0;
  background: transparent;
  color: inherit;
  font-size: 18px;
  line-height: 1;
  cursor: pointer;
  opacity: 0.6;
}

/* ---------- 新建表单 ---------- */
.card {
  padding: 20px;
  margin-bottom: 20px;
  border: 1px solid var(--line);
  border-radius: var(--r-lg);
  background: var(--surface);
  box-shadow: var(--shadow-1);
}

.form h2 {
  margin: 0 0 16px;
  font-size: 16px;
  font-weight: 600;
}

.field-row {
  display: flex;
  gap: 12px;
  margin-bottom: 14px;
}

.field {
  flex: 1;
  min-width: 0;
  margin-bottom: 14px;
}

.field.narrow {
  flex: 0 0 120px;
}

.field label {
  display: block;
  margin-bottom: 6px;
  font-size: 14.5px;
  color: var(--text-2);
}

.field input,
.field textarea {
  width: 100%;
  padding: 7px 10px;
  border: 1px solid var(--line-strong);
  border-radius: 6px;
  background: var(--surface);
  color: var(--text);
  font-size: 14.5px;
  font-family: inherit;
  resize: vertical;
}

.field input:focus,
.field textarea:focus {
  outline: none;
  border-color: var(--accent-500);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--accent-500) 15%, transparent);
}

.form-foot {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 12px;
}

.form-error {
  font-size: 14px;
  color: var(--danger);
}

/* ---------- 计划列表 ---------- */
.plans {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin-bottom: 28px;
}

.plan {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 14px 16px;
  border: 1px solid var(--line);
  border-radius: var(--r-lg);
  background: var(--surface);
  box-shadow: var(--shadow-1);
  cursor: pointer;
  transition: border-color 0.12s, background 0.12s, box-shadow 0.12s;
}

.plan:hover {
  border-color: var(--line-strong);
  box-shadow: var(--shadow-2);
}

.plan.active {
  border-color: var(--accent-500);
  background: var(--accent-50);
}

.plan-main {
  min-width: 0;
  flex: 1;
}

.plan-title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 14.5px;
  font-weight: 600;
  color: var(--text);
  margin-bottom: 5px;
}

.plan-meta {
  font-size: 14.5px;
  color: var(--text-2);
}

.plan-err {
  margin-top: 6px;
  font-size: 14.5px;
  color: var(--danger);
}

.plan-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

/* ---------- 徽标 ---------- */
.badge {
  padding: 2px 8px;
  border-radius: 20px;
  font-size: 11px;
  font-weight: 550;
  letter-spacing: 0;
}

.badge.ready {
  background: var(--ok-bg);
  color: var(--ok);
}

.badge.generating {
  background: var(--warn-bg);
  color: var(--amber-700);
}

.badge.failed {
  background: var(--danger-bg);
  color: var(--danger);
}

/* ---------- 详情 ---------- */
.detail {
  padding-top: 24px;
  border-top: 1px solid var(--line);
}

.detail-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 18px;
}

.detail-head h2 {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 0 0 6px;
  font-size: 18px;
  font-weight: 600;
}

.detail-sub {
  margin: 0;
  font-size: 14px;
  color: var(--text-2);
}

.view-switch {
  display: flex;
  gap: 4px;
  flex-shrink: 0;
}

/* ---------- 日期卡 ---------- */
.day {
  margin-bottom: 10px;
  border: 1px solid var(--line);
  border-radius: var(--r-lg);
  background: var(--surface);
  box-shadow: var(--shadow-1);
  overflow: hidden;
}

.day-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 16px;
  background: var(--surface-2);
}

.day-head.clickable {
  cursor: pointer;
}

.day-head.clickable:hover {
  background: var(--surface-3);
}

.chev {
  display: inline-block;
  width: 12px;
  font-size: 10px;
  color: var(--text-3);
}

.day-index {
  font-size: 14.5px;
  font-weight: 600;
  color: var(--text);
}

.day-date {
  margin-left: 8px;
  font-size: 14.5px;
  color: var(--text-2);
}

.day-right {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-shrink: 0;
}

.day-prog {
  font-size: 14px;
  color: var(--text-3);
}

.day-min {
  font-size: 14.5px;
  color: var(--text-3);
  font-variant-numeric: tabular-nums;
}

.day-goal {
  margin: 0;
  padding: 12px 16px 0;
  font-size: 14px;
  line-height: 1.65;
  color: var(--text-2);
}

/* ---------- 标签 ---------- */
.tag {
  margin-left: 8px;
  padding: 1px 7px;
  border-radius: 4px;
  font-size: 12.5px;
  font-weight: 400;
}

.tag.review {
  background: var(--info-bg);
  color: var(--info);
}

.tag.done {
  background: var(--ok-bg);
  color: var(--ok);
}

.tag.skip {
  background: var(--surface-2);
  color: var(--text-2);
}

/* ---------- 考点列表 ---------- */
.items {
  list-style: none;
  margin: 0;
  padding: 8px 16px 14px;
}

.item {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  padding: 11px 0;
  border-top: 1px solid var(--line);
}

.item:first-child {
  border-top: 0;
}

.item-main {
  min-width: 0;
  flex: 1;
}

.item-kp {
  font-size: 14.5px;
  font-weight: 500;
  line-height: 1.5;
  color: var(--text);
}

.item-sum {
  margin: 5px 0 0;
  font-size: 14.5px;
  line-height: 1.65;
  color: var(--text-2);
}

.item-evi {
  margin: 5px 0 0;
  font-size: 14px;
  color: var(--text-3);
}

.item-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-shrink: 0;
}

.item-est {
  font-size: 14px;
  color: var(--text-3);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.mastery {
  display: flex;
  gap: 2px;
}

.m-btn {
  width: 22px;
  height: 22px;
  padding: 0;
  border: 1px solid var(--line);
  border-radius: 4px;
  background: var(--surface);
  color: var(--text-2);
  font-size: 14px;
  font-family: inherit;
  cursor: pointer;
  font-variant-numeric: tabular-nums;
  transition: border-color 0.12s, background 0.12s, color 0.12s;
}

.m-btn:hover:not(:disabled) {
  border-color: var(--accent-500);
  color: var(--accent-700);
}

.m-btn.on {
  background: var(--accent-600);
  color: #fff;
  border-color: var(--accent-600);
}

.m-btn:disabled {
  opacity: 0.4;
  cursor: default;
}

/* ---------- 空状态 / 加载 ---------- */
.empty {
  /*
   * 空状态也要像"一个可以开始的地方"，而不是一行灰字。
   * 给虚线边框 + 淡色底，让它读起来像一个待填的槽位。
   */
  margin: 18px 0;
  padding: 34px 28px;
  border: 1.5px dashed var(--line-strong);
  border-radius: 16px;
  background: linear-gradient(180deg, rgba(255, 255, 255, 0.72), rgba(246, 244, 253, 0.6));
  font-size: 14.5px;
  color: var(--text-2);
  line-height: 1.75;
  text-align: center;
}

.empty.small {
  padding: 12px 18px;
  font-size: 14.5px;
  text-align: left;
}

.error-text {
  color: var(--danger);
}

/* ---------- 生成中 ---------- */
.generating-box {
  display: flex;
  align-items: flex-start;
  gap: 14px;
  padding: 22px;
  border: 1px solid var(--line);
  border-radius: var(--r-lg);
  background: var(--surface);
}

.generating-box p {
  margin: 0 0 6px;
  font-size: 14.5px;
}

.generating-box .muted {
  color: var(--text-2);
  font-size: 14.5px;
}

/* ---------- 转圈 ---------- */
.spinner {
  display: inline-block;
  width: 13px;
  height: 13px;
  border: 2px solid var(--accent-100);
  border-top-color: var(--accent-600);
  border-radius: 50%;
  animation: spin 0.7s linear infinite;
  flex-shrink: 0;
}

.spinner.big {
  width: 20px;
  height: 20px;
  border-width: 2.5px;
  margin-top: 2px;
}

@keyframes spin {
  to {
    transform: rotate(360deg);
  }
}

/* ================================================================
   自测做题面板
   ================================================================ */

.quiz-mask {
  position: fixed;
  inset: 0;
  z-index: 200;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  background: rgba(24, 22, 40, 0.42);
  backdrop-filter: blur(3px);
}

.quiz-dialog {
  width: 100%;
  max-width: 620px;
  max-height: calc(100vh - 48px);
  display: flex;
  flex-direction: column;
  border: 1px solid var(--line-strong);
  border-radius: var(--r-lg);
  background: var(--surface);
  box-shadow: 0 24px 64px rgba(30, 26, 60, 0.24);
  overflow: hidden;
}

.quiz-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 16px 20px 12px;
  border-bottom: 1px solid var(--line);
}

.quiz-head h2 {
  margin: 0 0 3px;
  font-size: 17px;
  color: var(--text);
}

.quiz-sub {
  margin: 0;
  font-size: 14.5px;
  color: var(--text-2);
}

.quiz-close {
  width: 28px;
  height: 28px;
  flex-shrink: 0;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--text-2);
  font-size: 20px;
  line-height: 1;
  cursor: pointer;
}

.quiz-close:hover {
  background: var(--surface-2);
  color: var(--text);
}

.quiz-body {
  padding: 16px 20px 18px;
  overflow-y: auto;
}

.quiz-empty {
  text-align: center;
  padding: 12px 0;
}

.quiz-note {
  margin: 0;
  font-size: 14.5px;
  color: var(--text-2);
  line-height: 1.6;
}

/* ---------- 题卡 ---------- */
.q-card {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.q-meta {
  display: flex;
  align-items: center;
  gap: 8px;
}

.tag.kp {
  padding: 2px 9px;
  border-radius: 20px;
  background: var(--surface-2);
  color: var(--accent-600);
  font-size: 14px;
  font-weight: 550;
}

.q-diff {
  font-size: 14px;
  color: var(--amber-700);
  background: var(--warn-bg);
  padding: 2px 8px;
  border-radius: 20px;
}

.q-stem {
  margin: 0;
  font-size: 15px;
  line-height: 1.7;
  color: var(--text);
  font-weight: 550;
}

.q-options {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.q-opt {
  width: 100%;
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 10px 13px;
  border: 1px solid var(--line-strong);
  border-radius: 8px;
  background: var(--surface);
  color: var(--text);
  font-size: 14.5px;
  font-family: inherit;
  line-height: 1.6;
  text-align: left;
  cursor: pointer;
  transition: border-color 0.12s, background 0.12s;
}

.q-opt:hover:not(:disabled) {
  border-color: var(--accent-600);
  background: var(--surface-2);
}

.q-opt:disabled {
  cursor: default;
}

.q-opt.picked {
  border-color: var(--accent-600);
  background: var(--accent-50, #f2f1ff);
}

/* 判分后：正确项一律标绿，选错的项标红 */
.q-opt.right {
  border-color: #2f7a52;
  background: var(--ok-bg);
}

.q-opt.wrong {
  border-color: var(--danger);
  background: var(--danger-bg);
}

.q-opt-label {
  flex-shrink: 0;
  width: 20px;
  font-weight: 600;
  color: var(--text-2);
}

.q-opt.picked .q-opt-label {
  color: var(--accent-600);
}

.q-opt.right .q-opt-label {
  color: #2f7a52;
}

.q-opt.wrong .q-opt-label {
  color: var(--danger);
}

.q-opt-text {
  flex: 1;
}

/* ---------- 判分反馈 ---------- */
.q-feedback {
  padding: 11px 13px;
  border-radius: 8px;
  border-left: 3px solid var(--danger);
  background: var(--danger-bg);
}

.q-feedback.ok {
  border-left-color: #2f7a52;
  background: var(--ok-bg);
}

.q-verdict {
  margin: 0;
  font-size: 14.5px;
  font-weight: 600;
  color: var(--danger);
}

.q-feedback.ok .q-verdict {
  color: #2f7a52;
}

.q-answer {
  margin-left: 8px;
  font-weight: 400;
  font-size: 14.5px;
  color: var(--text-2);
}

.q-expl,
.q-hint {
  margin: 7px 0 0;
  font-size: 14.5px;
  line-height: 1.7;
  color: var(--text-2);
  white-space: pre-wrap;
}

.q-hint {
  color: var(--amber-700);
}

/* ---------- 底部操作 ---------- */
.quiz-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-top: 4px;
}

.quiz-summary {
  margin: 0;
  padding: 9px 12px;
  border-radius: 7px;
  background: var(--surface-2);
  font-size: 14px;
  color: var(--text);
}

.btn.tiny.primary {
  padding: 4px 11px;
  font-size: 14.5px;
  border-color: var(--accent-600);
  background: var(--accent-600);
  color: #fff;
}

.btn.tiny.primary:hover {
  filter: brightness(1.06);
}

</style>
