package com.zhidu.service.course;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.zhidu.entity.CourseEntity;
import com.zhidu.entity.CourseMemberEntity;
import com.zhidu.entity.DocumentEntity;
import com.zhidu.entity.UserEntity;
import com.zhidu.repository.CourseMemberRepository;
import com.zhidu.repository.CourseRepository;
import com.zhidu.repository.DocumentRepository;
import com.zhidu.repository.UserRepository;
import com.zhidu.service.auth.AuthService;
import com.zhidu.service.auth.CurrentUser;

/**
 * 课程元信息维护、删课、成员移除。
 *
 * <p>重点测<b>拒绝</b>：这些操作都不可逆或影响他人，
 * "谁能做"的判断错一次就是数据事故，比"功能能不能跑通"重要得多。
 *
 * <p>用 Mockito mock repository 而不是 @DataJpaTest：项目
 * {@code ddl-auto: none}，表由 init-schema.sql 建，H2 里没表。
 */
class CourseMaintenanceTest {

    private CourseRepository courseRepository;
    private CourseMemberRepository memberRepository;
    private UserRepository userRepository;
    private DocumentRepository documentRepository;
    private CourseService service;

    /** 内存替身：courseId -> 课程。 */
    private final Map<Long, CourseEntity> courses = new HashMap<>();
    /** 内存替身：(courseId, userId) -> 成员。 */
    private final Map<String, CourseMemberEntity> members = new HashMap<>();

    private static CurrentUser.Principal teacher(long uid) {
        return new CurrentUser.Principal(uid, "teacher" + uid, "TEACHER", "张老师");
    }

    private static CurrentUser.Principal student(long uid) {
        return new CurrentUser.Principal(uid, "student" + uid, "STUDENT", "李同学");
    }

    private static CurrentUser.Principal admin() {
        return new CurrentUser.Principal(99L, "admin", "ADMIN", "管理员");
    }

