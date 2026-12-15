package com.zhidu.entity;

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
 * 课程成员。
 *
 * <p>与 {@code scripts/init-schema.sql} 的 {@code course_members} 表对应。
 *
 * <p><b>为什么成员单独一张表，而不是靠 {@code courses.teacher_id} 推断</b>：
 * 一门课可能有多个教师（主讲 + 助教），而学生又是多对多。
 * 单独建关系表让"我是这门课的什么角色"成为一个可查询的事实，
 * 权限判断不必分情况拼 SQL。
 *
 * <p>{@code uk_course_user} 保证同一人不会重复入课——
 * 重复加入返回 {@code CONFLICT} 而不是静默成功，
 * 免得前端以为"码输对了"其实早就加过了。
 */
@Entity
@Table(name = "course_members")
public class CourseMemberEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "course_id", nullable = false)
    private Long courseId;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private MemberRole role = MemberRole.STUDENT;

    @Column(name = "joined_at", nullable = false)
    private LocalDateTime joinedAt = LocalDateTime.now();

    public enum MemberRole {
        TEACHER, STUDENT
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

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public MemberRole getRole() {
        return role;
    }

    public void setRole(MemberRole role) {
        this.role = role;
    }

    public LocalDateTime getJoinedAt() {
        return joinedAt;
    }

    public void setJoinedAt(LocalDateTime joinedAt) {
        this.joinedAt = joinedAt;
    }
}
