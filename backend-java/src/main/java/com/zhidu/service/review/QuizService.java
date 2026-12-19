package com.zhidu.service.review;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhidu.common.GlobalExceptionHandler.NotFoundException;
import com.zhidu.entity.ChunkEntity;
import com.zhidu.entity.QuizQuestionEntity;
import com.zhidu.entity.ReviewDayEntity;
import com.zhidu.entity.ReviewItemEntity;
import com.zhidu.entity.ReviewPlanEntity;
import com.zhidu.repository.ChunkRepository;
import com.zhidu.repository.QuizQuestionRepository;
import com.zhidu.repository.ReviewDayRepository;
import com.zhidu.repository.ReviewItemRepository;
import com.zhidu.repository.ReviewPlanRepository;
import com.zhidu.service.auth.CurrentUser;

/**
 * 自测题：取题与按需出题。
 *
 * <h3>这个类解决的是"空题面"</h3>
 * 题目原本只有一条来源：学生在对话里让 Agent 出题（{@code generate_quiz} 工具，
 * 写操作 + 人工确认）。这条路本身没问题，但它意味着：
 * <ul>
 *   <li><b>没跟 Agent 聊过，复习页就一道题都没有</b>——错题本的空态写着
 *       「去今日复习做几道题」，点进去却没题可做，闭环是断的；</li>
 *   <li>LLM 欠费 / 断网 / 限流时，整条自测链路不可用。</li>
 * </ul>
 *
 * <p>所以这里补一个<b>零依赖的规则出题器</b>：只用已经落库的
 * {@code review_items.summary} 与 {@code evidence}，配上同课程其它考点
 * 做干扰项，生成"以下哪项描述了「XX」"这种匹配题。
 *
 * <h3>为什么规则题是可用的，而不是"假题"</h3>
 * <ul>
 *   <li><b>正确答案来自原文</b>：summary/evidence 是抽取阶段从 chunks 里
 *       逐字摘出来的，不是这里编的；</li>
 *   <li><b>干扰项来自同一门课的其它考点</b>：学生要区分"死锁的必要条件"和
 *       "进程调度的目标"，这确实在考理解，不是随机四选一；</li>
 *   <li><b>判分是确定的</b>：答案下标固定，不依赖模型再判一次。</li>
 * </ul>
 * 它考不出"计算死锁是否发生"这种深题，这点必须写进作品说明的局限里；
 * 但它能让复习闭环在没有任何外部服务时也转起来。
 *
 * <h3>为什么取题接口不下发 answer</h3>
 * 浏览器能看响应，下发了等于把答案印在卷子上。
 * {@code GET .../quiz} 只给题干与选项，{@code POST /quiz-attempts}
 * 才返回对错与解析。
 */
@Service
public class QuizService {

    private static final Logger log = LoggerFactory.getLogger(QuizService.class);

    /** 一次最多返回几道题。列表太长前端也做不完，取 10 封顶。 */
    private static final int MAX_QUESTIONS = 10;

    /** 每题的选项数。四选一是学生最习惯的形态，也够区分度。 */
    private static final int OPTION_COUNT = 4;

    /** 干扰项文本至少要有多少字才算"像一个选项"，太短的碎片没有干扰价值。 */
    private static final int MIN_OPTION_CHARS = 6;

    /** 选项文本上限：太长的段落放进按钮会撑爆界面。 */
    private static final int MAX_OPTION_CHARS = 60;

