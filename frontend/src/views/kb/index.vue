<script setup lang="ts">
/**
 * 资料库：课程 → 文件夹 → 文档，以及上传。归属：M1 保底实现。
 *
 * 页面要回答三个问题，按这个顺序排：
 *   1. 我在哪门课？（课程切换）
 *   2. 这门课的资料怎么组织？（文件夹树 + 根目录文档）
 *   3. 每份资料什么状态？（解析 / 切片 / 向量化，失败能重试）
 *
 * 关于上传的两个取舍：
 *   - **不画假进度条**。上传是同步请求，服务端解析 150 页约 2 秒，
 *     浏览器拿不到字节进度（fetch 不支持 upload progress，要用 XHR）。
 *     与其画个假动画，不如老实显示「正在解析…」并在完成后给出真实耗时。
 *   - **向量化是异步的**。解析完立即返回，向量化在后台跑。
 *     所以文档列表会轮询：只要有 PENDING/PROCESSING 的，每 2 秒拉一次。
 *     向量化完成后停轮询——不需要用户主动刷新。
 */
import { computed, onMounted, onBeforeUnmount, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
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
  selfIdOf,
  updateCourse,
  updateFolder,
  uploadDocument,
  type CourseBrief,
  type CourseDetail,
  type CourseMember,
  type DocumentItem,
  type DocumentPreview,
  type FolderNode,
} from '@/api/course'
import { cachedUser, type SessionUser } from '@/api/auth'
import { errorText } from '@/api/http'
import AppShell from '@/components/AppShell.vue'

const router = useRouter()

// ---------------- 会话 ----------------
const me = ref<SessionUser | null>(cachedUser())

const isTeacher = computed(() => me.value?.role === 'TEACHER' || me.value?.role === 'ADMIN')

// ---------------- 课程 ----------------
const courses = ref<CourseBrief[]>([])
const courseId = ref<number | null>(null)
const courseDetail = ref<CourseDetail | null>(null)

const courseRole = computed(() => {
  const c = courses.value.find((x) => x.id === courseId.value)
  return c?.role || ''
})

const canManage = computed(
  () => isTeacher.value && (courseRole.value === 'TEACHER' || courseDetail.value?.inviteCode != null),
)

// ---------------- 文件夹与文档 ----------------
const folders = ref<FolderNode[]>([])
/** 当前选中的文件夹；null = 根目录 */
const currentFolderId = ref<number | null>(null)
const documents = ref<DocumentItem[]>([])
/** folderId -> 该文件夹下的文档（含子文件夹的也一起算，方便展示根目录计数） */
const documentsByFolder = ref<Record<number, DocumentItem[]>>({})

const loading = ref(false)
const errorMsg = ref('')
const notice = ref('')

// ---------------- 上传 ----------------
const fileInput = ref<HTMLInputElement | null>(null)
const uploading = ref(false)
const uploadStep = ref('')
const uploadError = ref('')
const lastUpload = ref<{ name: string; pageCount: number; chunkCount: number; elapsedMs: number } | null>(null)
const dragging = ref(false)

// ---------------- 文件预览 ----------------
const previewOpen = ref(false)
const previewDoc = ref<DocumentItem | null>(null)
const previewData = ref<DocumentPreview | null>(null)
const previewLoading = ref(false)
const previewError = ref('')
/** 请求序号：快速连点两份资料时，只认最后一次的结果 */
let previewSeq = 0

async function openPreview(doc: DocumentItem): Promise<void> {
  previewOpen.value = true
  previewDoc.value = doc
  previewData.value = null
  previewError.value = ''
  previewLoading.value = true
  const seq = ++previewSeq
  try {
    const data = await previewDocument(doc.id)
    if (seq !== previewSeq) return
    previewData.value = data
  } catch (e) {
    if (seq !== previewSeq) return
    previewError.value = errorText(e)
  } finally {
    if (seq === previewSeq) previewLoading.value = false
  }
}

function closePreview(): void {
  previewSeq += 1
  previewOpen.value = false
  previewDoc.value = null
  previewData.value = null
  previewError.value = ''
  previewLoading.value = false
}

function onPreviewKey(ev: KeyboardEvent): void {
  if (ev.key === 'Escape' && previewOpen.value) closePreview()
}

// ---------------- 导出原文 ----------------
/** 正在导出的文档 id：按行禁用按钮，避免连点触发多次下载 */
const exportingId = ref<number | null>(null)
const exportError = ref('')

/**
 * 导出解析后的原文（Markdown / txt）。
 *
 * 下载走 fetch + Blob 而不是 <a href>：接口要带 Authorization header，
 * 而 <a> 带不了自定义 header，直接指过去只会拿到 401。
 */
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

// ---------------- 新建文件夹 ----------------
const showFolderForm = ref(false)
const folderName = ref('')
const creatingFolder = ref(false)

// ---------------- 编辑文件夹（改名 / 移动 / 删除） ----------------
/** 正在重命名的文件夹 id；null = 没有在编辑 */
const renamingId = ref<number | null>(null)
const renameValue = ref('')
/** 正在选"移动到哪个文件夹"的 id */
const movingId = ref<number | null>(null)
const moveTargetId = ref<number | null>(null)
const folderBusy = ref(false)

// ---------------- 成员管理 ----------------
const showMembers = ref(false)
const members = ref<CourseMember[]>([])
const loadingMembers = ref(false)
const memberError = ref('')
const newMemberName = ref('')
const newMemberRole = ref<'TEACHER' | 'STUDENT'>('STUDENT')
const addingMember = ref(false)

/** 正在移除的成员 id（同一时刻只允许一个，避免连点）。 */
const removingMember = ref<number | null>(null)

/**
 * 这个成员能不能被当前用户移除。
 *
 * 三条规则和后台一致，这里只用来决定按不按钮：
 *   - 教师可以移除学生
 *   - 教师不能移除其他教师（平级无管辖权），管理员可以
 *   - 教师不能移除自己（会让自己教的课失去唯一教师）
 */
function canRemoveMember(m: CourseMember): boolean {
  if (!canManage.value) return false
  if (m.role === 'TEACHER' && me.value?.role !== 'ADMIN') return false
  if (me.value && m.userId === me.value.id) return false
  return true
}

async function askRemoveMember(m: CourseMember): Promise<void> {
  const yes = window.confirm(`把「${m.name}」移出这门课？\n\nTA 将不再能看到课程资料。`)
  if (!yes) return

  const cid = courseId.value
  if (!cid) return

  removingMember.value = m.userId
  memberError.value = ''
  try {
    await removeMember(cid, m.userId)
    members.value = members.value.filter((x) => x.userId !== m.userId)
    notice.value = `已移除「${m.name}」`
    // 只刷新课程详情（成员数变了），不重载文件夹树和文档列表——
    // 后者会闪一下并丢掉当前选中的文件夹
    courseDetail.value = await getCourse(cid).catch(() => courseDetail.value)
  } catch (e) {
    memberError.value = errorText(e)
  } finally {
    removingMember.value = null
  }
}

// ---------------- 课程设置（改名 / 删课） ----------------
/**
 * 课程设置面板。
 *
 * 为什么单独做（2026-12-19 补）：原先课程建好后名字就再也改不了，
 * 建课时打错一个字只能重新建课、重新上传资料——
 * 而资料解析要跑 OCR，可能要好几分钟。
 */
const showCourseSettings = ref(false)
const settingsForm = ref({ name: '', term: '', description: '' })
const savingSettings = ref(false)
const settingsError = ref('')
const deletingCourse = ref(false)
/** 删课时是否连资料一起删。默认 false——有意让用户多想一步。 */
const forceDelete = ref(false)

function openCourseSettings(): void {
  const d = courseDetail.value
  if (!d) return
  settingsForm.value = {
    name: d.name || '',
    term: d.term || '',
    description: d.description || '',
  }
  settingsError.value = ''
  forceDelete.value = false
  showCourseSettings.value = true
}

function closeCourseSettings(): void {
  showCourseSettings.value = false
  settingsError.value = ''
}

async function submitCourseSettings(): Promise<void> {
  const cid = courseId.value
  if (!cid) return
  const name = settingsForm.value.name.trim()
  if (!name) {
    settingsError.value = '课程名不能为空'
    return
  }

  savingSettings.value = true
  settingsError.value = ''
  try {
    await updateCourse(cid, {
      name,
      term: settingsForm.value.term,
      description: settingsForm.value.description,
    })
    courseDetail.value = await getCourse(cid).catch(() => courseDetail.value)
    // 课程名变了，左上角下拉也要跟着更新
    const hit = courses.value.find((c) => c.id === cid)
    if (hit) hit.name = name
    notice.value = '课程信息已更新'
    showCourseSettings.value = false
  } catch (e) {
    settingsError.value = errorText(e)
  } finally {
    savingSettings.value = false
  }
}

