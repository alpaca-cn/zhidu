package com.zhidu.controller;

import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.zhidu.common.ApiResponse;
import com.zhidu.common.ApiResponse.Citation;
import com.zhidu.common.ApiResponse.SearchResult;

/**
 * 内网数据接口（供 Python Agent 调用）。
 *
 * <p><b>RESTful 设计</b>：资源用名词 + 路径参数，动作交给 HTTP 方法。
 * <pre>
 * GET  /internal/v1/courses/{courseId}/materials?q=&limit=   检索课程资料
 * GET  /internal/v1/courses/{courseId}/outline               课程大纲
 * GET  /internal/v1/courses/{courseId}/assignments           作业列表
 * GET  /internal/v1/courses/{courseId}/stats?scope=&studentId= 学情统计
 * POST /internal/v1/review-plans                             创建复习计划
 * </pre>
 *
 * <p><b>与 PaiSmart 的差别</b>：PaiSmart 是 {@code /api/v1/search/hybrid} + query 参数，
 * 那是 RPC 风格。本项目的工具接口统一按 REST 组织，课程作为路径上的父资源，
 * 这样 {@code /courses/1/materials} 一眼能看出"1 号课程的资料"。
 *
 * <p><b>D1 上午：返回固定假数据</b>，让何家劲的 WebSocket 和江正雨的 Agent
 * 今天上午就能联调。D1 下午杨斌替换实现，<b>URL 与响应结构完全不变</b>。
 */
@RestController
@RequestMapping("/internal/v1")
public class ToolMockController {

    @org.springframework.beans.factory.annotation.Value("${internal.token:}")
    private String internalToken;

    // ================================================================
    // 课程资料（检索）
    // ================================================================

