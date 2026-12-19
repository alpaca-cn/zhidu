package com.zhidu.service.stats;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.zhidu.entity.CourseMemberEntity;
import com.zhidu.entity.MistakeEntity;
import com.zhidu.entity.QuizAttemptEntity;
import com.zhidu.entity.QuizQuestionEntity;
import com.zhidu.entity.ReviewItemEntity;
import com.zhidu.entity.UserEntity;
import com.zhidu.repository.CourseMemberRepository;
import com.zhidu.repository.MistakeRepository;
import com.zhidu.repository.QuizAttemptRepository;
import com.zhidu.repository.QuizQuestionRepository;
import com.zhidu.repository.ReviewItemRepository;
import com.zhidu.repository.UserRepository;
import com.zhidu.service.stats.LearningStatsService.StudentStats;

/**
 * 学情统计：权重、降级、薄弱点排序。
 *
 * <p>这个服务最容易出的错是<b>把不同量纲的数字混在一起</b>：
 * mastery 是 0–3 的自评，答题是对错，错题是次数。
 * 所以测试重点不是"能算出一个数"，而是"算出来的数说得通"。
 */
class LearningStatsServiceTest {

    private final ReviewItemRepository reviewItems = mock(ReviewItemRepository.class);
    private final MistakeRepository mistakes = mock(MistakeRepository.class);
    private final QuizAttemptRepository attempts = mock(QuizAttemptRepository.class);
    private final QuizQuestionRepository questions = mock(QuizQuestionRepository.class);
    private final CourseMemberRepository members = mock(CourseMemberRepository.class);
    private final UserRepository users = mock(UserRepository.class);

    private final LearningStatsService svc = new LearningStatsService(
            reviewItems, mistakes, attempts, questions, members, users);

    private static ReviewItemEntity item(String kp, int mastery) {
        ReviewItemEntity i = new ReviewItemEntity();
        i.setKnowledgePoint(kp);
        i.setMastery(mastery);
        return i;
    }

    private static MistakeEntity mistake(String kp, int wrongCount) {
        MistakeEntity m = new MistakeEntity();
        m.setKnowledgePoint(kp);
        m.setWrongCount(wrongCount);
        return m;
    }

    private static QuizAttemptEntity attempt(long questionId, boolean correct) {
        QuizAttemptEntity a = new QuizAttemptEntity();
        a.setQuestionId(questionId);
        a.setStudentId(2L);
        a.setCorrect(correct);
        a.setChosen(0);
        return a;
    }

    private static QuizQuestionEntity question(long id, long courseId) {
        QuizQuestionEntity q = new QuizQuestionEntity();
        q.setId(id);
        q.setCourseId(courseId);
        return q;
    }

    private static CourseMemberEntity member(long courseId, long userId,
                                             CourseMemberEntity.MemberRole role) {
        CourseMemberEntity m = new CourseMemberEntity();
        m.setCourseId(courseId);
        m.setUserId(userId);
        m.setRole(role);
        return m;
    }

    private static UserEntity user(long id, String username, String realName) {
        UserEntity u = new UserEntity();
        u.setId(id);
        u.setUsername(username);
        u.setRealName(realName);
        return u;
    }

    @Test
    @DisplayName("自评高但一直错：掌握度要被错题打折，不能显示成 100%")
    void highSelfMasteryDiscountedByMistakes() {
        // 真实踩到的例子：学生给「死锁必要条件」自评"熟练"(3)，同时错了 3 次。
        // 照自评直译会显示"掌握 100%"，而事实正好相反。
        when(reviewItems.findByCourseIdAndStudentId(1L, 2L))
                .thenReturn(List.of(item("死锁必要条件", 3)));
        when(mistakes.findByStudentIdAndCourseIdOrderByWrongCountDesc(2L, 1L))
                .thenReturn(List.of(mistake("死锁必要条件", 3)));
        when(questions.findByCourseId(1L)).thenReturn(List.of());
        when(attempts.findByStudentIdOrderByCreatedAtDesc(2L)).thenReturn(List.of());

        var w = svc.forStudent(2L, 1L, null).weakPoints().get(0);

        assertEquals(1.0, (Double) w.get("selfMastery"), 0.001, "自评原值要保留，便于对照");
        double shown = (Double) w.get("masteryScore");
        // 3 次错 → 折扣 3*0.15=0.45 → 封顶 0.4 → 1.0 * 0.6 = 0.6
        assertEquals(0.6, shown, 0.001);
        assertTrue(shown < 1.0, "错了 3 次还显示掌握 100% 会误导老师");
    }

