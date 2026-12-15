package com.zhidu.service.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.zhidu.service.review.ReviewScheduler.Point;
import com.zhidu.service.review.ReviewScheduler.ScheduledDay;

/**
 * 排期算法的边界测试。
 *
 * <p>排期是全书最容易被质疑的地方（"为什么这个考点排最后一天"），所以
 * 这里测的不是"结果好看"，而是几条<b>可对客户解释的承诺</b>：
 * <ul>
 *   <li>每天不超时（超时的计划学生做不完，等于没计划）</li>
 *   <li>回顾日只放错题，而且不落在最后一天</li>
 *   <li>同一天不出现重复考点</li>
 *   <li>同一输入永远同一输出（否则出了问题无法复现）</li>
 * </ul>
 */
class ReviewSchedulerTest {

    private static final LocalDate START = LocalDate.of(2026, 3, 1);

    private static Point p(String name, double weight, int minutes) {
        return new Point(name, weight, minutes, false);
    }

    private static Point pm(String name, double weight, int minutes) {
        return new Point(name, weight, minutes, true);
    }

    /** 把结果里所有考点名摊平，便于断言"不丢也不重"。 */
    private static List<String> allNames(List<ScheduledDay> days) {
        List<String> out = new ArrayList<>();
        for (ScheduledDay d : days) {
            out.addAll(d.points());
        }
        return out;
    }

    @Nested
    @DisplayName("输入校验")
    class Validation {

        @Test
        @DisplayName("天数或每日时长非正数直接抛异常，不返回空计划")
        void rejectsBadArgs() {
            assertThrows(IllegalArgumentException.class,
                    () -> ReviewScheduler.schedule(List.of(), List.of(), START, 0, 60));
            assertThrows(IllegalArgumentException.class,
                    () -> ReviewScheduler.schedule(List.of(), List.of(), START, 7, 0));
            assertThrows(IllegalArgumentException.class,
                    () -> ReviewScheduler.schedule(List.of(), List.of(), null, 7, 60));
        }

        @Test
        @DisplayName("空考点也要返回完整天数，每天为空而不是直接返回空列表")
        void emptyPointsStillYieldsDays() {
            // 前端按 days.length 渲染日历，这里少一天就会错位
            List<ScheduledDay> days = ReviewScheduler.schedule(List.of(), List.of(), START, 5, 60);
            assertEquals(5, days.size());
            for (ScheduledDay d : days) {
                assertTrue(d.points().isEmpty());
                assertEquals(0, d.totalMinutes());
            }
        }
    }

    @Nested
    @DisplayName("结构与日期")
    class Structure {

        @Test
        @DisplayName("dayIndex 从 1 连续，日期逐天递增")
        void indexesAndDates() {
            List<ScheduledDay> days = ReviewScheduler.schedule(
                    List.of(p("A", 10, 10), p("B", 9, 10)), List.of(), START, 4, 60);
            for (int i = 0; i < days.size(); i++) {
                assertEquals(i + 1, days.get(i).dayIndex());
                assertEquals(START.plusDays(i), days.get(i).date());
            }
        }

        @Test
        @DisplayName("每 3 天一个回顾日，最后一天永不是回顾日")
        void reviewDayPositions() {
            List<ScheduledDay> days = ReviewScheduler.schedule(
                    List.of(p("A", 10, 10)), List.of("A"), START, 10, 60);

            // 3、6、9 是回顾日；10 是最后一天，不是回顾日
            Set<Integer> expected = new HashSet<>(List.of(3, 6, 9));
            Set<Integer> actual = new HashSet<>();
            for (ScheduledDay d : days) {
                if (d.reviewDay()) {
                    actual.add(d.dayIndex());
                }
            }
            assertEquals(expected, actual);
            assertFalse(days.get(days.size() - 1).reviewDay(),
                    "最后一天必须留出来做考前总览");
        }

        @Test
        @DisplayName("只有 2 天时没有回顾日：放进去就等于没时间学新内容")
        void shortPlanHasNoReviewDay() {
            List<ScheduledDay> days = ReviewScheduler.schedule(
                    List.of(p("A", 10, 10)), List.of("A"), START, 2, 60);
            assertEquals(2, days.size());
            assertFalse(days.get(0).reviewDay());
            assertFalse(days.get(1).reviewDay());
        }
    }

    @Nested
    @DisplayName("装箱规则")
    class Packing {

