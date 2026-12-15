package com.zhidu.entity;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * 错题本——按知识点聚合，不是按题目。
 *
 * <p>与 {@code scripts/init-schema.sql} 的 {@code mistakes} 表对应。
 *
 * <h3>为什么聚合到知识点</h3>
 * 计划排期是按知识点排的，不是按题目排的。同一个"死锁的四个必要条件"
 * 可能有 3 道不同的题，错了 2 次，对排期的意义是"这个点要加重"，
 * 而不是"记住这两道题"。所以唯一键是
 * {@code (student_id, course_id, knowledge_point)}，答错时 {@code wrong_count+1}。
 *
 * <p>这也让"次日回顾日自动带上错题"变得简单：取这门课所有 mistakes，
 * 按 {@code wrong_count} 降序就是回顾内容。
 */
@Entity
@Table(name = "mistakes")
public class MistakeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "student_id", nullable = false)
    private Long studentId;

    @Column(name = "course_id", nullable = false)
    private Long courseId;

    @Column(name = "knowledge_point", nullable = false, length = 128)
    private String knowledgePoint;

    @Column(name = "wrong_count", nullable = false)
    private Integer wrongCount = 1;

    @Column(name = "last_wrong_at", nullable = false)
    private LocalDateTime lastWrongAt = LocalDateTime.now();

    // ---- getters / setters ----

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getStudentId() {
        return studentId;
    }

    public void setStudentId(Long studentId) {
        this.studentId = studentId;
    }

    public Long getCourseId() {
        return courseId;
    }

    public void setCourseId(Long courseId) {
        this.courseId = courseId;
    }

    public String getKnowledgePoint() {
        return knowledgePoint;
    }

    public void setKnowledgePoint(String knowledgePoint) {
        this.knowledgePoint = knowledgePoint;
    }

    public Integer getWrongCount() {
        return wrongCount;
    }

    public void setWrongCount(Integer wrongCount) {
        this.wrongCount = wrongCount;
    }

    public LocalDateTime getLastWrongAt() {
        return lastWrongAt;
    }

    public void setLastWrongAt(LocalDateTime lastWrongAt) {
        this.lastWrongAt = lastWrongAt;
    }
}
