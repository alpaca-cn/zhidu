package com.zhidu.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.zhidu.common.ApiResponse;
import com.zhidu.entity.MistakeEntity;
import com.zhidu.entity.QuizQuestionEntity;
import com.zhidu.entity.ReviewItemEntity;
import com.zhidu.repository.ChunkRepository;
import com.zhidu.repository.MistakeRepository;
import com.zhidu.repository.QuizQuestionRepository;
import com.zhidu.repository.ReviewItemRepository;
import com.zhidu.service.auth.CurrentUser;

/**
 * 学习数据内网接口（Python Agent 调用）。
 *
 * <p><b>为什么单独一个 Controller</b>：这些接口是给 Agent 的 8 个工具用的，
 * 和 {@code ToolMockController}（课程信息类）职责不同：
 * 那边的数据是"课程里有什么"，这边是"学生学得怎么样"。
 *
 * <p><b>路径对齐</b>：Python 工具里写的调用路径是这个 Controller 的权威来源，
 * 因为工具是先写好的（M3 已完成并测过 103 项）。所以这里的路径按工具的实际
 * 调用来定，而不是反过来改工具。
 *
 * <pre>
 * GET   /internal/v1/courses/{courseId}/chunks          切片原文（考点抽取的唯一数据源）
 * GET   /internal/v1/courses/{courseId}/mastery         知识点掌握度
 * PATCH /internal/v1/review-items/{itemId}/mastery      回写掌握度
 * GET   /internal/v1/courses/{courseId}/quiz-questions  已有题目
 * POST  /internal/v1/quiz-questions                     落库新题
 * POST  /internal/v1/mastery                            掌握度 +1/-1（工具用这个）
 * POST  /internal/v1/mistakes                           写错题本
 * </pre>
 */
@RestController
@RequestMapping("/internal/v1")
public class InternalLearningController {

    @Value("${internal.token:}")
    private String internalToken;

    private final ReviewItemRepository reviewItemRepository;
    private final QuizQuestionRepository quizQuestionRepository;
    private final MistakeRepository mistakeRepository;
    private final ChunkRepository chunkRepository;

    public InternalLearningController(ReviewItemRepository reviewItemRepository,
                                      QuizQuestionRepository quizQuestionRepository,
                                      MistakeRepository mistakeRepository,
                                      ChunkRepository chunkRepository) {
        this.reviewItemRepository = reviewItemRepository;
        this.quizQuestionRepository = quizQuestionRepository;
        this.mistakeRepository = mistakeRepository;
        this.chunkRepository = chunkRepository;
    }

    // ================================================================
    // 切片原文（考点抽取 / 出题的数据源）
    // ================================================================

    /**
     * 取课程切片原文。
     *
     * <p>Agent 的 {@code get_course_chunks} 工具用它：考点抽取要读原文，
     * 出题要拿原文做 evidence 校验。
     *
     * @param limit 最多返回多少条（默认 60，上限 200）
     * @param pageNo 只取某一页（可选）
     */
    @GetMapping("/courses/{courseId}/chunks")
    public ApiResponse<Map<String, Object>> chunks(
            @PathVariable Long courseId,
            @RequestParam(name = "limit", defaultValue = "60") int limit,
            @RequestParam(name = "pageNo", required = false) Integer pageNo,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);

        int cap = Math.max(1, Math.min(limit, 200));
        List<com.zhidu.entity.ChunkEntity> rows = chunkRepository.findAllByCourseId(courseId);
        // 按页码、页内顺序稳定排序：Agent 抽考点时希望"从头往后读"
        rows.sort(java.util.Comparator
                .comparing((com.zhidu.entity.ChunkEntity c) ->
                        c.getPageNo() == null ? Integer.MAX_VALUE : c.getPageNo())
                .thenComparing(c -> c.getChunkIndex() == null ? 0 : c.getChunkIndex()));

        List<Map<String, Object>> out = new ArrayList<>();
        for (var c : rows) {
            if (out.size() >= cap) {
                break;
            }
            // pageNo 过滤
            if (pageNo != null && !pageNo.equals(c.getPageNo())) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("chunkId", String.valueOf(c.getId()));
            row.put("documentId", String.valueOf(c.getDocumentId()));
            row.put("pageNo", c.getPageNo());
            row.put("chunkIndex", c.getChunkIndex());
            row.put("text", c.getText());
            out.add(row);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("courseId", String.valueOf(courseId));
        data.put("items", out);
        data.put("total", out.size());
        data.put("truncated", rows.size() > out.size());
        return ApiResponse.ok(data);
    }

