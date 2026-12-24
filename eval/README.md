# 知渡 · 评测集 v1（eval/）

> 目标：把“感觉不错”拆成可复现、可核对的数字。  
> 本目录包含 **40 道问答评测集（32 可答 + 8 资料外）**、**20 个核心考点标注 + 44 条线上复习计划快照**、**20 道出题质量人工标注**，以及评测脚本与 2026-12-24 的实测结果。

---

## 1. 目录结构

```
eval/
├─ README.md
├─ dataset/
│  ├─ corpus_chunks.json          # 评测语料切片快照：160 条（公共资料库 19 + 操作系统课件 141）
│  ├─ qa_eval.jsonl               # 40 道问答：32 可答 + 8 资料外（40 行）
│  ├─ exam_points_eval.jsonl      # 20 个章节核心考点（含关键词组，用于粗粒度覆盖）
│  ├─ review_items_plan2.json     # 线上「期末冲刺」计划 44 条考点快照（含 evidence 与 source_chunks_json）
│  └─ quiz_quality_eval.jsonl     # 20 道出题质量人工核对集（由 12-16 抽查表 + 报告最终判定重建）
├─ scripts/
│  ├─ build_dataset.py            # 生成 qa_eval.jsonl，并校验 32 条 gold evidence 逐字在 gold 切片中
│  ├─ build_other_datasets.py     # 生成 exam_points_eval.jsonl / quiz_quality_eval.jsonl
│  ├─ eval_retrieval.py           # 调线上同款混合检索接口，算 Recall@1/3/6、MRR
│  ├─ eval_qa.py                  # 走真实线上链路（/api/v1/qa-runs → WS → Agent → LLM）跑 40 题
│  ├─ eval_qa_score.py            # 答案要点覆盖、gold 引用命中、资料外拒答、耗时统计
│  ├─ eval_exam_points.py         # evidence grounding + 20 核心考点关键词覆盖
│  └─ eval_quiz_quality.py        # 汇总 20 题人工核对正确率
└─ results/
   ├─ retrieval_results.json
   ├─ qa_eval_runs.jsonl          # 真实运行的逐题答案/引用/耗时/错误（同 id 取最后成功记录）
   ├─ qa_answer_results.json
   ├─ unanswerable_manual_review.json  # 8 道资料外题的人工复核（是否严格拒答）
   ├─ exam_points_results.json
   └─ quiz_quality_results.json
```

---

## 2. 评测集构成

### A. 问答评测集 `qa_eval.jsonl`（40 题）

| 分组 | 数量 | 来源 | gold 标注 |
|---|---:|---|---|
| 公共资料库可答 | 20 | 《01-操作系统学习指南.docx》6 题、《02-进程与线程知识速览.pdf》4 题、《03-死锁与银行家算法经典题解.pdf》5 题、《04-期末复习自测题.docx》5 题 | 每题标注 `gold_file` + `gold_page` + `gold_evidence`（该 evidence 已由 `build_dataset.py` 校验：去掉空白后逐字出现在该文件该页的索引切片中）+ 1–7 个语义等价要点组 |
| 操作系统课件可答 | 12 | 《第3章 处理机调度与死锁.pptx》（141 切片，页码 1–150） | 同上 |
| 资料外（无答案） | 8 | 生物、文学、法律、化学、计算机网络、时事、Python 编程、营养学；其中 4 题在公共资料库（course 2）、4 题在操作系统课程（course 1） | 期望行为：明确说明资料中没有，不编造 |

- 标注日期：2026-12-24；由 AI 辅助从**团队自编**资料与课程课件中出题，再用脚本验证 gold evidence 可逐字定位；题目措辞尽量接近学生自然提问，不直接照抄原文。
- **重要**：所有语料均为团队自编学习资料或自有课程课件，无教材版权内容、无真实学生信息。

### B. 考点 evidence：20 个核心考点 + 44 条线上计划快照

