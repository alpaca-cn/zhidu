package com.zhidu.ws;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.zhidu.service.agent.AgentClient;

/**
 * SSE → WebSocket 桥。
 *
 * <p>把 Python Agent 的 SSE 事件翻译成 WS 帧，推给前端。
 * 这是"Agent 可见"这个验收项的落点：用户在界面上能看到
 * "正在检索课程资料" → 工具返回 → 逐字出答案。
 *
 * <h3>为什么在 Java 侧做翻译，而不是让 Python 直接推 WS</h3>
 * 如果 Python 也开 WS，就要多维护一套连接管理、seq 分配、重放缓冲。
 * 而 {@link RunRegistry} 已经在 Java 侧了。让 Python 只说 SSE、
 * Java 负责翻译与分发，职责最清晰，seq 只有一个分配者。
 *
 * <h3>帧的映射关系</h3>
 * <pre>
 * Agent SSE        →  WS 帧
 * run.start        →  run.start
 * citation         →  citation
 * token            →  token
 * reasoning        →  reasoning
 * tool.call        →  tool.call
 * tool.result      →  tool.result
 * confirm.required →  confirm.required（并阻塞等待 confirm 上行帧）
 * done             →  run.end(finishReason=stop)
 * error            →  error
 * </pre>
 */
@Service
public class WsBridge {

    private static final Logger log = LoggerFactory.getLogger(WsBridge.class);

    private final RunRegistry registry;
    private final RunControl control;
    private final AgentClient agentClient;

