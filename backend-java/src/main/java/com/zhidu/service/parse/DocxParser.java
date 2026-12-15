package com.zhidu.service.parse;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * DOCX 解析器。
 *
 * <p><b>DOCX 没有固定分页</b>——Word 的"页"是渲染时才算出来的，
 * 文件里没有硬分页信息。所以这里按<b>段落块</b>切"页"：
 * 每积累约 {@value #CHARS_PER_PAGE} 字算一页。
 *
 * <p>这样做的效果：引用显示"第 N 页"时，指的是"第 N 段文本块"，
 * 对 Word 文档是可接受的近似。如果后续要精确，可以改成显示
 * "第 N 节"或直接用段落号。
 */
@Component
public class DocxParser implements DocumentParser {

    private static final Logger log = LoggerFactory.getLogger(DocxParser.class);

    /** DOCX 每虚拟页的字数。约等于 A4 一页正文。 */
    private static final int CHARS_PER_PAGE = 800;

    @Override
    public boolean supports(String extension) {
        return "docx".equalsIgnoreCase(extension) || "doc".equalsIgnoreCase(extension);
    }

    @Override
    public String name() {
        return "poi-docx";
    }

    @Override
    public ParsedDocument parse(InputStream in, String fileName) throws IOException {
        List<ParsedDocument.Page> pages = new ArrayList<>();
        StringBuilder full = new StringBuilder();

        try (XWPFDocument doc = new XWPFDocument(in)) {
            StringBuilder pageBuf = new StringBuilder();
            int pageNo = 0;

            for (XWPFParagraph para : doc.getParagraphs()) {
                String text = para.getText();
                if (text == null || text.isBlank()) {
                    continue;
                }
                String cleaned = cleanText(text);
                if (cleaned.isBlank()) {
                    continue;
                }

                full.append(cleaned).append('\n');

                // 段落之间用换行，让切片器能断句
                if (pageBuf.length() > 0) {
                    pageBuf.append('\n');
                }
                pageBuf.append(cleaned);

                // 攒够一页就切
                if (pageBuf.length() >= CHARS_PER_PAGE) {
                    pageNo++;
                    pages.add(new ParsedDocument.Page(pageNo, pageBuf.toString()));
                    pageBuf.setLength(0);
                }
            }

            // 收尾：剩余不足一页的内容
            if (pageBuf.length() > 0) {
                pageNo++;
                pages.add(new ParsedDocument.Page(pageNo, pageBuf.toString()));
            }
        }

        log.info("DOCX {} 解析完成：{} 个虚拟页，共 {} 字",
                fileName, pages.size(), full.length());

        return new ParsedDocument(fileName, "docx", pages.size(), pages, full.toString());
    }

    private String cleanText(String text) {
        String s = text.replace("\r\n", "\n").replace('\r', '\n');
        s = s.replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "");
        s = s.replaceAll("[ \\t]{2,}", " ");
        return s.strip();
    }
}
