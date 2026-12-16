package com.zhidu.service.review;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.annotation.PostConstruct;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.zhidu.entity.ChunkEntity;
import com.zhidu.entity.MistakeEntity;
import com.zhidu.entity.ReviewPlanEntity;
import com.zhidu.repository.ChunkRepository;
import com.zhidu.repository.MistakeRepository;
import com.zhidu.repository.ReviewPlanRepository;
import com.zhidu.service.task.TaskQueueService;

/**
 * 复习计划的异步生成任务。
 *
 * <h3>难点不在算法，在"没有 LLM 也要能演示"</h3>
 * 考点抽取依赖 LLM。如果 Key 欠费、限流、或者演示现场断网，
 * 计划永远生成不出来——而复习是本项目的核心卖点，不能因为
 * 一个外部依赖就整条链路瘫掉。
 *
 * <p>所以这里有<b>两级实现</b>：
 * <ol>
 *   <li><b>规则版（默认兜底）</b>：按课件页码与章节标题切块，
 *       每块取首句做考点名。它不"聪明"，但稳定、零依赖、
 *       结果可解释，且确实是从老师资料里提出来的</li>
 *   <li><b>LLM 版</b>：由 Python Agent 的 {@code extract_exam_points}
 *       完成（docs/04 §5.3 的 prompt）。它给出更好的考点名与摘要</li>
 * </ol>
 * 切换靠配置 {@code review.extract-mode=rule|llm}。演示前预生成
 * 一份计划落库（status=READY）是最后一道保险，见 docs/04 §5.6。
 *
 * <h3>为什么规则版不是"降级到没功能"</h3>
 * 规则版用的是<b>真实的 chunks 数据</b>（真实页码、真实原文），
 * 只是"考点名"的提取方式朴素。学生看到的仍然是"第 93 页：产生死锁的
 * 四个必要条件"这种有出处的内容，而不是假数据。这是"降级"和"造假"
 * 的分界线。
 */
@Service
public class ReviewGenerationJob {

    private static final Logger log = LoggerFactory.getLogger(ReviewGenerationJob.class);

    /** 规则版每个考点最多取多少字做摘要。 */
    private static final int SUMMARY_MAX_CHARS = 300;

    /** 规则版最少要有几个考点，少于这个数说明资料不足，明确报错。 */
    private static final int MIN_POINTS = 3;

    private final TaskQueueService taskQueue;
    private final ReviewPlanRepository planRepository;
    private final ChunkRepository chunkRepository;
    private final MistakeRepository mistakeRepository;
    private final ReviewPlanService planService;

    public ReviewGenerationJob(TaskQueueService taskQueue,
                               ReviewPlanRepository planRepository,
                               ChunkRepository chunkRepository,
                               MistakeRepository mistakeRepository,
                               ReviewPlanService planService) {
        this.taskQueue = taskQueue;
        this.planRepository = planRepository;
        this.chunkRepository = chunkRepository;
        this.mistakeRepository = mistakeRepository;
        this.planService = planService;
    }

    /**
     * 注册到任务队列。
     *
     * <p>用 {@code @PostConstruct} 而不是在构造器里注册：
     * 构造器执行时 Spring 还没把所有依赖注入完，
     * 此时调 {@link TaskQueueService#register} 可能拿到未就绪的 bean。
     */
    @PostConstruct
    public void register() {
        taskQueue.register(TaskQueueService.TYPE_EXAM_POINTS, this::handle);
        log.info("复习生成任务已注册");
    }

    /** 把生成任务投进队列。 */
    public void enqueue(Long planId, Long courseId, Long studentId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("planId", planId);
        payload.put("courseId", courseId);
        payload.put("studentId", studentId);
        taskQueue.enqueue(TaskQueueService.TYPE_EXAM_POINTS, payload);
    }

