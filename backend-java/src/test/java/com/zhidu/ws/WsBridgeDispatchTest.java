package com.zhidu.ws;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.zhidu.service.agent.AgentClient;

/**
 * SSE → WS 帧翻译的回归测试。
 *
 * <p><b>这一组测试钉死的是 4 个真实的线上 bug</b>，它们有一个共同特征：
 * <b>WS 帧数量看起来正常、前端也不报错，只是内容全空或流被静默打断</b>。
 *
 * <ol>
 *   <li>Python 的 SSE data 是<b>完整帧</b>（{v,seq,data:{t}}），
 *       直接把整帧当业务对象读 {@code t} → 所有 token 都是空串，
 *       表现为"回答完成、耗时有值、正文 0 字"。</li>
 *   <li>帧里 {@code degraded: null} → {@code Map.of} 抛 NPE，
 *       NPE 的 message 是 null，日志只有"读取 Agent 流失败: null"，
 *       流在第一个工具返回后被打断。</li>
 *   <li>Python 发 {@code run.end}，Java 只认 {@code done} →
 *       结束帧被当未知事件丢弃 → 前端永远卡在 loading。</li>
 *   <li>{@code tool.call} 的 {@code display} 可能缺失 → 同样撞 Map.of 的 null 限制。</li>
 * </ol>
 *
 * <p>做法：用 {@link RunRegistry} 的 spy 捕获每次 emit 的 (type, data)，
 * 不依赖 WebSocket 会话，也不改生产代码的可测性。
 */
class WsBridgeDispatchTest {

    private RunRegistry registry;
    private RunControl control;
    private AgentClient agentClient;
    private WsBridge bridge;

    /** 捕获到的帧（按 emit 顺序）。 */
    private final List<Map<String, Object>> emitted = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        registry = mock(RunRegistry.class);
        // 每次 emit 都记录下来，返回一个占位帧
        when(registry.emit(anyString(), anyString(), any())).thenAnswer(inv -> {
            String type = inv.getArgument(1);
            Map<String, Object> data = inv.getArgument(2);
            emitted.add(Map.of("type", type, "data", data == null ? Map.of() : data));
            return WsFrame.of(inv.getArgument(0), 0, type, data == null ? Map.of() : data);
        });

