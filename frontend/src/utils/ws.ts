/**
 * WebSocket 客户端（契约 §5）。归属：M1 保底实现。
 *
 * 为什么问答走 WS 而不是 SSE：
 *   1. 断线重连要能续 —— 重连后带 lastSeq 让服务端补发，SSE 做不到
 *   2. 同一个连接上还要能上行：停止生成、人工确认、心跳
 *   3. 后续多轮对话复用一条连接
 *
 * 帧格式（服务端 WsFrame.toMap）：
 *   {v, runId, seq, ts, type, data}
 * 客户端必须按 seq 去重（重连补发时会有重复帧）。
 */

export interface WsFrame {
  v: number
  runId: string
  seq: number
  ts: number
  type: string
  data: Record<string, unknown>
}

export type FrameHandler = (frame: WsFrame) => void

export interface WsClientOptions {
  token: string
  runId?: string
  /** 收到帧（已去重）时回调。 */
  onFrame: FrameHandler
  /** 连接状态变化。 */
  onStatus?: (status: WsStatus) => void
  /** 不可恢复的错误（如 RUN_GONE）回调。 */
  onFatal?: (code: string, message: string) => void
}

export type WsStatus = 'connecting' | 'open' | 'reconnecting' | 'closed'

/**
 * 问答连接。
 *
 * 生命周期：
 *   new QaSocket({token, runId}) → connect() → 收帧 → close()
 *
 * 重连策略：指数退避 0.5s → 1s → 2s → 4s，最多 5 次。
 * 重连时带 lastSeq，服务端会补发之后的所有帧；客户端仍按 seq 去重
 * （因为补发可能包含边界帧）。
 */
export class QaSocket {
  private readonly opts: WsClientOptions
  private ws: WebSocket | null = null
  private lastSeq = 0
  private retries = 0
  private closedByUser = false
  private pingTimer: number | null = null
  private reconnectTimer: number | null = null
  private readonly maxRetries = 5

  constructor(opts: WsClientOptions) {
    this.opts = opts
  }

  /** 当前已收到的最大 seq。 */
  get highestSeq(): number {
    return this.lastSeq
  }

  connect(): void {
    this.closedByUser = false
    this.open()
  }

  private open(): void {
    this.opts.onStatus?.(this.retries === 0 ? 'connecting' : 'reconnecting')

    const proto = location.protocol === 'https:' ? 'wss' : 'ws'
    const params = new URLSearchParams({ token: this.opts.token })
    if (this.opts.runId) params.set('runId', this.opts.runId)

    let ws: WebSocket
    try {
      ws = new WebSocket(`${proto}://${location.host}/ws?${params.toString()}`)
    } catch {
      this.opts.onStatus?.('closed')
      return
    }
    this.ws = ws

    ws.onopen = () => {
      this.retries = 0
      this.opts.onStatus?.('open')
      this.startPing()
      // 重连后补发：让服务端把 lastSeq 之后的帧重放一遍
      if (this.lastSeq > 0 && this.opts.runId) {
        this.send({ type: 'run.resume', data: { runId: this.opts.runId, lastSeq: this.lastSeq } })
      }
    }

    ws.onmessage = (ev) => {
      let frame: WsFrame
      try {
        frame = JSON.parse(String(ev.data)) as WsFrame
      } catch {
        return // 非法帧直接丢，不打断连接
      }

      if (frame.type === 'pong') return

      // seq 去重：重连补发会重复投递
      if (typeof frame.seq === 'number' && frame.seq > 0) {
        if (frame.seq <= this.lastSeq) return
        this.lastSeq = frame.seq
      }

      // 服务端明确说"接不上了"，不再重连
      if (frame.type === 'error') {
        const code = String(frame.data?.code || '')
        if (code === 'RUN_GONE' || code === 'FORBIDDEN') {
          this.opts.onFatal?.(code, String(frame.data?.message || ''))
          this.close()
          return
        }
      }

      this.opts.onFrame(frame)
    }

    ws.onclose = () => {
      this.stopPing()
      if (this.closedByUser) {
        this.opts.onStatus?.('closed')
        return
      }
      this.scheduleReconnect()
    }

    ws.onerror = () => {
      // onclose 会在其后触发，重连逻辑统一放那里
    }
  }

  private scheduleReconnect(): void {
    if (this.retries >= this.maxRetries) {
      this.opts.onStatus?.('closed')
      this.opts.onFatal?.('WS_CLOSED', '连接断开且重连失败，请重新提问')
      return
    }
    const delay = 500 * 2 ** this.retries
    this.retries += 1
    this.opts.onStatus?.('reconnecting')
    this.reconnectTimer = window.setTimeout(() => this.open(), delay)
  }

  private startPing(): void {
    this.stopPing()
    // 30 秒一次：服务端 60 秒没收到上行帧会判死连接
    this.pingTimer = window.setInterval(() => this.send({ type: 'ping' }), 30_000)
  }

  private stopPing(): void {
    if (this.pingTimer !== null) {
      window.clearInterval(this.pingTimer)
      this.pingTimer = null
    }
  }

  /** 发送上行帧。连接未就绪时静默丢弃（由调用方的 UI 状态兜底）。 */
  send(frame: { type: string; data?: Record<string, unknown> }): void {
    if (this.ws?.readyState !== WebSocket.OPEN) return
    this.ws.send(JSON.stringify(frame))
  }

  /** 停止生成。 */
  cancel(): void {
    if (!this.opts.runId) return
    this.send({ type: 'run.cancel', data: { runId: this.opts.runId } })
  }

  /** 回填人工确认。 */
  confirm(toolCallId: string, decision: 'approve' | 'reject'): void {
    if (!this.opts.runId) return
    this.send({ type: 'confirm', data: { runId: this.opts.runId, toolCallId, decision } })
  }

  /** 主动关闭（用户离开页面 / 提问结束）。 */
  close(): void {
    this.closedByUser = true
    this.stopPing()
    if (this.reconnectTimer !== null) {
      window.clearTimeout(this.reconnectTimer)
      this.reconnectTimer = null
    }
    try {
      this.ws?.close()
    } catch {
      // ignore
    }
    this.ws = null
    this.opts.onStatus?.('closed')
  }
}
