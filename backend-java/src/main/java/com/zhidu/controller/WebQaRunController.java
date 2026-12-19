package com.zhidu.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.zhidu.common.ApiResponse;
import com.zhidu.service.agent.AgentClient;
import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.course.AuthzService;
import com.zhidu.ws.WsBridge;

/**
 * 浏览器侧问答入口。
 *
 * <p><b>为什么需要这个 Controller</b>：契约 §3.5 规定浏览器创建 run 走
 * {@code POST /api/v1/qa-runs}，返回 {@code 202 {runId}}，然后前端连
 * {@code ws://host:8081/ws?token=<JWT>&runId=<runId>} 拉帧。
 *
 * <p>但此前 Java 侧只有 {@code /internal/v1/qa-runs}（直连 SSE，给"只想 curl"的场合），
 * 而 {@link WsBridge#runAsync} 写好了却<b>没有任何 Controller 调用它</b>——
 * 于是"建 run → 拿 runId → 连 WS"这条链路在浏览器侧没有入口，前端只能停在
 * "问答入口未就绪"。
 *
 * <p><b>两个入口的分工</b>：
 * <pre>
 * POST /api/v1/qa-runs          → 202 {runId}，真流量走 WS（浏览器用这个）
 * POST /internal/v1/qa-runs     → 直接 SSE 流出（运维排查 / 脚本用）
 * </pre>
 * 保留两个是因为它们的消费方式真的不同：浏览器需要"先拿到 runId 再建 WS 连接"
 * （否则第一帧可能丢），脚本只需要一条流读完。
 */
@RestController
@RequestMapping("/api/v1")
public class WebQaRunController {

    private static final Logger log = LoggerFactory.getLogger(WebQaRunController.class);

    private final WsBridge wsBridge;
    private final AgentClient agentClient;
    private final AuthzService authzService;

    public WebQaRunController(WsBridge wsBridge, AgentClient agentClient,
                              AuthzService authzService) {
        this.wsBridge = wsBridge;
        this.agentClient = agentClient;
        this.authzService = authzService;
    }

    /**
     * 创建一次问答运行。
     *
     * <p>请求体（契约 §3.5）：
     * <pre>{"courseId":1,"question":"死锁的四个必要条件","scope":"course","topK":6}</pre>
     *
     * <p>返回 {@code 202 {"data":{"runId":"r_xxx"}}}。
     * 前端拿到 runId 后连 WS，帧会从 seq=0 开始补发（{@code registry.resume(runId, 0, ...)}），
     * 所以<b>先建 run 再连 WS 不会漏帧</b>。
     */
    @PostMapping("/qa-runs")
    public ResponseEntity<ApiResponse<Map<String, Object>>> create(
            @RequestBody Map<String, Object> body) {

        CurrentUser.Principal me = CurrentUser.require();

        String question = str(body.get("question"));
        if (question.isBlank()) {
            return ResponseEntity.badRequest()
                    .body(ApiResponse.fail(ApiResponse.ErrorCode.INVALID_ARGUMENT,
                            "question 不能为空"));
        }

        Long courseId = asLong(body.get("courseId"));
        if (courseId == null) {
            return ResponseEntity.badRequest()
                    .body(ApiResponse.fail(ApiResponse.ErrorCode.INVALID_ARGUMENT,
                            "courseId 不能为空"));
        }

        // 权限：必须是课程成员，否则能借问答越权读别人课程的资料
        if (!authzService.isCourseMember(courseId, me.userId())) {
            throw new CurrentUser.ForbiddenException("不是该课程成员，无权提问");
        }

        // 智能层不健康时直接告知，不要让前端干等 WS 超时
        if (!agentClient.healthy()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(ApiResponse.fail(ApiResponse.ErrorCode.INTERNAL,
                            "智能层暂时不可用，请稍后重试"));
        }

        String runId = "r_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        // 组装给 Python Agent 的请求体。
        // userId 必须带：Agent 的工具（search_course_material 等）要拿它过 Java 的权限。
        Map<String, Object> agentBody = new LinkedHashMap<>();
        agentBody.put("runId", runId);
        agentBody.put("userId", String.valueOf(me.userId()));
        agentBody.put("role", me.role() == null ? "STUDENT" : me.role());
        agentBody.put("courseId", String.valueOf(courseId));
        agentBody.put("skillId", body.get("skillId"));
        agentBody.put("lastSeq", 0);
        agentBody.put("messages", List.of(Map.of("role", "user", "content", question)));

          String skillId = str(body.get("skillId"));

          // 后台开跑。方法立即返回，前端拿 runId 去连 WS。
          wsBridge.bindOwner(runId, me.userId());
          wsBridge.runAsync(runId, agentBody, skillId.isBlank() ? null : skillId,
                  str(body.get("model")).isBlank() ? null : str(body.get("model")));

        log.info("创建 run {} user={} course={} q={}", runId, me.userId(), courseId, question);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("runId", runId);
        data.put("wsUrl", "/ws?runId=" + runId);  // 前端拼上自己的 token 即可
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.ok(data));
    }

    /**
     * 查运行结果。
     *
     * <p>用途：用户刷新页面后，前端拿 runId 回查一次完整结果
     * （WS 已经断开的情况下靠这个兜底）。
     *
     * <p><b>目前返回简化结构</b>：runId + 状态。逐字正文和引用走 WS 帧，
     * 服务端不落库（D2 阶段）。D3 若要支持"历史问答列表"需要把帧存到
     * {@code agent_runs} 表，那时这里会返回完整 answer + references。
     */
    @GetMapping("/qa-runs/{runId}")
    public ApiResponse<Map<String, Object>> get(@PathVariable String runId) {
        CurrentUser.require();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("runId", runId);
        // 帧不落库，所以这里只能给出一个保守状态。
        // 前端应以 WS 的 run.end 为准确信号，这个方法只用于兜底展示。
        data.put("status", "UNKNOWN");
        data.put("note", "帧实时性依赖 WS；本接口仅回显 runId，完整正文请走 WS 或重新提问");
        return ApiResponse.ok(data);
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static Long asLong(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
