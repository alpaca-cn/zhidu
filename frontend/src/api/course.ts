/**
 * 课程 / 文件夹 / 文档 接口。契约 §3.2–3.4。
 *
 * 资料库页的数据层：课程列表、文件夹树、文档列表、上传。
 */
import { request, upload } from './http'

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
}

export interface UploadResult {
  documentId: number
  fileName: string
  format: string
  pageCount: number
  chunkCount: number
  vectorStatus: string
  elapsedMs: number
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

/** 上传并入库。同步完成解析与切片，向量化异步进行。 */
export async function uploadDocument(
  file: File,
  courseId: number,
  folderId?: number | null,
): Promise<UploadResult> {
  return upload<UploadResult>('/documents', file, {
    courseId,
    folderId: folderId ?? undefined,
    scope: 'COURSE',
  })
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
