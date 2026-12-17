package com.zhidu.service.review;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhidu.common.GlobalExceptionHandler.NotFoundException;
import com.zhidu.entity.MistakeEntity;
import com.zhidu.entity.QuizAttemptEntity;
import com.zhidu.entity.QuizQuestionEntity;
import com.zhidu.entity.ReviewDayEntity;
import com.zhidu.entity.ReviewItemEntity;
import com.zhidu.entity.ReviewPlanEntity;
import com.zhidu.repository.MistakeRepository;
import com.zhidu.repository.QuizAttemptRepository;
import com.zhidu.repository.QuizQuestionRepository;
import com.zhidu.repository.ReviewDayRepository;
import com.zhidu.repository.ReviewItemRepository;
import com.zhidu.repository.ReviewPlanRepository;
import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.course.AuthzService;

/**
 * 复习计划业务。
 *
 * <h3>创建是异步的，查询是同步的</h3>
 * 考点抽取要串行调几十批 LLM，90 秒起步。所以 {@code create} 只做
 * "落一条 GENERATING 记录 + 投一个任务"，立刻返回 planId；
 * 真正的生成由 {@code ReviewGenerationJob} 异步完成。
 * 前端轮询 {@code GET /review-plans/{id}} 看 {@code status}。
 *
 * <h3>掌握度回写为什么重要</h3>
 * 学生自评掌握度后，如果下一次生成计划时不参考它，这个功能就只是个装饰。
 * 这里在 {@link #buildPoints} 里把 {@code mastery} 折算进权重——
 * 掌握度低的考点权重更高，会排到更前面。这样"自评"才闭环。
 */
@Service
public class ReviewPlanService {

    private static final Logger log = LoggerFactory.getLogger(ReviewPlanService.class);

    private final ReviewPlanRepository planRepository;
    private final ReviewDayRepository dayRepository;
    private final ReviewItemRepository itemRepository;
    private final QuizQuestionRepository questionRepository;
    private final QuizAttemptRepository attemptRepository;
    private final MistakeRepository mistakeRepository;
    private final AuthzService authzService;
    private final ObjectMapper mapper = new ObjectMapper();

    public ReviewPlanService(ReviewPlanRepository planRepository,
                             ReviewDayRepository dayRepository,
                             ReviewItemRepository itemRepository,
                             QuizQuestionRepository questionRepository,
                             QuizAttemptRepository attemptRepository,
                             MistakeRepository mistakeRepository,
                             AuthzService authzService) {
        this.planRepository = planRepository;
        this.dayRepository = dayRepository;
        this.itemRepository = itemRepository;
        this.questionRepository = questionRepository;
        this.attemptRepository = attemptRepository;
        this.mistakeRepository = mistakeRepository;
        this.authzService = authzService;
    }

    // ================================================================
    // 创建
    // ================================================================

    /**
     * 创建计划（只落记录，生成为异步）。
     *
     * @param courseId     课程
     * @param days         天数
     * @param dailyMinutes 每天分钟
     * @param title        标题，为空时自动生成
     * @param scope        范围（章节名列表等），可空表示整门课
     * @param startDate    开始日期，为空取今天
     */
    @Transactional
    public ReviewPlanEntity create(Long courseId, Integer days, Integer dailyMinutes,
                                   String title, Object scope, LocalDate startDate,
                                   CurrentUser.Principal me) {

        authzService.requireMember(courseId, me);

        int d = days == null ? 6 : days;
        int m = dailyMinutes == null ? 60 : dailyMinutes;
        if (d < 1 || d > 60) {
            throw new IllegalArgumentException("天数应在 1–60 之间");
        }
        if (m < 10 || m > 600) {
            throw new IllegalArgumentException("每日时长应在 10–600 分钟之间");
        }

        ReviewPlanEntity plan = new ReviewPlanEntity();
        plan.setCourseId(courseId);
        plan.setStudentId(me.userId());
        plan.setTitle(title == null || title.isBlank()
                ? "复习计划 · " + d + " 天"
                : title.trim());
        plan.setScopeJson(toJson(scope));
        plan.setStartDate(startDate == null ? LocalDate.now() : startDate);
        plan.setDays(d);
        plan.setDailyMinutes(m);
        // 先置 GENERATING：任务已经要投了，前端不该看到 PENDING 这个中间态
        plan.setStatus(ReviewPlanEntity.PlanStatus.GENERATING);
        plan.setCreatedAt(LocalDateTime.now());
        plan.setUpdatedAt(LocalDateTime.now());

        plan = planRepository.save(plan);
        log.info("创建复习计划 id={} course={} student={} {}天/{}分钟",
                plan.getId(), courseId, me.userId(), d, m);
        return plan;
    }

