/**
 * 把真实的 .vue 页面编译出来，在真 Chrome 里渲染，用于本地视觉/交互验收。
 *
 * ## 为什么不用 `vite build` / `vite dev`
 *
 * 本机沙箱不允许子进程通过管道通信（`spawn EPERM`），而 vite 必须 spawn
 * esbuild 子进程来转 TS 与压缩，所以 vite 起不来。这是环境限制，不是代码问题
 * （`vue-tsc --noEmit` 已通过，等价于类型层面的构建校验）。
 *
 * ## 这套脚本的做法
 *
 *   - `@vue/compiler-sfc`（纯 CJS，无子进程）把 SFC 编译成 render 函数
 *   - `vue.global.prod.js` + `vue-router.global.prod.js` 在真实 Chrome 里跑
 *   - **真实源码参与**：页面 import 的 `@/api/*`、`@/utils/*` 全部按真实路径
 *     递归编译，不做"删掉 import 了事"——那样会在运行时抛 ReferenceError，
 *     而它往往被页面的 try/catch 接住，渲染成一行小字，极易误判成样式问题
 *   - 后端用桩：`fetch` 与 `WebSocket` 按契约回放
 *
 * ## 依赖解析为什么要递归
 *
 * 页面 import 了 `@/api/auth`，而 `auth.ts` 又 import 了 `@/api/http`。
 * 只解析第一层的话，第二层就是 undefined，症状是"点登录没反应"。
 * 所以这里从入口文件出发，按 `@/` 别名把整张图走一遍。
 *
 * 用法：
 *   node scripts/render_pages.mjs            # 生成 .preview 下的页面
 *   node scripts/render_pages.mjs --shot     # 顺带用 Chrome 截图
 */

import fs from 'node:fs'
import path from 'node:path'
import { createRequire } from 'node:module'

const require = createRequire(import.meta.url)
const ROOT = path.resolve(process.cwd())
const SRC = path.join(ROOT, 'src')
const OUT = path.join(ROOT, '.preview')
const SHOT = process.argv.includes('--shot')

// ---------------------------------------------------------------- 依赖定位

function findPkg(prefix) {
  const base = path.join(ROOT, 'node_modules', '.pnpm')
  const hit = fs.readdirSync(base).find((d) => d.startsWith(prefix))
  if (!hit) throw new Error(`找不到 ${prefix}`)
  return path.join(base, hit, 'node_modules')
}

const vuePkg = findPkg('vue@')
const sfcPkg = findPkg('@vue+compiler-sfc@')
const tsPkg = findPkg('typescript@')
const routerPkg = findPkg('vue-router@')

const { parse, compileScript } = require(
  path.join(sfcPkg, '@vue', 'compiler-sfc', 'dist', 'compiler-sfc.cjs.js')
)
const ts = require(path.join(tsPkg, 'typescript', 'lib', 'typescript.js'))

// ---------------------------------------------------------------- 编译工具

function stripTypes(code, filename) {
  const out = ts.transpileModule(code, {
    compilerOptions: {
      target: ts.ScriptTarget.ES2020,
      module: ts.ModuleKind.ESNext,
      removeComments: false,
    },
    fileName: filename,
    reportDiagnostics: true,
  })
  const fatal = (out.diagnostics || []).filter((d) => d.category === 1)
  if (fatal.length) {
    const msgs = fatal.map((d) => ts.flattenDiagnosticMessageText(d.messageText, ' '))
    throw new Error(`${filename} 转译失败：\n  ${msgs.join('\n  ')}`)
  }
  return out.outputText
}

