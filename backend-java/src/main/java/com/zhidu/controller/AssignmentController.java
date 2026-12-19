package com.zhidu.controller;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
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
import com.zhidu.common.ApiResponse.ErrorCode;
import com.zhidu.entity.AssignmentEntity;
import com.zhidu.entity.SubmissionEntity;
import com.zhidu.service.assignment.AssignmentService;
import com.zhidu.service.auth.CurrentUser;

/**
 * 作业接口。
 *
 * <pre>
 * GET    /api/v1/courses/{courseId}/assignments          作业列表（?status=open|all）
 * POST   /api/v1/courses/{courseId}/assignments          发布（教师）
 * GET    /api/v1/assignments/{id}                        作业详情
 * PATCH  /api/v1/assignments/{id}                        改标题/正文/截止（教师）
 * DELETE /api/v1/assignments/{id}                        删除（教师，连带提交）
 * POST   /api/v1/assignments/{id}/submissions            学生提交（可重复）
 * GET    /api/v1/assignments/{id}/submissions            提交列表（教师批改用）
 * PATCH  /api/v1/submissions/{id}/grade                  教师给分
 * </pre>
 *
 * <h3>为什么批改是 PATCH /submissions/{id}/grade 而不是 PUT /submissions/{id}</h3>
 * 教师改的是"成绩"这一个子属性，不是整条提交记录。
 * 用 PUT 意味着要回传完整的 content——学生写的那段话会经由教师的浏览器
 * 转一圈回来，任何一个字段的 SSR/转义问题都会改写学生的原文。
 * 只写信箱里该写的那个字段，是最小权限在接口粒度上的体现。
 */
@RestController
public class AssignmentController {

    private final AssignmentService assignmentService;

    public AssignmentController(AssignmentService assignmentService) {
        this.assignmentService = assignmentService;
    }

    // ================================================================
    // 作业
    // ================================================================

    @GetMapping("/api/v1/courses/{courseId}/assignments")
    public ApiResponse<Map<String, Object>> list(
            @PathVariable Long courseId,
            @RequestParam(name = "status", defaultValue = "all") String status) {

        CurrentUser.Principal me = CurrentUser.require();
        boolean onlyOpen = "open".equalsIgnoreCase(status);

        List<AssignmentService.AssignmentView> views =
                assignmentService.list(courseId, onlyOpen, me);

        List<Map<String, Object>> items = new ArrayList<>(views.size());
        for (var v : views) {
            items.add(toView(v));
        }
        return ApiResponse.ok(Map.of(
                "courseId", courseId,
                "items", items,
                "total", items.size()));
    }

    /**
     * 发布作业。
     *
     * <p>请求体：{@code {title, content, dueAt}}。
     * {@code dueAt} 用 ISO-8601 本地时间（{@code 2026-12-25T23:59}），
     * 不传即"不限时"。
     */
    @PostMapping("/api/v1/courses/{courseId}/assignments")
    public ApiResponse<Map<String, Object>> create(
            @PathVariable Long courseId,
            @RequestBody Map<String, Object> body) {

        CurrentUser.Principal me = CurrentUser.require();
        AssignmentEntity a = assignmentService.create(
                courseId,
                str(body.get("title")),
                str(body.get("content")),
                parseTime(body.get("dueAt")),
                me);

        return ApiResponse.ok(Map.of(
                "id", a.getId(),
                "title", a.getTitle(),
                "dueAt", a.getDueAt() == null ? "" : a.getDueAt().toString()));
    }

    @GetMapping("/api/v1/assignments/{id}")
    public ApiResponse<Map<String, Object>> get(@PathVariable Long id) {
        CurrentUser.Principal me = CurrentUser.require();
        AssignmentEntity a = assignmentService.get(id, me);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", a.getId());
        out.put("courseId", a.getCourseId());
        out.put("title", a.getTitle());
        out.put("content", a.getContent() == null ? "" : a.getContent());
        out.put("dueAt", a.getDueAt() == null ? "" : a.getDueAt().toString());
        out.put("createdAt", a.getCreatedAt() == null ? "" : a.getCreatedAt().toString());
        out.put("overdue", a.getDueAt() != null && LocalDateTime.now().isAfter(a.getDueAt()));
        return ApiResponse.ok(out);
    }

    @PatchMapping("/api/v1/assignments/{id}")
    public ApiResponse<Map<String, Object>> update(
            @PathVariable Long id,
            @RequestBody Map<String, Object> body) {

        CurrentUser.Principal me = CurrentUser.require();
        AssignmentEntity a = assignmentService.update(
                id,
                str(body.get("title")),
                str(body.get("content")),
                parseTime(body.get("dueAt")),
                body.get("clearDue") instanceof Boolean b ? b : null,
                me);

        return ApiResponse.ok(Map.of(
                "id", a.getId(),
                "title", a.getTitle(),
                "dueAt", a.getDueAt() == null ? "" : a.getDueAt().toString()));
    }

    @DeleteMapping("/api/v1/assignments/{id}")
    public ApiResponse<Map<String, Object>> delete(@PathVariable Long id) {
        CurrentUser.Principal me = CurrentUser.require();
        String title = assignmentService.delete(id, me);
        return ApiResponse.ok(Map.of("deleted", id, "title", title));
    }

