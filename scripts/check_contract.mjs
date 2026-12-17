/**
 * 契约对齐检查：Python 工具实际调用的内网路径 vs Java 侧真实映射。
 *
 * 为什么需要这个脚本
 * ==================
 * 队长说「路径以你的工具代码为准」。这句话只有在**逐条比对过**之后才算数——
 * 肉眼看两个文件很容易漏掉一条，而漏掉的那条就是运行时 `tool.result.ok=false`，
 * 表现为"Agent 说该数据源暂不可用"，很难定位。
 *
 * 所以这里不猜、不读文档，直接：
 *   1. 从 agent-python/app/tools/*.py 里抓 `/internal/v1/...` 字面量
 *   2. 从 backend-java 的 controller 目录里抓 @RequestMapping + @XxxMapping
 *   3. 把 `{course_id}` / `{item_id}` 这类 Python 风格占位符归一成 Java 的 `{courseId}`
 *   4. 双向报告：Python 要但 Java 没有 / Java 有但没人调
 *
 * 用法：node scripts/check_contract.mjs
 */

import fs from 'node:fs'
import path from 'node:path'

const ROOT = path.resolve(process.cwd())

// ---------------------------------------------------------------- Python 侧

/**
 * 扫描 Python 侧真正调用的 `/internal/v1/...` 路径。
 *
 * 为什么要扫两个地方：
 *   - `app/tools/*.py`      —— 工具调用的内网接口（Agent 的 8 个工具）
 *   - 其余 `app/**\/*.py`   —— **非工具**的内网接口，例如 `main.py` 里给
 *     Java 定时任务用的 `/internal/v1/exam-extract`。
 *
 * 只扫 tools/ 的话，`exam-extract` 这种"给 Java 调 Python"的接口完全在
 * 检查视野之外——它路径写错了不会有人发现，直到联调时 404。
 */
function collectPythonPaths() {
  const appDir = path.join(ROOT, 'agent-python', 'app')
  const found = new Map() // path -> [哪些文件在用]

  const walk = (dir) => {
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      if (entry.name === '__pycache__') continue
      const full = path.join(dir, entry.name)
      if (entry.isDirectory()) {
        walk(full)
        continue
      }
      if (!entry.name.endsWith('.py')) continue

      const src = fs.readFileSync(full, 'utf8')
      const rel = path.relative(ROOT, full).replace(/\\/g, '/')
      // 只抓以 /internal/ 开头的字面量，避免把文档里的示例路径算进来
      for (const m of src.matchAll(/["'`](\/internal\/v1\/[^"'`\s]*)["'`]/g)) {
        const raw = m[1]
        // f-string 里的 {course_id} 统一成 Java 的驼峰占位符。
        // 注意还要处理 `{job.course_id}` 这种带对象前缀的写法——
        // 否则会在报告里冒出两条只差前缀的"缺失路径"，纯属噪音。
        const norm = raw.replace(/\{[^}]*\}/g, (ph) => {
          const bare = ph.slice(1, -1).split('.').pop() // job.course_id → course_id
          return '{' + bare.replace(/_([a-z])/g, (_, c) => c.toUpperCase()) + '}'
        })
        if (!found.has(norm)) found.set(norm, [])
        found.get(norm).push(rel)
      }
    }
  }

  walk(appDir)
  return found
}

// ---------------------------------------------------------------- Java 侧

function collectJavaMappings() {
  const base = path.join(ROOT, 'backend-java', 'src', 'main', 'java', 'com', 'zhidu', 'controller')
  const found = new Map() // path -> [哪个 Controller / 方法]

  for (const name of fs.readdirSync(base)) {
    if (!name.endsWith('.java')) continue
    const src = fs.readFileSync(path.join(base, name), 'utf8')

    // 类级前缀（可缺省）
    const cls = src.match(/@RequestMapping\(\s*(?:value\s*=\s*)?["']([^"']*)["']/)
    const prefix = cls ? cls[1] : ''

    // 方法级映射：@GetMapping / @PostMapping / @PatchMapping / ...
    // 注意只按行匹配，跨行写法（value = "..." 换行）本项目里没有，出现会漏，
    // 但漏了会在下面的"Java 有但没人调"里暴露出来
    for (const m of src.matchAll(
      /@(Get|Post|Patch|Put|Delete)Mapping\(\s*(?:value\s*=\s*)?["']([^"']*)["']/g
    )) {
      const full = (prefix + m[2]).replace(/\/{2,}/g, '/')
      if (!found.has(full)) found.set(full, [])
      found.get(full).push(`${name}`)
    }
    // 不带路径的 @RequestMapping 类级注解（纯前缀挂在方法上）这里不算
  }
  return found
}

// ---------------------------------------------------------------- 比对

const py = collectPythonPaths()
const java = collectJavaMappings()

/**
 * Python **提供**给 Java 调的内网接口（反向依赖）。
 *
 * 这些路径出现在 `main.py` 的 `@app.post/@app.get` 上，是 Agent 自己暴露的，
 * 不该拿去和 Java 的 `@XxxMapping` 比对——比了必然"缺失"，纯属噪音。
 *
 * 反过来，它们应该和 **Java 侧实际调用**的路径比对。目前 Java 调 Python 的
 * 路径写在 `AgentClient` 里，这里先只把"别误报"这件事做对，
 * 反向比对等有需要再加（现在 Java 那边改路径会直接联调失败，不缺发现手段）。
 */
const PYTHON_SERVED_PREFIXES = [
  '/internal/v1/agent/stream',
  '/internal/v1/exam-extract',
  '/api/v1/agent/',
  '/qa-runs',
]

function isPythonServed(p) {
  return PYTHON_SERVED_PREFIXES.some((prefix) => p.startsWith(prefix))
}

const missing = []
const served = []
for (const [p, users] of py) {
  if (isPythonServed(p)) {
    served.push({ path: p, users })
    continue
  }
  if (!java.has(p)) missing.push({ path: p, users })
}

console.log('='.repeat(70))
console.log('契约对齐检查：Python 工具 → Java 内网接口')
console.log('='.repeat(70))
console.log(`Python 工具调用的内网路径：${py.size} 条`)
console.log(`Java 侧映射的内网路径：    ${java.size} 条`)
console.log('')

console.log('── Python 要、Java 有没有 ──')
for (const [p, users] of [...py].sort()) {
  if (isPythonServed(p)) continue
  const ok = java.has(p)
  console.log(`  ${ok ? '✓' : '✗'} ${p}`)
  if (!ok) console.log(`      调用方：${[...new Set(users)].join(', ')}`)
}

if (served.length) {
  console.log('')
  console.log('── Python 自己提供（给 Java 调，不参与比对）──')
  for (const s of served.sort((a, b) => a.path.localeCompare(b.path))) {
    console.log(`  · ${s.path}  (${[...new Set(s.users)].join(', ')})`)
  }
}

console.log('')
console.log('── Java 有、Python 调不调 ──')
for (const [p, where] of [...java].sort()) {
  if (p.startsWith('/internal/')) {
    console.log(`  ${py.has(p) ? '✓' : '·'} ${p}  (${[...new Set(where)].join(', ')})`)
  }
}

console.log('')
if (missing.length) {
  console.log(`✗ ${missing.length} 条 Python 需要的路径 Java 侧不存在：`)
  for (const m of missing) console.log(`   - ${m.path}  ← ${[...new Set(m.users)].join(', ')}`)
  process.exit(1)
}
console.log('✓ 全部对齐：Python 工具调用的每条内网路径，Java 侧都有对应映射')
