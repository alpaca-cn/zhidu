# 知渡 ZhiDu · 教师学生双端 RAG 教学支持系统

> 浙理 AI 校园黑客大赛 · 赛题一｜教育教学与学习支持
> 一支三人小队，6 天（2026-12-14 ~ 12-20）从零到可演示。

---

## 一句话

**一个只认你老师资料、能说清每句答案出自第几页、还会按剩余天数帮你排复习计划的 AI 助教。**

---

## 在线作品（评审入口）

- **在线地址：** <http://121.40.103.221/>（评审期间保持在线，HTTP 80；线上为 2C4G 精简部署）
- **演示账号：** 教师 `teacher01 / 123456`（张老师）；学生 `student01 / 123456`（同学A）。登录页底部可一键填充用户名与密码，图形验证码按图片输入 4 位数字。
- **开箱即用的演示数据：** 公共资料库 4 份自编 docx/pdf → 教师“操作系统”课程含《第3章 处理机调度与死锁.pptx》（141 切片）；学生“期末冲刺”复习计划（6 天 44 考点、自测题 10 道）；作业“第三章 死锁：银行家算法练习”（学生01：AI 草稿 60 / 教师确认 88；学生02：AI 草稿 72 待确认）；3 条错题；学生01 钱包、充值订单与流水。

---

## 评测集（eval/）

仓库新增了可复现的小型评测集与结果，详见 **[eval/README.md](eval/README.md)**：

- **问答评测集 40 题**：32 道可答（公共资料库 20 + 操作系统课件 12，gold 精确到文件 + 页码 + 原文 evidence）+ 8 道资料外题（检验“资料里没有就明说”）。
- **考点 evidence**：20 个核心考点标注 + 线上「期末冲刺」计划 44 条 `review_items` 快照。
- **出题质量**：20 道《储能技术》真实课件生成题的人工核对标注（来自 2026-12-16 抽查，非实时重测）。

2026-12-24 线上重跑结果速览：检索 Recall@3 **32/32（100%）**、Recall@1 **68.8%**、MRR **0.823**；可答题 32/32 回答含 gold 文件 + 页码；资料外 8/8 明确说明资料里没有（6/8 严格止步，2/8 附免责通识）；44 条复习考点 evidence **44/44** 可在原文逐字定位；历史 20 题出题人工核对 20/20 正确。  
**口径与局限**（小样本、要点为规则匹配、考点快照非重跑等）见 `eval/README.md` 第 4、7 节；不要把该结果外推为通用准确率。

---

## 与学习通的关系

前面几版把定位写成「给学习通装一个助教」，这个说法会误导，这里说清楚：

| | 说明 |
|---|---|
| **是独立系统** | 知渡是一个完整的 Web 应用，自带登录、课程、资料库、问答界面，**不调用学习通或任何第三方教学系统的接口** |
| **形态参考了教学平台** | 课程 / 班级 / 资料库 / 作业这些是教学平台的通用形态，不是学习通独有 |
| **为什么不只做一个问答框** | 因为"针对**这门课**的问答"需要两样东西做前提：**知识边界**（只查这门课的资料，不会串课）和**权限边界**（学生只看本班资料）。没有这层结构，RAG 就退化成一个无差别的文档问答 |
| **差异在哪** | 教学平台的核心是**课程管理**，知渡的核心是**助教**——它替学生决定"今天该看哪几页、看完掌握没有" |

> 一句话：**学习通管课程，知渡管学习。**

---

## 它解决什么问题

大学生期末复习的真实困境不是"没有资料"，而是**资料太多、没有针对性**：老师传的 12 个 PPT、3 份习题、1 本教材，学生不知道哪些是考点、从哪看起、看完掌握没有。

市面上的工具要么只能"上传资料后问答"（学生还是得自己想问题），要么是通用网课（和本校老师的资料无关）。

**知渡把老师上传的资料变成一条可执行的复习路线**：自动抽取考点 → 按你的薄弱点和剩余天数排成逐日计划 → 每天只给你今天该看的片段（带原文出处）和 3 道自测题 → 答错的知识点自动加重到后面的计划里。

---

## 架构：两个服务，职责清晰

