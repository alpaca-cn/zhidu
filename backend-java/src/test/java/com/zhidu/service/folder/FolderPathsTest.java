package com.zhidu.service.folder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * 物化路径的边界测试。
 *
 * <p>这一组测试的目标不是"覆盖率好看"，而是把那些<b>线上会静默出错</b>
 * 的情况钉死：路径少一个斜杠、前缀匹配把 /12/ 当成 /1/ 的子孙、
 * 移动到自己的子目录导致环。这些错误都不会抛异常，只会表现为
 * "文件在库里但列表里看不到"，没有测试就只能靠肉眼比对字符串。
 */
class FolderPathsTest {

    @Nested
    @DisplayName("of：由父路径拼出自身路径")
    class Of {

        @Test
        @DisplayName("根级文件夹：父路径 null / 空串 / 斜杠，结果都是 /id/")
        void rootLevel() {
            assertEquals("/1/", FolderPaths.of(null, 1L));
            assertEquals("/1/", FolderPaths.of("", 1L));
            assertEquals("/1/", FolderPaths.of("/", 1L));
            assertEquals("/1/", FolderPaths.of("   ", 1L), "纯空白也应视为根级");
        }

        @Test
        @DisplayName("子文件夹：父路径末尾没斜杠也要补上，不能拼成 /1 5/")
        void childOf() {
            // 这是最容易出错的一条：父路径写成 "1" 而不是 "/1/"，
            // 天真的字符串拼接会得到 "15/"，把两个不同的 id 糊在一起
            assertEquals("/1/5/", FolderPaths.of("/1/", 5L));
            assertEquals("/1/5/", FolderPaths.of("/1", 5L));
            assertEquals("/1/5/", FolderPaths.of("1/", 5L));
            assertEquals("/1/5/", FolderPaths.of("1", 5L), "不带斜杠的裸 id 也要能正确处理");
        }

        @Test
        @DisplayName("三层：id 逐段追加")
        void threeLevels() {
            String a = FolderPaths.of(null, 1L);
            String b = FolderPaths.of(a, 5L);
            String c = FolderPaths.of(b, 12L);
            assertEquals("/1/5/12/", c);
        }

        @Test
        @DisplayName("id 为空直接抛异常：路径依赖自增 ID，必须落库后才能算")
        void nullId() {
            IllegalArgumentException e = assertThrows(
                    IllegalArgumentException.class, () -> FolderPaths.of("/1/", null));
            assertTrue(e.getMessage().contains("id"), "异常信息应指明是 id 的问题");
        }
    }

    @Nested
    @DisplayName("normalize：任何写法都收敛成首尾带斜杠")
    class Normalize {

        @Test
        @DisplayName("null / 空 / 单个斜杠 统一成根路径")
        void rootForms() {
            assertEquals("/", FolderPaths.normalize(null));
            assertEquals("/", FolderPaths.normalize(""));
            assertEquals("/", FolderPaths.normalize("   "));
            assertEquals("/", FolderPaths.normalize("/"));
        }

        @Test
        @DisplayName("首尾斜杠缺失都补齐")
        void fixesEdges() {
            assertEquals("/1/5/", FolderPaths.normalize("1/5"));
            assertEquals("/1/5/", FolderPaths.normalize("/1/5"));
            assertEquals("/1/5/", FolderPaths.normalize("1/5/"));
            assertEquals("/1/5/", FolderPaths.normalize("/1/5/"));
        }

        @Test
        @DisplayName("连续斜杠折叠成一个，不做无限增长")
        void collapsesRepeats() {
            assertEquals("/1/5/", FolderPaths.normalize("//1//5//"));
            assertEquals("/1/5/", FolderPaths.normalize("/1///5/"));
        }

        @Test
        @DisplayName("幂等：规范化两次结果不变")
        void idempotent() {
            String once = FolderPaths.normalize("1/5");
            assertEquals(once, FolderPaths.normalize(once));
        }
    }

    @Nested
    @DisplayName("depthOf：层数")
    class Depth {