    private final ReviewPlanRepository planRepository;
    private final ReviewDayRepository dayRepository;
    private final ReviewItemRepository itemRepository;
    private final QuizQuestionRepository questionRepository;
    private final ChunkRepository chunkRepository;
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * 随机源。
     *
     * <p><b>不用固定种子</b>：每次刷新都打乱选项顺序，学生不能靠"答案总在
     * B"蒙对。反过来说测试里需要确定性，所以测试直接传种子构造——
     * 见 {@link #QuizService} 的重载构造器。
     */
    private final Random random;

    /**
     * 生产用构造器。
     *
     * <p>两个构造器时 Spring 无法自己挑，必须显式标 {@code @Autowired}。
     * 标在"给容器用"的那个上，另一个（带 Random 的）留给测试注入固定种子。
     */
    @org.springframework.beans.factory.annotation.Autowired
    public QuizService(ReviewPlanRepository planRepository,
                       ReviewDayRepository dayRepository,
                       ReviewItemRepository itemRepository,
                       QuizQuestionRepository questionRepository,
                       ChunkRepository chunkRepository) {
        this(planRepository, dayRepository, itemRepository, questionRepository,
                chunkRepository, new Random());
    }

    /** 供测试注入固定种子的构造器。 */
    QuizService(ReviewPlanRepository planRepository,
                ReviewDayRepository dayRepository,
                ReviewItemRepository itemRepository,
                QuizQuestionRepository questionRepository,
                ChunkRepository chunkRepository,
                Random random) {
        this.planRepository = planRepository;
        this.dayRepository = dayRepository;
        this.itemRepository = itemRepository;
        this.questionRepository = questionRepository;
        this.chunkRepository = chunkRepository;
        this.random = random;
    }

    /**
     * 给学生看的题目（<b>不含答案</b>）。
     */
    public record QuestionView(Long id, Long reviewItemId, String knowledgePoint,
                               String stem, List<String> options, String difficulty) {
    }

    /** 一套题 + 生成情况的说明。 */
    public record QuizSet(Long planId, Long dayId, String title,
                          List<QuestionView> questions, int generated, String note) {
    }

    // ================================================================
    // 取题
    // ================================================================

    /**
     * 取某个计划（可选某一天）的自测题。
     *
     * <p><b>缺题就现生成</b>：调用方不需要先调"生成"接口再调"取题"。
     * 已存在的题目不会重复生成（幂等），所以前置的 {@code POST} 只是
     * 让"我要出题"这个意图显式化，取题接口自己也能兜底。
     *
     * @param dayId 只看某一天；null 表示整个计划
     */
    @Transactional
    public QuizSet quizOfPlan(Long planId, Long dayId, Integer limit,
                              CurrentUser.Principal me) {
        ReviewPlanEntity plan = planRepository.findByIdAndStudentId(planId, me.userId())
                .orElseThrow(() -> new NotFoundException("复习计划不存在: " + planId));

        if (plan.getStatus() != ReviewPlanEntity.PlanStatus.READY) {
            // GENERATING 时没有复习项，硬生成只会得到空题；FAILED 时同理
            return new QuizSet(planId, dayId, plan.getTitle(), List.of(), 0,
                    "计划还在生成中，稍后再来取题");
        }

        List<ReviewItemEntity> items = collectItems(plan, dayId);
        if (items.isEmpty()) {
            return new QuizSet(planId, dayId, plan.getTitle(), List.of(), 0,
                    "这一天还没有安排考点");
        }

        int cap = limit == null ? MAX_QUESTIONS : Math.max(1, Math.min(limit, MAX_QUESTIONS));

        // 干扰项池：整门课的考点摘要，跨计划取更丰富；不够时用切片原文补
        List<String> distractorPool = buildDistractorPool(plan.getCourseId());

        int generated = 0;
        List<QuestionView> views = new ArrayList<>();

        for (ReviewItemEntity item : items) {
            if (views.size() >= cap) {
                break;
            }
            List<QuizQuestionEntity> existing =
                    questionRepository.findByReviewItemIdOrderByDifficultyAscIdAsc(item.getId());
            if (existing.isEmpty()) {
                // 每个考点先出 1 道：题目太多学生做不完，也更容易"刷"而不是"学"
                QuizQuestionEntity created = generateFor(item, distractorPool);
                if (created != null) {
                    existing = List.of(created);
                    generated++;
                }
            }
            if (!existing.isEmpty()) {
                views.add(toView(existing.get(0)));
            }
        }

        String note;
        if (views.isEmpty()) {
            note = "这门课的考点摘要太少，暂时出不了题。上传更多课件后重试，"
                    + "或在问答里让助手针对某页出题。";
        } else if (generated > 0) {
            note = "已按考点原文自动出题 " + generated + " 道";
        } else {
            note = "";
        }
        return new QuizSet(planId, dayId, plan.getTitle(), views, generated, note);
    }

    /**
     * 取单个复习项的题（复习页"练一题"按钮用）。
     *
     * <p>不走 {@code quizOfPlan} 是为了让「某个考点没题」能精确补一道，
     * 而不必为整个计划刷一遍。
     */
    @Transactional
    public List<QuestionView> quizOfItem(Long itemId, CurrentUser.Principal me) {
        ReviewItemEntity item = requireOwnItem(itemId, me);
        ReviewPlanEntity plan = planRepository.findById(item.getPlanId())
                .orElseThrow(() -> new NotFoundException("复习计划不存在: " + item.getPlanId()));

        List<QuizQuestionEntity> existing =
                questionRepository.findByReviewItemIdOrderByDifficultyAscIdAsc(itemId);
        if (existing.isEmpty()) {
            QuizQuestionEntity created = generateFor(item, buildDistractorPool(plan.getCourseId()));
            if (created == null) {
                return List.of();
            }
            existing = List.of(created);
        }
        return existing.stream().map(this::toView).toList();
    }

    /**
     * 显式补题（前端"生成自测题"按钮）。
     *
     * <p>与取题接口的区别：这里<b>即使已有题也会再补一道新题</b>，
     * 让学生能"换一批"。但同一考点最多 5 道，避免无限膨胀。
     */
    @Transactional
    public QuizSet generateForPlan(Long planId, Long dayId, CurrentUser.Principal me) {
        ReviewPlanEntity plan = planRepository.findByIdAndStudentId(planId, me.userId())
                .orElseThrow(() -> new NotFoundException("复习计划不存在: " + planId));

        List<ReviewItemEntity> items = collectItems(plan, dayId);
        List<String> pool = buildDistractorPool(plan.getCourseId());
        int created = 0;

        for (ReviewItemEntity item : items) {
            long have = questionRepository.countByReviewItemId(item.getId());
            if (have >= 5) {
                continue;
            }
            if (generateFor(item, pool) != null) {
                created++;
            }
        }

        log.info("为计划 {} 批量出题：{} 个考点，新增 {} 道", planId, items.size(), created);
        return quizOfPlan(planId, dayId, MAX_QUESTIONS, me);
    }

    // ================================================================
    // 规则出题
    // ================================================================

    /**
     * 为一个考点出一道"匹配题"。
     *
     * <p>题干问「下面哪一项描述了「XX」」，正确项是该考点自己的摘要/原文摘抄，
     * 干扰项来自同课程其它考点。学生要真正分清几个概念才能选对。
     *
     * @return 落库后的题目；素材不足（摘要为空等）时返回 {@code null}，
     *         由调用方跳过——出不了题比出一道错题好
     */
    private QuizQuestionEntity generateFor(ReviewItemEntity item, List<String> distractorPool) {
        String correct = pickCorrectText(item);
        if (correct == null) {
            log.debug("考点 {} 缺少摘要与原文，跳过出题", item.getId());
            return null;
        }

        // 干扰项：先按"与本考点无关"过滤，再随机取，保证每题不一样
        List<String> pool = new ArrayList<>(distractorPool);
        pool.removeIf(t -> sameText(t, correct) || sameText(t, item.getKnowledgePoint()));
        Collections.shuffle(pool, random);

        List<String> chosen = new ArrayList<>(OPTION_COUNT - 1);
        for (String d : pool) {
            if (chosen.size() >= OPTION_COUNT - 1) {
                break;
            }
            // 同一个干扰项不重复出现
            boolean dup = chosen.stream().anyMatch(c -> sameText(c, d));
            if (!dup) {
                chosen.add(clip(d));
            }
        }

        if (chosen.size() < OPTION_COUNT - 1) {
            // 干扰项凑不齐 4 选 1：宁可少一个选项也不硬凑。
            // 2 选 1 仍然是有效题目（正确项 vs 一个错误项）
            if (chosen.isEmpty()) {
                log.debug("考点 {} 的干扰项池为空，无法出题", item.getId());
                return null;
            }
        }

        // 把正确项混进去再打乱：答案位置随机会让"总选 C"失效
        List<String> options = new ArrayList<>(chosen);
        options.add(clip(correct));
        int answerIndex = options.size() - 1;
        for (int i = options.size() - 1; i > 0; i--) {
            int j = random.nextInt(i + 1);
            Collections.swap(options, i, j);
            if (i == answerIndex) {
                answerIndex = j;
            } else if (j == answerIndex) {
                answerIndex = i;
            }
        }

        QuizQuestionEntity q = new QuizQuestionEntity();
        q.setReviewItemId(item.getId());
        q.setCourseId(itemCourseId(item));
        q.setKnowledgePoint(item.getKnowledgePoint());
        q.setStem("下面哪一项是对「" + item.getKnowledgePoint() + "」的正确描述？");
        q.setOptionsJson(toJson(options));
        q.setAnswer(answerIndex);
        q.setExplanation(buildExplanation(item, correct));
        // 指向原文切片：这条题"依据哪段原文出的"必须可追溯
        q.setSourceChunkId(firstChunkId(item));
        q.setDifficulty(QuizQuestionEntity.Difficulty.MID);
        q.setCreatedAt(LocalDateTime.now());

        try {
            return questionRepository.save(q);
        } catch (RuntimeException e) {
            log.warn("落库题目失败 item={}：{}", item.getId(), e.getMessage());
            return null;
        }
    }

    /**
     * 正确项取哪个文本。
     *
     * <p>优先 {@code evidence}（逐字摘抄的原文），它最不容易被模型加工过；
     * 没有 evidence 时退回 {@code summary}（AI 概括，仍然是从原文提炼的）。
     * 两者都没有就不出题——没有原文依据的题目不能进错题本。
     */
    private String pickCorrectText(ReviewItemEntity item) {
        String ev = item.getEvidence();
        if (ev != null && ev.strip().length() >= MIN_OPTION_CHARS) {
            return ev.strip();
        }
        String sum = item.getSummary();
        if (sum != null && sum.strip().length() >= MIN_OPTION_CHARS) {
            return sum.strip();
        }
        return null;
    }

    private String buildExplanation(ReviewItemEntity item, String correct) {
        StringBuilder sb = new StringBuilder();
        sb.append("「").append(item.getKnowledgePoint()).append("」的原文依据：").append(clip(correct, 120));
        if (item.getSummary() != null && !item.getSummary().isBlank()
                && !sameText(item.getSummary(), correct)) {
            sb.append("\n\n摘要：").append(item.getSummary().strip());
        }
        return sb.toString();
    }

    /**
     * 干扰项池：同课程所有考点的摘要 + 原文摘抄。
     *
     * <p>跨计划聚合（{@code findByCourseId}）而不是只看当前计划：
     * 一门课通常只有一两个计划，只看当前计划会凑不出 3 个干扰项。
     */
    private List<String> buildDistractorPool(Long courseId) {
        Set<String> pool = new LinkedHashSet<>();
        for (ReviewItemEntity it : itemRepository.findByCourseId(courseId)) {
            addIfUsable(pool, it.getSummary());
            addIfUsable(pool, it.getEvidence());
        }

        if (pool.size() < OPTION_COUNT - 1) {
            // 考点太少：用同课程的切片原文补。切片是纯原文，
            // 拿出来当"错误选项"反而更难蒙（学生不熟的内容看着都对）
            for (ChunkEntity c : chunkRepository.findAllByCourseId(courseId)) {
                if (pool.size() >= OPTION_COUNT * 3) {
                    break;
                }
                addIfUsable(pool, firstSentence(c.getText()));
            }
        }
        return new ArrayList<>(pool);
    }

    private void addIfUsable(Set<String> pool, String text) {
        if (text == null) {
            return;
        }
        String t = clip(text.strip(), MAX_OPTION_CHARS);
        if (t.length() >= MIN_OPTION_CHARS) {
            pool.add(t);
        }
    }

    /** 取第一句：切片的开头一句往往就是那个知识点的核心表述。 */
    private static String firstSentence(String text) {
        if (text == null) {
            return null;
        }
        String s = text.strip();
        for (String sep : List.of("。", "；", ".", ";", "\n")) {
            int i = s.indexOf(sep);
            if (i > 0) {
                return s.substring(0, i + sep.length()).strip();
            }
        }
        return s;
    }

    /** 截断到约 {@code max} 字，保留语义完整（尽量切在标点后）。 */
    private static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.strip().replaceAll("\\s+", " ");
        if (t.length() <= max) {
            return t;
        }
        String head = t.substring(0, max);
        // 往回找一个标点，避免把词切成两半
        for (int i = head.length() - 1; i >= max - 12 && i > 0; i--) {
            char c = head.charAt(i);
            if ("，,。.；;、".indexOf(c) >= 0) {
                return head.substring(0, i + 1);
            }
        }
        return head + "…";
    }