async function askDeleteCourse(): Promise<void> {
  const cid = courseId.value
  if (!cid) return
  const name = courseDetail.value?.name || '这门课'

  const extra = forceDelete.value
    ? `\n\n资料会一起删除，且不可恢复。`
    : ''
  if (!window.confirm(`删除「${name}」？${extra}\n\n所有成员将不再能访问这门课。`)) return

  deletingCourse.value = true
  settingsError.value = ''
  try {
    await deleteCourse(cid, forceDelete.value)
    showCourseSettings.value = false
    courses.value = courses.value.filter((c) => c.id !== cid)
    // 切到剩下的第一门课（没有就清空，页面会回到空态）
    courseId.value = courses.value.length ? courses.value[0].id : null
    if (courseId.value) {
      localStorage.setItem('zhidu_course_id', String(courseId.value))
    } else {
      localStorage.removeItem('zhidu_course_id')
    }
    notice.value = `已删除「${name}」`
    if (courseId.value) {
      await loadCourseData()
    } else {
      // 没有剩下的课了，清干净回到空态（否则会残留上一门课的树和文档）
      folders.value = []
      documents.value = []
      documentsByFolder.value = {}
      courseDetail.value = null
      currentFolderId.value = null
      showMembers.value = false
      stopPoll()
    }
  } catch (e) {
    // 后端在课程里还有资料时返回 409，错误信息里带份数，直接显示
    settingsError.value = errorText(e)
  } finally {
    deletingCourse.value = false
  }
}

// ---------------- 新建课程 ----------------
const showCourseForm = ref(false)
const courseForm = ref({ name: '', code: '', term: '2026-2027-1' })
const creatingCourse = ref(false)

// ---------------- 用邀请码加入课程 ----------------
/**
 * 加入课程面板。
 *
 * 为什么要这个入口（2026-12-19 补）：后端
 * `POST /courses/{id}/members` 早就支持传 inviteCode 自助加入，
 * `api/course.ts` 里也有 `joinCourse`，但**没有任何页面调用它**。
 * 于是学生空态写着「请老师把课程邀请码发给你」，却根本无处输入——
 * 演示时只能靠种子数据提前把人塞进课程。
 */
const showJoin = ref(false)
const joinCode = ref('')
const joining = ref(false)
const joinError = ref('')

// ---------------- 删除资料 ----------------
/**
 * 删除确认。
 *
 * 不弹浏览器原生 confirm 的理由：这里要说清"切片和向量也一起删，
 * 相关内容将无法被问答检索到"，原生 confirm 的文案没法排版。
 * 而且删除是不可逆的，值得一个能看清后果的确认框。
 */
const deletingDoc = ref<DocumentItem | null>(null)
const deleteBusy = ref(false)

let pollTimer: number | null = null

// ================================================================
// 加载
// ================================================================

async function loadCourses(): Promise<void> {
  courses.value = await listCourses()
  if (!courseId.value && courses.value.length) {
    courseId.value = numberOrNull(localStorage.getItem('zhidu_course_id')) ?? courses.value[0].id
  }
}

async function loadCourseData(): Promise<void> {
  if (!courseId.value) return
  loading.value = true
  try {
    // 文件夹树接口只对教师开放（FolderService.assertCourseTeacher）。
    // 学生调会 403，所以这里按角色决定要不要请求——不要用 try/catch 吞掉，
    // 否则教师侧的真 403 会被悄悄忽略。
    const foldersPromise = canManage.value ? listFolders(courseId.value) : Promise.resolve([])
    const [tree, docs, detail] = await Promise.all([
      foldersPromise,
      listDocuments(courseId.value),
      getCourse(courseId.value).catch(() => null),
    ])
    folders.value = tree
    documents.value = docs
    courseDetail.value = detail

    const byFolder: Record<number, DocumentItem[]> = {}
    for (const d of docs) {
      const fid = d.folderId || 0
      ;(byFolder[fid] ||= []).push(d)
    }
    documentsByFolder.value = byFolder

    // 当前选中的文件夹如果被删了，退回根目录
    if (currentFolderId.value && !findFolder(folders.value, currentFolderId.value)) {
      currentFolderId.value = null
    }
    schedulePoll()
  } catch (e) {
    errorMsg.value = errorText(e)
  } finally {
    loading.value = false
  }
}

/** 是否还有在向量化的文档。有则 2 秒后再拉一次。 */
function hasPendingVectors(): boolean {
  return documents.value.some(
    (d) => d.vectorStatus === 'PENDING' || d.vectorStatus === 'PROCESSING',
  )
}

function schedulePoll(): void {
  stopPoll()
  if (!hasPendingVectors()) return
  pollTimer = window.setTimeout(async () => {
    try {
      if (courseId.value) {
        documents.value = await listDocuments(courseId.value)
        const byFolder: Record<number, DocumentItem[]> = {}
        for (const d of documents.value) {
          const fid = d.folderId || 0
          ;(byFolder[fid] ||= []).push(d)
        }
        documentsByFolder.value = byFolder
        schedulePoll()
      }
    } catch {
      // 轮询失败不打扰用户；下一次手动刷新会恢复
    }
  }, 2000)
}

function stopPoll(): void {
  if (pollTimer !== null) {
    window.clearTimeout(pollTimer)
    pollTimer = null
  }
}

// ================================================================
// 文件夹
// ================================================================

/** 递归找文件夹（树是嵌套的，id 可能在任何层）。 */
function findFolder(nodes: FolderNode[], id: number): FolderNode | null {
  for (const n of nodes) {
    if (n.id === id) return n
    if (n.children?.length) {
      const hit = findFolder(n.children, id)
      if (hit) return hit
    }
  }
  return null
}

/**
 * 当前文件夹的路径面包屑：从根到当前。
 *
 * 用物化路径切，不用 parentId —— 后端 toView() 不返回 parentId
 * （只有 id/name/path/depth/children）。早先这里按 parentId 往上爬，
 * 因为拿到的一直是 undefined，面包屑永远只剩当前一层。
 */
const breadcrumb = computed<FolderNode[]>(() => {
  if (!currentFolderId.value) return []
  const chain: FolderNode[] = []
  let cur = findFolder(folders.value, currentFolderId.value)
  while (cur) {
    chain.unshift(cur)
    const pp = parentPathOf(cur.path)
    if (pp === '/') break
    const pid = selfIdOf(pp)
    cur = pid != null ? findFolder(folders.value, pid) : null
  }
  return chain
})

const currentDocs = computed<DocumentItem[]>(
  () => documentsByFolder.value[currentFolderId.value || 0] || [],
)

/** 根目录下看全部文档，方便一眼确认「这门课到底传了什么」。 */
const rootAllCount = computed(() => documents.value.length)

function openFolder(id: number | null): void {
  currentFolderId.value = id
  notice.value = ''
  uploadError.value = ''
}

async function submitFolder(): Promise<void> {
  if (!courseId.value) return
  const name = folderName.value.trim()
  if (!name) {
    errorMsg.value = '文件夹名不能为空'
    return
  }
  creatingFolder.value = true
  errorMsg.value = ''
  try {
    const r = await createFolder({
      courseId: courseId.value,
      parentId: currentFolderId.value,
      name,
    })
    folderName.value = ''
    showFolderForm.value = false
    await loadCourseData()
    openFolder(r.folderId)
  } catch (e) {
    errorMsg.value = errorText(e)
  } finally {
    creatingFolder.value = false
  }
}

/**
 * 树拍平成列表，供侧栏渲染用。
 *
 * 后端返回的是嵌套结构（children），但侧栏要的是"带缩进的平铺列表"——
 * 用 depth 控制缩进比递归组件简单，也不会因为层级深出现嵌套列表的样式问题。
 *
 * 之前的实现直接 v-for 顶层 folders，子文件夹永远不显示
 * （注释里说"用 depth 表达缩进"，但数据源还是顶层的，depth 全是 0）。
 */
const flatFolders = computed<FolderNode[]>(() => {
  const out: FolderNode[] = []
  const walk = (nodes: FolderNode[]): void => {
    for (const n of nodes) {
      out.push(n)
      if (n.children?.length) walk(n.children)
    }
  }
  walk(folders.value)
  return out
})

// ================================================================
// 文件夹编辑（改名 / 移动 / 删除）
// ================================================================

function startRename(f: FolderNode): void {
  renamingId.value = f.id
  renameValue.value = f.name
  movingId.value = null
  notice.value = ''
  errorMsg.value = ''
}

function cancelRename(): void {
  renamingId.value = null
  renameValue.value = ''
}

async function submitRename(f: FolderNode): Promise<void> {
  const name = renameValue.value.trim()
  if (!name) {
    errorMsg.value = '文件夹名不能为空'
    return
  }
  if (name === f.name) {
    cancelRename()
    return
  }
  folderBusy.value = true
  errorMsg.value = ''
  try {
    await updateFolder(f.id, { name })
    cancelRename()
    await loadCourseData()
    notice.value = '已重命名'
  } catch (e) {
    errorMsg.value = errorText(e)
  } finally {
    folderBusy.value = false
  }
}