    @GetMapping("/courses/{courseId}/materials")
    public ApiResponse<SearchResult> materials(
            @PathVariable String courseId,
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "limit", defaultValue = "6") int limit,
            @RequestParam(name = "folderId", required = false) String folderId,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);
        sleepQuietly(180);

        if (query == null || query.isBlank()) {
            return ApiResponse.ok(SearchResult.of(List.of()));
        }

        List<Citation> pool = mockCitations();
        List<Citation> filtered = filterByQuery(pool, query);
        List<Citation> limited = filtered.stream().limit(Math.max(1, Math.min(limit, 10))).toList();
        return ApiResponse.ok(new SearchResult(limited, limited.size(), null));
    }

    // ================================================================
    // 课程大纲
    // ================================================================

    @GetMapping("/courses/{courseId}/outline")
    public ApiResponse<Map<String, Object>> outline(
            @PathVariable String courseId,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);
        sleepQuietly(80);

        return ApiResponse.ok(Map.of(
                "courseId", courseId,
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
                        chapter(8, "磁盘存储器管理", List.of("磁盘结构", "RAID"))
                )));
    }

    // ================================================================
    // 作业
    // ================================================================

    @GetMapping("/courses/{courseId}/assignments")
    public ApiResponse<Map<String, Object>> assignments(
            @PathVariable String courseId,
            @RequestParam(name = "status", defaultValue = "open") String status,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);
        sleepQuietly(60);

        return ApiResponse.ok(Map.of(
                "courseId", courseId,
                "items", List.of(
                        Map.of("id", "a1",
                                "title", "实验一：进程调度算法实现",
                                "dueAt", "2026-12-18T23:59:00",
                                "type", "LAB"),
                        Map.of("id", "a2",
                                "title", "作业二：银行家算法计算题",
                                "dueAt", "2026-12-22T23:59:00",
                                "type", "HOMEWORK"))));
    }

    // ================================================================
    // 学情统计
    // ================================================================

    @GetMapping("/courses/{courseId}/stats")
    public ApiResponse<Map<String, Object>> stats(
            @PathVariable String courseId,
            @RequestParam(name = "scope", defaultValue = "self") String scope,
            @RequestParam(name = "studentId", required = false) String studentId,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);
        sleepQuietly(100);

        return ApiResponse.ok(Map.of(
                "courseId", courseId,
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
                // 合规：班级维度只返回聚合与伪名
                "note", scope.equals("class")
                        ? "班级维度数据已脱敏，仅返回聚合值与伪名"
                        : "个人学情数据"));
    }

    // ================================================================
    // 复习计划（集合资源，POST 创建）
    // ================================================================

    @PostMapping("/review-plans")
    public ApiResponse<Map<String, Object>> createReviewPlan(
            @RequestBody Map<String, Object> body,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);
        sleepQuietly(120);

        // mock 不落库，只回一个假 planId。D3 由何家劲换成真实写入。
        String planId = "plan_mock_" + (System.currentTimeMillis() % 100000);
        return ApiResponse.ok(Map.of(
                "planId", planId,
                "mock", true,
                "note", "mock 实现，未落库；D3 替换为真实写入 review_plans 表"));
    }

    // ================================================================
    // mock 数据
    // ================================================================

    /**
     * 真实课件片段（《操作系统》第 3 章，页码真实）。
     *
     * <p>用真实内容而非占位文本，是为了让江正雨调 prompt 时看到真实中文学术
     * 文本，避免联调后期才发现 prompt 不适配。
     */
    private List<Citation> mockCitations() {
        return List.of(
                new Citation("1", "第3章 处理机调度与死锁.pptx", 93, 0.881,
                        "产生死锁的四个必要条件：1、互斥条件（只能一人使用）——进程对所分配到的资源进行排它性使用；"
                                + "2、请求和保持条件（兜里攒着一个，又要求另一个）——进程已经保持了至少一个资源，"
                                + "但又提出了新的资源请求；3、不剥夺条件（占着，不给）——进程已获得的资源在未使用完之前不能被剥夺；"
                                + "4、环路等待条件（自己不释放，抢对方的）——发生死锁时必然存在一个进程-资源的环形链。",
                        "c_001", "d_001"),
                new Citation("2", "第3章 处理机调度与死锁.pptx", 118, 0.854,
                        "银行家算法是一种避免死锁的算法。在资源分配前，先判断系统是否处于安全状态："
                                + "若存在一个安全序列使所有进程都能顺利完成，则分配是安全的；否则暂不分配，让请求进程等待。",
                        "c_002", "d_001"),
                new Citation("3", "第3章 处理机调度与死锁.pptx", 150, 0.734,
                        "死锁的检测与解除：通过资源分配图化简判断是否存在环路。"
                                + "解除死锁的方法包括资源剥夺法、撤销进程法和进程回退法。",
                        "c_003", "d_001"),
                new Citation("4", "第3章 处理机调度与死锁.pptx", 45, 0.576,
                        "进程调度的基本方式包括：先来先服务（FCFS）、短作业优先（SJF）、"
                                + "时间片轮转（RR）、优先级调度和多级反馈队列。",
                        "c_004", "d_001"),
                new Citation("5", "第4章 存储器管理1.pptx", 22, 0.488,
                        "分页存储管理将逻辑地址空间分成大小相等的页，通过页表实现逻辑地址到物理地址的转换。",
                        "c_005", "d_002"));
    }

    /** 按关键词分流，让不同提问返回不同结果——固定返回同一批反而假。 */
    private List<Citation> filterByQuery(List<Citation> pool, String query) {
        if (query.contains("银行家") || query.contains("避免")) {
            List<Citation> r = pool.stream().filter(c -> c.snippet().contains("银行家")).toList();
            return r.isEmpty() ? pool : r;
        }
        if (query.contains("调度") || query.contains("时间片")) {
            List<Citation> r = pool.stream().filter(c -> c.snippet().contains("调度")).toList();
            return r.isEmpty() ? pool : r;
        }
        if (query.contains("分页") || query.contains("地址")) {
            List<Citation> r = pool.stream().filter(c -> c.snippet().contains("分页")).toList();
            return r.isEmpty() ? pool : r;
        }
        return pool;
    }

    private static Map<String, Object> chapter(int no, String title, List<String> points) {
        return Map.of("no", no, "title", title, "knowledgePoints", points);
    }

    // ================================================================
    // 辅助
    // ================================================================

    private void checkToken(String token) {
        if (internalToken == null || internalToken.isBlank()) {
            return; // 未配置时放行（本地开发）
        }
        if (!internalToken.equals(token)) {
            throw new IllegalArgumentException("FORBIDDEN: 内网令牌无效");
        }
    }

    private void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
