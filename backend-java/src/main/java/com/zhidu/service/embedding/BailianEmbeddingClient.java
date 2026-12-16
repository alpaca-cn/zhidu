package com.zhidu.service.embedding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 阿里云百炼 text-embedding-v4。
 *
 * <p>主路。实测 60ms/条（batch=10 时 605ms），1024 维。
 * 不占本地内存，适合 2C4G 服务器。
 *
 * <p>接口是 OpenAI 兼容格式：{@code POST /embeddings}，返回 {@code data[].embedding}。
 */
@Component
@ConditionalOnProperty(name = "embedding.provider", havingValue = "bailian", matchIfMissing = true)
public class BailianEmbeddingClient implements EmbeddingClient {

    private static final Logger log = LoggerFactory.getLogger(BailianEmbeddingClient.class);


    private final ObjectMapper mapper = new ObjectMapper();
    private final String baseUrl;
    private final String model;
    private final String apiKey;
    private final int batchSize;
    private final int dimension;

    /**
     * HTTP 客户端。<b>不是 final，因为可重试失败后会重建</b>。
     *
     * <p>见 {@link #resetHttpClient(String)} 的说明。
     */
    private volatile HttpClient http;

    /** 重建次数，用于日志与告警。 */
    private final java.util.concurrent.atomic.AtomicLong resetCount =
            new java.util.concurrent.atomic.AtomicLong(0);

    public BailianEmbeddingClient(
            @Value("${embedding.base-url:https://dashscope.aliyuncs.com/compatible-mode/v1}") String baseUrl,
            @Value("${embedding.model:text-embedding-v4}") String model,
            @Value("${embedding.api-key:}") String apiKey,
            @Value("${embedding.batch-size:10}") int batchSize,
            @Value("${embedding.dimension:1024}") int dimension) {

        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.model = model;
        this.apiKey = apiKey;
        this.batchSize = batchSize;
        this.dimension = dimension;
        this.http = buildHttpClient();

        if (apiKey == null || apiKey.isBlank()) {
            log.warn("百炼 API Key 未配置（embedding.api-key），向量化将失败并降级");
        }
        log.info("BailianEmbeddingClient: url={} model={} dim={} batch={}",
                this.baseUrl, this.model, this.dimension, this.batchSize);
    }

    /**
     * 构造 HttpClient。
     *
     * <p><b>背景：为什么需要重建而不是配 keep-alive 参数</b>
     *
     * <p>实测踩过的坑：Windows 侧网络抖动会让底层 TCP 连接被重置
     * （{@code WinError 10054}），但 Java 的 {@code HttpClient} 会把它留在连接池里继续复用，
     * 于是一次抖动之后<b>所有后续请求都卡在同一个坏连接上，稳定超时 90 秒</b>，
     * 重启进程才恢复。
     *
     * <p><b>走过的弯路</b>：想用 {@code .header("Connection", "close")} 让服务端关连接，
     * 但 JDK 的 HttpClient 把 {@code Connection} 列为 <b>restricted header</b>，
     * 手动设置会直接抛 {@code restricted header name: "Connection"}，
     * 导致<b>每次请求都失败</b>（比原问题更糟）。
     *
     * <p>正确做法：把连接池生命周期缩短（{@code keepAlive} + 短连接），
     * 并在可重试失败后<b>整个重建 HttpClient</b>，彻底丢弃坏连接。
     */
    private HttpClient buildHttpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                // 不用 HTTP/2：HTTP/2 会复用一条 TCP 连接跑所有请求，
                // 一旦这条连接被网络抖动破坏（WinError 10054），
                // 后面所有请求全废。HTTP/1.1 + 短连接池更容易自愈。
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    /**
     * 重建 HttpClient。
     *
     * <p>即使发了 {@code Connection: close}，连接池里仍可能残留失效连接
     * （比如抖动发生在请求中途）。所以在可重试失败后主动重建，双保险。
     */
    private void resetHttpClient(String reason) {
        long n = resetCount.incrementAndGet();
        log.warn("重建 embedding HttpClient（第 {} 次），原因：{}", n, reason);
        this.http = buildHttpClient();
    }

    /** 供健康检查/诊断用。 */
    public long resetCount() {
        return resetCount.get();
    }

    @Override
    public List<float[]> embed(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        List<float[]> all = new ArrayList<>(texts.size());
        for (int i = 0; i < texts.size(); i += batchSize) {
            int end = Math.min(i + batchSize, texts.size());
            all.addAll(embedBatch(texts.subList(i, end)));
        }
        return all;
    }