```
浏览器 (Vue3)
   │  WebSocket 单连接（流式 token / tool.call / tool.result / citation）
   ▼
Java 主服务 :8081  ──── 同时负责前端静态资源
   │   ├─ 账号、角色、课程、班级、文件夹树、权限
   │   ├─ 上传 → 解析 → 切片 → 向量化 → 检索 → 引用
   │   ├─ 复习计划：考点抽取、排期算法、出题、掌握度
   │   └─ WebSocket Hub（帧编码、seq、断线重放）
   │
   └── 内网 HTTP ──► Python Agent :8090
                        └─ function-calling 循环、工具、skill 白名单

MySQL 8（业务 + ngram 全文 + 向量 BLOB） · Redis 7 · MinIO
```

**为什么只有两个服务**：

| 决策 | 理由 |
|---|---|
| **不做 Go 边缘层** | WS Hub、seq、静态托管三件事加起来是一个 Java 工程师半天的量。单独起一个服务换来的是：多一套日志、多一条排障路径、多一份内存开销。**在 2C4G 上，少一个进程是实打实的收益** |
| **保留 Python Agent** | Agent 的工具循环、skill 加载、几十批 LLM 调用的重试与 JSON 容错，用 Python 迭代明显更快；且与 Java 通过 HTTP 解耦，Agent 挂了不拖垮主链路 |
| **Java 同时管前后端** | 只有一个后端进程，部署、CORS、鉴权都是最简单形态 |

### 两个人的后端怎么不打架

三个人都在同一个 `backend-java` 里按**包**分工，不是按语言分工：

| 谁 | 包 | 内容 |
|---|---|---|
| M1（杨斌） | `service/{parse,chunk,vector,search,rag,citation}/`、`controller/{Upload,Document,Folder,Rag}Controller` | 知识层核心 |
| M2 | `controller/{Auth,Course,Review}Controller`、`service/{auth,course,folder,review}/`、`ws/` | 业务层 + 复习排期 + WS Hub |
| M3 | `agent-python/` 全部 | Agent 与 skill |

详表见 [docs/internal/06-分工认领表.md](docs/internal/06-分工认领表.md)。

---

## 快速开始

### 方式 A：Docker Compose 一键启动（与线上同构）

```bash
# 1) 准备环境变量（不要提交到 git）
cp deploy/.env.example deploy/.env
# 编辑 deploy/.env：MYSQL_ROOT_PASSWORD / INTERNAL_TOKEN / EMBEDDING_API_KEY /
#                   LLM_BASE_URL / LLM_API_KEY / LLM_MODEL / JWT_SECRET / HTTP_PORT

# 2) 构建并启动（mysql / redis / java / agent / frontend 五个容器）
docker compose -f scripts/docker-compose.slim.yml --env-file deploy/.env up -d --build

# 3) 打开 http://localhost:${HTTP_PORT:-80}
```

首次启动会自动建表（`scripts/init-schema.sql` 的种子数据在本地开发 compose 中生效；线上 slim 部署由 Flyway/启动逻辑与 `WalletService.ensureSchema` 建表），`PublicLibraryService` 会把 `backend-java/src/main/resources/public-library/` 下 4 份预置资料入库并向量化。没有真实大模型 Key 时：问答不可用（显示“智能层暂时不可用”），但上传/解析/检索降级（BM25）/复习计划（规则模式）仍可用。

### 方式 B：本地开发（Windows + WSL，详见下文）

### 0. 前置

| 工具 | 版本 | 说明 |
|---|---|---|
| JDK | **17**（不要 25） | JDK 25 会报 `TypeTag :: UNKNOWN` |
| Maven | 3.8+ | WSL 下必须加 `-Dmaven.repo.local`，见 [踩坑记录](docs/踩坑记录-Maven在WSL下的localRepo问题.md) |
| Node | 18+ | |
| pnpm | 8+ | |
| Python | 3.10+ | 用本机 Windows 的 Python 建 venv（WSL 里缺 venv/pip） |
| Docker | 24+ | Windows 建议走 WSL2 |
| Ollama | 最新 | 需 `qwen3-embedding:0.6b` |

### 1. 起中间件

```bash
# Windows 侧没有 docker 命令时走 WSL
wsl -e bash -c "cd /mnt/e/idea/program/zhidu/scripts && docker compose up -d"
```

包含 MySQL（已开 ngram 分词）· Redis · MinIO。

### 2. 数据库

首次启动容器会自动执行 `scripts/init-schema.sql`（19 张表 + 合成种子数据），正常情况**不用手动建库**。

