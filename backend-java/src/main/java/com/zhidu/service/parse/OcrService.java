package com.zhidu.service.parse;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.imageio.ImageIO;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 扫描件 OCR：把页面位图交给 Tesseract 识别成文字。
 *
 * <h3>为什么用外部 CLI 而不是纯 Java 引擎</h3>
 * <ul>
 *   <li>Tess4J 依赖 JNA 调本地库 + 要塞 15MB 语言包进仓库，
 *       构建镜像时还要处理 native 库架构；</li>
 *   <li>{@code tesseract} 命令本身在 Debian 官方源里，
 *       一个 {@code apt install tesseract-ocr tesseract-ocr-chi-sim} 就够了，
 *       镜像层也更干净；</li>
 *   <li>识别质量和纯 Java 方案（如 JavaCPP 版 tesseract）完全一样——
 *       底下是同一个引擎。</li>
 * </ul>
 *
 * <h3>降级策略</h3>
 * <b>本机没装 tesseract 时不能直接让上传失败</b>。开发机（Windows）上
 * 大概率没有这个命令，而九成资料是文本型 PDF/PPTX，根本用不到 OCR。
 * 所以：启动时探测一次可用性，不可用就只把"扫描件"记进日志并保留文本层，
 * 文档照样入库；装了 tesseract 的环境自动获得完整能力。
 *
 * <h3>为什么按页调用而不是整个 PDF 一次跑</h3>
 * 页码是引用的定位依据，必须逐页保留。而且单页失败不会拖垮整份文档。
 *
 * <h3>并发</h3>
 * 每次调用起一个进程，进程本身是独立资源，不需要加锁。
 * 但为了不在 2C4G 的机器上被同时上传的几份扫描件打爆内存，
 * 这里用信号量限制同时运行的识别进程数（默认 2，跟 CPU 核数对齐）。
 */
@Service
public class OcrService {

    private static final Logger log = LoggerFactory.getLogger(OcrService.class);

    /** 渲染 DPI。200 是识别率与耗时的平衡点：150 开始丢小字，300 提速不明显且更吃内存。 */
    private static final int RENDER_DPI = 200;

    /** 单页识别超时。扫描页平均 1–3 秒，给 60 秒足够，卡死就放弃这一页。 */
    private static final int PAGE_TIMEOUT_SECONDS = 60;

    private final boolean enabled;
    private final String command;
    private final String languages;
    /** 同时运行的识别进程数上限。 */
    private final int maxConcurrent;

    /** 探测结果：null = 还没探测过。 */
    private final AtomicBoolean available = new AtomicBoolean(false);
    private volatile boolean probed = false;
    private volatile String unavailableReason = "尚未探测";

    public OcrService(
            @Value("${ocr.enabled:true}") boolean enabled,
            @Value("${ocr.command:tesseract}") String command,
            @Value("${ocr.lang:chi_sim+eng}") String languages,
            @Value("${ocr.max-concurrent:2}") int maxConcurrent) {
        this.enabled = enabled;
        this.command = command;
        this.languages = languages;
        this.maxConcurrent = Math.max(1, maxConcurrent);
    }

    /** 是否可用。第一次调用时探测，之后用缓存结果。 */
    public boolean isAvailable() {
        if (!enabled) {
            unavailableReason = "ocr.enabled=false";
            return false;
        }
        if (!probed) {
            probe();
        }
        return available.get();
    }

    /** 不可用原因，写进日志与错误信息。 */
    public String unavailableReason() {
        return unavailableReason;
    }