    // ================================================================
    // 查询
    // ================================================================

    @Transactional(readOnly = true)
    public List<ReviewPlanEntity> myPlans(Long courseId, CurrentUser.Principal me) {
        return courseId == null
                ? planRepository.findByStudentIdOrderByCreatedAtDesc(me.userId())
                : planRepository.findByStudentIdAndCourseIdOrderByCreatedAtDesc(
                        me.userId(), courseId);
    }

    /** 计划详情（含每日与每知识点）。只有本人能看。 */
    @Transactional(readOnly = true)
    public PlanDetail detail(Long planId, CurrentUser.Principal me) {
        ReviewPlanEntity plan = planRepository.findByIdAndStudentId(planId, me.userId())
                .orElseThrow(() -> new NotFoundException("复习计划不存在: " + planId));

        List<ReviewDayEntity> days = dayRepository.findByPlanIdOrderByDayIndexAsc(planId);
        List<DayDetail> dayDetails = new ArrayList<>(days.size());

        for (ReviewDayEntity day : days) {
            List<ReviewItemEntity> items = itemRepository.findByDayIdOrderBySeqAsc(day.getId());
            List<ItemDetail> itemDetails = new ArrayList<>(items.size());
            for (ReviewItemEntity item : items) {
                int questionCount = (int) questionRepository.countByReviewItemId(item.getId());
                itemDetails.add(new ItemDetail(
                        item.getId(), item.getKnowledgePoint(), item.getSummary(),
                        item.getEvidence(), item.getEstMinutes(),
                        item.getStatus().name(), item.getMastery(),
                        item.getSourceChunksJson(), questionCount));
            }
            dayDetails.add(new DayDetail(
                    day.getId(), day.getDayIndex(), day.getStudyDate().toString(),
                    day.getGoal(), day.getTotalMinutes(), day.getIsReviewDay(),
                    itemDetails));
        }

        return new PlanDetail(
                plan.getId(), plan.getCourseId(), plan.getTitle(),
                plan.getStartDate().toString(), plan.getDays(), plan.getDailyMinutes(),
                plan.getStatus().name(), plan.getErrorMsg(), dayDetails);
    }

    /** 某一天的安排。 */
    @Transactional(readOnly = true)
    public DayDetail day(Long planId, Long dayId, CurrentUser.Principal me) {
        PlanDetail all = detail(planId, me);
        return all.dayList().stream()
                .filter(d -> d.dayId().equals(dayId))
                .findFirst()
                .orElseThrow(() -> new NotFoundException("该计划下没有这一天: " + dayId));
    }

    /** 今天要做的事。没有今天的安排时返回 null（前端渲染"今天休息"）。 */
    @Transactional(readOnly = true)
    public DayDetail today(Long planId, CurrentUser.Principal me) {
        PlanDetail all = detail(planId, me);
        String today = LocalDate.now().toString();
        return all.dayList().stream()
                .filter(d -> today.equals(d.studyDate()))
                .findFirst()
                .orElse(null);
    }

    // ================================================================
    // 掌握度与答题
    // ================================================================

