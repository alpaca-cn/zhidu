package com.zhidu.service.course;

import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.zhidu.entity.CourseMemberEntity;
import com.zhidu.entity.DocumentEntity;
import com.zhidu.entity.FolderEntity;
import com.zhidu.repository.CourseMemberRepository;
import com.zhidu.repository.FolderRepository;
import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.search.SearchFilter;

/**
 * 权限口径的唯一出处。
 *
 * <h3>为什么必须只有一个地方算权限</h3>
 * PaiSmart 里有两套不一致的判定：过滤器按 tag 精确匹配，检索按
 * "有效标签（含父级递归）"。改一次成员关系，过滤器和检索给出不同答案，
 * 表现为"列表里看得见但点开 403"，或者更糟——"列表里看不见但能被搜出来"。
 *
 * <p>本项目只保留一套：所有需要检索/列举资料的地方，都通过
 * {@link #buildSearchFilter} 拿过滤条件，不再各自拼。
 *
 * <h3>四类可见性（OR 关系，任一满足即可见）</h3>
 * <ol>
 *   <li><b>owner</b>：自己上传的，无论 scope</li>
 *   <li><b>public</b>：scope = PUBLIC</li>
 *   <li><b>course_member</b>：我加入的课程下的资料</li>
 *   <li><b>folder_subtree</b>：我能访问的文件夹（含全部子孙）下的资料</li>
 * </ol>
 *
 * <p>第 4 条容易写错：能访问 {@code /1/5/} 就意味着能访问 {@code /1/5/12/}。
 * 展开子树的动作放在这里做（{@link #accessibleFolderIds}），
 * 而不是让每个调用方自己拼 {@code LIKE}。
 */
@Service
public class AuthzService {

    private final CourseMemberRepository courseMemberRepository;
    private final FolderRepository folderRepository;

    public AuthzService(CourseMemberRepository courseMemberRepository,
                        FolderRepository folderRepository) {
        this.courseMemberRepository = courseMemberRepository;
        this.folderRepository = folderRepository;
    }

    /**
     * 我可见的课程 ID。
     *
     * <p>教师教的课、学生加入的课都在 {@code course_members} 里。
     * ADMIN 返回全部课程 id（管理场景）。
     */
    @Transactional(readOnly = true)
    public List<Long> accessibleCourseIds(CurrentUser.Principal me) {
        if (me == null) {
            return List.of();
        }
        if (me.isAdmin()) {
            // ADMIN 不做课程过滤：返回空列表表示"不限课程"
            return List.of();
        }
        return courseMemberRepository.findCourseIdsByUserId(me.userId());
    }

    /**
     * 我可见的文件夹 ID（含全部子孙）。
     *
     * <p>先取我有权限的<b>根级</b>文件夹，再用物化路径前缀把整棵子树展开。
     * 这里选择"展开成 id 列表"而不是"在 SQL 里用 LIKE"，
     * 因为 {@link SearchFilter} 的结构是 id 列表，
     * 让 {@code MysqlMemorySearchBackend} 保持只认 id 更简单。
     */
    @Transactional(readOnly = true)
    public List<Long> accessibleFolderIds(CurrentUser.Principal me, Long courseId) {
        if (me == null) {
            return List.of();
        }
        List<FolderEntity> candidates;
        if (courseId != null) {
            candidates = folderRepository.findByOwnerTypeAndOwnerIdOrderByDepthAscIdAsc(
                    FolderEntity.OwnerType.COURSE, courseId);
        } else {
            candidates = folderRepository.findByOwnerTypeAndOwnerIdOrderByDepthAscIdAsc(
                    FolderEntity.OwnerType.USER, me.userId());
        }

        // 课程目录：成员即可见全部；个人目录：只有自己的
        if (courseId == null) {
            return candidates.stream().map(FolderEntity::getId).toList();
        }
        if (me.isAdmin() || isCourseMember(courseId, me.userId())) {
            return candidates.stream().map(FolderEntity::getId).toList();
        }
        return List.of();
    }

    /**
     * 构造检索过滤条件——<b>检索入口唯一该调的方</b>。
     *
     * @param me       当前用户；null 表示未登录（只能看公开资料）
     * @param courseId 限定课程；null 表示不限
     */
    @Transactional(readOnly = true)
    public SearchFilter buildSearchFilter(CurrentUser.Principal me, Long courseId) {
        if (me == null) {
            // 未登录：只给公开资料，且 userId 传 -1 保证不匹配任何 owner
            return new SearchFilter(-1L, List.of(), List.of(), true);
        }

        List<Long> courseIds = courseId != null
                ? List.of(courseId)
                : accessibleCourseIds(me);

        List<Long> folderIds = new ArrayList<>();
        if (courseId != null) {
            folderIds.addAll(accessibleFolderIds(me, courseId));
        } else {
            for (Long cid : courseIds) {
                folderIds.addAll(accessibleFolderIds(me, cid));
            }
            folderIds.addAll(accessibleFolderIds(me, null));
        }

        return new SearchFilter(me.userId(), courseIds, folderIds, false);
    }

