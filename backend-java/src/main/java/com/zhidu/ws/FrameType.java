package com.zhidu.ws;

/**
 * 帧类型常量。
 *
 * <p>下行 9 种 + 上行 4 种。客户端遇到未知 type 必须忽略（向前兼容）。
 */
public final class FrameType {

    private FrameType() {
    }

    // ---- 下行（服务端 → 客户端）----

    /** 第一帧，携带本次运行的 skill 与模型信息。 */
    public static final String RUN_START = "run.start";

    /** 引用来源，<b>必须在任何 token 之前</b>下发。 */
    public static final String CITATION = "citation";

    /** 正文增量。 */
    public static final String TOKEN = "token";

    /** 思考增量（前端可丢弃）。 */
    public static final String REASONING = "reasoning";

    /** 工具发起。 */
    public static final String TOOL_CALL = "tool.call";

    /** 工具返回（失败也要发）。 */
    public static final String TOOL_RESULT = "tool.result";

    /** 写操作等人工确认。 */
    public static final String CONFIRM_REQUIRED = "confirm.required";

    /** 结束帧，<b>必发</b>。 */
    public static final String RUN_END = "run.end";

    /** 错误帧，可多次，不终止流。 */
    public static final String ERROR = "error";

    // ---- 上行（客户端 → 服务端）----

    /** 重连后请求补发 {@code lastSeq+1} 起的所有帧。 */
    public static final String RUN_RESUME = "run.resume";

    /** 用户点"停止"。 */
    public static final String RUN_CANCEL = "run.cancel";

    /** 回填人工确认。 */
    public static final String CONFIRM = "confirm";

    /** 心跳。 */
    public static final String PING = "ping";
}
