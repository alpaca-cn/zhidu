package com.zhidu.controller;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhidu.common.ApiResponse;
import com.zhidu.entity.ReviewPlanEntity;
import com.zhidu.repository.ReviewPlanRepository;
import com.zhidu.service.review.ReviewPlanService;

/**
 * 内网：创建复习计划（契约 docs/08 §4.5）。
 *
 * <h3>为什么这条路和 {@code POST /api/v1/review-plans} 不是同一条</h3>
 * 两条路径的<b>计算位置不同</b>，必须都保留：
 * <ul>
 *   <li>浏览器直接建计划（{@code /api/v1}）：Java 自己抽考点、自己排期，
 *       因为是用户手动点"生成"，没有 Agent 参与。</li>
 *   <li>Agent 建计划（本接口）：<b>Agent 已经算好了</b>每天放哪些考点——
 *       它调用了 LLM 做过知识点结构化，排期结果比 Java 的规则版更准。
 *       Java 只做校验与落库，<b>不重算</b>。重算等于把 Agent 的成果丢掉。</li>
 * </ul>
 *
 * <h3>为什么不复用 {@code ReviewPlanService.create()}</h3>
 * {@code create()} 会置 {@code GENERATING} 并投一个生成任务——那等于
 * 排期算两遍，第二遍还会覆盖第一遍。这里拿到 Agent 的排期后直接落 {@code READY}。
 *
 * <h3>鉴权</h3>
 * 内网接口用 {@code X-Internal-Token}，不是 JWT。Python 只验 JWT 不签，
 * 它调 Java 时也没有用户 token 可传（用户 token 在浏览器里）。
 * 这是内网接口与对外接口的根本区别，不是遗漏。
 *
 * <p>请求体解析与校验全部在 {@link InternalReviewPayload} 里，
 * 那样才能脱离 Spring 做单元测试——这里的代码只负责"顺序"：
 * 先校验、再落库、最后置 READY。
 */
@RestController
@RequestMapping("/internal/v1")
public class InternalReviewController {

    private static final Logger log = LoggerFactory.getLogger(InternalReviewController.class);

    private final ObjectMapper mapper = new ObjectMapper();

    @Value("${internal.token:}")
    private String internalToken;

    private final ReviewPlanService planService;
    private final ReviewPlanRepository planRepository;

    public InternalReviewController(ReviewPlanService planService,
                                    ReviewPlanRepository planRepository) {
        this.planService = planService;
        this.planRepository = planRepository;
    }

    /**
     * 接收 Agent 算好的排期并落库。
     *
     * <p>请求体（契约 §4.5）：
     * <pre>
     * {"studentId":"2","courseId":"1","days":6,"dailyMinutes":60,
     *  "items":[{"date":"2026-12-16","knowledgePoints":["死锁的四个必要条件"],
     *            "estMinutes":40}]}
     * </pre>
     *
     * <p>响应：{@code {"code":"OK","data":{"planId":"...","days":6}}}
     */
    @PostMapping("/review-plans")
    public ApiResponse<Map<String, Object>> create(
            @RequestBody Map<String, Object> body,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);

        // 1. 解析 + 校验，全部在落库之前完成。
        //    先落库再校验会导致无效请求在库里留下孤儿计划，
        //    而校验失败又抛异常，记录既不清也不完整，没人会去收拾。
        InternalReviewPayload.Parsed parsed = InternalReviewPayload.parse(body);

        Long studentId = InternalReviewPayload.lng(body.get("studentId"));
        Long courseId = InternalReviewPayload.lng(body.get("courseId"));
        int days = InternalReviewPayload.intOf(body.get("days"), 6);
        int dailyMinutes = InternalReviewPayload.intOf(body.get("dailyMinutes"), 60);
        String title = body.get("title") == null ? null : String.valueOf(body.get("title"));

        // 2. 落计划。先置 GENERATING，persistSchedule 成功后置 READY；
        //    中间失败就停在 GENERATING，前端轮询能看到"还在生成"而不是空白。
        ReviewPlanEntity plan = new ReviewPlanEntity();
        plan.setCourseId(courseId);
        plan.setStudentId(studentId);
        plan.setTitle(title == null || title.isBlank()
                ? "复习计划 · " + days + " 天"
                : title.trim());
        plan.setStartDate(parsed.startDate());
        plan.setDays(days);
        plan.setDailyMinutes(dailyMinutes);
        plan.setScopeJson(toJson(body.get("scope")));
        plan.setStatus(ReviewPlanEntity.PlanStatus.GENERATING);
        plan.setCreatedAt(LocalDateTime.now());
        plan.setUpdatedAt(LocalDateTime.now());
        plan = planRepository.save(plan);

        // 3. 落日程并置 READY。
        //    sourceChunkIds 传空 Map：Agent 给的 payload 里没有 chunk id，
        //    留空好过编造，evidence 已经能支撑"可校验"这个承诺。
        planService.persistSchedule(plan.getId(), parsed.schedule(),
                parsed.summaries(), parsed.evidences(), new LinkedHashMap<>());

        log.info("Agent 创建复习计划 id={} student={} course={} {} 天 / {} 个考点",
                plan.getId(), studentId, courseId, parsed.dayCount(),
                parsed.schedule().stream().mapToInt(d -> d.points().size()).sum());

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("planId", String.valueOf(plan.getId()));
        data.put("days", parsed.dayCount());
        return ApiResponse.ok(data);
    }

    private void checkToken(String token) {
        // 未配置时不校验：本地联调阶段 Python 可能还没拿到 token。
        // 一旦配置了就严格比对——这也是 M2 部署检查项之一。
        if (internalToken == null || internalToken.isBlank()) {
            return;
        }
        if (!internalToken.equals(token)) {
            // 抛 ForbiddenException 而不是 IllegalArgumentException：
            // 后者会被全局处理器映射成 400 INVALID_ARGUMENT，等于告诉调用方
            // "你的参数写错了"，而实际是"你没有权限"。这两种错的处理方式完全不同，
            // 混在一起会让 Python 侧的重试逻辑走错分支。
            throw new com.zhidu.service.auth.CurrentUser.ForbiddenException("内网令牌无效");
        }
    }

    private String toJson(Object o) {
        if (o == null) {
            return null;
        }
        try {
            return mapper.writeValueAsString(o);
        } catch (Exception e) {
            return null;
        }
    }
}
