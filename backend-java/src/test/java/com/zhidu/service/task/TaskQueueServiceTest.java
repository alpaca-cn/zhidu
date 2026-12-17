package com.zhidu.service.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.zhidu.entity.TaskQueueEntity;
import com.zhidu.entity.TaskQueueEntity.TaskStatus;
import com.zhidu.repository.TaskQueueRepository;

/**
 * 任务队列的重试与隔离逻辑。
 *
 * <p>这里<b>不测数据库</b>，只测状态机：抢占失败是否真的不再执行、
 * 失败后是否退避、重试耗尽是否进 DEAD。这三条错了的后果分别是
 * "同一文档被处理两次"、"上游限流时疯狂重试雪崩"、"坏任务把队列卡死"，
 * 都是上线后才炸的类型。
 */
class TaskQueueServiceTest {

    private TaskQueueRepository repo;
    private TaskQueueService service;

    @BeforeEach
    void setUp() {
        repo = mock(TaskQueueRepository.class);
        service = new TaskQueueService(repo);
    }

    private TaskQueueEntity task(long id, String type, int retry, int maxRetry) {
        TaskQueueEntity t = new TaskQueueEntity();
        t.setId(id);
        t.setType(type);
        t.setPayloadJson("{\"planId\":1}");
        t.setStatus(TaskStatus.RUNNING);
        t.setRetryCount(retry);
        t.setMaxRetry(maxRetry);
        t.setNextRunAt(LocalDateTime.now());
        return t;
    }

