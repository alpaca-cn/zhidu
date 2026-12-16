package com.zhidu.entity;

import java.time.LocalDate;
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
 * 复习计划。
 *
 * <p>与 {@code scripts/init-schema.sql} 的 {@code review_plans} 表对应。
 *
 * <h3>为什么状态里要有 GENERATING</h3>
 * 考点抽取是串行 LLM 调用：一门课 12 个 PPT 可能 30+ 批，按 3 秒/批就是 90 秒。
 * 这个时长不可能放在 HTTP 请求里等（浏览器会超时、用户会以为卡死），
 * 所以创建计划是<b>异步</b>的：接口立刻返回 202 + planId，
 * 前端轮询状态，看到 {@code READY} 再进详情页。
 *
 * <p>失败也不整单丢弃：{@code FAILED} + {@code errorMsg} 让用户知道原因，
 * 而不是永远转圈。
 */
@Entity
@Table(name = "review_plans")
public class ReviewPlanEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "course_id", nullable = false)
    private Long courseId;

    @Column(name = "student_id", nullable = false)
    private Long studentId;

    @Column(nullable = false, length = 255)
    private String title;

    /** 用户选的章节/文件夹范围，JSON 字符串。为空表示整门课。 */
    @Column(name = "scope_json", columnDefinition = "TEXT")
    private String scopeJson;

    @Column(name = "start_date", nullable = false)
    private LocalDate startDate;

    @Column(nullable = false)
    private Integer days;

    @Column(name = "daily_minutes", nullable = false)
    private Integer dailyMinutes = 60;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private PlanStatus status = PlanStatus.PENDING;

    @Column(name = "error_msg", length = 1024)
    private String errorMsg;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();

    public enum PlanStatus {
        /** 已创建，任务还没被 worker 取走。 */
        PENDING,
        /** 正在抽取考点 / 排期 / 出题。 */
        GENERATING,
        /** 可进入学习。 */
        READY,
        FAILED
    }

    // ---- getters / setters ----

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getCourseId() {
        return courseId;
    }

    public void setCourseId(Long courseId) {
        this.courseId = courseId;
    }

    public Long getStudentId() {
        return studentId;
    }

    public void setStudentId(Long studentId) {
        this.studentId = studentId;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getScopeJson() {
        return scopeJson;
    }

    public void setScopeJson(String scopeJson) {
        this.scopeJson = scopeJson;
    }

    public LocalDate getStartDate() {
        return startDate;
    }

    public void setStartDate(LocalDate startDate) {
        this.startDate = startDate;
    }

    public Integer getDays() {
        return days;
    }

    public void setDays(Integer days) {
        this.days = days;
    }

    public Integer getDailyMinutes() {
        return dailyMinutes;
    }

    public void setDailyMinutes(Integer dailyMinutes) {
        this.dailyMinutes = dailyMinutes;
    }

    public PlanStatus getStatus() {
        return status;
    }

    public void setStatus(PlanStatus status) {
        this.status = status;
    }

    public String getErrorMsg() {
        return errorMsg;
    }

    public void setErrorMsg(String errorMsg) {
        this.errorMsg = errorMsg;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
