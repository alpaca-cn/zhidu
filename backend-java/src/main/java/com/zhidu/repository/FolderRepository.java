package com.zhidu.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.zhidu.entity.FolderEntity;

public interface FolderRepository extends JpaRepository<FolderEntity, Long> {

    /** 某个 owner（课程或个人库）下的全部文件夹，一次取回内存里拼树。 */
    List<FolderEntity> findByOwnerTypeAndOwnerIdOrderByDepthAscIdAsc(
            FolderEntity.OwnerType ownerType, Long ownerId);

    /**
     * 取子树（含自己）。
     *
     * <p>物化路径前缀匹配。用 {@code path LIKE '/1/5/%'} 而不是
     * {@code '/1/5%'}：后者会把 {@code /1/50/} 也匹配进来。
     * 参数里已经带好了首尾斜杠，见 {@code FolderService#upsertSubtreePrefix}。
     *
     * <p>注意这里要转义 LIKE 通配符：路径里虽然只有数字和斜杠，
     * 但拼 SQL 时如果有 {@code %} 或 {@code _} 会变成通配符。
     * 路径格式由服务层保证只有 {@code /} 和数字，故此处不额外转义。
     */
    @Query("""
            select f from FolderEntity f
            where f.path like concat(:pathPrefix, '%')
            order by f.depth asc, f.id asc
            """)
    List<FolderEntity> findSubtree(@Param("pathPrefix") String pathPrefix);

    /** 同一父级下是否已有同名文件夹（重名不允许，避免前端树出现两个同名节点）。 */
    boolean existsByOwnerTypeAndOwnerIdAndParentIdAndName(
            FolderEntity.OwnerType ownerType, Long ownerId, Long parentId, String name);

    /** 子文件夹数量，删除前判断是否需要级联。 */
    long countByParentId(Long parentId);
}
