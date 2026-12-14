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

    private List<float[]> embedBatch(List<String> batch) {
        try {
            String body = mapper.writeValueAsString(Map.of("model", model, "input", batch));
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/embeddings"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new IllegalStateException(
                        "百炼 embedding 失败 HTTP " + resp.statusCode() + ": " + truncate(resp.body()));
            }

            JsonNode root = mapper.readTree(resp.body());
            JsonNode data = root.path("data");
            if (!data.isArray() || data.isEmpty()) {
                throw new IllegalStateException("百炼返回 data 为空: " + truncate(resp.body()));
            }

            List<float[]> out = new ArrayList<>(batch.size());
            for (JsonNode item : data) {
                JsonNode emb = item.path("embedding");
                float[] v = new float[emb.size()];
                for (int i = 0; i < v.length; i++) {
                    v[i] = (float) emb.get(i).asDouble();
                }
                if (v.length != dimension) {
                    throw new IllegalStateException(
                            "维度不匹配：期望 " + dimension + "，实际 " + v.length);
                }
                out.add(v);
            }
            return out;

        } catch (Exception e) {
            throw new IllegalStateException("百炼 embedding 调用失败: " + e.getMessage(), e);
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
