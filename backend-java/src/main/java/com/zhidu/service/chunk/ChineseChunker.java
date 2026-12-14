package com.zhidu.service.chunk;

import java.util.ArrayList;
import java.util.List;

/**
 * 中文文档切片器。
 *
 * <p><b>为什么不用 PaiSmart 的 512 字配置</b>：实测发现两条口语化查询
 * （「怎么避免死锁」「两个进程互相等着对方放资源」）在百炼和本地模型上
 * 都命中错误切片——不是模型问题，是 512 字窗口把 PPT 相邻页内容粘在一起，
 * 稀释了语义。课件一页通常只有 100–200 字，300–400 字的窗口更贴合。
 *
 * <p>详见 docs/07-Embedding方案定稿.md §三。
 *
 * <p><b>断句优先级</b>：段落 > 句号/问号/叹号 > 分号 > 逗号 > 硬切。
 * 保证尽量不把一个完整句子劈成两半——这对嵌入质量影响很大。
 */
public final class ChineseChunker {

    /** 目标切片长度（字符）。超出后找最近的断句点。 */
    public static final int DEFAULT_TARGET = 350;

    /** 切片最大长度，超过强制断开。 */
    public static final int DEFAULT_MAX = 450;

    /** 相邻切片的重叠长度。 */
    public static final int DEFAULT_OVERLAP = 60;

    /** 断句优先级，从高到低。 */
    private static final String[] BREAK_MARKERS = {
            "\n\n", "\n", "。", "！", "？", "；", ".", "!", "?", ";", "，", ",", " "
    };

    private final int target;
    private final int max;
    private final int overlap;

    public ChineseChunker() {
        this(DEFAULT_TARGET, DEFAULT_MAX, DEFAULT_OVERLAP);
    }

    public ChineseChunker(int target, int max, int overlap) {
        if (target <= 0 || max < target || overlap < 0 || overlap >= target) {
            throw new IllegalArgumentException(
                    "非法切片参数: target=" + target + ", max=" + max + ", overlap=" + overlap);
        }
        this.target = target;
        this.max = max;
        this.overlap = overlap;
    }

    /**
     * 切一个文档的全部文本。
     *
     * @param text 已解析出的纯文本（可含换行）
     * @return 切片列表，保证非空（除非输入全空白）
     */
    public List<String> split(String text) {
        List<String> result = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return result;
        }

        String normalized = normalize(text);
        int len = normalized.length();
        int cursor = 0;

        while (cursor < len) {
            int end = Math.min(cursor + max, len);

            if (end < len) {
                int breakAt = findBreakPoint(normalized, cursor + target, end);
                if (breakAt > cursor) {
                    end = breakAt;
                }
            }

            String piece = normalized.substring(cursor, end).trim();
            if (!piece.isEmpty()) {
                result.add(piece);
            }

            if (end >= len) {
                break;
            }

            // 下一个切片回退 overlap，但不能原地踏步
            int next = end - overlap;
            cursor = Math.max(next, cursor + 1);
        }

        return result;
    }

    /**
     * 在 [from, to] 区间内找一个最靠后的断句点。
     *
     * <p>从高优先级标记开始找；同一优先级内取最靠后的位置。
     * 找不到就返回 -1，由调用方按 max 硬切。
     */
    private int findBreakPoint(String text, int from, int to) {
        for (String marker : BREAK_MARKERS) {
            int best = -1;
            int searchFrom = Math.max(from, 0);
            while (true) {
                int idx = text.indexOf(marker, searchFrom);
                if (idx < 0 || idx + marker.length() > to) {
                    break;
                }
                best = idx + marker.length();
                searchFrom = idx + 1;
            }
            if (best > 0) {
                return best;
            }
        }
        return -1;
    }

    /**
     * 归一化：统一换行、压缩连续空白、去掉控制字符。
     *
     * <p>保留换行是有意的——PPT 的换行往往对应一个要点，是重要的断句信号。
     */
    private String normalize(String text) {
        String s = text.replace("\r\n", "\n").replace('\r', '\n');
        // 去掉零宽字符与控制字符，但保留 \n 和 \t
        s = s.replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "");
        // 连续 3 个以上换行压成 2 个（保留段落感）
        s = s.replaceAll("\n{3,}", "\n\n");
        // 行内连续空格压成一个
        s = s.replaceAll("[ \\t]{2,}", " ");
        return s.trim();
    }

    public int target() {
        return target;
    }

    public int max() {
        return max;
    }

    public int overlap() {
        return overlap;
    }
}
