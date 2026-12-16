package com.zhidu.entity;

import java.time.LocalDate;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * 复习计划中的一天。
 *
 * <p>与 {@code scripts/init-schema.sql} 的 {@code review_days} 表对应。
 *
 * <p>{@code isReviewDay} 标记"回顾日"：只做错题，不推新知识点。
 * 排期算法每 3 天插一个（见 {@code ReviewScheduler}），
 * 目的是让"答错 → 明天再来"这件事在计划表上看得见。
 */
@Entity
@Table(name = "review_days")
public class ReviewDayEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "plan_id", nullable = false)
    private Long planId;

    /** 第几天，从 1 开始。 */
    @Column(name = "day_index", nullable = false)
    private Integer dayIndex;

    @Column(name = "study_date", nullable = false)
    private LocalDate studyDate;

    @Column(length = 512)
    private String goal;

    @Column(name = "total_minutes", nullable = false)
    private Integer totalMinutes = 0;

    @Column(name = "is_review_day", nullable = false)
    private Boolean isReviewDay = false;

    // ---- getters / setters ----

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getPlanId() {
        return planId;
    }

    public void setPlanId(Long planId) {
        this.planId = planId;
    }

    public Integer getDayIndex() {
        return dayIndex;
    }

    public void setDayIndex(Integer dayIndex) {
        this.dayIndex = dayIndex;
    }

    public LocalDate getStudyDate() {
        return studyDate;
    }

    public void setStudyDate(LocalDate studyDate) {
        this.studyDate = studyDate;
    }

    public String getGoal() {
        return goal;
    }

    public void setGoal(String goal) {
        this.goal = goal;
    }

    public Integer getTotalMinutes() {
        return totalMinutes;
    }

    public void setTotalMinutes(Integer totalMinutes) {
        this.totalMinutes = totalMinutes;
    }

    public Boolean getIsReviewDay() {
        return isReviewDay;
    }

    public void setIsReviewDay(Boolean isReviewDay) {
        this.isReviewDay = isReviewDay;
    }
}
