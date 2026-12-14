package com.zhidu.ws;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * WebSocket 帧信封。
 *
 * <p>统一格式：{@code {"v":1,"runId":"r_xxx","seq":7,"ts":...,"type":"tool.call","data":{}}}
 *
 * <p>{@code seq} 是灵魂：per-run 从 1 单调递增，跨重连不变。
 * 客户端只需记住最近收到的 seq，重连时发 {@code run.resume{lastSeq}} 即可补齐。
 *
 * <p>详见 docs/03-小组分工与实施计划.md §2.4
 */
public record WsFrame(int v, String runId, long seq, long ts, String type, Map<String, Object> data) {

    public static final int VERSION = 1;

    public static WsFrame of(String runId, long seq, String type, Map<String, Object> data) {
        return new WsFrame(VERSION, runId, seq, System.currentTimeMillis(), type, data == null ? Map.of() : data);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>(6);
        m.put("v", v);
        m.put("runId", runId);
        m.put("seq", seq);
        m.put("ts", ts);
        m.put("type", type);
        m.put("data", data);
        return m;
    }

    // ---- 帧构造器 ----

    public static WsFrame runStart(String runId, long seq, String skillId, String model) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("skillId", skillId);
        d.put("model", model);
        return of(runId, seq, FrameType.RUN_START, d);
    }

    public static WsFrame citation(String runId, long seq, Object citations) {
        return of(runId, seq, FrameType.CITATION, Map.of("citations", citations));
    }

    public static WsFrame token(String runId, long seq, String text) {
        return of(runId, seq, FrameType.TOKEN, Map.of("t", text));
    }

    public static WsFrame toolCall(String runId, long seq, String callId, String name,
                                   Map<String, Object> args, String display) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("callId", callId);
        d.put("name", name);
        d.put("args", args);
        d.put("display", display);
        return of(runId, seq, FrameType.TOOL_CALL, d);
    }

    public static WsFrame toolResult(String runId, long seq, String callId, boolean ok,
                                     long latencyMs, String summary) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("callId", callId);
        d.put("ok", ok);
        d.put("latencyMs", latencyMs);
        d.put("summary", summary);
        return of(runId, seq, FrameType.TOOL_RESULT, d);
    }

    public static WsFrame confirmRequired(String runId, long seq, String callId, String name,
                                          Map<String, Object> args) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("callId", callId);
        d.put("name", name);
        d.put("args", args);
        d.put("risk", "write");
        return of(runId, seq, FrameType.CONFIRM_REQUIRED, d);
    }

    public static WsFrame runEnd(String runId, long seq, String finishReason, Map<String, Object> usage) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("finishReason", finishReason);
        d.put("usage", usage == null ? Map.of() : usage);
        return of(runId, seq, FrameType.RUN_END, d);
    }

    public static WsFrame error(String runId, long seq, String code, String message, boolean retriable) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("code", code);
        d.put("message", message);
        d.put("retriable", retriable);
        return of(runId, seq, FrameType.ERROR, d);
    }
}