    @Test
    @DisplayName("错题折扣上限 40%：错 10 次也不会把自评抹成 0")
    void discountCapped() {
        // 学生确实自称熟练，可能只是粗心；抹成 0 会掩盖"他确实学过"这个信息
        assertEquals(0.6, LearningStatsService.discountByMistakes(1.0, 10), 0.001);
        // 没错过不打折
        assertEquals(1.0, LearningStatsService.discountByMistakes(1.0, 0), 0.001);
        // 自评低 + 错题 → 更低，但不会负
        // 自评 1/3，错 1 次 → 折扣 15% → (1/3) * 0.85 = 0.2833
        assertEquals(1.0 / 3 * 0.85, LearningStatsService.discountByMistakes(1.0 / 3, 1), 0.001);
    }

    @Test
    @DisplayName("三条信号齐全：按 0.3/0.5/0.2 加权，分数落在 0-100")
    void weightedScore() {
        // 4 个知识点，自评 3/3/1/1 → 自评均 2.0 → selfScore = 2/3 = 0.667
        when(reviewItems.findByCourseIdAndStudentId(1L, 2L)).thenReturn(List.of(
                item("死锁必要条件", 3), item("银行家算法", 3),
                item("页面置换", 1), item("磁盘调度", 1)));
        // 错 1 个知识点（4 个里 1 个）→ 密度 0.25 → mistakeScore = 0.75
        when(mistakes.findByStudentIdAndCourseIdOrderByWrongCountDesc(2L, 1L))
                .thenReturn(List.of(mistake("页面置换", 2)));
        // 答 2 题对 1 题 → 0.5
        when(questions.findByCourseId(1L)).thenReturn(List.of(question(10L, 1L)));
        when(attempts.findByStudentIdOrderByCreatedAtDesc(2L)).thenReturn(List.of(
                attempt(10L, true), attempt(10L, false)));

        StudentStats s = svc.forStudent(2L, 1L, "同学A");

        // 0.667*0.3 + 0.5*0.5 + 0.75*0.2 = 0.2 + 0.25 + 0.15 = 0.6 → 60.0
        assertEquals(60.0, s.score(), 0.05);
        assertEquals(4, s.knowledgePoints());
        assertEquals(4, s.reviewedPoints());
        assertEquals(2, s.quizTotal());
        assertEquals(0.5, s.quizAccuracy(), 0.001);
        assertEquals(1, s.mistakePoints());
        assertEquals(2, s.wrongTotal());
    }

    @Test
    @DisplayName("没答过题：只按自评+错题算，不拿 0 分补位")
    void noQuizDoesNotCountAsZero() {
        when(reviewItems.findByCourseIdAndStudentId(1L, 2L))
                .thenReturn(List.of(item("A", 3), item("B", 3)));
        when(mistakes.findByStudentIdAndCourseIdOrderByWrongCountDesc(2L, 1L))
                .thenReturn(List.of());
        when(questions.findByCourseId(1L)).thenReturn(List.of());
        when(attempts.findByStudentIdOrderByCreatedAtDesc(2L)).thenReturn(List.of());

        StudentStats s = svc.forStudent(2L, 1L, "同学A");

        // 自评满分 + 无错题 → 应该接近 100，而不是被 quiz 的 0 拉成 50
        assertEquals(100.0, s.score(), 0.05);
        assertNull(s.quizAccuracy(), "没有答题记录时正确率应是 null，不是 0");
        assertTrue(s.note().contains("答题记录"), "必须说明这是估算：" + s.note());
    }