        @Test
        @DisplayName("根路径算 0 层，根级文件夹算 1 层")
        void basics() {
            assertEquals(0, FolderPaths.depthOf(null));
            assertEquals(0, FolderPaths.depthOf("/"));
            assertEquals(1, FolderPaths.depthOf("/1/"));
            assertEquals(2, FolderPaths.depthOf("/1/5/"));
            assertEquals(3, FolderPaths.depthOf("/1/5/12/"));
        }

        @Test
        @DisplayName("规范化前后层数一致：末尾斜杠不额外算一层")
        void consistentAfterNormalize() {
            assertEquals(FolderPaths.depthOf("/1/5/"), FolderPaths.depthOf("1/5"));
        }

        @Test
        @DisplayName("多层 id 不会因为位数不同而错乱")
        void ignoresIdWidth() {
            // 这条防的是"按字符数算层数"的写法
            assertEquals(2, FolderPaths.depthOf("/1/123456/"));
        }
    }

    @Nested
    @DisplayName("isDescendantOf：防环与权限判定的共同基础")
    class Descendant {

        @Test
        @DisplayName("自己算自己的后代（含自己），子树查询要用这个语义")
        void selfIsDescendant() {
            assertTrue(FolderPaths.isDescendantOf("/1/5/", "/1/5/"));
        }

        @Test
        @DisplayName("深层子孙成立")
        void deepChild() {
            assertTrue(FolderPaths.isDescendantOf("/1/5/12/", "/1/"));
            assertTrue(FolderPaths.isDescendantOf("/1/5/12/", "/1/5/"));
        }

        @Test
        @DisplayName("祖先是后代的反面不成立")
        void ancestorIsNotDescendant() {
            assertFalse(FolderPaths.isDescendantOf("/1/", "/1/5/"));
        }

        @Test
        @DisplayName("关键回归：/12/ 不是 /1/ 的后代")
        void doesNotMatchNumericPrefix() {
            // 如果前缀写成 "/1" 而不是 "/1/"，"/12/" 会 startsWith("/1") 为真，
            // 结果是把别人的文件夹当成自己的子树——越权读取就是这么来的
            assertFalse(FolderPaths.isDescendantOf("/12/", "/1/"));
            assertFalse(FolderPaths.isDescendantOf("/1/50/", "/1/5/"));
            assertFalse(FolderPaths.isDescendantOf("/1/5/", "/1/50/"));
        }

        @Test
        @DisplayName("兄弟互不为后代")
        void siblings() {
            assertFalse(FolderPaths.isDescendantOf("/1/5/", "/1/6/"));
            assertFalse(FolderPaths.isDescendantOf("/1/6/", "/1/5/"));
        }

        @Test
        @DisplayName("null 一律 false，不抛异常")
        void nullSafe() {
            assertFalse(FolderPaths.isDescendantOf(null, "/1/"));
            assertFalse(FolderPaths.isDescendantOf("/1/", null));
            assertFalse(FolderPaths.isDescendantOf(null, null));
        }
    }

    @Nested
    @DisplayName("reparent：移动文件夹时重写子树")
    class Reparent {

        /**
         * 把 /1/5/ 整棵子树移到父目录 /2/ 下。
         *
         * <p>注意 newPrefix 要由调用方用 {@code FolderPaths.of("/2/", 5L)} 算出来，
         * 得到 {@code "/2/5/"}——它<b>包含被移动节点自己的 id</b>。
         * 这是这个方法最容易被误用的地方：传 {@code "/2/"} 会静默得到
         * {@code "/2/12/"} 这种"层级正常但归属全错"的路径。
         */
        @Test
        @DisplayName("被移动的节点本身")
        void selfOnly() {
            assertEquals("/2/5/", FolderPaths.reparent("/1/5/", "/1/5/", "/2/5/"));
        }

        @Test
        @DisplayName("整棵子树一起换前缀，节点自身 id 保留")
        void wholeSubtree() {
            assertEquals("/2/5/12/", FolderPaths.reparent("/1/5/12/", "/1/5/", "/2/5/"));
            assertEquals("/2/5/12/30/", FolderPaths.reparent("/1/5/12/30/", "/1/5/", "/2/5/"));
        }

