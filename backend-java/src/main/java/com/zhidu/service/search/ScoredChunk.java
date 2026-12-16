package com.zhidu.service.search;

/**
 * 带分数的检索结果。
 *
 * @param chunkId    切片 ID
 * @param documentId 文档 ID
 * @param courseId   所属课程 ID。D1 阶段上传的文档可能为 null（没关联课程），
 *                   检索侧需要靠它区分"课程资料"和"无归属资料"
 * @param fileName   文件名（用于引用展示）
 * @param pageNo     页码（用于"点回原文第 N 页"）
 * @param text       切片正文
 * @param score      融合后分数
 * @param source     来源标记："keyword" / "vector" / "hybrid"
 */
public record ScoredChunk(
        Long chunkId,
        Long documentId,
        Long courseId,
        String fileName,
        Integer pageNo,
        String text,
        double score,
        String source) {

    /** 用于 RRF 融合或调整分数时构造新对象。 */
    public ScoredChunk withScore(double newScore, String newSource) {
        return new ScoredChunk(
                chunkId, documentId, courseId, fileName, pageNo, text, newScore, newSource);
    }
}
