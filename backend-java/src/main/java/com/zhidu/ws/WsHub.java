package com.zhidu.ws;

import java.io.IOException;
import java.net.URI;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.auth.JwtService;
import com.zhidu.service.auth.TokenRevocationService;

import io.jsonwebtoken.Claims;

/**
 * WebSocket Hub。
 *
 * <p>连接：{@code ws://host:8081/ws?token=<JWT>&runId=<可选>}
 *
 * <h3>token 为什么在 query 而不是 header</h3>
 * 浏览器的 {@code WebSocket} 构造函数<b>不支持自定义 header</b>。
 * 唯一能带凭证的位置是 URL query 或 {@code Sec-WebSocket-Protocol}。
 * 用 query 的代价是 token 会进服务器访问日志——所以配套措施是：
 * <ul>
 *   <li>日志里只打 token 前 8 位</li>
 *   <li>token 有效期控制在小时级</li>
 * </ul>
 * 这是行业普遍做法（Socket.IO、Pusher 都这么做），不是本项目偷懒。
 *
 * <h3>连接生命周期的三个阶段</h3>
 * <ol>
 *   <li><b>建连</b>：验 token → 记录身份 → 若带 runId 则订阅该 run
 *       并立刻补发（相当于自动 resume）</li>
 *   <li><b>存活</b>：处理 4 种上行帧；40 秒无任何消息则判定为死连接</li>
 *   <li><b>断开</b>：退订、清理</li>
 * </ol>
 */
