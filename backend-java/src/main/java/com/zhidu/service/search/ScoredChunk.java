package com.zhidu.service.search;

/**
 * 带分数的检索结果。
 *
 * @param chunkId    切片 ID
 * @param documentId 文档 ID
 * @param fileName   文件名（用于引用展示）
 * @param pageNo     页码（用于"点回原文第 N 页"）
 * @param text       切片正文
 * @param score      融合后分数
 * @param source     来源标记："keyword" / "vector" / "hybrid"
 */
public record ScoredChunk(
        Long chunkId,
        Long documentId,
        String fileName,
        Integer pageNo,
        String text,
        double score,
        String source) {

    /** 用于 RRF 融合时构造中间结果。 */
    public ScoredChunk withScore(double newScore, String newSource) {
        return new ScoredChunk(chunkId, documentId, fileName, pageNo, text, newScore, newSource);
    }
}