/**
 * 把 ESM 降级成脚本。
 *
 * 关键点（都是实打实踩出来的）：
 *   1. `import { a as _a } from 'vue'` 里 **Vue 上导出的是 `a`**，本地名是 `_a`。
 *      逐项映射必须按"导出名"取，否则拿到 undefined。
 *   2. 只删 import 不建绑定 → ReferenceError，页面白屏。
 *   3. **模块名必须归一**。同一模块可能被 `@/api/http` 和 `./http` 两种写法
 *      import（队长那版 `auth.ts` 就是 `import ... from './http'`）。
 *      若按原始 spec 去 `__modules[...]` 取值，相对路径那一种会拿到 undefined，
 *      症状是 "request is not a function"——看着像业务 bug，其实是打包器的锅。
 *      这里统一用 `resolveSpec()` 解析成绝对路径后再转成规范名。
 *
 * @param code       已剥类型的模块源码
 * @param fromFile   该模块的绝对路径（用于解析相对 import）
 */
function toScript(code, fromFile) {
  const bindings = []

  const norm = (spec) => {
    const abs = fromFile ? resolveSpec(spec, fromFile) : null
    if (!abs) return spec // 'vue' / 'vue-router' 等外部模块原样保留
    return moduleNameOf(abs)
  }

  code = code.replace(
    /^\s*import\s+\{([^}]*)\}\s*from\s*['"]([^'"]+)['"];?\s*$/gm,
    (_all, inner, spec) => {
      const name = norm(spec)
      for (const piece of inner.split(',')) {
        const t = piece.trim()
        if (!t) continue
        if (/\s+as\s+/.test(t)) {
          const [exported, local] = t.split(/\s+as\s+/).map((s) => s.trim())
          bindings.push({ local, spec: name, exported })
        } else {
          bindings.push({ local: t, spec: name, exported: t })
        }
      }
      return ''
    }
  )

  code = code.replace(
    /^\s*import\s+\*\s+as\s+(\w+)\s+from\s*['"]([^'"]+)['"];?\s*$/gm,
    (_a, local, spec) => {
      bindings.push({ local, spec: norm(spec), exported: '*' })
      return ''
    }
  )

  // 默认导入：`import foo from './x'`
  code = code.replace(
    /^\s*import\s+(\w+)\s+from\s*['"]([^'"]+)['"];?\s*$/gm,
    (_a, local, spec) => {
      bindings.push({ local, spec: norm(spec), exported: 'default' })
      return ''
    }
  )

  code = code.replace(/^\s*import\s+.*?from\s*['"][^'"]+['"];?\s*$/gm, '')
  code = code.replace(/^\s*import\s+['"][^'"]+['"];?\s*$/gm, '')

  code = code.replace(/^\s*export\s+default\s+/gm, 'const __default__ = ')
  code = code.replace(/^\s*export\s+(async\s+)?function\s+/gm, '$1function ')
  code = code.replace(/^\s*export\s+(const|let|var|class)\s+/gm, '$1 ')
  code = code.replace(/^\s*export\s+interface\s+\w+[\s\S]*?^\}/gm, '')
  code = code.replace(/^\s*export\s+type\s+[^\n]*$/gm, '')
  code = code.replace(/^\s*export\s*\{[^}]*\}\s*;?\s*$/gm, '')

  const decls = bindings
    .map((b) =>
      b.exported === '*'
        ? `const ${b.local} = __modules[${JSON.stringify(b.spec)}] || {};`
        : `const ${b.local} = (__modules[${JSON.stringify(b.spec)}] || {}).${b.exported};`
    )
    .join('\n')

  return { code: `${decls}\n${code}`, bindings }
}

/** 绝对路径 → 规范模块名。全仓库统一用它，避免同一文件出现两种名字。 */
function moduleNameOf(absPath) {
  const rel = path.relative(SRC, absPath).replace(/\\/g, '/')
  return '@/' + rel.replace(/\.(ts|vue)$/, '')
}

function collectExports(js) {
  const names = new Set()
  for (const m of js.matchAll(/(?:^|\n)\s*export\s+(?:async\s+)?function\s+(\w+)/g)) names.add(m[1])
  for (const m of js.matchAll(/(?:^|\n)\s*export\s+(?:const|let|var|class)\s+(\w+)/g)) names.add(m[1])
  // export { a, b } / export type { X }
  for (const m of js.matchAll(/export\s+(?:type\s+)?\{([^}]*)\}/g)) {
    for (const piece of m[1].split(',')) {
      const t = piece.trim().split(/\s+as\s+/).pop()
      if (t) names.add(t.trim())
    }
  }
  return [...names]
}

