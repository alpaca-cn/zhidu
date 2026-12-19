package com.zhidu.entity;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * 作业提交。与 {@code scripts/init-schema.sql} 的 {@code submissions} 表对应。
 *
 * <h3>为什么分数必须分两列</h3>
 * {@code draft_score} / {@code draft_comment} 是 <b>AI 初批</b>，
 * {@code final_score} 是 <b>教师确认后的最终分</b>，中间用
 * {@code teacherConfirmed} 隔开。
 *
 * <p>这不是过度设计。如果把 AI 分直接写进 {@code final_score}，
 * 会出现三种后果，每一种都真实发生过：
 * <ol>
 *   <li><b>学生看到的分没有人为它负责</b>。AI 把一道大题判错，
 *       学生申诉时找不到"谁说的"</li>
 *   <li><b>教师被锚定</b>。看到"85 分"再改，多数人只会微调，
 *       等于 AI 在做最终判断</li>
 *   <li><b>无法统计 AI 的偏差</b>。两列分开存，「教师把 85 改成 62」
 *       这件事本身就是可分析的数据；混成一列就永远丢失了</li>
 * </ol>
 *
 * <p>所以铁律：<b>AI 只能写 draft_*，final_* 只有教师能写</b>。
 * 这条约束在 Service 里用代码强制（见 {@code AssignmentService.grade}），
 * 不能只靠前端不显示。
 *
 * <p>{@code (assignmentId, studentId)} 唯一：一个学生对一份作业只有一次提交，
 * 允许覆盖内容（重新提交），但不会产生两条记录。
 */
@Entity
@Table(name = "submissions")
public class SubmissionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "assignment_id", nullable = false)
    private Long assignmentId;

    @Column(name = "student_id", nullable = false)
    private Long studentId;

    @Column(columnDefinition = "TEXT")
    private String content;

    /** 关联的资料 id（如果有附件）。当前上传链路未接，保留字段。 */
    @Column(name = "file_id")
    private Long fileId;

    @Column(name = "submitted_at", nullable = false)
    private LocalDateTime submittedAt = LocalDateTime.now();

    /** AI 草稿分。**不是成绩**，只给教师参考。 */
    @Column(name = "draft_score", precision = 5, scale = 2)
    private BigDecimal draftScore;

    /** AI 分项意见。 */
    @Column(name = "draft_comment", columnDefinition = "TEXT")
    private String draftComment;

    /** 教师确认后的最终分。学生看到的只有这个。 */
    @Column(name = "final_score", precision = 5, scale = 2)
    private BigDecimal finalScore;

    @Column(name = "teacher_confirmed", nullable = false)
    private Boolean teacherConfirmed = false;

    @Column(name = "confirmed_at")
    private LocalDateTime confirmedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getAssignmentId() {
        return assignmentId;
    }

    public void setAssignmentId(Long assignmentId) {
        this.assignmentId = assignmentId;
    }

    public Long getStudentId() {
        return studentId;
    }

    public void setStudentId(Long studentId) {
        this.studentId = studentId;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public Long getFileId() {
        return fileId;
    }

    public void setFileId(Long fileId) {
        this.fileId = fileId;
    }

    public LocalDateTime getSubmittedAt() {
        return submittedAt;
    }

    public void setSubmittedAt(LocalDateTime submittedAt) {
        this.submittedAt = submittedAt;
    }

    public BigDecimal getDraftScore() {
        return draftScore;
    }

    public void setDraftScore(BigDecimal draftScore) {
        this.draftScore = draftScore;
    }

    public String getDraftComment() {
        return draftComment;
    }

    public void setDraftComment(String draftComment) {
        this.draftComment = draftComment;
    }

    public BigDecimal getFinalScore() {
        return finalScore;
    }

    public void setFinalScore(BigDecimal finalScore) {
        this.finalScore = finalScore;
    }

    public Boolean getTeacherConfirmed() {
        return teacherConfirmed;
    }

    public void setTeacherConfirmed(Boolean teacherConfirmed) {
        this.teacherConfirmed = teacherConfirmed;
    }

    public LocalDateTime getConfirmedAt() {
        return confirmedAt;
    }

    public void setConfirmedAt(LocalDateTime confirmedAt) {
        this.confirmedAt = confirmedAt;
    }
}
