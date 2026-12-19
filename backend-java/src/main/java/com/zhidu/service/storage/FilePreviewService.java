package com.zhidu.service.storage;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import javax.imageio.ImageIO;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 把上传的原文件转换成浏览器可直接查看的 PDF（「渲染版」）。
 *
 * <p>背景：PPTX / DOCX 浏览器不能原生显示，原来的「预览」只是解析文本的
 * 纯文字堆叠，看不到排版、图表与配色。2026-12-19 补：上传时保存原文件，
 * 预览时按格式生成一份「渲染版 PDF」：
 * <ul>
 *   <li><b>PDF</b>：原文件本身就是 PDF，直接返回原件；</li>
 *   <li><b>PPTX</b>：POI 逐页把 slide 画成位图（含图片、形状、版式），拼成
 *       一页一图的 PDF；</li>
 *   <li><b>DOCX</b>：POI 读段落文字，用 Java2D 排成 A4 位图后拼 PDF
 *       （保留段落结构；复杂样式如表格、图片暂不渲染，属已知限制）。</li>
 * </ul>
 * 生成结果缓存在原文件同目录的 {@code .preview.pdf}，重复预览不重复渲染。
 *
 * <p>位图 PDF 的代价：文字不可选中复制（预览用足够，可复制内容走「导出」）。
 * 中文字体依赖容器内安装的 CJK 字体（fonts-wqy-microhei），缺失时中文会显示成方块。
 */
@Service
public class FilePreviewService {

    private static final Logger log = LoggerFactory.getLogger(FilePreviewService.class);

    private final FileStorageService storage;
    /** 内置中文字体（classpath:fonts/simhei.ttf）。首次使用时加载一次，失败为 null。 */
    private static volatile Font bundledCjkFont;
    private static volatile boolean bundledFontTried;

    public FilePreviewService(FileStorageService storage) {
        this.storage = storage;
    }

    /**
     * 取得某文档可预览的 PDF 路径（必要时生成）。返回 null 表示无法生成。
     *
     * @param objectKey 原文件 key（{@code {docId}/{fileName}}）
     * @param ext       文件扩展名（pdf/pptx/docx）
     */
    public Path previewPdf(String objectKey, String ext) {
        Path src = storage.pathOf(objectKey);
        if (src == null) {
            return null;
        }
        String e = ext == null ? "" : ext.toLowerCase();
        try {
            if ("pdf".equals(e)) {
                return src;
            }
            Path cached = src.getParent().resolve(".preview.pdf");
            if (Files.isRegularFile(cached) && Files.size(cached) > 0) {
                return cached;
            }
            if ("pptx".equals(e)) {
                renderPptxToPdf(src, cached);
            } else if ("docx".equals(e)) {
                renderDocxToPdf(src, cached);
            } else {
                return null;
            }
            return Files.isRegularFile(cached) ? cached : null;
        } catch (Exception ex) {
            log.warn("生成预览 PDF 失败 key={} ext={}: {}", objectKey, ext, ex.getMessage());
            return null;
        }
    }

    // ================================================================
    // PPTX → 每页一张位图的 PDF
    // ================================================================

    private void renderPptxToPdf(Path src, Path target) throws IOException {
        try (InputStream in = Files.newInputStream(src);
             XMLSlideShow ppt = new XMLSlideShow(in)) {
            Dimension size = ppt.getPageSize();
            if (size == null || size.getWidth() <= 0 || size.getHeight() <= 0) {
                size = new Dimension(960, 540);
            }
            double scale = 1.5;
            int w = (int) Math.max(1, Math.round(size.getWidth() * scale));
            int h = (int) Math.max(1, Math.round(size.getHeight() * scale));
            PDRectangle pageRect = new PDRectangle(w, h);
            List<XSLFSlide> slides = ppt.getSlides();

            try (PDDocument pdf = new PDDocument()) {
                for (XSLFSlide slide : slides) {
                    BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
                    Graphics2D g = img.createGraphics();
                    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                    g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                    g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
                    g.setColor(Color.WHITE);
                    g.fillRect(0, 0, w, h);
                    g.scale(scale, scale);
                    slide.draw(g);
                    g.dispose();

                    PDImageXObject pdImg = PDImageXObject.createFromByteArray(pdf, toPng(img), "slide");
                    PDPage page = new PDPage(pageRect);
                    pdf.addPage(page);
                    try (PDPageContentStream cs = new PDPageContentStream(pdf, page)) {
                        cs.drawImage(pdImg, 0, 0, w, h);
                    }
                }
                pdf.save(target.toFile());
            }
            log.info("PPTX 预览 PDF 生成完成: {} 页 → {}", slides.size(), target.getFileName());
        }
    }

    // ================================================================
    // DOCX → 文字排版位图 PDF
    // ================================================================

