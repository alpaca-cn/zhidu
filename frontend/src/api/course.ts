/**
 * 课程 / 文件夹 / 文档 接口。契约 §3.2–3.4。
 *
 * 资料库页的数据层：课程列表、文件夹树、文档列表、上传。
 */
import { download, request, upload } from './http'
import { md5File } from '@/utils/md5'

// ---------------- 课程 ----------------

export interface CourseBrief {
  id: number
  name: string
  code: string
  term: string
  /** 我在该课程中的角色：TEACHER / STUDENT */
  role: string
  teacherName: string
  memberCount: number
}

export interface CourseDetail {
  id: number
  name: string
  code: string
  term: string
  teacherName: string
  memberCount: number
  documentCount: number
  /** 只有教师能看到邀请码，学生为 null */
  inviteCode: string | null
  description: string
}

export async function listCourses(): Promise<CourseBrief[]> {
  const data = await request<{ items: CourseBrief[]; total: number }>('/courses')
  return data.items || []
}

export async function getCourse(id: number): Promise<CourseDetail> {
  return request<CourseDetail>(`/courses/${id}`)
}

export async function createCourse(params: {
  name: string
  code: string
  term?: string
  description?: string
}): Promise<{ courseId: number; inviteCode: string }> {
  return request('/courses', { method: 'POST', body: params })
}

/** 学生用邀请码加入课程（需知道 courseId）。 */
export async function joinCourse(courseId: number, inviteCode: string): Promise<void> {
  await request(`/courses/${courseId}/members`, {
    method: 'POST',
    body: { inviteCode },
  })
}

/**
 * 仅凭邀请码加入课程。
 *
 * 与 {@link joinCourse} 的区别：**不需要知道 courseId**。
 * 学生手里只有老师给的 6 位码，不知道课程 ID——所以"输入邀请码加入"
 * 这个功能必须走这条接口，否则前端得先猜一个 id 才能提交。
 */
export async function joinByInviteCode(
  inviteCode: string,
): Promise<{ courseId: number; name: string }> {
  return request('/courses/join', {
    method: 'POST',
    body: { inviteCode },
  })
}

// ---------------- 文件夹 ----------------

/**
 * 文件夹树节点。
 *
 * 字段严格对齐 FolderController.toView()：只有 id/name/path/depth/children，
 * **没有 parentId**。要算父级关系只能用 path 切（物化路径的首尾都带斜杠，
 * 所以 /1/5/12/ 的父级是 /1/5/）。
 */
export interface FolderNode {
  id: number
  name: string
  /** 物化路径，首尾都带斜杠，如 /1/5/12/ */
  path: string
  depth: number
  children?: FolderNode[]
}

/**
 * 从物化路径推出父级路径。
 *
 * `/1/5/12/` → `/1/5/`；`/5/` → `/`（根）。
 * 末尾斜杠必须先去掉再找上一个斜杠，否则会得到自己。
 */
export function parentPathOf(path: string): string {
  const p = path.endsWith('/') ? path.slice(0, -1) : path
  const idx = p.lastIndexOf('/')
  return idx <= 0 ? '/' : p.slice(0, idx + 1)
}

/** 从物化路径里取最后一段的 id（即节点自身 id）。 */
export function selfIdOf(path: string): number | null {
  const p = path.endsWith('/') ? path.slice(0, -1) : path
  const idx = p.lastIndexOf('/')
  const seg = p.slice(idx + 1)
  const n = Number(seg)
  return Number.isFinite(n) && n > 0 ? n : null
}

export async function listFolders(courseId: number): Promise<FolderNode[]> {
  const data = await request<{ tree: FolderNode[] }>('/folders', {
    query: { courseId, ownerType: 'COURSE' },
  })
  return data.tree || []
}

export async function createFolder(params: {
  courseId: number
  parentId?: number | null
  name: string
}): Promise<{ folderId: number; path: string }> {
  return request('/folders', {
    method: 'POST',
    body: { ownerType: 'COURSE', ...params },
  })
}

/**
 * 重命名 / 移动文件夹（部分更新）。
 *
 * 两个字段都是可选的，但语义上要分清：
 *   - 不传 parentId：位置不变，只改名
 *   - 显式传 parentId: null：移到根级
 *   - 传 parentId: 5：移到 5 号文件夹下
 *
 * 后端用 containsKey 判断，所以「传 null」和「不传」是两种意图，
 * 这里必须用 undefined 表示"不传"，不能传 null —— 传 null 会变成"移到根"。
 */
