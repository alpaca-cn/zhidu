<script setup lang="ts">
/**
 * 资料库（2026-12-19 改版，参考「文件列表」界面）。
 *
 * 结构：
 *   左：我的课程（含「公共资料库」）+ 文件夹树
 *   右：搜索框 + 上传按钮 + 文件表格（文件名 / 大小 / 分段 / 状态 / 可见性 / 时间 / 操作）+ 分页
 *
 * 关键行为：
 *   - 任何登录用户（学生或老师）都能上传资料：没有课程时自动归到「个人资料」（仅自己可见），
 *     有课程时归到当前课程；
 *   - 公共资料库是所有用户默认加入的课程，预置了 docx/pdf 学习资料；
 *   - 「预览」打开三栏 PDF 阅读器看原文件（PDF 原件 / PPTX·DOCX 渲染版）；
 *     没有原文件的旧资料回退到解析文本预览。
 */
import { computed, markRaw, nextTick, onMounted, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import {
  createFolder,
  createCourse,
  deleteDocument,
  deleteFolder,
  getCourse,
  joinByInviteCode,
  listCourses,
  listDocuments,
  listFolders,
  listMembers,
  addMember,
  deleteCourse,
  exportDocument,
  parentPathOf,
  previewDocument,
  removeMember,
  revectorize,
  updateCourse,
  updateFolder,
  uploadDocument,
  filePreviewUrl,
  downloadOriginal,
  type CourseBrief,
  type CourseDetail,
  type CourseMember,
  type DocumentItem,
  type DocumentPreview,
  type FolderNode,
  type UploadProgress,
} from '@/api/course'
import { cachedUser, type SessionUser } from '@/api/auth'
import { errorText, getToken } from '@/api/http'
import AppShell from '@/components/AppShell.vue'

const me = ref<SessionUser | null>(cachedUser())
const isTeacher = computed(() => me.value?.role === 'TEACHER' || me.value?.role === 'ADMIN')

// ---------------- 课程 ----------------
const courses = ref<CourseBrief[]>([])
const courseId = ref<number | null>(null)
const courseDetail = ref<CourseDetail | null>(null)
const courseRole = computed(() => courses.value.find((c) => c.id === courseId.value)?.role || '')
const isPublicCourse = computed(() => courseDetail.value?.code === 'PUBLIC')
const canManage = computed(
  () => isTeacher.value && !isPublicCourse.value && (courseRole.value === 'TEACHER' || courseDetail.value?.inviteCode != null),
)

// ---------------- 文件夹与文档 ----------------
const folders = ref<FolderNode[]>([])
const currentFolderId = ref<number | null>(null)
const documents = ref<DocumentItem[]>([])
const loading = ref(false)
const errorMsg = ref('')
const notice = ref('')

/** 展平文件夹树（带 depth），供左侧列表用。 */
function flatten(nodes: FolderNode[], depth = 0): (FolderNode & { depth: number })[] {
  const out: (FolderNode & { depth: number })[] = []
  for (const n of nodes) {
    out.push({ ...n, depth })
    if (n.children?.length) out.push(...flatten(n.children, depth + 1))
  }
  return out
}
const flatFolders = computed(() => flatten(folders.value))

// 搜索 + 分页
const keyword = ref('')
const page = ref(1)
const pageSize = ref(10)
const filteredDocs = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return documents.value.filter((d) => {
    if (currentFolderId.value !== null && d.folderId !== currentFolderId.value) return false
    if (!kw) return true
    return d.name.toLowerCase().includes(kw) || d.ext.toLowerCase().includes(kw)
  })
})
const pagedDocs = computed(() => {
  const start = (page.value - 1) * pageSize.value
  return filteredDocs.value.slice(start, start + pageSize.value)
})
const totalPages = computed(() => Math.max(1, Math.ceil(filteredDocs.value.length / pageSize.value)))
watch([keyword, currentFolderId], () => {
  page.value = 1
})
watch(totalPages, (n) => {
  if (page.value > n) page.value = n
})

function fmtSize(n: number): string {
  if (!n) return '—'
  if (n < 1024) return n + ' B'
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' K'
  return (n / 1024 / 1024).toFixed(2) + ' M'
}
function fmtTime(t: string): string {
  return (t || '').replace('T', ' ').slice(0, 16)
}
function scopeLabel(s: string): string {
  return s === 'PUBLIC' ? '公开' : s === 'PERSONAL' ? '私有' : '课程'
}
function scopeClass(s: string): string {
  return s === 'PUBLIC' ? 'pub' : s === 'PERSONAL' ? 'priv' : 'course'
}
function md5Short(m?: string): string {
  return m ? m.slice(0, 8) + '…' : '—'
}

// ---------------- 加载 ----------------
async function loadCourses(): Promise<void> {
  courses.value = await listCourses()
  // 默认选：上次保存的课程 → 有资料的课程 → 公共资料库 → 第一个
  const saved = Number(localStorage.getItem('zhidu_course_id'))
  const byId = (id: number | null) => courses.value.find((c) => c.id === id)
  if (courseId.value && byId(courseId.value)) return
  if (byId(saved)) {
    courseId.value = saved
  } else {
    const pub = courses.value.find((c) => c.code === 'PUBLIC')
    courseId.value = (pub || courses.value[0])?.id ?? null
  }
}

async function loadCourseData(): Promise<void> {
  if (!courseId.value) {
    documents.value = []
    folders.value = []
    courseDetail.value = null
    return
  }
  loading.value = true
  errorMsg.value = ''
  try {
    const cid = courseId.value
    const [detail, docs, tree] = await Promise.all([
      getCourse(cid),
      listDocuments(cid),
      listFolders(cid).catch(() => []),
    ])
    courseDetail.value = detail
    documents.value = docs
    folders.value = tree
  } catch (e) {
    errorMsg.value = errorText(e)
  } finally {
    loading.value = false
  }
}

function switchCourse(id: number): void {
  if (courseId.value === id) return
  courseId.value = id
  currentFolderId.value = null
  localStorage.setItem('zhidu_course_id', String(id))
  lastUpload.value = null
  interruptedUpload.value = null
  void loadCourseData()
}

// 文档状态自动刷新：有向量化中的就每 2.5s 轮询一次
let pollTimer: number | null = null
function stopPoll(): void {
  if (pollTimer !== null) {
    window.clearTimeout(pollTimer)
    pollTimer = null
  }
}
function schedulePoll(): void {
  stopPoll()
  if (!documents.value.some((d) => d.vectorStatus === 'PENDING' || d.vectorStatus === 'PROCESSING')) return
  pollTimer = window.setTimeout(async () => {
    try {
      if (courseId.value) {
        const docs = await listDocuments(courseId.value)
        documents.value = docs
      }
    } finally {
      schedulePoll()
    }
  }, 2500)
}
watch(documents, () => schedulePoll(), { deep: true })

// ---------------- 上传 ----------------
const fileInput = ref<HTMLInputElement | null>(null)
const uploading = ref(false)
const uploadStep = ref('')
const uploadError = ref('')
const uploadProgress = ref(0)
const lastUpload = ref<{ name: string; pageCount: number; chunkCount: number; elapsedMs: number; resumedChunks: number } | null>(null)
/** 上传中断时保留文件对象与目标位置：点击“继续上传”可直接从服务端断点继续 */
const interruptedUpload = ref<{ file: File; name: string; courseId: number | null; folderId: number | null; percent: number } | null>(null)
const dragging = ref(false)
const ACCEPT = '.pptx,.pdf,.docx'

function pickFile(): void {
  uploadError.value = ''
  fileInput.value?.click()
}
function onFileChosen(ev: Event): void {
  const input = ev.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (file) void doUpload(file)
}
function onDrop(ev: DragEvent): void {
  dragging.value = false
  const file = ev.dataTransfer?.files?.[0]
  if (file) void doUpload(file)
}

function describeUpload(fileName: string, p: UploadProgress): string {
  if (p.phase === 'hashing') return `正在校验《${fileName}》… ${p.percent}%`
  if (p.phase === 'uploading') {
    const resumed = p.resumedChunks > 0 ? ` · 断点续传，跳过 ${p.resumedChunks} 片` : ''
    return `正在上传《${fileName}》：${p.uploadedChunks}/${p.totalChunks} 片${resumed} · ${p.percent}%`
  }
  return `分片上传完成，正在合并并解析《${fileName}》…`
}

