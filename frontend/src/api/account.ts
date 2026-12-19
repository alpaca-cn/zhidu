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
  status: 'UNPAID' | 'PAID' | 'CANCELLED'
  createdAt: string
  paidAt: string | null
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

export async function getPackages(): Promise<{ items: WalletPackage[]; customRate: { llmPerYuan: number; embedPerYuan: number } }> {
  return request('/account/packages')
}

export async function createOrder(params: { packageCode?: string; customAmountCents?: number }): Promise<{
  orderNo: string
  packageName: string
  amountCents: number
  llmTokens: number
  embedTokens: number
  status: string
}> {
  return request('/account/orders', { method: 'POST', body: params })
}

/** 模拟支付：演示环境没有真实支付渠道，调用后直接到账。 */
export async function payOrder(orderNo: string): Promise<{ orderNo: string; status: string; paid: boolean }> {
  return request(`/account/orders/${orderNo}/pay`, { method: 'POST' })
}

export async function cancelOrder(orderNo: string): Promise<void> {
  await request(`/account/orders/${orderNo}/cancel`, { method: 'POST' })
}