    private void renderDocxToPdf(Path src, Path target) throws IOException {
        List<String> lines = new ArrayList<>();
        try (InputStream in = Files.newInputStream(src);
             XWPFDocument docx = new XWPFDocument(in)) {
            for (XWPFParagraph p : docx.getParagraphs()) {
                String t = p.getText();
                if (t == null || t.isBlank()) {
                    lines.add("");
                    continue;
                }
                for (String raw : t.replace("\r", "").split("\n")) {
                    lines.addAll(wrap(raw, 18f));
                }
            }
        }
        if (lines.isEmpty()) {
            lines.add("（该文档没有可显示的文字内容）");
        }

        int w = 1240;
        int h = 1754;
        int margin = 92;
        int leading = 32;
        int fontSize = 19;
        Font font = pickCjkFont(fontSize);
        int perPage = Math.max(1, (h - margin * 2) / leading);
        int pageCount = Math.max(1, (lines.size() + perPage - 1) / perPage);

        try (PDDocument pdf = new PDDocument()) {
            PDRectangle a4 = PDRectangle.A4;
            for (int p = 0; p < pageCount; p++) {
                BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
                Graphics2D g = img.createGraphics();
                g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g.setColor(Color.WHITE);
                g.fillRect(0, 0, w, h);
                g.setColor(new Color(40, 38, 60));
                g.setFont(font);
                for (int i = 0; i < perPage; i++) {
                    int li = p * perPage + i;
                    if (li >= lines.size()) {
                        break;
                    }
                    g.drawString(lines.get(li), margin, margin + i * leading + fontSize);
                }
                g.dispose();
                PDImageXObject pdImg = PDImageXObject.createFromByteArray(pdf, toPng(img), "page");
                PDPage page = new PDPage(a4);
                pdf.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(pdf, page)) {
                    cs.drawImage(pdImg, 0, 0, a4.getWidth(), a4.getHeight());
                }
            }
            pdf.save(target.toFile());
        }
        log.info("DOCX 预览 PDF 生成完成: {} 行 → {} 页", lines.size(), pageCount);
    }

    /** 按显示宽度折行：中文算 2 个单位、其余算 1 个。 */
    private static List<String> wrap(String text, float fontSize) {
        List<String> out = new ArrayList<>();
        int maxUnits = 96;
        StringBuilder cur = new StringBuilder();
        int units = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            int cw = c > 0x2E80 ? 2 : 1;
            if (units + cw > maxUnits) {
                out.add(cur.toString());
                cur.setLength(0);
                units = 0;
            }
            cur.append(c);
            units += cw;
        }
        if (cur.length() > 0) {
            out.add(cur.toString());
        }
        return out;
    }

    private static byte[] toPng(BufferedImage img) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", bos);
        return bos.toByteArray();
    }

    /**
     * 挑一个能显示中文的字体。
     *
     * <p>Java2D 的逻辑字体 SANS_SERIF 在部分环境（精简容器 / 无 fontconfig 的 JDK）
     * 不会自动回退到 CJK 字形，中文会画成方块。按优先级找一个能覆盖「中文」的
     * 字体族：容器里装了 fonts-wqy-microhei，Windows 开发机有微软雅黑 / 黑体。
     */
    private static Font pickCjkFont(int size) {
        // 1) 优先用随包的内置字体：容器 / 无头环境里系统往往没有 CJK 字体，
        //    逻辑字体 SANS_SERIF 画中文会变方块。createFont 按磅值派生一次即可。
        Font bundled = loadBundledFont();
        if (bundled != null) {
            return bundled.deriveFont(Font.PLAIN, (float) size);
        }
        String[] preferred = {
                "WenQuanYi Micro Hei", "WenQuanYi Zen Hei", "Noto Sans CJK SC", "Noto Sans SC",
                "Microsoft YaHei", "微软雅黑", "SimHei", "黑体", "DengXian", "等线",
                "PingFang SC", "Source Han Sans SC", "Arial Unicode MS"
        };
        String sample = "中文字体测试";
        try {
            java.util.List<String> available = java.util.List.of(
                    java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames());
            for (String name : preferred) {
                if (available.contains(name)) {
                    Font f = new Font(name, Font.PLAIN, size);
                    if (f.canDisplayUpTo(sample) == -1) {
                        return f;
                    }
                }
            }
            for (String name : available) {
                Font f = new Font(name, Font.PLAIN, size);
                if (f.canDisplayUpTo(sample) == -1) {
                    return f;
                }
            }
        } catch (Exception ignored) {
            // 取字体列表失败时退回逻辑字体
        }
        return new Font(Font.SANS_SERIF, Font.PLAIN, size);
    }

    private static Font loadBundledFont() {
        if (bundledFontTried) {
            return bundledCjkFont;
        }
        synchronized (FilePreviewService.class) {
            if (bundledFontTried) {
                return bundledCjkFont;
            }
            bundledFontTried = true;
            try (InputStream in = FilePreviewService.class.getResourceAsStream("/fonts/simhei.ttf")) {
                if (in == null) {
                    log.warn("未找到内置中文字体 classpath:fonts/simhei.ttf，DOCX 预览中文可能显示为方块");
                    return null;
                }
                bundledCjkFont = Font.createFont(Font.TRUETYPE_FONT, in);
                log.info("预览中文字体已加载: {}", bundledCjkFont.getFontName());
            } catch (Exception e) {
                log.warn("加载内置中文字体失败: {}", e.getMessage());
            }
            return bundledCjkFont;
        }
    }
}
