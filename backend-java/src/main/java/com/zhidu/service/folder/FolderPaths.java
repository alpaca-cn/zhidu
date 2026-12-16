package com.zhidu.service.folder;

import java.util.ArrayList;
import java.util.List;

/**
 * 物化路径的纯函数实现。
 *
 * <p>这一层刻意做成<b>无依赖的静态方法</b>，因为它是最容易出错、
 * 也最值得单测的一段逻辑：路径拼错一个斜杠，整个子树就查不出来，
 * 表现为"文件在库里但列表里看不到"，排查成本极高。
 * 抽出来就能把所有边界情况用单元测试钉死，不需要起数据库。
 *
 * <h3>路径格式</h3>
 * <pre>
 * 根文件夹 A（id=1）        → /1/
 * A 的子文件夹 B（id=5）    → /1/5/
 * B 的子文件夹 C（id=12）   → /1/5/12/
 * </pre>
 *
 * <p><b>首尾都必须有 {@code /}</b>。这是整个设计的基石：
 * <ul>
 *   <li>查 A 的子树：{@code path LIKE '/1/%'}
 *       —— 如果写成 {@code LIKE '/1%'}，{@code /12/} 也会被命中</li>
 *   <li>判断 C 是 B 的后代：{@code '/1/5/12/'.startsWith('/1/5/')}
 *       —— 天然正确</li>
 * </ul>
 *
 * <p>id 只出现在路径里，所以文件夹改名<b>不需要动子树</b>；
 * 只有移动（换父级）才需要级联重写。这是物化路径相对
 * "parent_id 递归"的核心优势：读多写少的场景下几乎全是收益。
 */
public final class FolderPaths {

    private FolderPaths() {
    }

    /**
     * 由父路径与自身 id 生成路径。
     *
     * @param parentPath 父路径，根级传 {@code null}、空串或 {@code "/"}
     * @param id         自身 ID（必须先 insert 拿到自增 ID 才能算路径）
     */
    public static String of(String parentPath, Long id) {
        if (id == null) {
            throw new IllegalArgumentException("文件夹 id 不能为空：路径依赖自增 ID，必须先落库");
        }
        return normalize(parentPath) + id + "/";
    }

    /**
     * 规范父路径：保证以 {@code /} 开头并结尾。
     *
     * <p>接受 {@code null} / {@code ""} / {@code "/"} / {@code "1/5"} /
     * {@code "/1/5/"} 等写法，统一成 {@code "/"} 或 {@code "/1/5/"}。
     * 不让调用方操心格式，是避免"一个地方漏了斜杠"的唯一办法。
     */
    public static String normalize(String parentPath) {
        if (parentPath == null) {
            return "/";
        }
        String p = parentPath.trim();
        if (p.isEmpty() || p.equals("/")) {
            return "/";
        }
        // 去掉多余的连续斜杠与首尾斜杠，再统一补回来
        p = p.replaceAll("/{2,}", "/");
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        if (!p.endsWith("/")) {
            p = p + "/";
        }
        return p;
    }

    /**
     * 路径的层数：{@code "/1/5/12/"} → 3。根级 {@code "/1/"} → 1。
     *
     * <p>入口先 {@link #normalize}：这个方法会被用来算 {@code folders.depth} 并落库，
     * 一旦某个调用方传了没补尾斜杠的 {@code "1/5"}，按字符数会得到 1 而不是 2，
     * 落库的 depth 就永久错了，之后所有按 depth 排序、按 depth 限制层数的逻辑
     * 都会跟着错。让它自己兜住格式，比要求每个调用方都记得先规范化可靠。
     */
    public static int depthOf(String path) {
        if (path == null || path.isBlank()) {
            return 0;
        }
        String p = normalize(path);
        if (p.equals("/")) {
            return 0;
        }
        int count = 0;
        for (int i = 0; i < p.length(); i++) {
            if (p.charAt(i) == '/') {
                // 末尾的斜杠不额外算一层：每个 id 后面跟一个 '/'，
                // 所以斜杠数就是层数（末尾斜杠对应最后一个 id）
                if (i < p.length() - 1) {
                    count++;
                }
            }
        }
        return count;
    }