        @Test
        @DisplayName("内容能装下时，每天总时长不超上限")
        void respectsDailyCapacity() {
            // 12 个考点 × 10 分钟 = 120 分钟；6 天里 4 个学习日 × 60 = 240 分钟，装得下
            List<Point> points = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                points.add(p("考点" + i, 40 - i, 10));
            }
            List<ScheduledDay> days = ReviewScheduler.schedule(points, List.of(), START, 6, 60);
            for (ScheduledDay d : days) {
                if (!d.reviewDay()) {
                    assertTrue(d.totalMinutes() <= 60,
                            "第 " + d.dayIndex() + " 天超时：" + d.totalMinutes() + " 分钟");
                }
            }
            assertEquals(12, allNames(days).stream().distinct().count(), "装得下时不该丢考点");
        }

        @Test
        @DisplayName("内容装不下时：摊到各天，不把余量全堆到最后一天")
        void overflowSpreadAcrossDays() {
            // 40 × 12 = 480 分钟内容，6 天只有 5 个学习日（第 3 天是回顾日）
            // 每天 60 分钟 = 300 分钟容量，装不下 180 分钟。
            // 关键断言不是"不超时"（不可能），而是"不崩在最后一天"：
            // 曾经把溢出的全压最后一天，得到 276 分钟的单日计划，学生只会放弃
            List<Point> points = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                points.add(p("考点" + i, 40 - i, 12));
            }
            List<ScheduledDay> days = ReviewScheduler.schedule(points, List.of(), START, 6, 60);

            int lastDay = days.get(5).totalMinutes();
            assertTrue(lastDay <= 60 * 2,
                    "最后一天不该成为垃圾桶，实际 " + lastDay + " 分钟");

            // 溢出要摊开：至少一半以上的学习日都承担了额外负载
            long busyDays = days.stream()
                    .filter(d -> !d.reviewDay() && d.totalMinutes() > 0)
                    .count();
            assertTrue(busyDays >= 4, "溢出后仍只用了 " + busyDays + " 天，摊得不够");

