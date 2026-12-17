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
  deleteFolder,
  getCourse,
  listCourses,
  listDocuments,
  listFolders,
  listMembers,
  addMember,
  parentPathOf,
  revectorize,
  selfIdOf,
  updateFolder,
  uploadDocument,
  type CourseBrief,
  type CourseDetail,
  type CourseMember,
  type DocumentItem,
  type FolderNode,
} from '@/api/course'
import { cachedUser, logout, type SessionUser } from '@/api/auth'
import { errorText } from '@/api/http'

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

// ---------------- 新建课程 ----------------
const showCourseForm = ref(false)
const courseForm = ref({ name: '', code: '', term: '2026-2027-1' })
const creatingCourse = ref(false)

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

function goChat(): void {
  router.push({ path: '/chat', query: courseId.value ? { courseId: String(courseId.value) } : {} })
}

function onLogout(): void {
  logout()
  router.push('/login')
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
  try {
    await loadCourses()
    if (courseId.value) await loadCourseData()
  } catch (e) {
    errorMsg.value = errorText(e)
  }
})

onBeforeUnmount(stopPoll)
</script>

<template>
  <div class="kb">
    <header class="topbar">
      <div class="brand">
        <span class="logo">知渡</span>
        <span v-if="me" class="who">
          {{ me.name || me.username }}
          <small>{{ me.role === 'TEACHER' ? '教师' : me.role === 'ADMIN' ? '管理员' : '学生' }}</small>
        </span>
      </div>
      <nav class="nav">
        <button type="button" class="nav-item active">资料库</button>
        <button type="button" class="nav-item" @click="goChat">问答</button>
        <button type="button" class="nav-item" @click="router.push('/review')">复习</button>
        <button type="button" class="nav-item" @click="router.push('/mistake')">错题本</button>
        <button type="button" class="nav-item ghost" @click="onLogout">退出</button>
      </nav>
    </header>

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
      </div>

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
        <p v-else>请老师把课程邀请码发给你，加入后就能看到课程资料。</p>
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
                    v-if="d.vectorStatus === 'FAILED'"
                    type="button"
                    class="link small"
                    @click="retryVector(d)"
                  >
                    重试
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
  </div>
</template>

<style scoped>
.kb {
  min-height: 100vh;
  background: var(--bg);
}

/* ---------- 顶栏 ---------- */
.topbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 0 24px;
  height: 54px;
  border-bottom: 1px solid var(--border);
}

.brand {
  display: flex;
  align-items: center;
  gap: 12px;
}

.logo {
  font-size: 16px;
  font-weight: 700;
  letter-spacing: 0.02em;
}

.who {
  font-size: 12.5px;
  color: var(--muted);
}

.who small {
  margin-left: 4px;
  padding: 1px 6px;
  border-radius: 4px;
  background: color-mix(in srgb, var(--fg) 8%, transparent);
  font-size: 11px;
  color: var(--fg);
}

.nav {
  display: flex;
  align-items: center;
  gap: 4px;
}

.nav-item {
  padding: 6px 11px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--muted);
  font-size: 13.5px;
  cursor: pointer;
}

.nav-item:hover {
  color: var(--fg);
}

.nav-item.active {
  color: var(--fg);
  font-weight: 600;
  background: color-mix(in srgb, var(--fg) 7%, transparent);
}

.nav-item.ghost {
  margin-left: 8px;
  border: 1px solid var(--border);
  color: var(--muted);
}

/* ---------- 主体 ---------- */
.body {
  max-width: 1000px;
  margin: 0 auto;
  padding: 28px 24px 56px;
}

.head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 20px;
}

.head h1 {
  font-size: 24px;
  margin: 0 0 8px;
  letter-spacing: -0.01em;
}

.sub {
  margin: 0;
  max-width: 58ch;
  font-size: 13.5px;
  line-height: 1.7;
  color: var(--muted);
}

.head-actions {
  display: flex;
  gap: 8px;
  flex-shrink: 0;
}

.btn {
  padding: 8px 14px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--bg);
  color: var(--fg);
  font-size: 13px;
  font-weight: 550;
  cursor: pointer;
  font-family: inherit;
}

.btn:hover:not(:disabled) {
  border-color: var(--fg);
}

.btn.primary {
  background: var(--fg);
  border-color: var(--fg);
  color: var(--bg);
}

.btn.primary:hover:not(:disabled) {
  opacity: 0.86;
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
  padding: 14px;
  margin-bottom: 18px;
  border: 1px solid var(--border);
  border-radius: 10px;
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
  color: var(--muted);
}

