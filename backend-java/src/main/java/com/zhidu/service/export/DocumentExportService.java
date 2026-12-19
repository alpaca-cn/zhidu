package com.zhidu.service.export;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;

import org.springframework.stereotype.Service;

import com.zhidu.entity.ChunkEntity;
import com.zhidu.entity.DocumentEntity;

/**
 * 把解析后的切片还原成可下载的文本文件（Markdown / 纯文本）。
 *
 * <h3>为什么导出的是「解析后的文本」而不是原文件</h3>
 * 和预览同一个原因：上传链路只落解析结果，原始二进制没有持久化。
 * 用户要的其实也不是那份 pptx（他本来就有），而是"这份资料能被检索到的那部分内容"——
 * 拿去做笔记、贴进 AI 对话框、或者交给别的工具二次加工。
 *
 * <h3>为什么不截断到 8000 字</h3>
 * 预览有 {@code MAX_PREVIEW_CHARS_PER_PAGE} 限制是因为它要塞进浏览器弹层；
 * 导出是文件下载，用户要的就是完整原文。这里只设一个粗上限
 * {@link #MAX_EXPORT_CHARS}（约 2M 字符）防止异常数据把内存打爆，
 * 触发时在文末明确写出来，而不是静默丢弃。
 *
 * <h3>为什么单独成服务</h3>
 * 排版逻辑（页面顺序、空页、Markdown 层级、文件名、RFC 5987 编码）
 * 全是纯函数，单测能秒级覆盖，不必启动 Web 容器。
 */
@Service
public class DocumentExportService {

    /** 单次导出文本上限。约 2M 字符 ≈ 4~6MB UTF-8，远超任何正常课件。 */
    public static final int MAX_EXPORT_CHARS = 2_000_000;

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    /** 支持导出的格式。 */
    public enum Format {
        MARKDOWN("md", "text/markdown; charset=UTF-8"),
        TEXT("txt", "text/plain; charset=UTF-8");

        private final String ext;
        private final String contentType;

        Format(String ext, String contentType) {
            this.ext = ext;
            this.contentType = contentType;
        }

        public String ext() {
            return ext;
        }

        public String contentType() {
            return contentType;
        }
    }

    /**
     * 解析前端的 {@code ?format=}。
     *
     * <p>空值默认 Markdown（前端只点一个按钮时不用关心格式）。
     * 未知值报 400 而不是静默降级——静默降级会让调用方以为参数生效了。
     */
    public static Format parseFormat(String raw) {
        if (raw == null || raw.isBlank()) {
            return Format.MARKDOWN;
        }
        return switch (raw.trim().toLowerCase()) {
            case "markdown", "md" -> Format.MARKDOWN;
            case "text", "txt", "plain" -> Format.TEXT;
            default -> throw new IllegalArgumentException(
                    "不支持的导出格式: " + raw + "（可用: markdown / txt）");
        };
    }

    /** 导出结果：正文 + 建议文件名 + Content-Type。 */
    public record ExportResult(String content, String fileName, String contentType) {
        /** UTF-8 字节，Controller 直接写进响应体。 */
        public byte[] bytes() {
            return content.getBytes(StandardCharsets.UTF_8);
        }
    }

    /**
     * 生成导出内容。
     *
     * @param doc    文档元数据（只用 name / ext / courseId / createdAt）
     * @param chunks 该文档的全部切片，顺序不限（本方法内部会重排）
     * @param format 输出格式
     */
    public ExportResult render(DocumentEntity doc, List<ChunkEntity> chunks, Format format) {
        List<ChunkEntity> sorted = sortChunks(chunks);
        LinkedHashMap<Integer, StringBuilder> byPage = groupByPage(sorted);

        String baseName = stripExtension(doc.getName() == null ? "document" : doc.getName());
        String header = format == Format.MARKDOWN
                ? markdownHeader(doc, baseName, sorted.size(), byPage.size())
                : textHeader(doc, baseName, sorted.size(), byPage.size());

        StringBuilder body = new StringBuilder(4096);
        body.append(header);

        if (byPage.isEmpty()) {
            body.append(format == Format.MARKDOWN
                    ? "_（本文档暂无解析文本：可能仍在解析中，或解析失败）_\n"
                    : "（本文档暂无解析文本：可能仍在解析中，或解析失败）\n");
        } else {
            for (var e : byPage.entrySet()) {
                // 标题**前后都要空行**。只在前置加 "\n" 是不够的：
                // 上一页正文结尾没有换行，拼出来是「循环等待。\n## 第 118 页」，
                // CommonMark 虽然允许 ATX 标题打断段落，但把这段粘进
                // 一些编辑器（Typora 以外的、支持 setext 的）会渲染成一行。
                body.append("\n");
                body.append(format == Format.MARKDOWN
                        ? "## 第 " + e.getKey() + " 页\n\n"
                        : "--- 第 " + e.getKey() + " 页 ---\n\n");
                body.append(e.getValue());
                body.append("\n");
            }
        }

        // 截断必须在拼完之后做：按页循环里再判长度容易切在半个字符上
        String content = body.toString();
        if (content.length() > MAX_EXPORT_CHARS) {
            content = content.substring(0, MAX_EXPORT_CHARS)
                    + "\n\n> （内容超过 " + MAX_EXPORT_CHARS + " 字符上限，已截断）\n";
        }

        String fileName = baseName + "." + format.ext();
        return new ExportResult(content, fileName, format.contentType());
    }

