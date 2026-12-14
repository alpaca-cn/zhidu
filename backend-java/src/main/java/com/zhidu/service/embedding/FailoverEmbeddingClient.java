package com.zhidu.service.embedding;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 带自动降级的向量化客户端。
 *
 * <p>策略：主路失败时自动切到降级路，并在返回结果里标记实际使用的 provider，
 * 让上层能在回答里如实告诉用户"当前为本地向量模式"。
 *
 * <p>降级只在<b>整批失败</b>时触发；单条失败按原策略抛异常，由调用方决定重试。
 */
@Component
public class FailoverEmbeddingClient {

    private static final Logger log = LoggerFactory.getLogger(FailoverEmbeddingClient.class);

    private final EmbeddingClient primary;
    private final EmbeddingClient fallback;
    private final boolean failoverEnabled;

    public FailoverEmbeddingClient(
            List<EmbeddingClient> clients,
            @Value("${embedding.provider:bailian}") String primaryProvider,
            @Value("${embedding.failover-enabled:true}") boolean failoverEnabled) {

        this.failoverEnabled = failoverEnabled;

        EmbeddingClient p = null;
        EmbeddingClient f = null;
        for (EmbeddingClient c : clients) {
            if (c.providerName().equals(primaryProvider)) {
                p = c;
            } else {
                f = c;
            }
        }
        this.primary = p;
        this.fallback = f;

        log.info("Embedding 装配完成：主={} 降级={} failover={}",
                primary == null ? "无" : primary.providerName(),
                fallback == null ? "无" : fallback.providerName(),
                failoverEnabled);
    }

    /**
     * 向量化结果，含实际使用的提供方。
     *
     * @param vectors    向量列表
     * @param provider   实际提供方（可能因降级而不同于配置）
     * @param degraded   是否发生了降级
     */
    public record Result(List<float[]> vectors, String provider, boolean degraded) {
    }

    public Result embed(List<String> texts) {
        if (primary == null) {
            throw new IllegalStateException("未找到 embedding.provider 对应的实现");
        }
        try {
            return new Result(primary.embed(texts), primary.providerName(), false);
        } catch (Exception e) {
            if (!failoverEnabled || fallback == null) {
                throw e;
            }
            log.warn("主 embedding({}) 失败，降级到 {}：{}",
                    primary.providerName(), fallback.providerName(), e.getMessage());
            return new Result(fallback.embed(texts), fallback.providerName(), true);
        }
    }

    public int dimension() {
        return primary != null ? primary.dimension() : 1024;
    }
}
