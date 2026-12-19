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
      /** runId → 发起者 userId（用于 run.end 时扣额度）。 */
      private final Map<String, Long> runOwners = new java.util.concurrent.ConcurrentHashMap<>();
      /** 额度记账（可选注入：测试环境没有 Spring 时为 null）。 */
      private com.zhidu.service.wallet.WalletService wallet;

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

      @org.springframework.beans.factory.annotation.Autowired(required = false)
      public void setWallet(com.zhidu.service.wallet.WalletService wallet) {
          this.wallet = wallet;
      }

      /** 登记发起者，供 run.end 时扣额度。 */
      public void bindOwner(String runId, Long userId) {
          if (runId != null && userId != null) {
              runOwners.put(runId, userId);
          }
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
                  runOwners.remove(runId);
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

        // Python 的 SSE data 是**完整帧**：{v, runId, seq, ts, type, data:{...}}。
        // 业务字段（t / citations / callId …）在里层的 data 里。
        //
        // 踩过的坑：这里原本直接把整帧当业务对象读 node.get("t")，
        // 永远读不到（顶层没有 t），于是所有 token 都是空字符串、
        // 引用也是空的——但 WS 帧数量看起来完全正常（392 帧），
        // 只是每帧内容都是空的。表现为"回答完成、耗时有值、正文 0 字"。
        if (node.has("data") && node.get("data").isObject()) {
            node = node.get("data");
        }

        switch (event) {
            case "run.start" -> {
                // Python 侧也会发 run.start（带 model / toolsAvailable）。
                // WsBridge 自己在开跑前已经发过一帧 RUN_START（带 skillId/model），
                // 所以这里不重复下发——但**不能让它掉进 default 打"未知事件"**，
                // 否则日志会误导排查方向（看起来像协议不匹配）。
                log.debug("run {} Python 侧 run.start: model={} tools={}",
                        runId, text(node, "model"), node.has("toolsAvailable")
                                ? node.get("toolsAvailable").size() : 0);
            }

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
                    "callId", textOrEmpty(node, "callId"),
                    "name", textOrEmpty(node, "name"),
                    "args", node.has("args") ? node.get("args") : java.util.Map.of(),
                    "display", textOrEmpty(node, "display")));

            case "tool.result" -> registry.emit(runId, FrameType.TOOL_RESULT, Map.of(
                    "callId", textOrEmpty(node, "callId"),
                    "ok", node.has("ok") && node.get("ok").asBoolean(),
                    "latencyMs", node.has("latencyMs") ? node.get("latencyMs").asLong() : 0L,
                    "summary", textOrEmpty(node, "summary"),
                    // degraded 可能是 null（没有降级时 Python 会显式发 null）。
                    // Map.of 不接受 null 值——直接放 null 会抛 NPE，
                    // 而 NPE 的 getMessage() 是 null，日志只会打"读取 Agent 流失败: null"，
                    // 完全看不出是这里。实测这会把整条流打断在第一个工具返回之后。
                    "degraded", textOrEmpty(node, "degraded")));

            case "confirm.required" -> {
                // 先下发帧，然后阻塞等前端的 confirm 上行帧
                String callId = textOrEmpty(node, "callId");
                registry.emit(runId, FrameType.CONFIRM_REQUIRED, Map.of(
                        "callId", callId,
                        "name", textOrEmpty(node, "name"),
                        "args", node.has("args") ? node.get("args") : java.util.Map.of(),
                        "risk", textOrEmpty(node, "risk")));

                String decision = control.awaitConfirm(runId, callId, 120_000L);
                log.info("run {} 工具确认 {} → {}", runId, callId, decision);
                // 把决定回填给 Python（如果它支持）
                // 注意：这里不做同步 HTTP 回调，因为 Agent 侧可能在等
                // 同一个 confirm 接口；实际由 AgentClient 的 confirm 方法处理
            }

              case "done", "run.end" -> {
                  // Python 侧 M3 重构后发的是 run.end（不是 done）。
                  // 只认 done 的话：run.end 掉进 default 被忽略 →
                  // 前端永远收不到 run.end 帧 → 一直卡在"正在组织答案"。
                  Object usage = node.has("usage") ? node.get("usage") : java.util.Map.of();
                  chargeUsage(runId, usage);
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

      /** 按 run.end 的 usage 扣发起者的 LLM 额度（失败不影响主流程）。 */
      private void chargeUsage(String runId, Object usage) {
          if (wallet == null || !(usage instanceof Map<?, ?> m)) {
              return;
          }
          Long uid = runOwners.remove(runId);
          if (uid == null) {
              return;
          }
          try {
              long in = toLong(m.get("in"));
              long out = toLong(m.get("out"));
              if (in + out > 0) {
                  wallet.chargeLlmUsage(uid, in, out);
              }
          } catch (Exception e) {
              log.debug("run {} 记账跳过: {}", runId, e.getMessage());
          }
      }

      private static long toLong(Object v) {
          if (v instanceof Number n) {
              return n.longValue();
          }
          try {
              return Long.parseLong(String.valueOf(v));
          } catch (Exception e) {
              return 0;
          }
      }

    /**
     * 取文本字段，缺失或 null 时返回空串。
     *
     * <p><b>为什么不能用 {@link #text}</b>：它的返回值会直接放进
     * {@code Map.of(...)}，而 {@code Map.of} <b>不接受 null 值</b>——
     * 一旦 Python 帧里某个字段是 null（例如没有降级时的 {@code degraded}），
     * 就抛 NPE。NPE 的 message 是 null，日志只剩
     * "读取 Agent 流失败: null"，极难定位。
     *
     * <p>所以凡是喂给 {@code Map.of} 的字段，一律走这个方法。
     */
    private static String textOrEmpty(JsonNode node, String field) {
        String v = text(node, field);
        return v == null ? "" : v;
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
