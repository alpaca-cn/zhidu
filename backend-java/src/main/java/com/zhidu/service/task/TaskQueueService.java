package com.zhidu.service.task;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhidu.entity.TaskQueueEntity;
import com.zhidu.repository.TaskQueueRepository;

/**
 * 任务队列（替代 Kafka）。
 *
 * <h3>为什么一张表就够</h3>
 * 我们的异步任务只有四种（解析、向量化、考点抽取、出题），
 * 总量级是"每天几十个"。Kafka 的吞吐能力完全用不上，
 * 而它常驻的 JVM 堆在 2C4G 上是实打实的负担。
 *
 * <p>更实际的好处是<b>可观测</b>：出问题时
 * {@code SELECT * FROM task_queue WHERE status='FAILED'} 就能定位，
 * 不需要装 kafka-console-consumer 或翻 offset 日志。
 *
 * <h3>抢占为什么必须是一个原子 UPDATE</h3>
 * 两个 worker 同时扫到同一条 PENDING：
 * <pre>
 * worker A: SELECT ... 得到 id=7 (PENDING)
 * worker B: SELECT ... 得到 id=7 (PENDING)   ← 同一行
 * worker A: UPDATE status=RUNNING WHERE id=7
 * worker B: UPDATE status=RUNNING WHERE id=7  ← 也成功
 * </pre>
 * 结果同一个文档被向量化两次。{@link TaskQueueRepository#claim}
 * 带 {@code and status = PENDING} 条件，让数据库做原子判断：
 * 返回受影响行数，只有拿到 1 的那个执行。
 *
 * <h3>重试退避</h3>
 * 失败后 {@code next_run_at = now + 2^retry 分钟`，指数退避。
 * 上游（LLM / embedding）限流时，立即重试只会继续撞墙。
 */
@Service
public class TaskQueueService {

    private static final Logger log = LoggerFactory.getLogger(TaskQueueService.class);

    /** 任务类型常量。 */
    public static final String TYPE_PARSE = "PARSE";
    public static final String TYPE_VECTORIZE = "VECTORIZE";
    public static final String TYPE_EXAM_POINTS = "EXAM_POINTS";
    public static final String TYPE_QUIZ = "QUIZ";

    /** 每轮最多取几条。太少浪费扫描，太多会长时间占着线程。 */
    private static final int BATCH_SIZE = 5;