    // ================================================================
    // 提交与批改
    // ================================================================

    /** 学生提交。重复提交覆盖上一次内容，并清掉旧草稿分。 */
    @PostMapping("/api/v1/assignments/{id}/submissions")
    public ApiResponse<Map<String, Object>> submit(
            @PathVariable Long id,
            @RequestBody Map<String, Object> body) {

        CurrentUser.Principal me = CurrentUser.require();
        String content = str(body.get("content"));
        if (content == null) {
            return ApiResponse.fail(ErrorCode.INVALID_ARGUMENT, "content 不能为空");
        }

        SubmissionEntity s = assignmentService.submit(id, content, me);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("submissionId", s.getId());
        out.put("submittedAt", s.getSubmittedAt() == null ? "" : s.getSubmittedAt().toString());
        // 明确告诉前端：这次提交没有成绩，只有草稿
        out.put("finalScore", s.getFinalScore());
        out.put("teacherConfirmed", Boolean.TRUE.equals(s.getTeacherConfirmed()));
        return ApiResponse.ok(out);
    }

    /** 提交列表（教师批改用）。 */
    @GetMapping("/api/v1/assignments/{id}/submissions")
    public ApiResponse<Map<String, Object>> submissions(@PathVariable Long id) {
        CurrentUser.Principal me = CurrentUser.require();
        List<Map<String, Object>> items = assignmentService.submissions(id, me);
        return ApiResponse.ok(Map.of("assignmentId", id, "items", items, "total", items.size()));
    }

    /**
     * 教师给分。
     *
     * <p>请求体：{@code {score, comment}}。
     * {@code score} 传 {@code null} 表示<b>撤销确认</b>，退回"未批改"。
     */
    @PatchMapping("/api/v1/submissions/{submissionId}/grade")
    public ApiResponse<Map<String, Object>> grade(
            @PathVariable Long submissionId,
            @RequestBody Map<String, Object> body) {

        CurrentUser.Principal me = CurrentUser.require();

        BigDecimal score;
        Object raw = body.get("score");
        if (raw == null || (raw instanceof String s && s.isBlank())) {
            score = null;
        } else {
            try {
                score = new BigDecimal(String.valueOf(raw).trim());
            } catch (NumberFormatException e) {
                return ApiResponse.fail(ErrorCode.INVALID_ARGUMENT,
                        "score 必须是数字，收到 " + raw);
            }
        }

        SubmissionEntity s = assignmentService.grade(
                submissionId, score, str(body.get("comment")), me);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("submissionId", s.getId());
        out.put("finalScore", s.getFinalScore());
        out.put("teacherConfirmed", Boolean.TRUE.equals(s.getTeacherConfirmed()));
        out.put("confirmedAt", s.getConfirmedAt() == null ? "" : s.getConfirmedAt().toString());
        return ApiResponse.ok(out);
    }

    // ================================================================
    // 序列化
    // ================================================================

    private Map<String, Object> toView(AssignmentService.AssignmentView v) {
        AssignmentEntity a = v.assignment();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.getId());
        m.put("courseId", a.getCourseId());
        m.put("title", a.getTitle());
        m.put("content", a.getContent() == null ? "" : a.getContent());
        m.put("dueAt", a.getDueAt() == null ? "" : a.getDueAt().toString());
        // 用两个布尔而不是让前端自己比时间：
        // 浏览器时钟可能是错的，"是否已截止"必须由服务端说了算
        m.put("hasDue", a.getDueAt() != null);
        m.put("overdue", a.getDueAt() != null && LocalDateTime.now().isAfter(a.getDueAt()));
        m.put("createdAt", a.getCreatedAt() == null ? "" : a.getCreatedAt().toString());

        m.put("teacher", v.teacher());
        m.put("submittedCount", v.submittedCount());
        m.put("pendingCount", v.pendingCount());
        m.put("studentCount", v.studentCount());

        SubmissionEntity mine = v.mine();
        if (mine == null) {
            m.put("myStatus", "TODO");
            m.put("myFinalScore", null);
            m.put("mySubmittedAt", "");
        } else {
            m.put("myStatus", Boolean.TRUE.equals(mine.getTeacherConfirmed()) ? "GRADED" : "SUBMITTED");
            m.put("myFinalScore", mine.getFinalScore());
            m.put("mySubmittedAt", mine.getSubmittedAt() == null
                    ? "" : mine.getSubmittedAt().toString());
        }
        return m;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    /**
     * 解析 ISO-8601 本地时间。
     *
     * <p>接受 {@code 2026-12-25T23:59} 和带秒的写法；
     * 空字符串当作"没有截止时间"；格式错了给 400 并说明期望格式，
     * 而不是静默变成 null——静默变 null 会把一份有截止的作业
     * 悄悄改成"不限时"，学生永远收不到催交提醒。
     */
    private static LocalDateTime parseTime(Object raw) {
        if (raw == null) {
            return null;
        }
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return LocalDateTime.parse(s);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(
                    "dueAt 格式应为 2026-12-25T23:59（ISO-8601），收到 " + s);
        }
    }
}
