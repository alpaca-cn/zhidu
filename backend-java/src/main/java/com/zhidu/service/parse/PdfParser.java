package com.zhidu.service.parse;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * PDF 解析器：PDFBox 逐页提取，保留页码；文本层不足时降级到 OCR。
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
 * <h3>扫描件怎么处理（2026-12-19 补）</h3>
 * PDFBox 提取的是 PDF 里的<b>文本层</b>。扫描版 PDF（一页一张图）没有文本层，
 * 直接提取会得到空白——之前这里只打一条 WARN，文档随后在
 * {@code ParseService} 里因为"文本过少"被判失败，用户看到的是
 * 「文件可能是扫描件或空文件」，毫无解法。
 *
 * <p>现在：<b>先提文本层，判断是否严重不足，不足则把每页渲染成位图交给
 * Tesseract OCR</b>，识别结果按原来的页码回填。判断标准是
 * "平均每页不足 {@value #MIN_CHARS_PER_PAGE} 字"，这个阈值能区分
 * "扫描件（0–5 字/页，只剩页眉页码）"和"文字稀疏但真实的排版
 * （一页只有一张大图配几行标题，仍有 20+ 字）"。
 *
 * <p><b>不做逐页混排</b>（有文本层的页用文本层、没有的页用 OCR）：
 * 一份 PDF 要么是电子版、要么是扫描版，混排的情况极少；
 * 而逐页判断会让"某页 OCR 识别错字"和"某页文本层正常"混在一份文档里，
 * 排查时很难分辨是哪条路径出的问题。整份统一走一条路径。
 */
@Component
public class PdfParser implements DocumentParser {

    private static final Logger log = LoggerFactory.getLogger(PdfParser.class);

    /**
     * 判定为扫描件的阈值：平均每页正文字数。
     *
     * <p>取值依据：正常电子版讲义一页 300–800 字；扫描件去掉页眉后
     * 通常 0–10 字（很多干脆是 0）。取 20 留出足够余量，
     * 又不会把"图文混排的封面页"误判成扫描件（封面一般也有标题 + 目录几十字）。
     */
    private static final int MIN_CHARS_PER_PAGE = 20;

    /** OCR 渲染上限：超过 200 页的扫描件识别要十几分钟且吃满 CPU，先拦住并告知。 */
    private static final int MAX_OCR_PAGES = 200;

    private final OcrService ocrService;

    public PdfParser(OcrService ocrService) {
        this.ocrService = ocrService;
    }

    @Override
    public boolean supports(String extension) {
        return "pdf".equalsIgnoreCase(extension);
    }

    @Override
    public String name() {
        return "pdfbox+ocr";
    }

    @Override
    public ParsedDocument parse(InputStream in, String fileName) throws IOException {
        // PDFBox 2.x 的 load(InputStream) 会把整个流读进内存，
        // 之后还要用同一份数据渲染图片，所以这里直接读成 byte[] 复用
        byte[] bytes = in.readAllBytes();

        List<ParsedDocument.Page> pages;
        String mode;

        try (PDDocument doc = PDDocument.load(bytes)) {
            int total = doc.getNumberOfPages();
            log.info("PDF {} 共 {} 页", fileName, total);

            pages = extractTextLayer(doc);
            int extractedChars = pages.stream()
                    .mapToInt(p -> p.text() == null ? 0 : p.text().length()).sum();
            double perPage = total == 0 ? 0 : (double) extractedChars / total;

            if (perPage >= MIN_CHARS_PER_PAGE) {
                mode = "text";
                log.info("PDF {} 走文本层：{} 字 / {} 页（{} 字/页）",
                        fileName, extractedChars, total, String.format("%.1f", perPage));
            } else {
                mode = "ocr";
                log.warn("PDF {} 文本层仅 {} 字 / {} 页（{} 字/页），判定为扫描件，转 OCR",
                        fileName, extractedChars, total, String.format("%.1f", perPage));
                pages = ocrPages(doc, fileName, pages, total);
            }
        }

        String fullText = String.join("\n\n", pages.stream()
                .map(ParsedDocument.Page::text)
                .filter(t -> t != null && !t.isBlank())
                .toList());

        int nonBlank = (int) pages.stream().filter(p -> !p.isBlank()).count();
        log.info("PDF {} 解析完成（{}）：{} 页，{} 个有内容，共 {} 字",
                fileName, mode, pages.size(), nonBlank, fullText.length());

        if (fullText.length() < 10) {
            // 走到这里说明 OCR 也没救回来：要么没装 tesseract，要么图片质量太差。
            // 把原因写清楚，让用户知道该装什么 / 该换什么文件
            String hint = ocrService.isAvailable()
                    ? "OCR 也未识别出有效文字（图片可能过暗/过糊/旋转）"
                    : "本机未安装 OCR（" + ocrService.unavailableReason()
                      + "），无法识别扫描件";
            log.warn("PDF {} 提取为空：{}", fileName, hint);
        }

        return new ParsedDocument(fileName, "pdf", pages.size(), pages, fullText);
    }