    /**
     * 更新掌握度（0–3）。
     *
     * <p>同时把 status 置为 DONE：学生既然能评掌握度，说明已经学完了。
     * 让他先点"完成"再评掌握度是多余的一次点击。
     */
    @Transactional
    public ReviewItemEntity updateMastery(Long itemId, int mastery, CurrentUser.Principal me) {
        if (mastery < 0 || mastery > 3) {
            throw new IllegalArgumentException("掌握度只能是 0–3");
        }
        ReviewItemEntity item = itemRepository.findById(itemId)
                .orElseThrow(() -> new NotFoundException("复习项不存在: " + itemId));
        requirePlanOwner(item.getPlanId(), me);

        item.setMastery(mastery);
        if (mastery > 0) {
            item.setStatus(ReviewItemEntity.ItemStatus.DONE);
        }
        itemRepository.save(item);
        log.debug("掌握度更新 item={} mastery={}", itemId, mastery);
        return item;
    }

    /** 跳过某个考点。 */
    @Transactional
    public ReviewItemEntity skip(Long itemId, CurrentUser.Principal me) {
        ReviewItemEntity item = itemRepository.findById(itemId)
                .orElseThrow(() -> new NotFoundException("复习项不存在: " + itemId));
        requirePlanOwner(item.getPlanId(), me);
        item.setStatus(ReviewItemEntity.ItemStatus.SKIPPED);
        itemRepository.save(item);
        return item;
    }

    /**
     * 提交一道题。
     *
     * <p>三件事在一个事务里：
     * <ol>
     *   <li>记 attempt（保留历史，用于统计与趋势）</li>
     *   <li>答错则 mistakes.wrong_count+1（次日回顾日的输入）</li>
     *   <li>返回对错 + 解析（前端即时反馈）</li>
     * </ol>
     *
     * <p><b>答案不下发前端</b>：{@code GET /review-plans/{id}} 里不含
     * {@code answer} 字段，只有提交后才返回 {@code correct} 与
     * {@code explanation}。否则学生在开发者工具里就能看到答案。
     */
    @Transactional
    public AttemptResult submitAttempt(Long questionId, int chosen, CurrentUser.Principal me) {
        QuizQuestionEntity q = questionRepository.findById(questionId)
                .orElseThrow(() -> new NotFoundException("题目不存在: " + questionId));

        if (chosen < 0 || chosen > 3) {
            throw new IllegalArgumentException("选项下标应为 0–3");
        }

        boolean correct = q.getAnswer() != null && q.getAnswer() == chosen;

        QuizAttemptEntity attempt = new QuizAttemptEntity();
        attempt.setQuestionId(questionId);
        attempt.setStudentId(me.userId());
        attempt.setChosen(chosen);
        attempt.setCorrect(correct);
        attempt.setCreatedAt(LocalDateTime.now());
        attemptRepository.save(attempt);

        // 错题聚合到知识点，供次日回顾日使用
        if (!correct && q.getKnowledgePoint() != null) {
            upsertMistake(me.userId(), q.getCourseId(), q.getKnowledgePoint());
        }

        List<String> options = parseOptions(q.getOptionsJson());
        return new AttemptResult(
                attempt.getId(), correct, chosen, q.getAnswer(),
                options, q.getExplanation(), q.getKnowledgePoint(),
                correct ? null : "已加入错题本，明天的回顾日会再练一次");
    }

    /**
     * 错题计数 +1 或新建。
     *
     * <p>用「先查后写」而不是 upsert SQL：MySQL 的
     * {@code INSERT ... ON DUPLICATE KEY UPDATE} 在 JPA 里要么写原生 SQL、
     * 要么靠 {@code @SQLInsert}，可读性差且不便移植到测试用的 H2。
     * 演示规模下并发写同一条 mistakes 的概率极低，
     * 唯一索引 {@code uk_mistake} 兜底（并发时后者插入失败，重试即可）。
     */
    private void upsertMistake(Long studentId, Long courseId, String knowledgePoint) {
        Optional<MistakeEntity> existing = mistakeRepository
                .findByStudentIdAndCourseIdAndKnowledgePoint(studentId, courseId, knowledgePoint);
        if (existing.isPresent()) {
            MistakeEntity m = existing.get();
            m.setWrongCount(m.getWrongCount() + 1);
            m.setLastWrongAt(LocalDateTime.now());
            mistakeRepository.save(m);
        } else {
            MistakeEntity m = new MistakeEntity();
            m.setStudentId(studentId);
            m.setCourseId(courseId);
            m.setKnowledgePoint(knowledgePoint);
            m.setWrongCount(1);
            m.setLastWrongAt(LocalDateTime.now());
            mistakeRepository.save(m);
        }
    }

