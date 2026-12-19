/**
 * 作业接口。契约见后端 {@code AssignmentController} 的类注释。
 *
 * <h3>这个模块前端必须守住的一件事</h3>
 * <b>学生只能看到 {@code finalScore}，不能看到 {@code draftScore}。</b>
 * 后端把 AI 初批分和教师最终分分成两列（`draft_score` / `final_score`），
 * 就是为了"AI 输出不能直接成为成绩"。列表接口<b>不返回</b> draft，
 * 只有教师批改接口（`/assignments/{id}/submissions`）才带。
 * 前端不要为了"让学生看看 AI 怎么评的"而去改这个口径。
 */
import { request } from './http'

/** 我的作业状态。TODO=未交，SUBMITTED=已交待批，GRADED=已批。 */
export type MyStatus = 'TODO' | 'SUBMITTED' | 'GRADED'

export interface AssignmentItem {
  id: number
  courseId: number
  title: string
  content: string
  /** 空字符串表示不限时 */
  dueAt: string
  /** 是否设置了截止时间（区分"不限时"和"已截止"） */
  hasDue: boolean
  /** 是否已过期。由服务端算，不信浏览器时钟 */
  overdue: boolean
  createdAt: string

  /** 当前用户是否这门课的教师 */
  teacher: boolean
  submittedCount: number
  /** 待批改数（仅教师视角有意义） */
  pendingCount: number
  /** 应交人数（只算 STUDENT） */
  studentCount: number

  myStatus: MyStatus
  myFinalScore: number | null
  mySubmittedAt: string
}

export interface AssignmentDetail {
  id: number
  courseId: number
  title: string
  content: string
  dueAt: string
  createdAt: string
  overdue: boolean
}

export interface SubmissionRow {
  submissionId: number
  studentId: number
  studentName: string
  content: string
  submittedAt: string
  /** AI 草稿分。**教师参考用，不是成绩** */
  draftScore: number | null
  draftComment: string
  /** 教师最终分。学生看到的就是这个 */
  finalScore: number | null
  teacherConfirmed: boolean
  confirmedAt: string
}

export async function listAssignments(
  courseId: number,
  status: 'open' | 'all' = 'all',
): Promise<AssignmentItem[]> {
  const data = await request<{ items: AssignmentItem[]; total: number }>(
    `/courses/${courseId}/assignments`,
    { query: { status } },
  )
  return data.items || []
}

export async function getAssignment(id: number): Promise<AssignmentDetail> {
  return request<AssignmentDetail>(`/assignments/${id}`)
}

export async function createAssignment(params: {
  courseId: number
  title: string
  content?: string
  /** ISO-8601，如 2026-12-25T23:59；不传表示不限时 */
  dueAt?: string | null
}): Promise<{ id: number; title: string; dueAt: string }> {
  return request(`/courses/${params.courseId}/assignments`, {
    method: 'POST',
    body: { title: params.title, content: params.content, dueAt: params.dueAt },
  })
}

export async function updateAssignment(
  id: number,
  patch: { title?: string; content?: string; dueAt?: string | null; clearDue?: boolean },
): Promise<{ id: number; title: string; dueAt: string }> {
  return request(`/assignments/${id}`, { method: 'PATCH', body: patch })
}

export async function deleteAssignment(id: number): Promise<void> {
  await request(`/assignments/${id}`, { method: 'DELETE' })
}

/** 学生提交（可重复提交，覆盖上一次并作废旧草稿分）。 */
export async function submitAssignment(
  id: number,
  content: string,
): Promise<{ submissionId: number; finalScore: number | null; teacherConfirmed: boolean }> {
  return request(`/assignments/${id}/submissions`, {
    method: 'POST',
    body: { content },
  })
}

/** 提交列表（教师批改用，带 draftScore）。 */
export async function listSubmissions(id: number): Promise<SubmissionRow[]> {
  const data = await request<{ items: SubmissionRow[]; total: number }>(
    `/assignments/${id}/submissions`,
  )
  return data.items || []
}

/**
 * 教师给分。`score` 传 `null` 表示撤销确认（退回未批改）。
 *
 * 这是**唯一**能写最终分的接口，后端会校验教师身份。
 */
export async function gradeSubmission(
  submissionId: number,
  score: number | null,
  comment?: string,
): Promise<{ finalScore: number | null; teacherConfirmed: boolean }> {
  return request(`/submissions/${submissionId}/grade`, {
    method: 'PATCH',
    body: { score, comment },
  })
}