        control = new RunControl();
        agentClient = mock(AgentClient.class);
        // parseData 也要 stub：mock 默认返回 null，dispatch 会在 node.has() 上 NPE。
        // 用真实解析逻辑（就是 Jackson readTree）。
        com.fasterxml.jackson.databind.ObjectMapper mapper =
                new com.fasterxml.jackson.databind.ObjectMapper();
        when(agentClient.parseData(anyString())).thenAnswer(inv -> {
            try {
                return mapper.readTree((String) inv.getArgument(0));
            } catch (Exception e) {
                return mapper.createObjectNode();
            }
        });
        bridge = new WsBridge(registry, control, agentClient);
    }

    /** 模拟一次 streamAsk：按给定 (event, data) 顺序回调，然后返回 true。 */
    private void fakeStream(List<Object[]> events) {
        when(agentClient.streamAsk(any(), any(), any())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            var consumer = (java.util.function.BiConsumer<String, String>) inv.getArgument(1);
            for (Object[] e : events) {
                consumer.accept((String) e[0], (String) e[1]);
            }
            return true;
        });
    }

    /** 跑一次 runAsync 并等它结束（run.end 帧出现）。 */
    private List<Map<String, Object>> runAndCollect(List<Object[]> events) {
        fakeStream(events);
        bridge.runAsync("r_test", Map.of(), "qa", "Qwen");

        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            boolean ended = emitted.stream().anyMatch(f -> "run.end".equals(f.get("type")));
            if (ended) break;
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return new ArrayList<>(emitted);
    }

    private static Map<String, Object> find(List<Map<String, Object>> frames, String type) {
        return frames.stream()
                .filter(f -> type.equals(f.get("type")))
                .map(f -> castData(f.get("data")))
                .findFirst().orElse(null);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castData(Object o) {
        return (Map<String, Object>) o;
    }

    // ---------------------------------------------------------------
    // bug 1：SSE data 是完整帧，必须拆出里层的 data
    // ---------------------------------------------------------------

    @Test
    @DisplayName("token：从完整帧里取 data.t，而不是整帧当业务对象")
    void tokenIsExtractedFromFrameData() {
        String fullFrame = "{\"v\":1,\"runId\":\"r_test\",\"seq\":7,\"ts\":1,"
                + "\"type\":\"token\",\"data\":{\"t\":\"死锁\"}}";

        List<Map<String, Object>> frames = runAndCollect(List.<Object[]>of(
                new Object[]{"token", fullFrame}));

        Map<String, Object> token = find(frames, "token");
        assertNotNull(token, "应该产出一帧 token");
        assertEquals("死锁", token.get("t"),
                "token 文本必须从里层 data.t 取；取不到就会是空串（正文 0 字）");
    }

    @Test
    @DisplayName("citation：从完整帧里取 data.citations")
    void citationIsExtractedFromFrameData() {
        String fullFrame = "{\"v\":1,\"runId\":\"r_test\",\"seq\":3,\"ts\":1,"
                + "\"type\":\"citation\",\"data\":{\"citations\":[{\"id\":\"1\",\"page\":93}]}}";

        List<Map<String, Object>> frames = runAndCollect(List.<Object[]>of(
                new Object[]{"citation", fullFrame}));

        Map<String, Object> cite = find(frames, "citation");
        assertNotNull(cite, "应该产出一帧 citation");
        Object citations = cite.get("citations");
        assertNotNull(citations, "citations 不能为空");
        // 注意：这里是 Jackson 的 ArrayNode（从 JsonNode 直接透传），
        // 不是 java.util.List。用 isArray()/size() 判断。
        assertTrue(citations instanceof com.fasterxml.jackson.databind.JsonNode,
                "citations 应是 JsonNode（从 SSE 透传）");
        var arr = (com.fasterxml.jackson.databind.JsonNode) citations;
        assertTrue(arr.isArray(), "citations 应是数组");
        assertEquals(1, arr.size());
    }

    // ---------------------------------------------------------------
    // bug 2：null 字段不能进 Map.of
    // ---------------------------------------------------------------

    @Test
    @DisplayName("tool.result：degraded 为 null 时不崩，且流不被打断")
    void toolResultWithNullDegradedDoesNotCrash() {
        // 实测里 Python 发的原始帧：degraded 显式为 null
        String fullFrame = "{\"v\":1,\"runId\":\"r_test\",\"seq\":11,\"ts\":1,"
                + "\"type\":\"tool.result\",\"data\":{\"callId\":\"call_1\",\"ok\":true,"
                + "\"latencyMs\":389,\"summary\":\"命中 8 条\",\"degraded\":null}}";

        List<Map<String, Object>> frames = runAndCollect(List.<Object[]>of(
                new Object[]{"tool.result", fullFrame},
                new Object[]{"token", "{\"v\":1,\"seq\":12,\"type\":\"token\",\"data\":{\"t\":\"ok\"}}"}));

        Map<String, Object> tr = find(frames, "tool.result");
        assertNotNull(tr, "degraded=null 时也必须产出 tool.result 帧（不能 NPE 打断整条流）");
        assertEquals(true, tr.get("ok"));
        assertEquals("", tr.get("degraded"), "null 应被规整成空串");

        // 关键：流没被打断，后续 token 仍然到达
        assertNotNull(find(frames, "token"),
                "tool.result 之后的帧必须继续下发（NPE 会静默截断整条流）");
    }

    @Test
    @DisplayName("tool.call：display 缺失时不崩")
    void toolCallWithMissingDisplayDoesNotCrash() {
        String fullFrame = "{\"v\":1,\"runId\":\"r_test\",\"seq\":9,\"ts\":1,"
                + "\"type\":\"tool.call\",\"data\":{\"callId\":\"call_1\",\"name\":\"search\"}}";

        List<Map<String, Object>> frames = runAndCollect(List.<Object[]>of(
                new Object[]{"tool.call", fullFrame}));

        Map<String, Object> tc = find(frames, "tool.call");
        assertNotNull(tc, "display 缺失时也必须产出帧");
        assertEquals("search", tc.get("name"));
        assertEquals("", tc.get("display"));
    }

    // ---------------------------------------------------------------
    // bug 3：Python 发 run.end 而不是 done
    // ---------------------------------------------------------------

    @Test
    @DisplayName("run.end：必须翻译成 RUN_END 帧（只认 done 会让前端永远 loading）")
    void pythonRunEndProducesRunEndFrame() {
        String fullFrame = "{\"v\":1,\"runId\":\"r_test\",\"seq\":170,\"ts\":1,"
                + "\"type\":\"run.end\",\"data\":{\"runId\":\"r_test\",\"finishReason\":\"stop\","
                + "\"usage\":{\"in\":0,\"out\":0}}}";

        List<Map<String, Object>> frames = runAndCollect(List.<Object[]>of(
                new Object[]{"run.end", fullFrame}));

        Map<String, Object> end = find(frames, "run.end");
        assertNotNull(end, "Python 的 run.end 必须被翻译成 WS 的 run.end 帧");
        assertEquals("stop", end.get("finishReason"));
    }

    // ---------------------------------------------------------------
    // 正常路径：完整一轮
    // ---------------------------------------------------------------

    @Test
    @DisplayName("完整一轮：run.start → tool → citation → token → run.end 全部到位")
    void fullRoundTrip() {
        List<Map<String, Object>> frames = runAndCollect(List.<Object[]>of(
                new Object[]{"run.start", "{\"v\":1,\"seq\":1,\"type\":\"run.start\",\"data\":{\"model\":\"Qwen\"}}"},
                new Object[]{"tool.call", "{\"v\":1,\"seq\":2,\"type\":\"tool.call\",\"data\":{\"callId\":\"c1\",\"name\":\"search\",\"display\":\"检索\"}}"},
                new Object[]{"tool.result", "{\"v\":1,\"seq\":3,\"type\":\"tool.result\",\"data\":{\"callId\":\"c1\",\"ok\":true,\"summary\":\"命中 3 条\",\"degraded\":null}}"},
                new Object[]{"citation", "{\"v\":1,\"seq\":4,\"type\":\"citation\",\"data\":{\"citations\":[{\"id\":\"1\",\"page\":93}]}}"},
                new Object[]{"token", "{\"v\":1,\"seq\":5,\"type\":\"token\",\"data\":{\"t\":\"死锁\"}}"},
                new Object[]{"token", "{\"v\":1,\"seq\":6,\"type\":\"token\",\"data\":{\"t\":\"条件\"}}"},
                new Object[]{"run.end", "{\"v\":1,\"seq\":7,\"type\":\"run.end\",\"data\":{\"finishReason\":\"stop\"}}"}));

        List<String> types = frames.stream().map(f -> (String) f.get("type")).toList();
        assertTrue(types.contains("run.start"), "应有 run.start");
        assertTrue(types.contains("tool.call"), "应有 tool.call");
        assertTrue(types.contains("tool.result"), "应有 tool.result");
        assertTrue(types.contains("citation"), "应有 citation");
        assertTrue(types.contains("token"), "应有 token");
        assertTrue(types.contains("run.end"), "应有 run.end");

        // 引用必须先于第一个 token（契约硬要求）
        assertTrue(types.indexOf("citation") < types.indexOf("token"),
                "citation 必须先于第一个 token");

        // token 拼接起来应是完整文本
        String joined = frames.stream()
                .filter(f -> "token".equals(f.get("type")))
                .map(f -> String.valueOf(castData(f.get("data")).get("t")))
                .reduce("", String::concat);
        assertEquals("死锁条件", joined, "两个 token 应能拼成完整文本");
    }

    @Test
    @DisplayName("error 帧：保留 code / message / retriable")
    void errorFrameIsPreserved() {
        String fullFrame = "{\"v\":1,\"runId\":\"r_test\",\"seq\":20,\"ts\":1,"
                + "\"type\":\"error\",\"data\":{\"code\":\"MAX_TURNS\",\"message\":\"工具调用超过 6 轮\","
                + "\"retriable\":false}}";

        List<Map<String, Object>> frames = runAndCollect(List.<Object[]>of(
                new Object[]{"error", fullFrame}));

        Map<String, Object> err = find(frames, "error");
        assertNotNull(err, "应产出 error 帧");
        assertEquals("MAX_TURNS", err.get("code"));
        assertFalse((Boolean) err.get("retriable"), "MAX_TURNS 不可重试");
    }
}
