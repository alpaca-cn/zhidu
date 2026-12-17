/**
 * 错题本与掌握度看板的数据层。归属：M3（江正雨）。
 *
 * 契约见 docs/08 §3.6：
 *   GET   /api/v1/mistakes?courseId=
 *   PATCH /api/v1/review-items/{id}     更新掌握度
 *
 * 说明：`src/api/` 的唯一维护者是 M1（接口契约唯一出口）。这里是 M3 页面
 * 自己用的窄接口，只读 + 一个 PATCH，字段严格按 docs/08 来，**不新增契约**。
 * 等 M1 把 `src/api/` 的通用封装铺好后，可以把这几个函数并过去。
 */

const BASE = '/api/v1'

export interface Mistake {
  knowledgePoint: string
  wrongCount: number
  lastWrongAt: string
  /**
   * 0-3。`null` 表示"该知识点还没排进复习计划，未评估"，
   * 与"确实完全不会（0）"是两件事——页面显示时都按 0 兜底，
   * 但保留 null 能让以后区分开。
   */
  mastery?: number | null
  courseId?: string
  /**
   * 对应的复习条目 ID。有它才能 PATCH 掌握度。
   *
   * 2026-12-17 起后端 `/api/v1/mistakes` 会返回（之前没有，
   * 导致掌握度按钮点了只会提示"缺少复习条目 ID"）。
   * 知识点还没排进计划时该字段为 null。
   */
  reviewItemId?: string | null
}

export interface ReviewItemRef {
  id: string
  knowledgePoint: string
  mastery: number
}

function authHeaders(): Record<string, string> {
  const token = localStorage.getItem('zhidu_token') || ''
  return token ? { Authorization: `Bearer ${token}` } : {}
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const res = await fetch(`${BASE}${path}`, {
    ...init,
    headers: { 'Content-Type': 'application/json', ...authHeaders(), ...(init?.headers || {}) },
  })
  if (!res.ok) {
    // 契约 §七 的错误码在正文里，能读出来就读，读不出来给 HTTP 状态码
    let msg = `HTTP ${res.status}`
    try {
      const body = await res.json()
      msg = body?.message || body?.code || msg
    } catch {
      /* 响应不是 JSON，保留 HTTP 状态码 */
    }
    throw new Error(msg)
  }
  const body = await res.json()
  return (body?.data ?? body) as T
}

/** 错题本列表。按 errorCount 降序由后端保证，前端不再排。 */
export async function listMistakes(courseId: string): Promise<Mistake[]> {
  const data = await request<{ items: Mistake[] }>(`/mistakes?courseId=${encodeURIComponent(courseId)}`)
  return data.items || []
}

/** 更新一条复习条目的掌握度。掌握度是 items 资源的一个字段，所以用 PATCH。 */
export async function updateMastery(reviewItemId: string, mastery: number): Promise<void> {
  await request(`/review-items/${encodeURIComponent(reviewItemId)}`, {
    method: 'PATCH',
    body: JSON.stringify({ mastery }),
  })
}
