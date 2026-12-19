package com.zhidu.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.zhidu.common.GlobalExceptionHandler.NotFoundException;
import com.zhidu.entity.AssignmentEntity;
import com.zhidu.entity.SubmissionEntity;
import com.zhidu.repository.AssignmentRepository;
import com.zhidu.repository.SubmissionRepository;
import com.zhidu.service.assignment.AssignmentService;
import com.zhidu.service.auth.CurrentUser;

/**
 * 内网批改接口：<b>AI 只能写 draft，绝不碰 final</b>。
 *
 * <p>为什么这块要单独测：{@code InternalAssignmentController} 是<b>整条链路里
 * 唯一没有教师身份</b>的写入口。它靠"只能写 draft 列"来保证安全，
 * 而不是靠鉴权——所以"它真的没写 final"必须是断言，不能是注释。
 */
class InternalAssignmentControllerTest {

    private AssignmentRepository assignmentRepository;
    private SubmissionRepository submissionRepository;
    private AssignmentService assignmentService;
    private InternalAssignmentController controller;

    @BeforeEach
    void setUp() {
        assignmentRepository = mock(AssignmentRepository.class);
        submissionRepository = mock(SubmissionRepository.class);
        assignmentService = mock(AssignmentService.class);
        controller = new InternalAssignmentController(
                assignmentRepository, submissionRepository, assignmentService);
        // 默认不配内网令牌（本地开发口径），令牌校验放行
        ReflectionTestUtils.setField(controller, "internalToken", "");
    }

    // ---------------------------------------------------------------
    // 提交列表
    // ---------------------------------------------------------------