// ---------------------------------------------------------------- 依赖图

/** `@/x` → src/x；相对路径按文件所在目录解析；补 .ts/.vue/index。 */
function resolveSpec(spec, fromFile) {
  let base
  if (spec.startsWith('@/')) base = path.join(SRC, spec.slice(2))
  else if (spec.startsWith('.')) base = path.resolve(path.dirname(fromFile), spec)
  else return null // 'vue' / 'vue-router' 等外部模块

  for (const cand of [base, base + '.ts', base + '.vue', path.join(base, 'index.ts'), path.join(base, 'index.vue')]) {
    if (fs.existsSync(cand) && fs.statSync(cand).isFile()) return cand
  }
  return null
}

const moduleCache = new Map() // absPath -> { js, exports }

/** 递归编译一个模块（.ts 或 .vue），返回它的 js 与导出名。 */
function buildModule(absPath, seen = new Set()) {
  if (moduleCache.has(absPath)) return moduleCache.get(absPath)
  if (seen.has(absPath)) throw new Error('循环依赖：' + absPath)
  seen.add(absPath)

  const rel = path.relative(SRC, absPath).replace(/\\/g, '/')
  const modName = moduleNameOf(absPath)
  let rawJs
  let css = ''

  if (absPath.endsWith('.vue')) {
    const source = fs.readFileSync(absPath, 'utf8')
    const id = rel.replace(/[^a-z0-9]/gi, '-')
    const { descriptor, errors } = parse(source, { filename: absPath })
    if (errors.length) {
      throw new Error(`${rel} SFC 解析失败：${errors.map((e) => e.message).join('; ')}`)
    }
    // inlineTemplate: true —— 编译器自己把 setup 与 render 接好。
    // 早先用 false 再手工挂 render，结果 onMounted 从不执行、fetch 一次都没发，
    // 页面框架正常但内容永远为空，像极了渲染 bug。
    const compiled = compileScript(descriptor, {
      id,
      inlineTemplate: true,
      templateOptions: { compilerOptions: { mode: 'module' } },
    })
    rawJs = compiled.content
    css = (descriptor.styles || []).map((s) => s.content).join('\n')
  } else {
    rawJs = fs.readFileSync(absPath, 'utf8')
  }

  // 先递归处理它 import 的本地模块
  for (const m of rawJs.matchAll(/from\s*['"]([^'"]+)['"]/g)) {
    const dep = resolveSpec(m[1], absPath)
    if (dep) buildModule(dep, new Set(seen))
  }

  const js = stripTypes(rawJs, rel)
  const exports = collectExports(js)
  const { code } = toScript(js, absPath)

  const exportsObj = exports
    .map((n) => `  ${n}: typeof ${n} !== 'undefined' ? ${n} : undefined,`)
    .join('\n')

  const wrapped =
    `(function(){\n${code}\n` +
    `__modules[${JSON.stringify(modName)}] = {\n${exportsObj}\n};\n` +
    (absPath.endsWith('.vue') ? `__defaults[${JSON.stringify(modName)}] = __default__;\n` : '') +
    `})();\n`

  const result = { js: wrapped, exports, css }
  moduleCache.set(absPath, result)
  return result
}

// ---------------------------------------------------------------- 桩

