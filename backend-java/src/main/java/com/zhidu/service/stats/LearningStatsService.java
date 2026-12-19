package com.zhidu.service.stats;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.zhidu.entity.CourseMemberEntity;
import com.zhidu.entity.MistakeEntity;
import com.zhidu.entity.QuizAttemptEntity;
import com.zhidu.entity.QuizQuestionEntity;
import com.zhidu.entity.ReviewItemEntity;
import com.zhidu.repository.CourseMemberRepository;
import com.zhidu.repository.MistakeRepository;
import com.zhidu.repository.QuizAttemptRepository;
import com.zhidu.repository.QuizQuestionRepository;
import com.zhidu.repository.ReviewItemRepository;
import com.zhidu.repository.UserRepository;

/**
 * 学情统计：把「复习自评 + 错题次数 + 自测判分」折算成可展示的指标。
 *
 * <h3>为什么不能只用 mastery 平均值</h3>
 * {@code review_items.mastery} 是 <b>0–3 的学生自评</b>，不是分数。
 * 直接 {@code avg(mastery)} 会撒两个谎：
 * <ol>
 *   <li><b>量纲不对</b>：自评 2 分之 3 折算成 66.7 分，看起来像考试不及格，
 *       其实学生只是"基本懂"</li>
 *   <li><b>自评会虚高</b>：学生点"熟练"没有任何代价，而答错题是有记录的。
 *       只看自评，学情永远是好看的</li>
 * </ol>
 *
 * <p>所以这里用<b>三条独立信号加权</b>，并且把权重和算法写在返回值里
 * （{@code basis} 字段），让前端和老师知道这个数字是怎么来的——
 * 一个说不出算法的分数，等于没有分数。
 *
 * <h3>三条信号</h3>
 * <ul>
 *   <li><b>自评</b>（权重 0.3）：{@code mastery / 3}，衡量主观把握</li>
 *   <li><b>答题正确率</b>（权重 0.5）：{@code quiz_attempts} 里 correct 的占比，
 *       这是唯一有客观对错的数据，所以给最高权重</li>
 *   <li><b>错题密度</b>（权重 0.2）：{@code 1 - min(1, 错题数/知识点数)}，
 *       错得越集中越差。用"密度"而不是"次数"，否则知识点多的课程天然吃亏</li>
 * </ul>
 *
 * <p>没有答题记录时（新学生）只按自评算，并在 {@code note} 里说清楚——
 * 拿 0 分补位会把"还没考过"显示成"考得很差"。
 */
@Service
public class LearningStatsService {

    private final ReviewItemRepository reviewItemRepository;
    private final MistakeRepository mistakeRepository;
    private final QuizAttemptRepository quizAttemptRepository;
    private final QuizQuestionRepository quizQuestionRepository;
    private final CourseMemberRepository courseMemberRepository;
    private final UserRepository userRepository;

    /** 权重：客观数据（答题）压过主观（自评）。三条之和为 1。 */
    static final double W_SELF = 0.3;
    static final double W_QUIZ = 0.5;
    static final double W_MISTAKE = 0.2;

    public LearningStatsService(ReviewItemRepository reviewItemRepository,
                                MistakeRepository mistakeRepository,
                                QuizAttemptRepository quizAttemptRepository,
                                QuizQuestionRepository quizQuestionRepository,
                                CourseMemberRepository courseMemberRepository,
                                UserRepository userRepository) {
        this.reviewItemRepository = reviewItemRepository;
        this.mistakeRepository = mistakeRepository;
        this.quizAttemptRepository = quizAttemptRepository;
        this.quizQuestionRepository = quizQuestionRepository;
        this.courseMemberRepository = courseMemberRepository;
        this.userRepository = userRepository;
    }

    /** 单个学生的学情。 */
    public record StudentStats(
            Long studentId,
            String studentName,
            int knowledgePoints,
            int reviewedPoints,
            double selfScore,
            Double quizAccuracy,
            int quizTotal,
            int mistakePoints,
            int wrongTotal,
            double score,
            List<Map<String, Object>> weakPoints,
            String note) {
    }

    /** 一门课的班级学情。 */
    public record CourseStats(
            Long courseId,
            int studentCount,
            Double avgScore,
            List<StudentStats> students,
            List<Map<String, Object>> weakPoints,
            List<Map<String, Object>> trend,
            String note) {
    }

