# PaiSmart 复用与参考清单

> 参考仓库：`E:\idea\program\PaiSmart`（Spring Boot 3.4.2 / Java 17 / Vue3 + naive-ui / ES 8.10 / Kafka / MinIO / Redis / MySQL）
>
> **v2 重要变更**：本项目线上服务器只有 2 vCPU / 4 GiB，**不复用 PaiSmart 的 Elasticsearch 与 Kafka**。PaiSmart 的检索逻辑（BM25 ∥ kNN → RRF）思想保留，但实现换成 MySQL ngram 全文 + 内存暴力余弦；Kafka 的 outbox 链改成 `@Scheduled` 轮询表。详见 `04-执行计划-知渡.md` §2.2。
> **约束：只读参考，不修改、不删除、不重命名该仓库内任何文件，不执行 git 操作。**
> 本文档用途：明确"哪些能抄、怎么抄、哪些必须自己写"，以及**必须规避的已知缺陷**。

---

## 一、复用总账

| 类别 | 占比 | 内容 |
|---|---|---|
| 直接复用（逻辑不改，改包名/字段即可） | 约 45% | 分片上传与合并、JWT 认证、组织标签树鉴权、WebSocket 帧协议与断线续传、混合检索（BM25+kNN+RRF）、引用映射、PDF 单页预览、前端聊天页与知识库页 |
| 改造复用（逻辑对，业务语义要换） | 约 20% | 组织标签树 → 学院/班级/课程树；`file_upload` → 加 `folder_id`、`scope`；检索的**思想**保留但**实现换掉**（ES → MySQL ngram + 暴力余弦）；余额预扣 → 团队额度 |
| 必须新写 | 约 35% | 文件夹树、班级成员与选课、作业与提交、教师角色、AI 草稿分与教师确认、Agent 服务（Python）、skill 系统、WebSocket Hub（Java 侧）、复习计划/出题工具 |

---

## 二、可直接复用的模块（附文件与行号）

### 2.1 分片上传链路（工作量最大、最值得抄）

| 能力 | 文件 | 行号 |
|---|---|---|
| 上传接口 | `src/main/java/com/yizhaoqi/smartpai/controller/UploadController.java` | 75–198 |
| 分片上传逻辑 | `service/UploadService.java` #uploadChunk | 79–172 |
| 断点续传状态（Redis BitMap + `chunk_info`） | 同上 `isChunkUploaded` / `getUploadedChunks` / `getTotalChunks` | 280–297 / 351–414 / 470–492 |
| 合并接口 | `UploadController.mergeFile` | 265–441 |
| MinIO 服务端合并 | `UploadService.mergeChunks`（`composeObject`） | 533–631 |
| 合并后清理 | 同上 | 694–737 |

**抄法**：整块拿走，只改包名与 `orgTag` → `courseId/folderId` 字段名。这套代码的坑（并发分片、幂等、断点恢复）作者已经踩过。

### 2.2 认证与鉴权

| 能力 | 文件 | 行号 |
|---|---|---|
| JWT 生成（claims: userId/role/orgTags/primaryOrg） | `utils/JwtUtils.java` | 63–75 |
| 资源级过滤器 | `config/OrgTagAuthorizationFilter.java` | 全文（关键分支 148–189、317–324） |
| 用户有效标签递归（含父级） | `service/OrgTagCacheService.java` | 136–202 |
| 组织标签树接口 | `service/UserService.java` #getOrganizationTagTree | 482–515 |
| 过滤器注册顺序 | `config/SecurityConfig.java` | 82–84 |

**⚠️ 必须修的两个坑**：
1. **两套鉴权口径不一致**：过滤器按 tag **精确 contains**（317–324），检索按**有效标签（含递归父级）**。方案 A 统一走"有效标签"口径，把过滤器里的 `isUserAuthorized` 改成调用 `getUserEffectiveOrgTags`。
2. **JWT 内嵌 orgTags + 24h 缓存**（`JwtUtils:70`、`OrgTagCacheService:32`）：教师改班级成员后，学生旧 token 仍带旧标签。方案 A 需在改成员时**主动失效 Redis 缓存 key `user:effective_org_tags:*`**。

### 2.3 WebSocket 流式与断线续传（方案 A 的通道基础）

| 帧 | 文件位置 | 字段 |
|---|---|---|
| `start` | `service/ChatHandler.java` 911–918 | generationId, conversationId, timestamp；续传时带 `resumed:true` + 已有 `content` |
| `chunk` | 920–932 | generationId, conversationId, chunk |
| `tool_call` | 934–948 | tool, toolCallId, status(executing/success/failed) |
| `completion` | 950–974 | status(finished/failed), message, referenceMappings |
| `error` | 976–1000 | code 402（余额不足）+ action:"recharge"；code 429 + retryAfterSeconds |
| `document_status` | `service/reliability/DocumentStatusNotifier.java` 109–121 | 索引进度推送 |