    /**
     * 错题本。
     *
     * <p><b>为什么必须带上 mastery 与 reviewItemId</b>（2026-12-17 补）：
     * 错题本页面（M3 的 {@code views/mistake/}）要做两件事——按掌握度分组、
     * 让学生自己回写掌握度。缺这两个字段会分别导致：
     * <ul>
     *   <li>没有 {@code mastery} → 页面按 0 兜底 → <b>所有知识点都显示"完全不会"</b>，
     *       明明有些已经掌握了</li>
     *   <li>没有 {@code reviewItemId} → 掌握度按钮点了只能提示"缺少复习条目 ID"，
     *       功能等于不存在</li>
     * </ul>
     *
     * <p>错题表本身不存掌握度（那是复习条目的属性），所以要按
     * {@code knowledgePoint} 去该学生的复习项里找对应条目。同一知识点可能在
     * 多个计划里出现，取**最近一个计划**里的那条（按 planId 倒序的第一条），
     * 与页面"当前掌握度"的语义一致。
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> mistakes(Long courseId, CurrentUser.Principal me) {
        List<MistakeEntity> list = courseId == null
                ? mistakeRepository.findByStudentIdOrderByLastWrongAtDesc(me.userId())
                : mistakeRepository.findByStudentIdAndCourseIdOrderByWrongCountDesc(
                        me.userId(), courseId);

        // 一次性把该学生在这门课下的复习项捞出来，按知识点建索引，
        // 避免在循环里逐条查库（N+1）。courseId 为 null 时退化为不查。
        Map<String, ReviewItemEntity> byPoint = new HashMap<>();
        if (courseId != null) {
            for (ReviewItemEntity it : itemRepository.findByCourseIdAndStudentId(
                    courseId, me.userId())) {
                // findByCourseIdAndStudentId 已按 planId desc 排序，
                // 第一次出现的即"最近计划里的那条"，后面的不覆盖
                byPoint.putIfAbsent(it.getKnowledgePoint(), it);
            }
        }

        List<Map<String, Object>> out = new ArrayList<>(list.size());
        for (MistakeEntity m : list) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", m.getId());
            item.put("courseId", m.getCourseId());
            item.put("knowledgePoint", m.getKnowledgePoint());
            item.put("wrongCount", m.getWrongCount());
            item.put("lastWrongAt", m.getLastWrongAt().toString());

            ReviewItemEntity it = byPoint.get(m.getKnowledgePoint());
            if (it != null) {
                item.put("reviewItemId", String.valueOf(it.getId()));
                item.put("mastery", it.getMastery() == null ? 0 : it.getMastery());
            } else {
                // 还没排进复习计划的知识点：reviewItemId 明确给 null（不是缺字段），
                // mastery 给 null 而不是 0 —— 让前端能区分"没评估过"和"确实不会"。
                // 页面当前对 null 的兜底是按 0 处理，行为不变，但语义是对的。
                item.put("reviewItemId", null);
                item.put("mastery", null);
            }
            out.add(item);
        }
        return out;
    }

    /** 删除计划（级联删每日、每项、题目）。 */
    @Transactional
    public void delete(Long planId, CurrentUser.Principal me) {
        ReviewPlanEntity plan = planRepository.findByIdAndStudentId(planId, me.userId())
                .orElseThrow(() -> new NotFoundException("复习计划不存在: " + planId));

        // 手工级联：schema 里 review_days / review_items 有 ON DELETE CASCADE，
        // 但 quiz_questions 的 review_item_id 没有外键约束，必须手动清，
        // 否则会留下孤儿题目（列表里查不到但表里一直涨）
        for (ReviewDayEntity day : dayRepository.findByPlanIdOrderByDayIndexAsc(planId)) {
            for (ReviewItemEntity item : itemRepository.findByDayIdOrderBySeqAsc(day.getId())) {
                List<QuizQuestionEntity> qs =
                        questionRepository.findByReviewItemIdOrderByDifficultyAscIdAsc(item.getId());
                if (!qs.isEmpty()) {
                    questionRepository.deleteAll(qs);
                }
            }
        }
        itemRepository.deleteAll(itemRepository.findByPlanIdOrderBySeqAsc(planId));
        dayRepository.deleteAll(dayRepository.findByPlanIdOrderByDayIndexAsc(planId));
        planRepository.delete(plan);

        log.info("删除复习计划 id={}", planId);
    }