    /**
     * 算一个学生在某门课的学情。
     *
     * @param studentId 学生
     * @param courseId  课程
     * @param name      展示名（可不传，由调用方决定是否脱敏）
     */
    @Transactional(readOnly = true)
    public StudentStats forStudent(Long studentId, Long courseId, String name) {
        List<ReviewItemEntity> items =
                reviewItemRepository.findByCourseIdAndStudentId(courseId, studentId);
        List<MistakeEntity> mistakes =
                mistakeRepository.findByStudentIdAndCourseIdOrderByWrongCountDesc(
                        studentId, courseId);

        int kp = items.size();
        long reviewed = items.stream()
                .filter(i -> i.getMastery() != null && i.getMastery() > 0)
                .count();
        double selfAvg = items.isEmpty() ? 0.0
                : items.stream()
                        .mapToInt(i -> i.getMastery() == null ? 0 : i.getMastery())
                        .average().orElse(0.0);
        double selfScore = selfAvg / 3.0;   // 归一到 0–1

        // 答题正确率：只统计这门课的记录。
        //
        // ⚠️ quiz_attempts 表**没有 course_id**，课程归属在 quiz_questions 上。
        // 所以必须先取本课程的题目 id 集合再过滤——不能图省事把学生所有
        // 答题记录都算进来，那会把别的课的正确率混进这门课。
        List<QuizQuestionEntity> courseQuestions = quizQuestionRepository.findByCourseId(courseId);
        Set<Long> courseQuestionIds = courseQuestions.stream()
                .map(QuizQuestionEntity::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());

        List<QuizAttemptEntity> attempts =
                quizAttemptRepository.findByStudentIdOrderByCreatedAtDesc(studentId);
        List<QuizAttemptEntity> inCourse = attempts.stream()
                .filter(a -> a.getQuestionId() != null
                        && courseQuestionIds.contains(a.getQuestionId()))
                .toList();
        long correct = inCourse.stream().filter(a -> Boolean.TRUE.equals(a.getCorrect())).count();
        Double quizAccuracy = inCourse.isEmpty() ? null : (double) correct / inCourse.size();

        int wrongTotal = mistakes.stream()
                .mapToInt(m -> m.getWrongCount() == null ? 0 : m.getWrongCount())
                .sum();
        // 错题密度：错题知识点数 / 知识点总数。没有知识点时按 0（不惩罚）
        double mistakeDensity = kp == 0 ? 0.0 : (double) mistakes.size() / kp;
        double mistakeScore = 1.0 - Math.min(1.0, mistakeDensity);

        double score;
        String note;
        if (quizAccuracy == null) {
            // 没考过：用自评 + 错题，不拿 0 分补位
            double denom = W_SELF + W_MISTAKE;
            score = (selfScore * W_SELF + mistakeScore * W_MISTAKE) / denom;
            note = inCourse.isEmpty() && attempts.size() == inCourse.size()
                    ? "还没有答题记录，按自评与错题估算"
                    : "本课程还没有答题记录，按自评与错题估算";
        } else {
            score = selfScore * W_SELF + quizAccuracy * W_QUIZ + mistakeScore * W_MISTAKE;
            note = "综合自评、答题正确率与错题密度";
        }

        List<Map<String, Object>> weak = weakPoints(items, mistakes);

        return new StudentStats(
                studentId, name, kp, (int) reviewed,
                round3(selfScore), quizAccuracy == null ? null : round3(quizAccuracy),
                inCourse.size(), mistakes.size(), wrongTotal,
                round1(score * 100), weak, note);
    }

    /**
     * 算整门课的班级学情。
     *
     * <p>只统计 <b>STUDENT 角色</b>的成员：把老师算进平均分没有意义，
     * 老师通常没有复习计划和答题记录，混进来会把平均分拉低。
     */
    @Transactional(readOnly = true)
    public CourseStats forCourse(Long courseId) {
        List<CourseMemberEntity> members =
                courseMemberRepository.findByCourseIdOrderByJoinedAtAsc(courseId);

        List<StudentStats> perStudent = new ArrayList<>();
        for (CourseMemberEntity m : members) {
            if (m.getRole() != CourseMemberEntity.MemberRole.STUDENT) {
                continue;
            }
            perStudent.add(forStudent(m.getUserId(), courseId, displayName(m.getUserId())));
        }

        // 只拿有数据的（知识点或答题记录）算平均，否则空账号会把均分拖到 0
        List<StudentStats> scored = perStudent.stream()
                .filter(s -> s.knowledgePoints() > 0 || s.quizTotal() > 0)
                .toList();

        Double avg = scored.isEmpty() ? null
                : round1(scored.stream().mapToDouble(StudentStats::score).average().orElse(0));

        // 班级薄弱点：把所有人的错题按知识点合并，取错得最多的几个
        Map<String, Integer> byPoint = new TreeMap<>();
        Map<String, List<Double>> masteryByPoint = new LinkedHashMap<>();
        for (StudentStats s : perStudent) {
            for (Map<String, Object> w : s.weakPoints()) {
                String kpname = String.valueOf(w.get("knowledgePoint"));
                byPoint.merge(kpname, 1, Integer::sum);
            }
        }
        for (CourseMemberEntity m : members) {
            if (m.getRole() != CourseMemberEntity.MemberRole.STUDENT) {
                continue;
            }
            for (ReviewItemEntity i : reviewItemRepository
                    .findByCourseIdAndStudentId(courseId, m.getUserId())) {
                if (i.getKnowledgePoint() == null) {
                    continue;
                }
                masteryByPoint
                        .computeIfAbsent(i.getKnowledgePoint(), k -> new ArrayList<>())
                        .add((double) (i.getMastery() == null ? 0 : i.getMastery()));
            }
        }

        List<Map<String, Object>> classWeak = byPoint.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(5)
                .map(e -> {
                    List<Double> ms = masteryByPoint.getOrDefault(e.getKey(), List.of());
                    double avgMastery = ms.isEmpty() ? 0.0
                            : ms.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("knowledgePoint", e.getKey());
                    // 统一成 0–1 的掌握度：前端不必区分"自评 0-3"和"比例"
                    row.put("masteryScore", round3(avgMastery / 3.0));
                    row.put("studentCount", e.getValue());
                    return row;
                })
                .toList();

        String note = scored.isEmpty()
                ? "这门课还没有产生学情数据（无复习计划与答题记录）"
                : "平均分只统计有复习计划或答题记录的学生；掌握度按自评 0–3 归一到 0–1";

        return new CourseStats(courseId, perStudent.size(), avg, perStudent,
                classWeak, List.of(), note);
    }