.inline-fields input {
  padding: 8px 10px;
  border: 1px solid var(--border);
  border-radius: 7px;
  background: var(--bg);
  color: var(--fg);
  font-size: 13px;
  font-family: inherit;
}

.inline-fields input:focus {
  outline: none;
  border-color: var(--fg);
}

/* ---------- 课程条 ---------- */
.course-bar {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
  padding: 10px 14px;
  margin-bottom: 18px;
  border: 1px solid var(--border);
  border-radius: 10px;
  font-size: 13px;
}

.course-pick select {
  padding: 6px 8px;
  border: 1px solid var(--border);
  border-radius: 7px;
  background: var(--bg);
  color: var(--fg);
  font-size: 13.5px;
  font-weight: 600;
  font-family: inherit;
  cursor: pointer;
}

.course-meta {
  color: var(--muted);
}

.invite {
  color: var(--muted);
}

.invite code {
  margin-left: 4px;
  padding: 2px 7px;
  border-radius: 5px;
  background: color-mix(in srgb, var(--fg) 8%, transparent);
  color: var(--fg);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12.5px;
  letter-spacing: 0.04em;
}

/* ---------- 消息 ---------- */
.msg {
  margin: 0 0 14px;
  padding: 10px 13px;
  border-radius: 8px;
  font-size: 13px;
  line-height: 1.6;
}

.msg.error {
  color: #a12b2b;
  background: #fdf2f2;
}

.msg.ok {
  color: #1c7a45;
  background: #eefaf2;
}

@media (prefers-color-scheme: dark) {
  .msg.error {
    color: #ffb4b4;
    background: rgba(255, 100, 100, 0.12);
  }
  .msg.ok {
    color: #8fe0b0;
    background: rgba(60, 200, 120, 0.12);
  }
}

/* ---------- 工作区 ---------- */
.workspace {
  display: grid;
  grid-template-columns: 210px minmax(0, 1fr);
  gap: 22px;
  align-items: start;
}

.tree {
  position: sticky;
  top: 16px;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.tree-root,
.tree-item {
  display: flex;
  align-items: center;
  gap: 7px;
  width: 100%;
  padding: 7px 10px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--fg);
  font-size: 13px;
  font-family: inherit;
  text-align: left;
  cursor: pointer;
}

.tree-root {
  font-weight: 600;
  margin-bottom: 4px;
}

.tree-root small,
.tree-item small {
  margin-left: auto;
  color: var(--muted);
  font-size: 11.5px;
  font-variant-numeric: tabular-nums;
}

.tree-root:hover,
.tree-item:hover {
  background: color-mix(in srgb, var(--fg) 6%, transparent);
}

.tree-root.active,
.tree-item.active {
  background: color-mix(in srgb, var(--fg) 10%, transparent);
  font-weight: 600;
}

.folder-icon {
  display: inline-flex;
  color: var(--muted);
  flex-shrink: 0;
}

.tree-item.active .folder-icon {
  color: var(--fg);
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
  border: 1px solid var(--border);
  border-radius: 4px;
  background: var(--bg);
  color: var(--muted);
  font-size: 10.5px;
  font-family: inherit;
  line-height: 1;
  cursor: pointer;
}

.folder-ops button:hover {
  border-color: var(--fg);
  color: var(--fg);
}

.folder-ops button.danger:hover {
  border-color: #c0392b;
  color: #c0392b;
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
  border: 1px solid var(--fg);
  border-radius: 5px;
  background: var(--bg);
  color: var(--fg);
  font-size: 12.5px;
  font-family: inherit;
}

.folder-rename button,
.folder-move button {
  flex-shrink: 0;
  padding: 3px 7px;
  border: 1px solid var(--border);
  border-radius: 5px;
  background: var(--bg);
  color: var(--fg);
  font-size: 11.5px;
  font-family: inherit;
  cursor: pointer;
}

.folder-rename button[type='submit'],
.folder-move button:first-of-type {
  border-color: var(--fg);
  background: var(--fg);
  color: var(--bg);
}

.folder-move .move-label {
  flex-shrink: 0;
  font-size: 11.5px;
  color: var(--muted);
}

.folder-move select {
  flex: 1;
  min-width: 0;
  padding: 3px 5px;
  border: 1px solid var(--border);
  border-radius: 5px;
  background: var(--bg);
  color: var(--fg);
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
  border: 1px solid var(--border);
  border-radius: 10px;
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
  border: 1px solid var(--border);
  border-radius: 20px;
  font-size: 12.5px;
}

