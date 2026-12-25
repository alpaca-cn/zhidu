/**
 * 个人中心 + 余额充值 接口（2026-12-19 补）。
 */
import { request } from './http'

export interface AccountProfile {
  id: number
  username: string
  name: string
  role: string
  createdAt?: string
}

export interface WalletLedger {
  id: number
  delta: number
  type: 'LLM' | 'EMBEDDING' | 'RECHARGE' | 'OTHER'
  reason: string
  balanceAfter: number
  createdAt: string
}

export interface WalletOrder {
  orderNo: string
  packageName: string
  amountCents: number
  llmTokens: number
  embedTokens: number
  status: 'UNPAID' | 'PAYING' | 'PAID' | 'FAILED' | 'CANCELLED' | 'EXPIRED'
  payMode?: 'DEMO' | 'WECHAT'
  expireAt?: string | null
  createdAt: string
  paidAt: string | null
}

export type PayMode = 'DEMO' | 'WECHAT'

export interface OrderDetail extends WalletOrder {
  packageCode?: string
  codeUrl?: string | null
  qrCodeDataUrl?: string | null
  transactionId?: string | null
}

export interface WalletOverview {
  llmBalance: number
  embeddingBalance: number
  llmUsedToday: number
  embeddingUsedToday: number
  llmRequestsToday: number
  today: string
  ledger: WalletLedger[]
  orders: WalletOrder[]
}

export interface WalletPackage {
  code: string
  name: string
  amountCents: number
  llmTokens: number
  embedTokens: number
  desc: string
}

export async function getProfile(): Promise<AccountProfile> {
  return request<AccountProfile>('/account/profile')
}

export async function getWallet(): Promise<WalletOverview> {
  return request<WalletOverview>('/account/wallet')
}

export async function getPackages(): Promise<{ items: WalletPackage[]; customRate: { llmPerYuan: number; embedPerYuan: number }; payMode?: PayMode }> {
  return request('/account/packages')
}

export async function createOrder(params: { packageCode?: string; customAmountCents?: number }): Promise<{
  orderNo: string
  packageName: string
  amountCents: number
  llmTokens: number
  embedTokens: number
  status: string
  payMode?: PayMode
  codeUrl?: string
  qrCodeDataUrl?: string
  expireAt?: string
}> {
  return request('/account/orders', { method: 'POST', body: params })
}

/** 演示支付：仅 WX_PAY_ENABLE=false 时可用；真实微信支付模式下后端会拒绝此调用。 */
export async function payOrder(orderNo: string): Promise<{ orderNo: string; status: string; paid: boolean; payMode?: PayMode }> {
  return request(`/account/orders/${orderNo}/pay`, { method: 'POST' })
}

/** 查询订单详情；微信模式下会触发后端向微信查单并兜底入账。 */
export async function getOrderDetail(orderNo: string): Promise<OrderDetail> {
  return request<OrderDetail>(`/account/orders/${encodeURIComponent(orderNo)}`)
}

export async function cancelOrder(orderNo: string): Promise<{ orderNo: string; status: string; canceled?: boolean }> {
  return request(`/account/orders/${encodeURIComponent(orderNo)}/cancel`, { method: 'POST' })
}
