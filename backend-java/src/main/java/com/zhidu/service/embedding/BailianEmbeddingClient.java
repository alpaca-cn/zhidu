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

    private final HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String baseUrl;
    private final String model;
    private final String apiKey;
    private final int batchSize;
    private final int dimension;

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
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        if (apiKey == null || apiKey.isBlank()) {
            log.warn("百炼 API Key 未配置（embedding.api-key），向量化将失败并降级");
        }
        log.info("BailianEmbeddingClient: url={} model={} dim={} batch={}",
                this.baseUrl, this.model, this.dimension, this.batchSize);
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
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/embeddings"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    // 放宽到 90 秒：实测偶尔会因网络抖动接近 60 秒，
                    // 而正常情况只需 0.5 秒，放宽的代价只是失败时多等一会
                    .timeout(Duration.ofSeconds(90))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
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
