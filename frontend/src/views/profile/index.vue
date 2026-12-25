<script setup lang="ts">
/**
 * 个人中心 + 余额充值（2026-12-19 补）。
 *
 * 左：账号信息（头像、用户名、姓名、角色、注册时间）+ 修改密码；
 * 右：额度卡片（LLM / Embedding 剩余与今日已用）+ 套餐充值 + 充值记录 + 额度流水。
 */
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { changePassword, cachedUser } from '@/api/auth'
import { errorText } from '@/api/http'
import {
  cancelOrder,
  createOrder,
  getOrderDetail,
  getPackages,
  getProfile,
  getWallet,
  payOrder,
  type AccountProfile,
  type PayMode,
  type WalletOverview,
  type WalletPackage,
} from '@/api/account'
import AppShell from '@/components/AppShell.vue'

const profile = ref<AccountProfile | null>(null)
const wallet = ref<WalletOverview | null>(null)
const packages = ref<WalletPackage[]>([])
const customRate = ref({ llmPerYuan: 2000, embedPerYuan: 1000 })
const loading = ref(true)
const errorMsg = ref('')
const notice = ref('')

const roleLabel = computed(() => {
  const r = profile.value?.role || cachedUser()?.role
  return r === 'TEACHER' ? '教师' : r === 'ADMIN' ? '管理员' : '学生'
})
const initial = computed(() => (profile.value?.name || profile.value?.username || '?').slice(0, 1))

// ---------------- 改密码 ----------------
const showPwd = ref(false)
const oldPwd = ref('')
const newPwd = ref('')
const confirmPwd = ref('')
const pwdBusy = ref(false)
const pwdError = ref('')

async function submitPwd(): Promise<void> {
  pwdError.value = ''
  if (!oldPwd.value || !newPwd.value) {
    pwdError.value = '请填写旧密码与新密码'
    return
  }
  if (newPwd.value.length < 6) {
    pwdError.value = '新密码至少 6 位'
    return
  }
  if (newPwd.value !== confirmPwd.value) {
    pwdError.value = '两次输入的新密码不一致'
    return
  }
  pwdBusy.value = true
  try {
    await changePassword(oldPwd.value, newPwd.value)
    oldPwd.value = newPwd.value = confirmPwd.value = ''
    showPwd.value = false
    notice.value = '密码已修改'
  } catch (e) {
    pwdError.value = errorText(e)
  } finally {
    pwdBusy.value = false
  }
}

// ---------------- 充值 ----------------
const selectedPkg = ref<string>('starter')
const customYuan = ref<number | null>(10)
const paying = ref(false)
/** 是否选择「自定义充值」 */
const useCustom = ref(false)
/** 当前支付模式：后端按 WX_PAY_ENABLE 下发；DEMO=演示支付，WECHAT=真实微信 Native 扫码 */
const payMode = ref<PayMode>('DEMO')
const qrOrder = ref<{ orderNo: string; packageName: string; amountCents: number; qrCodeDataUrl: string; expireAt?: string | null } | null>(null)
const qrStatus = ref('UNPAID')
const qrBusy = ref(false)
const qrMsg = ref('')
let qrTimer: number | undefined
let qrInFlight = false

function money(cents: number): string {
  return '¥' + (cents / 100).toFixed(2)
}

function fmtTokens(n: number): string {
  if (n >= 10000) return (n / 10000).toFixed(n % 10000 === 0 ? 0 : 1) + ' 万'
  return n.toLocaleString('zh-CN')
}

function fmtTime(t?: string | null): string {
  if (!t) return '—'
  return t.replace('T', ' ').slice(0, 19)
}

async function refresh(): Promise<void> {
  const [w] = await Promise.all([getWallet()])
  wallet.value = w
}

