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
 * 本地 Ollama qwen3-embedding:0.6b。
 *
 * <p>降级路。实测 82ms/条，1024 维。断网可用，但常驻约 700–900MB 内存。
 *
 * <p><b>部署注意</b>：Ollama 默认只监听宿主机 127.0.0.1，
 * 容器内访问必须用 {@code network_mode: host}，否则
 * {@code host.docker.internal} 与 {@code 172.17.0.1} 都会失败（已实测）。
 *
 * <p>详见 docs/D0-环境验证记录.md §5。
 */
@Component
@ConditionalOnProperty(name = "embedding.provider", havingValue = "ollama")
public class OllamaEmbeddingClient implements EmbeddingClient {

    private static final Logger log = LoggerFactory.getLogger(OllamaEmbeddingClient.class);

    private final HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String baseUrl;
    private final String model;
    private final int batchSize;
    private final int dimension;

    public OllamaEmbeddingClient(
            @Value("${ollama.base-url:http://127.0.0.1:11434}") String baseUrl,
            @Value("${ollama.embedding-model:qwen3-embedding:0.6b}") String model,
            @Value("${embedding.batch-size:32}") int batchSize,
            @Value("${embedding.dimension:1024}") int dimension) {

        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.model = model;
        this.batchSize = batchSize;
        this.dimension = dimension;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        log.info("OllamaEmbeddingClient: url={} model={} dim={} batch={}",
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
                    .uri(URI.create(baseUrl + "/v1/embeddings"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(120))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new IllegalStateException(
                        "Ollama embedding 失败 HTTP " + resp.statusCode() + ": " + truncate(resp.body()));
            }

            JsonNode root = mapper.readTree(resp.body());
            JsonNode data = root.path("data");
            if (!data.isArray() || data.isEmpty()) {
                throw new IllegalStateException("Ollama 返回 data 为空: " + truncate(resp.body()));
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
            throw new IllegalStateException("Ollama embedding 调用失败: " + e.getMessage(), e);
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
        return "ollama";
    }
}