const stub = `
// ======================= 契约回放桩 =======================
window.__LOG__ = [];
function log(x) { window.__LOG__.push(x); }

localStorage.setItem('zhidu_token', 'fake-not-a-secret-preview-token');
localStorage.setItem('zhidu_user', JSON.stringify({ id: 2, name: '江正雨', role: 'STUDENT' }));
localStorage.setItem('zhidu_course_id', '1');

const CITATIONS = [
  { id: '1', title: '第3章 处理机调度与死锁.pptx', page: 93, score: 0.881,
    snippet: '产生死锁的四个必要条件：1、互斥条件（只能一人使用）——进程对所分配到的资源进行排它性使用；2、请求和保持条件……', chunkId: 'c_001', documentId: 'd_001' },
  { id: '2', title: '第3章 处理机调度与死锁.pptx', page: 118, score: 0.854,
    snippet: '银行家算法是一种避免死锁的算法。在资源分配前，先判断系统是否处于安全状态。', chunkId: 'c_002', documentId: 'd_001' },
  { id: '3', title: '第3章 处理机调度与死锁.pptx', page: 150, score: 0.734,
    snippet: '死锁的检测与解除：通过资源分配图化简判断是否存在环路。', chunkId: 'c_003', documentId: 'd_001' }
];

const ANSWER = '死锁的产生需要同时满足四个必要条件，缺一不可：\\n\\n1. 互斥条件——资源在一段时间内只能被一个进程占用\\n2. 请求和保持条件——进程已持有至少一个资源，又请求新资源而被阻塞\\n3. 不剥夺条件——已获得的资源未使用完前不能被强行剥夺\\n4. 环路等待条件——存在进程与资源的环形等待链\\n\\n只要破坏其中任意一个条件，死锁就不会发生。';

window.fetch = function (url, init) {
  url = String(url);
  init = init || {};
  log('fetch ' + (init.method || 'GET') + ' ' + url);

  function reply(status, payload) {
    return Promise.resolve({
      ok: status >= 200 && status < 300,
      status: status,
      json: function () { return Promise.resolve(payload); }
    });
  }

  if (url.indexOf('/auth/captcha') >= 0) {
    // 1x1 透明 PNG，够 <img> 渲染即可
    var px = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==';
    return reply(200, { code: 'OK', data: { captchaId: 'captcha_preview_1', image: px, expiresIn: 300 } });
  }
  if (url.indexOf('/auth/login') >= 0) {
    if (String(init.body).indexOf('wrong') >= 0) {
      return reply(401, { code: 'UNAUTHENTICATED', message: '用户名或密码错误' });
    }
    return reply(200, { code: 'OK', data: {
      token: 'fake-not-a-secret-preview-token', expiresIn: 7200,
      user: { id: 2, name: '江正雨', role: 'STUDENT', username: '2024337' }
    }});
  }
  if (url.indexOf('/auth/register') >= 0) return reply(200, { code: 'OK', data: { userId: 7 } });
  if (url.indexOf('/auth/me') >= 0) {
    return reply(200, { code: 'OK', data: { id: 2, name: '江正雨', role: 'STUDENT', primaryOrg: null } });
  }
  if (url.indexOf('/courses') >= 0 && !/\\/courses\\/[^/]+\\//.test(url)) {
    return reply(200, { code: 'OK', data: { items: [
      { id: '1', name: '操作系统', term: '2026-2027-1', role: 'STUDENT' }
    ]}});
  }
  if (url.indexOf('/qa-runs') >= 0 && (!init.method || init.method === 'POST')) {
    if (window.__QA_MISSING__) {
      return reply(404, { code: 'NOT_FOUND', message: '问答入口未就绪' });
    }
    // 不要在这里推帧。真实链路是：
    //   POST /qa-runs 返回 runId → 前端**带着 runId 新建 WS 连接** → 服务端补发
    // 若在这里推，帧会推给上一轮遗留的连接（或还没建好的连接），
    // 结果是页面收不到任何帧——看起来像页面的 bug，其实是桩的时序错了。
    // 正确做法：建连（onopen）之后再推。
    return reply(202, { code: 'OK', data: { runId: 'r_preview0001', wsUrl: '/ws?runId=r_preview0001' } });
  }
  return reply(404, { code: 'NOT_FOUND', message: 'stub 未实现: ' + url });
};

window.__START_WS__ = function () {
  if (!window.__ws) return;
  const frames = [];
  let seq = 0;
  function frame(type, data) {
    seq += 1;
    frames.push({ v: 1, runId: 'r_preview0001', seq: seq, ts: Date.now(), type: type, data: data });
  }
  frame('run.start', { skillId: 'qa', model: 'Qwen3.8-flash', toolsAvailable: ['search_course_material'] });
  frame('citation', { citations: CITATIONS });
  frame('tool.call', { callId: 'call_1', name: 'search_course_material',
                       args: { query: '死锁的四个必要条件' }, display: '检索课程资料' });
  frame('tool.result', { callId: 'call_1', ok: true, latencyMs: 213,
                         summary: '检索「死锁的四个必要条件」命中 3 条', degraded: null });
  const chunks = ANSWER.match(/[\\s\\S]{1,4}/g) || [];
  chunks.forEach(function (piece) { frame('token', { t: piece }); });
  frame('run.end', { finishReason: 'stop', usage: { in: 1250, out: 237 } });

  const ws = window.__ws;
  let idx = 0;
  function pump() {
    if (!ws || idx >= frames.length) return;
    const f = frames[idx++];
    if (ws.onmessage) ws.onmessage({ data: JSON.stringify(f) });
    setTimeout(pump, 8);
  }
  setTimeout(pump, 30);
};

window.WebSocket = function (url) {
  log('ws connect ' + url);
  const self = this;
  this.url = url;
  this.readyState = 0;
  this.OPEN = 1;
  this.CONNECTING = 0;
  this.CLOSED = 3;
  this.sent = [];
  window.__ws = this;
  setTimeout(function () {
    self.readyState = 1;
    if (self.onopen) self.onopen({});
    // 建连之后再补发这个 run 的帧（服务端行为：resume(runId, 0, session)）
    if (url.indexOf('runId=r_preview0001') >= 0) window.__START_WS__();
  }, 10);
  this.send = function (raw) { self.sent.push(raw); log('ws send ' + raw); };
  this.close = function () {
    self.readyState = 3;
    if (self.onclose) self.onclose({});
  };
};
window.WebSocket.OPEN = 1;
window.WebSocket.CONNECTING = 0;
window.WebSocket.CLOSED = 3;
`