    /**
     * 按 (pageNo, chunkIndex) 排序。
     *
     * <p>Repository 的方法名里已经带了 OrderBy，但导出/预览这类"顺序即正确性"的场景
     * 不能依赖调用方传入的顺序：pageNo 为 null 的切片在 MySQL 里排最前，
     * 拼出来的第一页会是"无页码片段"。这里显式把 null 兜成 1 页，与预览口径一致。
     */
    static List<ChunkEntity> sortChunks(List<ChunkEntity> chunks) {
        List<ChunkEntity> list = new ArrayList<>(chunks == null ? List.of() : chunks);
        list.sort(Comparator
                .comparingInt((ChunkEntity c) -> c.getPageNo() == null ? 1 : c.getPageNo())
                .thenComparingInt(c -> c.getChunkIndex() == null ? 0 : c.getChunkIndex()));
        return list;
    }

    /** 按页聚合，保持首次出现的页序（已排序，故即页号升序）。 */
    static LinkedHashMap<Integer, StringBuilder> groupByPage(List<ChunkEntity> sorted) {
        LinkedHashMap<Integer, StringBuilder> byPage = new LinkedHashMap<>();
        for (ChunkEntity c : sorted) {
            int pageNo = c.getPageNo() == null ? 1 : c.getPageNo();
            StringBuilder sb = byPage.computeIfAbsent(pageNo, k -> new StringBuilder());
            if (sb.length() > 0) {
                sb.append('\n');
            }
            if (c.getText() != null) {
                sb.append(c.getText());
            }
        }
        return byPage;
    }

    private String markdownHeader(DocumentEntity doc, String title, int chunkCount, int pageCount) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("# ").append(title).append("\n\n");
        sb.append("> 由知渡导出于 ")
                .append(LocalDateTime.now().format(TS)).append("\n>\n");
        sb.append("> 共 ").append(pageCount).append(" 页 / ")
                .append(chunkCount).append(" 个切片");
        if (doc.getExt() != null && !doc.getExt().isBlank()) {
            sb.append("　源格式 ").append(doc.getExt().toUpperCase());
        }
        sb.append("\n\n---\n");
        return sb.toString();
    }

    private String textHeader(DocumentEntity doc, String title, int chunkCount, int pageCount) {
        String rule = "=".repeat(Math.min(40, Math.max(8, displayWidth(title))));
        return title + "\n" + rule + "\n"
                + "由知渡导出于 " + LocalDateTime.now().format(TS) + "\n"
                + "共 " + pageCount + " 页 / " + chunkCount + " 个切片"
                + (doc.getExt() == null || doc.getExt().isBlank()
                        ? "" : "　源格式 " + doc.getExt().toUpperCase())
                + "\n";
    }

    /** 中文按 2 个字符宽度算，让纯文本的标题下划线长度看着像样。 */
    private static int displayWidth(String s) {
        int w = 0;
        for (int i = 0; i < s.length(); i++) {
            w += s.charAt(i) < 0x2E80 ? 1 : 2;
        }
        return w;
    }

    /** 去掉原扩展名：{@code 第3章 死锁.pptx} → {@code 第3章 死锁}。 */
    static String stripExtension(String name) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) {
            return "document";
        }
        int dot = n.lastIndexOf('.');
        // dot > 0 才切：".gitignore" 这类以点开头的名字不该被切成空
        if (dot > 0 && n.length() - dot <= 8) {
            return n.substring(0, dot);
        }
        return n;
    }

    /**
     * 构造 {@code Content-Disposition}。
     *
     * <p><b>为什么必须两段都写</b>：中文文件名直接放进 {@code filename="..."}
     * 会被 Tomcat 按 ISO-8859-1 编码，下载下来是乱码；
     * 而只写 {@code filename*=UTF-8''...} 时老浏览器（以及 curl -OJ 之外的场景）
     * 又可能拿不到名字。所以给一个纯 ASCII 的兜底 + RFC 5987 的准确值，
     * 由 UA 自己挑认识的。
     */
    public static String contentDisposition(String fileName) {
        String fallback = fileName
                .replaceAll("[^\\x20-\\x7E]", "_")
                .replace("\"", "_")
                .replace("\\", "_");
        if (fallback.isBlank()) {
            fallback = "document";
        }
        String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8)
                .replace("+", "%20")   // RFC 5987 用 %20 不用 +
                .replace("*", "%2A")   // URLEncoder 不编码这几个，但 attr-char 不允许
                .replace("'", "%27")
                .replace("(", "%28")
                .replace(")", "%29");
        return "attachment; filename=\"" + fallback + "\"; filename*=UTF-8''" + encoded;
    }
}
