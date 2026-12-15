package com.zhidu.service.parse;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * PPTX 解析器：**逐 slide 提取文本，保留 slide 号**。
 *
 * <p><b>这是整个引用链路的基础</b>：slide 号 → {@code chunks.page_no} →
 * 前端"第 93 页"→ 点开定位原文。如果这里丢了页码，后面全是假的。
 *
 * <p><b>为什么不用 Tika</b>：Tika 走 SAX 把整篇当一段吐，页码丢失
 * （PaiSmart 就是这个问题，它的引用只能到文件级）。POI 的
 * {@code XMLSlideShow} 能逐 slide 遍历 shape，页码天然保留。
 *
 * <p><b>只支持 .pptx</b>：{@code .ppt} 是 OLE2 旧格式，POI 需要 HSLF，
 * 且我们已把课件批量转成 pptx。遇到 .ppt 会明确报错提示转换。
 */
@Component
public class PptxParser implements DocumentParser {

    private static final Logger log = LoggerFactory.getLogger(PptxParser.class);

    /**
     * 提取文本时要跳过的占位符。
     *
     * <p>课件里这些是模板残留，不是教学内容，留着会稀释检索质量。
     * 特别注意 {@code <编号>}——我们那份课件每个 slide 都有。
     */
    private static final List<String> SKIP_TOKENS = List.of(
            "<编号>", "<#>", "单击此处编辑母版标题样式", "单击此处编辑母版文本样式"
    );

    @Override
    public boolean supports(String extension) {
        return "pptx".equalsIgnoreCase(extension);
    }

    @Override
    public String name() {
        return "pptx";
    }

    @Override
    public ParsedDocument parse(InputStream in, String fileName) throws IOException {
        List<ParsedDocument.Page> pages = new ArrayList<>();

        try (XMLSlideShow ppt = new XMLSlideShow(in)) {
            List<XSLFSlide> slides = ppt.getSlides();
            log.info("PPTX {} 共 {} 个 slide", fileName, slides.size());

            for (int i = 0; i < slides.size(); i++) {
                XSLFSlide slide = slides.get(i);
                // slide 号从 1 开始，与 PPT 里显示的页码一致
                int pageNo = i + 1;
                String text = extractSlideText(slide);
                pages.add(new ParsedDocument.Page(pageNo, text));
            }
        }

        String fullText = String.join("\n\n", pages.stream()
                .map(ParsedDocument.Page::text)
                .filter(t -> t != null && !t.isBlank())
                .toList());

        int nonBlank = (int) pages.stream().filter(p -> !p.isBlank()).count();
        log.info("PPTX {} 解析完成：{} slide，{} 个有内容，共 {} 字",
                fileName, pages.size(), nonBlank, fullText.length());

        return new ParsedDocument(fileName, "pptx", pages.size(), pages, fullText);
    }

    /**
     * 提取单个 slide 的文本。
     *
     * <p>按 shape 的**视觉顺序**拼接（POI 返回的顺序即 z-order，
     * 实际阅读顺序通常也接近）。每个 shape 之间用换行分隔，
     * 这样标题和正文不会粘在一起——切片器会利用换行断句。
     */
    private String extractSlideText(XSLFSlide slide) {
        StringBuilder sb = new StringBuilder();

        for (XSLFShape shape : slide.getShapes()) {
            if (!(shape instanceof XSLFTextShape textShape)) {
                continue;
            }
            String text = textShape.getText();
            if (text == null || text.isBlank()) {
                continue;
            }

            String cleaned = cleanText(text);
            if (cleaned.isBlank()) {
                continue;
            }

            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(cleaned);
        }

        return sb.toString();
    }

    /**
     * 清洗文本：去掉占位符、压缩空白。
     *
     * <p>保留换行是有意的——课件里换行往往对应一个要点，
     * 是切片器的重要断句信号。
     */
    private String cleanText(String text) {
        String s = text.replace("\r\n", "\n").replace('\r', '\n');

        for (String token : SKIP_TOKENS) {
            s = s.replace(token, "");
        }

        // 去掉零宽字符与控制字符，保留 \n 和 \t
        s = s.replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "");
        // 行内连续空格压成一个
        s = s.replaceAll("[ \\t]{2,}", " ");
        // 连续 3 个以上换行压成 2 个
        s = s.replaceAll("\n{3,}", "\n\n");
        // 去掉每行首尾空格
        s = s.lines()
                .map(String::strip)
                .reduce((a, b) -> a + "\n" + b)
                .orElse("");

        return s.strip();
    }
}
