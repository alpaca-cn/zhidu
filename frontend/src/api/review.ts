/**
 * 复习计划 / 复习项 / 答题 / 错题 接口。契约 §4。
 *
 * 归属：M2（何家劲）。后端对应 ReviewController。
 *
 * 这里有一处容易踩的坑，先写在最前面：
 * **创建计划是异步的**。POST 只落一条 GENERATING 记录就返回，
 * 真正的抽取 + 排期在 task_queue 后台跑。
 * 所以 create 之后必须轮询 detail，直到 status 变成 READY 或 FAILED。
 * 不轮询的话页面会永远停在「生成中」。
 */
import { request } from './http'

// ---------------- 类型 ----------------

/** GENERATING（生成中）/ READY（可用）/ FAILED（失败）。 */
export type PlanStatus = 'GENERATING' | 'READY' | 'FAILED'

/** 复习项状态：TODO（未做）/ DONE（已掌握）/ SKIPPED（跳过）。 */
export type ItemStatus = 'TODO' | 'DONE' | 'SKIPPED'

export interface ReviewPlan {
  id: number
  courseId: number
  title: string
  /** yyyy-MM-dd */
  startDate: string
  /** 计划共几天（数量，不是列表） */
  days: number
  dailyMinutes: number
  status: PlanStatus
  /** 失败原因；仅 FAILED 时有值 */
  errorMsg: string | null
  createdAt: string
}

export interface ReviewItem {
  itemId: number
  knowledgePoint: string
  summary: string
  /** 出处片段，可空 */
  evidence: string
  /** 预估分钟数 */
  estMinutes: number
  status: ItemStatus
  /** 掌握度 0–3。0 = 未掌握 */
  mastery: number
  sourceChunksJson: string
  /** 关联题目数 */
  questionCount: number
}

export interface ReviewDay {
  dayId: number
  /** 第几天，从 1 开始 */
  dayIndex: number
  /** yyyy-MM-dd */
  studyDate: string
  goal: string
  totalMinutes: number
  /**
   * 是否回顾日。
   *
   * 排期算法每 3 天插一个回顾日。**用这个字段判断，不要按日期自己推算**——
   * 算法改了前端不用跟着改。
   */
  reviewDay: boolean
  items: ReviewItem[]
}

export interface PlanDetail {
  planId: number
  courseId: number
  title: string
  startDate: string
  /** 计划几天（数量） */
  dayCount: number
  dailyMinutes: number
  status: PlanStatus
  errorMsg: string | null
  dayList: ReviewDay[]
}

/** 答题结果。答案与解析只在提交后返回。 */
export interface AttemptResult {
  attemptId: number
  correct: boolean
  chosen: number
  answer: number
  options: string[]
  explanation: string
  knowledgePoint: string
  hint: string
}

/**
 * 错题条目。
 *
 * 字段严格对齐 ReviewController → ReviewPlanService.mistakes()：
 * 只有 5 个字段，没有题目正文/选项/答案。
 * 详情要另外按 questionId 去取——但当前后端 mistakes() 不返回 questionId，
 * 所以这个接口只够做"哪个知识点错了多少次"的列表，不能直接做题。
 * （M3 的错题本页 views/mistake 走的是另一条接口，两边口径不同，别混用。）
 */
export interface MistakeItem {
  id: number
  courseId: number | null
  knowledgePoint: string
  /** 累计答错次数 */
  wrongCount: number
  /** yyyy-MM-dd'T'HH:mm:ss */
  lastWrongAt: string
}

// ---------------- 计划 ----------------

export async function listReviewPlans(courseId?: number): Promise<ReviewPlan[]> {
  const data = await request<{ items: ReviewPlan[]; total: number }>('/review-plans', {
    query: { courseId },
  })
  return data.items || []
}

/**
 * 创建计划。
 *
 * 返回的 status 一定是 GENERATING —— 服务端先落库再投任务。
 * 调用方拿到 planId 后应立刻开始轮询 detail。
 */
export async function createReviewPlan(params: {
  courseId: number
  days?: number
  dailyMinutes?: number
  title?: string
  /** 章节名数组，限定从哪些章节抽考点。可空 */
  scope?: string[]
  /** yyyy-MM-dd，默认今天 */
  startDate?: string
}): Promise<{ planId: number; status: PlanStatus; poll: string }> {
  return request('/review-plans', { method: 'POST', body: params })
}