**验证起来了：**

```bash
docker ps --filter name=zhidu-mysql          # 应该是 Up (healthy)
docker exec -it zhidu-mysql mysql -uroot -pzhidu123456 zhidu -e "SHOW TABLES;"
```

**端口 3306 被占用？** 本机已经有 MySQL 的人在这是最常见的问题。两种解法：

```bash
# 做法 A：改宿主机端口（推荐）
cd scripts
cp .env.example .env
# 编辑 .env，把 MYSQL_HOST_PORT=3306 改成 3307
docker compose up -d mysql
# 然后改 backend-java/.env 里的 MYSQL_PORT=3307
```

```bash
# 做法 B：直接复用你本机已装的 MySQL 8
mysql -uroot -p < scripts/init-schema.sql
# 然后改 backend-java/.env 指向你的实例
```

> ⚠️ 复用已有 MySQL 必须满足：版本 8.0+、字符集 utf8mb4、**`my.cnf` 里开了 `ngram_token_size=2`**。
> 没开 ngram 的话中文全文检索会一条都查不到，且不会报错——这个坑很难排查。

**完整说明（含 6 类故障排查、端口冲突、表结构、密码错乱修复）见 [docs/数据库说明.md](docs/数据库说明.md)。**

---

### 3. 起两个服务

**Java 主服务（:8081）**

```bash
# 推荐：打包后用 java -jar 启动（比 mvn spring-boot:run 稳，不会随终端退出）
cd backend-java
mvn -Dmaven.repo.local="$HOME/.m2/repository" package -DskipTests
java -jar target/zhidu-backend-0.1.0-SNAPSHOT.jar

# 或者用一键脚本（自动清理旧进程 + 等待就绪）
bash ../scripts/start-java.sh
```

> **WSL 下必加 `-Dmaven.repo.local="$HOME/.m2/repository"`**，
> 否则会因全局 settings.xml 里的 Windows 路径而找不到依赖，
> 报一堆 `package org.springframework.boot does not exist`。
> 详见 `docs/踩坑记录-Maven在WSL下的localRepo问题.md`。

**Python Agent（:8090）**

```bash
cd agent-python
python -m venv .venv
.venv\Scripts\pip install -r requirements.txt      # Windows
.venv\Scripts\python -m uvicorn app.main:app --port 8090
```

**前端（:9527）**

```bash
cd frontend
pnpm install
node node_modules/vite/bin/vite.js --port 9527
```

浏览器打开 `http://localhost:9527`。

---

## 仓库结构

```
zhidu/
├── backend-java/     Java 主服务：RAG 核心 + 业务 + 复习 + WebSocket + 静态托管
├── agent-python/     Python Agent：function-calling 循环、工具、skill
├── frontend/         Vue3 前端：教师端 + 学生端
├── docs/             设计文档、接口契约、分工、创作日志
├── scripts/          docker-compose、建库 SQL
└── shared-data/      演示课件与合成数据（大文件不入库）
```

---

## 文档索引

### 项目文档

| 文档 | 内容 |
|---|---|
| [00-推进日志](docs/推进日志.md) | **三人共写**，每日进度与卡点，D6 汇总用 |
| [08-接口契约](docs/08-接口契约.md) | **RESTful 接口全表**、WebSocket 帧协议、错误码 |
| [07-Embedding方案定稿](docs/07-Embedding方案定稿.md) | 百炼 vs 本地 Ollama 实测对比与切换方案 |
| [02-PaiSmart复用与参考清单](docs/02-PaiSmart复用与参考清单.md) | 哪些复用、哪些重写、哪些坑（含文件行号） |
| [01-赛题与项目选型方案](docs/01-赛题与项目选型方案.md) | 选题理由、三方案对比、完整设计 |
| [03-小组分工与实施计划](docs/03-小组分工与实施计划.md) | 角色、协作规约、风险表、答辩预案 |
| [约束-PaiSmart只读不改](docs/约束-PaiSmart只读不改.md) | 参考项目禁止修改的硬约束与自查方法 |
| [踩坑记录-Maven在WSL下](docs/踩坑记录-Maven在WSL下的localRepo问题.md) | WSL 下编译报找不到 Spring 类的解法 |

### 团队内部记录

> 协作过程留档，D6 写作品说明时用。不是项目文档，见 [docs/internal/README](docs/internal/README.md)。