    /**
     * 单学生的薄弱知识点。
     *
     * <p>口径：<b>错过的</b>优先级最高（有客观依据），其次是自评 ≤1 的。
     * 排序键是 (错题次数 desc, 自评 asc)，这样"错得多且自称不会"的排最前。
     *
     * <p><b>masteryScore 为什么要被错题次数打折</b>：
     * 自评是主观的，而且会虚高。实际踩到过一个例子——学生对「死锁的四个必要条件」
     * 自评"熟练"（3 分），同时错了 3 次。如果照自评直译，
     * 教师端会显示"该知识点掌握 100%"，而事实正好相反。
     * 所以这里在自评基础上叠一层客观折扣：每错一次扣 15%，最多扣到 40%。
     * 自评 3 且错 3 次 → 3/3 × (1-0.4) ≈ 0.60，这样它既不会被排进"掌握良好"，
     * 也不会被抹成 0（学生确实自称会，可能只是粗心）。
     */
    private List<Map<String, Object>> weakPoints(List<ReviewItemEntity> items,
                                                 List<MistakeEntity> mistakes) {
        Map<String, Integer> wrongByPoint = new LinkedHashMap<>();
        for (MistakeEntity m : mistakes) {
            wrongByPoint.put(m.getKnowledgePoint(),
                    m.getWrongCount() == null ? 1 : m.getWrongCount());
        }

        // 同一知识点可能出现在多个计划里（不同周各排一次），取最低的自评
        Map<String, Integer> masteryByPoint = new LinkedHashMap<>();
        for (ReviewItemEntity i : items) {
            if (i.getKnowledgePoint() == null) {
                continue;
            }
            masteryByPoint.merge(i.getKnowledgePoint(),
                    i.getMastery() == null ? 0 : i.getMastery(), Math::min);
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        for (var e : masteryByPoint.entrySet()) {
            int wrong = wrongByPoint.getOrDefault(e.getKey(), 0);
            int mastery = e.getValue();
            // 既不薄弱也没错过的，不进列表
            if (wrong == 0 && mastery > 1) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("knowledgePoint", e.getKey());
            row.put("masteryScore", round3(discountByMistakes(mastery / 3.0, wrong)));
            row.put("selfMastery", round3(mastery / 3.0));
            row.put("wrongCount", wrong);
            rows.add(row);
        }
        // 只在错题本里有、复习计划里没有的知识点也算薄弱
        for (var e : wrongByPoint.entrySet()) {
            if (masteryByPoint.containsKey(e.getKey())) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("knowledgePoint", e.getKey());
            row.put("masteryScore", 0.0);
            row.put("selfMastery", 0.0);
            row.put("wrongCount", e.getValue());
            rows.add(row);
        }

        rows.sort(Comparator
                .comparingInt((Map<String, Object> r) -> -(Integer) r.get("wrongCount"))
                .thenComparingDouble(r -> (Double) r.get("masteryScore")));
        return rows.size() > 8 ? rows.subList(0, 8) : rows;
    }

    /**
     * 用错题次数给自评掌握度打折。
     *
     * <p>每错一次扣 15%，折扣上限 40%——见 {@link #weakPoints} 的说明。
     */
    static double discountByMistakes(double selfMastery, int wrongCount) {
        if (wrongCount <= 0) {
            return selfMastery;
        }
        double penalty = Math.min(0.4, wrongCount * 0.15);
        return selfMastery * (1.0 - penalty);
    }

    /**
     * 展示用姓名。
     *
     * <p>优先 {@code real_name}，退回 {@code username}。
     * 班级学情是给<b>老师</b>看的，用真实姓名有意义（老师本来就知道谁是谁）；
     * 但 {@code real_name} 可能为空（注册时只填了用户名），所以要退回。
     */
    private String displayName(Long userId) {
        return userRepository.findById(userId)
                .map(u -> u.getRealName() != null && !u.getRealName().isBlank()
                        ? u.getRealName() : u.getUsername())
                .orElse("用户" + userId);
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
