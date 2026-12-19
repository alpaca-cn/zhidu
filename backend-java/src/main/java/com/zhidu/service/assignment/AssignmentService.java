package com.zhidu.service.assignment;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.zhidu.common.GlobalExceptionHandler.NotFoundException;
import com.zhidu.entity.AssignmentEntity;
import com.zhidu.entity.CourseMemberEntity;
import com.zhidu.entity.SubmissionEntity;
import com.zhidu.repository.AssignmentRepository;
import com.zhidu.repository.SubmissionRepository;
import com.zhidu.repository.UserRepository;
import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.course.AuthzService;

/**
 * 作业：发布 / 提交 / 批改。
 *
 * <h3>这个模块唯一不能妥协的事</h3>
 * <b>AI 只能写 {@code draft_*}，{@code final_*} 只有教师能写。</b>
 * 表结构已经把两列分开（见 {@link SubmissionEntity} 的注释），
 * 这里再在代码层强制一遍——只靠"前端不显示"不是约束。
 *
 * <h4>具体怎么强制的</h4>
 * <ul>
 *   <li>{@link #submit} 只在<b>首次提交</b>时写 {@code draft}，
 *       且永远不碰 {@code final}</li>
 *   <li>{@link #grade} 是<b>唯一</b>写 {@code final} 的入口，
 *       且必须先过 {@code requireTeacher}</li>
 *   <li>重新提交会<b>清掉</b>旧 draft，因为内容变了、旧分不再适用；
 *       但已确认的 final <b>不自动清</b>——教师已经签字的东西不能因为
 *       学生改一个字就消失，那样成绩单会凭空少一行</li>
 * </ul>
 */
@Service
public class AssignmentService {

    private static final Logger log = LoggerFactory.getLogger(AssignmentService.class);

    /** 标题上限，与表字段一致。 */
    private static final int MAX_TITLE = 255;

    private final AssignmentRepository assignmentRepository;
    private final SubmissionRepository submissionRepository;
    private final UserRepository userRepository;
    private final com.zhidu.repository.CourseMemberRepository courseMemberRepository;
    private final AuthzService authzService;

    public AssignmentService(AssignmentRepository assignmentRepository,
                             SubmissionRepository submissionRepository,
                             UserRepository userRepository,
                             com.zhidu.repository.CourseMemberRepository courseMemberRepository,
                             AuthzService authzService) {
        this.assignmentRepository = assignmentRepository;
        this.submissionRepository = submissionRepository;
        this.userRepository = userRepository;
        this.courseMemberRepository = courseMemberRepository;
        this.authzService = authzService;
    }

    // ================================================================
    // 作业本身
    // ================================================================

    /** 作业 + 我的提交状态（学生视角）/ 提交统计（教师视角）。 */
    public record AssignmentView(
            AssignmentEntity assignment,
            /** 当前用户是不是这门课的教师 */
            boolean teacher,
            /** 我的提交；没有则 null */
            SubmissionEntity mine,
            /** 提交人数 */
            long submittedCount,
            /** 待批改数（仅教师有意义） */
            long pendingCount,
            /** 学生总数（仅教师有意义） */
            long studentCount) {
    }

    /**
     * 列作业。
     *
     * @param onlyOpen true 时只返回未截止的（含不限时的）
     */
    @Transactional(readOnly = true)
    public List<AssignmentView> list(Long courseId, boolean onlyOpen, CurrentUser.Principal me) {
        requireMember(courseId, me);

        List<AssignmentEntity> all = onlyOpen
                ? assignmentRepository
                        .findByCourseIdAndDueAtIsNullOrDueAtAfterOrderByDueAtAscIdDesc(
                                courseId, LocalDateTime.now())
                : assignmentRepository.findByCourseIdOrderByDueAtAscIdDesc(courseId);

        boolean teacher = isTeacher(courseId, me);
        long studentCount = teacher ? countStudents(courseId) : 0;

        List<AssignmentView> out = new ArrayList<>(all.size());
        for (AssignmentEntity a : all) {
            SubmissionEntity mine = teacher ? null
                    : submissionRepository
                            .findByAssignmentIdAndStudentId(a.getId(), me.userId())
                            .orElse(null);
            long submitted = submissionRepository.countByAssignmentId(a.getId());
            long pending = teacher
                    ? submissionRepository.countByAssignmentIdAndTeacherConfirmedFalse(a.getId())
                    : 0;
            out.add(new AssignmentView(a, teacher, mine, submitted, pending, studentCount));
        }
        return out;
    }

