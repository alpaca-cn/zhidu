package com.zhidu.service.search;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 权限过滤的单元测试。
 *
 * <p>这是 D2 的安全底线：学生 A 不能搜到学生 B 的私有资料。
 * 用纯单元测试验证 {@link SearchFilter} 的语义，
 * 不依赖数据库——因为过滤逻辑的正确性比"能不能连上库"更重要，
 * 而且纯函数测试跑得快、能覆盖边界。
 */
class SearchFilterTest {

    private static final Long ME = 10L;
    private static final Long OTHER = 20L;

    // ---------------------------------------------------------------
    // SQL 条件生成
    // ---------------------------------------------------------------

    @Test
    @DisplayName("SQL 条件包含本人、公开、课程、文件夹四类")
    void sqlConditionCoversFourCases() {
        SearchFilter f = new SearchFilter(ME, List.of(1L, 2L), List.of(100L), false);
        List<Object> params = new java.util.ArrayList<>();

        String sql = f.toSqlCondition("c", params);

        assertTrue(sql.contains("c.owner_id"), "应包含 owner 判断");
        assertTrue(sql.contains("'PUBLIC'"), "应包含公开判断");
        assertTrue(sql.contains("c.course_id IN"), "应包含课程判断");
        assertTrue(sql.contains("c.folder_id IN"), "应包含文件夹判断");

        // 参数顺序：userId, courseIds..., folderIds...
        assertEquals(ME, params.get(0), "第一个参数应是当前用户");
        assertTrue(params.containsAll(List.of(1L, 2L)), "应含课程 ID");
        assertTrue(params.contains(100L), "应含文件夹 ID");
    }

    @Test
    @DisplayName("onlyPublic 时不带课程与文件夹条件")
    void onlyPublicOmitsCourseAndFolder() {
        SearchFilter f = new SearchFilter(-1L, List.of(1L), List.of(100L), true);
        String sql = f.toSqlCondition("c", new java.util.ArrayList<>());

        assertFalse(sql.contains("c.course_id IN"), "只看公开时不该带课程条件");
        assertFalse(sql.contains("c.folder_id IN"), "只看公开时不该带文件夹条件");
        assertTrue(sql.contains("'PUBLIC'"), "仍应保留公开判断");
    }

    @Test
    @DisplayName("空课程与空文件夹不生成 IN () 这种非法 SQL")
    void emptyListsProduceValidSql() {
        SearchFilter f = new SearchFilter(ME, List.of(), List.of(), false);
        String sql = f.toSqlCondition("c", new java.util.ArrayList<>());

        assertFalse(sql.contains("IN ()"), "空的 IN () 是非法 SQL");
        assertFalse(sql.contains("c.course_id IN"), "空课程列表不该生成条件");
    }

    @Test
    @DisplayName("null 输入被规整成空列表，不抛异常")
    void nullListsNormalized() {
        assertDoesNotThrow(() -> {
            SearchFilter f = new SearchFilter(ME, null, null, false);
            assertEquals(List.of(), f.accessibleCourseIds());
            assertEquals(List.of(), f.accessibleFolderIds());
        });
    }

    @Test
    @DisplayName("personalOnly 只返回本人")
    void personalOnly() {
        SearchFilter f = SearchFilter.personalOnly(ME);
        assertEquals(ME, f.userId());
        assertTrue(f.accessibleCourseIds().isEmpty());
        assertTrue(f.accessibleFolderIds().isEmpty());
        assertFalse(f.onlyPublic());
    }

    @Test
    @DisplayName("不可变：传入的列表被拷贝，外部修改不影响")
    void listsAreDefensiveCopied() {
        List<Long> courses = new java.util.ArrayList<>(List.of(1L));
        SearchFilter f = new SearchFilter(ME, courses, List.of(), false);

        courses.add(999L);  // 修改原列表

        assertEquals(List.of(1L), f.accessibleCourseIds(),
                "构造后修改原列表不应影响 SearchFilter");
    }

    @Test
    @DisplayName("参数数量与 SQL 占位符数量一致")
    void paramCountMatchesPlaceholders() {
        SearchFilter f = new SearchFilter(ME, List.of(1L, 2L, 3L), List.of(100L, 200L), false);
        List<Object> params = new java.util.ArrayList<>();
        String sql = f.toSqlCondition("c", params);

        long placeholders = sql.chars().filter(ch -> ch == '?').count();
        assertEquals(placeholders, params.size(),
                "占位符数量必须与参数数量一致，否则 JDBC 会报错");
    }
}
