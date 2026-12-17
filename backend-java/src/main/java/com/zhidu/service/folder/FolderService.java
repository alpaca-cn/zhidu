package com.zhidu.service.folder;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.zhidu.common.GlobalExceptionHandler.NotFoundException;
import com.zhidu.entity.FolderEntity;
import com.zhidu.repository.FolderRepository;
import com.zhidu.repository.CourseMemberRepository;
import com.zhidu.service.auth.CurrentUser;

/**
 * 文件夹树。
 *
 * <p>三种操作的成本差别很大，值得说清楚：
 * <table border="1">
 *   <tr><th>操作</th><th>要改什么</th><th>成本</th></tr>
 *   <tr><td>新建</td><td>只写一条</td><td>O(1)</td></tr>
 *   <tr><td>改名</td><td>只改 name（路径里是 id，不含名字）</td><td>O(1)</td></tr>
 *   <tr><td>移动</td><td>重写整棵子树的 path 与 depth</td><td>O(子树大小)</td></tr>
 * </table>
 * 移动之所以贵，是因为路径里嵌了祖先链。这是物化路径的固有代价，
 * 但移动文件夹在真实使用中极少发生（建好资料目录后基本不动），
 * 而"取一棵子树"是每次打开资料库都要做的事。这个交换是划算的。
 */
@Service
public class FolderService {

    private static final Logger log = LoggerFactory.getLogger(FolderService.class);

    /** 嵌套深度上限。防止用户建出 200 层目录把 UI 和面包屑撑爆。 */
    private static final int MAX_DEPTH = 10;

    private final FolderRepository folderRepository;
    private final CourseMemberRepository courseMemberRepository;

    public FolderService(FolderRepository folderRepository,
                         CourseMemberRepository courseMemberRepository) {
        this.folderRepository = folderRepository;
        this.courseMemberRepository = courseMemberRepository;
    }

    /** 树的节点视图。 */
    public record TreeNode(Long id, String name, String path, int depth, List<TreeNode> children) {
    }

    // ================================================================
    // 查询
    // ================================================================

    /**
     * 取一棵完整的树。
     *
     * <p>一次查全部再在内存里拼，而不是递归查库：一门课的目录通常几十个，
     * 一次 {@code SELECT} 比 N 次往返快得多，也避免了 N+1。
     * 拼树用 id → node 的 map，单遍完成。
     */
    @Transactional(readOnly = true)
    public List<TreeNode> tree(FolderEntity.OwnerType ownerType, Long ownerId) {
        List<FolderEntity> all = folderRepository
                .findByOwnerTypeAndOwnerIdOrderByDepthAscIdAsc(ownerType, ownerId);
        if (all.isEmpty()) {
            return List.of();
        }

        Map<Long, List<FolderEntity>> byParent = new LinkedHashMap<>();
        List<FolderEntity> roots = new ArrayList<>();
        for (FolderEntity f : all) {
            if (f.getParentId() == null) {
                roots.add(f);
            } else {
                byParent.computeIfAbsent(f.getParentId(), k -> new ArrayList<>()).add(f);
            }
        }
        roots.sort(Comparator.comparing(FolderEntity::getId));

        List<TreeNode> out = new ArrayList<>(roots.size());
        for (FolderEntity r : roots) {
            out.add(build(r, byParent));
        }
        return out;
    }

    private TreeNode build(FolderEntity node, Map<Long, List<FolderEntity>> byParent) {
        // 必须包一层可变的 ArrayList：
        // getOrDefault 的默认值 List.of() 是**不可变**的，直接 kids.sort() 会抛
        // UnsupportedOperationException。表现为"只要有叶子文件夹，整棵树就 500"——
        // 空树时 build 不被调用，所以这个 bug 在建第一个文件夹前不会暴露。
        List<FolderEntity> kids = new ArrayList<>(byParent.getOrDefault(node.getId(), List.of()));
        List<TreeNode> children = new ArrayList<>(kids.size());
        kids.sort(Comparator.comparing(FolderEntity::getId));
        for (FolderEntity k : kids) {
            children.add(build(k, byParent));
        }
        return new TreeNode(node.getId(), node.getName(), node.getPath(),
                node.getDepth(), children);
    }

