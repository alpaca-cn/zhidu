package com.zhidu.service.parse;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * PDF 解析器：PDFBox 逐页提取，保留页码。
 *
 * <p><b>这是对 PaiSmart 一个重要缺陷的修复</b>。PaiSmart 的 PDF 解析强依赖
 * 外部 CLI（{@code lit} 命令），本地没装就直接抛异常：
 * <pre>
 * // PaiSmart ParseService.java:336-339
 * if (!PDF_PARSER_LITEPARSE.equalsIgnoreCase(pdfParsingEngine)) {
 *     throw new IOException("不支持的 PDF 解析引擎: " + pdfParsingEngine);
 * }
 * </pre>
 * 而 {@code lit} 是商业 OCR 工具，比赛中根本装不上——这是它排在第一位的
 * "已知限制"，也是演示最大风险点。
 *
 * <p>本项目改用 Apache PDFBox（POI 依赖已自带，无需额外安装），
 * 纯 Java、零外部依赖，逐页提取还能保留页码。
 *
 * <p><b>能力边界</b>：PDFBox 提取的是 PDF 里的**文本层**。
 * 扫描版 PDF（纯图片）提取不出文字，需要 OCR——这明确列为
 * 本项目未实现部分，演示资料用 PPTX 和文本型 PDF。
 */
@Component
public class PdfParser implements DocumentParser {

    private static final Logger log = LoggerFactory.getLogger(PdfParser.class);

    @Override
    public boolean supports(String extension) {
        return "pdf".equalsIgnoreCase(extension);
    }

    @Override
    public String name() {
        return "pdfbox";
    }

    @Override
    public ParsedDocument parse(InputStream in, String fileName) throws IOException {
        List<ParsedDocument.Page> pages = new ArrayList<>();

        try (PDDocument doc = PDDocument.load(in)) {
            int total = doc.getNumberOfPages();
            log.info("PDF {} 共 {} 页", fileName, total);

            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true); // 按位置排序，避免多栏文本乱序

            int extractedChars = 0;
            for (int pageNo = 1; pageNo <= total; pageNo++) {
                stripper.setStartPage(pageNo);
                stripper.setEndPage(pageNo);
                String text = stripper.getText(doc);
                String cleaned = cleanText(text);
                extractedChars += cleaned.length();
                pages.add(new ParsedDocument.Page(pageNo, cleaned));
            }

            // 扫描版 PDF 的典型特征：有页数但几乎没有文本
            if (extractedChars < total * 20) {
                log.warn("PDF {} 提取到的文本极少（{} 字 / {} 页），" +
                                "很可能是扫描件。本项目不做 OCR，此文档检索效果会很差",
                        fileName, extractedChars, total);
            }
        }

        String fullText = String.join("\n\n", pages.stream()
                .map(ParsedDocument.Page::text)
                .filter(t -> t != null && !t.isBlank())
                .toList());

        int nonBlank = (int) pages.stream().filter(p -> !p.isBlank()).count();
        log.info("PDF {} 解析完成：{} 页，{} 个有内容，共 {} 字",
                fileName, pages.size(), nonBlank, fullText.length());

        return new ParsedDocument(fileName, "pdf", pages.size(), pages, fullText);
    }

    private String cleanText(String text) {
        if (text == null) {
            return "";
        }
        String s = text.replace("\r\n", "\n").replace('\r', '\n');
        s = s.replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "");
        s = s.replaceAll("[ \\t]{2,}", " ");
        s = s.replaceAll("\n{3,}", "\n\n");
        s = s.lines()
                .map(String::strip)
                .reduce((a, b) -> a + "\n" + b)
                .orElse("");
        return s.strip();
    }
}