async function doUpload(file: File, resumeCtx?: { courseId: number | null; folderId: number | null; resumed?: boolean }): Promise<void> {
  if (uploading.value) return
  uploadError.value = ''
  notice.value = ''
  lastUpload.value = null
  const targetCourseId = resumeCtx ? resumeCtx.courseId : courseId.value
  const targetFolderId = resumeCtx ? resumeCtx.folderId : currentFolderId.value
  const ext = file.name.split('.').pop()?.toLowerCase() || ''
  if (['ppt', 'doc'].includes(ext)) {
    uploadError.value = `.${ext} 是旧格式，请先转成 .${ext === 'ppt' ? 'pptx' : 'docx'} 再上传`
    return
  }
  if (!['pptx', 'pdf', 'docx'].includes(ext)) {
    uploadError.value = '只支持 .pptx / .pdf / .docx'
    return
  }
  uploading.value = true
  uploadProgress.value = 0
  interruptedUpload.value = null
  uploadStep.value = `正在校验《${file.name}》…`
  try {
    // 没有课程就传成个人资料（courseId=null），不再要求先加入课程
    const r = await uploadDocument(file, targetCourseId, targetFolderId, {
      onProgress: (p) => {
        uploadProgress.value = p.percent
        uploadStep.value = describeUpload(file.name, p)
      },
    })
    lastUpload.value = {
      name: r.fileName,
      pageCount: r.pageCount,
      chunkCount: r.chunkCount,
      elapsedMs: r.elapsedMs,
      resumedChunks: r.resumedChunks || 0,
    }
    uploadProgress.value = 100
    uploadStep.value = ''
    if (targetCourseId != null && targetCourseId === courseId.value) await loadCourseData()
  } catch (e) {
    uploadError.value = `${errorText(e)}。已上传的分片会保留，可点击“继续上传”或重新选择同一文件从断点续传。`
    interruptedUpload.value = {
      file,
      name: file.name,
      courseId: targetCourseId,
      folderId: targetFolderId,
      percent: Math.round(uploadProgress.value),
    }
  } finally {
    uploading.value = false
    uploadStep.value = ''
  }
}

function resumeUpload(): void {
  const ctx = interruptedUpload.value
  if (!ctx || uploading.value) return
  void doUpload(ctx.file, { courseId: ctx.courseId, folderId: ctx.folderId, resumed: true })
}

async function retryVector(doc: DocumentItem): Promise<void> {
  errorMsg.value = ''
  try {
    await revectorize(doc.id)
    notice.value = `已重新提交《${doc.name}》的向量化`
    await loadCourseData()
  } catch (e) {
    errorMsg.value = errorText(e)
  }
}

// ---------------- 删除文档 ----------------
const deletingDoc = ref<DocumentItem | null>(null)
const deleteBusy = ref(false)
function askDelete(d: DocumentItem): void {
  deletingDoc.value = d
}
function cancelDelete(): void {
  deletingDoc.value = null
}
async function confirmDelete(): Promise<void> {
  const d = deletingDoc.value
  if (!d || deleteBusy.value) return
  deleteBusy.value = true
  try {
    await deleteDocument(d.id)
    deletingDoc.value = null
    notice.value = `已删除《${d.name}》`
    await loadCourseData()
  } catch (e) {
    errorMsg.value = errorText(e)
  } finally {
    deleteBusy.value = false
  }
}

// ---------------- 导出 ----------------
const exportingId = ref<number | null>(null)
const exportError = ref('')
async function doExport(doc: DocumentItem, format: 'markdown' | 'txt' = 'markdown'): Promise<void> {
  if (exportingId.value !== null) return
  exportingId.value = doc.id
  exportError.value = ''
  try {
    await exportDocument(doc.id, format)
  } catch (e) {
    exportError.value = `导出《${doc.name}》失败：${errorText(e)}`
  } finally {
    exportingId.value = null
  }
}
async function doDownloadOriginal(doc: DocumentItem): Promise<void> {
  try {
    await downloadOriginal(doc.id)
  } catch (e) {
    errorMsg.value = `下载原文件失败：${errorText(e)}`
  }
}

// ---------------- 预览（三栏 PDF 阅读器） ----------------
const previewOpen = ref(false)
const previewDoc = ref<DocumentItem | null>(null)
/** 'pdf' = 原文件渲染；'text' = 解析文本回退 */
const previewMode = ref<'pdf' | 'text'>('pdf')
const previewLoading = ref(false)
const previewError = ref('')
const previewData = ref<DocumentPreview | null>(null)

// PDF 状态
const pdfPages = ref<HTMLCanvasElement | null>(null)
/**
 * pdf.js 的 PDFDocumentProxy 带私有字段（#pendingCleanup 等）。
 * 放进普通 ref 会被 Vue 包成响应式 Proxy，方法里的 this 变成代理，
 * 读私有字段直接抛 "Cannot read from private field"。
 * 用 shallowRef + markRaw 保持原始对象，不代理。
 */
const pdfDoc = shallowRef<any>(null)
const pdfPageCount = ref(0)
const pdfPageNo = ref(1)
const pdfZoom = ref(1.0)
const pdfFit = ref<'width' | 'window'>('width')
const pdfRendering = ref(false)
const pdfCanvas = ref<HTMLCanvasElement | null>(null)
let pdfLib: any = null
let pdfLoadingTask: any = null

async function ensurePdfLib(): Promise<any> {
  if (pdfLib) return pdfLib
  const pdfjs = await import('pdfjs-dist')
  // worker 从 public/ 下的固定路径取（由部署脚本从 node_modules 拷贝，不走 ?url 打包，
  // 因为 vite 6 对 .mjs?url 会输出 0 字节空模块）
  pdfjs.GlobalWorkerOptions.workerSrc = '/pdf.worker.min.mjs'
  pdfLib = pdfjs
  return pdfjs
}

async function renderPdfPage(): Promise<void> {
  const canvas = pdfCanvas.value
  const doc = pdfDoc.value
  if (!doc) return
  if (!canvas) {
    // 原来这里和 pdfRendering 一起被静默 return 掉，导致「画布还没挂上」
    // 这种情况完全看不出来（页面一片空白、也没报错）。分开判、给提示。
    previewError.value = '预览区域尚未就绪，请重新打开预览'
    return
  }
  if (pdfRendering.value) return
  pdfRendering.value = true
  try {
    const page = await doc.getPage(pdfPageNo.value)
    const container = canvas.parentElement
    const baseVp = page.getViewport({ scale: 1 })
    let scale = pdfZoom.value
    if (pdfFit.value === 'width' && container) {
      scale = (container.clientWidth - 48) / baseVp.width
    } else if (pdfFit.value === 'window' && container) {
      scale = Math.min((container.clientWidth - 48) / baseVp.width, (container.clientHeight - 48) / baseVp.height)
    }
    // 容器尺寸还没算出来（display:none / 刚挂载）时 clientWidth 为 0，
    // scale 会变成 0 或负数，canvas 宽高被设成 0，画出来就是空白。
    // 兜底回落到 1.0，至少能画出一页可读的内容。
    if (!Number.isFinite(scale) || scale <= 0) {
      scale = 1.0
    }
    scale = Math.max(0.2, Math.min(scale, 4))
    const vp = page.getViewport({ scale })
    const dpr = window.devicePixelRatio || 1
    canvas.width = Math.max(1, Math.floor(vp.width * dpr))
    canvas.height = Math.max(1, Math.floor(vp.height * dpr))
    canvas.style.width = vp.width + 'px'
    canvas.style.height = vp.height + 'px'
    // 传 canvas 时 pdfjs 内部会自己 getContext；这里不再单独取，避免两处不一致
    await page.render({
      canvas,
      viewport: vp,
      transform: dpr !== 1 ? [dpr, 0, 0, dpr, 0, 0] : undefined,
    }).promise
  } catch (e) {
    previewError.value = '渲染 PDF 失败：' + errorText(e)
  } finally {
    pdfRendering.value = false
  }
}

async function openPreview(doc: DocumentItem): Promise<void> {
  previewOpen.value = true
  previewDoc.value = doc
  previewMode.value = 'pdf'
  previewError.value = ''
  previewData.value = null
  previewLoading.value = true
  pdfPageNo.value = 1
  pdfPageCount.value = 0
  pdfZoom.value = 1.0
  pdfFit.value = 'width'
  try {
    // 1) 有原文件 → 取 PDF 流，用 pdf.js 渲染
    if (doc.hasFile) {
      const resp = await fetch(filePreviewUrl(doc.id), {
        headers: { Authorization: `Bearer ${getToken()}` },
      })
      if (!resp.ok) throw new Error(`HTTP ${resp.status}`)
      const buf = await resp.arrayBuffer()
      const pdfjs = await ensurePdfLib()
      pdfLoadingTask = pdfjs.getDocument({ data: new Uint8Array(buf) })
      const loaded = await pdfLoadingTask.promise
      pdfDoc.value = markRaw(loaded)
      pdfPageCount.value = loaded.numPages
      pdfPageNo.value = 1
      previewLoading.value = false
      // 等 Vue 把 <canvas> 真正挂进 DOM 再画。
      // 原来这里写的是 setTimeout(60)——运气好时能赶上，赶不上时
      // renderPdfPage 看到 pdfCanvas 还是 null 就直接 return，
      // 画布永远空白且不报错（大文件解析慢时必现）。nextTick 是确定性的。
      await nextTick()
      await renderPdfPage()
      return
    }
    // 2) 无原文件的旧资料 → 回退解析文本
    previewMode.value = 'text'
    previewData.value = await previewDocument(doc.id)
    previewLoading.value = false
  } catch (e) {
    // 原文件渲染失败也回退文本
    try {
      previewMode.value = 'text'
      previewData.value = await previewDocument(doc.id)
      previewError.value = ''
    } catch (e2) {
      previewError.value = errorText(e2)
    }
    previewLoading.value = false
  }
}

function closePreview(): void {
  previewOpen.value = false
  previewDoc.value = null
  previewData.value = null
  previewError.value = ''
  previewLoading.value = false
  if (pdfLoadingTask) {
    try {
      pdfLoadingTask.destroy()
    } catch {
      /* ignore */
    }
    pdfLoadingTask = null
  }
  pdfDoc.value = null
  pdfPageCount.value = 0
}

