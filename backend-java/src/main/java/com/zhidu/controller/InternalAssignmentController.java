package com.zhidu.controller;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.zhidu.common.ApiResponse;
import com.zhidu.common.GlobalExceptionHandler.NotFoundException;
import com.zhidu.entity.AssignmentEntity;
import com.zhidu.entity.SubmissionEntity;
import com.zhidu.repository.AssignmentRepository;
import com.zhidu.repository.SubmissionRepository;
import com.zhidu.service.assignment.AssignmentService;
import com.zhidu.service.auth.CurrentUser;

/**
 * 作业相关内网接口（Python Agent 批改流程调用）。
 *
 * <pre>
 * GET   /internal/v1/assignments/{assignmentId}/submissions   待批改提交列表
 * PATCH /internal/v1/submissions/{submissionId}/draft         AI 写草稿分
 * </pre>
 *
 * <h3>为什么这两个接口刻意"没有用户身份"</h3>
 * 走的是内网令牌，不是 JWT——Agent 没有登录态。
 * 所以这里<b>不能</b>复用 {@code AssignmentService.submissions}（它要求教师身份），
 * 否则 Agent 永远拿不到待批改列表，草稿分这条链路就是死的。
 *
 * <p>安全性靠三件事保证，而不是靠鉴权：
 * <ol>
 *   <li><b>读写分离到列</b>：这里只能写 {@code draft_*}，碰不到 {@code final_*}。
 *       即使内网令牌泄漏，最坏结果也是教师看到一个错误的<b>参考分</b>，
 *       而不是学生拿到一个假成绩。</li>
 *   <li><b>内网令牌</b>：{@code internal.token} 未配置时直接放行（本地开发），
 *       配置后必须带 {@code X-Internal-Token}。与
 *       {@link InternalLearningController} 口径一致。</li>
 *   <li><b>不给写 content</b>：Agent 只能给分和评语，不能改学生原文。
 *       学生的原话必须原样送到教师眼前。</li>
 * </ol>
 *
 * <h3>为什么单独一个 Controller</h3>
 * 与 {@code ToolMockController} 分开：那边的语义是"课程里有什么"（给问答工具读），
 * 这边是"批改动作"（写入）。写类和读类混在一个类里，
 * 后面加鉴权时很容易把只读接口一起收紧、或者把写入接口漏掉。
 */
@RestController
@RequestMapping("/internal/v1")
public class InternalAssignmentController {

    /** 单次最多返回多少条待批改，防 Agent 一次拉爆内存。 */
    private static final int MAX_BATCH = 50;

    @Value("${internal.token:}")
    private String internalToken;

    private final AssignmentRepository assignmentRepository;
    private final SubmissionRepository submissionRepository;
    private final AssignmentService assignmentService;

    public InternalAssignmentController(AssignmentRepository assignmentRepository,
                                        SubmissionRepository submissionRepository,
                                        AssignmentService assignmentService) {
        this.assignmentRepository = assignmentRepository;
        this.submissionRepository = submissionRepository;
        this.assignmentService = assignmentService;
    }

    /**
     * 待批改提交列表。
     *
     * <p>{@code onlyPending} 默认 <b>true</b>：Agent 的职责是"把还没人批的批一遍"。
     * 默认 false 的话，每次调用都会把已经确认过的提交重新过一遍，
     * 白白烧 token，还可能把教师已经手改的分数用新草稿覆盖掉。
     *
     * <p><b>不返回 draftScore 以外的任何分数字段给"学生视角"</b>——
     * 这个接口本来就只给 Agent 用，返回完整信息是合理的。
     */
    @GetMapping("/assignments/{assignmentId}/submissions")
    public ApiResponse<Map<String, Object>> submissions(
            @PathVariable Long assignmentId,
            @RequestParam(name = "onlyPending", defaultValue = "true") boolean onlyPending,
            @RequestParam(name = "limit", defaultValue = "20") int limit,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);

        AssignmentEntity a = assignmentRepository.findById(assignmentId)
                .orElseThrow(() -> new NotFoundException("作业不存在: " + assignmentId));

        int cap = Math.max(1, Math.min(limit, MAX_BATCH));
        List<SubmissionEntity> rows =
                submissionRepository.findByAssignmentIdOrderBySubmittedAtAsc(assignmentId);

        List<Map<String, Object>> items = new ArrayList<>();
        for (SubmissionEntity s : rows) {
            if (items.size() >= cap) {
                break;
            }
            if (onlyPending && Boolean.TRUE.equals(s.getTeacherConfirmed())) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("submissionId", String.valueOf(s.getId()));
            m.put("studentId", String.valueOf(s.getStudentId()));
            m.put("content", s.getContent() == null ? "" : s.getContent());
            m.put("submittedAt", s.getSubmittedAt() == null ? "" : s.getSubmittedAt().toString());
            // 已经有过草稿分的也带出来：Agent 可以据此判断"批过但教师没确认"，
            // 从而跳过重复批改
            m.put("draftScore", s.getDraftScore());
            m.put("hasFinal", s.getFinalScore() != null);
            items.add(m);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("assignmentId", String.valueOf(assignmentId));
        data.put("courseId", String.valueOf(a.getCourseId()));
        data.put("title", a.getTitle());
        data.put("content", a.getContent() == null ? "" : a.getContent());
        data.put("dueAt", a.getDueAt() == null ? "" : a.getDueAt().toString());
        // 作业题干要一起给：批改要对着题目要求看，只给学生答案批不准
        data.put("items", items);
        data.put("total", items.size());
        return ApiResponse.ok(data);
    }

    /**
     * AI 写草稿分。
     *
     * <p>请求体：{@code {score, comment}}。{@code score} 可为 null（表示"我不确定"），
     * 这时只写评语不写分——比瞎给一个 60 分诚实。
     */
    @PatchMapping("/submissions/{submissionId}/draft")
    public ApiResponse<Map<String, Object>> writeDraft(
            @PathVariable Long submissionId,
            @RequestBody Map<String, Object> body,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);

        BigDecimal score;
        Object raw = body.get("score");
        if (raw == null || (raw instanceof String s && s.isBlank())) {
            score = null;
        } else {
            try {
                score = new BigDecimal(String.valueOf(raw).trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("score 必须是数字，收到 " + raw);
            }
        }

        SubmissionEntity s = assignmentService.writeDraftScore(
                submissionId, score, strOrNull(body.get("comment")));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("submissionId", s.getId());
        out.put("draftScore", s.getDraftScore());
        out.put("draftComment", s.getDraftComment() == null ? "" : s.getDraftComment());
        // 回显 final 是为了让调用方自己确认"我没改到成绩"，
        // 而不是只能相信文档里写的那句话
        out.put("finalScore", s.getFinalScore());
        out.put("teacherConfirmed", Boolean.TRUE.equals(s.getTeacherConfirmed()));
        return ApiResponse.ok(out);
    }

    // ================================================================

    private void checkToken(String token) {
        if (internalToken == null || internalToken.isBlank()) {
            return;
        }
        if (!internalToken.equals(token)) {
            throw new CurrentUser.ForbiddenException("内网令牌无效");
        }
    }

    private static String strOrNull(Object v) {
        if (v == null) {
            return null;
        }
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }
}