    private static String key(Long courseId, Long userId) {
        return courseId + ":" + userId;
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        courseRepository = org.mockito.Mockito.mock(CourseRepository.class);
        memberRepository = org.mockito.Mockito.mock(CourseMemberRepository.class);
        userRepository = org.mockito.Mockito.mock(UserRepository.class);
        documentRepository = org.mockito.Mockito.mock(DocumentRepository.class);

        // ---- 课程：按 id 存取 ----
        org.mockito.Mockito.when(courseRepository.findById(org.mockito.ArgumentMatchers.anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(courses.get(inv.getArgument(0, Long.class))));
        org.mockito.Mockito.when(courseRepository.save(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> {
                    CourseEntity c = inv.getArgument(0);
                    courses.put(c.getId(), c);
                    return c;
                });
        org.mockito.Mockito.doAnswer(inv -> {
            courses.remove(inv.getArgument(0, CourseEntity.class).getId());
            return null;
        }).when(courseRepository).delete(org.mockito.ArgumentMatchers.any());

        // ---- 成员 ----
        org.mockito.Mockito.when(memberRepository.findByCourseIdAndUserId(
                        org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(
                        members.get(key(inv.getArgument(0), inv.getArgument(1)))));
        org.mockito.Mockito.when(memberRepository.findByCourseIdOrderByJoinedAtAsc(
                        org.mockito.ArgumentMatchers.anyLong()))
                .thenAnswer(inv -> {
                    Long cid = inv.getArgument(0);
                    List<CourseMemberEntity> out = new ArrayList<>();
                    for (CourseMemberEntity m : members.values()) {
                        if (m.getCourseId().equals(cid)) out.add(m);
                    }
                    return out;
                });
        org.mockito.Mockito.when(memberRepository.save(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> {
                    CourseMemberEntity m = inv.getArgument(0);
                    members.put(key(m.getCourseId(), m.getUserId()), m);
                    return m;
                });
        org.mockito.Mockito.doAnswer(inv -> {
            CourseMemberEntity m = inv.getArgument(0);
            members.remove(key(m.getCourseId(), m.getUserId()));
            return null;
        }).when(memberRepository).delete(org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.doAnswer(inv -> {
            for (CourseMemberEntity m : (List<CourseMemberEntity>) inv.getArgument(0)) {
                members.remove(key(m.getCourseId(), m.getUserId()));
            }
            return null;
        }).when(memberRepository).deleteAll(org.mockito.ArgumentMatchers.anyList());

        // ---- 用户 ----
        org.mockito.Mockito.when(userRepository.findById(org.mockito.ArgumentMatchers.anyLong()))
                .thenAnswer(inv -> {
                    Long uid = inv.getArgument(0);
                    UserEntity u = new UserEntity();
                    u.setId(uid);
                    u.setUsername("u" + uid);
                    u.setRealName("用户" + uid);
                    return Optional.of(u);
                });

        // ---- 文档：默认课程里没有资料 ----
        org.mockito.Mockito.when(documentRepository.findByCourseIdOrderByCreatedAtDesc(
                        org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(List.of());

        service = new CourseService(courseRepository, memberRepository, userRepository,
                documentRepository);
    }

    /** 造一门课 + 教师成员记录。 */
    private CourseEntity seedCourse(long id, long teacherId) {
        CourseEntity c = new CourseEntity();
        c.setId(id);
        c.setName("操作系统");
        c.setCode("CS101");
        c.setTerm("2026秋");
        c.setTeacherId(teacherId);
        c.setInviteCode("AB12CD");
        c.setDescription("原描述");
        courses.put(id, c);
        addMember(id, teacherId, CourseMemberEntity.MemberRole.TEACHER);
        return c;
    }

    private void addMember(long courseId, long userId, CourseMemberEntity.MemberRole role) {
        CourseMemberEntity m = new CourseMemberEntity();
        m.setCourseId(courseId);
        m.setUserId(userId);
        m.setRole(role);
        members.put(key(courseId, userId), m);
    }

    // ================================================================
    // 改名
    // ================================================================

    @Test
    @DisplayName("教师可以改课程名，未传的字段保持原样")
    void updateKeepsUnsentFields() {
        seedCourse(1L, 10L);

        CourseEntity c = service.update(1L, "操作系统（新）", null, null, teacher(10L));

        assertEquals("操作系统（新）", c.getName());
        assertEquals("原描述", c.getDescription(), "没传 description 不该被清空");
        assertEquals("2026秋", c.getTerm(), "没传 term 不该被清空");
    }

    @Test
    @DisplayName("学生不能改课程")
    void updateForbiddenForStudent() {
        seedCourse(1L, 10L);
        addMember(1L, 20L, CourseMemberEntity.MemberRole.STUDENT);

        assertThrows(CurrentUser.ForbiddenException.class,
                () -> service.update(1L, "改名", null, null, student(20L)));
    }

    @Test
    @DisplayName("非成员更不能改课程")
    void updateForbiddenForOutsider() {
        seedCourse(1L, 10L);

        assertThrows(CurrentUser.ForbiddenException.class,
                () -> service.update(1L, "改名", null, null, student(99L)));
    }

    @Test
    @DisplayName("空课程名被拒绝")
    void updateRejectsBlankName() {
        seedCourse(1L, 10L);
        assertThrows(IllegalArgumentException.class,
                () -> service.update(1L, "   ", null, null, teacher(10L)));
    }

    @Test
    @DisplayName("管理员可以改别人的课")
    void adminCanUpdate() {
        seedCourse(1L, 10L);
        CourseEntity c = service.update(1L, "管理员改的", null, null, admin());
        assertEquals("管理员改的", c.getName());
    }

    // ================================================================
    // 删课
    // ================================================================

    @Test
    @DisplayName("课程有资料时默认拒绝删除——这是拦住误操作的关键")
    void deleteRefusedWhenHasDocuments() {
        seedCourse(1L, 10L);
        org.mockito.Mockito.when(documentRepository.findByCourseIdOrderByCreatedAtDesc(1L))
                .thenReturn(List.of(new DocumentEntity(), new DocumentEntity()));

        AuthService.ConflictException e = assertThrows(AuthService.ConflictException.class,
                () -> service.delete(1L, false, teacher(10L)));
        assertTrue(e.getMessage().contains("2 份资料"), "错误信息要说明还有几份资料");
        assertTrue(courses.containsKey(1L), "拒绝时课程必须还在");
    }

    @Test
    @DisplayName("force=true 时即使有资料也删")
    void deleteForce() {
        seedCourse(1L, 10L);
        org.mockito.Mockito.when(documentRepository.findByCourseIdOrderByCreatedAtDesc(1L))
                .thenReturn(List.of(new DocumentEntity()));

        assertEquals("操作系统", service.delete(1L, true, teacher(10L)));
        assertNull(courses.get(1L));
    }

    @Test
    @DisplayName("删课时同时清掉成员记录，不留孤儿")
    void deleteAlsoRemovesMembers() {
        seedCourse(1L, 10L);
        addMember(1L, 20L, CourseMemberEntity.MemberRole.STUDENT);

        service.delete(1L, false, teacher(10L));

        assertTrue(members.isEmpty(), "成员记录必须一起删，否则「我的课程」会拿到查不到的 id");
    }

    @Test
    @DisplayName("学生不能删课")
    void deleteForbiddenForStudent() {
        seedCourse(1L, 10L);
        addMember(1L, 20L, CourseMemberEntity.MemberRole.STUDENT);

        assertThrows(CurrentUser.ForbiddenException.class,
                () -> service.delete(1L, false, student(20L)));
        assertTrue(courses.containsKey(1L));
    }

    // ================================================================
    // 成员移除 / 退课
    // ================================================================

    @Test
    @DisplayName("学生可以自己退课")
    void studentCanLeave() {
        seedCourse(1L, 10L);
        addMember(1L, 20L, CourseMemberEntity.MemberRole.STUDENT);

        service.removeMember(1L, null, student(20L));

        assertTrue(!members.containsKey(key(1L, 20L)));
    }

    @Test
    @DisplayName("教师可以移除学生")
    void teacherCanRemoveStudent() {
        seedCourse(1L, 10L);
        addMember(1L, 20L, CourseMemberEntity.MemberRole.STUDENT);

        String name = service.removeMember(1L, 20L, teacher(10L));

        assertEquals("用户20", name);
        assertTrue(!members.containsKey(key(1L, 20L)));
    }

    @Test
    @DisplayName("学生不能移除别人")
    void studentCannotRemoveOthers() {
        seedCourse(1L, 10L);
        addMember(1L, 20L, CourseMemberEntity.MemberRole.STUDENT);
        addMember(1L, 21L, CourseMemberEntity.MemberRole.STUDENT);

        assertThrows(CurrentUser.ForbiddenException.class,
                () -> service.removeMember(1L, 21L, student(20L)));
        assertTrue(members.containsKey(key(1L, 21L)), "被拒绝时目标必须还在");
    }

    @Test
    @DisplayName("教师不能退出自己教的课——否则课程会失去唯一教师")
    void teacherCannotLeaveOwnCourse() {
        seedCourse(1L, 10L);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.removeMember(1L, null, teacher(10L)));
        assertTrue(e.getMessage().contains("不能退出"));
        assertTrue(members.containsKey(key(1L, 10L)));
    }

    @Test
    @DisplayName("教师不能踢其他教师，管理员可以")
    void teacherCannotRemovePeerTeacher() {
        seedCourse(1L, 10L);
        addMember(1L, 11L, CourseMemberEntity.MemberRole.TEACHER);

        assertThrows(CurrentUser.ForbiddenException.class,
                () -> service.removeMember(1L, 11L, teacher(10L)));
        assertTrue(members.containsKey(key(1L, 11L)));

        service.removeMember(1L, 11L, admin());
        assertTrue(!members.containsKey(key(1L, 11L)));
    }

    @Test
    @DisplayName("移除不在课程里的人要报错，不能静默成功")
    void removingNonMemberFails() {
        seedCourse(1L, 10L);

        assertThrows(com.zhidu.common.GlobalExceptionHandler.NotFoundException.class,
                () -> service.removeMember(1L, 55L, teacher(10L)));
    }

    @Test
    @DisplayName("管理员可以移除教师")
    void adminCanRemoveTeacher() {
        seedCourse(1L, 10L);
        addMember(1L, 11L, CourseMemberEntity.MemberRole.TEACHER);

        service.removeMember(1L, 11L, admin());
        assertTrue(!members.containsKey(key(1L, 11L)));
    }
}