    @Test
    @DisplayName("答题记录要按课程过滤：别把别的课的正确率混进来")
    void quizAttemptsFilteredByCourse() {
        when(reviewItems.findByCourseIdAndStudentId(1L, 2L)).thenReturn(List.of());
        when(mistakes.findByStudentIdAndCourseIdOrderByWrongCountDesc(2L, 1L))
                .thenReturn(List.of());
        // 本课程只有 10 号题
        when(questions.findByCourseId(1L)).thenReturn(List.of(question(10L, 1L)));
        // 学生答了 10（对，本课）+ 20、21（全错，别的课）
        when(attempts.findByStudentIdOrderByCreatedAtDesc(2L)).thenReturn(List.of(
                attempt(10L, true), attempt(20L, false), attempt(21L, false)));

        StudentStats s = svc.forStudent(2L, 1L, "同学A");

        assertEquals(1, s.quizTotal(), "只该统计本课程那 1 题");
        assertEquals(1.0, s.quizAccuracy(), 0.001,
                "若把别的课的错题算进来，正确率会变成 0.33");
    }

    @Test
    @DisplayName("薄弱点：错过的排最前，自评低于等于 1 的也进列表，掌握好的不进")
    void weakPointsOrdering() {
        when(reviewItems.findByCourseIdAndStudentId(1L, 2L)).thenReturn(List.of(
                item("掌握好的", 3),
                item("有点模糊", 1),
                item("错过的", 2)));
        when(mistakes.findByStudentIdAndCourseIdOrderByWrongCountDesc(2L, 1L))
                .thenReturn(List.of(mistake("错过的", 5)));
        when(questions.findByCourseId(1L)).thenReturn(List.of());
        when(attempts.findByStudentIdOrderByCreatedAtDesc(2L)).thenReturn(List.of());

        StudentStats s = svc.forStudent(2L, 1L, "同学A");

        List<String> names = s.weakPoints().stream()
                .map(w -> String.valueOf(w.get("knowledgePoint"))).toList();
        assertEquals("错过的", names.get(0), "错 5 次的必须排第一");
        assertTrue(names.contains("有点模糊"), "自评 1 的应算薄弱");
        assertTrue(!names.contains("掌握好的"), "自评 3 且没见过的知识点不该进薄弱列表");
    }

    @Test
    @DisplayName("只在错题本里、复习计划里没有的知识点也算薄弱（masteryScore 记 0）")
    void mistakeOnlyPointIsWeak() {
        when(reviewItems.findByCourseIdAndStudentId(1L, 2L)).thenReturn(List.of());
        when(mistakes.findByStudentIdAndCourseIdOrderByWrongCountDesc(2L, 1L))
                .thenReturn(List.of(mistake("从没排进计划的知识点", 1)));
        when(questions.findByCourseId(1L)).thenReturn(List.of());
        when(attempts.findByStudentIdOrderByCreatedAtDesc(2L)).thenReturn(List.of());

        StudentStats s = svc.forStudent(2L, 1L, null);

        assertEquals(1, s.weakPoints().size());
        assertEquals(0.0, (Double) s.weakPoints().get(0).get("masteryScore"), 0.001);
    }

    @Test
    @DisplayName("薄弱点最多 8 条，不会把整个知识点表倒给前端")
    void weakPointsCapped() {
        List<ReviewItemEntity> many = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) {
            many.add(item("点" + i, 0));
        }
        when(reviewItems.findByCourseIdAndStudentId(1L, 2L)).thenReturn(many);
        when(mistakes.findByStudentIdAndCourseIdOrderByWrongCountDesc(2L, 1L))
                .thenReturn(List.of());
        when(questions.findByCourseId(1L)).thenReturn(List.of());
        when(attempts.findByStudentIdOrderByCreatedAtDesc(2L)).thenReturn(List.of());

