package com.zhidu.service.course;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.zhidu.common.GlobalExceptionHandler.NotFoundException;
import com.zhidu.entity.CourseEntity;
import com.zhidu.entity.CourseMemberEntity;
import com.zhidu.entity.UserEntity;
import com.zhidu.repository.CourseMemberRepository;
import com.zhidu.repository.CourseRepository;
import com.zhidu.repository.DocumentRepository;
import com.zhidu.repository.UserRepository;
import com.zhidu.service.auth.CurrentUser;

/**
 * 课程与成员。
 *
 * <h3>建课为什么要同时写两张表</h3>
 * {@code courses.teacher_id} 和 {@code course_members} 里的 TEACHER 记录
 * 是同一个事实的两种表达。如果只写 courses，教师"我的课程"列表（走
 * {@code course_members} 查）会是空的——他看不见自己刚建的课。
 * 所以这两次写入必须在<b>同一事务</b>里，不能"先建课，稍后补成员"。
 *
 * <h3>邀请码</h3>
 * 6 位大写字母 + 数字，去掉易混字符（0/O、1/I/L）。
 * 学生拿到码才能加入，避免"猜课程 ID 就进课"。
 * 码唯一性在库里由 {@code uk_invite} 保证，生成时先查一次降低碰撞概率，
 * 极小概率的并发碰撞由唯一索引兜底。
 */
@Service
public class CourseService {

    private static final Logger log = LoggerFactory.getLogger(CourseService.class);

    /** 去掉了 0/O/1/I/L 的字符集，减少口头传达时的歧义。 */
    private static final char[] CODE_ALPHABET =
            "ABCDEFGHJKMNPQRSTUVWXYZ23456789".toCharArray();

    private static final int CODE_LENGTH = 6;
    private static final int MAX_CODE_ATTEMPTS = 20;

    private final SecureRandom random = new SecureRandom();

    private final CourseRepository courseRepository;
    private final CourseMemberRepository courseMemberRepository;
    private final UserRepository userRepository;
    private final DocumentRepository documentRepository;

    public CourseService(CourseRepository courseRepository,
                         CourseMemberRepository courseMemberRepository,
                         UserRepository userRepository,
                         DocumentRepository documentRepository) {
        this.courseRepository = courseRepository;
        this.courseMemberRepository = courseMemberRepository;
        this.userRepository = userRepository;
        this.documentRepository = documentRepository;
    }

    /** 课程列表项。 */
    public record CourseBrief(Long id, String name, String code, String term,
                              String role, String teacherName, long memberCount) {
    }

    /** 课程详情。 */
    public record CourseDetail(Long id, String name, String code, String term,
                               String teacherName, long memberCount, String inviteCode,
                               long documentCount, String description) {
    }

    /** 成员项。 */
    public record MemberView(Long userId, String name, String role) {
    }

    // ================================================================
    // 查询
    // ================================================================

    /**
     * 我的课程。
     *
     * <p>教师看到自己教的，学生看到自己加入的，都从 {@code course_members}
     * 出发——这就是建课时必须写成员记录的原因。
     */
    @Transactional(readOnly = true)
    public List<CourseBrief> myCourses(CurrentUser.Principal me) {
        List<CourseMemberEntity> memberships = courseMemberRepository.findByUserId(me.userId());
        if (memberships.isEmpty()) {
            return List.of();
        }

        List<Long> courseIds = memberships.stream().map(CourseMemberEntity::getCourseId).toList();
        List<CourseEntity> courses = courseRepository.findAllById(courseIds);

        List<CourseBrief> out = new ArrayList<>(courses.size());
        for (CourseEntity c : courses) {
            CourseMemberEntity m = memberships.stream()
                    .filter(x -> x.getCourseId().equals(c.getId()))
                    .findFirst()
                    .orElse(null);
            String teacherName = userRepository.findById(c.getTeacherId())
                    .map(u -> u.getRealName() == null ? u.getUsername() : u.getRealName())
                    .orElse("未知教师");
            out.add(new CourseBrief(
                    c.getId(), c.getName(), c.getCode(), c.getTerm(),
                    m == null ? "STUDENT" : m.getRole().name(),
                    teacherName,
                    courseMemberRepository.countByCourseId(c.getId())));
        }
        return out;
    }