export async function updateFolder(
  folderId: number,
  params: { name?: string; parentId?: number | null },
): Promise<{ folderId: number; path: string; name: string }> {
  const body: Record<string, unknown> = {}
  if (params.name !== undefined) body.name = params.name
  if ('parentId' in params) body.parentId = params.parentId
  return request(`/folders/${folderId}`, { method: 'PATCH', body })
}

/**
 * 删除文件夹。
 *
 * **不会删文档**：后端把受影响的文档 folderId 置空（移到根），
 * 返回里告诉你影响了多少份。资料是原始材料，不能因为删目录就丢。
 */
export async function deleteFolder(
  folderId: number,
): Promise<{ ok: boolean; deletedFolders: number; movedDocuments: number }> {
  return request(`/folders/${folderId}`, { method: 'DELETE' })
}

// ---------------- 成员 ----------------

export interface CourseMember {
  userId: number
  name: string
  /** TEACHER / STUDENT */
  role: string
}

export async function listMembers(courseId: number): Promise<CourseMember[]> {
  const data = await request<{ items: CourseMember[]; total: number }>(
    `/courses/${courseId}/members`,
  )
  return data.items || []
}

/**
 * 教师按用户名添加成员。
 *
 * 注意这个接口和「学生用邀请码自助加入」是同一个路径，
 * 靠请求体区分：传 username 走教师添加，传 inviteCode 走自助加入。
 */
export async function addMember(
  courseId: number,
  username: string,
  role: 'TEACHER' | 'STUDENT' = 'STUDENT',
): Promise<{ ok: boolean; userId: number }> {
  return request(`/courses/${courseId}/members`, {
    method: 'POST',
    body: { username, role },
  })
}

/** 权限自检。前端路由/按钮显隐用，真正的拦截在后端。 */
export async function checkAccess(
  courseId: number,
): Promise<{ courseId: number; member: boolean; teacher: boolean; canManageMaterials: boolean }> {
  return request(`/courses/${courseId}/access`)
}

/**
 * 改课程名 / 描述 / 学期（教师）。
 *
 * 只传要改的字段：后端按「null = 不修改」处理，
 * 所以改名字时不要把没填的学期一起发过去，否则会被清空。
 */
export async function updateCourse(
  courseId: number,
  patch: { name?: string; description?: string; term?: string },
): Promise<{ id: number; name: string; term: string; description: string }> {
  return request(`/courses/${courseId}`, { method: 'PATCH', body: patch })
}

/**
 * 删课程（教师）。
 *
 * force=false 时课程里还有资料会被后端拒绝（409），
 * 错误信息里带资料份数——这是有意的摩擦，删课不可逆。
 */
export async function deleteCourse(courseId: number, force = false): Promise<void> {
  await request(`/courses/${courseId}`, { method: 'DELETE', query: { force } })
}

/**
 * 移除成员 / 退课。
 *
 * 不传 userId 表示自己退课（走后端的 `/members/me`）；
 * 传了就是教师踢人。教师不能退出自己教的课，后端会拒。
 */
export async function removeMember(courseId: number, userId?: number): Promise<void> {
  const target = userId === undefined ? 'me' : String(userId)
  await request(`/courses/${courseId}/members/${target}`, { method: 'DELETE' })
}

// ---------------- 学情（教师端） ----------------

export interface WeakPoint {
  knowledgePoint: string
  /** 0–1 的展示掌握度：自评归一后按错题次数打折 */
  masteryScore: number
  /** 0–1 的原始自评（未打折），用于对照 */
  selfMastery?: number
  wrongCount?: number
  studentCount?: number
}

export interface StudentStats {
  studentId: number
  name: string
  /** 0–100 综合分 */
  score: number
  knowledgePoints: number
  reviewedPoints: number
  /** 0–1；没答过题时为 null */
  quizAccuracy: number | null
  quizTotal: number
  wrongTotal: number
  weakPoints: WeakPoint[]
  note: string
}

export interface CourseStats {
  courseId: number
  studentCount: number
  /** 没有学情数据时为 null（不是 0） */
  avgScore: number | null
  weakPoints: WeakPoint[]
  students: StudentStats[]
  note: string
}

/**
 * 班级学情。仅课程教师 / 管理员可读——学情是别人的学习数据。
 *
 * 分数不是 mastery 平均值：mastery 是 0–3 自评，
 * 后端按「自评 0.3 + 答题正确率 0.5 + 错题密度 0.2」加权，
 * 并在 note 里说明依据。
 */