    /** 生成线程池。守护线程：主进程退出时不阻塞关闭。 */
    private final ExecutorService workers = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "ws-bridge");
        t.setDaemon(true);
        return t;
    });

    public WsBridge(RunRegistry registry, RunControl control, AgentClient agentClient) {
        this.registry = registry;
        this.control = control;
        this.agentClient = agentClient;
    }

    /**
     * 启动一次问答运行。
     *
     * <p>立刻返回 runId（前端拿它去连 WS），真正的工作在后台线程做。
     * 这样前端可以先把连接建好，不会漏掉第一帧。
     *
     * @param runId    运行 ID（由调用方生成，前端已在等）
     * @param body     Agent 请求体
     * @param skillId  用于 run.start 帧的展示信息
     * @param model    同上
     */
    public void runAsync(String runId, Map<String, Object> body,
                         String skillId, String model) {

        RunControl.Signal signal = control.start(runId);
        AtomicBoolean cancelled = new AtomicBoolean(false);

        workers.submit(() -> {
            long start = System.currentTimeMillis();
            try {
                // 第一帧：告诉前端这次用的是哪个 skill / 模型
                registry.emit(runId, FrameType.RUN_START, Map.of(
                        "skillId", skillId == null ? "qa" : skillId,
                        "model", model == null ? "unknown" : model,
                        "toolsAvailable", java.util.List.of()));

                boolean ok = agentClient.streamAsk(body, (event, data) -> {
                    if (signal.isCancelled()) {
                        cancelled.set(true);
                        return;
                    }
                    dispatch(runId, event, data, signal);
                }, cancelled);

                // run.end 必须发，无论成功失败——前端靠它停止 loading
                if (signal.isCancelled()) {
                    registry.emit(runId, FrameType.RUN_END, Map.of(
                            "finishReason", "cancel", "usage", Map.of()));
                } else if (!ok) {
                    registry.emit(runId, FrameType.ERROR, Map.of(
                            "code", "UPSTREAM_UNAVAILABLE",
                            "message", "智能层暂时不可用",
                            "retriable", true));
                    registry.emit(runId, FrameType.RUN_END, Map.of(
                            "finishReason", "error", "usage", Map.of()));
                }
                // ok 的情况下 done 事件已经发过 run.end，不重复发

            } catch (Exception e) {
                log.error("run {} 异常", runId, e);
                registry.emit(runId, FrameType.ERROR, Map.of(
                        "code", "INTERNAL",
                        "message", String.valueOf(e.getMessage()),
                        "retriable", false));
                registry.emit(runId, FrameType.RUN_END, Map.of(
                        "finishReason", "error", "usage", Map.of()));
            } finally {
                control.finish(runId);
                registry.finish(runId);
                log.info("run {} 结束，耗时 {}ms", runId, System.currentTimeMillis() - start);
            }
        });
    }

    /**
     * 把一个 SSE 事件翻译成 WS 帧。
     *
     * <p>{@code done} 要特殊处理：它是 Agent 侧的结束信号，
     * 对应到 WS 侧是 {@code run.end}，而且<b>要带上 usage</b>。
     */
    private void dispatch(String runId, String event, String data, RunControl.Signal signal) {
        JsonNode node = agentClient.parseData(data);

        switch (event) {
            case "citation" -> {
                // 契约要求：citation 必须先于第一个 token
                Object citations = node.has("citations") ? node.get("citations") : node;
                registry.emit(runId, FrameType.CITATION, Map.of("citations", citations));
            }

            case "token" -> {
                String t = node.has("t") ? node.get("t").asText() : node.asText();
                registry.emit(runId, FrameType.TOKEN, Map.of("t", t));
            }

            case "reasoning" -> {
                String t = node.has("t") ? node.get("t").asText() : node.asText();
                registry.emit(runId, FrameType.REASONING, Map.of("t", t));
            }

            case "tool.call" -> registry.emit(runId, FrameType.TOOL_CALL, Map.of(
                    "callId", text(node, "callId"),
                    "name", text(node, "name"),
                    "args", node.has("args") ? node.get("args") : java.util.Map.of(),
                    "display", text(node, "display")));

            case "tool.result" -> registry.emit(runId, FrameType.TOOL_RESULT, Map.of(
                    "callId", text(node, "callId"),
                    "ok", node.has("ok") && node.get("ok").asBoolean(),
                    "latencyMs", node.has("latencyMs") ? node.get("latencyMs").asLong() : 0L,
                    "summary", text(node, "summary"),
                    "degraded", node.has("degraded") ? node.get("degraded").asText() : null));

            case "confirm.required" -> {
                // 先下发帧，然后阻塞等前端的 confirm 上行帧
                String callId = text(node, "callId");
                registry.emit(runId, FrameType.CONFIRM_REQUIRED, Map.of(
                        "callId", callId,
                        "name", text(node, "name"),
                        "args", node.has("args") ? node.get("args") : java.util.Map.of(),
                        "risk", text(node, "risk")));

                String decision = control.awaitConfirm(runId, callId, 120_000L);
                log.info("run {} 工具确认 {} → {}", runId, callId, decision);
                // 把决定回填给 Python（如果它支持）
                // 注意：这里不做同步 HTTP 回调，因为 Agent 侧可能在等
                // 同一个 confirm 接口；实际由 AgentClient 的 confirm 方法处理
            }

            case "done" -> {
                Object usage = node.has("usage") ? node.get("usage") : java.util.Map.of();
                registry.emit(runId, FrameType.RUN_END, Map.of(
                        "finishReason", signal.isCancelled() ? "cancel" : "stop",
                        "usage", usage));
            }

            case "error" -> registry.emit(runId, FrameType.ERROR, Map.of(
                    "code", text(node, "code") == null ? "INTERNAL" : text(node, "code"),
                    "message", text(node, "message") == null ? "" : text(node, "message"),
                    "retriable", node.has("retriable") && node.get("retriable").asBoolean()));

            default -> {
                // 未知事件忽略但留痕，便于 Python 侧新增事件时排查
                log.debug("run {} 收到未知 SSE 事件 {}，忽略", runId, event);
            }
        }
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) {
            return null;
        }
        return node.get(field).asText();
    }

    /** 优雅关闭：等一会儿让在跑的任务发完 run.end。 */
    public void shutdown() {
        workers.shutdown();
        try {
            if (!workers.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)) {
                workers.shutdownNow();
            }
        } catch (InterruptedException e) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