    @Transactional(readOnly = true)
    public CourseEntity get(Long courseId) {
        return courseRepository.findById(courseId)
                .orElseThrow(() -> new NotFoundException("课程不存在: " + courseId));
    }

    /**
     * 课程详情。
     *
     * <p>{@code inviteCode} 只给教师看：学生看到邀请码就能拉人进来，
     * 而拉人应该是教师的行为。
     */
    @Transactional(readOnly = true)
    public CourseDetail detail(Long courseId, CurrentUser.Principal me) {
        CourseEntity c = get(courseId);
        if (!me.isAdmin() && !courseMemberRepository.existsByCourseIdAndUserId(courseId, me.userId())) {
            throw new CurrentUser.ForbiddenException("不是该课程成员");
        }

        String teacherName = userRepository.findById(c.getTeacherId())
                .map(u -> u.getRealName() == null ? u.getUsername() : u.getRealName())
                .orElse("未知教师");
        boolean canSeeCode = me.isAdmin() || isTeacher(courseId, me.userId());

        return new CourseDetail(
                c.getId(), c.getName(), c.getCode(), c.getTerm(),
                teacherName,
                courseMemberRepository.countByCourseId(courseId),
                canSeeCode ? c.getInviteCode() : null,
                documentRepository.findByCourseIdOrderByCreatedAtDesc(courseId).size(),
                c.getDescription());
    }

    @Transactional(readOnly = true)
    public List<MemberView> members(Long courseId, CurrentUser.Principal me) {
        if (!me.isAdmin() && !courseMemberRepository.existsByCourseIdAndUserId(courseId, me.userId())) {
            throw new CurrentUser.ForbiddenException("不是该课程成员");
        }
        List<CourseMemberEntity> list = courseMemberRepository.findByCourseIdOrderByJoinedAtAsc(courseId);
        List<MemberView> out = new ArrayList<>(list.size());
        for (CourseMemberEntity m : list) {
            String name = userRepository.findById(m.getUserId())
                    .map(u -> u.getRealName() == null ? u.getUsername() : u.getRealName())
                    .orElse("用户" + m.getUserId());
            out.add(new MemberView(m.getUserId(), name, m.getRole().name()));
        }
        return out;
    }

    // ================================================================
    // 写操作
    // ================================================================

    /**
     * 建课。只有教师（或 ADMIN）能建。
     *
     * @return 新课程 id 与邀请码
     */
    @Transactional
    public CourseEntity create(String name, String code, String term,
                               String description, CurrentUser.Principal me) {
        String courseName = name == null ? "" : name.trim();
        if (courseName.isEmpty()) {
            throw new IllegalArgumentException("课程名不能为空");
        }
        if (!me.isTeacher()) {
            throw new CurrentUser.ForbiddenException("只有教师可以创建课程");
        }

        CourseEntity c = new CourseEntity();
        c.setName(courseName);
        c.setCode(code == null ? null : code.trim());
        c.setTerm(term == null ? null : term.trim());
        c.setDescription(description);
        c.setTeacherId(me.userId());
        c.setInviteCode(nextInviteCode());
        c = courseRepository.save(c);

        // 同一事务内写成员记录，否则"我的课程"列表看不到刚建的课
        CourseMemberEntity m = new CourseMemberEntity();
        m.setCourseId(c.getId());
        m.setUserId(me.userId());
        m.setRole(CourseMemberEntity.MemberRole.TEACHER);
        courseMemberRepository.save(m);

        log.info("建课 id={} name={} teacher={} invite={}",
                c.getId(), courseName, me.userId(), c.getInviteCode());
        return c;
    }