            assertEquals(40, allNames(days).stream().distinct().count(), "溢出的考点也不能丢");
        }

        @Test
        @DisplayName("单条超时的考点不会卡住整个队列")
        void oversizedDoesNotBlockQueue() {
            // 这是贪心装箱最容易踩的坑：游标处的考点装不下就不前进，
            // 于是后面每一天都卡在同一条上，整张表只剩它一条。
            // 修复前这条测试会失败（只有"巨无霸"被排进去）
            List<Point> points = new ArrayList<>();
            points.add(p("巨无霸", 100, 200));
            for (int i = 0; i < 6; i++) {
                points.add(p("正常" + i, 90 - i, 10));
            }
            List<ScheduledDay> days = ReviewScheduler.schedule(points, List.of(), START, 4, 60);

            List<String> names = allNames(days);
            assertEquals(7, names.stream().distinct().count(),
                    "超时考点把队列堵住了，只排进去 " + names);
            assertTrue(names.contains("正常0"), "正常考点必须能排在巨无霸之后");
        }

        @Test
        @DisplayName("权重高的排在前面")
        void higherWeightFirst() {
            List<ScheduledDay> days = ReviewScheduler.schedule(
                    List.of(p("低", 1, 10), p("高", 100, 10), p("中", 50, 10)),
                    List.of(), START, 3, 30);
            assertEquals("高", days.get(0).points().get(0));
            assertEquals("中", days.get(0).points().get(1));
        }

        @Test
        @DisplayName("错题权重 ×1.5，能超过原本略高的普通考点")
        void mistakeBoostChangesOrder() {
            // 普通 100 vs 错题 70×1.5=105，错题应排前面
            List<ScheduledDay> days = ReviewScheduler.schedule(
                    List.of(p("普通", 100, 10), pm("错题", 70, 10)),
                    List.of(), START, 2, 20);
            assertEquals("错题", days.get(0).points().get(0));
        }

        @Test
        @DisplayName("单个考点就超过每日上限时：也排进去，并如实标注超量")
        void oversizedPointIsScheduledNotDropped() {
            // 产品承诺：宁可显示"这条超时了"，
            // 也不要静默丢掉一个核心考点，或塞出一个假装装得下的计划
            List<ScheduledDay> days = ReviewScheduler.schedule(
                    List.of(p("巨无霸", 100, 200), p("小", 1, 5)), List.of(), START, 3, 60);
            assertTrue(allNames(days).contains("巨无霸"), "超量的考点也不能丢");
            assertTrue(allNames(days).contains("小"), "小考点不该被大考点挤掉");

            // 超量事实要在目标文案里说清楚，否则前端只能显示一个莫名其妙的 205 分钟
            assertTrue(days.get(2).goal().contains("超出容量"),
                    "最后一天的目标里要如实标注，实际是：" + days.get(2).goal());
        }

        @Test
        @DisplayName("考点不丢：所有输入都出现在结果里")
        void nothingLost() {
            List<Point> points = new ArrayList<>();
            for (int i = 0; i < 25; i++) {
                points.add(p("P" + i, i + 1, 8));
            }
            List<ScheduledDay> days = ReviewScheduler.schedule(points, List.of(), START, 4, 40);
            List<String> names = allNames(days);
            for (Point pt : points) {
                assertTrue(names.contains(pt.name()), "丢了考点：" + pt.name());
            }
        }

        @Test
        @DisplayName("非回顾日内同一天不出现重复考点")
        void noDuplicateWithinDay() {
            List<ScheduledDay> days = ReviewScheduler.schedule(
                    List.of(p("A", 100, 10), p("B", 90, 10), p("C", 80, 10)),
                    List.of(), START, 3, 60);
            for (ScheduledDay d : days) {
                if (d.reviewDay()) {
                    continue;
                }
                assertEquals(d.points().size(), new HashSet<>(d.points()).size(),
                        "第 " + d.dayIndex() + " 天有重复考点");
            }
        }
    }

    @Nested
    @DisplayName("回顾日")
    class ReviewDays {

        @Test
        @DisplayName("回顾日只放错题，不推新内容")
        void onlyMistakes() {
            List<ScheduledDay> days = ReviewScheduler.schedule(
                    List.of(p("新1", 100, 8), p("新2", 90, 8), p("错1", 10, 8)),
                    List.of("错1"), START, 6, 60);
            for (ScheduledDay d : days) {
                if (d.reviewDay() && !d.points().isEmpty()) {
                    assertEquals(List.of("错1"), d.points(),
                            "回顾日出现了非错题考点");
                }
            }
        }

        @Test
        @DisplayName("没有错题时回顾日为空，且不因此少排新内容")
        void emptyReviewDay() {
            List<ScheduledDay> days = ReviewScheduler.schedule(
                    List.of(p("A", 100, 8), p("B", 90, 8), p("C", 80, 8), p("D", 70, 8)),
                    List.of(), START, 6, 60);
            for (ScheduledDay d : days) {
                if (d.reviewDay()) {
                    assertTrue(d.points().isEmpty());
                }
            }
            assertEquals(4, allNames(days).stream().distinct().count());
        }

        @Test
        @DisplayName("错题清单里的考点会被自动打上错题标记参与加权")
        void mistakeListMarksPoints() {
            // 调用方只传 mistakes 名单而不改 Point.fromMistake 时，
            // 也必须能享受权重加成——否则"答错的排后面"就是明显的产品缺陷
            List<ScheduledDay> days = ReviewScheduler.schedule(
                    List.of(p("普通", 100, 10), p("曾被错答", 80, 10)),
                    List.of("曾被错答"), START, 2, 20);
            assertEquals("曾被错答", days.get(0).points().get(0),
                    "80×1.5=120 > 100，应排第一");
        }
    }

    @Nested
    @DisplayName("首尾重复（间隔重复）")
    class LastDayRepeat {

        @Test
        @DisplayName("最后一天重复权重最高的考点，并记在 repeatedPoints 里")
        void repeatsTopPoints() {
            List<Point> points = List.of(
                    p("重点A", 100, 8), p("重点B", 90, 8), p("重点C", 80, 8),
                    p("普通D", 10, 8), p("普通E", 9, 8), p("普通F", 8, 8));
            List<ScheduledDay> days = ReviewScheduler.schedule(points, List.of(), START, 5, 30);

            ScheduledDay last = days.get(days.size() - 1);
            assertFalse(last.repeatedPoints().isEmpty(), "最后一天应有重复项");
            assertTrue(last.repeatedPoints().contains("重点A"));
            assertTrue(last.repeatedPoints().size() <= ReviewScheduler.LAST_DAY_REPEAT_LIMIT);
            // 重复项必须真的出现在当天列表里，不能只是标了个名字
            assertTrue(last.points().containsAll(last.repeatedPoints()));
        }

        @Test
        @DisplayName("重复项不改变当天已有内容的去重性")
        void repeatNoDuplicate() {
            List<Point> points = List.of(p("A", 100, 8), p("B", 90, 8), p("C", 80, 8));
            List<ScheduledDay> days = ReviewScheduler.schedule(points, List.of(), START, 3, 60);
            ScheduledDay last = days.get(2);
            assertEquals(last.points().size(), new HashSet<>(last.points()).size());
        }

        @Test
        @DisplayName("只有一天时不做重复：同一条考点在同一天出现两次没有意义")
        void singleDayNoRepeat() {
            List<ScheduledDay> days = ReviewScheduler.schedule(
                    List.of(p("A", 100, 8)), List.of(), START, 1, 60);
            assertEquals(1, days.size());
            assertTrue(days.get(0).repeatedPoints().isEmpty());
            assertEquals(List.of("A"), days.get(0).points());
        }
    }

    @Nested
    @DisplayName("稳定性与目标文案")
    class Stability {

        @Test
        @DisplayName("同一输入两次调用结果完全一致")
        void deterministic() {
            List<Point> points = List.of(
                    p("甲", 10, 8), p("乙", 10, 8), p("丙", 10, 8), p("丁", 5, 8));
            List<ScheduledDay> a = ReviewScheduler.schedule(points, List.of("乙"), START, 4, 40);
            List<ScheduledDay> b = ReviewScheduler.schedule(points, List.of("乙"), START, 4, 40);
            assertEquals(allNames(a), allNames(b));
            for (int i = 0; i < a.size(); i++) {
                assertEquals(a.get(i).points(), b.get(i).points());
                assertEquals(a.get(i).goal(), b.get(i).goal());
            }
        }

        @Test
        @DisplayName("权重全相同时按名称排序，不依赖输入顺序")
        void tieBreaksByName() {
            List<ScheduledDay> ab = ReviewScheduler.schedule(
                    List.of(p("B", 10, 8), p("A", 10, 8)), List.of(), START, 1, 60);
            List<ScheduledDay> ba = ReviewScheduler.schedule(
                    List.of(p("A", 10, 8), p("B", 10, 8)), List.of(), START, 1, 60);
            assertEquals(ab.get(0).points(), ba.get(0).points(),
                    "输入顺序不同但权重相同时，结果必须一致");
        }

        @Test
        @DisplayName("每天都有目标文案，不返回 null")
        void goalsPresent() {
            List<ScheduledDay> days = ReviewScheduler.schedule(
                    List.of(p("A", 10, 8)), List.of("A"), START, 7, 60);
            for (ScheduledDay d : days) {
                assertTrue(d.goal() != null && !d.goal().isBlank(),
                        "第 " + d.dayIndex() + " 天没有目标文案");
            }
            assertTrue(days.get(0).goal().contains("第一天"));
            assertTrue(days.get(6).goal().contains("最后一天"));
        }
    }

    @Nested
    @DisplayName("权重与估时的辅助函数")
    class Helpers {

        @Test
        @DisplayName("重要度系数 core=3 / normal=2 / minor=1，未知按 1")
        void weightFactors() {
            assertEquals(3.0, ReviewScheduler.weight(1, "core"));
            assertEquals(2.0, ReviewScheduler.weight(1, "normal"));
            assertEquals(1.0, ReviewScheduler.weight(1, "minor"));
            assertEquals(1.0, ReviewScheduler.weight(1, "unknown"));
            assertEquals(1.0, ReviewScheduler.weight(1, null));
        }

        @Test
        @DisplayName("权重 = 批次数 × 系数，批次数至少按 1 算")
        void weightScalesWithBatches() {
            assertEquals(30.0, ReviewScheduler.weight(10, "core"));
            assertEquals(3.0, ReviewScheduler.weight(0, "core"), "0 批次按 1 处理，避免权重为 0");
        }

        @Test
        @DisplayName("估时限定在 5–15 分钟")
        void estimateClamped() {
            assertEquals(5, ReviewScheduler.estimateMinutes("短"));
            assertEquals(ReviewScheduler.DEFAULT_MINUTES_PER_POINT,
                    ReviewScheduler.estimateMinutes(null));
            int longOne = ReviewScheduler.estimateMinutes("字".repeat(2000));
            assertEquals(15, longOne, "再长也不超过 15 分钟，避免一条考点占掉一整天");
        }
    }
}
