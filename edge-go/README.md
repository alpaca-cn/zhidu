# edge-go · Go 边缘层

> **归属：M2**。其他人可以读，不要在这里提交代码。

## 职责

| 能力 | 说明 |
|---|---|
| WebSocket Hub | 握手、多标签页扇出、心跳 |
| seq 编号 | per-run 从 1 单调递增，跨重连不变 |
| 断线回放 | Redis Stream（`XADD`/`XREAD`），`run.resume{lastSeq}` 补发 |
| 请求路由 | 带 `skillId` → Python，纯问答 → Java（**这是 Go 作为 BFF 的核心职责**） |
| JWT 校验 | 验签不签发，与 Java 共享 secret |
| 静态托管 | 前端 `vite build` 产物（省掉 nginx） |
| 反代 | 内网 HTTP 流单跳转发 Java/Python 的 SSE |

## 技术栈

- Go 1.21+
- 标准库 `net/http` + `gorilla/websocket`
- Redis Stream

## 端口

- **8080** 对外
- **7000** 内网

## 启动

```bash
go run ./cmd/edge
```

## 包结构约定

```
edge-go/
├── cmd/edge/main.go        入口
├── internal/
│   ├── ws/                 Hub、连接管理、帧编解码
│   ├── stream/             Redis Stream 缓冲与重放
│   ├── auth/               JWT 中间件
│   ├── proxy/              转发 Java / Python 的 SSE
│   └── httpapi/            非 WS 的 HTTP 路由
└── web/dist/               前端构建产物（.gitignore 忽略）
```

## 关键约束

1. **不做 token 中转桥**。Java/Python 的流通过内网 HTTP chunked/SSE 单跳推给 Go，Go 逐帧转 WS。**不要用 Redis Pub/Sub 传 token**——无回放无 ack，断线即丢，故障形态是"流到一半卡住"，最难解释。
2. **`seq` 绝不回退**。补发时沿用原 seq；客户端收到 `seq <= lastSeq` 直接丢弃（幂等）。
3. **背压时按优先级丢帧**：先丢 `reasoning`，再合并 `token` 中间态；`tool.*` / `citation` / `run.end` **永不丢**。
4. **Redis 挂了要能降级**：捕获错误 → 关闭回放能力 → 主链路继续跑。不要把 Redis 做成强依赖。

## 帧协议

见 `../docs/03-小组分工与实施计划.md` §2.5。信封：

```json
{"v":1,"runId":"r_xxx","seq":7,"ts":1765000000000,"type":"tool.call","data":{}}
```

## 参考

- 接口契约：`../docs/03-小组分工与实施计划.md` §2.4
- 部署配置：`../docs/04-执行计划-知渡.md` §7.1、§7.4