    @Transactional(readOnly = true)
    public AssignmentEntity get(Long assignmentId, CurrentUser.Principal me) {
        AssignmentEntity a = assignmentRepository.findById(assignmentId)
                .orElseThrow(() -> new NotFoundException("作业不存在: " + assignmentId));
        requireMember(a.getCourseId(), me);
        return a;
    }

    /**
     * 发布作业。仅课程教师 / ADMIN。
     *
     * @param dueAt      可为 null（不限时）
     */
    @Transactional
    public AssignmentEntity create(Long courseId, String title, String content,
                                   LocalDateTime dueAt, CurrentUser.Principal me) {
        requireTeacher(courseId, me);

        String t = title == null ? "" : title.trim();
        if (t.isEmpty()) {
            throw new IllegalArgumentException("作业标题不能为空");
        }
        if (t.length() > MAX_TITLE) {
            throw new IllegalArgumentException("标题最多 " + MAX_TITLE + " 字，收到 " + t.length());
        }

        AssignmentEntity a = new AssignmentEntity();
        a.setCourseId(courseId);
        a.setTitle(t);
        a.setContent(content);
        a.setDueAt(dueAt);
        a.setCreatedBy(me.userId());
        a.setCreatedAt(LocalDateTime.now());

        AssignmentEntity saved = assignmentRepository.save(a);
        log.info("发布作业 id={} course={} title={} by={}",
                saved.getId(), courseId, t, me.userId());
        return saved;
    }

    /**
     * 改作业。同样是教师操作。
     *
     * <p>PATCH 语义：传 null 表示不修改。这样前端只改截止时间时，
     * 不会把标题和正文一起抹掉——和课程改名同一个约定。
     */
    @Transactional
    public AssignmentEntity update(Long assignmentId, String title, String content,
                                   LocalDateTime dueAt, Boolean clearDue,
                                   CurrentUser.Principal me) {
        AssignmentEntity a = assignmentRepository.findById(assignmentId)
                .orElseThrow(() -> new NotFoundException("作业不存在: " + assignmentId));
        requireTeacher(a.getCourseId(), me);

        if (title != null) {
            String t = title.trim();
            if (t.isEmpty()) {
                throw new IllegalArgumentException("作业标题不能为空");
            }
            if (t.length() > MAX_TITLE) {
                throw new IllegalArgumentException("标题最多 " + MAX_TITLE + " 字");
            }
            a.setTitle(t);
        }
        if (content != null) {
            a.setContent(content);
        }
        // 显式清空截止时间需要单独一个开关：dueAt 传 null 是"不修改"，
        // 想让一份作业变成"不限时"就没法表达了
        if (Boolean.TRUE.equals(clearDue)) {
            a.setDueAt(null);
        } else if (dueAt != null) {
            a.setDueAt(dueAt);
        }
        return assignmentRepository.save(a);
    }

    /** 删作业（连同提交）。不可逆，前端要二次确认。 */
    @Transactional
    public String delete(Long assignmentId, CurrentUser.Principal me) {
        AssignmentEntity a = assignmentRepository.findById(assignmentId)
                .orElseThrow(() -> new NotFoundException("作业不存在: " + assignmentId));
        requireTeacher(a.getCourseId(), me);

        // 先删提交再删作业：submissions 没有外键 CASCADE，
        // 只删 assignments 会留下孤儿提交记录
        long subs = submissionRepository.countByAssignmentId(assignmentId);
        submissionRepository.deleteByAssignmentId(assignmentId);
        submissionRepository.flush();
        assignmentRepository.deleteById(assignmentId);

        log.info("删除作业 id={} title={} 连带 {} 条提交 by={}",
                assignmentId, a.getTitle(), subs, me.userId());
        return a.getTitle();
    }

    // ================================================================
    // 提交与批改
    // ================================================================