    // ================================================================
    // 掌握度
    // ================================================================

    /** 课程内所有知识点掌握度。*/
    @GetMapping("/courses/{courseId}/mastery")
    public ApiResponse<Map<String, Object>> mastery(
            @PathVariable Long courseId,
            @RequestParam(name = "weakOnly", defaultValue = "false") boolean weakOnly,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);

        List<ReviewItemEntity> items = reviewItemRepository.findByCourseId(courseId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (ReviewItemEntity it : items) {
            Integer m = it.getMastery() == null ? 0 : it.getMastery();
            if (weakOnly && m >= 2) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("itemId", String.valueOf(it.getId()));
            row.put("planId", it.getPlanId() == null ? null : String.valueOf(it.getPlanId()));
            row.put("knowledgePoint", it.getKnowledgePoint());
            row.put("summary", it.getSummary());
            row.put("mastery", m);
            row.put("status", it.getStatus() == null ? null : it.getStatus().name());
            row.put("estMinutes", it.getEstMinutes());
            out.add(row);
        }

        double avg = out.isEmpty() ? 0.0
                : out.stream().mapToInt(r -> (Integer) r.get("mastery")).average().orElse(0.0);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("courseId", String.valueOf(courseId));
        data.put("items", out);
        data.put("total", out.size());
        data.put("avgMastery", Math.round(avg * 100) / 100.0);
        return ApiResponse.ok(data);
    }

    /**
     * Agent 用的掌握度回写（POST 版本）。
     *
     * <p>请求体：{@code {"itemId":"123","mastery":2}} 或
     * {@code {"knowledgePoint":"死锁","courseId":"1","delta":1}}
     *
     * <p>两种写法都收：Agent 有时知道 itemId（从 /mastery 拿到过），
     * 有时只凭知识点名来调。按知识点找时，取该课程下匹配的几个 item 一起更新。
     */
    @PostMapping("/mastery")
    public ApiResponse<Map<String, Object>> updateMasteryByTool(
            @RequestBody Map<String, Object> body,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);

        List<ReviewItemEntity> targets = new ArrayList<>();

        String itemIdRaw = str(body.get("itemId"));
        if (!itemIdRaw.isBlank()) {
            reviewItemRepository.findById(Long.parseLong(itemIdRaw)).ifPresent(targets::add);
        } else {
            String kp = str(body.get("knowledgePoint"));
            String courseIdRaw = str(body.get("courseId"));
            if (kp.isBlank() || courseIdRaw.isBlank()) {
                return ApiResponse.fail(ApiResponse.ErrorCode.INVALID_ARGUMENT,
                        "需要 itemId，或 knowledgePoint + courseId");
            }
            for (ReviewItemEntity it : reviewItemRepository.findByCourseId(Long.parseLong(courseIdRaw))) {
                if (kp.equals(it.getKnowledgePoint())) {
                    targets.add(it);
                }
            }
        }

        if (targets.isEmpty()) {
            return ApiResponse.fail(ApiResponse.ErrorCode.NOT_FOUND, "没找到匹配的复习项");
        }

        // 支持两种语义：直接给 mastery（绝对值），或给 delta（相对调整）
        Integer absolute = intOrNull(body.get("mastery"));
        Integer delta = intOrNull(body.get("delta"));

        List<Map<String, Object>> updated = new ArrayList<>();
        for (ReviewItemEntity it : targets) {
            int cur = it.getMastery() == null ? 0 : it.getMastery();
            int next = absolute != null ? absolute : cur + (delta == null ? 0 : delta);
            next = Math.max(0, Math.min(3, next));   // 夹到 0-3
            it.setMastery(next);
            if (it.getStatus() != null) {
                it.setStatus(next >= 2
                        ? ReviewItemEntity.ItemStatus.DONE
                        : ReviewItemEntity.ItemStatus.TODO);
            }
            reviewItemRepository.save(it);

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("itemId", String.valueOf(it.getId()));
            row.put("knowledgePoint", it.getKnowledgePoint());
            row.put("masteryBefore", cur);
            row.put("masteryAfter", next);
            updated.add(row);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("updated", updated);
        data.put("total", updated.size());
        return ApiResponse.ok(data);
    }

