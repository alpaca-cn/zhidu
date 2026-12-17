/**
 * 生成"注册 Tab"的截图页面（点击后 600ms 截图）。
 *
 * 单列成文件而不是塞进一行 node -e：那段代码里有 `<\/script>`，
 * 在 PowerShell 的 -e 字符串里会被多层转义搞乱，排查成本远高于建个文件。
 */
import fs from 'node:fs'

const src = fs.readFileSync('.preview/login-guest.html', 'utf8')
const inject =
  '<script>setTimeout(function(){' +
  "document.querySelectorAll('.tabs button')[1].click();" +
  '},500);</' +
  'script>'
fs.writeFileSync('.preview/login-register.html', src.replace('</body>', inject + '</body>'), 'utf8')
console.log('✓ .preview/login-register.html')