/** 当前文件夹的父级 id（从物化路径推，不依赖后端返回 parentId）。 */
function parentIdOf(f: FolderNode): number | null {
  const pp = parentPathOf(f.path)
  if (pp === '/') return null
  return selfIdOf(pp)
}

function startMove(f: FolderNode): void {
  movingId.value = f.id
  moveTargetId.value = parentIdOf(f)
  renamingId.value = null
  notice.value = ''
  errorMsg.value = ''
}

function cancelMove(): void {
  movingId.value = null
  moveTargetId.value = null
}

/**
 * 可以移动到的目标列表。
 *
 * 排除自己和自己的子树 —— 把自己移到自己的子孙下面，物化路径会成环，
 * 树就再也遍历不出来了。后端有校验，但前端不该让用户点到这一步。
 */
const moveTargets = computed<FolderNode[]>(() => {
  if (movingId.value == null) return []
  const self = findFolder(folders.value, movingId.value)
  if (!self) return flatFolders.value
  return flatFolders.value.filter((f) => {
    if (f.id === self.id) return false
    // 排除自己的子孙：路径以 self.path 开头即是
    return !f.path.startsWith(self.path)
  })
})

async function submitMove(f: FolderNode): Promise<void> {
  if (moveTargetId.value === parentIdOf(f)) {
    cancelMove()
    return
  }
  folderBusy.value = true
  errorMsg.value = ''
  try {
    // 注意：这里必须能传 null（表示移到根级），
    // 所以用 parentId: null 而不是省略字段
    await updateFolder(f.id, { parentId: moveTargetId.value })
    cancelMove()
    await loadCourseData()
    notice.value = '已移动'
  } catch (e) {
    errorMsg.value = errorText(e)
  } finally {
    folderBusy.value = false
  }
}

async function removeFolder(f: FolderNode): Promise<void> {
  const count = (documentsByFolder.value[f.id] || []).length
  const msg = count
    ? `删除「${f.name}」？\n里面的 ${count} 份文档不会被删除，会移到根目录。`
    : `删除「${f.name}」？子文件夹会一起删掉。`
  if (!confirm(msg)) return

  folderBusy.value = true
  errorMsg.value = ''
  try {
    const r = await deleteFolder(f.id)
    if (currentFolderId.value === f.id) {
      currentFolderId.value = null
    }
    await loadCourseData()
    notice.value = r.movedDocuments
      ? `已删除文件夹，${r.movedDocuments} 份文档移到根目录`
      : '已删除文件夹'
  } catch (e) {
    errorMsg.value = errorText(e)
  } finally {
    folderBusy.value = false
  }
}

// ================================================================
// 成员管理
// ================================================================

async function openMembers(): Promise<void> {
  showMembers.value = true
  memberError.value = ''
  if (!courseId.value) return
  loadingMembers.value = true
  try {
    members.value = await listMembers(courseId.value)
  } catch (e) {
    memberError.value = errorText(e)
  } finally {
    loadingMembers.value = false
  }
}

async function submitAddMember(): Promise<void> {
  const username = newMemberName.value.trim()
  if (!courseId.value || !username) {
    memberError.value = '请输入用户名'
    return
  }
  addingMember.value = true
  memberError.value = ''
  try {
    await addMember(courseId.value, username, newMemberRole.value)
    newMemberName.value = ''
    members.value = await listMembers(courseId.value)
    notice.value = '已添加成员'
  } catch (e) {
    memberError.value = errorText(e)
  } finally {
    addingMember.value = false
  }
}

// ================================================================
// 上传
// ================================================================

const ACCEPT = '.pptx,.pdf,.docx'

function pickFile(): void {
  uploadError.value = ''
  fileInput.value?.click()
}

function onFileChosen(ev: Event): void {
  const input = ev.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = '' // 允许重复选同一个文件
  if (file) void doUpload(file)
}

function onDrop(ev: DragEvent): void {
  dragging.value = false
  const file = ev.dataTransfer?.files?.[0]
  if (file) void doUpload(file)
}

async function doUpload(file: File): Promise<void> {
  if (!courseId.value || uploading.value) return
  uploadError.value = ''
  notice.value = ''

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
  uploadStep.value = `正在解析《${file.name}》…`
  try {
    const r = await uploadDocument(file, courseId.value, currentFolderId.value)
    lastUpload.value = {
      name: r.fileName,
      pageCount: r.pageCount,
      chunkCount: r.chunkCount,
      elapsedMs: r.elapsedMs,
    }
    uploadStep.value = ''
    await loadCourseData()
  } catch (e) {
    uploadError.value = errorText(e)
  } finally {
    uploading.value = false
    uploadStep.value = ''
  }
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

async function submitCourse(): Promise<void> {
  if (!courseForm.value.name.trim() || !courseForm.value.code.trim()) {
    errorMsg.value = '课程名和课程代码不能为空'
    return
  }
  creatingCourse.value = true
  errorMsg.value = ''
  try {
    const r = await createCourse({
      name: courseForm.value.name.trim(),
      code: courseForm.value.code.trim(),
      term: courseForm.value.term.trim(),
    })
    showCourseForm.value = false
    courseForm.value = { name: '', code: '', term: '2026-2027-1' }
    await loadCourses()
    courseId.value = r.courseId
    await loadCourseData()
    notice.value = `课程已创建，邀请码 ${r.inviteCode}（学生凭这个加入）`
  } catch (e) {
    errorMsg.value = errorText(e)
  } finally {
    creatingCourse.value = false
  }
}

// ================================================================
// 加入课程（学生自助）
// ================================================================

/**
 * 凭邀请码加入。
 *
 * 成功后**重新拉课程列表并切到新课程**：学生加入的目的就是看资料，
 * 停留在空态等他自己去下拉框里找是不合理的。
 */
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

// ================================================================
// 删除资料
// ================================================================

function askDelete(doc: DocumentItem): void {
  notice.value = ''
  errorMsg.value = ''
  deletingDoc.value = doc
}

function cancelDelete(): void {
  deletingDoc.value = null
  deleteBusy.value = false
}

/**
 * 确认删除。
 *
 * 删完**重拉列表**而不是本地 filter：后端会级联删 chunks，
 * 而且当前文件夹下的计数、根目录总数都要跟着变，
 * 本地删一条容易和真实状态对不上。
 */
async function confirmDelete(): Promise<void> {
  const doc = deletingDoc.value
  if (!doc) return

  deleteBusy.value = true
  try {
    await deleteDocument(doc.id)
    deletingDoc.value = null
    await loadCourseData()
    notice.value = `已删除《${doc.name}》`
  } catch (e) {
    errorMsg.value = errorText(e)
  } finally {
    deleteBusy.value = false
  }
}

// ================================================================
// 展示辅助
// ================================================================

function fmtSize(bytes: number): string {
  if (!bytes) return '—'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(0)} KB`
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`
}

function fmtTime(iso: string): string {
  if (!iso) return ''
  const d = new Date(iso.replace(' ', 'T'))
  if (Number.isNaN(d.getTime())) return ''
  return `${d.getMonth() + 1}月${d.getDate()}日 ${String(d.getHours()).padStart(2, '0')}:${String(
    d.getMinutes(),
  ).padStart(2, '0')}`
}

function vectorLabel(s: string): string {
  switch (s) {
    case 'PENDING':
      return '排队中'
    case 'PROCESSING':
      return '向量化中'
    case 'COMPLETED':
      return '已就绪'
    case 'FAILED':
      return '向量化失败'
    default:
      return s
  }
}

function statusLabel(s: string): string {
  switch (s) {
    case 'COMPLETED':
      return '解析完成'
    case 'PARSING':
    case 'UPLOADING':
    case 'MERGING':
      return '解析中'
    case 'FAILED':
      return '解析失败'
    default:
      return s
  }
}

function numberOrNull(v: string | null): number | null {
  if (!v) return null
  const n = Number(v)
  return Number.isFinite(n) ? n : null
}

function resolveCourseSelection(): void {
  if (courseId.value) {
    localStorage.setItem('zhidu_course_id', String(courseId.value))
  }
}

// ================================================================
// 生命周期
// ================================================================

watch(courseId, async (id) => {
  if (!id) return
  resolveCourseSelection()
  currentFolderId.value = null
  lastUpload.value = null
  errorMsg.value = ''
  notice.value = ''
  await loadCourseData()
})

onMounted(async () => {
  window.addEventListener('keydown', onPreviewKey)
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
})
</script>

