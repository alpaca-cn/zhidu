package com.zhidu.service.review;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 复习排期算法：贪心装箱 + 回顾日 + 首尾重复。
 *
 * <p>做成纯函数（不查库、不读系统时间）是刻意的：排期是最容易出争议的地方
 * （"为什么我这个考点排在最后一天"），只有能稳定复现才能解释、才能改、
 * 才能测试。所有输入显式传入，同一输入永远得到同一输出。
 *
 * <h3>规则（按优先级）</h3>
 * <ol>
 *   <li><b>按权重降序装箱</b>：核心考点先排，每天不超 {@code dailyMinutes}</li>
 *   <li><b>错题加权</b>：错过的考点权重 ×1.5，自然排到更前面</li>
 *   <li><b>每 3 天一个回顾日</b>：只放错题，不推新知识点。
 *       这是"答错 → 明天再来"在计划表上可见的地方</li>
 *   <li><b>最高权重的考点首尾各接触一次</b>：第 1 天学、最后一天再过一遍，
 *       间隔重复的基本原则</li>
 *   <li><b>装不下不强塞</b>：某天剩余时间不够放一个考点就换下一天。
 *       超时的计划学生做不完，等于没有计划</li>
 * </ol>
 *
 * <h3>为什么是贪心而不是最优分配</h3>
 * 这是装箱问题（NP-hard）。最优解的价值在数学上的完美，而学生需要的是
 * "今天这几条、明天那几条"这种可解释的稳定结果。贪心按权重降序一次遍历，
 * 结果可预测，出异议能一句话解释清楚；用求解器得到的最优解可能每天都不一样，
 * 反而不可信。
 */
public final class ReviewScheduler {

    /** 单个考点默认估时（分钟）。抽取阶段没给估时时用它。 */
    public static final int DEFAULT_MINUTES_PER_POINT = 8;

    /** 每隔几天插一个回顾日。 */
    public static final int REVIEW_DAY_INTERVAL = 3;

    /** 错题的权重放大系数。 */
    public static final double MISTAKE_WEIGHT_FACTOR = 1.5;

    /** 最后一天重复接触的考点条数上限。 */
    public static final int LAST_DAY_REPEAT_LIMIT = 3;

    private ReviewScheduler() {
    }

    /**
     * 考点输入。
     *
     * @param name        考点名称
     * @param weight      权重（越大越重要），来自抽取阶段：出现批次数 × 重要度系数
     * @param minutes     预计学习分钟数
     * @param fromMistake 是否来自错题本
     */
    public record Point(String name, double weight, int minutes, boolean fromMistake) {

        /** 实际参与排序的权重：错题加权。 */
        public double effectiveWeight() {
            return fromMistake ? weight * MISTAKE_WEIGHT_FACTOR : weight;
        }
    }

    /** 排期结果里的一天。 */
    public record ScheduledDay(int dayIndex, LocalDate date, boolean reviewDay,
                               List<String> points, int totalMinutes, String goal,
                               List<String> repeatedPoints) {
    }

