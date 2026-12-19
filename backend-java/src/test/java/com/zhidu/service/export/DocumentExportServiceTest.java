package com.zhidu.service.export;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.zhidu.entity.ChunkEntity;
import com.zhidu.entity.DocumentEntity;

/**
 * 导出排版：页序、空页兜底、文件名、中文文件名编码。
 *
 * <p>这几件事错一个用户就拿到一个坏文件，而且很难在浏览器里发现
 * （下载下来的 md 看着"有点像"，但页序乱了或者标题变成了下划线）。
 * 所以全部锁在纯函数单测里。
 */
class DocumentExportServiceTest {

    private final DocumentExportService svc = new DocumentExportService();

    private static DocumentEntity doc(String name, String ext) {
        DocumentEntity d = new DocumentEntity();
        d.setId(9L);
        d.setName(name);
        d.setExt(ext);
        d.setOwnerId(1L);
        d.setCourseId(1L);
        d.setScope(DocumentEntity.Scope.COURSE);
        return d;
    }

    private static ChunkEntity chunk(Integer page, Integer idx, String text) {
        ChunkEntity c = new ChunkEntity();
        c.setPageNo(page);
        c.setChunkIndex(idx);
        c.setText(text);
        return c;
    }

    @Test
    @DisplayName("Markdown：页标题前后都有空行（否则粘到别的编辑器会粘成一行）")
    void pageHeadingIsBlankLineSeparated() {
        String md = svc.render(doc("a.pptx", "pptx"),
                List.of(chunk(1, 0, "第一页正文"), chunk(2, 0, "第二页正文")),
                DocumentExportService.Format.MARKDOWN).content();

        // 上一页正文与下一页标题之间必须是空行，而不是只隔一个 \n
        assertTrue(md.contains("第一页正文\n\n## 第 2 页"),
                "页正文与下一页标题之间缺空行，实际片段: "
                        + md.substring(md.indexOf("第一页正文"), Math.min(md.length(),
                                md.indexOf("第一页正文") + 30)));
        // 标题后面也要空行，紧跟正文
        assertTrue(md.contains("## 第 2 页\n\n第二页正文"));
    }

    @Test
    @DisplayName("Markdown：标题取原文件名去扩展名，每页一个二级标题，页序升序")
    void markdownLayout() {
        List<ChunkEntity> chunks = List.of(
                chunk(118, 0, "银行家算法"),
                chunk(93, 1, "四个必要条件"),
                chunk(93, 0, "死锁的定义"));

        var r = svc.render(doc("第3章 死锁.pptx", "pptx"), chunks,
                DocumentExportService.Format.MARKDOWN);

        String md = r.content();
        // 标题是第一行的 # 标题，不是 "第3章 死锁.pptx"
        assertTrue(md.startsWith("# 第3章 死锁\n"), "实际开头: " + md.substring(0, 40));
        assertFalse(md.contains(".pptx"), "标题不该带扩展名");

        // 页序：93 在 118 之前，即使传入顺序是乱的
        int p93 = md.indexOf("## 第 93 页");
        int p118 = md.indexOf("## 第 118 页");
        assertTrue(p93 > 0 && p118 > 0, "两页标题都要在");
        assertTrue(p93 < p118, "93 页必须排在 118 页前面");

        // 同页多切片按 chunkIndex 拼，中间换行
        assertTrue(md.contains("死锁的定义\n四个必要条件"));

        assertEquals("第3章 死锁.md", r.fileName());
        assertTrue(r.contentType().startsWith("text/markdown"));
    }

    @Test
    @DisplayName("Markdown：pageNo 为 null 的切片兜底成第 1 页，且排在最前")
    void nullPageBecomesPageOne() {
        List<ChunkEntity> chunks = List.of(
                chunk(50, 0, "第50页内容"),
                chunk(null, 0, "无页码内容"));

        String md = svc.render(doc("a.docx", "docx"), chunks,
                DocumentExportService.Format.MARKDOWN).content();

        int p1 = md.indexOf("## 第 1 页");
        int p50 = md.indexOf("## 第 50 页");
        assertTrue(p1 > 0, "null 页码要变成第 1 页");
        assertTrue(p1 < p50, "第 1 页排最前");
        assertTrue(md.contains("无页码内容"));
    }

    @Test
    @DisplayName("纯文本：不加 # 标题，用分隔线标页")
    void textLayout() {
        var r = svc.render(doc("讲义.pdf", "pdf"),
                List.of(chunk(2, 0, "正文")), DocumentExportService.Format.TEXT);

        String txt = r.content();
        assertTrue(txt.startsWith("讲义\n"), "纯文本首行是裸标题");
        assertFalse(txt.contains("##"), "纯文本不该出现 Markdown 标题");
        assertTrue(txt.contains("--- 第 2 页 ---"));
        assertTrue(txt.contains("正文"));
        assertEquals("讲义.txt", r.fileName());
        assertTrue(r.contentType().startsWith("text/plain"));
    }

