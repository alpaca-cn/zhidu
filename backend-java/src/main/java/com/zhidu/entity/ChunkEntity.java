package com.zhidu.entity;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;

/**
 * 文档切片。
 *
 * <p>与 {@code scripts/init-schema.sql} 的 {@code chunks} 表对应。
 *
 * <h3>关键设计</h3>
 * <ul>
 *   <li>{@code pageNo} 是引用功能的根基——"点回第 93 页"全靠它。
 *       解析器按 slide/页 提取时就已确定，这里只负责存</li>
 *   <li>{@code vector} 存 float[1024] 的原始字节（4096 字节），
 *       不存 JSON/CSV——原因见下</li>
 *   <li>{@code folderId} / {@code courseId} 是冗余列，为了检索时能在 SQL 层
 *       先按权限过滤再算相似度，避免把无权文档的向量也加载进内存</li>
 * </ul>
 *
 * <h3>为什么 vector 用 BLOB 而不是 JSON</h3>
 * 1024 维 float，JSON 序列化后约 12KB（每个数平均 12 字符），
 * 而原始二进制只有 4096 字节。一门课 5000 个 chunk 时：
 * <pre>
 *   JSON : 5000 × 12KB = 60MB   ← 加载进内存做暴力检索会爆
 *   BLOB : 5000 × 4KB  = 20MB   ← 可接受
 * </pre>
 * 而且从 byte[] 直接构造 float[] 比解析 JSON 快得多。
 */
@Entity
@Table(name = "chunks", indexes = {
        @Index(name = "idx_document", columnList = "document_id"),
        @Index(name = "idx_course", columnList = "course_id"),
        @Index(name = "idx_folder", columnList = "folder_id")
})
public class ChunkEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "document_id", nullable = false)
    private Long documentId;

    @Column(name = "folder_id")
    private Long folderId;

    @Column(name = "course_id")
    private Long courseId;

    @Column(name = "chunk_index", nullable = false)
    private Integer chunkIndex;

    @Lob
    @Column(nullable = false, columnDefinition = "MEDIUMTEXT")
    private String text;

    /** 页码（幻灯片号/PDF 页号），从 1 开始。引用功能靠它定位原文。 */
    @Column(name = "page_no")
    private Integer pageNo;

    /** float[1024] 的原始字节，长度 4096。未向量化时为 null。 */
    @Lob
    @Column(columnDefinition = "BLOB")
    private byte[] vector;

    @Column(name = "vector_dim")
    private Integer vectorDim;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    // ---- getters / setters ----

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getDocumentId() {
        return documentId;
    }

    public void setDocumentId(Long documentId) {
        this.documentId = documentId;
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

    public Integer getChunkIndex() {
        return chunkIndex;
    }

    public void setChunkIndex(Integer chunkIndex) {
        this.chunkIndex = chunkIndex;
    }

    public String getText() {
        return text;
    }

    public void setText(String text) {
        this.text = text;
    }

    public Integer getPageNo() {
        return pageNo;
    }

    public void setPageNo(Integer pageNo) {
        this.pageNo = pageNo;
    }

    public byte[] getVector() {
        return vector;
    }

    public void setVector(byte[] vector) {
        this.vector = vector;
    }

    public Integer getVectorDim() {
        return vectorDim;
    }

    public void setVectorDim(Integer vectorDim) {
        this.vectorDim = vectorDim;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