    /**
     * 用邀请码加入课程。
     *
     * <p>两种调用形态：路径带 courseId（契约要求）或只给 inviteCode。
     * 若同时给了 courseId 与 inviteCode，两个都要对——只校验码不校验课程
     * 会让"用 A 课的码加到 B 课"成为可能。
     */
    @Transactional
    public void join(Long courseId, String inviteCode, CurrentUser.Principal me) {
        CourseEntity target;

        if (inviteCode != null && !inviteCode.isBlank()) {
            target = courseRepository.findByInviteCode(inviteCode.trim().toUpperCase())
                    .orElseThrow(() -> new CurrentUser.ForbiddenException("邀请码无效"));
            if (courseId != null && !target.getId().equals(courseId)) {
                throw new CurrentUser.ForbiddenException("邀请码与课程不匹配");
            }
        } else {
            if (courseId == null) {
                throw new IllegalArgumentException("需要 courseId 或 inviteCode");
            }
            // 未给码时不放行：避免"猜 id 入课"。先确认课程存在，
            // 让错误信息更准确（404 vs 400），再拒绝。
            get(courseId);
            throw new IllegalArgumentException("加入课程必须提供邀请码");
        }

        if (courseMemberRepository.existsByCourseIdAndUserId(target.getId(), me.userId())) {
            throw new com.zhidu.service.auth.AuthService.ConflictException("你已经是该课程成员");
        }

        CourseMemberEntity m = new CourseMemberEntity();
        m.setCourseId(target.getId());
        m.setUserId(me.userId());
        // 加入的人一律是学生；教师由建课产生或后续手工指派
        m.setRole(CourseMemberEntity.MemberRole.STUDENT);
        courseMemberRepository.save(m);

        log.info("加入课程 course={} user={}", target.getId(), me.userId());
    }

    /**
     * 仅凭邀请码加入课程，返回加入的课程。
     *
     * <p>与 {@link #join} 的区别：那个要求带 courseId，这个不需要——
     * 学生手里只有码。把"码→课程"的查找放在这里，
     * Controller 就不必先查一遍课程。
     *
     * @throws CurrentUser.ForbiddenException 码无效（不区分"码不存在"和"码已失效"）
     * @throws com.zhidu.service.auth.AuthService.ConflictException 已经是成员
     */
    @Transactional
    public CourseEntity joinByCode(String inviteCode, CurrentUser.Principal me) {
        String code = inviteCode == null ? "" : inviteCode.trim().toUpperCase();
        if (code.isEmpty()) {
            throw new IllegalArgumentException("邀请码不能为空");
        }

        // 统一文案：区分"码不存在"和"你已经加入"会让人能拿码试探
        CourseEntity target = courseRepository.findByInviteCode(code)
                .orElseThrow(() -> new CurrentUser.ForbiddenException("邀请码无效，请向老师确认"));

        if (courseMemberRepository.existsByCourseIdAndUserId(target.getId(), me.userId())) {
            throw new com.zhidu.service.auth.AuthService.ConflictException(
                    "你已经是「" + target.getName() + "」的成员");
        }

        CourseMemberEntity m = new CourseMemberEntity();
        m.setCourseId(target.getId());
        m.setUserId(me.userId());
        m.setRole(CourseMemberEntity.MemberRole.STUDENT);
        courseMemberRepository.save(m);

        log.info("凭邀请码加入 course={} user={}", target.getId(), me.userId());
        return target;
    }

    /**
     * 教师按用户名添加成员（不依赖邀请码）。
     *
     * <p>邀请码适合学生自助加入；教师主动加人时用用户名更直接。
     * 两个入口共存是因为两种场景都真实存在。
     */
    @Transactional
    public Long addMember(Long courseId, String username, String role,
                          CurrentUser.Principal me) {
        get(courseId);
        requireTeacher(courseId, me);

        UserEntity u = userRepository.findByUsername(username == null ? "" : username.trim())
                .orElseThrow(() -> new NotFoundException("用户不存在: " + username));

        if (courseMemberRepository.existsByCourseIdAndUserId(courseId, u.getId())) {
            throw new com.zhidu.service.auth.AuthService.ConflictException(
                    "该用户已在课程中: " + username);
        }

        CourseMemberEntity m = new CourseMemberEntity();
        m.setCourseId(courseId);
        m.setUserId(u.getId());
        m.setRole("TEACHER".equalsIgnoreCase(role)
                ? CourseMemberEntity.MemberRole.TEACHER
                : CourseMemberEntity.MemberRole.STUDENT);
        courseMemberRepository.save(m);

        log.info("教师加人 course={} user={} role={}", courseId, u.getId(), m.getRole());
        return u.getId();
    }