function gotoPage(n: number): void {
  if (!pdfDoc.value) return
  pdfPageNo.value = Math.max(1, Math.min(pdfPageCount.value, n))
  void renderPdfPage()
}
function zoomBy(delta: number): void {
  pdfFit.value = 'window'
  pdfZoom.value = Math.max(0.4, Math.min(3, +(pdfZoom.value + delta).toFixed(2)))
  void renderPdfPage()
}
function setFit(mode: 'width' | 'window'): void {
  pdfFit.value = mode
  pdfZoom.value = 1.0
  void renderPdfPage()
}
function onPreviewKey(ev: KeyboardEvent): void {
  if (!previewOpen.value) return
  if (ev.key === 'Escape') closePreview()
  else if (ev.key === 'ArrowRight' || ev.key === 'PageDown') gotoPage(pdfPageNo.value + 1)
  else if (ev.key === 'ArrowLeft' || ev.key === 'PageUp') gotoPage(pdfPageNo.value - 1)
}
function onResize(): void {
  if (previewOpen.value && previewMode.value === 'pdf' && pdfDoc.value) void renderPdfPage()
}

/** 切换「PDF 概览 / 原文」：原文 = 解析文本；PDF 概览 = 原文件渲染（无原文件时提示）。 */
async function switchPreviewTab(mode: 'pdf' | 'text'): Promise<void> {
  if (previewMode.value === mode || !previewDoc.value) return
  previewError.value = ''
  if (mode === 'text') {
    if (!previewData.value) {
      previewLoading.value = true
      try {
        previewData.value = await previewDocument(previewDoc.value.id)
      } catch (e) {
        previewError.value = errorText(e)
      } finally {
        previewLoading.value = false
      }
    }
    previewMode.value = 'text'
  } else {
    if (!previewDoc.value.hasFile) {
      previewError.value = '这份资料上传较早，没有保存原文件，无法查看原文件渲染。'
      return
    }
    previewMode.value = 'pdf'
    // 从「原文」切回「PDF」时 canvas 是重新创建的，同样要等 DOM 落地再画
    await nextTick()
    if (pdfDoc.value) await renderPdfPage()
  }
}

// ---------------- 文件夹 ----------------
const showFolderForm = ref(false)
const folderName = ref('')
const creatingFolder = ref(false)
const renamingId = ref<number | null>(null)
const renameValue = ref('')
const folderBusy = ref(false)

function openFolder(id: number | null): void {
  currentFolderId.value = id
}
async function submitFolder(): Promise<void> {
  if (!courseId.value || !folderName.value.trim()) return
  creatingFolder.value = true
  try {
    await createFolder({ courseId: courseId.value, parentId: currentFolderId.value, name: folderName.value.trim() })
    folderName.value = ''
    showFolderForm.value = false
    await loadCourseData()
  } catch (e) {
    errorMsg.value = errorText(e)
  } finally {
    creatingFolder.value = false
  }
}
function startRename(f: FolderNode): void {
  renamingId.value = f.id
  renameValue.value = f.name
}
async function submitRename(f: FolderNode): Promise<void> {
  if (!renameValue.value.trim() || folderBusy.value) return
  folderBusy.value = true
  try {
    await updateFolder(f.id, { name: renameValue.value.trim() })
    renamingId.value = null
    await loadCourseData()
  } catch (e) {
    errorMsg.value = errorText(e)
  } finally {
    folderBusy.value = false
  }
}
async function removeFolder(f: FolderNode): Promise<void> {
  const count = documents.value.filter((d) => d.folderId === f.id).length
  const msg = count
    ? `删除「${f.name}」？里面的 ${count} 份文档不会被删除，会移到根目录。`
    : `删除「${f.name}」？子文件夹会一起删掉。`
  if (!window.confirm(msg)) return
  try {
    const r = await deleteFolder(f.id)
    if (currentFolderId.value === f.id) currentFolderId.value = null
    notice.value = r.movedDocuments ? `已删除文件夹，${r.movedDocuments} 份文档移到根目录` : '已删除文件夹'
    await loadCourseData()
  } catch (e) {
    errorMsg.value = errorText(e)
  }
}

// ---------------- 建课 / 加课 / 成员 / 设置 ----------------
const showCourseForm = ref(false)
const courseForm = ref({ name: '', code: '', term: '2026-2027-1' })
const creatingCourse = ref(false)
async function submitCourse(): Promise<void> {
  if (!courseForm.value.name.trim() || !courseForm.value.code.trim()) {
    errorMsg.value = '课程名和课程代码不能为空'
    return
  }
  creatingCourse.value = true
  errorMsg.value = ''
  try {
    const r = await createCourse({ name: courseForm.value.name.trim(), code: courseForm.value.code.trim(), term: courseForm.value.term.trim() })
    showCourseForm.value = false
    courseForm.value = { name: '', code: '', term: '2026-2027-1' }
    await loadCourses()
    courseId.value = r.courseId
    localStorage.setItem('zhidu_course_id', String(r.courseId))
    await loadCourseData()
    notice.value = `课程已创建，邀请码 ${r.inviteCode}（学生凭这个加入）`
  } catch (e) {
    errorMsg.value = errorText(e)
  } finally {
    creatingCourse.value = false
  }
}

const showJoin = ref(false)
const joinCode = ref('')
const joining = ref(false)
const joinError = ref('')
async function submitJoin(): Promise<void> {
  const code = joinCode.value.trim().toUpperCase()
  if (!code) return
  joining.value = true
  joinError.value = ''
  try {
    const r = await joinByInviteCode(code)
    joinCode.value = ''
    showJoin.value = false
    await loadCourses()
    courseId.value = r.courseId
    localStorage.setItem('zhidu_course_id', String(r.courseId))
    await loadCourseData()
    notice.value = `已加入「${r.name}」`
  } catch (e) {
    joinError.value = errorText(e)
  } finally {
    joining.value = false
  }
}

const showMembers = ref(false)
const members = ref<CourseMember[]>([])
const loadingMembers = ref(false)
const memberError = ref('')
const newMemberName = ref('')
const newMemberRole = ref<'TEACHER' | 'STUDENT'>('STUDENT')
const addingMember = ref(false)
const removingMember = ref<number | null>(null)
async function openMembers(): Promise<void> {
  if (!courseId.value) return
  showMembers.value = true
  loadingMembers.value = true
  memberError.value = ''
  try {
    members.value = await listMembers(courseId.value)
  } catch (e) {
    memberError.value = errorText(e)
  } finally {
    loadingMembers.value = false
  }
}
async function submitAddMember(): Promise<void> {
  if (!courseId.value || !newMemberName.value.trim()) return
  addingMember.value = true
  try {
    await addMember(courseId.value, newMemberName.value.trim(), newMemberRole.value)
    newMemberName.value = ''
    members.value = await listMembers(courseId.value)
  } catch (e) {
    memberError.value = errorText(e)
  } finally {
    addingMember.value = false
  }
}
function canRemoveMember(m: CourseMember): boolean {
  return canManage.value && m.userId !== me.value?.id
}
async function askRemoveMember(m: CourseMember): Promise<void> {
  if (!courseId.value || removingMember.value !== null) return
  if (!window.confirm(`把「${m.name}」移出这门课？\n\nTA 将不再能看到课程资料。`)) return
  removingMember.value = m.userId
  try {
    await removeMember(courseId.value, m.userId)
    members.value = await listMembers(courseId.value)
    await loadCourseData()
  } catch (e) {
    memberError.value = errorText(e)
  } finally {
    removingMember.value = null
  }
}

const showCourseSettings = ref(false)
const settingsForm = ref({ name: '', term: '', description: '' })
const savingSettings = ref(false)
const settingsError = ref('')
function openCourseSettings(): void {
  if (!courseDetail.value) return
  settingsForm.value = {
    name: courseDetail.value.name,
    term: courseDetail.value.term || '',
    description: courseDetail.value.description || '',
  }
  showCourseSettings.value = true
}
async function submitCourseSettings(): Promise<void> {
  if (!courseId.value || !settingsForm.value.name.trim()) {
    settingsError.value = '课程名不能为空'
    return
  }
  savingSettings.value = true
  try {
    await updateCourse(courseId.value, {
      name: settingsForm.value.name.trim(),
      term: settingsForm.value.term.trim(),
      description: settingsForm.value.description,
    })
    showCourseSettings.value = false
    await loadCourses()
    await loadCourseData()
    notice.value = '课程信息已更新'
  } catch (e) {
    settingsError.value = errorText(e)
  } finally {
    savingSettings.value = false
  }
}
async function askDeleteCourse(): Promise<void> {
  if (!courseId.value) return
  const force = (courseDetail.value?.documentCount ?? 0) > 0
  if (!window.confirm(force ? `删除课程「${courseDetail.value?.name}」连同 ${courseDetail.value?.documentCount} 份资料？不可恢复。` : `删除课程「${courseDetail.value?.name}」？不可恢复。`)) return
  try {
    await deleteCourse(courseId.value, force)
    showCourseSettings.value = false
    courseId.value = null
    localStorage.removeItem('zhidu_course_id')
    await loadCourses()
    await loadCourseData()
    notice.value = '课程已删除'
  } catch (e) {
    settingsError.value = errorText(e)
  }
}

onMounted(async () => {
  window.addEventListener('keydown', onPreviewKey)
  window.addEventListener('resize', onResize)
  try {
    await loadCourses()
    if (courseId.value) await loadCourseData()
  } catch (e) {
    errorMsg.value = errorText(e)
  }
})
onBeforeUnmount(() => {
  stopPoll()
  window.removeEventListener('keydown', onPreviewKey)
  window.removeEventListener('resize', onResize)
})
</script>