    /**
     * 排期。
     *
     * @param points       考点列表（可乱序，内部会排序）
     * @param mistakes     错题本里的考点名（用于加权与回顾日内容）
     * @param startDate    第一天日期
     * @param days         总天数（含回顾日）
     * @param dailyMinutes 每天可学习的分钟数
     */
    public static List<ScheduledDay> schedule(List<Point> points,
                                              List<String> mistakes,
                                              LocalDate startDate,
                                              int days,
                                              int dailyMinutes) {

        if (days <= 0) {
            throw new IllegalArgumentException("天数必须大于 0");
        }
        if (dailyMinutes <= 0) {
            throw new IllegalArgumentException("每日时长必须大于 0 分钟");
        }
        if (startDate == null) {
            throw new IllegalArgumentException("开始日期不能为空");
        }

        Set<String> mistakeSet = mistakes == null
                ? Set.of()
                : new LinkedHashSet<>(mistakes);

        // ---------------------------------------------------------------
        // 1. 归一化输入：把错题标记补上，按有效权重降序排
        // ---------------------------------------------------------------
        List<Point> ordered = new ArrayList<>(points == null ? List.of() : points);
        for (int i = 0; i < ordered.size(); i++) {
            Point p = ordered.get(i);
            if (mistakeSet.contains(p.name()) && !p.fromMistake()) {
                ordered.set(i, new Point(p.name(), p.weight(), p.minutes(), true));
            }
        }
        // 权重相同时按名称排，保证同一输入永远同一输出（否则测试会偶发失败）
        ordered.sort(Comparator
                .comparingDouble(Point::effectiveWeight).reversed()
                .thenComparing(Point::name));

        // ---------------------------------------------------------------
        // 2. 标记回顾日
        // ---------------------------------------------------------------
        boolean[] isReviewDay = new boolean[days + 1]; // 1-based
        for (int d = REVIEW_DAY_INTERVAL; d <= days; d += REVIEW_DAY_INTERVAL) {
            // 最后一天不能是回顾日：否则"考前最后一遍"无处安放
            if (d < days) {
                isReviewDay[d] = true;
            }
        }

        // ---------------------------------------------------------------
        // 3. 逐天贪心装箱
        // ---------------------------------------------------------------
        List<List<String>> dayPoints = new ArrayList<>(days + 1);
        List<Integer> dayMinutes = new ArrayList<>(days + 1);
        for (int d = 0; d <= days; d++) {
            dayPoints.add(new ArrayList<>());
            dayMinutes.add(0);
        }

        // 3a. 先挑出"单条就超过每日上限"的考点。
        //
        // 这类考点如果留在正常队列里，冒泡到队首时会卡住游标：游标不前进，
        // 后面的每一天都取到同一条、都装不下、都跳过——整张计划表只剩它一条。
        // 把它们先摘出来单独安排，正常考点才排得下去。
        List<Point> oversized = new ArrayList<>();
        List<Point> normal = new ArrayList<>();
        for (Point p : ordered) {
            if (p.minutes() > dailyMinutes) {
                oversized.add(p);
            } else {
                normal.add(p);
            }
        }

        int cursor = 0;
        for (int d = 1; d <= days; d++) {
            if (isReviewDay[d]) {
                // 回顾日只放错题，且独立于新内容的游标
                int used = 0;
                for (Point p : normal) {
                    if (mistakeSet.contains(p.name()) && used + p.minutes() <= dailyMinutes) {
                        dayPoints.get(d).add(p.name());
                        used += p.minutes();
                    }
                }
                dayMinutes.set(d, used);
                continue;
            }

            int used = 0;
            while (cursor < normal.size()) {
                Point p = normal.get(cursor);
                if (used + p.minutes() > dailyMinutes) {
                    break; // 装不下就换下一天，不强塞
                }
                dayPoints.get(d).add(p.name());
                used += p.minutes();
                cursor++;
            }
            dayMinutes.set(d, used);
        }

        // 3b. 正常考点排不完（总时长超过总容量）：摊到各学习日，而不是全压最后一天。
        //
        // 曾经写成"全压最后一天"，结果 40 个考点 / 6 天 / 每天 60 分钟时，
        // 最后一天变成 276 分钟——是上限的 4.6 倍。这种计划表学生看一眼就放弃了，
        // "有计划"变成"有个看不懂的计划"，比没有更糟。
        // 摊开之后每天略超一点，至少还有完成的可能性。
        int overflow = normal.size() - cursor;
        if (overflow > 0) {
            List<Integer> loadDays = new ArrayList<>();
            for (int d = 1; d <= days; d++) {
                if (!isReviewDay[d]) {
                    loadDays.add(d);
                }
            }
            if (loadDays.isEmpty()) {
                loadDays.add(days);
            }
            int slot = 0;
            for (int i = cursor; i < normal.size(); i++) {
                Point p = normal.get(i);
                int d = loadDays.get(slot % loadDays.size());
                slot++;
                dayPoints.get(d).add(p.name());
                dayMinutes.set(d, dayMinutes.get(d) + p.minutes());
            }
        }

        // 3c. 超时考点单独安排：优先塞进最开始的学习日。
        //
        // 放第一天是有意的——"今天先把这条最大的啃下来"，比"留到考前最后一天"
        // 更符合实际复习行为。总量超限仍然如实计入该天分钟数，让前端能显示超时。
        if (!oversized.isEmpty()) {
            int slot = 0;
            for (Point p : oversized) {
                int target;
                if (slot < days) {
                    target = slot + 1;
                    // 跳过回顾日：回顾日只放错题，塞新内容会破坏它的语义
                    while (target <= days && isReviewDay[target]) {
                        target++;
                    }
                    if (target > days) {
                        target = days;
                    }
                } else {
                    target = days;
                }
                dayPoints.get(target).add(p.name());
                dayMinutes.set(target, dayMinutes.get(target) + p.minutes());
                slot++;
            }
            overflow += oversized.size();
        }

        // ---------------------------------------------------------------
        // 4. 首尾重复：把权重最高的几个考点在最后一天再过一遍
        //
        // 重复项同样要占时间，所以它也受当日上限约束。
        // 这一条是被测试逼出来的：内容本身已经超量时，溢出摊开 + 重复项
        // 会把最后一天堆到 132 分钟（上限 60 的 2.2 倍）。
        // 间隔重复是"锦上添花"，不能把已经吃紧的计划再压垮——
        // 装不下就不加，前端看到 repeatedPoints 为空即可，不必造假。
        // ---------------------------------------------------------------
        List<String> lastDayRepeats = new ArrayList<>();
        if (days > 1 && !ordered.isEmpty() && !isReviewDay[days]) {
            List<String> lastDay = dayPoints.get(days);
            for (int i = 0; i < Math.min(LAST_DAY_REPEAT_LIMIT, ordered.size()); i++) {
                Point candidate = ordered.get(i);
                String name = candidate.name();
                // 已经排在最后一天的不重复加（避免同一天出现两次同名）
                if (lastDay.contains(name)) {
                    continue;
                }
                if (dayMinutes.get(days) + candidate.minutes() > dailyMinutes) {
                    continue; // 当天没余量了，跳过这条重复
                }
                lastDay.add(name);
                lastDayRepeats.add(name);
                dayMinutes.set(days, dayMinutes.get(days) + candidate.minutes());
            }
        }

        // ---------------------------------------------------------------
        // 5. 生成结果
        // ---------------------------------------------------------------
        List<ScheduledDay> out = new ArrayList<>(days);
        LocalDate date = startDate;
        for (int d = 1; d <= days; d++) {
            List<String> pts = List.copyOf(dayPoints.get(d));
            List<String> repeats = (d == days && !lastDayRepeats.isEmpty())
                    ? List.copyOf(lastDayRepeats)
                    : List.<String>of();

            out.add(new ScheduledDay(
                    d, date, isReviewDay[d], pts, dayMinutes.get(d),
                    goalOf(d, days, isReviewDay[d], pts, repeats, overflow),
                    repeats));
            date = date.plusDays(1);
        }
        return out;
    }