- `exam_points_eval.jsonl`：围绕第 3 章「处理机调度与死锁」人工列出的 20 个核心考点（处理机调度层次、JCB、低级调度功能、FCFS/SJF/优先权/高响应比/时间片轮转/多级反馈队列/实时调度/EDF/LLF/死锁四条件/预防死锁/安全状态/银行家算法/安全性算法/死锁检测等），每个带关键词组。
- `review_items_plan2.json`：线上环境 2026-12-20 生成并保留至今的「期末冲刺」复习计划（id=2）的 44 条 `review_items` 快照（`knowledge_point` / `evidence` / `source_chunks_json`）。
- 评测两件事：
  1. **evidence grounding**：每条 evidence（去空白后）是否能在其引用的原文切片中逐字找到；
  2. **核心考点关键词覆盖**：20 个核心考点名称/关键词是否在 44 条提取结果中出现。

### C. 出题质量 `quiz_quality_eval.jsonl`（20 题）

- 来源于 2026-12-16 的出题质量抽查：`Qwen3.8-flash` 对真实课件《储能技术》节选（9 块）的 7 个考点生成题目，由江正雨逐题对照原文人工核对。
- 依据入库的 `docs/internal/创作日志/出题抽查表.md`（20 行完整题目、选项、参考答案、解析、依据原文）与 `docs/internal/创作日志/12-16-出题质量抽查报告.md` 第三节「逐题判定（最终版）」（20 题全部 ✅）重建为机器可读 JSONL。
- **说明**：原始 `agent-python/audit_result.json` 与 `.test_chunks.json` 被 `.gitignore` 忽略且当前未保留；本文件的标签是按报告最终判定回填，并非重新跑模型得到的。该 20 题来自《储能技术》课件而非当前操作系统课程。

---

## 3. 评测方法

### 3.1 检索评测（`eval_retrieval.py`）

- 调用与 Python Agent `course_material` 工具相同的 Java 内网混合检索接口：
  `GET /internal/v1/courses/{courseId}/materials?q=...&limit=6&userId=2`
- 用户 `userId=2`（student01），**不是资料 owner**，避免 owner 可见规则影响；每题按 `course_id` 只在对应课程（公共资料库 2 / 操作系统 1）内检索；top-k=6。
- 命中判定：返回的 citation 中 `title == gold_file` 且 `page == gold_page`；记录首次命中的 rank。
- 指标：Recall@1 / Recall@3 / Recall@6、MRR（`1/rank` 的均值）、文件级命中（只看文件不看页码）、检索耗时。

### 3.2 问答端到端（`eval_qa.py` → `eval_qa_score.py`）

- 走与网页完全相同的线上链路：`POST /api/v1/qa-runs`（student01 JWT）→ WebSocket `/ws?runId=...` 收 `token` / `citation` / `tool.call` / `error` / `run.end` 帧 → Java `WsBridge` → Python Agent → 外部 LLM。连接经 nginx（本地 SSH 隧道到服务器 :80），未改线上配置，未直接调模型绕过系统。
- 并发 worker=3；单题超时 150s；同 id 若首跑报错则重跑，评分时取最后一条成功记录。
- 可答题评分：
  - **gold 引用命中**：答案文本中出现 `gold_file` + `第 gold_page 页`（允许 `·` 等分隔符）；同时记录引用帧的候选数量；
  - **要点规则覆盖**：预先写在 `qa_eval.jsonl` 的语义等价组（如「存在标志」组可匹配「唯一标志」），规范化后做子串匹配；`all_keypoints` = 所有要点组均命中。**这是透明规则匹配，不是人工语义判分**；
  - 另外人工抽看了 6 道可答题（P13、P17、O04、O07、O08、O12）的答案与引用内容，确认核心表述正确、未发现编造。
- 资料外评分：
  - 自动检测：是否含明确拒答表述（「资料库中没有找到相关内容」「无法给出有出处答案」「超出知识截止时间」等）；
  - 人工逐条复核 8 道（见 `results/unanswerable_manual_review.json`）：
    - `in_materials_refusal`：是否明确说明资料中没有/无法基于课程资料回答；
    - `strict_refusal`：是否严格止步于资料、不给出课程资料之外的通用知识答案。

### 3.3 考点 evidence（`eval_exam_points.py`）

- 读 `review_items_plan2.json`、`corpus_chunks.json`、`exam_points_eval.jsonl`；
- evidence grounding：`norm(evidence) in norm(cited chunk text)`（去空白）；统计来源切片数、证据长度等；
- 核心考点覆盖：对 20 个考点的关键词组做子串匹配（拼接 knowledge_point + evidence）。

