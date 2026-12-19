/**
 * 接口调用的统一出口。维护者：M1（杨斌）。
 *
 * 页面组件不直接写 fetch——契约变更时只改这一层。
 *
 * 三件事都收在这里，避免每个页面各写一遍：
 *   1. 拼 baseURL（/api/v1）
 *   2. 带 Authorization: Bearer <token>
 *   3. 把后端的 {code,message,data} 拆开，失败时抛出带后端文案的 Error
 *
 * 后端统一响应形状（ApiResponse）：
 *   {"code":"OK","message":null,"data":{...},"requestId":null}
 *   {"code":"INVALID_ARGUMENT","message":"...","data":null}
 */

const BASE = '/api/v1'

/** 与后端 ApiResponse.ErrorCode 对应。 */
export type ErrorCode =
  | 'OK'
  | 'INVALID_ARGUMENT'
  | 'UNAUTHENTICATED'
  | 'FORBIDDEN'
  | 'NOT_FOUND'
  | 'CONFLICT'
  | 'INTERNAL'
  | 'UPSTREAM_UNAVAILABLE'

interface ApiEnvelope<T> {
  code: string
  message: string | null
  data: T
  requestId: string | null
}

/** 业务错误。带上后端给的中文文案，页面可以直接展示。 */
export class ApiError extends Error {
  readonly code: string
  readonly status: number

  constructor(code: string, message: string, status: number) {
    super(message)
    this.name = 'ApiError'
    this.code = code
    this.status = status
  }
}

/** 读本地 token。键名与错题本页保持一致（zhidu_token）。 */
export function getToken(): string {
  return localStorage.getItem('zhidu_token') || ''
}

export function setToken(token: string): void {
  localStorage.setItem('zhidu_token', token)
}

export function clearToken(): void {
  localStorage.removeItem('zhidu_token')
  localStorage.removeItem('zhidu_user')
  localStorage.removeItem('zhidu_course_id')
}

/**
 * 401 时统一回登录页。
 *
 * 只做一次跳转判断，避免多个并发请求各自跳一次。
 */
function handleUnauthenticated(): void {
  clearToken()
  if (location.pathname !== '/login') {
    const back = encodeURIComponent(location.pathname + location.search)
    location.href = `/login?redirect=${back}`
  }
}

export interface RequestOptions {
  method?: 'GET' | 'POST' | 'PATCH' | 'DELETE'
  /** 普通 JSON 请求体。传 FormData 时请用 upload()。 */
  body?: unknown
  /** 查询参数。值为 undefined / null / '' 的会被丢掉。 */
  query?: Record<string, string | number | boolean | undefined | null>
  /** 默认 true。登录/注册这类公开接口传 false，避免 401 跳转。 */
  auth?: boolean
}

function buildUrl(path: string, query?: RequestOptions['query']): string {
  if (!query) return `${BASE}${path}`
  const params = new URLSearchParams()
  for (const [k, v] of Object.entries(query)) {
    if (v === undefined || v === null || v === '') continue
    params.set(k, String(v))
  }
  const qs = params.toString()
  return qs ? `${BASE}${path}?${qs}` : `${BASE}${path}`
}

/** 发 JSON 请求，返回 data。 */
export async function request<T>(path: string, options: RequestOptions = {}): Promise<T> {
  const { method = 'GET', body, query, auth = true } = options

  const headers: Record<string, string> = {}
  if (body !== undefined) headers['Content-Type'] = 'application/json'
  if (auth) {
    const token = getToken()
    if (token) headers['Authorization'] = `Bearer ${token}`
  }

  let res: Response
  try {
    res = await fetch(buildUrl(path, query), {
      method,
      headers,
      body: body === undefined ? undefined : JSON.stringify(body),
    })
  } catch {
    // 网络层失败（服务没起 / 断网）——与业务错误分开说，方便排查
    throw new ApiError('NETWORK', '连不上服务，请确认后端已启动（8081）', 0)
  }

  // 401 有两种完全不同的含义，不能合并成一句：
  //
  //   1. 带着 token 的请求被判失效 → "登录已过期"，要清 token 并跳登录页
  //   2. **公开接口**（login / register，auth:false）返回 401
  //      → 这是"用户名或密码错误"，是业务结果，不是会话过期
  //
  // 早先这里不看 `auth` 标志，一律抛"登录已过期"，
  // 于是用户输错密码时看到的是"登录已过期，请重新登录"——
  // 完全误导，会让人以为要重新登录，其实是密码错了。
  //
  // 公开接口的 401 必须**把后端原文案带出来**，所以这里不拦，落到下面
  // 统一解析 ApiResponse 信封的分支，由后端决定说什么。
  if (res.status === 401 && auth) {
    handleUnauthenticated()
    throw new ApiError('UNAUTHENTICATED', '登录已过期，请重新登录', 401)
  }

  let envelope: ApiEnvelope<T> | null = null
  try {
    envelope = (await res.json()) as ApiEnvelope<T>
  } catch {
    // 非 JSON 响应（502 网关错误页之类）
  }

  if (!res.ok || !envelope || envelope.code !== 'OK') {
    const code = envelope?.code || `HTTP_${res.status}`
    const message = envelope?.message || `请求失败（${res.status}）`
    throw new ApiError(code, message, res.status)
  }

  return envelope.data
}