    // ================================================================
    // 生成（由异步任务调用）
    // ================================================================

    /**
     * 落地生成结果：写 review_days + review_items。
     *
     * <p>由 {@code ReviewGenerationJob} 在考点抽取与排期完成后调用，
     * 单独抽成方法是为了让"生成算法"与"落库"解耦——
     * 算法部分（{@link ReviewScheduler}）可以在没有数据库的情况下测试。
     *
     * @param schedule  排期结果
     * @param summaries 考点名 → 摘要（缺失时用考点名兜底）
     * @param evidences 考点名 → 原文摘抄
     * @param sourceChunkIds 考点名 → chunk id 列表
     */
    @Transactional
    public void persistSchedule(Long planId,
                                List<ReviewScheduler.ScheduledDay> schedule,
                                Map<String, String> summaries,
                                Map<String, String> evidences,
                                Map<String, List<Long>> sourceChunkIds) {

        ReviewPlanEntity plan = planRepository.findById(planId)
                .orElseThrow(() -> new NotFoundException("复习计划不存在: " + planId));

        // 幂等：重复生成时先清掉旧数据，避免出现两套日程
        dayRepository.deleteAll(dayRepository.findByPlanIdOrderByDayIndexAsc(planId));
        itemRepository.deleteAll(itemRepository.findByPlanIdOrderBySeqAsc(planId));

        int totalItems = 0;
        for (ReviewScheduler.ScheduledDay sd : schedule) {
            ReviewDayEntity day = new ReviewDayEntity();
            day.setPlanId(planId);
            day.setDayIndex(sd.dayIndex());
            day.setStudyDate(sd.date());
            day.setGoal(sd.goal());
            day.setTotalMinutes(sd.totalMinutes());
            day.setIsReviewDay(sd.reviewDay());
            day = dayRepository.save(day);

            int seq = 0;
            for (String point : sd.points()) {
                ReviewItemEntity item = new ReviewItemEntity();
                item.setDayId(day.getId());
                item.setPlanId(planId);
                item.setKnowledgePoint(point);
                String summary = summaries.get(point);
                item.setSummary(summary);
                item.setEvidence(evidences.get(point));
                item.setSourceChunksJson(toJson(sourceChunkIds.get(point)));
                item.setEstMinutes(ReviewScheduler.estimateMinutes(summary));
                item.setStatus(ReviewItemEntity.ItemStatus.TODO);
                item.setMastery(0);
                item.setSeq(seq++);
                itemRepository.save(item);
                totalItems++;
            }
        }

        plan.setStatus(ReviewPlanEntity.PlanStatus.READY);
        plan.setErrorMsg(null);
        plan.setUpdatedAt(LocalDateTime.now());
        planRepository.save(plan);

        log.info("计划 {} 生成完成：{} 天 / {} 个复习项", planId, schedule.size(), totalItems);
    }

