# PR 提交指引（M3 · D4）

## 直达链接

**创建 PR：**
https://github.com/alpaca-cn/zhidu/compare/main...feat/m3-agent?expand=1

**直接比较两个分支（先看 diff）：**
https://github.com/alpaca-cn/zhidu/compare/main...feat/m3-agent

---

## ⚠️ 开 PR 前必读：这个 PR 会是空的

我上一轮已经把 D4 的 4 个提交**直接推到了 `main`**，所以现在
`feat/m3-agent` 与 `main` 完全一致。

GitHub 上会显示：

```
There isn't anything to compare.
main and feat/m3-agent are entirely identical.
```

**这是预期行为，不是操作失败。**

你说「仍然开，作为记录」，所以下面给了完整标题和正文——
即使 PR 提交按钮是灰的，这段文字也可以直接贴到 PR 评论区或团队群，
作为这一轮的变更记录留档。

---

## PR 标题

```
feat(m3): D4 智能层收尾——末轮收尾修复、真模型页码抽查、演示脚本
```

---

## PR 正文（可直接复制粘贴）

```markdown
## 这个 PR 是什么

M3（智能层）在 D4 的全部工作。分支内容与 `main` 一致（此前已直推 main），
此 PR 作为变更记录留档。

## 改动

### 1. 修复：撞 MAX_TURNS 时只发 error、正文 0 字

**现象**（真模型抽查时抓到，偶发）：
检索已拿到 23 条引用（第 93/118/150 页全对）→ 循环撞 MAX_TURNS
→ 用户看到「工具调用超过 6 轮，已停止」，正文 0 字。
引用卡片全渲染了，正文是空的——演示时这是最难看的失败形态。

**根因**：第 `max_turns` 轮仍把完整工具列表递给模型，模型又发起调用，
循环在轮末直接判超限退出，没给模型收尾的机会。

**改法**：
- 末轮清空工具列表（`turn_schemas = [] if last_turn else tool_schemas`）
- 兜底：末轮模型仍要工具时不执行，但**补配对的 `tool.call`**（契约要求成对）
- 工具参数槽存的是 `arguments`（原始 JSON 串）不是 `args`，需自行解析

**测试**：新增 2 项，并做反向验证（改回旧行为测试立即失败）。

### 2. 新增：真模型问答抽查脚本 `scripts/qa_spotcheck.py`

不只验"有没有引用"，分三层验**页码是不是真的**：

| 层 | 验什么 | 抓什么 |
|---|---|---|
| 1 | 引用帧里有页码 | 工具没返回 page |
| 2 | 正文标注的页码都来自真实 citation | **编页码** |
| 3 | snippet 与回答有词重合 | 引了不相关的段 |

第 4 题专门问「资料里有没有 RAID」（资料只有第 3 章），验会不会编造。

**结果 19 项全过**：24 处页码标注全部命中真实 citation，0 编造；
第 4 题引用 0 条、明确回答"没有"。

**局限**：第 3 层是词重合判断，非语义验证。本机无课件原文，
无法人工核对页码内容，故不算完全验证。

### 3. 修复：mock 检索未命中时回退返回全部

`pool = hit or pool` → 未命中回退全部 4 条。后果：问"有没有 RAID"
永远"命中"16 条无关死锁片段，模型拿死锁内容回答 RAID。**桩把真问题掩盖了。**
真实实现（`ToolMockController`）在 `hits` 为空时返回空，已对齐。

另补 `/internal/v1/courses/{id}/mastery`（`get_learning_stats` 现在优先打这条）。

### 4. 新增：`docs/internal/演示脚本.md`

按 D4 提纲落成可执行版，每步写预期输出、失败应对、要讲的话。

**纠正原提纲一处**：提纲暗示"断网后问答仍能用"。核对代码确认
`keywordSearch()` 是纯 MySQL（ngram），**检索能降级**，但**生成不能**
——LLM 在境外，断网必失败。改成诚实版本。

## 回归

| 套件 | 结果 |
|---|---|
| pytest | 41 passed |
| selftest | 103 项 |
| cancel_latency | 10 项 |
| check_contract | 10/10 |
| vue-tsc | 通过 |
| check_secrets | 通过 |
| 真模型抽查 | 19 项全过 |

## 未完成（环境限制，不做声称）

- **降级演练（拔网线实测）**：Docker Hub 连不上、本机无 Maven、
  `.m2` 无 spring-boot 依赖 → Java 编译不了。
  代码路径已核实（`embedQuery()` 失败返回 null → 退 BM25），但未实测。
- **真后端联调**：同上。
- **页码人工核对**：本机无课件原文。

## 需要 review 的点

1. `POST /api/v1/documents` 的 `courseId` 改为**必填**，`ownerId` 默认值去掉
   （改为以登录身份为准）——若有脚本裸调该接口会开始报错
2. `/api/v1/mistakes` 新增 `reviewItemId` / `mastery` 字段（纯新增，兼容）
```

---

## 如果以后想开「非空」的 PR

流程改成：

```bash
# 1. 从最新 main 拉出工作分支
git checkout -b feat/m3-<主题> origin/main

# 2. 干活、提交
git commit ...

# 3. 推到远端
git push origin HEAD:refs/heads/feat/m3-<主题>

# 4. 开 PR（此时 compare 页面才有内容）
#    https://github.com/alpaca-cn/zhidu/compare/main...feat/m3-<主题>?expand=1

# 5. 合并后再同步本地
git checkout main && git pull
```

关键：**别再直推 main**。这次是特殊情况（我当时改的是 `feat/m3-1217`，
按队长指示直接合了），以后统一走 PR。

---

*M3（江正雨）· 2026-12-17 21:45*
