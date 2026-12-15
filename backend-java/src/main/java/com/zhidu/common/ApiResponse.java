package com.zhidu.common;

import java.util.List;

/**
 * 统一响应信封。
 *
 * <p>所有对外接口用这个包一层，前端只需处理一种结构：
 * {@code {"code":"OK","data":{...},"requestId":"..."}}
 */
public record ApiResponse<T>(String code, String message, T data, String requestId) {

    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(ErrorCode.OK.name(), null, data, null);
    }

    public static <T> ApiResponse<T> fail(ErrorCode code, String message) {
        return new ApiResponse<>(code.name(), message, null, null);
    }

    // ---- 数据结构 ----

    /** 引用片段，工具与 SSE 帧共用。 */
    public record Citation(
            String id,
            String title,
            Integer page,
            Double score,
            String snippet,
            String chunkId,
            String documentId
    ) {
    }

    /** 检索结果。degraded 非 null 表示向量检索降级。 */
    public record SearchResult(List<Citation> citations, int total, String degraded) {
        public static SearchResult of(List<Citation> c) {
            return new SearchResult(c, c.size(), null);
        }
    }

    /** 降级标记，让 Agent 能如实告知用户当前检索模式。 */
    public enum Degraded {
        NONE, BM25, NO_VECTOR
    }

    public enum ErrorCode {
        OK, UNAUTHENTICATED, FORBIDDEN, NOT_FOUND, INVALID_ARGUMENT,
        CONFLICT, RATE_LIMITED, UPSTREAM_UNAVAILABLE, TOOL_FAILED,
        TIMEOUT, INTERNAL
    }
}
