package com.zhidu.service.review;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.zhidu.entity.ChunkEntity;
import com.zhidu.entity.QuizQuestionEntity;
import com.zhidu.entity.ReviewDayEntity;
import com.zhidu.entity.ReviewItemEntity;
import com.zhidu.entity.ReviewPlanEntity;
import com.zhidu.repository.ChunkRepository;
import com.zhidu.repository.QuizQuestionRepository;
import com.zhidu.repository.ReviewDayRepository;
import com.zhidu.repository.ReviewItemRepository;
import com.zhidu.repository.ReviewPlanRepository;
import com.zhidu.service.auth.CurrentUser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 规则出题器。
 *
 * <p>用内存替身跑 repository（与项目里其它 Service 测试一致的口径），
 * 不连数据库：要验的是<b>出题策略</b>——正确项来自原文、干扰项来自其它考点、
 * 答案位置随机、素材不足就拒绝出题。这些都与数据库无关。
 *
 * <p>替身做成"真的存起来"（{@code Map} 里放实体），而不是
 * {@code when(...).thenReturn(固定值)}：因为出题逻辑会先查已有题目再决定
 * 要不要补，用固定返回值测不出"第二次取题不该重复落库"。
 */
class QuizServiceTest {

    private ReviewPlanRepository planRepo;
    private ReviewDayRepository dayRepo;
    private ReviewItemRepository itemRepo;
    private QuizQuestionRepository questionRepo;
    private ChunkRepository chunkRepo;

    private final Map<Long, ReviewPlanEntity> plans = new LinkedHashMap<>();
    private final Map<Long, ReviewDayEntity> days = new LinkedHashMap<>();
    private final Map<Long, ReviewItemEntity> items = new LinkedHashMap<>();
    private final Map<Long, QuizQuestionEntity> questions = new LinkedHashMap<>();
    private final List<ChunkEntity> chunks = new ArrayList<>();
    private final AtomicLong seq = new AtomicLong(1);

    private QuizService quizService;

    @BeforeEach
    void setUp() {
        planRepo = mock(ReviewPlanRepository.class);
        dayRepo = mock(ReviewDayRepository.class);
        itemRepo = mock(ReviewItemRepository.class);
        questionRepo = mock(QuizQuestionRepository.class);
        chunkRepo = mock(ChunkRepository.class);

        plans.clear();
        days.clear();
        items.clear();
        questions.clear();
        chunks.clear();

        wirePlanRepo();
        wireDayRepo();
        wireItemRepo();
        wireQuestionRepo();
        wireChunkRepo();

        quizService = new QuizService(planRepo, dayRepo, itemRepo, questionRepo,
                chunkRepo, new Random(7));
    }

    // ================================================================
    // 替身
    // ================================================================

