/**
 * 交互验收：在真实 Chrome 里跑登录页与问答页的关键用户路径。
 *
 * ## 历史（这段说明很重要，别看漏）
 *
 * 这个脚本最初是给 **M3 自己那版** 页面写的。后来队长 1dddf3b 也推了一套
 * 同名页面（`views/login/`、`views/chat/`），结构完全不同——
 * 他用 `.auth-card` / `.thread` / `.cite` / `.modal-mask`，
 * 我那版用 `.card` / `.msg.bot` / `.citations` / `.confirm`。
 *
 * 所以选择器改成**按当前仓库里的页面结构**写。判断依据不是"谁写的"，
 * 而是"现在跑的是哪一份"——脚本用 `pick()` 一次性探测，找不到就明确报错，
 * 而不是静默跳过让断言假通过。
 *
 * ## 两个必须注意的坑（都实际踩到过）
 *
 * 1. **Vue 的更新是异步的**。`btn.click()` 之后立刻读 DOM 读到的是旧状态，
 *    每个断言前都要 `await sleep()`。
 * 2. **探针必须 await**。早期写成同步取返回值，而探针返回 Promise，
 *    结果 `every` 抛错、后面所有断言变成"探针未执行"——
 *    看起来像页面坏了，其实只是验收脚本自己的问题。
 *
 * 用法：node scripts/verify_pages.mjs
 */

import fs from 'node:fs'
import path from 'node:path'
import { execFileSync } from 'node:child_process'

const ROOT = path.resolve(process.cwd())
const OUT = path.join(ROOT, '.preview')

const CHROME = [
  'C:/Program Files/Google/Chrome/Application/chrome.exe',
  'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe',
].find((p) => fs.existsSync(p))

if (!CHROME) {
  console.error('找不到 Chrome/Edge')
  process.exit(1)
}