| 能力 | 文件 | 行号 |
|---|---|---|
| 连接注册与多标签页扇出 | `service/ChatSessionRegistry.java` | 67–89 |
| 生成态快照与幂等 | `service/ChatGenerationStateService.java` | 22–24 / 57–83 |
| 握手 + 每条消息二次校验 token | `handler/ChatWebSocketHandler.java` | 39–45 / 91–97 |
| 前端 WS 分发主逻辑 | `frontend/src/views/chat/modules/input-box.vue` | 296–342 |
| 前端重连与心跳 | `frontend/src/store/modules/chat/index.ts` | 253–306 |

**抄法**：帧协议与前端接收逻辑**逐字复刻**，新增 `confirm.required` 与 `tool.result` 两种帧（用于人工确认与工具结果展示）。`seq` 字段是 PaiSmart 没有的，需要新增。

### 2.4 RAG 检索链路

| 能力 | 文件 | 行号 |
|---|---|---|
| 解析切块（Tika 流式 SAX，父块 1MB / 子块 512 字 / 100 重叠） | `service/ParseService.java` | 122–151 / 186–233 / 596–605 |
| 中文语义切分 | 同上 `splitTextIntoChunksWithSemantics` | 719–739 |
| 向量化（分页批量） | `service/VectorizationService.java` | 79–132 / 165–208 |
| embedding HTTP 客户端（OpenAI 兼容） | `client/EmbeddingClient.java` | 97–180（`/embeddings` 在 174） |
| ES 批量索引 | `service/ElasticsearchService.java` | 33–69 |
| 混合检索（BM25 ∥ kNN → RRF → rerank → 阈值） | `service/HybridSearchService.java` | 152–195 / 175–176 / 236–303 / 316–328 / 383–400 |
| 权限过滤（检索侧唯一口径） | 同上 `buildPermissionFilter` | 405–417 |
| 引用编号与映射 | `ChatHandler.appendReferencesFromSearchTool` | 418–453 |

**抄法建议**：
- **保留** `buildPermissionFilter` 的三段式（owner / public / orgTag），扩展成四段（加 `courseId` / `folderId IN subtree`）。
- **可砍** rerank 与四级降级（236–303）：6 天内少一个 DashScope Key、少一类超时。RRF 融合保留（20 行，性价比高）。
- **不走 ES**（2C4G 装不下）。`HybridSearchService` 只抄**结构**：两路召回 → RRF 融合 → 引用映射；底层换成 `MysqlMemorySearchBackend`（`backend-java/.../search/`），向量维度从 2048 改成 **1024**（qwen3-embedding:0.6b）。
- `SearchBackend` 必须做成接口（`index` / `deleteByDocument` / `keywordSearch` / `vectorSearch`），保证答辩时能说"检索是可替换的"。

### 2.5 前端页面

| 页面 | 文件 | 复用度 | 改造点 |
|---|---|---|---|
| 聊天 `/chat` | `frontend/src/views/chat/index.vue` + 5 个 module | **高** | 加"检索范围"下拉（我的库/班级库/全部）、加确认弹窗 |
| 知识库 `/knowledge-base` | `views/knowledge-base/index.vue`（579 行）+ upload-dialog + search-dialog | **中高** | 表格改成**左侧文件夹树 + 右侧文件列表**；上传弹窗的"归属"从 orgTag 改成 folder |
| 组织标签 `/org-tag` | `views/org-tag/index.vue` + org-tag-operate-dialog | **高** | 改造成"学院/班级/课程"三级管理后台 |
| 登录 `_builtin/login` | 含 register / pwd / code | **高** | 加"教师/学生"角色选择 |
| 个人中心 `/personal-center` | `views/personal-center/index.vue`（351 行） | 中 | 余额/流水可留，订阅计划自己写 |
| 用户管理 `/user` | `views/user/index.vue`（179 行） | 中 | 加"角色""所属班级"列 |
| 通用组件 | `components/custom/file-preview.vue`（713 行，PDF 内嵌）、`org-tag-cascader.vue` | **高** | 直接搬 |

### 2.6 微信支付 Native 扫码（2026-12-25 新增复用）

