package com.zhidu.service.search;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.zhidu.entity.DocumentEntity;
import com.zhidu.repository.ChunkRepository;
import com.zhidu.repository.DocumentRepository;

/**
 * 真实检索测试：需要 MySQL 里已有入库+向量化的数据。
 *
 * <p>运行前提：
 * <pre>
 *   1. MySQL 跑着且有数据（跑过 scripts/e2e-ingest-test.py）
 *   2. 加 -Dzhidu.integration=true 才执行
 * </pre>
 *
 * <p><b>这个测试的意义</b>：命令行查中文会因编码出问题，
 * 用 Java 直接查能排除干扰，确认问题到底在数据、索引还是 SQL。
 */
@SpringBootTest
@EnabledIfSystemProperty(named = "zhidu.integration", matches = "true")
class RealSearchIntegrationTest {

    @Autowired
    private ChunkRepository chunkRepository;

    @Autowired
    private DocumentRepository documentRepository;

    @Autowired
    private MysqlMemorySearchBackend searchBackend;

    @Test
    @DisplayName("数据确实入库了")
    void dataExists() {
        long total = chunkRepository.count();
        System.out.println("chunks 总数: " + total);
        assertTrue(total > 0, "应该已入库");

        List<DocumentEntity> docs = documentRepository.findAll();
        System.out.println("documents 数量: " + docs.size());
        for (DocumentEntity d : docs) {
            System.out.printf("  id=%d name=%s pageCount? chunks=%d vectorStatus=%s%n",
                    d.getId(), d.getName(), d.getChunkCount(), d.getVectorStatus());
        }
    }

    @Test
    @DisplayName("第 93 页内容正确且含关键词")
    void page93Content() {
        var all = chunkRepository.findAll();
        var p93 = all.stream().filter(c -> c.getPageNo() != null && c.getPageNo() == 93).toList();
        assertFalse(p93.isEmpty(), "应该有第 93 页");

        String text = p93.get(0).getText();
        System.out.println("第 93 页内容前 80 字: " + text.substring(0, Math.min(80, text.length())));

        assertTrue(text.contains("死锁"), "第 93 页应含「死锁」，实际: " + text.substring(0, 60));
        assertTrue(text.contains("必要"), "应含「必要」");
        assertTrue(text.contains("互斥"), "应含「互斥」");
    }

    @Test
    @DisplayName("【核心】ngram 全文检索能查到中文")
    void keywordSearchWorks() {
        Long courseId = null;  // 测试数据没有关联课程，用 null 表示不限

        System.out.println("\n=== 直接测 SQL（Java 侧，无 shell 编码干扰）===");
        var hits = chunkRepository.searchByKeywordAll("死锁", 5);
        System.out.println("searchByKeyword('死锁') → " + hits.size() + " 条");
        for (var h : hits) {
            System.out.printf("  page=%s score? text=%s%n",
                    h.getPageNo(), h.getText().substring(0, Math.min(50, h.getText().length())));
        }
        assertFalse(hits.isEmpty(),
                "ngram 全文检索应该能查到「死锁」。如果为 0，说明 ngram 索引没建好或字符集有问题");
    }

    @Test
    @DisplayName("向量检索能返回结果")
    void vectorSearchWorks() {
        // 用一个已知相关的查询向量
        // 这里没法调 embedding（测试环境可能没 Key），所以直接用第 93 页自己的向量自测
        var all = chunkRepository.findAll();
        var withVector = all.stream()
                .filter(c -> c.getVector() != null && c.getPageNo() != null && c.getPageNo() == 93)
                .findFirst()
                .orElse(null);

        assertNotNull(withVector, "第 93 页应该已向量化");

        float[] queryVec = com.zhidu.service.vector.VectorCodec.toFloats(withVector.getVector());
        SearchFilter filter = new SearchFilter(1L, List.of(), List.of(), false);

        var results = searchBackend.vectorSearch(queryVec, filter, 5);
        System.out.println("\n=== 向量检索（用第 93 页自己的向量查询）===");
        System.out.println("返回 " + results.size() + " 条");
        for (var r : results) {
            System.out.printf("  page=%s score=%.4f source=%s%n", r.pageNo(), r.score(), r.source());
        }
        assertFalse(results.isEmpty(), "向量检索应该有结果");
        // 自己查自己应该排第一
        assertEquals(93, results.get(0).pageNo(), "用第 93 页的向量查，第 93 页应排第一");
    }

    @Test
    @DisplayName("混合检索（RRF 融合）")
    void hybridSearchWorks() {
        var all = chunkRepository.findAll();
        var p93 = all.stream()
                .filter(c -> c.getVector() != null && c.getPageNo() != null && c.getPageNo() == 93)
                .findFirst().orElse(null);
        assertNotNull(p93);

        float[] queryVec = com.zhidu.service.vector.VectorCodec.toFloats(p93.getVector());
        SearchFilter filter = new SearchFilter(1L, List.of(), List.of(), false);

        var results = searchBackend.hybridSearch("死锁", queryVec, filter, 6);
        System.out.println("\n=== 混合检索 ===");
        System.out.println("返回 " + results.size() + " 条");
        for (var r : results) {
            System.out.printf("  page=%s score=%.4f source=%s%n", r.pageNo(), r.score(), r.source());
        }
        assertFalse(results.isEmpty(), "混合检索应该有结果");
    }
}
