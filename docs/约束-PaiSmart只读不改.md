# 约束：PaiSmart 只读，禁止修改

> **这是一条硬约束。任何人和任何 AI 会话都必须遵守。**

---

## 一、约束内容

| 项 | 允许 | 禁止 |
|---|---|---|
| 读文件 | ✅ 随便读 | — |
| `git log` / `git show` / `git diff` | ✅ 查看历史 | — |
| `git status` | ✅ 查看状态 | — |
| 修改文件 | — | ❌ 绝对禁止 |
| 新建文件 | — | ❌ 绝对禁止 |
| 删除/重命名文件 | — | ❌ 绝对禁止 |
| `git add` / `commit` / `checkout` / `reset` / `stash` | — | ❌ 绝对禁止 |
| `git pull` / `fetch` / `push` | — | ❌ 绝对禁止 |
| 运行 `mvn` / `pnpm` 等构建 | — | ❌ 禁止（会产生 target/、node_modules/） |
| 运行 `docker compose`（其 docs 目录下） | — | ❌ 禁止（会动数据卷） |

**仓库路径：`E:\idea\program\PaiSmart`**

---

## 二、为什么这条约束重要

### 1. 它是别人的成果

PaiSmart 是团队赛前已有的代码库（基于公开课程项目演化）。
我们对它的定位是**参考实现**，不是我们要改的项目。

### 2. 动它会污染"复用"的边界

赛题要求「使用赛前已有成果的，应列明来源、许可及本届比赛新增内容」。
如果我们在 PaiSmart 里改代码，就变成了"在别人的仓库上开发"，
而不是"在我们自己的仓库里复用代码"，边界会说不清。

我们自己的项目在 **`E:\idea\program\zhidu`**，所有改动都在那里。

### 3. 出了问题无法回滚

如果误改了 PaiSmart 又没注意，后续想对照原始实现就做不到了。
它现在是干净的参考基线，动了就没法回溯。

---

## 三、验证方法（随时可自查）

在 `E:\idea\program\PaiSmart` 目录下执行：

```bash
git status
```

**期望输出**（必须是这个，不能有其他）：
```
On branch main
Your branch is up to date with 'origin/main'.

nothing to commit, working tree clean
```

再执行三个补充检查：

```bash
# 1. 有无内容差异
git diff HEAD --stat          # 期望：无输出

# 2. 有无新建的未跟踪文件
git ls-files --others --exclude-standard    # 期望：无输出

# 3. 暂存区是否为空
git diff --cached --name-only # 期望：无输出
```

三条全部无输出 = 没有动过。

---

## 四、2026-12-15 核查记录

在完成 D1 解析开发后做了一次完整核查：

| 检查项 | 结果 |
|---|---|
| `git status` | ✓ `nothing to commit, working tree clean` |
| `git diff HEAD --stat` | ✓ 无输出（无内容差异） |
| `git ls-files --others` | ✓ 无输出（无新建文件） |
| `git diff --cached` | ✓ 无输出（暂存区空） |
| 当前 HEAD | `02e8b83 docs: 明确参与开发定位，更新项目介绍表述`（与远程一致） |
| 最近 5 个提交 | 全部是 12-10 之前的原有提交，无我产生的提交 |

**关键文件的最后修改时间**（全部早于 12-13 我开始接触的日期）：

```
docs/databases/ddl.sql                                        2026-10-13 20:28
src/main/java/.../service/ParseService.java                   2026-10-13 20:28
src/main/java/.../service/ChatHandler.java                    2026-12-10 11:03
src/main/java/.../service/AgentToolRegistry.java              2026-10-13 20:28
src/main/java/.../config/OrgTagAuthorizationFilter.java       2026-10-13 20:28
README.md                                                      2026-12-10 20:02
LICENSE                                                        2026-10-13 20:28
.env                                                           2026-11-01 21:34
```

**结论：PaiSmart 自始至终未被修改。**

---

## 五、我是怎么参考它的

全部是**读取**操作：

| 操作 | 用途 |
|---|---|
| `Get-Content` / `Select-String` | 读源码、看实现 |
| `Get-ChildItem` | 看目录结构 |
| `git log` / `git remote` | 看历史与来源 |
| `Get-FileHash` / 文件属性 | 核对信息 |

**没有一次写入、没有一次 git 写操作。**

---

## 六、参考时"反着做"的地方（说明参考不是照抄）

| 场景 | PaiSmart 做法 | 我们做法 | 原因 |
|---|---|---|---|
| 文档解析 | Tika SAX，整篇当一段 | 按格式逐页解析（POI/PDFBox） | 它丢了页码，我们要精确到页 |
| PDF 解析 | 依赖外部 `lit` CLI | PDFBox 纯 Java | `lit` 是商业工具，比赛装不上 |
| 检索后端 | Elasticsearch | MySQL ngram + 内存暴力余弦 | 2C4G 服务器装不下 ES |
| 异步链路 | Kafka | `task_queue` 表轮询 | 少一个中间件少一类故障 |
| 鉴权口径 | 过滤器精确匹配 + 检索递归，两套 | 统一走 `SearchFilter` | 它两套口径不一致，改成员会越权 |

这些差异都写在 `docs/02-PaiSmart复用与参考清单.md` 和 `internal/D1-解析与切片开发记录.md` 里，
答辩时可以说明"我们是理解后取舍，不是照搬"。

---

*版本 v1 · 2026-12-15 · 核查通过，PaiSmart 未被修改*
