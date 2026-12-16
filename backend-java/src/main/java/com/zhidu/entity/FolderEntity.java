package com.zhidu.entity;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * 文件夹（物化路径树）。
 *
 * <p>与 {@code scripts/init-schema.sql} 的 {@code folders} 表对应。
 *
 * <h3>为什么用物化路径而不是 parent_id 递归</h3>
 * 取一棵子树是复习/资料库里最高频的查询（"这门课的资料全部目录"、"这个文件夹
 * 下所有文件"）。物化路径把它变成一次前缀匹配：
 * <pre>
 * SELECT * FROM folders WHERE path LIKE '/1/5/%'
 * </pre>
 * 而 parent_id 递归需要应用层循环或 MySQL 8 的递归 CTE，读起来和调优都更麻烦。
 * 代价是移动文件夹时要级联更新整棵子树的 path——这在
 * {@link com.zhidu.service.folder.FolderService} 里处理，且是低频操作。
 *
 * <p><b>path 格式约定</b>：以 {@code /} 开头、以 {@code /} 结尾，形如
 * {@code /1/5/12/}。首尾都有斜杠是关键——否则 {@code LIKE '/1/5%'} 会把
 * {@code /1/50/} 也匹配进来（前缀污染）。
 *
 * <p>{@code depth} 等于 path 里的层数（根文件夹为 1），冗余存储是为了
 * 排序与限制嵌套层级时不必解析字符串。
 */
@Entity
@Table(name = "folders")
public class FolderEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(name = "owner_type", nullable = false, length = 16)
    private OwnerType ownerType;

    /** COURSE -> courses.id，USER -> users.id。 */
    @Column(name = "owner_id", nullable = false)
    private Long ownerId;

    @Column(name = "parent_id")
    private Long parentId;

    @Column(nullable = false, length = 128)
    private String name;

    @Column(nullable = false, length = 512)
    private String path;

    @Column(nullable = false)
    private Integer depth = 0;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    public enum OwnerType {
        COURSE, USER
    }

    // ---- getters / setters ----

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public OwnerType getOwnerType() {
        return ownerType;
    }

    public void setOwnerType(OwnerType ownerType) {
        this.ownerType = ownerType;
    }

    public Long getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(Long ownerId) {
        this.ownerId = ownerId;
    }

    public Long getParentId() {
        return parentId;
    }

    public void setParentId(Long parentId) {
        this.parentId = parentId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getPath() {
        return path;
    }

    public void setPath(String path) {
        this.path = path;
    }

    public Integer getDepth() {
        return depth;
    }

    public void setDepth(Integer depth) {
        this.depth = depth;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
