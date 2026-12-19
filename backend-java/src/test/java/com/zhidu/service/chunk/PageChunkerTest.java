package com.zhidu.service.chunk;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.zhidu.service.parse.DocxParser;
import com.zhidu.service.parse.OcrService;
import com.zhidu.service.parse.ParseService;
import com.zhidu.service.parse.ParsedDocument;
import com.zhidu.service.parse.PdfParser;
import com.zhidu.service.parse.PptxParser;

/**
 * 按页切片测试——验证"页码不会串"这个核心要求。
 *
 * <p>这是引用功能的根基：如果一个 chunk 的页码是错的，
 * 用户点"第 93 页"跳过去看到的是别的内容，整个引用机制就失效了。
 */
class PageChunkerTest {

    private static final Path COURSEWARE_DIR = Path.of("..", "shared-data", "课件");

    private final PageChunker chunker = new PageChunker();

    private ParsedDocument parseReal(String fileName) throws IOException {
        Path file = COURSEWARE_DIR.resolve(fileName);
        ParseService service = new ParseService(List.of(new PptxParser(), new PdfParser(new OcrService(false, "tesseract", "chi_sim+eng", 2)), new DocxParser()));
        try (InputStream in = Files.newInputStream(file)) {
            return service.parse(in, fileName);
        }
    }

    @Test
    @DisplayName("短页（封面/目录）被跳过，不占检索名额")
    void skipsShortPages() {
        ParsedDocument doc = new ParsedDocument("t.pptx", "pptx", 3, List.of(
                new ParsedDocument.Page(1, "Tu3-6"),                   // 纯图题编号，跳过
                new ParsedDocument.Page(2, "这是一段足够长的正文内容，" +
                        "用于验证短页过滤逻辑是否生效，需要有二十个字以上。"),
                new ParsedDocument.Page(3, "")),                       // 空，跳过
                "");
        List<PageChunker.PageChunk> chunks = chunker.chunk(doc);

        assertEquals(1, chunks.size(), "只应保留第 2 页");
        assertEquals(2, chunks.get(0).pageNo());
    }

    @Test
    @DisplayName("短但有意义的页必须保留（实测踩过的坑）")
    void keepsShortButMeaningfulPages() {
        // 第一版按「长度 < 20」过滤，把下面这些真内容误删了。
        // 改成语义判断后必须全部保留。
        ParsedDocument doc = new ParsedDocument("t.pptx", "pptx", 4, List.of(
                new ParsedDocument.Page(1, "分配不合理：死结、纠纷"),
                new ParsedDocument.Page(2, "已经是死结，想办法解开"),
                new ParsedDocument.Page(3, "LLF算法"),
                new ParsedDocument.Page(4, "图3-5 实时进程调度四种情况")),
                "");
        List<PageChunker.PageChunk> chunks = chunker.chunk(doc);

        assertEquals(4, chunks.size(), "4 页短内容都应该保留，实际 " + chunks.size());
        for (int i = 0; i < 4; i++) {
            assertEquals(i + 1, chunks.get(i).pageNo());
        }
        System.out.println("短页保留验证: 4/4 通过");
    }

    @Test
    @DisplayName("纯图题编号被识别为样板内容")
    void detectsBoilerplate() {
        for (String s : List.of("Tu3-6", "Tu3-11", "图3-5", "Figure 2-1",
                "(a)", "（一）", "12", "-3-", "...")) {
            assertTrue(chunker.isBoilerplate(s), "应识别为样板: " + s);
        }
        for (String s : List.of("图3-5 实时进程调度四种情况", "LLF算法",
                "分配不合理：死结、纠纷", "死锁的四个必要条件")) {
            assertFalse(chunker.isBoilerplate(s), "不应识别为样板: " + s);
        }
    }

    @Test
    @DisplayName("长页在页内切分，但页码保持一致")
    void splitsLongPageKeepingPageNo() {
        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            longText.append("这是第").append(i).append("句用于测试的正文内容，需要足够长。");
        }

        ParsedDocument doc = new ParsedDocument("t.pptx", "pptx", 1,
                List.of(new ParsedDocument.Page(42, longText.toString())),
                longText.toString());

        List<PageChunker.PageChunk> chunks = chunker.chunk(doc);
        assertTrue(chunks.size() > 1, "长页应被切成多块，实际 " + chunks.size());