<template>
  <AppShell active="kb">
    <main class="body">
      <div class="head">
        <div>
          <h1>知识库</h1>
        </div>
        <div class="head-actions">
          <button v-if="isTeacher" type="button" class="btn" @click="showCourseForm = !showCourseForm">
            {{ showCourseForm ? '取消建课' : '新建课程' }}
          </button>
          <button type="button" class="btn" @click="showJoin = !showJoin">{{ showJoin ? '取消' : '加入课程' }}</button>
          <button type="button" class="btn primary" :disabled="uploading" @click="pickFile">
            {{ uploading ? '上传中…' : '上传资料' }}
          </button>
        </div>
      </div>

      <input ref="fileInput" type="file" :accept="ACCEPT" class="sr-only" @change="onFileChosen" />

      <!-- 新建课程 -->
      <form v-if="showCourseForm" class="inline-form" @submit.prevent="submitCourse">
        <div class="inline-fields">
          <label><span>课程名</span><input v-model="courseForm.name" type="text" placeholder="例如 操作系统" /></label>
          <label><span>课程代码</span><input v-model="courseForm.code" type="text" placeholder="例如 OS2026" /></label>
          <label><span>学期</span><input v-model="courseForm.term" type="text" placeholder="2026-2027-1" /></label>
        </div>
        <button type="submit" class="btn primary" :disabled="creatingCourse">{{ creatingCourse ? '创建中…' : '创建并进入' }}</button>
      </form>

      <!-- 加入课程 -->
      <form v-if="showJoin" class="inline-form join-form" @submit.prevent="submitJoin">
        <div class="inline-fields">
          <label><span>课程邀请码</span><input v-model="joinCode" type="text" maxlength="12" placeholder="例如 OS2026" :disabled="joining" /></label>
        </div>
        <button type="submit" class="btn primary" :disabled="joining || !joinCode.trim()">{{ joining ? '加入中…' : '加入课程' }}</button>
        <p v-if="joinError" class="msg error">{{ joinError }}</p>
      </form>

      <p v-if="errorMsg" class="msg error" role="alert">{{ errorMsg }}</p>
      <p v-if="notice" class="msg ok">{{ notice }}</p>

      <div class="layout">
        <!-- 左：课程 + 文件夹 -->
        <aside class="side">
          <section class="side-block">
            <h2>我的课程</h2>
            <ul class="course-list">
              <li v-for="c in courses" :key="c.id">
                <button type="button" class="course-item" :class="{ active: c.id === courseId }" @click="switchCourse(c.id)">
                  <span class="course-icon" :class="{ pub: c.code === 'PUBLIC' }">{{ c.code === 'PUBLIC' ? '公' : c.name.slice(0, 1) }}</span>
                  <span class="course-text">
                    <strong>{{ c.name }}</strong>
                    <small>{{ c.role === 'TEACHER' ? '教师' : '学生' }} · {{ c.term || '—' }}</small>
                  </span>
                </button>
              </li>
            </ul>
            <p v-if="!courses.length" class="side-empty">还没有课程。点右上角「新建课程」（教师）或「加入课程」。</p>
          </section>

          <section v-if="courseId" class="side-block">
            <div class="side-head">
              <h2>文件夹</h2>
              <button v-if="canManage" type="button" class="mini-link" @click="showFolderForm = !showFolderForm">{{ showFolderForm ? '取消' : '+ 新建' }}</button>
            </div>
            <form v-if="showFolderForm" class="folder-form" @submit.prevent="submitFolder">
              <input v-model="folderName" type="text" placeholder="文件夹名" :disabled="creatingFolder" />
              <button type="submit" :disabled="creatingFolder || !folderName.trim()">存</button>
            </form>
            <button type="button" class="tree-root" :class="{ active: currentFolderId === null }" @click="openFolder(null)">
              <span>全部资料</span>
              <small>{{ documents.length }}</small>
            </button>
            <ul class="tree-list">
              <li v-for="f in flatFolders" :key="f.id">
                <form v-if="renamingId === f.id" class="folder-form" @submit.prevent="submitRename(f)">
                  <input v-model="renameValue" type="text" :disabled="folderBusy" />
                  <button type="submit" :disabled="folderBusy">存</button>
                  <button type="button" @click="renamingId = null">取消</button>
                </form>
                <div v-else class="tree-row">
                  <button type="button" class="tree-item" :class="{ active: currentFolderId === f.id }" :style="{ paddingLeft: `${10 + f.depth * 14}px` }" @click="openFolder(f.id)">
                    <span class="folder-ico" aria-hidden="true">📁</span>
                    <span class="folder-name">{{ f.name }}</span>
                    <small>{{ documents.filter((d) => d.folderId === f.id).length }}</small>
                  </button>
                  <span v-if="canManage" class="folder-ops">
                    <button type="button" title="重命名" @click.stop="startRename(f)">改</button>
                    <button type="button" title="删除" class="danger" @click.stop="removeFolder(f)">删</button>
                  </span>
                </div>
              </li>
            </ul>
          </section>
        </aside>

        <!-- 右：文件列表 -->
        <section class="main-pane">
          <!-- 当前课程信息条 -->
          <div v-if="courseDetail" class="course-bar">
            <div class="course-title">
              <strong>{{ courseDetail.name }}</strong>
              <span class="course-meta">{{ courseDetail.teacherName }} · {{ courseDetail.memberCount }} 人 · {{ courseDetail.documentCount }} 份资料</span>
              <span v-if="courseDetail.inviteCode" class="invite">邀请码 <code>{{ courseDetail.inviteCode }}</code></span>
            </div>
            <div class="course-ops">
              <button type="button" class="btn tiny" @click="openMembers">成员 {{ courseDetail.memberCount }}</button>
              <button v-if="canManage" type="button" class="btn tiny" @click="openCourseSettings">课程设置</button>
            </div>
          </div>

          <!-- 成员面板 -->
          <section v-if="showMembers" class="panel">
            <header class="panel-head">
              <h2>课程成员</h2>
              <button type="button" class="btn tiny" @click="showMembers = false">关闭</button>
            </header>
            <p v-if="loadingMembers" class="hint">加载中…</p>
            <p v-else-if="memberError" class="msg error">{{ memberError }}</p>
            <ul v-else class="member-list">
              <li v-for="m in members" :key="m.userId">
                <span>{{ m.name }}</span>
                <span class="role-chip">{{ m.role === 'TEACHER' ? '教师' : '学生' }}</span>
                <button v-if="canRemoveMember(m)" type="button" class="mini-link danger" :disabled="removingMember === m.userId" @click="askRemoveMember(m)">
                  {{ removingMember === m.userId ? '…' : '移除' }}
                </button>
              </li>
            </ul>
            <form v-if="canManage" class="member-add" @submit.prevent="submitAddMember">
              <input v-model="newMemberName" type="text" placeholder="用户名" :disabled="addingMember" />
              <select v-model="newMemberRole" :disabled="addingMember">
                <option value="STUDENT">学生</option>
                <option value="TEACHER">教师</option>
              </select>
              <button type="submit" class="btn tiny primary" :disabled="addingMember || !newMemberName.trim()">{{ addingMember ? '…' : '添加' }}</button>
            </form>
          </section>

          <!-- 课程设置 -->
          <section v-if="showCourseSettings" class="panel">
            <header class="panel-head">
              <h2>课程设置</h2>
              <button type="button" class="btn tiny" @click="showCourseSettings = false">关闭</button>
            </header>
            <p v-if="settingsError" class="msg error">{{ settingsError }}</p>
            <form class="settings-form" @submit.prevent="submitCourseSettings">
              <label><span>课程名</span><input v-model="settingsForm.name" type="text" :disabled="savingSettings" /></label>
              <label><span>学期</span><input v-model="settingsForm.term" type="text" :disabled="savingSettings" /></label>
              <label class="wide"><span>课程描述</span><textarea v-model="settingsForm.description" rows="2" :disabled="savingSettings" /></label>
              <button type="submit" class="btn primary" :disabled="savingSettings">{{ savingSettings ? '保存中…' : '保存修改' }}</button>
            </form>
            <div class="danger-zone">
              <span>删除课程不可恢复。</span>
              <button type="button" class="btn tiny danger" @click="askDeleteCourse">删除这门课</button>
            </div>
          </section>

          <!-- 工具栏：搜索 + 上传 -->
          <div class="toolbar">
            <div class="search-box">
              <svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" aria-hidden="true">
                <circle cx="11" cy="11" r="6.5" /><path d="m16 16 4.5 4.5" />
              </svg>
              <input v-model="keyword" type="search" placeholder="搜索文档名称或格式…" />
            </div>
            <div class="toolbar-right">
              <span class="count">共 {{ filteredDocs.length }} 条</span>
              <button type="button" class="btn tiny" @click="loadCourseData()">刷新</button>
            </div>
          </div>

          <!-- 上传提示区 -->
          <div class="dropzone" :class="{ dragging, busy: uploading }" @dragover.prevent="dragging = true" @dragleave.prevent="dragging = false" @drop.prevent="onDrop">
            <template v-if="uploading">
              <span class="spinner" aria-hidden="true" />
              <span>{{ uploadStep || '正在上传并解析…' }}</span>
              <div class="upload-progress" role="progressbar" aria-label="上传进度" aria-valuemin="0" aria-valuemax="100" :aria-valuenow="Math.round(uploadProgress)">
                <div class="upload-progress-fill" :style="{ width: Math.round(uploadProgress) + '%' }" />
              </div>
              <small class="upload-pct">{{ Math.round(uploadProgress) }}%</small>
            </template>
            <template v-else>
              <span>把课件拖到这里，或 <button type="button" class="link" @click="pickFile">选择文件</button> · 支持 .pptx / .pdf / .docx</span>
              <button v-if="interruptedUpload" type="button" class="btn primary resume-btn" @click="resumeUpload">
                继续上传《{{ interruptedUpload.name }}》 · 已传 {{ interruptedUpload.percent }}%
              </button>
            </template>
          </div>
          <p v-if="uploadError" class="msg error" role="alert">{{ uploadError }}</p>
          <p v-if="lastUpload" class="msg ok">
            已入库《{{ lastUpload.name }}》：{{ lastUpload.pageCount }} 页 → {{ lastUpload.chunkCount }} 个切片，解析耗时 {{ lastUpload.elapsedMs }}ms。<template v-if="lastUpload.resumedChunks">本次断点续传跳过了 {{ lastUpload.resumedChunks }} 个已上传分片。</template>向量化在后台进行，完成后状态会自动更新。
          </p>

          <!-- 文件表格 -->
          <div class="table-wrap">
            <table class="tbl">
              <thead>
                <tr>
                  <th class="col-name">文件名</th>
                  <th class="col-md5">MD5</th>
                  <th class="col-size">文件大小</th>
                  <th>实际 token / 分段</th>
                  <th>上传状态</th>
                  <th>解析状态</th>
                  <th class="col-scope">是否公开</th>
                  <th class="col-time">上传时间</th>
                  <th class="col-ops">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-if="loading"><td colspan="9" class="state">正在读取资料…</td></tr>
                <tr v-else-if="!pagedDocs.length">
                  <td colspan="9" class="state">
                    {{ keyword ? '没有匹配的文档' : '还没有资料。把课件拖到上面的区域，或点「上传资料」。' }}
                  </td>
                </tr>
                <tr v-for="d in pagedDocs" v-else :key="d.id">
                  <td class="col-name">
                    <span class="ext" :class="d.ext">{{ d.ext || '?' }}</span>
                    <span class="doc-name" :title="d.name">{{ d.name }}</span>
                  </td>
                  <td class="mono col-md5">{{ md5Short(d.fileMd5) }}</td>
                  <td class="col-size">{{ fmtSize(d.sizeBytes) }}</td>
                  <td>{{ d.chunkCount }} 段</td>
                  <td><span class="badge" :class="{ ok: d.status === 'COMPLETED', bad: d.status === 'FAILED', warn: d.status === 'PARSING' || d.status === 'UPLOADING' }">{{ d.status === 'COMPLETED' ? '已完成' : d.status === 'FAILED' ? '失败' : d.status === 'PARSING' ? '解析中' : '上传中' }}</span></td>
                  <td><span class="badge" :class="{ ok: d.vectorStatus === 'COMPLETED', warn: d.vectorStatus === 'PENDING' || d.vectorStatus === 'PROCESSING', bad: d.vectorStatus === 'FAILED' }">{{ d.vectorStatus === 'COMPLETED' ? '已就绪' : d.vectorStatus === 'PENDING' ? '排队中' : d.vectorStatus === 'PROCESSING' ? '向量化中' : '失败' }}</span></td>
                  <td class="col-scope"><span class="scope" :class="scopeClass(d.scope)">{{ scopeLabel(d.scope) }}</span></td>
                  <td class="col-time">{{ fmtTime(d.createdAt) }}</td>
                  <td class="col-ops">
                    <button v-if="d.status === 'COMPLETED'" type="button" class="op" title="查看原文件" @click="openPreview(d)">预览</button>
                    <button v-if="d.chunkCount > 0" type="button" class="op" :disabled="exportingId === d.id" title="导出解析文本" @click="doExport(d, 'markdown')">{{ exportingId === d.id ? '导出中' : '导出' }}</button>
                    <button v-if="d.hasFile" type="button" class="op" title="下载原文件" @click="doDownloadOriginal(d)">下载</button>
                    <button v-if="d.vectorStatus === 'FAILED'" type="button" class="op" @click="retryVector(d)">重试</button>
                    <button v-if="canManage || d.ownerId === me?.id" type="button" class="op danger" @click="askDelete(d)">移除</button>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>

          <!-- 分页 -->
          <div v-if="filteredDocs.length" class="pager">
            <span class="pager-info">共 {{ filteredDocs.length }} 条 · 第 {{ page }} / {{ totalPages }} 页</span>
            <div class="pager-btns">
              <button type="button" :disabled="page <= 1" @click="page--">‹ 上一页</button>
              <button v-for="n in totalPages" :key="n" type="button" class="pg" :class="{ active: n === page }" @click="page = n">{{ n }}</button>
              <button type="button" :disabled="page >= totalPages" @click="page++">下一页 ›</button>
              <select v-model.number="pageSize" class="pg-size">
                <option :value="10">10 条/页</option>
                <option :value="20">20 条/页</option>
                <option :value="50">50 条/页</option>
              </select>
            </div>
          </div>
        </section>
      </div>

      <!-- 删除确认 -->
      <Teleport to="body">
        <div v-if="deletingDoc" class="modal-mask" role="presentation" @click.self="cancelDelete">
          <section class="confirm-box" role="dialog" aria-labelledby="del-title">
            <h2 id="del-title">删除这份资料？</h2>
            <p class="confirm-name">{{ deletingDoc.name }}</p>
            <p class="confirm-warn">解析出的所有切片与向量会一起删除，问答将检索不到这份资料的内容。此操作<b>不可恢复</b>。</p>
            <div class="confirm-foot">
              <button type="button" class="btn tiny" :disabled="deleteBusy" @click="cancelDelete">取消</button>
              <button type="button" class="btn tiny danger" :disabled="deleteBusy" @click="confirmDelete">{{ deleteBusy ? '删除中…' : '确认删除' }}</button>
            </div>
          </section>
        </div>
      </Teleport>

      <!-- 预览：三栏 PDF 阅读器（参考 PDF 预览界面） -->
      <Teleport to="body">
        <div v-if="previewOpen" class="pdf-mask" role="presentation" @click.self="closePreview">
          <section class="pdf-dialog" role="dialog" aria-modal="true" aria-label="文件预览">
            <!-- 左：文件信息 -->
            <aside class="pdf-left">
              <div class="pdf-file-head">
                <span class="pdf-file-ico" :class="previewDoc?.ext">{{ (previewDoc?.ext || '?').toUpperCase() }}</span>
                <div class="pdf-file-meta">
                  <strong :title="previewDoc?.name">{{ previewDoc?.name }}</strong>
                  <small>{{ previewDoc?.ext?.toUpperCase() }} · {{ fmtSize(previewDoc?.sizeBytes || 0) }}</small>
                </div>
              </div>
              <div class="pdf-left-actions">
                <button type="button" class="pdf-btn primary" @click="previewDoc && doDownloadOriginal(previewDoc)">下载</button>
                <button type="button" class="pdf-btn" @click="closePreview">关闭</button>
              </div>
              <h3>概览</h3>
              <div class="pdf-tabs">
                <button type="button" :class="{ active: previewMode === 'pdf' }" @click="switchPreviewTab('pdf')">PDF 概览</button>
                <button type="button" :class="{ active: previewMode === 'text' }" @click="switchPreviewTab('text')">原文</button>
              </div>
              <ul class="page-list">
                <li v-for="n in (previewMode === 'pdf' ? pdfPageCount : (previewData?.pages.length || 0))" :key="n">
                  <button type="button" class="page-card" :class="{ active: previewMode === 'pdf' && n === pdfPageNo }" @click="previewMode === 'pdf' && gotoPage(n)">
                    <span class="page-card-no">P{{ n }}</span>
                    <span class="page-card-text">
                      <b>第 {{ n }} 页</b>
                      <small>{{ previewMode === 'pdf' ? '点击查看此页' : (previewData?.pages[n - 1]?.text || '').slice(0, 36) }}</small>
                    </span>
                  </button>
                </li>
              </ul>
            </aside>

            <!-- 右：PDF 渲染区 -->
            <main class="pdf-main">
              <p v-if="previewLoading" class="pdf-state"><span class="spinner" aria-hidden="true" /> 正在加载原文件…</p>
              <p v-else-if="previewError" class="pdf-state error">{{ previewError }}</p>
              <template v-else-if="previewMode === 'pdf'">
                <div class="pdf-toolbar">
                  <div class="pdf-tool-group">
                    <button type="button" class="pdf-tool" :disabled="pdfPageNo <= 1" @click="gotoPage(pdfPageNo - 1)" title="上一页">‹</button>
                    <span class="pdf-tool-text">第 {{ pdfPageNo }} 页 / {{ pdfPageCount }} 页</span>
                    <button type="button" class="pdf-tool" :disabled="pdfPageNo >= pdfPageCount" @click="gotoPage(pdfPageNo + 1)" title="下一页">›</button>
                  </div>
                  <div class="pdf-tool-group">
                    <button type="button" class="pdf-tool" @click="zoomBy(-0.15)" title="缩小">−</button>
                    <span class="pdf-tool-text">{{ Math.round((pdfFit === 'width' ? 100 : pdfZoom * 100)) }}%</span>
                    <button type="button" class="pdf-tool" @click="zoomBy(0.15)" title="放大">＋</button>
                  </div>
                  <div class="pdf-tool-group">
                    <button type="button" class="pdf-tool text" :class="{ active: pdfFit === 'window' }" @click="setFit('window')">适合窗口</button>
                    <button type="button" class="pdf-tool text" :class="{ active: pdfFit === 'width' }" @click="setFit('width')">适宽</button>
                  </div>
                </div>
                <div ref="pdfPages" class="pdf-stage" @wheel.ctrl.prevent="zoomBy($event.deltaY < 0 ? 0.15 : -0.15)">
                  <canvas ref="pdfCanvas" class="pdf-canvas" />
                </div>
              </template>
              <template v-else>
                <div class="pdf-toolbar">
                  <span class="pdf-tool-text">{{ previewData?.pageCount ?? 0 }} 页 · {{ previewData?.chunkCount ?? 0 }} 个原文切片（解析文本）</span>
                </div>
                <div class="text-stage">
                  <p v-if="!previewData?.pages.length" class="pdf-state">这份资料还没有可预览的解析文本。</p>
                  <article v-for="p in previewData?.pages || []" :key="p.pageNo" class="text-page">
                    <header><span>第 {{ p.pageNo }} 页</span><small v-if="p.truncated">本页较长，仅展示前段</small></header>
                    <pre>{{ p.text }}</pre>
                  </article>
                </div>
              </template>
              <footer class="pdf-foot">
                <div class="pdf-foot-act">
                  <button v-if="previewDoc && previewDoc.chunkCount > 0" type="button" class="btn tiny" :disabled="exportingId === previewDoc.id" @click="doExport(previewDoc, 'markdown')">{{ exportingId === previewDoc.id ? '导出中…' : '导出 Markdown' }}</button>
                  <button v-if="previewDoc && previewDoc.chunkCount > 0" type="button" class="btn tiny ghost" :disabled="exportingId === previewDoc.id" @click="doExport(previewDoc, 'txt')">导为 txt</button>
                  <button type="button" class="btn tiny" @click="closePreview">关闭</button>
                </div>
              </footer>
            </main>
          </section>
        </div>
      </Teleport>
    </main>
  </AppShell>
