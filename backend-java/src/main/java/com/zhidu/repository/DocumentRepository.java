package com.zhidu.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.zhidu.entity.DocumentEntity;

public interface DocumentRepository extends JpaRepository<DocumentEntity, Long> {

    /** 同一用户上传同一文件不重复建索引。 */
    Optional<DocumentEntity> findByFileMd5AndOwnerId(String fileMd5, Long ownerId);

    /** 按课程列出（教师视角）。 */
    List<DocumentEntity> findByCourseIdOrderByCreatedAtDesc(Long courseId);

    /**
     * 列出未关联课程的文档。
     *
     * <p>D1 阶段上传的文档可能没传 courseId，这类文档在演示时也要能看到，
     * 否则课程页面会是空的。D2 接入完整课程体系后应去掉这个兜底。
     */
    List<DocumentEntity> findByCourseIdIsNullOrderByCreatedAtDesc();

    /** 按文件夹列出。 */
    List<DocumentEntity> findByFolderIdOrderByCreatedAtDesc(Long folderId);

    /** 待向量化的文档。 */
    @Query("select d from DocumentEntity d where d.vectorStatus = :status order by d.id")
    List<DocumentEntity> findByVectorStatus(@Param("status") DocumentEntity.VectorStatus status);

    /** 课程内已完成向量化的文档数，用于状态展示。 */
    long countByCourseIdAndVectorStatus(Long courseId, DocumentEntity.VectorStatus status);
}
