package com.zhidu.entity;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

/**
 * 文档元数据。
 *
 * <p>与 {@code scripts/init-schema.sql} 的 {@code documents} 表对应。
 *
 * <p>字段设计要点：
 * <ul>
 *   <li>{@code scope} 决定可见性（个人/课程/公开），权限判定的第一层</li>
 *   <li>{@code vectorStatus} 与 {@code status} 分开：文件上传完成不等于向量化完成，
 *       前端需要分别展示"上传中"和"索引中"两种状态</li>
 *   <li>{@code fileMd5} + {@code ownerId} 唯一：同一用户重复上传同一文件不重复建索引</li>
 * </ul>
 */
@Entity
@Table(name = "documents", indexes = {
        @Index(name = "idx_folder", columnList = "folder_id"),
        @Index(name = "idx_course", columnList = "course_id"),
        @Index(name = "idx_vector_status", columnList = "vector_status")
})
public class DocumentEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "file_md5", length = 32, nullable = false)
    private String fileMd5;

    @Column(nullable = false)
    private String name;

    @Column(length = 16)
    private String ext;

    @Column(name = "size_bytes", nullable = false)
    private Long sizeBytes = 0L;

    @Column(name = "folder_id")
    private Long folderId;

    @Column(name = "course_id")
    private Long courseId;

    @Column(name = "owner_id", nullable = false)
    private Long ownerId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Scope scope = Scope.COURSE;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Status status = Status.UPLOADING;

    @Enumerated(EnumType.STRING)
    @Column(name = "vector_status", nullable = false, length = 16)
    private VectorStatus vectorStatus = VectorStatus.PENDING;

    @Column(name = "chunk_count", nullable = false)
    private Integer chunkCount = 0;

    @Column(name = "object_key", length = 512)
    private String objectKey;

    @Column(name = "error_msg", length = 1024)
    private String errorMsg;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();

    public enum Scope {
        /** 仅上传者可见 */
        PERSONAL,
        /** 课程成员可见 */
        COURSE,
        /** 所有人可见 */
        PUBLIC
    }

    public enum Status {
        UPLOADING, MERGING, PARSING, COMPLETED, FAILED
    }

    public enum VectorStatus {
        PENDING, PROCESSING, COMPLETED, FAILED
    }

    // ---- getters / setters ----

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getFileMd5() {
        return fileMd5;
    }

    public void setFileMd5(String fileMd5) {
        this.fileMd5 = fileMd5;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getExt() {
        return ext;
    }

    public void setExt(String ext) {
        this.ext = ext;
    }

    public Long getSizeBytes() {
        return sizeBytes;
    }

    public void setSizeBytes(Long sizeBytes) {
        this.sizeBytes = sizeBytes;
    }

    public Long getFolderId() {
        return folderId;
    }

    public void setFolderId(Long folderId) {
        this.folderId = folderId;
    }

    public Long getCourseId() {
        return courseId;
    }

    public void setCourseId(Long courseId) {
        this.courseId = courseId;
    }

    public Long getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(Long ownerId) {
        this.ownerId = ownerId;
    }

    public Scope getScope() {
        return scope;
    }

    public void setScope(Scope scope) {
        this.scope = scope;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public VectorStatus getVectorStatus() {
        return vectorStatus;
    }

    public void setVectorStatus(VectorStatus vectorStatus) {
        this.vectorStatus = vectorStatus;
    }

    public Integer getChunkCount() {
        return chunkCount;
    }

    public void setChunkCount(Integer chunkCount) {
        this.chunkCount = chunkCount;
    }

    public String getObjectKey() {
        return objectKey;
    }

    public void setObjectKey(String objectKey) {
        this.objectKey = objectKey;
    }

    public String getErrorMsg() {
        return errorMsg;
    }

    public void setErrorMsg(String errorMsg) {
        this.errorMsg = errorMsg;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
