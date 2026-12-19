package com.zhidu.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import com.zhidu.common.GlobalExceptionHandler;
import com.zhidu.entity.ChunkEntity;
import com.zhidu.entity.DocumentEntity;
import com.zhidu.repository.ChunkRepository;
import com.zhidu.repository.CourseMemberRepository;
import com.zhidu.repository.DocumentRepository;
import com.zhidu.repository.FolderRepository;
import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.course.AuthzService;
import com.zhidu.service.export.DocumentExportService;
import com.zhidu.service.parse.DocumentIngestService;
import com.zhidu.service.parse.ParseService;
import com.zhidu.service.task.VectorizeJob;

/**
 * 导出接口：响应头是否正确、权限是否与预览同口径。
 *
 * <p>特别锁住两点：
 * <ol>
 *   <li>{@code Content-Disposition} 带 RFC 5987 编码（否则中文文件名乱码）</li>
 *   <li>导出不能比预览更宽松——两个接口共用 {@code requireReadable}，
 *       而它现在调的是 <b>真的</b> {@link AuthzService#canReadDocument}，
 *       只 mock 掉成员查询。判定逻辑本身跑真代码，
 *       任何一处被改松，这里会红</li>
 * </ol>
 */
class DocumentExportControllerTest {

    private final DocumentRepository docRepo = mock(DocumentRepository.class);
    private final ChunkRepository chunkRepo = mock(ChunkRepository.class);
    private final CourseMemberRepository memberRepo = mock(CourseMemberRepository.class);
    /** 真实现 + 只把成员查询换成桩，保证权限语义跑的是生产代码。 */
    private final AuthzService authz =
            new AuthzService(memberRepo, mock(FolderRepository.class));
    private final DocumentController controller = new DocumentController(
            mock(DocumentIngestService.class), docRepo, chunkRepo,
            mock(ParseService.class), mock(VectorizeJob.class), authz,
            new DocumentExportService(),
            new com.zhidu.service.storage.FileStorageService(System.getProperty("java.io.tmpdir") + "/zhidu-test-files"),
            new com.zhidu.service.storage.FilePreviewService(new com.zhidu.service.storage.FileStorageService(System.getProperty("java.io.tmpdir") + "/zhidu-test-files")));

    @AfterEach
    void clearUser() {
        CurrentUser.clear();
    }

    private static DocumentEntity doc(long id, long ownerId, Long courseId,
                                      DocumentEntity.Scope scope) {
        DocumentEntity d = new DocumentEntity();
        d.setId(id);
        d.setName("第3章 死锁.pptx");
        d.setExt("pptx");
        d.setOwnerId(ownerId);
        d.setCourseId(courseId);
        d.setScope(scope);
        return d;
    }

    private static ChunkEntity chunk(int page, int idx, String text) {
        ChunkEntity c = new ChunkEntity();
        c.setPageNo(page);
        c.setChunkIndex(idx);
        c.setText(text);
        return c;
    }

    private void member() {
        CurrentUser.set(new CurrentUser.Principal(2L, "student01", "STUDENT", "同学A"));
    }

    /** 让 courseId 的成员判定返回 true（走真的 AuthzService，只桩掉仓储）。 */
    private void join(long courseId, long userId) {
        when(memberRepo.existsByCourseIdAndUserId(courseId, userId)).thenReturn(true);
    }

    /** 明确断言「不是成员」：默认 mock 返回 false，这里写出来是为了可读。 */
    private void apart(long courseId, long userId) {
        when(memberRepo.existsByCourseIdAndUserId(courseId, userId)).thenReturn(false);
    }

    @Test
    @DisplayName("成员导出：200 + 附件头 + Markdown 正文，文件名是中文原名去扩展名")
    void exportAsMember() {
        member();
        when(docRepo.findById(9L)).thenReturn(Optional.of(doc(9L, 1L, 1L, DocumentEntity.Scope.COURSE)));
        join(1L, 2L);
        when(chunkRepo.findByDocumentIdOrderByPageNoAscChunkIndexAsc(9L))
                .thenReturn(List.of(chunk(93, 0, "死锁的定义"), chunk(93, 1, "四个必要条件")));

        ResponseEntity<byte[]> res = controller.export(9L, "markdown");

        assertEquals(200, res.getStatusCode().value());
        assertTrue(res.getHeaders().getFirst("Content-Type").startsWith("text/markdown"));
        String cd = res.getHeaders().getFirst("Content-Disposition");
        assertTrue(cd.startsWith("attachment;"), "必须是下载而不是内联展示");
        assertTrue(cd.contains("filename*=UTF-8''"), "中文名必须走 RFC 5987");
        assertEquals("no-store", res.getHeaders().getFirst("Cache-Control"));

        String body = new String(res.getBody(), StandardCharsets.UTF_8);
        assertTrue(body.contains("## 第 93 页"));
        assertTrue(body.contains("死锁的定义\n四个必要条件"));
    }

