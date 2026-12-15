package com.zhidu.service.parse;

import java.io.IOException;
import java.io.InputStream;

/**
 * 文档解析器接口。
 *
 * <p>按格式分实现，各自负责把内容拆成"页"并保留页码。
 * <b>为什么不统一用 Tika</b>：Tika 的 SAX 流式解析会把整篇当一段文本吐出来，
 * <b>丢失页码信息</b>。而我们的引用要精确到"第 93 页"，所以课件类格式
 * 用 POI/PDFBox 逐页取。
 *
 * <p>PaiSmart 的教训：它的 PPTX 走 Tika SAX，结果是 chunk 没有页码，
 * 只能做到"引用到文件"。我们要精确到页，所以这里不同。
 */
public interface DocumentParser {

    /** 是否支持该扩展名。 */
    boolean supports(String extension);

    /** 解析。调用方负责关闭 stream。 */
    ParsedDocument parse(InputStream in, String fileName) throws IOException;

    /** 解析器名称，用于日志。 */
    String name();
}
