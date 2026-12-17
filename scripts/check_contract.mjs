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

function collectPythonPaths() {
  const dir = path.join(ROOT, 'agent-python', 'app', 'tools')
  const found = new Map() // path -> [哪些工具文件在用]

  for (const name of fs.readdirSync(dir)) {
    if (!name.endsWith('.py')) continue
    const src = fs.readFileSync(path.join(dir, name), 'utf8')
    // 只抓以 /internal/ 开头的字面量，避免把文档里的示例路径算进来
    for (const m of src.matchAll(/["'`](\/internal\/v1\/[^"'`\s]*)["'`]/g)) {
      const raw = m[1]
      // f-string 里的 {course_id} 统一成 Java 的驼峰占位符
      const norm = raw
        .replace(/\{course_id\}/g, '{courseId}')
        .replace(/\{item_id\}/g, '{itemId}')
        .replace(/\{run_id\}/g, '{runId}')
      if (!found.has(norm)) found.set(norm, [])
      found.get(norm).push(name)
    }
  }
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

const missing = []
for (const [p, users] of py) {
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
  const ok = java.has(p)
  console.log(`  ${ok ? '✓' : '✗'} ${p}`)
  if (!ok) console.log(`      调用方：${[...new Set(users)].join(', ')}`)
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