<template>
  <AppShell active="kb">
    <main class="body">
      <div class="head">
        <div>
          <h1>资料库</h1>
          <p class="sub">上传课件、教材、习题；系统自动解析、切片并建立向量索引，问答和复习都从这里取原文。</p>
        </div>
        <div class="head-actions">
          <button v-if="isTeacher" type="button" class="btn" @click="showCourseForm = !showCourseForm">
            {{ showCourseForm ? '取消建课' : '新建课程' }}
          </button>
          <button type="button" class="btn primary" :disabled="!courseId || uploading" @click="pickFile">
            {{ uploading ? '上传中…' : '上传资料' }}
          </button>
        </div>
      </div>

      <!-- 新建课程 -->
      <form v-if="showCourseForm" class="inline-form" @submit.prevent="submitCourse">
        <div class="inline-fields">
          <label>
            <span>课程名</span>
            <input v-model="courseForm.name" type="text" placeholder="例如 操作系统" />
          </label>
          <label>
            <span>课程代码</span>
            <input v-model="courseForm.code" type="text" placeholder="例如 OS2026" />
          </label>
          <label>
            <span>学期</span>
            <input v-model="courseForm.term" type="text" placeholder="2026-2027-1" />
          </label>
        </div>
        <button type="submit" class="btn primary" :disabled="creatingCourse">
          {{ creatingCourse ? '创建中…' : '创建并进入' }}
        </button>
      </form>

      <!-- 课程切换 -->
      <div v-if="courses.length" class="course-bar">
        <label class="course-pick">
          <span class="sr-only">选择课程</span>
          <select v-model="courseId">
            <option v-for="c in courses" :key="c.id" :value="c.id">
              {{ c.name }}（{{ c.role === 'TEACHER' ? '教师' : '学生' }}）
            </option>
          </select>
        </label>
        <span v-if="courseDetail" class="course-meta">
          {{ courseDetail.teacherName }} · {{ courseDetail.memberCount }} 人 ·
          {{ courseDetail.documentCount }} 份资料
        </span>
        <span v-if="courseDetail?.inviteCode" class="invite">
          邀请码 <code>{{ courseDetail.inviteCode }}</code>
        </span>
        <button
          v-if="courseId"
          type="button"
          class="btn tiny members-btn"
          @click="openMembers"
        >
          成员 {{ courseDetail?.memberCount ?? '' }}
        </button>
        <button
          v-if="canManage"
          type="button"
          class="btn tiny"
          title="改课程名 / 描述 / 学期，或删掉这门课"
          @click="openCourseSettings"
        >
          课程设置
        </button>
      </div>

      <!-- 课程设置（教师）：改名 / 改学期 / 改描述 / 删课 -->
      <section v-if="showCourseSettings" class="members-panel settings-panel">
        <header class="members-head">
          <h2>课程设置</h2>
          <button type="button" class="btn tiny" @click="closeCourseSettings">关闭</button>
        </header>

        <p v-if="settingsError" class="msg error" role="alert">{{ settingsError }}</p>

        <form class="settings-form" @submit.prevent="submitCourseSettings">
          <label>
            <span>课程名</span>
            <input v-model="settingsForm.name" type="text" :disabled="savingSettings" />
          </label>
          <label>
            <span>学期</span>
            <input v-model="settingsForm.term" type="text" :disabled="savingSettings" />
          </label>
          <label class="wide">
            <span>课程描述</span>
            <textarea v-model="settingsForm.description" rows="2" :disabled="savingSettings" />
          </label>
          <button type="submit" class="btn primary" :disabled="savingSettings">
            {{ savingSettings ? '保存中…' : '保存修改' }}
          </button>
        </form>

        <div class="danger-zone">
          <div class="danger-text">
            <strong>删除课程</strong>
            <p>
              不可恢复。课程下还有资料时会被拒绝——请先删资料，
              或勾选下面的"连同资料一起删"。
            </p>
          </div>
          <div class="danger-actions">
            <label v-if="(courseDetail?.documentCount ?? 0) > 0" class="force-pick">
              <input v-model="forceDelete" type="checkbox" />
              <span>连同 {{ courseDetail?.documentCount }} 份资料一起删</span>
            </label>
            <button
              type="button"
              class="btn tiny danger"
              :disabled="deletingCourse"
              @click="askDeleteCourse"
            >
              {{ deletingCourse ? '删除中…' : '删除这门课' }}
            </button>
          </div>
        </div>
      </section>

      <p v-if="errorMsg" class="msg error" role="alert">{{ errorMsg }}</p>
      <p v-if="notice" class="msg ok">{{ notice }}</p>

      <!-- 成员管理面板 -->
      <section v-if="showMembers" class="members-panel">
        <header class="members-head">
          <h2>课程成员</h2>
          <button type="button" class="btn tiny" @click="showMembers = false">关闭</button>
        </header>

        <p v-if="loadingMembers" class="members-hint">加载中…</p>
        <p v-else-if="memberError" class="msg error">{{ memberError }}</p>
        <ul v-else class="member-list">
          <li v-for="m in members" :key="m.userId">
            <span class="member-name">{{ m.name }}</span>
            <span class="member-role" :class="m.role.toLowerCase()">
              {{ m.role === 'TEACHER' ? '教师' : '学生' }}
            </span>
            <!--
              教师可以移除学生；自己那一行只有教师看不到移除按钮
              （教师不能退出自己教的课，后端也会拒，这里不显示避免误导）
            -->
            <button
              v-if="canRemoveMember(m)"
              type="button"
              class="member-del"
              :disabled="removingMember === m.userId"
              :title="`移除 ${m.name}`"
              @click="askRemoveMember(m)"
            >
              {{ removingMember === m.userId ? '…' : '移除' }}
            </button>
          </li>
          <li v-if="!members.length" class="members-hint">还没有成员</li>
        </ul>

        <!-- 教师可以直接按用户名加人；学生只能用邀请码自助加入 -->
        <form v-if="canManage" class="member-add" @submit.prevent="submitAddMember">
          <input
            v-model="newMemberName"
            type="text"
            placeholder="用户名"
            :disabled="addingMember"
          />
          <select v-model="newMemberRole" :disabled="addingMember">
            <option value="STUDENT">学生</option>
            <option value="TEACHER">教师</option>
          </select>
          <button type="submit" class="btn tiny primary" :disabled="addingMember">
            {{ addingMember ? '…' : '添加' }}
          </button>
        </form>
        <p v-else class="members-hint">
          学生无法直接加人。把上方邀请码发给同学，让他们自行加入。
        </p>
      </section>

      <!-- 没有课程 -->
      <div v-if="!courses.length && !loading" class="empty">
        <p>你还没有加入任何课程。</p>
        <p v-if="isTeacher">点右上角「新建课程」开一门，或者让学生把邀请码发给你。</p>
        <template v-else>
          <p>请输入老师给你的课程邀请码，加入后就能看到课程资料。</p>
          <form class="join-form" @submit.prevent="submitJoin">
            <input
              v-model="joinCode"
              type="text"
              maxlength="12"
              placeholder="例如 AB12CD"
              autocomplete="off"
              :disabled="joining"
            />
            <button type="submit" class="btn primary" :disabled="joining || !joinCode.trim()">
              {{ joining ? '加入中…' : '加入课程' }}
            </button>
          </form>
          <p v-if="joinError" class="msg error">{{ joinError }}</p>
        </template>
      </div>

      <template v-else>
        <div class="workspace">
          <!-- 左：文件夹树 -->
          <aside class="tree">
            <button
              type="button"
              class="tree-root"
              :class="{ active: currentFolderId === null }"
              @click="openFolder(null)"
            >
              <span>全部资料</span>
              <small>{{ rootAllCount }}</small>
            </button>

            <p v-if="!folders.length" class="tree-empty">还没有文件夹</p>

            <ul v-else class="tree-list">
              <li v-for="f in flatFolders" :key="f.id">
                <!-- 重命名态：输入框替换整行 -->
                <form
                  v-if="renamingId === f.id"
                  class="folder-rename"
                  :style="{ paddingLeft: `${14 + (f.depth || 0) * 14}px` }"
                  @submit.prevent="submitRename(f)"
                >
                  <input
                    v-model="renameValue"
                    type="text"
                    :disabled="folderBusy"
                    autofocus
                    @keyup.esc="cancelRename"
                  />
                  <button type="submit" :disabled="folderBusy">{{ folderBusy ? '…' : '存' }}</button>
                  <button type="button" :disabled="folderBusy" @click="cancelRename">取消</button>
                </form>

                <!-- 移动态：选目标文件夹 -->
                <div
                  v-else-if="movingId === f.id"
                  class="folder-move"
                  :style="{ paddingLeft: `${14 + (f.depth || 0) * 14}px` }"
                >
                  <span class="move-label">移到</span>
                  <select v-model="moveTargetId" :disabled="folderBusy">
                    <option :value="null">（根目录）</option>
                    <option v-for="t in moveTargets" :key="t.id" :value="t.id">
                      {{ '　'.repeat(t.depth || 0) }}{{ t.name }}
                    </option>
                  </select>
                  <button type="button" :disabled="folderBusy" @click="submitMove(f)">
                    {{ folderBusy ? '…' : '确定' }}
                  </button>
                  <button type="button" :disabled="folderBusy" @click="cancelMove">取消</button>
                </div>

                <!-- 正常态 -->
                <div v-else class="tree-row">
                  <button
                    type="button"
                    class="tree-item"
                    :class="{ active: currentFolderId === f.id }"
                    :style="{ paddingLeft: `${14 + (f.depth || 0) * 14}px` }"
                    @click="openFolder(f.id)"
                  >
                    <span class="folder-icon" aria-hidden="true">
                      <svg viewBox="0 0 16 16" width="14" height="14" fill="none" stroke="currentColor" stroke-width="1.4">
                        <path d="M2 4.5A1.5 1.5 0 0 1 3.5 3h2.6l1.3 1.5h5.1A1.5 1.5 0 0 1 14 6v6a1.5 1.5 0 0 1-1.5 1.5h-9A1.5 1.5 0 0 1 2 12V4.5Z" />
                      </svg>
                    </span>
                    <span class="folder-name">{{ f.name }}</span>
                    <small>{{ (documentsByFolder[f.id] || []).length }}</small>
                  </button>
                  <!-- 只有管理权限才出现操作菜单 -->
                  <span v-if="canManage" class="folder-ops">
                    <button type="button" title="重命名" @click.stop="startRename(f)">改</button>
                    <button type="button" title="移动" @click.stop="startMove(f)">移</button>
                    <button type="button" title="删除" class="danger" @click.stop="removeFolder(f)">删</button>
                  </span>
                </div>
              </li>
            </ul>

            <button v-if="canManage" type="button" class="tree-add" @click="showFolderForm = !showFolderForm">
              {{ showFolderForm ? '取消' : '+ 新建文件夹' }}
            </button>

            <form v-if="showFolderForm" class="folder-form" @submit.prevent="submitFolder">
              <input
                v-model="folderName"
                type="text"
                placeholder="文件夹名"
                :disabled="creatingFolder"
                @keyup.enter="submitFolder"
              />
              <button type="submit" :disabled="creatingFolder">{{ creatingFolder ? '…' : '创建' }}</button>
            </form>
          </aside>

          <!-- 右：文档 -->
          <section class="docs">
            <div class="crumbs">
              <button type="button" class="crumb" @click="openFolder(null)">全部资料</button>
              <template v-for="f in breadcrumb" :key="f.id">
                <span class="sep">/</span>
                <button type="button" class="crumb" @click="openFolder(f.id)">{{ f.name }}</button>
              </template>
            </div>

            <!-- 上传投递区 -->
            <div
              class="dropzone"
              :class="{ dragging, busy: uploading }"
              @dragover.prevent="dragging = true"
              @dragleave.prevent="dragging = false"
              @drop.prevent="onDrop"
            >
              <input
                ref="fileInput"
                type="file"
                :accept="ACCEPT"
                class="sr-only"
                @change="onFileChosen"
              />
              <template v-if="uploading">
                <span class="spinner" aria-hidden="true" />
                <span>{{ uploadStep || '正在上传并解析…' }}</span>
              </template>
              <template v-else>
                <span class="drop-text">
                  把课件拖到这里，或
                  <button type="button" class="link" @click="pickFile">选择文件</button>
                </span>
                <small class="drop-hint">支持 .pptx / .pdf / .docx；.ppt 请先转成 .pptx</small>
              </template>
            </div>

            <p v-if="uploadError" class="msg error" role="alert">{{ uploadError }}</p>

            <p v-if="lastUpload" class="msg ok">
              已入库《{{ lastUpload.name }}》：{{ lastUpload.pageCount }} 页 → {{ lastUpload.chunkCount }} 个切片，
              解析耗时 {{ lastUpload.elapsedMs }}ms。向量化在后台进行，完成后状态会自动更新。
            </p>

            <div v-if="loading" class="docs-empty">正在读取资料…</div>

            <div v-else-if="!currentDocs.length" class="docs-empty">
              <template v-if="currentFolderId">这个文件夹还是空的。</template>
              <template v-else>还没有资料。把课件拖到上面的区域开始。</template>
            </div>

            <ul v-else class="doc-list">
              <li v-for="d in currentDocs" :key="d.id" class="doc">
                <div class="doc-main">
                  <span class="ext" :class="d.ext">{{ d.ext || '?' }}</span>
                  <div class="doc-info">
                    <span class="doc-name">{{ d.name }}</span>
                    <span class="doc-meta">
                      {{ fmtSize(d.sizeBytes) }} · {{ d.chunkCount }} 个切片 · {{ fmtTime(d.createdAt) }}
                    </span>
                  </div>
                </div>

                <div class="doc-status">
                  <span
                    class="badge"
                    :class="{
                      ok: d.vectorStatus === 'COMPLETED' && d.status === 'COMPLETED',
                      warn: d.vectorStatus === 'PENDING' || d.vectorStatus === 'PROCESSING',
                      bad: d.vectorStatus === 'FAILED' || d.status === 'FAILED',
                    }"
                    :title="d.errorMsg || ''"
                  >
                    {{
                      d.status === 'FAILED'
                        ? statusLabel(d.status)
                        : d.vectorStatus === 'COMPLETED'
                          ? '已就绪'
                          : vectorLabel(d.vectorStatus)
                    }}
                  </span>
                  <button
                    v-if="d.status === 'COMPLETED'"
                    type="button"
                    class="preview-btn"
                    :title="`预览《${d.name}》原文`"
                    @click="openPreview(d)"
                  >
                    <svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                      <path d="M2.5 12S6 5.5 12 5.5 21.5 12 21.5 12 18 18.5 12 18.5 2.5 12 2.5 12Z" />
                      <circle cx="12" cy="12" r="2.8" />
                    </svg>
                    预览
                  </button>
                  <!--
                    导出：能预览的人都能导出（后端共用同一处权限判定）。
                    导的是解析后的原文，不是原始文件——原始二进制没有持久化。
                  -->
                  <button
                    v-if="d.chunkCount > 0"
                    type="button"
                    class="preview-btn"
                    :disabled="exportingId === d.id"
                    :title="`把《${d.name}》的原文导出为 Markdown`"
                    @click="doExport(d, 'markdown')"
                  >
                    <svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                      <path d="M12 3.5v11" />
                      <path d="M7.8 10.6 12 14.8l4.2-4.2" />
                      <path d="M4.5 17.5v1.6a1.4 1.4 0 0 0 1.4 1.4h12.2a1.4 1.4 0 0 0 1.4-1.4v-1.6" />
                    </svg>
                    {{ exportingId === d.id ? '导出中' : '导出' }}
                  </button>
                  <button
                    v-if="d.vectorStatus === 'FAILED'"
                    type="button"
                    class="link small"
                    @click="retryVector(d)"
                  >
                    重试
                  </button>
                  <!--
                    删除：只有能管理资料的人（教师/管理员）才看得到。
                    后端 DELETE 目前没做角色校验，前端先按角色收敛入口——
                    但真正的拦截必须补在后端，这一条已在 TODO 里记着。
                  -->
                  <button
                    v-if="canManage"
                    type="button"
                    class="del-btn"
                    :title="`删除《${d.name}》`"
                    @click="askDelete(d)"
                  >
                    删除
                  </button>
                </div>
              </li>
            </ul>

            <p v-if="currentDocs.some((d) => d.errorMsg)" class="hint-line">
              失败原因：{{ currentDocs.find((d) => d.errorMsg)?.errorMsg }}
            </p>
          </section>
        </div>
      </template>
    </main>

    <!-- 删除确认：删除不可逆，值得一个能看清后果的确认框 -->
    <Teleport to="body">
      <div
        v-if="deletingDoc"
        class="confirm-mask"
        role="presentation"
        @click.self="cancelDelete"
      >
        <section class="confirm-box" role="dialog" aria-labelledby="del-title">
          <h2 id="del-title">删除这份资料？</h2>
          <p class="confirm-name">{{ deletingDoc.name }}</p>
          <p class="confirm-warn">
            解析出的所有切片与向量会一起删除，问答将检索不到这份资料的内容。
            此操作<b>不可恢复</b>，需要重新上传才能恢复。
          </p>
          <div class="confirm-foot">
            <button type="button" class="btn tiny" :disabled="deleteBusy" @click="cancelDelete">
              取消
            </button>
            <button type="button" class="btn tiny danger" :disabled="deleteBusy" @click="confirmDelete">
              {{ deleteBusy ? '删除中…' : '确认删除' }}
            </button>
          </div>
        </section>
      </div>
    </Teleport>

    <!-- 预览弹窗：Teleport 到 body，避免受页面滚动容器/层叠上下文影响 -->
    <Teleport to="body">
      <div
        v-if="previewOpen"
        class="preview-mask"
        role="presentation"
        @click.self="closePreview"
      >
        <section
          class="preview-dialog"
          role="dialog"
          aria-modal="true"
          aria-labelledby="preview-title"
        >
          <header class="preview-head">
            <span class="ext preview-ext" :class="(previewDoc?.ext || previewData?.ext || '')">
              {{ previewDoc?.ext || previewData?.ext || '?' }}
            </span>
            <div class="preview-title-wrap">
              <h2 id="preview-title">{{ previewDoc?.name || previewData?.name }}</h2>
              <p class="preview-meta">
                <template v-if="previewData">
                  {{ previewData.pageCount }} 页 · {{ previewData.chunkCount }} 个原文切片
                </template>
                <template v-else-if="previewLoading">正在读取原文…</template>
              </p>
            </div>
            <button type="button" class="preview-close" aria-label="关闭预览" title="关闭（Esc）" @click="closePreview">
              <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" aria-hidden="true">
                <path d="M6 6l12 12M18 6 6 18" />
              </svg>
            </button>
          </header>

          <div class="preview-body">
            <p v-if="previewLoading" class="preview-state">
              <span class="spinner" aria-hidden="true" />
              正在加载原文…
            </p>
            <p v-else-if="previewError" class="msg error preview-state" role="alert">{{ previewError }}</p>
            <p v-else-if="previewData && !previewData.pages.length" class="preview-state">
              这份资料还没有可预览的解析文本（可能在解析中或解析失败）。
            </p>
            <template v-else-if="previewData">
              <article v-for="p in previewData.pages" :key="p.pageNo" class="preview-page">
                <header class="preview-page-head">
                  <span class="page-no">第 {{ p.pageNo }} 页</span>
                  <span v-if="p.truncated" class="page-trunc">本页较长，仅展示前段</span>
                </header>
                <pre class="page-text">{{ p.text }}</pre>
              </article>
            </template>
          </div>

          <footer class="preview-foot">
            <span class="preview-foot-hint">预览取自解析后的原文切片，页码与问答引用一致</span>
            <div class="preview-foot-act">
              <!-- 正在看的这份，就地能导出：已经点了预览，多半就是要带走 -->
              <button
                v-if="previewDoc && previewData && previewData.pages.length"
                type="button"
                class="btn tiny"
                :disabled="exportingId === previewDoc.id"
                @click="doExport(previewDoc, 'markdown')"
              >
                {{ exportingId === previewDoc.id ? '导出中…' : '导出 Markdown' }}
              </button>
              <button
                v-if="previewDoc && previewData && previewData.pages.length"
                type="button"
                class="btn tiny ghost"
                :disabled="exportingId === previewDoc.id"
                @click="doExport(previewDoc, 'txt')"
              >
                导为 txt
              </button>
              <button type="button" class="btn tiny" @click="closePreview">关闭</button>
            </div>
          </footer>
          <p v-if="exportError" class="msg error preview-export-err" role="alert">{{ exportError }}</p>
        </section>
      </div>
    </Teleport>
  </AppShell>
