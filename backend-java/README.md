# backend-java · Java 主服务（知识层）

> **归属：M1（队长）**。其他人可以读，不要在这里提交代码。

## 职责

| 能力 | 说明 |
|---|---|
| 账号与课程 | 注册/登录（JWT）、教师/学生角色、建课、邀请码加入 |
| 资料库 | 文件夹树（物化路径）、分片上传与断点续传（Redis Bitmap + 本地卷）、原文件预览 |
| 文档处理 | Tika 解析、中文切片、Ollama 向量化、异步任务轮询 |
| 检索 | MySQL ngram 全文 + 内存暴力余弦 + RRF 融合 |
| 问答 | 检索 → 引用映射 → SSE → WS 帧下发浏览器 |
| **复习生成** | 考点抽取、排期算法、出题、掌握度回流 |
| 作业（P1） | 发布、提交、AI 草稿分 + 教师确认 |

## 技术栈

- Java 17 + Spring Boot 3.4
- MySQL 8（`ngram_token_size=2`）
- Redis 7（会话、限流）
- MinIO（文件）
- 无 Elasticsearch、无 Kafka（2C4G 服务器装不下，见 `../docs/04` §2.2）

## 端口

**8081**（对外，同时托管前端静态资源）

## 启动

```bash
mvn spring-boot:run
```

前置：`scripts/docker-compose.yml` 的 mysql / redis / minio 已起，`scripts/init-schema.sql` 已导入。

## 包结构约定

```
com.zhidu
├── controller/     HTTP 入口（对外 /api/v1/**，内网 /internal/v1/**）
├── service/        业务逻辑
├── search/         检索抽象（SearchBackend 接口 + MysqlMemorySearchBackend 实现）
├── review/         复习模块（考点抽取、排期、出题）
├── entity/         JPA 实体
├── repository/     JPA Repository
├── config/         安全、JWT、Web、异步
└── common/         统一响应、异常、工具
```

## 关键约束

1. **检索必须走 `SearchBackend` 接口**，不许在 service 里直接写 SQL 查询——答辩时要能说"检索可替换"。
2. **回答必须先发 citation 再发 token**，这是和 Go/Python 的硬契约。
3. **PDF 解析必须有 PDFBox 兜底**（Tika 的 PDF 通道不稳），演示资料优先 DOCX/PPTX。
4. **AI 分数必须分 `draft` 与 `final` 两列**，`final` 只能由教师确认写入。

## 参考

- 复用 PaiSmart 的模块清单：`../docs/02-PaiSmart复用与参考清单.md`
- 表结构：`../internal/04-执行计划-知渡.md` §3
- 接口契约：`../docs/03-小组分工与实施计划.md` §2.2