    /** 逐页提取文本层，保留页码。 */
    private List<ParsedDocument.Page> extractTextLayer(PDDocument doc) throws IOException {
        List<ParsedDocument.Page> pages = new ArrayList<>();
        PDFTextStripper stripper = new PDFTextStripper();
        stripper.setSortByPosition(true); // 按位置排序，避免多栏文本乱序

        int total = doc.getNumberOfPages();
        for (int pageNo = 1; pageNo <= total; pageNo++) {
            stripper.setStartPage(pageNo);
            stripper.setEndPage(pageNo);
            pages.add(new ParsedDocument.Page(pageNo, cleanText(stripper.getText(doc))));
        }
        return pages;
    }

    /**
     * 逐页渲染 + OCR。
     *
     * <p>页码来自循环下标而不是识别结果，所以 OCR 出来的每段文字
     * 依然能对上原始物理页——引用"第 93 页"才是真的第 93 页。
     */
    private List<ParsedDocument.Page> ocrPages(PDDocument doc, String fileName,
                                              List<ParsedDocument.Page> textLayer,
                                              int total) {
        if (!ocrService.isAvailable()) {
            log.warn("PDF {} 是扫描件，但 OCR 不可用（{}）。仅保留文本层。",
                    fileName, ocrService.unavailableReason());
            return textLayer;
        }
        if (total > MAX_OCR_PAGES) {
            log.warn("PDF {} 共 {} 页，超过 OCR 上限 {} 页，仅处理前 {} 页",
                    fileName, total, MAX_OCR_PAGES, MAX_OCR_PAGES);
        }

        int limit = Math.min(total, MAX_OCR_PAGES);
        List<ParsedDocument.Page> out = new ArrayList<>(total);
        PDFRenderer renderer = new PDFRenderer(doc);
        // 限制同时存在的识别子进程数：2C4G 上并发跑三个 tesseract 会把内存吃穿
        Semaphore gate = new Semaphore(ocrService.maxConcurrent());

        long start = System.currentTimeMillis();
        int recognized = 0;

        for (int pageNo = 1; pageNo <= limit; pageNo++) {
            BufferedImage image = null;
            boolean acquired = false;
            try {
                gate.acquire();
                acquired = true;
                // 灰度渲染：OCR 不需要彩色，灰度图省 2/3 内存，识别率不变
                image = renderer.renderImageWithDPI(
                        pageNo - 1, ocrService.renderDpi(), ImageType.GRAY);
                String text = ocrService.recognize(image);
                if (text != null && !text.isBlank()) {
                    recognized++;
                    out.add(new ParsedDocument.Page(pageNo, text));
                } else {
                    // 这一页没识别出字：用文本层兜底（通常也是空的），
                    // 保持 pages 与物理页一一对应，页码不会错位
                    out.add(new ParsedDocument.Page(pageNo, safeText(textLayer, pageNo)));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("PDF {} 第 {} 页 OCR 被中断，后续页跳过", fileName, pageNo);
                for (int rest = pageNo; rest <= total; rest++) {
                    out.add(new ParsedDocument.Page(rest, safeText(textLayer, rest)));
                }
                return out;
            } catch (IOException | RuntimeException e) {
                // 单页渲染/识别失败不影响整份文档
                log.warn("PDF {} 第 {} 页 OCR 失败：{}", fileName, pageNo, e.getMessage());
                out.add(new ParsedDocument.Page(pageNo, safeText(textLayer, pageNo)));
            } finally {
                if (image != null) {
                    image.flush();
                }
                if (acquired) {
                    gate.release();
                }
            }
        }

        // 超过上限的页保留原有文本层内容，不丢页码
        for (int pageNo = limit + 1; pageNo <= total; pageNo++) {
            out.add(new ParsedDocument.Page(pageNo, safeText(textLayer, pageNo)));
        }

        log.info("PDF {} OCR 完成：{} 页有效 / {} 页，耗时 {} ms",
                fileName, recognized, limit, System.currentTimeMillis() - start);
        return out;
    }

    private static String safeText(List<ParsedDocument.Page> pages, int pageNo) {
        if (pages == null) {
            return "";
        }
        for (ParsedDocument.Page p : pages) {
            if (p.pageNo() == pageNo) {
                return p.text() == null ? "" : p.text();
            }
        }
        return "";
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
