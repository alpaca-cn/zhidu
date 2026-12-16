package com.zhidu.service.search;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RrfFusionTest {

    private final RrfFusion fusion = new RrfFusion();

    private ScoredChunk chunk(long id, double score, String source) {
        return new ScoredChunk(id, 1L, 1L, "test.pptx", 1, "text-" + id, score, source);
    }

    @Test
    @DisplayName("空输入返回空列表")
    void emptyInput() {
        assertTrue(fusion.fuse(5).isEmpty());
        assertTrue(fusion.fuse(5, List.of(), List.of()).isEmpty());
    }

    @Test
    @DisplayName("单路召回应保持原顺序")
    void singleListKeepsOrder() {
        List<ScoredChunk> a = List.of(chunk(1, 0.9, "keyword"), chunk(2, 0.8, "keyword"));
        List<ScoredChunk> out = fusion.fuse(5, a);
        assertEquals(2, out.size());
        assertEquals(1L, out.get(0).chunkId());
        assertEquals(2L, out.get(1).chunkId());
    }

    @Test
    @DisplayName("两路都排第一的项融合后排第一")
    void bothFirstWins() {
        List<ScoredChunk> kw = List.of(chunk(10, 1.0, "keyword"), chunk(20, 0.5, "keyword"));
        List<ScoredChunk> vec = List.of(chunk(10, 1.0, "vector"), chunk(30, 0.5, "vector"));

        List<ScoredChunk> out = fusion.fuse(5, kw, vec);
        assertEquals(10L, out.get(0).chunkId(), "两路都排第一的应融合为第一");
        assertEquals(3, out.size(), "去重后应该有 3 个不同切片");
    }

    @Test
    @DisplayName("只在一路出现的项也会保留")
    void unionKeepsAll() {
        List<ScoredChunk> kw = List.of(chunk(1, 1.0, "keyword"));
        List<ScoredChunk> vec = List.of(chunk(2, 1.0, "vector"));
        List<ScoredChunk> out = fusion.fuse(5, kw, vec);
        assertEquals(2, out.size());
    }

    @Test
    @DisplayName("topK 截断生效")
    void respectsTopK() {
        List<ScoredChunk> kw = List.of(
                chunk(1, 0.9, "keyword"), chunk(2, 0.8, "keyword"),
                chunk(3, 0.7, "keyword"), chunk(4, 0.6, "keyword"));
        assertEquals(2, fusion.fuse(2, kw).size());
    }

    @Test
    @DisplayName("融合后的分数按降序排列")
    void sortedDescending() {
        List<ScoredChunk> kw = List.of(chunk(1, 0.9, "k"), chunk(2, 0.8, "k"), chunk(3, 0.7, "k"));
        List<ScoredChunk> vec = List.of(chunk(3, 0.9, "v"), chunk(2, 0.8, "v"), chunk(1, 0.7, "v"));
        List<ScoredChunk> out = fusion.fuse(10, kw, vec);
        for (int i = 1; i < out.size(); i++) {
            assertTrue(out.get(i - 1).score() >= out.get(i).score(), "分数应降序");
        }
    }

    @Test
    @DisplayName("同一项在两路中排名相同时，分数应高于只在一路的项")
    void crossListBonus() {
        List<ScoredChunk> kw = List.of(chunk(1, 1.0, "k"), chunk(2, 0.9, "k"));
        List<ScoredChunk> vec = List.of(chunk(1, 1.0, "v"), chunk(9, 0.9, "v"));
        List<ScoredChunk> out = fusion.fuse(10, kw, vec);

        double scoreOf1 = out.stream().filter(c -> c.chunkId() == 1L).findFirst().orElseThrow().score();
        double scoreOf2 = out.stream().filter(c -> c.chunkId() == 2L).findFirst().orElseThrow().score();
        assertTrue(scoreOf1 > scoreOf2, "两路都命中的应得分更高");
    }
}