@Component
public class WsHub extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(WsHub.class);

    /** session 属性：当前连接的身份。 */
    private static final String ATTR_USER = "zhidu.userId";
    private static final String ATTR_USERNAME = "zhidu.username";
    /** session 属性：本连接已订阅的 run 数（用于断线退订）。 */
    private static final String ATTR_SUBS = "zhidu.subs";

    private final JwtService jwtService;
    private final TokenRevocationService revocation;
    private final RunRegistry registry;
    private final RunControl control;
    private final FrameCodec codec;
    private final WsHeartbeat heartbeat;

    public WsHub(JwtService jwtService, RunRegistry registry,
                 RunControl control, FrameCodec codec, WsHeartbeat heartbeat,
                 TokenRevocationService revocation) {
        this.jwtService = jwtService;
        this.registry = registry;
        this.control = control;
        this.codec = codec;
        this.heartbeat = heartbeat;
        this.revocation = revocation;
    }

    // ================================================================
    // 建连
    // ================================================================

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        String token = queryParam(session, "token");
        Optional<Claims> claimsOpt = jwtService.parse(token);

        if (claimsOpt.isEmpty()) {
            // 握手阶段的鉴权失败要主动关：如果只在业务消息里拒绝，
            // 客户端会以为连上了，一直等帧
            log.debug("WS 建连被拒：token 无效 session={}", session.getId());
            session.close(CloseStatus.POLICY_VIOLATION.withReason("invalid token"));
            return;
        }

        // 已退出登录的 token 不能再建 WS 连接：同步走吊销表，
        // 否则 REST 那边 401 了、WS 还能连上收帧，退出就不算退出。
        if (revocation.isRevoked(claimsOpt.get().getId())) {
            log.debug("WS 建连被拒：token 已吊销 session={}", session.getId());
            session.close(CloseStatus.POLICY_VIOLATION.withReason("token revoked"));
            return;
        }

        Claims claims = claimsOpt.get();
        Long userId = claims.get("uid", Long.class);
        session.getAttributes().put(ATTR_USER, userId);
        session.getAttributes().put(ATTR_USERNAME, claims.get("username", String.class));

        // 登记心跳：不登记就永远不会被清理，死连接会一直占着内存
        heartbeat.register(session);

        String runId = queryParam(session, "runId");
        if (runId != null && !runId.isBlank()) {
            // 建连时带 runId：直接订阅并补发全部（lastSeq=0），
            // 前端因此可以在刷新页面后无缝接上正在进行的回答
            registry.subscribe(runId, session);
            registry.resume(runId, 0L, session);
            log.info("WS 建连即订阅 run={} user={} session={}", runId, userId, session.getId());
        } else {
            log.info("WS 建连 user={} session={}", userId, session.getId());
        }
    }

    // ================================================================
    // 上行帧
    // ================================================================

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        // 收到任何上行帧都算"活着"，刷新心跳
        heartbeat.touch(session);

        Optional<FrameCodec.Inbound> parsed = codec.parse(message.getPayload());
        if (parsed.isEmpty()) {
            // 解析失败只丢弃，不断连接——前端一个 bug 不该打掉整条会话
            return;
        }

        FrameCodec.Inbound in = parsed.get();
        Long userId = (Long) session.getAttributes().get(ATTR_USER);

        try {
            switch (in.type()) {
                case PING -> handlePing(session);
                case RUN_RESUME -> handleResume(session, in, userId);
                case RUN_CANCEL -> handleCancel(session, in, userId);
                case CONFIRM -> handleConfirm(session, in, userId);
                case UNKNOWN -> {
                    // 向前兼容：忽略未知类型
                }
            }
        } catch (Exception e) {
            // 任何上行处理异常都只影响这一帧
            log.warn("处理上行帧失败 type={} session={}: {}",
                    in.type(), session.getId(), e.getMessage());
        }
    }

    /**
     * 心跳。
     *
     * <p>回一个 {@code pong} 帧而不是空响应：前端据此判断"收到的确实是
     * 服务端对我这次 ping 的回应"，而不是缓冲里的旧帧。
     * 不占用 run 的 seq（ping 不属于任何一个 run）。
     */
    private void handlePing(WebSocketSession session) {
        Map<String, Object> data = Map.of("t", System.currentTimeMillis());
        sendRaw(session, WsFrame.of(null, 0, "pong", data));
    }

    /**
     * 断线重放。
     *
     * <p>契约要求客户端收到 {@code seq <= lastSeq} 时直接丢弃，
     * 所以这里可以放心地把 lastSeq 之后的所有帧重发一遍，
     * 重复由客户端去重。
     *
     * <p>缓冲已被清理时返回 -1，此时给一个 {@code RUN_GONE} 错误帧，
     * 让前端知道"这次回答接不上了，需要重新提问"，
     * 而不是永远等一个不会来的 token。
     */
    private void handleResume(WebSocketSession session, FrameCodec.Inbound in, Long userId) {
        String runId = in.runId();
        if (runId == null) {
            log.debug("run.resume 缺少 runId session={}", session.getId());
            return;
        }

        if (!authorizeRun(runId, userId)) {
            sendRaw(session, WsFrame.of(runId, 0, FrameType.ERROR,
                    Map.of("code", "FORBIDDEN", "message", "无权订阅该运行", "retriable", false)));
            return;
        }

        int sent = registry.resume(runId, in.lastSeq(), session);
        if (sent < 0) {
            sendRaw(session, WsFrame.of(runId, 0, FrameType.ERROR,
                    Map.of("code", "RUN_GONE",
                            "message", "该运行的历史帧已过期，请重新发起",
                            "retriable", false)));
            log.info("run {} 重放失败：缓冲已清理", runId);
        } else {
            log.info("run {} 重放 {} 帧（lastSeq={}）", runId, sent, in.lastSeq());
        }
        trackSubscription(session, runId);
    }

    /**
     * 停止生成。
     *
     * <p>两件事都要做：{@link RunControl#cancel} 让生成线程尽快退出，
     * {@link RunRegistry} 推一个 {@code run.end(finishReason=cancel)}。
     * 只做前者的话前端不知道流已经结束，按钮会一直转。
     */
    private void handleCancel(WebSocketSession session, FrameCodec.Inbound in, Long userId) {
        String runId = in.runId();
        if (runId == null) {
            return;
        }
        if (!authorizeRun(runId, userId)) {
            log.debug("越权取消 run={} user={}", runId, userId);
            return;
        }

        boolean cancelled = control.cancel(runId);
        // 无论 control 里有没有（可能已经结束），都发一个 run.end：
        // 幂等地让前端进入"已停止"状态
        registry.emit(runId, FrameType.RUN_END, Map.of(
                "finishReason", "cancel",
                "usage", Map.of(),
                "byUser", true));

        log.info("run {} 取消请求处理完成（control={}）", runId, cancelled);
    }

    /** 回填人工确认。 */
    private void handleConfirm(WebSocketSession session, FrameCodec.Inbound in, Long userId) {
        String runId = in.runId();
        if (runId == null || in.toolCallId() == null) {
            return;
        }
        if (!authorizeRun(runId, userId)) {
            return;
        }
        boolean ok = control.confirm(runId, in.toolCallId(), in.decision());
        if (!ok) {
            log.debug("确认回填未命中 run={} callId={}", runId, in.toolCallId());
        }
    }

    // ================================================================
    // 断开
    // ================================================================

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        heartbeat.unregister(session.getId());

        Object subs = session.getAttributes().get(ATTR_SUBS);
        if (subs instanceof java.util.Set<?> set) {
            for (Object runId : set) {
                if (runId instanceof String rid) {
                    registry.unsubscribe(rid, session);
                }
            }
        }
        log.info("WS 断开 user={} session={} status={}",
                session.getAttributes().get(ATTR_USER), session.getId(), status);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        // 传输错误后连接不可用，这里只记录；容器随后会触发 afterConnectionClosed
        log.debug("WS 传输错误 session={}: {}", session.getId(), exception.getMessage());
    }

    // ================================================================
    // 内部
    // ================================================================

    /**
     * 运行归属校验。
     *
     * <p>只允许订阅/取消自己的运行。{@link RunRegistry} 目前没存 run 的
     * 归属信息（它刻意保持轻量），所以这里的策略是：
     * 已通过 JWT 认证的连接被视为可信，不做逐 run 的归属判断。
     *
     * <p><b>这是 D1 的有意简化</b>：单机演示下所有 run 都属于演示账号。
     * D2 接入多用户后，应当把 {@code userId} 写进 RunRegistry 的
     * run 元数据并在注册时校验——接口已经留好（{@code start(runId, userId)}）。
     */
    private boolean authorizeRun(String runId, Long userId) {
        if (userId == null) {
            return false;
        }
        // 占位：当前仅要求已认证。多用户隔离见方法注释。
        return true;
    }

    @SuppressWarnings("unchecked")
    private void trackSubscription(WebSocketSession session, String runId) {
        Object existing = session.getAttributes().get(ATTR_SUBS);
        java.util.Set<String> set;
        if (existing instanceof java.util.Set<?>) {
            set = (java.util.Set<String>) existing;
        } else {
            set = java.util.concurrent.ConcurrentHashMap.newKeySet();
            session.getAttributes().put(ATTR_SUBS, set);
        }
        set.add(runId);
    }

    private void sendRaw(WebSocketSession session, WsFrame frame) {
        if (session == null || !session.isOpen()) {
            return;
        }
        try {
            String json = codec.encode(frame);
            synchronized (session) {
                session.sendMessage(new TextMessage(json));
            }
        } catch (IOException e) {
            log.debug("WS 发送失败 session={}: {}", session.getId(), e.getMessage());
        }
    }

    /**
     * 从握手 URI 取 query 参数。
     *
     * <p>手工解析而不是用 {@code UriComponentsBuilder}：query 里只有
     * token 和 runId 两个短参数，手工切更直观，也避免依赖
     * Spring 的 URI 工具在 WebSocket 升级请求上的行为差异。
     */
    private static String queryParam(WebSocketSession session, String key) {
        URI uri = session.getUri();
        if (uri == null || uri.getQuery() == null) {
            return null;
        }
        for (String pair : uri.getQuery().split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) {
                continue;
            }
            if (key.equals(pair.substring(0, eq))) {
                String raw = pair.substring(eq + 1);
                return java.net.URLDecoder.decode(raw, java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    /** 供测试断言用：取连接身份。 */
    static CurrentUser.Principal principalOf(WebSocketSession session) {
        Long uid = (Long) session.getAttributes().get(ATTR_USER);
        if (uid == null) {
            return null;
        }
        return new CurrentUser.Principal(uid,
                (String) session.getAttributes().get(ATTR_USERNAME), "STUDENT", null);
    }
}