    /**
     * 判断 {@code candidate} 是否是 {@code ancestor} 的后代（含自己）。
     *
     * <p>用于两件事：<b>防环</b>（不能把文件夹移到自己的子孙下）
     * 与权限判定（子树内可见）。
     *
     * <p>用字符串前缀而不是 {@code List.contains}：路径里 id 是完整的
     * 数字段，前后都有斜杠，前缀匹配不会出现 {@code 5} 命中 {@code 50} 的问题。
     */
    public static boolean isDescendantOf(String candidate, String ancestor) {
        if (candidate == null || ancestor == null) {
            return false;
        }
        String a = normalize(ancestor);
        String c = normalize(candidate);
        return c.startsWith(a);
    }

    /**
     * 计算移动后子树的新路径：把 {@code oldPrefix} 前缀替换成 {@code newPrefix}。
     *
     * <p><b>两个参数都是"前缀"，不是"父目录"</b>，而且都包含被移动节点自己的 id。
     * 这一点必须说清楚：写成"移到 /2/ 下"会让调用方传 {@code "/2/"}，
     * 结果整棵子树丢了 {@code 5} 这一层，路径变成 {@code /2/12/}，
     * 看起来层级正常、实际归属全错，排查时极难发现。
     *
     * <p>把 {@code /1/5/} 移到 {@code /2/} 下时，调用方应先算出新前缀：
     * <pre>
     * newPrefix = FolderPaths.of("/2/", 5L)   // → "/2/5/"
     * </pre>
     * 然后：
     * <pre>
     * reparent("/1/5/",       "/1/5/", "/2/5/") → "/2/5/"
     * reparent("/1/5/12/",    "/1/5/", "/2/5/") → "/2/5/12/"
     * reparent("/1/5/12/30/", "/1/5/", "/2/5/") → "/2/5/12/30/"
     * </pre>
     *
     * @return 新路径；若 {@code oldPath} 不以 {@code oldPrefix} 开头则返回 null
     */
    public static String reparent(String oldPath, String oldPrefix, String newPrefix) {
        String op = normalize(oldPrefix);
        String np = normalize(newPrefix);
        String p = normalize(oldPath);
        if (!p.startsWith(op)) {
            return null;
        }
        return np + p.substring(op.length());
    }

    /**
     * 删除子树的前缀条件。
     *
     * <p>返回 {@code "/1/5/"} 这样带尾斜杠的前缀，直接用于
     * {@code LIKE prefix || '%'}。单独抽出来是为了让调用方
     * 永远不要自己拼 {@code path + "%"}——漏掉尾斜杠就是前缀污染。
     */
    public static String subtreePrefix(String path) {
        return normalize(path);
    }

    /**
     * 从路径解析出 id 链：{@code /1/5/12/} → {@code [1, 5, 12]}。
     *
     * <p>面包屑导航用。也用于校验路径与父链是否一致（数据自检）。
     */
    public static List<Long> idChain(String path) {
        String p = normalize(path);
        List<Long> ids = new ArrayList<>();
        if (p.equals("/")) {
            return ids;
        }
        for (String seg : p.split("/")) {
            if (seg.isBlank()) {
                continue;
            }
            try {
                ids.add(Long.parseLong(seg));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("路径含非数字段: " + path);
            }
        }
        return ids;
    }

    /** 路径的父路径：{@code /1/5/12/} → {@code /1/5/}；根级 {@code /1/} → {@code /}。 */
    public static String parentOf(String path) {
        String p = normalize(path);
        if (p.equals("/")) {
            return "/";
        }
        String trimmed = p.substring(0, p.length() - 1); // 去掉尾部斜杠 → /1/5/12
        int idx = trimmed.lastIndexOf('/');
        if (idx <= 0) {
            return "/";
        }
        return trimmed.substring(0, idx + 1);
    }
}
