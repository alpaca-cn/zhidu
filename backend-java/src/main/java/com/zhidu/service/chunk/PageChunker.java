package com.zhidu.service.chunk;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.zhidu.service.parse.ParsedDocument;

/**
 * 按页切片：把解析结果切成可入库的 chunk，**每块带页码**。
 *
 * <p><b>为什么要按页切而不是整篇切</b>：整篇切会让一个 chunk 横跨多页，
 * 引用时就无法说清"这句话在第几页"。按页切保证每个 chunk 的页码是确定的。
 *
 * <p><b>页内再切</b>：一页内容超过切片上限时，用 {@link ChineseChunker}
 * 在页内按标点断开。这样既保住页码，又避免单块过长稀释语义。
 *
 * <h3>关于"短页该不该丢"</h3>
 * 第一版按「长度 < 20 字」过滤，实测发现会误删真正的内容：
 * <pre>
 *   第 2 页  「分配不合理：死结、纠纷」    ← 死锁的引入例子，该留
 *   第 3 页  「已经是死结，想办法解开」    ← 该留
 *   第 82 页 「LLF算法」                  ← 考点名称，该留
 *   第 133 页「Tu3-6」                   ← 图题编号，该丢
 *   第 47 页 空                          ← 该丢
 * </pre>
 * 所以改成**语义判断**而不是长度判断：只丢图题编号、纯页码、纯符号，
 * 长度只作为极端兜底（< 3 字）。
 */
@Service
public class PageChunker {

    private static final Logger log = LoggerFactory.getLogger(PageChunker.class);

    /** 低于这个长度基本不可能是有效内容（单字、标点）。 */
    private static final int ABSOLUTE_MIN_CHARS = 3;

    /**
     * 图题编号模式：Tu3-6、图3-5、Figure 2-1、(a)、(1)
     *
     * <p>课件里这类纯编号页没有任何检索价值，进了索引只会占名额。
     * 注意「图3-5 实时进程调度四种情况」这种**带说明的图注不该丢**，
     * 所以模式要求整页就是一个编号，不含其他文字。
     */
    private static final List<Pattern> BOILERPLATE_PATTERNS = List.of(
            // 纯图题编号：Tu3-6 / Tu3-11 / 图3-5 / Figure 2-1
            Pattern.compile("^(Tu|Fig|Figure|图|表|Table)?\\s*\\d+[-–.]\\d+\\s*[A-Za-z]?$"),
            // 纯括号编号：(a) (1) （一）
            Pattern.compile("^[（(][\\w一二三四五六七八九十\\d]{1,3}[)）]$"),
            // 纯数字页码：1 / 12 / -3-
            Pattern.compile("^-?\\s*\\d{1,3}\\s*-?$"),
            // 纯符号
            Pattern.compile("^[\\p{Punct}\\s]+$")
    );

    private final ChineseChunker chunker;

    public PageChunker() {
        this(new ChineseChunker());
    }

    public PageChunker(ChineseChunker chunker) {
        this.chunker = chunker;
    }

    /**
     * 一个切片及其来源页码。
     *
     * @param pageNo 页码（1 开始）
     * @param index  该页内的序号（0 开始），同页多块时用于稳定排序
     * @param text   切片正文
     */
    public record PageChunk(int pageNo, int index, String text) {
    }

    /**
     * 把整篇文档切成带页码的 chunk。
     *
     * @return 按页码升序排列
     */
    public List<PageChunk> chunk(ParsedDocument doc) {
        List<PageChunk> out = new ArrayList<>();
        List<Integer> dropped = new ArrayList<>();

        for (ParsedDocument.Page page : doc.pages()) {
            String text = page.text();
            if (text == null || text.isBlank()) {
                dropped.add(page.pageNo());
                continue;
            }

            String normalized = text.strip();
            if (normalized.length() < ABSOLUTE_MIN_CHARS || isBoilerplate(normalized)) {
                dropped.add(page.pageNo());
                continue;
            }

            List<String> pieces = chunker.split(normalized);
            for (int i = 0; i < pieces.size(); i++) {
                out.add(new PageChunk(page.pageNo(), i, pieces.get(i)));
            }
        }

        int keptPages = (int) out.stream().map(PageChunk::pageNo).distinct().count();
        log.info("切片完成：{} 页 → {} 个 chunk（保留 {} 页，丢弃 {} 页）",
                doc.pageCount(), out.size(), keptPages, dropped.size());
        if (!dropped.isEmpty()) {
            log.debug("丢弃的页: {}", dropped);
        }

        return out;
    }

    /**
     * 是否是纯样板内容（图题编号、纯数字、纯符号）。
     *
     * <p><b>注意</b>：只在整个页面就是一个编号时才判为样板。
     * 「图3-5 实时进程调度四种情况」带说明文字，不是样板，要保留。
     */
    boolean isBoilerplate(String text) {
        String trimmed = text.strip();
        // 多行的一般不是纯编号（除非每行都是）
        String[] lines = trimmed.split("\n");
        boolean allBoilerplate = true;
        for (String line : lines) {
            String l = line.strip();
            if (l.isEmpty()) {
                continue;
            }
            boolean lineIsBoilerplate = BOILERPLATE_PATTERNS.stream()
                    .anyMatch(p -> p.matcher(l).matches());
            if (!lineIsBoilerplate) {
                allBoilerplate = false;
                break;
            }
        }
        return allBoilerplate;
    }

    public int targetSize() {
        return chunker.target();
    }
}