    private void wirePlanRepo() {
        when(planRepo.findById(anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(plans.get(inv.getArgument(0, Long.class))));
        when(planRepo.findByIdAndStudentId(anyLong(), anyLong()))
                .thenAnswer(inv -> {
                    Long id = inv.getArgument(0);
                    Long sid = inv.getArgument(1);
                    ReviewPlanEntity p = plans.get(id);
                    return p != null && sid.equals(p.getStudentId())
                            ? Optional.of(p) : Optional.empty();
                });
        when(planRepo.save(any(ReviewPlanEntity.class))).thenAnswer(inv -> {
            ReviewPlanEntity p = inv.getArgument(0);
            if (p.getId() == null) {
                p.setId(seq.getAndIncrement());
            }
            plans.put(p.getId(), p);
            return p;
        });
    }

    private void wireDayRepo() {
        when(dayRepo.findById(anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(days.get(inv.getArgument(0, Long.class))));
        when(dayRepo.save(any(ReviewDayEntity.class))).thenAnswer(inv -> {
            ReviewDayEntity d = inv.getArgument(0);
            if (d.getId() == null) {
                d.setId(seq.getAndIncrement());
            }
            days.put(d.getId(), d);
            return d;
        });
        when(dayRepo.findByPlanIdOrderByDayIndexAsc(anyLong()))
                .thenAnswer(inv -> {
                    Long planId = inv.getArgument(0);
                    return days.values().stream()
                            .filter(d -> planId.equals(d.getPlanId()))
                            .sorted((a, b) -> Integer.compare(a.getDayIndex(), b.getDayIndex()))
                            .toList();
                });
    }

    private void wireItemRepo() {
        when(itemRepo.findById(anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(items.get(inv.getArgument(0, Long.class))));
        when(itemRepo.save(any(ReviewItemEntity.class))).thenAnswer(inv -> {
            ReviewItemEntity it = inv.getArgument(0);
            if (it.getId() == null) {
                it.setId(seq.getAndIncrement());
            }
            items.put(it.getId(), it);
            return it;
        });
        when(itemRepo.findByPlanIdOrderBySeqAsc(anyLong()))
                .thenAnswer(inv -> {
                    Long planId = inv.getArgument(0);
                    return items.values().stream()
                            .filter(i -> planId.equals(i.getPlanId()))
                            .sorted((a, b) -> Integer.compare(a.getSeq(), b.getSeq()))
                            .toList();
                });
        when(itemRepo.findByDayIdOrderBySeqAsc(anyLong()))
                .thenAnswer(inv -> {
                    Long dayId = inv.getArgument(0);
                    return items.values().stream()
                            .filter(i -> dayId.equals(i.getDayId()))
                            .sorted((a, b) -> Integer.compare(a.getSeq(), b.getSeq()))
                            .toList();
                });
        when(itemRepo.findByCourseId(anyLong()))
                .thenAnswer(inv -> {
                    Long courseId = inv.getArgument(0);
                    List<ReviewItemEntity> out = new ArrayList<>();
                    for (ReviewItemEntity it : items.values()) {
                        ReviewPlanEntity p = plans.get(it.getPlanId());
                        if (p != null && courseId.equals(p.getCourseId())) {
                            out.add(it);
                        }
                    }
                    return out;
                });
    }

    private void wireQuestionRepo() {
        when(questionRepo.save(any(QuizQuestionEntity.class))).thenAnswer(inv -> {
            QuizQuestionEntity q = inv.getArgument(0);
            if (q.getId() == null) {
                q.setId(seq.getAndIncrement());
            }
            questions.put(q.getId(), q);
            return q;
        });
        when(questionRepo.findById(anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(questions.get(inv.getArgument(0, Long.class))));
        when(questionRepo.findByReviewItemIdOrderByDifficultyAscIdAsc(anyLong()))
                .thenAnswer(inv -> {
                    Long itemId = inv.getArgument(0);
                    return questions.values().stream()
                            .filter(q -> itemId.equals(q.getReviewItemId()))
                            .toList();
                });
        when(questionRepo.countByReviewItemId(anyLong()))
                .thenAnswer(inv -> {
                    Long itemId = inv.getArgument(0);
                    return questions.values().stream()
                            .filter(q -> itemId.equals(q.getReviewItemId()))
                            .count();
                });
        when(questionRepo.findByCourseIdOrderByIdDesc(anyLong()))
                .thenAnswer(inv -> {
                    Long courseId = inv.getArgument(0);
                    return questions.values().stream()
                            .filter(q -> courseId.equals(q.getCourseId()))
                            .toList();
                });
    }

    private void wireChunkRepo() {
        when(chunkRepo.findAllByCourseId(anyLong()))
                .thenAnswer(inv -> {
                    Long courseId = inv.getArgument(0);
                    return chunks.stream()
                            .filter(c -> courseId.equals(c.getCourseId()))
                            .toList();
                });
    }

    // ================================================================
    // 造数据
    // ================================================================

    private ReviewPlanEntity seedPlan(Long studentId, int itemCount) {
        return seedPlan(studentId, itemCount, ReviewPlanEntity.PlanStatus.READY);
    }

    private ReviewPlanEntity seedPlan(Long studentId, int itemCount,
                                      ReviewPlanEntity.PlanStatus status) {
        ReviewPlanEntity plan = new ReviewPlanEntity();
        plan.setCourseId(1L);
        plan.setStudentId(studentId);
        plan.setTitle("测试计划");
        plan.setStartDate(LocalDate.now());
        plan.setDays(5);
        plan.setDailyMinutes(60);
        plan.setStatus(status);
        plan.setCreatedAt(LocalDateTime.now());
        plan.setUpdatedAt(LocalDateTime.now());
        plan = planRepo.save(plan);

        ReviewDayEntity day = new ReviewDayEntity();
        day.setPlanId(plan.getId());
        day.setDayIndex(1);
        day.setStudyDate(LocalDate.now());
        day.setGoal("第一天");
        day.setTotalMinutes(60);
        day.setIsReviewDay(false);
        dayRepo.save(day);

        for (int i = 0; i < itemCount; i++) {
            ReviewItemEntity item = new ReviewItemEntity();
            item.setDayId(day.getId());
            item.setPlanId(plan.getId());
            item.setKnowledgePoint("考点" + i);
            item.setSummary("这是关于考点" + i + "的摘要，描述了它的核心内容与适用场景。");
            item.setEvidence("原文第十页写道：考点" + i + "是指在调度过程中必须满足的条件。");
            item.setEstMinutes(8);
            item.setSeq(i);
            itemRepo.save(item);
        }
        return plan;
    }

    private static CurrentUser.Principal me(Long uid) {
        return new CurrentUser.Principal(uid, "student" + uid, "STUDENT", "学生" + uid);
    }

    // ================================================================
    // 用例
    // ================================================================

    @Test
    @DisplayName("有考点的计划能自动出题，每题有题干和至少两个选项")
    void generatesQuestions() {
        ReviewPlanEntity plan = seedPlan(7L, 4);

        QuizService.QuizSet set = quizService.quizOfPlan(plan.getId(), null, 5, me(7L));

        assertEquals(4, set.questions().size(), "每个考点一道，共 4 道");
        for (QuizService.QuestionView q : set.questions()) {
            assertNotNull(q.stem());
            assertTrue(q.stem().contains("「"), "题干应点名考点：" + q.stem());
            assertTrue(q.options().size() >= 2, "选项至少两个，实际 " + q.options().size());
        }
    }

    @Test
    @DisplayName("CRITICAL：取题响应里没有答案")
    void noAnswerLeak() {
        ReviewPlanEntity plan = seedPlan(7L, 2);
        QuizService.QuizSet set = quizService.quizOfPlan(plan.getId(), null, 5, me(7L));

        for (QuizService.QuestionView q : set.questions()) {
            assertFalse(q.options().stream().anyMatch(o -> o.startsWith("答案")),
                    "选项里不该出现答案提示：" + q.options());
            assertFalse(q.stem().contains("正确答案"), "题干不该泄露答案");
        }
    }

    @Test
    @DisplayName("重复取题不会重复落库（幂等）")
    void idempotent() {
        ReviewPlanEntity plan = seedPlan(7L, 3);

        quizService.quizOfPlan(plan.getId(), null, 5, me(7L));
        long afterFirst = questions.size();

        quizService.quizOfPlan(plan.getId(), null, 5, me(7L));
        assertEquals(afterFirst, questions.size(), "第二次取题不该再新增");
        assertEquals(3, afterFirst);
    }

    @Test
    @DisplayName("显式补题会新增，但同一考点封顶 5 道")
    void capsAtFivePerItem() {
        ReviewPlanEntity plan = seedPlan(7L, 1);
        Long itemId = itemRepo.findByPlanIdOrderBySeqAsc(plan.getId()).get(0).getId();

        for (int round = 0; round < 8; round++) {
            quizService.generateForPlan(plan.getId(), null, me(7L));
        }

        assertEquals(5, questionRepo.countByReviewItemId(itemId), "反复点不该无限增长");
    }

    @Test
    @DisplayName("正确选项来自该考点的原文或摘要")
    void correctOptionFromSource() {
        ReviewPlanEntity plan = seedPlan(7L, 4);
        QuizService.QuizSet set = quizService.quizOfPlan(plan.getId(), null, 5, me(7L));

        for (QuizService.QuestionView q : set.questions()) {
            QuizQuestionEntity e = questions.get(q.id());
            String correct = q.options().get(e.getAnswer());

            ReviewItemEntity item = items.get(e.getReviewItemId());
            String source = (item.getEvidence() == null ? "" : item.getEvidence())
                    + (item.getSummary() == null ? "" : item.getSummary());

            // 选项可能被截断，取前 10 字比对即可
            String probe = correct.substring(0, Math.min(10, correct.length()));
            assertTrue(source.contains(probe),
                    "正确项应能在考点原文里找到。选项=" + correct + "\n来源=" + source);
        }
    }

    @Test
    @DisplayName("答案下标合法且位置被打乱")
    void answerIndexValidAndShuffled() {
        ReviewPlanEntity plan = seedPlan(7L, 6);
        quizService.quizOfPlan(plan.getId(), null, 10, me(7L));

        for (QuizQuestionEntity q : questions.values()) {
            int n = parseOptions(q.getOptionsJson()).size();
            assertTrue(q.getAnswer() >= 0 && q.getAnswer() < n,
                    "答案下标必须在选项范围内：" + q.getAnswer() + " / " + n);
        }
        long distinct = questions.values().stream()
                .map(QuizQuestionEntity::getAnswer).distinct().count();
        assertTrue(distinct >= 2, "答案位置应被打乱，实际只有 " + distinct + " 种");
    }

    @Test
    @DisplayName("计划生成中时返回空题 + 说明，不抛异常")
    void generatingPlanReturnsNote() {
        ReviewPlanEntity plan = seedPlan(7L, 2, ReviewPlanEntity.PlanStatus.GENERATING);

        QuizService.QuizSet set = quizService.quizOfPlan(plan.getId(), null, 5, me(7L));
        assertTrue(set.questions().isEmpty());
        assertTrue(set.note().contains("生成中"), "实际提示：" + set.note());
    }

    @Test
    @DisplayName("考点既无摘要也无原文时拒绝出题——编题比没题更糟")
    void noMaterialNoQuestion() {
        ReviewPlanEntity plan = seedPlan(7L, 0);
        ReviewDayEntity day = dayRepo.findByPlanIdOrderByDayIndexAsc(plan.getId()).get(0);

        ReviewItemEntity empty = new ReviewItemEntity();
        empty.setDayId(day.getId());
        empty.setPlanId(plan.getId());
        empty.setKnowledgePoint("空考点");
        empty.setSummary("");
        empty.setEvidence("");
        empty.setEstMinutes(8);
        empty.setSeq(0);
        itemRepo.save(empty);

        assertTrue(quizService.quizOfItem(empty.getId(), me(7L)).isEmpty());
        assertEquals(0, questions.size(), "不该落任何题目");
    }

    @Test
    @DisplayName("只有摘要没有原文时仍能出题")
    void fallsBackToSummary() {
        ReviewPlanEntity plan = seedPlan(7L, 3);
        ReviewItemEntity first = itemRepo.findByPlanIdOrderBySeqAsc(plan.getId()).get(0);
        first.setEvidence(null);
        itemRepo.save(first);

        List<QuizService.QuestionView> got = quizService.quizOfItem(first.getId(), me(7L));
        assertEquals(1, got.size());
        assertTrue(got.get(0).options().size() >= 2);
    }

    @Test
    @DisplayName("不能给别人的复习项出题")
    void forbiddenForOthers() {
        ReviewPlanEntity plan = seedPlan(7L, 2);
        Long itemId = itemRepo.findByPlanIdOrderBySeqAsc(plan.getId()).get(0).getId();

        assertThrows(CurrentUser.ForbiddenException.class,
                () -> quizService.quizOfItem(itemId, me(99L)));
    }

    @Test
    @DisplayName("考点不够时用同课程切片原文补干扰项")
    void distractorFromChunks() {
        ReviewPlanEntity plan = seedPlan(7L, 1);

        ChunkEntity c = new ChunkEntity();
        c.setId(900L);
        c.setDocumentId(1L);
        c.setCourseId(1L);
        c.setChunkIndex(0);
        c.setText("处理机调度的目标是提高资源利用率，同时保证响应时间与公平性。");
        c.setPageNo(12);
        chunks.add(c);

        QuizService.QuizSet set = quizService.quizOfPlan(plan.getId(), null, 5, me(7L));
        assertEquals(1, set.questions().size());
        assertTrue(set.questions().get(0).options().size() >= 2,
                "应能用切片原文补出干扰项，实际：" + set.questions().get(0).options());
    }

    @Test
    @DisplayName("按天取题只取当天的考点")
    void quizByDay() {
        ReviewPlanEntity plan = seedPlan(7L, 3);
        Long dayId = dayRepo.findByPlanIdOrderByDayIndexAsc(plan.getId()).get(0).getId();

        QuizService.QuizSet set = quizService.quizOfPlan(plan.getId(), dayId, 10, me(7L));
        assertEquals(3, set.questions().size());
        assertEquals(dayId, set.dayId());
    }

    @Test
    @DisplayName("不属于该计划的 dayId 被拒绝")
    void dayMustBelongToPlan() {
        ReviewPlanEntity plan = seedPlan(7L, 2);
        ReviewPlanEntity other = seedPlan(8L, 2);
        Long otherDayId = dayRepo.findByPlanIdOrderByDayIndexAsc(other.getId()).get(0).getId();

        assertThrows(IllegalArgumentException.class,
                () -> quizService.quizOfPlan(plan.getId(), otherDayId, 5, me(7L)));
    }

    @Test
    @DisplayName("固定种子下出题结果可复现")
    void deterministicWithSeed() {
        ReviewPlanEntity plan = seedPlan(7L, 3);

        QuizService a = new QuizService(planRepo, dayRepo, itemRepo, questionRepo,
                chunkRepo, new Random(42));
        QuizService b = new QuizService(planRepo, dayRepo, itemRepo, questionRepo,
                chunkRepo, new Random(42));

        QuizService.QuizSet first = a.quizOfPlan(plan.getId(), null, 3, me(7L));
        QuizService.QuizSet second = b.quizOfPlan(plan.getId(), null, 3, me(7L));

        assertEquals(first.questions().size(), second.questions().size());
        for (int i = 0; i < first.questions().size(); i++) {
            assertEquals(first.questions().get(i).options(),
                    second.questions().get(i).options(),
                    "同一种子应得到同样的选项顺序");
        }
    }

    @Test
    @DisplayName("limit 生效：只出指定数量的题")
    void limitRespected() {
        ReviewPlanEntity plan = seedPlan(7L, 5);

        assertEquals(1, quizService.quizOfPlan(plan.getId(), null, 1, me(7L))
                .questions().size());
    }

    @Test
    @DisplayName("题目能追溯到 source_chunk_id")
    void questionTracesToChunk() {
        ReviewPlanEntity plan = seedPlan(7L, 2);
        ReviewItemEntity item = itemRepo.findByPlanIdOrderBySeqAsc(plan.getId()).get(0);
        item.setSourceChunksJson("[321, 322]");
        itemRepo.save(item);

        quizService.quizOfItem(item.getId(), me(7L));

        QuizQuestionEntity q = questions.values().stream()
                .filter(x -> item.getId().equals(x.getReviewItemId()))
                .findFirst().orElseThrow();
        assertEquals(321L, q.getSourceChunkId(), "应取 JSON 里第一个 chunk id");
    }

    /** 出题器写的是 ["a","b"] 这种简单数组，够这里判断选项数量即可。 */
    private static List<String> parseOptions(String json) {
        String t = json.trim();
        if (t.startsWith("[")) {
            t = t.substring(1);
        }
        if (t.endsWith("]")) {
            t = t.substring(0, t.length() - 1);
        }
        if (t.isBlank()) {
            return List.of();
        }
        return List.of(t.split("\",\""));
    }
}