    private final TaskQueueRepository repository;
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * 编程式事务模板（REQUIRES_NEW）。
     *
     * <p><b>为什么不用 {@code @Transactional(REQUIRES_NEW)}</b>：
     * {@link #execute} 和 {@link #claim} 在<b>同一个类里</b>，自调用走的是
     * {@code this.claim(...)}，不经过 Spring 的 AOP 代理——注解完全失效，
     * 事务压根没开。
     *
     * <p>踩过的坑：{@code @Modifying} 的 UPDATE 必须在事务里跑，
     * 没事务时 Hibernate 抛 {@code Executing an update/delete query}，
     * 而 {@code poll()} 把这个异常 catch 成一条 WARN 继续下一轮，
     * 于是任务每 3 秒被尝试一次、每次都失败，**永远停在 PENDING**。
     * 表现是"复习计划永远 GENERATING"。
     *
     * <p>改成 TransactionTemplate 后不依赖代理，调自己也能开事务。
     * </p>
     */
    private final TransactionTemplate requiresNewTx;

    /** 类型 → 处理器。启动时由各服务注册。 */
    private final Map<String, Function<Map<String, Object>, String>> handlers =
            new LinkedHashMap<>();

    public TaskQueueService(TaskQueueRepository repository) {
        this(repository, null);
    }

    /**
     * 带事务管理器的构造。
     *
     * <p>保留单参构造是为了让不关心事务的纯单元测试（直接 {@code new}）
     * 仍能构造；此时 {@link #requiresNewTx} 为 null，会在调用处退化。
     * Spring 注入走的是这个双参构造。
     */
    @Autowired
    public TaskQueueService(TaskQueueRepository repository,
                            PlatformTransactionManager txManager) {
        this.repository = repository;
        if (txManager != null) {
            TransactionTemplate t = new TransactionTemplate(txManager);
            t.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            this.requiresNewTx = t;
        } else {
            this.requiresNewTx = null;
        }
    }

    /** 在独立事务里跑一段逻辑；没有事务管理器时（单测直接 new）直接执行。 */
    private <T> T inNewTx(Supplier<T> work) {
        if (requiresNewTx == null) {
            return work.get();
        }
        return requiresNewTx.execute(status -> work.get());
    }

    // ================================================================
    // 入队
    // ================================================================

    /**
     * 入队。
     *
     * @param type    任务类型
     * @param payload 任务数据（会序列化成 JSON）
     */
    @Transactional
    public TaskQueueEntity enqueue(String type, Map<String, Object> payload) {
        TaskQueueEntity t = new TaskQueueEntity();
        t.setType(type);
        t.setPayloadJson(toJson(payload));
        t.setStatus(TaskQueueEntity.TaskStatus.PENDING);
        t.setRetryCount(0);
        t.setMaxRetry(3);
        t.setNextRunAt(LocalDateTime.now());
        t.setCreatedAt(LocalDateTime.now());
        t.setUpdatedAt(LocalDateTime.now());
        t = repository.save(t);
        log.info("入队 {} id={} payload={}", type, t.getId(), abbreviate(t.getPayloadJson()));
        return t;
    }

    /**
     * 立即执行（不等轮询）。
     *
     * <p>用于"用户点了重试"这类需要即时反馈的场景。
     * 仍然走队列记录，保证状态可查——不是绕开队列直接跑。
     */
    @Transactional
    public TaskQueueEntity enqueueNow(String type, Map<String, Object> payload) {
        TaskQueueEntity t = enqueue(type, payload);
        t.setNextRunAt(LocalDateTime.now().minusSeconds(1));
        return repository.save(t);
    }

    // ================================================================
    // 处理器注册
    // ================================================================

    /**
     * 注册处理器。
     *
     * <p>处理器签名是 {@code payload -> 结果摘要}，返回值会写进日志。
     * 抛异常表示失败，由 {@link #execute} 统一做重试与 DEAD 处理。
     */
    public void register(String type, Function<Map<String, Object>, String> handler) {
        handlers.put(type, handler);
        log.info("注册任务处理器: {}", type);
    }

    // ================================================================
    // 轮询执行
    // ================================================================

    /**
     * 每 3 秒扫一轮。
     *
     * <p>为什么 3 秒而不是 1 秒：解析/向量化本身要几秒到几十秒，
     * 1 秒轮询对延迟没有实质改善，却让数据库每秒被打一次。
     * 3 秒对"上传后 30 秒内状态变 done"的验收标准绰绰有余。
     */
    @Scheduled(fixedDelay = 3_000L, initialDelay = 3_000L)
    public void poll() {
        if (handlers.isEmpty()) {
            return;
        }
        List<TaskQueueEntity> due;
        try {
            due = repository.findDue(
                    TaskQueueEntity.TaskStatus.PENDING,
                    LocalDateTime.now(),
                    PageRequest.of(0, BATCH_SIZE));
        } catch (Exception e) {
            // 数据库还没起来（首次部署常见）不要让定时器死掉
            log.debug("扫描任务失败: {}", e.getMessage());
            return;
        }

        for (TaskQueueEntity t : due) {
            try {
                execute(t.getId());
            } catch (Exception e) {
                log.warn("执行任务 id={} 时出现未捕获异常: {}", t.getId(), e.getMessage());
            }
        }
    }

    /**
     * 执行一个任务。
     *
     * <p>事务边界要小心：<b>不在一个大事务里跑业务逻辑</b>。
     * 如果解析/LLM 调用在事务里，整个过程中一直占着数据库连接，
     * 几十秒的 LLM 调用会把连接池耗干（HikariCP 默认 10 个）。
     *
     * <p>所以拆成三段：
     * <ol>
     *   <li>独立事务：抢占（短）</li>
     *   <li>无事务：执行业务（长，可能有网络 IO）</li>
     *   <li>独立事务：写结果（短）</li>
     * </ol>
     */
    public void execute(Long taskId) {
        // ---- 1. 抢占 ----
        if (!claim(taskId)) {
            return; // 被别的 worker 拿走了
        }

        TaskQueueEntity task = repository.findById(taskId).orElse(null);
        if (task == null) {
            return;
        }

        String type = task.getType();
        Function<Map<String, Object>, String> handler = handlers.get(type);
        if (handler == null) {
            markDead(taskId, "没有注册处理器: " + type);
            return;
        }

        // ---- 2. 执行业务（无事务）----
        long start = System.currentTimeMillis();
        try {
            Map<String, Object> payload = fromJson(task.getPayloadJson());
            String summary = handler.apply(payload);
            long elapsed = System.currentTimeMillis() - start;
            markDone(taskId, summary, elapsed);
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - start;
            log.warn("任务失败 id={} type={} 耗时 {}ms: {}",
                    taskId, type, elapsed, e.getMessage());
            markFailedOrRetry(taskId, e);
        }
    }

    /** 抢占（独立短事务）。 */
    public boolean claim(Long taskId) {
        // 用编程式事务，不用 @Transactional —— 见 requiresNewTx 的注释：
        // execute() 里 this.claim() 是自调用，注解会被代理绕过。
        Integer affected = inNewTx(() -> repository.claim(
                taskId,
                TaskQueueEntity.TaskStatus.PENDING,
                TaskQueueEntity.TaskStatus.RUNNING,
                LocalDateTime.now()));
        return affected != null && affected == 1;
    }

    /** 成功（独立短事务）。 */
    public void markDone(Long taskId, String summary, long elapsedMs) {
        inNewTx(() -> {
            repository.findById(taskId).ifPresent(t -> {
                t.setStatus(TaskQueueEntity.TaskStatus.DONE);
                t.setUpdatedAt(LocalDateTime.now());
                t.setLockedAt(null);
                repository.save(t);
                log.info("任务完成 id={} type={} {}ms {}", taskId, t.getType(), elapsedMs, summary);
            });
            return null;
        });
    }

    /**
     * 失败：能重试就退避重排，不能就进 DEAD。
     *
     * <p>退避时间 {@code 2^retry 分钟}：第 1 次失败等 1 分钟，
     * 第 2 次 2 分钟，第 3 次 4 分钟。上游限流通常几十秒到几分钟恢复，
     * 这个曲线对得上。
     */
    public void markFailedOrRetry(Long taskId, Exception error) {
        inNewTx(() -> {
            repository.findById(taskId).ifPresent(t -> {
                int retry = t.getRetryCount() == null ? 0 : t.getRetryCount();
                int maxRetry = t.getMaxRetry() == null ? 3 : t.getMaxRetry();
                retry++;

                t.setRetryCount(retry);
                t.setErrorMsg(truncate(error.getMessage(), 1000));
                t.setUpdatedAt(LocalDateTime.now());
                t.setLockedAt(null);

                if (retry > maxRetry) {
                    t.setStatus(TaskQueueEntity.TaskStatus.DEAD);
                    // DEAD 不再自动执行：把 next_run_at 推到很远的未来，
                    // 防止误扫。同时保留 errorMsg 供人工排查。
                    t.setNextRunAt(LocalDateTime.now().plusYears(10));
                    log.error("任务进入 DEAD id={} type={} 已重试 {} 次: {}",
                            taskId, t.getType(), maxRetry, t.getErrorMsg());
                } else {
                    t.setStatus(TaskQueueEntity.TaskStatus.PENDING);
                    long backoffMinutes = (long) Math.pow(2, retry - 1);
                    t.setNextRunAt(LocalDateTime.now().plusMinutes(backoffMinutes));
                    log.info("任务将重试 id={} 第 {} 次，{} 分钟后: {}",
                            taskId, retry, backoffMinutes, t.getErrorMsg());
                }
                repository.save(t);
            });
            return null;
        });
    }

    /** 直接判定 DEAD（如没有处理器）。 */
    public void markDead(Long taskId, String reason) {
        inNewTx(() -> {
            repository.findById(taskId).ifPresent(t -> {
                t.setStatus(TaskQueueEntity.TaskStatus.DEAD);
                t.setErrorMsg(truncate(reason, 1000));
                t.setUpdatedAt(LocalDateTime.now());
                t.setNextRunAt(LocalDateTime.now().plusYears(10));
                repository.save(t);
                log.error("任务直接判 DEAD id={}：{}", taskId, reason);
            });
            return null;
        });
    }

    /** 人工重试：把 DEAD / FAILED 拉回 PENDING。 */
    @Transactional
    public boolean retry(Long taskId) {
        return repository.findById(taskId).map(t -> {
            if (t.getStatus() == TaskQueueEntity.TaskStatus.DONE) {
                return false;
            }
            t.setStatus(TaskQueueEntity.TaskStatus.PENDING);
            t.setRetryCount(0);
            t.setNextRunAt(LocalDateTime.now());
            t.setErrorMsg(null);
            t.setUpdatedAt(LocalDateTime.now());
            repository.save(t);
            log.info("人工重试任务 id={}", taskId);
            return true;
        }).orElse(false);
    }

    /** 队列状态概览，供运维接口。 */
    @Transactional(readOnly = true)
    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        for (TaskQueueEntity.TaskStatus s : TaskQueueEntity.TaskStatus.values()) {
            m.put(s.name(), repository.countByStatus(s));
        }
        m.put("handlers", List.copyOf(handlers.keySet()));
        return m;
    }

    // ---- JSON ----

    private String toJson(Map<String, Object> payload) {
        try {
            return mapper.writeValueAsString(payload == null ? Map.of() : payload);
        } catch (Exception e) {
            throw new IllegalArgumentException("任务 payload 无法序列化", e);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> fromJson(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return mapper.readValue(json, Map.class);
        } catch (Exception e) {
            throw new IllegalStateException("任务 payload 无法解析: " + json, e);
        }
    }

    private static String truncate(String s, int max) {
        return s == null ? null : (s.length() <= max ? s : s.substring(0, max));
    }

    private static String abbreviate(String s) {
        return s == null ? "" : (s.length() <= 100 ? s : s.substring(0, 100) + "...");
    }
}