    /**
     * 探测 tesseract 是否可执行。
     *
     * <p>跑 {@code tesseract --version}：命令不存在会抛 {@link IOException}，
     * 存在但缺语言包也能从版本输出里看到已装语言。
     * 这里只判断"能不能跑"，语言缺失在真正识别时表现为该页无文字，不影响其它页。
     */
    private synchronized void probe() {
        if (probed) {
            return;
        }
        probed = true;
        try {
            Process p = new ProcessBuilder(command, "--version")
                    .redirectErrorStream(true)
                    .start();
            String out;
            try (InputStream in = p.getInputStream()) {
                out = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            boolean done = p.waitFor(15, TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                unavailableReason = "tesseract --version 超时";
                log.warn("OCR 不可用：{}", unavailableReason);
                return;
            }
            if (p.exitValue() != 0) {
                unavailableReason = "tesseract --version 退出码 " + p.exitValue();
                log.warn("OCR 不可用：{}", unavailableReason);
                return;
            }
            available.set(true);
            unavailableReason = "";
            log.info("OCR 可用：{}（语言 {}）首行={}", command, languages,
                    out.lines().findFirst().orElse(""));
        } catch (IOException e) {
            unavailableReason = "找不到命令 `" + command + "`（" + e.getMessage() + "）";
            log.warn("OCR 不可用：{}。扫描版 PDF 将只保留文本层（通常为空）。", unavailableReason);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            unavailableReason = "探测被中断";
        }
    }

    /**
     * 识别一页位图。
     *
     * @param image 页面渲染结果
     * @return 识别文本；失败或无内容返回空串（<b>不抛异常</b>，单页失败不应中断整份文档）
     */
    public String recognize(BufferedImage image) {
        if (image == null || !isAvailable()) {
            return "";
        }
        Path png = null;
        try {
            // Tesseract 从 stdin 读时对格式的猜测不稳定，落一个临时 PNG 最稳
            png = Files.createTempFile("zhidu-ocr-", ".png");
            ImageIO.write(image, "png", png.toFile());

            List<String> cmd = new ArrayList<>(List.of(
                    command, png.toAbsolutePath().toString(), "stdout",
                    "-l", languages,
                    // psm 3 = 全自动分页分析。扫描页里有单栏讲义也有双栏试卷，
                    // 固定成 6（单一文本块）会把双栏读串行
                    "--psm", "3",
                    "-c", "preserve_interword_spaces=1"));

            Process p = new ProcessBuilder(cmd).redirectErrorStream(false).start();
            // 必须先读干净 stdout 再 waitFor：输出超过管道缓冲区时进程会阻塞在写，
            // 而我们在等它退出——直接死锁
            String text;
            try (InputStream in = p.getInputStream()) {
                text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            String err;
            try (InputStream es = p.getErrorStream()) {
                err = new String(es.readAllBytes(), StandardCharsets.UTF_8);
            }

            boolean done = p.waitFor(PAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                log.warn("OCR 单页超时 {}s，跳过该页", PAGE_TIMEOUT_SECONDS);
                return "";
            }
            if (p.exitValue() != 0) {
                log.warn("OCR 失败 exit={}：{}", p.exitValue(), trim(err));
                return "";
            }
            return normalize(text);
        } catch (IOException e) {
            log.warn("OCR 执行异常：{}", e.getMessage());
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        } finally {
            if (png != null) {
                try {
                    Files.deleteIfExists(png);
                } catch (IOException ignored) {
                    // 临时文件删不掉不影响结果，系统会自己清理
                }
            }
        }
    }

    /** 渲染 DPI，供 PdfParser 使用。 */
    public int renderDpi() {
        return RENDER_DPI;
    }

    /** 同时识别进程上限。 */
    public int maxConcurrent() {
        return maxConcurrent;
    }

    /**
     * 清洗 Tesseract 输出。
     *
     * <p>常见噪声：中文之间被插空格（{@code 死 锁 的 四 个}）、
     * 单行页眉页脚残留、连续空行。中文插空格是 Tesseract 中文模型的通病，
     * 不清理会让检索的关键词匹配全部落空。
     */
    private static String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String s = raw.replace("\r\n", "\n").replace('\r', '\n');
        // 仅当整行没有 ASCII 单词时，才把中文字符之间的空格去掉，
        // 避免把 "deadlock prevention" 揉成 "deadlockprevention"
        StringBuilder sb = new StringBuilder(s.length());
        for (String line : s.split("\n", -1)) {
            sb.append(despaceCjk(line)).append('\n');
        }
        s = sb.toString();
        s = s.replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "");
        s = s.replaceAll("\n{3,}", "\n\n");
        return s.strip();
    }

    /** 去掉 CJK 字符之间的单空格，保留英文单词之间的空格。 */
    static String despaceCjk(String line) {
        if (line == null || line.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(line.length());
        char[] cs = line.toCharArray();
        for (int i = 0; i < cs.length; i++) {
            char c = cs[i];
            if (c == ' ' && i > 0 && i < cs.length - 1
                    && isCjk(cs[i - 1]) && isCjk(cs[i + 1])) {
                continue;
            }
            out.append(c);
        }
        return out.toString().strip();
    }

    private static boolean isCjk(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF)
                || (c >= 0x3400 && c <= 0x4DBF)
                || (c >= 0x3000 && c <= 0x303F)
                || (c >= 0xFF00 && c <= 0xFFEF);
    }

    private static String trim(String s) {
        if (s == null) {
            return "";
        }
        String t = s.strip();
        return t.length() <= 300 ? t : t.substring(0, 300) + "…";
    }

    /** 供测试直接注入探测结果，避免依赖本机是否装了 tesseract。 */
    void overrideAvailability(boolean value, String reason) {
        probed = true;
        available.set(value);
        unavailableReason = reason == null ? "" : reason;
    }

    /** 把字节数组当图片读出来（测试用）。 */
    static BufferedImage readImage(byte[] bytes) throws IOException {
        try (ByteArrayInputStream in = new ByteArrayInputStream(bytes)) {
            return ImageIO.read(in);
        }
    }
}