    @Test
    @DisplayName("默认只返回未确认的提交")
    void submissionsOnlyPendingByDefault() {
        when(assignmentRepository.findById(1L)).thenReturn(Optional.of(assignment(1L, 10L)));

        SubmissionEntity pending = submission(1L, 2L, null, false);
        SubmissionEntity graded = submission(2L, 3L, new BigDecimal("90"), true);
        when(submissionRepository.findByAssignmentIdOrderBySubmittedAtAsc(1L))
                .thenReturn(List.of(pending, graded));

        var resp = controller.submissions(1L, true, 20, null);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) resp.data();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) data.get("items");
        assertEquals(1, items.size(), "已确认的不该再送去批，否则白烧 token 还可能覆盖教师手改的分");
        assertEquals("1", items.get(0).get("submissionId"));
    }

    @Test
    @DisplayName("onlyPending=false 时返回全部")
    void submissionsAllWhenAsked() {
        when(assignmentRepository.findById(1L)).thenReturn(Optional.of(assignment(1L, 10L)));
        when(submissionRepository.findByAssignmentIdOrderBySubmittedAtAsc(1L))
                .thenReturn(List.of(
                        submission(1L, 2L, null, false),
                        submission(2L, 3L, new BigDecimal("90"), true)));

        var resp = controller.submissions(1L, false, 20, null);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) resp.data();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) data.get("items");
        assertEquals(2, items.size());
    }

    @Test
    @DisplayName("作业题干要一起返回：只看答案批不准")
    void submissionsCarryAssignmentPrompt() {
        AssignmentEntity a = assignment(1L, 10L);
        a.setContent("完成 1-8 题，写清等待时间计算过程");
        when(assignmentRepository.findById(1L)).thenReturn(Optional.of(a));
        when(submissionRepository.findByAssignmentIdOrderBySubmittedAtAsc(1L))
                .thenReturn(List.of(submission(1L, 2L, null, false)));

        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) controller.submissions(1L, true, 20, null)
                .data();

        assertEquals("完成 1-8 题，写清等待时间计算过程", data.get("content"));
    }

    @Test
    @DisplayName("limit 上限 50，0 当 1 处理")
    void submissionsLimitIsClamped() {
        when(assignmentRepository.findById(1L)).thenReturn(Optional.of(assignment(1L, 10L)));
        // 造 80 条，看是否最多给 50
        List<SubmissionEntity> many = new java.util.ArrayList<>();
        for (long i = 1; i <= 80; i++) {
            many.add(submission(i, 100 + i, null, false));
        }
        when(submissionRepository.findByAssignmentIdOrderBySubmittedAtAsc(1L)).thenReturn(many);

        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) controller.submissions(1L, true, 999, null)
                .data();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) data.get("items");
        assertEquals(50, items.size(), "一次最多 50 条，防 Agent 拉爆内存");

        // limit=0 应被抬到 1，而不是返回空数组
        @SuppressWarnings("unchecked")
        Map<String, Object> data0 = (Map<String, Object>) controller.submissions(1L, true, 0, null)
                .data();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items0 = (List<Map<String, Object>>) data0.get("items");
        assertEquals(1, items0.size());
    }

    @Test
    @DisplayName("作业不存在给 404 而不是 500")
    void submissionsNotFound() {
        when(assignmentRepository.findById(99L)).thenReturn(Optional.empty());
        assertThrows(NotFoundException.class,
                () -> controller.submissions(99L, true, 20, null));
    }

    // ---------------------------------------------------------------
    // 写草稿分：这一组是铁律
    // ---------------------------------------------------------------

    @Test
    @DisplayName("写草稿分：永不触碰 finalScore / teacherConfirmed")
    void writeDraftNeverTouchesFinal() {
        // 提交已被教师确认过，final=85
        SubmissionEntity s = submission(1L, 2L, new BigDecimal("85"), true);
        s.setConfirmedAt(LocalDateTime.of(2026, 12, 19, 14, 35));

        // service 的 mock 只回一条已有 final 的记录，用来断言 controller 不去改它
        when(assignmentService.writeDraftScore(eq(1L), any(), any())).thenReturn(s);

        var resp = controller.writeDraft(1L, Map.of("score", 70, "comment", "第4题单位错"),
                null);

        // 关键：调用 service 时只传了 score 和 comment，没有任何 final 参数
        verify(assignmentService).writeDraftScore(eq(1L), eq(new BigDecimal("70")),
                eq("第4题单位错"));
        // 而且没有别的写入口被调到
        verify(assignmentRepository, never()).save(any());
        verify(submissionRepository, never()).save(any());

        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) resp.data();
        // 回显 final 让调用方自己确认"我没改到成绩"
        assertEquals(new BigDecimal("85"), data.get("finalScore"));
        assertEquals(true, data.get("teacherConfirmed"));
    }

    @Test
    @DisplayName("score 为 null 时只写评语，不瞎给分")
    void writeDraftAllowsNullScore() {
        SubmissionEntity s = submission(1L, 2L, null, false);
        when(assignmentService.writeDraftScore(eq(1L), eq(null), eq("看不懂题目，无法评分")))
                .thenReturn(s);

        controller.writeDraft(1L, Map.of("comment", "看不懂题目，无法评分"), null);

        verify(assignmentService).writeDraftScore(1L, null, "看不懂题目，无法评分");
    }

    @Test
    @DisplayName("score 空字符串当 null，不报错")
    void writeDraftBlankScoreIsNull() {
        SubmissionEntity s = submission(1L, 2L, null, false);
        when(assignmentService.writeDraftScore(eq(1L), eq(null), any())).thenReturn(s);

        controller.writeDraft(1L, Map.of("score", "  ", "comment", "x"), null);

        verify(assignmentService).writeDraftScore(1L, null, "x");
    }

    @Test
    @DisplayName("score 非数字给 400，不静默变成无分")
    void writeDraftRejectsNonNumericScore() {
        assertThrows(IllegalArgumentException.class,
                () -> controller.writeDraft(1L, Map.of("score", "优秀"), null));
        verify(assignmentService, never()).writeDraftScore(anyLong(), any(), any());
    }

    @Test
    @DisplayName("comment 空白归一成 null，不留空字符串进库")
    void writeDraftTrimmedComment() {
        SubmissionEntity s = submission(1L, 2L, null, false);
        when(assignmentService.writeDraftScore(eq(1L), eq(new BigDecimal("60")), eq(null)))
                .thenReturn(s);

        controller.writeDraft(1L, Map.of("score", 60, "comment", "   "), null);

        verify(assignmentService).writeDraftScore(1L, new BigDecimal("60"), null);
    }

    // ---------------------------------------------------------------
    // 内网令牌
    // ---------------------------------------------------------------

    @Test
    @DisplayName("配了内网令牌后，不带令牌一律拒绝")
    void tokenRequiredWhenConfigured() {
        ReflectionTestUtils.setField(controller, "internalToken", "s3cret");

        // 不带
        assertThrows(CurrentUser.ForbiddenException.class,
                () -> controller.submissions(1L, true, 20, null));
        // 带错
        assertThrows(CurrentUser.ForbiddenException.class,
                () -> controller.submissions(1L, true, 20, "wrong"));
        // 写入口同样要拦
        assertThrows(CurrentUser.ForbiddenException.class,
                () -> controller.writeDraft(1L, Map.of("score", 100), null));

        // 拦住了就不该有任何读写发生
        verify(assignmentRepository, never()).findById(anyLong());
        verify(assignmentService, never()).writeDraftScore(anyLong(), any(), any());
    }

    @Test
    @DisplayName("令牌正确时放行")
    void tokenAccepted() {
        ReflectionTestUtils.setField(controller, "internalToken", "s3cret");
        when(assignmentRepository.findById(1L)).thenReturn(Optional.of(assignment(1L, 10L)));
        when(submissionRepository.findByAssignmentIdOrderBySubmittedAtAsc(1L))
                .thenReturn(List.of());

        var resp = controller.submissions(1L, true, 20, "s3cret");
        assertEquals("OK", resp.code());
    }

    @Test
    @DisplayName("令牌没配置时放行（本地开发口径）")
    void tokenNotConfiguredAllows() {
        when(assignmentRepository.findById(1L)).thenReturn(Optional.of(assignment(1L, 10L)));
        when(submissionRepository.findByAssignmentIdOrderBySubmittedAtAsc(1L))
                .thenReturn(List.of());

        var resp = controller.submissions(1L, true, 20, null);
        assertEquals("OK", resp.code());
    }

    // ---------------------------------------------------------------
    // 造数据
    // ---------------------------------------------------------------

    private static AssignmentEntity assignment(Long id, Long courseId) {
        AssignmentEntity a = new AssignmentEntity();
        a.setId(id);
        a.setCourseId(courseId);
        a.setTitle("第三章 进程调度 习题");
        a.setContent("完成 1-8 题");
        a.setCreatedBy(1L);
        return a;
    }

    private static SubmissionEntity submission(Long id, Long studentId,
                                               BigDecimal finalScore, boolean confirmed) {
        SubmissionEntity s = new SubmissionEntity();
        s.setId(id);
        s.setAssignmentId(1L);
        s.setStudentId(studentId);
        s.setContent("答案 " + id);
        s.setFinalScore(finalScore);
        s.setTeacherConfirmed(confirmed);
        s.setSubmittedAt(LocalDateTime.of(2026, 12, 19, 14, 35));
        return s;
    }
}