</template>

<style scoped>
/* ---------- 主体 ---------- */
.body {
  max-width: 1120px;
  margin: 0 auto;
  padding: 30px 32px 64px;
}

.head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 20px;
}

.head h1 {
  font-size: 27px;
  margin: 0 0 9px;
  letter-spacing: -0.02em;
  color: var(--text);
}

.sub {
  margin: 0;
  max-width: 62ch;
  font-size: 13.5px;
  line-height: 1.65;
  color: var(--text-2);
}

.head-actions {
  display: flex;
  gap: 8px;
  flex-shrink: 0;
}

.btn {
  padding: 8px 14px;
  border: 1px solid var(--line-strong);
  border-radius: 8px;
  background: var(--surface);
  color: var(--text);
  font-size: 13px;
  font-weight: 550;
  cursor: pointer;
  font-family: inherit;
  transition: border-color 0.14s, background 0.14s, box-shadow 0.14s;
}

.btn:hover:not(:disabled) {
  border-color: var(--text-3);
  background: var(--surface-2);
}

.btn.primary {
  background: var(--accent-600);
  border-color: var(--accent-600);
  color: #fff;
  box-shadow: 0 1px 2px rgba(74, 82, 217, 0.28);
}

.btn.primary:hover:not(:disabled) {
  background: var(--accent-700);
  border-color: var(--accent-700);
  border-color: var(--accent-700);
}