    @Test
    @DisplayName("切片为空（解析中/失败）时给出明确提示，而不是空白文件")
    void emptyDocumentExplainsItself() {
        var r = svc.render(doc("空.pptx", "pptx"), List.of(),
                DocumentExportService.Format.MARKDOWN);

        assertTrue(r.content().contains("暂无解析文本"));
        assertTrue(r.content().startsWith("# 空"), "标题仍要在，用户才知道导的是哪份");
        assertEquals("空.md", r.fileName());
    }

    @Test
    @DisplayName("文件名：去掉扩展名但保留点开头的名字，长度超限的点不切")
    void stripExtensionRules() {
        assertEquals("第3章 死锁", DocumentExportService.stripExtension("第3章 死锁.pptx"));
        assertEquals("README", DocumentExportService.stripExtension("README"));
        // 点开头 + 无扩展名：不能切空
        assertEquals(".gitignore", DocumentExportService.stripExtension(".gitignore"));
        // 句子里带点但不是扩展名（点后超过 8 字符）不切
        assertEquals("1.1 什么是操作系统 概述",
                DocumentExportService.stripExtension("1.1 什么是操作系统 概述"));
        assertEquals("document", DocumentExportService.stripExtension("   "));
        assertEquals("document", DocumentExportService.stripExtension(null));
    }

    @Test
    @DisplayName("Content-Disposition：中文文件名用 RFC 5987 编码，同时给 ASCII 兜底")
    void chineseFileNameIsRfc5987Encoded() {
        String cd = DocumentExportService.contentDisposition("第3章 死锁.md");

        assertTrue(cd.startsWith("attachment; "), "必须是附件下载");
        // 兜底名里不能残留中文，否则 Tomcat 按 ISO-8859-1 写出去就乱码
        String fallback = cd.substring(cd.indexOf("filename=\"") + 10, cd.indexOf("\"; filename*="));
        assertTrue(fallback.matches("[\\x20-\\x7E]*"), "兜底名必须纯 ASCII，实际: " + fallback);

        // RFC 5987 段要能还原出原文
        String encoded = cd.substring(cd.indexOf("filename*=UTF-8''") + 17);
        String decoded = java.net.URLDecoder.decode(encoded, java.nio.charset.StandardCharsets.UTF_8);
        assertEquals("第3章 死锁.md", decoded);
        assertFalse(encoded.contains("+"), "RFC 5987 的空格必须是 %20 不是 +");
    }

    @Test
    @DisplayName("Content-Disposition：英文名也能正常编码，特殊字符不破引号")
    void asciiAndQuoteSafety() {
        String cd = DocumentExportService.contentDisposition("a \"b\" (c).md");
        String fallback = cd.substring(cd.indexOf("filename=\"") + 10, cd.indexOf("\"; filename*="));
        assertFalse(fallback.contains("\""), "兜底名里的双引号会截断 header");
        assertTrue(fallback.endsWith(".md"));
    }

    @Test
    @DisplayName("format 参数：空值默认 markdown，未知值抛 400 而不是静默降级")
    void parseFormat() {
        assertEquals(DocumentExportService.Format.MARKDOWN,
                DocumentExportService.parseFormat(null));
        assertEquals(DocumentExportService.Format.MARKDOWN,
                DocumentExportService.parseFormat("  "));
        assertEquals(DocumentExportService.Format.MARKDOWN,
                DocumentExportService.parseFormat("MD"));
        assertEquals(DocumentExportService.Format.TEXT,
                DocumentExportService.parseFormat("txt"));
        assertEquals(DocumentExportService.Format.TEXT,
                DocumentExportService.parseFormat("plain"));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> DocumentExportService.parseFormat("pdf"));
        assertTrue(e.getMessage().contains("不支持"));
    }

    @Test
    @DisplayName("超长文档截断到上限，并在文末留痕（不静默丢内容）")
    void truncationIsAnnounced() {
        String huge = "字".repeat(DocumentExportService.MAX_EXPORT_CHARS);

        var r = svc.render(doc("巨无霸.txt", "txt"),
                List.of(chunk(1, 0, huge)), DocumentExportService.Format.TEXT);

        assertTrue(r.content().contains("已截断"));
        // 头部 + 上限 + 提示，不该远超上限
        assertTrue(r.content().length() < DocumentExportService.MAX_EXPORT_CHARS + 500);
    }

    @Test
    @DisplayName("chunks 传 null 不炸（等价于空文档）")
    void nullChunksTolerated() {
        var r = svc.render(doc("a.md", "md"), null,
                DocumentExportService.Format.MARKDOWN);
        assertTrue(r.content().contains("暂无解析文本"));
    }

    @Test
    @DisplayName("doc.name 为 null 时文件名兜底为 document")
    void nullNameFallback() {
        var r = svc.render(doc(null, null), List.of(chunk(1, 0, "x")),
                DocumentExportService.Format.MARKDOWN);
        assertEquals("document.md", r.fileName());
    }
}
