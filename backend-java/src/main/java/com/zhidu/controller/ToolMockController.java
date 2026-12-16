package com.zhidu.controller;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.zhidu.common.ApiResponse;
import com.zhidu.common.ApiResponse.Citation;
import com.zhidu.common.ApiResponse.SearchResult;
import com.zhidu.service.embedding.FailoverEmbeddingClient;
import com.zhidu.service.search.MysqlMemorySearchBackend;
import com.zhidu.service.search.ScoredChunk;
import com.zhidu.service.course.AuthzService;
import com.zhidu.service.search.SearchFilter;

/**
 * 内网数据接口（供 Python Agent 调用）。
 *
 * <p><b>RESTful 设计</b>：
 * <pre>
 * GET  /internal/v1/courses/{courseId}/materials   检索课程资料（真实检索）
 * GET  /internal/v1/courses/{courseId}/outline     课程大纲
 * GET  /internal/v1/courses/{courseId}/assignments 作业
 * GET  /internal/v1/courses/{courseId}/stats       学情
 * POST /internal/v1/review-plans                   创建复习计划
 * </pre>
 *
 * <p><b>mock 开关</b>：{@code internal.mock-enabled=true} 时返回固定数据，
 * 用于在没有真实文档时联调；改为 false 后走真实检索。
 */
@RestController
@RequestMapping("/internal/v1")
public class ToolMockController {

    private static final Logger log = LoggerFactory.getLogger(ToolMockController.class);

    @Value("${internal.token:}")
    private String internalToken;

    @Value("${internal.mock-enabled:false}")
    private boolean mockEnabled;

    private final MysqlMemorySearchBackend searchBackend;
    private final FailoverEmbeddingClient embeddingClient;
    private final AuthzService authzService;

    public ToolMockController(MysqlMemorySearchBackend searchBackend,
                              FailoverEmbeddingClient embeddingClient,
                              AuthzService authzService) {
        this.searchBackend = searchBackend;
        this.embeddingClient = embeddingClient;
        this.authzService = authzService;
    }

    // ================================================================
    // 课程资料（真实检索）
    // ================================================================

