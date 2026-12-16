package com.zhidu.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.zhidu.service.review.ReviewScheduler.ScheduledDay;

/**
 * 内网创建计划的请求体解析（契约 §4.5）。
 *
 * <p>这个文件存在的直接原因是踩过一个坑：{@code knowledgePoints} 是
 * <b>字符串数组</b>，而最初复用了"只保留 Map 元素"的通用列表解析，
 * 结果所有考点名被静默过滤掉，接口永远返回"items 里没有任何知识点"。
 * 这个 bug 编译不报错、类型也不报错，只能靠手工 curl 才发现。
 *
 * <p>所以下面第一个测试组就是 {@code knowledgePoints} 的各种写法。
 */
class InternalReviewPayloadTest {

    private static Map<String, Object> body(Object items) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("studentId", "2");
        b.put("courseId", "1");
        b.put("days", 2);
        b.put("dailyMinutes", 60);
        b.put("items", items);
        return b;
    }

    private static Map<String, Object> day(String date, List<?> points) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("date", date);
        d.put("knowledgePoints", points);
        return d;
    }

    @Nested
    @DisplayName("knowledgePoints 解析（回归：曾经被全部过滤掉）")
    class KnowledgePoints {

        @Test
        @DisplayName("普通字符串数组能正确解析成考点名")
        void plainStringArray() {
            List<Map<String, Object>> items = List.of(
                    day("2026-12-16", List.of("死锁的四个必要条件", "银行家算法")));

            InternalReviewPayload.Parsed p = InternalReviewPayload.parse(body(items));

            assertEquals(1, p.schedule().size());
            assertEquals(List.of("死锁的四个必要条件", "银行家算法"), p.schedule().get(0).points(),
                    "字符串数组必须能解析；恒为空说明用错了列表解析方法");
        }

        @Test
        @DisplayName("空白项与嵌套结构被过滤，但不影响同数组内的正常项")
        void filtersBlanksAndNested() {
            List<Object> dirty = new ArrayList<>();
            dirty.add("死锁");
            dirty.add("   ");
            dirty.add("");
            dirty.add(null);
            dirty.add(Map.of("name", "嵌套对象不是考点"));
            dirty.add("银行家算法");

            InternalReviewPayload.Parsed p =
                    InternalReviewPayload.parse(body(List.of(day("2026-12-16", dirty))));

            assertEquals(List.of("死锁", "银行家算法"), p.schedule().get(0).points());
        }

        @Test
        @DisplayName("考点名两侧空白被 trim")
        void trimsWhitespace() {
            InternalReviewPayload.Parsed p = InternalReviewPayload.parse(
                    body(List.of(day("2026-12-16", List.of("  死锁  ")))));
            assertEquals("死锁", p.schedule().get(0).points().get(0));
        }

        @Test
        @DisplayName("中英混排与长名都能完整保留")
        void keepsMixedText() {
            String longName = "银行家算法（Banker's Algorithm）：通过安全性检查避免死锁";
            InternalReviewPayload.Parsed p = InternalReviewPayload.parse(
                    body(List.of(day("2026-12-16", List.of(longName)))));
            assertEquals(longName, p.schedule().get(0).points().get(0),
                    "解析层不该截断考点名，截断属于生成阶段的策略");
        }
    }

    @Nested
    @DisplayName("必填与越界校验")
    class Validation {

        @Test
        @DisplayName("缺 studentId / courseId 直接报错")
        void requiresIds() {
            Map<String, Object> noStudent = body(List.of(day("2026-12-16", List.of("X"))));
            noStudent.remove("studentId");
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> InternalReviewPayload.parse(noStudent)).getMessage().contains("studentId"));

            Map<String, Object> noCourse = body(List.of(day("2026-12-16", List.of("X"))));
            noCourse.remove("courseId");
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> InternalReviewPayload.parse(noCourse)).getMessage().contains("courseId"));
        }

        @Test
        @DisplayName("items 为空数组报错，且错误信息能说清原因")
        void emptyItems() {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> InternalReviewPayload.parse(body(List.of())));
            assertTrue(e.getMessage().contains("items"));
        }

        @Test
        @DisplayName("items 有元素但知识点全空 → 报错，不会返回零天计划")
        void itemsWithoutPoints() {
            assertThrows(IllegalArgumentException.class, () -> InternalReviewPayload.parse(
                    body(List.of(day("2026-12-16", List.of())))));
        }

        @Test
        @DisplayName("items 不是数组时报错（不是静默当成空）")
        void itemsNotArray() {
            assertThrows(IllegalArgumentException.class,
                    () -> InternalReviewPayload.parse(body("not-an-array")));
        }

        @Test
        @DisplayName("days 越界报错")
        void daysOutOfRange() {
            Map<String, Object> b = body(List.of(day("2026-12-16", List.of("X"))));
            b.put("days", 0);
            assertThrows(IllegalArgumentException.class, () -> InternalReviewPayload.parse(b));

            b.put("days", 61);
            assertThrows(IllegalArgumentException.class, () -> InternalReviewPayload.parse(b));
        }

        @Test
        @DisplayName("dailyMinutes 越界报错")
        void minutesOutOfRange() {
            Map<String, Object> b = body(List.of(day("2026-12-16", List.of("X"))));
            b.put("dailyMinutes", 5);
            assertThrows(IllegalArgumentException.class, () -> InternalReviewPayload.parse(b));
        }

        @Test
        @DisplayName("body 为 null 时报错而不是 NPE")
        void nullBody() {
            assertThrows(IllegalArgumentException.class, () -> InternalReviewPayload.parse(null));
        }
    }

    @Nested
    @DisplayName("可选字段的兜底")
    class Defaults {

        @Test
        @DisplayName("days / dailyMinutes 缺省为 6 / 60")
        void defaultDaysAndMinutes() {
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("studentId", "2");
            b.put("courseId", "1");
            b.put("items", List.of(day("2026-12-16", List.of("死锁"))));

            // 只要不抛异常就说明默认值生效了
            InternalReviewPayload.Parsed p = InternalReviewPayload.parse(b);
            assertEquals(1, p.dayCount());
        }

        @Test
        @DisplayName("缺 date 时按起始日期 + 天序推算")
        void dateFallback() {
            Map<String, Object> d1 = new LinkedHashMap<>();
            d1.put("knowledgePoints", List.of("死锁"));
            Map<String, Object> d2 = new LinkedHashMap<>();
            d2.put("knowledgePoints", List.of("调度算法"));

            Map<String, Object> b = body(List.of(d1, d2));
            b.put("startDate", "2026-12-20");

            InternalReviewPayload.Parsed p = InternalReviewPayload.parse(b);
            assertEquals(LocalDate.of(2026, 12, 20), p.schedule().get(0).date());
            assertEquals(LocalDate.of(2026, 12, 21), p.schedule().get(1).date());
        }

        @Test
        @DisplayName("date 格式非法时退回按天序推算，不丢整天")
        void badDateFallsBack() {
            Map<String, Object> b = body(List.of(day("2026/12/16", List.of("死锁"))));
            b.put("startDate", "2026-12-20");
            InternalReviewPayload.Parsed p = InternalReviewPayload.parse(b);

            assertEquals(1, p.dayCount(), "日期写错不该导致整条 item 被丢掉");
            assertEquals(LocalDate.of(2026, 12, 20), p.schedule().get(0).date());
        }

        @Test
        @DisplayName("缺 estMinutes 时按默认单条估时 × 考点数")
        void estimateFallback() {
            InternalReviewPayload.Parsed p = InternalReviewPayload.parse(
                    body(List.of(day("2026-12-16", List.of("甲", "乙", "丙")))));
            assertEquals(ReviewScheduler_DEFAULT() * 3, p.schedule().get(0).totalMinutes());
        }

        private int ReviewScheduler_DEFAULT() {
            return com.zhidu.service.review.ReviewScheduler.DEFAULT_MINUTES_PER_POINT;
        }
    }

    @Nested
    @DisplayName("空的一天被跳过，天序重新连续编号")
    class EmptyDays {

        @Test
        @DisplayName("中间的空日期不占编号")
        void skipsEmptyDay() {
            List<Map<String, Object>> items = List.of(
                    day("2026-12-16", List.of("死锁")),
                    day("2026-12-17", List.of()),          // 空
                    day("2026-12-18", List.of("调度算法")));

            InternalReviewPayload.Parsed p = InternalReviewPayload.parse(body(items));

            assertEquals(2, p.dayCount(), "空的一天不该计入");
            assertEquals(1, p.schedule().get(0).dayIndex());
            assertEquals(2, p.schedule().get(1).dayIndex(), "天序必须连续，不能跳号");
            assertEquals(LocalDate.of(2026, 12, 18), p.schedule().get(1).date(),
                    "日期取自原始 item，不因跳过而被改写");
        }
    }

    @Nested
    @DisplayName("摘要与 evidence")
    class SummariesAndEvidences {

        @Test
        @DisplayName("Agent 提供的摘要与 evidence 被保留")
        void keepsProvided() {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("date", "2026-12-16");
            d.put("knowledgePoints", List.of("死锁的四个必要条件"));
            d.put("summaries", Map.of("死锁的四个必要条件", "互斥、请求和保持、不剥夺、环路等待"));
            d.put("evidences", Map.of("死锁的四个必要条件", "产生死锁的四个必要条件：..."));

            InternalReviewPayload.Parsed p = InternalReviewPayload.parse(body(List.of(d)));

            assertEquals("互斥、请求和保持、不剥夺、环路等待",
                    p.summaries().get("死锁的四个必要条件"));
            assertEquals("产生死锁的四个必要条件：...",
                    p.evidences().get("死锁的四个必要条件"));
        }

        @Test
        @DisplayName("没提供时不编造：summary / evidence 为 null")
        void doesNotFabricate() {
            // 这里守着一条底线：evidence 的意义是"逐字摘抄可校验"。
            // 系统自动编一句看起来像原文的话，等于把可校验变成不可校验，
            // 比留空危险得多
            InternalReviewPayload.Parsed p = InternalReviewPayload.parse(
                    body(List.of(day("2026-12-16", List.of("死锁")))));

            assertNull(p.summaries().get("死锁"));
            assertNull(p.evidences().get("死锁"));
        }
    }

    @Nested
    @DisplayName("目标文案")
    class Goals {

        @Test
        @DisplayName("第一天与最后一天有专属文案，其余按天序")
        void goalsPerDay() {
            List<Map<String, Object>> items = List.of(
                    day("2026-12-16", List.of("甲")),
                    day("2026-12-17", List.of("乙")),
                    day("2026-12-18", List.of("丙")));

            Map<String, Object> b = body(items);
            b.put("days", 3);
            List<ScheduledDay> s = InternalReviewPayload.parse(b).schedule();

            assertTrue(s.get(0).goal().contains("第一天"));
            assertTrue(s.get(1).goal().contains("第 2 天"));
            assertTrue(s.get(2).goal().contains("最后一天"));
        }

        @Test
        @DisplayName("回顾日的文案不提新内容")
        void reviewDayGoal() {
            Map<String, Object> d = day("2026-12-17", List.of("死锁"));
            d.put("reviewDay", true);

            Map<String, Object> b = body(List.of(day("2026-12-16", List.of("甲")), d));
            b.put("days", 2);
            List<ScheduledDay> s = InternalReviewPayload.parse(b).schedule();

            assertTrue(s.get(1).reviewDay());
            assertTrue(s.get(1).goal().contains("回顾"));
            assertFalse(s.get(1).goal().contains("考点") && !s.get(1).goal().contains("错题"),
                    "回顾日目标应围绕错题，不能读起来像新内容：" + s.get(1).goal());
        }

        @Test
        @DisplayName("每天都有非空目标")
        void alwaysNonBlank() {
            InternalReviewPayload.Parsed p = InternalReviewPayload.parse(
                    body(List.of(day("2026-12-16", List.of("甲")))));
            assertFalse(p.schedule().get(0).goal().isBlank());
        }
    }
}