.btn:disabled {
  opacity: 0.45;
  cursor: default;
}

/* ---------- 建课表单 ---------- */
.inline-form {
  display: flex;
  align-items: flex-end;
  gap: 12px;
  padding: 16px;
  margin-bottom: 18px;
  border: 1px solid var(--line);
  border-radius: var(--r-lg);
  background: var(--surface);
  box-shadow: var(--shadow-1);
}

.inline-fields {
  display: flex;
  gap: 10px;
  flex: 1;
}

.inline-fields label {
  display: flex;
  flex-direction: column;
  gap: 5px;
  flex: 1;
}

.inline-fields span {
  font-size: 11.5px;
  color: var(--text-2);
}

.inline-fields input {
  padding: 8px 10px;
  border: 1px solid var(--line-strong);
  border-radius: 7px;
  background: var(--surface);
  color: var(--text);
  font-size: 13px;
  font-family: inherit;
}

.inline-fields input:focus {
  outline: none;
  border-color: var(--accent-500);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--accent-500) 16%, transparent);
}

/* ---------- 课程条 ---------- */
.course-bar {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
  padding: 11px 15px;
  margin-bottom: 18px;
  border: 1px solid var(--line);
  border-radius: var(--r-lg);
  background: var(--surface);
  box-shadow: var(--shadow-1);
  font-size: 13px;
}

.course-pick select {
  padding: 6px 10px;
  border: 1px solid var(--line-strong);
  border-radius: 7px;
  background: var(--surface);
  color: var(--text);
  font-size: 13.5px;
  font-weight: 600;
  font-family: inherit;
  cursor: pointer;
}

.course-meta {
  color: var(--text-2);
}

.invite {
  color: var(--text-2);
}

.invite code {
  margin-left: 4px;
  padding: 2px 7px;
  border-radius: 5px;
  background: var(--accent-50);
  border: 1px solid var(--accent-100);
  color: var(--accent-700);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12.5px;
  letter-spacing: 0.04em;
}

/* ---------- 消息 ---------- */
.msg {
  margin: 0 0 14px;
  padding: 11px 14px;
  border-radius: 8px;
  font-size: 13px;
  line-height: 1.6;
}

.msg.error {
  color: var(--danger);
  background: var(--danger-bg);
  border: 1px solid color-mix(in srgb, var(--danger) 20%, transparent);
}

.msg.ok {
  color: var(--ok);
  background: var(--ok-bg);
  border: 1px solid color-mix(in srgb, var(--ok) 20%, transparent);
}

/* ---------- 工作区 ---------- */
.workspace {
  display: grid;
  grid-template-columns: 216px minmax(0, 1fr);
  gap: 24px;
  align-items: start;
}

.tree {
  position: sticky;
  top: 24px;
  display: flex;
  flex-direction: column;
  gap: 3px;
  padding: 12px 10px;
  border: 1px solid var(--line);
  border-radius: var(--r-lg);
  background: var(--surface);
  box-shadow: var(--shadow-1);
}

.tree-root,
.tree-item {
  display: flex;
  align-items: center;
  gap: 7px;
  width: 100%;
  padding: 8px 10px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--text);
  font-size: 13px;
  font-family: inherit;
  text-align: left;
  cursor: pointer;
  transition: background 0.12s, color 0.12s;
}

.tree-root {
  font-weight: 600;
  margin-bottom: 6px;
}

.tree-root small,
.tree-item small {
  margin-left: auto;
  color: var(--text-3);
  font-size: 11.5px;
  font-variant-numeric: tabular-nums;
}

.tree-root:hover,
.tree-item:hover {
  background: var(--surface-2);
}

.tree-root.active,
.tree-item.active {
  background: var(--accent-50);
  color: var(--accent-700);
  font-weight: 600;
}

.tree-root.active small,
.tree-item.active small {
  color: var(--accent-600);
}

.folder-icon {
  display: inline-flex;
  color: var(--text-3);
  flex-shrink: 0;
}

.tree-item.active .folder-icon {
  color: var(--accent-600);
}

.folder-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.tree-list {
  list-style: none;
  margin: 0;
  padding: 0;
}

/* ---------- 文件夹行：条目 + 右侧操作 ---------- */
.tree-row {
  display: flex;
  align-items: center;
  gap: 2px;
}

.tree-row .tree-item {
  flex: 1;
  min-width: 0;
}

/*
 * 操作按钮默认不显示，hover 或键盘聚焦时出现。
 * 常驻显示会让树看起来很吵（每个文件夹三个按钮），
 * 但完全隐藏又不好发现——所以用 hover + focus-within 兼顾。
 */
.folder-ops {
  display: flex;
  gap: 1px;
  flex-shrink: 0;
  opacity: 0;
  transition: opacity 0.12s;
}

.tree-row:hover .folder-ops,
.tree-row:focus-within .folder-ops {
  opacity: 1;
}

.folder-ops button {
  width: 20px;
  height: 20px;
  padding: 0;
  border: 1px solid var(--line);
  border-radius: 4px;
  background: var(--surface);
  color: var(--text-2);
  font-size: 10.5px;
  font-family: inherit;
  line-height: 1;
  cursor: pointer;
}

.folder-ops button:hover {
  border-color: var(--text-3);
  color: var(--text);
}

.folder-ops button.danger:hover {
  border-color: var(--danger);
  color: var(--danger);
}

