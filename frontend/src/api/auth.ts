/**
 * 认证相关接口。契约 §3.1。
 *
 *   POST /api/v1/auth/register   注册
 *   POST /api/v1/auth/login      登录 → {token, user}
 *   GET  /api/v1/auth/me         当前用户
 */
import { clearToken, getToken, request, setToken } from './http'

export interface SessionUser {
  id: number
  name: string
  role: 'STUDENT' | 'TEACHER' | 'ADMIN' | string
  username: string
}

export interface LoginResult {
  token: string
  expiresIn: number
  user: SessionUser
}

const USER_KEY = 'zhidu_user'

/** 图形验证码：image 是 PNG 的 data URL，直接给 img.src；答案只在服务端。 */
export interface CaptchaChallenge {
  captchaId: string
  image: string
  /** 有效期（秒），当前 300 */
  expiresIn: number
}

/**
 * 领取一张新验证码。
 *
 * 每次调用都会生成新图并作废旧题；登录失败后也要重新领——
 * 服务端校验是一次性消费，同一张码不能重复用。
 */
export async function fetchCaptcha(): Promise<CaptchaChallenge> {
  return request<CaptchaChallenge>('/auth/captcha', { auth: false })
}

/** 登录并落本地。验证码由登录页从 fetchCaptcha 领取后回填。 */
export async function login(
  username: string,
  password: string,
  captchaId: string,
  captchaCode: string,
): Promise<SessionUser> {
  const data = await request<LoginResult>('/auth/login', {
    method: 'POST',
    body: { username, password, captchaId, captchaCode },
    auth: false,
  })
  setToken(data.token)
  localStorage.setItem(USER_KEY, JSON.stringify(data.user))
  return data.user
}

/** 注册。role 只在这里选一次（STUDENT / TEACHER）。 */
export async function register(params: {
  username: string
  password: string
  realName: string
  role: 'STUDENT' | 'TEACHER'
}): Promise<number> {
  const data = await request<{ userId: number }>('/auth/register', {
    method: 'POST',
    body: params,
    auth: false,
  })
  return data.userId
}

/** 当前登录用户。刷新页面时路由守卫调它。 */
export async function fetchMe(): Promise<SessionUser> {
  const data = await request<SessionUser>('/auth/me')
  localStorage.setItem(USER_KEY, JSON.stringify(data))
  return data
}

/** 读本地缓存的用户（不发请求）。 */
export function cachedUser(): SessionUser | null {
  try {
    const raw = localStorage.getItem(USER_KEY)
    return raw ? (JSON.parse(raw) as SessionUser) : null
  } catch {
    return null
  }
}

export function isLoggedIn(): boolean {
  return Boolean(getToken())
}

/**
 * 修改自己的密码。
 *
 * 必须验旧密码：token 若被别人拿到，只验 token 就能改密等于把账号交出去。
 *
 * 改密成功后**不自动登出**——用户可能还有别的设备在线，强制全部下线体验很差。
 * 但本机的 token 仍然有效，所以调用方如果希望更彻底，
 * 可以在成功后自己调一次 {@link logout} 再跳登录页。
 */
export async function changePassword(oldPassword: string, newPassword: string): Promise<void> {
  await request('/auth/password', {
    method: 'POST',
    body: { oldPassword, newPassword },
  })
}

/**
 * 退出登录。
 *
 * <p><b>必须先调接口再删本地 token</b>：服务端靠 Authorization 头里的
 * token 才知道该吊销谁。先删本地再请求，发出去的请求就没凭证了，
 * token 会在到期前一直有效（等于"看起来退出了"）。
 *
 * <p>接口失败也照常清本地：用户的意图是退出，不能因为网络问题
 * 把他困在登录态里。所以这里吞掉异常。
 */
export async function logout(): Promise<void> {
  try {
    await request('/auth/logout', { method: 'POST' })
  } catch {
    // 网络失败 / 401 都无所谓，本地凭证无论如何要清
  } finally {
    clearToken()
  }
}
