package com.zhidu.ws;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 运行控制：取消与人工确认的会合点。
 *
 * <h3>取消为什么不能只置一个 boolean</h3>
 * 生成线程在 {@code for (token : tokens)} 里循环，可能正阻塞在
 * 上游 LLM 的 {@code read()} 上。只用一个 {@code volatile boolean cancelled}
 * 检查，最坏要等到下一个 token 才生效——用户点了"停止"却还继续出字，
 * 体感是"这个按钮没用"。
 *
 * <p>所以这里同时做三件事：
 * <ol>
 *   <li>置取消标记（生成线程在每个 token 之间检查）</li>
 *   <li>完成一个 {@link CompletableFuture}，让阻塞在
 *       {@code future.get(timeout)} 的线程立刻醒来</li>
 *   <li>主动断掉上游连接（由调用方拿 {@link #signal} 决定怎么用）</li>
 * </ol>
 *
 * <h3>确认（confirm.required）为什么要阻塞</h3>
 * 写操作（发布作业、改成绩）必须等人点。Agent 循环在那一步停下来，
 * 等 WebSocket 上行帧回填。用 {@link CompletableFuture} 做会合点，
 * 比轮询数据库表干净：超时直接 {@code get(timeout)}，
 * 不需要额外的"确认表"和清理任务。
 */
@Component
public class RunControl {

    private static final Logger log = LoggerFactory.getLogger(RunControl.class);

    /**
     * 单个运行的控制信号。
     *
     * <p>一个 run 一份。{@code cancelled} 用 volatile 是因为它只被读来判断，
     * 不需要原子性；{@code cancelSignal} 负责唤醒阻塞等待。
     */
    public static final class Signal {

        private volatile boolean cancelled = false;
        private final CompletableFuture<String> cancelFuture = new CompletableFuture<>();

        /** 待确认的工具调用：callId → 决定（approve/reject）。 */
        private final Map<String, CompletableFuture<String>> pendingConfirms =
                new ConcurrentHashMap<>();

        public boolean isCancelled() {
            return cancelled;
        }

        /** 阻塞等待取消信号，最多等 {@code timeoutMs}。返回 true 表示被取消。 */
        public boolean awaitCancel(long timeoutMs) {
            try {
                cancelFuture.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                return true;
            } catch (java.util.concurrent.TimeoutException e) {
                return cancelled;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return true;
            } catch (java.util.concurrent.ExecutionException e) {
                return true;
            }
        }
    }

    /** runId → 控制信号。 */
    private final Map<String, Signal> signals = new ConcurrentHashMap<>();

    /** 为一次新运行建立信号。 */
    public Signal start(String runId) {
        Signal s = new Signal();
        signals.put(runId, s);
        return s;
    }

    /**
     * 取消一次运行。
     *
     * @return true 表示确实有一个在跑的运行被取消；false 表示 runId 未知（可能已结束）
     */
    public boolean cancel(String runId) {
        if (runId == null) {
            return false;
        }
        Signal s = signals.get(runId);
        if (s == null) {
            log.debug("取消请求的 run 不存在（可能已结束）: {}", runId);
            return false;
        }
        s.cancelled = true;
        // complete 而不是 completeExceptionally：取消是正常流程不是错误，
        // 用异常会让 awaitCancel 里区分不出"取消"和"真的出错"
        s.cancelFuture.complete("cancelled");

        // 顺带把待确认的也放掉，避免生成线程卡在等确认上永不退出
        s.pendingConfirms.forEach((callId, f) -> f.complete("rejected"));

        log.info("run {} 已请求取消", runId);
        return true;
    }

    /** 运行结束，清掉信号（否则 Map 会随运行数无限增长）。 */
    public void finish(String runId) {
        if (runId != null) {
            signals.remove(runId);
        }
    }

    public Signal signal(String runId) {
        return signals.get(runId);
    }

    /**
     * 发起一次人工确认等待。
     *
     * @param runId  运行
     * @param callId 工具调用 ID
     * @param timeoutMs 超时（超时视为拒绝）
     * @return 决定："approve" / "reject" / "timeout"
     */
    public String awaitConfirm(String runId, String callId, long timeoutMs) {
        Signal s = signals.get(runId);
        if (s == null) {
            return "reject";
        }
        CompletableFuture<String> f = new CompletableFuture<>();
        s.pendingConfirms.put(callId, f);
        try {
            return f.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            log.info("run {} 的确认 {} 超时，按拒绝处理", runId, callId);
            return "timeout";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "reject";
        } catch (java.util.concurrent.ExecutionException e) {
            return "reject";
        } finally {
            s.pendingConfirms.remove(callId);
        }
    }

    /** 回填确认。 */
    public boolean confirm(String runId, String callId, String decision) {
        if (runId == null || callId == null) {
            return false;
        }
        Signal s = signals.get(runId);
        if (s == null) {
            return false;
        }
        CompletableFuture<String> f = s.pendingConfirms.get(callId);
        if (f == null) {
            log.debug("确认 {} 不存在或无人在等（run={}）", callId, runId);
            return false;
        }
        String d = "approve".equalsIgnoreCase(decision) ? "approve" : "reject";
        f.complete(d);
        log.info("run {} 确认 {} → {}", runId, callId, d);
        return true;
    }

    /** 当前在跑的数量，用于监控与测试。 */
    public int activeCount() {
        return signals.size();
    }
}
