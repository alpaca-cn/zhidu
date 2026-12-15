package com.zhidu.ws;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

/**
 * 运行态注册中心：seq 单调性、帧缓冲、重连补发。
 *
 * <p>契约里 {@code seq} 是"客户端去重的唯一依据"：
 * 收到 {@code seq <= lastSeq} 直接丢弃。所以一旦服务端出现
 * <b>seq 回退或重复</b>，前端会把该显示的内容静默吞掉——
 * 表现是"回答只出来一半"，而两端日志都看不出问题。
 * 这是本文件重点守着的地方。
 */
class RunRegistryTest {

    private RunRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new RunRegistry();
    }

    /** 造一个能记录收到内容的 session 桩。 */
    private WebSocketSession session(String id, List<String> sink) throws Exception {
        WebSocketSession s = mock(WebSocketSession.class);
        when(s.getId()).thenReturn(id);
        when(s.isOpen()).thenReturn(true);
        // sendMessage 是 void，用 doAnswer 收集
        org.mockito.Mockito.doAnswer(inv -> {
            TextMessage msg = inv.getArgument(0);
            sink.add(msg.getPayload());
            return null;
        }).when(s).sendMessage(any(TextMessage.class));
        return s;
    }

    @Test
    @DisplayName("seq 从 1 开始，逐次 +1，绝不回退")
    void seqStartsAtOneAndIncrements() {
        for (int i = 1; i <= 5; i++) {
            assertEquals(i, registry.nextSeq("r_1"), "第 " + i + " 次分配的 seq 应为 " + i);
        }
    }

    @Test
    @DisplayName("不同 run 的 seq 互相独立")
    void seqIsPerRun() {
        assertEquals(1, registry.nextSeq("r_1"));
        assertEquals(1, registry.nextSeq("r_2"));
        assertEquals(2, registry.nextSeq("r_1"));
        assertEquals(2, registry.nextSeq("r_2"));
    }

    @Test
    @DisplayName("并发分配 seq 不重复：这是多标签页扇出的前提")
    void seqIsThreadSafe() throws Exception {
        int threads = 8;
        int perThread = 200;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        ConcurrentLinkedQueue<Long> all = new ConcurrentLinkedQueue<>();

        for (int t = 0; t < threads; t++) {
            pool.submit(() -> {
                start.await();
                for (int i = 0; i < perThread; i++) {
                    all.add(registry.nextSeq("r_hot"));
                }
                return null;
            });
        }
        start.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));

        int total = threads * perThread;
        java.util.Set<Long> distinct = new java.util.HashSet<>(all);
        assertEquals(total, all.size());
        assertEquals(total, distinct.size(), "seq 出现重复，前端会丢内容");
        // 且恰好覆盖 1..N，中间不能跳号
        for (long i = 1; i <= total; i++) {
            assertTrue(distinct.contains(i), "seq " + i + " 没被分配，中间出现跳号");
        }
    }

    @Test
    @DisplayName("emit 同时分配 seq 并推送")
    void emitAssignsAndPublishes() throws Exception {
        List<String> received = new ArrayList<>();
        WebSocketSession s = session("s1", received);
        registry.subscribe("r_1", s);

        WsFrame f1 = registry.emit("r_1", FrameType.RUN_START, Map.of("skillId", "sk"));
        WsFrame f2 = registry.emit("r_1", FrameType.TOKEN, Map.of("t", "你"));

        assertEquals(1, f1.seq());
        assertEquals(2, f2.seq());
        assertEquals(2, received.size());
        assertTrue(received.get(0).contains("\"type\":\"run.start\""));
        assertTrue(received.get(1).contains("\"t\":\"你\""), "中文不能被转义：" + received.get(1));
    }

    @Test
    @DisplayName("一个 run 被多个标签页订阅时，每个都收到（多标签页扇出）")
    void fanOutToAllTabs() throws Exception {
        List<String> a = new ArrayList<>();
        List<String> b = new ArrayList<>();
        WebSocketSession sa = session("tabA", a);
        WebSocketSession sb = session("tabB", b);

        registry.subscribe("r_1", sa);
        registry.subscribe("r_1", sb);
        registry.emit("r_1", FrameType.TOKEN, Map.of("t", "同一个回答"));

        assertEquals(1, a.size(), "标签页 A 没收到");
        assertEquals(1, b.size(), "标签页 B 没收到");
        assertEquals(a.get(0), b.get(0), "两个标签页收到的帧内容应完全一致");
    }

    @Test
    @DisplayName("关闭的会话不推送，且不影响其他会话")
    void skipsClosedSession() throws Exception {
        List<String> ok = new ArrayList<>();
        WebSocketSession open = session("open", ok);

        WebSocketSession closed = mock(WebSocketSession.class);
        when(closed.getId()).thenReturn("closed");
        when(closed.isOpen()).thenReturn(false);

        registry.subscribe("r_1", open);
        registry.subscribe("r_1", closed);
        registry.emit("r_1", FrameType.TOKEN, Map.of("t", "x"));

        assertEquals(1, ok.size());
        verify(closed, never()).sendMessage(any());
    }

    @Test
    @DisplayName("resume 只补发 lastSeq 之后的帧，且顺带订阅")
    void resumeSendsOnlyNewer() throws Exception {
        // 先发 5 帧，此时还没有订阅者
        for (int i = 1; i <= 5; i++) {
            registry.emit("r_1", FrameType.TOKEN, Map.of("t", "第" + i + "段"));
        }

        List<String> received = new ArrayList<>();
        WebSocketSession s = session("reconnect", received);
        int sent = registry.resume("r_1", 2L, s);

        assertEquals(3, sent, "lastSeq=2，应只补发 seq 3/4/5 三帧");
        assertEquals(3, received.size());
        assertTrue(received.get(0).contains("\"seq\":3"), "补发应从 lastSeq+1 开始");
        assertTrue(received.get(2).contains("\"seq\":5"));

        // 补发之后要继续收到新帧（resume 内含 subscribe）
        registry.emit("r_1", FrameType.TOKEN, Map.of("t", "第6段"));
        assertEquals(4, received.size(), "resume 之后应保持订阅状态");
    }

    @Test
    @DisplayName("lastSeq 已经是最大时补发 0 帧，不重复推送")
    void resumeAtLatestSendsNothing() throws Exception {
        for (int i = 1; i <= 3; i++) {
            registry.emit("r_1", FrameType.TOKEN, Map.of("t", "x" + i));
        }
        List<String> received = new ArrayList<>();
        assertEquals(0, registry.resume("r_1", 3L, session("s", received)));
        assertTrue(received.isEmpty(), "重复推送会让前端两次渲染同一段回答");
    }

    @Test
    @DisplayName("run 不存在时 resume 返回 -1，调用方据此回 RUN_GONE")
    void resumeUnknownRun() throws Exception {
        List<String> received = new ArrayList<>();
        assertEquals(-1, registry.resume("r_never", 0L, session("s", received)));
        assertTrue(received.isEmpty());
    }

    @Test
    @DisplayName("lastSeq 传 0 等价于从头补发")
    void resumeFromZero() throws Exception {
        for (int i = 1; i <= 3; i++) {
            registry.emit("r_1", FrameType.CITATION, Map.of("citations", List.of()));
        }
        List<String> received = new ArrayList<>();
        assertEquals(3, registry.resume("r_1", 0L, session("s", received)));
    }

    @Test
    @DisplayName("缓冲超过上限时丢最旧的，但 seq 不回退")
    void bufferCapKeepsSeqMonotonic() throws Exception {
        // 上限 2000，发 2005 帧
        for (int i = 1; i <= 2005; i++) {
            registry.emit("r_1", FrameType.TOKEN, Map.of("i", i));
        }
        List<String> received = new ArrayList<>();
        int sent = registry.resume("r_1", 0L, session("s", received));

        assertEquals(2000, sent, "缓冲上限应为 2000 帧");
        // 最早补发的应是第 6 帧（前 5 帧被丢掉），而不是重新从 1 开始
        assertTrue(received.get(0).contains("\"seq\":6"),
                "丢最旧帧后补发起点应是 seq 6，实际：" + received.get(0));
        // 关键：seq 继续往上走，不会因为丢弃而回退
        assertEquals(2006, registry.nextSeq("r_1"));
    }

    @Test
    @DisplayName("finish 清理后 resume 返回 -1，seq 从 1 重新开始")
    void finishCleansUp() throws Exception {
        registry.emit("r_1", FrameType.TOKEN, Map.of("t", "x"));
        assertEquals(2, registry.nextSeq("r_1"));

        registry.finish("r_1");

        List<String> received = new ArrayList<>();
        assertEquals(-1, registry.resume("r_1", 0L, session("s", received)),
                "已清理的 run 不应还能补发");
        assertEquals(1, registry.nextSeq("r_1"), "清理后同 runId 重新使用应从 1 开始");
    }

    @Test
    @DisplayName("取消订阅后不再收到推送")
    void unsubscribeStopsDelivery() throws Exception {
        List<String> received = new ArrayList<>();
        WebSocketSession s = session("s", received);
        registry.subscribe("r_1", s);
        registry.emit("r_1", FrameType.TOKEN, Map.of("t", "1"));
        registry.unsubscribe("r_1", s);
        registry.emit("r_1", FrameType.TOKEN, Map.of("t", "2"));

        assertEquals(1, received.size(), "退订后仍在收到帧");
    }

    @Test
    @DisplayName("向不存在的 run 推送不抛异常（静默忽略）")
    void publishWithoutSubscriberIsNoop() {
        assertNotEquals(0, registry.emit("r_orphan", FrameType.TOKEN, Map.of("t", "x")).seq());
    }

    @Test
    @DisplayName("帧信封字段完整：v/runId/seq/ts/type/data 一个都不能少")
    void envelopeShape() throws Exception {
        List<String> received = new ArrayList<>();
        registry.subscribe("r_1", session("s", received));
        registry.emit("r_1", FrameType.RUN_END, Map.of("finishReason", "stop"));

        String json = received.get(0);
        for (String key : new String[]{"\"v\":1", "\"runId\":\"r_1\"", "\"seq\":1",
                "\"ts\":", "\"type\":\"run.end\"", "\"data\":"}) {
            assertTrue(json.contains(key), "信封缺字段 " + key + " → " + json);
        }
    }

    @Test
    @DisplayName("推送失败（IO 异常）不影响其他订阅者")
    void oneBrokenSessionDoesNotBreakOthers() throws Exception {
        WebSocketSession broken = mock(WebSocketSession.class);
        when(broken.getId()).thenReturn("broken");
        when(broken.isOpen()).thenReturn(true);
        org.mockito.Mockito.doThrow(new java.io.IOException("connection reset"))
                .when(broken).sendMessage(any(TextMessage.class));

        List<String> ok = new ArrayList<>();
        registry.subscribe("r_1", broken);
        registry.subscribe("r_1", session("ok", ok));

        registry.emit("r_1", FrameType.TOKEN, Map.of("t", "x"));

        assertEquals(1, ok.size(), "一个断开的连接不该影响其他人收消息");
    }
}
