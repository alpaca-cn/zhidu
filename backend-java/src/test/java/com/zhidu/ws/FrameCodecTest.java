package com.zhidu.ws;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.zhidu.ws.FrameCodec.Inbound;
import com.zhidu.ws.FrameCodec.InboundType;

/**
 * 上行帧解析：把浏览器输入当不可信数据。
 *
 * <p>测试目标只有一个：<b>任何畸形输入都不能抛异常</b>。
 * 解析器的返回值要么是有效帧，要么是 empty（丢弃），绝不能是异常——
 * 异常冒到 WebSocket 容器外会直接把连接打掉，表现是"用户聊着聊着就断线"，
 * 而且断开时日志里只有一条看不懂的堆栈。
 */
class FrameCodecTest {

    private final FrameCodec codec = new FrameCodec();

    @Nested
    @DisplayName("四种合法上行帧")
    class Valid {

        @Test
        @DisplayName("run.resume：解析 runId 与 lastSeq")
        void runResume() {
            String json = FrameCodec.inboundJson(FrameType.RUN_RESUME,
                    Map.of("runId", "r_abc", "lastSeq", 17));
            Inbound f = codec.parse(json).orElseThrow();

            assertEquals(InboundType.RUN_RESUME, f.type());
            assertEquals("r_abc", f.runId());
            assertEquals(17L, f.lastSeq());
        }

        @Test
        @DisplayName("run.cancel：只需要 runId")
        void runCancel() {
            String json = FrameCodec.inboundJson(FrameType.RUN_CANCEL,
                    Map.of("runId", "r_abc"));
            Inbound f = codec.parse(json).orElseThrow();

            assertEquals(InboundType.RUN_CANCEL, f.type());
            assertEquals("r_abc", f.runId());
        }

        @Test
        @DisplayName("confirm：解析 toolCallId 与 decision")
        void confirm() {
            String json = FrameCodec.inboundJson(FrameType.CONFIRM,
                    Map.of("runId", "r_abc", "toolCallId", "call_1", "decision", "approve"));
            Inbound f = codec.parse(json).orElseThrow();

            assertEquals(InboundType.CONFIRM, f.type());
            assertEquals("call_1", f.toolCallId());
            assertEquals("approve", f.decision());
        }

        @Test
        @DisplayName("confirm 也接受 callId 别名：前端 SDK 常这么写")
        void confirmAlias() {
            String json = FrameCodec.inboundJson(FrameType.CONFIRM,
                    Map.of("runId", "r_abc", "callId", "call_2", "decision", "reject"));
            assertEquals("call_2", codec.parse(json).orElseThrow().toolCallId());
        }

        @Test
        @DisplayName("ping：不需要任何字段")
        void ping() {
            Inbound f = codec.parse(FrameCodec.inboundJson(FrameType.PING, null)).orElseThrow();
            assertEquals(InboundType.PING, f.type());
            assertNull(f.runId());
        }
    }

    @Nested
    @DisplayName("畸形输入：全部丢弃，不抛异常")
    class Malformed {

        @Test
        @DisplayName("null / 空串 / 空白")
        void blanks() {
            assertTrue(codec.parse(null).isEmpty());
            assertTrue(codec.parse("").isEmpty());
            assertTrue(codec.parse("    ").isEmpty());
        }

        @Test
        @DisplayName("不是 JSON")
        void notJson() {
            assertTrue(codec.parse("hello").isEmpty());
            assertTrue(codec.parse("{runId: r_1}").isEmpty(), "缺引号不是合法 JSON");
            assertTrue(codec.parse("{\"type\":").isEmpty(), "截断的 JSON");
        }

        @Test
        @DisplayName("JSON 但不是对象")
        void notObject() {
            assertTrue(codec.parse("[1,2,3]").isEmpty());
            assertTrue(codec.parse("\"just a string\"").isEmpty());
            assertTrue(codec.parse("42").isEmpty());
            assertTrue(codec.parse("null").isEmpty());
        }

        @Test
        @DisplayName("缺 type 字段")
        void missingType() {
            assertTrue(codec.parse("{\"data\":{\"runId\":\"r_1\"}}").isEmpty());
            assertTrue(codec.parse("{\"type\":null}").isEmpty());
            assertTrue(codec.parse("{\"type\":\"\"}").isEmpty());
            assertTrue(codec.parse("{\"type\":\"   \"}").isEmpty());
        }

        @Test
        @DisplayName("lastSeq 是字符串数字也能解析")
        void lastSeqAsString() {
            // 前端可能从 localStorage 读出来是字符串，不该因此丢掉整个 resume 帧
            String json = "{\"type\":\"run.resume\",\"data\":{\"runId\":\"r\",\"lastSeq\":\"9\"}}";
            assertEquals(9L, codec.parse(json).orElseThrow().lastSeq());
        }