### 3.4 出题质量（`eval_quiz_quality.py`）

- 汇总 `quiz_quality_eval.jsonl` 中人工判定：正确数 / 20、依据原文不匹配数、按考点分布。

---

## 4. 实测结果（2026-12-24 线上重跑）

### 4.1 检索（32 道可答题）

| 指标 | 结果 |
|---|---:|
| Recall@1（同时命中 gold 文件+页码） | **22 / 32（68.8%）** |
| Recall@3 | **32 / 32（100%）** |
| Recall@6 | **32 / 32（100%）** |
| MRR | **0.823** |
| 文件级 Recall@1 / MRR（只看文件） | 28/32（87.5%）/ 0.927 |
| 按来源 · Recall@1 | 公共资料库 15/20（75.0%）；操作系统课件 7/12（58.3%） |
| 按来源 · Recall@3 | 公共 20/20（100%）；课件 12/12（100%） |
| 平均检索耗时 | 0.26 秒/题（40 题全部无降级 `degraded=null`） |

**解读**：Top-3 里 32/32 都能找到 gold 来源；首名命中率在课件上明显更低（58.3% vs 75.0%），原因是课件被切成 141 个较碎切片、相近知识点多。这是下一步做 query 改写 / rerank 的直接依据，而不是“模型不行”。

### 4.2 问答端到端（40 题）

| 指标 | 结果 |
|---|---:|
| 成功完成 | **40 / 40**（可答 32/32、资料外 8/8；P12 首跑触发“工具调用超过 6 次”报错，手动重跑一次成功；总执行 41 次） |
| 可答题 · gold 引用命中（答案含 gold 文件名+页码） | **32 / 32（100%）** |
| 可答题 · 要点组全部命中（规则匹配） | **32 / 32（100%）**（要点覆盖率均值 1.000） |
| 可答但未作答 / 只拒答 | 0 |
| 资料外 · 明确说明资料中没有（in_materials_refusal） | **8 / 8（100%）** |
| 资料外 · 严格拒答（不给通用知识答案） | **6 / 8（75%）**；U03、U07 在“仅供参考、非课程资料”免责声明后补充了通识（民法典 3 年 / pandas 示例） |
| 响应耗时 | 平均 12.52s，中位 11.64s，P95 22.76s，最大 27.97s |

**人工抽检**（6 道可答题：P13、P17、O04、O07、O08、O12）：核心概念、公式/步骤与原文一致，引用来源真实，未发现编造。  
**发现的瑕疵**：U06 虽正确拒答，但把当前课程误称为“数据结构与算法”（答案未受此影响，属上下文误称）；U03/U07 说明“严格模式”的必要性。

### 4.3 考点 evidence（44 条线上计划快照）

| 指标 | 结果 |
|---|---:|
| 非空 evidence | 44 / 44 |
| evidence 逐字命中引用切片 | **44 / 44（100%）** |
| evidence 长度 | 均值 121.4 字，最短 17、最长 150 |
| 覆盖的原文切片 | 41 / 141（29.1%） |
| 20 个核心考点关键词覆盖 | **20 / 20（100%）** |
| 噪声（evidence < 30 字，实质是图表标题/页内提问） | 3 / 44 |

**边界**：`44/44 可定位` 是确定性校验的合规率；20/20 是粗粒度关键词覆盖，不等于抽取语义精确率；当前快照来自规则抽取，未独立重跑新样本。44 条中还有少量重复 topic（计划按天回炉重排造成），以及 3 条过短的图表标题/提问噪声；后续可做去重、过滤过短 evidence、提高知识点的可读标题。

### 4.4 出题质量（20 题人工标注，2026-12-16）

| 指标 | 结果 |
|---|---:|
| 答案正确 | **20 / 20（100%）** |
| 依据原文不匹配 | 0 / 20 |
| 考点分组 | 7 个考点：促进可再生能源 3/3、储能技术定义 3/3、压缩空气储能 3/3、抽水蓄能 3/3、氢储能 3/3、电化学储能 3/3、飞轮储能 2/2 |

