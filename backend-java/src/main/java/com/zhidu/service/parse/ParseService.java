package com.zhidu.service.parse;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 解析调度器：按扩展名选解析器。
 *
 * <p>新增格式只需实现 {@link DocumentParser} 并注册为 Bean，
 * 这里通过 Spring 注入自动发现，不用改代码。
 */
@Service
public class ParseService {

    private static final Logger log = LoggerFactory.getLogger(ParseService.class);

    private final List<DocumentParser> parsers;

    public ParseService(List<DocumentParser> parsers) {
        this.parsers = parsers;
        log.info("已注册 {} 个文档解析器: {}",
                parsers.size(),
                parsers.stream().map(DocumentParser::name).toList());
    }

    /**
     * 解析文档。
     *
     * @param in       文件流（调用方负责关闭）
     * @param fileName 原始文件名，用于取扩展名与日志
     * @throws UnsupportedFormatException 格式不支持时抛出，附带可用格式列表
     */
    public ParsedDocument parse(InputStream in, String fileName) throws IOException {
        String ext = extensionOf(fileName);

        // .ppt 明确拒绝，给出转换提示
        if ("ppt".equals(ext)) {
            throw new UnsupportedFormatException(
                    "不支持 .ppt（OLE2 旧格式）。请先转换为 .pptx：\n"
                            + "  soffice --headless --convert-to pptx " + fileName);
        }

        DocumentParser parser = parsers.stream()
                .filter(p -> p.supports(ext))
                .findFirst()
                .orElseThrow(() -> new UnsupportedFormatException(
                        "不支持的格式: ." + ext + "，可用格式: "
                                + parsers.stream()
                                .flatMap(p -> supportedExtensions(p).stream())
                                .toList()));

        log.info("解析 {}，使用 {}", fileName, parser.name());
        ParsedDocument doc = parser.parse(in, fileName);

        if (doc.pages().isEmpty()) {
            throw new IOException("解析结果为空页列表: " + fileName);
        }
        if (doc.totalChars() < 10) {
            throw new IOException("解析出的文本过少（" + doc.totalChars()
                    + " 字），文件可能是扫描件或空文件: " + fileName);
        }
        return doc;
    }

    /** 按扩展名判断是否支持，用于上传前的预校验。 */
    public boolean supports(String fileName) {
        String ext = extensionOf(fileName);
        if ("ppt".equals(ext)) {
            return false;
        }
        return parsers.stream().anyMatch(p -> p.supports(ext));
    }

    /** 当前支持的所有扩展名。 */
    public List<String> supportedExtensions() {
        return parsers.stream()
                .flatMap(p -> supportedExtensions(p).stream())
                .distinct()
                .toList();
    }

    private static List<String> supportedExtensions(DocumentParser p) {
        // 各解析器的 supports() 是按扩展名判断的，这里反推可用清单
        return List.of("pptx", "pdf", "docx", "doc").stream()
                .filter(p::supports)
                .toList();
    }

    private static String extensionOf(String fileName) {
        if (fileName == null) {
            return "";
        }
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dot + 1).toLowerCase();
    }

    /** 格式不支持。 */
    public static class UnsupportedFormatException extends RuntimeException {
        public UnsupportedFormatException(String message) {
            super(message);
        }
    }
}
