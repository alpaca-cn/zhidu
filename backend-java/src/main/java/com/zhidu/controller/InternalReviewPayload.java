package com.zhidu.controller;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.zhidu.service.review.ReviewScheduler;

/**
 * 把 Agent 送来的 JSON 请求体解析成排期结构（契约 docs/08 §4.5）。
 *
 * <h3>为什么单独抽一个类</h3>
 * 这段逻辑全是"从 Map 里挖值 + 类型转换 + 兜底"，是最容易写错、
 * 又最不容易被编译器发现的一类代码。它被抽出来之前住在 Controller 里，
 * 曾经出过一个只有手工 curl 才能发现的 bug：用"只保留 Map 元素"的
 * 通用方法去解析 {@code knowledgePoints} 字符串数组，
 * 结果知识点恒为空、接口永远报"没有知识点"。
 *
 * <p>抽成纯静态类后就能用单元测试把每种畸形输入都钉死，
 * 不需要起 Spring、不需要数据库。
 */
public final class InternalReviewPayload {

    private InternalReviewPayload() {
    }

    /** 解析结果。 */
    public record Parsed(
            int dayCount,
            LocalDate startDate,
            List<ReviewScheduler.ScheduledDay> schedule,
            Map<String, String> summaries,
            Map<String, String> evidences) {
    }

    /**
     * 解析请求体。
     *
     * @throws IllegalArgumentException 缺必填、越界，或最终没有任何知识点
     */
    public static Parsed parse(Map<String, Object> body) {
        if (body == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }

        Long studentId = lng(body.get("studentId"));
        Long courseId = lng(body.get("courseId"));
        if (studentId == null) {
            throw new IllegalArgumentException("studentId 不能为空");
        }
        if (courseId == null) {
            throw new IllegalArgumentException("courseId 不能为空");
        }

        int days = intOf(body.get("days"), 6);
        int dailyMinutes = intOf(body.get("dailyMinutes"), 60);
        if (days < 1 || days > 60) {
            throw new IllegalArgumentException("days 应在 1–60 之间，当前 " + days);
        }
        if (dailyMinutes < 10 || dailyMinutes > 600) {
            throw new IllegalArgumentException("dailyMinutes 应在 10–600 之间，当前 " + dailyMinutes);
        }

        LocalDate startDate = parseDate(body.get("startDate"), LocalDate.now());

        List<Map<String, Object>> rawItems = asObjectList(body.get("items"));
        if (rawItems.isEmpty()) {
            throw new IllegalArgumentException("items 不能为空：没有任何考点就无法成计划");
        }

        List<ReviewScheduler.ScheduledDay> schedule = new ArrayList<>(rawItems.size());
        Map<String, String> summaries = new LinkedHashMap<>();
        Map<String, String> evidences = new LinkedHashMap<>();

        int dayIndex = 0;
        for (Map<String, Object> raw : rawItems) {
            // 契约里每个 item 是"一天"，考点 key 是 knowledgePoints（字符串数组）。
            // 必须用 stringList：用 asObjectList 会把字符串全部过滤掉，
            // 得到空的知识点列表——这正是曾经的那个 bug。
            List<String> points = stringList(raw.get("knowledgePoints"));
            if (points.isEmpty()) {
                continue; // 空的一天跳过，不生成一个没有内容的日期
            }

            dayIndex++;
            LocalDate date = parseDate(raw.get("date"), startDate.plusDays(dayIndex - 1L));
            int est = intOf(raw.get("estMinutes"),
                    ReviewScheduler.DEFAULT_MINUTES_PER_POINT * points.size());
            boolean reviewDay = Boolean.TRUE.equals(raw.get("reviewDay"));

            // 摘要与 evidence：Agent 给了就用，没给就留空。
            // 留空而不是编造——evidence 的用途是"逐字摘抄可校验"，
            // 编一句看起来像原文的话，等于把可校验性变成不可校验。
            for (String name : points) {
                if (raw.get("summaries") instanceof Map<?, ?> m && m.get(name) != null) {
                    summaries.put(name, String.valueOf(m.get(name)));
                }
                if (raw.get("evidences") instanceof Map<?, ?> m && m.get(name) != null) {
                    evidences.put(name, String.valueOf(m.get(name)));
                }
            }

            schedule.add(new ReviewScheduler.ScheduledDay(
                    dayIndex, date, reviewDay, List.copyOf(points), est,
                    goalOf(dayIndex, days, reviewDay, points), List.of()));
        }

        if (schedule.isEmpty()) {
            throw new IllegalArgumentException("items 里没有任何知识点，无法成计划");
        }
        return new Parsed(schedule.size(), startDate, schedule, summaries, evidences);
    }

    /**
     * 目标文案。
     *
     * <p>与 {@code ReviewScheduler} 内部的 {@code goalOf} 口径一致，
     * 但复制一份而不是把那个私有方法暴露出来：Agent 给的排期可能不遵循
     * "每 3 天回顾日"的规则（它有自己的判断），复用内部逻辑会给出与实际不符的文案。
     */
    private static String goalOf(int dayIndex, int days, boolean reviewDay, List<String> points) {
        if (reviewDay) {
            return "回顾日：重做 " + points.size() + " 个错题考点";
        }
        if (dayIndex == 1) {
            return "开学第一天：先攻克权重最高的 " + points.size() + " 个考点";
        }
        if (dayIndex == days) {
            return "考前最后一天：过一遍 " + points.size() + " 个考点";
        }
        return "第 " + dayIndex + " 天：" + points.size() + " 个考点";
    }

    // ---- 类型解析 ----

    /** 把 JSON 数组解析成"对象数组"（仅用于 items）。 */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> asObjectList(Object o) {
        if (!(o instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof Map<?, ?> m) {
                out.add((Map<String, Object>) m);
            }
        }
        return out;
    }

    /**
     * 把 JSON 数组解析成"字符串数组"，过滤空白与嵌套结构。
     *
     * <p>专用于 {@code knowledgePoints}。不能与 {@link #asObjectList} 混用：
     * 那个只保留 Map，字符串会被静默丢掉。
     */
    static List<String> stringList(Object o) {
        if (!(o instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item == null || item instanceof Map || item instanceof List) {
                continue; // 嵌套结构不是考点名
            }
            String s = String.valueOf(item).trim();
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return out;
    }

    static Long lng(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static int intOf(Object o, int fallback) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        if (o == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    static LocalDate parseDate(Object o, LocalDate fallback) {
        String s = o == null ? null : String.valueOf(o);
        if (s == null || s.isBlank()) {
            return fallback;
        }
        try {
            return LocalDate.parse(s.trim());
        } catch (DateTimeParseException e) {
            return fallback;
        }
    }
}
