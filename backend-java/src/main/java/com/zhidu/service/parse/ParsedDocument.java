package com.zhidu.service.parse;

import java.io.InputStream;
import java.util.List;

/**
 * 文档解析结果的统一抽象。
 *
 * <p><b>为什么要有这一层</b>：不同格式的"页"概念不一样——
 * PPTX 是 slide、PDF 是 page、DOCX 没有页。如果不统一，
 * 上层切片逻辑就要为每种格式写一遍分支。
 *
 * <p>统一成 {@link Page}（页码 + 文本）后，切片器只处理一种输入，
 * 页码也能一路带到 {@code chunks.page_no}，最终映射到引用的"第 93 页"。
 */
public record ParsedDocument(
        String fileName,
        String format,
        int pageCount,
        List<Page> pages,
        String fullText
) {

    /**
     * 一页（或一个 slide）的文本。
     *
     * @param pageNo 页码，从 1 开始。<b>必须是真实的物理页/slide 号</b>，
     *               否则引用点不回原文
     * @param text   该页的纯文本
     */
    public record Page(int pageNo, String text) {
        public boolean isBlank() {
            return text == null || text.isBlank();
        }
    }

    public int totalChars() {
        return pages.stream().mapToInt(p -> p.text() == null ? 0 : p.text().length()).sum();
    }

    public int nonBlankPageCount() {
        return (int) pages.stream().filter(p -> !p.isBlank()).count();
    }
}
