/**
 * 把 M3 的 .vue 单文件组件真编译 + 真渲染，用于本地视觉验收。
 *
 * 为什么不用 `vite build`：
 *   pnpm install 在本机沙箱里被拦（spawn EPERM），node_modules 里的依赖链接
 *   被改成了 `.ignored_*`，vite 起不来。但 `@vue/compiler-sfc` 的 CJS 构建
 *   是完整可用的——用它把 SFC 编译成 render 函数，再配上 vue.global.prod.js，
 *   就能在真实 Chrome 里渲染出真实界面。
 *
 * 这验证的东西和 vite build 的关键部分是同一个：
 *   模板语法是否正确、script setup 是否成立、样式是否生效、渲染结果长什么样。
 * 不验证的：tree-shaking、gzip 体积、路由懒加载（那些要靠 vite）。
 *
 * 用法：node scripts/render_mistake.mjs
 */

import fs from 'node:fs'
import path from 'node:path'
import { createRequire } from 'node:module'

const require = createRequire(import.meta.url)
const ROOT = path.resolve(process.cwd())
const OUT_DIR = path.join(ROOT, '.preview')

// --empty：渲染空状态（验证"还没有错题记录"这条真实用户路径）
const EMPTY = process.argv.includes('--empty')

// ---- 定位依赖（pnpm 的 .pnpm 扁平目录） ----
function findPkg(pattern) {
  const base = path.join(ROOT, 'node_modules', '.pnpm')
  const hit = fs.readdirSync(base).find((d) => d.startsWith(pattern))
  if (!hit) throw new Error(`找不到 ${pattern}`)
  return path.join(base, hit, 'node_modules')
}

const vuePkg = findPkg('vue@')
const sfcPkg = findPkg('@vue+compiler-sfc@')
const tsPkg = findPkg('typescript@')

const { parse, compileScript, compileTemplate } = require(
  path.join(sfcPkg, '@vue', 'compiler-sfc', 'dist', 'compiler-sfc.cjs.js')
)
const ts = require(path.join(tsPkg, 'typescript', 'lib', 'typescript.js'))

// ======================================================================
// 编译 SFC
// ======================================================================

const srcPath = path.join(ROOT, 'src', 'views', 'mistake', 'index.vue')
const source = fs.readFileSync(srcPath, 'utf8')
const id = 'mistake-page'

const { descriptor, errors } = parse(source, { filename: srcPath })
if (errors.length) {
  console.error('✗ SFC 解析失败：')
  errors.forEach((e) => console.error('   ', e.message))
  process.exit(1)
}
console.log('✓ SFC 解析通过')

// ---- script setup + TypeScript ----
// 真实的 vite 构建流程里，@vitejs/plugin-vue 会把 script setup 交给 esbuild 剥类型。
// 这里没有 esbuild（依赖链接损坏），改用 TypeScript 自己的 transpileModule 剥类型——
// 效果对"能不能渲染"这件事是一样的。
//
// **inlineTemplate: true 是必须的**。
// 早先用 false，然后手动把 render 挂到组件上：结果页面框架能出来，
// 但 `onMounted` 从未执行、`fetch` 一次都没被调用，列表永远是空的。
// 原因是 inlineTemplate:false 产出的 render 依赖 setup 的 bindings 元信息，
// 这份元信息由编译器在 inline 模式下直接内联进 render 函数体；
// 手动拼接时它丢了，render 能跑（拿到 undefined 也不报错），
// 但 setup 返回的响应式引用没被正确接通，生命周期也没挂上。
// 用 inlineTemplate:true 后，编译器自己把两部分接好，不再需要手工接线。
let scriptCode = ''
try {
  const compiled = compileScript(descriptor, {
    id,
    inlineTemplate: true,
    templateOptions: { compilerOptions: { mode: 'module' } },
  })
  scriptCode = compiled.content
  console.log('✓ script setup + 模板内联编译通过')
} catch (e) {
  console.error('✗ script setup 编译失败：', e.message)
  process.exit(1)
}

// 剥 TypeScript 类型
const transpiled = ts.transpileModule(scriptCode, {
  compilerOptions: {
    target: ts.ScriptTarget.ES2020,
    module: ts.ModuleKind.ESNext,
    removeComments: false,
  },
  reportDiagnostics: true,
})
if (transpiled.diagnostics && transpiled.diagnostics.length) {
  const fatal = transpiled.diagnostics.filter((d) => d.category === 1)
  if (fatal.length) {
    console.error('✗ TypeScript 转译有错误：')
    fatal.forEach((d) =>
      console.error('   ', ts.flattenDiagnosticMessageText(d.messageText, ' '))
    )
    process.exit(1)
  }
}
scriptCode = transpiled.outputText
console.log('✓ TypeScript 类型剥离通过')

