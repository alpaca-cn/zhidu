package com.zhidu.ws;

import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 上行帧解析（客户端 → 服务端，4 种）。
 *
 * <p>上行帧来自浏览器，<b>必须当作不可信输入</b>：可能字段缺失、
 * 类型不对、runId 是别人的、JSON 根本不合语法。任何一条解析失败
 * 都只能丢弃这一帧，不能断开连接也不能让异常冒到容器外——
 * 否则一个手滑的前端就能把整条连接打掉。
 *
 * <p>解析结果用 {@link Inbound} 表达，{@code type} 用枚举而不是字符串：
 * 拼错 {@code "run.cancel"} 在字符串方案下是静默不生效，
 * 枚举方案下编译期就报错。
 */
@Component
public class FrameCodec {

    private static final Logger log = LoggerFactory.getLogger(FrameCodec.class);

    private final ObjectMapper mapper = new ObjectMapper();

    /** 上行帧类型。 */
    public enum InboundType {
        /** 重连补发：{@code {runId, lastSeq}} */
        RUN_RESUME,
        /** 停止生成：{@code {runId}} */
        RUN_CANCEL,
        /** 回填人工确认：{@code {runId, toolCallId, decision}} */
        CONFIRM,
        /** 心跳：{@code {}} */
        PING,
        /** 未知类型（向前兼容：忽略而不是报错） */
        UNKNOWN
    }

    /**
     * 解析后的上行帧。
     *
     * @param type      类型
     * @param runId     运行 ID（ping 时为空）
     * @param lastSeq   重连时的最后序号
     * @param toolCallId 确认时对应的工具调用
     * @param decision  确认决定（approve / reject）
     * @param raw       原始 JSON（便于日志与扩展）
     */
    public record Inbound(InboundType type, String runId, long lastSeq,
                          String toolCallId, String decision, JsonNode raw) {
    }

    /**
     * 解析一条文本消息。
     *
     * @return 解析结果；无法解析时返回 {@link Optional#empty()}，调用方直接忽略
     */
    public Optional<Inbound> parse(String text) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }

        JsonNode root;
        try {
            root = mapper.readTree(text);
        } catch (Exception e) {
            log.debug("上行帧不是合法 JSON，丢弃: {}", abbreviate(text));
            return Optional.empty();
        }

        if (!root.isObject()) {
            log.debug("上行帧不是对象，丢弃: {}", abbreviate(text));
            return Optional.empty();
        }

        String type = text(root, "type");
        if (type == null) {
            log.debug("上行帧缺少 type，丢弃");
            return Optional.empty();
        }

        // data 里的字段优先；也兼容把字段直接放在顶层（早期前端写法）
        JsonNode data = root.has("data") && root.get("data").isObject()
                ? root.get("data")
                : root;

        return switch (type) {
            case FrameType.RUN_RESUME -> Optional.of(new Inbound(
                    InboundType.RUN_RESUME,
                    firstNonNull(text(data, "runId"), text(root, "runId")),
                    longOf(data, "lastSeq"),
                    null, null, root));

            case FrameType.RUN_CANCEL -> Optional.of(new Inbound(
                    InboundType.RUN_CANCEL,
                    firstNonNull(text(data, "runId"), text(root, "runId")),
                    0, null, null, root));

            case FrameType.CONFIRM -> Optional.of(new Inbound(
                    InboundType.CONFIRM,
                    firstNonNull(text(data, "runId"), text(root, "runId")),
                    0,
                    firstNonNull(text(data, "toolCallId"), text(data, "callId")),
                    text(data, "decision"),
                    root));

            case FrameType.PING -> Optional.of(new Inbound(
                    InboundType.PING, null, 0, null, null, root));

            default -> {
                // 未知类型必须忽略（向前兼容），但要留痕便于排查
                log.debug("未知上行帧类型 {}，忽略", type);
                yield Optional.of(new Inbound(InboundType.UNKNOWN, null, 0, null, null, root));
            }
        };
    }

    /** 序列化下行帧为 JSON 文本。 */
    public String encode(WsFrame frame) {
        try {
            return mapper.writeValueAsString(frame.toMap());
        } catch (Exception e) {
            // 理论上不会失败（Map + 基本类型），兜底给一个 error 帧而不是抛
            log.error("下行帧序列化失败 type={}", frame.type(), e);
            return "{\"v\":1,\"seq\":" + frame.seq()
                    + ",\"type\":\"error\",\"data\":{\"code\":\"INTERNAL\","
                    + "\"message\":\"frame encode failed\",\"retriable\":false}}";
        }
    }

    /** 构造上行帧的文本（测试与脚本用）。 */
    public static String inboundJson(String type, Map<String, Object> data) {
        try {
            Map<String, Object> root = new java.util.LinkedHashMap<>();
            root.put("v", 1);
            root.put("type", type);
            root.put("data", data == null ? Map.of() : data);
            return new ObjectMapper().writeValueAsString(root);
        } catch (Exception e) {
            throw new IllegalStateException("构造上行帧失败", e);
        }
    }

    // ---- 小工具 ----

    private static String text(JsonNode node, String field) {
        if (node == null || !node.has(field)) {
            return null;
        }
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        String s = v.asText();
        return s == null || s.isBlank() ? null : s;
    }

    private static long longOf(JsonNode node, String field) {
        if (node == null || !node.has(field)) {
            return 0L;
        }
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            return 0L;
        }
        if (v.isNumber()) {
            return v.asLong();
        }
        try {
            return Long.parseLong(v.asText().trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static String firstNonNull(String a, String b) {
        return a != null ? a : b;
    }

    private static String abbreviate(String s) {
        return s.length() <= 120 ? s : s.substring(0, 120) + "...";
    }
}
