<script setup lang="ts">
/**
 * 错题本与掌握度看板。归属：M3（江正雨）。
 *
 * 它是「针对性复习」闭环的**观测窗口**：
 *   答题 → 答错写 mistakes → 这里能看到 → 掌握度回升后从看板消失。
 *
 * 设计约束（来自 docs/04 §7.3 的带宽预算：线上 2Mbps）：
 *   1. **不引入 echarts**。掌握度用纯 CSS 条形，零依赖、零额外体积。
 *   2. 不加载图片。图标一律内联 SVG 或纯 CSS 形状。
 *   3. 首屏只请求一次 mistakes，不并发多个接口。
 *
 * 状态口径（与 agent 侧 `update_mastery` 工具一致）：
 *   0 完全不会 / 1 有印象 / 2 基本掌握 / 3 熟练
 *   mastery <= 1 视为"待攻克"，会进错题本并在次日回顾日重现。
 */
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { listMistakes, updateMastery, type Mistake } from './api'
import { cachedUser, logout } from '@/api/auth'

const router = useRouter()
const me = cachedUser()

/** 顶部导航，与资料库/问答/复习三页保持一致。 */
function goLogout(): void {
  logout()
  router.push('/login')
}

const props = defineProps<{
  courseId?: string
}>()

type LoadState = 'idle' | 'loading' | 'ready' | 'error'

const state = ref<LoadState>('idle')
const errorMsg = ref('')
const mistakes = ref<Mistake[]>([])
const saving = ref<string | null>(null)

const courseId = computed(() => props.courseId || localStorage.getItem('zhidu_course_id') || '1')

/** 待攻克 = 掌握度 <= 1。这是页面分组与排序的唯一口径。 */
const pending = computed(() => mistakes.value.filter((m) => (m.mastery ?? 0) <= 1))
const improving = computed(() => mistakes.value.filter((m) => (m.mastery ?? 0) >= 2))

const MASTERY_LABEL: Record<number, string> = {
  0: '完全不会',
  1: '有印象',
  2: '基本掌握',
  3: '熟练',
}

function masteryOf(m: Mistake): number {
  return m.mastery ?? 0
}

function masteryLabel(m: Mistake): string {
  return MASTERY_LABEL[masteryOf(m)] || '未评估'
}

/** 掌握度百分比，给 CSS 条形宽度用。 */
function masteryPercent(m: Mistake): number {
  return Math.round((masteryOf(m) / 3) * 100)
}

function formatDate(iso: string): string {
  if (!iso) return '—'
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  return `${d.getMonth() + 1}月${d.getDate()}日`
}

async function load(): Promise<void> {
  state.value = 'loading'
  errorMsg.value = ''
  try {
    mistakes.value = await listMistakes(courseId.value)
    state.value = 'ready'
  } catch (e) {
    state.value = 'error'
    errorMsg.value = e instanceof Error ? e.message : String(e)
  }
}

/**
 * 学生自评后回写掌握度。
 *
 * 为什么要放在错题本页而不是只放在答题页：学生看完题解后最清楚自己
 * "其实是懂了还是蒙对的"，这个自评比答对一次更可信。
 */
async function setMastery(m: Mistake, value: number): Promise<void> {
  // 错题本接口不返回 reviewItemId 时，无法 PATCH——
  // 这种情况下不该静默失败，要明确告诉用户走答题页。
  const itemId = (m as Mistake & { reviewItemId?: string }).reviewItemId
  if (!itemId) {
    errorMsg.value = '该知识点缺少复习条目 ID，请到复习计划页调整掌握度'
    return
  }
  saving.value = m.knowledgePoint
  errorMsg.value = ''
  try {
    await updateMastery(itemId, value)
    m.mastery = value
  } catch (e) {
    errorMsg.value = e instanceof Error ? e.message : String(e)
  } finally {
    saving.value = null
  }
}

onMounted(load)
</script>