    @Test
    @DisplayName("format=txt 时 Content-Type 与扩展名都跟着变")
    void exportAsText() {
        member();
        when(docRepo.findById(9L)).thenReturn(Optional.of(doc(9L, 1L, 1L, DocumentEntity.Scope.COURSE)));
        join(1L, 2L);
        when(chunkRepo.findByDocumentIdOrderByPageNoAscChunkIndexAsc(9L))
                .thenReturn(List.of(chunk(1, 0, "x")));

        ResponseEntity<byte[]> res = controller.export(9L, "txt");

        assertTrue(res.getHeaders().getFirst("Content-Type").startsWith("text/plain"));
        String cd = res.getHeaders().getFirst("Content-Disposition");
        assertEquals(".txt", cd.substring(cd.length() - 4));
    }

    @Test
    @DisplayName("format 不传默认 markdown（前端只点一个按钮）")
    void defaultFormatIsMarkdown() {
        member();
        when(docRepo.findById(9L)).thenReturn(Optional.of(doc(9L, 1L, 1L, DocumentEntity.Scope.COURSE)));
        join(1L, 2L);
        when(chunkRepo.findByDocumentIdOrderByPageNoAscChunkIndexAsc(9L))
                .thenReturn(List.of(chunk(1, 0, "x")));

        ResponseEntity<byte[]> res = controller.export(9L, null);
        assertTrue(res.getHeaders().getFirst("Content-Type").startsWith("text/markdown"));
    }

    @Test
    @DisplayName("非成员导出 → 403，与预览同口径（不会因为换个接口就放行）")
    void nonMemberForbidden() {
        CurrentUser.set(new CurrentUser.Principal(3L, "outsider", "STUDENT", "路人"));
        when(docRepo.findById(9L)).thenReturn(Optional.of(doc(9L, 1L, 1L, DocumentEntity.Scope.COURSE)));
        apart(1L, 3L);

        assertThrows(CurrentUser.ForbiddenException.class, () -> controller.export(9L, null));
    }

    @Test
    @DisplayName("未登录 → 401（不是 403），前端才知道要跳登录页")
    void anonymousGetsUnauthorized() {
        when(docRepo.findById(9L)).thenReturn(Optional.of(doc(9L, 1L, 1L, DocumentEntity.Scope.COURSE)));
        assertThrows(CurrentUser.UnauthorizedException.class, () -> controller.export(9L, null));
    }

    @Test
    @DisplayName("文档不存在 → 404 NotFoundException（由全局处理器转信封）")
    void notFound() {
        member();
        when(docRepo.findById(404L)).thenReturn(Optional.empty());
        assertThrows(GlobalExceptionHandler.NotFoundException.class,
                () -> controller.export(404L, null));
    }

    @Test
    @DisplayName("PERSONAL 资料：只有上传者能导出，其他成员也不行")
    void personalScopeOnlyOwner() {
        when(docRepo.findById(11L)).thenReturn(
                Optional.of(doc(11L, 1L, 1L, DocumentEntity.Scope.PERSONAL)));
        when(chunkRepo.findByDocumentIdOrderByPageNoAscChunkIndexAsc(11L))
                .thenReturn(List.of(chunk(1, 0, "私密内容")));

        // 同课程的学生（不是上传者）不能导
        CurrentUser.set(new CurrentUser.Principal(2L, "student01", "STUDENT", "同学A"));
        join(1L, 2L);
        assertThrows(CurrentUser.ForbiddenException.class, () -> controller.export(11L, null));

        // 上传者本人可以
        CurrentUser.set(new CurrentUser.Principal(1L, "teacher01", "TEACHER", "张老师"));
        assertEquals(200, controller.export(11L, null).getStatusCode().value());
    }

    @Test
    @DisplayName("空文档导出：200 且正文含说明，不是空文件")
    void emptyDocumentStillDownloads() {
        member();
        when(docRepo.findById(12L)).thenReturn(Optional.of(doc(12L, 1L, 1L, DocumentEntity.Scope.COURSE)));
        join(1L, 2L);
        when(chunkRepo.findByDocumentIdOrderByPageNoAscChunkIndexAsc(12L)).thenReturn(List.of());

        ResponseEntity<byte[]> res = controller.export(12L, null);
        assertEquals(200, res.getStatusCode().value());
        assertTrue(new String(res.getBody(), StandardCharsets.UTF_8).contains("暂无解析文本"));
    }
}
