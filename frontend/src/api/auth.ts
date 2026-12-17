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

/** 登录并落本地。 */
export async function login(username: string, password: string): Promise<SessionUser> {
  const data = await request<LoginResult>('/auth/login', {
    method: 'POST',
    body: { username, password },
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

export function logout(): void {
  clearToken()
}
