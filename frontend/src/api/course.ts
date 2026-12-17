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

/** 学生用邀请码加入课程。 */
export async function joinCourse(courseId: number, inviteCode: string): Promise<void> {
  await request(`/courses/${courseId}/members`, {
    method: 'POST',
    body: { inviteCode },
  })
}

// ---------------- 文件夹 ----------------

export interface FolderNode {
  id: number
  name: string
  parentId: number | null
  /** 物化路径，如 /1/5/12/ */
  path: string
  depth: number
  children?: FolderNode[]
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