        // 关键：所有块的页码都必须是 42
        for (PageChunker.PageChunk c : chunks) {
            assertEquals(42, c.pageNo(), "同页切出的块页码必须一致");
        }

        // index 应该递增，用于稳定排序
        for (int i = 0; i < chunks.size(); i++) {
            assertEquals(i, chunks.get(i).index());
        }
    }

    @Test
    @DisplayName("真实课件：chunk 页码与原文页对应")
    void realCoursewarePageMapping() throws IOException {
        Path file = COURSEWARE_DIR.resolve("第3章 处理机调度与死锁.pptx");
        if (!Files.exists(file)) {
            return;
        }

        ParsedDocument doc = parseReal("第3章 处理机调度与死锁.pptx");
        List<PageChunker.PageChunk> chunks = chunker.chunk(doc);

        System.out.println("\n=== 真实课件切片 ===");
        System.out.println("页数: " + doc.pageCount());
        System.out.println("chunk 数: " + chunks.size());
        System.out.println("平均每页: " + String.format("%.2f", (double) chunks.size() / doc.pageCount()));

        // 有效页（非空、非纯图题编号）应该都被保留
        long meaningfulPages = doc.pages().stream()
                .filter(p -> p.text() != null && !p.text().isBlank())
                .filter(p -> !chunker.isBoilerplate(p.text()))
                .count();
        long keptPages = chunks.stream()
                .map(PageChunker.PageChunk::pageNo)
                .distinct()
                .count();
        System.out.println("有效页数: " + meaningfulPages + "，保留页数: " + keptPages);
        assertEquals(meaningfulPages, keptPages,
                "每个有效页都应该至少有一个 chunk");

        // 每页至少一个 chunk（有效页）
        Map<Integer, Long> perPage = chunks.stream()
                .collect(Collectors.groupingBy(PageChunker.PageChunk::pageNo, Collectors.counting()));
        System.out.println("有 chunk 的页数: " + perPage.size());

        // 关键验证：第 93 页的 chunk 必须包含「死锁」
        List<PageChunker.PageChunk> p93 = chunks.stream()
                .filter(c -> c.pageNo() == 93)
                .toList();
        assertFalse(p93.isEmpty(), "第 93 页应该有 chunk");

        String p93Text = p93.stream().map(PageChunker.PageChunk::text)
                .collect(Collectors.joining(" "));
        assertTrue(p93Text.contains("死锁"),
                "第 93 页的 chunk 应包含「死锁」，实际: " + p93Text);
        System.out.println("第 93 页 chunk 内容: " + p93Text.substring(0, Math.min(100, p93Text.length())));

        // chunk 长度不能超过上限
        for (PageChunker.PageChunk c : chunks) {
            assertTrue(c.text().length() <= ChineseChunker.DEFAULT_MAX,
                    "chunk 长度 " + c.text().length() + " 超过上限");
        }
    }

    @Test
    @DisplayName("页码分布合理：没有某个 chunk 跨页")
    void noChunkSpansPages() throws IOException {
        Path file = COURSEWARE_DIR.resolve("第3章 处理机调度与死锁.pptx");
        if (!Files.exists(file)) {
            return;
        }

        ParsedDocument doc = parseReal("第3章 处理机调度与死锁.pptx");
        List<PageChunker.PageChunk> chunks = chunker.chunk(doc);

        // 每个 chunk 的文本必须能在其声称的页码里找到
        int checked = 0;
        for (PageChunker.PageChunk c : chunks) {
            ParsedDocument.Page page = doc.pages().stream()
                    .filter(p -> p.pageNo() == c.pageNo())
                    .findFirst().orElse(null);
            assertNotNull(page, "找不到页码 " + c.pageNo());

            // 取 chunk 的前 30 字，应该出现在该页原文里
            String probe = c.text().substring(0, Math.min(30, c.text().length()))
                    .replaceAll("\\s+", "");
            String pageNorm = page.text().replaceAll("\\s+", "");
            assertTrue(pageNorm.contains(probe),
                    "第 " + c.pageNo() + " 页的 chunk 内容对不上原文。probe=" + probe);
            checked++;
            if (checked >= 50) {
                break; // 抽查 50 个即可
            }
        }
        System.out.println("页码-内容一致性抽查: " + checked + " 个 chunk 全部通过");
    }
}
