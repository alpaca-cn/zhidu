package com.zhidu.controller;

import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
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
 * 内网工具接口（供 Python Agent 调用）。
 *
 * <p><b>D1 上午：这些接口返回固定假数据</b>，目的是让何家劲的 WebSocket 和
 * 江正雨的 Agent 循环今天上午就能联调，不用等真检索链路做完。
 *
 * <p><b>D1 下午：杨斌把这里的实现换成真实的 SearchBackend + 数据库查询</b>，
 * <b>接口契约完全不变</b>——这正是先做 mock 的价值：三个人并行，不互相阻塞。
 *
 * <p>假数据取材于真实课件《操作系统》第 3 章「处理机调度与死锁」，
 * 页码与内容都是真实的，替换实现后前端不用改任何东西。
 *
 * <p>鉴权：{@code X-Internal-Token} 头，与 Python 侧 {@code INTERNAL_TOKEN} 一致。
 */
@RestController
@RequestMapping("/internal/v1/tools")
public class ToolMockController {

    @Value("${internal.token:}")
    private String internalToken;

    /** 是否返回 mock 数据。D1 下午替换实现后置为 false。 */
    @Value("${internal.mock-enabled:true}")
    private boolean mockEnabled;

    // ================================================================
    // 工具 1：检索课程资料（最重要，江正雨的 Agent 主要靠它）
    // ================================================================

    @GetMapping("/course-material")
    public ApiResponse<SearchResult> courseMaterial(
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "courseId", required = false) String courseId,
            @RequestParam(name = "topK", defaultValue = "6") int topK,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);

        // 模拟检索延迟，让前端能看出"正在检索"状态
        sleepQuietly(180);

        if (query == null || query.isBlank()) {
            return ApiResponse.ok(SearchResult.of(List.of()));
        }

        List<Citation> mock = mockCitations().stream().limit(Math.max(1, Math.min(topK, 10))).toList();
        // 按查询词简单过滤：命中"死锁/必要条件"返回第一条，否则全给
        // 这一步是为了让演示时不同提问能出不同结果，看起来像真的
        List<Citation> filtered = mock;
        if (query.contains("银行家") || query.contains("避免")) {
            filtered = mock.stream().filter(c -> c.snippet().contains("银行家")).toList();
            if (filtered.isEmpty()) {
                filtered = mock;
            }
        } else if (query.contains("调度") || query.contains("时间片")) {
            filtered = mock.stream().filter(c -> c.snippet().contains("调度")).toList();
            if (filtered.isEmpty()) {
                filtered = mock;
            }
        }

        return ApiResponse.ok(new SearchResult(filtered, filtered.size(), null));
    }

    // ================================================================
    // 工具 2：课程大纲
    // ================================================================

    @GetMapping("/course-outline")
    public ApiResponse<Object> courseOutline(
            @RequestParam(name = "courseId", required = false) String courseId,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);
        sleepQuietly(80);

        return ApiResponse.ok(new Object() {
            public final String courseName = "操作系统";
            public final List<Object> chapters = List.of(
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
            );
        });
    }

    // ================================================================
    // 工具 3：作业列表
    // ================================================================

    @GetMapping("/assignments")
    public ApiResponse<Object> assignments(
            @RequestParam(name = "courseId", required = false) String courseId,
            @RequestParam(name = "status", defaultValue = "open") String status,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);
        sleepQuietly(60);

        return ApiResponse.ok(new Object() {
            public final List<Object> items = List.of(
                    assignment("a1", "实验一：进程调度算法实现", "2026-12-18T23:59:00"),
                    assignment("a2", "作业二：银行家算法计算题", "2026-12-22T23:59:00")
            );
        });
    }

    // ================================================================
    // 工具 4：学情统计
    // ================================================================

    @GetMapping("/learning-stats")
    public ApiResponse<Object> learningStats(
            @RequestParam(name = "courseId", required = false) String courseId,
            @RequestParam(name = "scope", defaultValue = "self") String scope,
            @RequestParam(name = "studentId", required = false) String studentId,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);
        sleepQuietly(100);

        return ApiResponse.ok(new Object() {
            public final double avg = 76.5;
            public final List<Object> weakPoints = List.of(
                    weakPoint("死锁的四个必要条件", 0.42),
                    weakPoint("银行家算法的安全性检查", 0.38),
                    weakPoint("页面置换算法", 0.61)
            );
            public final List<Object> trend = List.of(
                    trendItem("2026-W48", 71.0),
                    trendItem("2026-W49", 74.5),
                    trendItem("2026-W50", 76.5)
            );
            public final String note = "班级维度数据已脱敏，仅返回聚合值与伪名";
        });
    }

    // ================================================================
    // 工具 5：创建复习计划（写操作）
    // ================================================================

    @PostMapping("/review-plan")
    public ApiResponse<Object> createReviewPlan(
            @RequestBody java.util.Map<String, Object> body,
            @RequestHeader(name = "X-Internal-Token", required = false) String token) {

        checkToken(token);
        sleepQuietly(120);

        // mock 实现不落库，只回一个假 planId
        // D3 由何家劲换成真实写入 review_plans 表
        String planId = "plan_mock_" + System.currentTimeMillis() % 100000;
        return ApiResponse.ok(new Object() {
            public final String planId2 = planId;
            public final boolean mock = true;
            public final String note = "mock 实现，未落库；D3 替换为真实写入";
        });
    }

    // ================================================================
    // 辅助：mock 数据
    // ================================================================

    /**
     * 真实课件片段（来自《操作系统》第 3 章 PPTX，页码真实）。
     *
     * <p>用真实内容而不是 lorem ipsum，是为了让江正雨调 prompt 时能看到
     * 真实的中文学术文本，避免联调后期才发现 prompt 不适配。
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
                                + "若存在一个安全序列使所有进程都能顺利完成，则分配是安全的；"
                                + "否则暂不分配，让请求进程等待。",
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
                        "c_005", "d_002")
        );
    }

    private static Object chapter(int no, String title, List<String> points) {
        return new Object() {
            public final int chapterNo = no;
            public final String chapterTitle = title;
            public final List<String> knowledgePoints = points;
        };
    }

    private static Object assignment(String id, String title, String dueAt) {
        return new Object() {
            public final String assignmentId = id;
            public final String assignmentTitle = title;
            public final String dueTime = dueAt;
        };
    }

    private static Object weakPoint(String k, double score) {
        return new Object() {
            public final String knowledgePoint = k;
            public final double masteryScore = score;
        };
    }

    private static Object trendItem(String week, double score) {
        return new Object() {
            public final String weekLabel = week;
            public final double avgScore = score;
        };
    }

    // ================================================================
    // 辅助：鉴权与延迟
    // ================================================================

    private void checkToken(String token) {
        if (internalToken == null || internalToken.isBlank()) {
            // 未配置令牌时放行（本地开发）
            return;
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