function runProbe(pageFile, probeBody, { wait = 1200, budget = 6000 } = {}) {
  const src = fs.readFileSync(path.join(OUT, pageFile), 'utf8')
  const injected = src.replace(
    '</body>',
    `<script>
function sleep(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }
function setVal(el, v) {
  if (!el) throw new Error('setVal: 目标元素不存在');
  var proto = el instanceof HTMLTextAreaElement
    ? HTMLTextAreaElement.prototype
    : HTMLInputElement.prototype;
  var setter = Object.getOwnPropertyDescriptor(proto, 'value').set;
  setter.call(el, v);
  el.dispatchEvent(new Event('input', { bubbles: true }));
}
async function finish() {
  var out = { ok: false, checks: [], errors: [] };
  try {
    var r = await (async function () {
${probeBody}
    })();
    out.checks = r || [];
    out.ok = out.checks.every(function (c) { return c.pass; });
  } catch (e) {
    out.checks.push({ name: '探针执行异常', pass: false, detail: String(e && e.stack || e) });
  }
  out.errors = window.__ASYNC_ERRORS__ || [];
  var pre = document.createElement('pre');
  pre.id = '__probe__';
  pre.textContent = JSON.stringify(out);
  document.body.appendChild(pre);
}
setTimeout(finish, ${wait});
</script>
</body>`
  )
  const tmp = path.join(OUT, '_probe_' + pageFile)
  fs.writeFileSync(tmp, injected, 'utf8')

  const dom = execFileSync(
    CHROME,
    [
      '--headless=new',
      '--disable-gpu',
      '--no-sandbox',
      '--allow-file-access-from-files',
      '--disable-extensions',
      `--virtual-time-budget=${budget}`,
      '--dump-dom',
      `file:///${tmp.replace(/\\/g, '/')}`,
    ],
    { encoding: 'utf8', maxBuffer: 1 << 28, timeout: 120000, stdio: ['ignore', 'pipe', 'ignore'] }
  )

  const m = dom.match(/<pre id="__probe__">([\s\S]*?)<\/pre>/)
  if (!m) {
    return { ok: false, checks: [{ name: '探针未执行（脚本超时或崩溃）', pass: false, detail: '' }], errors: [] }
  }
  return JSON.parse(
    m[1]
      .replace(/&quot;/g, '"')
      .replace(/&lt;/g, '<')
      .replace(/&gt;/g, '>')
      .replace(/&#39;/g, "'")
      .replace(/&amp;/g, '&')
  )
}

let failures = 0
function report(title, result) {
  console.log(`\n▶ ${title}`)
  for (const c of result.checks || []) {
    console.log(`   ${c.pass ? '✓' : '✗'} ${c.name}${c.detail ? '  → ' + String(c.detail).slice(0, 180) : ''}`)
    if (!c.pass) failures += 1
  }
  for (const e of result.errors || []) {
    console.log(`   ⚠ 页面抛错: ${String(e).slice(0, 300)}`)
    failures += 1
  }
}

// ---------------------------------------------------------------- 1. 登录页：Tab 切换
report(
  '登录页 · 切到注册 Tab',
  runProbe(
    'login-guest.html',
    `
    // 新版登录页（派聪明式）：Tab 切换是表单底部的 .alt-btn 按钮
    var tabBtn = document.querySelector('.alt-btn');
    if (!tabBtn) return [{ name: '切换 Tab 按钮', pass: false, detail: '找到 0' }];
    tabBtn.click();
    await sleep(250);
    var txt = document.body.innerText;
    var textInputs = document.querySelectorAll('input[type=text]');
    var pwInputs = document.querySelectorAll('input[type=password]');
    var radios = document.querySelectorAll('input[type=radio]');
    return [
      { name: '出现「确认密码」', pass: /确认密码/.test(txt) },
      { name: '出现「真实姓名」', pass: /真实姓名/.test(txt) },
      { name: '出现角色选择（学生/教师）', pass: /学生/.test(txt) && /教师/.test(txt) },
      { name: '文本框 3（用户名/姓名/验证码）、密码框 2、单选 2',
        pass: textInputs.length === 3 && pwInputs.length === 2 && radios.length === 2,
        detail: 'text=' + textInputs.length + ' pw=' + pwInputs.length + ' radio=' + radios.length },
    ];
`,
    { wait: 900 }
  )
)

// ---------------------------------------------------------------- 2. 登录页：密码不一致
report(
  '登录页 · 两次密码不一致',
  runProbe(
    'login-guest.html',
    `
    document.querySelector('.alt-btn').click();
    await sleep(250);
    var inputs = document.querySelectorAll('input');
    setVal(inputs[0], '2024337');
    setVal(inputs[1], '江正雨');
    setVal(inputs[2], 'abc123');
    setVal(inputs[3], 'abc999');
    await sleep(200);

    // 校验只在 submit 时触发（localError() 在 submit() 里调用），
    // 所以必须真的点一次提交才看得到提示。只填字段是看不到的。
    var form = document.querySelector('form.form') || document.querySelector('form');
    var btn = form.querySelector('button[type=submit]') || form.querySelector('button');
    var loginCallsBefore = (window.__LOG__ || []).filter(function (x) {
      return x.indexOf('/auth/login') >= 0;
    }).length;
    btn.click();
    await sleep(600);

    var txt = document.body.innerText;
    var loginCallsAfter = (window.__LOG__ || []).filter(function (x) {
      return x.indexOf('/auth/login') >= 0;
    }).length;

    return [
      { name: '提示两次输入的密码不一致', pass: /两次输入的密码不一致/.test(txt) },
      // 关键：本地校验失败就该**直接被拦住**，不能把请求打到后端
      { name: '未发出登录请求（前端已拦截）',
        pass: loginCallsAfter === loginCallsBefore,
        detail: 'before=' + loginCallsBefore + ' after=' + loginCallsAfter },
    ];
`,
    { wait: 900 }
  )
)

// ---------------------------------------------------------------- 3. 登录页：登录成功
report(
  '登录页 · 登录成功',
  runProbe(
    'login-guest.html',
    `
    var inputs = document.querySelectorAll('input');
    setVal(inputs[0], '2024337');
    setVal(inputs[1], 'goodpass');
    setVal(inputs[2], '1234');
    await sleep(200);
    var form = document.querySelector('form.form') || document.querySelector('form');
    var btn = form.querySelector('button[type=submit]') || form.querySelector('button');
    btn.click();
    await sleep(700);
    var tok = localStorage.getItem('zhidu_token');
    var user = localStorage.getItem('zhidu_user');
    var calls = (window.__LOG__ || []).filter(function (x) { return x.indexOf('/auth/login') >= 0; });
    var capCalls = (window.__LOG__ || []).filter(function (x) { return x.indexOf('/auth/captcha') >= 0; });
    return [
      { name: '发起了 /auth/captcha 取验证码', pass: capCalls.length >= 1, detail: capCalls.join(' | ') },
      { name: '发起了 /auth/login', pass: calls.length >= 1, detail: calls.join(' | ') },
      { name: '写入了 token', pass: !!tok, detail: String(tok) },
      { name: '写入了 user', pass: !!user && user.indexOf('江正雨') >= 0, detail: String(user).slice(0, 120) },
    ];
`,
    { wait: 900 }
  )
)

// ---------------------------------------------------------------- 4. 登录页：401
report(
  '登录页 · 401 显示后端错误文案',
  runProbe(
    'login-guest.html',
    `
    var inputs = document.querySelectorAll('input');
    setVal(inputs[0], 'wronguser');
    setVal(inputs[1], 'wrongpass');
    setVal(inputs[2], '1234');
    await sleep(200);
    var form = document.querySelector('form.form') || document.querySelector('form');
    var btn = form.querySelector('button[type=submit]') || form.querySelector('button');
    btn.click();
    await sleep(700);
    var txt = document.body.innerText;
    return [
      { name: '显示后端错误文案', pass: /用户名或密码错误/.test(txt), detail: txt.slice(0, 120) },
      { name: '未写入 token', pass: !localStorage.getItem('zhidu_token') },
    ];
`,
    { wait: 900 }
  )
)

// ---------------------------------------------------------------- 5. 问答页：帧处理全链路
report(
  '问答页 · 帧处理全链路',
  runProbe(
    'chat-streaming.html',
    `
    await sleep(2600);
    var bodyTxt = document.body.innerText;
    var cites = document.querySelectorAll('.cites li');
    var tools = document.querySelectorAll('.tools li');
    var toolOk = document.querySelectorAll('.tools li.done');
    var answer = document.querySelector('.answer-text');
    var textarea = document.querySelector('.composer textarea');
    var dot = document.querySelector('.dot, .ws-dot, [class*=dot]');

    return [
      { name: '引用渲染 3 条', pass: cites.length === 3, detail: String(cites.length) },
      { name: '引用先于正文（DOM 顺序）', pass: (function () {
          var c = document.querySelector('.cites');
          var a = document.querySelector('.answer-text');
          if (!c || !a) return false;
          return (c.compareDocumentPosition(a) & Node.DOCUMENT_POSITION_FOLLOWING) !== 0;
        })() },
      { name: '工具状态条渲染', pass: tools.length === 1, detail: String(tools.length) },
      { name: '工具标记为完成', pass: toolOk.length === 1, detail: String(toolOk.length) },
      { name: '工具摘要显示命中条数', pass: /命中 3 条/.test(bodyTxt) },
      { name: '正文已渲染且非空',
        pass: !!answer && answer.innerText.length > 40,
        detail: answer ? String(answer.innerText.length) : 'null' },
      { name: '正文含四个必要条件',
        pass: /互斥条件/.test(bodyTxt) && /请求和保持条件/.test(bodyTxt)
              && /不剥夺条件/.test(bodyTxt) && /环路等待条件/.test(bodyTxt) },
      { name: 'run.end 后输入框解锁', pass: textarea ? !textarea.disabled : false },
      { name: '没有页面级异常', pass: (window.__ASYNC_ERRORS__ || []).length === 0,
        detail: (window.__ASYNC_ERRORS__ || []).join(' | ').slice(0, 200) },
    ];
`,
    { wait: 900, budget: 8000 }
  )
)

// ---------------------------------------------------------------- 6. 问答页：后端缺失态
report(
  '问答页 · 后端入口缺失时的表现',
  runProbe(
    'chat-noendpoint.html',
    `
    await sleep(2200);
    var textarea = document.querySelector('.composer textarea');
    var txt = document.body.innerText;
    return [
      { name: '错误文案可读（含 NOT_FOUND/未就绪/404/失败）',
        pass: /未就绪|NOT_FOUND|404|失败|错误/.test(txt), detail: txt.slice(0, 140) },
      { name: '输入框保持可用（可重试）', pass: textarea ? !textarea.disabled : false },
      { name: '没有页面级异常', pass: (window.__ASYNC_ERRORS__ || []).length === 0,
        detail: (window.__ASYNC_ERRORS__ || []).join(' | ').slice(0, 200) },
    ];
`,
    { wait: 900, budget: 8000 }
  )
)

// ---------------------------------------------------------------- 7. 错题本：mastery 分组
report(
  '错题本 · mastery 分组与回写',
  runProbe(
    'mistake.html',
    `
    await sleep(800);
    var txt = document.body.innerText;
    var stats = document.querySelectorAll('.stats .num');
    var chips = document.querySelectorAll('.chip');

    // 数据里有 2 条 mastery<=1、2 条 >=2。如果后端没返回 mastery
    // （或前端没读），4 条会全被当成 0 堆进"待攻克"。
    var pendingNum = stats.length ? stats[0].innerText.trim() : '?';
    var improvingNum = stats.length > 1 ? stats[1].innerText.trim() : '?';

    return [
      { name: '统计卡片渲染', pass: stats.length === 3, detail: String(stats.length) },
      { name: '待攻克 = 2（mastery 0/1）', pass: pendingNum === '2', detail: pendingNum },
      { name: '已回升 = 2（mastery 2/3）', pass: improvingNum === '2', detail: improvingNum },
      { name: '已回升分组标题存在', pass: /已回升/.test(txt) },
      { name: '掌握度按钮渲染（4 条 × 4 档）', pass: chips.length === 16, detail: String(chips.length) },
      { name: '没有「缺少复习条目 ID」报错',
        // reviewItemId 由后端返回后这条提示不该再出现
        pass: !/缺少复习条目/.test(txt), detail: txt.slice(0, 100) },
      { name: '没有页面级异常', pass: (window.__ASYNC_ERRORS__ || []).length === 0,
        detail: (window.__ASYNC_ERRORS__ || []).join(' | ').slice(0, 200) },
    ];
`,
    { wait: 900 }
  )
)

console.log('')
if (failures) {
  console.log(`✗ 共 ${failures} 项未通过`)
  process.exit(1)
}
console.log('✓ 全部交互断言通过')