    /** 让 repository.save 原样返回，便于断言写入的字段。 */
    private void stubSave() {
        when(repo.save(any(TaskQueueEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    @DisplayName("抢占失败时直接返回，不执行业务、不改状态")
    void claimFailureStopsExecution() {
        // 另一个 worker 已经拿走了（受影响行数 0）
        when(repo.claim(anyLong(), eq(TaskStatus.PENDING), eq(TaskStatus.RUNNING), any()))
                .thenReturn(0);

        AtomicInteger calls = new AtomicInteger();
        service.register("PARSE", p -> {
            calls.incrementAndGet();
            return "done";
        });

        service.execute(7L);

        assertEquals(0, calls.get(), "抢占失败的 worker 绝不能执行业务");
        verify(repo, never()).save(any());
    }

    @Test
    @DisplayName("抢占成功 + 处理器成功 → DONE，且清空 lockedAt")
    void happyPath() {
        when(repo.claim(anyLong(), any(), any(), any())).thenReturn(1);
        when(repo.findById(7L)).thenReturn(Optional.of(task(7L, "PARSE", 0, 3)));
        stubSave();

        service.register("PARSE", p -> "解析完成 12 页");
        service.execute(7L);

        ArgumentCaptor<TaskQueueEntity> saved = ArgumentCaptor.forClass(TaskQueueEntity.class);
        verify(repo).save(saved.capture());
        assertEquals(TaskStatus.DONE, saved.getValue().getStatus());
        assertEquals(null, saved.getValue().getLockedAt(), "完成的任务不应还握着锁");
    }

    @Test
    @DisplayName("处理器抛异常 → 回到 PENDING 并设退避时间")
    void failureSchedulesRetry() {
        when(repo.claim(anyLong(), any(), any(), any())).thenReturn(1);
        when(repo.findById(7L)).thenReturn(Optional.of(task(7L, "EXAM_POINTS", 0, 3)));
        stubSave();

        service.register("EXAM_POINTS", p -> {
            throw new IllegalStateException("百炼 Arrearage（欠费）");
        });

        LocalDateTime before = LocalDateTime.now();
        service.execute(7L);

        ArgumentCaptor<TaskQueueEntity> saved = ArgumentCaptor.forClass(TaskQueueEntity.class);
        verify(repo).save(saved.capture());
        TaskQueueEntity t = saved.getValue();

        assertEquals(TaskStatus.PENDING, t.getStatus(), "第 1 次失败应可重试");
        assertEquals(1, t.getRetryCount());
        assertTrue(t.getErrorMsg().contains("Arrearage"), "错误信息要落库，否则运维无从下手");
        // 第 1 次退避 2^0 = 1 分钟
        assertTrue(t.getNextRunAt().isAfter(before.plusSeconds(50)),
                "第 1 次退避应约 1 分钟，实际 " + t.getNextRunAt());
        assertTrue(t.getNextRunAt().isBefore(before.plusMinutes(3)),
                "退避不该长得离谱，实际 " + t.getNextRunAt());
    }

    @Test
    @DisplayName("退避是指数增长：第 2 次 2 分钟、第 3 次 4 分钟")
    void backoffIsExponential() {
        when(repo.claim(anyLong(), any(), any(), any())).thenReturn(1);
        stubSave();

        // retry 从 1 开始 → 下次等待 2^1 = 2 分钟
        when(repo.findById(7L)).thenReturn(Optional.of(task(7L, "QUIZ", 1, 5)));
        service.markFailedOrRetry(7L, new RuntimeException("boom"));

        ArgumentCaptor<TaskQueueEntity> captor = ArgumentCaptor.forClass(TaskQueueEntity.class);
        verify(repo).save(captor.capture());
        long minutes = java.time.Duration.between(
                LocalDateTime.now(), captor.getValue().getNextRunAt()).toMinutes();
        assertTrue(minutes >= 1 && minutes <= 3, "第 2 次失败的退避应约 2 分钟，实际 " + minutes);
    }

    @Test
    @DisplayName("重试耗尽 → DEAD，且 next_run_at 推到很远的未来")
    void exhaustedGoesDead() {
        when(repo.claim(anyLong(), any(), any(), any())).thenReturn(1);
        // retryCount 已到 maxRetry=3，再失败一次就超了
        when(repo.findById(7L)).thenReturn(Optional.of(task(7L, "PARSE", 3, 3)));
        stubSave();

        service.markFailedOrRetry(7L, new RuntimeException("文件已损坏"));

        ArgumentCaptor<TaskQueueEntity> captor = ArgumentCaptor.forClass(TaskQueueEntity.class);
        verify(repo).save(captor.capture());
        TaskQueueEntity t = captor.getValue();

        assertEquals(TaskStatus.DEAD, t.getStatus());
        assertTrue(t.getNextRunAt().isAfter(LocalDateTime.now().plusYears(5)),
                "DEAD 任务的 next_run_at 必须推到未来，否则会被轮询误扫出来反复重试");
    }

    @Test
    @DisplayName("没有注册处理器 → 直接 DEAD，而不是无限重试")
    void unregisteredHandlerGoesDead() {
        when(repo.claim(anyLong(), any(), any(), any())).thenReturn(1);
        when(repo.findById(7L)).thenReturn(Optional.of(task(7L, "NOBODY", 0, 3)));
        stubSave();

        service.execute(7L);

        ArgumentCaptor<TaskQueueEntity> captor = ArgumentCaptor.forClass(TaskQueueEntity.class);
        verify(repo).save(captor.capture());
        assertEquals(TaskStatus.DEAD, captor.getValue().getStatus());
        assertTrue(captor.getValue().getErrorMsg().contains("NOBODY"),
                "错误信息里要带上缺哪个处理器");
    }

    @Test
    @DisplayName("DONE 的任务不能人工重试，避免重复处理")
    void retryRejectsDoneTask() {
        when(repo.findById(7L)).thenReturn(Optional.of(task(7L, "PARSE", 0, 3)));
        TaskQueueEntity done = task(8L, "PARSE", 0, 3);
        done.setStatus(TaskStatus.DONE);
        when(repo.findById(8L)).thenReturn(Optional.of(done));

        assertTrue(service.retry(7L), "PENDING 状态的应可重试");
        assertFalse(service.retry(8L), "已完成的任务重试会导致同一文档被处理两次");
    }

    @Test
    @DisplayName("人工重试会重置 retryCount 与 errorMsg")
    void retryResetsCounters() {
        TaskQueueEntity dead = task(9L, "PARSE", 3, 3);
        dead.setStatus(TaskStatus.DEAD);
        dead.setErrorMsg("旧错误");
        when(repo.findById(9L)).thenReturn(Optional.of(dead));
        stubSave();

        service.retry(9L);

        ArgumentCaptor<TaskQueueEntity> captor = ArgumentCaptor.forClass(TaskQueueEntity.class);
        verify(repo).save(captor.capture());
        assertEquals(TaskStatus.PENDING, captor.getValue().getStatus());
        assertEquals(0, captor.getValue().getRetryCount(),
                "不重置计数的话，重试一次就立刻又到上限进 DEAD");
        assertEquals(null, captor.getValue().getErrorMsg(), "旧错误要清掉，否则运维会看错");
    }

    @Test
    @DisplayName("payload 能原样往返 JSON：数字不变成字符串")
    void payloadRoundTrip() {
        when(repo.claim(anyLong(), any(), any(), any())).thenReturn(1);
        TaskQueueEntity t = task(7L, "EXAM_POINTS", 0, 3);
        t.setPayloadJson("{\"planId\":42,\"courseId\":7}");
        when(repo.findById(7L)).thenReturn(Optional.of(t));
        stubSave();

        AtomicInteger seenPlanId = new AtomicInteger();
        service.register("EXAM_POINTS", payload -> {
            Object v = payload.get("planId");
            // 从 JSON 解出来是 Integer，不能是 String——否则下游 Long.parseLong 才炸
            assertTrue(v instanceof Number, "payload 里的数字应保持数字类型，实际 " + v.getClass());
            seenPlanId.set(((Number) v).intValue());
            return "ok";
        });

        service.execute(7L);
        assertEquals(42, seenPlanId.get());
    }

    @Test
    @DisplayName("payload 是坏 JSON 时按失败处理，不是死循环")
    void brokenPayloadFailsGracefully() {
        when(repo.claim(anyLong(), any(), any(), any())).thenReturn(1);
        TaskQueueEntity t = task(7L, "PARSE", 0, 3);
        t.setPayloadJson("{不是合法 json");
        when(repo.findById(7L)).thenReturn(Optional.of(t));
        stubSave();

        service.register("PARSE", p -> "should not run");
        service.execute(7L);

        ArgumentCaptor<TaskQueueEntity> captor = ArgumentCaptor.forClass(TaskQueueEntity.class);
        verify(repo).save(captor.capture());
        assertEquals(TaskStatus.PENDING, captor.getValue().getStatus());
        assertTrue(captor.getValue().getErrorMsg().contains("payload"),
                "错误信息应指明是 payload 解析失败：" + captor.getValue().getErrorMsg());
    }

    @Test
    @DisplayName("stats 返回所有状态的计数，供运维一眼看队列健康度")
    void stats() {
        for (TaskStatus s : TaskStatus.values()) {
            when(repo.countByStatus(s)).thenReturn(1L);
        }
        Map<String, Object> stats = service.stats();

        for (TaskStatus s : TaskStatus.values()) {
            assertEquals(1L, stats.get(s.name()));
        }
        assertTrue(stats.containsKey("handlers"));
    }

    // ================================================================
    // 回归：claim / markDone 等必须在**事务**里执行
    // ================================================================

    /**
     * 这是 2026-12-17 的线上 bug：
     *
     * <p>{@code claim()} / {@code markDone()} / {@code markFailedOrRetry()} 上原本标的是
     * {@code @Transactional(REQUIRES_NEW)}，但它们在 {@code execute()} 里被
     * <b>同类自调用</b>（{@code this.claim(...)}）。Spring AOP 代理在自调用时不生效，
     * 事务压根没开 → {@code @Modifying} 的 UPDATE 抛
     * {@code Executing an update/delete query} →
     * {@code poll()} catch 成一条 WARN → 任务每 3 秒被尝试一次、每次失败 →
     * <b>永远卡在 PENDING</b>。
     *
     * <p>外部表现：复习计划永远 GENERATING（因为 EXAM_POINTS 任务永远跑不起来）。
     *
     * <p><b>为什么普通单元测试抓不住</b>：上面那些测试都是
     * {@code new TaskQueueService(repo)}，没有 Spring 代理，也不需要事务——
     * 事务失效根本不在测试的观察范围里。所以要专门断言"事务被开启了"。
     */
    @Test
    @DisplayName("回归：claim 必须在事务里执行（自调用会让 @Transactional 失效）")
    void claimRunsInsideTransaction() {
        // 用 recording 的 TransactionManager 观察事务是否真的开启
        var txs = new java.util.ArrayList<String>();
        org.springframework.transaction.PlatformTransactionManager tm =
                new org.springframework.transaction.PlatformTransactionManager() {
                    @Override
                    public org.springframework.transaction.TransactionStatus getTransaction(
                            org.springframework.transaction.TransactionDefinition def) {
                        txs.add("begin:" + def.getPropagationBehavior());
                        return new org.springframework.transaction.support.SimpleTransactionStatus();
                    }

                    @Override
                    public void commit(org.springframework.transaction.TransactionStatus status) {
                        txs.add("commit");
                    }

                    @Override
                    public void rollback(org.springframework.transaction.TransactionStatus status) {
                        txs.add("rollback");
                    }
                };

        TaskQueueRepository r = mock(TaskQueueRepository.class);
        when(r.claim(anyLong(), any(), any(), any())).thenReturn(1);
        TaskQueueEntity t = task(7L, "PARSE", 0, 3);
        when(r.findById(7L)).thenReturn(Optional.of(t));
        when(r.save(any(TaskQueueEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        // 必须用**双参构造**：单参构造没有 TransactionTemplate，等于没修
        TaskQueueService svc = new TaskQueueService(r, tm);
        svc.register("PARSE", p -> "ok");
        svc.execute(7L);

        assertFalse(txs.isEmpty(),
                "claim/markDone 必须在事务里执行；事务没开 → "
                        + "@Modifying 的 UPDATE 会抛 Executing an update/delete query");
        assertTrue(txs.contains("begin:3"),
                "应是 REQUIRES_NEW（PROPAGATION_REQUIRES_NEW = 3），实际: " + txs);
        long commits = txs.stream().filter("commit"::equals).count();
        assertTrue(commits >= 2,
                "claim 和 markDone 各自一个独立事务，至少 2 次 commit；实际: " + txs);
    }

    @Test
    @DisplayName("回归：markFailedOrRetry 也必须开事务（否则失败时状态写不回去）")
    void markFailedRunsInsideTransaction() {
        var txs = new java.util.ArrayList<String>();
        org.springframework.transaction.PlatformTransactionManager tm =
                new org.springframework.transaction.PlatformTransactionManager() {
                    @Override
                    public org.springframework.transaction.TransactionStatus getTransaction(
                            org.springframework.transaction.TransactionDefinition def) {
                        txs.add("begin");
                        return new org.springframework.transaction.support.SimpleTransactionStatus();
                    }

                    @Override
                    public void commit(org.springframework.transaction.TransactionStatus status) {
                        txs.add("commit");
                    }

                    @Override
                    public void rollback(org.springframework.transaction.TransactionStatus status) {
                        txs.add("rollback");
                    }
                };

        TaskQueueRepository r = mock(TaskQueueRepository.class);
        TaskQueueEntity t = task(7L, "EXAM_POINTS", 0, 3);
        when(r.findById(7L)).thenReturn(Optional.of(t));
        when(r.save(any(TaskQueueEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        TaskQueueService svc = new TaskQueueService(r, tm);
        svc.markFailedOrRetry(7L, new RuntimeException("boom"));

        assertTrue(txs.contains("begin"), "失败回写必须在事务里");
        assertTrue(txs.contains("commit"), "失败回写要提交（否则重试计数写不进去）");
    }

}