    /** 按 id 取，不存在抛 404。 */
    @Transactional(readOnly = true)
    public FolderEntity get(Long id) {
        return folderRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("文件夹不存在: " + id));
    }

    /**
     * 子树内的全部文件夹 id（含自己）。
     *
     * <p>权限判定要用：能访问某文件夹就意味着能访问它的所有子孙。
     */
    @Transactional(readOnly = true)
    public List<Long> subtreeIds(Long folderId) {
        FolderEntity f = get(folderId);
        return folderRepository.findSubtree(FolderPaths.subtreePrefix(f.getPath()))
                .stream()
                .map(FolderEntity::getId)
                .toList();
    }

    // ================================================================
    // 写操作
    // ================================================================

    /**
     * 新建文件夹。
     *
     * <p>流程上必须先 insert 拿到自增 id，再用 id 算路径并 update。
     * 不能先算路径再 insert——路径是由 id 构成的，此时还没有 id。
     *
     * <p>两阶段写入在同一事务里，中间态（path 为空的记录）对外不可见。
     */
    @Transactional
    public FolderEntity create(FolderEntity.OwnerType ownerType, Long ownerId,
                               Long parentId, String name) {
        String folderName = requireName(name);

        FolderEntity parent = null;
        if (parentId != null) {
            parent = get(parentId);
            if (parent.getOwnerType() != ownerType || !parent.getOwnerId().equals(ownerId)) {
                throw new CurrentUser.ForbiddenException("不能在他人的文件夹下建子目录");
            }
            if (parent.getDepth() >= MAX_DEPTH) {
                throw new IllegalArgumentException("目录层级已达上限 " + MAX_DEPTH + " 层");
            }
            if (folderRepository.existsByOwnerTypeAndOwnerIdAndParentIdAndName(
                    ownerType, ownerId, parentId, folderName)) {
                throw new IllegalArgumentException("同一目录下已有同名文件夹: " + folderName);
            }
        } else {
            // 根级重名检查：parentId 为 null 时 JPA 派生查询的 null 语义
            // 在部分库里是 IS NULL，为了不依赖这个行为，这里手工判
            boolean duplicated = folderRepository
                    .findByOwnerTypeAndOwnerIdOrderByDepthAscIdAsc(ownerType, ownerId)
                    .stream()
                    .anyMatch(f -> f.getParentId() == null && f.getName().equals(folderName));
            if (duplicated) {
                throw new IllegalArgumentException("同一目录下已有同名文件夹: " + folderName);
            }
        }

        // 第一阶段：先落库拿 id
        FolderEntity f = new FolderEntity();
        f.setOwnerType(ownerType);
        f.setOwnerId(ownerId);
        f.setParentId(parentId);
        f.setName(folderName);
        f.setPath("/"); // 占位，拿到 id 后立刻重算
        f.setDepth(0);
        f = folderRepository.save(f);

        // 第二阶段：用 id 算真实路径
        String parentPath = parent == null ? "/" : parent.getPath();
        String path = FolderPaths.of(parentPath, f.getId());
        f.setPath(path);
        f.setDepth(FolderPaths.depthOf(path));
        folderRepository.save(f);

        log.info("新建文件夹 id={} path={} name={}", f.getId(), path, folderName);
        return f;
    }

    /**
     * 重命名。
     *
     * <p>只改 name，<b>不动 path 与子树</b>——路径里存的是 id 不是名字。
     * 这是物化路径设计带来的直接好处。
     */
    @Transactional
    public FolderEntity rename(Long id, String newName) {
        FolderEntity f = get(id);
        String name = requireName(newName);
        f.setName(name);
        folderRepository.save(f);
        log.info("重命名文件夹 id={} → {}", id, name);
        return f;
    }

    /**
     * 移动文件夹。
     *
     * <p>三件事必须做对：
     * <ol>
     *   <li><b>防环</b>：不能把 A 移到 A 自己或 A 的子孙下，否则树断裂，
     *       遍历时死循环</li>
     *   <li><b>级联重写子树路径</b>：父子孙的 path 都要改，
     *       不然查 A 的子树时 B 还挂在旧路径下</li>
     *   <li><b>重算 depth</b>：层级变了，depth 跟着变</li>
     * </ol>
     *
     * @param newParentId 目标父文件夹；{@code null} 表示移到根级
     */
    @Transactional
    public FolderEntity move(Long id, Long newParentId) {
        FolderEntity f = get(id);

        if (id.equals(newParentId)) {
            throw new IllegalArgumentException("不能把文件夹移到它自己下面");
        }

        FolderEntity newParent = null;
        if (newParentId != null) {
            newParent = get(newParentId);

            if (newParent.getOwnerType() != f.getOwnerType()
                    || !newParent.getOwnerId().equals(f.getOwnerId())) {
                throw new CurrentUser.ForbiddenException("不能移动到其他课程/用户的目录下");
            }
            // 防环：目标父级不能是自己的子孙
            if (FolderPaths.isDescendantOf(newParent.getPath(), f.getPath())) {
                throw new IllegalArgumentException(
                        "不能把文件夹移到它自己的子目录下：" + newParent.getPath()
                                + " 属于 " + f.getPath());
            }
        }

        int newDepth = newParent == null ? 1 : newParent.getDepth() + 1;
        String newPrefix = FolderPaths.of(newParent == null ? "/" : newParent.getPath(), f.getId());

        // 级联：整棵子树按前缀替换
        String oldPrefix = FolderPaths.subtreePrefix(f.getPath());
        List<FolderEntity> subtree = folderRepository.findSubtree(oldPrefix);
        int moved = 0;
        for (FolderEntity node : subtree) {
            String oldPath = node.getPath();
            String newPath = FolderPaths.reparent(oldPath, oldPrefix, newPrefix);
            if (newPath == null) {
                // 理论上不会发生（findSubtree 就是按前缀查的），
                // 出现说明数据已经被改坏了，宁可失败也不要写一半
                throw new IllegalStateException(
                        "子树路径与前缀不匹配: path=" + oldPath + " prefix=" + oldPrefix);
            }
            node.setPath(newPath);
            int oldNodeDepth = node.getDepth() == null ? 0 : node.getDepth();
            node.setDepth(oldNodeDepth - f.getDepth() + newDepth);
            folderRepository.save(node);
            moved++;
        }

        f.setParentId(newParentId);
        folderRepository.save(f);

        log.info("移动文件夹 id={} → parent={} 子树 {} 个节点 path 前缀 {} → {}",
                id, newParentId, moved, oldPrefix, newPrefix);
        return f;
    }

    /**
     * 删除文件夹（级联子孙）。
     *
     * <p>只删文件夹本身，<b>不删里面的文档</b>——文档会变成"无归属"。
     * 这看起来不彻底，但比误删资料安全得多：资料是教师上传的原始材料，
     * 而文件夹只是一个视图。调用方（Controller）负责在响应里
     * 告知"有 N 个文件被移到了根目录"。
     *
     * @return 被删除的文件夹数量与被解绑的文档数量
     */
    @Transactional
    public DeleteResult delete(Long id) {
        FolderEntity f = get(id);
        List<FolderEntity> subtree = folderRepository.findSubtree(
                FolderPaths.subtreePrefix(f.getPath()));

        // 按深度倒序删，避免留下"父没了子还在"的中间态（虽然外键是 SET NULL）
        subtree.sort(Comparator.comparing(FolderEntity::getDepth).reversed());
        folderRepository.deleteAll(subtree);

        log.info("删除文件夹 id={} path={} 及 {} 个子目录", id, f.getPath(), subtree.size() - 1);
        return new DeleteResult(subtree.size());
    }

    /**
     * 删除结果。
     *
     * <p>{@code folderCount} 含被删的全部层级。文档解绑由 Controller
     * 单独处理（需要 DocumentRepository，不放在本服务里，避免包间耦合）。
     */
    public record DeleteResult(int folderCount) {
    }

    // ================================================================
    // 权限
    // ================================================================

    /**
     * 判断当前用户能否读这个文件夹。
     *
     * <p>COURSE 类型：必须是课程成员。
     * USER 类型：必须是本人。
     */
    public void assertReadable(FolderEntity f, CurrentUser.Principal me) {
        switch (f.getOwnerType()) {
            case COURSE -> {
                if (me.isAdmin()) {
                    return;
                }
                if (!courseMemberRepository.existsByCourseIdAndUserId(f.getOwnerId(), me.userId())) {
                    throw new CurrentUser.ForbiddenException(
                            "不是课程 " + f.getOwnerId() + " 的成员，无权访问该目录");
                }
            }
            case USER -> {
                if (!f.getOwnerId().equals(me.userId()) && !me.isAdmin()) {
                    throw new CurrentUser.ForbiddenException("无权访问他人的个人目录");
                }
            }
        }
    }

    /** 判断能否写（当前只有课程教师与本人可写）。 */
    public void assertWritable(FolderEntity f, CurrentUser.Principal me) {
        switch (f.getOwnerType()) {
            case COURSE -> {
                if (me.isAdmin()) {
                    return;
                }
                var m = courseMemberRepository.findByCourseIdAndUserId(f.getOwnerId(), me.userId())
                        .orElseThrow(() -> new CurrentUser.ForbiddenException("不是该课程成员"));
                if (m.getRole() != com.zhidu.entity.CourseMemberEntity.MemberRole.TEACHER) {
                    throw new CurrentUser.ForbiddenException("只有教师可以修改课程资料目录");
                }
            }
            case USER -> {
                if (!f.getOwnerId().equals(me.userId())) {
                    throw new CurrentUser.ForbiddenException("无权修改他人的个人目录");
                }
            }
        }
    }

    /** 课程教师可写的快速判断，供 Controller 建根目录前调用。 */
    public void assertCourseTeacher(Long courseId, CurrentUser.Principal me) {
        if (me.isAdmin()) {
            return;
        }
        var m = courseMemberRepository.findByCourseIdAndUserId(courseId, me.userId())
                .orElseThrow(() -> new CurrentUser.ForbiddenException("不是该课程成员"));
        if (m.getRole() != com.zhidu.entity.CourseMemberEntity.MemberRole.TEACHER) {
            throw new CurrentUser.ForbiddenException("只有教师可以管理课程资料目录");
        }
    }

    private static String requireName(String name) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) {
            throw new IllegalArgumentException("文件夹名不能为空");
        }
        if (n.length() > 128) {
            throw new IllegalArgumentException("文件夹名过长（最多 128 字）");
        }
        if (n.contains("/")) {
            // 路径用 / 作分隔符，名字里带 / 会破坏物化路径
            throw new IllegalArgumentException("文件夹名不能包含斜杠");
        }
        return n;
    }

    /** 供 Controller 判断 owner 归属用。 */
    public static FolderEntity.OwnerType ownerTypeOf(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("ownerType 不能为空（COURSE 或 USER）");
        }
        try {
            return FolderEntity.OwnerType.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("ownerType 只能是 COURSE 或 USER，收到: " + raw);
        }
    }
}
