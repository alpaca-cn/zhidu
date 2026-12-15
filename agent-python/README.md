# agent-python · Python 智能层

> **归属：M3**。其他人可以读，不要在这里提交代码。

## 职责

| 能力 | 说明 |
|---|---|
| Agent 循环 | 手敲 OpenAI function-calling 循环（**不套 LangGraph**） |
| 工具集 | 检索、取大纲、取作业、落计划、出题、写掌握度 |
| Skill 系统 | `skills/*/skill.md` + YAML frontmatter 白名单 |
| 流式帧 | 产出 `tool.call` / `tool.result` / `token` / `confirm.required` / `done` |
| 掌握度 | 答题结果 → 错题本 → 影响后续计划 |

## 技术栈

- Python 3.10+
- FastAPI + uvicorn
- openai（指向 AI STORE 的 OpenAI 兼容端点）
- httpx（回调 Java 工具接口）

## 端口

**8090**（仅内网）

## 启动

```bash
cd agent-python
python -m venv .venv && source .venv/bin/activate   # Windows: .venv\Scripts\activate
pip install -r requirements.txt
uvicorn app.main:app --host 0.0.0.0 --port 8090
```

## 包结构约定

```
agent-python/
├── app/
│   ├── main.py             FastAPI 入口
│   ├── loop.py             function-calling 循环（核心）
│   ├── skills/
│   │   ├── loader.py       skill 扫描与加载
│   │   └── review/skill.md 复习 skill（示例）
│   ├── tools/              工具实现（每个工具一个文件）
│   ├── upstream.py         调 Java 内网接口的客户端
│   └── frames.py           帧构造
└── requirements.txt
```

## 关键约束

1. **不套框架**。手敲循环的价值是"WS 帧是第一等产物"；用框架就要写翻译层，翻译层才是 bug 源头。**LangGraph 只作 72 小时未达里程碑时的备选**。
2. **工具白名单强校验**。`dispatch()` 执行前必须校验 `tool.name in skill.tools`，否则抛 `TOOL_NOT_ALLOWED`。这是演示亮点：可以现场演示"这个 skill 没有写权限，它调写操作会被拒绝"。
3. **`allow_parallel_tool_calls = False`**。6 天不要给自己找并行乱序的麻烦。
4. **渐进式披露**：系统提示里只放 skill 的名称 + 描述；选定 skill 后才注入正文与 resources。
5. **所有工具都要能失败得体面**。返回带 `ok` 与 `degraded` 字段；检索走 BM25 时返回 `degraded:"bm25"`，让 Agent 在回答里说"当前为关键词检索模式"——这句提示在演示里是加分项。

## Skill 文件格式

```yaml
---
id: final-review-plan
name: 期末复习计划
description: 依据课程大纲与学生薄弱知识点生成逐日复习计划。当用户问"怎么复习/排计划"时使用。
tools: [get_course_outline, search_course_material, get_learning_stats, list_assignments, create_review_plan]
confirm: [create_review_plan]
max_turns: 6
model: Qwen3.8-flash
---
（正文：角色、步骤、输出格式约束、禁止事项）
```

## 参考

- 接口契约：`../docs/03-小组分工与实施计划.md` §2.3
- 复习 Prompt：`../internal/04-执行计划-知渡.md` §5.3、§5.4
