/**
 * 极简 Markdown → HTML 渲染（不引入任何依赖）。
 *
 * 为什么自己写而不是装 marked：
 *   1. 线上 2Mbps 带宽，首屏 gzip 要 ≤400KB——多一个库就是多几十 KB
 *   2. 我们只需要模型实际会输出的几种语法：标题、加粗、表格、列表、行内代码
 *   3. 自己写能控制安全边界：**先转义 HTML，再做标记替换**，
 *      模型输出里的 `<script>` 不会被执行
 *
 * 不支持（也不打算支持）：图片、链接、引用块、嵌套列表、HTML 原样透传。
 * 模型偶尔会输出链接，按纯文本显示——比渲染成可点击的未知 URL 安全。
 */

/** HTML 转义。必须先做，否则下面的替换会造出 XSS。 */
function escapeHtml(s: string): string {
  return s
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

/** 行内标记：`code`、**bold**、*italic*。 */
function inline(text: string): string {
  let s = escapeHtml(text)
  // 行内代码先处理，避免里面的 * 被当成加粗
  s = s.replace(/`([^`]+)`/g, '<code>$1</code>')
  s = s.replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>')
  s = s.replace(/(^|[^*])\*([^*\n]+)\*/g, '$1<em>$2</em>')
  return s
}

/** 把表格行切成单元格（去掉首尾的 |）。 */
function cells(row: string): string[] {
  let r = row.trim()
  if (r.startsWith('|')) r = r.slice(1)
  if (r.endsWith('|')) r = r.slice(0, -1)
  return r.split('|').map((c) => c.trim())
}

/** 分隔行：|---|---|---| 或 |:--|--:| */
function isSeparator(line: string): boolean {
  const t = line.trim()
  if (!t.includes('|') && !t.includes('-')) return false
  return /^\|?(\s*:?-{2,}:?\s*\|)+\s*:?-{2,}:?\s*\|?$/.test(t)
}

/**
 * 渲染 Markdown。
 *
 * @param src 模型输出的 markdown 文本
 * @returns 安全的 HTML 字符串
 */
export function renderMarkdown(src: string): string {
  if (!src) return ''

  const lines = src.replace(/\r\n/g, '\n').split('\n')
  const out: string[] = []
  let i = 0

  while (i < lines.length) {
    const line = lines[i]

    // 空行
    if (!line.trim()) {
      i += 1
      continue
    }

    // 分隔线 --- / *** / ___
    if (/^\s*(-{3,}|\*{3,}|_{3,})\s*$/.test(line)) {
      out.push('<hr>')
      i += 1
      continue
    }

    // 标题 ## / ###
    const h = /^(#{1,4})\s+(.*)$/.exec(line)
    if (h) {
      const level = h[1].length
      out.push(`<h${level + 1}>${inline(h[2])}</h${level + 1}>`)
      i += 1
      continue
    }

    // 表格：当前行含 |，下一行是分隔行
    if (line.includes('|') && i + 1 < lines.length && isSeparator(lines[i + 1])) {
      const header = cells(line)
      i += 2 // 跳过表头与分隔行
      const body: string[][] = []
      while (i < lines.length && lines[i].includes('|') && lines[i].trim()) {
        body.push(cells(lines[i]))
        i += 1
      }
      let html = '<div class="md-table-wrap"><table><thead><tr>'
      for (const c of header) html += `<th>${inline(c)}</th>`
      html += '</tr></thead><tbody>'
      for (const row of body) {
        html += '<tr>'
        for (let k = 0; k < header.length; k++) {
          html += `<td>${inline(row[k] ?? '')}</td>`
        }
        html += '</tr>'
      }
      html += '</tbody></table></div>'
      out.push(html)
      continue
    }

    // 引用块：> 开头
    if (/^\s*>\s?/.test(line)) {
      const quoted: string[] = []
      while (i < lines.length && /^\s*>\s?/.test(lines[i])) {
        quoted.push(inline(lines[i].replace(/^\s*>\s?/, '')))
        i += 1
      }
      out.push(`<blockquote>${quoted.join('<br>')}</blockquote>`)
      continue
    }

    // 无序列表（- / * 开头）
    if (/^\s*[-*]\s+/.test(line)) {
      const items: string[] = []
      while (i < lines.length && /^\s*[-*]\s+/.test(lines[i])) {
        items.push(inline(lines[i].replace(/^\s*[-*]\s+/, '')))
        i += 1
      }
      out.push(`<ul>${items.map((x) => `<li>${x}</li>`).join('')}</ul>`)
      continue
    }

    // 有序列表（1. 2. 3.）
    if (/^\s*\d+\.\s+/.test(line)) {
      const items: string[] = []
      while (i < lines.length && /^\s*\d+\.\s+/.test(lines[i])) {
        items.push(inline(lines[i].replace(/^\s*\d+\.\s+/, '')))
        i += 1
      }
      out.push(`<ol>${items.map((x) => `<li>${x}</li>`).join('')}</ol>`)
      continue
    }

    // 普通段落：连续非空、非特殊行合并成一段
    const para: string[] = []
    while (
      i < lines.length &&
      lines[i].trim() &&
      !/^(#{1,4})\s+/.test(lines[i]) &&
      !/^\s*[-*]\s+/.test(lines[i]) &&
      !/^\s*\d+\.\s+/.test(lines[i]) &&
      !/^\s*>\s?/.test(lines[i]) &&
      !/^\s*(-{3,}|\*{3,}|_{3,})\s*$/.test(lines[i]) &&
      !(lines[i].includes('|') && i + 1 < lines.length && isSeparator(lines[i + 1]))
    ) {
      para.push(inline(lines[i]))
      i += 1
    }
    out.push(`<p>${para.join('<br>')}</p>`)
  }

  return out.join('\n')
}