        assertEquals(8, svc.forStudent(2L, 1L, null).weakPoints().size());
    }

    @Test
    @DisplayName("新学生零数据：分数 0 但不炸，note 说清楚没数据")
    void emptyStudent() {
        when(reviewItems.findByCourseIdAndStudentId(1L, 9L)).thenReturn(List.of());
        when(mistakes.findByStudentIdAndCourseIdOrderByWrongCountDesc(9L, 1L))
                .thenReturn(List.of());
        when(questions.findByCourseId(1L)).thenReturn(List.of());
        when(attempts.findByStudentIdOrderByCreatedAtDesc(9L)).thenReturn(List.of());

        StudentStats s = svc.forStudent(9L, 1L, "新生");

        assertEquals(0, s.knowledgePoints());
        // 自评 0/3=0，错题密度 0/0 记 0 → mistakeScore=1 → 加权后 0.2*1/0.5 = 40
        // 这里只断言"不炸且在合理范围"，不锁死这个数——权重变了不该让测试红
        assertTrue(s.score() >= 0 && s.score() <= 100);
        assertNotNull(s.note());
    }

    @Test
    @DisplayName("班级学情：只统计 STUDENT，老师不计入平均分")
    void courseStatsSkipsTeacher() {
        when(members.findByCourseIdOrderByJoinedAtAsc(1L)).thenReturn(List.of(
                member(1L, 1L, CourseMemberEntity.MemberRole.TEACHER),
                member(1L, 2L, CourseMemberEntity.MemberRole.STUDENT),
                member(1L, 3L, CourseMemberEntity.MemberRole.STUDENT)));
        when(users.findById(2L)).thenReturn(Optional.of(user(2L, "student01", "李同学")));
        when(users.findById(3L)).thenReturn(Optional.of(user(3L, "student02", null)));

        // 学生 2：自评满分、无错题、无答题 → 100
        when(reviewItems.findByCourseIdAndStudentId(1L, 2L))
                .thenReturn(List.of(item("A", 3)));
        when(mistakes.findByStudentIdAndCourseIdOrderByWrongCountDesc(2L, 1L))
                .thenReturn(List.of());
        when(attempts.findByStudentIdOrderByCreatedAtDesc(2L)).thenReturn(List.of());

        // 学生 3：自评 0 → 低于 100
        when(reviewItems.findByCourseIdAndStudentId(1L, 3L))
                .thenReturn(List.of(item("B", 0)));
        when(mistakes.findByStudentIdAndCourseIdOrderByWrongCountDesc(3L, 1L))
                .thenReturn(List.of());
        when(attempts.findByStudentIdOrderByCreatedAtDesc(3L)).thenReturn(List.of());

        when(questions.findByCourseId(1L)).thenReturn(List.of());

        var cs = svc.forCourse(1L);

        assertEquals(2, cs.studentCount(), "老师不该算进学生数");
        assertNotNull(cs.avgScore());
        // 2 号 100，3 号（自评0 + 错题密度0→mistakeScore 1）≈ 40 → 均值 70
        assertTrue(cs.avgScore() < 100, "有个学生自评 0，均分不该是 100");
        assertEquals("李同学", cs.students().get(0).studentName(), "优先用真实姓名");
        assertEquals("student02", cs.students().get(1).studentName(),
                "real_name 为空时退回 username");
    }

    @Test
    @DisplayName("班级薄弱点聚合：多人错同一个知识点时计数累加，掌握度归一到 0-1")
    void classWeakPointsAggregated() {
        when(members.findByCourseIdOrderByJoinedAtAsc(1L)).thenReturn(List.of(
                member(1L, 2L, CourseMemberEntity.MemberRole.STUDENT),
                member(1L, 3L, CourseMemberEntity.MemberRole.STUDENT)));
        when(users.findById(2L)).thenReturn(Optional.of(user(2L, "s1", "甲")));
        when(users.findById(3L)).thenReturn(Optional.of(user(3L, "s2", "乙")));

        // 两个人都错了"死锁必要条件"
        when(reviewItems.findByCourseIdAndStudentId(1L, 2L))
                .thenReturn(List.of(item("死锁必要条件", 1)));
        when(reviewItems.findByCourseIdAndStudentId(1L, 3L))
                .thenReturn(List.of(item("死锁必要条件", 0)));
        when(mistakes.findByStudentIdAndCourseIdOrderByWrongCountDesc(2L, 1L))
                .thenReturn(List.of(mistake("死锁必要条件", 2)));
        when(mistakes.findByStudentIdAndCourseIdOrderByWrongCountDesc(3L, 1L))
                .thenReturn(List.of(mistake("死锁必要条件", 1)));
        when(attempts.findByStudentIdOrderByCreatedAtDesc(2L)).thenReturn(List.of());
        when(attempts.findByStudentIdOrderByCreatedAtDesc(3L)).thenReturn(List.of());
        when(questions.findByCourseId(1L)).thenReturn(List.of());

        var cs = svc.forCourse(1L);

        assertEquals(1, cs.weakPoints().size());
        var w = cs.weakPoints().get(0);
        assertEquals("死锁必要条件", w.get("knowledgePoint"));
        assertEquals(2, w.get("studentCount"), "两个学生都薄弱");
        // 掌握度均值 (1+0)/2 = 0.5 → /3 = 0.167
        double ms = (Double) w.get("masteryScore");
        assertTrue(ms >= 0 && ms <= 1, "masteryScore 必须在 0-1，实际 " + ms);
        assertTrue(ms < 0.5, "自评 1 和 0 的人，归一后应该低");
    }

    @Test
    @DisplayName("班级零数据：avg 为 null 而不是 0（0 会被显示成「全班考砸了」）")
    void emptyCourseAvgIsNull() {
        when(members.findByCourseIdOrderByJoinedAtAsc(1L)).thenReturn(List.of(
                member(1L, 2L, CourseMemberEntity.MemberRole.STUDENT)));
        when(users.findById(2L)).thenReturn(Optional.of(user(2L, "s1", "甲")));
        when(reviewItems.findByCourseIdAndStudentId(1L, 2L)).thenReturn(List.of());
        when(mistakes.findByStudentIdAndCourseIdOrderByWrongCountDesc(2L, 1L))
                .thenReturn(List.of());
        when(attempts.findByStudentIdOrderByCreatedAtDesc(2L)).thenReturn(List.of());
        when(questions.findByCourseId(1L)).thenReturn(List.of());

        var cs = svc.forCourse(1L);

        assertNull(cs.avgScore(), "没有学情数据时均分必须是 null");
        assertTrue(cs.note().contains("还没有产生学情数据"));
    }

    @Test
    @DisplayName("同一知识点出现在多个计划里：取最低自评（保守口径）")
    void multiplePlansTakeLowestMastery() {
        when(reviewItems.findByCourseIdAndStudentId(1L, 2L)).thenReturn(List.of(
                item("死锁必要条件", 3),   // 上周自评熟练
                item("死锁必要条件", 0))); // 这周自评未学
        when(mistakes.findByStudentIdAndCourseIdOrderByWrongCountDesc(2L, 1L))
                .thenReturn(List.of());
        when(questions.findByCourseId(1L)).thenReturn(List.of());
        when(attempts.findByStudentIdOrderByCreatedAtDesc(2L)).thenReturn(List.of());

        StudentStats s = svc.forStudent(2L, 1L, null);

        assertEquals(1, s.weakPoints().size(), "同一知识点不该在薄弱列表里重复出现");
        assertEquals(0.0, (Double) s.weakPoints().get(0).get("masteryScore"), 0.001);
    }
}