// ======================================================================
// 编译同目录的 api.ts（组件依赖它，不能只删 import 了事）
// ======================================================================
// 组件里写着 `import { listMistakes, updateMastery } from './api'`。
// 我一开始的 toIIFE 把所有 import 行都删了，结果运行时抛
// "listMistakes is not defined"——而它被页面的 try/catch 接住，
// 渲染成一个红色小字提示，非常容易被当成样式问题忽略掉。
// 正确做法：把 api.ts 也转成脚本，导出物挂到同名全局上。
const apiPath = path.join(ROOT, 'src', 'views', 'mistake', 'api.ts')
const apiSource = fs.readFileSync(apiPath, 'utf8')
const apiTranspiled = ts.transpileModule(apiSource, {
  compilerOptions: {
    target: ts.ScriptTarget.ES2020,
    module: ts.ModuleKind.ESNext,
    removeComments: false,
  },
})
let apiCode = apiTranspiled.outputText

// 收集 `export async function foo` / `export function foo` / `export interface`
const apiExports = new Set()
for (const m of apiCode.matchAll(/export\s+(?:async\s+)?function\s+([A-Za-z0-9_$]+)/g)) {
  apiExports.add(m[1])
}
apiCode = apiCode
  .replace(/export\s+(async\s+)?function\s+/g, '$1function ')
  .replace(/export\s+(const|let|var|class)\s+/g, '$1 ')
  // interface / type 是纯类型，剥掉即可
  .replace(/^export\s+interface\s+[A-Za-z0-9_$]+[\s\S]*?^\}/gm, '')
  .replace(/^export\s+type\s+[^\n]*$/gm, '')

console.log(`✓ 已编译 api.ts（导出 ${apiExports.size} 个：${[...apiExports].join(', ')}）`)

// ======================================================================
// 组装成浏览器可执行的全局脚本
// ======================================================================
// compileScript / compileTemplate 产出的是 ESM：
//   import { defineComponent as _defineComponent } from "vue"
//   export default { ... }
// 浏览器里没有模块加载器，这里把它降级成脚本：
//   1. 把每条 `import { a as _a, b } from "vue"` 的绑定名收集起来
//   2. 删掉 import 语句
//   3. 在顶部生成 `const { _a, b } = Vue`（Vue 来自 vue.global.prod.js 提供的全局）
//   4. `export default` → 赋值给一个变量
//
// 关键点：**不能只删 import 不管绑定**。compileScript 会把 `defineComponent`
// 重命名成 `_defineComponent`，删掉 import 后它就是未定义的——报错
// "ReferenceError: _defineComponent is not defined"，页面白屏。
//
// 更进一步：别名两端都要记。`import { defineComponent as _defineComponent }`
// 里，**Vue 上导出的是 `defineComponent`**，本地名才是 `_defineComponent`。
// 直接 `const { _defineComponent } = Vue` 拿到的是 undefined，
// 于是又变成 "TypeError: _defineComponent is not a function"。
// 必须生成 `const _defineComponent = Vue.defineComponent` 这种逐项映射。
// （这两个错误都是实际踩出来的，不是假想。）

const vueBindings = new Map() // local -> exported

function collectVueImports(code) {
  const re = /import\s*\{([^}]*)\}\s*from\s*['"]vue['"];?/g
  let m
  while ((m = re.exec(code)) !== null) {
    for (const piece of m[1].split(',')) {
      const t = piece.trim()
      if (!t) continue
      if (t.includes(' as ')) {
        const [exported, local] = t.split(/\s+as\s+/).map((s) => s.trim())
        vueBindings.set(local, exported)
      } else {
        vueBindings.set(t, t)
      }
    }
  }
  return code
}

