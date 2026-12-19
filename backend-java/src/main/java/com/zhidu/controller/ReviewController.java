package com.zhidu.controller;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.zhidu.common.ApiResponse;
import com.zhidu.entity.ReviewPlanEntity;
import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.review.QuizService;
import com.zhidu.service.review.ReviewGenerationJob;
import com.zhidu.service.review.ReviewPlanService;

/**
 * 复习接口（docs/08 §3.6）。
 *
 * <pre>
 * GET    /api/v1/review-plans?courseId=        我的计划
 * POST   /api/v1/review-plans                  创建（202）
 * GET    /api/v1/review-plans/{id}             详情
 * DELETE /api/v1/review-plans/{id}             删除
 * GET    /api/v1/review-plans/{id}/days        每日安排
 * PATCH  /api/v1/review-items/{id}             更新掌握度
 * POST   /api/v1/quiz-attempts                 提交答题
 * GET    /api/v1/mistakes?courseId=            错题本
 * </pre>
 *
 * <h3>创建为什么返回 202 而不是 201</h3>
 * 201 意味着"资源已创建且可用"。但这里创建完是 {@code GENERATING} 状态，
 * 内容还没生成好。202 Accepted 的语义正好是"请求已接受，处理未完成"，
 * 前端据此知道要轮询。
 */
@RestController
public class ReviewController {

    private final ReviewPlanService planService;
    private final ReviewGenerationJob generationJob;
    private final QuizService quizService;

    public ReviewController(ReviewPlanService planService,
                            ReviewGenerationJob generationJob,
                            QuizService quizService) {
        this.planService = planService;
        this.generationJob = generationJob;
        this.quizService = quizService;
    }

    // ================================================================
    // 计划
    // ================================================================