    private static String clip(String s) {
        return clip(s, MAX_OPTION_CHARS);
    }

    private static boolean sameText(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return a.strip().equalsIgnoreCase(b.strip());
    }

    // ================================================================
    // 查询辅助
    // ================================================================

    private List<ReviewItemEntity> collectItems(ReviewPlanEntity plan, Long dayId) {
        if (dayId != null) {
            ReviewDayEntity day = dayRepository.findById(dayId)
                    .orElseThrow(() -> new NotFoundException("复习日不存在: " + dayId));
            if (!day.getPlanId().equals(plan.getId())) {
                throw new IllegalArgumentException("这一天不属于该计划");
            }
            return itemRepository.findByDayIdOrderBySeqAsc(dayId);
        }
        return itemRepository.findByPlanIdOrderBySeqAsc(plan.getId());
    }

    /** 断言这个复习项属于当前学生——不能给别人出题/看题。 */
    private ReviewItemEntity requireOwnItem(Long itemId, CurrentUser.Principal me) {
        ReviewItemEntity item = itemRepository.findById(itemId)
                .orElseThrow(() -> new NotFoundException("复习项不存在: " + itemId));
        ReviewPlanEntity plan = planRepository.findById(item.getPlanId())
                .orElseThrow(() -> new NotFoundException("复习计划不存在: " + item.getPlanId()));
        if (!plan.getStudentId().equals(me.userId())) {
            throw new CurrentUser.ForbiddenException("这不是你的复习项");
        }
        return item;
    }

