package com.zhidu.service.search;

import java.util.List;

/**
 * 检索过滤条件——权限与范围的唯一口径。
 *
 * <p><b>权限口径必须统一</b>：PaiSmart 有过滤器「按 tag 精确匹配」和检索
 * 「按有效标签（含父级递归）」两套不一致的逻辑，改成员后会出现越权。
 * 本项目只保留一套：{@link #userId} + {@link #accessibleCourseIds}
 * + {@link #accessibleFolderIds}，由 {@code AuthzService} 统一计算。
 *
 * @param userId             当前用户 ID
 * @param accessibleCourseIds 可访问的课程 ID（教师=自己教的，学生=加入的）
 * @param accessibleFolderIds 可访问的文件 ID（含父级递归，物化路径展开）
 * @param onlyPublic         是否只看公开资料
 */
public record SearchFilter(
        Long userId,
        List<Long> accessibleCourseIds,
        List<Long> accessibleFolderIds,
        boolean onlyPublic) {

    public SearchFilter {
        accessibleCourseIds = accessibleCourseIds == null ? List.of() : List.copyOf(accessibleCourseIds);
        accessibleFolderIds = accessibleFolderIds == null ? List.of() : List.copyOf(accessibleFolderIds);
    }

    /** 只能看自己的私有文档。 */
    public static SearchFilter personalOnly(Long userId) {
        return new SearchFilter(userId, List.of(), List.of(), false);
    }

    /**
     * 生成 SQL 权限条件片段。
     *
     * <p>语义：<b>自己的私有 OR 公开 OR 我加入的课程 OR 我可访问的文件夹</b>。
     * 注意这是 OR 关系——任一满足即可见。
     *
     * @param alias 表别名，如 "c"
     * @return SQL 片段，参数按顺序放入 {@code params}
     */
    public String toSqlCondition(String alias, List<Object> params) {
        StringBuilder sb = new StringBuilder("(");

        // 1. 自己的文档（含 PERSONAL scope）
        sb.append(alias).append(".owner_id = ? OR ");
        params.add(userId);

        // 2. 公开
        sb.append(alias).append(".scope = 'PUBLIC'");

        // 3. 加入的课程
        if (!onlyPublic && !accessibleCourseIds.isEmpty()) {
            sb.append(" OR ").append(alias).append(".course_id IN (");
            sb.append(String.join(",", java.util.Collections.nCopies(accessibleCourseIds.size(), "?")));
            sb.append(")");
            params.addAll(accessibleCourseIds);
        }

        // 4. 可访问的文件夹（含子树，由调用方展开）
        if (!onlyPublic && !accessibleFolderIds.isEmpty()) {
            sb.append(" OR ").append(alias).append(".folder_id IN (");
            sb.append(String.join(",", java.util.Collections.nCopies(accessibleFolderIds.size(), "?")));
            sb.append(")");
            params.addAll(accessibleFolderIds);
        }

        sb.append(")");
        return sb.toString();
    }
}