    /**
     * 学生提交作业（可重复提交，覆盖上一次）。
     *
     * <p><b>不写 final_score，任何情况下都不写。</b>
     * 这里只做两件事：存内容、清掉旧 draft。
     *
     * <p>为什么重新提交要清 draft：内容变了，旧分数不再对应任何东西。
     * 留着它，教师会看到"AI 给了 90 分"但那是针对上一版内容的评价——
     * 比没有分数更危险。
     *
     * <p>为什么<b>不</b>清 final：教师已经确认的成绩是"已签发的凭证"。
     * 学生改一个字成绩就消失，成绩单会凭空少一行，且无法解释。
     * 要改分必须走 {@link #grade}。
     */
    @Transactional
    public SubmissionEntity submit(Long assignmentId, String content,
                                   CurrentUser.Principal me) {
        AssignmentEntity a = assignmentRepository.findById(assignmentId)
                .orElseThrow(() -> new NotFoundException("作业不存在: " + assignmentId));
        requireMember(a.getCourseId(), me);

        // 教师不该交自己的作业——这不是"禁止"，是这事没有意义，
        // 而且会污染提交统计（提交率超过 100%）
        if (isTeacher(a.getCourseId(), me)) {
            throw new IllegalArgumentException("教师不能提交自己课程的作业");
        }

        String body = content == null ? "" : content.trim();
        if (body.isEmpty()) {
            throw new IllegalArgumentException("提交内容不能为空");
        }

        // 截止后仍允许提交，但要记下来——
        // 直接拒绝会让"系统挂了导致错过截止"变成学生的错
        boolean late = a.getDueAt() != null && LocalDateTime.now().isAfter(a.getDueAt());

        SubmissionEntity s = submissionRepository
                .findByAssignmentIdAndStudentId(assignmentId, me.userId())
                .orElseGet(() -> {
                    SubmissionEntity n = new SubmissionEntity();
                    n.setAssignmentId(assignmentId);
                    n.setStudentId(me.userId());
                    return n;
                });

        s.setContent(body);
        s.setSubmittedAt(LocalDateTime.now());
        // 内容变了，旧草稿分作废
        s.setDraftScore(null);
        s.setDraftComment(null);

        SubmissionEntity saved = submissionRepository.save(s);
        log.info("提交作业 assignment={} student={} late={} len={}",
                assignmentId, me.userId(), late, body.length());
        return saved;
    }

    /**
     * AI 写入草稿分。<b>唯一允许写 draft_* 的入口</b>。
     *
     * <p>为什么不校验教师身份：这个方法是给 Agent 批改流程用的，
     * Agent 没有 JWT，走内网令牌。安全性由"它只能写 draft"保证——
     * 即使被滥用，最坏结果是教师看到一个错误的参考分，
     * 而不是学生拿到一个假成绩。
     *
     * <p>这正是分两列的价值：<b>把不可信的一方限制在不可信的列上</b>，
     * 就不用给它的调用方做严格鉴权。
     */
    @Transactional
    public SubmissionEntity writeDraftScore(Long submissionId, BigDecimal score, String comment) {
        SubmissionEntity s = submissionRepository.findById(submissionId)
                .orElseThrow(() -> new NotFoundException("提交不存在: " + submissionId));

        if (score != null) {
            if (score.compareTo(BigDecimal.ZERO) < 0
                    || score.compareTo(BigDecimal.valueOf(100)) > 0) {
                throw new IllegalArgumentException("分数必须在 0–100 之间，收到 " + score);
            }
        }

        s.setDraftScore(score);
        s.setDraftComment(comment);
        // 明确不碰 finalScore / teacherConfirmed —— 这里是唯一的写入点，
        // 守住这里就等于守住了整条链路
        SubmissionEntity saved = submissionRepository.save(s);
        log.info("AI 写草稿分 submission={} score={}（final 未变动）", submissionId, score);
        return saved;
    }