**边界**：该 20 题针对《储能技术》真实课件节选（9 块），不是当前操作系统课程的实时重测；小样本，不外推为普遍准确率。首轮历史正确率为 18/20（90%），修复 4 个缺陷后在最终版达到 20/20。

---

## 5. 如何复现

前提：线上服务（Java :8081 仅内网、nginx :80）可访问；本地用 SSH 隧道把这些端口映射到本机（不要把任何 token 写入仓库）：

```bash
# 1) 生成/校验数据集（不需要服务）
cd eval
python scripts/build_dataset.py
python scripts/build_other_datasets.py

# 2) 建立隧道（示例：宿主机 18081 → 服务器上 Java 容器 :8081；9527 → 服务器 nginx :80）
ssh -N -L 18081:<java容器IP>:8081 -L 9527:127.0.0.1:80 root@<SERVER>

# 3) 检索评测（token 为 INTERNAL_TOKEN）
export ZHIDU_INTERNAL_TOKEN='<INTERNAL_TOKEN>'
python scripts/eval_retrieval.py --base-url http://127.0.0.1:18081 --out results/retrieval_results.json

# 4) 问答端到端评测（token 为 student01 的短期 JWT；由部署环境 JWT_SECRET 本地签发，不入库）
export ZHIDU_API_TOKEN='<student01 JWT>'
python scripts/eval_qa.py --http-base http://127.0.0.1:9527 --ws-base ws://127.0.0.1:9527 \
    --out results/qa_eval_runs.jsonl --workers 3 --timeout 150
python scripts/eval_qa_score.py

# 5) 考点 evidence 与出题质量
python scripts/eval_exam_points.py
python scripts/eval_quiz_quality.py
```

说明：
- 检索接口需 `X-Internal-Token`；问答接口需 student01 JWT；脚本只从环境变量读取，不写入文件。评测时使用的临时 token 已删除，不在仓库中。
- `corpus_chunks.json` 与 `review_items_plan2.json` 是 2026-12-24 从线上 MySQL `chunks` / `review_items` 导出的快照，因此无需数据库也可以做离线校验。
- 端到端 `eval_qa.py` 会真实调用外部 LLM 并把运行记录写入线上 `agent_runs`；本次运行使用 student01 账号，40 题合计消耗少量额度（student01 余额充足）。不要在共享演示环境里无故反复重跑。

---

## 6. 一句话结论（用于答辩）

> 我们搭了一套 **40 题问答 + 20 个核心考点 evidence + 20 题出题质量** 的评测集：可答 32 题 gold 来源 32/32 进 Top-3（MRR 0.823），32/32 回答带 gold 文件与页码；资料外 8/8 都明确说明资料没有（其中 6/8 严格止步于资料）；44 条复习考点的 evidence 44/44 能在原文逐字定位；历史 20 道出题人工核对 20/20 正确。样本仅 1 门课 + 1 份课件，结论是“这套系统在这个范围内可用，且可复跑”，不是“通用准确率 100%”。

## 7. 已知局限与下一步

1. **样本规模小**：32 可答 + 8 资料外 + 44 条计划快照 + 20 题旧抽查，不足以证明跨课程/跨学科的泛化。
2. **要点评分为规则匹配**：关键词组可能漏判同义表述或误判包含关系；已人工抽检 6 道可答题，后续应扩展为人工/LLM-as-judge 双评并报告一致性。
3. **问答是单次采样**：未做多次重复采样与方差分析；LLM 有随机性，复跑可能小幅波动。
4. **严格拒答 6/8**：2 道在免责声明后仍给通识内容，产品可增加“严格课程模式”开关（只允许带课程出处的答案）。
5. **考点抽取快照**：20/20 是关键词覆盖；44 条中含 3 条过短图表标题及少量重复 topic，下一步应过滤/去重并将 evidence 与知识点标题解耦。
6. **首名命中受碎片化影响**：课件 R@1 仅 58.3%，可做 query 改写、相邻切片合并或 rerank；Recall@3 已是 100%，说明问题在排序而非召回不到。
7. **历史 20 题抽查不是实时重测**：2026-12-16 的标签由报告重建，原 `audit_result.json` 未入库；建议在操作系统课程上重新生成 20 题并做双人标注。