    /** 掌握度局部更新（PATCH 版本，契约 §3.6 用）。*/
    @PatchMapping("/review-items/{itemId}/mastery")
    public ApiResponse<Map<String, Object>> patchMastery(
            @PathVariable Long itemId,
            @RequestBody Map<String, Object> body,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);

        Integer m = intOrNull(body.get("mastery"));
        if (m == null) {
            return ApiResponse.fail(ApiResponse.ErrorCode.INVALID_ARGUMENT, "mastery 不能为空");
        }
        if (m < 0 || m > 3) {
            return ApiResponse.fail(ApiResponse.ErrorCode.INVALID_ARGUMENT,
                    "mastery 取值范围 0-3，收到 " + m);
        }

        ReviewItemEntity item = reviewItemRepository.findById(itemId).orElse(null);
        if (item == null) {
            return ApiResponse.fail(ApiResponse.ErrorCode.NOT_FOUND, "复习项不存在: " + itemId);
        }

        item.setMastery(m);
        if (item.getStatus() != null) {
            item.setStatus(m >= 2
                    ? ReviewItemEntity.ItemStatus.DONE
                    : ReviewItemEntity.ItemStatus.TODO);
        }
        reviewItemRepository.save(item);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("itemId", String.valueOf(itemId));
        data.put("mastery", m);
        return ApiResponse.ok(data);
    }

    // ================================================================
    // 题目
    // ================================================================

    /** 课程已有题目（出题前查重）。*/
    @GetMapping("/courses/{courseId}/quiz-questions")
    public ApiResponse<Map<String, Object>> quizQuestions(
            @PathVariable Long courseId,
            @RequestParam(name = "knowledgePoint", required = false) String knowledgePoint,
            @RequestParam(name = "limit", defaultValue = "20") int limit,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);

        int cap = Math.max(1, Math.min(limit, 100));
        List<QuizQuestionEntity> list = (knowledgePoint == null || knowledgePoint.isBlank())
                ? quizQuestionRepository.findByCourseIdOrderByIdDesc(courseId)
                : quizQuestionRepository.findByCourseIdAndKnowledgePointOrderByIdDesc(
                        courseId, knowledgePoint);

        if (list.size() > cap) {
            list = list.subList(0, cap);
        }

        List<Map<String, Object>> out = new ArrayList<>(list.size());
        for (QuizQuestionEntity q : list) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", String.valueOf(q.getId()));
            row.put("knowledgePoint", q.getKnowledgePoint());
            row.put("stem", q.getStem());
            row.put("options", q.getOptionsJson());
            row.put("answer", q.getAnswer());
            row.put("explanation", q.getExplanation());
            row.put("difficulty", q.getDifficulty() == null ? null : q.getDifficulty().name());
            row.put("sourceChunkId", q.getSourceChunkId() == null
                    ? null : String.valueOf(q.getSourceChunkId()));
            out.add(row);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("courseId", String.valueOf(courseId));
        data.put("items", out);
        data.put("total", out.size());
        return ApiResponse.ok(data);
    }

    /**
     * 落库新题（Agent 的 {@code generate_quiz} 出题后调用）。
     *
     * <p>请求体：{@code {"courseId":"1","reviewItemId":null,"knowledgePoint":"死锁",
     * "stem":"...","options":["A内容","B内容"],"answer":1,"explanation":"...",
     * "difficulty":"MID","sourceChunkId":"1081"}}
     */
    @PostMapping("/quiz-questions")
    public ApiResponse<Map<String, Object>> createQuizQuestion(
            @RequestBody Map<String, Object> body,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);

        String stem = str(body.get("stem"));
        String courseIdRaw = str(body.get("courseId"));
        if (stem.isBlank() || courseIdRaw.isBlank()) {
            return ApiResponse.fail(ApiResponse.ErrorCode.INVALID_ARGUMENT,
                    "stem 和 courseId 不能为空");
        }

        QuizQuestionEntity q = new QuizQuestionEntity();
        q.setCourseId(Long.parseLong(courseIdRaw));
        q.setKnowledgePoint(str(body.get("knowledgePoint")));
        q.setStem(stem);

        // options 可能是数组或已序列化字符串，统一存 JSON 字符串
        Object options = body.get("options");
        if (options instanceof String s) {
            q.setOptionsJson(s);
        } else {
            try {
                q.setOptionsJson(new com.fasterxml.jackson.databind.ObjectMapper()
                        .writeValueAsString(options));
            } catch (Exception e) {
                q.setOptionsJson("[]");
            }
        }

        Integer answer = intOrNull(body.get("answer"));
        q.setAnswer(answer == null ? 0 : answer);
        q.setExplanation(str(body.get("explanation")));

        String diff = str(body.get("difficulty")).toUpperCase();
        try {
            q.setDifficulty(diff.isBlank()
                    ? QuizQuestionEntity.Difficulty.MID
                    : QuizQuestionEntity.Difficulty.valueOf(diff));
        } catch (IllegalArgumentException e) {
            q.setDifficulty(QuizQuestionEntity.Difficulty.MID);
        }

        Long srcChunk = asLong(body.get("sourceChunkId"));
        q.setSourceChunkId(srcChunk);
        Long reviewItemId = asLong(body.get("reviewItemId"));
        if (reviewItemId != null) {
            q.setReviewItemId(reviewItemId);
        }

        quizQuestionRepository.save(q);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", String.valueOf(q.getId()));
        data.put("knowledgePoint", q.getKnowledgePoint());
        return ApiResponse.ok(data);
    }

    // ================================================================
    // 错题本
    // ================================================================

    /**
     * 写一条错题记录（Agent 的 {@code update_mastery} 在 mastery<=1 时调用）。
     *
     * <p>请求体：{@code {"studentId":"1","courseId":"1","knowledgePoint":"死锁"}}
     *
     * <p><b>为什么是 upsert</b>：同一个知识点反复错，应该累加 wrong_count
     * 而不是插一条新记录。实体上一开始就设计成"按 (studentId, courseId,
     * knowledgePoint) 唯一"，所以这里先查再决定 insert 还是 +1。
     */
    @PostMapping("/mistakes")
    public ApiResponse<Map<String, Object>> createMistake(
            @RequestBody Map<String, Object> body,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);

        String kp = str(body.get("knowledgePoint"));
        Long studentId = asLong(body.get("studentId"));
        // 兼容工具里可能写的 userId 字段名
        if (studentId == null) {
            studentId = asLong(body.get("userId"));
        }
        Long courseId = asLong(body.get("courseId"));

        if (kp.isBlank()) {
            return ApiResponse.fail(ApiResponse.ErrorCode.INVALID_ARGUMENT,
                    "knowledgePoint 不能为空");
        }
        if (studentId == null || courseId == null) {
            return ApiResponse.fail(ApiResponse.ErrorCode.INVALID_ARGUMENT,
                    "studentId/userId 和 courseId 不能为空");
        }

        var existing = mistakeRepository
                .findByStudentIdAndCourseIdAndKnowledgePoint(studentId, courseId, kp);

        MistakeEntity m;
        int wrongCount;
        if (existing.isPresent()) {
            m = existing.get();
            wrongCount = (m.getWrongCount() == null ? 0 : m.getWrongCount()) + 1;
            m.setWrongCount(wrongCount);
            m.setLastWrongAt(java.time.LocalDateTime.now());
        } else {
            m = new MistakeEntity();
            m.setStudentId(studentId);
            m.setCourseId(courseId);
            m.setKnowledgePoint(kp);
            m.setWrongCount(1);
            m.setLastWrongAt(java.time.LocalDateTime.now());
            wrongCount = 1;
        }
        mistakeRepository.save(m);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", String.valueOf(m.getId()));
        data.put("knowledgePoint", kp);
        data.put("wrongCount", wrongCount);
        return ApiResponse.ok(data);
    }

    // ================================================================
    // 工具方法
    // ================================================================

    private void checkToken(String token) {
        if (internalToken == null || internalToken.isBlank()) {
            return;
        }
        if (!internalToken.equals(token)) {
            throw new CurrentUser.ForbiddenException("内网令牌无效");
        }
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private static Integer intOrNull(Object v) {
        if (v == null) {
            return null;
        }
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Long asLong(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