    /**
     * 教师给分。<b>唯一允许写 final_* 的入口。</b>
     *
     * <p>{@code score} 传 null 表示"退回未确认"（教师发现 AI 判错了，
     * 想先撤销自己的确认重新看）。这时 final 和 confirmedAt 一起清掉。
     */
    @Transactional
    public SubmissionEntity grade(Long submissionId, BigDecimal score, String comment,
                                  CurrentUser.Principal me) {
        SubmissionEntity s = submissionRepository.findById(submissionId)
                .orElseThrow(() -> new NotFoundException("提交不存在: " + submissionId));
        AssignmentEntity a = assignmentRepository.findById(s.getAssignmentId())
                .orElseThrow(() -> new NotFoundException(
                        "作业不存在: " + s.getAssignmentId() + "（数据不一致）"));
        requireTeacher(a.getCourseId(), me);

        if (score == null) {
            // 撤销确认
            s.setFinalScore(null);
            s.setTeacherConfirmed(false);
            s.setConfirmedAt(null);
            log.info("撤销批改 submission={} by={}", submissionId, me.userId());
            return submissionRepository.save(s);
        }

        if (score.compareTo(BigDecimal.ZERO) < 0
                || score.compareTo(BigDecimal.valueOf(100)) > 0) {
            throw new IllegalArgumentException("分数必须在 0–100 之间，收到 " + score);
        }

        s.setFinalScore(score);
        s.setTeacherConfirmed(true);
        s.setConfirmedAt(LocalDateTime.now());
        if (comment != null) {
            // 教师的意见覆盖 AI 的，因为学生最终看到的是这一条
            s.setDraftComment(comment);
        }
        SubmissionEntity saved = submissionRepository.save(s);
        log.info("批改 submission={} final={} by={}", submissionId, score, me.userId());
        return saved;
    }

    /**
     * 某份作业的全部提交（教师批改用）。
     *
     * <p>返回里带 {@code draftScore} 但前端<b>不应该</b>把它当成绩展示——
     * 它只是给教师看的锚点。
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> submissions(Long assignmentId, CurrentUser.Principal me) {
        AssignmentEntity a = assignmentRepository.findById(assignmentId)
                .orElseThrow(() -> new NotFoundException("作业不存在: " + assignmentId));
        requireTeacher(a.getCourseId(), me);

        List<SubmissionEntity> list =
                submissionRepository.findByAssignmentIdOrderBySubmittedAtAsc(assignmentId);
        List<Map<String, Object>> out = new ArrayList<>(list.size());
        for (SubmissionEntity s : list) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("submissionId", s.getId());
            row.put("studentId", s.getStudentId());
            row.put("studentName", displayName(s.getStudentId()));
            row.put("content", s.getContent() == null ? "" : s.getContent());
            row.put("submittedAt", s.getSubmittedAt() == null
                    ? "" : s.getSubmittedAt().toString());
            row.put("draftScore", s.getDraftScore());
            row.put("draftComment", s.getDraftComment() == null ? "" : s.getDraftComment());
            row.put("finalScore", s.getFinalScore());
            row.put("teacherConfirmed", Boolean.TRUE.equals(s.getTeacherConfirmed()));
            row.put("confirmedAt", s.getConfirmedAt() == null
                    ? "" : s.getConfirmedAt().toString());
            out.add(row);
        }
        return out;
    }

    // ================================================================
    // 权限辅助（口径统一走 AuthzService，不自己拼）
    // ================================================================

    private void requireMember(Long courseId, CurrentUser.Principal me) {
        if (me == null) {
            throw new CurrentUser.UnauthorizedException("未登录");
        }
        if (!me.isAdmin() && !authzService.isCourseMember(courseId, me.userId())) {
            throw new CurrentUser.ForbiddenException("不是该课程成员");
        }
    }

    private void requireTeacher(Long courseId, CurrentUser.Principal me) {
        if (me == null) {
            throw new CurrentUser.UnauthorizedException("未登录");
        }
        authzService.requireCourseTeacher(courseId, me);
    }

    private boolean isTeacher(Long courseId, CurrentUser.Principal me) {
        return me.isAdmin() || authzService.isCourseTeacher(courseId, me.userId());
    }

    private long countStudents(Long courseId) {
        // 只算 STUDENT：教师不是"应交人数"，算进去提交率永远到不了 100%
        return courseMemberRepository.findByCourseIdOrderByJoinedAtAsc(courseId).stream()
                .filter(m -> m.getRole() == CourseMemberEntity.MemberRole.STUDENT)
                .count();
    }

    private String displayName(Long userId) {
        return userRepository.findById(userId)
                .map(u -> u.getRealName() != null && !u.getRealName().isBlank()
                        ? u.getRealName() : u.getUsername())
                .orElse("用户" + userId);
    }
}