    private static String goalOf(int d, int days, boolean reviewDay,
                                 List<String> pts, List<String> repeats, int overflow) {
        String goal;
        if (reviewDay) {
            goal = pts.isEmpty()
                    ? "回顾日：暂无错题，可自由巩固"
                    : "回顾日：重做 " + pts.size() + " 个错题考点";
        } else if (d == 1) {
            goal = "开学第一天：先攻克权重最高的 " + pts.size() + " 个考点";
        } else if (d == days) {
            goal = "考前最后一天：过一遍 " + pts.size() + " 个考点";
            if (!repeats.isEmpty()) {
                goal += "（其中 " + repeats.size() + " 个是第一天学过的重点，再确认一次）";
            }
        } else {
            goal = "第 " + d + " 天：" + pts.size() + " 个考点";
        }
        if (d == days && overflow > 0) {
            goal += "（含 " + overflow + " 个超出容量的考点，建议优先完成前面的）";
        }
        return goal;
    }

    /**
     * 计算权重，供抽取阶段用。
     *
     * <p>{@code importance} 的系数：core=3、normal=2、minor=1。
     * 乘以"出现在几批资料里"，得到"这个考点在整门课里的分量"。
     * 只出现在 1 批里的 minor 权重 1，出现在 10 批里的 core 权重 30，
     * 差距足够大，排序结果符合直觉。
     */
    public static double weight(int batchCount, String importance) {
        int factor = switch (importance == null ? "" : importance.trim().toLowerCase()) {
            case "core" -> 3;
            case "normal" -> 2;
            case "minor" -> 1;
            default -> 1;
        };
        return Math.max(1, batchCount) * (double) factor;
    }

    /**
     * 估时：按摘要长度粗算。
     *
     * <p>基准 5 分钟（"打开材料、看一遍、确认记住"的最短时间），
     * 每多 100 字加 3 分钟，封顶 15 分钟。
     *
     * <p>封顶是硬约束：一条考点占掉小半天，计划就没人会照着做。
     * 而基准用 5 而不是 {@link #DEFAULT_MINUTES_PER_POINT}（8），
     * 是因为"有摘要且很短"和"根本没有摘要"是两种情况——
     * 后者信息不足，只能按平均值估；前者确实简单，就该给 5 分钟。
     */
    public static int estimateMinutes(String summary) {
        if (summary == null || summary.isBlank()) {
            return DEFAULT_MINUTES_PER_POINT;
        }
        int chars = summary.length();
        int minutes = 5 + Math.max(0, (chars - 100) / 100) * 3;
        return Math.min(15, Math.max(5, minutes));
    }
}