async function submitOrder(): Promise<void> {
  if (paying.value) return
  errorMsg.value = ''
  notice.value = ''
  paying.value = true
  try {
    let order
    if (useCustom.value) {
      const yuan = Number(customYuan.value || 0)
      if (yuan < 1) {
        errorMsg.value = '自定义金额至少 1 元'
        paying.value = false
        return
      }
      order = await createOrder({ packageCode: 'custom', customAmountCents: Math.round(yuan * 100) })
    } else {
      order = await createOrder({ packageCode: selectedPkg.value })
    }
    if ((order.payMode || payMode.value) === 'WECHAT') {
      if (!order.qrCodeDataUrl) throw new Error('未获取到微信支付二维码，请稍后重试')
      openQrModal({
        orderNo: order.orderNo,
        packageName: order.packageName,
        amountCents: order.amountCents,
        qrCodeDataUrl: order.qrCodeDataUrl,
        expireAt: order.expireAt,
      })
      return
    }
    await payOrder(order.orderNo)
    notice.value = `演示支付成功（未扣真实费用）：${order.packageName} 已到账`
    await refresh()
  } catch (e) {
    errorMsg.value = errorText(e)
  } finally {
    paying.value = false
  }
}

async function doCancel(orderNo: string): Promise<void> {
  try {
    errorMsg.value = ''
    const r = await cancelOrder(orderNo)
    if (r && r.status === 'PAID') notice.value = '订单已支付成功，额度已到账，不能取消'
    else notice.value = '订单已取消'
    await refresh()
  } catch (e) {
    errorMsg.value = errorText(e)
  }
}

async function doPay(orderNo: string): Promise<void> {
  try {
    errorMsg.value = ''
    await payOrder(orderNo)
    notice.value = '演示支付成功（未扣真实费用），额度已到账'
    await refresh()
  } catch (e) {
    errorMsg.value = errorText(e)
  }
}

function stopQrPolling(): void {
  if (qrTimer !== undefined) {
    window.clearInterval(qrTimer)
    qrTimer = undefined
  }
}

function closeQrModal(): void {
  stopQrPolling()
  qrOrder.value = null
  qrBusy.value = false
  qrMsg.value = ''
}

function startQrPolling(): void {
  stopQrPolling()
  qrTimer = window.setInterval(() => { void syncWxOrder(false) }, 2500)
}

function openQrModal(o: { orderNo: string; packageName: string; amountCents: number; qrCodeDataUrl?: string | null; expireAt?: string | null }): void {
  if (!o.qrCodeDataUrl) {
    errorMsg.value = '未获取到支付二维码，请稍后重试'
    return
  }
  qrOrder.value = {
    orderNo: o.orderNo,
    packageName: o.packageName,
    amountCents: o.amountCents,
    qrCodeDataUrl: o.qrCodeDataUrl,
    expireAt: o.expireAt ?? null,
  }
  qrStatus.value = 'UNPAID'
  qrMsg.value = ''
  qrBusy.value = false
  startQrPolling()
}

/** 轮询/手动同步订单；后端在微信模式下会向微信主动查单并幂等入账。 */
async function syncWxOrder(manual: boolean): Promise<void> {
  const cur = qrOrder.value
  if (!cur || qrInFlight) return
  qrInFlight = true
  if (manual) qrBusy.value = true
  try {
    const d = await getOrderDetail(cur.orderNo)
    qrStatus.value = d.status
    if (d.status === 'PAID') {
      stopQrPolling()
      const title = cur.packageName
      qrOrder.value = null
      qrBusy.value = false
      qrMsg.value = ''
      notice.value = `充值成功：${title} 已到账`
      await refresh()
    } else if (d.status === 'FAILED' || d.status === 'CANCELLED' || d.status === 'EXPIRED') {
      stopQrPolling()
      qrMsg.value = d.status === 'EXPIRED' ? '二维码已过期，请关闭后重新下单'
        : d.status === 'CANCELLED' ? '订单已取消' : '支付失败，请关闭后重新下单'
    } else if (d.status === 'PAYING') {
      qrMsg.value = '已发起支付，等待微信确认到账…'
    } else if (manual) {
      qrMsg.value = '暂未检测到支付成功，请完成微信支付后再点“我已完成支付”'
    }
  } catch (e) {
    if (manual) qrMsg.value = errorText(e)
  } finally {
    qrInFlight = false
    if (manual) qrBusy.value = false
  }
}

async function resumeWxPay(orderNo: string): Promise<void> {
  if (paying.value) return
  errorMsg.value = ''
  notice.value = ''
  paying.value = true
  try {
    const d = await getOrderDetail(orderNo)
    if (d.status === 'PAID') {
      notice.value = '订单已支付成功，额度已到账'
      await refresh()
      return
    }
    if (d.status === 'CANCELLED' || d.status === 'EXPIRED' || d.status === 'FAILED') {
      errorMsg.value = '该订单已关闭或过期，请重新下单'
      await refresh()
      return
    }
    if (d.qrCodeDataUrl) openQrModal(d)
    else errorMsg.value = '支付二维码已失效，请重新下单'
  } catch (e) {
    errorMsg.value = errorText(e)
  } finally {
    paying.value = false
  }
}