export async function getCourseStats(courseId: number): Promise<CourseStats> {
  return request<CourseStats>(`/courses/${courseId}/stats`)
}

// ---------------- 文档 ----------------

  export interface DocumentItem {
    id: number
    name: string
    ext: string
    sizeBytes: number
    courseId: number
    folderId: number
    scope: string
    /** PARSED / FAILED 等 */
    status: string
    /** PENDING / PROCESSING / COMPLETED / FAILED */
    vectorStatus: string
    chunkCount: number
    errorMsg: string
    createdAt: string
    /** 是否保存了原文件（可看 PDF 原文件预览） */
    hasFile?: boolean
    /** 文件 MD5，文件列表展示用 */
    fileMd5?: string
    /** 上传者 id */
    ownerId?: number
  }

export interface UploadResult {
  documentId: number
  fileName: string
  format: string
  pageCount: number
  chunkCount: number
  vectorStatus: string
  elapsedMs: number
  /** 本次上传从断点续传时跳过的分片数（仅前端补充，后端不返回） */
  resumedChunks?: number
}

/** 分片上传进度（页面展示用）：hashing 校验文件 → uploading 传分片 → merging 合并解析。 */
export interface UploadProgress {
  phase: 'hashing' | 'uploading' | 'merging'
  /** 0–100；hashing 阶段是文件校验进度，uploading 阶段是已上传字节占比 */
  percent: number
  uploadedChunks: number
  totalChunks: number
  totalSize: number
  /** init 返回的已上传分片数（>0 表示本次从断点继续） */
  resumedChunks: number
}

interface ChunkInitResponse {
  uploadId: string
  fileName: string
  totalSize: number
  chunkSize: number
  totalChunks: number
  uploadedChunks: number[]
  uploadedCount: number
  uploadedBytes: number
  progress: number
}

interface ChunkUploadResponse {
  uploadedChunks: number[]
  uploadedCount: number
  uploadedBytes: number
  progress: number
  totalChunks: number
}

export async function listDocuments(courseId: number): Promise<DocumentItem[]> {
  const data = await request<{ items: DocumentItem[]; total: number }>(
    `/courses/${courseId}/documents`,
  )
  return data.items || []
}

export async function getDocument(id: number): Promise<DocumentItem> {
  return request<DocumentItem>(`/documents/${id}`)
}

/**
 * 上传并入库：分片上传 + 断点续传。
 *
 * 流程与后端契约：
 *   1. 浏览器按 4MB 切片算整文件 MD5（md5File，增量，不占大内存）
 *   2. POST /uploads/init → 拿到服务端 chunkSize（2MB）、总片数、已上传分片
 *   3. 对未上传分片以 3 并发上传，单片失败自动重试 3 次；已传分片直接跳过
 *   4. POST /uploads/{md5}/merge → 后端校验整文件 MD5 后复用原入库链路（解析、切片、向量化）
 *
 * 失败（断网/关页面）后：分片与进度会保留在服务端 24 小时；
 * 点击“继续上传”或重新选择同一个文件，init 会返回已上传分片并从断点继续。
 */