        @Test
        @DisplayName("lastSeq 是垃圾值时退回 0，而不是丢帧")
        void lastSeqGarbage() {
            String json = "{\"type\":\"run.resume\",\"data\":{\"runId\":\"r\",\"lastSeq\":\"abc\"}}";
            Inbound f = codec.parse(json).orElseThrow();
            assertEquals(0L, f.lastSeq());
            assertEquals("r", f.runId(), "runId 有效时不该因为 lastSeq 有问题就丢帧");
        }

        @Test
        @DisplayName("未知 type 返回 UNKNOWN 而不是 empty：向前兼容")
        void unknownType() {
            // 老服务连上新前端时，新帧类型应被忽略而不是断连
            Optional<Inbound> f = codec.parse("{\"type\":\"run.pause\"}");
            assertTrue(f.isPresent());
            assertEquals(InboundType.UNKNOWN, f.get().type());
        }
    }

    @Nested
    @DisplayName("字段位置的兼容性")
    class FieldPlacement {

        @Test
        @DisplayName("字段放在 data 内（标准写法）")
        void insideData() {
            String json = "{\"v\":1,\"type\":\"run.cancel\",\"data\":{\"runId\":\"r_1\"}}";
            assertEquals("r_1", codec.parse(json).orElseThrow().runId());
        }

        @Test
        @DisplayName("字段放在顶层（早期前端写法）也能解析")
        void atTopLevel() {
            String json = "{\"type\":\"run.cancel\",\"runId\":\"r_2\"}";
            assertEquals("r_2", codec.parse(json).orElseThrow().runId());
        }

        @Test
        @DisplayName("data 存在但不是对象时，回退到按顶层读")
        void dataNotObject() {
            String json = "{\"type\":\"run.cancel\",\"data\":\"oops\",\"runId\":\"r_3\"}";
            assertEquals("r_3", codec.parse(json).orElseThrow().runId());
        }

        @Test
        @DisplayName("两处都有值时优先 data")
        void dataWins() {
            String json = "{\"type\":\"run.cancel\",\"data\":{\"runId\":\"inner\"},\"runId\":\"outer\"}";
            assertEquals("inner", codec.parse(json).orElseThrow().runId());
        }
    }

    @Nested
    @DisplayName("下行帧序列化")
    class Encode {

        @Test
        @DisplayName("输出包含契约要求的全部字段")
        void envelope() {
            String json = codec.encode(WsFrame.token("r_1", 3, "你好"));
            assertTrue(json.contains("\"v\":1"));
            assertTrue(json.contains("\"runId\":\"r_1\""));
            assertTrue(json.contains("\"seq\":3"));
            assertTrue(json.contains("\"type\":\"token\""));
            assertTrue(json.contains("\"t\":\"你好\""), "中文不能被转义成 \\u 序列：" + json);
        }

        @Test
        @DisplayName("data 为 null 时输出空对象，不输出 null")
        void nullData() {
            String json = codec.encode(WsFrame.of("r_1", 1, FrameType.RUN_END, null));
            assertTrue(json.contains("\"data\":{}"), "前端统一按对象解析，null 会导致判空分支");
        }

        @Test
        @DisplayName("seq 是 long，不会因为数值大而变成科学计数法")
        void largeSeq() {
            String json = codec.encode(WsFrame.of("r_1", 1999999999L, FrameType.PING, Map.of()));
            assertTrue(json.contains("\"seq\":1999999999"), json);
            assertFalse(json.contains("E9"));
        }
    }

    @Nested
    @DisplayName("inboundJson 构造器自身")
    class Builder {

        @Test
        @DisplayName("data 传 null 产出空对象，方便测试里少写一个 Map.of()")
        void nullData() {
            String json = FrameCodec.inboundJson(FrameType.PING, null);
            assertTrue(json.contains("\"data\":{}"));
            assertTrue(codec.parse(json).isPresent());
        }

        @Test
        @DisplayName("构造出来的帧能被自己解析（往返一致）")
        void roundTrip() {
            Map<String, Object> data = new HashMap<>();
            data.put("runId", "r_x");
            data.put("lastSeq", 42);
            Inbound f = codec.parse(FrameCodec.inboundJson(FrameType.RUN_RESUME, data)).orElseThrow();
            assertEquals(InboundType.RUN_RESUME, f.type());
            assertEquals("r_x", f.runId());
            assertEquals(42L, f.lastSeq());
        }
    }
}