/* ---------- 重命名 / 移动 的内联表单 ---------- */
.folder-rename,
.folder-move {
  display: flex;
  align-items: center;
  gap: 4px;
  padding-top: 3px;
  padding-bottom: 3px;
  padding-right: 6px;
}

.folder-rename input {
  flex: 1;
  min-width: 0;
  padding: 4px 7px;
  border: 1px solid var(--accent-500);
  border-radius: 5px;
  background: var(--surface);
  color: var(--text);
  font-size: 12.5px;
  font-family: inherit;
}

.folder-rename button,
.folder-move button {
  flex-shrink: 0;
  padding: 3px 7px;
  border: 1px solid var(--line);
  border-radius: 5px;
  background: var(--surface);
  color: var(--text);
  font-size: 11.5px;
  font-family: inherit;
  cursor: pointer;
}

.folder-rename button[type='submit'],
.folder-move button:first-of-type {
  border-color: var(--accent-600);
  background: var(--accent-600);
  color: #fff;
}

.folder-move .move-label {
  flex-shrink: 0;
  font-size: 11.5px;
  color: var(--text-2);
}

.folder-move select {
  flex: 1;
  min-width: 0;
  padding: 3px 5px;
  border: 1px solid var(--line);
  border-radius: 5px;
  background: var(--surface);
  color: var(--text);
  font-size: 11.5px;
  font-family: inherit;
}

/* ---------- 成员管理 ---------- */
.members-btn {
  margin-left: auto;
}

.members-panel {
  margin-bottom: 18px;
  padding: 16px 18px;
  border: 1px solid var(--line);
  border-radius: var(--r-lg);
  background: var(--surface);
  box-shadow: var(--shadow-1);
}

.members-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 12px;
}

.members-head h2 {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
}

.member-list {
  list-style: none;
  margin: 0 0 14px;
  padding: 0;
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.member-list li {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 4px 10px;
  border: 1px solid var(--line);
  border-radius: 20px;
  font-size: 12.5px;
}

.member-role {
  padding: 0 6px;
  border-radius: 4px;
  font-size: 10.5px;
  background: var(--surface-2);
  color: var(--text-2);
}

.member-role.teacher {
  background: var(--accent-100);
  color: var(--accent-700);
}

/* 移除成员：默认低调，hover 才显红——避免在一排人头里抢注意力 */
.member-del {
  margin-left: 2px;
  padding: 0 6px;
  border: 0;
  border-radius: 4px;
  background: transparent;
  color: var(--text-3);
  font-size: 11px;
  cursor: pointer;
  transition: background 0.15s, color 0.15s;
}

.member-del:hover:not(:disabled) {
  background: color-mix(in srgb, var(--danger) 12%, transparent);
  color: var(--danger);
}

.member-del:disabled {
  opacity: 0.5;
  cursor: default;
}

/* ---------- 课程设置 ---------- */
.settings-panel {
  border-color: color-mix(in srgb, var(--accent-500) 20%, var(--line));
}

.settings-form {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
  margin-bottom: 18px;
}

.settings-form label {
  display: flex;
  flex-direction: column;
  gap: 5px;
  font-size: 12.5px;
  color: var(--text-2);
}

.settings-form label.wide {
  grid-column: 1 / -1;
}

.settings-form input,
.settings-form textarea {
  padding: 8px 10px;
  border: 1px solid var(--line);
  border-radius: var(--r-md);
  background: var(--surface);
  color: var(--text);
  font-size: 13px;
  font-family: inherit;
  resize: vertical;
}

.settings-form input:focus,
.settings-form textarea:focus {
  outline: none;
  border-color: var(--accent-400);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--accent-500) 12%, transparent);
}

.settings-form button[type='submit'] {
  grid-column: 1 / -1;
  justify-self: start;
}

/* 危险区：视觉上明确隔开，让人知道这块和其它表单不一样 */
.danger-zone {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 18px;
  padding: 14px;
  border: 1px solid color-mix(in srgb, var(--danger) 24%, var(--line));
  border-radius: var(--r-md);
  background: color-mix(in srgb, var(--danger) 4%, var(--surface));
}

.danger-text strong {
  display: block;
  margin-bottom: 4px;
  font-size: 13px;
  color: var(--danger);
}

.danger-text p {
  margin: 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--text-2);
  max-width: 46ch;
}

.danger-actions {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 8px;
  flex-shrink: 0;
}

.force-pick {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11.5px;
  color: var(--text-2);
  cursor: pointer;
  max-width: 20ch;
  line-height: 1.4;
}

.btn.danger {
  border-color: color-mix(in srgb, var(--danger) 40%, transparent);
  color: var(--danger);
}

.btn.danger:hover:not(:disabled) {
  background: color-mix(in srgb, var(--danger) 10%, var(--surface));
}

@media (max-width: 720px) {
  .settings-form {
    grid-template-columns: 1fr;
  }
  .danger-zone {
    flex-direction: column;
  }
  .danger-actions {
    align-items: flex-start;
    width: 100%;
  }
}

.members-hint {
  margin: 0;
  font-size: 12.5px;
  color: var(--text-2);
  line-height: 1.6;
}

.member-add {
  display: flex;
  gap: 6px;
}

.member-add input {
  flex: 1;
  min-width: 0;
  padding: 5px 9px;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: var(--surface);
  color: var(--text);
  font-size: 12.5px;
  font-family: inherit;
}

.member-add select {
  padding: 5px 7px;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: var(--surface);
  color: var(--text);
  font-size: 12.5px;
  font-family: inherit;
}

.tree-empty {
  margin: 4px 0 8px;
  padding: 0 10px;
  font-size: 12.5px;
  color: var(--text-3);
}

.tree-add {
  margin-top: 8px;
  padding: 6px 10px;
  border: 1px dashed var(--line-strong);
  border-radius: 7px;
  background: transparent;
  color: var(--text-2);
  font-size: 12.5px;
  font-family: inherit;
  text-align: left;
  cursor: pointer;
}

.tree-add:hover {
  border-color: var(--accent-500);
  color: var(--accent-700);
}

.folder-form {
  display: flex;
  gap: 6px;
  margin-top: 6px;
}

.folder-form input {
  flex: 1;
  min-width: 0;
  padding: 6px 8px;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: var(--surface);
  color: var(--text);
  font-size: 12.5px;
  font-family: inherit;
}

.folder-form input:focus {
  outline: none;
  border-color: var(--accent-500);
}

.folder-form button {
  padding: 6px 10px;
  border: 0;
  border-radius: 6px;
  background: var(--accent-600);
  color: #fff;
  font-size: 12.5px;
  cursor: pointer;
}

/* ---------- 文档区 ---------- */
.docs {
  min-width: 0;
}

.crumbs {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 12px;
  font-size: 12.5px;
}

.crumb {
  padding: 2px 4px;
  border: 0;
  border-radius: 4px;
  background: transparent;
  color: var(--text-2);
  font-family: inherit;
  font-size: 12.5px;
  cursor: pointer;
}

.crumb:last-child {
  color: var(--text);
  font-weight: 600;
}

.crumb:hover {
  color: var(--accent-700);
}

.sep {
  color: var(--text-3);
  opacity: 0.7;
}

.dropzone {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 6px;
  padding: 26px 16px;
  margin-bottom: 14px;
  border: 1.5px dashed var(--line-strong);
  border-radius: var(--r-lg);
  background: var(--surface);
  text-align: center;
  transition: border-color 0.15s, background 0.15s, box-shadow 0.15s;
}

.dropzone:hover {
  border-color: var(--accent-400);
  background: color-mix(in srgb, var(--accent-50) 55%, var(--surface));
}

.dropzone.dragging {
  border-color: var(--accent-500);
  background: var(--accent-50);
  box-shadow: 0 0 0 4px color-mix(in srgb, var(--accent-500) 12%, transparent);
}

.dropzone.busy {
  border-style: solid;
  border-color: var(--accent-400);
}

.drop-text {
  font-size: 13.5px;
  color: var(--text);
}

.drop-hint {
  font-size: 12px;
  color: var(--text-3);
}

.link {
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--accent-700);
  font-size: inherit;
  font-family: inherit;
  font-weight: 600;
  text-decoration: underline;
  text-underline-offset: 3px;
  cursor: pointer;
}

.link.small {
  font-size: 12px;
  font-weight: 500;
  color: var(--text-2);
}

.link:hover {
  color: var(--accent-600);
}

.spinner {
  width: 14px;
  height: 14px;
  border: 2px solid var(--accent-100);
  border-top-color: var(--accent-600);
  border-radius: 50%;
  animation: spin 0.7s linear infinite;
}

@keyframes spin {
  to {
    transform: rotate(360deg);
  }
}

.docs-empty {
  padding: 30px 16px;
  border: 1px dashed var(--line-strong);
  border-radius: var(--r-lg);
  background: var(--surface);
  text-align: center;
  font-size: 13.5px;
  color: var(--text-2);
}

.doc-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 9px;
}