// ---------------------------------------------------------------- 组装 HTML

const baseCss = fs.readFileSync(path.join(SRC, 'styles', 'main.css'), 'utf8')
fs.mkdirSync(OUT, { recursive: true })
fs.copyFileSync(path.join(vuePkg, 'vue', 'dist', 'vue.global.prod.js'), path.join(OUT, 'vue.global.prod.js'))
fs.copyFileSync(
  path.join(routerPkg, 'vue-router', 'dist', 'vue-router.global.prod.js'),
  path.join(OUT, 'vue-router.global.prod.js')
)

/** 编译某个页面，返回可直接内联进 HTML 的 js 与它用到的 css。 */
function buildPage(entryRel) {
  moduleCache.clear()
  const entryAbs = path.join(SRC, entryRel)
  buildModule(entryAbs)

  const modName = moduleNameOf(entryAbs)
  const js = [...moduleCache.values()].map((m) => m.js).join('\n')
  const css = [...moduleCache.values()].map((m) => m.css).filter(Boolean).join('\n')

  return { js, css, componentExpr: `__defaults[${JSON.stringify(modName)}]` }
}

function htmlFor(title, page, extraGlobals = '') {
  return `<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<title>${title}</title>
<style>${baseCss}\n${page.css}</style>
<script src="./vue.global.prod.js"></script>
<script src="./vue-router.global.prod.js"></script>
</head>
<body>
<div id="app"></div>
<script>
window.__ASYNC_ERRORS__ = [];
function report(kind, detail) {
  var s = String(detail && detail.stack || detail);
  window.__ASYNC_ERRORS__.push(kind + ': ' + s);
  var d = document.createElement('pre');
  d.className = 'harness-error';
  d.style.cssText = 'color:#c00;padding:12px;white-space:pre-wrap;font-size:12px;border-top:2px solid #c00;background:#fff5f5';
  d.textContent = kind + '：' + s;
  document.body.appendChild(d);
}
window.addEventListener('error', function (ev) { report('运行时错误', ev.error || ev.message); });
window.addEventListener('unhandledrejection', function (ev) { report('未处理的 Promise 拒绝', ev.reason); });
${stub}
${extraGlobals}
const __modules = {};
const __defaults = {};
__modules['vue'] = Vue;
__modules['vue-router'] = {
  useRouter: VueRouter.useRouter,
  useRoute: VueRouter.useRoute,
  RouterView: VueRouter.RouterView,
  RouterLink: VueRouter.RouterLink,
  createWebHistory: function () { return VueRouter.createMemoryHistory('/chat'); },
  createWebHashHistory: function () { return VueRouter.createMemoryHistory('/chat'); },
  createMemoryHistory: function () { return VueRouter.createMemoryHistory('/chat'); },
  createRouter: function (opts) {
    return VueRouter.createRouter(Object.assign({}, opts, {
      history: VueRouter.createMemoryHistory('/chat'),
    }));
  },
};
let __component__ = null;
try {
${page.js}
__component__ = ${page.componentExpr};
} catch (e) {
  report('装配失败', e);
}
if (__component__) {
  try {
    const app = Vue.createApp(__component__);
    app.use(__modules['vue-router'].createRouter({
      routes: [
        { path: '/', component: { template: '<div/>' } },
        { path: '/chat', component: { template: '<div/>' } },
        { path: '/login', component: { template: '<div/>' } },
        { path: '/kb', component: { template: '<div/>' } },
      ],
    }));
    app.mount('#app');
  } catch (e) {
    report('挂载失败', e);
  }
}
</script>
</body>
</html>`
}

