# agent-python · Python 智能层

> **归属：M3（江正雨）**。其他人可以读，不要在这里提交代码。

## 职责

| 能力 | 说明 | 落地文件 |
|---|---|---|
| Agent 循环 | 手敲 OpenAI function-calling 循环（**不套 LangGraph**） | `app/loop.py` |
| 工具集 | 8 个工具：检索 / 取原文 / 大纲 / 作业 / 学情 / 落计划 / 出题 / 写掌握度 | `app/tools/` |
| Skill 系统 | `skills/*/skill.md` + YAML frontmatter 白名单 | `app/skills/` |
| 流式帧 | 产出 `tool.call` / `tool.result` / `token` / `confirm.required` / `run.end` | `app/frames.py` |
| seq / 取消 / 确认 | seq 单调递增、断线补发、1 秒内中断、写操作挂起等确认 | `app/runs.py` |
| 上下文管理 | 历史裁剪到 8k token、超时重试、退避 | `app/context.py` |
| 考点抽取 / 出题 | prompt 链路 + JSON 三级容错 + **evidence 逐字校验** | `app/exam.py` |
| 掌握度回流 | 掌握度回写 + 错题本自动写入 | `app/tools/mastery.py` |

## 技术栈

- Python 3.10+
- FastAPI + uvicorn
- openai（指向 AI STORE 的 OpenAI 兼容端点）
- httpx（回调 Java 工具接口）

## 端口

**8090**（仅内网）

## 启动

用 **uv** 管理依赖（`pyproject.toml` + `uv.lock`，已锁定 49 个包）。

```bash
cd agent-python

# 首次：建环境 + 装依赖（含 pytest）
uv sync

# 填 Key
cp .env.example .env      # 填 LLM_API_KEY

# 起服务
uv run uvicorn app.main:app --host 0.0.0.0 --port 8090
```

> `requirements.txt` 保留作兼容（有些环境只认 pip），内容与 `pyproject.toml`
> 的运行时依赖一致。**两者不要各改各的**——改依赖请只改 `pyproject.toml`，
> 然后 `uv lock`，再同步 `requirements.txt`。

### 为什么用 uv 而不是 pip

本机是 Python 3.14，`pip install` 时会因为缺 cp314 预编译 wheel 触发源码编译，
要求装 Rust 工具链，装不上（`pydantic-core` 直接失败）。uv 走自己的解析和缓存，
同样的依赖 30 秒内装完，且 `uv.lock` 保证了"我这里是好的，队友那里也是一样"。


## 包结构

```
agent-python/
├── app/
│   ├── main.py            FastAPI 入口（探针 / skill / 工具 / 运行 / 取消 / 确认）
│   ├── loop.py            function-calling 循环（核心）
│   ├── context.py         历史裁剪 + token 预算 + 超时重试
│   ├── frames.py          帧信封与 seq 分配
│   ├── runs.py            运行注册表：seq / 缓冲补发 / 取消 / 确认挂起
│   ├── exam.py            考点抽取与出题 prompt 链路（含 evidence 校验）
│   ├── upstream.py        调 Java 内网接口的客户端
│   ├── skills/
│   │   ├── loader.py      skill 扫描与加载（渐进式披露）
│   │   ├── review/skill.md    复习计划 skill
│   │   └── mistake/skill.md   错题本与掌握度 skill
│   └── tools/             8 个工具，导入即注册
├── scripts/
│   ├── selftest.py            离线自测（100 项，不需要 pytest / 网络 / Java）
│   ├── http_smoke.py          HTTP 层联调（39 项，需先起 uvicorn）
│   ├── cancel_latency_test.py 取消延迟验证（10 项，自带慢速假 LLM）
│   └── test_java_tools.py     验证 Java 工具接口连通性
└── tests/                 pytest 回归用例
```

## 怎么验证（三道，都可离线跑）

```bash
# 0. pytest 回归（需要 uv sync 装好 dev 组）
uv run pytest -q                            # 期望：22 passed

# 1. 离线自测：循环 / 裁剪 / 帧 / 取消 / 确认 / 抽取 / 出题 / skill 一致性
uv run python scripts/selftest.py           # 期望：全部通过（100 项）

# 2. HTTP 层（另开一个终端先起服务）
uv run python scripts/http_smoke.py         # 期望：全部通过（39 项）

# 3. 取消延迟（自带假 LLM，不需要 Key）
uv run python scripts/cancel_latency_test.py  # 期望：cancel→run.end < 1 秒
```

> 当前实测基线：**22 (pytest) + 100 + 39 + 10 = 171 项全过**。
> 前面两个零依赖脚本存在的理由：pytest 只在装了 dev 组的环境可用，
> 而这三个脚本在裸 Python 下也能跑，便于在别人的机器上快速复现。


## 关键约束

1. **不套框架**。手敲循环的价值是"WS 帧是第一等产物"；用框架就要写翻译层，翻译层才是 bug 源头。**LangGraph 只作 72 小时未达里程碑时的备选**。
2. **工具白名单强校验**。`dispatch()` 执行前必须校验 `tool.name in skill.tools`，否则抛 `TOOL_NOT_ALLOWED`。这是演示亮点：可以现场演示"这个 skill 没有写权限，它调写操作会被拒绝"。
3. **`allow_parallel_tool_calls = False`**。6 天不要给自己找并行乱序的麻烦。
4. **渐进式披露**：系统提示里只放 skill 的名称 + 描述；选定 skill 后才注入正文。
5. **所有工具都要能失败得体面**。返回带 `ok` 与 `degraded` 字段；检索走 BM25 时返回 `degraded:"bm25"`，让 Agent 在回答里说"当前为关键词检索模式"——这句提示在演示里是加分项。
6. **`run.end` 必发**。无论循环怎么挂、怎么被取消，最后一帧一定是 `run.end`；否则前端永远转圈。

## 三个踩过的坑（别重犯）

| 坑 | 现象 | 原因与修法 |
|---|---|---|
| confirm 竞态 | 点了确认没反应，等 120 秒超时 | future 必须在 `yield confirm.required` **之前**注册。反了的话，前端在 yield 期间打回的确认会被当成"未知 callId"丢掉 |
| 取消慢 1.03 秒 | 点停止后要等一个 token 才断 | 读流不能只 `await 上游`，要和 `cancel_event.wait()` 放同一个 `asyncio.wait` 里赛跑。修完 0.027 秒 |
| evidence 误杀 | 正确的考点被当成编造丢弃 | 逐字匹配要做归一化：只留汉字与字母数字，**连标点一起丢掉**。否则「互斥条件、请求和保持」和「互斥条件 请求和保持」匹配不上 |

## Skill 文件格式

```yaml
---
id: final-review-plan
name: 期末复习计划
description: 依据课程大纲与学生薄弱知识点生成逐日复习计划。当用户问"怎么复习/排计划"时使用。
tools: [get_course_outline, get_course_chunks, search_course_material, get_learning_stats, list_assignments, create_review_plan]
confirm: [create_review_plan]
max_turns: 8
---
（正文：角色、步骤、输出格式约束、禁止事项）
```

> `tools` 必须与 `app/tools/` 里实际注册的工具名完全一致——
> `scripts/selftest.py` 的 H 组会检查这件事，避免"skill 里写了但没实现"
> 导致模型调用被静默拒绝。

## 参考

## 参考

- 接口契约：`../docs/08-接口契约.md` §五
- 复习 Prompt：`../docs/internal/04-执行计划-知渡.md` §5.3、§5.4
- M3 完成说明：`../docs/internal/M3-智能层任务完成说明.md`