/**
 * 上传文件（multipart）。
 *
 * 单独一个函数是因为 multipart 不能设 Content-Type——浏览器要自己加 boundary。
 */
export async function upload<T>(
  path: string,
  file: File,
  fields: Record<string, string | number | undefined> = {},
): Promise<T> {
  const form = new FormData()
  form.append('file', file)
  for (const [k, v] of Object.entries(fields)) {
    if (v === undefined || v === null || v === '') continue
    form.append(k, String(v))
  }

  const token = getToken()
  let res: Response
  try {
    res = await fetch(`${BASE}${path}`, {
      method: 'POST',
      headers: token ? { Authorization: `Bearer ${token}` } : {},
      body: form,
    })
  } catch {
    throw new ApiError('NETWORK', '连不上服务，请确认后端已启动（8081）', 0)
  }

  if (res.status === 401) {
    handleUnauthenticated()
    throw new ApiError('UNAUTHENTICATED', '登录已过期，请重新登录', 401)
  }

  let envelope: ApiEnvelope<T> | null = null
  try {
    envelope = (await res.json()) as ApiEnvelope<T>
  } catch {
    // 忽略
  }

  if (!res.ok || !envelope || envelope.code !== 'OK') {
    const code = envelope?.code || `HTTP_${res.status}`
    const message = envelope?.message || `上传失败（${res.status}）`
    throw new ApiError(code, message, res.status)
  }
  return envelope.data
}

/**
 * 下载一个文件（接口返回二进制/文本流，不是 JSON 信封）。
 *
 * <p><b>为什么不能用 `<a href>` 直接指向接口</b>：接口要 `Authorization` header，
 * 而 `<a>` / `window.open` 带不了自定义 header，浏览器会拿到 401。
 * 所以必须 fetch 一次、把流读成 Blob、再造一个临时 objectURL 触发下载。
 *
 * <p><b>文件名怎么来的</b>：后端在 `Content-Disposition` 里同时给了
 * ASCII 兜底名和 RFC 5987 的 `filename*=UTF-8''...`，这里优先读后者
 * （中文名才不会变成下划线），读不到再退回前者。
 *
 * <p>失败时后端仍然返回 JSON 信封（如 403 / 404），所以要先看 content-type。
 */
export async function download(
  path: string,
  query?: RequestOptions['query'],
): Promise<{ fileName: string }> {
  const token = getToken()
  let res: Response
  try {
    res = await fetch(buildUrl(path, query), {
      method: 'GET',
      headers: token ? { Authorization: `Bearer ${token}` } : {},
    })
  } catch {
    throw new ApiError('NETWORK', '连不上服务，请确认后端已启动（8081）', 0)
  }

  if (res.status === 401) {
    handleUnauthenticated()
    throw new ApiError('UNAUTHENTICATED', '登录已过期，请重新登录', 401)
  }

  const contentType = res.headers.get('Content-Type') || ''

  // 出错时后端给的是 JSON 信封，照常解析并把文案带出来
  if (!res.ok || contentType.includes('application/json')) {
    let envelope: ApiEnvelope<unknown> | null = null
    try {
      envelope = (await res.json()) as ApiEnvelope<unknown>
    } catch {
      // 非 JSON 的错误体（网关错误页），下面用状态码兜底
    }
    throw new ApiError(
      envelope?.code || `HTTP_${res.status}`,
      envelope?.message || `下载失败（${res.status}）`,
      res.status,
    )
  }

  const fileName = parseFileName(res.headers.get('Content-Disposition')) || 'download'

  const blob = await res.blob()
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = fileName
  a.style.display = 'none'
  document.body.appendChild(a)
  a.click()
  document.body.removeChild(a)
  // 立刻 revoke 在部分浏览器会中断下载，延后一拍
  setTimeout(() => URL.revokeObjectURL(url), 10_000)

  return { fileName }
}

/** 从 Content-Disposition 取文件名，优先 RFC 5987 的 filename*。 */
function parseFileName(disposition: string | null): string {
  if (!disposition) return ''
  const star = /filename\*=UTF-8''([^;]+)/i.exec(disposition)
  if (star?.[1]) {
    try {
      return decodeURIComponent(star[1])
    } catch {
      // 编码坏了就退回下面的普通 filename
    }
  }
  const plain = /filename="?([^";]+)"?/i.exec(disposition)
  return plain?.[1] ? plain[1].trim() : ''
}

/** 把任意异常转成可展示的中文文案。 */
export function errorText(e: unknown): string {
  if (e instanceof ApiError) return e.message
  if (e instanceof Error) return e.message
  return '出了点问题，请重试'
}