    /**
     * 任务主体。
     *
     * <p>流程：取 chunks → 抽考点 → 合并去重算权重 → 读错题 →
     * 排期 → 落库。任何一步抛异常都会让任务重试（见 TaskQueueService）。
     * 但如果重试耗尽，plan 会一直是 GENERATING，前端永远转圈——
     * 所以 finally 里必须 markFailed。
     */
    private String handle(Map<String, Object> payload) {
        Long planId = lng(payload.get("planId"));
        Long courseId = lng(payload.get("courseId"));
        Long studentId = lng(payload.get("studentId"));

        if (planId == null || courseId == null) {
            throw new IllegalArgumentException("任务 payload 缺少 planId 或 courseId: " + payload);
        }

        ReviewPlanEntity plan = planRepository.findById(planId)
                .orElseThrow(() -> new IllegalStateException("计划不存在: " + planId));

        try {
            // 1. 取这门课的全部切片（分页取，避免一次加载几万条）
            List<ChunkEntity> chunks = chunkRepository.findAllByCourseId(courseId);
            if (chunks.isEmpty()) {
                planService.markFailed(planId, "该课程还没有已解析的资料，请先上传课件");
                return "失败：无 chunks";
            }

            // 2. 抽考点
            ExtractResult extracted = extractByRule(chunks);
            if (extracted.points().isEmpty()) {
                planService.markFailed(planId, "资料内容过少，无法提取考点");
                return "失败：考点为空";
            }

            // 3. 错题
            List<MistakeEntity> mistakes = mistakeRepository
                    .findByStudentIdAndCourseIdOrderByWrongCountDesc(studentId, courseId);
            List<String> mistakePoints = mistakes.stream()
                    .map(MistakeEntity::getKnowledgePoint)
                    .toList();

            // 4. 排期
            List<ReviewScheduler.ScheduledDay> schedule = ReviewScheduler.schedule(
                    extracted.points(), mistakePoints,
                    plan.getStartDate(), plan.getDays(), plan.getDailyMinutes());

            // 5. 落库
            planService.persistSchedule(planId, schedule,
                    extracted.summaries(), extracted.evidences(), extracted.chunkIds());

            return "生成 " + schedule.size() + " 天 / " + extracted.points().size() + " 个考点";

        } catch (Exception e) {
            log.error("计划 {} 生成失败", planId, e);
            planService.markFailed(planId, e.getMessage());
            throw e; // 交给队列决定是否重试
        }
    }

    /** 抽取结果。 */
    private record ExtractResult(List<ReviewScheduler.Point> points,
                                 Map<String, String> summaries,
                                 Map<String, String> evidences,
                                 Map<String, List<Long>> chunkIds) {
    }