onBeforeUnmount(stopQrPolling)

const statusText: Record<string, string> = {
  UNPAID: '未支付',
  PAYING: '支付中',
  PAID: '支付成功',
  FAILED: '支付失败',
  CANCELLED: '已取消',
  EXPIRED: '已过期',
}

onMounted(async () => {
  try {
    const [p, pk] = await Promise.all([getProfile(), getPackages()])
    profile.value = p
    packages.value = pk.items
    customRate.value = pk.customRate
    payMode.value = pk.payMode || 'DEMO'
    await refresh()
  } catch (e) {
    errorMsg.value = errorText(e)
  } finally {
    loading.value = false
  }
})
</script>

<template>
  <AppShell active="profile">
    <main class="body">
      <div class="head">
        <div>
          <h1>个人中心</h1>
        </div>
      </div>

      <p v-if="errorMsg" class="msg error" role="alert">{{ errorMsg }}</p>
      <p v-if="notice" class="msg ok">{{ notice }}</p>

      <p v-if="loading" class="state">加载中…</p>

      <div v-else class="grid">
        <!-- 左：账号信息 -->
        <section class="card account">
          <div class="account-top">
            <span class="avatar">{{ initial }}</span>
            <div class="account-id">
              <h2>{{ profile?.name || '—' }}</h2>
              <span class="role-chip">{{ roleLabel }}</span>
            </div>
          </div>
          <dl class="kv">
            <div><dt>用户名</dt><dd>{{ profile?.username }}</dd></div>
            <div><dt>姓名</dt><dd>{{ profile?.name }}</dd></div>
            <div><dt>身份</dt><dd>{{ roleLabel }}</dd></div>
            <div><dt>注册时间</dt><dd>{{ fmtTime(profile?.createdAt) }}</dd></div>
          </dl>

          <button type="button" class="btn" @click="showPwd = !showPwd">
            {{ showPwd ? '取消修改' : '修改密码' }}
          </button>

          <form v-if="showPwd" class="pwd-form" @submit.prevent="submitPwd">
            <label><span>旧密码</span><input v-model="oldPwd" type="password" autocomplete="current-password" :disabled="pwdBusy" /></label>
            <label><span>新密码</span><input v-model="newPwd" type="password" autocomplete="new-password" :disabled="pwdBusy" /></label>
            <label><span>确认新密码</span><input v-model="confirmPwd" type="password" autocomplete="new-password" :disabled="pwdBusy" /></label>
            <p v-if="pwdError" class="msg error">{{ pwdError }}</p>
            <button type="submit" class="btn primary" :disabled="pwdBusy">{{ pwdBusy ? '提交中…' : '保存新密码' }}</button>
          </form>
        </section>

        <!-- 右：额度 + 充值 -->
        <section class="right-col">
          <!-- 额度卡片 -->
          <div class="tokens">
            <div class="token-card llm">
              <span class="token-label">LLM Token</span>
              <strong class="token-num">{{ wallet ? wallet.llmBalance.toLocaleString('zh-CN') : '—' }}</strong>
              <span class="token-sub">今日已用 {{ wallet ? wallet.llmUsedToday.toLocaleString('zh-CN') : 0 }} · 请求 {{ wallet?.llmRequestsToday ?? 0 }} 次</span>
            </div>
            <div class="token-card emb">
              <span class="token-label">Embedding Token</span>
              <strong class="token-num">{{ wallet ? wallet.embeddingBalance.toLocaleString('zh-CN') : '—' }}</strong>
              <span class="token-sub">今日已用 {{ wallet ? wallet.embeddingUsedToday.toLocaleString('zh-CN') : 0 }}</span>
            </div>
          </div>

          <!-- 充值套餐 -->
          <div class="card">
            <div class="card-head">
              <h2>余额充值</h2>
              <small v-if="wallet">今日额度 · {{ wallet.today }}</small>
            </div>
            <div class="pkg-list">
              <button
                v-for="p in packages"
                :key="p.code"
                type="button"
                class="pkg"
                :class="{ active: !useCustom && selectedPkg === p.code }"
                @click="useCustom = false; selectedPkg = p.code"
              >
                <span class="pkg-head"><strong>{{ p.name }}</strong><em>{{ money(p.amountCents) }}</em></span>
                <span class="pkg-tokens">LLM {{ fmtTokens(p.llmTokens) }} · Embedding {{ fmtTokens(p.embedTokens) }}</span>
                <span class="pkg-desc">{{ p.desc }}</span>
              </button>
              <button
                type="button"
                class="pkg"
                :class="{ active: useCustom }"
                @click="useCustom = true"
              >
                <span class="pkg-head"><strong>自定义充值</strong><em>灵活充值</em></span>
                <span class="pkg-tokens">1 元 = {{ customRate.llmPerYuan }} LLM · {{ customRate.embedPerYuan }} Embedding</span>
                <span class="pkg-desc">按比例赠送 Token，随时充值随时用</span>
              </button>
            </div>

            <div v-if="useCustom" class="custom-row">
              <label>
                <span>自定义金额（元）</span>
                <input v-model.number="customYuan" type="number" min="1" step="1" :disabled="paying" />
              </label>
            </div>

            <div class="pay-row">
              <button type="button" class="btn primary wide" :disabled="paying" @click="submitOrder">
                {{ paying ? '处理中…' : payMode === 'WECHAT' ? '微信支付（扫码）' : '演示支付（不扣真实费用）' }}
              </button>
            </div>
            <p v-if="payMode === 'WECHAT'" class="pay-hint">使用微信扫一扫支付，支付成功后额度自动到账。</p>
            <p v-else class="pay-hint">当前未配置微信商户，使用演示支付：点击后立即到账，不会产生真实扣款。</p>
          </div>
        </section>
      </div>

      <!-- 充值记录 -->
      <section v-if="!loading && wallet" class="card records">
        <div class="card-head"><h2>充值记录</h2></div>
        <p v-if="!wallet.orders.length" class="state small">还没有充值记录</p>
        <div v-else class="table-wrap">
          <table class="tbl">
            <thead>
              <tr><th>订单号</th><th>充值说明</th><th>金额</th><th>LLM Token</th><th>Embedding Token</th><th>状态</th><th>创建时间</th><th>操作</th></tr>
            </thead>
            <tbody>
              <tr v-for="o in wallet.orders" :key="o.orderNo">
                <td class="mono">{{ o.orderNo }}</td>
                <td>{{ o.packageName }}</td>
                <td>{{ money(o.amountCents) }}</td>
                <td>{{ fmtTokens(o.llmTokens) }}</td>
                <td>{{ fmtTokens(o.embedTokens) }}</td>
                <td><span class="status" :class="o.status.toLowerCase()">{{ statusText[o.status] || o.status }}</span></td>
                <td>{{ fmtTime(o.createdAt) }}</td>
                <td>
                  <template v-if="o.status === 'UNPAID'">
                    <button v-if="o.payMode === 'WECHAT' || payMode === 'WECHAT'" type="button" class="link-btn" :disabled="paying" @click="resumeWxPay(o.orderNo)">继续支付</button>
                    <button v-else type="button" class="link-btn" @click="doPay(o.orderNo)">演示支付</button>
                    <button type="button" class="link-btn muted" @click="doCancel(o.orderNo)">取消</button>
                  </template>
                  <template v-else-if="o.status === 'PAYING'">
                    <button v-if="o.payMode === 'WECHAT' || payMode === 'WECHAT'" type="button" class="link-btn" :disabled="paying" @click="resumeWxPay(o.orderNo)">继续支付</button>
                    <button type="button" class="link-btn muted" @click="doCancel(o.orderNo)">取消</button>
                  </template>
                  <span v-else class="muted">—</span>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>

      <!-- 额度流水 -->
      <section v-if="!loading && wallet" class="card records">
        <div class="card-head"><h2>额度流水</h2></div>
        <p v-if="!wallet.ledger.length" class="state small">还没有额度变动记录</p>
        <div v-else class="table-wrap">
          <table class="tbl">
            <thead>
              <tr><th>时间</th><th>类型</th><th>变动</th><th>余额</th><th>说明</th></tr>
            </thead>
            <tbody>
              <tr v-for="l in wallet.ledger" :key="l.id">
                <td>{{ fmtTime(l.createdAt) }}</td>
                <td>{{ l.type }}</td>
                <td :class="l.delta >= 0 ? 'plus' : 'minus'">{{ l.delta >= 0 ? '+' : '' }}{{ l.delta.toLocaleString('zh-CN') }}</td>
                <td>{{ l.balanceAfter.toLocaleString('zh-CN') }}</td>
                <td class="reason">{{ l.reason }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>

      <!-- 微信 Native 扫码支付弹窗 -->
      <div v-if="qrOrder" class="qr-mask" @click.self="closeQrModal">
        <div class="qr-modal" role="dialog" aria-modal="true" aria-label="微信扫码支付">
          <div class="qr-head">
            <h2>微信扫码支付</h2>
            <button type="button" class="qr-close" aria-label="关闭支付弹窗" @click="closeQrModal">×</button>
          </div>
          <p class="qr-title">{{ qrOrder.packageName }} · <strong>¥{{ (qrOrder.amountCents / 100).toFixed(2) }}</strong></p>
          <img class="qr-img" :src="qrOrder.qrCodeDataUrl" alt="微信支付二维码" width="260" height="260" />
          <p class="qr-tip">请使用微信“扫一扫”完成支付，支付成功后额度自动到账。</p>
          <p v-if="qrOrder.expireAt" class="qr-expire">请在 {{ fmtTime(qrOrder.expireAt) }} 前完成支付（订单号 {{ qrOrder.orderNo }}）</p>
          <p v-else class="qr-expire">订单号 {{ qrOrder.orderNo }}</p>
          <p v-if="qrMsg" class="qr-msg" :class="{ ok: qrStatus === 'PAYING' }">{{ qrMsg }}</p>
          <div class="qr-actions">
            <button type="button" class="btn primary" :disabled="qrBusy" @click="syncWxOrder(true)">
              {{ qrBusy ? '查询中…' : '我已完成支付' }}
            </button>
            <button type="button" class="btn" :disabled="qrBusy" @click="closeQrModal">稍后支付</button>
          </div>
        </div>
      </div>
    </main>
  </AppShell>
</template>

<style scoped>
.body {
  max-width: 1120px;
  margin: 0 auto;
  padding: 30px 32px 64px;
}
.head {
  margin-bottom: 20px;
}
.head h1 {
  font-size: 27px;
  margin: 0 0 8px;
  letter-spacing: -0.02em;
  color: var(--text);
}
.sub {
  margin: 0;
  font-size: 14.5px;
  color: var(--text-2);
}
.state {
  color: var(--text-3);
  font-size: 14px;
  padding: 30px 0;
  text-align: center;
}
.state.small {
  padding: 14px 0;
}
.grid {
  display: grid;
  grid-template-columns: 300px 1fr;
  gap: 18px;
  align-items: start;
}
.card {
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: 18px;
  padding: 20px 22px;
  box-shadow: 0 2px 12px rgba(46, 42, 69, 0.04);
}
.card-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  margin-bottom: 14px;
}
.card-head h2 {
  margin: 0;
  font-size: 17px;
  color: var(--text);
}
.card-head small {
  color: var(--text-3);
  font-size: 14px;
}
.account-top {
  display: flex;
  align-items: center;
  gap: 14px;
  margin-bottom: 18px;
}
.avatar {
  width: 56px;
  height: 56px;
  flex: 0 0 56px;
  display: grid;
  place-items: center;
  border-radius: 50%;
  background: linear-gradient(140deg, #e4e6ff, #c9ccff);
  color: var(--accent-700);
  font-size: 22px;
  font-weight: 700;
}
.account-id h2 {
  margin: 0 0 5px;
  font-size: 18px;
  color: var(--text);
}
.role-chip {
  display: inline-block;
  padding: 2px 9px;
  border-radius: 999px;
  background: var(--accent-50);
  color: var(--accent-700);
  font-size: 14px;
  font-weight: 600;
}
.kv {
  margin: 0 0 18px;
  display: flex;
  flex-direction: column;
  gap: 9px;
}
.kv div {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  font-size: 14px;
}
.kv dt {
  color: var(--text-3);
}
.kv dd {
  margin: 0;
  color: var(--text);
  font-weight: 500;
  text-align: right;
  word-break: break-all;
}
.btn {
  min-height: var(--ctl-h);
  padding: 0 var(--ctl-px);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 7px;
  border-radius: 12px;
  border: 1px solid var(--line-strong);
  background: #fff;
  color: var(--text-2);
  font-size: var(--fs-base);
  font-weight: 600;
  cursor: pointer;
  font-family: inherit;
  box-shadow: var(--shadow-1);
  transition: background-color var(--dur-fast) var(--ease-out),
    border-color var(--dur-fast) var(--ease-out),
    color var(--dur-fast) var(--ease-out),
    box-shadow var(--dur-fast) var(--ease-out),
    transform var(--dur-press) var(--ease-out);
}
.btn:hover {
  background: var(--surface-2);
  color: var(--text);
}
.btn.primary {
  border: 0;
  background: linear-gradient(135deg, #5961f6, #646cff 60%, #8b8cff);
  color: #fff;
  box-shadow: 0 6px 16px rgba(100, 108, 255, 0.28);
}
.btn.wide {
  width: 100%;
  height: 42px;
  font-size: 14px;
}
.btn:disabled {
  opacity: 0.6;
  cursor: default;
}
.pwd-form {
  display: flex;
  flex-direction: column;
  gap: 10px;
  margin-top: 14px;
  padding-top: 14px;
  border-top: 1px dashed var(--line);
}
.pwd-form label,
.custom-row label {
  display: flex;
  flex-direction: column;
  gap: 5px;
  font-size: 14.5px;
  color: var(--text-2);
}
.pwd-form input,
.custom-row input {
  height: 38px;
  padding: 0 11px;
  border: 1px solid var(--line-strong);
  border-radius: 9px;
  font-size: 14.5px;
  color: var(--text);
  background: #fff;
  outline: none;
}
.pwd-form input:focus,
.custom-row input:focus {
  border-color: var(--accent-600);
  box-shadow: 0 0 0 3px rgba(100, 108, 255, 0.12);
}
.right-col {
  display: flex;
  flex-direction: column;
  gap: 16px;
  min-width: 0;
}
.tokens {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 14px;
}
.token-card {
  display: flex;
  flex-direction: column;
  gap: 5px;
  padding: 16px 18px;
  border-radius: 16px;
  color: #fff;
}
.token-card.llm {
  background: linear-gradient(135deg, #646cff, #8b8cff);
}
.token-card.emb {
  background: linear-gradient(135deg, #4a52d9, #737bfd);
}
.token-label {
  font-size: 14px;
  opacity: 0.86;
  letter-spacing: 0.04em;
}
.token-num {
  font-size: 28px;
  font-weight: 700;
  line-height: 1.2;
  font-variant-numeric: tabular-nums;
}
.token-sub {
  font-size: 14px;
  opacity: 0.82;
}
.pkg-list {
  display: grid;
  grid-template-columns: repeat(2, 1fr);
  gap: 10px;
}
.pkg {
  display: flex;
  flex-direction: column;
  gap: 4px;
  text-align: left;
  padding: 12px 14px;
  border: 1.5px solid var(--line);
  border-radius: 13px;
  background: #fff;
  cursor: pointer;
  font-family: inherit;
  transition: border-color 0.14s, background 0.14s, box-shadow 0.14s;
}
.pkg:hover {
  border-color: var(--accent-400);
}
.pkg.active {
  border-color: var(--accent-600);
  background: var(--accent-50);
  box-shadow: 0 0 0 3px rgba(100, 108, 255, 0.1);
}
.pkg-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
}
.pkg-head strong {
  font-size: 14px;
  color: var(--text);
}
.pkg-head em {
  font-style: normal;
  font-size: 15px;
  font-weight: 700;
  color: var(--accent-700);
}
.pkg-tokens {
  font-size: 14px;
  color: var(--accent-700);
  font-weight: 500;
}
.pkg-desc {
  font-size: 14px;
  color: var(--text-3);
  line-height: 1.5;
}
.custom-row {
  margin-top: 12px;
}
.pay-row {
  margin-top: 14px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.records {
  margin-top: 18px;
}
.table-wrap {
  overflow-x: auto;
}
.tbl {
  width: 100%;
  border-collapse: collapse;
  font-size: 14.5px;
  white-space: nowrap;
}
.tbl th {
  text-align: left;
  padding: 8px 10px;
  color: var(--text-3);
  font-weight: 600;
  font-size: 14px;
  border-bottom: 1px solid var(--line);
}
.tbl td {
  padding: 9px 10px;
  color: var(--text-2);
  border-bottom: 1px solid var(--line);
}
.tbl tr:last-child td {
  border-bottom: 0;
}
.tbl .mono {
  font-family: var(--font-mono);
  font-size: 11.5px;
}
.plus {
  color: #1a8f5c;
  font-weight: 600;
}
.minus {
  color: #c0453a;
  font-weight: 600;
}
.status {
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 14px;
  font-weight: 600;
}
.status.paid {
  background: #e4f4ea;
  color: #1a8f5c;
}
.status.unpaid {
  background: #fdf1dd;
  color: #b97a12;
}
.status.cancelled {
  background: #f0f0f4;
  color: var(--text-3);
}
.link-btn {
  border: 0;
  background: none;
  color: var(--accent-700);
  font-size: 14.5px;
  font-weight: 600;
  cursor: pointer;
  padding: 0 6px 0 0;
  font-family: inherit;
}
.link-btn.muted {
  color: var(--text-3);
}
.reason {
  max-width: 340px;
  overflow: hidden;
  text-overflow: ellipsis;
}
.msg {
  margin: 0 0 12px;
  padding: 10px 13px;
  border-radius: 10px;
  font-size: 14px;
}
.msg.error {
  background: #fbeae7;
  color: #b0342a;
  border: 1px solid rgba(176, 52, 42, 0.16);
}
.msg.ok {
  background: #e4f4ea;
  color: #1a8f5c;
  border: 1px solid rgba(26, 143, 92, 0.16);
}
.pay-hint {
  margin: 10px 0 0;
  font-size: 13px;
  color: var(--text-3);
  line-height: 1.55;
}
.status.paying {
  background: #e8efff;
  color: #2d5bd1;
}
.status.failed,
.status.expired {
  background: #f0f0f4;
  color: var(--text-3);
}
.qr-mask {
  position: fixed;
  inset: 0;
  z-index: 1200;
  display: grid;
  place-items: center;
  padding: 20px;
  background: rgba(24, 22, 42, 0.46);
  backdrop-filter: blur(3px);
}
.qr-modal {
  width: min(430px, 100%);
  max-height: calc(100vh - 40px);
  overflow-y: auto;
  background: var(--surface, #fff);
  border: 1px solid var(--line, #e7e6ef);
  border-radius: 20px;
  padding: 22px 24px 24px;
  box-shadow: 0 24px 64px rgba(24, 22, 42, 0.24);
  text-align: center;
}
.qr-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 6px;
}
.qr-head h2 {
  margin: 0;
  font-size: 18px;
  color: var(--text);
}
.qr-close {
  border: 0;
  background: transparent;
  color: var(--text-3);
  font-size: 26px;
  line-height: 1;
  cursor: pointer;
  padding: 0 4px;
}
.qr-title {
  margin: 4px 0 14px;
  font-size: 15px;
  color: var(--text-2);
}
.qr-title strong {
  color: var(--accent-700, #4a4fc4);
  font-size: 18px;
}
.qr-img {
  display: block;
  width: 260px;
  height: 260px;
  max-width: 100%;
  margin: 0 auto 12px;
  border-radius: 14px;
  border: 1px solid var(--line, #e7e6ef);
  background: #fff;
  padding: 8px;
  box-sizing: border-box;
}
.qr-tip {
  margin: 0 0 8px;
  font-size: 14px;
  color: var(--text);
  line-height: 1.6;
}
.qr-expire {
  margin: 0 0 10px;
  font-size: 12.5px;
  color: var(--text-3);
  word-break: break-all;
}
.qr-msg {
  margin: 8px 0 12px;
  padding: 8px 12px;
  border-radius: 10px;
  font-size: 13.5px;
  color: #b0342a;
  background: #fbeae7;
  line-height: 1.5;
}
.qr-msg.ok {
  color: #2d5bd1;
  background: #e8efff;
}
.qr-actions {
  display: flex;
  gap: 10px;
  justify-content: center;
  margin-top: 14px;
}
.qr-actions .btn {
  flex: 1;
}
@media (max-width: 900px) {
  .body {
    padding: 20px 16px 48px;
  }
  .grid {
    grid-template-columns: 1fr;
  }
  .tokens {
    grid-template-columns: 1fr;
  }
  .pkg-list {
    grid-template-columns: 1fr;
  }
}
</style>
