package com.zhidu.service.search;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reciprocal Rank Fusion（RRF）融合器。
 *
 * <p>公式：{@code score(d) = Σ 1 / (k + rank_i(d))}，k 默认 60。
 *
 * <p><b>为什么用 RRF 而不是加权求和</b>：BM25 分数和余弦相似度量纲完全不同，
 * 加权求和需要归一化，而归一化又依赖当次召回的分布，很不稳。RRF 只用排名，
 * 对量纲不敏感，20 行代码搞定。
 */
public final class RrfFusion {

    /** RRF 常数，业界通用值。 */
    public static final int DEFAULT_K = 60;

    private final int k;

    public RrfFusion() {
        this(DEFAULT_K);
    }

    public RrfFusion(int k) {
        this.k = k;
    }

    /**
     * 融合多路召回结果。
     *
     * @param lists 各路结果，按重要性从高到低排列
     * @param topK  最终返回条数
     * @return 按融合分数降序的结果
     */
    @SafeVarargs
    public final List<ScoredChunk> fuse(int topK, List<ScoredChunk>... lists) {
        Map<Long, Double> scores = new LinkedHashMap<>();
        Map<Long, ScoredChunk> byId = new LinkedHashMap<>();

        for (List<ScoredChunk> list : lists) {
            if (list == null) {
                continue;
            }
            for (int rank = 0; rank < list.size(); rank++) {
                ScoredChunk c = list.get(rank);
                if (c == null) {
                    continue;
                }
                // rank 从 1 开始
                double contribution = 1.0 / (k + rank + 1);
                scores.merge(c.chunkId(), contribution, Double::sum);
                byId.putIfAbsent(c.chunkId(), c);
            }
        }

        List<ScoredChunk> fused = new ArrayList<>(scores.size());
        for (Map.Entry<Long, Double> e : scores.entrySet()) {
            ScoredChunk base = byId.get(e.getKey());
            fused.add(base.withScore(e.getValue(), "hybrid"));
        }

        fused.sort((a, b) -> Double.compare(b.score(), a.score()));
        return fused.size() > topK ? fused.subList(0, topK) : fused;
    }
}