.member-role {
  padding: 0 6px;
  border-radius: 4px;
  font-size: 10.5px;
  background: color-mix(in srgb, var(--fg) 8%, transparent);
  color: var(--muted);
}

.member-role.teacher {
  background: color-mix(in srgb, #2f6fb5 13%, transparent);
  color: #26578c;
}

.members-hint {
  margin: 0;
  font-size: 12.5px;
  color: var(--muted);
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
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg);
  color: var(--fg);
  font-size: 12.5px;
  font-family: inherit;
}

.member-add select {
  padding: 5px 7px;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg);
  color: var(--fg);
  font-size: 12.5px;
  font-family: inherit;
}

.tree-empty {
  margin: 4px 0 8px;
  padding: 0 10px;
  font-size: 12.5px;
  color: var(--muted);
}

.tree-add {
  margin-top: 8px;
  padding: 6px 10px;
  border: 1px dashed var(--border);
  border-radius: 7px;
  background: transparent;
  color: var(--muted);
  font-size: 12.5px;
  font-family: inherit;
  text-align: left;
  cursor: pointer;
}

.tree-add:hover {
  border-color: var(--fg);
  color: var(--fg);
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
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--bg);
  color: var(--fg);
  font-size: 12.5px;
  font-family: inherit;
}

.folder-form input:focus {
  outline: none;
  border-color: var(--fg);
}

.folder-form button {
  padding: 6px 10px;
  border: 0;
  border-radius: 6px;
  background: var(--fg);
  color: var(--bg);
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
  color: var(--muted);
  font-family: inherit;
  font-size: 12.5px;
  cursor: pointer;
}

.crumb:last-child {
  color: var(--fg);
  font-weight: 600;
}

.crumb:hover {
  color: var(--fg);
}

.sep {
  color: var(--muted);
  opacity: 0.6;
}

.dropzone {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 6px;
  padding: 22px 16px;
  margin-bottom: 14px;
  border: 1px dashed var(--border);
  border-radius: 10px;
  text-align: center;
  transition: border-color 0.15s, background 0.15s;
}

.dropzone.dragging {
  border-color: var(--fg);
  background: color-mix(in srgb, var(--fg) 4%, transparent);
}

.dropzone.busy {
  border-style: solid;
}

.drop-text {
  font-size: 13.5px;
  color: var(--fg);
}

.drop-hint {
  font-size: 12px;
  color: var(--muted);
}

.link {
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--fg);
  font-size: inherit;
  font-family: inherit;
  text-decoration: underline;
  text-underline-offset: 3px;
  cursor: pointer;
}

.link.small {
  font-size: 12px;
  color: var(--muted);
}

.link:hover {
  color: var(--fg);
}

.spinner {
  width: 14px;
  height: 14px;
  border: 2px solid var(--border);
  border-top-color: var(--fg);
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
  border: 1px solid var(--border);
  border-radius: 10px;
  text-align: center;
  font-size: 13.5px;
  color: var(--muted);
}

.doc-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.doc {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 14px;
  border: 1px solid var(--border);
  border-radius: 9px;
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
  width: 34px;
  height: 34px;
  border-radius: 7px;
  background: color-mix(in srgb, var(--fg) 7%, transparent);
  color: var(--muted);
  font-size: 9.5px;
  font-weight: 700;
  letter-spacing: 0.03em;
  text-transform: uppercase;
  flex-shrink: 0;
}

.doc-info {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
}

.doc-name {
  font-size: 13.5px;
  font-weight: 550;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.doc-meta {
  font-size: 12px;
  color: var(--muted);
  font-variant-numeric: tabular-nums;
}

.doc-status {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.badge {
  padding: 3px 9px;
  border-radius: 20px;
  font-size: 11.5px;
  font-weight: 550;
  color: var(--muted);
  background: color-mix(in srgb, var(--fg) 7%, transparent);
  white-space: nowrap;
}

.badge.ok {
  color: #1c7a45;
  background: #eefaf2;
}

.badge.warn {
  color: #8a5a12;
  background: #fdf6e8;
}

.badge.bad {
  color: #a12b2b;
  background: #fdf2f2;
}

@media (prefers-color-scheme: dark) {
  .badge.ok {
    color: #8fe0b0;
    background: rgba(60, 200, 120, 0.12);
  }
  .badge.warn {
    color: #e8c27a;
    background: rgba(220, 160, 60, 0.12);
  }
  .badge.bad {
    color: #ffb4b4;
    background: rgba(255, 100, 100, 0.12);
  }
}

.hint-line {
  margin: 12px 0 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--muted);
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
</style>
