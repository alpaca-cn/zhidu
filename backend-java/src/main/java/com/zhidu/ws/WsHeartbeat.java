package com.zhidu.ws;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketSession;

/**
 * 连接心跳与死连接清理。
 *
 * <h3>为什么需要主动清理</h3>
 * TCP 连接在客户端断电、拔网线、笔记本合盖这些情况下不会立刻断。
 * 服务端看到的仍是"已连接"，帧继续往一个黑洞里发。
 * 结果是：
 * <ul>
 *   <li>{@link RunRegistry} 的 subscribers 列表里堆满死连接</li>
 *   <li>每次扇出都要遍历它们，越跑越慢</li>
 *   <li>2C4G 的机器上，几百个死连接就足以让 JVM 内存吃紧</li>
 * </ul>
 *
 * <p>所以每 25 秒扫一遍：超过 60 秒没收到任何上行帧（包括 ping）的，
 * 判定为死连接并关闭。关闭动作会触发 {@code afterConnectionClosed}，
 * 由 WsHub 完成退订。
 *
 * <h3>为什么阈值是 60 秒</h3>
 * 前端 30 秒发一次 ping，给两次机会。如果客户端真的卡了 60 秒，
 * 用户体感上已经在"连接已断开"的状态，主动关掉让他重连反而更好。
 */
@Component
public class WsHeartbeat {

    private static final Logger log = LoggerFactory.getLogger(WsHeartbeat.class);

    /** 超过这个毫秒数没有活动就判定为死连接。 */
    private static final long IDLE_TIMEOUT_MS = 60_000L;

    /** sessionId → 最后活动时间。 */
    private final Map<String, Long> lastSeen = new ConcurrentHashMap<>();

    /** sessionId → session（关闭时需要）。 */
    private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();

    /** 连接建立时登记。 */
    public void register(WebSocketSession session) {
        if (session == null) {
            return;
        }
        sessions.put(session.getId(), session);
        lastSeen.put(session.getId(), System.currentTimeMillis());
    }

    /** 收到任何上行帧时刷新。 */
    public void touch(WebSocketSession session) {
        if (session != null) {
            lastSeen.put(session.getId(), System.currentTimeMillis());
        }
    }

    /** 连接关闭时移除。 */
    public void unregister(String sessionId) {
        sessions.remove(sessionId);
        lastSeen.remove(sessionId);
    }

    /**
     * 每 25 秒清理一次。
     *
     * <p>用 {@code fixedDelay} 而不是 {@code fixedRate}：如果某次清理因为
     * 关闭连接而变慢，{@code fixedRate} 会积压出连续执行，
     * {@code fixedDelay} 保证两次之间有间隔。
     */
    @Scheduled(fixedDelay = 25_000L, initialDelay = 25_000L)
    public void sweep() {
        long now = System.currentTimeMillis();
        List<String> dead = new ArrayList<>();

        for (Map.Entry<String, Long> e : lastSeen.entrySet()) {
            if (now - e.getValue() > IDLE_TIMEOUT_MS) {
                dead.add(e.getKey());
            }
        }
        if (dead.isEmpty()) {
            return;
        }

        for (String id : dead) {
            WebSocketSession s = sessions.get(id);
            try {
                if (s != null && s.isOpen()) {
                    s.close(org.springframework.web.socket.CloseStatus.SESSION_NOT_RELIABLE);
                }
            } catch (Exception ex) {
                log.debug("关闭死连接失败 session={}: {}", id, ex.getMessage());
            } finally {
                unregister(id);
            }
        }
        log.info("心跳清理：关闭 {} 个空闲连接，存活 {}", dead.size(), sessions.size());
    }

    /** 当前登记连接数（监控与测试用）。 */
    public int activeSessions() {
        return sessions.size();
    }
}
