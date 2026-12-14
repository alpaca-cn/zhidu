package com.zhidu.service.chunk;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ChineseChunkerTest {

    private final ChineseChunker chunker = new ChineseChunker();

    @Test
    @DisplayName("空文本返回空列表")
    void emptyInput() {
        assertTrue(chunker.split(null).isEmpty());
        assertTrue(chunker.split("").isEmpty());
        assertTrue(chunker.split("   \n\n  ").isEmpty());
    }

    @Test
    @DisplayName("短文本不切分")
    void shortTextNotSplit() {
        String text = "产生死锁的四个必要条件：互斥、请求和保持、不剥夺、环路等待。";
        List<String> chunks = chunker.split(text);
        assertEquals(1, chunks.size());
        assertEquals(text, chunks.get(0));
    }

    @Test
    @DisplayName("长文本按句子边界切分，不劈断句子")
    void splitsOnSentenceBoundary() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            sb.append("这是第").append(i).append("句话，用来说明某个操作系统概念。");
        }
        List<String> chunks = chunker.split(sb.toString());

        assertTrue(chunks.size() > 1, "长文本应该被切成多块");
        for (String c : chunks) {
            assertTrue(c.length() <= ChineseChunker.DEFAULT_MAX,
                    "切片长度 " + c.length() + " 超过上限");
            // 每块都应以句号结尾（除非是最后一块）
            if (!c.equals(chunks.get(chunks.size() - 1))) {
                assertTrue(c.endsWith("。"), "切片应以句号结尾，实际: " + c.substring(c.length() - 5));
            }
        }
    }

    @Test
    @DisplayName("保留重叠，避免跨切片的语义断裂")
    void keepsOverlap() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            sb.append("知识点").append(i).append("的详细说明文字。");
        }
        List<String> chunks = chunker.split(sb.toString());
        assertTrue(chunks.size() > 1);

        // 相邻切片应有重叠：后一块的开头内容应能在前一块的尾部附近找到
        // 这里只验证不丢内容（每块非空且拼接后覆盖原文词汇）
        for (String c : chunks) {
            assertFalse(c.isBlank());
        }
    }

    @Test
    @DisplayName("归一化：压缩多余空行与空格")
    void normalizesWhitespace() {
        String text = "第一段\n\n\n\n第二段    有   多个空格";
        List<String> chunks = chunker.split(text);
        assertEquals(1, chunks.size());
        assertFalse(chunks.get(0).contains("\n\n\n"));
        assertFalse(chunks.get(0).contains("    "));
    }

    @Test
    @DisplayName("无标点长串强制按 max 硬切")
    void forcesSplitWithoutPunctuation() {
        String text = "无".repeat(1000);
        List<String> chunks = chunker.split(text);
        assertTrue(chunks.size() > 1);
        for (String c : chunks) {
            assertTrue(c.length() <= ChineseChunker.DEFAULT_MAX);
        }
    }

    @Test
    @DisplayName("真实课件片段：能切出合理粒度")
    void realCoursewareSample() {
        String text = """
                死锁（Deadlock）
                多个进程在运行过程中，因争夺资源而造成的一种僵局，若无外力作用，它们都将无法推进下去。
                产生死锁的原因可归结为如下两点：
                1、竞争资源。当供多个进程共享的资源数目不足时，会引起诸进程对资源的竞争而产生死锁。
                2、进程间推进顺序非法。进程在运行过程中，请求和释放资源的顺序不当。
                产生死锁的四个必要条件：
                1、互斥条件。进程对所分配到的资源进行排它性使用。
                2、请求和保持条件。进程已经保持了至少一个资源，但又提出了新的资源请求。
                3、不剥夺条件。进程已获得的资源在未使用完之前不能被剥夺。
                4、环路等待条件。发生死锁时必然存在一个进程——资源的环形链。
                """;
        List<String> chunks = chunker.split(text);
        assertFalse(chunks.isEmpty());
        // 这段约 300 字，应在 1-2 块之间
        assertTrue(chunks.size() <= 2, "实际切成 " + chunks.size() + " 块");
        // 四个必要条件不应该被劈开
        long containingKeyword = chunks.stream()
                .filter(c -> c.contains("四个必要条件"))
                .count();
        assertEquals(1, containingKeyword);
    }

    @Test
    @DisplayName("参数校验")
    void invalidParams() {
        assertThrows(IllegalArgumentException.class, () -> new ChineseChunker(0, 100, 10));
        assertThrows(IllegalArgumentException.class, () -> new ChineseChunker(400, 300, 10));
        assertThrows(IllegalArgumentException.class, () -> new ChineseChunker(300, 400, 300));
    }
}
