package com.zhidu.service.parse;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 用真实课件测解析器。
 *
 * <p>课件在 {@code shared-data/课件/}（不进 git）。文件不存在时跳过测试，
 * 这样 CI/队友机器上不会因缺文件而失败。
 */
class RealCoursewareParseTest {

    private static final Path COURSEWARE_DIR =
            Path.of("..", "shared-data", "课件");

    private ParsedDocument parse(String fileName) throws IOException {
        Path file = COURSEWARE_DIR.resolve(fileName);
        assertTrue(Files.exists(file), "课件不存在: " + file.toAbsolutePath());

        ParseService service = new ParseService(List.of(new PptxParser(), new PdfParser(ocrOff()), new DocxParser()));
        try (InputStream in = Files.newInputStream(file)) {
            return service.parse(in, fileName);
        }
    }

    /**
     * 关闭 OCR 的 PDF 解析器。
     *
     * <p>这些用例测的是**文本层解析与页码**，不该依赖本机有没有装 tesseract。
     * 显式传 enabled=false，让扫描件分支不参与，结果在任何机器上都一致。
     */
    private static OcrService ocrOff() {
        return new OcrService(false, "tesseract", "chi_sim+eng", 2);
    }

    @Test
    @DisplayName("第3章 死锁课件：页码与内容都对得上")
    void parseChapter3Deadlock() throws IOException {
        Path file = COURSEWARE_DIR.resolve("第3章 处理机调度与死锁.pptx");
        if (!Files.exists(file)) {
            System.out.println("跳过：课件不在 " + file.toAbsolutePath());
            return;
        }

        ParsedDocument doc = parse("第3章 处理机调度与死锁.pptx");

        System.out.println("=== 解析结果 ===");
        System.out.println("格式: " + doc.format());
        System.out.println("页数: " + doc.pageCount());
        System.out.println("有内容页: " + doc.nonBlankPageCount());
        System.out.println("总字数: " + doc.totalChars());

        assertTrue(doc.pageCount() > 100, "应该 >100 个 slide，实际 " + doc.pageCount());
        assertTrue(doc.totalChars() > 10000, "应该 >1 万字，实际 " + doc.totalChars());

        // 关键验证：第 93 页应该有「四个必要条件」
        ParsedDocument.Page p93 = doc.pages().stream()
                .filter(p -> p.pageNo() == 93)
                .findFirst().orElseThrow();
        System.out.println("\n=== 第 93 页内容 ===");
        System.out.println(p93.text());

        assertTrue(p93.text().contains("死锁"),
                "第 93 页应提到死锁，实际内容: " + p93.text());
        assertTrue(p93.text().contains("必要"),
                "第 93 页应提到必要条件");

        // 四个条件应该都在同一页
        assertTrue(p93.text().contains("互斥"), "应有「互斥」");
        assertTrue(p93.text().contains("环路"), "应有「环路等待」");

        // 验证占位符被清掉
        assertFalse(p93.text().contains("<编号>"), "占位符 <编号> 应被清理");
    }

    @Test
    @DisplayName("所有 slide 都有非空页码且连续")
    void pageNumbersAreSequential() throws IOException {
        Path file = COURSEWARE_DIR.resolve("第3章 处理机调度与死锁.pptx");
        if (!Files.exists(file)) {
            return;
        }

        ParsedDocument doc = parse("第3章 处理机调度与死锁.pptx");

        for (int i = 0; i < doc.pages().size(); i++) {
            assertEquals(i + 1, doc.pages().get(i).pageNo(),
                    "第 " + (i + 1) + " 个 page 的 pageNo 应该是 " + (i + 1));
        }
        System.out.println("页码连续性: 通过（" + doc.pages().size() + " 页）");
    }