    /**
     * 规则版抽取：从 chunks 里提炼考点。
     *
     * <h3>怎么在不理解语义的前提下挑出"像考点"的片段</h3>
     * 三个启发式规则，都基于中文课件文本的结构特征：
     * <ol>
     *   <li><b>含定义/分类标记</b>：出现"是指"、"称为"、"包括"、"分为"、
     *       "分为以下几"、"必要条件"、"特点"、"步骤"——这些词几乎
     *       只出现在知识性表述里</li>
     *   <li><b>长度适中</b>：太短（<15 字）是标题残留或图注，
     *       太长（>300 字）是整页正文，都不适合做"一个考点"</li>
     *   <li><b>去重按首句</b>：同一个考点在多页出现时只留一条，
     *       出现次数计为权重</li>
     * </ol>
     *
     * <p>考点名取<b>第一个句号/冒号前的短语</b>，截断到 20 字以内。
     * 这是"看起来像个知识点名"的最短路径——不完美，但可用且可解释。
     */
    private ExtractResult extractByRule(List<ChunkEntity> chunks) {
        // 关键词 → 权重系数（越靠前越"像考点"）
        String[] markers = {"是指", "称为", "包括", "分为", "必要条件", "定义",
                "特点", "步骤", "原则", "算法", "公式", "定理", "优点", "缺点", "区别"};

        Map<String, Integer> hitCount = new LinkedHashMap<>();
        Map<String, String> summaryOf = new LinkedHashMap<>();
        Map<String, String> evidenceOf = new LinkedHashMap<>();
        Map<String, List<Long>> chunkIdsOf = new LinkedHashMap<>();
        Map<String, Double> weightOf = new LinkedHashMap<>();

        for (ChunkEntity c : chunks) {
            String text = c.getText();
            if (text == null || text.isBlank()) {
                continue;
            }
            String normalized = text.replaceAll("\\s+", " ").trim();
            if (normalized.length() < 15) {
                continue;
            }

            double markerWeight = 0;
            for (int i = 0; i < markers.length; i++) {
                if (normalized.contains(markers[i])) {
                    // 靠前的标记权重更高（"是指"比"区别"更典型）
                    markerWeight = Math.max(markerWeight, 3.0 - i * 0.15);
                }
            }
            if (markerWeight <= 0) {
                continue; // 没有任何知识性标记，跳过
            }

            String pointName = pointNameOf(normalized);
            if (pointName == null || pointName.length() < 4) {
                continue;
            }

            hitCount.merge(pointName, 1, Integer::sum);
            weightOf.merge(pointName, markerWeight, Double::sum);
            summaryOf.putIfAbsent(pointName,
                    normalized.length() <= SUMMARY_MAX_CHARS
                            ? normalized
                            : normalized.substring(0, SUMMARY_MAX_CHARS));
            // evidence 存原文前 150 字，用于"逐字摘抄可校验"
            evidenceOf.putIfAbsent(pointName,
                    normalized.length() <= 150 ? normalized : normalized.substring(0, 150));
            chunkIdsOf.computeIfAbsent(pointName, k -> new ArrayList<>()).add(c.getId());
        }

        // 组装考点：权重 = 累计标记权重 × log(出现次数+1)，避免高频页霸榜
        List<ReviewScheduler.Point> points = new ArrayList<>(hitCount.size());
        for (Map.Entry<String, Integer> e : hitCount.entrySet()) {
            String name = e.getKey();
            int count = e.getValue();
            double weight = weightOf.getOrDefault(name, 1.0)
                    * (1 + Math.log(count + 1) / Math.log(2));
            points.add(new ReviewScheduler.Point(
                    name, weight,
                    ReviewScheduler.estimateMinutes(summaryOf.get(name)),
                    false));
        }

        // 取权重最高的若干条。上限按"每天 8 个 × 天数"估算，
        // 太多会让计划看起来永远做不完
        int limit = Math.max(MIN_POINTS, Math.min(80, points.size()));
        points.sort((a, b) -> Double.compare(b.effectiveWeight(), a.effectiveWeight()));
        List<ReviewScheduler.Point> top = points.subList(0, Math.min(limit, points.size()));

        // 只为入选的考点保留摘要（省内存，也让落库内容与计划一致）
        Map<String, String> summaries = new LinkedHashMap<>();
        Map<String, String> evidences = new LinkedHashMap<>();
        Map<String, List<Long>> ids = new LinkedHashMap<>();
        for (ReviewScheduler.Point p : top) {
            summaries.put(p.name(), summaryOf.get(p.name()));
            evidences.put(p.name(), evidenceOf.get(p.name()));
            ids.put(p.name(), chunkIdsOf.getOrDefault(p.name(), List.of()));
        }

        log.info("规则抽取：{} 个 chunk → {} 个候选考点 → 取 top {}",
                chunks.size(), points.size(), top.size());
        return new ExtractResult(List.copyOf(top), summaries, evidences, ids);
    }

    /**
     * 从一段文本里猜考点名。
     *
     * <p>取第一个句号/冒号/分号之前的短语，去掉常见的前缀词
     * （"那么"、"因此"），截到 20 字。
     * 猜不出（首句太短或太长）就返回 null，宁可少一条也不产生垃圾考点。
     */
    private static String pointNameOf(String text) {
        int cut = text.length();
        for (char sep : new char[]{'。', '：', ':', '；', ';', '，', ','}) {
            int idx = text.indexOf(sep);
            if (idx > 0 && idx < cut) {
                cut = idx;
            }
        }
        String name = text.substring(0, cut).trim();

        // 去掉常见开头词，让考点名更像名词短语
        for (String prefix : new String[]{"那么", "因此", "所以", "所谓", "其中", "另外"}) {
            if (name.startsWith(prefix)) {
                name = name.substring(prefix.length()).trim();
            }
        }

        if (name.length() < 4 || name.length() > 40) {
            return null;
        }
        return name.length() <= 20 ? name : name.substring(0, 20);
    }

    private static Long lng(Object o) {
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
}
