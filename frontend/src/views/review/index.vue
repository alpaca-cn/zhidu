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
  getReviewPlan,
  listMistakes,
  listReviewPlans,
  skipItem,
  updateMastery,
  type PlanDetail,
  type PlanStatus,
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
  if (!courseId.value) return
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
        <select v-model.number="courseId" @change="loadPlans()">
          <option v-for="c in courses" :key="c.id" :value="c.id">{{ c.name }}</option>
        </select>
        <span class="hint" v-if="mistakeCount > 0">
          错题本有 {{ mistakeCount }} 条
        </span>
      </div>

      <div class="head">
        <div>
          <h1>复习计划</h1>
          <p class="sub">
            按天安排考点，每 3 天插一个回顾日。掌握度越高，后面出现的次数越少。
          </p>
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
        <p class="form-note">
          生成是异步的：提交后会在后台抽取考点并排期，页面会自动刷新状态。
        </p>
      </section>

      <!-- 计划列表 -->
      <section class="plans">
        <p class="empty" v-if="loadingPlans">加载中…</p>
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
  font-size: 13px;
  color: var(--text-2);
}

.course-bar select {
  padding: 6px 10px;
  border: 1px solid var(--line-strong);
  border-radius: 7px;
  background: var(--surface);
  color: var(--text);
  font-size: 13.5px;
  font-family: inherit;
  cursor: pointer;
}

.course-bar .hint {
  padding: 3px 9px;
  border-radius: 20px;
  background: var(--warn-bg);
  color: var(--amber-700);
  font-size: 12px;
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
  font-size: 13.5px;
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
  padding: 7px 14px;
  border: 1px solid var(--line-strong);
  border-radius: 6px;
  background: var(--surface);
  color: var(--text);
  font-size: 13.5px;
  font-family: inherit;
  cursor: pointer;
  transition: background 0.12s, border-color 0.12s;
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
  font-size: 12.5px;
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
  font-size: 13.5px;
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
  font-size: 12.5px;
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
  font-size: 13.5px;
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
  font-size: 13px;
  color: var(--danger);
}

.form-note {
  margin: 12px 0 0;
  font-size: 12.5px;
  color: var(--text-3);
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
  font-size: 12.5px;
  color: var(--text-2);
}

.plan-err {
  margin-top: 6px;
  font-size: 12.5px;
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
  font-size: 13px;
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
  font-size: 13.5px;
  font-weight: 600;
  color: var(--text);
}

.day-date {
  margin-left: 8px;
  font-size: 12.5px;
  color: var(--text-2);
}

.day-right {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-shrink: 0;
}

.day-prog {
  font-size: 12px;
  color: var(--text-3);
}

.day-min {
  font-size: 12.5px;
  color: var(--text-3);
  font-variant-numeric: tabular-nums;
}

.day-goal {
  margin: 0;
  padding: 12px 16px 0;
  font-size: 13px;
  line-height: 1.65;
  color: var(--text-2);
}

/* ---------- 标签 ---------- */
.tag {
  margin-left: 8px;
  padding: 1px 7px;
  border-radius: 4px;
  font-size: 11px;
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
  font-size: 13.5px;
  font-weight: 500;
  line-height: 1.5;
  color: var(--text);
}

.item-sum {
  margin: 5px 0 0;
  font-size: 12.5px;
  line-height: 1.65;
  color: var(--text-2);
}

.item-evi {
  margin: 5px 0 0;
  font-size: 11.5px;
  color: var(--text-3);
}

.item-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-shrink: 0;
}

.item-est {
  font-size: 11.5px;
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
  font-size: 11.5px;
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
  padding: 24px 0;
  font-size: 13.5px;
  color: var(--text-2);
  line-height: 1.7;
}

.empty.small {
  padding: 10px 16px;
  font-size: 12.5px;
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
  font-size: 13.5px;
}

.generating-box .muted {
  color: var(--text-2);
  font-size: 12.5px;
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

</style>
