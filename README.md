# 知渡 ZhiDu · 教师学生双端 RAG 教学支持系统

> 浙理 AI 校园黑客大赛 · 赛题一｜教育教学与学习支持
> 一支三人小队，6 天（2026-12-14 ~ 12-20）从零到可演示。

---

## 一句话

**给学习通装一个会查资料、会调工具、会说清楚出处、还会帮你排复习计划的助教。**

---

## 它解决什么问题

大学生期末复习的真实困境不是"没有资料"，而是**资料太多、没有针对性**：老师传的 12 个 PPT、3 份习题、1 本教材，学生不知道哪些是考点、从哪看起、看完掌握没有。

市面上的工具要么只能"上传资料后问答"（学生还是得自己想问题），要么是通用网课（和本校老师的资料无关）。

**知渡把老师上传的资料变成一条可执行的复习路线**：自动抽取考点 → 按你的薄弱点和剩余天数排成逐日计划 → 每天只给你今天该看的片段（带原文出处）和 3 道自测题 → 答错的知识点自动加重到后面的计划里。

---

## 快速开始（本地）

> 详细步骤见各子目录 README；这里是最短路径。

### 0. 前置

| 工具 | 版本 | 说明 |
|---|---|---|
| JDK | **17**（不要 25） | JDK 25 会报 `TypeTag :: UNKNOWN` |
| Maven | 3.8+ | |
| Node | 18+ | |
| pnpm | 8+ | |
| Go | 1.21+ | |
| Python | 3.10+ | |
| Docker | 24+ | Windows 建议走 WSL2 |
| Ollama | 最新 | 本地 embedding，需 `qwen3-embedding:0.6b` |

### 1. 起中间件

```bash
cd scripts
docker compose up -d mysql redis minio
```

> **Windows + Docker Desktop 用户注意**：调用 Ollama 的服务必须用 `network_mode: host`，
> 否则容器内连不上宿主机的 `127.0.0.1:11434`（这是实测踩过的坑）。

### 2. 建库

```bash
mysql -h 127.0.0.1 -P 3306 -u root -p < scripts/init-schema.sql
```

### 3. 起四个服务

| 服务 | 目录 | 端口 | 命令 |
|---|---|---|---|
| 前端 dev | `frontend/` | 9527 | `pnpm install && pnpm dev` |
| Go 边缘层 | `edge-go/` | 8080（对外）/ 7000（内网） | `go run ./cmd/edge` |
| Java 主服务 | `backend-java/` | 8081（内网） | `mvn spring-boot:run` |
| Python Agent | `agent-python/` | 8090（内网） | `uvicorn app.main:app --port 8090` |

浏览器打开 `http://localhost:9527`。

---

## 仓库结构

```
zhidu/
├── backend-java/     Java 主服务（知识层）：RAG、复习生成、课程/文件夹/权限
├── edge-go/          Go 边缘层：WebSocket Hub、断线回放、静态托管
├── agent-python/     Python 智能层：Agent 工具循环、skill、掌握度
├── frontend/         Vue3 前端：教师端 + 学生端
├── docs/             设计文档、接口契约、创作日志
├── scripts/          docker-compose、建库 SQL、一键启动
└── shared-data/      演示用课件与合成数据（大文件不入库）
```

**三层架构的分工理由**：

| 层 | 职责 | 为什么单独拆 |
|---|---|---|
| Go 边缘层 | WS 握手、seq 编号、断线重放、静态托管 | 长连接管理与 RAG 是两件事，混在一起会让 Java 的线程模型很难看 |
| Java 知识层 | 解析、切片、向量化、检索、复习生成、业务 | 复用 PaiSmart 的成熟链路 |
| Python 智能层 | function-calling 循环、工具、skill | Agent 生态在 Python，且工具循环需要快速迭代 |

---

## 文档索引

| 文档 | 内容 |
|---|---|
| [01-赛题与项目选型方案](docs/01-赛题与项目选型方案.md) | 为什么选赛题一、三个候选方案对比、推荐方案完整设计 |
| [02-PaiSmart复用与参考清单](docs/02-PaiSmart复用与参考清单.md) | 哪些抄、哪些改写、哪些坑（含文件路径与行号） |
| [03-小组分工与实施计划](docs/03-小组分工与实施计划.md) | 角色、三服务接口契约、协作规约、风险、答辩预案 |
| [04-执行计划-知渡](docs/04-执行计划-知渡.md) | 6 天逐日施工图、部署瘦身方案、提交材料生产计划 |
| [05-创作过程记录采集规范](docs/05-创作过程记录采集规范.md) | 每日模板、截图清单、六个阶段素材要求 |
| [CONTRIBUTING](CONTRIBUTING.md) | **三个人怎么协作（必读）** |

---

## 开源与致谢

本项目在架构与部分工程实现上参考了开源项目 **PaiSmart**（作者：itwanger，仓库
`https://github.com/itwanger/PaiSmart`，许可证：Apache License 2.0）。

复用的模块与本届新增内容详见 [docs/02-PaiSmart复用与参考清单.md](docs/02-PaiSmart复用与参考清单.md) 第五节。
完整许可证文本见 `LICENSE-PaiSmart.txt`。

---

## 已知限制

- 线上部署为 **2 vCPU / 4 GiB 精简版**：砍掉 Elasticsearch（改用 MySQL ngram 全文 + 内存暴力余弦）与 Kafka（改用轮询表），完整功能请本地运行
- **不支持多模态**（图片理解 / 图片生成），明确列为未实现部分
- 检索为单机内存实现，面向单课程演示场景，规模化需替换 `SearchBackend` 实现
- 余额与账本无自动对账（PaiSmart 遗留问题，未修复）

---

## 许可证

本项目代码：见 `LICENSE`。
参考的 PaiSmart：Apache License 2.0，见 `LICENSE-PaiSmart.txt`。