.doc {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 13px 15px;
  border: 1px solid var(--line);
  border-radius: var(--r-lg);
  background: var(--surface);
  box-shadow: var(--shadow-1);
  transition: border-color 0.14s, box-shadow 0.14s, transform 0.14s;
}

.doc:hover {
  border-color: var(--line-strong);
  box-shadow: var(--shadow-2);
}

.doc-main {
  display: flex;
  align-items: center;
  gap: 11px;
  min-width: 0;
}

.ext {
  display: inline-grid;
  place-items: center;
  width: 36px;
  height: 36px;
  border-radius: 9px;
  background: var(--surface-2);
  color: var(--text-3);
  font-size: 9.5px;
  font-weight: 700;
  letter-spacing: 0.03em;
  text-transform: uppercase;
  flex-shrink: 0;
}

/* 按格式给一点区分色：不喧宾夺主，只是扫一眼能分清 */
.ext.pptx {
  background: color-mix(in srgb, #c05621 12%, var(--surface));
  color: #b4531c;
}

.ext.pdf {
  background: color-mix(in srgb, #b0342a 12%, var(--surface));
  color: #a5312a;
}

.ext.docx,
.ext.doc {
  background: color-mix(in srgb, #4a52d9 12%, var(--surface));
  color: #4a52d9;
}

.doc-info {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
}

.doc-name {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.doc-meta {
  font-size: 12px;
  color: var(--text-3);
  font-variant-numeric: tabular-nums;
}

.doc-status {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.badge {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 3px 10px;
  border-radius: 20px;
  font-size: 11.5px;
  font-weight: 550;
  color: var(--text-2);
  background: var(--surface-2);
  white-space: nowrap;
}

.badge::before {
  content: '';
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: currentColor;
  opacity: 0.75;
}

.badge.ok {
  color: var(--ok);
  background: var(--ok-bg);
}

.badge.warn {
  color: var(--warn);
  background: var(--warn-bg);
}

.badge.bad {
  color: var(--danger);
  background: var(--danger-bg);
}

.hint-line {
  margin: 12px 0 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--text-2);
}

/* ---------- 预览按钮 ---------- */
.preview-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 5px 10px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: rgba(255, 255, 255, 0.8);
  color: var(--text-2);
  font-size: 12px;
  font-weight: 550;
  font-family: inherit;
  cursor: pointer;
  transition: color 0.14s, border-color 0.14s, background 0.14s, box-shadow 0.14s;
}

.preview-btn:hover {
  color: var(--accent-700);
  border-color: color-mix(in srgb, var(--accent-400) 60%, var(--line));
  background: var(--accent-50);
  box-shadow: 0 2px 8px rgba(100, 108, 255, 0.12);
}

/* ---------- 预览弹窗 ---------- */
.preview-mask {
  position: fixed;
  inset: 0;
  z-index: 100;
  display: grid;
  place-items: center;
  padding: 22px;
  background: rgba(28, 24, 52, 0.32);
  -webkit-backdrop-filter: blur(7px) saturate(1.1);
  backdrop-filter: blur(7px) saturate(1.1);
}

.preview-dialog {
  width: min(820px, 100%);
  max-height: min(88vh, 900px);
  display: flex;
  flex-direction: column;
  border: 1px solid rgba(255, 255, 255, 0.8);
  border-radius: 22px;
  background: #fff;
  box-shadow: 0 30px 80px rgba(31, 24, 66, 0.28), 0 2px 10px rgba(31, 24, 66, 0.09);
  overflow: hidden;
}

.preview-head {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 16px 18px;
  border-bottom: 1px solid var(--line);
  background: linear-gradient(180deg, #ffffff, #f8f7ff);
}

.preview-ext {
  flex-shrink: 0;
}

.preview-title-wrap {
  flex: 1;
  min-width: 0;
}

.preview-title-wrap h2 {
  margin: 0 0 2px;
  font-size: 15px;
  font-weight: 650;
  letter-spacing: -0.01em;
  color: var(--text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.preview-meta {
  margin: 0;
  font-size: 12px;
  color: var(--text-3);
  font-variant-numeric: tabular-nums;
}

.preview-close {
  flex: 0 0 34px;
  width: 34px;
  height: 34px;
  display: grid;
  place-items: center;
  border: 1px solid var(--line);
  border-radius: 10px;
  background: #fff;
  color: var(--text-2);
  cursor: pointer;
  transition: background 0.14s, color 0.14s, border-color 0.14s;
}

.preview-close:hover {
  background: var(--danger-bg);
  border-color: color-mix(in srgb, var(--danger) 28%, transparent);
  color: var(--danger);
}

.preview-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 16px 18px;
  background: var(--paper);
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.preview-state {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  margin: 0;
  padding: 26px 12px;
  font-size: 13px;
  color: var(--text-2);
  text-align: center;
}

.preview-page {
  border: 1px solid var(--line);
  border-radius: 12px;
  background: #fff;
  box-shadow: var(--shadow-1);
  overflow: hidden;
}

.preview-page-head {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 14px;
  border-bottom: 1px solid var(--line);
  background: linear-gradient(180deg, #fdfdff, #f6f5ff);
}

.page-no {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 9px;
  border-radius: 999px;
  background: var(--accent-50);
  border: 1px solid var(--accent-100);
  color: var(--accent-700);
  font-size: 11.5px;
  font-weight: 650;
  font-variant-numeric: tabular-nums;
}

.page-trunc {
  font-size: 11px;
  color: var(--text-3);
}

.page-text {
  margin: 0;
  padding: 12px 14px 14px;
  white-space: pre-wrap;
  word-break: break-word;
  font-family: var(--font-sans);
  font-size: 13.5px;
  line-height: 1.85;
  color: var(--text);
}

.preview-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 11px 18px;
  border-top: 1px solid var(--line);
  background: #fff;
  font-size: 11.5px;
  color: var(--text-3);
}

.preview-foot-hint {
  min-width: 0;
  flex: 1 1 auto;
}

.preview-foot-act {
  display: flex;
  align-items: center;
  gap: 8px;
  flex: 0 0 auto;
}

/* 次要动作（导为 txt）：不抢「导出 Markdown」的视觉重量 */
.btn.ghost {
  background: transparent;
  color: var(--text-2);
  border-color: transparent;
}

.btn.ghost:hover:not(:disabled) {
  background: var(--surface-2);
  color: var(--text);
}

.preview-export-err {
  margin: 0;
  padding: 8px 18px 12px;
  font-size: 12.5px;
  background: #fff;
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

@media (max-width: 760px) {
  .workspace {
    grid-template-columns: 1fr;
  }
  .tree {
    position: static;
  }
  .head {
    flex-direction: column;
  }
  .head-actions {
    width: 100%;
  }
  .head-actions .btn {
    flex: 1;
  }
  .inline-fields {
    flex-direction: column;
  }
  .inline-form {
    flex-direction: column;
    align-items: stretch;
  }
}

/* ================================================================
   学生凭邀请码加入
   ================================================================ */

.join-form {
  display: flex;
  gap: 8px;
  justify-content: center;
  margin: 14px auto 0;
  max-width: 340px;
}

.join-form input {
  flex: 1;
  padding: 8px 12px;
  border: 1px solid var(--line-strong);
  border-radius: 7px;
  background: var(--surface);
  color: var(--text);
  font-size: 14px;
  font-family: inherit;
  letter-spacing: 0.14em;
  text-transform: uppercase;
}

.join-form input:focus {
  outline: none;
  border-color: var(--accent-600);
  box-shadow: 0 0 0 3px rgba(100, 108, 255, 0.14);
}

/* ================================================================
   删除资料
   ================================================================ */

.del-btn {
  padding: 3px 9px;
  border: 1px solid transparent;
  border-radius: 6px;
  background: transparent;
  color: var(--text-2);
  font-size: 12.5px;
  font-family: inherit;
  cursor: pointer;
  transition: color 0.12s, background 0.12s, border-color 0.12s;
}

.del-btn:hover {
  color: var(--danger);
  background: var(--danger-bg);
  border-color: var(--danger);
}

.confirm-mask {
  position: fixed;
  inset: 0;
  z-index: 300;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  background: rgba(24, 22, 40, 0.46);
  backdrop-filter: blur(3px);
}

.confirm-box {
  width: 100%;
  max-width: 420px;
  padding: 22px 24px 18px;
  border: 1px solid var(--line-strong);
  border-radius: var(--r-lg);
  background: var(--surface);
  box-shadow: 0 24px 64px rgba(30, 26, 60, 0.26);
}

.confirm-box h2 {
  margin: 0 0 10px;
  font-size: 17px;
  color: var(--text);
}

.confirm-name {
  margin: 0 0 10px;
  padding: 8px 11px;
  border-radius: 7px;
  background: var(--surface-2);
  font-size: 13.5px;
  color: var(--text);
  word-break: break-all;
}

.confirm-warn {
  margin: 0 0 18px;
  font-size: 13px;
  line-height: 1.7;
  color: var(--text-2);
}

.confirm-warn b {
  color: var(--danger);
}

.confirm-foot {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}
</style>