    @Test
    @DisplayName("规划复习的素材：考点分布合理")
    void keyPointsAreFindable() throws IOException {
        Path file = COURSEWARE_DIR.resolve("第3章 处理机调度与死锁.pptx");
        if (!Files.exists(file)) {
            return;
        }

        ParsedDocument doc = parse("第3章 处理机调度与死锁.pptx");

        record KP(String keyword, String label) {
        }
        List<KP> points = List.of(
                new KP("死锁", "死锁"),
                new KP("银行家", "银行家算法"),
                new KP("时间片", "时间片轮转"),
                new KP("优先级", "优先级调度"));

        System.out.println("\n=== 考点分布 ===");
        for (KP kp : points) {
            List<Integer> pages = doc.pages().stream()
                    .filter(p -> p.text().contains(kp.keyword()))
                    .map(ParsedDocument.Page::pageNo)
                    .toList();
            System.out.printf("  %-12s 出现在 %d 页: %s%n",
                    kp.label(), pages.size(),
                    pages.size() > 8 ? pages.subList(0, 8) + "..." : pages);
            assertTrue(pages.size() > 0, kp.label() + " 应该至少出现一次");
        }
    }

    @Test
    @DisplayName("不支持 .ppt，报错信息包含转换命令")
    void rejectsPptWithHelpfulMessage() {
        ParseService service = new ParseService(List.of(new PptxParser(), new PdfParser(ocrOff()), new DocxParser()));
        var e = assertThrows(ParseService.UnsupportedFormatException.class,
                () -> service.parse(InputStream.nullInputStream(), "第1章.ppt"));
        assertTrue(e.getMessage().contains("pptx"), "错误信息应提示转换命令");
        assertTrue(e.getMessage().contains("soffice"), "应给出具体命令");
        System.out.println("拒绝 .ppt 的提示: " + e.getMessage());
    }

    @Test
    @DisplayName("不支持 txt")
    void rejectsUnknownFormat() {
        ParseService service = new ParseService(List.of(new PptxParser(), new PdfParser(ocrOff()), new DocxParser()));
        var e = assertThrows(ParseService.UnsupportedFormatException.class,
                () -> service.parse(InputStream.nullInputStream(), "readme.txt"));
        assertTrue(e.getMessage().contains("不支持"), e.getMessage());
    }

    @Test
    @DisplayName("空文件报错而不是静默成功")
    void rejectsEmptyContent() {
        ParseService service = new ParseService(List.of(new PptxParser(), new PdfParser(ocrOff()), new DocxParser()));
        // POI 对零字节文件抛 EmptyFileException（RuntimeException 子类）
        // 关键是要"报错"，而不是静默返回一个空文档
        assertThrows(RuntimeException.class, () -> {
            try (InputStream in = InputStream.nullInputStream()) {
                service.parse(in, "empty.pptx");
            }
        });
    }

    @Test
    @DisplayName("全部课件都能解析（回归）")
    void parseAllCourseware() throws IOException {
        if (!Files.exists(COURSEWARE_DIR)) {
            return;
        }
        List<Path> files;
        try (var s = Files.list(COURSEWARE_DIR)) {
            files = s.filter(p -> p.toString().endsWith(".pptx"))
                    .sorted(Comparator.comparing(Path::getFileName))
                    .toList();
        }
        if (files.isEmpty()) {
            return;
        }

        ParseService service = new ParseService(List.of(new PptxParser(), new PdfParser(ocrOff()), new DocxParser()));
        System.out.println("\n=== 全部课件解析 ===");
        int totalPages = 0;
        int totalChars = 0;
        for (Path f : files) {
            try (InputStream in = Files.newInputStream(f)) {
                ParsedDocument doc = service.parse(in, f.getFileName().toString());
                totalPages += doc.pageCount();
                totalChars += doc.totalChars();
                System.out.printf("  %-30s %4d 页  %6d 字%n",
                        f.getFileName(), doc.pageCount(), doc.totalChars());
                assertTrue(doc.pageCount() > 0);
                assertTrue(doc.totalChars() > 500);
            }
        }
        System.out.printf("  %-30s %4d 页  %6d 字%n", "合计", totalPages, totalChars);
        assertTrue(totalPages > 1000, "全部课件应该 >1000 页");
    }
}
