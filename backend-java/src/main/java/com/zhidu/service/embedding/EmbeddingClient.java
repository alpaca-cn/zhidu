package com.zhidu.service.embedding;

import java.util.List;

/**
 * 向量化客户端抽象。
 *
 * <p>两种实现，按 {@code embedding.provider} 配置装配：
 * <ul>
 *   <li>{@code bailian}（默认）— 阿里云百炼 text-embedding-v4，60ms/条，不占本地内存</li>
 *   <li>{@code ollama} — 本地 qwen3-embedding:0.6b，82ms/条，断网可用</li>
 * </ul>
 *
 * <p><b>两者都是 1024 维，所以切换时不需要重建索引。</b>
 * 这是当初选 text-embedding-v4 而不是 v3（2048 维）的关键原因。
 *
 * <p>详见 docs/07-Embedding方案定稿.md
 */
public interface EmbeddingClient {

    /**
     * 批量向量化。
     *
     * @param texts 待向量化文本，不能为空
     * @return 与 texts 等长的向量列表，每个向量维度为 {@link #dimension()}
     */
    List<float[]> embed(List<String> texts);

    /** 向量维度，必须是 1024。 */
    int dimension();

    /** 提供方名称，用于日志与健康检查，如 "bailian" / "ollama"。 */
    String providerName();
}
