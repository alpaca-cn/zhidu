/**
 * 唯一维护者：M1。
 *
 * 所有后端接口调用的出口都在这里，页面组件不要直接写 fetch。
 * 这样接口契约变更时只需改这一层（见 docs/03 §2）。
 */

const BASE = '/api/v1'

export interface HealthResp {
  ok: boolean
  service: string
  time: string
  upstream?: Record<string, string>
}

export async function getHealth(): Promise<HealthResp> {
  const res = await fetch(`${BASE}/health`)
  if (!res.ok) {
    throw new Error(`health 请求失败: ${res.status}`)
  }
  return res.json()
}
