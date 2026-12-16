# frontend · Vue3 前端（教师端 + 学生端）

> **归属：三人按页面分工**（见下表）。改公共组件前先在群里说一声。

## 技术栈

- Vue 3 + TypeScript
- Vite
- Pinia
- naive-ui
- **不引入 echarts**（2Mbps 带宽装不下，图表用纯 SVG）

## 启动

```bash
pnpm install
pnpm dev          # http://localhost:9527
pnpm build        # 产物由 Java（Spring）静态托管
```

## 页面归属（**避免同一个 .vue 两人改**）

| 目录 | 页面 | 主责 |
|---|---|---|
| `src/views/login/` | 登录、注册（教师/学生角色选择） | **M1** |
| `src/views/chat/` | 问答（流式、引用、工具状态） | **M1** |
| `src/views/kb/` | 资料库（左树右列表）、上传 | **M2** |
| `src/views/review/` | 复习三页（计划表 / 今日 / 答题） | **M2** |
| `src/views/course/` | 课程、班级、作业发布 | **M2** |
| `src/views/mistake/` | 错题本、掌握度看板 | **M3** |
| `src/components/` | 公共组件 | **谁先建谁拥有，建完群里说** |
| `src/api/` | 接口封装 | **M1 统一维护**（接口契约唯一出口） |

## 目录结构（规划）

```
frontend/src/
├── api/            接口封装（M1 维护）
├── components/     公共组件（file-preview、folder-tree、markdown-viewer…）
├── layouts/        教师 / 学生两套布局
├── router/         路由 + 角色守卫
├── stores/         Pinia
├── views/
│   ├── login/
│   ├── chat/
│   ├── kb/
│   ├── review/
│   ├── course/
│   └── mistake/
├── utils/          WS 客户端、SSE 解析
└── styles/
```

## 关键约束

1. **首屏 gzip ≤ 400KB**（2Mbps 带宽硬约束）。naive-ui 按需引入、路由懒加载、关 sourcemap。
2. **WebSocket 单连接**：一个页面一条 WS，帧统一信封 `{v, runId, seq, ts, type, data}`，未知 `type` 一律忽略（向前兼容）。
3. **断线重连**：指数退避 0.5s→8s，最多 6 次；重连后发 `run.resume{runId, lastSeq}`；收到 `seq <= lastSeq` 丢弃。
4. **图片零使用**：图标全用内联 SVG 或 CSS。
5. **复用 PaiSmart 的**：`file-preview.vue`（PDF 内嵌预览）、聊天页的流式消息与引用渲染逻辑。

## 帧消费约定

| type | 前端动作 |
|---|---|
| `run.start` | 初始化 run 状态，清空消息区 |
| `citation` | **先渲染引用卡片占位**（早于正文） |
| `token` | 追加正文 |
| `reasoning` | 可选显示（折叠） |
| `tool.call` | 显示"正在检索课程资料"状态条 |
| `tool.result` | 状态条变成功/失败 + 耗时 |
| `confirm.required` | 弹确认框，回传 `confirm` 帧 |
| `run.end` | 收尾，启用输入框 |
| `error` | 按 `code` 展示（402 引导充值、429 提示稍后） |

## 参考

- 接口契约：`../docs/03-小组分工与实施计划.md` §2
- 帧协议：`../docs/03-小组分工与实施计划.md` §2.5
- 带宽预算：`../internal/04-执行计划-知渡.md` §7.3
