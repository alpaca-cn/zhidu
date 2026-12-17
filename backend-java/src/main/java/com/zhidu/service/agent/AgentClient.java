package com.zhidu.service.agent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Python Agent 的 HTTP 客户端。
 *
 * <h3>为什么 Java 要主动调 Python，而不是靠 Python 回调</h3>
 * 请求方向决定了故障边界：浏览器 → Java → Python 是一条单向下行链。
 * Python 挂了，Java 返回 503 并提示"智能层不可用"，主链路（登录、
 * 资料库、复习）完全不受影响。反过来让 Python 回调 Java 的话，
 * Python 也要维护连接池、重试、鉴权，耦合度立刻翻倍。
 *
 * <h3>SSE 的读取必须按行</h3>
 * 中文一个字符在 UTF-8 里占 3 个字节，跨 TCP 包是常态。
 * 按字节或按固定长度切会把汉字劈成两半，前端显示成乱码。
 * 这里用 {@link BufferedReader#readLine()} —— JDK 保证它只在
 * {@code \n} 处切，并且已经处理好字符解码。
 *
 * <p>SSE 事件的边界是空行（{@code \n\n}），所以"读到空行"就是
 * "一个事件结束"，此时才处理累积的 {@code event:} 与 {@code data:} 行。
 */
@Service
public class AgentClient {

    private static final Logger log = LoggerFactory.getLogger(AgentClient.class);

    private final String baseUrl;
    private final String internalToken;
    private final Duration connectTimeout;
    private final Duration requestTimeout;
    private final HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();

    public AgentClient(
            @Value("${agent.base-url:http://127.0.0.1:8090}") String baseUrl,
            @Value("${internal.token:}") String internalToken,
            @Value("${agent.connect-timeout-seconds:5}") long connectTimeoutSeconds,
            @Value("${agent.request-timeout-seconds:180}") long requestTimeoutSeconds) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.internalToken = internalToken;
        this.connectTimeout = Duration.ofSeconds(connectTimeoutSeconds);
        // LLM 生成可能很慢，读超时要比连接超时宽松得多
        this.requestTimeout = Duration.ofSeconds(requestTimeoutSeconds);
        this.http = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                // 必须显式指定 HTTP/1.1。
                //
                // JDK HttpClient 默认 HTTP_2，对 http:// 会先发 h2c 升级请求；
                // 而 uvicorn 只支持 HTTP/1.1，升级请求被拒（Agent 日志里是
                // "Unsupported upgrade request" / "Invalid HTTP request received"），
                // Java 侧看到的是 400/422。表现为"前端连上 WS 了但永远没有帧"。
                //
                // 这个坑很隐蔽：curl 直连 Agent 是 200（curl 默认 1.1），
                // 只有 Java 客户端会中招。
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        log.info("Agent 客户端就绪 baseUrl={} 超时 {}s", this.baseUrl, requestTimeoutSeconds);
    }

    /**
     * 健康探针。
     *
     * <p>不抛异常，返回 boolean：调用方（问答入口）需要"降级"而不是"报错"。
     */
    public boolean healthy() {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/v1/agent/health"))
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() == 200;
        } catch (Exception e) {
            log.debug("Agent 健康检查失败: {}", e.getMessage());
            return false;
        }
    }

    /** 已注册工具清单（调试与前端"能力展示"用）。 */
    public String tools() {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/v1/agent/tools"))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() == 200 ? resp.body() : "{}";
        } catch (Exception e) {
            log.warn("获取工具清单失败: {}", e.getMessage());
            return "{}";
        }
    }

    /**
     * 发起一次 Agent 问答，逐事件回调。
     *
     * @param body      请求体（courseId / question / limit）
     * @param onEvent   每个 SSE 事件回调一次：event 名 + data（JSON 字符串）
     * @param cancelled 取消标记。生成线程在每个事件之间检查它，
     *                  一旦为 true 就断开上游连接
     * @return 是否正常结束（false 表示中途失败或取消）
     */
    public boolean streamAsk(Map<String, Object> body,
                             java.util.function.BiConsumer<String, String> onEvent,
                             AtomicBoolean cancelled) {
        HttpRequest req;
        try {
            req = HttpRequest.newBuilder()
                    // Python 侧 M3 重构后的路径是 /internal/v1/agent/stream
                    //（"建流合一"）。原来这里写的是 /internal/v1/qa-runs——
                    // 那是 M3 旧接口，重构后 404，表现为"前端连上 WS 但永远没有帧"。
                    .uri(URI.create(baseUrl + "/internal/v1/agent/stream"))
                    .timeout(requestTimeout)
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .header("X-Internal-Token", internalToken)
                    .POST(HttpRequest.BodyPublishers.ofString(
                            mapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();
        } catch (Exception e) {
            log.error("构造 Agent 请求失败", e);
            return false;
        }

        HttpResponse<java.io.InputStream> resp;
        try {
            resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        } catch (Exception e) {
            log.warn("调用 Agent 失败: {}", e.getMessage());
            return false;
        }

        if (resp.statusCode() != 200) {
            // 读一下响应体：422 时 FastAPI 会给出缺哪个字段，
            // 不读的话日志里只有 "非 200: 422"，排查得靠猜
            String bodyText = "";
            try (java.io.InputStream in = resp.body()) {
                bodyText = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            } catch (Exception ignored) {
                // 读不到就算了，不影响主流程
            }
            log.warn("Agent 返回非 200: {}，响应: {}", resp.statusCode(),
                    bodyText.length() > 400 ? bodyText.substring(0, 400) : bodyText);
            log.debug("发给 Agent 的请求体: {}", body);
            return false;
        }

        // 按行读 SSE
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {

            String eventName = "message";
            StringBuilder dataBuf = new StringBuilder();
            String line;

            while ((line = reader.readLine()) != null) {
                if (cancelled != null && cancelled.get()) {
                    log.info("Agent 流被本地取消");
                    return false;
                }

                if (line.isEmpty()) {
                    // 空行 = 一个事件结束
                    if (dataBuf.length() > 0) {
                        onEvent.accept(eventName, dataBuf.toString());
                        dataBuf.setLength(0);
                    }
                    eventName = "message";
                    continue;
                }

                if (line.startsWith("event:")) {
                    eventName = line.substring("event:".length()).trim();
                } else if (line.startsWith("data:")) {
                    if (dataBuf.length() > 0) {
                        dataBuf.append('\n');
                    }
                    dataBuf.append(line.substring("data:".length()).trim());
                }
                // 忽略 id: / retry: / 注释行（以 : 开头）
            }

            // 流结束时可能还有未以空行终结的最后一个事件
            if (dataBuf.length() > 0) {
                onEvent.accept(eventName, dataBuf.toString());
            }
            return true;

        } catch (Exception e) {
            if (cancelled != null && cancelled.get()) {
                return false;
            }
            log.warn("读取 Agent 流失败: {}", e.getMessage());
            return false;
        }
    }

    /** 取消一次 Agent 运行（可选：让 Python 侧也释放资源）。 */
    public void cancel(String runId) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    // Python 侧实际路径：/qa-runs/{runId}/cancel
                    //（原来写的是 /api/v1/agent/runs/{id}/cancel，同样对不上）
                    .uri(URI.create(baseUrl + "/qa-runs/" + runId + "/cancel"))
                    .timeout(Duration.ofSeconds(5))
                    .header("X-Internal-Token", internalToken)
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build();
            http.send(req, HttpResponse.BodyHandlers.discarding());
        } catch (Exception e) {
            log.debug("通知 Agent 取消失败（忽略）: {}", e.getMessage());
        }
    }

    /** 解析 JSON 事件 data，失败返回空对象。 */
    public JsonNode parseData(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            return mapper.createObjectNode();
        }
    }

    /** 供 WsBridge 等调用方构造回调时使用。 */
    public static Consumer<String> noop() {
        return s -> {
        };
    }

    private static void closeQuietly(java.io.InputStream in) {
        try {
            if (in != null) {
                in.close();
            }
        } catch (Exception ignored) {
            // 已在关闭路径上，忽略
        }
    }
}