| 文档 | 内容 |
|---|---|
| [**06-分工认领表**](docs/internal/06-分工认领表.md) | **谁改哪个包/页面（唯一权威）** |
| [04-执行计划-知渡](docs/internal/04-执行计划-知渡.md) | 六天逐日施工图、部署瘦身方案 |
| [D1-开工清单](docs/internal/D1-开工清单.md) | 当日任务分解与验收标准 |
| [D1-解析与切片开发记录](docs/internal/D1-解析与切片开发记录.md) | 技术决策过程与走过的弯路 |
| [D0-环境验证记录](docs/internal/D0-环境验证记录.md) | 环境探针实测数据 |
| [05-创作过程采集规范](docs/internal/05-创作过程记录采集规范.md) | 日志模板与截图清单 |
| [每日节奏速查](docs/internal/每日节奏速查.md) | 打印贴墙的协作流程卡 |
| [分支与提交规范](docs/internal/分支与提交规范.md) | 分支模型、提交格式、目录归属 |
| [端口变更通知](docs/internal/端口变更通知.md) | 端口改 13306/16379，怎么正确拉取 |
| [CONTRIBUTING](CONTRIBUTING.md) | 三个人怎么协作（必读） |

---

## ⚠️ 重要约束：参考项目只读

本项目的参考实现位于 **`E:\idea\program\PaiSmart`**（赛前已有代码库）。

**该目录只读，禁止任何修改**：不修改文件、不新建文件、不执行任何 git 写操作（add/commit/checkout/reset）、不跑构建命令。

所有开发都在 **`E:\idea\program\zhidu`**（本仓库）进行。

自查方法：在 PaiSmart 目录下执行 `git status`，应始终显示 `nothing to commit, working tree clean`。
详见 [docs/约束-PaiSmart只读不改.md](docs/约束-PaiSmart只读不改.md)。

---

## 代码来源与新增内容

本项目基于团队赛前已有的 **PaiSmart** 代码库（Apache License 2.0）二次开发。该代码库位于团队成员本地，未公开发布。

**复用的部分**：分片上传与 MinIO 服务端合并、JWT 认证与组织标签树鉴权、WebSocket 流式帧协议、混合检索结构（BM25 ∥ 向量 → RRF）与引用映射、PDF 单页预览、前端聊天与知识库页面骨架。

**本届比赛新增**：教师/学生双端与班级体系、文件夹树与资料库、针对性复习模块（考点抽取 → 排期 → 出题 → 掌握度回流）、Python Agent 服务与可插拔 skill 系统、WebSocket Hub 与断线重放、本地 embedding 与降级链、作业与 AI 草稿分。

模块级的复用清单见 [docs/02-PaiSmart复用与参考清单.md](docs/02-PaiSmart复用与参考清单.md) 第五节。许可证全文见 `LICENSE`（Apache License 2.0）。

---

## 已知限制

- 线上部署为 **2 vCPU / 4 GiB 精简版**：不用 Elasticsearch（改成 MySQL ngram 全文 + 内存暴力余弦），不用 Kafka（改成轮询表）
- **不支持多模态**（图片理解 / 图片生成），明确列为未实现部分
- 检索为单机内存实现，面向单课程演示场景，规模化需替换 `SearchBackend` 实现
- **支付**：演示模式下点“演示支付（不扣真实费用）”直接到账；真实微信支付 Native（扫码）接入代码已实现（复用 PaiSmart/wechatpay-java 思路），但**默认关闭**（`WX_PAY_ENABLE=false`），需真实商户凭证 + 公网 HTTPS 回调域名后启用，见 `docs/微信支付接入说明.md`；未做订阅自动续费、分期或退款业务流程
- 余额与账本无自动对账
- **未做平台端运营管理后台**（套餐上架/租户/营收看板）；当前仅有用户级个人中心与钱包
- **未做 RAG 知识图谱可视化**：当前以引用卡、原文页码高亮、考点列表呈现可溯源
- 问答运行历史不落库（run 状态在内存）；验证码/失败计数/token 吊销表为单实例内存存储
- 无 HTTPS/域名证书；无邮箱/短信验证与忘记密码
- 上传：已实现分片上传 + 断点续传（2MB 分片 / Redis Bitmap / 本地卷 24h；接口见 `docs/08-接口契约.md` §3.4）

---

## 许可证

Apache License 2.0，全文见 `LICENSE`。