    /** 标记生成失败，让前端能显示原因而不是永远转圈。 */
    @Transactional
    public void markFailed(Long planId, String errorMsg) {
        planRepository.findById(planId).ifPresent(plan -> {
            plan.setStatus(ReviewPlanEntity.PlanStatus.FAILED);
            plan.setErrorMsg(errorMsg == null ? "生成失败" : truncate(errorMsg, 1000));
            plan.setUpdatedAt(LocalDateTime.now());
            planRepository.save(plan);
        });
    }

    /**
     * 从已有数据组装考点列表，供排期使用。
     *
     * <p>掌握度折算进权重：{@code mastery=0/1} 权重 ×1.3、{@code 2} ×1.0、
     * {@code 3} ×0.7。这样自评"模糊"的考点会往前排，
     * 自评"熟练"的往后靠——自评才有意义。
     */
    public List<ReviewScheduler.Point> buildPoints(List<ReviewItemEntity> historyItems,
                                                   List<String> mistakePoints) {
        Map<String, ReviewScheduler.Point> merged = new LinkedHashMap<>();
        Map<String, Integer> bestMastery = new LinkedHashMap<>();

        for (ReviewItemEntity it : historyItems) {
            String name = it.getKnowledgePoint();
            int mastery = it.getMastery() == null ? 0 : it.getMastery();
            // 同一考点在多个历史计划里出现时取最高掌握度（学生会进步）
            bestMastery.merge(name, mastery, Math::max);
            merged.putIfAbsent(name, new ReviewScheduler.Point(
                    name, 1.0, it.getEstMinutes() == null ? 8 : it.getEstMinutes(), false));
        }

        List<ReviewScheduler.Point> out = new ArrayList<>(merged.size());
        for (ReviewScheduler.Point p : merged.values()) {
            int mastery = bestMastery.getOrDefault(p.name(), 0);
            double factor = switch (mastery) {
                case 0, 1 -> 1.3;
                case 2 -> 1.0;
                default -> 0.7;
            };
            out.add(new ReviewScheduler.Point(
                    p.name(), p.weight() * factor, p.minutes(),
                    mistakePoints != null && mistakePoints.contains(p.name())));
        }
        return out;
    }

    // ================================================================
    // 内部
    // ================================================================

    private void requirePlanOwner(Long planId, CurrentUser.Principal me) {
        planRepository.findByIdAndStudentId(planId, me.userId())
                .orElseThrow(() -> new CurrentUser.ForbiddenException("无权访问他人的复习计划"));
    }

    private String toJson(Object o) {
        if (o == null) {
            return null;
        }
        try {
            return mapper.writeValueAsString(o);
        } catch (Exception e) {
            log.warn("JSON 序列化失败: {}", e.getMessage());
            return null;
        }
    }

    private List<String> parseOptions(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return mapper.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {
            });
        } catch (Exception e) {
            log.warn("选项 JSON 解析失败: {}", e.getMessage());
            return List.of();
        }
    }

    private static String truncate(String s, int max) {
        return s == null ? null : (s.length() <= max ? s : s.substring(0, max));
    }

    // ================================================================
    // 视图 record
    // ================================================================

    /**
     * 计划详情。
     *
     * <p>{@code dayCount} 是"计划几天"（数量），{@code dayList} 是"每天的内容"。
     * 这两个概念早期同名 {@code days}，导致 {@code detail.days().stream()}
     * 编译不过（拿到的是 Integer）——名字必须区分开。
     */
    public record PlanDetail(Long planId, Long courseId, String title, String startDate,
                             Integer dayCount, Integer dailyMinutes, String status,
                             String errorMsg, List<DayDetail> dayList) {
    }

    public record DayDetail(Long dayId, Integer dayIndex, String studyDate, String goal,
                            Integer totalMinutes, Boolean reviewDay, List<ItemDetail> items) {
    }

    public record ItemDetail(Long itemId, String knowledgePoint, String summary,
                             String evidence, Integer estMinutes, String status,
                             Integer mastery, String sourceChunksJson, Integer questionCount) {
    }

    public record AttemptResult(Long attemptId, boolean correct, int chosen, int answer,
                                List<String> options, String explanation,
                                String knowledgePoint, String hint) {
    }
}