export async function uploadDocument(
  file: File,
  courseId: number | null,
  folderId?: number | null,
  options: { onProgress?: (p: UploadProgress) => void } = {},
): Promise<UploadResult> {
  const report = options.onProgress
  const totalSize = file.size
  const base = { totalSize, uploadedChunks: 0, totalChunks: 0, resumedChunks: 0 }
  report?.({ ...base, phase: 'hashing', percent: 0 })
  const fileMd5 = await md5File(file, (percent) => {
    report?.({ ...base, phase: 'hashing', percent })
  })
  if (totalSize <= 0) throw new Error('文件为空，无法上传')

  const init = await request<ChunkInitResponse>('/uploads/init', {
    method: 'POST',
    body: { fileMd5, fileName: file.name, totalSize },
  })
  const { uploadId, chunkSize, totalChunks } = init
  const uploaded = new Set<number>(init.uploadedChunks || [])
  const resumedChunks = uploaded.size
  const chunkLength = (index: number): number => Math.min(chunkSize, totalSize - index * chunkSize)
  const uploadedBytes = (): number => Array.from(uploaded).reduce((sum, i) => sum + chunkLength(i), 0)
  const emitUploading = (): void => {
    report?.({
      phase: 'uploading',
      percent: Math.min(100, Math.round((uploadedBytes() / totalSize) * 100)),
      uploadedChunks: uploaded.size,
      totalChunks,
      totalSize,
      resumedChunks,
    })
  }
  emitUploading()

  const pending: number[] = []
  for (let i = 0; i < totalChunks; i++) {
    if (!uploaded.has(i)) pending.push(i)
  }
  let cursor = 0
  let fatal: unknown = null
  const worker = async (): Promise<void> => {
    while (fatal === null) {
      const index = pending[cursor++]
      if (index === undefined) return
      const start = index * chunkSize
      const blob = file.slice(start, Math.min(start + chunkSize, totalSize))
      let attempt = 0
      while (true) {
        attempt += 1
        try {
          const res = await upload<ChunkUploadResponse>(`/uploads/${uploadId}/chunks`, blob, { index })
          for (const i of res.uploadedChunks || [index]) uploaded.add(i)
          emitUploading()
          break
        } catch (e) {
          if (attempt >= 3) {
            fatal = e
            return
          }
          await new Promise((resolve) => window.setTimeout(resolve, 500 * attempt))
        }
      }
    }
  }
  if (pending.length > 0) {
    const workers = Array.from({ length: Math.min(3, pending.length) }, () => worker())
    await Promise.all(workers)
  }
  if (fatal !== null) throw fatal
  if (uploaded.size < totalChunks) {
    throw new Error(`还有 ${totalChunks - uploaded.size} 个分片未上传完成，请重试`)
  }

  report?.({
    phase: 'merging',
    percent: 100,
    uploadedChunks: totalChunks,
    totalChunks,
    totalSize,
    resumedChunks,
  })
  const body: Record<string, unknown> = {}
  if (courseId != null) {
    body.courseId = courseId
    body.scope = 'COURSE'
  }
  if (folderId != null) body.folderId = folderId
  const result = await request<UploadResult>(`/uploads/${uploadId}/merge`, { method: 'POST', body })
  return { ...result, resumedChunks }
}

  /** 我可见的全部资料（跨课程 + 个人资料 + 公开资料），资料库文件列表用。 */
  export async function listMyDocuments(): Promise<DocumentItem[]> {
    const data = await request<{ items: DocumentItem[]; total: number }>('/documents')
    return data.items || []
  }

  /** 原文件 PDF 预览地址（带鉴权，前端用 fetch 取 blob 后交 pdf.js 渲染）。 */
  export function filePreviewUrl(id: number): string {
    return `/api/v1/documents/${id}/file-preview`
  }

  /** 原文件下载（保留原始格式）。 */
  export async function downloadOriginal(id: number): Promise<{ fileName: string }> {
    return download(`/documents/${id}/file`)
  }

/** 手动重试向量化。 */
export async function revectorize(documentId: number): Promise<void> {
  await request(`/documents/${documentId}/vectorization`, { method: 'POST' })
}

export async function deleteDocument(id: number): Promise<void> {
  await request(`/documents/${id}`, { method: 'DELETE' })
}

// ---------------- 文件预览 ----------------

export interface PreviewPage {
  pageNo: number
  text: string
  truncated: boolean
}

export interface DocumentPreview {
  documentId: number
  name: string
  ext: string
  pageCount: number
  chunkCount: number
  pages: PreviewPage[]
}

/**
 * 按页取解析后的原文（知识库文件预览）。
 *
 * 后端从 chunks 按 pageNo 聚合，与问答引用同一套页码；
 * 权限口径与资料列表一致（课程成员 / 上传者 / 公开 / 管理员）。
 */
export async function previewDocument(id: number): Promise<DocumentPreview> {
  return request<DocumentPreview>(`/documents/${id}/preview`)
}

/** 导出格式。markdown 保留分页标题，txt 是裸文本。 */
export type ExportFormat = 'markdown' | 'txt'

/**
 * 导出解析后的原文并触发浏览器下载。
 *
 * <p>导的不是原文件（pptx/pdf 没有持久化原始二进制），而是"能被检索到的那部分内容"——
 * 用户拿到的其实是他真正用得上的东西：可复制、可粘进别的工具、可二次加工。
 *
 * <p>权限与预览一致：能看的人才能导出，后端共用同一处判定。
 */
export async function exportDocument(
  id: number,
  format: ExportFormat = 'markdown',
): Promise<{ fileName: string }> {
  return download(`/documents/${id}/export`, { format })
}
