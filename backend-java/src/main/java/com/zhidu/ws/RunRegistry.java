package com.zhidu.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 运行态与连接注册中心。
 *
 * <p>负责三件事：
 * <ol>
 *   <li><b>seq 分配</b>：per-run 从 1 单调递增，绝不回退</li>
 *   <li><b>帧缓冲</b>：保存最近 N 帧，支持 {@code run.resume} 补发</li>
 *   <li><b>连接管理</b>：同一 run 可能被多个标签页订阅，扇出推送</li>
 * </ol>
 *
 * <p><b>D1 待补</b>：当前缓冲在内存（单机够用）。若要多实例，
 * 换成 Redis Stream（{@code XADD run:{runId} MAXLEN 2000}），
 * 接口不变，只换实现。
 */
@Component
public class RunRegistry {

    private static final Logger log = LoggerFactory.getLogger(RunRegistry.class);
    private static final int MAX_BUFFER = 2000;

    private final ObjectMapper mapper = new ObjectMapper();

    /** runId → 该 run 已分配的 seq。 */
    private final Map<String, AtomicLong> seqMap = new ConcurrentHashMap<>();

    /** runId → 帧缓冲（用于重连补发）。 */
    private final Map<String, List<WsFrame>> bufferMap = new ConcurrentHashMap<>();

    /** runId → 订阅该 run 的会话。 */
    private final Map<String, List<WebSocketSession>> subscribers = new ConcurrentHashMap<>();

    /** 分配下一个 seq。 */
    public long nextSeq(String runId) {
        return seqMap.computeIfAbsent(runId, k -> new AtomicLong(0)).incrementAndGet();
    }

    /** 记录帧到缓冲，并推给所有订阅者。 */
    public void publish(String runId, WsFrame frame) {
        List<WsFrame> buf = bufferMap.computeIfAbsent(runId, k -> new CopyOnWriteArrayList<>());
        buf.add(frame);
        // 超出上限时丢最旧的（注意：seq 不回退，只是不再补发那么早的）
        if (buf.size() > MAX_BUFFER) {
            buf.remove(0);
        }
        broadcast(runId, frame);
    }

    /** 构造帧、分配 seq、推送给订阅者，一步到位。 */
    public WsFrame emit(String runId, String type, Map<String, Object> data) {
        WsFrame frame = WsFrame.of(runId, nextSeq(runId), type, data);
        publish(runId, frame);
        return frame;
    }

    /** 订阅一个 run。 */
    public void subscribe(String runId, WebSocketSession session) {
        // 幂等登记。
        //
        // 坑（2026-12-19 抓到的）：`afterConnectionEstablished` 里先显式调了一次
        // `subscribe(runId, session)`，紧接着 `resume(runId, 0, session)` 内部又调了一次。
        // 两次 add 之后同一个 session 在订阅表里出现两份，`broadcast` 就把它发两遍——
        // 实测一次回答的 111 个 seq 收到 222 帧，正文每句都重复：
        // "**死锁的**" 变成 "**死锁的****死锁的**"。
        //
        // 前端的 `frame.seq <= lastSeq` 去重挡不住这种重复：两条推送交错到达时
        // seq 是递增的（111,111,112,112...），第二条 111 到达时 lastSeq 已经是 111，
        // 但紧接着的 112 又抬高了 lastSeq，于是重复内容一路漏到界面上。
        //
        // 修在 subscribe 而不是改调用方：只要它是"登记成员"的语义，就必须幂等，
        // 否则每加一个新调用点就会重新踩一遍。
        List<WebSocketSession> list =
                subscribers.computeIfAbsent(runId, k -> new CopyOnWriteArrayList<>());
        if (!list.contains(session)) {
            list.add(session);
            log.debug("会话 {} 订阅 run {}", session.getId(), runId);
        }
    }

    /** 取消订阅。 */
    public void unsubscribe(String runId, WebSocketSession session) {
        List<WebSocketSession> list = subscribers.get(runId);
        if (list != null) {
            list.remove(session);
        }
    }

    /**
     * 断线重连补发。
     *
     * @param lastSeq 客户端已收到的最大 seq
     * @return 补发的帧数；若缓冲已被清空则返回 -1（调用方应回 RUN_GONE 错误）
     */
    public int resume(String runId, long lastSeq, WebSocketSession session) {
        List<WsFrame> buf = bufferMap.get(runId);
        if (buf == null) {
            return -1;
        }
        subscribe(runId, session);
        int sent = 0;
        for (WsFrame f : buf) {
            if (f.seq() > lastSeq) {
                send(session, f);
                sent++;
            }
        }
        log.info("run {} 补发 {} 帧（lastSeq={}）", runId, sent, lastSeq);
        return sent;
    }

    /** 运行结束，清理态。缓冲保留一段时间供重连，这里简单起见直接清。 */
    public void finish(String runId) {
        seqMap.remove(runId);
        bufferMap.remove(runId);
        subscribers.remove(runId);
        log.debug("run {} 已结束并清理", runId);
    }

    private void broadcast(String runId, WsFrame frame) {
        List<WebSocketSession> list = subscribers.get(runId);
        if (list == null || list.isEmpty()) {
            return;
        }
        for (WebSocketSession s : list) {
            send(s, frame);
        }
    }

    private void send(WebSocketSession session, WsFrame frame) {
        if (session == null || !session.isOpen()) {
            return;
        }
        try {
            String json = mapper.writeValueAsString(frame.toMap());
            // WebSocketSession 不是线程安全的，发送需同步
            synchronized (session) {
                session.sendMessage(new TextMessage(json));
            }
        } catch (IOException e) {
            log.warn("推送帧失败 session={}: {}", session.getId(), e.getMessage());
        }
    }
}