| 能力 | PaiSmart 文件 | 知渡落地 |
|---|---|---|
| 支付配置/私钥读取（文件/文本/Base64） | `config/WxPayConfig.java`、`application.yml` 的 `wx.pay` | `service/wallet/WxPayProperties.java`，环境变量 `WX_PAY_*`，默认 `enable=false` 走演示支付 |
| Native 下单 / 查单 / 关单 / 回调解密验签 | `service/WxPayService.java`（`wechatpay-java:0.2.17`） | `service/wallet/WxPayService.java`，补了 `timeExpire`、`closeOrder`、回调 appId/mchId 校验、服务端 ZXing 二维码 |
| 充值控制器流程 | `controller/RechargeController.java`、`service/RechargeService.java` | `AccountController` + `WalletService`：沿用知渡 `wallet_orders` / `wallet_accounts` / `token_ledger`，不搬 PaiSmart 的用户 token 体系 |
| 前端二维码/轮询 | `frontend/src/views/recharge/index.vue`（`qrcode.vue`） | `frontend/src/views/profile/index.vue` 弹窗展示后端 PNG 二维码 + 2.5s 轮询 + “我已完成支付”；未引入前端 QR 依赖 |

**必须规避的 PaiSmart 缺陷**：轮询查单成功后会无条件 `paySuccessCallback` 加 token，重复查单/回调会重复入账——知渡改为订单行 `FOR UPDATE` + 状态判定 + 幂等 `creditWechatOrder`；微信模式下禁止调用模拟支付接口；取消前先查单再关单。PaiSmart 未实现退款业务流程，知渡同样暂不包含。

---

## 三、必须自己写（PaiSmart 完全没有）

> 以下每一条都经过全仓搜索确认（`folder`/`class_`/`assignment`/`homework`/`image_url`/`vision`/`skill` 均 0 命中）。

| 缺口 | 证据 | 方案 A 的做法 |
|---|---|---|
| **文件夹树** | `file_upload` 表无任何层级字段（`ddl.sql` 26–52） | 新建 `folders` 表，物化路径 `path=/1/5/12/`，子树查询 `LIKE '/1/5/%'` |
| **班级 / 课程** | 全仓无 `class`/`course` 实体 | 新建 `courses` + `course_members`；一间教室 = 一个 `org_tag` + 一个资料库根 |
| **作业 / 提交** | 无 `assignment` 相关代码 | 新建 `assignments` + `submissions` |
| **教师角色** | `User.Role` 只有 `USER, ADMIN`（`model/User.java:40–42`） | 扩成 `TEACHER, STUDENT, ADMIN` |
| **AI 草稿分 + 教师确认** | 无评分逻辑 | `submissions` 分 `draft_score` / `final_score` / `teacher_confirmed` 三列 |
| **多模态（图片理解）** | `FileTypeValidationService` 明确拒绝 jpg/png（56–83）；`buildReActRequest` 无 `image_url`（382–408） | **降级为 P2/展望**，6 天不做 |
| **Skill 系统** | 无 skill 注册/发现机制 | Python 侧自研 `skills/*/skill.md` + frontmatter 白名单 |
| **SSE** | 全仓 0 处 `SseEmitter` | 内网 Java→Go 用 SSE，对外只暴露 WS |
| **方法级鉴权** | 0 处 `@EnableMethodSecurity` / `@PreAuthorize` | 新接口用 URL 级 + 服务内显式校验，别引入新机制 |
| **本地 embedding** | 全仓无 ONNX/DJL | 接 Ollama `qwen3-embedding:0.6b`（1024 维） |

---

## 四、必须规避的已知缺陷（PaiSmart 遗留问题）