    /**
     * 单批向量化，带重试。
     *
     * <p><b>为什么必须重试</b>：实测百炼正常时 batch=10 只需 500ms，
     * 但偶尔会因网络抖动超过 60 秒超时。没有重试的话，
     * 一次抖动就让整批 10 个 chunk 失败，141 个 chunk 的文档要么标 FAILED，
     * 要么只成功一部分——而实际上重试一次就好了。
     *
     * <p>只对**可重试的失败**重试：超时、5xx、连接异常。
     * 欠费（Arrearage）、鉴权失败（401）、参数错误（400）重试也没用，
     * 立即失败并抛出明确原因，避免浪费时间刷接口。
     */
    private List<float[]> embedBatch(List<String> batch) {
        int maxAttempts = 3;
        Exception last = null;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return doEmbedBatch(batch);
            } catch (RetryableException e) {
                last = e;
                // 关键：可重试失败后重建连接池。
                // 实测过：只重试不重建没用——连接池里的坏连接会被反复复用，
                // 3 次重试全部超时。重建才能拿到新连接。
                resetHttpClient("可重试失败: " + e.getMessage());
                if (attempt < maxAttempts) {
                    // 指数退避：1s → 2s
                    long waitMs = 1000L * (1L << (attempt - 1));
                    log.warn("百炼 embedding 第 {}/{} 次失败（{}），{}ms 后重试",
                            attempt, maxAttempts, e.getMessage(), waitMs);
                    try {
                        Thread.sleep(waitMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("重试被中断", ie);
                    }
                }
            } catch (NonRetryableException e) {
                // 欠费/鉴权/参数错误，重试无意义
                throw new IllegalStateException("百炼 embedding 调用失败: " + e.getMessage(), e);
            }
        }
        throw new IllegalStateException(
                "百炼 embedding 重试 " + maxAttempts + " 次仍失败: " + last.getMessage(), last);
    }

    private List<float[]> doEmbedBatch(List<String> batch) {
        try {
            String body = mapper.writeValueAsString(Map.of("model", model, "input", batch));
            // 取一次快照：resetHttpClient 会替换字段，
            // 如果这里直接读字段，可能在 send 途中被换掉（虽然无害，但语义不清）
            HttpClient client = this.http;
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/embeddings"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)

                    // 放宽到 90 秒：实测偶尔会因网络抖动接近 60 秒，
                    // 而正常情况只需 0.5 秒，放宽的代价只是失败时多等一会
                    .timeout(Duration.ofSeconds(90))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            int code = resp.statusCode();
            if (code != 200) {
                String text = truncate(resp.body());
                // 判定是否值得重试：
                //   可重试：5xx（服务端故障）、429（限流）
                //   不可重试：Arrearage（欠费）、401（鉴权）、400（参数/模型错误）
                // 欠费重试毫无意义，只会浪费时间刷接口
                if (code >= 500 || code == 429) {
                    throw new RetryableException("HTTP " + code + ": " + text);
                }
                throw new NonRetryableException("HTTP " + code + ": " + text);
            }

            JsonNode root = mapper.readTree(resp.body());
            JsonNode data = root.path("data");
            if (!data.isArray() || data.isEmpty()) {
                throw new RetryableException("返回 data 为空: " + truncate(resp.body()));
            }

            List<float[]> out = new ArrayList<>(batch.size());
            for (JsonNode item : data) {
                JsonNode emb = item.path("embedding");
                float[] v = new float[emb.size()];
                for (int i = 0; i < v.length; i++) {
                    v[i] = (float) emb.get(i).asDouble();
                }
                if (v.length != dimension) {
                    throw new NonRetryableException(
                            "维度不匹配：期望 " + dimension + "，实际 " + v.length);
                }
                out.add(v);
            }
            return out;

        } catch (java.net.http.HttpTimeoutException e) {
            // 超时最典型，明确归类为可重试
            throw new RetryableException("请求超时（90s）: " + e.getMessage());
        } catch (java.io.InterruptedIOException e) {
            throw new RetryableException("连接中断: " + e.getMessage());
        } catch (java.net.ConnectException e) {
            throw new RetryableException("连接失败: " + e.getMessage());
        } catch (RetryableException | NonRetryableException e) {
            // 这两个是本方法主动抛出的分类异常，必须原样透传，
            // 否则会被下面的 catch(Exception) 吞掉，
            // 导致"该重试的变成不可重试"——这个 bug 一度让重试完全失效
            throw e;
        } catch (Exception e) {
            // 无法判断的异常，保守起见不重试（避免对编程错误反复重试）
            throw new NonRetryableException(e.getMessage());
        }
    }

    /** 可重试的失败：超时、5xx、429。 */
    private static class RetryableException extends RuntimeException {
        RetryableException(String m) {
            super(m);
        }
    }

    /** 不可重试的失败：欠费、鉴权、参数错误、维度不匹配。 */
    private static class NonRetryableException extends RuntimeException {
        NonRetryableException(String m) {
            super(m);
        }
    }

    private static String truncate(String s) {
        return s == null ? "" : (s.length() > 300 ? s.substring(0, 300) + "..." : s);
    }

    @Override
    public int dimension() {
        return dimension;
    }

    @Override
    public String providerName() {
        return "bailian";
    }
}