    @GetMapping("/api/v1/review-plans")
    public ApiResponse<Map<String, Object>> list(
            @RequestParam(name = "courseId", required = false) Long courseId) {

        CurrentUser.Principal me = CurrentUser.require();
        List<ReviewPlanEntity> plans = planService.myPlans(courseId, me);

        List<Map<String, Object>> items = new ArrayList<>(plans.size());
        for (ReviewPlanEntity p : plans) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.getId());
            m.put("courseId", p.getCourseId());
            m.put("title", p.getTitle());
            m.put("startDate", p.getStartDate().toString());
            m.put("days", p.getDays());
            m.put("dailyMinutes", p.getDailyMinutes());
            m.put("status", p.getStatus().name());
            m.put("errorMsg", p.getErrorMsg());
            m.put("createdAt", p.getCreatedAt().toString());
            items.add(m);
        }
        return ApiResponse.ok(Map.of("items", items, "total", items.size()));
    }

    /**
     * 创建计划。
     *
     * <p>请求体：
     * <pre>{"courseId":1,"days":6,"dailyMinutes":60,"title":"期末冲刺","scope":["第3章"]}</pre>
     */
    @PostMapping("/api/v1/review-plans")
    public ApiResponse<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        CurrentUser.Principal me = CurrentUser.require();

        Long courseId = lng(body.get("courseId"));
        if (courseId == null) {
            throw new IllegalArgumentException("courseId 不能为空");
        }
        Integer days = lng(body.get("days")) == null ? null : lng(body.get("days")).intValue();
        Integer dailyMinutes = lng(body.get("dailyMinutes")) == null
                ? null : lng(body.get("dailyMinutes")).intValue();

        LocalDate startDate = null;
        String rawDate = str(body.get("startDate"));
        if (rawDate != null && !rawDate.isBlank()) {
            startDate = LocalDate.parse(rawDate);
        }

        ReviewPlanEntity plan = planService.create(
                courseId, days, dailyMinutes,
                str(body.get("title")),
                body.get("scope"),
                startDate, me);

        // 投生成任务：这一步是"异步"的关键。不投的话计划永远是 GENERATING，
        // 前端会一直轮询到一个没有内容的详情页。
        generationJob.enqueue(plan.getId(), plan.getCourseId(), plan.getStudentId());

        // 202 的语义：请求已接受，内容生成中
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("planId", plan.getId());
        data.put("status", plan.getStatus().name());
        data.put("poll", "/api/v1/review-plans/" + plan.getId());
        return ApiResponse.ok(data);
    }

    @GetMapping("/api/v1/review-plans/{id}")
    public ApiResponse<ReviewPlanService.PlanDetail> detail(@PathVariable Long id) {
        CurrentUser.Principal me = CurrentUser.require();
        return ApiResponse.ok(planService.detail(id, me));
    }

    @DeleteMapping("/api/v1/review-plans/{id}")
    public ApiResponse<Map<String, Object>> delete(@PathVariable Long id) {
        CurrentUser.Principal me = CurrentUser.require();
        planService.delete(id, me);
        return ApiResponse.ok(Map.of("ok", true));
    }

    /**
     * 每日安排。
     *
     * <p>带 {@code ?today=true} 时只返回今天那一天（前端"今日"页用），
     * 没有今天的安排就返回 {@code day: null}——不是 404，
     * 因为"计划存在但今天没内容"是正常状态。
     */
    @GetMapping("/api/v1/review-plans/{id}/days")
    public ApiResponse<Map<String, Object>> days(
            @PathVariable Long id,
            @RequestParam(name = "today", defaultValue = "false") boolean todayOnly) {

        CurrentUser.Principal me = CurrentUser.require();

        if (todayOnly) {
            ReviewPlanService.DayDetail d = planService.today(id, me);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("planId", id);
            data.put("date", LocalDate.now().toString());
            data.put("day", d);
            return ApiResponse.ok(data);
        }

        ReviewPlanService.PlanDetail detail = planService.detail(id, me);
        return ApiResponse.ok(Map.of("planId", id, "days", detail.dayList()));
    }

    @GetMapping("/api/v1/review-plans/{id}/days/{dayId}")
    public ApiResponse<ReviewPlanService.DayDetail> day(@PathVariable Long id,
                                                        @PathVariable Long dayId) {
        CurrentUser.Principal me = CurrentUser.require();
        return ApiResponse.ok(planService.day(id, dayId, me));
    }

    // ================================================================
    // 复习项
    // ================================================================

    /**
     * 更新掌握度 / 跳过。
     *
     * <p>掌握度是 review_items 的一个字段，所以用 PATCH 改这个资源。
     * 请求体 {@code {"mastery":2}} 或 {@code {"status":"SKIPPED"}}。
     */
    @PatchMapping("/api/v1/review-items/{id}")
    public ApiResponse<Map<String, Object>> patchItem(@PathVariable Long id,
                                                      @RequestBody Map<String, Object> body) {
        CurrentUser.Principal me = CurrentUser.require();

        if (body.containsKey("mastery")) {
            Long raw = lng(body.get("mastery"));
            if (raw == null) {
                throw new IllegalArgumentException("mastery 不能为 null");
            }
            var item = planService.updateMastery(id, raw.intValue(), me);
            return ApiResponse.ok(Map.of(
                    "itemId", item.getId(),
                    "mastery", item.getMastery(),
                    "status", item.getStatus().name()));
        }

        if ("SKIPPED".equalsIgnoreCase(str(body.get("status")))) {
            var item = planService.skip(id, me);
            return ApiResponse.ok(Map.of(
                    "itemId", item.getId(),
                    "mastery", item.getMastery(),
                    "status", item.getStatus().name()));
        }

        throw new IllegalArgumentException("请求体需要 mastery 或 status=SKIPPED");
    }

    // ================================================================
    // 自测题（取题 / 补题）
    // ================================================================

    /**
     * 取某个计划（或某一天）的自测题。
     *
     * <pre>
     * GET /api/v1/review-plans/{id}/quiz?dayId=5&limit=5
     * -> {planId, dayId, questions:[{id,stem,options,knowledgePoint,difficulty}], note}
     * </pre>
     *
     * <p><b>不下发答案</b>：{@code questions} 里没有 {@code answer} 与
     * {@code explanation}，只有 {@code POST /quiz-attempts} 才返回。
     * 浏览器能读到响应体，下发答案等于把答案印在卷子上。
     *
     * <p><b>为什么要这个接口</b>（2026-12-19 补）：错题本空态写着
     * 「去今日复习做几道题」，但此前前端没有任何地方能拿到对外题目——
     * 只有 Agent 的 {@code generate_quiz} 工具会写题，没聊过天就没题。
     * 这条接口补上了"打开复习页就能做题"的入口。
     */
    @GetMapping("/api/v1/review-plans/{id}/quiz")
    public ApiResponse<Map<String, Object>> quiz(
            @PathVariable Long id,
            @RequestParam(name = "dayId", required = false) Long dayId,
            @RequestParam(name = "limit", required = false) Integer limit) {

        CurrentUser.Principal me = CurrentUser.require();
        QuizService.QuizSet set = quizService.quizOfPlan(id, dayId, limit, me);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("planId", set.planId());
        data.put("dayId", set.dayId());
        data.put("title", set.title());
        data.put("questions", set.questions());
        data.put("generated", set.generated());
        data.put("note", set.note());
        return ApiResponse.ok(data);
    }

    /**
     * 显式补题（"换一批题"）。
     *
     * <p>与 GET 的区别：GET 只在没题时补，这里<b>即使有题也再出一道</b>。
     * 同一考点最多 5 道，防止反复点把库刷爆。
     */
    @PostMapping("/api/v1/review-plans/{id}/quiz")
    public ApiResponse<Map<String, Object>> generateQuiz(
            @PathVariable Long id,
            @RequestParam(name = "dayId", required = false) Long dayId) {

        CurrentUser.Principal me = CurrentUser.require();
        QuizService.QuizSet set = quizService.generateForPlan(id, dayId, me);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("planId", set.planId());
        data.put("questions", set.questions());
        data.put("generated", set.generated());
        data.put("note", set.note());
        return ApiResponse.ok(data);
    }

    /** 某个复习项的题（复习页"练一题"用）。 */
    @GetMapping("/api/v1/review-items/{id}/quiz")
    public ApiResponse<Map<String, Object>> quizOfItem(@PathVariable Long id) {
        CurrentUser.Principal me = CurrentUser.require();
        var questions = quizService.quizOfItem(id, me);
        return ApiResponse.ok(Map.of(
                "itemId", id,
                "questions", questions,
                "total", questions.size()));
    }

    // ================================================================
    // 答题与错题
    // ================================================================

    /** 提交答题。答案与解析只在提交后返回。 */
    @PostMapping("/api/v1/quiz-attempts")
    public ApiResponse<ReviewPlanService.AttemptResult> submitAttempt(
            @RequestBody Map<String, Object> body) {

        CurrentUser.Principal me = CurrentUser.require();

        Long questionId = lng(body.get("questionId"));
        Long chosen = lng(body.get("chosen"));
        if (questionId == null) {
            throw new IllegalArgumentException("questionId 不能为空");
        }
        if (chosen == null) {
            throw new IllegalArgumentException("chosen 不能为空");
        }

        return ApiResponse.ok(planService.submitAttempt(questionId, chosen.intValue(), me));
    }

    /** 错题本。 */
    @GetMapping("/api/v1/mistakes")
    public ApiResponse<Map<String, Object>> mistakes(
            @RequestParam(name = "courseId", required = false) Long courseId) {

        CurrentUser.Principal me = CurrentUser.require();
        List<Map<String, Object>> items = planService.mistakes(courseId, me);
        return ApiResponse.ok(Map.of("items", items, "total", items.size()));
    }

    // ---- 小工具 ----

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static Long lng(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Number n) {
            return n.longValue();
        }
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? null : Long.parseLong(s);
    }
}
