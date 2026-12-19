package com.zhidu.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.zhidu.common.ApiResponse;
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
 * 文档预览接口：按页聚合文本 + 权限口径。
 *
 * <p>用 Mockito 直接驱动 Controller，不依赖数据库：
 * 这个接口的价值全在「页序对不对、同页多切片有没有拼起来、非成员是否 403」，
 * 这些都应该在毫秒级单测里锁住。
 *
 * <p>权限判定走<b>真的</b> {@link AuthzService}（只桩掉成员关系仓储），
 * 这样 PERSONAL 失效这类问题才会被测出来——把 AuthzService 整个 mock 掉的话，
 * 无论生产代码怎么改，测试都只会老老实实复述 mock 的返回值。
 */
class DocumentPreviewTest {

    private final DocumentRepository docRepo = mock(DocumentRepository.class);
    private final ChunkRepository chunkRepo = mock(ChunkRepository.class);
    private final CourseMemberRepository memberRepo = mock(CourseMemberRepository.class);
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

    private void join(long courseId, long userId) {
        when(memberRepo.existsByCourseIdAndUserId(courseId, userId)).thenReturn(true);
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

    @Test
    @DisplayName("同一页的多个切片拼成一页，页序按 pageNo 递增，文本不丢")
    @SuppressWarnings("unchecked")
    void previewAggregatesChunksByPage() {
        CurrentUser.set(new CurrentUser.Principal(2L, "student01", "STUDENT", "同学A"));
        when(docRepo.findById(9L)).thenReturn(Optional.of(doc(9L, 1L, 1L, DocumentEntity.Scope.COURSE)));
        join(1L, 2L);
        ChunkEntity noPage = chunk(0, 0, "无页码片段");
        noPage.setPageNo(null);
        when(chunkRepo.findByDocumentIdOrderByPageNoAscChunkIndexAsc(9L)).thenReturn(List.of(
                chunk(93, 0, "死锁的定义"),
                chunk(93, 1, "四个必要条件"),
                chunk(118, 0, "银行家算法"),
                noPage));

        ApiResponse<Map<String, Object>> res = controller.preview(9L);
        assertEquals("OK", res.code());
        Map<String, Object> data = res.data();
        assertEquals(3, data.get("pageCount"));
        assertEquals(4, data.get("chunkCount"));

        List<Map<String, Object>> pages = (List<Map<String, Object>>) data.get("pages");
        assertEquals(3, pages.size());
        assertEquals(93, pages.get(0).get("pageNo"));
        assertEquals("死锁的定义\n四个必要条件", pages.get(0).get("text"));
        assertEquals(118, pages.get(1).get("pageNo"));
        assertEquals("银行家算法", pages.get(1).get("text"));
        // pageNo 缺失兜底成第 1 页
        assertEquals(1, pages.get(2).get("pageNo"));
        assertEquals(false, pages.get(0).get("truncated"));
    }

    @Test
    @DisplayName("非课程成员且非上传者 → 403，不泄露切片内容")
    void nonMemberForbidden() {
        CurrentUser.set(new CurrentUser.Principal(3L, "outsider", "STUDENT", "路人"));
        when(docRepo.findById(9L)).thenReturn(Optional.of(doc(9L, 1L, 1L, DocumentEntity.Scope.COURSE)));
        // 默认 mock 即 false：3 号不是成员

        assertThrows(CurrentUser.ForbiddenException.class, () -> controller.preview(9L));
    }

    @Test
    @DisplayName("上传者本人 / PUBLIC / ADMIN 可以预览")
    void ownerPublicAdminAllowed() {
        when(chunkRepo.findByDocumentIdOrderByPageNoAscChunkIndexAsc(anyLong()))
                .thenReturn(List.of(chunk(1, 0, "x")));

        // 上传者本人（即便已不是成员）
        CurrentUser.set(new CurrentUser.Principal(1L, "teacher01", "TEACHER", "张老师"));
        when(docRepo.findById(9L)).thenReturn(Optional.of(doc(9L, 1L, 1L, DocumentEntity.Scope.COURSE)));
        // 1 号已退课：默认 mock 即 false
        assertEquals("OK", controller.preview(9L).code());

        // PUBLIC
        CurrentUser.set(new CurrentUser.Principal(5L, "anyone", "STUDENT", "任何学生"));
        when(docRepo.findById(10L)).thenReturn(Optional.of(doc(10L, 1L, 1L, DocumentEntity.Scope.PUBLIC)));
        assertEquals("OK", controller.preview(10L).code());

        // ADMIN
        CurrentUser.set(new CurrentUser.Principal(9L, "admin", "ADMIN", "管理员"));
        assertEquals("OK", controller.preview(9L).code());
    }

    @Test
    @DisplayName("文档不存在返回 NOT_FOUND")
    void notFound() {
        CurrentUser.set(new CurrentUser.Principal(2L, "student01", "STUDENT", "同学A"));
        when(docRepo.findById(404L)).thenReturn(Optional.empty());
        ApiResponse<Map<String, Object>> res = controller.preview(404L);
        assertEquals("NOT_FOUND", res.code());
        assertTrue(res.message().contains("文档不存在"));
    }
}