    /**
     * 课程改名 / 改描述 / 改学期（2026-12-19 补）。
     *
     * <p>只允许改元信息，<b>不允许改 code 和 inviteCode</b>：
     * code 是课程编号，学生已按它记笔记；inviteCode 一改，
     * 手里还没用的人就全废了。要换邀请码应当是另一个明确的"重置"动作。
     *
     * <p>字段为 {@code null} 表示"不修改"，而不是"置空"——
     * 前端是表单，没填的项不传；如果按"置空"处理，
     * 只改名字会把学期和描述一起抹掉。
     */
    @Transactional
    public CourseEntity update(Long courseId, String name, String description, String term,
                               CurrentUser.Principal me) {
        CourseEntity c = get(courseId);
        requireTeacher(courseId, me);

        if (name != null) {
            String n = name.trim();
            if (n.isEmpty()) {
                throw new IllegalArgumentException("课程名不能为空");
            }
            if (n.length() > 128) {
                throw new IllegalArgumentException("课程名太长（最多 128 字）");
            }
            c.setName(n);
        }
        if (description != null) {
            c.setDescription(description.trim());
        }
        if (term != null) {
            c.setTerm(term.trim());
        }

        CourseEntity saved = courseRepository.save(c);
        log.info("更新课程 course={} by user={}", courseId, me.userId());
        return saved;
    }

    /**
     * 删除课程（2026-12-19 补）。
     *
     * <p><b>只允许建课教师或管理员</b>，且是硬删除。课程下还有资料时
     * 默认拒绝——删课会连带让成员看不到那些资料，而资料本身
     * 可能是学生唯一的知识来源。要删先清空资料，或者显式传
     * {@code force=true}。
     *
     * <p>为什么不直接级联删资料：资料在 {@code documents} 和
     * {@code chunks} 两张表里，chunks 还带 vector BLOB。
     * 一次性删掉几百条带向量的记录既慢又不可逆，
     * 而"删课前先确认"是更合理的默认。
     *
     * @return 被删课程名（供前端提示）
     */
    @Transactional
    public String delete(Long courseId, boolean force, CurrentUser.Principal me) {
        CourseEntity c = get(courseId);
        requireTeacher(courseId, me);

        long docs = documentRepository.findByCourseIdOrderByCreatedAtDesc(courseId).size();
        if (docs > 0 && !force) {
            throw new com.zhidu.service.auth.AuthService.ConflictException(
                    "课程里还有 " + docs + " 份资料，请先删除资料再删课程");
        }

        String name = c.getName();

        // 先删成员关系，再删课程：反过来的话中途失败会留下孤儿成员记录，
        // 而"我的课程"是查 course_members 起手的，孤儿记录会让前端
        // 拿到一个查不到详情的 id
        courseMemberRepository.deleteAll(
                courseMemberRepository.findByCourseIdOrderByJoinedAtAsc(courseId));
        courseRepository.delete(c);

        log.info("删除课程 course={} name={} by user={}", courseId, name, me.userId());
        return name;
    }

