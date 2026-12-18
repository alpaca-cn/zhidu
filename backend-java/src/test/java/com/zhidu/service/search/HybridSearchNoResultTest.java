package com.zhidu.service.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.zhidu.entity.ChunkEntity;
import com.zhidu.entity.DocumentEntity;
import com.zhidu.repository.ChunkRepository;
import com.zhidu.repository.DocumentRepository;
import com.zhidu.service.vector.VectorCodec;

/**
 * 混合检索的「无结果」判定回归测试。
 *
 * <p><b>为什么需要这个测试</b>：2026-12-18 真模型抽查时发现，问「资料里有没有讲
 * RAID」这种<b>资料里根本没有</b>的问题，真实后端仍会返回 5 条不相关片段
 * （向量路，最高余弦 0.4~0.53）。模型于是拿死锁/调度的内容去回答 RAID，
 * 或者反复换关键词重试直到撞 MAX_TURNS。
 *
 * <p>M3 之前在 mock 上验过「RAID → 0 引用」，但 mock 的 /materials 直接返回空；
 * 真实实现里关键词 0 命中时，向量路仍会放行——**这个差异只有真后端才暴露**。
 *
 * <p>修法：关键词 0 命中时，向量必须给出明显更高的相似度（≥0.55）才采信。
 */
class HybridSearchNoResultTest {

    private static final long COURSE = 1L;

    private ChunkRepository chunkRepository;
    private DocumentRepository documentRepository;
    private MysqlMemorySearchBackend backend;

    @BeforeEach
    void setUp() {
        chunkRepository = mock(ChunkRepository.class);
        documentRepository = mock(DocumentRepository.class);
        backend = new MysqlMemorySearchBackend(chunkRepository, documentRepository);
    }

    private ChunkEntity chunk(long id, long docId, int page, String text) {
        ChunkEntity c = new ChunkEntity();
        c.setId(id);
        c.setDocumentId(docId);
        c.setCourseId(COURSE);
        c.setPageNo(page);
        c.setChunkIndex((int) id);
        c.setText(text);
        return c;
    }

    private DocumentEntity doc(long id) {
        DocumentEntity d = new DocumentEntity();
        d.setId(id);
        d.setCourseId(COURSE);
        d.setName("第3章 处理机调度与死锁.pptx");
        d.setOwnerId(1L);
        d.setScope(DocumentEntity.Scope.COURSE);
        return d;
    }

    private SearchFilter filter() {
        return new SearchFilter(1L, List.of(COURSE), List.of(), false);
    }

    /**
     * 造一个向量：让 query 与它的余弦正好等于 target。
     * 做法：两者都只有前两维非零，query=(1,0)，向量=(target, sqrt(1-target²))。
     */
    private byte[] vectorWithCosine(double target) {
        float[] v = new float[1024];
        v[0] = (float) target;
        v[1] = (float) Math.sqrt(Math.max(0, 1 - target * target));
        return VectorCodec.toBytes(v);
    }

    private float[] queryVector() {
        float[] q = new float[1024];
        q[0] = 1f;
        return q;
    }

    // ---------------------------------------------------------------

    @Test
    @DisplayName("关键词 0 命中 + 向量相似度低 → 返回空（不把不相关片段喂给模型）")
    void keywordEmptyAndLowCosineReturnsEmpty() {
        // 模拟「资料里没有 RAID」：关键词 0 命中；向量最高只有 0.47
        when(chunkRepository.searchByKeyword(anyString(), anyLong(), anyInt()))
                .thenReturn(List.of());

        ChunkEntity c = chunk(1L, 100L, 37, "Alternating Sequence of CPU And I/O Bursts");
        c.setVector(vectorWithCosine(0.47));
        when(chunkRepository.findVectorizedByCourse(anyLong(), anyInt()))
                .thenReturn(List.of(c));
        when(documentRepository.findAllById(any()))
                .thenReturn(List.of(doc(100L)));

        List<ScoredChunk> hits = backend.hybridSearch("RAID", queryVector(), filter(), 5);

        assertTrue(hits.isEmpty(),
                "关键词 0 命中且向量相似度只有 0.47 时，应返回空；"
                        + "否则模型会拿不相关片段去回答不存在的资料");
    }

    @Test
    @DisplayName("关键词 0 命中 + 向量相似度足够高 → 仍采信（不误伤纯语义查询）")
    void keywordEmptyButHighCosineStillWorks() {
        when(chunkRepository.searchByKeyword(anyString(), anyLong(), anyInt()))
                .thenReturn(List.of());

        ChunkEntity c = chunk(1L, 100L, 93, "产生死锁的四个必要条件");
        c.setVector(vectorWithCosine(0.62));
        when(chunkRepository.findVectorizedByCourse(anyLong(), anyInt()))
                .thenReturn(List.of(c));
        when(documentRepository.findAllById(any()))
                .thenReturn(List.of(doc(100L)));

        List<ScoredChunk> hits = backend.hybridSearch("什么情况下几个进程互相卡住", queryVector(), filter(), 5);

        assertFalse(hits.isEmpty(), "关键词 0 命中但余弦 0.62 高于门槛时，应采信向量结果");
        assertEquals(93, hits.get(0).pageNo());
    }

    @Test
    @DisplayName("关键词有命中时不受该门槛影响（走 RRF 融合）")
    void keywordHitStillUsesRrf() {
        // 关键词有 1 条命中
        ChunkEntity kwChunk = chunk(2L, 100L, 85, "3.5 死锁的原因和必要条件");
        when(chunkRepository.searchByKeyword(anyString(), anyLong(), anyInt()))
                .thenReturn(List.of(kwChunk));
        // 向量路也有 1 条（低分）
        ChunkEntity vecChunk = chunk(3L, 100L, 86, "资源分配图");
        vecChunk.setVector(vectorWithCosine(0.30));
        when(chunkRepository.findVectorizedByCourse(anyLong(), anyInt()))
                .thenReturn(List.of(vecChunk));
        when(documentRepository.findAllById(any()))
                .thenReturn(List.of(doc(100L)));

        List<ScoredChunk> hits = backend.hybridSearch("死锁", queryVector(), filter(), 5);

        assertFalse(hits.isEmpty(), "关键词有命中时应正常返回（门槛只作用于纯向量场景）");
    }

    @Test
    @DisplayName("两条路都空 → 返回空")
    void bothEmptyReturnsEmpty() {
        when(chunkRepository.searchByKeyword(anyString(), anyLong(), anyInt()))
                .thenReturn(List.of());
        when(chunkRepository.findVectorizedByCourse(anyLong(), anyInt()))
                .thenReturn(List.of());

        assertTrue(backend.hybridSearch("红烧肉", queryVector(), filter(), 5).isEmpty());
    }
}