    private Long itemCourseId(ReviewItemEntity item) {
        return planRepository.findById(item.getPlanId())
                .map(ReviewPlanEntity::getCourseId)
                .orElse(null);
    }

    /** 从 sourceChunksJson 取第一个 chunk id。 */
    private Long firstChunkId(ReviewItemEntity item) {
        String json = item.getSourceChunksJson();
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            List<Object> ids = mapper.readValue(json, new TypeReference<List<Object>>() {
            });
            for (Object o : ids) {
                if (o == null) {
                    continue;
                }
                try {
                    return Long.parseLong(String.valueOf(o).trim());
                } catch (NumberFormatException ignored) {
                    // 跳过非法 id，继续找下一个
                }
            }
        } catch (Exception e) {
            log.debug("sourceChunksJson 解析失败 item={}: {}", item.getId(), e.getMessage());
        }
        return null;
    }

    private String toJson(Object o) {
        try {
            return mapper.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException("序列化选项失败", e);
        }
    }

    /** 转成对外视图：<b>剥掉 answer 与 explanation</b>。 */
    private QuestionView toView(QuizQuestionEntity q) {
        List<String> options;
        try {
            options = mapper.readValue(q.getOptionsJson(),
                    new TypeReference<List<String>>() {
                    });
        } catch (Exception e) {
            options = List.of();
        }
        return new QuestionView(
                q.getId(),
                q.getReviewItemId(),
                q.getKnowledgePoint(),
                q.getStem(),
                options,
                q.getDifficulty() == null ? "MID" : q.getDifficulty().name());
    }
}