export async function getReviewPlan(planId: number): Promise<PlanDetail> {
  return request<PlanDetail>(`/review-plans/${planId}`)
}

export async function deleteReviewPlan(planId: number): Promise<void> {
  await request(`/review-plans/${planId}`, { method: 'DELETE' })
}

/**
 * 某天的安排。
 *
 * `today=true` 时只看今天。**注意：当天没有安排时返回 day: null，不是 404**——
 * "计划存在但今天没内容"是正常状态（比如计划已经结束，或今天在空档期）。
 */
export async function getReviewDays(
  planId: number,
): Promise<{ planId: number; days: ReviewDay[] }> {
  return request(`/review-plans/${planId}/days`)
}

export async function getTodayReview(
  planId: number,
): Promise<{ planId: number; date: string; day: ReviewDay | null }> {
  return request(`/review-plans/${planId}/days`, { query: { today: true } })
}

export async function getReviewDay(planId: number, dayId: number): Promise<ReviewDay> {
  return request<ReviewDay>(`/review-plans/${planId}/days/${dayId}`)
}

// ---------------- 复习项 ----------------

/**
 * 更新掌握度。
 *
 * 掌握度 0–3。后端在 mastery > 0 时会自动把状态置为 DONE，
 * 所以前端不需要再单独调一次"标记完成"。
 */
export async function updateMastery(itemId: number, mastery: number): Promise<void> {
  await request(`/review-items/${itemId}`, { method: 'PATCH', body: { mastery } })
}

/**
 * 跳过某个考点。
 *
 * 注意 body 是 `{"status":"SKIPPED"}`，**不能和 mastery 同时传**——
 * 后端按 mastery 优先分支，同时传会被当成改掌握度。
 */
export async function skipItem(itemId: number): Promise<void> {
  await request(`/review-items/${itemId}`, { method: 'PATCH', body: { status: 'SKIPPED' } })
}

// ---------------- 答题与错题 ----------------

export async function submitAttempt(questionId: number, chosen: number): Promise<AttemptResult> {
  return request<AttemptResult>('/quiz-attempts', {
    method: 'POST',
    body: { questionId, chosen },
  })
}

// ---------------- 自测题（取题） ----------------

/**
 * 一道待做的题。
 *
 * <b>注意没有任何答案字段</b>：后端 `GET .../quiz` 刻意不下发
 * `answer` / `explanation`，只有 `submitAttempt` 才返回。
 * 前端别想着"先拿答案渲染好再藏起来"——浏览器里藏不住。
 */
export interface QuizQuestion {
  id: number
  reviewItemId: number | null
  knowledgePoint: string
  stem: string
  /** 纯文本选项，不带 "A." 前缀，前缀由渲染时加 */
  options: string[]
  difficulty: 'EASY' | 'MID' | 'HARD' | string
}

export interface QuizSet {
  planId: number
  dayId: number | null
  title?: string
  questions: QuizQuestion[]
  /** 本次新生成了几道 */
  generated: number
  /** 给用户看的说明：为什么没题、生成了几道 */
  note: string
}

/**
 * 取题。
 *
 * 后端是"缺题就自动补"的：没题时它按考点原文现出一道，
 * 所以前端不需要先调"生成"再调"取题"。
 *
 * @param dayId 只取某一天；不传取整个计划
 */
export async function getQuiz(
  planId: number,
  dayId?: number,
  limit?: number,
): Promise<QuizSet> {
  return request<QuizSet>(`/review-plans/${planId}/quiz`, {
    query: { dayId, limit },
  })
}

/** 换一批题：即使已有题也会再补一道（同类考点封顶 5 道）。 */
export async function regenerateQuiz(planId: number, dayId?: number): Promise<QuizSet> {
  return request<QuizSet>(`/review-plans/${planId}/quiz`, {
    method: 'POST',
    query: { dayId },
  })
}

/** 某个考点的题（"练一题"用）。 */
export async function getItemQuiz(
  itemId: number,
): Promise<{ itemId: number; questions: QuizQuestion[]; total: number }> {
  return request(`/review-items/${itemId}/quiz`)
}

export async function listMistakes(courseId?: number): Promise<MistakeItem[]> {
  const data = await request<{ items: MistakeItem[]; total: number }>('/mistakes', {
    query: { courseId },
  })
  return data.items || []
}
