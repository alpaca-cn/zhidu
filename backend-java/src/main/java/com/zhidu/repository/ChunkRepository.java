package com.zhidu.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.zhidu.entity.ChunkEntity;

public interface ChunkRepository extends JpaRepository<ChunkEntity, Long> {

    /** 按文档取全部切片，按页与序号排好（构建引用上下文时用）。 */
    List<ChunkEntity> findByDocumentIdOrderByPageNoAscChunkIndexAsc(Long documentId);

    /** 批量取某课程的所有切片（暴力向量检索的候选集）。 */
    @Query("select c from ChunkEntity c where c.courseId = :courseId")
    List<ChunkEntity> findAllByCourseId(@Param("courseId") Long courseId);

    /** 只取已向量化的切片，避免把 null 向量也加载进内存。 */
    @Query("""
            select c from ChunkEntity c
            where c.courseId = :courseId
              and c.vector is not null
              and c.vectorDim = :dim
            """)
    List<ChunkEntity> findVectorizedByCourseId(
            @Param("courseId") Long courseId,
            @Param("dim") Integer dim);

    /**
     * 关键词检索（MySQL ngram 全文）。
     *
     * <p><b>courseId 传 null 时搜全部</b>——而不是搜 course_id = null。
     * 这个区别很关键：早期上传的文档没有关联课程时 course_id 是 NULL，
     * 用 {@code c.course_id = :courseId} 会让空值永远匹配不上。
     */
    @Query(value = """
            select c.* from chunks c
            where match(c.text) against (:query in natural language mode)
              and (:courseId is null or c.course_id = :courseId)
            order by match(c.text) against (:query in natural language mode) desc
            limit :limit
            """, nativeQuery = true)
    List<ChunkEntity> searchByKeyword(
            @Param("query") String query,
            @Param("courseId") Long courseId,
            @Param("limit") int limit);

    /** 无课程范围的关键词检索（courseId 为 NULL 的文档也能查到）。 */
    @Query(value = """
            select c.* from chunks c
            where match(c.text) against (:query in natural language mode)
            order by match(c.text) against (:query in natural language mode) desc
            limit :limit
            """, nativeQuery = true)
    List<ChunkEntity> searchByKeywordAll(
            @Param("query") String query,
            @Param("limit") int limit);

    /**
     * 取某课程已向量化的切片。
     *
     * <p><b>注意</b>：这里不能用 {@code (:courseId is null or c.courseId = :courseId)}——
     * Hibernate 6 对这种 null 参数推断有坑，实测会导致查询恒空。
     * 所以拆成两个方法，由调用方按条件选择。
     */
    @Query("""
            select c from ChunkEntity c
            where c.vector is not null
              and c.vectorDim = :dim
              and c.courseId = :courseId
            """)
    List<ChunkEntity> findVectorizedByCourse(
            @Param("courseId") Long courseId,
            @Param("dim") Integer dim);

    /** 取全部已向量化的切片（不限课程，覆盖 course_id 为 NULL 的文档）。 */
    @Query("""
            select c from ChunkEntity c
            where c.vector is not null
              and c.vectorDim = :dim
            """)
    List<ChunkEntity> findVectorizedAll(@Param("dim") Integer dim);

    @Modifying
    @Query("delete from ChunkEntity c where c.documentId = :documentId")
    void deleteByDocumentId(@Param("documentId") Long documentId);

    /**
     * 把某文档所有切片的课程/文件夹归属改成新的。
     *
     * <p>用于"去重命中但目标课程不同"的场景：文件已存在、直接复用文档记录时，
     * 切片上冗余的 {@code course_id} 必须同步改，否则按课程过滤仍然查不到。
     * （D1 遗留的 {@code course_id = NULL} 也能被这条修正。）
     */
    @Modifying
    @Query("""
            update ChunkEntity c
               set c.courseId = :courseId,
                   c.folderId = :folderId
             where c.documentId = :documentId
            """)
    int updateCourseIdByDocumentId(
            @Param("documentId") Long documentId,
            @Param("courseId") Long courseId,
            @Param("folderId") Long folderId);

    long countByDocumentId(Long documentId);
}