    /**
     * 移除成员 / 主动退课（2026-12-19 补）。
     *
     * <p>两种语义合并到一个方法，靠 {@code targetUserId} 与当前用户是否相同区分：
     * <ul>
     *   <li>自己退课（{@code targetUserId == me}）——任何成员都能做</li>
     *   <li>教师踢人（{@code targetUserId != me}）——需要教师权限</li>
     * </ul>
     *
     * <p><b>三条保护</b>，都是真实会发生的场景：
     * <ol>
     *   <li>不能把自己踢出自己教的课——会让课程失去唯一的教师，
     *       之后没人能加成员、删资料、改课程名</li>
     *   <li>教师不能踢其他教师——平级之间没有管辖权，
     *       要调整教师名单应由管理员操作</li>
     *   <li>目标不是成员时明确报错，而不是静默成功——
     *       前端点了"移除"却什么都没变，会让人以为按钮坏了</li>
     * </ol>
     *
     * @return 被移除者的显示名（供前端提示）
     */
    @Transactional
    public String removeMember(Long courseId, Long targetUserId, CurrentUser.Principal me) {
        CourseEntity c = get(courseId);
        boolean self = targetUserId == null || targetUserId.equals(me.userId());
        Long uid = self ? me.userId() : targetUserId;

        if (!self) {
            requireTeacher(courseId, me);
        }

        CourseMemberEntity m = courseMemberRepository
                .findByCourseIdAndUserId(courseId, uid)
                .orElseThrow(() -> new NotFoundException("该用户不在课程中"));

        // 保护1：教师不能退出自己教的课
        if (m.getRole() == CourseMemberEntity.MemberRole.TEACHER) {
            if (self) {
                throw new IllegalArgumentException(
                        "你是「" + c.getName() + "」的教师，不能退出。如需移交请让管理员处理");
            }
            // 保护2：教师不能踢其他教师
            if (!me.isAdmin()) {
                throw new CurrentUser.ForbiddenException("不能移除其他教师，请联系管理员");
            }
        }

        String name = userRepository.findById(uid)
                .map(u -> u.getRealName() == null ? u.getUsername() : u.getRealName())
                .orElse("该用户");

        courseMemberRepository.delete(m);
        log.info("移除成员 course={} target={} self={} by={}",
                courseId, uid, self, me.userId());
        return name;
    }

    /**
     * 要求当前用户是课程教师（或管理员）。
     *
     * <p>权限判断只走 {@code course_members}：建课时会同时写一条 TEACHER
     * 成员记录，所以这一个来源就够，不需要再并上 {@code courses.teacher_id}。
     * 两个来源并存的话，一旦某天两者不一致，就会出现"到底以哪个为准"的争论。
     */
    private void requireTeacher(Long courseId, CurrentUser.Principal me) {
        if (me.isAdmin()) {
            return;
        }
        CourseMemberEntity m = courseMemberRepository
                .findByCourseIdAndUserId(courseId, me.userId())
                .orElseThrow(() -> new CurrentUser.ForbiddenException("不是该课程成员"));
        if (m.getRole() != CourseMemberEntity.MemberRole.TEACHER) {
            throw new CurrentUser.ForbiddenException("只有课程教师可以执行此操作");
        }
    }

    private boolean isTeacher(Long courseId, Long userId) {
        return courseMemberRepository.findByCourseIdAndUserId(courseId, userId)
                .map(m -> m.getRole() == CourseMemberEntity.MemberRole.TEACHER)
                .orElse(false);
    }

    /**
     * 生成不重复的邀请码。
     *
     * <p>先查一次是为了给出可读的失败信息并减少无效 insert；
     * 真正的唯一性保证是库里的 {@code uk_invite}。
     * 并发下极小概率两个请求生成同一个码，后者会被唯一索引拒绝，
     * 表现为 500——比"两个课程同码"安全得多。
     */
    private String nextInviteCode() {
        for (int i = 0; i < MAX_CODE_ATTEMPTS; i++) {
            String code = randomCode();
            if (!courseRepository.existsByInviteCode(code)) {
                return code;
            }
        }
        throw new IllegalStateException("无法生成唯一邀请码，请稍后重试");
    }

    private String randomCode() {
        StringBuilder sb = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) {
            sb.append(CODE_ALPHABET[random.nextInt(CODE_ALPHABET.length)]);
        }
        return sb.toString();
    }
}