const AUTODRIVE = `
setTimeout(function () {
  var ta = document.querySelector('.composer textarea');
  if (ta) {
    var setter = Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value').set;
    setter.call(ta, '死锁的四个必要条件是什么？');
    ta.dispatchEvent(new Event('input', { bubbles: true }));
  }
  setTimeout(function () {
    var form = document.querySelector('.composer');
    var btn = form && (form.querySelector('button[type=submit]') || form.querySelector('button'));
    if (btn) btn.click();
  }, 60);
}, 150);
`

// 页面清单：以仓库里实际存在的为准
const loginPage = buildPage('views/login/index.vue')
const chatPage = buildPage('views/chat/index.vue')
const mistakePage = buildPage('views/mistake/index.vue')

console.log('✓ vue 绑定已注册；页面模块数 login=' +
  (loginPage.js.match(/__modules\[/g) || []).length)

fs.writeFileSync(path.join(OUT, 'login.html'), htmlFor('登录页 · 已登录态', loginPage), 'utf8')

const guest = htmlFor('登录页 · 未登录态', loginPage)
  .replace("localStorage.setItem('zhidu_token', 'fake-not-a-secret-preview-token');",
           "localStorage.removeItem('zhidu_token');")
  .replace("localStorage.setItem('zhidu_user', JSON.stringify({ id: 2, name: '江正雨', role: 'STUDENT' }));",
           "localStorage.removeItem('zhidu_user');")
fs.writeFileSync(path.join(OUT, 'login-guest.html'), guest, 'utf8')

fs.writeFileSync(path.join(OUT, 'chat.html'), htmlFor('问答页', chatPage), 'utf8')
fs.writeFileSync(path.join(OUT, 'chat-streaming.html'), htmlFor('问答页 · 流式回答', chatPage, AUTODRIVE), 'utf8')
fs.writeFileSync(
  path.join(OUT, 'chat-noendpoint.html'),
  htmlFor('问答页 · 入口缺失', chatPage, AUTODRIVE).replace(
    'const __modules = {};',
    'window.__QA_MISSING__ = true;\nconst __modules = {};'
  ),
  'utf8'
)

console.log('✓ 已生成 .preview/{login,login-guest,chat,chat-streaming,chat-noendpoint}.html')

// ---- 错题本页 ----
// 这里刻意给"混合掌握度"的数据：既有 0/1（待攻克）也有 2/3（已回升），
// 才能验证 mastery 真的被后端带回来了。之前后端不返回 mastery 时，
// 页面把一切都当 0，全部堆在"待攻克"里——数据看着正常，其实是错的。
const MISTAKE_ROWS = [
  { knowledgePoint: '死锁的四个必要条件', wrongCount: 3, lastWrongAt: '2026-12-14T21:10:00',
    mastery: 0, reviewItemId: 'ri_1', courseId: '1' },
  { knowledgePoint: '银行家算法的安全性检查', wrongCount: 2, lastWrongAt: '2026-12-14T20:02:00',
    mastery: 1, reviewItemId: 'ri_2', courseId: '1' },
  // 已回升的两条：如果 mastery 丢失，它们会被错当成 0 混进"待攻克"
  { knowledgePoint: '页面置换算法（LRU 与 OPT）', wrongCount: 2, lastWrongAt: '2026-12-13T19:40:00',
    mastery: 2, reviewItemId: 'ri_3', courseId: '1' },
  { knowledgePoint: '进程状态转换', wrongCount: 1, lastWrongAt: '2026-12-12T22:00:00',
    mastery: 3, reviewItemId: 'ri_4', courseId: '1' },
]

const mistakeStub = `
window.__MISTAKES__ = ${JSON.stringify(MISTAKE_ROWS)};
(function () {
  const base = window.fetch;
  window.fetch = function (url, init) {
    url = String(url);
    if (url.indexOf('/mistakes') >= 0 && (!init || !init.method || init.method === 'GET')) {
      log('fetch GET ' + url);
      return Promise.resolve({
        ok: true, status: 200,
        json: function () {
          return Promise.resolve({ code: 'OK', data: { items: window.__MISTAKES__ } });
        }
      });
    }
    return base ? base(url, init) : Promise.reject(new Error('no base fetch'));
  };
})();
`

fs.writeFileSync(
  path.join(OUT, 'mistake.html'),
  htmlFor('错题本与掌握度', mistakePage, mistakeStub),
  'utf8'
)
console.log('✓ 已生成 .preview/mistake.html')

// ---------------------------------------------------------------- 截图

if (SHOT) {
  const { execFileSync } = await import('node:child_process')
  const chrome = [
    'C:/Program Files/Google/Chrome/Application/chrome.exe',
    'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe',
  ].find((p) => fs.existsSync(p))
  if (!chrome) {
    console.error('找不到 Chrome/Edge，跳过截图')
  } else {
    const shots = [
      ['login-guest.html', 'login-guest.png', 900],
      ['login.html', 'login.png', 900],
      ['chat.html', 'chat-empty.png', 900],
      ['chat-streaming.html', 'chat-streaming.png', 1400],
      ['chat-noendpoint.html', 'chat-noendpoint.png', 900],
    ]
    for (const [page, png, height] of shots) {
      const out = path.join(OUT, png)
      try {
        execFileSync(
          chrome,
          [
            '--headless=new', '--disable-gpu', '--hide-scrollbars', '--no-sandbox',
            '--disable-extensions', '--allow-file-access-from-files',
            `--window-size=1280,${height}`, `--screenshot=${out}`,
            '--virtual-time-budget=4000',
            `file:///${path.join(OUT, page).replace(/\\/g, '/')}`,
          ],
          { stdio: 'ignore', timeout: 60000 }
        )
        console.log('  ✓ ' + png)
      } catch (e) {
        console.error('  ✗ 截图失败 ' + page + ': ' + e.message)
      }
    }
  }
}
