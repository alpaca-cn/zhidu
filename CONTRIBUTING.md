# 协作方式（三人，6 天）

> **结论先行**：用一个 GitHub 公共仓库 + 每人一条功能分支 + 每天合并到 `main`。
> 不要「各自写 zip 互发」——那是灾难。
> 也不必搞 PR 评审流程——6 天没有那个时间。

---

## 一、为什么不用「各自写 zip 发群」

| 问题 | 后果 |
|---|---|
| 版本对不上 | A 改了接口，B 手上的 zip 是三天前的，联调时对不上还找不到原因 |
| 冲突靠人肉合并 | 同一个文件两边都改，复制粘贴合并必丢代码 |
| 没有历史 | 出了 bug 不知道是哪次改动引入的，回滚不了 |
| 评审要看过程 | 提交说明要求提供"创作过程记录"，git log 是最硬的证据 |
| 代码包要交 | 最后还是要合成一份，越晚合越痛 |

---

## 二、仓库设置（你今晚做，10 分钟）

### 1. 创建仓库

- 仓库名：`zhidu`
- 可见性：**Public**（免费无人数限制；Private 免费版协作者上限会让你卡住）
- **不要**勾选 "Add a README"（本地已有）
- **不要**加 `.gitignore`（本地已有）

### 2. 拉人进来

`Settings → Collaborators → Add people`，按 GitHub 用户名邀请。
**每位队友必须点邮件里的邀请链接接受**，否则推不上来。

### 3. 保护 main（可选但推荐，2 分钟）

`Settings → Branches → Add branch protection rule`

- Branch name pattern: `main`
- 勾 **Require a pull request before merging**？→ **不勾**（6 天没时间走 PR）
- 勾 **Do not allow force pushes** ✅
- 勾 **Do not allow deletions** ✅

> 只防手滑 `git push -f` 覆盖别人的提交，不加别的限制。

### 4. 推送本地骨架

本地已经建好目录结构，在 `zhidu/` 目录下执行：

```bash
git init -b main
git add .
git commit -m "chore: 初始化仓库骨架与设计文档"
git remote add origin https://github.com/<你的用户名>/zhidu.git
git push -u origin main
```

> **如果 `git push` 卡住或超时**（实测本机 github.com 的 git 协议约 14 秒/次，clone 还好，push 偶发超时）：
> 先试 2 次，还不行就 `git config --global http.postBuffer 524288000` 再试。
> 仍然不通 → 见本文第七节「网络不通的备选方案」。

---

## ⛔ 绝对禁止：修改 PaiSmart

**`E:\idea\program\PaiSmart` 只读，任何人不得修改。**

| 允许 | 禁止 |
|---|---|
| 读源码、看结构 | 改文件、建文件、删文件 |
| `git log` / `git status`（只读命令） | 任何 git 写操作 |
| — | 跑 `mvn` / `pnpm` / `docker compose`（会产生 target/、node_modules/ 等） |

所有代码写在 **`E:\idea\program\zhidu`**。

自查：在 PaiSmart 目录跑 `git status`，必须是 `nothing to commit, working tree clean`。
详见 [docs/约束-PaiSmart只读不改.md](docs/约束-PaiSmart只读不改.md)。

---

## 三、分工与目录归属（**最关键：不重叠**）

每个人**只在自己目录里改**，这样天然不冲突：

| 成员 | 拥有目录 | 可以读、不能改 |
|---|---|---|
| M1（你） | `service/{parse,chunk,vector,search,rag,citation}/`、`controller/{Upload,Document,Rag}Controller` | 其他全部 |
| M2 | `controller/{Auth,Course,Folder,Review}Controller`、`service/{auth,course,folder,review,task}/`、`ws/`、`scripts/` | 其他全部 |
| M3 | `agent-python/` | 其他全部 |
| 共同 | `frontend/`（按页面分）、`docs/`（按文件分） | — |

**前端页面归属**（避免同一个 `.vue` 两人改）：

| 页面 | 主责 |
|---|---|
| `frontend/src/views/login/`（登录注册） | M1 |
| `frontend/src/views/chat/`（问答） | M1 |
| `frontend/src/views/kb/`（资料库、文件夹树、上传） | M2 |
| `frontend/src/views/review/`（复习三页） | M2 |
| `frontend/src/views/course/`（课程、班级、作业） | M2 |
| `frontend/src/views/mistake/`（错题本） | M3 |
| `frontend/src/components/`（公共组件） | **谁先建谁拥有，建完在群里说一声** |
| `frontend/src/api/`（接口封装） | **M1 统一维护**（接口契约的唯一出口） |

**文档归属**：`docs/创作日志/` 按值班表轮流；`docs/01~05` 只有 M1 改。

---

## 四、每天的 Git 流程

### 分支模型：main 只接收合并

```
main            ← 稳定分支，只通过 merge 更新，不直接提交
  ├── feat/m1-rag     杨斌：知识层（解析/切片/向量/检索/引用/SSE）
  ├── feat/m2-biz     何家劲：业务层（账号/课程/文件夹/权限/复习排期/WS）
  └── feat/m3-agent   江正雨：智能层（Agent 循环/工具/skill）
```

> **队长也要走 feat 分支。** 自己破例，队友就会跟着破例。
>
> 例外情况：只有「初始化仓库」「紧急修复 main 上的致命问题」可以直接提交 main，
> 且必须在群里说明原因。

### 早上：同步

```bash
# 1. 先把远程 main 拉到本地
git checkout main
git pull origin main

# 2. 切回自己的分支
git checkout feat/m1-rag

# 3. 把 main 的最新进展合进来
git merge main

# 4.（可选）把合并结果推回自己的远程分支
git push origin feat/m1-rag
```