    /**
     * 单份资料能否被阅读（预览原文 / 导出 / 引用点开原文）。
     *
     * <p><b>为什么必须收在这里</b>（2026-12-19 补）：预览和导出各自写了一遍
     * "ADMIN || 上传者 || PUBLIC || 课程成员"，两处都漏了 {@code scope} 的语义——
     * 于是 {@code scope = PERSONAL}（<b>仅上传者可见</b>）形同虚设：
     * 上传接口强制 courseId 必填，PERSONAL 文档必定挂在某门课下，
     * 而"课程成员"这条又完全不看 scope，最终同一门课的全体学生都能读到
     * 别人的私有资料。让两处判断各自演化，迟早分叉，且总是往松的方向分叉。
     *
     * <p>语义与检索侧 {@code MysqlMemorySearchBackend} 严格对齐：
     * <ul>
     *   <li>ADMIN：全部可见</li>
     *   <li>上传者本人：全部可见（含 PERSONAL）</li>
     *   <li>PUBLIC：登录用户可见</li>
     *   <li>COURSE：课程成员可见；无 courseId 的遗留数据只有上传者可见
     *       （D1 时期确实存在 course_id 为 NULL 的数据，不能顺手对所有人放开）</li>
     *   <li>PERSONAL：只认上传者，课程成员也不行</li>
     * </ul>
     */
    public boolean canReadDocument(DocumentEntity doc, CurrentUser.Principal me) {
        if (doc == null || me == null) {
            return false;
        }
        if (me.isAdmin()) {
            return true;
        }
        if (doc.getOwnerId() != null && doc.getOwnerId().equals(me.userId())) {
            return true;
        }
        if (doc.getScope() == DocumentEntity.Scope.PUBLIC) {
            return true;
        }
        if (doc.getScope() == DocumentEntity.Scope.PERSONAL) {
            // 走到这里说明不是上传者本人
            return false;
        }
        // 剩下只有 COURSE
        return doc.getCourseId() != null
                && isCourseMember(doc.getCourseId(), me.userId());
    }

    /**
     * 判断是否课程成员。
     *
     * <p>这个判断在 Controller 里被大量调用（每个课程内接口都要先过一遍）。
     * 刻意不做缓存：成员关系可能随时变（学生退课、教师加人），
     * 缓存失效逻辑比一次索引查询贵得多。演示规模下一次查询 <1ms。
     */
    @Transactional(readOnly = true)
    public boolean isCourseMember(Long courseId, Long userId) {
        return courseMemberRepository.existsByCourseIdAndUserId(courseId, userId);
    }

    /** 判断是否课程教师（可管理资料、发布作业、看班级学情）。 */
    @Transactional(readOnly = true)
    public boolean isCourseTeacher(Long courseId, Long userId) {
        return courseMemberRepository.findByCourseIdAndUserId(courseId, userId)
                .map(m -> m.getRole() == CourseMemberEntity.MemberRole.TEACHER)
                .orElse(false);
    }

    /**
     * 断言可读课程，否则 403。
     *
     * <p>返回成员角色，方便调用方继续按角色分支，不必再查一次。
     */
    @Transactional(readOnly = true)
    public CourseMemberEntity requireMember(Long courseId, CurrentUser.Principal me) {
        if (me == null) {
            throw new CurrentUser.UnauthorizedException("未登录");
        }
        return courseMemberRepository.findByCourseIdAndUserId(courseId, me.userId())
                .orElseThrow(() -> new CurrentUser.ForbiddenException(
                        "不是课程 " + courseId + " 的成员"));
    }

    /**
     * 断言是课程教师，否则 403。
     *
     * <p>ADMIN 例外放行——管理后台需要能查看任何课程。
     */
    @Transactional(readOnly = true)
    public void requireCourseTeacher(Long courseId, CurrentUser.Principal me) {
        if (me == null) {
            throw new CurrentUser.UnauthorizedException("未登录");
        }
        if (me.isAdmin()) {
            return;
        }
        CourseMemberEntity m = requireMember(courseId, me);
        if (m.getRole() != CourseMemberEntity.MemberRole.TEACHER) {
            throw new CurrentUser.ForbiddenException("该操作仅课程教师可用");
        }
    }
}