    /**
     * 检索课程资料。
     *
     * <p><b>权限是 D2 的重点</b>：D1 阶段为了能跑通，过滤条件写死成
     * {@code new SearchFilter(1L, ...)}，意味着任何人搜任何课都能出结果——
     * 这是个越权漏洞。现在改走 {@link AuthzService#buildSearchFilter}，
     * 由它按"课程成员 + 文件夹子树 + 公开资料"算出可见范围。
     *
     * <p><b>注意 courseId 的处理</b>：D1 上传的文档可能没关联课程
     * （course_id 为 NULL）。这类文档在 D2 仍保留兜底可见，否则演示时
     * 之前传的课件会搜不到。等所有上传接口都强制要求 courseId 后可以去掉。
     *
     * @param userId 当前用户 ID。由 Python Agent 通过内网调用时带上；
     *               不传则按未登录处理（只能看公开资料）
     */
    @GetMapping("/courses/{courseId}/materials")
    public ApiResponse<SearchResult> materials(
            @PathVariable Long courseId,
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "limit", defaultValue = "6") int limit,
            @RequestParam(name = "folderId", required = false) Long folderId,
            @RequestParam(name = "userId", required = false) Long userId,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);

        if (query == null || query.isBlank()) {
            return ApiResponse.ok(SearchResult.of(List.of()));
        }
        if (mockEnabled) {
            return ApiResponse.ok(mockSearch(query, limit));
        }

        long start = System.currentTimeMillis();
        try {
            // 1. 查询向量化
            float[] queryVector = embedQuery(query);

            // 2. 算权限过滤条件（唯一口径，不再各处手拼）
            SearchFilter filter = buildFilter(userId, courseId, folderId);

            // 3. 混合检索
            List<ScoredChunk> hits = searchBackend.hybridSearch(query, queryVector, filter, limit);

            // 4. 兜底：D1 遗留的"无课程归属"文档
            //    这些文档 course_id 为 NULL，上面的课程级过滤会漏掉它们。
            //    用一次不限课程的检索补上，但**仍然受 userId/公开资料约束**，
            //    不会因此越权。
            if (hits.isEmpty() && filter.accessibleCourseIds().size() <= 1) {
                SearchFilter noCourse = new SearchFilter(
                        filter.userId(),
                        List.of(),
                        filter.accessibleFolderIds(),
                        filter.onlyPublic());
                List<ScoredChunk> extra = searchBackend.hybridSearch(
                        query, queryVector, noCourse, limit);
                // 只保留真的没有课程归属的（courseId 为 null 的文档）
                hits = extra.stream().filter(h -> h.courseId() == null).toList();
                if (!hits.isEmpty()) {
                    log.debug("补充检索到 {} 条无课程归属的文档", hits.size());
                }
            }

            List<Citation> citations = new ArrayList<>(hits.size());
            for (int i = 0; i < hits.size(); i++) {
                ScoredChunk h = hits.get(i);
                citations.add(new Citation(
                        String.valueOf(i + 1),
                        h.fileName(),
                        h.pageNo(),
                        round(h.score()),
                        truncate(h.text(), 300),
                        String.valueOf(h.chunkId()),
                        String.valueOf(h.documentId())));
            }

            String degraded = queryVector == null ? "BM25" : null;
            long elapsed = System.currentTimeMillis() - start;
            log.info("检索 course={} q={} → {} 条，{}ms，向量={}",
                    courseId, query, citations.size(), elapsed, queryVector != null);

            return ApiResponse.ok(new SearchResult(citations, citations.size(), degraded));

        } catch (Exception e) {
            log.error("检索失败 course={} q={}", courseId, query, e);
            return ApiResponse.fail(ApiResponse.ErrorCode.INTERNAL, "检索失败: " + e.getMessage());
        }
    }

    /** 查询向量化。失败返回 null，让检索退化为纯关键词。 */
    private float[] embedQuery(String query) {
        try {
            var result = embeddingClient.embed(List.of(query));
            if (result.vectors().isEmpty()) {
                return null;
            }
            if (result.degraded()) {
                log.warn("查询向量化降级到 {}", result.provider());
            }
            return result.vectors().get(0);
        } catch (Exception e) {
            log.warn("查询向量化失败，退化为关键词检索: {}", e.getMessage());
            return null;
        }
    }

    // ================================================================
    // 其余工具（D1 仍返回静态数据，D3 接入真实实现）
    // ================================================================

    @GetMapping("/courses/{courseId}/outline")
    public ApiResponse<Map<String, Object>> outline(
            @PathVariable Long courseId,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);
        return ApiResponse.ok(Map.of(
                "courseId", String.valueOf(courseId),
                "courseName", "操作系统",
                "chapters", List.of(
                        chapter(1, "操作系统引论", List.of("OS 定义与功能", "并发与共享")),
                        chapter(2, "进程的描述与控制", List.of("PCB", "进程状态转换", "进程同步", "PV 操作")),
                        chapter(3, "处理机调度与死锁", List.of(
                                "调度算法", "死锁的四个必要条件", "预防死锁",
                                "银行家算法", "死锁的检测与解除")),
                        chapter(4, "存储器管理", List.of("连续分配", "分页", "分段", "页表")),
                        chapter(5, "虚拟存储器", List.of("请求分页", "页面置换算法", "抖动")),
                        chapter(6, "输入输出系统", List.of("I/O 控制方式", "缓冲", "磁盘调度")),
                        chapter(7, "文件管理", List.of("文件结构", "目录", "共享与保护")),
                        chapter(8, "磁盘存储器管理", List.of("磁盘结构", "RAID")))));
    }

    @GetMapping("/courses/{courseId}/assignments")
    public ApiResponse<Map<String, Object>> assignments(
            @PathVariable Long courseId,
            @RequestParam(name = "status", defaultValue = "open") String status,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);
        return ApiResponse.ok(Map.of(
                "courseId", String.valueOf(courseId),
                "items", List.of(
                        Map.of("id", "a1", "title", "实验一：进程调度算法实现",
                                "dueAt", "2026-12-18T23:59:00", "type", "LAB"),
                        Map.of("id", "a2", "title", "作业二：银行家算法计算题",
                                "dueAt", "2026-12-22T23:59:00", "type", "HOMEWORK"))));
    }

    @GetMapping("/courses/{courseId}/stats")
    public ApiResponse<Map<String, Object>> stats(
            @PathVariable Long courseId,
            @RequestParam(name = "scope", defaultValue = "self") String scope,
            @RequestParam(name = "studentId", required = false) String studentId,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);
        return ApiResponse.ok(Map.of(
                "courseId", String.valueOf(courseId),
                "scope", scope,
                "avg", 76.5,
                "weakPoints", List.of(
                        Map.of("knowledgePoint", "死锁的四个必要条件", "masteryScore", 0.42),
                        Map.of("knowledgePoint", "银行家算法的安全性检查", "masteryScore", 0.38),
                        Map.of("knowledgePoint", "页面置换算法", "masteryScore", 0.61)),
                "trend", List.of(
                        Map.of("week", "2026-W48", "score", 71.0),
                        Map.of("week", "2026-W49", "score", 74.5),
                        Map.of("week", "2026-W50", "score", 76.5)),
                "note", "self".equals(scope) ? "个人学情数据" : "班级维度数据已脱敏"));
    }

    // POST /internal/v1/review-plans 已由 InternalReviewController 真实实现。
    // 这里不能保留 mock 版本：两个 @PostMapping 映射同一路径，
    // Spring 启动时直接报 "Ambiguous mapping"，应用起不来。

    // ================================================================
    // mock 数据（仅 internal.mock-enabled=true 时使用）
    // ================================================================

    private SearchResult mockSearch(String query, int limit) {
        List<Citation> pool = List.of(
                new Citation("1", "第3章 处理机调度与死锁.pptx", 93, 0.881,
                        "产生死锁的四个必要条件：互斥、请求和保持、不剥夺、环路等待。", "c_001", "d_001"),
                new Citation("2", "第3章 处理机调度与死锁.pptx", 118, 0.854,
                        "银行家算法在资源分配前判断系统是否处于安全状态。", "c_002", "d_001"));
        List<Citation> filtered = pool.stream().limit(Math.max(1, Math.min(limit, 10))).toList();
        return new SearchResult(filtered, filtered.size(), "MOCK");
    }

    private static Map<String, Object> chapter(int no, String title, List<String> points) {
        return Map.of("no", no, "title", title, "knowledgePoints", points);
    }

    private static String truncate(String s, int max) {
        return s == null ? "" : (s.length() <= max ? s : s.substring(0, max));
    }

    private static double round(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    /**
     * 构造检索过滤条件。
     *
     * <p>交给 {@link AuthzService} 算，因为它掌握课程成员关系与文件夹子树。
     * 这里只负责"没有 userId 时按未登录处理"。
     */
    private SearchFilter buildFilter(Long userId, Long courseId, Long folderId) {
        if (userId == null) {
            // 未登录：只能看公开资料。folderId 也失效（公开资料不受文件夹限制）
            return new SearchFilter(-1L, List.of(), List.of(), true);
        }
        // 构造最小 Principal 供 AuthzService 使用。
        // role 传 null：AuthzService 的判定靠课程成员关系，不靠 JWT 里的角色
        // （学生可能是某门课的助教，角色不能一刀切）。
        var me = new com.zhidu.service.auth.CurrentUser.Principal(userId, null, null, null);
        SearchFilter base = authzService.buildSearchFilter(me, courseId);

        // 指定了文件夹时，进一步收窄到该文件夹（仍保留原有的课程与公开可见性）
        if (folderId != null) {
            return new SearchFilter(
                    base.userId(),
                    base.accessibleCourseIds(),
                    List.of(folderId),
                    base.onlyPublic());
        }
        return base;
    }

    private void checkToken(String token) {
        if (internalToken == null || internalToken.isBlank()) {
            return;
        }
        if (!internalToken.equals(token)) {
            // 用 ForbiddenException（403）而不是 IllegalArgumentException（400）：
            // "令牌无效"是权限问题，不是参数写错。混成 400 会让 Python 侧
            // 把鉴权失败当成请求格式问题去重试，永远重试不成功。
            throw new com.zhidu.service.auth.CurrentUser.ForbiddenException("内网令牌无效");
        }
    }
}