> **别只 `git pull` 自己的分支**：队友（包括队长）的新提交都在 `main` 上，
> 不 merge main 你永远拿不到。
>
> 这也是为什么 main 只接收合并——它是最新的"公共真相"。

### 白天：小步提交

```bash
git add backend-java/src/main/java/com/zhidu/service/parse/
git commit -m "feat(parse): 加 PPTX 逐 slide 解析"
git push origin feat/m1-rag   # 推到自己的远程分支
```

**提交信息格式**：

```
<类型>(<范围>): <做了什么>

feat(rag): 加引用映射与页码定位
fix(search): 修 ngram 查询在空串时报错
docs(契约): 补 SSE 帧时序说明
chore(deps): 升级 tika 到 2.9.2
refactor(parse): 解析器改为按格式分实现
test(chunk): 补短页过滤的边界用例
```

### 晚上 22:30 站会前：合并到 main

```bash
# 1. 先确保自己的分支是最新的
git checkout feat/m1-rag
git merge main

# 2. 跑测试，必须全过才合并
cd backend-java && mvn -Dmaven.repo.local="$HOME/.m2/repository" test

# 3. 合并到 main
git checkout main
git pull origin main
git merge feat/m1-rag
git push origin main

# 4. 把 main 的新东西带给自己和队友的分支
git checkout feat/m1-rag && git merge main
```

### 合并冲突怎么处理

1. 冲突在**自己的目录/包**里 → 自己解
2. 冲突在**别人的包**或 `docs/08-接口契约.md` → **停下，群里问**
3. 解完：`git add <文件> && git commit && git push`

### 分支保护（GitHub 上配置一次即可）

`Settings → Branches → Add branch protection rule`

| 项 | 设置 | 原因 |
|---|---|---|
| Branch name pattern | `main` | — |
| Do not allow force pushes | ✅ 勾选 | 防手滑 `push -f` 覆盖队友提交 |
| Do not allow deletions | ✅ 勾选 | 防误删分支 |
| Require a pull request | ❌ **不勾** | 6 天没时间走 PR 流程 |

---

## 五、每天必须做的三件事

| 时间 | 事 | 谁 |
|---|---|---|
| 14:00 | 接口对齐 5 分钟：今天谁要调谁、字段有没有变 | 全员（语音/群里） |
| 22:30 | 站会 10 分钟：通了什么 / 卡在哪 / 明天砍什么 | 全员 |
| 22:40 | 合并 main + 填创作日志（`docs/创作日志/MM-DD.md`） | 当天值班人 |

**接口变更规则**：谁要改 `docs/03-...md` 第二节里的接口字段，**必须先改文档 + 群里说一句**，再改代码。顺序反了就会浪费别人半天。

---

## 六、`.env` 怎么共享（**不要提交密钥**）

每个人本地一份 `.env`，仓库里只有 `.env.example`：

```bash
cp backend-java/.env.example backend-java/.env
# 填入自己拿到的 Key
```

共享密钥用**微信/QQ 私聊**发，**永远不要贴群里、不要提交进 git**。

> 提交前自查：`git status` 里如果出现 `.env`、`application-local.yml`，说明 `.gitignore` 没生效，**停下**。

---

## 七、网络不通的备选方案（实测数据）

本机实测：

| 目标 | git 协议耗时 | HTTP 首页 |
|---|---|---|
| github.com | 约 **14.5 秒**（`ls-remote`） | 5.7 秒 |
| gitee.com | 约 **0.7 秒** | 0.4 秒 |

GitHub 能用但慢，**push 大文件（>10MB）容易超时**。按以下顺序尝试：

### 方案 A：调大缓存（先试这个）

```bash
git config --global http.postBuffer 524288000
git config --global http.lowSpeedLimit 0
git config --global http.lowSpeedTime 999999
```

### 方案 B：走 SSH 而不是 HTTPS

```bash
ssh-keygen -t ed25519 -C "your@email"
# 把 ~/.ssh/id_ed25519.pub 贴到 GitHub → Settings → SSH and GPG keys
ssh -T git@github.com     # 看到 "Hi xxx!" 就通了
git remote set-url origin git@github.com:<用户名>/zhidu.git
```

### 方案 C：Gitee 主仓 + GitHub 镜像

如果 A、B 都不稳（连不上、频繁断），**直接换 Gitee**：

```bash
git remote add gitee https://gitee.com/<用户名>/zhidu.git
git push gitee main
```

然后每天定时手动 `git push origin main`（GitHub）做备份。**评审不看你用哪个平台**，只看代码包。

> **建议**：不管用哪个，D6 交的是 zip 代码包，不是仓库链接。仓库是给三人协作用的工具，选最不折腾的那个。

---

## 八、commit 前自查清单（贴显示器上）

- [ ] `git status` 里没有 `.env`、`*.key`、`application-local.yml`
- [ ] 没有 `node_modules/`、`target/`、`dist/`
- [ ] 没有真实学号、姓名、手机号（演示数据全部合成）
- [ ] 改动只在自己拥有的目录里
- [ ] 提交信息写清楚了"做了什么"

---

## 九、如果只有一个人能连上 GitHub

极端情况下的退化方案（**只在前三个方案都失败时用**）：

1. 能连上的同学（大概率是你）做**唯一推送者**
2. 另外两人用 `git bundle` 打包传给你：

```bash
# 队友在自己机器上
git bundle create m2-$(date +%m%d).bundle main feat/m2-biz

# 通过微信/QQ 发给你
# 你在本地
git fetch ./m2-1216.bundle feat/m2-biz:feat/m2-biz
```

3. 你负责合并与推送

> 这个方案能用，但每天多 20 分钟人工搬运。**先认真试方案 A 和 B。**

---

*最后更新：2026-12-14*