        @Test
        @DisplayName("移到根级：新前缀是 /5/")
        void toRoot() {
            assertEquals("/5/", FolderPaths.reparent("/1/5/", "/1/5/", "/5/"));
        }

        @Test
        @DisplayName("误传父目录（不带自身 id）会丢一层：这是真实存在过的误用")
        void wrongNewPrefixLosesOneLevel() {
            // 把错误用法也钉进测试：如果哪天有人"简化"成传 "/2/"，
            // 这条断言会失败，提醒他 /2/12/ 是错的
            String wrong = FolderPaths.reparent("/1/5/12/", "/1/5/", "/2/");
            assertEquals("/2/12/", wrong, "确认误用的后果：5 这一层被吃掉了");
            assertFalse(FolderPaths.isDescendantOf(wrong, "/2/5/"));
        }

        @Test
        @DisplayName("不在旧前缀下的路径返回 null，而不是原样返回")
        void notUnderPrefix() {
            // 原样返回会让调用方误以为"这个路径要更新"，实际写回去等于没改；
            // 返回 null 才能让调用方明确跳过
            assertNull(FolderPaths.reparent("/1/6/", "/1/5/", "/2/5/"));
            assertNull(FolderPaths.reparent("/1/50/", "/1/5/", "/2/5/"));
        }

        @Test
        @DisplayName("同级改名：层数不变")
        void depthPreserved() {
            String before = "/1/5/12/";
            String after = FolderPaths.reparent(before, "/1/5/", "/2/5/");
            assertEquals(FolderPaths.depthOf(before), FolderPaths.depthOf(after),
                    "换父不改层数：" + before + " → " + after);
        }
    }

    @Nested
    @DisplayName("idChain / parentOf：面包屑与上溯")
    class Chain {

        @Test
        @DisplayName("路径切成 id 链")
        void chain() {
            assertEquals(List.of(1L, 5L, 12L), FolderPaths.idChain("/1/5/12/"));
            assertEquals(List.of(1L), FolderPaths.idChain("/1/"));
            assertTrue(FolderPaths.idChain("/").isEmpty());
            assertTrue(FolderPaths.idChain(null).isEmpty());
        }

        @Test
        @DisplayName("含非数字段时明确报错，不静默跳过")
        void badSegment() {
            assertThrows(IllegalArgumentException.class,
                    () -> FolderPaths.idChain("/1/abc/"));
        }

        @Test
        @DisplayName("父路径")
        void parent() {
            assertEquals("/1/5/", FolderPaths.parentOf("/1/5/12/"));
            assertEquals("/", FolderPaths.parentOf("/1/"));
            assertEquals("/", FolderPaths.parentOf("/"));
            assertEquals("/", FolderPaths.parentOf(null));
        }

        @Test
        @DisplayName("of 与 parentOf 互逆")
        void roundTrip() {
            String path = FolderPaths.of("/1/5/", 12L);
            assertEquals("/1/5/", FolderPaths.parentOf(path));
        }
    }

    @Nested
    @DisplayName("subtreePrefix：喂给 LIKE 的前缀必须带尾斜杠")
    class SubtreePrefix {

        @Test
        @DisplayName("尾斜杠一定存在")
        void alwaysTrailingSlash() {
            assertEquals("/1/5/", FolderPaths.subtreePrefix("/1/5"));
            assertEquals("/1/5/", FolderPaths.subtreePrefix("/1/5/"));
        }

        @Test
        @DisplayName("直接用 LIKE 验证：/1/5/ 命中自己与子孙，不命中 /1/50/")
        void likeSemantics() {
            String prefix = FolderPaths.subtreePrefix("/1/5/");
            assertTrue("/1/5/".startsWith(prefix));
            assertTrue("/1/5/12/".startsWith(prefix));
            assertFalse("/1/50/".startsWith(prefix), "尾斜杠缺了就会在这里误命中");
        }
    }
}