| # | 缺陷 | 位置 | 规避方式 |
|---|---|---|---|
| 1 | **PDF 解析强依赖外部 `lit` CLI**，未安装则真实 PDF 上传直接失败 | `ParseService.java` 336–339 / 336–391 | 交付 PDFBox `PDFTextStripper` 兜底。**这是演示最大风险点**；演示资料优先用 DOCX/PPTX（Tika 直读更稳） |
| 2 | **ES 字段名不一致**：映射写 `isPublic`，实际序列化成 `public` | `entity/EsDocument.java:25` vs `knowledge_base.json:47` | 已不用 ES，此坑自动规避；**若将来换回 ES 必须修**。新建表时 `scope` / `is_public` 命名别犯同类不一致 |
| 3 | `ddl.sql` 缺 3 张表：`conversations`、`conversation_sessions`、`invite_codes` | 靠 `ddl-auto=update` 启动建表 | 自己补全 DDL，别依赖自动建表 |
| 4 | `document_vectors.chunk_context` 列实体有、DDL 无 | `model/DocumentVector.java:43–44` | 建表时补上 |
| 5 | Kafka outbox 链路（认领/心跳/指数退避/死信）依赖 Kafka | `FileProcessingOutboxService` / `VectorizationLeaseService` | **砍 Kafka**。`task_queue` 表 + `@Scheduled` 5 秒轮询；认领用**条件 UPDATE**（影响行数=1 才算抢到），指数退避与死信字段照抄 |
| 6 | 全局预算 Redis key TTL 非原子（历史 bug，已修但模式仍在） | `UsageQuotaService` 43–47 | 若复用，直接用 Lua 原子脚本版本 |
| 7 | 余额（Redis）与账本（MySQL）可能漂移，无对账 | `UserTokenService` | 6 天不做对账，但**要在作品说明的"已知限制"里写明** |
| 8 | 聊天记录历史只存 Redis 最近 20 条 | `ChatHandler.java` 824–827 | 演示够用；如需长期历史，落 MySQL `conversations` |
| 9 | 系统状态/用户活跃接口返回硬编码假数据 | `AdminController` 162–227 | **不要抄**，作业演示会被评委问穿 |
| 10 | 前端 `sockert.js` 是无关的示例 WS echo 服务器，属死文件 | `frontend/src/sockert.js` | 不要带进代码包 |

---

## 五、许可证与署名（**必须写进作品说明**）

| 事实 | 证据 |
|---|---|
| 根 `LICENSE` 是 **Apache-2.0** 全文，但版权行是模板占位（`Copyright [yyyy] [name of copyright owner]`），未填实际版权人 | `LICENSE:1–3、189` |
| `frontend/package.json` 原先声明 **MIT**，与本项目所用的 Apache-2.0 不一致；本项目统一按 **Apache-2.0** 处理 | `frontend/package.json:6–18` |
| README 自述"在公开课程项目基础上参与开发""基础代码版权归原作者" | `README.md:1–5` |
| **无 NOTICE 文件** | 根目录列表 |

### 作品说明里必须出现的一段话（模板）

> 本项目基于团队赛前已有的 **PaiSmart** 代码库（Apache License 2.0）二次开发，该代码库位于团队成员本地，未公开发布。
>
> **复用的部分**：分片上传与 MinIO 服务端合并、JWT 认证与组织标签树鉴权、WebSocket 流式帧协议与断线续传、混合检索结构（BM25 ∥ 向量 → RRF 融合）与引用映射、PDF 单页预览、前端聊天与知识库页面骨架。上述代码遵循 Apache-2.0 许可使用，并在本项目中被修改以适配教学场景（组织标签树改为学院/班级/课程三级、文件表增加文件夹层级、检索底层由 ES 改为 MySQL ngram + 内存暴力余弦、embedding 从 2048 维切换为本地 1024 维模型）。
>
> **本届比赛新增**：教师/学生双端与班级体系、文件夹树与资料库、针对性复习模块（考点抽取 → 排期 → 出题 → 掌握度回流）、作业发布与提交、AI 草稿分与教师确认机制、Python Agent 服务与可插拔 skill 系统、WebSocket Hub 与断线重放、本地 embedding 与降级链。
>
> 许可证全文见代码包 `LICENSE`（Apache License 2.0）。

### 代码包脱敏清单（提交前逐项勾）

- [ ] 删除 `docs/`（PaiSmart 的教程、简历 `resume.md`、面试笔记 `interview*.md`、原作者营销文案 `paismart.md`、评测报告 `eval-reports/`）
- [ ] 删除 `frontend/src/sockert.js`、所有 `*.bak`
- [ ] 清空 `.env`、`application*.yml` 中的 API Key、数据库密码（保留 `.env.example`）
- [ ] 删除 `target/`、`frontend/node_modules/`、`logs/`
- [ ] 全仓搜索学号、真实姓名、手机号，替换为合成数据
- [ ] 附 `LICENSE`（Apache-2.0 原文，版权行已填）

---

## 六、复用策略一句话版（实际 6 天）

**Java 抄 60%（上传/鉴权/WS/检索结构/前端骨架），Go 新写边缘层与部署，Python 新写 Agent、skill 与复习链路。不要碰 PaiSmart 的计费订阅、Kafka 重构、多模态——这三个都是 6 天内做不完且不影响主线的。检索底层必须换成 MySQL（2C4G 装不下 ES）。**

---

*文档版本 v2 · 2026-12-14 · 变更：因线上服务器 2C4G，检索底层由 ES 改为 MySQL ngram + 内存暴力余弦，Kafka 改为轮询表；相关缺陷条目同步更新*