function toIIFE(code) {
  collectVueImports(code)
  return code
    .replace(/^import\s+\{[^}]*\}\s*from\s*['"]vue['"];?\s*$/gm, '')
    .replace(/^import\s+.*?from\s+['"].*?['"];?\s*$/gm, '')
    .replace(/^import\s+['"].*?['"];?\s*$/gm, '')
    .replace(/export\s+default\s+/, 'const __component__ = ')
}

let script = toIIFE(scriptCode)

// 逐项映射：const _defineComponent = Vue.defineComponent, ref = Vue.ref, ...
const vueBridge = vueBindings.size
  ? 'const ' +
    [...vueBindings.entries()].map(([local, exported]) => `${local} = Vue.${exported}`).join(',\n      ') +
    ';'
  : ''
console.log(
  `✓ 已桥接 ${vueBindings.size} 个 Vue 导入：` +
    [...vueBindings.entries()].map(([l, e]) => (l === e ? l : `${l}←${e}`)).join(', ')
)

// 富化数据：页面初始会 fetch，这里给一个桩，直接喂入典型的错题数据，
// 让截图能体现真实布局（包括待攻克 / 已回升两组、条形、按钮）。
//
// 注意：桩必须**同步**。最早写成 `Promise.resolve(...)`，headless 截图时
// `--virtual-time-budget` 与微任务的配合不稳定，onMounted 里的 load() 常常
// 还没 resolve 就截了，结果是"只有标题、列表全空"，看起来像渲染 bug。
// 这里改成同步返回一个 thenable 立即 resolve，仍走页面真实的
// `await fetch(...)` → `res.json()` 代码路径，只是不再跨真实事件循环。
const stub = `
  // ---- 数据桩：模拟 GET /api/v1/mistakes 的返回 ----
  window.__MISTAKE_DATA__ = ${JSON.stringify(EMPTY ? [] : [
    { knowledgePoint: '死锁的四个必要条件', wrongCount: 3, lastWrongAt: '2026-12-14T21:10:00',
      mastery: 0, reviewItemId: 'ri_1' },
    { knowledgePoint: '银行家算法的安全性检查', wrongCount: 2, lastWrongAt: '2026-12-14T20:02:00',
      mastery: 1, reviewItemId: 'ri_2' },
    { knowledgePoint: '页面置换算法（LRU 与 OPT）', wrongCount: 2, lastWrongAt: '2026-12-13T19:40:00',
      mastery: 1, reviewItemId: 'ri_3' },
    { knowledgePoint: '时间片轮转的调度开销', wrongCount: 1, lastWrongAt: '2026-12-13T18:15:00',
      mastery: 2, reviewItemId: 'ri_4' },
    { knowledgePoint: '进程状态转换', wrongCount: 1, lastWrongAt: '2026-12-12T22:00:00',
      mastery: 3, reviewItemId: 'ri_5' }
  ], null, 2)}
  // 同步 thenable：.json() 和 await 都在同一轮微任务内完成
  function __thenable(v) {
    return { then: function (res) { res(v); return this } }
  }
  window.fetch = function () {
    var payload = { code: 'OK', data: { items: window.__MISTAKE_DATA__ } }
    return __thenable({
      ok: true,
      status: 200,
      json: function () { return __thenable(payload) }
    })
  }
  window.localStorage.getItem = function () { return '1' }
`

const app = `
${stub}
${vueBridge}
// ---- api.ts（组件依赖的 listMistakes / updateMastery）----
// 函数声明与组件代码同处一个作用域，组件可直接按裸标识符调用，
// 正好对应组件里那条指向 './api' 的导入被剥离之后的实际情况。
${apiCode}
${script}
// 模板已在 setup 里内联（inlineTemplate: true），组件自带 render，无需手工接线。
const { createApp } = Vue
const app = createApp(__component__)
app.mount('#app')
`

// ======================================================================
// 生成 HTML
// ======================================================================

fs.mkdirSync(OUT_DIR, { recursive: true })

// 样式从 SFC 里抠出来（scoped 的 data-v 属性由编译器加在模板上，这里只要 CSS 本体）
const css = (descriptor.styles || []).map((s) => s.content).join('\n')
// scoped 样式需要把 [data-v-xxx] 去掉，否则选择器匹配不上（我们不注入 scopeId）
const plainCss = css

const baseCss = fs.readFileSync(path.join(ROOT, 'src', 'styles', 'main.css'), 'utf8')

const html = `<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<title>错题本与掌握度 · 渲染验收</title>
<style>${baseCss}\n${plainCss}</style>
<script src="./vue.global.prod.js"></script>
</head>
<body>
<div id="app"></div>
<script>
// 捕获异步错误：onMounted 里的 async 失败不会进下面的 try/catch，
// 会变成"静默白屏"，排查时极易误判。挂个兜底把错误显示出来。
window.__ASYNC_ERRORS__ = []
window.addEventListener('error', function (ev) {
  window.__ASYNC_ERRORS__.push(String(ev.error && ev.error.stack || ev.message))
  var d = document.createElement('pre')
  d.style.cssText = 'color:#c00;padding:12px;white-space:pre-wrap;font-size:12px'
  d.textContent = '异步错误：' + (ev.error && ev.error.stack || ev.message)
  document.body.appendChild(d)
})
window.addEventListener('unhandledrejection', function (ev) {
  window.__ASYNC_ERRORS__.push(String(ev.reason && ev.reason.stack || ev.reason))
  var d = document.createElement('pre')
  d.style.cssText = 'color:#c00;padding:12px;white-space:pre-wrap;font-size:12px'
  d.textContent = '未处理的 Promise 拒绝：' + (ev.reason && ev.reason.stack || ev.reason)
  document.body.appendChild(d)
})
try {
${app}
} catch (e) {
  document.getElementById('app').innerHTML =
    '<pre style="color:#c00;padding:20px;white-space:pre-wrap">渲染失败：' +
    (e && e.stack || e) + '</pre>'
  window.__RENDER_ERROR__ = String(e && e.stack || e)
}
</script>
</body>
</html>`

const outName = EMPTY ? 'mistake-empty.html' : 'mistake.html'
fs.writeFileSync(path.join(OUT_DIR, outName), html, 'utf8')
fs.copyFileSync(
  path.join(vuePkg, 'vue', 'dist', 'vue.global.prod.js'),
  path.join(OUT_DIR, 'vue.global.prod.js')
)

console.log('✓ 已生成 ' + path.join(OUT_DIR, outName))
