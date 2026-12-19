package com.zhidu.service.assignment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.zhidu.common.GlobalExceptionHandler.NotFoundException;
import com.zhidu.entity.AssignmentEntity;
import com.zhidu.entity.CourseMemberEntity;
import com.zhidu.entity.SubmissionEntity;
import com.zhidu.repository.AssignmentRepository;
import com.zhidu.repository.CourseMemberRepository;
import com.zhidu.repository.FolderRepository;
import com.zhidu.repository.SubmissionRepository;
import com.zhidu.repository.UserRepository;
import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.course.AuthzService;

/**
 * 作业模块：<b>AI 只能写 draft，final 只有教师能写</b>。
 *
 * <p>这个模块的价值不在 CRUD，在于那条不能破的线。所以测试重点全在
 * "谁能写哪一列"，而不是"能不能存进去"。
 */
class AssignmentServiceTest {

    private final AssignmentRepository assignments = mock(AssignmentRepository.class);
    private final SubmissionRepository submissions = mock(SubmissionRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final CourseMemberRepository members = mock(CourseMemberRepository.class);
    /** 真实现 + 只桩仓储：权限口径跑生产代码。 */
    private final AuthzService authz = new AuthzService(members, mock(FolderRepository.class));

    private final AssignmentService svc = new AssignmentService(
            assignments, submissions, users, members, authz);

    @AfterEach
    void clear() {
        CurrentUser.clear();
    }

    // ---------------- 构造辅助 ----------------

    private static AssignmentEntity assignment(long id, long courseId) {
        AssignmentEntity a = new AssignmentEntity();
        a.setId(id);
        a.setCourseId(courseId);
        a.setTitle("实验一：进程调度");
        a.setContent("实现 FCFS 与 SJF");
        a.setCreatedBy(1L);
        return a;
    }

    private static SubmissionEntity submission(long id, long assignmentId, long studentId) {
        SubmissionEntity s = new SubmissionEntity();
        s.setId(id);
        s.setAssignmentId(assignmentId);
        s.setStudentId(studentId);
        s.setContent("我的答案");
        s.setTeacherConfirmed(false);
        return s;
    }

    private static CourseMemberEntity member(long courseId, long userId,
                                             CourseMemberEntity.MemberRole role) {
        CourseMemberEntity m = new CourseMemberEntity();
        m.setCourseId(courseId);
        m.setUserId(userId);
        m.setRole(role);
        return m;
    }

    private void asTeacher() {
        CurrentUser.set(new CurrentUser.Principal(1L, "teacher01", "TEACHER", "张老师"));
        when(members.existsByCourseIdAndUserId(1L, 1L)).thenReturn(true);
        when(members.findByCourseIdAndUserId(1L, 1L))
                .thenReturn(Optional.of(member(1L, 1L, CourseMemberEntity.MemberRole.TEACHER)));
    }

    private void asStudent(long userId) {
        CurrentUser.set(new CurrentUser.Principal(userId, "student" + userId, "STUDENT", "同学"));
        when(members.existsByCourseIdAndUserId(1L, userId)).thenReturn(true);
        when(members.findByCourseIdAndUserId(1L, userId))
                .thenReturn(Optional.of(member(1L, userId, CourseMemberEntity.MemberRole.STUDENT)));
    }

    // ================================================================
    // 铁律：AI 只能写 draft
    // ================================================================

    @Test
    @DisplayName("AI 写草稿分：只动 draft_*，绝不碰 final_* 与 confirmed")
    void aiWritesDraftOnly() {
        SubmissionEntity s = submission(50L, 10L, 2L);
        s.setFinalScore(null);
        when(submissions.findById(50L)).thenReturn(Optional.of(s));
        when(submissions.save(any(SubmissionEntity.class))).thenAnswer(i -> i.getArgument(0));

        SubmissionEntity out = svc.writeDraftScore(50L, new BigDecimal("85.5"), "要点齐全");

        assertEquals(new BigDecimal("85.5"), out.getDraftScore());
        assertEquals("要点齐全", out.getDraftComment());
        assertNull(out.getFinalScore(), "AI 绝不能写 final_score");
        assertFalse(out.getTeacherConfirmed(), "AI 绝不能把提交标记为已确认");
        assertNull(out.getConfirmedAt(), "AI 绝不能写 confirmed_at");
    }

    @Test
    @DisplayName("AI 写草稿分不会覆盖教师已经确认的 final（两列彻底隔离）")
    void aiDoesNotDisturbConfirmedFinal() {
        SubmissionEntity s = submission(50L, 10L, 2L);
        s.setFinalScore(new BigDecimal("62"));
        s.setTeacherConfirmed(true);
        s.setConfirmedAt(LocalDateTime.now());
        when(submissions.findById(50L)).thenReturn(Optional.of(s));
        when(submissions.save(any(SubmissionEntity.class))).thenAnswer(i -> i.getArgument(0));

        SubmissionEntity out = svc.writeDraftScore(50L, new BigDecimal("90"), "AI 觉得很好");

        assertEquals(new BigDecimal("62"), out.getFinalScore(), "教师的最终分不能被 AI 改");
        assertTrue(out.getTeacherConfirmed());
        assertEquals(new BigDecimal("90"), out.getDraftScore(), "AI 分进 draft 列，供对照");
    }

    @Test
    @DisplayName("AI 分数超范围要拒（0–100）")
    void draftScoreRangeValidated() {
        when(submissions.findById(50L)).thenReturn(Optional.of(submission(50L, 10L, 2L)));

        assertThrows(IllegalArgumentException.class,
                () -> svc.writeDraftScore(50L, new BigDecimal("101"), null));
        assertThrows(IllegalArgumentException.class,
                () -> svc.writeDraftScore(50L, new BigDecimal("-1"), null));
        verify(submissions, never()).save(any());
    }

    // ================================================================
    // 铁律：final 只有教师能写
    // ================================================================

    @Test
    @DisplayName("教师给分：写 final_* 并标记已确认")
    void teacherGrades() {
        asTeacher();
        SubmissionEntity s = submission(50L, 10L, 2L);
        when(submissions.findById(50L)).thenReturn(Optional.of(s));
        when(assignments.findById(10L)).thenReturn(Optional.of(assignment(10L, 1L)));
        when(submissions.save(any(SubmissionEntity.class))).thenAnswer(i -> i.getArgument(0));

        SubmissionEntity out = svc.grade(50L, new BigDecimal("88"), "思路清晰", CurrentUser.require());

        assertEquals(new BigDecimal("88"), out.getFinalScore());
        assertTrue(out.getTeacherConfirmed());
        assertNotNull(out.getConfirmedAt());
        assertEquals("思路清晰", out.getDraftComment(), "教师意见覆盖 AI 意见");
    }

    @Test
    @DisplayName("学生给分 → 403（这是整个模块最重要的一条）")
    void studentCannotGrade() {
        asStudent(2L);
        SubmissionEntity s = submission(50L, 10L, 2L);
        when(submissions.findById(50L)).thenReturn(Optional.of(s));
        when(assignments.findById(10L)).thenReturn(Optional.of(assignment(10L, 1L)));

        assertThrows(CurrentUser.ForbiddenException.class,
                () -> svc.grade(50L, new BigDecimal("100"), "我自己给满分", CurrentUser.require()));
        verify(submissions, never()).save(any());
    }

    @Test
    @DisplayName("外部人给分 → 403")
    void outsiderCannotGrade() {
        CurrentUser.set(new CurrentUser.Principal(4L, "outsider", "STUDENT", "路人"));
        when(members.existsByCourseIdAndUserId(1L, 4L)).thenReturn(false);
        when(submissions.findById(50L)).thenReturn(Optional.of(submission(50L, 10L, 2L)));
        when(assignments.findById(10L)).thenReturn(Optional.of(assignment(10L, 1L)));

        assertThrows(CurrentUser.ForbiddenException.class,
                () -> svc.grade(50L, new BigDecimal("90"), null, CurrentUser.require()));
    }

    @Test
    @DisplayName("score 传 null 表示撤销确认，final 与 confirmedAt 一起清空")
    void teacherCanRevokeGrade() {
        asTeacher();
        SubmissionEntity s = submission(50L, 10L, 2L);
        s.setFinalScore(new BigDecimal("88"));
        s.setTeacherConfirmed(true);
        s.setConfirmedAt(LocalDateTime.now());
        when(submissions.findById(50L)).thenReturn(Optional.of(s));
        when(assignments.findById(10L)).thenReturn(Optional.of(assignment(10L, 1L)));
        when(submissions.save(any(SubmissionEntity.class))).thenAnswer(i -> i.getArgument(0));

        SubmissionEntity out = svc.grade(50L, null, null, CurrentUser.require());

        assertNull(out.getFinalScore());
        assertFalse(out.getTeacherConfirmed());
        assertNull(out.getConfirmedAt(), "撤销确认时时间戳必须一起清，否则数据自相矛盾");
    }

    // ================================================================
    // 提交
    // ================================================================

    @Test
    @DisplayName("学生首次提交：存内容，不产生任何成绩")
    void studentSubmits() {
        asStudent(2L);
        AssignmentEntity a = assignment(10L, 1L);
        a.setDueAt(LocalDateTime.now().plusDays(3));
        when(assignments.findById(10L)).thenReturn(Optional.of(a));
        when(submissions.findByAssignmentIdAndStudentId(10L, 2L)).thenReturn(Optional.empty());
        when(submissions.save(any(SubmissionEntity.class))).thenAnswer(i -> i.getArgument(0));

        SubmissionEntity out = svc.submit(10L, "  我的答案  ", CurrentUser.require());

        assertEquals("我的答案", out.getContent(), "内容要 trim");
        assertNull(out.getFinalScore());
        assertFalse(out.getTeacherConfirmed());
        assertNull(out.getDraftScore());
    }

    @Test
    @DisplayName("重新提交：清掉旧草稿分（内容变了，旧分不再适用），但保留已确认的 final")
    void resubmitClearsDraftKeepsFinal() {
        asStudent(2L);
        AssignmentEntity a = assignment(10L, 1L);
        when(assignments.findById(10L)).thenReturn(Optional.of(a));

        SubmissionEntity old = submission(50L, 10L, 2L);
        old.setDraftScore(new BigDecimal("90"));
        old.setDraftComment("上一版的 AI 评价");
        old.setFinalScore(new BigDecimal("70"));
        old.setTeacherConfirmed(true);
        old.setConfirmedAt(LocalDateTime.now());
        when(submissions.findByAssignmentIdAndStudentId(10L, 2L)).thenReturn(Optional.of(old));
        when(submissions.save(any(SubmissionEntity.class))).thenAnswer(i -> i.getArgument(0));

        SubmissionEntity out = svc.submit(10L, "改过的答案", CurrentUser.require());

        assertNull(out.getDraftScore(), "旧草稿分针对的是旧内容，必须作废");
        assertNull(out.getDraftComment());
        // 已签发的成绩不能因为改一个字就消失
        assertEquals(new BigDecimal("70"), out.getFinalScore(),
                "教师已确认的成绩是凭证，不能因学生重交而抹掉");
        assertTrue(out.getTeacherConfirmed());
    }

    @Test
    @DisplayName("教师不能提交自己课程的作业（会污染提交率）")
    void teacherCannotSubmit() {
        asTeacher();
        when(assignments.findById(10L)).thenReturn(Optional.of(assignment(10L, 1L)));

        assertThrows(IllegalArgumentException.class,
                () -> svc.submit(10L, "我来交", CurrentUser.require()));
    }

    @Test
    @DisplayName("空内容拒绝提交")
    void emptyContentRejected() {
        asStudent(2L);
        when(assignments.findById(10L)).thenReturn(Optional.of(assignment(10L, 1L)));

        assertThrows(IllegalArgumentException.class,
                () -> svc.submit(10L, "   ", CurrentUser.require()));
    }

    @Test
    @DisplayName("非成员提交 → 403")
    void outsiderCannotSubmit() {
        CurrentUser.set(new CurrentUser.Principal(4L, "outsider", "STUDENT", "路人"));
        when(members.existsByCourseIdAndUserId(1L, 4L)).thenReturn(false);
        when(assignments.findById(10L)).thenReturn(Optional.of(assignment(10L, 1L)));

        assertThrows(CurrentUser.ForbiddenException.class,
                () -> svc.submit(10L, "混进来交", CurrentUser.require()));
    }

    @Test
    @DisplayName("截止后仍允许提交（不让学生为系统故障背锅），但服务端记录 late")
    void lateSubmissionAllowed() {
        asStudent(2L);
        AssignmentEntity a = assignment(10L, 1L);
        a.setDueAt(LocalDateTime.now().minusDays(1));   // 昨天就截止了
        when(assignments.findById(10L)).thenReturn(Optional.of(a));
        when(submissions.findByAssignmentIdAndStudentId(10L, 2L)).thenReturn(Optional.empty());
        when(submissions.save(any(SubmissionEntity.class))).thenAnswer(i -> i.getArgument(0));

        // 不抛异常就是通过：硬拒绝会让"系统挂了导致错过"变成学生的错
        SubmissionEntity out = svc.submit(10L, "补交", CurrentUser.require());
        assertNotNull(out);
    }

    // ================================================================
    // 发布 / 修改 / 删除
    // ================================================================

    @Test
    @DisplayName("教师发布作业：标题必填、超长要拒")
    void createValidation() {
        asTeacher();
        when(assignments.save(any(AssignmentEntity.class))).thenAnswer(i -> i.getArgument(0));

        assertThrows(IllegalArgumentException.class,
                () -> svc.create(1L, "   ", "内容", null, CurrentUser.require()));
        assertThrows(IllegalArgumentException.class,
                () -> svc.create(1L, "标".repeat(256), "内容", null, CurrentUser.require()));

        AssignmentEntity out = svc.create(1L, " 实验二 ", "内容", null, CurrentUser.require());
        assertEquals("实验二", out.getTitle(), "标题要 trim");
        assertNull(out.getDueAt(), "不传截止时间表示不限时");
        assertEquals(1L, out.getCreatedBy());
    }

    @Test
    @DisplayName("学生发布作业 → 403")
    void studentCannotCreate() {
        asStudent(2L);
        assertThrows(CurrentUser.ForbiddenException.class,
                () -> svc.create(1L, "学生发的作业", null, null, CurrentUser.require()));
    }

    @Test
    @DisplayName("PATCH 语义：只传 dueAt 时标题和正文不变（不会一起被抹掉）")
    void partialUpdateKeepsOtherFields() {
        asTeacher();
        AssignmentEntity a = assignment(10L, 1L);
        when(assignments.findById(10L)).thenReturn(Optional.of(a));
        when(assignments.save(any(AssignmentEntity.class))).thenAnswer(i -> i.getArgument(0));

        LocalDateTime due = LocalDateTime.of(2026, 12, 30, 23, 59);
        AssignmentEntity out = svc.update(10L, null, null, due, null, CurrentUser.require());

        assertEquals("实验一：进程调度", out.getTitle(), "没传 title 就不该改");
        assertEquals("实现 FCFS 与 SJF", out.getContent(), "没传 content 就不该改");
        assertEquals(due, out.getDueAt());
    }

    @Test
    @DisplayName("clearDue=true 把不限时作业的截止时间显式清空")
    void clearDueExplicitly() {
        asTeacher();
        AssignmentEntity a = assignment(10L, 1L);
        a.setDueAt(LocalDateTime.of(2026, 12, 25, 23, 59));
        when(assignments.findById(10L)).thenReturn(Optional.of(a));
        when(assignments.save(any(AssignmentEntity.class))).thenAnswer(i -> i.getArgument(0));

        AssignmentEntity out = svc.update(10L, null, null, null, true, CurrentUser.require());

        assertNull(out.getDueAt(), "dueAt 传 null 是『不修改』，要用 clearDue 才能清空");
    }

    @Test
    @DisplayName("删作业：先删提交再删作业（避免孤儿提交）")
    void deleteCascadesSubmissions() {
        asTeacher();
        when(assignments.findById(10L)).thenReturn(Optional.of(assignment(10L, 1L)));
        when(submissions.countByAssignmentId(10L)).thenReturn(3L);

        String title = svc.delete(10L, CurrentUser.require());

        assertEquals("实验一：进程调度", title);
        verify(submissions).deleteByAssignmentId(10L);
        verify(submissions).flush();
        verify(assignments).deleteById(10L);
    }

    @Test
    @DisplayName("学生删作业 → 403")
    void studentCannotDelete() {
        asStudent(2L);
        when(assignments.findById(10L)).thenReturn(Optional.of(assignment(10L, 1L)));

        assertThrows(CurrentUser.ForbiddenException.class,
                () -> svc.delete(10L, CurrentUser.require()));
        verify(assignments, never()).deleteById(anyLong());
    }

    // ================================================================
    // 列表
    // ================================================================

    @Test
    @DisplayName("学生列表带 myStatus：没交是 TODO，交了但没批是 SUBMITTED，批了是 GRADED")
    void listMyStatus() {
        asStudent(2L);
        when(assignments.findByCourseIdOrderByDueAtAscIdDesc(1L))
                .thenReturn(List.of(assignment(10L, 1L)));

        // 没交
        when(submissions.findByAssignmentIdAndStudentId(10L, 2L)).thenReturn(Optional.empty());
        when(submissions.countByAssignmentId(10L)).thenReturn(0L);
        assertNull(svc.list(1L, false, CurrentUser.require()).get(0).mine(),
                "没交时 mine 应为 null，前端据此显示 TODO");

        // 交了未批
        SubmissionEntity s = submission(50L, 10L, 2L);
        when(submissions.findByAssignmentIdAndStudentId(10L, 2L)).thenReturn(Optional.of(s));
        var v2 = svc.list(1L, false, CurrentUser.require()).get(0);
        assertFalse(Boolean.TRUE.equals(v2.mine().getTeacherConfirmed()));

        // 批了
        s.setTeacherConfirmed(true);
        s.setFinalScore(new BigDecimal("95"));
        var v3 = svc.list(1L, false, CurrentUser.require()).get(0);
        assertTrue(Boolean.TRUE.equals(v3.mine().getTeacherConfirmed()));
        assertEquals(new BigDecimal("95"), v3.mine().getFinalScore());
    }

    @Test
    @DisplayName("教师列表带待批改数与学生总数（学生数只算 STUDENT）")
    void teacherListCounts() {
        asTeacher();
        when(assignments.findByCourseIdOrderByDueAtAscIdDesc(1L))
                .thenReturn(List.of(assignment(10L, 1L)));
        when(submissions.countByAssignmentId(10L)).thenReturn(5L);
        when(submissions.countByAssignmentIdAndTeacherConfirmedFalse(10L)).thenReturn(3L);
        when(members.findByCourseIdOrderByJoinedAtAsc(1L)).thenReturn(List.of(
                member(1L, 1L, CourseMemberEntity.MemberRole.TEACHER),
                member(1L, 2L, CourseMemberEntity.MemberRole.STUDENT),
                member(1L, 3L, CourseMemberEntity.MemberRole.STUDENT)));

        var v = svc.list(1L, false, CurrentUser.require()).get(0);

        assertTrue(v.teacher());
        assertEquals(5, v.submittedCount());
        assertEquals(3, v.pendingCount());
        assertEquals(2, v.studentCount(), "教师不算应交人数，否则提交率永远到不了 100%");
        assertNull(v.mine(), "教师视角没有『我的提交』");
    }

    @Test
    @DisplayName("非成员列作业 → 403")
    void outsiderCannotList() {
        CurrentUser.set(new CurrentUser.Principal(4L, "outsider", "STUDENT", "路人"));
        when(members.existsByCourseIdAndUserId(1L, 4L)).thenReturn(false);

        assertThrows(CurrentUser.ForbiddenException.class,
                () -> svc.list(1L, false, CurrentUser.require()));
    }

    @Test
    @DisplayName("作业不存在 → 404")
    void notFound() {
        CurrentUser.set(new CurrentUser.Principal(1L, "t", "TEACHER", "老师"));
        when(assignments.findById(404L)).thenReturn(Optional.empty());

        assertThrows(NotFoundException.class, () -> svc.get(404L, CurrentUser.require()));
    }
}
