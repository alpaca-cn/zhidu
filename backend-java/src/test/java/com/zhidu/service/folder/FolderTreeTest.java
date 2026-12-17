package com.zhidu.service.folder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.zhidu.entity.FolderEntity;
import com.zhidu.repository.CourseMemberRepository;
import com.zhidu.repository.FolderRepository;

/**
 * 文件夹树拼装测试。
 *
 * <p><b>为什么单独写这个</b>：树拼装里有一个只在"有叶子文件夹"时才出现的
 * 崩溃——{@code byParent.getOrDefault(id, List.of())} 返回的是不可变列表，
 * 紧接着调 {@code kids.sort(...)} 会抛 {@code UnsupportedOperationException}。
 *
 * <p>它在"课程还没有任何文件夹"时不会暴露（{@code tree()} 直接返回空列表），
 * 只有在教师建了第一个文件夹之后才会 500。所以空树测试通过 ≠ 树能用。
 */
class FolderTreeTest {

    private FolderEntity folder(long id, String name, Long parentId, String path, int depth) {
        FolderEntity f = new FolderEntity();
        f.setId(id);
        f.setOwnerType(FolderEntity.OwnerType.COURSE);
        f.setOwnerId(1L);
        f.setParentId(parentId);
        f.setName(name);
        f.setPath(path);
        f.setDepth(depth);
        return f;
    }

    private FolderService serviceWith(List<FolderEntity> all) {
        FolderRepository repo = mock(FolderRepository.class);
        CourseMemberRepository members = mock(CourseMemberRepository.class);
        when(repo.findByOwnerTypeAndOwnerIdOrderByDepthAscIdAsc(any(), eq(1L))).thenReturn(all);
        return new FolderService(repo, members);
    }

    @Test
    @DisplayName("只有根节点（无子文件夹）—— 曾经在这里崩")
    void singleRootWithoutChildren() {
        FolderService svc = serviceWith(List.of(folder(1L, "第3章 死锁", null, "/1/", 1)));

        List<FolderService.TreeNode> tree = svc.tree(FolderEntity.OwnerType.COURSE, 1L);

        assertEquals(1, tree.size(), "应有一棵根节点");
        assertEquals("第3章 死锁", tree.get(0).name());
        assertNotNull(tree.get(0).children(), "children 不能是 null");
        assertTrue(tree.get(0).children().isEmpty(), "叶子节点没有子节点");
    }

    @Test
    @DisplayName("多级嵌套：父子结构正确")
    void nestedTree() {
        FolderService svc = serviceWith(List.of(
                folder(1L, "第一章", null, "/1/", 1),
                folder(2L, "1.1 概述", 1L, "/1/2/", 2),
                folder(3L, "1.1.1 细节", 2L, "/1/2/3/", 3),
                folder(4L, "第二章", null, "/4/", 1)));

        List<FolderService.TreeNode> tree = svc.tree(FolderEntity.OwnerType.COURSE, 1L);

        assertEquals(2, tree.size(), "两个根：第一章、第二章");
        var first = tree.get(0);
        assertEquals(1, first.children().size(), "第一章下有一个子节点");
        assertEquals("1.1 概述", first.children().get(0).name());
        assertEquals(1, first.children().get(0).children().size(), "再下一层");
        assertEquals("1.1.1 细节", first.children().get(0).children().get(0).name());
        assertTrue(tree.get(1).children().isEmpty(), "第二章是叶子");
    }

    @Test
    @DisplayName("同级按 id 升序")
    void siblingsSortedById() {
        FolderService svc = serviceWith(List.of(
                folder(5L, "b", null, "/5/", 1),
                folder(2L, "a", null, "/2/", 1),
                folder(9L, "c", null, "/9/", 1)));

        List<FolderService.TreeNode> tree = svc.tree(FolderEntity.OwnerType.COURSE, 1L);

        assertEquals(List.of("a", "b", "c"), tree.stream().map(FolderService.TreeNode::name).toList());
    }

    @Test
    @DisplayName("空树不报错")
    void emptyTree() {
        FolderService svc = serviceWith(List.of());
        assertTrue(svc.tree(FolderEntity.OwnerType.COURSE, 1L).isEmpty());
    }
}