<template>
  <div class="mistake-page">
    <!-- 顶部导航：与资料库/问答/复习三页一致。
         原先这页没有导航，刷新后只能改地址栏回不去。 -->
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
        <button type="button" class="nav-item" @click="router.push('/chat')">问答</button>
        <button type="button" class="nav-item" @click="router.push('/review')">复习</button>
        <button type="button" class="nav-item active">错题本</button>
        <button type="button" class="nav-item ghost" @click="goLogout">退出</button>
      </nav>
    </header>

    <section class="board">
      <header class="head">
        <div>
          <h1>错题本与掌握度</h1>
          <p class="sub">
            反复错的知识点会排在最前；掌握度回到「基本掌握」后自动移出待攻克列表，
            明天的回顾日不再重复练。
          </p>
        </div>
        <button class="refresh" :disabled="state === 'loading'" @click="load">
          {{ state === 'loading' ? '加载中…' : '刷新' }}
        </button>
      </header>

    <p v-if="errorMsg" class="error">{{ errorMsg }}</p>

    <div v-if="state === 'loading'" class="empty">正在读取错题本…</div>

    <div v-else-if="state === 'ready' && mistakes.length === 0" class="empty">
      还没有错题记录。去「今日复习」做几道题，答错的知识点会自动出现在这里。
    </div>

    <template v-else-if="state === 'ready'">
      <div class="stats">
        <div class="stat">
          <span class="num">{{ pending.length }}</span>
          <span class="label">待攻克</span>
        </div>
        <div class="stat">
          <span class="num">{{ improving.length }}</span>
          <span class="label">已回升</span>
        </div>
        <div class="stat">
          <span class="num">{{ mistakes.reduce((s, m) => s + (m.wrongCount || 0), 0) }}</span>
          <span class="label">累计错误</span>
        </div>
      </div>

      <h2 class="group-title">
        待攻克 <small>（{{ pending.length }}）</small>
      </h2>
      <ul class="list">
        <li v-for="m in pending" :key="m.knowledgePoint" class="item">
          <div class="item-main">
            <div class="item-head">
              <span class="point">{{ m.knowledgePoint }}</span>
              <span class="badge">错 {{ m.wrongCount }} 次 · 最近 {{ formatDate(m.lastWrongAt) }}</span>
            </div>

            <div class="meter" :title="`掌握度 ${masteryOf(m)}/3`">
              <div class="meter-fill" :style="{ width: masteryPercent(m) + '%' }" />
            </div>
            <span class="meter-label">{{ masteryLabel(m) }}</span>
          </div>

          <div class="actions">
            <button
              v-for="v in [0, 1, 2, 3]"
              :key="v"
              class="chip"
              :class="{ active: masteryOf(m) === v }"
              :disabled="saving === m.knowledgePoint"
              @click="setMastery(m, v)"
            >
              {{ v }}
            </button>
          </div>
        </li>
      </ul>

      <template v-if="improving.length">
        <h2 class="group-title">
          已回升 <small>（{{ improving.length }}）</small>
        </h2>
        <ul class="list">
          <li v-for="m in improving" :key="m.knowledgePoint" class="item done">
            <div class="item-main">
              <div class="item-head">
                <span class="point">{{ m.knowledgePoint }}</span>
                <span class="badge ok">{{ masteryLabel(m) }}</span>
              </div>
              <div class="meter">
                <div class="meter-fill ok" :style="{ width: masteryPercent(m) + '%' }" />
              </div>
            </div>
            <div class="actions">
              <button
                v-for="v in [0, 1, 2, 3]"
                :key="v"
                class="chip"
                :class="{ active: masteryOf(m) === v }"
                :disabled="saving === m.knowledgePoint"
                @click="setMastery(m, v)"
              >
                {{ v }}
              </button>
            </div>
          </li>
        </ul>
      </template>
    </template>
  </section>
  </div>
</template>

<style scoped>
/* 顶部导航（与资料库/问答/复习三页同一套） */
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

.board {
  max-width: 820px;
  margin: 0 auto;
  padding: 32px 20px 56px;
}

.head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 22px;
}

h1 {
  font-size: 24px;
  margin: 0 0 8px;
}

.sub {
  font-size: 13.5px;
  line-height: 1.7;
  color: var(--muted);
  margin: 0;
  max-width: 56ch;
}

.refresh {
  flex-shrink: 0;
  padding: 7px 14px;
  font-size: 13px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: transparent;
  color: var(--fg);
  cursor: pointer;
}

.refresh:disabled {
  opacity: 0.5;
  cursor: default;
}

.error {
  padding: 11px 14px;
  border: 1px solid #f0a0a0;
  border-radius: 8px;
  background: #fdf2f2;
  color: #a12b2b;
  font-size: 13.5px;
  margin: 0 0 18px;
}

.empty {
  padding: 36px 20px;
  border: 1px dashed var(--border);
  border-radius: 10px;
  text-align: center;
  font-size: 13.5px;
  line-height: 1.7;
  color: var(--muted);
}

.stats {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 12px;
  margin-bottom: 26px;
}

.stat {
  padding: 14px 16px;
  border: 1px solid var(--border);
  border-radius: 10px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.num {
  font-size: 22px;
  font-weight: 650;
  line-height: 1;
}

.label {
  font-size: 12.5px;
  color: var(--muted);
}

.group-title {
  font-size: 14px;
  font-weight: 650;
  margin: 0 0 10px;
}

.group-title small {
  font-weight: 400;
  color: var(--muted);
}

.list {
  list-style: none;
  padding: 0;
  margin: 0 0 26px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 14px 16px;
  border: 1px solid var(--border);
  border-radius: 10px;
}

.item.done {
  opacity: 0.72;
}

.item-main {
  min-width: 0;
  flex: 1;
}

.item-head {
  display: flex;
  align-items: baseline;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 9px;
}

.point {
  font-size: 14.5px;
  font-weight: 600;
}

.badge {
  font-size: 11.5px;
  color: #a12b2b;
  background: #fdf2f2;
  padding: 2px 8px;
  border-radius: 20px;
}

.badge.ok {
  color: #1c7a45;
  background: #eefaf2;
}

.meter {
  height: 6px;
  border-radius: 3px;
  background: var(--border);
  overflow: hidden;
}

.meter-fill {
  height: 100%;
  border-radius: 3px;
  background: #d9822b;
  transition: width 0.24s ease;
}

.meter-fill.ok {
  background: #2fa36b;
}

.meter-label {
  display: inline-block;
  margin-top: 6px;
  font-size: 11.5px;
  color: var(--muted);
}

.actions {
  display: flex;
  gap: 5px;
  flex-shrink: 0;
}

.chip {
  width: 30px;
  height: 30px;
  border: 1px solid var(--border);
  border-radius: 7px;
  background: transparent;
  color: var(--muted);
  font-size: 12.5px;
  cursor: pointer;
}

.chip.active {
  border-color: #d9822b;
  color: #d9822b;
  font-weight: 650;
}

.chip:disabled {
  opacity: 0.45;
  cursor: default;
}

@media (max-width: 640px) {
  .head {
    flex-direction: column;
  }
  .stats {
    grid-template-columns: 1fr;
  }
  .item {
    flex-direction: column;
    align-items: stretch;
  }
  .actions {
    justify-content: flex-end;
  }
}
</style>
