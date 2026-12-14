package com.zhidu.service.search;

import java.util.List;

/**
 * 检索抽象。
 *
 * <p><b>为什么要做成接口</b>：当前实现是 MySQL（ngram 全文 + 内存暴力余弦），
 * 因为线上只有 2 vCPU / 4 GiB，装不下 Elasticsearch。但架构上要能说清楚
 * 「检索是可替换的」——规模化时换成 ES / Milvus 只需新增一个实现。
 *
 * <p>答辩要点：不是做不到 ES，是 2C4G 装不下，做了权衡。
 */
public interface SearchBackend {

    /**
     * 关键词检索（BM25 近似）。
     *
     * <p>MySQL 实现走 {@code MATCH ... AGAINST} + ngram 分词。
     *
     * @param query  用户查询
     * @param filter 权限与范围过滤
     * @param topK   返回条数
     */
    List<ScoredChunk> keywordSearch(String query, SearchFilter filter, int topK);

    /**
     * 向量检索（余弦相似度）。
     *
     * @param queryVector 查询向量，维度必须与索引一致（1024）
     * @param filter      权限与范围过滤
     * @param topK        返回条数
     */
    List<ScoredChunk> vectorSearch(float[] queryVector, SearchFilter filter, int topK);

    /**
     * 混合检索：两路召回后 RRF 融合。
     *
     * <p><b>为什么必须混合</b>：实测两条口语化查询
     * （「怎么避免死锁」「两个进程互相等着对方放资源」）两个 embedding 模型
     * 都会命中错误片段——向量有语义盲区，BM25 有词汇盲区，融合才稳。
     *
     * @param query       用户查询
     * @param queryVector 查询向量（可为 null，此时退化为纯关键词）
     * @param filter      权限与范围过滤
     * @param topK        返回条数
     */
    List<ScoredChunk> hybridSearch(String query, float[] queryVector, SearchFilter filter, int topK);

    /** 检索后端名称，用于日志与健康检查。 */
    String backendName();
}