</template>

<style scoped>
.body {
  max-width: 1320px;
  margin: 0 auto;
  padding: 28px 28px 60px;
}
.head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 18px;
}
.head h1 {
  font-size: 27px;
  margin: 0 0 8px;
  letter-spacing: -0.02em;
  color: var(--text);
}
.sub {
  margin: 0;
  max-width: 64ch;
  font-size: 14.5px;
  line-height: 1.65;
  color: var(--text-2);
}
.head-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  justify-content: flex-end;
}
.btn {
  /* 按钮整体加高：14px 的字配 8px 内边距，上下只剩 8px，显得局促 */
  min-height: var(--ctl-h);
  padding: 0 var(--ctl-px);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 7px;
  border-radius: 12px;
  border: 1px solid var(--line-strong);
  background: #fff;
  color: var(--text-2);
  font-size: var(--fs-base);
  font-weight: 600;
  cursor: pointer;
  font-family: inherit;
  transition: background-color var(--dur-fast) var(--ease-out),
    border-color var(--dur-fast) var(--ease-out),
    color var(--dur-fast) var(--ease-out),
    box-shadow var(--dur-fast) var(--ease-out),
    transform var(--dur-press) var(--ease-out);
  white-space: nowrap;
  box-shadow: var(--shadow-1);
}
@media (hover: hover) and (pointer: fine) {
  .btn:hover:not(:disabled) {
    background: var(--surface-2);
    color: var(--text);
  }
}
.btn.primary {
  border: 0;
  background: linear-gradient(135deg, #5961f6, #646cff 60%, #8b8cff);
  color: #fff;
  box-shadow: 0 6px 16px rgba(100, 108, 255, 0.28);
}
.btn.tiny {
  /* 小按钮也不能小到手指点不准：36px 是可点击的下限 */
  min-height: var(--ctl-h-sm);
  padding: 0 14px;
  font-size: 13.5px;
  border-radius: 10px;
  box-shadow: none;
}
.btn.danger {
  color: #c0453a;
  border-color: rgba(192, 69, 58, 0.3);
  background: #fff;
}
.btn:disabled {
  opacity: 0.55;
  cursor: default;
}
.inline-form {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  gap: 10px;
  margin-bottom: 14px;
  padding: 14px 16px;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: 14px;
}
.inline-fields {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
  flex: 1;
}
.inline-fields label {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 14px;
  color: var(--text-2);
}
  .inline-fields input,
  .folder-form input,
  .member-add input,
  .settings-form input,
  .settings-form textarea {
  height: 34px;
  padding: 0 10px;
  border: 1px solid var(--line-strong);
  border-radius: 8px;
  font-size: 14px;
  color: var(--text);
  background: #fff;
  outline: none;
    font-family: inherit;
  }
  /* 成员面板的角色下拉沿用全局 select 样式（别被上面的 background 简写清掉箭头） */
  .member-add select {
    height: 38px;
  }
.settings-form textarea {
  height: auto;
  padding: 8px 10px;
  resize: vertical;
}
.inline-fields input:focus,
.folder-form input:focus {
  border-color: var(--accent-600);
}
.msg {
  margin: 0 0 12px;
  padding: 10px 13px;
  border-radius: 10px;
  font-size: 14px;
}
.msg.error {
  background: #fbeae7;
  color: #b0342a;
  border: 1px solid rgba(176, 52, 42, 0.16);
}
.msg.ok {
  background: #e4f4ea;
  color: #1a8f5c;
  border: 1px solid rgba(26, 143, 92, 0.16);
}
.layout {
  display: grid;
  grid-template-columns: 250px 1fr;
  gap: 18px;
  align-items: start;
}
.side {
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.side-block {
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: 16px;
  padding: 14px;
}
.side-block h2 {
  margin: 0 0 10px;
  font-size: 14px;
  font-weight: 700;
  color: var(--text-3);
  letter-spacing: 0.06em;
}
.side-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 10px;
}
.side-head h2 {
  margin: 0;
}
.mini-link {
  border: 0;
  background: none;
  color: var(--accent-700);
  font-size: 14px;
  font-weight: 600;
  cursor: pointer;
  font-family: inherit;
  padding: 0;
}
.mini-link.danger {
  color: #c0453a;
}
.course-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.course-item {
  display: flex;
  align-items: center;
  gap: 11px;
  width: 100%;
  padding: 11px 12px;
  border: 0;
  border-radius: 12px;
  background: transparent;
  cursor: pointer;
  text-align: left;
  font-family: inherit;
  transition: background 0.14s;
}
.course-item:hover {
  background: var(--surface-2);
}
.course-item.active {
  background: var(--accent-50);
  box-shadow: inset 0 0 0 1px rgba(100, 108, 255, 0.25);
}
.course-icon {
  width: 32px;
  height: 32px;
  flex: 0 0 32px;
  display: grid;
  place-items: center;
  border-radius: 9px;
  background: linear-gradient(140deg, #e4e6ff, #c9ccff);
  color: var(--accent-700);
  font-size: 13px;
  font-weight: 700;
}
.course-icon.pub {
  background: linear-gradient(140deg, #ffe7c2, #ffd08a);
  color: #9a5b00;
}
.course-text {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}
.course-text strong {
  font-size: 14.5px;
  color: var(--text);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.course-text small {
  font-size: 12.5px;
  color: var(--text-3);
}
.side-empty {
  margin: 0;
  font-size: 14px;
  line-height: 1.6;
  color: var(--text-3);
}
.folder-form {
  display: flex;
  gap: 6px;
  margin-bottom: 8px;
}
.folder-form input {
  flex: 1;
  min-width: 0;
  height: 30px;
  font-size: 14px;
}
.folder-form button {
  height: 30px;
  padding: 0 8px;
  border-radius: 7px;
  border: 1px solid var(--line-strong);
  background: #fff;
  font-size: 14px;
  cursor: pointer;
  font-family: inherit;
}
.tree-root {
  display: flex;
  align-items: center;
  justify-content: space-between;
  width: 100%;
  padding: 7px 9px;
  border: 0;
  border-radius: 9px;
  background: transparent;
  font-size: 14px;
  color: var(--text-2);
  cursor: pointer;
  font-family: inherit;
}
.tree-root.active {
  background: var(--accent-50);
  color: var(--accent-700);
  font-weight: 600;
}
.tree-root small {
  font-size: 12.5px;
  color: var(--text-3);
}
.tree-list {
  list-style: none;
  margin: 2px 0 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.tree-row {
  display: flex;
  align-items: center;
}
.tree-item {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 9px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  font-size: 14.5px;
  color: var(--text-2);
  cursor: pointer;
  font-family: inherit;
  text-align: left;
}
.tree-item:hover {
  background: var(--surface-2);
}
.tree-item.active {
  background: var(--accent-50);
  color: var(--accent-700);
  font-weight: 600;
}
.folder-ico {
  font-size: 14px;
}
.folder-name {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.tree-item small {
  font-size: 12.5px;
  color: var(--text-3);
}
.folder-ops {
  display: flex;
  gap: 2px;
  padding-right: 4px;
}
.folder-ops button {
  border: 0;
  background: none;
  font-size: 12.5px;
  color: var(--text-3);
  cursor: pointer;
  padding: 2px 3px;
  font-family: inherit;
}
.folder-ops button.danger {
  color: #c0453a;
}
.main-pane {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.course-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 12px 16px;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: 14px;
}
.course-title {
  display: flex;
  align-items: baseline;
  gap: 10px;
  flex-wrap: wrap;
  min-width: 0;
}
.course-title strong {
  font-size: 16px;
  color: var(--text);
}
.course-meta {
  font-size: 14px;
  color: var(--text-3);
}
.invite {
  font-size: 14px;
  color: var(--text-2);
}
.invite code {
  font-family: var(--font-mono);
  padding: 2px 7px;
  border-radius: 6px;
  background: var(--accent-50);
  color: var(--accent-700);
  font-weight: 700;
}
.course-ops {
  display: flex;
  gap: 6px;
}
.panel {
  padding: 14px 16px;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: 14px;
}
.panel-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 10px;
}
.panel-head h2 {
  margin: 0;
  font-size: 15px;
  color: var(--text);
}
.member-list {
  list-style: none;
  margin: 0 0 10px;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.member-list li {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 14px;
  color: var(--text);
}
.role-chip {
  font-size: 12.5px;
  padding: 1px 7px;
  border-radius: 999px;
  background: var(--surface-2);
  color: var(--text-3);
}
.member-add {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}
.settings-form {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  align-items: flex-end;
}
.settings-form label {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 14px;
  color: var(--text-2);
}
.settings-form label.wide {
  flex: 1 1 100%;
}
.danger-zone {
  margin-top: 12px;
  padding-top: 10px;
  border-top: 1px dashed var(--line);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  font-size: 14px;
  color: var(--text-3);
}
.hint {
  font-size: 14.5px;
  color: var(--text-3);
  margin: 0 0 8px;
}
.toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.search-box {
  position: relative;
  flex: 1 1 260px;
  max-width: 420px;
}
.search-box svg {
  position: absolute;
  left: 11px;
  top: 50%;
  transform: translateY(-50%);
  color: var(--text-3);
}
.search-box input {
  width: 100%;
  height: 38px;
  padding: 0 12px 0 34px;
  border: 1px solid var(--line-strong);
  border-radius: 10px;
  font-size: 14px;
  color: var(--text);
  background: #fff;
  outline: none;
}
.search-box input:focus {
  border-color: var(--accent-600);
  box-shadow: 0 0 0 3px rgba(100, 108, 255, 0.12);
}
.toolbar-right {
  display: flex;
  align-items: center;
  gap: 8px;
}
.count {
  font-size: 14.5px;
  color: var(--text-3);
}
.dropzone {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 4px;
  padding: 16px;
  border: 1.5px dashed var(--line-strong);
  border-radius: 14px;
  background: rgba(255, 255, 255, 0.6);
  font-size: 14px;
  color: var(--text-2);
  text-align: center;
  transition: border-color 0.15s, background 0.15s;
}
.dropzone.dragging {
  border-color: var(--accent-600);
  background: var(--accent-50);
}
.dropzone small {
  font-size: 14px;
  color: var(--text-3);
}
.link {
  border: 0;
  background: none;
  color: var(--accent-700);
  font-weight: 600;
  cursor: pointer;
  font-family: inherit;
  font-size: inherit;
  padding: 0;
}
.spinner {
  width: 14px;
  height: 14px;
  border: 2px solid var(--accent-200);
  border-top-color: var(--accent-600);
  border-radius: 50%;
  animation: spin 0.7s linear infinite;
  display: inline-block;
}
.upload-progress {
  width: min(380px, 76%);
  height: 6px;
  margin-top: 4px;
  border-radius: 999px;
  background: rgba(100, 108, 255, 0.14);
  overflow: hidden;
}
.upload-progress-fill {
  height: 100%;
  border-radius: 999px;
  background: var(--accent-600, #646cff);
  transition: width 0.2s ease;
}
.upload-pct {
  font-size: 12.5px;
  color: var(--text-3);
  font-variant-numeric: tabular-nums;
}
.resume-btn {
  margin-top: 6px;
}
@keyframes spin {
  to { transform: rotate(360deg); }
}
.table-wrap {
  overflow-x: auto;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: 14px;
}

/*
 * 操作列：不 sticky。
 *
 * 试过把「操作」列固定在右侧，结果它盖住了相邻的「是否公开」「上传时间」——
 * 横向滚动时被盖住的列永远看不到，比"要滚一下才能点到按钮"糟糕得多。
 * 现在容器可以横向滚动，所有列都能滚到，操作列在最后。
 *
 * 只保留按压反馈所需的布局约束。
 */
.tbl .col-ops {
  white-space: nowrap;
}

/* 让每个单元格不换行，列宽由内容决定；装不下就横向滚动 */
.tbl th,
.tbl td {
  white-space: nowrap;
}

/* 文件名是唯一允许省略的列：它最长，也不该把整张表撑爆 */
.tbl .col-name {
  white-space: normal;
}

/*
 * 窄屏收起「次要三列」（MD5 / 文件大小 / 是否公开）。
 *
 * 这不算砍功能：MD5 是排障用的指纹，文件大小和是否公开在文件卡片与
 * 权限提示里都能看到，操作按钮和状态才是这张表的主干。
 * 1440px 下九列全显示；窗口不够时先让这三列让位，
 * 而不是让「操作」列顶到屏幕外面去。
 */
@media (max-width: 1600px) {
  .tbl .col-size {
    display: none;
  }
}

@media (max-width: 1450px) {
  .tbl .col-md5 {
    display: none;
  }
}

@media (max-width: 1500px) {
  .tbl .col-scope {
    display: none;
  }
}

.tbl {
  width: 100%;
  border-collapse: collapse;
  /*
   * 列宽由内容决定；窄屏靠下面的 min-width 触发横向滚动，
   * 配合 sticky 的「操作」列，按钮永远够得着。
   *
   * 踩过的坑：一度把 min-width 去掉想让九列在容器内硬挤，
   * 结果宽屏正常、窄屏时每列都被压成两三个字，行高翻倍，更难读。
   * 滚动比压扁好。
   */
  /*
   * 不设 min-width。
   *
   * 实测（1440px 屏，侧栏 268px）：.table-wrap 可用宽度只有 846px，
   * 而九列的自然宽度约 1000px。之前写死 min-width: 1000px，
   * 结果表格永远比容器宽 154px，「操作」列被推出视野——
   * 这正是"按钮在但点不到"的成因。
   *
   * 现在让表格自己收缩：列宽由内容决定，装不下时由
   * 下面的响应式规则先隐藏次要列，主干列始终完整可见。
   */
  font-size: 14.5px;
}
.tbl th {
  text-align: left;
  /* 表头与行一起加高：10px 的高度让 9 列挤成一条"数据墙" */
  padding: 15px 14px;
  font-size: 14px;
  font-weight: 600;
  color: var(--text-3);
  border-bottom: 1px solid var(--line);
  white-space: nowrap;
  background: var(--surface-2);
}
.tbl td {
  padding: 18px 14px;
  color: var(--text-2);
  border-bottom: 1px solid var(--line);
  vertical-align: middle;
  transition: background-color var(--dur-fast) var(--ease-out);
}
.tbl tbody tr:last-child td {
  border-bottom: 0;
}
@media (hover: hover) and (pointer: fine) {
  .tbl tbody tr:hover td {
    background: rgba(100, 108, 255, 0.03);
  }
}
.tbl .state {
  text-align: center;
  color: var(--text-3);
  padding: 34px 0;
  font-size: 14px;
}
.col-name {
  /* 文件名最长，但它是唯一可以省略显示的一列：
     给个上限，剩下的宽度留给状态和操作按钮。完整名字走 title 提示。 */
  min-width: 200px;
  max-width: 300px;
}
.doc-name {
  font-size: 14px;
  color: var(--text);
  font-weight: 500;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  display: inline-block;
  vertical-align: middle;
  max-width: 300px;
}
.ext {
  display: inline-grid;
  place-items: center;
  width: 34px;
  height: 26px;
  border-radius: 6px;
  font-size: 9px;
  font-weight: 700;
  color: #fff;
  background: #8b88a8;
  margin-right: 7px;
  vertical-align: middle;
  letter-spacing: 0.02em;
}
.ext.pptx { background: #e8734a; }
.ext.pdf { background: #e0565b; }
.ext.docx { background: #4f7df3; }
.mono {
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--text-3);
}
.badge {
  display: inline-block;
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 11.5px;
  font-weight: 600;
  white-space: nowrap;
}
.badge.ok { background: #e4f4ea; color: #1a8f5c; }
.badge.warn { background: #fdf1dd; color: #b97a12; }
.badge.bad { background: #fbeae7; color: #b0342a; }
.scope {
  display: inline-block;
  padding: 2px 8px;
  border-radius: 6px;
  font-size: 14px;
  font-weight: 600;
}
.scope.pub { background: #e4f4ea; color: #1a8f5c; }
.scope.priv { background: #f0f0f4; color: var(--text-3); }
.scope.course { background: var(--accent-50); color: var(--accent-700); }
.col-ops {
  white-space: nowrap;
}
.op {
  border: 0;
  background: none;
  color: var(--accent-700);
  font-size: 14.5px;
  font-weight: 600;
  cursor: pointer;
  padding: 3px 6px;
  border-radius: 6px;
  font-family: inherit;
}
.op:hover {
  background: var(--accent-50);
}
.op.danger {
  color: #c0453a;
}
.op.danger:hover {
  background: #fbeae7;
}
.pager {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  font-size: 14.5px;
  color: var(--text-3);
}
.pager-btns {
  display: flex;
  align-items: center;
  gap: 4px;
}
.pager-btns button {
  height: 30px;
  padding: 0 9px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: #fff;
  color: var(--text-2);
  font-size: 14px;
  cursor: pointer;
  font-family: inherit;
}
.pager-btns button:disabled {
  opacity: 0.45;
  cursor: default;
}
.pager-btns button.pg {
  min-width: 30px;
  padding: 0 6px;
}
.pager-btns button.pg.active {
  background: var(--accent-600);
  border-color: var(--accent-600);
  color: #fff;
  font-weight: 700;
}
  .pg-size {
    height: 32px;
    min-height: 32px;
    border: 1px solid var(--line);
    border-radius: 8px;
    background-color: #fff;
    font-size: var(--fs-sm);
    color: var(--text-2);
    padding: 0 30px 0 10px;
    background-position: right 9px center;
    background-size: 12px;
    font-family: inherit;
  }
/* ---------------- 弹窗 ---------------- */
.modal-mask {
  position: fixed;
  inset: 0;
  z-index: 300;
  display: grid;
  place-items: center;
  background: rgba(31, 28, 51, 0.32);
  backdrop-filter: blur(4px);
}
.confirm-box {
  width: min(420px, 92vw);
  padding: 22px 24px 18px;
  border-radius: 18px;
  background: #fff;
  box-shadow: 0 24px 60px rgba(31, 28, 51, 0.22);
}
.confirm-box h2 {
  margin: 0 0 8px;
  font-size: 17px;
  color: var(--text);
}
.confirm-name {
  margin: 0 0 8px;
  font-size: 14px;
  font-weight: 600;
  color: var(--text);
  word-break: break-all;
}
.confirm-warn {
  margin: 0 0 18px;
  font-size: 14.5px;
  line-height: 1.7;
  color: var(--text-2);
}
.confirm-foot {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}
/* ---------------- PDF 三栏预览 ---------------- */
.pdf-mask {
  position: fixed;
  inset: 0;
  z-index: 320;
  display: grid;
  place-items: center;
  background: rgba(24, 22, 44, 0.45);
  backdrop-filter: blur(4px);
  padding: 20px;
}
.pdf-dialog {
  width: min(1360px, 96vw);
  height: min(88vh, 900px);
  display: grid;
  grid-template-columns: 300px 1fr;
  background: #fff;
  border-radius: 18px;
  overflow: hidden;
  box-shadow: 0 30px 80px rgba(20, 18, 40, 0.35);
}
.pdf-left {
  display: flex;
  flex-direction: column;
  border-right: 1px solid var(--line);
  background: var(--surface-2);
  padding: 16px 14px;
  overflow-y: auto;
}
.pdf-file-head {
  display: flex;
  gap: 10px;
  align-items: center;
  margin-bottom: 12px;
}
.pdf-file-ico {
  width: 40px;
  height: 40px;
  flex: 0 0 40px;
  display: grid;
  place-items: center;
  border-radius: 10px;
  background: #e0565b;
  color: #fff;
  font-size: 9px;
  font-weight: 700;
  letter-spacing: 0.03em;
}
.pdf-file-ico.pptx { background: #e8734a; }
.pdf-file-ico.docx { background: #4f7df3; }
.pdf-file-meta {
  display: flex;
  flex-direction: column;
  min-width: 0;
}
.pdf-file-meta strong {
  font-size: 14px;
  color: var(--text);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.pdf-file-meta small {
  font-size: 12.5px;
  color: var(--text-3);
}
.pdf-left-actions {
  display: flex;
  gap: 8px;
  margin-bottom: 16px;
}
.pdf-btn {
  flex: 1;
  height: 34px;
  border: 1px solid var(--line-strong);
  border-radius: 9px;
  background: #fff;
  color: var(--text-2);
  font-size: 14.5px;
  font-weight: 600;
  cursor: pointer;
  font-family: inherit;
}
.pdf-btn.primary {
  background: var(--accent-600);
  border-color: var(--accent-600);
  color: #fff;
}
.pdf-left h3 {
  margin: 0 0 6px;
  font-size: 14px;
  font-weight: 700;
  color: var(--text);
}
.pdf-tabs {
  display: flex;
  gap: 14px;
  padding: 0 2px 8px;
  border-bottom: 1px solid var(--line);
  font-size: 14px;
  color: var(--text-3);
  margin-bottom: 10px;
}
.pdf-tabs button {
  border: 0;
  background: none;
  padding: 0 0 8px;
  margin-bottom: -9px;
  font-family: inherit;
  font-size: 14px;
  color: var(--text-3);
  cursor: pointer;
}
.pdf-tabs button.active {
  color: var(--accent-700);
  font-weight: 700;
  box-shadow: 0 2px 0 var(--accent-600);
}
.page-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.page-card {
  display: flex;
  gap: 9px;
  align-items: flex-start;
  width: 100%;
  padding: 8px 9px;
  border: 1px solid transparent;
  border-radius: 10px;
  background: transparent;
  text-align: left;
  cursor: pointer;
  font-family: inherit;
  transition: background-color var(--dur-fast) var(--ease-out),
    border-color var(--dur-fast) var(--ease-out),
    transform var(--dur-press) var(--ease-out);
}
@media (hover: hover) and (pointer: fine) {
  .page-card:hover {
    background: #fff;
  }
}
.page-card.active {
  background: #fff;
  border-color: var(--accent-400);
  box-shadow: 0 2px 8px rgba(100, 108, 255, 0.12);
}
.page-card-no {
  flex: 0 0 30px;
  height: 30px;
  display: grid;
  place-items: center;
  border-radius: 8px;
  background: var(--accent-50);
  color: var(--accent-700);
  font-size: 12.5px;
  font-weight: 700;
  font-family: var(--font-mono);
}
.page-card.active .page-card-no {
  background: var(--accent-600);
  color: #fff;
}
.page-card-text {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}
.page-card-text b {
  font-size: 14.5px;
  color: var(--text);
  font-weight: 600;
}
.page-card-text small {
  font-size: 12.5px;
  color: var(--text-3);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 190px;
}
.pdf-main {
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
  background: #f4f3fb;
}
.pdf-toolbar {
  display: flex;
  align-items: center;
  gap: 16px;
  flex-wrap: wrap;
  padding: 10px 16px;
  background: #fff;
  border-bottom: 1px solid var(--line);
}
.pdf-tool-group {
  display: flex;
  align-items: center;
  gap: 4px;
}
.pdf-tool {
  min-width: 28px;
  height: 28px;
  padding: 0 8px;
  border: 1px solid var(--line);
  border-radius: 7px;
  background: #fff;
  color: var(--text-2);
  font-size: 14px;
  cursor: pointer;
  font-family: inherit;
}
.pdf-tool:hover:not(:disabled) {
  background: var(--surface-2);
}
.pdf-tool:disabled {
  opacity: 0.4;
  cursor: default;
}
.pdf-tool.text {
  font-size: 14px;
}
.pdf-tool.text.active {
  background: var(--accent-50);
  border-color: var(--accent-400);
  color: var(--accent-700);
  font-weight: 600;
}
.pdf-tool-text {
  font-size: 14.5px;
  color: var(--text-2);
  padding: 0 4px;
  font-variant-numeric: tabular-nums;
}
.pdf-stage {
  flex: 1;
  min-height: 0;
  overflow: auto;
  display: flex;
  justify-content: center;
  padding: 20px;
}
.pdf-canvas {
  display: block;
  background: #fff;
  box-shadow: 0 8px 30px rgba(31, 28, 51, 0.16);
  border-radius: 4px;
  flex: 0 0 auto;
}
.pdf-state {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 40px 24px;
  font-size: 14px;
  color: var(--text-2);
}
.pdf-state.error {
  color: #b0342a;
}
.text-stage {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: 20px 24px;
}
.text-page {
  max-width: 760px;
  margin: 0 auto 16px;
  padding: 20px 24px;
  background: #fff;
  border-radius: 10px;
  box-shadow: 0 4px 16px rgba(31, 28, 51, 0.08);
}
.text-page header {
  display: flex;
  justify-content: space-between;
  font-size: 14px;
  color: var(--text-3);
  margin-bottom: 10px;
}
.text-page pre {
  margin: 0;
  white-space: pre-wrap;
  word-break: break-word;
  font-family: inherit;
  font-size: 14.5px;
  line-height: 1.8;
  color: var(--text);
}
.pdf-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 10px 16px;
  background: #fff;
  border-top: 1px solid var(--line);
}
.pdf-foot-act {
  display: flex;
  gap: 8px;
}
.sr-only {
  position: absolute;
  width: 1px;
  height: 1px;
  padding: 0;
  margin: -1px;
  overflow: hidden;
  clip: rect(0, 0, 0, 0);
  white-space: nowrap;
  border: 0;
}
@media (max-width: 980px) {
  .body {
    padding: 20px 16px 48px;
  }
  .layout {
    grid-template-columns: 1fr;
  }
  .pdf-dialog {
    grid-template-columns: 1fr;
    height: 92vh;
  }
  .pdf-left {
    display: none;
  }
}
</style>
